package expo.modules.xposedclipboard.gboard

import org.junit.Assert.*
import org.junit.Test

class GboardMergeTest {
    @Test fun virtualRowUsesNativeSchemaAndStableReservedId() {
        val columns = arrayOf("mime_type", "text", "_id", "timestamp", "item_type", "group_id")
        val id = GboardMerge.virtualId("hello")
        assertTrue(id <= GboardMerge.VIRTUAL_ID_BASE)
        assertEquals(id, GboardMerge.virtualId("hello"))
        assertNotEquals(id, GboardMerge.virtualId("你好"))
        assertArrayEquals(arrayOf<Any?>("text/plain", "hello", id, 123L, 0, id),
            GboardMerge.virtualRow(columns, "hello", id, 123L))
        assertFalse(GboardMerge.supportsSchema(arrayOf("_id", "text", "timestamp")))
        assertFalse(GboardMerge.supportsSchema(columns + "unknown"))
        assertFalse(GboardMerge.supportsSchema(columns + "_id"))
        assertTrue(GboardMerge.supportsSchema(columns + "optional", setOf("optional")))
        assertNull(GboardMerge.virtualRow(columns + "optional", "hello", id, 123L, setOf("optional")).last())
    }


    @Test fun completeNativeTextSchemaCanBeGeneratedWithoutExistingHistory() {
        val cols = GboardMerge.nativeColumns
        val id = GboardMerge.virtualId("abc")
        assertTrue(GboardMerge.supportsSchema(cols))
        assertArrayEquals(arrayOf<Any?>(id, "abc", "", 0, 0, 123L, 0, null, id),
            GboardMerge.virtualRow(cols, "abc", id, 123L))
        val probe = GboardMerge.virtualRow(cols, "abc", id, 123L, sensitive = true, itemType = 1)
        assertEquals(1, probe[cols.indexOf("sensitive")])
        assertEquals(1, probe[cols.indexOf("item_type")])
        assertTrue(GboardMerge.isVirtualId(id))
        assertFalse(GboardMerge.isVirtualId(-1))
        assertFalse(GboardMerge.isVirtualId(123))
    }

    @Test fun sourceTimestampsSurviveWireAndDedupKeepsNewest() {
        val entries = GboardMerge.fromWire(listOf("old", "same", "same", "new"), longArrayOf(100, 200, 400, 500))
        val result = GboardMerge.uniqueTimed(entries, emptySet(), true)
        assertEquals(listOf("new", "same", "old"), result.map { it.text })
        assertEquals(listOf(500L, 400L, 100L), result.map { it.timestamp })
        assertTrue(GboardMerge.fromWire(listOf("missing"), null).isEmpty())
        assertTrue(GboardMerge.fromWire(listOf("bad"), longArrayOf(0)).isEmpty())
        assertTrue(GboardMerge.fromWire(listOf("mismatch"), longArrayOf(1, 2)).isEmpty())
        assertEquals(listOf("same", "old"), GboardMerge.uniqueTimed(entries,
            setOf(GboardMerge.hash("new")), true).map { it.text })
    }

    @Test fun pinFlagsSurviveWireAndDeduplication() {
        val entries = GboardMerge.fromWire(
            listOf("favorite", "ordinary", "favorite"),
            longArrayOf(100, 200, 300),
            booleanArrayOf(true, false, true)
        )
        val result = GboardMerge.uniqueTimed(entries, emptySet(), true)
        assertEquals(listOf("favorite", "ordinary"), result.map { it.text })
        assertEquals(listOf(true, false), result.map { it.pinned })
        assertFalse(GboardMerge.fromWire(listOf("legacy"), longArrayOf(1)).first().pinned)
        assertTrue(GboardMerge.fromWire(listOf("short", "long"), longArrayOf(1, 2),
            booleanArrayOf(true)).last().pinned == false)
    }

    @Test fun mixedRecentRowsAreNewestFirstAndStableOnTies() {
        val rows = listOf(
            "native newest" to 700L, "native tie" to 500L, "native oldest" to 200L,
            "SyncClipboard middle" to 600L, "SyncClipboard tie" to 500L, "SyncClipboard oldest" to 100L
        )
        assertEquals(listOf("native newest", "SyncClipboard middle", "native tie", "SyncClipboard tie",
            "native oldest", "SyncClipboard oldest"), GboardMerge.newestFirst(rows) { it.second }.map { it.first })
    }

    @Test fun imageRowRequiresSafeUriAndVerifiedMimeSchema() {
        val columns = GboardMerge.nativeColumns + "mime_type"
        val id = GboardMerge.virtualId("image-content-hash")
        val row = GboardMerge.imageRow(
            columns, "content://com.jericx.syncclipboardmobile.gboard.images/abc",
            "image/png", id, 123L, 7
        )
        assertEquals("content://com.jericx.syncclipboardmobile.gboard.images/abc", row[columns.indexOf("uri")])
        assertEquals("image/png", row[columns.indexOf("mime_type")])
        assertEquals(7, row[columns.indexOf("item_type")])
        assertNull(row[columns.indexOf("text")])
        assertEquals(id, row[columns.indexOf("_id")])
        assertThrows(IllegalArgumentException::class.java) {
            GboardMerge.imageRow(columns, "file:///private/image.png", "image/png", id, 123L, 7)
        }
        assertThrows(IllegalArgumentException::class.java) {
            GboardMerge.imageRow(columns, "content://provider/image", "text/plain", id, 123L, 7)
        }
        assertThrows(IllegalArgumentException::class.java) {
            GboardMerge.imageRow(GboardMerge.nativeColumns,
                "content://provider/image", "image/png", id, 123L, 7)
        }
    }

    @Test fun dedupAndSensitiveFilter() {
        assertEquals(listOf("hello", "你好"), GboardMerge.unique(
            listOf("native", "hello", "hello", "123456", "password: test", "你好"),
            setOf(GboardMerge.hash("native")), true))
        assertEquals(64, GboardMerge.hash("你好").length)
        assertFalse(GboardMerge.eligible("x".repeat(4001), false))
        assertFalse(GboardPolicy().mergeHistory)
        assertFalse(GboardPolicy().autoImport)
    }
}
