package expo.modules.nativeutil

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Sends a previously authorized text item, without reading the system clipboard. */
internal object NativeTextUploadTransport {
    enum class Outcome { SENT, ALREADY_PRESENT, CONFLICT, CANCELLED }
    class TransferFailure : IOException("Native clipboard transfer failed")

    private const val MAX_TEXT_BYTES = 64 * 1024
    private val sha = Regex("[a-fA-F0-9]{64}")
    private val mediaType = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    fun upload(server: NativeRemoteTransport.Server, baselineHash: String, text: String,
               canSend: () -> Boolean): Outcome = uploadWith(
        server, baselineHash, text, canSend,
        fetch = { NativeRemoteTransport.fetch(server) },
        put = { target, body ->
            val request = Request.Builder().url(target.uri.toString()).put(body.toRequestBody(mediaType))
                .apply { target.headers.forEach { (name, value) -> header(name, value) } }.build()
            client.newCall(request).execute().use {
                if (!it.isSuccessful) throw NativeRemoteTransport.HttpFailure(it.code)
            }
        },
    )

    internal fun uploadWith(server: NativeRemoteTransport.Server, baselineHash: String, text: String,
                            canSend: () -> Boolean, fetch: () -> String,
                            put: (NativeRemoteTransport.Request, ByteArray) -> Unit): Outcome {
        if (!canSend()) return Outcome.CANCELLED
        require(server.type == "syncclipboard") { "Native upload requires a SyncClipboard endpoint" }
        val target = try { NativeRemoteTransport.request(server) }
            catch (_: Exception) { throw IllegalArgumentException("Invalid SyncClipboard endpoint") }
        require(target.uri.scheme == "https") { "Native upload requires HTTPS" }
        require(sha.matches(baselineHash)) { "Missing or invalid remote baseline" }
        require(text.length <= MAX_TEXT_BYTES && text.isNotBlank() &&
            Charsets.UTF_8.newEncoder().canEncode(text) &&
            text.toByteArray(Charsets.UTF_8).size <= MAX_TEXT_BYTES) { "Invalid clipboard text" }

        val wanted = NativeRemoteTransport.hash(text)
        val body = JSONObject().put("type", "Text").put("hash", wanted)
            .put("text", text).put("hasData", false).toString().toByteArray(Charsets.UTF_8)
        val current = remoteHash(sanitized { fetch() }) ?: return Outcome.CONFLICT
        if (!canSend()) return Outcome.CANCELLED
        if (current.equals(wanted, true)) return Outcome.ALREADY_PRESENT
        if (!current.equals(baselineHash, true)) return Outcome.CONFLICT
        // The server's profile endpoint does not guarantee atomic compare-and-write.
        sanitized { put(target, body) }
        return Outcome.SENT
    }

    private fun remoteHash(encoded: String): String? {
        val profile = try { JSONObject(encoded) } catch (_: Exception) { return null }
        val type = profile.opt("type") as? String ?: return null
        val text = profile.opt("text") as? String ?: return null
        val hasData = profile.opt("hasData") as? Boolean ?: return null
        if (type !in setOf("Text", "Image", "File", "Group")) return null
        val supplied = profile.opt("hash")
        val hash = if (supplied == null || supplied == JSONObject.NULL) ""
            else supplied as? String ?: return null
        if (type == "Text" && !hasData) {
            val actual = NativeRemoteTransport.hash(text)
            return if (hash.isEmpty() || hash.equals(actual, true)) actual else null
        }
        if (!hasData || (profile.opt("dataName") as? String).isNullOrBlank()) return null
        return hash.takeIf(sha::matches)
    }

    private inline fun <T> sanitized(block: () -> T): T = try { block() }
        catch (failure: NativeRemoteTransport.HttpFailure) { throw failure }
        catch (_: Exception) { throw TransferFailure() }
}
