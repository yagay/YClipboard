package expo.modules.xposedclipboard

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import io.github.erenche.syncclipboard.common.PackageNames
import io.github.erenche.syncclipboard.common.util.ClipboardGroup
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile

/** 发布 SystemUI 引擎下载的远端附件。调用方须通过系统权限及 SystemUI 身份校验。 */
class XposedClipboardProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context ?: throw IllegalStateException("XposedClipboardProvider is not attached")
        verifyCaller(ctx)
        val args = extras ?: throw IllegalArgumentException("Missing extras")
        return when (method) {
            METHOD_PUBLISH -> publish(ctx, args)
            else -> throw IllegalArgumentException("Unknown method: $method")
        }
    }

    /** 引擎发布远端附件：把 SystemUI 提供的文件落到应用缓存并返回可粘贴的 content:// URI。 */
    private fun publish(ctx: Context, args: Bundle): Bundle {
        val name = requireNotNull(args.getString("name")) { "Missing attachment name" }
        require(ClipboardGroup.validName(name) && '/' !in name && name.toByteArray().size <= 255) {
            "Invalid attachment name"
        }
        val pfd = requireDescriptor(args)
        val identity = Binder.clearCallingIdentity()
        val parent = File(ctx.cacheDir, "clipboard-received")
        val directory = File(parent, UUID.randomUUID().toString())
        try {
            val archive = File(directory, name)
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                require(directory.mkdirs()) { "Cannot create attachment directory" }
                archive.outputStream().buffered().use { output ->
                    ClipboardGroup.copyBounded(input, MAX_PUBLISH_BYTES) { bytes, size ->
                        output.write(bytes, 0, size)
                    }
                }
            }
            val files = if (args.getBoolean("group")) flatGroupFiles(archive) else listOf(archive)
            val uris = files.map { file ->
                FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file).also {
                    ctx.grantUriPermission(
                        PackageNames.SYSTEM_UI,
                        it,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }.toString()
            }
            // 保留最近几组剪贴板附件，允许选择变化后仍可粘贴。
            parent.listFiles()?.sortedByDescending { it.lastModified() }?.filter { it != directory }
                ?.drop(2)?.forEach { it.deleteRecursively() }
            return Bundle().apply { putStringArrayList("uris", ArrayList(uris)) }
        } catch (t: Throwable) {
            directory.deleteRecursively()
            throw t
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun flatGroupFiles(archive: File): List<File> = ZipFile(archive).use { zip ->
        val entries = zip.entries().asSequence().toList()
        // 目录选择可直接粘贴原始 ZIP。
        if (entries.isEmpty() || entries.size > ClipboardGroup.MAX_ENTRIES ||
            entries.any { it.isDirectory || !ClipboardGroup.validName(it.name) || '/' in it.name }
        ) {
            return@use listOf(archive)
        }
        val destination = File(archive.parentFile, "items").also { require(it.mkdir()) }
        var remaining = MAX_PUBLISH_BYTES
        val files = entries.map { entry ->
            require(entry.size in 0..remaining) { "Attachment group too large" }
            remaining -= entry.size
            val target = File(destination, entry.name)
            require(target.createNewFile()) { "Cannot create attachment file" }
            zip.getInputStream(entry).use { input ->
                target.outputStream().buffered().use { output ->
                    val size = ClipboardGroup.copyBounded(input, entry.size) { bytes, count ->
                        output.write(bytes, 0, count)
                    }
                    require(size == entry.size) { "Attachment entry truncated" }
                }
            }
            target
        }
        archive.delete()
        files
    }

    private fun verifyCaller(ctx: Context) {
        if (callingPackage != PackageNames.SYSTEM_UI) {
            throw SecurityException("Clipboard publisher is not SystemUI")
        }
        val systemUiUid = runCatching {
            ctx.packageManager.getApplicationInfo(PackageNames.SYSTEM_UI, 0).uid
        }.getOrDefault(-1)
        if (systemUiUid >= 0 && Binder.getCallingUid() != systemUiUid) {
            throw SecurityException("Clipboard publisher UID mismatch")
        }
    }

    private fun requireDescriptor(args: Bundle): ParcelFileDescriptor {
        val pfd = if (Build.VERSION.SDK_INT >= 33) {
            args.getParcelable("file", ParcelFileDescriptor::class.java)
        } else {
            @Suppress("DEPRECATION")
            args.getParcelable("file")
        }
        return pfd ?: throw IllegalArgumentException("Missing file descriptor")
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    private companion object {
        const val METHOD_PUBLISH = "publish"
        const val MAX_PUBLISH_BYTES = 256L * 1024L * 1024L
    }
}
