package expo.modules.nativeutil

/** Validate the ticket against both elapsed and wall time, as well as the current boot. */
internal object RemoteCopyTicketExpiry {
    const val TTL = 300_000L

    fun valid(savedBoot: Int, currentBoot: Int, elapsedDeadline: Long, elapsed: Long,
              wallDeadline: Long, wall: Long): Boolean =
        currentBoot >= 0 && savedBoot == currentBoot &&
            elapsedDeadline - elapsed in 1L..TTL && wallDeadline - wall in 1L..TTL
}
