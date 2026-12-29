package expo.modules.nativeutil

internal data class NativeUploadIntent(
    val id: String, val scope: String, val hash: String, val baseline: String,
    val text: String, val createdAt: Long, val initial: Boolean = false,
) {
    internal fun validFor(expectedScope: String, now: Long): Boolean {
        val age = now - createdAt
        return id.length in 1..180 && scope.matches(SHA256) && scope == expectedScope &&
            baseline.matches(SHA256) && hash.matches(SHA256) && age in 0L..900_000L &&
            text.isNotBlank() && text.toByteArray(Charsets.UTF_8).size <= 64 * 1024 &&
            NativeRemoteTransport.hash(text) == hash
    }

    private companion object {
        val SHA256 = Regex("[A-F0-9]{64}")
    }
}
