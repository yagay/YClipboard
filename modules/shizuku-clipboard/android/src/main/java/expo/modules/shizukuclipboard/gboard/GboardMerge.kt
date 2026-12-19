package expo.modules.shizukuclipboard.gboard

import java.security.MessageDigest

/** In-memory text exchange; never writes to either database from the injected process. */
internal object GboardMerge {
    const val MAX_ROWS = 30
    const val MAX_TEXT = 4000
    const val TTL_MS = 90_000L
    const val VIRTUAL_ID_BASE = -1_000_000_000L
    private val required = setOf("_id", "text", "timestamp", "item_type")
    private val supported = required + setOf("group_id", "mime_type")

    fun supportsSchema(columns: Array<String>, verifiedNulls: Set<String> = emptySet()): Boolean =
        columns.size == columns.toSet().size && columns.toSet().containsAll(required) &&
            (supported + verifiedNulls).containsAll(columns.toSet())

    fun virtualId(text: String): Long =
        VIRTUAL_ID_BASE - (hash(text).take(12).toLong(16) % 1_000_000_000L)

    fun virtualRow(columns: Array<String>, text: String, id: Long, timestamp: Long,
        verifiedNulls: Set<String> = emptySet()): Array<Any?> {
        require(supportsSchema(columns, verifiedNulls))
        return columns.map { column -> when (column) {
            "_id", "group_id" -> id
            "text" -> text
            "timestamp" -> timestamp
            "item_type" -> 0
            "mime_type" -> "text/plain"
            else -> null // 仅允许真实纯文本行中已验证为 null 的扩展列。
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
