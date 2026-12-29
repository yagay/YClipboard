package expo.modules.nativeutil

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.TimeZone
import org.json.JSONObject

/**
 * 文件日志工具，同时输出到 Logcat 和文件。
 * 日志文件存放在 app filesDir/logs/ 目录下，命名为 kotlin_YYYY-MM-DD.log
 */
object NativeLogger {
    private const val MAX_LOG_DAYS = 3
    private const val LOG_FOLDER = "logs"

    @Volatile private var logDir: File? = null
    private val diagnosticSeen = HashMap<String, Pair<String, Long>>()
    private var diagnosticCleanupDay = ""
    private val diagnosticExecutor = Executors.newSingleThreadExecutor()
    private val diagnosticComponents = setOf("provider", "listener", "recovery", "runtime", "gboard", "overlay", "sms", "remote", "network")
    private val diagnosticActions = setOf("connect", "read", "write", "image", "file", "subscribe", "recover", "start", "stop", "settings", "probe", "permission", "poll", "preview", "refresh")
    private val diagnosticOutcomes = setOf("started", "ok", "failed", "unavailable", "blocked", "connected", "disconnected", "stopped", "skipped")
    private val diagnosticProviders = setOf("root", "lsposed", "shizuku", "overlay", "native")
    private val executor = Executors.newSingleThreadExecutor()
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val timestampFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    /**
     * 初始化 NativeLogger，需在 Application.onCreate 或模块初始化时调用。
     * 多次调用安全，仅首次生效。
     */
    @Synchronized fun init(context: Context) {
        if (logDir != null) return
        logDir = File(context.filesDir, LOG_FOLDER).also { dir ->
            if (!dir.exists()) dir.mkdirs()
        }
        cleanOldLogs()
        logSystemInfo(context)
    }

    private fun logSystemInfo(context: Context) {
        val pm = context.packageManager
        val appVersion = try {
            val pi = pm.getPackageInfo(context.packageName, 0)
            val buildCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pi.longVersionCode
            } else {
                @Suppress("DEPRECATION") pi.versionCode.toLong()
            }
            "${pi.versionName} (build $buildCode)"
        } catch (_: Exception) { "unknown" }

        val androidVersion = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        val deviceInfo = "${Build.MANUFACTURER} ${Build.MODEL}"
        val customOs = detectCustomOsVersion()

        val info = buildString {
            append("App started | version: $appVersion")
            append(" | Android $androidVersion")
            append(" | $deviceInfo")
            if (customOs != null) append(" | $customOs")
        }
        i("NativeLogger", info)
    }

    private fun detectCustomOsVersion(): String? {
        // Samsung One UI (ro.build.version.oneui 格式: major*10000 + minor*100)
        getSystemProperty("ro.build.version.oneui")?.takeIf { it.isNotEmpty() }?.let { raw ->
            val num = raw.toLongOrNull()
            if (num != null) {
                val major = num / 10000
                val minor = (num % 10000) / 100
                return "One UI $major.$minor"
            }
        }
        // Xiaomi MIUI
        getSystemProperty("ro.miui.ui.version.name")?.takeIf { it.isNotEmpty() }?.let {
            return "MIUI $it"
        }
        // Huawei EMUI / HarmonyOS
        (getSystemProperty("ro.build.version.emui")
            ?: getSystemProperty("ro.system.build.version.emui"))?.takeIf { it.isNotEmpty() }?.let {
            return it
        }
        // OPPO / Realme ColorOS
        (getSystemProperty("ro.build.version.opporom")
            ?: getSystemProperty("ro.coloros.version.name"))?.takeIf { it.isNotEmpty() }?.let {
            return "ColorOS $it"
        }
        // Vivo Funtouch OS / OriginOS
        getSystemProperty("ro.vivo.os.version")?.takeIf { it.isNotEmpty() }?.let {
            return "Funtouch OS $it"
        }
        // Meizu Flyme
        getSystemProperty("ro.flyme.os.version")?.takeIf { it.isNotEmpty() }?.let {
            return "Flyme $it"
        }
        return null
    }

    @SuppressLint("PrivateApi")
    private fun getSystemProperty(key: String): String? {
        return try {
            val sp = Class.forName("android.os.SystemProperties")
            sp.getMethod("get", String::class.java).invoke(null, key) as? String
        } catch (_: Exception) { null }
    }

    fun d(tag: String, msg: String) {
        Log.d(tag, msg)
        writeToFile("DEBUG", tag, msg)
    }

    fun i(tag: String, msg: String) {
        Log.i(tag, msg)
        writeToFile("INFO", tag, msg)
    }

    fun w(tag: String, msg: String) {
        Log.w(tag, msg)
        writeToFile("WARN", tag, msg)
    }

    fun e(tag: String, msg: String, throwable: Throwable? = null) {
        if (throwable != null) {
            Log.e(tag, msg, throwable)
            writeToFile("ERROR", tag, "$msg\n${Log.getStackTraceString(throwable)}")
        } else {
            Log.e(tag, msg)
            writeToFile("ERROR", tag, msg)
        }
    }

    /** Allowlisted event labels only; no clipboard contents, arbitrary messages or stack traces. */
    fun diagnostic(component: String, action: String, outcome: String, provider: String? = null) {
        if (component !in diagnosticComponents || action !in diagnosticActions ||
            outcome !in diagnosticOutcomes || (provider != null && provider !in diagnosticProviders)) return
        val dir = logDir ?: return
        val now = System.currentTimeMillis()
        val key = "$component:$action:$provider:${outcome == "started"}"
        synchronized(diagnosticSeen) {
            val previous = diagnosticSeen[key]
            if (previous != null && previous.first == outcome && now - previous.second < 10_000L) return
            if (diagnosticSeen.size >= 256) diagnosticSeen.clear()
            diagnosticSeen[key] = outcome to now
        }
        diagnosticExecutor.execute {
            try {
                val formatter = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                formatter.timeZone = TimeZone.getTimeZone("UTC")
                val timestamp = formatter.format(Date(now))
                val day = timestamp.substring(0, 10)
                if (diagnosticCleanupDay != day) {
                    diagnosticCleanupDay = day
                    val cutoff = now - 7L * 24 * 60 * 60 * 1000
                    dir.listFiles()?.filter {
                        it.name.matches(Regex("diagnostic_native_[0-9]{4}-[0-9]{2}-[0-9]{2}\\.txt")) &&
                            it.lastModified() < cutoff
                    }?.forEach { it.delete() }
                }
                val file = File(dir, "diagnostic_native_$day.txt")
                if (file.length() >= 1024L * 1024L) file.delete()
                val record = JSONObject().put("timestamp", timestamp).put("source", "native")
                    .put("component", component).put("action", action).put("outcome", outcome)
                if (provider != null) record.put("provider", provider)
                FileWriter(file, true).use { it.write(record.toString() + "\n") }
            } catch (_: Exception) { /* Diagnostics cannot interrupt native services. */ }
        }
    }

    fun flushDiagnostics() {
        // Called from an Expo AsyncFunction, never by a service on the UI thread.
        runCatching { diagnosticExecutor.submit(Runnable { }).get(2, TimeUnit.SECONDS) }
    }

    private fun writeToFile(level: String, tag: String, msg: String) {
        val dir = logDir ?: return
        executor.execute {
            try {
                val now = Date()
                val fileName = "kotlin_${dateFormat.format(now)}.txt"
                val file = File(dir, fileName)
                val timestamp = timestampFormat.format(now)
                val line = "$timestamp $level [$tag]: $msg\n"
                FileWriter(file, true).use { it.write(line) }
            } catch (e: Exception) {
                Log.e("NativeLogger", "Failed to write log file", e)
            }
        }
    }

    private fun cleanOldLogs() {
        val dir = logDir ?: return
        executor.execute {
            try {
                val cutoff = System.currentTimeMillis() - MAX_LOG_DAYS * 24 * 60 * 60 * 1000L
                dir.listFiles()?.filter { file ->
                    file.name.startsWith("kotlin_") && file.name.endsWith(".txt")
                }?.forEach { file ->
                    val dateStr = file.name.removePrefix("kotlin_").removeSuffix(".txt")
                    try {
                        val fileDate = dateFormat.parse(dateStr)
                        if (fileDate != null && fileDate.time < cutoff) {
                            file.delete()
                        }
                    } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                Log.e("NativeLogger", "Failed to clean old logs", e)
            }
        }
    }
}
