package expo.modules.nativeutil

import com.microsoft.signalr.Action1
import com.microsoft.signalr.HubConnectionBuilder
import com.microsoft.signalr.TransportEnum
import java.util.concurrent.TimeUnit

/** Push only invalidates the current profile. Payload content is never used or logged here. */
internal class NativeSignalRSubscription(
    request: NativeRemoteTransport.Request,
    profileChanged: () -> Unit,
    closed: () -> Unit,
) {
    private val hub = HubConnectionBuilder.create(request.uri.toString())
        .withHeaders(request.headers)
        .withTransport(TransportEnum.WEBSOCKETS)
        .shouldSkipNegotiate(true)
        .withHandshakeResponseTimeout(8_000)
        .setHttpClientBuilderCallback { client ->
            // Enforce the user's configured HTTPS origin, including inside OkHttp.
            client.followRedirects(false).followSslRedirects(false)
                .connectTimeout(8, TimeUnit.SECONDS)
        }
        .build()

    init {
        hub.on("RemoteProfileChanged", Action1<Any> { profileChanged() }, Any::class.java)
        hub.onClosed { closed() }
    }

    fun start(ready: () -> Unit, failure: () -> Unit) {
        hub.start().timeout(12, TimeUnit.SECONDS).subscribe({ ready() }, { failure() })
    }

    fun stop() {
        hub.stop().timeout(8, TimeUnit.SECONDS).subscribe({}, {})
    }
}
