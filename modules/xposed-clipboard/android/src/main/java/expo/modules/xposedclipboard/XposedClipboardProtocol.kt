package expo.modules.xposedclipboard

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Xposed 剪贴板桥接协议常量。
 *
 * 同时被 App 进程的 Expo 模块和 SystemUI 进程中的 LSPosed 钩子使用；
 * 两端通过显式包名广播、AIDL 回调和受 STATUS_BAR_SERVICE 保护的 ContentProvider 通信。
 */
object XposedClipboardProtocol {
    const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    const val APP_PACKAGE = "com.yagay.yclipboard"
    const val PROVIDER_AUTHORITY = "$APP_PACKAGE.xposed-clipboard"
    const val PERMISSION_BRIDGE = "$APP_PACKAGE.permission.XPOSED_BRIDGE"
    const val PERMISSION_SYSTEM_EVENT = "android.permission.STATUS_BAR_SERVICE"

    const val ACTION_REQUEST = "$APP_PACKAGE.xposed.ACTION_REQUEST"
    const val ACTION_EVENT = "$APP_PACKAGE.xposed.ACTION_EVENT"

    // 请求广播的 extras
    const val EXTRA_METHOD = "method"
    const val EXTRA_PARAMS = "params"
    const val EXTRA_CALLBACK = "callback"

    // 请求方法
    const val METHOD_PING = "ping"
    const val METHOD_HAS_TEXT = "hasText"
    const val METHOD_GET_TEXT = "getText"
    const val METHOD_HAS_IMAGE = "hasImage"
    const val METHOD_SAVE_IMAGE = "saveImage"

    // 事件广播的 extras
    const val EXTRA_EVENT_TYPE = "type"
    const val EVENT_TYPE_TEXT = "text"
    const val EVENT_TYPE_IMAGE = "image"
    const val EVENT_TYPE_OTHER = "other"

    // 回传 Bundle 的键
    const val KEY_ACTIVE = "active"
    const val KEY_VERSION = "version"
    const val KEY_SCOPE_REVISION = "scopeRevision"
    const val KEY_VALUE = "value"
    const val KEY_TEXT = "text"
    const val KEY_TEXT_FILE = "textFile"
    const val KEY_FILE_PATH = "filePath"
    const val KEY_PATH = "path"
    const val KEY_MIME_TYPE = "mimeType"
    const val KEY_WIDTH = "width"
    const val KEY_HEIGHT = "height"
    const val KEY_ERROR = "error"
    const val ERROR_NOT_IMAGE = "not_image"

    // App ContentProvider 的调用约定
    const val PROVIDER_METHOD_WRITE_FILE = "writeFile"
    const val PROVIDER_METHOD_WRITE_TEXT = "writeText"
    const val EXTRA_DEST_DIR = "destDir"
    const val EXTRA_MIME_TYPE = "mimeType"
    const val EXTRA_FILE = "file"

    /** 文本经 Binder 回传的最大字符数，超过后改走文件传输，避免触发 1MB 事务限制。 */
    const val MAX_INLINE_TEXT_CHARS = 128 * 1024

    /** 单次文件传输上限，与 xposed 模块的剪贴板附件上限保持一致。 */
    const val MAX_TRANSFER_BYTES = 256L * 1024L * 1024L

    const val MODULE_PROTOCOL_VERSION = 1
}

/** 不依赖 Android 框架的文件处理辅助函数，供 App 与 SystemUI 两端共用。 */
object XposedClipboardFiles {
    private const val BUFFER_SIZE = 64 * 1024

    /** 根据 MIME 类型推断图片扩展名。 */
    fun extensionForMimeType(mimeType: String?): String =
        expo.modules.nativeutil.ClipboardMimeTypes.extensionForMimeType(mimeType)

    /** 复制输入流到输出流，超过 [maxBytes] 时抛出异常，避免异常大小的剪贴板内容耗尽存储。 */
    @Throws(IOException::class)
    fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long): Long {
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) {
                break
            }
            total += read
            if (total > maxBytes) {
                throw IOException("Clipboard file exceeds transfer limit")
            }
            output.write(buffer, 0, read)
        }
        output.flush()
        return total
    }

    /**
     * 把目标目录解析为 [roots] 之一内部的规范路径。
     * 目录不存在时允许返回，由调用方创建；越界或非法路径返回 null。
     */
    fun resolveDirUnderRoots(rawPath: String, roots: List<File>): File? {
        if (rawPath.isBlank()) {
            return null
        }
        val candidate = try {
            File(rawPath).canonicalFile
        } catch (_: IOException) {
            return null
        }
        val allowed = roots.any { root ->
            val canonicalRoot = try {
                root.canonicalFile
            } catch (_: IOException) {
                return@any false
            }
            candidate == canonicalRoot || candidate.path.startsWith(canonicalRoot.path + File.separator)
        }
        return candidate.takeIf { allowed }
    }

    /** 解析 JS 传入的目录（支持 file:// URI 与绝对路径），并限制在应用私有目录内。 */
    fun resolveAllowedDir(context: Context, destDirPath: String): File? {
        val rawPath = if (destDirPath.startsWith("file://", ignoreCase = true)) {
            Uri.parse(destDirPath).path ?: return null
        } else {
            destDirPath
        }
        val roots = listOfNotNull(context.cacheDir, context.filesDir)
        return resolveDirUnderRoots(rawPath, roots)
    }

    /** 文本过长时不直接放入 Binder 回传 Bundle。 */
    fun shouldTransferTextAsFile(text: String): Boolean {
        return text.length > XposedClipboardProtocol.MAX_INLINE_TEXT_CHARS
    }
}
