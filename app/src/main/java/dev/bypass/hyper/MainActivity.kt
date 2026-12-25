package dev.bypass.hyper

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.bypass.hyper.databinding.ActivityMainBinding
import rikka.shizuku.Shizuku
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var ui: ActivityMainBinding
    private lateinit var store: Store
    private val handler = Handler(Looper.getMainLooper())
    private var capturing = false

    private val render: () -> Unit = { renderStatus() }
    private val refresh = object : Runnable {
        override fun run() {
            renderBattery()
            handler.postDelayed(this, 1000)
        }
    }
    private val onBinder = Shizuku.OnBinderReceivedListener { renderAccess() }
    private val onBinderDead = Shizuku.OnBinderDeadListener { renderAccess() }
    private val onPermission = Shizuku.OnRequestPermissionResultListener { _, _ -> renderAccess() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        ui = ActivityMainBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ViewCompat.setOnApplyWindowInsetsListener(ui.content) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val pad = resources.getDimensionPixelSize(R.dimen.page)
            v.updatePadding(left = pad + b.left, top = pad + b.top, right = pad + b.right, bottom = pad + b.bottom)
            insets
        }

        ui.toggle.setOnClickListener {
            if (Bypass.status.engaged) Bypass.disable(this) else BypassService.start(this)
        }
        ui.accessButton.setOnClickListener { fixAccess() }

        ui.immediate.isChecked = store.immediate
        ui.immediate.setOnCheckedChangeListener { _, on -> store.immediate = on; renderTarget() }
        ui.target.value = store.target.toFloat()
        ui.target.addOnChangeListener { _, v, _ -> store.target = v.toInt(); renderTarget() }
        ui.restoreOnUnplug.isChecked = store.restoreOnUnplug
        ui.restoreOnUnplug.setOnCheckedChangeListener { _, on -> store.restoreOnUnplug = on }

        ui.allowFake.isChecked = store.allowFake
        ui.allowFake.setOnClickListener { askFake() }
        ui.gameTurbo.setOnClickListener {
            runCatching { startActivity(Intent("com.miui.gamebooster.action.ACCESS_MAINACTIVITY")) }
                .onFailure { toast(getString(R.string.game_turbo_missing)) }
        }

        ui.probe.setOnClickListener { probe() }
        ui.capture.setOnClickListener { capture() }
        ui.clearCustom.setOnClickListener { store.custom = null; renderCustom() }

        Shizuku.addBinderReceivedListenerSticky(onBinder)
        Shizuku.addBinderDeadListener(onBinderDead)
        Shizuku.addRequestPermissionResultListener(onPermission)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    override fun onStart() {
        super.onStart()
        Bypass.listeners += render
        Bypass.recover(this)
        renderAccess()
        renderStatus()
        renderTarget()
        renderCustom()
        refresh.run()
    }

    override fun onStop() {
        Bypass.listeners -= render
        handler.removeCallbacks(refresh)
        super.onStop()
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(onBinder)
        Shizuku.removeBinderDeadListener(onBinderDead)
        Shizuku.removeRequestPermissionResultListener(onPermission)
        super.onDestroy()
    }

    // ---- 显示 ----

    private fun renderStatus() {
        val s = Bypass.status
        ui.phase.setText(s.phase.label)
        ui.message.text = s.message
        ui.message.isVisible = s.message != getString(s.phase.label)
        ui.detail.text = s.detail
        ui.detail.isVisible = s.detail.isNotEmpty()
        ui.toggle.setText(if (s.engaged) R.string.restore else R.string.enable)
        ui.toggle.isEnabled = s.phase != Phase.WORKING && Bypass.access() == Bypass.Access.READY
        val editable = !s.engaged && s.phase != Phase.WORKING
        ui.immediate.isEnabled = editable
        ui.target.isEnabled = editable && !store.immediate
        ui.clearCustom.isEnabled = editable
        ui.capture.isEnabled = editable || capturing
    }

    private fun renderBattery() {
        val b = Battery.read(this)
        val raw = Battery.current(this)
        if (raw != null && abs(raw) >= CurrentJudge.MICROAMP_PROOF) store.microampProven = true
        val current = when {
            raw == null -> getString(R.string.current_unknown)
            store.microampProven -> getString(R.string.current_ma, abs(raw) / 1000)
            else -> getString(R.string.current_raw, abs(raw))
        }
        ui.battery.text = getString(
            R.string.battery_line, b.level, getString(if (b.plugged) R.string.plugged else R.string.unplugged),
            current, b.tempC, b.volts,
        )
    }

    private fun renderAccess() {
        val a = Bypass.access()
        ui.accessCard.isVisible = a != Bypass.Access.READY
        ui.accessText.setText(
            if (a == Bypass.Access.NOT_RUNNING) R.string.shizuku_not_running else R.string.shizuku_no_permission,
        )
        ui.accessButton.setText(if (a == Bypass.Access.NOT_RUNNING) R.string.open_shizuku else R.string.grant)
        renderStatus()
    }

    private fun renderTarget() {
        ui.targetLabel.text =
            if (store.immediate) getString(R.string.target_now) else getString(R.string.target_at, store.target)
        renderStatus()
    }

    private fun renderCustom() {
        val c = store.custom
        ui.customRow.isVisible = c != null
        ui.customText.text = c?.let { getString(R.string.custom_in_use, "${it.ns}/${it.key}") }
        ui.capture.setText(if (capturing) R.string.capture_finish else R.string.capture_start)
    }

    // ---- 操作 ----

    private fun fixAccess() {
        if (Bypass.access() == Bypass.Access.NO_PERMISSION) {
            if (Shizuku.shouldShowRequestPermissionRationale()) toast(getString(R.string.grant_manually))
            else Shizuku.requestPermission(1)
            return
        }
        val i = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (i == null) toast(getString(R.string.shizuku_missing)) else startActivity(i)
    }

    /** 假电量会影响整个系统，打开前先讲清楚。 */
    private fun askFake() {
        store.allowFake = false
        if (!ui.allowFake.isChecked) return
        ui.allowFake.isChecked = false
        dialog(getString(R.string.allow_fake), getString(R.string.allow_fake_help))
            .setPositiveButton(R.string.allow_fake_ok) { _, _ ->
                store.allowFake = true
                ui.allowFake.isChecked = true
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun probe() = busy { done ->
        Bypass.run({ Bypass.report(Bypass.probe(applicationContext, it), Battery.read(applicationContext).level) }) { r ->
            done()
            val text = r.getOrElse { it.message ?: getString(R.string.failed) }
            dialog(getString(R.string.probe), text)
                .setNeutralButton(R.string.copy) { _, _ ->
                    getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
                }.show()
        }
    }

    /** 记录设置 → 用户手动拨一次官方开关 → 比较差异，从而找到本机官方旁路开关对应的键。 */
    private fun capture() {
        if (!capturing) {
            busy { done ->
                Bypass.run({ it.snapshotSettings() }) { r ->
                    done()
                    r.onSuccess {
                        capturing = true
                        renderCustom()
                        dialog(getString(R.string.capture_start), getString(R.string.capture_help)).show()
                    }.onFailure { toast(it.message ?: getString(R.string.failed)) }
                }
            }
            return
        }
        busy { done ->
            Bypass.run({ it.diffSettings().mapNotNull(SettingChange::decode) }) { r ->
                done()
                capturing = false
                renderCustom()
                r.onSuccess(::pickChange).onFailure { toast(it.message ?: getString(R.string.failed)) }
            }
        }
    }

    private fun pickChange(all: List<SettingChange>) {
        val list = all.sortedByDescending { it.related }
        if (list.isEmpty()) {
            dialog(getString(R.string.capture_result), getString(R.string.capture_none)).show()
            return
        }
        val none = getString(R.string.value_absent)
        val items = list.map { "${it.ns}/${it.key}\n${it.old ?: none} → ${it.new ?: none}" }.toTypedArray()
        MaterialAlertDialogBuilder(this).setTitle(R.string.capture_result)
            .setItems(items) { _, i ->
                val c = list[i]
                dialog(getString(R.string.capture_confirm), getString(R.string.capture_confirm_text, items[i]))
                    .setPositiveButton(R.string.capture_use) { _, _ ->
                        store.custom = CustomKey(c.ns, c.key, on = c.new, off = c.old)
                        renderCustom()
                    }.setNegativeButton(android.R.string.cancel, null).show()
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun busy(block: (done: () -> Unit) -> Unit) {
        val buttons = listOf<View>(ui.probe, ui.capture)
        buttons.forEach { it.isEnabled = false }
        block { buttons.forEach { it.isEnabled = true } }
    }

    private fun dialog(title: String, text: String) = MaterialAlertDialogBuilder(this)
        .setTitle(title).setMessage(text).setPositiveButton(android.R.string.ok, null)

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
