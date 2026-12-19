package expo.modules.shizukuclipboard

import android.content.ClipData
import android.os.Bundle

/** Shared clip snapshot protocol. URI metadata is never dereferenced by a privileged process. No clipboard data in logs or broadcasts. */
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
    const val EVENT = 1
    const val LEASE_MS = 45_000L

    fun unavailable() = Bundle().apply { putString("status", "unavailable") }

    fun snapshot(clip: ClipData?): Bundle {
        if (clip?.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true) {
            return Bundle().apply { putString("status", "blocked") }
        }
        if (clip != null && clip.itemCount > 0 && clip.description.hasMimeType("image/*")) {
            val uri = clip.getItemAt(0).uri
            if (uri?.scheme != "content") return unavailable()
            return Bundle().apply {
                putString("status", "ok")
                putBoolean("hasImage", true)
                putString("imageUri", uri.toString())
            }
        }
        if (clip != null && clip.itemCount > 0 && !clip.description.hasMimeType("text/*")) {
            return unavailable()
        }
        val text = if (clip != null && clip.itemCount > 0 && clip.description.hasMimeType("text/*"))
            clip.getItemAt(0).text?.toString().orEmpty() else ""
        // Binder payload limits: do not truncate or sync corrupted content.
        if (text.length > 100_000) return unavailable()
        return Bundle().apply {
            putString("status", "ok")
            putString("text", text)
        }
    }
}
