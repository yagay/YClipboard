package expo.modules.nativeutil

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** A single encrypted, no-backup, short-lived copy ticket. Never put clipboard text in an Intent. */
internal object RemoteCopyTicketStore {
    private const val KEY_ALIAS = "syncclipboard.remote-copy.v1"
    private const val TTL = RemoteCopyTicketExpiry.TTL
    private const val MAX_BYTES = 512 * 1024

    data class Ticket(val token: String, val text: String, val deadline: Long)

    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "remote-copy-ticket"))
    private fun bootCount(context: Context) =
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)

    private fun key(create: Boolean): SecretKey? {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) return null
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUnlockedDeviceRequired(true)
                .build())
        }.generateKey()
    }

    @Synchronized
    fun save(context: Context, token: String, text: String, deadline: Long): Boolean {
        val target = file(context)
        return runCatching {
            val boot = bootCount(context)
            if (boot < 0) return false
            val payload = JSONObject()
                .put("token", token).put("text", text).put("deadline", deadline)
                .put("wallDeadline", System.currentTimeMillis() + TTL).put("boot", boot)
                .toString().toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key(true) ?: return false)
            val encoded = byteArrayOf(cipher.iv.size.toByte()) + cipher.iv + cipher.doFinal(payload)
            if (encoded.size > MAX_BYTES) return false
            val output = target.startWrite()
            try {
                output.write(encoded)
                target.finishWrite(output)
            } catch (error: Exception) {
                target.failWrite(output)
                throw error
            }
            true
        }.getOrDefault(false)
    }

    @Synchronized
    fun load(context: Context): Ticket? {
        val target = file(context)
        return runCatching {
            if (!target.baseFile.exists()) return null
            if (target.baseFile.length() !in 1L..MAX_BYTES.toLong()) {
                target.delete()
                return null
            }
            val raw = target.readFully()
            val ivLength = raw[0].toInt() and 255
            if (ivLength != 12 || raw.size <= 1 + ivLength + 16) {
                target.delete()
                return null
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(false) ?: return null,
                GCMParameterSpec(128, raw.copyOfRange(1, 1 + ivLength)))
            val json = JSONObject(String(cipher.doFinal(raw.copyOfRange(1 + ivLength, raw.size)), Charsets.UTF_8))
            val deadline = json.getLong("deadline")
            val elapsed = SystemClock.elapsedRealtime()
            val boot = bootCount(context)
            if (!RemoteCopyTicketExpiry.valid(json.getInt("boot"), boot, deadline, elapsed,
                    json.getLong("wallDeadline"), System.currentTimeMillis())) {
                target.delete()
                return null
            }
            Ticket(json.getString("token"), json.getString("text"), deadline)
        }.getOrNull()
    }

    @Synchronized fun clear(context: Context) { runCatching { file(context).delete() } }
}
