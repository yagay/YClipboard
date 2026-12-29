package expo.modules.nativeutil

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeUploadIntentTest {
    private val scope = "A".repeat(64)
    private val text = "clipboard fragment"
    private val original = NativeUploadIntent(
        "work-1", scope, NativeRemoteTransport.hash(text), "B".repeat(64), text, 1_000L
    )

    @Test fun validatesHashScopeAndLifetimeAtExecution() {
        assertTrue(original.validFor(scope, 10_000))
        assertFalse(original.validFor("C".repeat(64), 10_000))
        assertFalse(original.validFor(scope, 999))
        assertFalse(original.validFor(scope, 901_001))
        assertFalse(original.copy(text = "different data").validFor(scope, 10_000))
    }

    @Test fun boundsTheQueueAndRejectsEntriesWithoutABaseline() {
        assertFalse(original.copy(baseline = "").validFor(scope, 10_000))
        assertFalse(original.copy(id = "").validFor(scope, 10_000))
        assertFalse(original.copy(text = "你".repeat(25_000)).validFor(scope, 10_000))
    }

    @Test fun immediateDispatchIsExplicitAndDoesNotRelaxAuthorization() {
        val payload = JSONObject().put("id", original.id).put("scope", scope)
            .put("hash", original.hash).put("baseline", original.baseline)
            .put("text", text).put("createdAt", original.createdAt)
        assertFalse(NativeUploadOutbox.decode(payload.toString()).initial)
        val first = NativeUploadOutbox.decode(payload.put("initial", true).toString())
        assertTrue(first.initial)
        assertTrue(first.validFor(scope, 10_000))
        assertFalse(first.validFor("C".repeat(64), 10_000))
    }
}
