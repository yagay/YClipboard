package expo.modules.xposedclipboard.gboard

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import expo.modules.kotlin.Promise
import java.util.concurrent.atomic.AtomicBoolean
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper

/** Register once per app process; remote prefs are the only authoritative source of hook config. */
private object GboardFrameworkConnection : XposedServiceHelper.OnServiceListener {
    @Volatile var service: XposedService? = null
        private set
    init { XposedServiceHelper.registerListener(this) }

    override fun onServiceBind(service: XposedService) {
        if (runCatching { service.apiVersion >= 102 }.getOrDefault(false)) this.service = service
    }

    override fun onServiceDied(service: XposedService) {
        if (this.service === service) this.service = null
    }
}

/** Configuration via remote preferences; only explicit, permission-checked text previews. */
class GboardSettingsModule : Module() {
    private val restartWorker = Executors.newSingleThreadExecutor()

    /** libxposed service 要求 API 26+；低版本系统不初始化服务连接，避免类加载失败。 */
    private fun framework(): XposedService? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) GboardFrameworkConnection.service else null

    private fun preferences(): SharedPreferences? = framework()
        ?.getRemotePreferences(GboardPolicy.GROUP)

    private fun installed(context: Context?): Boolean = runCatching {
        context?.packageManager?.getApplicationInfo(GboardPolicy.PACKAGE, 0) != null
    }.getOrDefault(false)

    private fun status(): Map<String, Any> {
        val service = framework()
        val context = appContext.reactContext
        val prefs = runCatching { preferences()?.all }.getOrNull()
        val scope = runCatching { service?.scope?.contains(GboardPolicy.PACKAGE) == true }.getOrDefault(false)
        val running = runCatching { service?.runningTargets?.count {
            GboardHistoryRules.isGboardProcess(it.processName)
        } ?: 0 }.getOrDefault(0)
        return GboardPolicy.from(prefs ?: emptyMap<String, Any>()).asMap() + mapOf(
            "installed" to installed(context), "connected" to (prefs != null),
            "scoped" to scope, "running" to running
        )
    }

    override fun definition() = ModuleDefinition {
        Name("SyncClipboardGboard")
        OnCreate { framework() }
        AsyncFunction("getStatus") { status() }
        AsyncFunction("stageImage") { sourceUri: String, mimeType: String ->
            val context = appContext.reactContext
                ?: throw IllegalStateException("App context unavailable")
            // Staging alone does not grant access or inject into Gboard.
            GboardImageStaging.stage(context, sourceUri, mimeType).toString()
        }

        AsyncFunction("saveSettings") { enabled: Boolean, extendHistory: Boolean, limit: Int, days: Int, protectSensitive: Boolean, allowImport: Boolean, mergeHistory: Boolean, autoImport: Boolean ->
            require(limit in GboardPolicy.LIMITS && days in GboardPolicy.DAYS)
            val prefs = preferences() ?: throw IllegalStateException("LSPosed API 102 service unavailable")
            if (enabled && framework()?.scope?.contains(GboardPolicy.PACKAGE) != true)
                throw IllegalStateException("Enable Gboard scope in LSPosed")
            val ok = prefs.edit().putBoolean("enabled", enabled).putBoolean("extendHistory", extendHistory)
                .putInt("limit", limit).putInt("days", days).putBoolean("protectSensitive", protectSensitive).putBoolean("allowImport", allowImport)
                .putBoolean("mergeHistory", mergeHistory).putBoolean("autoImport", autoImport).commit()
            check(ok) { "Remote preference write failed" }
            Log.i("SyncClipboardGboard", "configuration saved enabled=$enabled retention=$extendHistory limit=$limit days=$days protection=$protectSensitive")
            status()
        }
        AsyncFunction("saveHideCommaEmoji") { hide: Boolean ->
            val prefs = preferences() ?: throw IllegalStateException("LSPosed API 102 service unavailable")
            if (hide && framework()?.scope?.contains(GboardPolicy.PACKAGE) != true)
                throw IllegalStateException("Enable Gboard scope in LSPosed")
            check(prefs.edit().putBoolean("hideCommaEmoji", hide).commit()) { "Remote preference write failed" }
            Log.i("SyncClipboardGboard", "configuration saved hideCommaEmoji=$hide")
            status()
        }
        AsyncFunction("saveSpaceSwipe") { enabled: Boolean, mode: String, distance: Int, duration: Int ->
            require(mode in GboardPolicy.SWIPE_MODES && distance in GboardPolicy.SWIPE_DISTANCES &&
                duration in GboardPolicy.SWIPE_DURATIONS)
            val prefs = preferences() ?: throw IllegalStateException("LSPosed API 102 service unavailable")
            if (enabled && framework()?.scope?.contains(GboardPolicy.PACKAGE) != true)
                throw IllegalStateException("Enable Gboard scope in LSPosed")
            check(prefs.edit().putBoolean("spaceSwipe", enabled).putString("spaceSwipeMode", mode)
                .putInt("spaceSwipeDistance", distance).putInt("spaceSwipeDuration", duration).commit())
            Log.i("SyncClipboardGboard", "space swipe configuration saved enabled=$enabled mode=$mode")
            status()
        }
        AsyncFunction("saveSymbolSwipe") { enabled: Boolean, distance: Int, duration: Int ->
            require(distance in GboardPolicy.SYMBOL_DISTANCES && duration in GboardPolicy.SYMBOL_DURATIONS)
            val prefs = preferences() ?: throw IllegalStateException("LSPosed API 102 service unavailable")
            if (enabled && framework()?.scope?.contains(GboardPolicy.PACKAGE) != true)
                throw IllegalStateException("Enable Gboard scope in LSPosed")
            check(prefs.edit().putBoolean("symbolSwipe", enabled).putInt("symbolSwipeDistance", distance)
                .putInt("symbolSwipeDuration", duration).commit())
            Log.i("SyncClipboardGboard", "symbol swipe configuration saved enabled=$enabled")
            status()
        }
        // Fixed, user-initiated maintenance operations; never change scopes or stop system_server.
        AsyncFunction("getScopeReloadSnapshot") { promise: Promise ->
            val context = appContext.reactContext?.applicationContext
            val service = framework()
            if (context == null || service == null) {
                promise.resolve(mapOf("connected" to false))
            } else restartWorker.execute {
                promise.resolve(ScopeReloadCoordinator.snapshot(context, service))
            }
        }
        AsyncFunction("hotReloadScope") { scope: String, promise: Promise ->
            val service = framework()
            if (service == null) promise.resolve(mapOf("status" to "unavailable"))
            else restartWorker.execute {
                promise.resolve(mapOf("status" to ScopeReloadCoordinator.reload(service, scope)))
            }
        }
        AsyncFunction("getScopeRestartStatus") {
            val service = framework()
            val scope = runCatching { service?.scope }.getOrNull()
            mapOf(
                "connected" to (scope != null),
                "gboardScoped" to (scope?.contains(GboardPolicy.PACKAGE) == true && installed(appContext.reactContext)),
                "systemUiScoped" to (scope?.contains("com.android.systemui") == true),
                "frameworkScoped" to (scope?.contains("system") == true || scope?.contains("android") == true)
            )
        }
        AsyncFunction("restartSystemUi") { promise: Promise ->
            val service = framework()
            val context = appContext.reactContext
            // Service loss and a genuinely missing scope must not be conflated.
            val scoped = runCatching { service?.scope?.contains("com.android.systemui") }.getOrNull()
            if (context == null || scoped == null) {
                promise.resolve(mapOf("status" to "scope_unavailable"))
            } else if (!scoped) {
                promise.resolve(mapOf("status" to "not_scoped"))
            } else {
                restartWorker.execute {
                    var process: Process? = null
                    val result = try {
                        // Resolve the installed package UID for this app's Android user. The
                        // fixed command can query PackageManager if package visibility hides it.
                        val userId = android.os.Process.myUid() / 100_000
                        val targetUid = runCatching {
                            context.packageManager.getApplicationInfo("com.android.systemui", 0).uid
                        }.getOrNull()
                        process = ProcessBuilder("su", "-c", SystemUiRestartStatus.command(userId, targetUid))
                            .redirectErrorStream(true).start()
                        if (!process.waitFor(8, TimeUnit.SECONDS)) {
                            process.destroyForcibly()
                            "timeout"
                        } else {
                            val exit = process.exitValue()
                            Log.i("SyncClipboardGboard", "SystemUI restart exit=$exit")
                            SystemUiRestartStatus.fromExitCode(exit)
                        }
                    } catch (e: Exception) {
                        Log.w("SyncClipboardGboard", "SystemUI restart request failed: ${e.javaClass.simpleName}")
                        "root_unavailable"
                    } finally {
                        process?.destroy()
                    }
                    Log.i("SyncClipboardGboard", "SystemUI restart request status=$result")
                    promise.resolve(mapOf("status" to result))
                }
            }
        }
        AsyncFunction("restartGboard") { promise: Promise ->
            val context = appContext.reactContext
            val service = framework()
            if (context == null || !installed(context)) {
                promise.resolve(mapOf("status" to "not_installed"))
            } else if (service == null || runCatching { !service.scope.contains(GboardPolicy.PACKAGE) }.getOrDefault(true)) {
                promise.resolve(mapOf("status" to "not_scoped"))
            } else {
                restartWorker.execute {
                    var process: Process? = null
                    val result = try {
                        // Never clear app data or modify the selected input method.
                        process = ProcessBuilder("su", "-c",
                            "am force-stop " + GboardPolicy.PACKAGE).redirectErrorStream(true).start()
                        val finished = process.waitFor(8, TimeUnit.SECONDS)
                        if (!finished) {
                            process.destroyForcibly()
                            "timeout"
                        } else if (process.exitValue() == 0) "ok" else "root_failed"
                    } catch (e: Exception) {
                        Log.w("SyncClipboardGboard", "Gboard restart failed", e)
                        "root_unavailable"
                    } finally {
                        process?.destroy()
                    }
                    Log.i("SyncClipboardGboard", "restart status=$result")
                    promise.resolve(mapOf("status" to result))
                }
            }
        }
        OnDestroy { restartWorker.shutdownNow() }
        AsyncFunction("probeHooks") { promise: Promise ->
            val context = appContext.reactContext
            if (context == null) {
                promise.resolve(mapOf("status" to "unavailable"))
            } else {
                val main = Handler(Looper.getMainLooper())
                val done = AtomicBoolean(false)
                val finish: (Map<String, Any>) -> Unit = { value ->
                    if (done.compareAndSet(false, true)) promise.resolve(value)
                }
                val receiver = object : ResultReceiver(main) {
                    override fun onReceiveResult(resultCode: Int, data: Bundle?) {
                        if (data?.getString("status") != "ok") {
                            finish(mapOf("status" to "unavailable")); return
                        }
                        finish(mapOf("status" to "ok", "scopeRevision" to data.getString("scopeRevision").orEmpty(), "enabled" to data.getBoolean("enabled"),
                            "registered" to data.getInt("registered"), "queryMatched" to data.getBoolean("queryMatched"),
                            "cleanupMatched" to data.getBoolean("cleanupMatched"), "sensitiveMatched" to data.getBoolean("sensitiveMatched"),
                            "mergeMatched" to data.getBoolean("mergeMatched"), "observed" to data.getInt("observed"),
                            "schemaRejected" to data.getInt("schemaRejected"), "merged" to data.getInt("merged"),
                            "nativeDiscovered" to data.getBoolean("nativeDiscovered"),
                            "hideCommaEmoji" to data.getBoolean("hideCommaEmoji"),
                            "commaEmojiDiscovered" to data.getBoolean("commaEmojiDiscovered"),
                            "commaEmojiRegistered" to data.getInt("commaEmojiRegistered"),
                            "commaEmojiFiltered" to data.getInt("commaEmojiFiltered"),
                            "commaEmojiRejected" to data.getInt("commaEmojiRejected"),
                            "commaEmojiBoundCalls" to data.getInt("commaEmojiBoundCalls"),
                            "commaEmojiLongPressCalls" to data.getInt("commaEmojiLongPressCalls"),
                            "commaEmojiCandidates" to data.getInt("commaEmojiCandidates"),
                            "commaEmojiCommaSeen" to data.getInt("commaEmojiCommaSeen"),
                            "commaEmojiEmojiSeen" to data.getInt("commaEmojiEmojiSeen"),
                            "commaEmojiBoundFiltered" to data.getInt("commaEmojiBoundFiltered"),
                            "commaEmojiDynamic" to data.getBoolean("commaEmojiDynamic"),
                            "spaceSwipeSameLanguage" to data.getInt("spaceSwipeSameLanguage"),
                            "spaceSwipeRejected" to data.getInt("spaceSwipeRejected"),
                            "spaceSwipeNative" to data.getInt("spaceSwipeNative"),
                            "spaceSwipeSwitched" to data.getInt("spaceSwipeSwitched"),
                            "spaceSwipeConfirmed" to data.getInt("spaceSwipeConfirmed"),
                            "spaceSwipeCandidates" to data.getInt("spaceSwipeCandidates"),
                            "spaceSwipeDynamic" to data.getBoolean("spaceSwipeDynamic"),
                            "spaceSwipeRegistered" to data.getInt("spaceSwipeRegistered"),
                            "spaceSwipe" to data.getBoolean("spaceSwipe"),
                            "symbolSwipe" to data.getBoolean("symbolSwipe"),
                            "symbolSwipeRegistered" to data.getInt("symbolSwipeRegistered"),
                            "symbolSwipeDynamic" to data.getBoolean("symbolSwipeDynamic"),
                            "symbolSwipeCandidates" to data.getInt("symbolSwipeCandidates"),
                            "symbolSwipeBound" to data.getInt("symbolSwipeBound"),
                            "symbolSwipeDispatched" to data.getInt("symbolSwipeDispatched"),
                            "symbolSwipeRejected" to data.getInt("symbolSwipeRejected"),
                            "symbolSwipeGated" to data.getInt("symbolSwipeGated"),
                            "symbolSwipeTouchRegistered" to data.getInt("symbolSwipeTouchRegistered"),
                            "symbolSwipeTouchDown" to data.getInt("symbolSwipeTouchDown"),
                            "symbolSwipeTouchCandidates" to data.getInt("symbolSwipeTouchCandidates"),
                            "symbolSwipeTouchUp" to data.getInt("symbolSwipeTouchUp"),
                            "symbolSwipeDirect" to data.getInt("symbolSwipeDirect"),
                            "symbolSwipeTouchRejected" to data.getInt("symbolSwipeTouchRejected"),
                            "nativeRegistered" to data.getBoolean("nativeRegistered"),
                            "nativeLoads" to data.getInt("nativeLoads"),
                            "nativeConverted" to data.getInt("nativeConverted"),
                            "nativeInjected" to data.getInt("nativeInjected"),
                            "nativePanelCalls" to data.getInt("nativePanelCalls"),
                            "nativeTrimCalls" to data.getInt("nativeTrimCalls"),
                            "nativeRetentionCalls" to data.getInt("nativeRetentionCalls"),
                            "nativeGuardedWrites" to data.getInt("nativeGuardedWrites"),
                            "providerQueries" to data.getInt("providerQueries"),
                            "accepted" to data.getInt("accepted")))
                    }
                }
                main.postDelayed({ finish(mapOf("status" to "unavailable")) }, 1500)
                runCatching {
                    context.sendBroadcast(Intent(GboardIpc.REQUEST).setPackage(GboardPolicy.PACKAGE)
                        .putExtra("op", "probe").putExtra(GboardIpc.REPLY, receiver))
                }.onFailure { finish(mapOf("status" to "unavailable")) }
            }
        }
        AsyncFunction("exchangeHistory") { texts: List<String>, timestamps: List<Double>, pinned: List<Boolean>, promise: Promise ->
            val context = appContext.reactContext
            val current = runCatching { GboardPolicy.from(preferences()?.all ?: emptyMap<String, Any>()) }
                .getOrDefault(GboardPolicy())
            if (context == null || !current.enabled || (!current.mergeHistory && !current.autoImport)) {
                promise.resolve(mapOf("status" to "disabled"))
            } else {
                val main = Handler(Looper.getMainLooper())
                val done = AtomicBoolean(false)
                val finish: (Map<String, Any>) -> Unit = { value ->
                    if (done.compareAndSet(false, true)) promise.resolve(value)
                }
                val times = timestamps.map { if (it.isFinite() && it > 0 && it < Long.MAX_VALUE.toDouble()) it.toLong() else 0L }.toLongArray()
                val outgoing = if (current.mergeHistory)
                    GboardMerge.uniqueTimed(GboardMerge.fromWire(texts, times, pinned.toBooleanArray()), emptySet(), current.protectSensitive)
                    else emptyList()
                val receiver = object : ResultReceiver(main) {
                    override fun onReceiveResult(resultCode: Int, data: Bundle?) {
                        val latest = runCatching { GboardPolicy.from(preferences()?.all ?: emptyMap<String, Any>()) }
                            .getOrDefault(GboardPolicy())
                        val incoming = if (latest.enabled && latest.autoImport)
                            GboardMerge.unique(data?.getStringArrayList("items").orEmpty(), emptySet(), latest.protectSensitive)
                            else emptyList()
                        finish(mapOf("status" to (data?.getString("status") ?: "unavailable"), "items" to incoming,
                            "pinnedItems" to incoming.filter { it in data?.getStringArrayList("pinnedItems").orEmpty() },
                            "published" to (data?.getInt("accepted") ?: 0)))
                    }
                }
                main.postDelayed({ finish(mapOf("status" to "unavailable")) }, 1800)
                runCatching {
                    context.sendBroadcast(Intent(GboardIpc.REQUEST).setPackage(GboardPolicy.PACKAGE)
                        .putExtra("op", "exchange").putStringArrayListExtra("items", ArrayList(outgoing.map { it.text }))
                        .putExtra("timestamps", outgoing.map { it.timestamp }.toLongArray())
                        .putExtra("pinned", outgoing.map { it.pinned }.toBooleanArray())
                        .putExtra(GboardIpc.REPLY, receiver))
                }.onFailure { finish(mapOf("status" to "unavailable")) }
            }
        }
        AsyncFunction("previewHistory") { promise: Promise ->
            val context = appContext.reactContext
            val prefs = runCatching { preferences()?.all }.getOrNull()
            val policy = GboardPolicy.from(prefs ?: emptyMap<String, Any>())
            if (context == null || !policy.enabled || !policy.allowImport) {
                promise.resolve(mapOf("status" to "disabled"))
            } else {
                val main = Handler(Looper.getMainLooper())
                val done = AtomicBoolean(false)
                val finish: (Map<String, Any>) -> Unit = { value ->
                    if (done.compareAndSet(false, true)) promise.resolve(value)
                }
                val receiver = object : ResultReceiver(main) {
                    override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                        val status = resultData?.getString("status") ?: "unavailable"
                        val items = if (status == "ok") resultData?.getStringArrayList("items")
                            .orEmpty().take(GboardIpc.MAX_ROWS).filter {
                                it.isNotBlank() && it.length <= GboardIpc.MAX_TEXT
                            }.distinct() else emptyList()
                        // Check consent again in case it was withdrawn while Gboard queried.
                        val latest = runCatching { GboardPolicy.from(preferences()?.all ?: emptyMap<String, Any>()) }
                            .getOrDefault(GboardPolicy())
                        if (latest.enabled && latest.allowImport) finish(mapOf("status" to status, "items" to items))
                        else finish(mapOf("status" to "disabled"))
                    }
                }
                main.postDelayed({ finish(mapOf("status" to "unavailable")) }, 4500)
                runCatching {
                    context.sendBroadcast(Intent(GboardIpc.REQUEST).setPackage(GboardPolicy.PACKAGE)
                        .putExtra(GboardIpc.REPLY, receiver))
                }.onFailure { finish(mapOf("status" to "unavailable")) }
            }
        }
    }
}

/** Fixed maintenance request with separate authorization, process lookup and signal outcomes. */
internal object SystemUiRestartStatus {
    // Match the exact SystemUI command line and package UID, independent of
    // the number of matching processes or the whitespace in pgrep's output.
    // No caller-controlled package, process name, PID or shell command.
    fun command(userId: Int, uid: Int?): String {
        require(userId >= 0)
        val knownUid = uid?.takeIf { it > 0 && it / 100_000 == userId } ?: 0
        return "target_user=$userId; target_uid=$knownUid; " + COMMAND
    }

    const val COMMAND = """uid=${'$'}(id -u) || exit 40
[ "${'$'}uid" = 0 ] || exit 41
if [ "${'$'}target_uid" = 0 ]; then
    packages=${'$'}(cmd package list packages -U --user "${'$'}target_user" com.android.systemui) || exit 43
    target_uid=${'$'}(printf '%s\n' "${'$'}packages" | awk '${'$'}1 == "package:com.android.systemui" && ${'$'}2 ~ /^uid:[0-9]+${'$'}/ { print substr(${'$'}2,5) }')
fi
case "${'$'}target_uid" in ''|0*|*[!0-9]*) exit 43;; esac
[ "${'$'}((target_uid / 100000))" = "${'$'}target_user" ] || exit 43
pids=${'$'}(pgrep -f -x -u "${'$'}target_uid" 'com[.]android[.]systemui')
lookup=${'$'}?
case "${'$'}lookup" in 0) ;; 1) exit 42;; *) exit 43;; esac
set -f
set -- ${'$'}pids
[ "${'$'}#" -gt 0 ] || exit 42
for pid in "${'$'}@"; do
    case "${'$'}pid" in ''|0|1|0*|*[!0-9]*) exit 44;; esac
done
kill -TERM "${'$'}@" || exit 45"""
    fun fromExitCode(exit: Int): String = when (exit) {
        0 -> "ok"
        40 -> "root_session_failed"
        41 -> "root_not_granted"
        42 -> "target_not_running"
        43 -> "target_lookup_failed"
        44 -> "target_ambiguous"
        45 -> "restart_rejected"
        else -> "root_session_failed"
    }
}
