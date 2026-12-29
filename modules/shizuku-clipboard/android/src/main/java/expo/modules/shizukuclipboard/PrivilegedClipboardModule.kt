package expo.modules.shizukuclipboard

import android.app.BroadcastOptions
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
import android.os.SystemClock
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.topjohnwu.superuser.ipc.RootService
import expo.modules.kotlin.Promise
import expo.modules.nativeutil.NativeLogger
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** User-selected privileged transport. Timeout and disconnect are unavailable, not empty. */
class PrivilegedClipboardModule : Module() {
    private val rootRecovery = RootRecoveryController()
    private val lsposedRecovery = LsposedRecoveryController()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val imageWorker = Executors.newSingleThreadExecutor()
    private var connection: ServiceConnection? = null
    private var service: IClipboardUserService? = null
    private val pendingRoot = mutableListOf<(IClipboardUserService?) -> Unit>()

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
                        NativeLogger.diagnostic("provider", "read", reply.getString("status", "unavailable") ?: "unavailable", mode)
                        promise.resolve(mapOf("status" to reply.getString("status", "unavailable"),
                            "text" to reply.getString("text", ""),
                            "hasImage" to reply.getBoolean("hasImage"),
                            "hasFile" to reply.getBoolean("hasFile")))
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
        AsyncFunction("writeText") { mode: String, text: String, promise: Promise -> writeText(mode, text, promise) }
        AsyncFunction("captureSnapshot") { mode: String, allowFiles: Boolean, promise: Promise ->
            saveUri(mode, false, promise, capture = true, allowFiles = allowFiles)
        }
        AsyncFunction("saveImage") { mode: String, promise: Promise -> saveUri(mode, true, promise) }
        AsyncFunction("saveFile") { mode: String, promise: Promise -> saveUri(mode, false, promise) }
        Function("setRootRecoveryEnabled") { enabled: Boolean, preserveStartupFailure: Boolean ->
            appContext.reactContext?.let { rootRecovery.setEnabled(it, enabled, preserveStartupFailure) }
            Unit
        }
        Function("setLsposedRecoveryEnabled") { enabled: Boolean, preserveStartupFailure: Boolean ->
            appContext.reactContext?.let { lsposedRecovery.setEnabled(it, enabled, preserveStartupFailure) }
            Unit
        }
        Function("closeRoot") { main.post { close() }; Unit }
        OnDestroy { rootRecovery.dispose(); lsposedRecovery.dispose(); main.post { stopEvents(); close(); worker.shutdown(); imageWorker.shutdownNow() } }
    }

    private fun writeText(mode: String, text: String, promise: Promise) {
        val context = appContext.reactContext
        if (context == null || text.length > PrivilegedClipboardProtocol.MAX_TEXT_LENGTH) {
            promise.resolve("unavailable")
            return
        }
        main.post {
            val deadline = SystemClock.elapsedRealtime() + 4_000L
            val dispatch = ClipboardWriteDispatch(deadline)
            val report: (String) -> Unit = { status ->
                NativeLogger.diagnostic("provider", "write", status, mode)
                promise.resolve(status)
            }
            val finish: (String) -> Unit = { status -> if (dispatch.finish()) report(status) }
            main.postDelayed({
                // If a write may already have occurred, don't issue a second write via fallback.
                dispatch.timeout()?.let(report)
            }, 4_000L)
            when (mode) {
                "root" -> withRoot(context) { remote ->
                    if (remote == null) finish("unavailable")
                    else runCatching {
                        worker.execute {
                            if (!dispatch.begin(SystemClock.elapsedRealtime())) {
                                main.post { finish("unavailable") }
                            } else {
                                val result = runCatching { remote.setSafeText(text, deadline) }.getOrDefault(false)
                                main.post { finish(if (result) "ok" else "failed") }
                            }
                        }
                    }.onFailure { finish("unavailable") }
                }
                "lsposed" -> {
                    val reply = object : ResultReceiver(main) {
                        override fun onReceiveResult(code: Int, data: Bundle?) {
                            finish(data?.getString("status") ?: "failed")
                        }
                    }
                    if (!dispatch.begin(SystemClock.elapsedRealtime())) {
                        finish("unavailable")
                        return@post
                    }
                    runCatching {
                        context.sendBroadcast(Intent(PrivilegedClipboardProtocol.REQUEST)
                            .setPackage(PrivilegedClipboardProtocol.SYSTEM_UI)
                            .putExtra(PrivilegedClipboardProtocol.OP, PrivilegedClipboardProtocol.WRITE_TEXT)
                            .putExtra(PrivilegedClipboardProtocol.TEXT, text)
                            .putExtra(PrivilegedClipboardProtocol.DEADLINE, deadline)
                            .putExtra(PrivilegedClipboardProtocol.REPLY, reply),
                            PrivilegedClipboardProtocol.SYSTEM_PERMISSION)
                    }.onFailure { finish("failed") }
                }
                else -> finish("unavailable")
            }
        }
    }

    private fun saveUri(mode: String, image: Boolean, promise: Promise,
                        capture: Boolean = false, allowFiles: Boolean = true) {
        val context = appContext.reactContext
        if (context == null) { promise.resolve(mapOf("status" to "unavailable")); return }
        main.post {
            val done = AtomicBoolean(false)
            val finish: (Bundle) -> Unit = finish@{ reply ->
                if (!done.compareAndSet(false, true)) {
                    PrivilegedClipboardProtocol.closeDescriptor(reply)
                    return@finish
                }
                val status = reply.getString("status", "unavailable")
                NativeLogger.diagnostic("provider", if (image) "image" else "file", status ?: "unavailable", mode)
                val uri = reply.getString("contentUri")
                if (status != "ok" || uri == null ||
                    (capture && reply.getBoolean("hasFile") && !allowFiles)) {
                    PrivilegedClipboardProtocol.closeDescriptor(reply)
                    promise.resolve(if (capture && status == "ok" && uri == null)
                        mapOf("status" to status, "text" to reply.getString("text"))
                    else mapOf("status" to status))
                } else {
                    runCatching {
                        imageWorker.execute {
                            promise.resolve(copyGrantedUri(context, reply,
                                image || (capture && reply.getBoolean("hasImage"))))
                        }
                    }.onFailure {
                        PrivilegedClipboardProtocol.closeDescriptor(reply)
                        promise.resolve(mapOf("status" to "unavailable"))
                    }
                }
            }
            main.postDelayed({
                if (!done.get() && mode == "root") close()
                finish(PrivilegedClipboardProtocol.unavailable())
            }, 7000)
            when (mode) {
                "root" -> readRoot(context, finish, true)
                "lsposed" -> readLsposed(context, finish, true)
                else -> finish(PrivilegedClipboardProtocol.unavailable())
            }
        }
    }

    /** FD is opened under the current clip's existing grant. Cache stays app-owned and bounded.
     * Fall back only to an ordinary app UID resolver; no general root file access. */
    private fun copyGrantedUri(context: Context, reply: Bundle, image: Boolean): Map<String, String> {
        var output: File? = null
        try {
            val uri = Uri.parse(reply.getString("contentUri") ?: return mapOf("status" to "unavailable"))
            if (uri.scheme != "content") return mapOf("status" to "unavailable")
            val type = reply.getString("mimeType")?.takeUnless { it.contains('*') }
                ?: runCatching { context.contentResolver.getType(uri) }.getOrNull()
                ?: "application/octet-stream"
            if (image && !type.startsWith("image/")) return mapOf("status" to "unavailable")
            val fallbackExt = MimeTypeMap.getSingleton().getExtensionFromMimeType(type) ?: "bin"
            val rawName = reply.getString("fileName") ?: runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            }.getOrNull()
            val name = rawName?.map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }?.joinToString("")?.trim()
                ?.take(160)?.takeUnless { it.isBlank() || it == "." || it == ".." }
                ?: "clipboard.$fallbackExt"
            val dir = File(context.cacheDir, "temp_files").apply { mkdirs() }
            val extension = name.substringAfterLast('.', fallbackExt).takeIf { it.matches(Regex("[A-Za-z0-9]{1,12}")) } ?: fallbackExt
            val file = File.createTempFile("privileged_", ".$extension", dir)
            output = file
            val descriptor = PrivilegedClipboardProtocol.descriptor(reply)
            val limit = if (image) 64L * 1024 * 1024 else 256L * 1024 * 1024
            if (descriptor != null && descriptor.length > limit) throw IllegalStateException("Clipboard data exceeds limit")
            val input = descriptor?.createInputStream() ?: context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("No clipboard stream")
            val deadline = SystemClock.elapsedRealtime() + 60_000
            input.use {
                file.outputStream().use { stream ->
                    val buffer = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        if (Thread.currentThread().isInterrupted || SystemClock.elapsedRealtime() > deadline)
                            throw IllegalStateException("Clipboard data copy timed out")
                        val count = it.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > limit) throw IllegalStateException("Clipboard data exceeds limit")
                        stream.write(buffer, 0, count)
                    }
                }
            }
            if (image && file.length() == 0L) throw IllegalStateException("Empty image stream")
            return mapOf("status" to "ok", "filePath" to Uri.fromFile(file).toString(),
                "mimeType" to type, "fileName" to name, "fileSize" to file.length().toString())
        } catch (_: Exception) {
            output?.delete()
            android.util.Log.i("YClipboardProvider", "clipboard URI unavailable")
            return mapOf("status" to "unavailable")
        } finally {
            PrivilegedClipboardProtocol.closeDescriptor(reply)
        }
    }

    private fun updateReady(id: String, ready: Boolean) {
        if (id != eventSession || eventMode == null) return
        if (eventReady != ready) {
            eventReady = ready
            NativeLogger.diagnostic("listener", "subscribe", if (ready) "connected" else "unavailable", eventMode)
            android.util.Log.i("YClipboardProvider", "listener mode=$eventMode ready=$ready")
            sendEvent(if (ready) "onListenerAvailable" else "onListenerUnavailable", emptyMap<String, Any>())
        }
    }

    private fun emitClipboardChanged(id: String, data: Bundle?) {
        val mode = eventMode ?: return
        if (!eventReady || id != eventSession) return
        val kind = data?.getString("kind")
        val text = data?.getString("text")
        val outcome = when (kind) {
            "text" -> "ok"
            "empty", "blocked", "unavailable" -> kind
            else -> "fallback"
        }
        NativeLogger.diagnostic("listener", "read", outcome, mode)
        val payload = when {
            kind == "text" && !text.isNullOrEmpty() &&
                text.length <= PrivilegedClipboardProtocol.MAX_TEXT_LENGTH -> mapOf("kind" to kind, "text" to text)
            kind == "blocked" || kind == "empty" -> mapOf("kind" to kind)
            // A URI payload cannot be sent over the text-only event channel.
            // Explicitly ask the JS monitor to capture it through the authorized
            // native snapshot path, rather than treating it as an empty clip.
            kind == "payload" -> mapOf("kind" to "payload")
            else -> emptyMap()
        }
        sendEvent("onClipChanged", payload)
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
                        emitClipboardChanged(id, data)
                    } else finish(data?.getString("status") == "ok")
                }
            }
            runCatching {
                val request = Intent(PrivilegedClipboardProtocol.REQUEST)
                    .setPackage(PrivilegedClipboardProtocol.SYSTEM_UI)
                    .putExtra(PrivilegedClipboardProtocol.OP, PrivilegedClipboardProtocol.SUBSCRIBE)
                    .putExtra(PrivilegedClipboardProtocol.SESSION, id)
                    .putExtra(PrivilegedClipboardProtocol.REPLY, reply)
                if (android.os.Build.VERSION.SDK_INT >= 34) {
                    context.sendBroadcast(request, PrivilegedClipboardProtocol.SYSTEM_PERMISSION,
                        BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle())
                } else context.sendBroadcast(request, PrivilegedClipboardProtocol.SYSTEM_PERMISSION)
            }.onFailure { finish(false) }
        } else if (mode == "root") {
            val register: () -> Unit = register@{
                if (id != eventSession || eventMode != "root") return@register
                val remote = service ?: run { finish(false); return@register }
                val callback = object : IClipboardChangedCallback.Stub() {
                    override fun onPrimaryClipChanged() {
                        main.post { emitClipboardChanged(id, null) }
                    }
                    override fun onPrimaryClipSnapshot(snapshot: Bundle) {
                        main.post { emitClipboardChanged(id, snapshot) }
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
            if (service != null) register() else readRoot(context, { register() })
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

    private fun readLsposed(context: Context, finish: (Bundle) -> Unit, payload: Boolean = false) {
        val receiver = object : ResultReceiver(main) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                finish(resultData ?: PrivilegedClipboardProtocol.unavailable())
            }
        }
        try {
            context.sendBroadcast(Intent(PrivilegedClipboardProtocol.REQUEST)
                .setPackage(PrivilegedClipboardProtocol.SYSTEM_UI)
                .putExtra(PrivilegedClipboardProtocol.REPLY, receiver)
                .putExtra(PrivilegedClipboardProtocol.OP, if (payload) PrivilegedClipboardProtocol.READ_URI else "read"),
                PrivilegedClipboardProtocol.SYSTEM_PERMISSION)
        } catch (_: Exception) { finish(PrivilegedClipboardProtocol.unavailable()) }
    }

    private fun readRoot(context: Context, finish: (Bundle) -> Unit, payload: Boolean = false) {
        withRoot(context) { remote ->
            if (remote == null) finish(PrivilegedClipboardProtocol.unavailable())
            else read(remote, finish, payload)
        }
    }

    /** Requests made during the same bind all receive its result; none overwrites another. */
    private fun withRoot(context: Context, ready: (IClipboardUserService?) -> Unit) {
        service?.let { ready(it); return }
        if (pendingRoot.size >= 32) { ready(null); return }
        pendingRoot.add(ready)
        if (connection != null) return
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (connection !== this) return
                val remote = IClipboardUserService.Stub.asInterface(binder)
                service = remote
                NativeLogger.diagnostic("provider", "connect", "connected", "root")
                val callbacks = pendingRoot.toList()
                pendingRoot.clear()
                callbacks.forEach { callback -> runCatching { callback(remote) } }
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (connection === this) {
                    NativeLogger.diagnostic("provider", "connect", "disconnected", "root")
                    close()
                }
            }
            override fun onBindingDied(name: ComponentName) { if (connection === this) close() }
            override fun onNullBinding(name: ComponentName) { if (connection === this) close() }
        }
        connection = conn
        try {
            RootService.bind(Intent(context, ClipboardRootService::class.java), conn)
        } catch (_: Exception) { close() }
        main.postDelayed({ if (connection === conn && service == null) close() }, 4_000L)
    }

    private fun read(remote: IClipboardUserService, finish: (Bundle) -> Unit, payload: Boolean) {
        try {
            worker.execute {
                val reply = try { if (payload) remote.safeUriSnapshot else remote.safeTextSnapshot } catch (_: Exception) {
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
        val callbacks = pendingRoot.toList()
        pendingRoot.clear()
        callbacks.forEach { callback -> runCatching { callback(null) } }
        if (conn != null) runCatching { RootService.unbind(conn) }
    }
}
