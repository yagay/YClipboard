package io.github.erenche.syncclipboard.xposed.sync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** In-flight uploads whose cloud update may arrive before the upload reply. */
internal class LocalUploadEchoes {
    data class Key(val serverId: String, val serverKey: String, val hash: String)

    private val pending = mutableMapOf<Key, MutableSet<CompletableDeferred<Boolean>>>()

    @Synchronized
    fun begin(key: Key): CompletableDeferred<Boolean> {
        return CompletableDeferred<Boolean>().also { pending.getOrPut(key) { mutableSetOf() }.add(it) }
    }

    @Synchronized
    fun finish(key: Key, upload: CompletableDeferred<Boolean>, success: Boolean) {
        pending[key]?.let { uploads ->
            uploads.remove(upload)
            if (uploads.isEmpty()) {
                pending.remove(key)
            }
        }
        upload.complete(success)
    }

    suspend fun awaitMatch(key: Key): Boolean {
        val uploads = synchronized(this) { pending[key]?.toList() }.orEmpty()
        if (uploads.isEmpty()) {
            return false
        }
        // A push or poll may observe the new remote value before the PUT reply returns.
        return withTimeoutOrNull(1_200L) { uploads.any { it.await() } } == true
    }
}
