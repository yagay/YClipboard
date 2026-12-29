package expo.modules.shizukuclipboard

import android.content.ClipData
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns

/** Only current clipboard content; no arbitrary user-supplied URI or path. */
object PrivilegedClipboardProtocol {
    const val APP_PACKAGE = "com.yagay.yclipboard"
    const val SYSTEM_UI = "com.android.systemui"
    const val REQUEST = "com.yagay.yclipboard.CLIPBOARD_REQUEST"
    const val PERMISSION = "com.yagay.yclipboard.permission.CLIPBOARD_REQUEST"
    const val SYSTEM_PERMISSION = "android.permission.STATUS_BAR_SERVICE"
    const val REPLY = "reply"
    const val OP = "operation"
    const val SESSION = "session"
    const val SUBSCRIBE = "subscribe"
    const val UNSUBSCRIBE = "unsubscribe"
    const val RECOVERY_WATCH = "recovery_watch"
    const val RECOVERY_CLEAR = "recovery_clear"
    const val RECOVERY_READY = "recovery_ready"
    const val RECOVERY_FAILED = "recovery_failed"
    const val RECOVERY_TOKEN = "recovery_token"
    const val RECOVERY_TICKET = "recovery_ticket"
    const val READ_URI = "read_uri"
    const val WRITE_TEXT = "write_text"
    const val TEXT = "text"
    const val DEADLINE = "deadline"
    const val MAX_TEXT_LENGTH = 100_000
    const val FD = "descriptor"
    const val EVENT = 1
    const val LEASE_MS = 45_000L

    fun unavailable() = Bundle().apply { putString("status", "unavailable") }

    /** Only bounded plain text crosses the authenticated event callback. URI/file reads
     * continue through the existing explicit request, including its file-sync policy. */
    fun eventSnapshot(result: Bundle): Bundle {
        val text = result.getString("text")
        val kind = when {
            result.getString("status") == "blocked" -> "blocked"
            result.getString("status") != "ok" -> "unavailable"
            !text.isNullOrEmpty() && text.length <= MAX_TEXT_LENGTH -> "text"
            result.getBoolean("hasFile") || result.getBoolean("hasImage") -> "payload"
            else -> "empty"
        }
        return Bundle().apply {
            putString("kind", kind)
            if (kind == "text") putString("text", text)
        }
    }

    fun snapshot(clip: ClipData?): Bundle {
        if (clip?.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true) {
            return Bundle().apply { putString("status", "blocked") }
        }
        if (clip == null || clip.itemCount == 0) return Bundle().apply { putString("status", "ok") }
        val item = clip.getItemAt(0)
        // Explicit text wins; never coerce a URI or Intent into text.
        val text = item.text?.toString()
        // ClipData.Item.text is already explicit text. Some applications supply
        // non-text or incomplete MIME descriptions alongside a valid text item.
        // Rejecting that text causes a false empty snapshot even though the
        // clipboard is readable. Do not coerce URI/Intent content into text.
        if (text != null) {
            if (text.length > MAX_TEXT_LENGTH) return unavailable()
            return Bundle().apply { putString("status", "ok"); putString("text", text) }
        }
        if (clip.itemCount != 1) return unavailable()
        val uri = item.uri
        if (uri?.scheme != "content") return unavailable()
        val image = clip.description.hasMimeType("image/*")
        return Bundle().apply {
            putString("status", "ok")
            putBoolean("hasImage", image)
            putBoolean("hasFile", !image)
            putString("contentUri", uri.toString())
            putString("mimeType", if (clip.description.mimeTypeCount > 0) clip.description.getMimeType(0)
                else "application/octet-stream")
        }
    }

    /** Open a read-only descriptor using the clipboard reader's existing URI grant. No broad
     * grant, no filesystem lookup and no caller-controlled URI. The client owns its FD copy. */
    fun attachDescriptor(context: Context?, result: Bundle): Bundle {
        if (context == null || result.getString("status") != "ok") return result
        val raw = result.getString("contentUri") ?: return result
        val uri = Uri.parse(raw)
        if (uri.scheme != "content") return result
        runCatching {
            val resolver = context.contentResolver
            val type = resolver.getType(uri)
            if (!type.isNullOrBlank()) result.putString("mimeType", type)
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) result.putString("fileName", cursor.getString(0))
            }
        }
        runCatching {
            val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r")
            if (descriptor != null) result.putParcelable(FD, descriptor)
        }
        return result
    }

    @Suppress("DEPRECATION")
    fun descriptor(result: Bundle): AssetFileDescriptor? = result.getParcelable(FD)
    fun closeDescriptor(result: Bundle) { runCatching { descriptor(result)?.close() } }
}
