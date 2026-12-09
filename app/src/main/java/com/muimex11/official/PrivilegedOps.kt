package com.muimex11.official

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Permission-gated operations (settings writes, kill-all, force-stop)
 * executed from the Shizuku server process via [PrivilegedOpsBridge], or
 * directly when this install itself holds WRITE_SECURE_SETTINGS.
 *
 * Why: on some ROMs (reported on Samsung One UI) the `settings`/`cmd`
 * grandchild spawned through `sh -c` is denied WRITE_SECURE_SETTINGS /
 * KILL_BACKGROUND_PROCESSES although it runs as uid 2000, while the same
 * checks pass for calls made from the server process itself. See
 * [PrivilegedRouter] for how command strings are routed here.
 */
internal object PrivilegedOps {

    fun putSetting(context: Context, ns: String, key: String, value: String?): String? {
        if (PrivateDnsHelper.hasDirectPermission(context)) {
            return directPut(context, ns, key, value)
        }
        if (!ShizukuRunner.isReady()) return "unavailable"
        return when (val r = PrivilegedOpsBridge.withService(context) { it.putSetting(ns, key, value) }) {
            "" -> null
            null -> "unavailable"
            else -> r
        }
    }

    fun killAll(context: Context): String? {
        if (!ShizukuRunner.isReady()) return "unavailable"
        return when (val r = PrivilegedOpsBridge.withService(context) { it.killAllBackgroundProcesses() }) {
            "" -> null
            null -> "unavailable"
            else -> r
        }
    }

    fun forceStop(context: Context, pkg: String): String? {
        if (!ShizukuRunner.isReady()) return "unavailable"
        return when (val r = PrivilegedOpsBridge.withService(context) { it.forceStopPackage(pkg) }) {
            "" -> null
            null -> "unavailable"
            else -> r
        }
    }

    /** @return null on verified success, else the failure detail. */
    private fun directPut(context: Context, ns: String, key: String, value: String?): String? {
        return try {
            val cr = context.contentResolver
            when (ns) {
                "global" -> Settings.Global.putString(cr, key, value)
                "secure" -> Settings.Secure.putString(cr, key, value)
                "system" -> Settings.System.putString(cr, key, value)
                else -> return "unknown namespace: $ns"
            }
            if (value != null) {
                val back = when (ns) {
                    "global" -> Settings.Global.getString(cr, key)
                    "secure" -> Settings.Secure.getString(cr, key)
                    else -> Settings.System.getString(cr, key)
                }
                if (back != value) return "read-back mismatch: $ns/$key=$back"
            }
            null
        } catch (e: Exception) {
            e.toString()
        }
    }
}

/** Bind-once bridge to [PrivilegedOpsService] (same pattern as PrivateDnsBridge). */
private object PrivilegedOpsBridge {
    @Volatile private var service: IPrivilegedOpsService? = null
    @Volatile private var bound = false
    @Volatile private var userServiceArgs: Shizuku.UserServiceArgs? = null
    private val pending = java.util.concurrent.CopyOnWriteArrayList<(IPrivilegedOpsService?) -> Unit>()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!bound) return
            val s = IPrivilegedOpsService.Stub.asInterface(binder)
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
        return Shizuku.UserServiceArgs(ComponentName(app, PrivilegedOpsService::class.java))
            .processNameSuffix("privops")
            .tag("muimex-privops")
            .version(versionCode)
            .daemon(true)
            .also { userServiceArgs = it }
    }

    private fun ensureConnected(context: Context, onReady: (IPrivilegedOpsService?) -> Unit) {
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

    /** @return "" on success, error text, or null when unreachable. */
    fun withService(context: Context, block: (IPrivilegedOpsService) -> String): String? {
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
        var resolved: IPrivilegedOpsService? = null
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
 * Parses simple shell scripts into steps so permission-gated segments
 * (`settings put/delete`, `cmd activity kill-all`, `am force-stop`) can run
 * through [PrivilegedOps] instead of a spawned subprocess.
 *
 * Safety contract: [plan] returns null (→ legacy single-shell execution,
 * zero behavior change) unless EVERY segment is classifiable with semantics
 * identical stepwise: separators (`&&` short-circuit / `;` continue) are
 * preserved, continuations after a failed `&&` segment are skipped, and
 * anything shell-complex (pipes, redirects, substitutions, braces, stateful
 * builtins like `cd`/`export`) rejects the whole plan.
 */
internal object PrivilegedRouter {

    sealed interface Kind {
        data class Shell(val text: String) : Kind
        data class Put(val ns: String, val key: String, val value: String?) : Kind
        data object KillAll : Kind
        data class ForceStop(val pkg: String) : Kind
    }

    /** @param sepBefore '&' for &&, ';' for ; (first step's separator is ignored). */
    data class Step(val sepBefore: Char, val kind: Kind, val shellText: String)

    private val SETTING_NS = setOf("global", "secure", "system")
    private val PKG_RE = Regex("^[A-Za-z0-9._]+$")
    private val DENY_FIRST = setOf(
        "cd", "export", "source", ".", "alias", "unalias", "umask", "exec", "eval",
        "set", "shift", "return", "exit", "kill", "wait", "trap", "ulimit"
    )

    fun plan(cmd: String): List<Step>? {
        if (cmd.any { it == '\n' || it == '|' || it == '>' || it == '<' || it == '`' }) return null
        if (cmd.contains("$(") || cmd.contains("\${")) return null

        val raw = splitSegments(cmd) ?: return null
        val steps = ArrayList<Step>(raw.size)
        var gated = 0
        for ((sep, text) in raw) {
            val toks = tokenize(text) ?: return null
            if (toks.isEmpty()) return null
            val kind = classify(text, toks) ?: return null
            if (kind !is Kind.Shell) gated++
            steps += Step(sep, kind, text)
        }
        if (gated == 0) return null
        return steps
    }

    private fun splitSegments(cmd: String): List<Pair<Char, String>>? {
        val out = ArrayList<Pair<Char, String>>()
        var depth = 0
        var quote: Char? = null
        var sep = ';'
        var start = 0
        var i = 0
        while (i < cmd.length) {
            val c = cmd[i]
            val q = quote
            when {
                q != null -> {
                    if (c == q) quote = null
                    i++
                }
                c == '\'' || c == '"' -> {
                    quote = c; i++
                }
                c == '{' || c == '(' -> {
                    depth++; i++
                }
                c == '}' || c == ')' -> {
                    depth--
                    if (depth < 0) return null
                    i++
                }
                depth == 0 && c == ';' -> {
                    out += sep to cmd.substring(start, i).trim()
                    sep = ';'; i++; start = i
                }
                depth == 0 && c == '&' && i + 1 < cmd.length && cmd[i + 1] == '&' -> {
                    out += sep to cmd.substring(start, i).trim()
                    sep = '&'; i += 2; start = i
                }
                depth == 0 && c == '&' -> return null
                else -> i++
            }
        }
        if (quote != null || depth != 0) return null
        out += sep to cmd.substring(start).trim()
        if (out.any { it.second.isEmpty() }) return null
        return out
    }

    /** Shell-lite tokenizer: whitespace split honoring single/double quotes. */
    fun tokenize(text: String): List<String>? {
        val toks = ArrayList<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var hasCur = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val q = quote
            when {
                q != null -> {
                    if (c == q) quote = null else cur.append(c)
                    i++
                }
                c == '\'' || c == '"' -> {
                    quote = c; hasCur = true; i++
                }
                c == '\\' && i + 1 < text.length -> {
                    cur.append(text[i + 1]); hasCur = true; i += 2
                }
                c.isWhitespace() -> {
                    if (hasCur) {
                        toks += cur.toString()
                        cur.setLength(0); hasCur = false
                    }
                    i++
                }
                else -> {
                    cur.append(c); hasCur = true; i++
                }
            }
        }
        if (quote != null) return null
        if (hasCur) toks += cur.toString()
        return toks
    }

    private fun classify(text: String, toks: List<String>): Kind? {
        val first = toks[0]
        if (first in DENY_FIRST) return null

        if (first == "settings" && toks.size >= 3) {
            val ns = toks[2]
            if (ns in SETTING_NS) {
                when (toks[1]) {
                    "put" -> {
                        if (toks.size == 5 && "$" !in toks[4] && "`" !in toks[4]) {
                            return Kind.Put(ns, toks[3], toks[4])
                        }
                    }
                    "delete" -> {
                        if (toks.size == 4) return Kind.Put(ns, toks[3], null)
                    }
                    else -> Unit // get etc. -> plain shell below
                }
            }
            // Non-matching settings forms (get, multi-token values, odd
            // namespaces) keep legacy shell semantics.
            return shellIfSimple(text, toks)
        }
        if (first == "cmd" && toks == listOf("cmd", "activity", "kill-all")) {
            return Kind.KillAll
        }
        if (first == "am" && toks.size == 3 && toks[1] == "force-stop" && PKG_RE.matches(toks[2])) {
            return Kind.ForceStop(toks[2])
        }
        return shellIfSimple(text, toks)
    }

    private fun shellIfSimple(text: String, toks: List<String>): Kind? {
        if (toks[0] in DENY_FIRST) return null
        if (text.any { it == '|' || it == '>' || it == '<' || it == '`' || it == '{' || it == '}' || it == '$' }) return null
        return Kind.Shell(text)
    }
}
