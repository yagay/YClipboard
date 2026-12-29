package expo.modules.xposedclipboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

class XposedClipboardFilesTest {

    @Test
    fun resolvesDirectoryInsideRoots() {
        val root = Files.createTempDirectory("xposed-root").toFile()
        try {
            val target = File(root, "temp_files").absolutePath
            val resolved = XposedClipboardFiles.resolveDirUnderRoots(target, listOf(root))
            assertEquals(File(target).canonicalFile, resolved)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsTraversalOutsideRoots() {
        val root = Files.createTempDirectory("xposed-root").toFile()
        try {
            val target = File(root, "../outside").path
            assertNull(XposedClipboardFiles.resolveDirUnderRoots(target, listOf(root)))
            assertNull(XposedClipboardFiles.resolveDirUnderRoots("", listOf(root)))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsSiblingDirectorySharingNamePrefix() {
        val parent = Files.createTempDirectory("xposed-parent").toFile()
        val root = File(parent, "app").apply { mkdirs() }
        val sibling = File(parent, "app-evil").apply { mkdirs() }
        try {
            assertNull(
                XposedClipboardFiles.resolveDirUnderRoots(sibling.absolutePath, listOf(root))
            )
            assertTrue(
                XposedClipboardFiles.resolveDirUnderRoots(root.absolutePath, listOf(root)) != null
            )
        } finally {
            parent.deleteRecursively()
        }
    }

    @Test
    fun copiesContentWithinLimit() {
        val payload = ByteArray(200_000) { (it % 251).toByte() }
        val output = ByteArrayOutputStream()
        val copied = XposedClipboardFiles.copyBounded(
            ByteArrayInputStream(payload),
            output,
            payload.size.toLong()
        )
        assertEquals(payload.size.toLong(), copied)
        assertTrue(payload.contentEquals(output.toByteArray()))
    }

    @Test
    fun rejectsContentExceedingLimit() {
        val output = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            XposedClipboardFiles.copyBounded(
                ByteArrayInputStream(ByteArray(1025)),
                output,
                1024
            )
        }
    }

    @Test
    fun mapsMimeTypesToImageExtensions() {
        assertEquals("png", XposedClipboardFiles.extensionForMimeType("image/png"))
        assertEquals("jpg", XposedClipboardFiles.extensionForMimeType("image/jpeg"))
        assertEquals("webp", XposedClipboardFiles.extensionForMimeType("image/webp"))
        assertEquals("gif", XposedClipboardFiles.extensionForMimeType("image/gif"))
        assertEquals("png", XposedClipboardFiles.extensionForMimeType("text/plain"))
        assertEquals("png", XposedClipboardFiles.extensionForMimeType(null))
    }

    @Test
    fun transfersOnlyOverlongTextAsFile() {
        val limit = XposedClipboardProtocol.MAX_INLINE_TEXT_CHARS
        assertFalse(XposedClipboardFiles.shouldTransferTextAsFile("a".repeat(limit)))
        assertTrue(XposedClipboardFiles.shouldTransferTextAsFile("a".repeat(limit + 1)))
    }
}
