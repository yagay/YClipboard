package expo.modules.xposedclipboard.gboard

import android.content.Context
import android.util.Log
import expo.modules.xposedclipboard.BuildConfig
import expo.modules.xposedclipboard.XposedClipboardClient
import expo.modules.xposedclipboard.hook.ModuleMode
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.HotReloadResult
import io.github.libxposed.service.XposedService
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Framework-owned target handles only. Never changes scope, permissions or host process state. */
internal object ScopeReloadCoordinator {
    private const val TAG = "YClipboardScopeReload"
    private const val SYSTEM_UI = "com.android.systemui"
    private fun matches(target: HookedTarget, scope: String): Boolean = when (scope) {
        "systemUi" -> target.processName == SYSTEM_UI
        "gboard" -> GboardHistoryRules.isGboardProcess(target.processName)
        else -> false
    }
    private fun permitted(service: XposedService, scope: String): Boolean = when (scope) {
        "systemUi" -> service.scope.contains(SYSTEM_UI)
        "gboard" -> service.scope.contains(GboardPolicy.PACKAGE)
        else -> false
    }
    fun snapshot(context: Context, service: XposedService): Map<String, Any> = runCatching {
        val running = service.runningTargets
        fun states(scope: String): List<String> = if (permitted(service, scope))
            running.filter { matches(it, scope) }.map { it.state.name.lowercase(Locale.ROOT) } else emptyList()
        val systemUi = states("systemUi")
        val gboard = states("gboard")
        mapOf(
            "connected" to true,
            "systemUiInstalled" to BuildConfig.SCOPE_SYSTEM_UI_REVISION,
            "gboardInstalled" to BuildConfig.SCOPE_GBOARD_REVISION,
            "systemUiLoaded" to if (systemUi.size == 1) XposedClipboardClient.scopeRevision(context) else "",
            "systemUiTargets" to systemUi,
            "gboardTargets" to gboard
        )
    }.getOrElse { mapOf("connected" to false) }

    fun reload(service: XposedService, scope: String): String = runCatching {
        if (!permitted(service, scope) || !ModuleMode.isRoot(service.getRemotePreferences(ModuleMode.GROUP))) return "not_scoped"
        val targets = service.runningTargets.filter { matches(it, scope) }
        if (targets.any { it.state == HookedTarget.State.RELOADING }) return "in_progress"
        val stale = targets.filter { it.state == HookedTarget.State.STALE || it.state == HookedTarget.State.FAILED }
        if (stale.isEmpty()) return if (targets.isEmpty()) "not_running" else "current"
        val latch = CountDownLatch(stale.size)
        val failed = AtomicBoolean(false)
        stale.forEach { target ->
            try {
                service.hotReloadModule(target, null) { _, result ->
                    if (result.status() != HotReloadResult.Status.SUCCEEDED) failed.set(true)
                    Log.i(TAG, "scope=$scope reload=${result.status().name}")
                    latch.countDown()
                }
            } catch (e: Exception) {
                failed.set(true)
                latch.countDown()
                Log.w(TAG, "scope=$scope request failed: ${e.javaClass.simpleName}")
            }
        }
        if (!latch.await(15, TimeUnit.SECONDS)) "timeout" else if (failed.get()) "failed" else "submitted"
    }.getOrElse {
        Log.w(TAG, "scope reload unavailable: ${it.javaClass.simpleName}")
        "unavailable"
    }
}
