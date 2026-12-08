package com.muimex11.official

import android.content.pm.PackageManager
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.card.MaterialCardView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

internal fun MainActivity.checkShizukuStatus(fromBinderArrival: Boolean = false) {
    val binderUp = try { Shizuku.pingBinder() } catch (_: Exception) { false }
    if (binderUp) {
        shizukuRecheckScheduled = false
        if (hasShizukuPermission()) {
            updateShizukuBannerUI(true)
            fetchSystemStatuses()
        } else {
            updateShizukuBannerUI(false)
        }
        return
    }
    if (isShizukuInstalled()) {
        // Manager present (possibly hidden via stealth mode) but the binder
        // is not here (yet). Delivery is pushed asynchronously by the server
        // after process start and can lag or be missed for a backgrounded or
        // cached process — that does NOT mean the server is down. Stay open,
        // show offline, and re-check shortly; the binder-received listener
        // also refreshes instantly when delivery lands. (Previously this
        // branch launched the manager and finished Muimex, so a startup race
        // made it look like "Shizuku is not running" while it actually was,
        // and every later command kept failing on the stale offline state.)
        updateShizukuBannerUI(false)
        if (!fromBinderArrival) scheduleShizukuRechecks()
    } else {
        updateShizukuBannerUI(false)
        showShizukuRequiredDialog()
    }
}

private fun MainActivity.scheduleShizukuRechecks() {
    if (shizukuRecheckScheduled) return
    shizukuRecheckScheduled = true
    val root = findViewById<android.view.View>(android.R.id.content) ?: return
    for (delayMs in longArrayOf(1_500L, 4_000L)) {
        root.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            if (ShizukuRunner.isReady()) {
                checkShizukuStatus(fromBinderArrival = true)
            }
        }, delayMs)
    }
}

internal fun MainActivity.hasShizukuPermission(): Boolean {
    if (!Shizuku.pingBinder()) {
        UiToast.error(this, getString(R.string.toast_shizuku_not_running), Toast.LENGTH_SHORT).show()
        return false
    }
    return if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
        true
    } else {
        if (Shizuku.shouldShowRequestPermissionRationale()) {
            UiToast.info(this, getString(R.string.toast_open_shizuku), Toast.LENGTH_LONG).show()
        } else {
            Shizuku.requestPermission(SHIZUKU_REQUEST_CODE)
        }
        false
    }
}

internal fun MainActivity.isShizukuInstalled(): Boolean =
    ShizukuMgr.installed(this) != null

internal fun MainActivity.launchShizukuApp() {
    try {
        ShizukuMgr.launchIntent(this)?.let { startActivity(it); finishAffinity(); return }
    } catch (e: Exception) { logQuietly("ShizukuShell", e) }
    val intent = ShizukuMgr.installed(this)?.let { pkg -> packageManager.getLaunchIntentForPackage(pkg) }
    if (intent != null) {
        startActivity(intent)
        finishAffinity()
    } else {
        UiToast.error(this, getString(R.string.toast_shizuku_launch_fail), Toast.LENGTH_SHORT).show()
        finishAffinity()
    }
}

internal fun MainActivity.runAdbCommandWithResult(command: String): String {
    return ShizukuRunner.query(command)
}

internal fun MainActivity.runShell(cmd: String): ShellResult =
    ShizukuRunner.exec(cmd)

internal fun MainActivity.runAdbCommand(command: String, successMessage: String, onSuccess: () -> Unit = {}) {
    if (!hasShizukuPermission()) return

    lifecycleScope.launch(Dispatchers.IO) {
        val res = ShizukuRunner.exec(command)
        withContext(Dispatchers.Main) {
            if (isFinishing || isDestroyed) return@withContext
            if (res.ok) {
                UiToast.success(this@runAdbCommand, successMessage, Toast.LENGTH_SHORT).show()
                onSuccess()
            } else {
                // Full copyable output — truncated toasts hid ROM-specific
                // failures (e.g. Realme blocking pointer_speed).
                showCommandErrorSheet(
                    getString(R.string.dlg_cmd_failed_title), command, res
                ) {
                    runAdbCommand(command, successMessage, onSuccess)
                }
            }
        }
    }
}

internal fun MainActivity.showShizukuRequiredDialog() {
    if (isFinishing || isDestroyed) return
    Sheet(this)
        .icon(R.drawable.ic_download)
        .title(getString(R.string.dlg_shizuku_required))
        .message(getString(R.string.dlg_shizuku_required_msg))
        .cancelable(false)
        .button(getString(R.string.btn_exit), SheetStyle.TONAL) { finishAffinity() }
        .button(getString(R.string.btn_download), SheetStyle.PRIMARY) { downloadShizukuApk() }
        .show()
}

internal fun MainActivity.downloadShizukuApk() {
    downloadAndInstall(
        getString(R.string.dl_shizuku),
        AppConfig.SHIZUKU_APK_URL,
        "shizuku-v13.6.0.apk",
        finishAfterInstall = true,
        verifyPin = false // Shizuku is signed by Rikka's key, not ours
    )
}

internal fun MainActivity.updateShizukuBannerUI(isConnected: Boolean) {
    val cardShizuku = findViewById<MaterialCardView>(R.id.cardShizukuStatus)
    val tvShizuku = findViewById<TextView>(R.id.tvShizukuStatus)

    val dotColor = ContextCompat.getColor(this, if (isConnected) R.color.fps_good else R.color.fps_bad)
    tvShizuku.text = if (isConnected) "Shizuku" else getString(R.string.shizuku_offline)
    tvShizuku.setTextColor(ContextCompat.getColor(this, R.color.white))
    cardShizuku.setCardBackgroundColor(
        ContextCompat.getColor(this, if (isConnected) R.color.gs_tile_on_bg else R.color.gs_tile_off_bg)
    )
    cardShizuku.strokeColor = dotColor
    cardShizuku.strokeWidth = dp(2)

    AppCompatResources.getDrawable(this, R.drawable.ic_status_dot)?.let { d ->
        val dot = DrawableCompat.wrap(d.mutate())
        DrawableCompat.setTint(dot, dotColor)
        tvShizuku.setCompoundDrawablesRelativeWithIntrinsicBounds(dot, null, null, null)
    }

    cardShizuku.setOnClickListener {
        if (isConnected) {
            UiToast.success(this, getString(R.string.toast_shizuku_ok), Toast.LENGTH_SHORT).show()
        } else {
            // Explicit tap on the offline banner: open the manager so the
            // user can (re)start the service. Automatic paths never do this.
            launchShizukuApp()
        }
    }
}
