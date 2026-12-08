package com.muimex11.official

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {


    internal val SHIZUKU_REQUEST_CODE = 100
    internal var pendingApk: File? = null

    internal var isCrosshairEnabled = false
    internal var isMonitorEnabled = false
    internal var isAutoClickEnabled = false
    internal var isGameSpaceEnabled = false
    internal var screenScheduleReceiver: android.content.BroadcastReceiver? = null

    internal var onScriptPicked: ((Uri?) -> Unit)? = null
    internal val scriptPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val cb = onScriptPicked
        onScriptPicked = null
        cb?.invoke(uri)
    }

    internal var onNotifPermResult: ((Boolean) -> Unit)? = null
    internal val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val cb = onNotifPermResult
            onNotifPermResult = null
            cb?.invoke(granted)
        }

    internal var shizukuRecheckScheduled = false

    /**
     * Binder delivery is pushed asynchronously by the Shizuku server after
     * this process starts; without these listeners a delivery that lands
     * after the startup check (or after returning from starting Shizuku)
     * never refreshed the UI, leaving a stale "Shizuku offline" banner and
     * failing-looking commands until the process restarted.
     */
    internal val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        lifecycleScope.launch(Dispatchers.Main) {
            if (!isFinishing && !isDestroyed) checkShizukuStatus(fromBinderArrival = true)
        }
    }

    internal val binderDeadListener = Shizuku.OnBinderDeadListener {
        lifecycleScope.launch(Dispatchers.Main) {
            if (!isFinishing && !isDestroyed) updateShizukuBannerUI(false)
        }
    }

    internal val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_REQUEST_CODE) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                UiToast.success(this, getString(R.string.toast_shizuku_granted), Toast.LENGTH_SHORT).show()
                updateShizukuBannerUI(true)
                fetchSystemStatuses()
            } else {
                updateShizukuBannerUI(false)
                UiToast.error(this, getString(R.string.toast_shizuku_denied), Toast.LENGTH_LONG).show()
            }
        }
    }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        // If the previous run crashed, show the saved report now — even a
        // startup crash lands here on the next launch.
        try {
            CrashReporter.pendingReport(this)?.let { showCrashReportSheet(it) }
        } catch (e: Exception) { logQuietly("MainActivity", e) }

        val isNightMode = setupWindowAppearance()
        setupThemeToggle(isNightMode)

        verifyAppSignature()
        // Update check hits the network: run it after the first frame so a
        // slow connection never delays startup.
        findViewById<android.view.View>(android.R.id.content).post { checkForUpdates() }
        updateDeviceInfo()

        Shizuku.addRequestPermissionResultListener(permissionListener)
        Shizuku.addBinderReceivedListener(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        checkShizukuStatus()
        DexHzBridge.restoreIfWanted(this)
        setupClickListeners()
        setupFilterChips()
        setupViewToggle()
        syncTweakCardColors()
        setupOnboardingIfNeeded()
        setupBottomBarScrollBehavior()
        setupStatusStyling()
        refreshFreezeStatus()
        syncScreenSchedule()

        isGameSpaceEnabled = getSharedPreferences(Prefs.MAIN, MODE_PRIVATE)
            .getBoolean(Prefs.KEY_GAMESPACE_ENABLED, false)
        if (isGameSpaceEnabled && Settings.canDrawOverlays(this)) {
            startService(Intent(this, GameSpaceService::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        // Returning from starting (or restarting) Shizuku in the manager:
        // re-check instead of trusting the state captured at onCreate.
        if (!ShizukuRunner.isReady()) checkShizukuStatus()
        updateDeviceInfo()
        refreshFreezeStatus()
        syncScreenSchedule()

        // Sync Game Space state — the service may have been closed from its
        // own floating panel since the last tap here.
        isGameSpaceEnabled = GameSpaceService.isRunning
        findViewById<TextView>(R.id.tvStatusGameSpace).text = getString(
            if (GameSpaceService.isRunning) R.string.status_enabled else R.string.status_disabled
        )

        val apk = pendingApk
        if (apk != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && packageManager.canRequestPackageInstalls()) {
            pendingApk = null
            installApk(apk, false)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopScreenSchedule()
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
    }


    private fun setupWindowAppearance(): Boolean {
        val isNightMode = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNightMode
            isAppearanceLightNavigationBars = !isNightMode
        }

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }
        return isNightMode
    }

    private fun setupThemeToggle(isNightMode: Boolean) {
        val prefs = getSharedPreferences(Prefs.THEME, Context.MODE_PRIVATE)
        val btnThemeToggle = findViewById<ImageView>(R.id.btnThemeToggle)

        fun syncIcon(night: Boolean) {
            btnThemeToggle.setImageResource(
                if (night) R.drawable.ic_light_mode else R.drawable.ic_dark_mode
            )
        }
        syncIcon(isNightMode)

        btnThemeToggle.setOnClickListener {
            val curNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val nextNight = !curNight
            prefs.edit().putBoolean(Prefs.KEY_DARK_MODE, nextNight).apply()
            AppCompatDelegate.setDefaultNightMode(
                if (nextNight) AppCompatDelegate.MODE_NIGHT_YES
                else AppCompatDelegate.MODE_NIGHT_NO
            )
            // Icon syncs after recreate; update optimistically for instant feedback.
            syncIcon(nextNight)
        }
    }
}
