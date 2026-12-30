package io.github.erenche.syncclipboard.xposed.sync

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalUploadEchoesTest {
    private val key = LocalUploadEchoes.Key("account", "server", "local-hash")

    @Test
    fun waitsForSuccessfulMatchingUploadWithoutBlockingOtherContentOrServers() = runBlocking {
        val echoes = LocalUploadEchoes()
        val upload = echoes.begin(key)
        val match = async(start = CoroutineStart.UNDISPATCHED) { echoes.awaitMatch(key) }

        assertFalse(echoes.awaitMatch(key.copy(hash = "other-hash")))
        assertFalse(echoes.awaitMatch(key.copy(serverKey = "other-server")))
        echoes.finish(key, upload, true)
        assertTrue(match.await())
    }

    @Test
    fun failedUploadDoesNotSuppressTheNotification() = runBlocking {
        val echoes = LocalUploadEchoes()
        val upload = echoes.begin(key)
        val match = async(start = CoroutineStart.UNDISPATCHED) { echoes.awaitMatch(key) }
        echoes.finish(key, upload, false)
        assertFalse(match.await())
    }
}
