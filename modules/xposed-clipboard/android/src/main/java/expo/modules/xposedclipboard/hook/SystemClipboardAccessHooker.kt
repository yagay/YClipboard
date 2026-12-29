package expo.modules.xposedclipboard.hook

import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.os.Binder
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
 * - 同时兜底钩住 getPrimaryClip / getPrimaryClipDescription，若原方法仍返回 null，
 *   则反射读取 ClipboardService 内部保存的 ClipData 返回，兼容 OEM 改名或内联检查。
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
    private val uidDecisionCache = ConcurrentHashMap<Int, Boolean>()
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
                                if (!infoMissing && shouldBypass(isRootMode)) {
                                    logBypassOnce()
                                    true
                                } else {
                                    chain.proceed()
                                }
                            }
                    )
                    hooked++
                }

            // 2) 顶层读取兜底：原方法被拒绝返回 null 时，直接从服务内部字段取当前 ClipData。
            serviceClass.declaredMethods
                .filter { method ->
                    val returnsClip = method.returnType == ClipData::class.java
                    val returnsDescription = method.returnType == ClipDescription::class.java
                    (returnsClip || returnsDescription) &&
                        (method.name == "getPrimaryClip" || method.name == "getPrimaryClipDescription")
                }
                .forEach { method ->
                    val returnsClip = method.returnType == ClipData::class.java
                    hookHandles.add(
                        module.hook(method)
                            .setPriority(XposedInterface.PRIORITY_HIGHEST)
                            .intercept { chain ->
                                val result = chain.proceed()
                                if (result != null || !shouldBypass(isRootMode)) {
                                    return@intercept result
                                }
                                val clip = extractClipData(chain.thisObject) ?: return@intercept null
                                logBypassOnce()
                                if (returnsClip) clip else clip.description
                            }
                    )
                    hooked++
                }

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
        uidDecisionCache.clear()
    }

    private fun isAccessCheckName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.contains("clipboardaccessallowed") ||
            lower.contains("clipboardaccessgranted") ||
            lower.contains("canaccessclipboard") ||
            lower.contains("isclipboardaccesspermitted")
    }

    /** 调用方为 SystemUI 或本应用且处于 root 模式时放行；结果按 UID 缓存。 */
    private fun shouldBypass(isRootMode: () -> Boolean): Boolean {
        if (!isRootMode()) return false
        val uid = runCatching { Binder.getCallingUid() }.getOrDefault(-1)
        if (uid < 0) return false
        uidDecisionCache[uid]?.let { return it }
        val appIds = allowedAppIds
        if (appIds.isEmpty()) return false
        val allowed = appIds.contains(appIdOf(uid))
        if (uidDecisionCache.size < 256) {
            uidDecisionCache[uid] = allowed
        }
        return allowed
    }

    /** 与 UserHandle.getAppId 等价：UID = userId * PER_USER_RANGE + appId。 */
    private fun appIdOf(uid: Int): Int = uid % 100000

    private fun logBypassOnce() {
        val uid = runCatching { Binder.getCallingUid() }.getOrDefault(-1)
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
                    if (ids.size >= 2) {
                        allowedAppIds = ids
                        uidDecisionCache.clear()
                        Logger.info(TAG, "Clipboard background access allowed appIds=$ids")
                        return@Thread
                    }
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

    /** 从 ClipboardService 内部读取当前 ClipData（兼容字段与 ClipboardAccessInfo 包装）。 */
    private fun extractClipData(service: Any?): ClipData? {
        if (service == null) return null
        runCatching {
            val accessor = service.javaClass.declaredMethods.firstOrNull {
                it.name == "getClipboardAccessInfoLocked" && it.parameterCount == 0
            }
            if (accessor != null) {
                accessor.isAccessible = true
                findClipDataIn(accessor.invoke(service), 0)?.let { return it }
            }
        }
        return findClipDataIn(service, 0)
    }

    private fun findClipDataIn(holder: Any?, depth: Int): ClipData? {
        if (holder == null || depth > 2) return null
        if (holder is ClipData) return holder
        var cls: Class<*>? = holder.javaClass
        while (cls != null && cls != Any::class.java) {
            for (field in cls.declaredFields) {
                try {
                    field.isAccessible = true
                    val value = field.get(holder) ?: continue
                    if (value is ClipData) return value
                    val name = value.javaClass.name
                    if (name.contains("ClipboardAccessInfo", ignoreCase = true) ||
                        name.contains("ClipboardData", ignoreCase = true)
                    ) {
                        findClipDataIn(value, depth + 1)?.let { return it }
                    }
                } catch (_: Throwable) {
                }
            }
            cls = cls.superclass
        }
        return null
    }
}
