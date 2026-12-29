package expo.modules.xposedclipboard.hook

import android.content.Context
import android.os.Process
import io.github.erenche.syncclipboard.common.PackageNames
import io.github.erenche.syncclipboard.common.util.Logger
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.ConcurrentHashMap

/**
 * system_server 侧的剪贴板后台访问放行钩子（仅 root 模式）。
 *
 * Android 10+ 的 ClipboardService 只允许前台应用、默认输入法或持有
 * READ_CLIPBOARD_IN_BACKGROUND 的进程读取剪贴板；SystemUI 进程通常不满足这些条件，
 * 因此 Android 17 上 SystemUI 钩子里的 `primaryClipDescription` / `primaryClip`
 * 会返回 null，导致 Xposed 剪贴板桥接读取结果为空。
 *
 * 这里在 system_server 中钩住 ClipboardService 的访问判定：
 * - 调用方 UID 属于 SystemUI 或本应用时，直接放行（仅 root 模式生效）；
 * - 不反射读取 ClipboardService 内部数据，保持原生用户隔离与 URI 授权。
 *
 * 这样 SystemUI 中的 Xposed 桥接可以在后台读取剪贴板，应用进程在后台直接读取剪贴板
 * 也不再被系统拒绝，两条读取路径互为兜底。
 */
object SystemClipboardAccessHooker {
    private const val TAG = "ClipboardHook"
    private const val SERVICE_CLASS = "com.android.server.clipboard.ClipboardService"

    private val hookHandles = mutableListOf<XposedInterface.HookHandle>()
    @Volatile
    private var installed = false
    @Volatile
    private var systemContext: Context? = null

    /** 允许后台读取剪贴板的 App ID（SystemUI 与本应用）；按 appId 匹配以兼容多用户。 */
    @Volatile
    private var allowedAppIds: Set<Int> = emptySet()
    private val loggedBypassUids = ConcurrentHashMap.newKeySet<Int>()

    /** 安装剪贴板访问放行钩子（幂等）。@param isRootMode 每次判定时读取当前运行模式 */
    @Synchronized
    fun install(module: XposedInterface, classLoader: ClassLoader?, isRootMode: () -> Boolean) {
        if (installed) return
        try {
            val loader = classLoader ?: findServiceLoader()
            val serviceClass = Class.forName(SERVICE_CLASS, false, loader)
            var hooked = 0

            // 1) 访问判定放行：AOSP 为 isClipboardAccessAllowed(...)，OEM 可能改名，按名称关键字匹配。
            serviceClass.declaredMethods
                .filter { method ->
                    method.returnType == Boolean::class.javaPrimitiveType && isAccessCheckName(method.name)
                }
                .forEach { method ->
                    hookHandles.add(
                        module.hook(method)
                            .setPriority(XposedInterface.PRIORITY_HIGHEST)
                            .intercept { chain ->
                                // 剪贴板内容对象为空时保持原逻辑（返回 false），避免绕过空值检查。
                                val infoIndex = chain.executable.parameterTypes.indexOfFirst {
                                    it.name.contains("ClipboardAccessInfo", ignoreCase = true)
                                }
                                val args = chain.args
                                val infoMissing = infoIndex >= 0 &&
                                    (args == null || infoIndex >= args.size || args[infoIndex] == null)
                                if (!infoMissing && shouldBypass(isRootMode, chain.executable.parameterTypes, args)) {
                                    logBypassOnce()
                                    true
                                } else {
                                    chain.proceed()
                                }
                            }
                    )
                    hooked++
                }

            // Do not read ClipboardService private fields as a fallback. A null result can
            // mean access denial, an empty clip, or a different user's clipboard.
            // Returning internal ClipData bypasses Android's URI grants and user isolation.

            if (hooked == 0) {
                Logger.warn(TAG, "ClipboardService access hooks not found, hook skipped")
                return
            }
            installed = true
            Logger.info(TAG, "ClipboardService access hooks installed (system_server), count=$hooked")
            startUidResolver()
        } catch (t: Throwable) {
            Logger.warn(TAG, "Failed to hook ClipboardService: ${t.javaClass.simpleName}")
        }
    }

    /** 卸载钩子（热重载拆除时调用） */
    @Synchronized
    fun unhook() {
        hookHandles.forEach { runCatching { it.unhook() } }
        hookHandles.clear()
        installed = false
    }

    private fun isAccessCheckName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.contains("clipboardaccessallowed") ||
            lower.contains("clipboardaccessgranted") ||
            lower.contains("canaccessclipboard") ||
            lower.contains("isclipboardaccesspermitted")
    }

    /**
     * ClipboardService may call the access check internally with a cleared Binder
     * identity. Prefer the UID explicitly passed to the check over Binder.getCallingUid().
     * Require the package name when available to prevent an unrelated package sharing
     * a UID from inheriting the clipboard exception.
     */
    private fun shouldBypass(
        isRootMode: () -> Boolean,
        parameterTypes: Array<Class<*>>,
        args: Array<Any?>?
    ): Boolean {
        if (!isRootMode() || args == null) return false
        val appIds = allowedAppIds
        if (appIds.isEmpty()) return false

        val packageArg = parameterTypes.indices.firstNotNullOfOrNull { index ->
            if (parameterTypes[index] == String::class.java) {
                (args.getOrNull(index) as? String)?.takeIf {
                    it == PackageNames.SYSTEM_UI || it == PackageNames.APPLICATION
                }
            } else null
        }

        // Prefer the UID argument associated with the package, not Binder identity.
        // When no explicit UID is present, fail closed instead of granting a global
        // exception to system_server's own UID.
        val uidArgs = parameterTypes.indices.mapNotNull { index ->
            if (parameterTypes[index] == Int::class.javaPrimitiveType ||
                parameterTypes[index] == Int::class.javaObjectType) {
                args.getOrNull(index) as? Int
            } else null
        }
        val matchingUid = uidArgs.firstOrNull { uid ->
            uid >= 0 && appIds.contains(appIdOf(uid)) &&
                (uid != Process.SYSTEM_UID || packageArg == PackageNames.SYSTEM_UI)
        } ?: return false

        // Do not grant an exception to an unknown package when the method exposes
        // package attribution. For UID-only checks, require an unambiguous app UID.
        if (parameterTypes.any { it == String::class.java } && packageArg == null) return false
        if (packageArg == PackageNames.APPLICATION && matchingUid == Process.SYSTEM_UID) return false
        return true
    }

    /** 与 UserHandle.getAppId 等价：UID = userId * PER_USER_RANGE + appId。 */
    private fun appIdOf(uid: Int): Int = uid % 100000

    private fun logBypassOnce() {
        val uid = runCatching { android.os.Binder.getCallingUid() }.getOrDefault(-1)
        if (uid >= 0 && loggedBypassUids.add(uid)) {
            Logger.info(TAG, "Background clipboard read allowed for uid=$uid")
        }
    }

    /** PackageManager 在开机早期可能尚未就绪，后台重试解析 SystemUI 与本应用的 appId。 */
    private fun startUidResolver() {
        Thread({
            repeat(240) {
                val ctx = systemServerContext()
                if (ctx != null) {
                    val ids = HashSet<Int>()
                    for (pkg in listOf(PackageNames.SYSTEM_UI, PackageNames.APPLICATION)) {
                        val uid = runCatching {
                            ctx.packageManager.getApplicationInfo(pkg, 0).uid
                        }.getOrNull()
                        if (uid != null) ids.add(appIdOf(uid))
                    }
                    if (ids.isNotEmpty() && ids != allowedAppIds) {
                        allowedAppIds = ids
                        Logger.info(TAG, "Clipboard access identities resolved count=${ids.size}")
                    }
                    if (ids.size >= 2) return@Thread
                }
                runCatching { Thread.sleep(500) }
            }
        }, "clipboard-access-uid-resolver").apply { isDaemon = true }.start()
    }

    private fun systemServerContext(): Context? {
        systemContext?.let { return it }
        return try {
            val atClass = Class.forName("android.app.ActivityThread")
            val at = atClass.getDeclaredMethod("currentActivityThread").invoke(null) ?: return null
            val method = atClass.getDeclaredMethod("getSystemContext")
            method.isAccessible = true
            val ctx = method.invoke(at) as? Context
            if (ctx != null) systemContext = ctx
            ctx
        } catch (_: Throwable) {
            null
        }
    }

    private fun findServiceLoader(): ClassLoader? {
        val candidates = mutableListOf<ClassLoader?>()
        runCatching { candidates.add(ClassLoader.getSystemClassLoader()) }
        var loader: ClassLoader? = SystemClipboardAccessHooker::class.java.classLoader
        while (loader != null) {
            candidates.add(loader)
            loader = loader.parent
        }
        candidates.add(null)
        return candidates.firstOrNull { candidate ->
            runCatching { Class.forName(SERVICE_CLASS, false, candidate) }.isSuccess
        }
    }

}
