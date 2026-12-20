package expo.modules.shizukuclipboard.gboard

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/**
 * Read-only image transport for Gboard. Only app-staged, hash-named files are visible.
 * Caller must grant the exact URI to Gboard; no directory traversal or file:// access.
 * Staging and the image model hook are deliberately separate.
 */
class GboardImageProvider : ContentProvider() {
    private val allowed = Regex("^[a-f0-9]{64}\\.(png|jpg|webp|gif)$")
    private fun image(uri: Uri): File? {
        if (uri.pathSegments.size != 1) return null
        val name = uri.lastPathSegment ?: return null
        if (!allowed.matches(name)) return null
        val base = File(context?.filesDir ?: return null, "gboard-images")
        val candidate = File(base, name)
        return candidate.takeIf { it.isFile && it.canonicalFile.parentFile == base.canonicalFile }
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? = when (image(uri)?.extension) {
        "png" -> "image/png"
        "jpg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        else -> null
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode == "r") { "Read-only image provider" }
        val file = image(uri) ?: throw java.io.FileNotFoundException("Image unavailable")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val file = image(uri) ?: return null
        val columns = (projection?.toList() ?: listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
            .filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }
        return MatrixCursor(columns.toTypedArray(), 1).apply {
            addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) file.name else file.length() })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("Read-only")
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Read-only")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Read-only")
}
