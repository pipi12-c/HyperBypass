package dev.bypass.hyper

import android.os.IBinder
import android.os.Process
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** 由 Shizuku 以 shell（或 root）身份拉起的服务进程。所有入参在这一侧再校验一次。 */
class PowerService : IPowerService.Stub() {

    private var before: Map<String, Map<String, String>>? = null
    @Volatile private var mcaEngaged = false

    private val timer = Executors.newSingleThreadScheduledExecutor()
    private var lease: ScheduledFuture<*>? = null
    private var faked = false

    override fun destroy() {
        releaseAll()
        exitProcess(0)
    }

    override fun uid() = Process.myUid()

    /** MCA 投票和假电量都不会自动恢复，应用进程一死就必须撤销。 */
    override fun attach(token: IBinder) {
        runCatching { token.linkToDeath({ releaseAll() }, 0) }.onFailure { releaseAll() }
    }

    private fun releaseAll() {
        releaseMca()
        if (faked) resetLevel()
    }

    override fun getProp(name: String): String {
        require(name in PROPS)
        return exec("/system/bin/getprop", name).second.trim()
    }

    // ---- settings ----

    override fun getSetting(ns: String, key: String): String? {
        validate(ns, key)
        val (code, out) = exec(SETTINGS, "get", ns, key)
        check(code == 0) { out.lineSequence().firstOrNull().orEmpty() }
        return out.trimEnd('\n').takeIf { it != "null" }
    }

    override fun putSetting(ns: String, key: String, value: String?): String {
        validate(ns, key)
        val (code, out) = if (value == null) exec(SETTINGS, "delete", ns, key)
        else exec(SETTINGS, "put", ns, key, value)
        if (code != 0 || "SecurityException" in out) {
            return if ("SecurityException" in out || "Permission" in out)
                "系统拒绝写入设置，请在开发者选项里打开“USB 调试（安全设置）”"
            else "写入设置失败：" + out.trim().take(160)
        }
        return if (getSetting(ns, key) == value) "" else "写入后读回的值不一致"
    }

    override fun snapshotSettings() {
        before = readAll()
    }

    override fun diffSettings(): Array<String> {
        val old = checkNotNull(before) { "还没有记录初始状态" }
        val now = readAll()
        return SettingsDiff.NAMESPACES
            .flatMap { SettingsDiff.diff(it, old.getValue(it), now.getValue(it)) }
            .map { it.encode() }
            .toTypedArray()
    }

    private fun readAll() = SettingsDiff.NAMESPACES.associateWith { ns ->
        val (code, out) = exec(SETTINGS, "list", ns)
        check(code == 0) { "读取 $ns 设置失败" }
        SettingsDiff.parse(out)
    }

    private fun validate(ns: String, key: String) {
        require(ns in SettingsDiff.NAMESPACES && SettingsDiff.KEY.matches(key)) { "非法的设置键" }
    }

    // ---- miui.util.IMiCharge：安全中心自己用的框架类，由系统适配各版本的 HAL ----

    private fun hal(): Any = Class.forName("miui.util.IMiCharge").getMethod("getInstance").invoke(null)
        ?: error("getInstance 返回空")

    override fun halRead(): String = attempt {
        val h = hal()
        val v = h.javaClass.getMethod("getMiChargePath", String::class.java).invoke(h, SMART_CHG)
        if ((v as? String).isNullOrBlank()) "读不到当前值，当前身份多半没有权限" else "可用，当前值 $v"
    }

    override fun halWrite(value: String): String {
        require(SMART_VALUE.matches(value)) { "非法的 smart_chg 值" }
        return attempt {
            val h = hal()
            val m = h.javaClass.getMethod("setMiChargePath", String::class.java, String::class.java)
            when (val r = m.invoke(h, SMART_CHG, value)) {
                true, 0, null, Unit -> ""
                else -> "充电服务拒绝了请求（返回 $r），shell 身份可能没有权限"
            }
        }
    }

    // ---- 内核节点：仅当 Shizuku 以 root 启动时可写 ----

    /** 不同平台（高通 / 天玑 / 玄戒）把 smart_chg 放在不同目录，固定路径找不到时再搜一层。 */
    private val smartNodePath: String? by lazy {
        SMART_NODES.firstOrNull { File(it).exists() }
            ?: File("/sys/devices/platform").listFiles()
                ?.map { File(it, SMART_CHG) }?.firstOrNull { it.exists() }?.path
    }

    override fun smartNode(): String? = smartNodePath

    override fun mcaNode(): String? = MCA_NODES.firstOrNull { File(it).exists() }

    override fun canWrite(node: String): Boolean =
        (node == smartNodePath || node in MCA_NODES) && File(node).canWrite()

    override fun writeSmartNode(value: String): String {
        require(value == "0" || SMART_VALUE.matches(value)) { "非法的 smart_chg 值" }
        return write(smartNode(), value)
    }

    override fun setMcaBypass(on: Boolean): String {
        if (on) mcaEngaged = true
        val err = write(mcaNode(), "$MCA_CLIENT all ${if (on) 0 else 1}")
        if (!on && err.isEmpty()) mcaEngaged = false
        return err
    }

    private fun releaseMca() {
        if (mcaEngaged) setMcaBypass(false)
    }

    // ---- 官方旁路的触发条件 ----

    override fun scene(): Int = runCatching { File(SCENE_NODE).readText().trim().toInt() }.getOrDefault(-1)

    @Synchronized
    override fun fakeLevel(level: Int): String {
        require(level in 20..60) { "非法的电量" } // 绝不能是 0，系统会关机
        lease?.cancel(false)
        if (!faked) {
            faked = true
            val (code, out) = exec(CMD, "battery", "set", "level", level.toString())
            if (code != 0 || "Exception" in out) {
                resetLevel()
                return "系统拒绝修改显示电量：" + out.trim().take(120)
            }
        }
        lease = timer.schedule({ resetLevel() }, LEASE_S, TimeUnit.SECONDS)
        return ""
    }

    @Synchronized
    override fun resetLevel(): String {
        lease?.cancel(false)
        val (code, out) = exec(CMD, "battery", "reset")
        if (code != 0) return "恢复真实电量失败：" + out.trim().take(120)
        faked = false
        return ""
    }

    private fun write(node: String?, value: String): String {
        if (node == null) return "此机型没有该节点"
        return attempt {
            File(node).writeText("$value\n")
            ""
        }
    }

    private inline fun attempt(block: () -> String): String = try {
        block()
    } catch (e: Throwable) { // 反射厂商类可能抛出 LinkageError
        val c = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
        "${c.javaClass.simpleName}：${c.message.orEmpty().take(160)}"
    }

    private fun exec(vararg argv: String): Pair<Int, String> {
        val p = ProcessBuilder(*argv).redirectErrorStream(true).start()
        p.outputStream.close()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        if (!p.waitFor(5, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            return -1 to "命令超时"
        }
        return p.exitValue() to out
    }

    companion object {
        const val PROP_OS = "ro.mi.os.version.code"
        const val PROP_SMART = "persist.vendor.smartchg"
        const val PROP_SIDE_ROAD = "persist.vendor.smart.bypass.plus"
        private val PROPS = setOf(PROP_OS, PROP_SMART, PROP_SIDE_ROAD)

        private const val SETTINGS = "/system/bin/settings"
        private const val CMD = "/system/bin/cmd"
        private const val SCENE_NODE = "/sys/class/thermal/thermal_message/sconfig"
        private const val LEASE_S = 35L // 应用每 10 秒续一次
        private const val SMART_CHG = "smart_chg"
        private const val MCA_CLIENT = "bypass"
        private val SMART_VALUE = Regex("0x[0-9a-f]{1,6}")
        private val SMART_NODES = listOf(
            "/sys/class/xm_power/charger/smart_charge/smart_chg",
            "/sys/class/qcom-battery/smart_chg",
            "/sys/class/power_supply/battery/smart_chg",
            "/sys/devices/platform/smart_charge/smart_chg",
        )
        private val MCA_NODES = listOf(
            "/sys/class/xm_power/charger/charge_interface/charge_enable",
            "/sys/devices/platform/soc/soc:mca_charge_interface/charge_enable",
            "/sys/devices/platform/mca_charge_interface/charge_enable",
        )
    }
}
