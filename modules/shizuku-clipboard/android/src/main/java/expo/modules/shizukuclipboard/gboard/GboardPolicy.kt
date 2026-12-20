package expo.modules.shizukuclipboard.gboard

/** Independent, opt-in Gboard policy. No clipboard contents are stored in these preferences. */
internal data class GboardPolicy(
    val enabled: Boolean = false,
    val extendHistory: Boolean = true,
    val limit: Int = 50,
    val days: Int = 7,
    val protectSensitive: Boolean = true,
    val allowImport: Boolean = false,
    val mergeHistory: Boolean = false,
    val autoImport: Boolean = false,
    val hideCommaEmoji: Boolean = false,
    val spaceSwipe: Boolean = false,
    val spaceSwipeMode: String = "direction",
    val spaceSwipeDistance: Int = 45,
    val spaceSwipeDuration: Int = 180,
    val symbolSwipe: Boolean = false,
    val symbolSwipeDistance: Int = 25,
    val symbolSwipeDuration: Int = 200,
    val mixedInput: Boolean = false
) {
    companion object {
        const val PACKAGE = "com.google.android.inputmethod.latin"
        const val GROUP = "yclipboard_gboard_v1"
        val LIMITS = setOf(10, 25, 50, 100, 200, 500)
        val DAYS = setOf(1, 3, 7, 14, 30, 90)
        val SWIPE_MODES = setOf("direction", "toggle", "reverse")
        val SWIPE_DISTANCES = setOf(25, 35, 45, 60, 80, 100)
        val SWIPE_DURATIONS = setOf(120, 150, 180, 220, 250, 300)
        val SYMBOL_DISTANCES = setOf(15, 25, 35, 45, 60)
        val SYMBOL_DURATIONS = setOf(120, 160, 200, 250, 300)

        fun from(values: Map<String, *>): GboardPolicy = GboardPolicy(
            enabled = values["enabled"] == true,
            extendHistory = values["extendHistory"] as? Boolean ?: true,
            limit = (values["limit"] as? Int)?.takeIf { it in LIMITS } ?: 50,
            days = (values["days"] as? Int)?.takeIf { it in DAYS } ?: 7,
            protectSensitive = values["protectSensitive"] as? Boolean ?: true,
            allowImport = values["allowImport"] == true,
            mergeHistory = values["mergeHistory"] == true,
            autoImport = values["autoImport"] == true,
            hideCommaEmoji = values["hideCommaEmoji"] == true,
            spaceSwipe = values["spaceSwipe"] == true,
            spaceSwipeMode = (values["spaceSwipeMode"] as? String)?.takeIf { it in SWIPE_MODES } ?: "direction",
            spaceSwipeDistance = (values["spaceSwipeDistance"] as? Int)?.takeIf { it in SWIPE_DISTANCES } ?: 45,
            spaceSwipeDuration = (values["spaceSwipeDuration"] as? Int)?.takeIf { it in SWIPE_DURATIONS } ?: 180,
            symbolSwipe = values["symbolSwipe"] == true,
            symbolSwipeDistance = (values["symbolSwipeDistance"] as? Int)?.takeIf { it in SYMBOL_DISTANCES } ?: 25,
            symbolSwipeDuration = (values["symbolSwipeDuration"] as? Int)?.takeIf { it in SYMBOL_DURATIONS } ?: 200,
            mixedInput = values["mixedInput"] == true
        )
    }

    fun asMap(): Map<String, Any> = mapOf(
        "enabled" to enabled, "extendHistory" to extendHistory,
        "limit" to limit, "days" to days, "protectSensitive" to protectSensitive,
        "allowImport" to allowImport, "mergeHistory" to mergeHistory, "autoImport" to autoImport,
        "hideCommaEmoji" to hideCommaEmoji, "spaceSwipe" to spaceSwipe,
        "spaceSwipeMode" to spaceSwipeMode, "spaceSwipeDistance" to spaceSwipeDistance,
        "spaceSwipeDuration" to spaceSwipeDuration, "symbolSwipe" to symbolSwipe,
        "symbolSwipeDistance" to symbolSwipeDistance, "symbolSwipeDuration" to symbolSwipeDuration,
        "mixedInput" to mixedInput
    )

    fun cutoff(now: Long): Long = (now - days * 86_400_000L).coerceAtLeast(0)
}

/**
 * Only rewrite the recognized unpinned, non-promotion history query and explicit age cleanup.
 * Never change arbitrary SQL, pinned entries, ID-based deletes, or user initiated deletion.
 * A shorter user preference does not accelerate Gboard's original destructive cleanup.
 */
internal object GboardHistoryRules {
    private val unpinned = Regex("""\(?item_type\s*&\s*1\)?\s*=\s*0""", RegexOption.IGNORE_CASE)
    private val nonPromo = Regex("""\(?item_type\s*&\s*2\)?\s*=\s*0""", RegexOption.IGNORE_CASE)
    private val queryTime = Regex("""\btimestamp\s*>=\s*\?""", RegexOption.IGNORE_CASE)
    private val deleteTime = Regex("""\btimestamp\s*<=?\s*\?""", RegexOption.IGNORE_CASE)
    private val orderPattern = Regex("""^\s*timestamp\s+DESC(?:\s+LIMIT\s+\d+)?\s*$""", RegexOption.IGNORE_CASE)

    private fun isRecent(selection: String): Boolean =
        unpinned.containsMatchIn(selection) && nonPromo.containsMatchIn(selection) &&
            !selection.contains(Regex("""\b(?:OR|NOT|IN|SELECT|UNION)\b|;|--|/\*""", RegexOption.IGNORE_CASE))

    private fun exactFilter(selection: String, timestamp: Regex): Boolean {
        val terms = selection.split(Regex("""\s+AND\s+""", RegexOption.IGNORE_CASE)).map(String::trim)
        return terms.size == 3 && terms.count { unpinned.matches(it) } == 1 &&
            terms.count { nonPromo.matches(it) } == 1 && terms.count { timestamp.matches(it) } == 1
    }

    private fun timeSlot(selection: String, match: MatchResult, args: Array<String>): Int? {
        if (args.size != 1 || selection.count { it == '?' } != 1) return null
        val slot = selection.take(match.range.first).count { it == '?' }
        return slot.takeIf { it in args.indices && args[it].toLongOrNull()?.let { n -> n >= 0 } == true }
    }

    data class Query(val args: Array<String>, val order: String, val recentOnly: Boolean = true)

    // Gboard 18.8.4 的两种已验证 SQL 形态。只允许完整形态 + 绑定参数，
    // 不把任意 OR/表达式当作可修改的剪贴板查询。
    private fun normalized(value: String): String = value.lowercase(java.util.Locale.ROOT).replace(Regex("""\s+"""), "")
    private const val LEGACY_RECENT = "((item_type|?)-(item_type&?))&?=0andtimestamp>=?"
    private const val COMBINED = "((item_type&1)=0and(item_type&2)=0andtimestamp>=?or(item_type&1)!=0or(item_type&1)=0and(item_type&2)!=0)"

    fun query(selection: String?, args: Array<String>?, order: String?, policy: GboardPolicy, now: Long): Query? {
        if (!policy.enabled || !policy.extendHistory || selection == null || args == null ||
            order == null || !orderPattern.matches(order)) return null
        val shape = normalized(selection)
        val combined = shape == COMBINED
        val slot = when {
            combined && args.size == 1 -> 0
            shape == LEGACY_RECENT && args.size == 4 && args.take(3) == listOf("0", "0", "3") -> 3
            isRecent(selection) && exactFilter(selection, queryTime) ->
                timeSlot(selection, queryTime.find(selection) ?: return null, args) ?: return null
            else -> return null
        }
        val original = args[slot].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        val updated = args.copyOf()
        updated[slot] = minOf(original, policy.cutoff(now)).toString()
        // 混合分区查询绝不能加 LIMIT，否则可能丢掉原生固定与推荐内容。
        return Query(updated, if (combined) order else "timestamp DESC LIMIT ${policy.limit}", !combined)
    }

    fun cleanup(selection: String?, args: Array<String>?, policy: GboardPolicy, now: Long): Array<String>? {
        if (!policy.enabled || !policy.extendHistory || selection == null || args == null ||
            !isRecent(selection)) return null
        val match = deleteTime.find(selection) ?: return null
        // Accept only this known age filter, with the two flags (in any order).
        if (!exactFilter(selection, deleteTime)) return null
        val slot = timeSlot(selection, match, args) ?: return null
        return args.copyOf().apply { this[slot] = minOf(args[slot].toLong(), policy.cutoff(now)).toString() }
    }

    fun isGboardProcess(name: String): Boolean = name == GboardPolicy.PACKAGE ||
        name.startsWith(GboardPolicy.PACKAGE + ":")
}
