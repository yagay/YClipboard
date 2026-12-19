package expo.modules.foregroundservice

import org.junit.Assert.*
import org.junit.Test

class IndependentBackgroundPolicyTest {
    @Test fun onlyOptedInAndNotStoppedMayRestore() {
        assertFalse(independentEntryAllowed(false, false))
        assertFalse(independentEntryAllowed(false, true))
        assertFalse(independentEntryAllowed(true, true))
        assertTrue(independentEntryAllowed(true, false))
    }

    @Test fun independentStartCannotQueueAnUnvalidatedRestart() {
        val state = ForegroundServiceLaunchState()
        assertTrue(state.acceptStart(state.requestStart()))
        state.requestStop(hasInstance = true)
        assertNull(state.requestStart(allowQueue = false))
        assertNull(state.onDestroyed())
    }
}
