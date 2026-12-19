package expo.modules.shizukuclipboard.gboard

import org.junit.Assert.*
import org.junit.Test

class GboardMergeTest {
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
