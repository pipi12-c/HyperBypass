package dev.bypass.hyper

import kotlin.math.abs

// 本文件是纯逻辑，不依赖 Android，由 LogicTest 覆盖。

/**
 * 小米 `smart_chg` 掩码：`(停充电量 << 16) | flag`，由充电驱动自己保持状态。
 * 机型支持哪种由 `persist.vendor.smartchg` 声明：bit4 = 始终保护，bit1 = 导航断充，bit10 = 游戏慢充。
 */
enum class SmartMode(private val flag: Int, private val offValue: Int) {
    ALWAYS(0x11, 0x10),
    NAVIGATION(0x03, 0x02);

    val off: String get() = hex(offValue)

    fun on(level: Int): String {
        require(level in 1..100) { "停充电量超出范围：$level" }
        return hex((level shl 16) or flag)
    }

    companion object {
        /** 机型声明支持的全部方式，按优先级排列；都要试，因为声明了不代表每种都能用。 */
        fun supported(prop: String?): List<SmartMode> {
            val bits = bits(prop)
            return buildList {
                if (bits and 0x10 != 0) add(ALWAYS)
                if (bits and 0x02 != 0) add(NAVIGATION)
            }
        }

        /** 声明了这一位的机型，系统服务才会监听“游戏慢充”设置键。 */
        fun slowCharge(prop: String?) = bits(prop) and 0x400 != 0

        private fun bits(prop: String?): Int {
            val s = prop?.trim()?.lowercase() ?: return 0
            return (if (s.startsWith("0x")) s.drop(2).toIntOrNull(16) else s.toIntOrNull()) ?: 0
        }

        private fun hex(v: Int) = "0x" + v.toString(16)
    }
}

/**
 * 官方“旁路充电 Plus”的机型配置 `persist.vendor.smart.bypass.plus`：`初始开关,最低电量,场景…`。
 * 场景是系统按前台应用算出的编号，游戏和「游戏加速」里的应用属于其中几种；没有列出场景表示不限。
 */
data class SideRoad(val minLevel: Int, val scenes: Set<Int>) {
    fun matches(scene: Int) = scenes.isEmpty() || scene in scenes

    companion object {
        fun parse(prop: String?): SideRoad? {
            val p = prop?.split(",")?.map { it.trim().toIntOrNull() ?: return null } ?: return null
            return if (p.size < 2) null else SideRoad(p[1], p.drop(2).toSet())
        }
    }
}

/** LIMITED：充电没有停，但被压到了官方旁路的水平。 */
enum class Flow { BYPASS, LIMITED, CHARGING, DISCHARGING, UNKNOWN }

/** 用实测电池电流判断是否真的旁路。写入成功不代表生效，这里才是依据。 */
object CurrentJudge {
    /** 旁路时电池电流应接近 0，留出负载波动的余量（µA）。 */
    const val IDLE_UA = 150_000L

    /** 读数达到这个绝对值就只可能是 µA（若是 mA 则相当于 20 A）。 */
    const val MICROAMP_PROOF = 20_000L

    fun provesMicroamp(samples: List<Long>) = samples.any { abs(it) >= MICROAMP_PROOF }

    fun judge(baseline: List<Long>, now: List<Long>, microampProven: Boolean): Flow {
        if (now.isEmpty()) return Flow.UNKNOWN
        val cur = median(now)
        val base = if (baseline.isEmpty()) 0L else median(baseline)

        if (!microampProven && !provesMicroamp(baseline) && !provesMicroamp(now)) {
            // 部分机型以 mA 上报，单位不明时只接受“相对开启前大幅下降”这一种证据。
            return if (abs(base) >= 100 && abs(cur) * 10 <= abs(base)) Flow.BYPASS else Flow.UNKNOWN
        }
        if (abs(cur) <= IDLE_UA) return Flow.BYPASS
        if (abs(base) <= IDLE_UA) return Flow.UNKNOWN // 没有充电方向可供参照
        return if ((cur > 0) == (base > 0)) Flow.CHARGING else Flow.DISCHARGING
    }

    /** 官方旁路把充电压到约 1 A（K90 实测 0.99 A）。开启前的电流要明显更大，才能证明是它起了作用。 */
    const val LIMIT_UA = 1_200_000L

    fun judgeLimited(baseline: List<Long>, now: List<Long>, microampProven: Boolean): Flow {
        val f = judge(baseline, now, microampProven)
        return when {
            f != Flow.CHARGING || abs(median(now)) > LIMIT_UA -> f
            abs(median(baseline)) > LIMIT_UA * 3 / 2 -> Flow.LIMITED
            else -> Flow.UNKNOWN
        }
    }

    /** 开启前电流就接近 0（例如已充满），此时无法证明是旁路起了作用。 */
    fun alreadyIdle(baseline: List<Long>, microampProven: Boolean) =
        baseline.isNotEmpty() && (microampProven || provesMicroamp(baseline)) &&
            abs(median(baseline)) <= IDLE_UA

    fun median(v: List<Long>): Long = v.sorted()[v.size / 2]
}

enum class Channel(val title: String) {
    CUSTOM("自定义系统开关"),
    HAL("小米充电服务 IMiCharge"),
    SMART_NODE("smart_chg 内核节点"),
    MCA_NODE("MCA 充电投票节点"),
    GAME_SLOW("官方游戏慢充开关"),
    SIDE_ROAD("官方旁路充电 Plus"),
    PROTECT("系统电池保护（80%）"),
}

/** 用户从“捕获官方开关”里选定的设置键。值为 null 表示该键不存在。 */
data class CustomKey(val ns: String, val key: String, val on: String?, val off: String?) {
    fun encode() = listOf(ns, key, tag(on), tag(off)).joinToString("\n")

    companion object {
        private fun tag(v: String?) = if (v == null) "-" else "+$v"
        private fun untag(v: String) = if (v == "-") null else v.drop(1)
        fun decode(s: String?): CustomKey? {
            val p = s?.split("\n") ?: return null
            return if (p.size == 4) CustomKey(p[0], p[1], untag(p[2]), untag(p[3])) else null
        }
    }
}

data class Caps(
    val uid: Int,
    val osCode: Int?,
    val smartProp: String?,
    val smart: List<SmartMode>,
    val hal: String,
    val halPresent: Boolean,
    val smartNode: String?,
    val smartNodeWritable: Boolean,
    val mcaNode: String?,
    val mcaNodeWritable: Boolean,
    val protectValue: String?,
    val custom: CustomKey?,
    val slowCharge: Boolean = false,
    val sideRoad: SideRoad? = null,
)

/** 一次尝试；mode 只对 smart_chg 类通道有意义。 */
data class Attempt(val channel: Channel, val mode: SmartMode? = null) {
    val title: String
        get() = when (mode) {
            SmartMode.ALWAYS -> channel.title + "（始终保护）"
            SmartMode.NAVIGATION -> channel.title + "（导航断充）"
            null -> channel.title
        }
}

object Planner {
    const val PROTECT_LEVEL = 80
    const val MIN_LEVEL = 5
    const val RELEASE_LEVEL = 3

    /** 真实电量低于这个值时不再向系统隐瞒，免得没有任何低电量提醒就关机。 */
    const val FAKE_FLOOR = 10

    /**
     * 先试能在任意电量停充、且驱动自保持的接口。都不行时：80% 以上系统电池保护能完全停充；
     * 80% 以下只剩官方旁路（限流），它不可用才退回到“充到 80% 再停”。
     */
    fun plan(c: Caps, soc: Int, level: Int): List<Attempt> = buildList {
        val protect = (c.osCode ?: 0) >= 3
        if (c.custom != null) add(Attempt(Channel.CUSTOM))
        if (c.halPresent) c.smart.forEach { add(Attempt(Channel.HAL, it)) }
        if (c.smartNodeWritable) c.smart.forEach { add(Attempt(Channel.SMART_NODE, it)) }
        if (c.mcaNodeWritable) add(Attempt(Channel.MCA_NODE))
        if (protect && soc >= PROTECT_LEVEL) add(Attempt(Channel.PROTECT))
        if (soc >= level) { // 这两项一写就生效，没到目标电量不能开
            if (c.slowCharge) add(Attempt(Channel.GAME_SLOW))
            if (c.sideRoad != null) add(Attempt(Channel.SIDE_ROAD))
        }
        if (protect && soc < PROTECT_LEVEL) add(Attempt(Channel.PROTECT))
    }

    /** 这个通道在当前电量下是否应当立刻停充（否则就是等待充到目标电量）。 */
    fun effectiveNow(ch: Channel, soc: Int, level: Int) = when (ch) {
        Channel.CUSTOM, Channel.GAME_SLOW, Channel.SIDE_ROAD -> true
        Channel.PROTECT -> soc >= PROTECT_LEVEL
        else -> soc >= level
    }

    /** 真实电量不到官方旁路的门槛时，要报给系统的电量；null = 不需要或不允许。 */
    fun fakeLevel(min: Int, real: Int, allowed: Boolean, discharging: Boolean): Int? =
        if (allowed && !discharging && real in FAKE_FLOOR until min) min + 1 else null

    /** 恢复 smart_chg 时，如果用户本来就开着系统 80% 保护，要把它还回去而不是清掉。 */
    fun smartRelease(mode: SmartMode, protectValue: String?) =
        if (mode == SmartMode.ALWAYS && protectValue == "2") mode.on(PROTECT_LEVEL) else mode.off
}

data class SettingChange(val ns: String, val key: String, val old: String?, val new: String?) {
    val related: Boolean get() = HINT.containsMatchIn(key)

    fun encode() = listOf(ns, key, if (old == null) "-" else "+$old", if (new == null) "-" else "+$new")
        .joinToString("\t")

    companion object {
        private val HINT = Regex("bypass|charg|batt|protect|power|_pc_|game|gb_|gt_", RegexOption.IGNORE_CASE)
        fun decode(s: String): SettingChange? {
            val p = s.split("\t")
            if (p.size != 4) return null
            fun u(v: String) = if (v == "-") null else v.drop(1)
            return SettingChange(p[0], p[1], u(p[2]), u(p[3]))
        }
    }
}

object SettingsDiff {
    private const val MAX_VALUE = 32
    val KEY = Regex("[A-Za-z0-9_.:\\-]{1,128}")
    val NAMESPACES = listOf("secure", "system", "global")

    fun parse(text: String): Map<String, String> = text.lineSequence()
        .mapNotNull { line ->
            val i = line.indexOf('=')
            if (i > 0) line.substring(0, i) to line.substring(i + 1) else null
        }
        .filter { KEY.matches(it.first) }
        .toMap()

    /** 开关类设置的值都很短；长值（列表、JSON、标识符）直接忽略。 */
    fun diff(ns: String, before: Map<String, String>, after: Map<String, String>): List<SettingChange> =
        (before.keys + after.keys).sorted()
            .filter { before[it] != after[it] }
            .map { SettingChange(ns, it, before[it], after[it]) }
            .filter { c -> listOfNotNull(c.old, c.new).all { it.length <= MAX_VALUE && '\t' !in it } }
}
