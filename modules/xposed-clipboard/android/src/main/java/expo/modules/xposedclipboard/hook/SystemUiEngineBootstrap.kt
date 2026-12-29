package expo.modules.xposedclipboard.hook

import android.app.Application
import android.os.Bundle
import android.util.Log
import expo.modules.xposedclipboard.XposedClipboardProtocol
import io.github.erenche.syncclipboard.bridge.BridgeKeys
import io.github.erenche.syncclipboard.bridge.ConfigRevisionPolicy
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import io.github.erenche.syncclipboard.common.Prefs
import io.github.erenche.syncclipboard.common.model.AppConfig
import io.github.erenche.syncclipboard.xposed.sync.SyncEngine
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * SystemUI 进程中的轻量引导器。
 *
 * 只注册配置下发与状态查询的桥接路由，不加载 Room / Ktor / Keystore，也不启动同步协程；
 * 收到首个“启用引擎”的配置后才初始化 [SyncEngine]。这样未使用 SystemUI 引擎模式的用户
 * 不会为 SystemUI 启动增加额外开销，同时仍能正常响应应用的配置推送与在线检测。
 */
internal object SystemUiEngineBootstrap {
    private const val TAG = "XposedEngineBootstrap"
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    @Volatile
    private var installed = false

    fun install(application: Application) {
        if (installed) {
            return
        }
        runCatching {
            SyncClipboardBridge.routing(application) {
                onQuery(BridgeKeys.APPLY_CONFIG) {
                    reply(applyConfig(application, data))
                }
                onQuery(BridgeKeys.GET_SYNC_STATUS) {
                    reply(
                        Bundle().apply {
                            putBoolean("available", true)
                            putBoolean("connected", false)
                            putBoolean("running", false)
                            putBoolean("pollingActive", false)
                            putBoolean("signalRConnected", false)
                            putLong("lastSyncTime", 0L)
                        }
                    )
                }
                onQuery(BridgeKeys.GET_CONFIG) {
                    val configJson = runCatching {
                        json.encodeToString(AppConfig.serializer(), Prefs.loadConfig(application))
                    }.getOrNull()
                    reply(Bundle().apply { if (configJson != null) putString("config", configJson) })
                }
            }
            installed = true
            Log.i(TAG, "SystemUI engine bootstrap installed")
        }.onFailure {
            Log.w(TAG, "Bootstrap install failed: ${it.javaClass.simpleName}")
        }
    }

    fun teardown() {
        if (!installed) {
            return
        }
        installed = false
        runCatching { SyncClipboardBridge.teardown() }
    }

    /**
     * 按最后一次持久化配置恢复引擎：热重载或 SystemUI 重建后调用。
     * 前台时最后一次下发的是禁用配置，因此不会启动；后台时为启用配置，自动接管同步。
     */
    fun restore(application: Application) {
        val isSystemUiMainProcess = application.packageName == XposedClipboardProtocol.SYSTEM_UI_PACKAGE &&
            Application.getProcessName() == XposedClipboardProtocol.SYSTEM_UI_PACKAGE
        if (!isSystemUiMainProcess) {
            return
        }
        if (SyncEngine.isInitialized()) {
            return
        }
        runCatching {
            val config = Prefs.loadConfig(application)
            if (config.appMode == ModuleMode.NON_ROOT) {
                // 非 root 模式：不安装剪贴板桥、不启动引擎（bootstrap 保留以接收后续模式切换）。
                SystemUiClipboardBridge.teardown()
                Log.i(TAG, "Non-root mode: SystemUI hooks not installed")
                return
            }
            runCatching { SystemUiClipboardBridge.install(application) }
                .onFailure { Log.w(TAG, "Clipboard bridge install failed: ${it.javaClass.simpleName}") }
            if (!config.enableAutoSync || config.servers.isEmpty()) {
                return
            }
            if (SyncEngine.isInitialized()) {
                return
            }
            SyncEngine.getInstance().initialize(application)
            Log.i(TAG, "SystemUI engine restored from persisted config")
        }.onFailure {
            if (SyncEngine.isInitialized()) {
                runCatching { SyncEngine.getInstance().shutdown() }
            }
            Log.w(TAG, "Engine restore failed: ${it.javaClass.simpleName}")
        }
    }

    private fun applyConfig(application: Application, data: Bundle): Bundle {
        val revision = data.getLong("revision", 0)
        val prefs = Prefs.getPrefs(application)
        val applied = prefs.getLong("applied_app_revision", 0)
        return try {
            check(ConfigRevisionPolicy.accepts(revision, applied))
            val raw = requireNotNull(data.getString("config"))
            val next = json.decodeFromString(AppConfig.serializer(), raw)
            val rootMode = next.appMode != ModuleMode.NON_ROOT
            Prefs.saveConfig(application, next)
            if (rootMode) {
                runCatching { SystemUiClipboardBridge.install(application) }
                    .onFailure { Log.w(TAG, "Clipboard bridge install failed: ${it.javaClass.simpleName}") }
            } else {
                // 非 root 模式：拆除剪贴板桥与引擎；shutdown 会拆除 bridge 路由，需重装轻量引导器。
                runCatching { SystemUiClipboardBridge.teardown() }
                if (SyncEngine.isInitialized()) {
                    runCatching { SyncEngine.getInstance().shutdown() }
                    installed = false
                    install(application)
                }
            }
            val shouldStart = rootMode && next.enableAutoSync && next.servers.isNotEmpty()
            if (shouldStart) {
                // 配置已持久化：SyncEngine.initialize 会加载该配置、接管 APPLY_CONFIG 路由并启动同步。
                try {
                    SyncEngine.getInstance().initialize(application)
                } catch (t: Throwable) {
                    // 初始化半途失败时完整拆除，避免残留半初始化状态导致后续无法重试。
                    if (SyncEngine.isInitialized()) {
                        runCatching { SyncEngine.getInstance().shutdown() }
                    }
                    throw t
                }
            }
            check(prefs.edit().putLong("applied_app_revision", revision).commit())
            Bundle().apply {
                putBoolean("applied", true)
                putLong("revision", revision)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Config not applied: ${e.javaClass.simpleName}")
            Bundle().apply {
                putBoolean("applied", false)
                putLong("revision", applied)
                if (Prefs.configStorageError) {
                    putString("error", "storage_unavailable")
                }
            }
        }
    }
}
