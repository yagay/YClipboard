package expo.modules.shizukuclipboard

import android.content.Intent
import android.os.IBinder
import com.topjohnwu.superuser.ipc.RootService

/** Separate opt-in root-launched local service. Never starts network or sync tasks. */
class ClipboardRootService : RootService() {
    private var clipboard: ClipboardUserService? = null

    override fun onBind(intent: Intent): IBinder {
        // Reuse the upstream clipboard backend, isolated to this dedicated process.
        return (clipboard ?: ClipboardUserService(runCatching {
            createPackageContext("com.android.shell", 0)
        }.getOrNull(), applicationInfo.uid).also { clipboard = it }).asBinder()
    }
}
