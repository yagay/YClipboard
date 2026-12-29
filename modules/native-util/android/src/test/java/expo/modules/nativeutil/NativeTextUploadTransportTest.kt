package expo.modules.nativeutil

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeTextUploadTransportTest {
    private val server = NativeRemoteTransport.Server(
        "primary", "syncclipboard", "https://example.test/sync/base/",
        "user", "password", "", "", "", false,
    )
    private val old = "old text"
    private val baseline = NativeRemoteTransport.hash(old).lowercase()
    private val next = "授权 ✓\nhello"
    private fun profile(text: String, claimedHash: String? = null) = JSONObject()
        .put("type", "Text").put("hasData", false).put("text", text)
        .apply { if (claimedHash != null) put("hash", claimedHash) }.toString()

    @Test fun matchingBaselineWritesPlainTextOnlyToConfiguredOrigin() {
        var writes = 0
        val result = NativeTextUploadTransport.uploadWith(server, baseline, next, { true }, { profile(old) }) { target, body ->
            writes++
            assertEquals("https://example.test/sync/base/SyncClipboard.json", target.uri.toString())
            assertEquals("Basic dXNlcjpwYXNzd29yZA==", target.headers["Authorization"])
            val dto = JSONObject(body.toString(Charsets.UTF_8))
            assertEquals("Text", dto.getString("type"))
            assertEquals(next, dto.getString("text"))
            assertEquals(NativeRemoteTransport.hash(next), dto.getString("hash"))
            assertFalse(dto.getBoolean("hasData"))
        }
        assertEquals(NativeTextUploadTransport.Outcome.SENT, result)
        assertEquals(1, writes)
    }

    @Test fun noReplayWhenRemoteChangedOrAlreadyContainsSameText() {
        fun send(snapshot: String) = NativeTextUploadTransport.uploadWith(server, baseline, next,
            { true }, { snapshot }, { _, _ -> fail("Unexpected PUT") })
        assertEquals(NativeTextUploadTransport.Outcome.CONFLICT, send(profile("other device")))
        assertEquals(NativeTextUploadTransport.Outcome.ALREADY_PRESENT, send(profile(next)))
        assertEquals(NativeTextUploadTransport.Outcome.CONFLICT, send(profile("forged hash", baseline)))
        assertEquals(NativeTextUploadTransport.Outcome.CONFLICT, send("{malformed"))
    }

    @Test fun cancelledBetweenGetAndPutCannotWrite() {
        var consent = true
        val result = NativeTextUploadTransport.uploadWith(server, baseline, next, { consent },
            { consent = false; profile(old) }, { _, _ -> fail("Unexpected PUT") })
        assertEquals(NativeTextUploadTransport.Outcome.CANCELLED, result)
    }

    @Test fun cleartextOrWrongBackendIsRejectedBeforeNetwork() {
        for (target in listOf(server.copy(url = "http://example.test"), server.copy(type = "webdav"))) {
            assertThrows(IllegalArgumentException::class.java) {
                NativeTextUploadTransport.uploadWith(target, baseline, next, { true },
                    { error("Unexpected GET") }, { _, _ -> fail("Unexpected PUT") })
            }
        }
    }

    @Test fun dropsDiagnosticsThatCouldContainContentOrCredentials() {
        val failure = assertThrows(NativeTextUploadTransport.TransferFailure::class.java) {
            NativeTextUploadTransport.uploadWith(server, baseline, next, { true },
                { profile(old) }, { _, _ -> throw java.io.IOException("private payload") })
        }
        assertEquals("Native clipboard transfer failed", failure.message)
        assertNull(failure.cause)
    }
}
