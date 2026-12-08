package com.muimex11.official

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Private DNS writes, layered by the identity that actually holds
 * `WRITE_SECURE_SETTINGS`:
 *
 * 1. **Direct** — this process, when the APK is platform/testkey-signed (or
 *    the permission was granted via `pm grant`). Zero shell involved.
 * 2. **Shizuku UserService** — the privileged server process writes through
 *    the Settings API itself (see [PrivateDnsService]).
 * 3. **Legacy shell** — `settings put` via `sh -c`, kept for devices where
 *    the subprocess identity does carry the permission.
 *
 * Every path is verified by read-back before it counts as success; failures
 * from each attempted path are concatenated into one copyable diagnostic.
 *
 * Note the shell path alone was the bug: `SettingsProvider` checks the
 * *calling* process (`checkCallingOrSelfPermission`), and a `settings`
 * grandchild spawned through Shizuku does not reliably present the shell
 * identity — it exits 255 with a SecurityException even though Shizuku
 * itself is fully privileged.
 */
internal object PrivateDnsHelper {

    data class Result(val ok: Boolean, val error: String = "")

    // Settings.Global.PRIVATE_DNS_* are @hide; use the wire names directly.
    private const val KEY_MODE = "private_dns_mode"
    private const val KEY_SPECIFIER = "private_dns_specifier"
    private const val MODE_HOSTNAME = "hostname"
    private const val MODE_DEFAULT = "default"

    fun hasDirectPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    fun isValidHost(host: String?): Boolean {
        if (host == null || host.length !in 1..253) return false
        if (host.any { it == ' ' || it == '\'' || it == '"' || it == ';' || it == '&' || it == '|' || it == '$' || it == '`' || it == '\\' }) return false
        if (host.length == 1) return host[0].isLetterOrDigit()
        return Regex("^[A-Za-z0-9][A-Za-z0-9.-]*[A-Za-z0-9]$").matches(host)
    }

    fun buildShellApplyCmd(host: String): String =
        "settings put global $KEY_MODE $MODE_HOSTNAME && settings put global $KEY_SPECIFIER $host"

    fun buildShellClearCmd(): String =
        "settings put global $KEY_MODE $MODE_DEFAULT && settings delete global $KEY_SPECIFIER"

    /** Current mode, read directly when possible, else over Shizuku. "" if unknown. */
    fun currentMode(context: Context): String {
        try {
            val mode = Settings.Global.getString(context.contentResolver, KEY_MODE)
            if (!mode.isNullOrBlank() && mode != "null") return mode.trim()
        } catch (_: Exception) {
            // Fall through to the shell read below.
        }
        return if (ShizukuRunner.isReady()) {
            ShizukuRunner.query("settings get global $KEY_MODE").trim().removeSuffix("null")
        } else {
            ""
        }
    }

    fun applyHost(context: Context, host: String): Result {
        if (!isValidHost(host)) return Result(false, "Invalid DNS hostname: $host")
        val errors = StringBuilder()

        if (hasDirectPermission(context)) {
            val directError = directWrite(context, host)
            if (directError == null) return Result(true)
            errors.append("direct: ").append(directError).append('\n')
        }

        if (ShizukuRunner.isReady()) {
            when (val svc = PrivateDnsBridge.withService(context) { it.applyPrivateDns(host) }) {
                "" -> return Result(true)
                null -> errors.append("service: unavailable\n")
                else -> errors.append("service: ").append(svc).append('\n')
            }
            val shell = ShizukuRunner.exec(buildShellApplyCmd(host))
            if (shell.ok && verifyOverShell(host)) return Result(true)
            errors.append("shell: ").append(shell.merged.ifBlank { "exit ${shell.code}" })
        } else if (errors.isEmpty()) {
            errors.append("Shizuku is not running and this install lacks WRITE_SECURE_SETTINGS")
        }
        return Result(false, errors.toString().trim())
    }

    fun clear(context: Context): Result {
        val errors = StringBuilder()

        if (hasDirectPermission(context)) {
            val directError = directClear(context)
            if (directError == null) return Result(true)
            errors.append("direct: ").append(directError).append('\n')
        }

        if (ShizukuRunner.isReady()) {
            when (val svc = PrivateDnsBridge.withService(context) { it.clearPrivateDns() }) {
                "" -> return Result(true)
                null -> errors.append("service: unavailable\n")
                else -> errors.append("service: ").append(svc).append('\n')
            }
            val shell = ShizukuRunner.exec(buildShellClearCmd())
            if (shell.ok && currentMode(context) != MODE_HOSTNAME) return Result(true)
            errors.append("shell: ").append(shell.merged.ifBlank { "exit ${shell.code}" })
        } else if (errors.isEmpty()) {
            errors.append("Shizuku is not running and this install lacks WRITE_SECURE_SETTINGS")
        }
        return Result(false, errors.toString().trim())
    }

    /** @return null on verified success, else the failure detail. */
    private fun directWrite(context: Context, host: String): String? {
        if (!hasDirectPermission(context)) return "WRITE_SECURE_SETTINGS not granted to this install"
        return try {
            val cr = context.contentResolver
            Settings.Global.putString(cr, KEY_SPECIFIER, host)
            Settings.Global.putString(cr, KEY_MODE, MODE_HOSTNAME)
            val mode = Settings.Global.getString(cr, KEY_MODE)
            val spec = Settings.Global.getString(cr, KEY_SPECIFIER)
            if (mode == MODE_HOSTNAME && spec.equals(host, ignoreCase = true)) {
                null
            } else {
                "read-back mismatch: mode=$mode specifier=$spec"
            }
        } catch (e: Exception) {
            e.toString()
        }
    }

    /** @return null on verified success, else the failure detail. */
    private fun directClear(context: Context): String? {
        if (!hasDirectPermission(context)) return "WRITE_SECURE_SETTINGS not granted to this install"
        return try {
            val cr = context.contentResolver
            Settings.Global.putString(cr, KEY_MODE, MODE_DEFAULT)
            Settings.Global.putString(cr, KEY_SPECIFIER, null)
            val mode = Settings.Global.getString(cr, KEY_MODE)
            if (mode != MODE_HOSTNAME) null else "read-back mismatch: mode still hostname after clear"
        } catch (e: Exception) {
            e.toString()
        }
    }

    private fun verifyOverShell(host: String): Boolean {
        val mode = ShizukuRunner.query("settings get global $KEY_MODE").trim()
        if (mode != MODE_HOSTNAME) return false
        val spec = ShizukuRunner.query("settings get global $KEY_SPECIFIER").trim()
        return spec.equals(host, ignoreCase = true)
    }
}

/** Minimal bind-once bridge to [PrivateDnsService], mirroring DexHzBridge. */
private object PrivateDnsBridge {
    @Volatile private var service: IPrivateDnsService? = null
    @Volatile private var bound = false
    @Volatile private var userServiceArgs: Shizuku.UserServiceArgs? = null
    private val pending = java.util.concurrent.CopyOnWriteArrayList<(IPrivateDnsService?) -> Unit>()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!bound) return
            val s = IPrivateDnsService.Stub.asInterface(binder)
            service = s
            pending.forEach { it(s) }
            pending.clear()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
            bound = false
            pending.forEach { it(null) }
            pending.clear()
        }
    }

    private fun args(context: Context): Shizuku.UserServiceArgs {
        userServiceArgs?.let { return it }
        val app = context.applicationContext
        val versionCode = try {
            val pi = app.packageManager.getPackageInfo(app.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode.toInt()
            else @Suppress("DEPRECATION") pi.versionCode
        } catch (_: Exception) {
            1
        }
        return Shizuku.UserServiceArgs(ComponentName(app, PrivateDnsService::class.java))
            .processNameSuffix("privdns")
            .tag("muimex-privdns")
            .version(versionCode)
            .daemon(true)
            .also { userServiceArgs = it }
    }

    private fun ensureConnected(context: Context, onReady: (IPrivateDnsService?) -> Unit) {
        val current = service
        if (current != null && current.asBinder().isBinderAlive) {
            onReady(current)
            return
        }
        if (!ShizukuRunner.isReady()) {
            onReady(null)
            return
        }
        pending.add(onReady)
        if (bound) return
        bound = true
        try {
            Shizuku.bindUserService(args(context), connection)
        } catch (_: Exception) {
            bound = false
            service = null
            pending.forEach { it(null) }
            pending.clear()
        }
    }

    /**
     * @return the block's result ("" = success, other = service error text),
     *         or null when the user service could not be reached at all.
     */
    fun withService(context: Context, block: (IPrivateDnsService) -> String): String? {
        val live = service?.takeIf { it.asBinder().isBinderAlive }
        if (live != null) {
            return try {
                block(live)
            } catch (e: Exception) {
                "service call failed: ${e.message ?: e}"
            }
        }
        if (!ShizukuRunner.isReady()) return null
        val latch = CountDownLatch(1)
        var resolved: IPrivateDnsService? = null
        ensureConnected(context) { svc ->
            resolved = svc
            latch.countDown()
        }
        latch.await(6, TimeUnit.SECONDS)
        val svc = resolved ?: return null
        return try {
            block(svc)
        } catch (e: Exception) {
            "service call failed: ${e.message ?: e}"
        }
    }
}

/**
 * Activity-side runner with the same UX as runAdbCommand (success toast +
 * copyable error sheet), but routed through [PrivateDnsHelper]'s layered
 * writes. Shizuku is only required when the direct permission is absent.
 */
internal fun MainActivity.runPrivateDnsCommand(
    commandDesc: String,
    successMessage: String,
    action: (Context) -> PrivateDnsHelper.Result,
    onSuccess: () -> Unit = {}
) {
    if (!PrivateDnsHelper.hasDirectPermission(this) && !hasShizukuPermission()) return
    lifecycleScope.launch(Dispatchers.IO) {
        val result = action(this@runPrivateDnsCommand)
        withContext(Dispatchers.Main) {
            if (isFinishing || isDestroyed) return@withContext
            if (result.ok) {
                UiToast.success(this@runPrivateDnsCommand, successMessage, Toast.LENGTH_SHORT).show()
                onSuccess()
            } else {
                showCommandErrorSheet(
                    getString(R.string.dlg_cmd_failed_title),
                    commandDesc,
                    ShellResult(-1, "", result.error)
                ) {
                    runPrivateDnsCommand(commandDesc, successMessage, action, onSuccess)
                }
            }
        }
    }
}

internal fun MainActivity.applyPrivateDns(host: String, successMessage: String, onSuccess: () -> Unit = {}) {
    runPrivateDnsCommand(PrivateDnsHelper.buildShellApplyCmd(host), successMessage,
        { PrivateDnsHelper.applyHost(it, host) }, onSuccess)
}

internal fun MainActivity.clearPrivateDns(successMessage: String, onSuccess: () -> Unit = {}) {
    runPrivateDnsCommand(PrivateDnsHelper.buildShellClearCmd(), successMessage,
        { PrivateDnsHelper.clear(it) }, onSuccess)
}
