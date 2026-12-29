package expo.modules.xposedclipboard.gboard

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/** Copies a private app image to a hash-addressed read-only provider cache. */
internal object GboardImageStaging {
    private const val MAX_BYTES = 20L * 1024 * 1024
    private val extensions = mapOf(
        "image/png" to "png", "image/jpeg" to "jpg",
        "image/webp" to "webp", "image/gif" to "gif"
    )
    private const val AUTHORITY = "com.jericx.syncclipboardmobile.gboard.images"

    fun stage(context: Context, sourceUri: String, mimeType: String): Uri {
        val ext = extensions[mimeType] ?: throw IllegalArgumentException("Unsupported image MIME")
        val uri = Uri.parse(sourceUri)
        require(uri.scheme == "file") { "Only locally stored app images can be staged" }
        val source = File(uri.path ?: throw IllegalArgumentException("Missing image path")).canonicalFile
        val roots = listOf(context.filesDir, context.cacheDir, context.noBackupFilesDir)
            .map { it.canonicalFile }
        require(roots.any { source.path.startsWith(it.path + File.separator) }) {
            "Image must belong to the app"
        }
        require(source.isFile && source.length() in 1..MAX_BYTES) { "Invalid image size" }
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(source).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        val folder = File(context.filesDir, "gboard-images")
        check(folder.isDirectory || folder.mkdirs()) { "Cannot create image cache" }
        val destination = File(folder, "$hash.$ext")
        if (!destination.exists()) {
            val temporary = File.createTempFile("stage-", ".tmp", folder)
            try {
                source.inputStream().use { input -> temporary.outputStream().use { input.copyTo(it) } }
                check(temporary.length() == source.length()) { "Incomplete image copy" }
                check(temporary.renameTo(destination) || destination.exists()) { "Cannot publish image" }
            } finally {
                temporary.delete()
            }
        }
        return Uri.Builder().scheme("content").authority(AUTHORITY)
            .appendPath(destination.name).build()
    }
}
