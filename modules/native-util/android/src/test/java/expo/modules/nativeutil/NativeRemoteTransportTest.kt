package expo.modules.nativeutil

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class NativeRemoteTransportTest {
    private fun target(type: String = "syncclipboard", url: String = "https://example.com/dav",
                       path: Boolean = false) = NativeRemoteTransport.Server(
        "test", type, url, "user", "password", "us-east-1", "bucket", "some prefix", path)

    @Test fun basicProfileRequestPreservesBasePath() {
        val req = NativeRemoteTransport.request(target())
        assertEquals("https://example.com/dav/SyncClipboard.json", req.uri.toString())
        assertEquals("Basic dXNlcjpwYXNzd29yZA==", req.headers["Authorization"])
    }

    @Test fun s3UsesSignedEncodedObjectKey() {
        val now = Instant.parse("2026-12-29T12:00:00Z")
        val req = NativeRemoteTransport.request(target("s3", "https://s3.example.com", true), now)
        assertEquals("https://s3.example.com/bucket/some%20prefix/SyncClipboard.json", req.uri.toString())
        assertEquals("20261229T120000Z", req.headers["x-amz-date"])
        assertEquals("AWS4-HMAC-SHA256 Credential=user/20261229/us-east-1/s3/aws4_request, SignedHeaders=host;x-amz-content-sha256;x-amz-date, Signature=804d87bad096ea7eb1503808d286ec092d74b60eaa4e4c7bdf7f8f3999438104", req.headers["Authorization"])
    }

    @Test fun s3VirtualHostAndAwsEndpoint() {
        val custom = NativeRemoteTransport.request(target("s3", "https://s3.example.com"))
        assertEquals("https://bucket.s3.example.com/some%20prefix/SyncClipboard.json", custom.uri.toString())
        val aws = NativeRemoteTransport.request(target("s3", ""))
        assertEquals("https://bucket.s3.us-east-1.amazonaws.com/some%20prefix/SyncClipboard.json", aws.uri.toString())
    }

    @Test fun invalidEndpointCannotEmbedCredentials() {
        assertThrows(IllegalArgumentException::class.java) {
            NativeRemoteTransport.request(target(url = "https://user:secret@example.com"))
        }
    }

    @Test fun read404AndRefuseRedirect() {
        ServerSocket().use { server ->
            server.bind(InetSocketAddress("127.0.0.1", 0))
            server.soTimeout = 10_000
            val worker = thread(isDaemon = true) {
                repeat(2) {
                    server.accept().use { socket ->
                        socket.soTimeout = 3000
                        val reader = socket.getInputStream().bufferedReader()
                        val request = reader.readLine()
                        while (!reader.readLine().isNullOrEmpty()) { /* headers */ }
                        val response = if (request.contains("/missing/")) "HTTP/1.1 404 Not Found"
                            else "HTTP/1.1 302 Found\r\nLocation: https://example.com/"
                        socket.getOutputStream().write("$response\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    }
                }
            }
            val base = "http://127.0.0.1:${server.localPort}"
            assertThrows(NativeRemoteTransport.HttpFailure::class.java) { NativeRemoteTransport.fetch(target(url = base)) }
            assertTrue(NativeRemoteTransport.fetch(target("webdav", "$base/missing")).contains("\"text\":\"\""))
            worker.join(5000)
            assertFalse(worker.isAlive)
        }
    }

    @Test fun profileHashMatchesJsSha256() {
        assertEquals("BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD", NativeRemoteTransport.hash("abc"))
    }
}
