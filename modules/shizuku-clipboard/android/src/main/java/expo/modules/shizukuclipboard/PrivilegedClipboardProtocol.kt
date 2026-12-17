package expo.modules.shizukuclipboard

import android.content.ClipData
import android.os.Bundle

/** Shared, text-only snapshot protocol. No clipboard data in logs or broadcasts. */
object PrivilegedClipboardProtocol {
    const val APP_PACKAGE = "com.yagay.yclipboard"
    const val SYSTEM_UI = "com.android.systemui"
    const val REQUEST = "com.yagay.yclipboard.CLIPBOARD_REQUEST"
    const val PERMISSION = "com.yagay.yclipboard.permission.CLIPBOARD_REQUEST"
    const val SYSTEM_PERMISSION = "android.permission.STATUS_BAR_SERVICE"
    const val REPLY = "reply"

    fun unavailable() = Bundle().apply { putString("status", "unavailable") }

    fun snapshot(clip: ClipData?): Bundle {
        if (clip?.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true) {
            return Bundle().apply { putString("status", "blocked") }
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
