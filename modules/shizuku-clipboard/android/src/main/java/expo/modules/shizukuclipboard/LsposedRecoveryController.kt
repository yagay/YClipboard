package expo.modules.shizukuclipboard

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import expo.modules.foregroundservice.ServiceRuntimeSession
import expo.modules.foregroundservice.ShizukuRecovery
import expo.modules.nativeutil.NativeLogger
import java.util.UUID

/** Registers the same revocable recovery capability in SystemUI, with no Root/Shizuku dependency. */
internal class LsposedRecoveryController {
    private val main = Handler(Looper.getMainLooper())
    private val token = Binder()
    private val owner = UUID.randomUUID().toString()
    private var context: Context? = null
    private var enabled = false
    private var sequence = 0L
    private var acknowledged = false
    private val heartbeat = Runnable { renew() }

    fun setEnabled(context: Context, value: Boolean, preserveStartupFailure: Boolean = false) {
        main.post {
            this.context = context.applicationContext
            if (!value && preserveStartupFailure && ServiceRuntimeSession.hasFailedStartup()) return@post
            if (value == enabled) return@post
            enabled = value
            sequence++
            main.removeCallbacks(heartbeat)
            if (value) renew() else {
                acknowledged = false
                send(PrivilegedClipboardProtocol.RECOVERY_CLEAR)
                ShizukuRecovery.disable(context, owner)
                NativeLogger.diagnostic("recovery", "stop", "stopped", "lsposed")
            }
        }
    }

    private fun renew() {
        val ctx = context ?: return
        if (!enabled) return
        val revision = ++sequence
        val ticket = runCatching {
            ShizukuRecovery.enable(ctx, owner,
                onReady = { main.post { if (enabled) send(PrivilegedClipboardProtocol.RECOVERY_READY) } },
                onFailed = { main.post { if (enabled) send(PrivilegedClipboardProtocol.RECOVERY_FAILED) } })
        }.getOrNull()
        if (ticket == null) {
            enabled = false
            return
        }
        var replied = false
        val reply = object : ResultReceiver(main) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                if (!enabled || sequence != revision) return
                replied = true
                val ok = resultData?.getString("status") == "ok"
                if (ok != acknowledged || !ok) NativeLogger.diagnostic("recovery", "recover",
                    if (ok) "connected" else "unavailable", "lsposed")
                acknowledged = ok
                if (ok) {
                    if (ServiceRuntimeSession.isReady()) send(PrivilegedClipboardProtocol.RECOVERY_READY)
                    else if (ServiceRuntimeSession.hasFailedStartup()) send(PrivilegedClipboardProtocol.RECOVERY_FAILED)
                }
            }
        }
        send(PrivilegedClipboardProtocol.RECOVERY_WATCH, ticket, reply)
        main.postDelayed({
            if (enabled && sequence == revision && !replied) {
                acknowledged = false
                NativeLogger.diagnostic("recovery", "recover", "unavailable", "lsposed")
            }
        }, 5_000L)
        main.removeCallbacks(heartbeat)
        main.postDelayed(heartbeat, 20_000L)
    }

    private fun send(op: String, pending: PendingIntent? = null, reply: ResultReceiver? = null) {
        val ctx = context ?: return
        runCatching {
            ctx.sendBroadcast(Intent(PrivilegedClipboardProtocol.REQUEST)
                .setPackage(PrivilegedClipboardProtocol.SYSTEM_UI)
                .putExtra(PrivilegedClipboardProtocol.OP, op)
                .putExtras(Bundle().apply { putBinder(PrivilegedClipboardProtocol.RECOVERY_TOKEN, token) })
                .apply {
                    if (pending != null) putExtra(PrivilegedClipboardProtocol.RECOVERY_TICKET, pending)
                    if (reply != null) putExtra(PrivilegedClipboardProtocol.REPLY, reply)
                }, PrivilegedClipboardProtocol.SYSTEM_PERMISSION)
        }.onFailure { NativeLogger.diagnostic("recovery", "recover", "failed", "lsposed") }
    }

    fun dispose() { context?.let { setEnabled(it, false, preserveStartupFailure = true) } }
}
