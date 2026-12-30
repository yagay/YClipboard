package expo.modules.xposedclipboard.hook

import android.app.Application
import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.content.ContextCompat
import expo.modules.xposedclipboard.IXposedClipboardCallback
import expo.modules.xposedclipboard.XposedClipboardFiles
import expo.modules.xposedclipboard.XposedClipboardProtocol as P
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 运行在 SystemUI 进程（由 LSPosed 注入）中的剪贴板桥接。
 *
 * SystemUI 长期存活且不受后台剪贴板读取限制，因此在这里监听
 * OnPrimaryClipChangedListener，并按 App 进程的请求读取剪贴板内容：
 * - 文本直接经 AIDL 回调返回，超长文本经 App 的 ContentProvider 写入应用缓存；
 * - 图片先复制到 SystemUI 缓存临时文件，再把文件描述符交给 App 的
 *   XposedClipboardProvider 保存到应用缓存目录。
 */
internal class SystemUiClipboardBridge private constructor(private val context: Context) {

    companion object {
        private const val TAG = "XposedClipboard"

        @Volatile
        private var instance: SystemUiClipboardBridge? = null

        /** 在 SystemUI 的 Application 创建后安装桥接；重复调用安全。 */
        fun install(application: Application) {
            synchronized(this) {
                if (instance != null) {
                    return
                }
                val bridge = SystemUiClipboardBridge(application.applicationContext)
                if (bridge.start()) {
                    instance = bridge
                }
            }
        }

        /** 热重载或模块卸载前拆除桥接，释放广播接收器、剪贴板监听与线程。 */
        fun teardown() {
            val current = synchronized(this) { instance.also { instance = null } }
            current?.stop()
        }
    }

    private val executor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "xposed-clipboard-systemui").apply { isDaemon = true }
    }
    private val eventExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "xposed-clipboard-events").apply { isDaemon = true }
    }
    private val clipboardManager =
        context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

    @Volatile
    private var receiverRegistered = false

    @Volatile
    private var stopped = false

    @Volatile
    private var lastAccessWarningAt = 0L

    private val requestReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (stopped || intent.action != P.ACTION_REQUEST) {
                return
            }
            val method = intent.getStringExtra(P.EXTRA_METHOD) ?: return
            val params = intent.getBundleExtra(P.EXTRA_PARAMS) ?: Bundle.EMPTY
            val callback = intent.getExtras()
                ?.getBinder(P.EXTRA_CALLBACK)
                ?.let { IXposedClipboardCallback.Stub.asInterface(it) }
                ?: return
            val pending = goAsync()
            executor.execute {
                val reply = try {
                    handle(method, params)
                } catch (t: Throwable) {
                    Log.w(TAG, "Request $method failed: ${t.javaClass.simpleName}: ${t.message}")
                    errorReply(t)
                }
                try {
                    callback.onReply(reply)
                } catch (_: Throwable) {
                    // App 进程可能已退出，忽略 DeadObjectException。
                } finally {
                    runCatching { pending.finish() }
                }
            }
        }
    }

    private val clipChangedListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (stopped) {
            return@OnPrimaryClipChangedListener
        }
        // Never perform a clipboard Binder read on the framework callback thread.
        // Keep events ordered and notify the app even if content is temporarily denied.
        runCatching {
            eventExecutor.execute {
                if (!stopped) {
                    val type = runCatching { currentClipType() }
                        .getOrDefault(P.EVENT_TYPE_OTHER)
                    sendEvent(type)
                }
            }
        }.onFailure { Log.w(TAG, "Clipboard event dispatch failed: ${it.javaClass.simpleName}") }
    }

    private fun start(): Boolean {
        val manager = clipboardManager
        if (manager == null) {
            Log.w(TAG, "ClipboardManager unavailable in SystemUI")
            return false
        }
        return try {
            // 仅允许持有本应用签名权限的发送方（即本应用自身）发起请求。
            ContextCompat.registerReceiver(
                context,
                requestReceiver,
                IntentFilter(P.ACTION_REQUEST),
                P.PERMISSION_BRIDGE,
                null,
                ContextCompat.RECEIVER_EXPORTED
            )
            receiverRegistered = true
            manager.addPrimaryClipChangedListener(clipChangedListener)
            Log.i(TAG, "SystemUI clipboard bridge started")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start SystemUI clipboard bridge", t)
            stop()
            false
        }
    }

    private fun stop() {
        stopped = true
        if (receiverRegistered) {
            runCatching { context.unregisterReceiver(requestReceiver) }
            receiverRegistered = false
        }
        runCatching { clipboardManager?.removePrimaryClipChangedListener(clipChangedListener) }
        executor.shutdownNow()
        eventExecutor.shutdownNow()
    }

    private fun handle(method: String, params: Bundle): Bundle = when (method) {
        P.METHOD_PING -> Bundle().apply {
            putBoolean(P.KEY_ACTIVE, true)
            putInt(P.KEY_VERSION, P.MODULE_PROTOCOL_VERSION)
            putString(P.KEY_SCOPE_REVISION, expo.modules.xposedclipboard.BuildConfig.SCOPE_SYSTEM_UI_REVISION)
        }
        P.METHOD_HAS_TEXT -> Bundle().apply { putBoolean(P.KEY_VALUE, hasText()) }
        P.METHOD_GET_TEXT -> getText(params)
        P.METHOD_HAS_IMAGE -> Bundle().apply { putBoolean(P.KEY_VALUE, hasImage()) }
        P.METHOD_SAVE_IMAGE -> saveImage(params)
        else -> errorReply(IllegalArgumentException("Unknown method: $method"))
    }

    private fun hasText(): Boolean {
        val description = primaryDescription() ?: return false
        return description.hasMimeType("text/*") ||
            description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
            description.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)
    }

    private fun hasImage(): Boolean {
        val description = primaryDescription() ?: return false
        return description.hasMimeType("image/*") ||
            description.hasMimeType("application/octet-stream")
    }

    /**
     * 读取剪贴板描述；返回 null 时区分"剪贴板为空"与"被系统拒绝访问"，
     * 后者说明 Android 17 ClipboardService 未放行 SystemUI，需要 system_server 钩子。
     */
    private fun primaryDescription(): ClipDescription? {
        val manager = clipboardManager ?: return null
        val description = runCatching { manager.primaryClipDescription }.getOrNull()
        if (description == null && runCatching { manager.hasPrimaryClip() }.getOrDefault(false)) {
            val now = System.currentTimeMillis()
            if (now - lastAccessWarningAt > 10_000L) {
                lastAccessWarningAt = now
                Log.w(TAG, "Clipboard description unavailable while clip exists (access denied?)")
            }
        }
        return description
    }

    private fun getText(params: Bundle): Bundle {
        val clip = runCatching { clipboardManager?.primaryClip }.getOrNull()
        if (clip == null || clip.itemCount == 0) {
            if (clip == null) {
                val now = System.currentTimeMillis()
                if (now - lastAccessWarningAt > 10_000L) {
                    lastAccessWarningAt = now
                    Log.w(TAG, "Clipboard content unavailable (access denied?)")
                }
            }
            return Bundle().apply { putString(P.KEY_TEXT, "") }
        }
        val item = clip.getItemAt(0)
        val text = item.text?.toString()
            ?: item.htmlText?.toString()
            ?: runCatching { item.coerceToText(context).toString() }.getOrDefault("")
        if (!XposedClipboardFiles.shouldTransferTextAsFile(text)) {
            return Bundle().apply { putString(P.KEY_TEXT, text) }
        }
        // 长文本不放入 Binder 回传 Bundle，改由 App 的 ContentProvider 写入应用缓存。
        val tempDir = File(context.cacheDir, "xposed-clipboard").apply { mkdirs() }
        val temp = File(tempDir, "text_${UUID.randomUUID()}.txt")
        try {
            temp.writeText(text, Charsets.UTF_8)
            val destDir = params.getString(P.EXTRA_DEST_DIR)
                ?: throw IllegalArgumentException("Missing text destination")
            val published = publishFile(temp, destDir, "text/plain", P.PROVIDER_METHOD_WRITE_TEXT)
            val path = published.getString(P.KEY_PATH)
                ?: throw IllegalStateException("Text transfer failed")
            return Bundle().apply { putString(P.KEY_TEXT_FILE, path) }
        } finally {
            temp.delete()
        }
    }

    private fun saveImage(params: Bundle): Bundle {
        val clip = clipboardManager?.primaryClip
        if (clip == null || clip.itemCount == 0) {
            return notImageReply()
        }
        val uri = clip.getItemAt(0).uri ?: return notImageReply()
        val mimeType = resolveImageMimeType(uri, clip.description) ?: return notImageReply()
        val tempDir = File(context.cacheDir, "xposed-clipboard").apply { mkdirs() }
        val extension = XposedClipboardFiles.extensionForMimeType(mimeType)
        val temp = File(tempDir, "image_${UUID.randomUUID()}.$extension")
        try {
            val input = context.contentResolver.openInputStream(uri) ?: return notImageReply()
            input.use { source ->
                FileOutputStream(temp).use { target ->
                    XposedClipboardFiles.copyBounded(source, target, P.MAX_TRANSFER_BYTES)
                }
            }
            val destDir = params.getString(P.EXTRA_DEST_DIR)
                ?: throw IllegalArgumentException("Missing image destination")
            val published = publishFile(temp, destDir, mimeType, P.PROVIDER_METHOD_WRITE_FILE)
            val path = published.getString(P.KEY_PATH)
                ?: throw IllegalStateException("Image transfer failed")
            return Bundle().apply {
                putString(P.KEY_FILE_PATH, "file://$path")
                putString(P.KEY_MIME_TYPE, published.getString(P.KEY_MIME_TYPE) ?: mimeType)
                putInt(P.KEY_WIDTH, published.getInt(P.KEY_WIDTH, 0))
                putInt(P.KEY_HEIGHT, published.getInt(P.KEY_HEIGHT, 0))
            }
        } finally {
            temp.delete()
        }
    }

    private fun resolveImageMimeType(uri: Uri, description: ClipDescription?): String? {
        val resolved = runCatching { context.contentResolver.getType(uri) }.getOrNull()
        if (resolved != null && resolved.startsWith("image/")) {
            return resolved
        }
        if (description?.hasMimeType("image/*") == true) {
            for (index in 0 until description.mimeTypeCount) {
                val mime = description.getMimeType(index)
                if (mime.startsWith("image/")) {
                    return mime
                }
            }
            return "image/png"
        }
        return null
    }

    /** 把 SystemUI 缓存中的临时文件通过 App 的 ContentProvider 复制到应用私有目录。 */
    private fun publishFile(source: File, destDir: String, mimeType: String, method: String): Bundle {
        val extras = Bundle().apply {
            putString(P.EXTRA_DEST_DIR, destDir)
            putString(P.EXTRA_MIME_TYPE, mimeType)
        }
        return ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            extras.putParcelable(P.EXTRA_FILE, descriptor)
            val uri = Uri.parse("content://${P.PROVIDER_AUTHORITY}")
            context.contentResolver.call(uri, method, null, extras)
                ?: throw IllegalStateException("Clipboard provider returned no result")
        }
    }

    private fun currentClipType(): String {
        val clip = clipboardManager?.primaryClip ?: return P.EVENT_TYPE_OTHER
        if (clip.itemCount == 0) {
            return P.EVENT_TYPE_OTHER
        }
        val description = clip.description
        if (description?.hasMimeType("image/*") == true ||
            description?.hasMimeType("application/octet-stream") == true
        ) {
            return P.EVENT_TYPE_IMAGE
        }
        if (description?.hasMimeType("text/*") == true) {
            return P.EVENT_TYPE_TEXT
        }
        val item = clip.getItemAt(0)
        return when {
            item.text != null -> P.EVENT_TYPE_TEXT
            item.uri != null -> P.EVENT_TYPE_IMAGE
            else -> P.EVENT_TYPE_OTHER
        }
    }

    private fun sendEvent(type: String) {
        try {
            val intent = Intent(P.ACTION_EVENT).apply {
                `package` = P.APP_PACKAGE
                putExtra(P.EXTRA_EVENT_TYPE, type)
            }
            if (Build.VERSION.SDK_INT >= 34) {
                val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
                context.sendBroadcast(intent, null, options)
            } else {
                context.sendBroadcast(intent)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to send clipboard event: ${t.javaClass.simpleName}")
        }
    }

    private fun notImageReply(): Bundle = Bundle().apply {
        putString(P.KEY_ERROR, P.ERROR_NOT_IMAGE)
    }

    private fun errorReply(t: Throwable): Bundle = Bundle().apply {
        putString(P.KEY_ERROR, t.message ?: t.javaClass.simpleName)
    }
}
