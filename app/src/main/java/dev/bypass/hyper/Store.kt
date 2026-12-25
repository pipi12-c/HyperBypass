package dev.bypass.hyper

import android.content.Context
import androidx.core.content.edit

/** 写入前先落盘的“欠账”，应用被杀或重启后据此恢复充电。 */
data class Record(
    val attempt: Attempt,
    val priorProtect: String?,
    val custom: CustomKey?,
    /** 官方开关（旁路 Plus / 游戏慢充）自己那个设置键的原值。 */
    val priorOwn: String? = null,
)

class Store(ctx: Context) {
    private val p = ctx.applicationContext.getSharedPreferences("bypass", Context.MODE_PRIVATE)

    var immediate by flag("immediate", true)
    var restoreOnUnplug by flag("restore_on_unplug", true)
    var microampProven by flag("microamp", false)

    /** 用户允许在电量不够时向系统报一个假电量。 */
    var allowFake by flag("allow_fake", false)

    /** 假电量可能还没撤销。先于修改写入，撤销成功后才清除。 */
    var faked: Boolean
        get() = p.getBoolean("faked", false)
        set(v) = p.edit(commit = true) { putBoolean("faked", v) }

    var target: Int
        get() = p.getInt("target", 80).coerceIn(Planner.MIN_LEVEL, 100)
        set(v) = p.edit { putInt("target", v) }

    var custom: CustomKey?
        get() = CustomKey.decode(p.getString("custom", null))
        set(v) = p.edit { putString("custom", v?.encode()) }

    var record: Record?
        get() {
            val ch = p.getString("rec_channel", null) ?: return null
            val channel = Channel.entries.firstOrNull { it.name == ch } ?: return null
            val mode = SmartMode.entries.firstOrNull { it.name == p.getString("rec_mode", null) }
            return Record(
                Attempt(channel, mode), p.getString("rec_protect", null),
                CustomKey.decode(p.getString("rec_custom", null)), p.getString("rec_own", null),
            )
        }
        // commit：必须先写进磁盘，再去改充电状态
        set(v) = p.edit(commit = true) {
            putString("rec_channel", v?.attempt?.channel?.name)
            putString("rec_mode", v?.attempt?.mode?.name)
            putString("rec_protect", v?.priorProtect)
            putString("rec_custom", v?.custom?.encode())
            putString("rec_own", v?.priorOwn)
        }

    private fun flag(key: String, def: Boolean) = object : kotlin.properties.ReadWriteProperty<Store, Boolean> {
        override fun getValue(thisRef: Store, property: kotlin.reflect.KProperty<*>) = p.getBoolean(key, def)
        override fun setValue(thisRef: Store, property: kotlin.reflect.KProperty<*>, value: Boolean) =
            p.edit { putBoolean(key, value) }
    }
}
