package expo.modules.nativeutil

import org.junit.Assert.*
import org.junit.Test

class RemoteCopyTicketExpiryTest {
    @Test fun currentBootWithinBothDeadlines() {
        assertTrue(RemoteCopyTicketExpiry.valid(4, 4, 310_000, 100_000, 600_000, 400_000))
    }
    @Test fun rejectsPreviousOrUnknownBoot() {
        assertFalse(RemoteCopyTicketExpiry.valid(4, 5, 310_000, 100_000, 600_000, 400_000))
        assertFalse(RemoteCopyTicketExpiry.valid(-1, -1, 310_000, 100_000, 600_000, 400_000))
    }
    @Test fun expiresEvenIfWallClockIsChanged() {
        assertFalse(RemoteCopyTicketExpiry.valid(4, 4, 310_000, 310_000, 600_000, 400_000))
        assertFalse(RemoteCopyTicketExpiry.valid(4, 4, 310_000, 100_000, 600_000, 600_000))
        assertFalse(RemoteCopyTicketExpiry.valid(4, 4, 310_000, 100_000, 600_000, 100_000))
    }
}
