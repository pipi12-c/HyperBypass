package dev.bypass.hyper

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/** 旁路期间常驻：拔电、低电量时恢复充电，并定期复查电流。 */
class BypassService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val onStatus: () -> Unit = {
        val p = Bypass.status.phase
        if (p == Phase.OFF || p == Phase.FAILED) stopSelf()
        else getSystemService(NotificationManager::class.java).notify(ID, notification())
    }
    private val ticker = object : Runnable {
        override fun run() {
            Bypass.tick(this@BypassService)
            handler.postDelayed(this, TICK_MS)
        }
    }
    // 协议重新协商时会短暂报告“已拔出”，隔几秒再确认
    private val confirmUnplugged = Runnable {
        if (!Battery.read(this).plugged && Bypass.status.engaged && Store(this).restoreOnUnplug) {
            Bypass.disable(this, "充电器已拔出，旁路已关闭")
        }
    }
    private val battery = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val b = Battery.read(c)
            handler.removeCallbacks(confirmUnplugged)
            if (!b.plugged) handler.postDelayed(confirmUnplugged, UNPLUG_CONFIRM_MS)
            else if (b.level <= Planner.RELEASE_LEVEL && Bypass.status.engaged) {
                Bypass.disable(this@BypassService, "电量过低，已恢复充电")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW),
        )
        Bypass.listeners += onStatus
        registerReceiver(battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        handler.postDelayed(ticker, TICK_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, ID, notification(), type)
        if (intent?.action == ACTION_STOP) Bypass.disable(this) else Bypass.enable(this)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        Bypass.listeners -= onStatus
        unregisterReceiver(battery)
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, BypassService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_bypass)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(Bypass.status.message)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, getString(R.string.restore), stop)
            .build()
    }

    companion object {
        private const val CHANNEL = "bypass"
        private const val ID = 1
        private const val TICK_MS = 10_000L
        private const val UNPLUG_CONFIRM_MS = 4_000L
        private const val ACTION_STOP = "dev.bypass.hyper.STOP"

        fun start(ctx: Context) = ctx.startForegroundService(Intent(ctx, BypassService::class.java))
    }
}
