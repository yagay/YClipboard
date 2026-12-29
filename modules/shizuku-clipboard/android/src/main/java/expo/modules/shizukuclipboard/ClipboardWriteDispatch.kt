package expo.modules.shizukuclipboard

/** Coordinates the IPC worker and timeout thread without a check-then-dispatch race. */
internal class ClipboardWriteDispatch(private val deadline: Long) {
    private enum class State { PENDING, DISPATCHED, FINISHED }
    private var state = State.PENDING

    @Synchronized fun begin(now: Long): Boolean {
        if (state != State.PENDING || now >= deadline) return false
        state = State.DISPATCHED
        return true
    }

    @Synchronized fun finish(): Boolean {
        if (state == State.FINISHED) return false
        state = State.FINISHED
        return true
    }

    @Synchronized fun timeout(): String? {
        if (state == State.FINISHED) return null
        val status = if (state == State.DISPATCHED) "failed" else "unavailable"
        state = State.FINISHED
        return status
    }
}
