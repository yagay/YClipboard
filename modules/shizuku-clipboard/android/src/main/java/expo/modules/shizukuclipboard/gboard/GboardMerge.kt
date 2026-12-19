package expo.modules.shizukuclipboard.gboard

import java.security.MessageDigest

/** In-memory text exchange; never writes to either database from the injected process. */
internal object GboardMerge {
    const val MAX_ROWS = 30
    const val MAX_TEXT = 4000
    const val TTL_MS = 90_000L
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
