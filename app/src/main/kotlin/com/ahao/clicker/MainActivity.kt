package com.ahao.clicker

import android.app.AlertDialog
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import com.ahao.clicker.databinding.ActivityMainBinding
import com.ahao.clicker.time.TimeSyncPanel
import com.ahao.clicker.time.TimeIntervalPanel
import com.ahao.clicker.time.TimeSettingsController

class MainActivity : ComponentActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var timePanel: TimeSyncPanel
    private lateinit var intervalPanel: TimeIntervalPanel
    private var resumed = false
    private val main = Handler(Looper.getMainLooper())
    private val app get() = application as ClickerApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.applySafeInsets()
        val store = SettingsStore(this)
        binding.fieldDiagnosticsSwitch.isChecked = store.fieldDiagnosticsEnabled()
        binding.fieldDiagnosticsSwitch.setOnCheckedChangeListener { _, checked ->
            store.setFieldDiagnosticsEnabled(checked)
            FieldDiagnostics.setEnabled(this, checked)
            updateFieldDiagnostics()
        }
        updateFieldDiagnostics()
        val settings = TimeSettingsController({ ClickService.current?.hasActiveTask == true },
            store::save, app::refreshTimeSources, { app.syncAllTimes(this, it) },
            { app.timeSources.syncSelected(store.source().intervalMillis) })
        timePanel = TimeSyncPanel(binding.timePage, app, settings)
        intervalPanel = TimeIntervalPanel(binding.timeInterval, settings, store.source().intervalMillis)
        savedInstanceState?.getString("timeInterval")?.let(binding.timeInterval.syncInterval::setText)
        binding.tabs.setOnCheckedChangeListener { _, _ -> showTab() }
        binding.tabs.check(savedInstanceState?.getInt("selectedTab", R.id.tab_click) ?: R.id.tab_click)
        showTab()
        binding.showClock.setOnClickListener {
            if (accessibilityReady()) {
                try { ClickService.current?.showTimedOverlay() }
                catch (error: Exception) { Toast.makeText(this, error.message ?: getString(R.string.invalid_settings), Toast.LENGTH_LONG).show() }
            } else openAccessibilitySettings()
        }
        binding.accessibilitySettings.setOnClickListener { openAccessibilitySettings() }
        binding.showRecordingOverlay.setOnClickListener {
            if (accessibilityReady()) {
                try { ClickService.current?.showMultiPointOverlay() }
                catch (error: Exception) { Toast.makeText(this, error.message ?: getString(R.string.invalid_settings), Toast.LENGTH_LONG).show() }
            } else openAccessibilitySettings()
        }
    }

    private fun openAccessibilitySettings() {
        AlertDialog.Builder(this).setTitle(R.string.accessibility_settings)
            .setMessage(R.string.accessibility_disclosure).setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.agree_open) { _, _ -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }.show()
    }
    private fun accessibilityReady(): Boolean {
        if (ClickService.current == null) return false
        val own = ComponentName(this, ClickService::class.java)
        return getSystemService(AccessibilityManager::class.java)
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any { info ->
                val service = info.resolveInfo?.serviceInfo
                service != null && ComponentName(service.packageName, service.name) == own &&
                    info.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES != 0
            }
    }
    private fun updateSetupStatus() {
        val ready = accessibilityReady()
        val color = getColor(if (ready) R.color.status_ready else R.color.status_unavailable)
        fun update(view: TextView, label: Int) {
            val text = getString(label)
            if (view.text != text) view.text = text
            if (view.currentTextColor != color) view.setTextColor(color)
        }
        update(binding.accessibilityStatus, if (ready) R.string.setup_accessibility_ready else R.string.setup_accessibility_unavailable)
        update(binding.overlayStatus, if (ready) R.string.setup_overlay_ready else R.string.setup_overlay_unavailable)
    }
    private val refresh = object : Runnable {
        override fun run() {
            if (!resumed || binding.tabs.checkedRadioButtonId != R.id.tab_click) return
            updateSetupStatus()
            binding.showClock.isEnabled = ClickService.current?.hasActiveTask != true
            intervalPanel.setEditable(ClickService.current?.hasActiveTask != true)
            updateFieldDiagnostics()
            main.postDelayed(this, 500)
        }
    }
    private var shownFieldDiagnostics: FieldDiagnostics.Display? = null

    private fun updateFieldDiagnostics() {
        val display = FieldDiagnostics.display
        if (display == shownFieldDiagnostics) return
        shownFieldDiagnostics = display
        binding.fieldDiagnostics.setText(when (display.status) {
            FieldDiagnostics.Status.OFF -> R.string.field_capture_off
            FieldDiagnostics.Status.STARTING -> R.string.field_capture_starting
            FieldDiagnostics.Status.ACTIVE -> R.string.field_capture_active
            FieldDiagnostics.Status.ERROR -> R.string.field_capture_error
        })
        val usage = display.usage?.takeIf { it.files > 0 || display.status == FieldDiagnostics.Status.ACTIVE }
        binding.fieldCapacity.visibility = if (usage == null) View.GONE else View.VISIBLE
        if (usage != null) {
            binding.fieldCapacity.text = getString(R.string.field_capture_capacity, usage.files, usage.fileLimit,
                formatFieldSize(usage.bytes), usage.fileLimit * usage.segmentLimit / 1_048_576,
                formatFieldSize(usage.currentBytes), usage.segmentLimit / 1_048_576)
        }
        val notice = when {
            usage == null || usage.files == 0 -> null
            usage.remainingSlots == 0 -> R.string.field_capture_capacity_full
            usage.remainingSlots == 1 -> R.string.field_capture_capacity_near
            else -> null
        }
        binding.fieldRetentionWarning.visibility = if (notice == null) View.GONE else View.VISIBLE
        notice?.let(binding.fieldRetentionWarning::setText)
    }

    private fun formatFieldSize(bytes: Long) = when {
        bytes < 1024 -> getString(R.string.field_capture_bytes, bytes)
        bytes < 1_048_576 -> getString(R.string.field_capture_kib, bytes / 1024.0)
        else -> getString(R.string.field_capture_mib, bytes / 1_048_576.0)
    }
    override fun onResume() {
        super.onResume(); resumed = true; app.refreshTimeSources(); showTab()
    }
    private fun showTab() {
        val time = binding.tabs.checkedRadioButtonId == R.id.tab_time
        binding.clickPage.visibility = if (time) View.GONE else View.VISIBLE
        binding.timePage.root.visibility = if (time) View.VISIBLE else View.GONE
        timePanel.setVisible(time && resumed)
        if (time && resumed) app.releaseManualTimes(this)
        intervalPanel.setVisible(!time && resumed)
        main.removeCallbacks(refresh)
        if (resumed && !time) refresh.run()
    }
    override fun onPause() {
        resumed = false; timePanel.setVisible(false)
        intervalPanel.setVisible(false)
        app.releaseManualTimes(this)
        main.removeCallbacks(refresh); super.onPause()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("selectedTab", binding.tabs.checkedRadioButtonId)
        outState.putString("timeInterval", binding.timeInterval.syncInterval.text.toString())
        super.onSaveInstanceState(outState)
    }
}
