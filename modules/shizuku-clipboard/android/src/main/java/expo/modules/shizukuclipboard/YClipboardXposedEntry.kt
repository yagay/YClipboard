package expo.modules.shizukuclipboard

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.util.concurrent.Executors
import expo.modules.shizukuclipboard.gboard.GboardHooks
import expo.modules.shizukuclipboard.gboard.GboardPolicy
import expo.modules.shizukuclipboard.gboard.GboardHistoryRules

/** API 102. SystemUI provider and independent opt-in Gboard clipboard enhancement. */
class YClipboardXposedEntry : XposedModule() {
    private var gboard: GboardHooks? = null
    private var receiver: BroadcastReceiver? = null
    private var context: Context? = null
    private var uriWorker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var listener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var session: String? = null
    private var eventReply: ResultReceiver? = null
    private val expire = Runnable { stopEvents() }

    private fun stopEvents() {
        main.removeCallbacks(expire)
        listener?.let { current ->
            runCatching { context?.getSystemService(ClipboardManager::class.java)?.removePrimaryClipChangedListener(current) }
        }
        listener = null
        session = null
        eventReply = null
    }

    private fun subscribe(id: String, reply: ResultReceiver): Boolean {
        val manager = context?.getSystemService(ClipboardManager::class.java) ?: return false
        if (session != id || listener == null) {
            stopEvents()
            val callback = ClipboardManager.OnPrimaryClipChangedListener {
                // Notification only. Clipboard contents are read separately by the app.
                runCatching { eventReply?.send(PrivilegedClipboardProtocol.EVENT, Bundle()) }
            }
            manager.addPrimaryClipChangedListener(callback)
            listener = callback
        }
        session = id
        eventReply = reply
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
                if (Build.VERSION.SDK_INT >= 34 && sentFromUid >= 0) {
                    val expected = runCatching {
                        context.packageManager.getApplicationInfo(PrivilegedClipboardProtocol.APP_PACKAGE, 0).uid
                    }.getOrNull()
                    if (expected != sentFromUid) return
                }
                @Suppress("DEPRECATION")
                val reply = intent.getParcelableExtra<ResultReceiver>(PrivilegedClipboardProtocol.REPLY) ?: return
                val op = intent.getStringExtra(PrivilegedClipboardProtocol.OP)
                val id = intent.getStringExtra(PrivilegedClipboardProtocol.SESSION)
                if (op == PrivilegedClipboardProtocol.SUBSCRIBE && id != null) {
                    val ok = runCatching { subscribe(id, reply) }.getOrDefault(false)
                    reply.send(0, Bundle().apply { putString("status", if (ok) "ok" else "unavailable") })
                    return
                }
                if (op == PrivilegedClipboardProtocol.UNSUBSCRIBE) {
                    if (id == session) stopEvents()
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
        if (uriWorker.isShutdown) uriWorker = Executors.newSingleThreadExecutor()
        runCatching {
            val app = Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication")
                .invoke(null) as? Application
            if (app != null) install(app)
        }
    }
}
