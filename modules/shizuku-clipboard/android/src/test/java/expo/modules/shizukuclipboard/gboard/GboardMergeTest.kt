package expo.modules.shizukuclipboard.gboard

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

