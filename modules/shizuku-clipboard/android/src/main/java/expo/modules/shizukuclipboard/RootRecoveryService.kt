package expo.modules.shizukuclipboard

import android.app.PendingIntent
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import com.topjohnwu.superuser.ipc.RootService

/** Daemon mode is intentionally recovery-only: no clipboard, credentials or networking as root. */
class RootRecoveryService : RootService() {
    @Volatile private var owner: IBinder? = null
    private val recovery = RecoveryWatch { revoked ->
        Handler(Looper.getMainLooper()).post {
            if (owner == revoked) stopSelf()
        }
    }
    private var ownerUid = -1
    private val binder = object : IRootRecoveryService.Stub() {
        @Synchronized
        override fun watch(token: IBinder, pending: PendingIntent) {
            val uid = Binder.getCallingUid()
            require(pending.creatorUid == uid && pending.creatorPackage == packageName)
            require(uid == applicationInfo.uid)
            recovery.watch(token, pending)
            owner = token
            ownerUid = uid
        }

        @Synchronized
        override fun clear(token: IBinder) {
            if (owner != token || ownerUid != Binder.getCallingUid()) return
            recovery.clear(token)
            owner = null
            ownerUid = -1
        }

        @Synchronized
        override fun ready(token: IBinder) {
            if (owner == token && ownerUid == Binder.getCallingUid()) recovery.ready(token)
        }

        @Synchronized
        override fun failed(token: IBinder) {
            if (owner == token && ownerUid == Binder.getCallingUid()) recovery.startupFailed(token)
        }
    }

    override fun onBind(intent: Intent): IBinder = binder
    override fun onDestroy() { recovery.close() }
}
