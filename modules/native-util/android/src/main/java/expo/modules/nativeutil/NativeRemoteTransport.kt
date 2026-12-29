package expo.modules.nativeutil

import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Read-only profile transport; the existing upload/file/history APIs remain authoritative. */
internal object NativeRemoteTransport {
    data class Server(val id: String, val type: String, val url: String,
                      val username: String, val password: String, val region: String,
                      val bucket: String, val prefix: String, val pathStyle: Boolean)
    data class Request(val uri: URI, val headers: Map<String, String>)
    private const val PROFILE = "SyncClipboard.json"
    private const val MAX_PROFILE_BYTES = 1024 * 1024
    private val dateFormat = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US)
        .withZone(ZoneOffset.UTC)

    fun hash(text: String): String = digest(text).uppercase(Locale.ROOT)
    private fun digest(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).hex()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }
    private fun hmac(key: ByteArray, text: String): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(text.toByteArray(Charsets.UTF_8))
    }

    fun encodePath(path: String): String = buildString {
        for (byte in path.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt() and 255
            if (c in 65..90 || c in 97..122 || c in 48..57 || c in listOf(45, 46, 95, 126, 47)) {
                append(c.toChar())
            } else append('%').append("%02X".format(Locale.ROOT, c))
        }
    }

    private fun endpoint(raw: String): URI = URI(raw.trim().trimEnd('/')).also {
        require(it.scheme in listOf("http", "https") && it.host != null &&
            it.rawUserInfo == null && it.rawQuery == null && it.rawFragment == null)
    }

    fun request(server: Server, now: Instant = Instant.now()): Request {
        if (server.type != "s3") {
            require(server.type == "syncclipboard" || server.type == "webdav")
            val base = endpoint(server.url)
            val auth = if (server.type == "syncclipboard")
                server.username.isNotEmpty() && server.password.isNotEmpty()
            else server.username.isNotBlank() || server.password.isNotBlank()
            val headers = if (auth) mapOf("Authorization" to ("Basic " + Base64.getEncoder()
                .encodeToString("${server.username}:${server.password}".toByteArray(Charsets.UTF_8)))) else emptyMap()
            return Request(URI(base.toString() + "/" + PROFILE), headers)
        }
        val region = server.region.ifBlank { "us-east-1" }.trim()
        require(region.matches(Regex("[a-zA-Z0-9-]+")) && server.bucket.matches(Regex("[a-zA-Z0-9._-]+")))
        require(server.username.isNotBlank() && server.password.isNotEmpty())
        val custom = server.url.isNotBlank()
        val base = if (custom) endpoint(server.url) else endpoint("https://${server.bucket}.s3.$region.amazonaws.com")
        val host = if (custom && !server.pathStyle) "${server.bucket}.${base.rawAuthority}" else base.rawAuthority
        val key = listOf(server.prefix.trim('/'), PROFILE).filter { it.isNotEmpty() }.joinToString("/")
        val path = (if (custom && server.pathStyle) base.rawPath.trimEnd('/') + "/" + encodePath(server.bucket) else "") +
            "/" + encodePath(key)
        val uri = endpoint("${base.scheme}://$host").resolve(URI(path))
        val stamp = dateFormat.format(now)
        val date = stamp.substring(0, 8)
        val signed = "host;x-amz-content-sha256;x-amz-date"
        val payload = "UNSIGNED-PAYLOAD"
        val canonicalHeaders = "host:$host\nx-amz-content-sha256:$payload\nx-amz-date:$stamp\n"
        val canonical = "GET\n${uri.rawPath}\n\n$canonicalHeaders\n$signed\n$payload"
        val scope = "$date/$region/s3/aws4_request"
        val toSign = "AWS4-HMAC-SHA256\n$stamp\n$scope\n${digest(canonical)}"
        val signingKey = hmac(hmac(hmac(hmac(("AWS4" + server.password).toByteArray(Charsets.UTF_8),
            date), region), "s3"), "aws4_request")
        val signature = hmac(signingKey, toSign).hex()
        return Request(uri, mapOf("x-amz-date" to stamp, "x-amz-content-sha256" to payload,
            "Authorization" to "AWS4-HMAC-SHA256 Credential=${server.username.trim()}/$scope, SignedHeaders=$signed, Signature=$signature"))
    }

    /** Only the configured HTTPS SyncClipboard origin supports native SignalR. */
    fun pushRequest(server: Server): Request? {
        if (server.type != "syncclipboard") return null
        val profile = request(server)
        if (profile.uri.scheme != "https") return null
        return profile.copy(uri = URI(profile.uri.toString().removeSuffix(PROFILE) + "SyncClipboardHub"))
    }

    /** Never forward credentials on redirects. Bound response memory and all I/O deadlines. */
    fun fetch(server: Server): String {
        val request = request(server)
        val connection = request.uri.toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8_000
            connection.readTimeout = 8_000
            connection.useCaches = false
            connection.setRequestProperty("Cache-Control", "no-cache")
            request.headers.forEach(connection::setRequestProperty)
            val status = connection.responseCode
            if (status == 404 && server.type != "syncclipboard") return """{"type":"Text","hasData":false,"text":""}"""
            if (status !in 200..299) throw HttpFailure(status)
            return connection.inputStream.use { stream ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20)
                while (true) {
                    check(System.nanoTime() < deadline)
                    val count = stream.read(buffer)
                    if (count < 0) break
                    require(output.size() + count <= MAX_PROFILE_BYTES)
                    output.write(buffer, 0, count)
                }
                output.toString("UTF-8")
            }
        } finally { connection.disconnect() }
    }
    class HttpFailure(val status: Int) : Exception()
}
