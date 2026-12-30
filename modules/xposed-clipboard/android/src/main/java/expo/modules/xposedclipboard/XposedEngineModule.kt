package expo.modules.xposedclipboard

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.core.content.ContextCompat
import expo.modules.kotlin.Promise
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import expo.modules.nativeutil.NativeLogger
import expo.modules.xposedclipboard.hook.ModuleMode
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.BridgeSecurity
import io.github.erenche.syncclipboard.bridge.LocalNetworkAccessBridge
import io.github.erenche.syncclipboard.common.model.AppConfig
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.io.File
import java.util.concurrent.ExecutorService
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

/** 连接 LSPosed 服务以写入模块远程偏好（运行模式）。API 26+ 才初始化，低版本不加载。 */
private object EngineFrameworkConnection : XposedServiceHelper.OnServiceListener {
    @Volatile
    var service: XposedService? = null
        private set

    init {
        XposedServiceHelper.registerListener(this)
    }

    override fun onServiceBind(service: XposedService) {
        if (runCatching { service.apiVersion >= 102 }.getOrDefault(false)) {
            this.service = service
        }
    }

    override fun onServiceDied(service: XposedService) {
        if (this.service === service) {
            this.service = null
        }
    }
}

/**
 * App 进程侧的 SystemUI 后台引擎控制接口。
 *
 * 通过移植自 syncclipboard-xposed 的签名权限广播桥接，把应用当前配置下发给运行在
 * SystemUI 中的 SyncEngine，并可查询状态、触发同步、读写引擎历史或清空引擎数据。
 * 引擎事件（剪贴板变化/同步状态/操作结果/历史同步完成）通过 [onEngineEvent] 转发给 JS。
 */
class XposedEngineModule : Module() {
    @Volatile
    private var cachedContext: Context? = null

    @Volatile
    private var eventReceiver: BroadcastReceiver? = null

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    private fun resolveContext(): Context? {
        val context = appContext.reactContext?.applicationContext ?: cachedContext
        if (context != null) {
            cachedContext = context
        }
        return context
    }

    override fun definition() = ModuleDefinition {
        Name("XposedEngineModule")

        Events("onEngineEvent")

        OnCreate {
            cachedContext = appContext.reactContext?.applicationContext
            registerEngineEventReceiver()
        }

        OnDestroy {
            unregisterEngineEventReceiver()
        }

        AsyncFunction("isEngineAvailable") { promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(false)
                return@AsyncFunction
            }
            WORKER.execute {
                val reply = request(context, BridgeKeys.GET_SYNC_STATUS, Bundle.EMPTY, 900)
                // 引导器（引擎未启动）返回 available=true，引擎已启动时返回 running=true。
                val available = reply != null &&
                    (reply.getBoolean("running", false) || reply.getBoolean("available", false))
                NativeLogger.diagnostic(
                    "engine",
                    "connect",
                    if (available) "ok" else "unavailable",
                    "lsposed"
                )
                promise.resolve(available)
            }
        }

        AsyncFunction("applyConfig") { configJson: String, revision: Double, promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(mapOf("applied" to false, "error" to "no_context"))
                return@AsyncFunction
            }
            WORKER.execute {
                // 配置中的局域网兼容开关同步下发给 system_server（Android 17+ 生效）。
                runCatching {
                    val parsed = json.decodeFromString(AppConfig.serializer(), configJson)
                    LocalNetworkAccessBridge.send(context, parsed.enableSystemUiLocalNetworkAccess)
                    // 把运行模式写入 LSPosed 远程偏好，供 SystemUI/system_server/Gboard 钩子按模式启停。
                    writeAppMode(if (parsed.appMode == ModuleMode.NON_ROOT) ModuleMode.NON_ROOT else ModuleMode.ROOT)
                }
                val payload = Bundle().apply {
                    putString("config", configJson)
                    putLong("revision", revision.toLong())
                }
                val reply = request(context, BridgeKeys.APPLY_CONFIG, payload, 4_500)
                if (reply == null) {
                    NativeLogger.diagnostic("engine", "apply", "unavailable", "lsposed")
                    promise.resolve(mapOf("applied" to false, "revision" to 0L, "error" to "unavailable"))
                } else {
                    NativeLogger.diagnostic(
                        "engine",
                        "apply",
                        if (reply.getBoolean("applied", false)) "ok" else "failed",
                        "lsposed"
                    )
                    promise.resolve(
                        mapOf(
                            "applied" to reply.getBoolean("applied", false),
                            "revision" to reply.getLong("revision", 0L),
                            "error" to (reply.getString("error") ?: "")
                        )
                    )
                }
            }
        }

        AsyncFunction("getStatus") { promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(emptyStatus())
                return@AsyncFunction
            }
            WORKER.execute {
                val reply = request(context, BridgeKeys.GET_SYNC_STATUS, Bundle.EMPTY, 1_500)
                NativeLogger.diagnostic(
                    "engine",
                    "refresh",
                    if (reply == null) "unavailable" else "ok",
                    "lsposed"
                )
                if (reply == null) {
                    promise.resolve(emptyStatus())
                } else {
                    promise.resolve(
                        mapOf(
                            "available" to true,
                            "connected" to reply.getBoolean("connected", false),
                            "running" to reply.getBoolean("running", false),
                            "pollingActive" to reply.getBoolean("pollingActive", false),
                            "signalRConnected" to reply.getBoolean("signalRConnected", false),
                            "lastSyncTime" to reply.getLong("lastSyncTime", 0L),
                            "overview" to (reply.getString("overview") ?: "")
                        )
                    )
                }
            }
        }

        AsyncFunction("triggerSync") { promise: Promise ->
            sendCommand(resolveContext(), BridgeKeys.TRIGGER_SYNC)
            NativeLogger.diagnostic("engine", "start", "ok", "lsposed")
            promise.resolve(true)
        }

        AsyncFunction("isLocalUploadEcho") { serverId: String, hash: String, promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(false)
                return@AsyncFunction
            }
            WORKER.execute {
                val reply = request(context, BridgeKeys.IS_LOCAL_UPLOAD_ECHO, Bundle().apply {
                    putString("serverId", serverId)
                    putString("hash", hash)
                }, 1_800)
                promise.resolve(reply?.getBoolean("matches") == true)
            }
        }

        AsyncFunction("uploadNow") { promise: Promise ->
            sendCommand(resolveContext(), BridgeKeys.UPLOAD_NOW)
            NativeLogger.diagnostic("engine", "start", "ok", "lsposed")
            promise.resolve(true)
        }

        AsyncFunction("clearEngineData") { promise: Promise ->
            sendCommand(resolveContext(), BridgeKeys.CLEAR_ENGINE_DATA)
            NativeLogger.diagnostic("engine", "clear", "ok", "lsposed")
            promise.resolve(true)
        }

        AsyncFunction("getLogs") { promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve("")
                return@AsyncFunction
            }
            WORKER.execute {
                val reply = request(context, BridgeKeys.GET_LOGS, Bundle.EMPTY, 1_500)
                NativeLogger.diagnostic(
                    "engine",
                    "read",
                    if (reply == null) "unavailable" else "ok",
                    "lsposed"
                )
                promise.resolve(reply?.getString("logs") ?: "")
            }
        }

        AsyncFunction("getConfig") { promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve("")
                return@AsyncFunction
            }
            WORKER.execute {
                val reply = request(context, BridgeKeys.GET_CONFIG, Bundle.EMPTY, 1_500)
                promise.resolve(reply?.getString("config") ?: "")
            }
        }

        AsyncFunction("getCurrentClipboard") { forceFetch: Boolean, promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(emptyMap<String, Any>())
                return@AsyncFunction
            }
            WORKER.execute {
                val reply = request(
                    context,
                    BridgeKeys.GET_CURRENT_CLIPBOARD,
                    Bundle().apply { putBoolean("forceFetch", forceFetch) },
                    3_000
                )
                if (reply == null) {
                    promise.resolve(emptyMap<String, Any>())
                } else {
                    promise.resolve(
                        mapOf(
                            "profile" to (reply.getString("profile") ?: ""),
                            "filePath" to (reply.getString("filePath") ?: "")
                        )
                    )
                }
            }
        }

        AsyncFunction("testConnection") { serverJson: String, promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(mapOf("success" to false, "error" to "unavailable"))
                return@AsyncFunction
            }
            WORKER.execute {
                val reply = request(
                    context,
                    BridgeKeys.TEST_CONNECTION,
                    Bundle().apply { putString("server", serverJson) },
                    15_000
                )
                NativeLogger.diagnostic(
                    "engine",
                    "connect",
                    if (reply?.getBoolean("success", false) == true) "ok" else "failed",
                    "lsposed"
                )
                promise.resolve(
                    mapOf(
                        "success" to (reply?.getBoolean("success", false) ?: false),
                        "rootNetwork" to (reply?.getBoolean("rootNetwork", false) ?: false),
                        "error" to (reply?.getString("error") ?: if (reply == null) "unavailable" else "")
                    )
                )
            }
        }

        AsyncFunction("uploadText") { text: String, verificationCode: Boolean, promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(false)
                return@AsyncFunction
            }
            WORKER.execute {
                // 引擎受理后返回 accepted=true；未启用/不可达时返回 false，调用方回退应用内上传。
                val reply = request(
                    context,
                    BridgeKeys.UPLOAD_TEXT,
                    Bundle().apply {
                        putString("text", text)
                        putBoolean("verificationCode", verificationCode)
                    },
                    2_000
                )
                promise.resolve(reply?.getBoolean("accepted", false) ?: false)
            }
        }

        AsyncFunction("registerUploaded") { fileUri: String, fileName: String, isImage: Boolean, fileSize: Double, serverKey: String, promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(false)
                return@AsyncFunction
            }
            WORKER.execute {
                val payload = Bundle().apply {
                    putString("fileUri", fileUri)
                    putString("fileName", fileName)
                    putBoolean("isImage", isImage)
                    putLong("fileSize", fileSize.toLong())
                    if (serverKey.isNotBlank()) putString("serverKey", serverKey)
                }
                sendCommandWithPayload(context, BridgeKeys.REGISTER_UPLOADED, payload)
                promise.resolve(true)
            }
        }

        AsyncFunction("getHistory") { promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve("[]")
                return@AsyncFunction
            }
            WORKER.execute {
                val reply = request(context, BridgeKeys.GET_HISTORY, Bundle.EMPTY, 4_000)
                promise.resolve(reply?.getString("items") ?: "[]")
            }
        }

        AsyncFunction("getHistoryPaged") { offset: Double, limit: Double, searchText: String, typeFilter: String, promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(mapOf("items" to "[]", "totalCount" to 0))
                return@AsyncFunction
            }
            WORKER.execute {
                val payload = Bundle().apply {
                    putInt("offset", offset.toInt())
                    putInt("limit", limit.toInt())
                    if (searchText.isNotBlank()) putString("searchText", searchText)
                    if (typeFilter.isNotBlank()) putString("typeFilter", typeFilter)
                }
                val reply = request(context, BridgeKeys.GET_HISTORY_PAGED, payload, 4_000)
                promise.resolve(
                    mapOf(
                        "items" to (reply?.getString("items") ?: "[]"),
                        "totalCount" to (reply?.getInt("totalCount", 0) ?: 0)
                    )
                )
            }
        }

        AsyncFunction("forceSyncHistory") { promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(mapOf("started" to false, "error" to "unavailable"))
                return@AsyncFunction
            }
            WORKER.execute {
                val reply = request(context, BridgeKeys.FORCE_SYNC_HISTORY, Bundle.EMPTY, 3_000)
                promise.resolve(
                    mapOf(
                        "started" to (reply?.getBoolean("started", false) ?: false),
                        "error" to (reply?.getString("error") ?: "")
                    )
                )
            }
        }

        AsyncFunction("updateHistoryItem") { id: String, action: String, promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(false)
                return@AsyncFunction
            }
            WORKER.execute {
                sendCommandWithPayload(
                    context,
                    BridgeKeys.UPDATE_HISTORY_ITEM,
                    Bundle().apply {
                        putString("id", id)
                        putString("action", action)
                    }
                )
                promise.resolve(true)
            }
        }

        AsyncFunction("deleteHistoryItem") { id: String, promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(false)
                return@AsyncFunction
            }
            WORKER.execute {
                sendCommandWithPayload(
                    context,
                    BridgeKeys.DELETE_HISTORY_ITEM,
                    Bundle().apply { putString("id", id) }
                )
                promise.resolve(true)
            }
        }

        AsyncFunction("clearHistory") { promise: Promise ->
            sendCommand(resolveContext(), BridgeKeys.CLEAR_HISTORY)
            promise.resolve(true)
        }

        AsyncFunction("clearLogs") { promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(false)
                return@AsyncFunction
            }
            WORKER.execute {
                val reply = request(context, BridgeKeys.CLEAR_LOGS, Bundle.EMPTY, 1_500)
                promise.resolve(reply?.getBoolean("success", false) ?: false)
            }
        }

        AsyncFunction("getEngineStorageSize") { promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(0.0)
                return@AsyncFunction
            }
            WORKER.execute {
                val reply = request(context, BridgeKeys.GET_ENGINE_STORAGE_SIZE, Bundle.EMPTY, 1_500)
                promise.resolve((reply?.getLong("bytes", 0L) ?: 0L).toDouble())
            }
        }

        AsyncFunction("getDownloadedFile") { fileName: String, hash: String, promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(null)
                return@AsyncFunction
            }
            WORKER.execute {
                val payload = Bundle().apply {
                    putString("fileName", fileName)
                    if (hash.isNotBlank()) putString("hash", hash)
                }
                val reply = request(context, BridgeKeys.GET_DOWNLOADED_FILE, payload, 6_000)
                promise.resolve(reply?.let { saveDescriptor(context, it, fileName) })
            }
        }

        AsyncFunction("getHistoryAttachment") { serverKey: String, id: String, promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(null)
                return@AsyncFunction
            }
            WORKER.execute {
                val payload = Bundle().apply {
                    if (serverKey.isNotBlank()) putString("serverKey", serverKey)
                    putString("id", id)
                }
                val reply = request(context, BridgeKeys.GET_HISTORY_ATTACHMENT, payload, 16_000)
                promise.resolve(reply?.let { saveDescriptor(context, it, "history-$id") })
            }
        }

        AsyncFunction("setSystemUiLocalNetworkAccess") { enabled: Boolean, promise: Promise ->
            val context = resolveContext()
            if (context != null) {
                runCatching { LocalNetworkAccessBridge.send(context, enabled) }
            }
            promise.resolve(true)
        }

        AsyncFunction("getSystemUiLocalNetworkAccessStatus") { promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(emptyMap<String, Any>())
                return@AsyncFunction
            }
            WORKER.execute {
                val reply = runCatching { runBlocking { LocalNetworkAccessBridge.status(context) } }
                    .getOrDefault(Bundle.EMPTY)
                if (reply.isEmpty) {
                    promise.resolve(mapOf("supported" to (Build.VERSION.SDK_INT >= 37)))
                } else {
                    promise.resolve(
                        mapOf(
                            "supported" to (Build.VERSION.SDK_INT >= 37),
                            "running" to reply.getBoolean("running", false),
                            "enabled" to reply.getBoolean("enabled", false),
                            "storageFailed" to reply.getBoolean("storageFailed", false),
                            "backend" to reply.getBoolean("backend", false),
                            "writer" to reply.getBoolean("writer", false),
                            "handler" to reply.getBoolean("handler", false),
                            "granted" to reply.getBoolean("granted", false),
                            "verified" to reply.getBoolean("verified", false),
                            "readbackFailed" to reply.getBoolean("readbackFailed", false)
                        )
                    )
                }
            }
        }
    }

    private fun registerEngineEventReceiver() {
        val context = resolveContext() ?: return
        if (eventReceiver != null) {
            return
        }
        runCatching {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    if (!BridgeSecurity.isTrustedSender(ctx, this, BridgeSecurity.PERMISSION_SYSTEM_EVENT)) {
                        return
                    }
                    val payload = HashMap<String, Any>()
                    payload["type"] = intent.action ?: return
                    intent.getStringExtra("action")?.let { payload["action"] = it }
                    if (intent.hasExtra("success")) payload["success"] = intent.getBooleanExtra("success", false)
                    intent.getStringExtra("message")?.let { payload["message"] = it }
                    if (intent.hasExtra("fetched")) payload["fetched"] = intent.getIntExtra("fetched", 0)
                    if (intent.hasExtra("count")) payload["count"] = intent.getIntExtra("count", 0)
                    intent.getStringExtra("error")?.let { payload["error"] = it }
                    runCatching { sendEvent("onEngineEvent", payload) }
                }
            }
            val filter = IntentFilter().apply {
                addAction(BridgeKeys.EVENT_CLIPBOARD_CHANGED)
                addAction(BridgeKeys.EVENT_SYNC_STATE_CHANGED)
                addAction(BridgeKeys.EVENT_ACTION_RESULT)
                addAction(BridgeKeys.EVENT_HISTORY_SYNC_COMPLETED)
                addAction(BridgeKeys.EVENT_TRANSFER_PROGRESS)
            }
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                null,
                null,
                ContextCompat.RECEIVER_EXPORTED
            )
            eventReceiver = receiver
        }.onFailure {
            NativeLogger.w("XposedEngineModule", "Failed to register engine event receiver: ${it.javaClass.simpleName}")
        }
    }

    private fun unregisterEngineEventReceiver() {
        val context = resolveContext()
        val receiver = eventReceiver ?: return
        eventReceiver = null
        runCatching { context?.unregisterReceiver(receiver) }
    }

    /** 把引擎回传的 ParcelFileDescriptor 内容落盘到应用缓存目录，返回路径与大小。 */
    private fun saveDescriptor(context: Context, reply: Bundle, fallbackName: String): Map<String, Any>? {
        val pfd = if (Build.VERSION.SDK_INT >= 33) {
            reply.getParcelable("pfd", ParcelFileDescriptor::class.java)
        } else {
            @Suppress("DEPRECATION")
            reply.getParcelable<ParcelFileDescriptor>("pfd")
        } ?: return null
        return try {
            val safeName = fallbackName.substringAfterLast('/').substringAfterLast('\\')
                .ifBlank { "attachment" }
            val dir = File(context.cacheDir, "engine-attachments").apply { mkdirs() }
            val target = File(dir, safeName)
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                target.outputStream().buffered().use { output -> input.copyTo(output) }
            }
            mapOf(
                "path" to target.absolutePath,
                "size" to target.length().toDouble()
            )
        } catch (t: Throwable) {
            runCatching { pfd.close() }
            NativeLogger.w("XposedEngineModule", "Failed to save engine attachment: ${t.javaClass.simpleName}")
            null
        }
    }

    /** 写入 LSPosed 远程偏好；未连接 LSPosed 服务（非 root 设备/未启用模块）时静默忽略。 */
    private fun writeAppMode(mode: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }
        runCatching {
            val prefs = EngineFrameworkConnection.service?.getRemotePreferences(ModuleMode.GROUP) ?: return
            prefs.edit().putString(ModuleMode.KEY, mode).commit()
        }
    }

    private fun emptyStatus(): Map<String, Any> = mapOf(
        "available" to false,
        "connected" to false,
        "running" to false,
        "pollingActive" to false,
        "signalRConnected" to false,
        "lastSyncTime" to 0L,
        "overview" to ""
    )

    private val WORKER: ExecutorService get() = XposedEngineBridge.WORKER

    private fun sendCommand(context: Context?, key: String) {
        XposedEngineBridge.send(context, key)
    }

    private fun sendCommandWithPayload(context: Context, key: String, payload: Bundle) {
        XposedEngineBridge.send(context, key, payload)
    }

    private fun request(context: Context, key: String, payload: Bundle, timeoutMs: Long): Bundle? =
        XposedEngineBridge.request(context, key, payload, timeoutMs)
}
