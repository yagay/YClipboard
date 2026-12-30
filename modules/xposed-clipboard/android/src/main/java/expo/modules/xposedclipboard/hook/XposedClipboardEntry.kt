package expo.modules.xposedclipboard.hook

import android.app.Application
import android.util.Log
import androidx.annotation.Keep
import expo.modules.xposedclipboard.XposedClipboardProtocol
import expo.modules.xposedclipboard.gboard.GboardHistoryRules
import expo.modules.xposedclipboard.gboard.GboardHooks
import expo.modules.xposedclipboard.gboard.GboardPolicy
import io.github.erenche.syncclipboard.common.util.Logger
import io.github.erenche.syncclipboard.xposed.hook.SystemLocalNetworkHooker
import io.github.erenche.syncclipboard.xposed.hook.SystemNotificationHooker
import io.github.erenche.syncclipboard.xposed.sync.SyncEngine
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface

/**
 * LSPosed 模块入口（libxposed API 102）。
 *
 * 模块作用域固定为 com.android.systemui、com.google.android.inputmethod.latin 与 system
 * （见 META-INF/xposed/scope.list）：
 * - SystemUI：安装 [SystemUiClipboardBridge] 提供后台剪贴板事件与读取，并安装
 *   [SystemUiEngineBootstrap] 作为纯 SystemUI 后台同步引擎（移植自 syncclipboard-xposed）的
 *   懒加载入口：只有收到启用配置后才初始化 [SyncEngine]；
 * - system_server：安装通知验证码截获器（[SystemNotificationHooker]）与 Android 17
 *   局域网权限补充钩子（[SystemLocalNetworkHooker]）；
 * - Gboard：安装 [GboardHooks]，提供原生历史保留、敏感保护、历史交换、手动导入、
 *   空格快滑切换语言、按键上滑输入符号、隐藏逗号长按表情等可选增强。
 *
 * App 进程本身不加载本类，而是通过 XposedClipboardModule / GboardSettingsModule 与钩子通信。
 */
@Keep
class XposedClipboardEntry : XposedModule() {

    companion object {
        private const val TAG = "XposedClipboard"
    }

    @Volatile
    private var gboard: GboardHooks? = null

    @Volatile
    private var systemServerProcess = false

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        systemServerProcess = param.processName == "system_server"
        Log.i(TAG, "Xposed clipboard module loaded in ${param.processName}")
        attachFrameworkLogSink()
    }

    /** 让同步引擎的 Info/Warn/Error 日志同时写入 LSPosed 框架日志，便于通过 root 采集模块日志。 */
    private fun attachFrameworkLogSink() {
        Logger.frameworkSink = { levelChar, tag, message, throwable ->
            val level = when (levelChar) {
                'W' -> Log.WARN
                'E' -> Log.ERROR
                else -> Log.INFO
            }
            if (throwable != null) {
                log(level, "SyncClipboard", "[$tag] $message", throwable)
            } else {
                log(level, "SyncClipboard", "[$tag] $message")
            }
        }
    }

    override fun onPackageLoaded(param: XposedModuleInterface.PackageLoadedParam) {
        if (param.packageName != XposedClipboardProtocol.SYSTEM_UI_PACKAGE) {
            return
        }
        // SystemUI 默认禁止明文 HTTP，钩住网络安全策略以支持局域网自建 http:// 服务器。
        hookCleartextTrafficPermitted()
        hookApplicationOnCreate(param)
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (param.packageName != GboardPolicy.PACKAGE || !param.isFirstPackage) {
            return
        }
        if (!isRootMode()) {
            Log.i(TAG, "Non-root mode: skip Gboard hooks")
            return
        }
        runCatching {
            GboardHooks(this).also { hooks ->
                gboard = hooks
                hooks.install(param.classLoader)
            }
        }.onFailure {
            Log.w(TAG, "Failed to install Gboard hooks: ${it.javaClass.simpleName}")
        }
    }

    private fun hookApplicationOnCreate(param: XposedModuleInterface.PackageLoadedParam) {
        val targetName = param.applicationInfo.className ?: Application::class.java.name
        val hooked = runCatching {
            val targetClass = param.defaultClassLoader.loadClass(targetName)
            val onCreate = targetClass.getDeclaredMethod("onCreate")
            hook(onCreate).intercept { chain ->
                val result = chain.proceed()
                val application = chain.thisObject as? Application
                if (application != null) {
                    installSystemUi(application)
                }
                result
            }
            true
        }.getOrDefault(false)
        if (hooked) {
            return
        }
        // 兜底：Hook 通用 Application#onCreate，只在本进程为 SystemUI 时安装桥接。
        runCatching {
            val onCreate = Application::class.java.getDeclaredMethod("onCreate")
            hook(onCreate).intercept { chain ->
                val result = chain.proceed()
                val application = chain.thisObject as? Application
                if (application?.packageName == XposedClipboardProtocol.SYSTEM_UI_PACKAGE) {
                    installSystemUi(application)
                }
                result
            }
        }.onFailure {
            Log.w(TAG, "Failed to hook Application.onCreate: ${it.javaClass.simpleName}")
        }
    }

    override fun onSystemServerStarting(param: XposedModuleInterface.SystemServerStartingParam) {
        systemServerProcess = true
        if (!isRootMode()) {
            Log.i(TAG, "Non-root mode: skip system_server hooks")
            return
        }
        runCatching { SystemLocalNetworkHooker.install(this, param.classLoader) }
            .onFailure { Log.w(TAG, "SystemUI local-network hook unavailable: ${it.javaClass.simpleName}") }
        try {
            SystemNotificationHooker.install(this, param.classLoader)
        } catch (t: Throwable) {
            Log.e(TAG, "SystemNotificationHooker.install failed: ${t.javaClass.simpleName}")
        }
        // 放行 SystemUI 与本应用在后台读取剪贴板（Android 10+ ClipboardService 限制）。
        runCatching { SystemClipboardAccessHooker.install(this, param.classLoader) { isRootMode() } }
            .onFailure { Log.w(TAG, "SystemClipboardAccessHooker.install failed: ${it.javaClass.simpleName}") }
    }

    override fun onHotReloading(param: XposedModuleInterface.HotReloadingParam): Boolean {
        if (systemServerProcess) {
            // system_server：保存系统类加载器、BPF 后端与网络权限状态，拆除通知钩子供热重载恢复。
            return runCatching {
                val state = hashMapOf<String, Any>(
                    "localNetwork" to SystemLocalNetworkHooker.detachForReload()
                )
                SystemNotificationHooker.bootClassLoader?.let { state["bootLoader"] = it }
                SystemNotificationHooker.unhook()
                SystemClipboardAccessHooker.unhook()
                param.setSavedInstanceState(state)
                true
            }.getOrDefault(false)
        }
        val hooks = gboard
        if (hooks != null) {
            // Gboard 进程：有界请求/动态定位进行中时拒绝热重载，避免新旧两代并存。
            val stopped = runCatching { hooks.stop() }.getOrDefault(false)
            if (!stopped) {
                return false
            }
            gboard = null
            return true
        }
        return runCatching {
            // SystemUI 进程：先完整拆除同步引擎（协程、SignalR、数据库、IPC 路由），再拆除剪贴板桥接。
            if (SyncEngine.isInitialized()) {
                SyncEngine.getInstance().shutdown()
            }
            SystemUiEngineBootstrap.teardown()
            SystemUiClipboardBridge.teardown()
            Log.i(TAG, "SystemUI reload teardown completed")
            true
        }.onFailure { Log.w(TAG, "SystemUI reload teardown failed: ${it.javaClass.simpleName}") }.getOrDefault(false)
    }

    override fun onHotReloaded(param: XposedModuleInterface.HotReloadedParam) {
        super.onHotReloaded(param)
        attachFrameworkLogSink()
        if (systemServerProcess || param.isSystemServer()) {
            systemServerProcess = true
            runCatching {
                val saved = param.getSavedInstanceState() as? Map<*, *>
                val loader = saved?.get("bootLoader") as? ClassLoader ?: saved as? ClassLoader
                SystemLocalNetworkHooker.install(this, loader, saved?.get("localNetwork") as? Map<*, *>)
                SystemNotificationHooker.install(this, loader)
                SystemClipboardAccessHooker.install(this, loader) { isRootMode() }
            }.onFailure { Log.w(TAG, "system_server hook reinstall failed: ${it.javaClass.simpleName}") }
            return
        }
        if (GboardHistoryRules.isGboardProcess(param.processName)) {
            if (!isRootMode()) {
                Log.i(TAG, "Non-root mode: skip Gboard hooks (hot reload)")
                return
            }
            runCatching {
                val application = currentApplication() ?: return@runCatching
                if (application.packageName == GboardPolicy.PACKAGE) {
                    GboardHooks(this).also { hooks ->
                        gboard = hooks
                        hooks.install(application.classLoader, application)
                    }
                }
            }.onFailure {
                Log.w(TAG, "Failed to reinstall Gboard hooks: ${it.javaClass.simpleName}")
            }
            return
        }
        if (param.processName != XposedClipboardProtocol.SYSTEM_UI_PACKAGE) {
            return
        }
        // 热重载会卸载旧 Hook，需要重新安装明文流量钩子并重建桥接与引擎。
        hookCleartextTrafficPermitted()
        // 热重载不会重放 Application 生命周期，直接取当前进程的 Application 重新安装。
        val application = currentApplication()
        if (application?.packageName != XposedClipboardProtocol.SYSTEM_UI_PACKAGE) {
            Log.w(TAG, "SystemUI reload restore skipped: application unavailable")
            return
        }
        installSystemUi(application)
        Log.i(TAG, "SystemUI reload restore requested; awaiting app-side bridge verification")
    }

    private fun installSystemUi(application: Application) {
        installEngineBootstrap(application)
        // 按最后一次持久化配置决定是否安装剪贴板桥并恢复引擎（非 root 模式不安装任何钩子）。
        SystemUiEngineBootstrap.restore(application)
    }

    /** 读取 LSPosed 远程偏好中的运行模式；App 未写入时按 root 兼容旧行为。 */
    private fun isRootMode(): Boolean =
        runCatching { ModuleMode.isRoot(getRemotePreferences(ModuleMode.GROUP)) }.getOrDefault(true)

    private fun installEngineBootstrap(application: Application) {
        val isSystemUiMainProcess = application.packageName == XposedClipboardProtocol.SYSTEM_UI_PACKAGE &&
            Application.getProcessName() == XposedClipboardProtocol.SYSTEM_UI_PACKAGE
        if (!isSystemUiMainProcess) {
            return
        }
        SystemUiEngineBootstrap.install(application)
    }

    /** 钩住 NetworkSecurityPolicy.isCleartextTrafficPermitted，允许 SystemUI 访问 http:// 服务器。 */
    private fun hookCleartextTrafficPermitted() {
        runCatching {
            val clazz = Class.forName("android.security.NetworkSecurityPolicy")
            val noArg = clazz.getDeclaredMethod("isCleartextTrafficPermitted")
            hook(noArg).intercept { true }
            val withHost = clazz.getDeclaredMethod("isCleartextTrafficPermitted", String::class.java)
            hook(withHost).intercept { true }
        }.onFailure {
            Log.w(TAG, "Failed to hook NetworkSecurityPolicy: ${it.javaClass.simpleName}")
        }
    }

    private fun currentApplication(): Application? = runCatching {
        val activityThread = Class.forName("android.app.ActivityThread")
        activityThread.getDeclaredMethod("currentApplication").invoke(null) as? Application
    }.getOrNull()
}
