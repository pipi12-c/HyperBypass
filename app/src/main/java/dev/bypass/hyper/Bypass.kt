package dev.bypass.hyper

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import rikka.shizuku.Shizuku
import kotlin.math.abs
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** LIMITED：官方旁路生效，但电池仍以小电流慢充，不是完全断充。 */
enum class Phase { OFF, WORKING, ARMED, ACTIVE, LIMITED, UNVERIFIED, FAILED }

data class Status(val phase: Phase, val message: String, val detail: String = "") {
    /** 充电状态已被改动，关闭时需要恢复。 */
    val engaged get() = phase != Phase.OFF && phase != Phase.WORKING && phase != Phase.FAILED
}

/** 旁路的开启、验证与恢复。所有特权操作都串行跑在同一个工作线程上。 */
object Bypass {
    private const val SETTLE_ROUNDS = 15
    private const val SETTLE_GAP_MS = 1000L
    private const val MAX_STRIKES = 6
    private const val GAME_STRIKES = 3

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val token = Binder()
    private var baseline: List<Long> = emptyList()
    private var level = 100
    private var strikes = 0
    private var side: SideRoad? = null
    private var protectTried = false

    val listeners = CopyOnWriteArraySet<() -> Unit>()

    @Volatile
    var status = Status(Phase.OFF, "正常充电")
        private set

    private fun set(phase: Phase, message: String, detail: String = "") {
        val next = Status(phase, message, detail)
        if (next == status) return
        status = next
        main.post { listeners.forEach { it() } }
    }

    // ---- Shizuku ----

    enum class Access { READY, NOT_RUNNING, NO_PERMISSION }

    fun access(): Access = when {
        !Shizuku.pingBinder() || Shizuku.isPreV11() -> Access.NOT_RUNNING
        Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> Access.NO_PERMISSION
        else -> Access.READY
    }

    @Volatile private var remote: IPowerService? = null
    @Volatile private var connected = CountDownLatch(1)

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) return
            remote = IPowerService.Stub.asInterface(binder)
            connected.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            remote = null
        }
    }

    /** 只能在工作线程调用：连接回调在主线程，这里会阻塞等待。 */
    private fun service(): IPowerService {
        remote?.takeIf { it.asBinder().pingBinder() }?.let { return it }
        when (access()) {
            Access.NOT_RUNNING -> error("Shizuku 没有运行，请先启动 Shizuku")
            Access.NO_PERMISSION -> error("还没有获得 Shizuku 授权")
            Access.READY -> Unit
        }
        connected = CountDownLatch(1)
        val args = Shizuku.UserServiceArgs(ComponentName(BuildConfig.APPLICATION_ID, PowerService::class.java.name))
            .daemon(false).processNameSuffix("power").debuggable(false).version(BuildConfig.VERSION_CODE)
        main.post { runCatching { Shizuku.bindUserService(args, connection) } }
        connected.await(15, TimeUnit.SECONDS)
        return checkNotNull(remote) { "连接 Shizuku 服务超时，请重启 Shizuku 后再试" }.also { it.attach(token) }
    }

    /** 在工作线程跑一段特权代码，结果回到主线程。 */
    fun <T> run(block: (IPowerService) -> T, done: (Result<T>) -> Unit) {
        worker.execute {
            val r = runCatching { block(service()) }
            main.post { done(r) }
        }
    }

    // ---- 探测 ----

    fun probe(ctx: Context, s: IPowerService): Caps {
        val prop = s.getProp(PowerService.PROP_SMART)
        val hal = s.halRead()
        val smartNode = s.smartNode()
        val mcaNode = s.mcaNode()
        return Caps(
            uid = s.uid(),
            osCode = s.getProp(PowerService.PROP_OS).toIntOrNull(),
            smartProp = prop,
            smart = SmartMode.supported(prop),
            hal = hal,
            halPresent = !hal.startsWith("ClassNotFoundException"),
            smartNode = smartNode,
            smartNodeWritable = smartNode != null && s.canWrite(smartNode),
            mcaNode = mcaNode,
            mcaNodeWritable = mcaNode != null && s.canWrite(mcaNode),
            protectValue = s.getSetting("secure", KEY_PROTECT),
            custom = Store(ctx).custom,
            slowCharge = SmartMode.slowCharge(prop),
            sideRoad = SideRoad.parse(s.getProp(PowerService.PROP_SIDE_ROAD)),
        )
    }

    fun report(c: Caps, soc: Int): String = buildString {
        fun node(path: String?, w: Boolean) = if (path == null) "未发现" else "$path（${if (w) "可写" else "不可写"}）"
        appendLine("机型：${Build.MANUFACTURER} ${Build.MODEL}（${Build.DEVICE}）")
        appendLine("系统：澎湃 OS ${c.osCode ?: "未识别"} / Android ${Build.VERSION.RELEASE}（${Build.VERSION.INCREMENTAL}）")
        appendLine("芯片：${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        appendLine("Shizuku 身份：${if (c.uid == 0) "root" else "shell（uid ${c.uid}）"}")
        appendLine("smartchg 能力位：${c.smartProp?.ifEmpty { null } ?: "未声明"} → ${c.smart.ifEmpty { "无" }}")
        appendLine("IMiCharge：${c.hal}")
        appendLine("smart_chg 节点：${node(c.smartNode, c.smartNodeWritable)}")
        appendLine("MCA 节点：${node(c.mcaNode, c.mcaNodeWritable)}")
        appendLine("官方旁路 Plus：${c.sideRoad?.let { "支持，最低电量 ${it.minLevel}%" } ?: "未声明"}")
        appendLine("官方游戏慢充键：${if (c.slowCharge) "支持" else "未声明"}")
        appendLine("系统电池保护键：${c.protectValue ?: "未设置"}")
        appendLine("自定义开关：${c.custom?.let { "${it.ns}/${it.key}" } ?: "无"}")
        append("当前电量 $soc%，将依次尝试：${Planner.plan(c, soc, soc).joinToString("、") { it.title }.ifEmpty { "没有可用通道" }}")
    }

    // ---- 开启 ----

    fun enable(ctx: Context) {
        val app = ctx.applicationContext
        worker.execute {
            if (status.engaged) return@execute
            attemptEnable(app)
        }
    }

    private fun attemptEnable(app: Context) {
        set(Phase.WORKING, "正在检测充电接口…")
        runCatching { doEnable(app) }.onFailure {
            set(if (Store(app).record != null) Phase.UNVERIFIED else Phase.FAILED, it.message ?: "开启失败")
        }
    }

    private fun doEnable(ctx: Context) {
        val store = Store(ctx)
        val b = Battery.read(ctx)
        check(b.plugged) { "请先插上充电器" }
        check(b.level >= Planner.MIN_LEVEL) { "电量低于 ${Planner.MIN_LEVEL}%，先充一会儿再开旁路" }
        val s = service()
        dropFake(s, store)
        store.record?.let { // 上次异常退出留下的
            val err = release(s, store, it)
            check(err.isEmpty()) { "上次的旁路没能恢复：$err" }
        }

        val caps = probe(ctx, s)
        check(caps.osCode != null) { "没有识别到澎湃 OS，本程序只支持小米 / 红米的澎湃系统" }
        level = if (store.immediate) b.level else store.target
        val plan = Planner.plan(caps, b.level, level)
        check(plan.isNotEmpty()) { "这台手机没有发现可用的停充接口" }

        side = caps.sideRoad
        protectTried = false
        baseline = Battery.sample(ctx, 5, 300)
        if (CurrentJudge.provesMicroamp(baseline)) store.microampProven = true
        val log = mutableListOf<String>()

        for (a in plan) {
            set(Phase.WORKING, "正在尝试：${a.title}", log.joinToString("\n"))
            val now = Planner.effectiveNow(a.channel, Battery.read(ctx).level, level)
            if (a.channel == Channel.PROTECT && now) protectTried = true
            val rec = Record(a, caps.protectValue, caps.custom, ownKey(a.channel)?.let { s.getSetting("secure", it) })
            store.record = rec
            // MCA 没有电量阈值，没到目标电量时先不写，由 tick 到点再写
            val err = if (a.channel == Channel.MCA_NODE && !now) "" else apply(s, rec)
            if (err.isNotEmpty()) {
                log += "✗ ${a.title}：$err"
                release(s, store, rec)
                store.record = null // 写入都被拒绝，没有东西需要恢复
                continue
            }
            if (a.channel == Channel.SIDE_ROAD) { // 要等进入游戏场景，由 tick 跟进
                strikes = 0
                set(Phase.ARMED, WAIT_GAME, (log + "✓ ${a.title}：已打开").joinToString("\n"))
                return
            }
            if (!now) {
                val at = if (a.channel == Channel.PROTECT) Planner.PROTECT_LEVEL else level
                set(Phase.ARMED, "充到 $at% 后停止充电，改由充电器供电", (log + "✓ ${a.title}：已写入，等待到达 $at%").joinToString("\n"))
                strikes = 0
                return
            }
            when (settle(ctx, store, a.channel)) {
                Flow.BYPASS -> {
                    strikes = 0
                    val idle = CurrentJudge.alreadyIdle(baseline, store.microampProven)
                    val lines = (log + "✓ ${a.title}").joinToString("\n")
                    if (a.channel == Channel.PROTECT && caps.protectValue == "2")
                        set(Phase.ACTIVE, "系统的 80% 保护原本就开着，电池电流接近 0，现在已经是旁路", lines)
                    else if (idle) set(Phase.UNVERIFIED, "已写入，但开启前电池电流就接近 0，无法确认是否由旁路造成", lines)
                    else set(Phase.ACTIVE, "旁路已生效，电池电流接近 0", lines)
                    return
                }
                Flow.LIMITED -> {
                    strikes = 0
                    set(Phase.LIMITED, limitedText(Battery.sample(ctx, 3, 300)), (log + "✓ ${a.title}").joinToString("\n"))
                    return
                }
                Flow.UNKNOWN -> {
                    strikes = 0
                    set(Phase.UNVERIFIED, "已写入，但读不出可靠的电池电流，请自行观察电量是否停止上涨", (log + "? ${a.title}").joinToString("\n"))
                    return
                }
                Flow.CHARGING -> log += "✗ ${a.title}：写入成功，但电池仍在充电"
                Flow.DISCHARGING -> log += "✗ ${a.title}：变成了电池放电，不是旁路"
            }
            val err2 = release(s, store, rec)
            if (err2.isNotEmpty()) {
                set(Phase.UNVERIFIED, "${a.title} 没有生效，且恢复失败：$err2", log.joinToString("\n"))
                return
            }
        }
        set(Phase.FAILED, "所有可用接口都没有生效，已恢复正常充电", log.joinToString("\n"))
    }

    /** 充电协议重新协商时电流会跳动，连续 3 次接近 0 才算数。 */
    private fun settle(ctx: Context, store: Store, channel: Channel): Flow {
        val window = ArrayDeque<Long>()
        repeat(SETTLE_ROUNDS) {
            Thread.sleep(SETTLE_GAP_MS)
            Battery.current(ctx)?.let { window.addLast(it) }
            while (window.size > 3) window.removeFirst()
            if (window.size == 3 &&
                window.all { v -> CurrentJudge.judge(baseline, listOf(v), store.microampProven) == Flow.BYPASS }
            ) return Flow.BYPASS
        }
        return verdict(channel, window.toList(), store)
            .let { if (it == Flow.BYPASS) Flow.UNKNOWN else it }
    }

    private fun verdict(channel: Channel, now: List<Long>, store: Store) =
        if (channel == Channel.SIDE_ROAD || channel == Channel.GAME_SLOW)
            CurrentJudge.judgeLimited(baseline, now, store.microampProven)
        else CurrentJudge.judge(baseline, now, store.microampProven)

    private fun limitedText(now: List<Long>): String {
        val mA = if (now.isEmpty()) 1000 else (abs(CurrentJudge.median(now)) / 100_000 * 100).coerceAtLeast(100)
        return "官方旁路生效：充电压到约 $mA mA，不是完全断充"
    }

    private fun ownKey(ch: Channel) = when (ch) {
        Channel.SIDE_ROAD -> KEY_SIDE_ROAD
        Channel.GAME_SLOW -> KEY_GAME_SLOW
        else -> null
    }

    private fun apply(s: IPowerService, rec: Record): String = when (rec.attempt.channel) {
        Channel.CUSTOM -> rec.custom!!.let { s.putSetting(it.ns, it.key, it.on) }
        Channel.HAL -> s.halWrite(rec.attempt.mode!!.on(level))
        Channel.SMART_NODE -> s.writeSmartNode(rec.attempt.mode!!.on(level))
        Channel.MCA_NODE -> s.setMcaBypass(true)
        Channel.GAME_SLOW -> s.putSetting("secure", KEY_GAME_SLOW, "1")
        // 80% 保护的优先级更高，开着时系统不会启动官方旁路
        Channel.SIDE_ROAD -> (if (rec.priorProtect == "2") s.putSetting("secure", KEY_PROTECT, "0") else "")
            .ifEmpty { s.putSetting("secure", KEY_SIDE_ROAD, "1") }
        Channel.PROTECT -> s.putSetting("secure", KEY_PROTECT, "2")
    }

    // ---- 恢复 ----

    fun disable(ctx: Context, reason: String = "正常充电") {
        val app = ctx.applicationContext
        worker.execute {
            val store = Store(app)
            val rec = store.record
            if (rec == null) {
                set(Phase.OFF, reason)
                return@execute
            }
            set(Phase.WORKING, "正在恢复充电…")
            val err = runCatching { release(service(), store, rec) }.getOrElse { it.message ?: "未知错误" }
            if (err.isEmpty()) set(Phase.OFF, reason, afterRelease(rec))
            else set(Phase.UNVERIFIED, "恢复充电失败：$err", "可以重试；仍不充电时重启手机")
        }
    }

    /** 只还原到开启之前的样子；原本就开着的系统功能要说清楚，免得以为没恢复。 */
    private fun afterRelease(rec: Record) = when {
        rec.priorProtect == "2" -> "已还原。系统自带的 80% 保护原本就开着，80% 以上仍不会充电"
        rec.attempt.channel == Channel.SIDE_ROAD && rec.priorOwn == "1" ->
            "已还原。手机自带的“旁路充电 Plus”原本就开着，玩游戏时仍会限流"
        else -> "恢复充电可能需要 10–20 秒"
    }

    /** 撤销假电量；没有用过就什么也不做。 */
    private fun dropFake(s: IPowerService, store: Store): String {
        if (!store.faked) return ""
        return s.resetLevel().also { if (it.isEmpty()) store.faked = false }
    }

    /**
     * 关掉官方开关不会停止正在进行的旁路。系统只在熄屏、拔线或电量低于门槛时正常结束它，
     * 所以把电量报低一秒。不能用打开 80% 保护来停：系统会记成“本次充电不再旁路”，要重新插线才能再开。
     */
    private fun stopSideRoad(s: IPowerService, store: Store): String {
        val low = (SideRoad.parse(s.getProp(PowerService.PROP_SIDE_ROAD))?.minLevel ?: 0) - 1
        if (low < 20) return ""
        dropFake(s, store)
        store.faked = true
        s.fakeLevel(low).let { if (it.isNotEmpty()) return it }
        Thread.sleep(1200)
        return dropFake(s, store)
    }

    /** 成功才销账，失败时保留记录以便重试。 */
    private fun release(s: IPowerService, store: Store, rec: Record): String {
        val mode = rec.attempt.mode
        val err = when (rec.attempt.channel) {
            Channel.CUSTOM -> rec.custom?.let { s.putSetting(it.ns, it.key, it.off) } ?: ""
            Channel.HAL -> s.halWrite(Planner.smartRelease(mode!!, rec.priorProtect))
            Channel.SMART_NODE -> s.writeSmartNode(Planner.smartRelease(mode!!, rec.priorProtect)).ifEmpty {
                if (mode == SmartMode.NAVIGATION) {
                    Thread.sleep(3000) // 驱动要求先写关闭位，隔几秒再清零
                    s.writeSmartNode("0")
                } else ""
            }
            Channel.MCA_NODE -> s.setMcaBypass(false)
            Channel.GAME_SLOW -> s.putSetting("secure", KEY_GAME_SLOW, rec.priorOwn ?: "0").ifEmpty {
                // 系统只在值变化时动作，所以先写 0 再删掉原本不存在的键
                if (rec.priorOwn == null) s.putSetting("secure", KEY_GAME_SLOW, null) else ""
            }
            Channel.SIDE_ROAD -> s.putSetting("secure", KEY_SIDE_ROAD, "0")
                .ifEmpty { stopSideRoad(s, store) }
                .ifEmpty { if (rec.priorProtect == "2") s.putSetting("secure", KEY_PROTECT, "2") else "" }
                .ifEmpty { s.putSetting("secure", KEY_SIDE_ROAD, rec.priorOwn) }
            Channel.PROTECT -> s.putSetting("secure", KEY_PROTECT, rec.priorProtect)
        }
        if (err.isEmpty()) store.record = null
        return err
    }

    // ---- 运行中的复查 ----

    fun tick(ctx: Context) {
        val app = ctx.applicationContext
        worker.execute {
            if (!status.engaged) return@execute
            val store = Store(app)
            val rec = store.record ?: return@execute
            if (rec.attempt.channel == Channel.SIDE_ROAD) {
                runCatching { tickSideRoad(app, store) }.onFailure {
                    set(Phase.UNVERIFIED, "和 Shizuku 的连接断了：${it.message ?: "未知错误"}", status.detail)
                }
                return@execute
            }
            val b = Battery.read(app)
            if (!b.plugged) return@execute
            if (status.phase == Phase.ARMED) {
                if (!Planner.effectiveNow(rec.attempt.channel, b.level, level)) return@execute
                if (rec.attempt.channel == Channel.MCA_NODE) {
                    val err = runCatching { service().setMcaBypass(true) }.getOrElse { it.message ?: "未知错误" }
                    if (err.isNotEmpty()) return@execute set(Phase.ARMED, "到达目标电量，但停充失败：$err", status.detail)
                }
            }
            when (verdict(rec.attempt.channel, Battery.sample(app, 3, 300), store)) {
                Flow.LIMITED -> strikes = 0
                Flow.BYPASS -> {
                    val wasSuspect = strikes >= MAX_STRIKES
                    strikes = 0
                    if (status.phase == Phase.ARMED || wasSuspect) set(Phase.ACTIVE, "旁路已生效，电池电流接近 0", status.detail)
                }
                Flow.UNKNOWN -> Unit
                else -> if (++strikes == MAX_STRIKES && status.phase != Phase.UNVERIFIED) {
                    val why = if (status.phase == Phase.ARMED) "已到目标电量，但电池电流没有停下来，这个接口在本机可能无效"
                    else "电池电流不再接近 0，旁路可能已失效或充电器功率不足"
                    set(Phase.UNVERIFIED, why, status.detail)
                }
            }
        }
    }

    /** 官方旁路由系统自己启停：只在游戏场景里有效，所以每次都按当前场景重新判断。 */
    private fun tickSideRoad(ctx: Context, store: Store) {
        val cfg = side ?: return
        val s = service()
        val b = Battery.read(ctx)
        val inGame = cfg.matches(s.scene())
        val fake = if (inGame) Planner.fakeLevel(cfg.minLevel, b.level, store.allowFake, Battery.discharging(ctx)) else null
        val fakeErr = if (fake != null) {
            store.faked = true
            s.fakeLevel(fake)
        } else dropFake(s, store)
        if (!b.plugged) return

        if (b.level >= Planner.PROTECT_LEVEL && !protectTried) return attemptEnable(ctx) // 80% 以上能完全停充
        when {
            !inGame -> {
                strikes = 0
                set(Phase.ARMED, WAIT_GAME, status.detail)
            }
            fakeErr.isNotEmpty() -> set(Phase.UNVERIFIED, fakeErr, status.detail)
            b.level < cfg.minLevel && fake == null ->
                set(Phase.ARMED, "电量低于 ${cfg.minLevel}%，系统不允许官方旁路，正在正常充电", status.detail)
            else -> {
                val now = Battery.sample(ctx, 3, 300)
                val flow = verdict(Channel.SIDE_ROAD, now, store)
                if (flow != Flow.CHARGING) strikes = 0
                when (flow) {
                    Flow.BYPASS -> set(Phase.ACTIVE, "旁路已生效，电池电流接近 0", status.detail)
                    Flow.LIMITED -> set(Phase.LIMITED, limitedText(now), status.detail)
                    Flow.DISCHARGING -> set(Phase.UNVERIFIED, "充电器功率不够，电池正在放电", status.detail)
                    Flow.UNKNOWN -> set(Phase.UNVERIFIED, "已进入游戏场景，但充电器功率小，看不出电流有没有被压低", status.detail)
                    Flow.CHARGING -> if (++strikes >= GAME_STRIKES)
                        set(Phase.UNVERIFIED, "已进入游戏场景，但充电电流没有降下来。拔插一次充电器再试", status.detail)
                }
            }
        }
    }

    /** 应用重启后，如果上次的改动还没恢复，要如实显示出来。 */
    fun recover(ctx: Context) {
        val rec = Store(ctx).record ?: return
        if (status.phase == Phase.OFF) {
            set(Phase.UNVERIFIED, "上次开启的旁路还没有恢复", "通道：${rec.attempt.title}。点“恢复充电”即可还原")
        }
    }

    const val KEY_PROTECT = "security_pc_secure_protect_mode_key"
    private const val KEY_SIDE_ROAD = "key_security_side_road_charge_state"
    private const val KEY_GAME_SLOW = "key_security_game_slow_charge"
    private const val WAIT_GAME = "官方旁路已打开，进入「游戏加速」里的应用后生效"
}
