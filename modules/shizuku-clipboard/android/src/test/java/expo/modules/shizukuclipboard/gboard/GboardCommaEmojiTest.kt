package expo.modules.shizukuclipboard.gboard

import org.junit.Assert.*
import org.junit.Test

class GboardCommaEmojiTest {
    private val comma = listOf(GboardCommaEmojiRules.Key(55, ","))
    private val emoji = GboardCommaEmojiRules.Key(-10058, GboardCommaEmojiRules.EXTENSION)
    private val settings = GboardCommaEmojiRules.Key(-123, null)
    private val other = GboardCommaEmojiRules.Key(-10058, "other")

    @Test fun defaultOffAndIndependent() {
        assertFalse(GboardPolicy.from(emptyMap<String, Any>()).hideCommaEmoji)
        val policy = GboardPolicy.from(mapOf("hideCommaEmoji" to true))
        assertFalse(policy.enabled)
        assertTrue(policy.hideCommaEmoji)
        assertEquals(true, policy.asMap()["hideCommaEmoji"])
    }

    @Test fun removesOnlyEmojiAndPreservesOrder() {
        assertEquals(listOf(0, 2), GboardCommaEmojiRules.retained(comma, listOf(settings, emoji, other), 3, 3))
        assertEquals(listOf(0), GboardCommaEmojiRules.retained(comma, listOf(settings, emoji), 0, 2))
        assertEquals(emptyList<Int>(), GboardCommaEmojiRules.retained(comma, listOf(emoji), 1, 1))
    }

    @Test fun acceptsNativeCommaVariants() {
        for (key in listOf(GboardCommaEmojiRules.Key(55, null), GboardCommaEmojiRules.Key(-1, ","),
            GboardCommaEmojiRules.Key(55, "，"))) {
            assertEquals(listOf(1), GboardCommaEmojiRules.retained(listOf(key), listOf(emoji, settings), 2, 2))
        }
        assertFalse(GboardCommaEmojiRules.isComma(listOf(GboardCommaEmojiRules.Key(55, "."))))
    }

    @Test fun unrelatedAndUnknownModelsFailOpen() {
        assertNull(GboardCommaEmojiRules.retained(listOf(GboardCommaEmojiRules.Key(56, ".")), listOf(emoji), 1, 1))
        assertNull(GboardCommaEmojiRules.retained(comma, listOf(other), 1, 1))
        assertNull(GboardCommaEmojiRules.retained(comma, listOf(emoji, settings), 1, 2))
        assertNull(GboardCommaEmojiRules.retained(comma, listOf(emoji, settings), 2, 1))
    }
}
