package expo.modules.shizukuclipboard.gboard

import java.security.MessageDigest

/** In-memory text exchange; never writes to either database from the injected process. */
internal object GboardMerge {
    const val MAX_ROWS = 30
    const val MAX_TEXT = 4000
    const val TTL_MS = 90_000L
    const val VIRTUAL_ID_BASE = -1_000_000_000L
    private val required = setOf("_id", "text", "timestamp", "item_type")
    private val supported = required + setOf("group_id", "mime_type", "html_text", "entity_type", "sensitive", "uri")
    // 完整纯文本 schema 已由 Gboard 18.8.4 APK 转换器验证；其他版本可忽略额外列。
    val nativeColumns: Array<String> get() = arrayOf("_id", "text", "html_text", "item_type",
        "entity_type", "timestamp", "sensitive", "uri", "group_id")

    data class TimedText(val text: String, val timestamp: Long, val pinned: Boolean = false)

    // Keep text and its actual stored timestamp paired across both IPC hops.
    // An outdated sender without timestamps must not manufacture a new copy time.
    fun fromWire(texts: List<String>, timestamps: LongArray?, pinned: BooleanArray? = null): List<TimedText> {
        if (timestamps == null || texts.size != timestamps.size) return emptyList()
        return texts.take(MAX_ROWS).mapIndexedNotNull { i, text ->
            timestamps[i].takeIf { it > 0 }?.let { TimedText(text, it, pinned?.getOrNull(i) == true) }
        }
    }

    // Stable descending order: equal timestamps retain input order (native rows first).
    fun <T> newestFirst(items: List<T>, timestamp: (T) -> Long): List<T> =
        items.map { it to timestamp(it) }.sortedByDescending { it.second }.map { it.first }

    fun uniqueTimed(items: List<TimedText>, existing: Set<String>, protect: Boolean): List<TimedText> {
        val seen = existing.toMutableSet()
        return newestFirst(items, TimedText::timestamp).asSequence()
            .filter { it.timestamp > 0 && eligible(it.text, protect) && seen.add(hash(it.text)) }
            .take(MAX_ROWS).toList()
    }

    fun isVirtualId(id: Long): Boolean = id <= VIRTUAL_ID_BASE

    fun supportsSchema(columns: Array<String>, verifiedNulls: Set<String> = emptySet()): Boolean =
        columns.size == columns.toSet().size && columns.toSet().containsAll(required) &&
            (supported + verifiedNulls).containsAll(columns.toSet())

    fun virtualId(text: String): Long =
        VIRTUAL_ID_BASE - (hash(text).take(12).toLong(16) % 1_000_000_000L)

    fun virtualRow(columns: Array<String>, text: String, id: Long, timestamp: Long,
        verifiedNulls: Set<String> = emptySet(), sensitive: Boolean = false, itemType: Int = 0): Array<Any?> {
        require(supportsSchema(columns, verifiedNulls))
        return columns.map { column -> when (column) {
            "_id", "group_id" -> id
            "text" -> text
            "timestamp" -> timestamp
            "item_type" -> itemType
            "entity_type" -> 0
            "html_text" -> ""
            "sensitive" -> if (sensitive) 1 else 0
            "uri" -> null
            "mime_type" -> "text/plain"
            else -> null // 仅允许真实纯文本行中已验证为 null 的扩展列。
        } }.toTypedArray()
    }
    /**
     * Image row preparation only. The caller must verify Gboard's image model,
     * thumbnail rendering and paste path before injecting this into the adapter.
     * Do not infer item_type from the text model or write Gboard's private DB.
     */
    fun imageRow(
        columns: Array<String>,
        uri: String,
        mimeType: String,
        id: Long,
        timestamp: Long,
        imageItemType: Int,
        verifiedNulls: Set<String> = emptySet()
    ): Array<Any?> {
        require(uri.startsWith("content://") && !uri.contains('#'))
        require(mimeType in setOf("image/png", "image/jpeg", "image/webp", "image/gif"))
        require(timestamp > 0 && id <= VIRTUAL_ID_BASE)
        require(imageItemType >= 0)
        require(supportsSchema(columns, verifiedNulls))
        require("uri" in columns && "mime_type" in columns)
        return columns.map { column -> when (column) {
            "_id", "group_id" -> id
            "text", "html_text" -> null
            "timestamp" -> timestamp
            "item_type" -> imageItemType
            "entity_type" -> 0
            "sensitive" -> 0
            "uri" -> uri
            "mime_type" -> mimeType
            else -> null
        } }.toTypedArray()
    }

    fun hash(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    // History does not preserve Android sensitive metadata. Reject obvious credentials
    // as an additional precaution, not a guarantee that arbitrary text is safe.
    private val sensitive = Regex(
        """(?i)(password|passwd|passcode|otp|verification code|api[_ -]?key|access[_ -]?token|private key|密码|验证码|密钥)|^\s*\d{4,8}\s*$"""
    )
    fun eligible(text: String, protect: Boolean): Boolean =
        text.isNotBlank() && text.length <= MAX_TEXT && (!protect || !sensitive.containsMatchIn(text))

    fun unique(texts: List<String>, existing: Set<String>, protect: Boolean): List<String> {
        val seen = existing.toMutableSet()
        return texts.asSequence().filter { eligible(it, protect) && seen.add(hash(it)) }
            .take(MAX_ROWS).toList()
    }
}
