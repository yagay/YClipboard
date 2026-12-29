package expo.modules.nativeutil

import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import org.junit.Assert.*
import org.junit.Test
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NativeSignalRSubscriptionTest {
    @Test fun receivesAnInvalidationWithoutNegotiatingOrRequestingAnAlternateHost() {
        MockWebServer().use { server ->
            val changed = CountDownLatch(1)
            val ready = CountDownLatch(1)
            val error = CountDownLatch(1)
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    onMessage(webSocket, bytes.utf8())
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (!text.contains("\"protocol\"")) return
                    webSocket.send("{}\u001e")
                    webSocket.send(
                        """{"type":1,"target":"RemoteProfileChanged","arguments":[{"text":"fixture"}]}""" + '\u001e'
                    )
                }
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }
            }))
            // Only this in-memory test request uses loopback HTTP. The production
            // request factory is tested separately to accept HTTPS only.
            val endpoint = server.url("/sync/SyncClipboardHub").toString()
            val subscription = NativeSignalRSubscription(
                NativeRemoteTransport.Request(URI(endpoint), mapOf("Authorization" to "Basic fixture")),
                { changed.countDown() }, {}
            )
            try {
                subscription.start({ ready.countDown() }, { error.countDown() })
                assertTrue(ready.await(5, TimeUnit.SECONDS))
                assertTrue(changed.await(5, TimeUnit.SECONDS))
                assertEquals(1L, error.count)
                val request = server.takeRequest(2, TimeUnit.SECONDS)
                assertEquals("/sync/SyncClipboardHub", request?.path)
                assertEquals("Basic fixture", request?.getHeader("Authorization"))
                assertEquals(1, server.requestCount)
            } finally {
                subscription.stop()
            }
        }
    }
    @Test fun doesNotFollowRedirectsOrSendAuthenticationToAnotherServer() {
        MockWebServer().use { original ->
            MockWebServer().use { redirected ->
                val failure = CountDownLatch(1)
                original.enqueue(MockResponse().setResponseCode(302)
                    .addHeader("Location", redirected.url("/other")))
                val req = NativeRemoteTransport.Request(
                    URI(original.url("/SyncClipboardHub").toString()),
                    mapOf("Authorization" to "Basic fixture")
                )
                val subscription = NativeSignalRSubscription(req, {}, {})
                try {
                    subscription.start({}, { failure.countDown() })
                    assertTrue(failure.await(5, TimeUnit.SECONDS))
                    assertEquals(1, original.requestCount)
                    assertEquals(0, redirected.requestCount)
                } finally {
                    subscription.stop()
                }
            }
        }
    }
}
