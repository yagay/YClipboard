package expo.modules.shizukuclipboard.gboard

/** Processor message tags confirmed from AbstractAutoSpaceProcessor and its native callers. */
internal object ChineseMixedInputEvent {
    const val START_EDITOR = 2
    const val NATIVE_KEY = 4
    const val NATIVE_COMMIT = 11

    enum class Origin(val diagnostic: String) {
        PRESS("press"), LONG_PRESS("long press"), SWIPE_UP("swipe up"), COMMIT("native commit"), UNKNOWN("unknown origin")
    }

    fun origin(kind: Int, gesture: String?): Origin = when {
        kind == NATIVE_COMMIT -> Origin.COMMIT
        kind != NATIVE_KEY -> Origin.UNKNOWN
        gesture == "PRESS" -> Origin.PRESS
        gesture == "LONG_PRESS" -> Origin.LONG_PRESS
        gesture == "SLIDE_UP" -> Origin.SWIPE_UP
        else -> Origin.UNKNOWN
    }

    fun supports(kind: Int): Boolean = kind == NATIVE_KEY || kind == NATIVE_COMMIT
    fun sameSession(ownerEpoch: Long?, liveEpoch: Long): Boolean = ownerEpoch == liveEpoch

    fun literal(kind: Int, primary: Char?, committed: CharSequence?): Char? = when (kind) {
        NATIVE_KEY -> primary
        NATIVE_COMMIT -> committed?.singleOrNull()
        else -> null
    }?.takeIf(MixedInputRules::literal)
}
