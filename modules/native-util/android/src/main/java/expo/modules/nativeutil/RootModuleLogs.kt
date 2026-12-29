package expo.modules.nativeutil

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 通过 root 采集与模块相关的日志：
 * - logcat 中本模块、LSPosed/Xposed 框架以及 SystemUI/Gboard 注入进程的日志；
 * - LSPosed 日志目录（/data/adb/lspd/log 等）；
 * - Magisk / KernelSU / APatch 的日志文件（存在时）。
 *
 * 采集结果写入应用私有 logs/module_root_*.txt，随日志导出一起打包。
 * 没有 root 或用户拒绝授权时返回 root_unavailable，不影响普通日志导出。
 */
internal object RootModuleLogs {
    private const val TAG = "RootModuleLogs"
    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val TIMEOUT_SECONDS = 15L
    private const val RETENTION_MS = 7L * 24 * 60 * 60 * 1000

    private const val SCRIPT = """
echo "===== SyncClipboard module / LSPosed logcat ====="
logcat -d -v threadtime -s XposedClipboard:V XposedEngineBootstrap:V SyncClipboardGboard:V SyncClipboard:V LSPosed:V LSPosed-Bridge:V LSPosedManager:V Xposed:V XposedBridge:V 2>/dev/null | tail -n 3000
echo "===== SyncClipboard / module related logcat ====="
logcat -d -v threadtime 2>/dev/null | grep -E "XposedClipboard|XposedEngineBootstrap|SyncClipboardGboard|SyncClipboard|LSPosed|XposedBridge|SystemUiClipboardBridge|GboardHooks|XposedClipboardEntry" | tail -n 3000
echo "===== Root environment ====="
id 2>/dev/null
getprop ro.build.version.release 2>/dev/null
getprop ro.build.version.sdk 2>/dev/null
getprop ro.build.version.security_patch 2>/dev/null
(getprop ro.magisk.version 2>/dev/null; magisk -v 2>/dev/null; ksud --version 2>/dev/null; su -v 2>/dev/null) | head -n 5
echo "===== LSPosed logs ====="
for d in /data/adb/lspd/log /data/adb/lspd/logs /data/misc/lsposed /data/adb/modules/*lsposed*/log; do
  [ -d "${'$'}d" ] || continue
  echo "--- dir: ${'$'}d"
  ls -t "${'$'}d" 2>/dev/null | head -n 5
  for f in ${'$'}(ls -t "${'$'}d" 2>/dev/null | head -n 3); do
    [ -f "${'$'}d/${'$'}f" ] || continue
    echo "--- file: ${'$'}d/${'$'}f"
    tail -n 400 "${'$'}d/${'$'}f" 2>/dev/null
  done
done
echo "===== Root manager logs ====="
for f in /cache/magisk.log /data/adb/ksu/log/ksud.log /data/adb/ksu/log/module.log /data/adb/ksu/log/install.log /data/adb/ap/log/daemon.log; do
  [ -f "${'$'}f" ] || continue
  echo "--- file: ${'$'}f"
  tail -n 300 "${'$'}f" 2>/dev/null
done
echo "===== End ====="
"""

    fun collect(context: Context): Map<String, Any> {
        val dir = File(context.filesDir, "logs").apply { mkdirs() }
        val result = runCatching { runScript() }.getOrElse {
            NativeLogger.w(TAG, "Root log collection failed: ${it.javaClass.simpleName}")
            null
        }
        if (result == null || result.exitCode != 0 || result.output.isBlank()) {
            NativeLogger.diagnostic("logs", "collect", "unavailable", "root")
            return mapOf("status" to "root_unavailable")
        }
        val output = if (result.output.contains("===== Root environment =====")) {
            result.output
        } else {
            // 某些 root 实现把诊断输出写到 stderr 或只返回了部分内容，仍按不可用处理。
            NativeLogger.diagnostic("logs", "collect", "unavailable", "root")
            return mapOf("status" to "root_unavailable")
        }
        return try {
            cleanupOld(dir)
            val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
            val file = File(dir, "module_root_$stamp.txt")
            file.writeText(output, Charsets.UTF_8)
            NativeLogger.diagnostic("logs", "collect", "ok", "root")
            NativeLogger.i(TAG, "Root module logs collected bytes=${file.length()}")
            mapOf(
                "status" to "ok",
                "path" to file.absolutePath,
                "bytes" to file.length()
            )
        } catch (e: Exception) {
            NativeLogger.w(TAG, "Cannot write root module logs: ${e.javaClass.simpleName}")
            NativeLogger.diagnostic("logs", "collect", "failed", "root")
            mapOf("status" to "failed")
        }
    }

    private data class Result(val exitCode: Int, val output: String)

    private fun runScript(): Result? {
        val process = try {
            ProcessBuilder("su", "-c", SCRIPT).redirectErrorStream(true).start()
        } catch (_: Exception) {
            return null
        }
        val buffer = ByteArrayOutputStream()
        val reader = Thread {
            runCatching {
                process.inputStream.use { input -> copyBounded(input, buffer) }
            }
        }.apply { isDaemon = true; name = "RootModuleLogs"; start() }
        val finished = process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!finished) {
            runCatching { process.destroyForcibly() }
            reader.join(1_000)
            return null
        }
        reader.join(2_000)
        val output = synchronized(buffer) { buffer.toString(Charsets.UTF_8.name()) }
        return Result(process.exitValue(), output)
    }

    private fun copyBounded(input: InputStream, output: ByteArrayOutputStream) {
        val chunk = ByteArray(16 * 1024)
        var total = 0
        while (total < MAX_BYTES) {
            val read = input.read(chunk)
            if (read < 0) break
            val allowed = minOf(read, MAX_BYTES - total)
            synchronized(output) { output.write(chunk, 0, allowed) }
            total += allowed
        }
    }

    private fun cleanupOld(dir: File) {
        val cutoff = System.currentTimeMillis() - RETENTION_MS
        dir.listFiles()?.filter { it.name.matches(Regex("module_root_.*\\.txt")) && it.lastModified() < cutoff }
            ?.forEach { it.delete() }
    }
}
