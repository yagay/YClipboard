package expo.modules.nativeutil

/** 剪贴板文件扩展名与 MIME 类型互转（供各原生模块共用，避免重复实现）。 */
object ClipboardMimeTypes {
    fun extensionForMimeType(mimeType: String?): String {
        val normalized = mimeType?.lowercase().orEmpty()
        return when {
            normalized.contains("png") -> "png"
            normalized.contains("jpeg") || normalized.contains("jpg") -> "jpg"
            normalized.contains("gif") -> "gif"
            normalized.contains("webp") -> "webp"
            normalized.contains("bmp") -> "bmp"
            else -> "png"
        }
    }

    fun mimeTypeForExtension(extension: String?): String {
        return when (extension?.lowercase().orEmpty()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            else -> "image/png"
        }
    }
}
