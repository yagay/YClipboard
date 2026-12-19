package expo.modules.shizukuclipboard.gboard

import org.junit.Assert.*
import org.junit.Test

class GboardPolicyTest {
    private val now = 100L * 86_400_000L
    private val policy = GboardPolicy(enabled = true, limit = 50, days = 7)
    private val query = "(item_type & 1) = 0 AND (item_type & 2) = 0 AND timestamp >= ?"
    private val cleanup = "(item_type & 1) = 0 AND (item_type & 2) = 0 AND timestamp < ?"

    @Test fun defaultsAreOffAndInvalidValuesAreBounded() {
        val defaults = GboardPolicy.from(emptyMap<String, Any>())
        assertFalse(defaults.enabled)
        assertFalse(defaults.allowImport)
        assertEquals(50, GboardPolicy.from(mapOf("limit" to -1)).limit)
        assertEquals(7, GboardPolicy.from(mapOf("days" to Int.MAX_VALUE)).days)
    }

    @Test fun recognizedRecentQueryOnly() {
        val original = arrayOf((now - 3600000L).toString())
        val result = GboardHistoryRules.query(query, original, "timestamp DESC LIMIT 5", policy, now)!!
        assertEquals("timestamp DESC LIMIT 50", result.order)
        assertEquals((now - 7L * 86_400_000L).toString(), result.args[0])
        assertEquals((now - 3600000L).toString(), original[0])
        assertNull(GboardHistoryRules.query(query, original, "timestamp DESC", policy.copy(enabled = false), now))
        assertNull(GboardHistoryRules.query(query, original, "timestamp DESC", policy.copy(extendHistory = false), now))
        assertNull(GboardHistoryRules.query(query.replace("= 0", "!= 0"), original, "timestamp DESC", policy, now))
        assertNull(GboardHistoryRules.query(query + " AND _id = ?", arrayOf("1", "2"), "timestamp DESC", policy, now))
        assertNull(GboardHistoryRules.query(query + " OR _id = 1", original, "timestamp DESC", policy, now))
    }

    @Test fun deletionCannotBecomeMoreAggressiveOrAffectManualDeletes() {
        val old = arrayOf((now - 3600000L).toString())
        assertArrayEquals(arrayOf(policy.cutoff(now).toString()), GboardHistoryRules.cleanup(cleanup, old, policy, now))
        val long = arrayOf((now - 10L * 86_400_000L).toString())
        assertArrayEquals(long, GboardHistoryRules.cleanup(cleanup, long, policy, now))
        assertNull(GboardHistoryRules.cleanup("_id = ?", arrayOf("1"), policy, now))
        assertNull(GboardHistoryRules.cleanup("timestamp < ?", old, policy, now))
        assertNull(GboardHistoryRules.cleanup(cleanup + " AND _id = ?", arrayOf("1", "2"), policy, now))
    }


    @Test fun verifiedLegacyAndCombinedQueriesKeepTheirSemantics() {
        val stamp = (now - 3600000L).toString()
        val legacy = "((item_type | ?) - (item_type & ?)) & ? = 0 and timestamp >= ?"
        val args = arrayOf("0", "0", "3", stamp)
        val matched = GboardHistoryRules.query(legacy, args, "timestamp DESC limit 100", policy, now)!!
        assertTrue(matched.recentOnly)
        assertArrayEquals(arrayOf("0", "0", "3", policy.cutoff(now).toString()), matched.args)
        assertEquals("timestamp DESC LIMIT 50", matched.order)
        assertNull(GboardHistoryRules.query(legacy, arrayOf("1", "1", "3", stamp), "timestamp DESC", policy, now))
        val combined = "((item_type & 1) = 0 AND (item_type & 2) = 0 AND timestamp >= ? OR " +
            "(item_type & 1) != 0 OR (item_type & 1) = 0 AND (item_type & 2) != 0)"
        val mixed = GboardHistoryRules.query(combined, arrayOf(stamp), "timestamp DESC", policy, now)!!
        assertFalse(mixed.recentOnly)
        assertEquals("timestamp DESC", mixed.order)
        assertEquals(policy.cutoff(now).toString(), mixed.args.single())
        assertNull(GboardHistoryRules.query(combined + " OR _id = 1", arrayOf(stamp), "timestamp DESC", policy, now))
    }

    @Test fun exactProcessScope() {
        assertTrue(GboardHistoryRules.isGboardProcess(GboardPolicy.PACKAGE))
        assertTrue(GboardHistoryRules.isGboardProcess(GboardPolicy.PACKAGE + ":provider"))
        assertFalse(GboardHistoryRules.isGboardProcess(GboardPolicy.PACKAGE + ".other"))
        assertFalse(GboardHistoryRules.isGboardProcess("com.android.systemui"))
    }
}

