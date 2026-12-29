package expo.modules.xposedclipboard

import android.content.Context
import android.os.Bundle
import io.github.erenche.syncclipboard.bridge.SyncClipboardBridge
import io.github.erenche.syncclipboard.common.PackageNames
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * App 进程访问 SystemUI 引擎的公共桥接工具：统一线程池、请求超时与单向命令发送，
 * 避免各个 Expo 模块重复实现广播请求/回调等待样板。
 */
internal object XposedEngineBridge {
    val WORKER: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "xposed-engine-module").apply { isDaemon = true }
    }

    fun send(context: Context?, key: String, payload: Bundle = Bundle.EMPTY) {
        if (context == null) {
            return
        }
        runCatching {
            SyncClipboardBridge.with(context)
                .to(PackageNames.SYSTEM_UI)
                .key(key)
                .payload(payload)
                .send()
        }
    }

    fun request(
        context: Context,
        key: String,
        payload: Bundle = Bundle.EMPTY,
        timeoutMs: Long
    ): Bundle? {
        val latch = CountDownLatch(1)
        val result = AtomicReference<Bundle?>()
        try {
            SyncClipboardBridge.with(context)
                .to(PackageNames.SYSTEM_UI)
                .key(key)
                .payload(payload)
                .execute { reply ->
                    result.set(reply)
                    latch.countDown()
                }
        } catch (t: Throwable) {
            return null
        }
        val replied = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return if (replied) result.get() else null
    }
}
