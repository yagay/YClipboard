package expo.modules.foregroundservice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import expo.modules.nativeutil.NativeLogger

/** Credential-protected BOOT_COMPLETED only. Never starts an Activity or bypasses forced stop. */
class IndependentBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED ||
            !IndependentBackgroundPolicy.isAllowed(context)) return
        try {
            val accepted = SyncForegroundService.requestIndependentStart(context)
            NativeLogger.diagnostic("runtime", "start", if (accepted) "started" else "skipped")
            NativeLogger.i("IndependentBoot", "Boot sync requested=$accepted")
        } catch (error: Exception) {
            NativeLogger.diagnostic("runtime", "start", "failed")
            NativeLogger.e("IndependentBoot", "Cannot start background sync after boot", error)
        }
    }
}
