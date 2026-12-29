package expo.modules.xposedclipboard

import android.content.Context
import expo.modules.kotlin.Promise
import expo.modules.nativeutil.NativeLogger
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * App 进程侧的 Expo 模块：向系统界面中的 Xposed 钩子请求剪贴板内容与变化事件。
 *
 * 方法语义与 shizuku-clipboard 模块保持一致，便于 JS 层在两者之间切换与回退。
 * 跨进程请求会阻塞等待回调（最长约 30 秒），因此全部放在独立线程池执行，
 * 避免占用 Expo 的 modulesQueue 影响其他原生模块调用。
 */
class XposedClipboardModule : Module() {
    @Volatile
    private var cachedContext: Context? = null

    private val eventSink: (String) -> Unit = { event ->
        sendEvent(event, emptyMap<String, Any>())
    }

    private fun resolveContext(): Context? {
        val context = appContext.reactContext?.applicationContext ?: cachedContext
        if (context != null) {
            cachedContext = context
        }
        return context
    }

    override fun definition() = ModuleDefinition {
        Name("XposedClipboardModule")

        Events(
            "onPrimaryClipChanged",
            "onPrimaryClipListenerUnavailable",
            "onPrimaryClipListenerAvailable"
        )

        OnCreate {
            cachedContext = appContext.reactContext?.applicationContext
            XposedClipboardClient.addSink(eventSink)
        }

        OnDestroy {
            XposedClipboardClient.removeSink(eventSink)
            XposedClipboardClient.stopListener()
        }

        AsyncFunction("isXposedModuleActive") { promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(false)
                return@AsyncFunction
            }
            WORKER.execute {
                val active = runCatching { XposedClipboardClient.isModuleActive(context) }.getOrDefault(false)
                NativeLogger.diagnostic(
                    "provider",
                    "connect",
                    if (active) "ok" else "unavailable",
                    "lsposed"
                )
                promise.resolve(active)
            }
        }

        AsyncFunction("hasStringViaXposed") { promise: Promise ->
            runRequest(promise, "read") { context -> XposedClipboardClient.hasString(context) }
        }

        AsyncFunction("getStringViaXposed") { promise: Promise ->
            runRequest(promise, "read") { context -> XposedClipboardClient.getString(context) }
        }

        AsyncFunction("hasImageViaXposed") { promise: Promise ->
            runRequest(promise, "image") { context -> XposedClipboardClient.hasImage(context) }
        }

        AsyncFunction("saveImageToFileViaXposed") { destDirPath: String, promise: Promise ->
            runRequest(promise, "image") { context ->
                XposedClipboardClient.saveImageToFile(context, destDirPath)
            }
        }

        AsyncFunction("startPrimaryClipChangedListener") { promise: Promise ->
            val context = resolveContext()
            if (context == null) {
                promise.resolve(false)
                return@AsyncFunction
            }
            WORKER.execute {
                val active = runCatching { XposedClipboardClient.startListener(context) }.getOrDefault(false)
                NativeLogger.diagnostic(
                    "listener",
                    "subscribe",
                    if (active) "ok" else "unavailable",
                    "lsposed"
                )
                promise.resolve(active)
            }
        }

        AsyncFunction("stopPrimaryClipChangedListener") { promise: Promise ->
            XposedClipboardClient.stopListener()
            NativeLogger.diagnostic("listener", "stop", "stopped", "lsposed")
            promise.resolve(null)
        }
    }

    private fun <T> runRequest(promise: Promise, action: String, block: (Context) -> T) {
        val context = resolveContext()
        if (context == null) {
            NativeLogger.diagnostic("provider", action, "unavailable", "lsposed")
            promise.reject("ERR_XPOSED_NO_CONTEXT", "React context is unavailable", null)
            return
        }
        WORKER.execute {
            try {
                val result = block(context)
                NativeLogger.diagnostic("provider", action, "ok", "lsposed")
                promise.resolve(result)
            } catch (t: Throwable) {
                NativeLogger.diagnostic("provider", action, "unavailable", "lsposed")
                promise.reject("ERR_XPOSED_CLIPBOARD", t.message ?: t.javaClass.simpleName, t)
            }
        }
    }

    private companion object {
        val WORKER: ExecutorService = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "xposed-clipboard-module").apply { isDaemon = true }
        }
    }
}
