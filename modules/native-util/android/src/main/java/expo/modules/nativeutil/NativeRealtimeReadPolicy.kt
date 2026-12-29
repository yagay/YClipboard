package expo.modules.nativeutil

internal object NativeRealtimeReadPolicy {
    const val EVENT_DELAY_MS = 750L

    fun jsOwns(now: Long, deliveredAt: Long, interval: Long): Boolean =
        deliveredAt >= 0L && now >= deliveredAt && now - deliveredAt < maxOf(45_000L, interval * 3)

    fun delay(interval: Long, retry: Long, connected: Boolean, invalidated: Boolean): Long =
        when {
            retry > 0L -> maxOf(interval, retry)
            invalidated -> EVENT_DELAY_MS
            connected -> maxOf(interval, 15_000L)
            else -> interval
        }
}
