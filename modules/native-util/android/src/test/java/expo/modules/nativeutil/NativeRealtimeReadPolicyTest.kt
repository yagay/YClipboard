package expo.modules.nativeutil

import org.junit.Assert.*
import org.junit.Test

class NativeRealtimeReadPolicyTest {
    @Test fun javascriptLeaseExpiresAfterThreeSlowPolls() {
        assertTrue(NativeRealtimeReadPolicy.jsOwns(179_999, 0, 60_000))
        assertFalse(NativeRealtimeReadPolicy.jsOwns(180_000, 0, 60_000))
        assertFalse(NativeRealtimeReadPolicy.jsOwns(1_000, -1, 3_000))
    }

    @Test fun activePushUsesSlowRepairButNewEventsNeverWaitForIt() {
        assertEquals(15_000L, NativeRealtimeReadPolicy.delay(3_000, 0, true, false))
        assertEquals(3_000L, NativeRealtimeReadPolicy.delay(3_000, 0, false, false))
        assertEquals(750L, NativeRealtimeReadPolicy.delay(3_000, 0, true, true))
        assertEquals(12_000L, NativeRealtimeReadPolicy.delay(3_000, 12_000, true, true))
    }

    @Test fun pushUsesConfiguredSecureSyncClipboardOriginAndPreservesBasePath() {
        val server = NativeRemoteTransport.Server(
            "account", "syncclipboard", "https://example.test:8443/sync/root/", "u", "p",
            "", "", "", false
        )
        val req = NativeRemoteTransport.pushRequest(server)
        assertEquals("https://example.test:8443/sync/root/SyncClipboardHub", req?.uri.toString())
        assertEquals("Basic dTpw", req?.headers?.get("Authorization"))
        assertNull(NativeRemoteTransport.pushRequest(server.copy(type = "webdav")))
        assertNull(NativeRemoteTransport.pushRequest(server.copy(url = "http://example.test/")))
        assertThrows(IllegalArgumentException::class.java) {
            NativeRemoteTransport.pushRequest(server.copy(url = "https://u:p@example.test/"))
        }
    }
}
