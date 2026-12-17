package expo.modules.shizukuclipboard

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ResultReceiver
import com.topjohnwu.superuser.ipc.RootService
import expo.modules.kotlin.Promise
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** User-selected privileged transport. Timeout and disconnect are unavailable, not empty. */
class PrivilegedClipboardModule : Module() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var connection: ServiceConnection? = null
    private var service: IClipboardUserService? = null
    private var pending: ((Bundle) -> Unit)? = null

    override fun definition() = ModuleDefinition {
        Name("YClipboardPrivileged")
        AsyncFunction("readText") { mode: String, promise: Promise ->
            val context = appContext.reactContext
            if (context == null) {
                promise.resolve(mapOf("status" to "unavailable"))
            } else main.post {
                val done = AtomicBoolean(false)
                val finish: (Bundle) -> Unit = { reply ->
                    if (done.compareAndSet(false, true)) {
                        promise.resolve(mapOf("status" to reply.getString("status", "unavailable"),
                            "text" to reply.getString("text", "")))
                    }
                }
                main.postDelayed({
                    if (!done.get() && mode == "root") close()
                    finish(PrivilegedClipboardProtocol.unavailable())
                }, 4000)
                when (mode) {
                    "root" -> readRoot(context, finish)
                    "lsposed" -> readLsposed(context, finish)
                    else -> finish(PrivilegedClipboardProtocol.unavailable())
                }
            }
        }
        Function("closeRoot") { main.post { close() }; Unit }
        OnDestroy { main.post { close() }; worker.shutdownNow() }
    }

    private fun readLsposed(context: Context, finish: (Bundle) -> Unit) {
        val receiver = object : ResultReceiver(main) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                finish(resultData ?: PrivilegedClipboardProtocol.unavailable())
            }
        }
        try {
            context.sendBroadcast(Intent(PrivilegedClipboardProtocol.REQUEST)
                .setPackage(PrivilegedClipboardProtocol.SYSTEM_UI)
                .putExtra(PrivilegedClipboardProtocol.REPLY, receiver),
                PrivilegedClipboardProtocol.SYSTEM_PERMISSION)
        } catch (_: Exception) { finish(PrivilegedClipboardProtocol.unavailable()) }
    }

    private fun readRoot(context: Context, finish: (Bundle) -> Unit) {
        service?.let { read(it, finish); return }
        if (connection != null) { finish(PrivilegedClipboardProtocol.unavailable()); return }
        pending = finish
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (connection !== this) return
                service = IClipboardUserService.Stub.asInterface(binder)
                val callback = pending
                pending = null
                if (callback != null) service?.let { read(it, callback) }
            }

            override fun onServiceDisconnected(name: ComponentName) { if (connection === this) close() }
        }
        connection = conn
        try {
            RootService.bind(Intent(context, ClipboardRootService::class.java), conn)
        } catch (_: Exception) { close() }
    }

    private fun read(remote: IClipboardUserService, finish: (Bundle) -> Unit) {
        try {
            worker.execute {
                val reply = try { remote.safeTextSnapshot } catch (_: Exception) {
                    PrivilegedClipboardProtocol.unavailable()
                }
                main.post { finish(reply) }
            }
        } catch (_: Exception) { finish(PrivilegedClipboardProtocol.unavailable()) }
    }

    private fun close() {
        val conn = connection
        connection = null
        service = null
        val callback = pending
        pending = null
        callback?.invoke(PrivilegedClipboardProtocol.unavailable())
        if (conn != null) runCatching { RootService.unbind(conn) }
    }
}
