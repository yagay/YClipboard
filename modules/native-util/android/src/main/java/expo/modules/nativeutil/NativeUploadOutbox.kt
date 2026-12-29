package expo.modules.nativeutil

import android.content.Context
import org.json.JSONObject
import java.util.Locale

/** Called under NativeRemoteReceiver's lock; does not read system clipboard or persist credentials. */
internal class NativeUploadOutbox(context: Context) {
    private val file = NativeRemoteEncryptedStore(context, "native-upload-outbox", 512 * 1024)

    fun get(): NativeUploadIntent? = file.read()?.let(::decode)

    fun put(intent: NativeUploadIntent) {
        file.write(JSONObject().put("id", intent.id).put("scope", intent.scope)
            .put("hash", intent.hash).put("baseline", intent.baseline)
            .put("text", intent.text).put("createdAt", intent.createdAt)
            .put("initial", intent.initial).toString())
    }

    fun clear() = file.clear()

    companion object {
        fun decode(json: String): NativeUploadIntent {
            require(json.length <= 512 * 1024)
            val data = JSONObject(json)
            return NativeUploadIntent(data.getString("id"),
                data.getString("scope").uppercase(Locale.ROOT),
                data.getString("hash").uppercase(Locale.ROOT),
                data.getString("baseline").uppercase(Locale.ROOT),
                data.getString("text"), data.getLong("createdAt"), data.optBoolean("initial"))
        }
    }
}
