package expo.modules.xposedclipboard

import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * App 进程侧的 Xposed 剪贴板桥接客户端。
 *
 * 通过显式发往 com.android.systemui 的广播发起请求，系统界面中的 LSPosed 钩子
 * 读取剪贴板后经 AIDL 回调返回；剪贴板变化事件由钩子反向广播，接收器限定
 * 发送方必须持有 STATUS_BAR_SERVICE。所有跨进程调用都带超时，模块未启用或
 * 系统界面未重启时不会阻塞 JS 层。
 */
internal object XposedClipboardClient {
    private const val TAG = "XposedClipboard"
    private const val PING_TIMEOUT_MS = 800L
    private const val REQUEST_TIMEOUT_MS = 3_000L
    private const val IMAGE_TIMEOUT_MS = 30_000L
    private const val ACTIVE_CACHE_MS = 2_000L
    private const val HEARTBEAT_ACTIVE_MS = 10_000L
    private const val HEARTBEAT_INACTIVE_MS = 3_000L

    const val EVENT_CLIP_CHANGED = "onPrimaryClipChanged"
    const val EVENT_UNAVAILABLE = "onPrimaryClipListenerUnavailable"
    const val EVENT_AVAILABLE = "onPrimaryClipListenerAvailable"

    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "xposed-clipboard-bridge").apply { isDaemon = true }
        }
    private val sinks = CopyOnWriteArrayList<(String) -> Unit>()
    private val lock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var receiverRegistered = false

    @Volatile
    private var listenerRequested = false

    @Volatile
    private var lastKnownActive = false

    @Volatile
    private var lastPingAt = 0L

    private var heartbeatFuture: ScheduledFuture<*>? = null

    private val eventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != XposedClipboardProtocol.ACTION_EVENT) {
                return
            }
            if (!listenerRequested || !isSystemUiSender(this)) {
                return
            }
            markActive()
            emit(EVENT_CLIP_CHANGED)
        }
    }

    fun addSink(sink: (String) -> Unit) {
        if (!sinks.contains(sink)) {
            sinks.add(sink)
        }
    }

    fun removeSink(sink: (String) -> Unit) {
        sinks.remove(sink)
    }

    private fun emit(event: String) {
        sinks.forEach { sink ->
            runCatching { sink(event) }.onFailure {
                Log.w(TAG, "Event sink failed: ${it.javaClass.simpleName}")
            }
        }
    }

    private fun ensureContext(context: Context): Context {
        val application = context.applicationContext
        appContext = application
        return application
    }

    @Synchronized
    private fun registerReceiverIfNeeded(ctx: Context) {
        if (receiverRegistered) {
            return
        }
        // 仅持有 STATUS_BAR_SERVICE 的发送方（系统界面）可以投递事件。
        ContextCompat.registerReceiver(
            ctx,
            eventReceiver,
            IntentFilter(XposedClipboardProtocol.ACTION_EVENT),
            XposedClipboardProtocol.PERMISSION_SYSTEM_EVENT,
            null,
            ContextCompat.RECEIVER_EXPORTED
        )
        receiverRegistered = true
    }

    @Synchronized
    private fun unregisterReceiverIfNeeded(ctx: Context) {
        if (!receiverRegistered) {
            return
        }
        runCatching { ctx.unregisterReceiver(eventReceiver) }
        receiverRegistered = false
    }

    private fun systemUiUid(ctx: Context): Int = runCatching {
        ctx.packageManager.getApplicationInfo(XposedClipboardProtocol.SYSTEM_UI_PACKAGE, 0).uid
    }.getOrDefault(-1)

    private fun isSystemUiSender(receiver: BroadcastReceiver): Boolean {
        if (Build.VERSION.SDK_INT < 34) {
            return true
        }
        val uid = receiver.sentFromUid
        // 未携带发送方身份时由注册时的 broadcastPermission（STATUS_BAR_SERVICE）兜底。
        if (uid < 0) {
            return true
        }
        val ctx = appContext ?: return false
        val expected = systemUiUid(ctx)
        return expected < 0 || uid == expected
    }

    private fun isTrustedCallback(ctx: Context): Boolean {
        val expected = systemUiUid(ctx)
        return expected < 0 || Binder.getCallingUid() == expected
    }

    private fun sendBroadcast(ctx: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= 34) {
            val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
            ctx.sendBroadcast(intent, null, options)
        } else {
            ctx.sendBroadcast(intent)
        }
    }

    private fun sendRequest(context: Context, method: String, params: Bundle, timeoutMs: Long): Bundle? {
        val ctx = ensureContext(context)
        val latch = CountDownLatch(1)
        val replyRef = AtomicReference<Bundle?>()
        val callback = object : IXposedClipboardCallback.Stub() {
            override fun onReply(result: Bundle?) {
                if (!isTrustedCallback(ctx)) {
                    return
                }
                replyRef.set(result)
                latch.countDown()
            }
        }
        val intent = Intent(XposedClipboardProtocol.ACTION_REQUEST).apply {
            `package` = XposedClipboardProtocol.SYSTEM_UI_PACKAGE
            putExtras(
                Bundle().apply {
                    putString(XposedClipboardProtocol.EXTRA_METHOD, method)
                    putBundle(XposedClipboardProtocol.EXTRA_PARAMS, params)
                    putBinder(XposedClipboardProtocol.EXTRA_CALLBACK, callback)
                }
            )
        }
        try {
            sendBroadcast(ctx, intent)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to send $method request: ${t.javaClass.simpleName}")
            return null
        }
        val replied = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        if (!replied) {
            Log.d(TAG, "Request $method timed out")
            return null
        }
        return replyRef.get()
    }

    private fun pingInternal(ctx: Context, force: Boolean): Boolean {
        val now = System.currentTimeMillis()
        if (!force && now - lastPingAt < ACTIVE_CACHE_MS) {
            return lastKnownActive
        }
        val reply = sendRequest(
            ctx,
            XposedClipboardProtocol.METHOD_PING,
            Bundle.EMPTY,
            PING_TIMEOUT_MS
        )
        val active = reply?.getBoolean(XposedClipboardProtocol.KEY_ACTIVE, false) == true
        lastKnownActive = active
        lastPingAt = now
        return active
    }

    private fun markActive() {
        lastKnownActive = true
        lastPingAt = System.currentTimeMillis()
    }

    /** 查询系统界面中的 Xposed 钩子是否在线（结果缓存 2 秒，避免高频轮询反复等待超时）。 */
    fun isModuleActive(context: Context): Boolean {
        return pingInternal(ensureContext(context), force = false)
    }

    /** Probe only bridge identity; does not request clipboard contents. */
    fun scopeRevision(context: Context): String = sendRequest(
        ensureContext(context), XposedClipboardProtocol.METHOD_PING, Bundle.EMPTY, PING_TIMEOUT_MS
    )?.getString(XposedClipboardProtocol.KEY_SCOPE_REVISION).orEmpty()

    fun hasString(context: Context): Boolean {
        val ctx = ensureContext(context)
        val reply = sendRequest(
            ctx,
            XposedClipboardProtocol.METHOD_HAS_TEXT,
            Bundle.EMPTY,
            REQUEST_TIMEOUT_MS
        ) ?: throw IOException("Xposed module did not respond")
        throwIfError(reply)
        return reply.getBoolean(XposedClipboardProtocol.KEY_VALUE, false)
    }

    fun hasImage(context: Context): Boolean {
        val ctx = ensureContext(context)
        val reply = sendRequest(
            ctx,
            XposedClipboardProtocol.METHOD_HAS_IMAGE,
            Bundle.EMPTY,
            REQUEST_TIMEOUT_MS
        ) ?: throw IOException("Xposed module did not respond")
        throwIfError(reply)
        return reply.getBoolean(XposedClipboardProtocol.KEY_VALUE, false)
    }

    fun getString(context: Context): String {
        val ctx = ensureContext(context)
        val params = Bundle().apply {
            putString(
                XposedClipboardProtocol.EXTRA_DEST_DIR,
                File(ctx.cacheDir, "xposed-clipboard").absolutePath
            )
        }
        val reply = sendRequest(
            ctx,
            XposedClipboardProtocol.METHOD_GET_TEXT,
            params,
            REQUEST_TIMEOUT_MS
        ) ?: throw IOException("Xposed module did not respond")
        throwIfError(reply)
        val inline = reply.getString(XposedClipboardProtocol.KEY_TEXT)
        if (inline != null) {
            return inline
        }
        val path = reply.getString(XposedClipboardProtocol.KEY_TEXT_FILE) ?: return ""
        return readTransferredText(ctx, path)
    }

    private fun readTransferredText(ctx: Context, path: String): String {
        val file = File(path)
        val parent = file.parentFile?.absolutePath
            ?: throw IOException("Unexpected text file path")
        if (XposedClipboardFiles.resolveDirUnderRoots(parent, listOf(ctx.cacheDir)) == null) {
            throw IOException("Unexpected text file path")
        }
        return try {
            file.readText(Charsets.UTF_8)
        } finally {
            file.delete()
        }
    }

    fun saveImageToFile(context: Context, destDirPath: String): Map<String, Any>? {
        val ctx = ensureContext(context)
        val dir = XposedClipboardFiles.resolveAllowedDir(ctx, destDirPath)
            ?: throw IllegalArgumentException("Destination outside app storage")
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("Cannot create destination directory")
        }
        val params = Bundle().apply {
            putString(XposedClipboardProtocol.EXTRA_DEST_DIR, dir.absolutePath)
        }
        val reply = sendRequest(
            ctx,
            XposedClipboardProtocol.METHOD_SAVE_IMAGE,
            params,
            IMAGE_TIMEOUT_MS
        ) ?: throw IOException("Xposed module did not respond")
        val error = reply.getString(XposedClipboardProtocol.KEY_ERROR)
        if (error == XposedClipboardProtocol.ERROR_NOT_IMAGE) {
            return null
        }
        if (error != null) {
            throw IOException(error)
        }
        val filePath = reply.getString(XposedClipboardProtocol.KEY_FILE_PATH) ?: return null
        val file = File(Uri.parse(filePath).path ?: throw IOException("Invalid image path"))
        val parent = file.parentFile?.absolutePath ?: throw IOException("Invalid image path")
        if (XposedClipboardFiles.resolveDirUnderRoots(parent, listOf(dir)) == null) {
            throw IOException("Unexpected image path")
        }
        return mapOf(
            "width" to reply.getInt(XposedClipboardProtocol.KEY_WIDTH, 0),
            "height" to reply.getInt(XposedClipboardProtocol.KEY_HEIGHT, 0),
            "filePath" to filePath,
            "mimeType" to (reply.getString(XposedClipboardProtocol.KEY_MIME_TYPE) ?: "image/png")
        )
    }

    private fun throwIfError(reply: Bundle) {
        val error = reply.getString(XposedClipboardProtocol.KEY_ERROR)
        if (error != null) {
            throw IOException(error)
        }
    }

    /**
     * 请求系统界面钩子开始推送剪贴板变化。返回当前是否已连接；
     * 未连接时仍保留监听请求与心跳，模块激活后自动通知 available。
     */
    fun startListener(context: Context): Boolean {
        val ctx = ensureContext(context)
        synchronized(lock) {
            registerReceiverIfNeeded(ctx)
            listenerRequested = true
        }
        val active = pingInternal(ctx, force = true)
        synchronized(lock) {
            if (listenerRequested) {
                scheduleHeartbeatLocked(if (active) HEARTBEAT_ACTIVE_MS else HEARTBEAT_INACTIVE_MS)
            }
        }
        return active
    }

    fun stopListener() {
        val ctx = appContext
        synchronized(lock) {
            listenerRequested = false
            heartbeatFuture?.cancel(false)
            heartbeatFuture = null
            if (ctx != null) {
                unregisterReceiverIfNeeded(ctx)
            }
        }
    }

    private fun scheduleHeartbeatLocked(delayMs: Long) {
        heartbeatFuture?.cancel(false)
        heartbeatFuture = executor.schedule({ heartbeatTick() }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun heartbeatTick() {
        val ctx = appContext ?: return
        if (!listenerRequested) {
            return
        }
        val wasActive = lastKnownActive
        val nowActive = pingInternal(ctx, force = true)
        if (wasActive != nowActive) {
            emit(if (nowActive) EVENT_AVAILABLE else EVENT_UNAVAILABLE)
        }
        synchronized(lock) {
            if (listenerRequested) {
                scheduleHeartbeatLocked(if (nowActive) HEARTBEAT_ACTIVE_MS else HEARTBEAT_INACTIVE_MS)
            }
        }
    }
}
