package expo.modules.xposedclipboard.gboard

import org.junit.Assert.assertEquals
import org.junit.Test

class SystemUiRestartStatusTest {
    @Test fun rootSessionAndProcessErrorsAreDistinct() {
        val expected = mapOf(
            0 to "ok", 1 to "root_session_failed", 40 to "root_session_failed",
            41 to "root_not_granted", 42 to "target_not_running",
            43 to "target_lookup_failed", 44 to "target_ambiguous", 45 to "restart_rejected"
        )
        expected.forEach { (code, state) ->
            assertEquals(state, SystemUiRestartStatus.fromExitCode(code))
        }
    }
}
