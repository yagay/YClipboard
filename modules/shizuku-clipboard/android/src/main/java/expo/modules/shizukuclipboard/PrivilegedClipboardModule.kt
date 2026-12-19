package expo.modules.shizukuclipboard

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ResultReceiver
import com.topjohnwu.superuser.ipc.RootService
import expo.modules.kotlin.Promise
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** User-selected privileged transport. Timeout and disconnect are unavailable, not empty. */
class PrivilegedClipboardModule : Module() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val imageWorker = Executors.newSingleThreadExecutor()
    private var connection: ServiceConnection? = null
    private var service: IClipboardUserService? = null
    private var pending: ((Bundle) -> Unit)? = null

    private var eventMode: String? = null
    private var eventSession = ""
    private var eventReady = false
    private val callerToken = Binder()
    private val heartbeat = Runnable { renewEvents() }
    private var rootEventRemote: IClipboardUserService? = null

    override fun definition() = ModuleDefinition {
        Name("YClipboardPrivileged")
        Events("onClipChanged", "onListenerAvailable", "onListenerUnavailable")
        Function("startEvents") { mode: String ->
            main.post {
                stopEvents()
                eventMode = mode
                eventSession = UUID.randomUUID().toString()
                renewEvents()
            }
            Unit
        }
        Function("stopEvents") { main.post { stopEvents() }; Unit }
        AsyncFunction("readText") { mode: String, promise: Promise ->
            val context = appContext.reactContext
            if (context == null) {
                promise.resolve(mapOf("status" to "unavailable"))
            } else main.post {
                val done = AtomicBoolean(false)
                val finish: (Bundle) -> Unit = { reply ->
                    if (done.compareAndSet(false, true)) {
                        promise.resolve(mapOf("status" to reply.getString("status", "unavailable"),
                            "text" to reply.getString("text", ""),
                            "hasImage" to reply.getBoolean("hasImage")))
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
        AsyncFunction("saveImage") { mode: String, promise: Promise ->
            val context = appContext.reactContext
            if (context == null) promise.resolve(mapOf("status" to "unavailable"))
            else main.post {
                val done = AtomicBoolean(false)
                val finish: (Bundle) -> Unit = finish@{ reply ->
                    if (!done.compareAndSet(false, true)) return@finish
                    val status = reply.getString("status", "unavailable")
                    val uri = reply.getString("imageUri")
                    if (status != "ok" || uri == null) {
                        promise.resolve(mapOf("status" to status))
                    } else {
                        runCatching {
                            imageWorker.execute { promise.resolve(copyGrantedImage(context, uri)) }
                        }.onFailure { promise.resolve(mapOf("status" to "unavailable")) }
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
        OnDestroy { main.post { stopEvents(); close(); worker.shutdown(); imageWorker.shutdownNow() } }
    }

    /** Only the normal app UID reads an already accessible content URI. Never open arbitrary
     * files as root, grant blanket URI permissions, or send bytes through Binder. */
    private fun copyGrantedImage(context: Context, value: String): Map<String, String> {
        var output: File? = null
        return try {
            val uri = Uri.parse(value)
            if (uri.scheme != "content") return mapOf("status" to "unavailable")
            val type = context.contentResolver.getType(uri)
            if (type == null || !type.startsWith("image/")) return mapOf("status" to "unavailable")
            val extension = when (type) {
                "image/jpeg" -> "jpg"
                "image/gif" -> "gif"
                "image/webp" -> "webp"
                "image/png" -> "png"
                else -> return mapOf("status" to "unavailable")
            }
            val dir = File(context.cacheDir, "temp_files").apply { mkdirs() }
            val file = File.createTempFile("privileged_", ".$extension", dir)
            output = file
            context.contentResolver.openInputStream(uri)?.use { input ->
                file.outputStream().use { stream ->
                    val buffer = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > 64L * 1024 * 1024) throw IllegalStateException("Image exceeds limit")
                        stream.write(buffer, 0, count)
                    }
                }
            } ?: throw IllegalStateException("No image stream")
            if (file.length() == 0L) throw IllegalStateException("Empty image stream")
            mapOf("status" to "ok", "filePath" to Uri.fromFile(file).toString(), "mimeType" to type)
        } catch (_: Exception) {
            output?.delete()
            android.util.Log.i("YClipboardProvider", "image URI unavailable to app")
            mapOf("status" to "unavailable")
        }
    }

    private fun updateReady(id: String, ready: Boolean) {
        if (id != eventSession || eventMode == null) return
        if (eventReady != ready) {
            eventReady = ready
            android.util.Log.i("YClipboardProvider", "listener mode=$eventMode ready=$ready")
            sendEvent(if (ready) "onListenerAvailable" else "onListenerUnavailable", emptyMap<String, Any>())
        }
    }

    private fun renewEvents() {
        val mode = eventMode ?: return
        val id = eventSession
        val context = appContext.reactContext ?: return
        val acknowledged = AtomicBoolean(false)
        val finish: (Boolean) -> Unit = { ok ->
            if (acknowledged.compareAndSet(false, true)) updateReady(id, ok)
        }
        main.postDelayed({
            if (!acknowledged.get() && id == eventSession && mode == "root" && service == null) close()
            finish(false)
        }, 4000)
        if (mode == "lsposed") {
            val reply = object : ResultReceiver(main) {
                override fun onReceiveResult(code: Int, data: Bundle?) {
                    if (id != eventSession || eventMode == null) return
                    if (code == PrivilegedClipboardProtocol.EVENT) {
                        if (eventReady) sendEvent("onClipChanged", emptyMap<String, Any>())
                    } else finish(data?.getString("status") == "ok")
                }
            }
            runCatching {
                context.sendBroadcast(Intent(PrivilegedClipboardProtocol.REQUEST)
                    .setPackage(PrivilegedClipboardProtocol.SYSTEM_UI)
                    .putExtra(PrivilegedClipboardProtocol.OP, PrivilegedClipboardProtocol.SUBSCRIBE)
                    .putExtra(PrivilegedClipboardProtocol.SESSION, id)
                    .putExtra(PrivilegedClipboardProtocol.REPLY, reply),
                    PrivilegedClipboardProtocol.SYSTEM_PERMISSION)
            }.onFailure { finish(false) }
        } else if (mode == "root") {
            val register: () -> Unit = register@{
                if (id != eventSession || eventMode != "root") return@register
                val remote = service ?: run { finish(false); return@register }
                val callback = object : IClipboardChangedCallback.Stub() {
                    override fun onPrimaryClipChanged() {
                        main.post {
                            if (id == eventSession && eventReady) sendEvent("onClipChanged", emptyMap<String, Any>())
                        }
                    }
                }
                rootEventRemote = remote
                runCatching {
                    worker.execute {
                        val ok = runCatching { remote.setClipboardChangedCallback(callerToken, callback) }.getOrDefault(false)
                        main.post { finish(ok) }
                    }
                }.onFailure { finish(false) }
            }
            if (service != null) register() else readRoot(context) { register() }
        } else finish(false)
        main.removeCallbacks(heartbeat)
        main.postDelayed(heartbeat, 15_000L)
    }

    private fun stopEvents() {
        val oldMode = eventMode
        val oldId = eventSession
        eventMode = null
        eventSession = ""
        eventReady = false
        main.removeCallbacks(heartbeat)
        rootEventRemote?.let { remote ->
            runCatching { worker.execute { runCatching { remote.clearClipboardChangedCallback(callerToken) } } }
        }
        rootEventRemote = null
        if (oldMode == "lsposed") runCatching {
            val context = appContext.reactContext ?: return@runCatching
            context.sendBroadcast(Intent(PrivilegedClipboardProtocol.REQUEST)
                .setPackage(PrivilegedClipboardProtocol.SYSTEM_UI)
                .putExtra(PrivilegedClipboardProtocol.OP, PrivilegedClipboardProtocol.UNSUBSCRIBE)
                .putExtra(PrivilegedClipboardProtocol.SESSION, oldId)
                .putExtra(PrivilegedClipboardProtocol.REPLY, ResultReceiver(main)),
                PrivilegedClipboardProtocol.SYSTEM_PERMISSION)
        }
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
        if (eventMode == "root") updateReady(eventSession, false)
        val conn = connection
        connection = null
        service = null
        val callback = pending
        pending = null
        callback?.invoke(PrivilegedClipboardProtocol.unavailable())
        if (conn != null) runCatching { RootService.unbind(conn) }
    }
}
