package expo.modules.shizukuclipboard

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.os.SystemClock
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.util.concurrent.Executors
import expo.modules.shizukuclipboard.gboard.GboardHooks
import expo.modules.shizukuclipboard.gboard.GboardPolicy
import expo.modules.shizukuclipboard.gboard.GboardHistoryRules

/** API 102. SystemUI provider and independent opt-in Gboard clipboard enhancement. */
class YClipboardXposedEntry : XposedModule() {
    private var recovery = RecoveryWatch()
    private var gboard: GboardHooks? = null
    private var receiver: BroadcastReceiver? = null
    private var context: Context? = null
    private var uriWorker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var listener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var session: String? = null
    private var eventReply: ResultReceiver? = null
    private var captureOnEvent = false
    private val expire = Runnable { stopEvents() }

    private fun stopEvents() {
        main.removeCallbacks(expire)
        listener?.let { current ->
            runCatching { context?.getSystemService(ClipboardManager::class.java)?.removePrimaryClipChangedListener(current) }
        }
        listener = null
        session = null
        eventReply = null
        captureOnEvent = false
    }

    private fun subscribe(id: String, reply: ResultReceiver, verifiedSender: Boolean): Boolean {
        val manager = context?.getSystemService(ClipboardManager::class.java) ?: return false
        if (session != id || listener == null) {
            stopEvents()
            // Follow SyncClipboard Xposed's SystemUI-local ClipboardManager path.
            // Defer capture and IPC so the system clipboard notification can return promptly.
            val callback = ClipboardManager.OnPrimaryClipChangedListener {
                main.post {
                    val target = eventReply ?: return@post
                    val event = if (captureOnEvent) PrivilegedClipboardProtocol.eventSnapshot(
                        runCatching { PrivilegedClipboardProtocol.snapshot(manager.primaryClip) }
                            .getOrElse {
                                android.util.Log.w("YClipboardXposed", "SystemUI clipboard snapshot failed: ${it.javaClass.simpleName}")
                                PrivilegedClipboardProtocol.unavailable()
                            }
                    ) else Bundle()
                    android.util.Log.d(
                        "YClipboardXposed",
                        "SystemUI clipboard event: kind=${event.getString("kind") ?: "signal"}"
                    )
                    runCatching { target.send(PrivilegedClipboardProtocol.EVENT, event) }
                        .onFailure { android.util.Log.w("YClipboardXposed", "Clipboard event IPC failed: ${it.javaClass.simpleName}") }
                }
            }
            manager.addPrimaryClipChangedListener(callback)
            listener = callback
        }
        session = id
        eventReply = reply
        captureOnEvent = verifiedSender
        main.removeCallbacks(expire)
        main.postDelayed(expire, PrivilegedClipboardProtocol.LEASE_MS)
        return true
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        if (param.packageName != PrivilegedClipboardProtocol.SYSTEM_UI) return
        runCatching {
            val className = param.applicationInfo.className ?: Application::class.java.name
            val clazz = param.defaultClassLoader.loadClass(className)
            val create = clazz.getMethod("onCreate")
            hook(create).intercept { chain ->
                val result = chain.proceed()
                val app = chain.thisObject as? Application
                if (app != null) runCatching { install(app) }
                result
            }
        }
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != GboardPolicy.PACKAGE || !param.isFirstPackage) return
        runCatching { GboardHooks(this).also { gboard = it; it.install(param.classLoader) } }
    }

    private fun install(app: Application) {
        if (Application.getProcessName() != PrivilegedClipboardProtocol.SYSTEM_UI || receiver != null) return
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != PrivilegedClipboardProtocol.REQUEST) return
                var verifiedSender = false
                if (Build.VERSION.SDK_INT >= 34 && sentFromUid >= 0) {
                    val expected = runCatching {
                        context.packageManager.getApplicationInfo(PrivilegedClipboardProtocol.APP_PACKAGE, 0).uid
                    }.getOrNull()
                    if (expected != sentFromUid) return
                    verifiedSender = sentFromPackage == PrivilegedClipboardProtocol.APP_PACKAGE
                }
                val operation = intent.getStringExtra(PrivilegedClipboardProtocol.OP)
                if (operation in setOf(PrivilegedClipboardProtocol.RECOVERY_WATCH,
                        PrivilegedClipboardProtocol.RECOVERY_CLEAR, PrivilegedClipboardProtocol.RECOVERY_READY,
                        PrivilegedClipboardProtocol.RECOVERY_FAILED)) {
                    val token = intent.extras?.getBinder(PrivilegedClipboardProtocol.RECOVERY_TOKEN) ?: return
                    when (operation) {
                        PrivilegedClipboardProtocol.RECOVERY_WATCH -> {
                            @Suppress("DEPRECATION")
                            val ticket = intent.getParcelableExtra<PendingIntent>(PrivilegedClipboardProtocol.RECOVERY_TICKET) ?: return
                            @Suppress("DEPRECATION")
                            val result = intent.getParcelableExtra<ResultReceiver>(PrivilegedClipboardProtocol.REPLY) ?: return
                            val expectedUid = runCatching {
                                context.packageManager.getApplicationInfo(PrivilegedClipboardProtocol.APP_PACKAGE, 0).uid
                            }.getOrNull() ?: return
                            val ok = ticket.creatorUid == expectedUid &&
                                ticket.creatorPackage == PrivilegedClipboardProtocol.APP_PACKAGE &&
                                runCatching { recovery.watch(token, ticket); true }.getOrDefault(false)
                            runCatching { result.send(0, Bundle().apply { putString("status", if (ok) "ok" else "unavailable") }) }
                        }
                        PrivilegedClipboardProtocol.RECOVERY_CLEAR -> recovery.clear(token)
                        PrivilegedClipboardProtocol.RECOVERY_READY -> recovery.ready(token)
                        PrivilegedClipboardProtocol.RECOVERY_FAILED -> recovery.startupFailed(token)
                    }
                    return
                }
                @Suppress("DEPRECATION")
                val reply = intent.getParcelableExtra<ResultReceiver>(PrivilegedClipboardProtocol.REPLY) ?: return
                val op = intent.getStringExtra(PrivilegedClipboardProtocol.OP)
                val id = intent.getStringExtra(PrivilegedClipboardProtocol.SESSION)
                if (op == PrivilegedClipboardProtocol.SUBSCRIBE && id != null) {
                    val ok = runCatching { subscribe(id, reply, verifiedSender) }.getOrDefault(false)
                    reply.send(0, Bundle().apply { putString("status", if (ok) "ok" else "unavailable") })
                    return
                }
                if (op == PrivilegedClipboardProtocol.UNSUBSCRIBE) {
                    if (id == session) stopEvents()
                    return
                }
                if (op == PrivilegedClipboardProtocol.WRITE_TEXT) {
                    val text = intent.getStringExtra(PrivilegedClipboardProtocol.TEXT)
                    val status = if (text == null || text.length > PrivilegedClipboardProtocol.MAX_TEXT_LENGTH ||
                        SystemClock.elapsedRealtime() >= intent.getLongExtra(PrivilegedClipboardProtocol.DEADLINE, 0)) {
                        "failed"
                    } else {
                        runCatching {
                            val manager = context.getSystemService(ClipboardManager::class.java)
                                ?: return@runCatching "unavailable"
                            manager.setPrimaryClip(ClipData.newPlainText("YClipboard", text))
                            "ok"
                        }.getOrDefault("failed")
                    }
                    runCatching { reply.send(0, Bundle().apply { putString("status", status) }) }
                    return
                }
                val value = runCatching {
                    val manager = context.getSystemService(ClipboardManager::class.java)
                    PrivilegedClipboardProtocol.snapshot(manager?.primaryClip)
                }.getOrElse { PrivilegedClipboardProtocol.unavailable() }
                if (op == PrivilegedClipboardProtocol.READ_URI) {
                    val pending = goAsync()
                    try {
                        uriWorker.execute {
                            try {
                                val result = PrivilegedClipboardProtocol.attachDescriptor(context, value)
                                try { reply.send(0, result) }
                                finally { PrivilegedClipboardProtocol.closeDescriptor(result) }
                            } catch (_: Exception) {
                                runCatching { reply.send(0, PrivilegedClipboardProtocol.unavailable()) }
                            } finally { pending.finish() }
                        }
                    } catch (_: Exception) {
                        pending.finish()
                        runCatching { reply.send(0, PrivilegedClipboardProtocol.unavailable()) }
                    }
                } else runCatching { reply.send(0, value) }
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(rx, IntentFilter(PrivilegedClipboardProtocol.REQUEST),
                PrivilegedClipboardProtocol.PERMISSION, null, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            app.registerReceiver(rx, IntentFilter(PrivilegedClipboardProtocol.REQUEST),
                PrivilegedClipboardProtocol.PERMISSION, null)
        }
        context = app
        receiver = rx
    }

    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        gboard?.let {
            if (!it.stop()) return false
            gboard = null
            uriWorker.shutdown()
            return true
        }
        stopEvents()
        recovery.close()
        uriWorker.shutdown()
        val rx = receiver
        if (rx != null) {
            if (runCatching { context?.unregisterReceiver(rx) }.isFailure) return false
        }
        receiver = null
        context = null
        return true
    }

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        super.onHotReloaded(param)
        if (GboardHistoryRules.isGboardProcess(param.processName)) {
            runCatching {
                val app = Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication")
                    .invoke(null) as? Application
                if (app != null && app.packageName == GboardPolicy.PACKAGE)
                    GboardHooks(this).also { gboard = it; it.install(app.classLoader, app) }
            }
            return
        }
        if (uriWorker.isShutdown) {
            uriWorker = Executors.newSingleThreadExecutor()
            recovery = RecoveryWatch()
        }
        runCatching {
            val app = Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication")
                .invoke(null) as? Application
            if (app != null) install(app)
        }
    }
}
