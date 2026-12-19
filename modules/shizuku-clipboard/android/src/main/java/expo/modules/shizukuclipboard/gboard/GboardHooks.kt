package expo.modules.shizukuclipboard.gboard

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.util.Log
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

internal object GboardIpc {
    const val REQUEST = "com.yagay.yclipboard.GBOARD_HISTORY_REQUEST"
    const val PERMISSION = "com.yagay.yclipboard.permission.CLIPBOARD_REQUEST"
    const val APP = "com.yagay.yclipboard"
    const val REPLY = "reply"
    const val MAX_ROWS = 30
    const val MAX_TEXT = 4000
}

/**
 * Scoped LSPosed implementation. Uses declared Gboard provider authorities, not
 * globally matching arbitrary clipboard URIs or writing the private database.
 * The original operation is called exactly once even if a hook's option fails.
 */
internal class GboardHooks(private val module: XposedModule) {
    @Volatile private var policy = GboardPolicy()
    @Volatile private var authorities: Set<String> = emptySet()
    private var preferences: SharedPreferences? = null
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var application: Application? = null
    private var receiver: BroadcastReceiver? = null
    @Volatile private var lastHistoryUri: Uri? = null
    private val installed = AtomicBoolean(false)
    private val queryMatched = AtomicBoolean(false)
    private val cleanupMatched = AtomicBoolean(false)
    private val sensitiveMatched = AtomicBoolean(false)
    @Volatile private var registeredCount = 0
    private val main = Handler(Looper.getMainLooper())
    private val importing = AtomicBoolean(false)
    @Volatile private var activeImport: CancellationSignal? = null
    @Volatile private var stopped = false

    private fun log(message: String) {
        // Never include clipboard content, SQL arguments, filenames or exception messages.
        Log.i("YClipboardGboard", message)
        runCatching { module.log(Log.INFO, "YClipboardGboard", message) }
    }

    fun install(classLoader: ClassLoader, app: Application? = null) {
        if (!installed.compareAndSet(false, true)) return
        runCatching {
            val prefs = module.getRemotePreferences(GboardPolicy.GROUP)
            val callback = SharedPreferences.OnSharedPreferenceChangeListener { sp, _ ->
                policy = runCatching { GboardPolicy.from(sp.all) }.getOrDefault(GboardPolicy())
                if (!policy.enabled || !policy.allowImport) activeImport?.cancel()
                log("configuration changed enabled=${policy.enabled}")
            }
            preferences = prefs
            listener = callback
            prefs.registerOnSharedPreferenceChangeListener(callback)
            policy = GboardPolicy.from(prefs.all)
        }.onFailure { log("remote configuration unavailable; original Gboard behavior") }

        // Get actual declaring content provider names from PackageManager at application attach.
        if (app != null) initialize(app) else runCatching {
            val clazz = classLoader.loadClass("android.app.Application")
            val method = clazz.getDeclaredMethod("attach", Context::class.java)
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                (chain.thisObject as? Application)?.let { runCatching { initialize(it) } }
                result
            }
        }.onFailure { log("application attach hook unavailable") }

        installResolverHooks()
        installSensitiveHooks()
    }

    private fun initialize(app: Application) {
        if (stopped || application != null || app.packageName != GboardPolicy.PACKAGE) return
        application = app
        @Suppress("DEPRECATION")
        val providers = app.packageManager.getPackageInfo(GboardPolicy.PACKAGE, android.content.pm.PackageManager.GET_PROVIDERS).providers
        authorities = providers.orEmpty().flatMap { provider ->
            if (provider.packageName != GboardPolicy.PACKAGE) emptyList()
            else provider.authority.orEmpty().split(';').filter { authority ->
                authority.isNotBlank() && (authority.contains("clipboard", ignoreCase = true) ||
                    provider.name.orEmpty().contains("clipboard", ignoreCase = true))
            }
        }.toSet()
        log("declared clipboard providers=${authorities.size}")
        // Only the main Gboard process responds; registration is delayed until attach completes.
        if (Application.getProcessName() == GboardPolicy.PACKAGE) main.post {
            if (!stopped) runCatching { registerReceiver(app) }.onFailure { log("history request receiver unavailable") }
        }
    }

    private fun owns(uri: Uri?): Boolean = uri != null && uri.scheme == ContentResolver.SCHEME_CONTENT &&
        uri.authority in authorities

    private fun installResolverHooks() {
        val params = arrayOf<Class<*>>(Uri::class.java, Array<String>::class.java, String::class.java,
            Array<String>::class.java, String::class.java)
        var count = 0
        for (signature in listOf(params, params + CancellationSignal::class.java)) runCatching {
            val method = ContentResolver::class.java.getDeclaredMethod("query", *signature)
            module.hook(method).intercept { chain ->
                val args = chain.args
                val updated = runCatching {
                    val uri = args.getOrNull(0) as? Uri
                    if (!owns(uri) || !policy.enabled) return@runCatching null
                    @Suppress("UNCHECKED_CAST")
                    val selectionArgs = args.getOrNull(3) as? Array<String>
                    val current = policy
                    val selection = args.getOrNull(2) as? String
                    val order = args.getOrNull(4) as? String
                    // Observe only a proven native recent-history URI. No history content is read here.
                    val rewrite = GboardHistoryRules.query(selection, selectionArgs, order,
                        current.copy(enabled = true, extendHistory = true), System.currentTimeMillis()) ?: return@runCatching null
                    if (current.enabled) lastHistoryUri = uri
                    if (!current.enabled || !current.extendHistory) return@runCatching null
                    if (queryMatched.compareAndSet(false, true)) log("native history query matched")
                    args.toTypedArray().apply { this[3] = rewrite.args; this[4] = rewrite.order }
                }.getOrNull()
                if (updated == null) chain.proceed() else chain.proceed(updated)
            }
            count++
        }
        runCatching {
            val method = ContentResolver::class.java.getDeclaredMethod("delete", Uri::class.java,
                String::class.java, Array<String>::class.java)
            module.hook(method).intercept { chain ->
                val args = chain.args
                val updated = runCatching {
                    if (!owns(args.getOrNull(0) as? Uri)) return@runCatching null
                    @Suppress("UNCHECKED_CAST")
                    val rewritten = GboardHistoryRules.cleanup(args.getOrNull(1) as? String,
                        args.getOrNull(2) as? Array<String>, policy, System.currentTimeMillis()) ?: return@runCatching null
                    if (cleanupMatched.compareAndSet(false, true)) log("native age cleanup matched")
                    args.toTypedArray().apply { this[2] = rewritten }
                }.getOrNull()
                if (updated == null) chain.proceed() else chain.proceed(updated)
            }
            count++
        }
        registeredCount = count
        log("native resolver hooks registered=$count")
    }

    private fun blocked(description: ClipDescription?): Boolean =
        policy.enabled && policy.protectSensitive && runCatching {
            description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true
        }.getOrDefault(false)

    private fun installSensitiveHooks() {
        for (name in listOf("getPrimaryClip", "getPrimaryClipDescription")) runCatching {
            module.hook(ClipboardManager::class.java.getDeclaredMethod(name)).intercept { chain ->
                val result = chain.proceed()
                val hide = runCatching {
                    if (!policy.enabled || !policy.protectSensitive) false
                    else when (name) {
                        "getPrimaryClip" -> blocked((result as? ClipData)?.description)
                        "getPrimaryClipDescription" -> blocked(result as? ClipDescription)
                        else -> false
                    }
                }.getOrDefault(false)
                if (hide) {
                    if (sensitiveMatched.compareAndSet(false, true)) log("sensitive clipboard metadata respected")
                    null
                } else result
            }
        }
    }

    private fun registerReceiver(app: Application) {
        if (receiver != null) return
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != GboardIpc.REQUEST) return
                // Signature-permission protected broadcast; API 34 sender UID checked when available.
                if (Build.VERSION.SDK_INT >= 34 && sentFromUid >= 0) {
                    val uid = runCatching { context.packageManager.getApplicationInfo(GboardIpc.APP, 0).uid }.getOrNull()
                    if (uid != sentFromUid) return
                }
                @Suppress("DEPRECATION")
                val reply = intent.getParcelableExtra<ResultReceiver>(GboardIpc.REPLY) ?: return
                if (intent.getStringExtra("op") == "probe") {
                    runCatching {
                        reply.send(0, Bundle().apply {
                            putString("status", "ok")
                            putBoolean("enabled", policy.enabled)
                            putInt("registered", registeredCount)
                            putBoolean("queryMatched", queryMatched.get())
                            putBoolean("cleanupMatched", cleanupMatched.get())
                            putBoolean("sensitiveMatched", sensitiveMatched.get())
                        })
                    }
                    return
                }
                val current = policy
                val status = when {
                    !current.enabled || !current.allowImport -> "disabled"
                    lastHistoryUri == null -> "openHistory"
                    else -> null
                }
                if (status != null) {
                    runCatching { reply.send(0, statusBundle(status)) }
                    return
                }
                if (!importing.compareAndSet(false, true)) {
                    runCatching { reply.send(0, statusBundle("busy")) }
                    return
                }
                val uri = lastHistoryUri
                val pending = goAsync()
                val cancel = CancellationSignal()
                activeImport = cancel
                val timeout = Runnable { cancel.cancel() }
                main.postDelayed(timeout, 3000)
                // One bounded, user-requested read only; never a periodic/background history scraper.
                Thread {
                    try {
                        val data = runCatching {
                            if (uri == null || !owns(uri) || stopped || !policy.enabled || !policy.allowImport)
                                statusBundle("disabled")
                            else readPreview(context, uri, cancel)
                        }.getOrElse { statusBundle("unsupported") }
                        if (stopped || !policy.enabled || !policy.allowImport)
                            runCatching { reply.send(0, statusBundle("disabled")) }
                        else runCatching { reply.send(0, data) }
                    } finally {
                        main.removeCallbacks(timeout)
                        activeImport = null
                        importing.set(false)
                        pending.finish()
                    }
                }.apply { name = "YClipboard-GboardPreview"; start() }
            }
        }
        if (Build.VERSION.SDK_INT >= 33)
            app.registerReceiver(rx, IntentFilter(GboardIpc.REQUEST), GboardIpc.PERMISSION, null, Context.RECEIVER_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            app.registerReceiver(rx, IntentFilter(GboardIpc.REQUEST), GboardIpc.PERMISSION, null)
        }
        receiver = rx
    }

    private fun statusBundle(status: String) = Bundle().apply { putString("status", status) }

    private fun readPreview(context: Context, uri: Uri, cancel: CancellationSignal): Bundle {
        // Only the verified collection URI and recognizable schema. No URI/file/image export.
        val selection = "(item_type & 1) = 0 AND (item_type & 2) = 0 AND timestamp >= ?"
        val result = LinkedHashSet<String>()
        context.contentResolver.query(uri, arrayOf("text", "timestamp", "item_type"), selection,
            arrayOf(policy.cutoff(System.currentTimeMillis()).toString()), "timestamp DESC LIMIT ${GboardIpc.MAX_ROWS}", cancel)
            ?.use { cursor ->
                val index = cursor.getColumnIndex("text")
                if (index < 0) return statusBundle("unsupported")
                var scanned = 0
                while (scanned++ < GboardIpc.MAX_ROWS && cursor.moveToNext()) {
                    cancel.throwIfCanceled()
                    if (cursor.getType(index) != Cursor.FIELD_TYPE_STRING) continue
                    val text = cursor.getString(index)
                    if (!text.isNullOrBlank() && text.length <= GboardIpc.MAX_TEXT) result.add(text)
                }
            } ?: return statusBundle("unsupported")
        log("manual history preview completed count=${result.size}")
        return statusBundle("ok").apply { putStringArrayList("items", ArrayList(result)) }
    }

    /** Stop external callbacks before API 102 replaces this generation. */
    fun stop(): Boolean {
        // Reject hot reload while a bounded request is still running instead of retaining old code.
        if (importing.get()) return false
        stopped = true
        policy = GboardPolicy()
        main.removeCallbacksAndMessages(null)
        val rx = receiver
        if (rx != null && runCatching { application?.unregisterReceiver(rx) }.isFailure) return false
        receiver = null
        listener?.let { current ->
            if (runCatching { preferences?.unregisterOnSharedPreferenceChangeListener(current) }.isFailure) return false
        }
        listener = null
        preferences = null
        application = null
        authorities = emptySet()
        lastHistoryUri = null
        return true
    }
}
