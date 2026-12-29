package expo.modules.shizukuclipboard

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import expo.modules.nativeutil.NativeLogger
import com.topjohnwu.superuser.ipc.RootService
import expo.modules.foregroundservice.ServiceRuntimeSession
import expo.modules.foregroundservice.ShizukuRecovery
import java.util.UUID

/** Controls a separate libsu daemon with a revocable PendingIntent, using the official Headless
 * entry point. Only explicit user selection starts it. All state transitions run on main. */
internal class RootRecoveryController {
    private val main = Handler(Looper.getMainLooper())
    private val token = Binder()
    private val owner = UUID.randomUUID().toString()
    private var requested = false
    private var remote: IRootRecoveryService? = null
    private var connection: ServiceConnection? = null
    private var context: Context? = null
    private var connectedOnce = false
    private val rebind = UserServiceRebind(
        schedule = { delay, action ->
            val callback = Runnable { action() }
            main.postDelayed(callback, delay)
            val cancel: () -> Unit = { main.removeCallbacks(callback) }
            cancel
        },
        canBind = { requested && connection == null },
        bind = { connect() }
    )

    private fun intent(context: Context) = Intent(context, RootRecoveryService::class.java)
        .addCategory(RootService.CATEGORY_DAEMON_MODE)

    fun setEnabled(context: Context, enabled: Boolean, preserveStartupFailure: Boolean = false) {
        main.post {
            this.context = context.applicationContext
            if (!enabled && preserveStartupFailure && ServiceRuntimeSession.hasFailedStartup()) return@post
            NativeLogger.diagnostic("recovery", if (enabled) "start" else "stop", if (enabled) "started" else "stopped", "root")
            if (enabled) {
                if (!requested) {
                    requested = true
                    rebind.setRecoveryRequested(true)
                    connect()
                }
            } else {
                requested = false
                rebind.setRecoveryRequested(false)
                ShizukuRecovery.disable(context, owner)
                runCatching { remote?.clear(token) }
                val old = connection
                connection = null
                remote = null
                if (old != null) runCatching { RootService.unbind(old) }
                if (connectedOnce) runCatching { RootService.stop(intent(context)) }
                connectedOnce = false
            }
        }
    }

    private fun connect() {
        if (!requested || connection != null) return
        val ctx = context ?: return
        val current = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (connection !== this || !requested) {
                    runCatching { RootService.unbind(this) }
                    if (!requested) runCatching { RootService.stop(intent(ctx)) }
                    return
                }
                connectedOnce = true
                val service = IRootRecoveryService.Stub.asInterface(binder)
                remote = service
                try {
                    val ticket = ShizukuRecovery.enable(ctx, owner,
                        onReady = { main.post { if (requested) runCatching { remote?.ready(token) } } },
                        onFailed = { main.post { if (requested) runCatching { remote?.failed(token) } } }
                    ) ?: throw IllegalStateException("Recovery stopped by user")
                    service.watch(token, ticket)
                    if (ServiceRuntimeSession.isReady()) service.ready(token)
                    else if (ServiceRuntimeSession.hasFailedStartup()) service.failed(token)
                    rebind.cancel()
                    NativeLogger.diagnostic("recovery", "recover", "connected", "root")
                    Log.i("YClipboardRecovery", "Root daemon registered")
                } catch (_: Exception) { disconnected(this) }
            }
            override fun onServiceDisconnected(name: ComponentName) { disconnected(this) }
            override fun onBindingDied(name: ComponentName) { disconnected(this) }
            override fun onNullBinding(name: ComponentName) { disconnected(this) }
        }
        connection = current
        runCatching { RootService.bind(intent(ctx), current) }.onFailure { disconnected(current) }
        main.postDelayed({
            if (connection === current && remote == null) disconnected(current)
        }, 8_000)
    }

    private fun disconnected(current: ServiceConnection) {
        if (connection !== current) return
        connection = null
        remote = null
        runCatching { RootService.unbind(current) }
        NativeLogger.diagnostic("recovery", "recover", "unavailable", "root")
        Log.w("YClipboardRecovery", "Root daemon unavailable; foreground runtime remains active")
        if (requested) rebind.failed()
    }

    fun dispose() {
        context?.let { setEnabled(it, false, preserveStartupFailure = true) }
    }
}
