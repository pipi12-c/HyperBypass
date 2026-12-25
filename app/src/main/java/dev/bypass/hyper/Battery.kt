package dev.bypass.hyper

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

data class Battery(val level: Int, val plugged: Boolean, val tempC: Float, val volts: Float) {
    companion object {
        fun read(ctx: Context): Battery {
            val i = ctx.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: Intent()
            val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            return Battery(
                // 属性直接来自电量计；广播里的电量在“假电量”期间不是真的
                level = property(ctx, BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 1..100 }
                    ?: (i.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale),
                plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0,
                tempC = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f,
                volts = i.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) / 1000f,
            )
        }

        /** 正在放电。不经过广播，所以假电量期间拔线也能发现。 */
        fun discharging(ctx: Context) =
            property(ctx, BatteryManager.BATTERY_PROPERTY_STATUS) == BatteryManager.BATTERY_STATUS_DISCHARGING

        private fun property(ctx: Context, id: Int) =
            ctx.getSystemService(BatteryManager::class.java).getIntProperty(id)

        /** 电池电流原始读数；单位因机型可能是 µA 或 mA，正负方向也不统一。 */
        fun current(ctx: Context): Long? = ctx.getSystemService(BatteryManager::class.java)
            .getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            .takeIf { it != Long.MIN_VALUE }

        fun sample(ctx: Context, count: Int, gapMs: Long): List<Long> = buildList {
            repeat(count) {
                current(ctx)?.let { add(it) }
                Thread.sleep(gapMs)
            }
        }
    }
}
