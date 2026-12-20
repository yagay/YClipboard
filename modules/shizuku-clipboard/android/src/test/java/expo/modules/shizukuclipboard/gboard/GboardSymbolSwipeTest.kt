package expo.modules.shizukuclipboard.gboard

import org.junit.Assert.*
import org.junit.Test

class GboardSymbolSwipeTest {
    private fun key(value: String, code: Int = -10009) = GboardCommaEmojiRules.Key(code, value)
    @Test fun choosesFirstNativeSymbolOrDigit() {
        assertEquals(1, GboardSymbolSwipeRules.select(listOf(key("é"), key("1"), key("@"))))
        assertEquals(0, GboardSymbolSwipeRules.select(listOf(key("！"), key("1"))))
        assertEquals(0, GboardSymbolSwipeRules.select(listOf(key("\$"))))
        assertEquals(-1, GboardSymbolSwipeRules.select(listOf(key("é"), key("ab"), key("😊"),
            key("@", -10058), key(" "), key("\n"))))
    }
    @Test fun nativeChineseDirectionalActionMustBeSingleSymbol() {
        assertTrue(GboardSymbolSwipeRules.singleSymbol(listOf(key("！"))))
        assertTrue(GboardSymbolSwipeRules.singleSymbol(listOf(key("1"))))
        assertFalse(GboardSymbolSwipeRules.singleSymbol(listOf(key("a"))))
        assertFalse(GboardSymbolSwipeRules.singleSymbol(listOf(key("@"), key("#"))))
        assertFalse(GboardSymbolSwipeRules.singleSymbol(listOf(key("@", -10058))))
    }
    @Test fun rejectsNonVerticalAndSlowGestures() {
        assertTrue(GboardSymbolSwipeRules.fast(3f, -35f, 150, 25f, 200))
        assertFalse(GboardSymbolSwipeRules.fast(35f, -30f, 150, 25f, 200))
        assertFalse(GboardSymbolSwipeRules.fast(0f, 35f, 150, 25f, 200))
        assertFalse(GboardSymbolSwipeRules.fast(0f, -35f, 201, 25f, 200))
        assertFalse(GboardSymbolSwipeRules.fast(0f, -10f, 100, 25f, 200))
    }
    @Test fun independentSettings() {
        val p = GboardPolicy.from(mapOf("symbolSwipe" to true, "symbolSwipeDistance" to 999,
            "symbolSwipeDuration" to -1))
        assertTrue(p.symbolSwipe)
        assertFalse(p.enabled)
        assertFalse(p.spaceSwipe)
        assertEquals(25, p.symbolSwipeDistance)
        assertEquals(200, p.symbolSwipeDuration)
        assertFalse(GboardPolicy().symbolSwipe)
    }
}
