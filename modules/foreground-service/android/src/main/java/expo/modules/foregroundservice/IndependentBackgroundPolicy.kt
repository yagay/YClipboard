package expo.modules.foregroundservice

import android.content.Context

/** A narrow, persisted opt-in; never clears a user's stop or pause marker. */
internal object IndependentBackgroundPolicy {
    private const val PREFS = "independent_background"
    private const val ENABLED = "enabled"

    fun setEnabled(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(ENABLED, false) != enabled) {
            check(prefs.edit().putBoolean(ENABLED, enabled).commit()) {
                "Cannot persist independent background preference"
            }
        }
    }

    fun isAllowed(context: Context): Boolean = independentEntryAllowed(
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, false),
        SyncForegroundService.getStopReason(context) != null
    )
}

internal fun independentEntryAllowed(enabled: Boolean, stopped: Boolean): Boolean =
    enabled && !stopped
