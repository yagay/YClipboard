package expo.modules.shizukuclipboard

import org.junit.Assert.*
import org.junit.Test

class ClipboardWriteDispatchTest {
    @Test fun queuedWriteCannotStartAfterTimeout() {
        val dispatch = ClipboardWriteDispatch(100)
        assertEquals("unavailable", dispatch.timeout())
        assertFalse(dispatch.begin(90))
        assertFalse(dispatch.finish())
    }

    @Test fun dispatchedWriteTimeoutIsAmbiguousAndCannotFallback() {
        val dispatch = ClipboardWriteDispatch(100)
        assertTrue(dispatch.begin(90))
        assertEquals("failed", dispatch.timeout())
        assertFalse(dispatch.finish())
    }

    @Test fun failedDeadlineCheckDoesNotDispatch() {
        val dispatch = ClipboardWriteDispatch(100)
        assertFalse(dispatch.begin(100))
        assertEquals("unavailable", dispatch.timeout())
    }

    @Test fun completionIsSingleAndCancelsTimeout() {
        val dispatch = ClipboardWriteDispatch(100)
        assertTrue(dispatch.begin(90))
        assertFalse(dispatch.begin(91))
        assertTrue(dispatch.finish())
        assertNull(dispatch.timeout())
        assertFalse(dispatch.finish())
    }
}
