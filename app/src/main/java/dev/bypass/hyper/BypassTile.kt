package dev.bypass.hyper

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

class BypassTile : TileService() {
    private val onStatus: () -> Unit = { render() }

    override fun onStartListening() {
        Bypass.recover(this)
        Bypass.listeners += onStatus
        render()
    }

    override fun onStopListening() {
        Bypass.listeners -= onStatus
    }

    override fun onClick() {
        when {
            Bypass.status.phase == Phase.WORKING -> Unit
            Bypass.status.engaged -> Bypass.disable(this)
            Bypass.access() != Bypass.Access.READY -> openApp()
            // 系统可能不允许从后台启动前台服务，此时转到应用里操作
            else -> runCatching { BypassService.start(this) }.onFailure { openApp() }
        }
    }

    private fun openApp() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 2, i, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(i)
        }
    }

    private fun render() {
        val t = qsTile ?: return
        val s = Bypass.status
        t.state = if (s.engaged || s.phase == Phase.WORKING) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.subtitle = getString(s.phase.label)
        t.updateTile()
    }
}

val Phase.label: Int
    get() = when (this) {
        Phase.OFF -> R.string.phase_off
        Phase.WORKING -> R.string.phase_working
        Phase.ARMED -> R.string.phase_armed
        Phase.ACTIVE -> R.string.phase_active
        Phase.LIMITED -> R.string.phase_limited
        Phase.UNVERIFIED -> R.string.phase_unverified
        Phase.FAILED -> R.string.phase_failed
    }
