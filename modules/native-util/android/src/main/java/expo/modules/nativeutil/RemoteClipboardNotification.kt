package expo.modules.nativeutil

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.widget.RemoteViews
import android.widget.Toast
import java.util.UUID

/** Holds only the latest opted-in notification, with no payload in the action intent or logs. */
internal object RemoteClipboardNotification {
    private const val CHANNEL = "remote_clipboard"
    private const val ID = 0x52434C
    private const val LIFETIME_MS = 300_000L
    private const val ECHO_MS = 30_000L
    private const val MAX_TEXT_LENGTH = 64 * 1024
    private val handler = Handler(Looper.getMainLooper())
    private data class CopyRequest(val token: String, val text: String, val deadline: Long)
    private var pending: CopyRequest? = null
    private var lastCopy: Pair<String, Long>? = null
    private var expire: Runnable? = null

    @Synchronized
    fun show(context: Context, text: String, title: String, channelName: String, copyLabel: String): Boolean {
        if (text.isBlank() || text.length > MAX_TEXT_LENGTH) {
            NativeLogger.w("RemoteClipboardNotification", "show blocked: invalid text size")
            NativeLogger.diagnostic("remote", "preview", "blocked")
            return false
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) {
            NativeLogger.w("RemoteClipboardNotification", "show blocked: app notification permission")
            NativeLogger.diagnostic("remote", "preview", "blocked")
            return false
        }
        return try {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, channelName, NotificationManager.IMPORTANCE_LOW).apply {
                    lockscreenVisibility = Notification.VISIBILITY_SECRET
                    setShowBadge(false)
                }
            )
            if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) {
                NativeLogger.w("RemoteClipboardNotification", "show blocked: content channel disabled")
                NativeLogger.diagnostic("remote", "preview", "blocked")
                return false
            }
            val token = UUID.randomUUID().toString()
            val intent = Intent(context, RemoteClipboardCopyReceiver::class.java)
                .setData(Uri.fromParts("remote-clipboard", token, null))
            val copyIntent = PendingIntent.getBroadcast(
                context, ID, intent, PendingIntent.FLAG_IMMUTABLE
            )
            val copyAction = Notification.Action.Builder(null as Icon?, copyLabel, copyIntent)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) copyAction.setAuthenticationRequired(true)
            val preview = text.take(200).replace(Regex("[\\s\\p{Cntrl}]+"), " ").trim()
                .let { if (text.length > 200) "$it…" else it }
            val builder = Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(title)
                .setContentText(preview)
                .setStyle(Notification.BigTextStyle().bigText(preview))
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setTimeoutAfter(LIFETIME_MS)
                .addAction(copyAction.build())
            // Android may hide standard action buttons until the user expands the
            // notification. Bind the SAME immutable action inside the compact content.
            // The receiver still verifies the token, expiration and device lock state.
            var compactConfigured = false
            try {
                val compact = RemoteViews(context.packageName, R.layout.remote_clipboard_compact).apply {
                    setTextViewText(R.id.remote_clipboard_preview, preview)
                    setTextViewText(R.id.remote_clipboard_copy, copyLabel)
                    setContentDescription(R.id.remote_clipboard_copy, copyLabel)
                    setOnClickPendingIntent(R.id.remote_clipboard_copy, copyIntent)
                }
                val expanded = RemoteViews(context.packageName, R.layout.remote_clipboard_expanded).apply {
                    setTextViewText(R.id.remote_clipboard_title, title)
                    setTextViewText(R.id.remote_clipboard_preview, preview)
                }
                builder.setStyle(Notification.DecoratedCustomViewStyle())
                    .setCustomContentView(compact)
                    .setCustomBigContentView(expanded)
                compactConfigured = true
            } catch (_: RuntimeException) {
                builder.setCustomContentView(null)
                    .setCustomBigContentView(null)
                    .setStyle(Notification.BigTextStyle().bigText(preview))
                NativeLogger.w("RemoteClipboardNotification", "compact layout unavailable; using standard notification")
            }
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                builder.setAutoCancel(true).setContentIntent(
                    PendingIntent.getActivity(context, ID, it, PendingIntent.FLAG_IMMUTABLE)
                )
            }
            expire?.let(handler::removeCallbacks)
            val app = context.applicationContext
            // Keep the in-memory ticket if the keystore is locked/unavailable; never fall
            // back to persisting plaintext. Invalidate any previous persistent ticket first.
            val deadline = SystemClock.elapsedRealtime() + LIFETIME_MS
            RemoteCopyTicketStore.clear(app)
            val durable = RemoteCopyTicketStore.save(app, token, text, deadline)
            NativeLogger.i("RemoteClipboardNotification", "copy ticket durable=$durable")
            pending = CopyRequest(token, text, deadline)
            expire = Runnable { expire(app, token) }.also { handler.postDelayed(it, LIFETIME_MS) }
            try {
                manager.notify(ID, builder.build())
            } catch (error: RuntimeException) {
                if (!compactConfigured) throw error
                builder.setCustomContentView(null)
                    .setCustomBigContentView(null)
                    .setStyle(Notification.BigTextStyle().bigText(preview))
                manager.notify(ID, builder.build())
                compactConfigured = false
                NativeLogger.w("RemoteClipboardNotification", "compact layout rejected; using standard notification")
            }
            NativeLogger.i("RemoteClipboardNotification", "show ok compact=$compactConfigured")
            NativeLogger.diagnostic("remote", "preview", "ok")
            true
        } catch (_: RuntimeException) {
            NativeLogger.w("RemoteClipboardNotification", "show failed")
            NativeLogger.diagnostic("remote", "preview", "failed")
            cancel(context)
            false
        }
    }

    @Synchronized
    private fun expire(context: Context, token: String) {
        if (pending?.token == token) {
            pending = null
            expire = null
            RemoteCopyTicketStore.clear(context)
        }
    }

    @Synchronized
    fun cancel(context: Context) {
        expire?.let(handler::removeCallbacks)
        expire = null
        pending = null
        RemoteCopyTicketStore.clear(context)
        context.getSystemService(NotificationManager::class.java)?.cancel(ID)
    }

    @Synchronized
    fun copy(context: Context, token: String?): Boolean {
        val keyguard = context.getSystemService(KeyguardManager::class.java) ?: return false
        if (keyguard.isDeviceLocked || keyguard.isKeyguardLocked) {
            NativeLogger.diagnostic("remote", "copy", "blocked")
            return false
        }
        val item = pending ?: RemoteCopyTicketStore.load(context)?.let {
            CopyRequest(it.token, it.text, it.deadline)
        } ?: run {
            NativeLogger.diagnostic("remote", "copy", "unavailable")
            return false
        }
        if (item.token != token || SystemClock.elapsedRealtime() > item.deadline) {
            NativeLogger.diagnostic("remote", "copy", "blocked")
            return false
        }
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: run {
            NativeLogger.diagnostic("remote", "copy", "unavailable")
            return false
        }
        return try {
            val clip = ClipData.newPlainText("SyncClipboard", item.text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            lastCopy = item.text to (SystemClock.elapsedRealtime() + ECHO_MS)
            clipboard.setPrimaryClip(clip)
            val echo = lastCopy
            handler.postDelayed({ clearEcho(echo) }, ECHO_MS)
            cancel(context)
            NativeLogger.i("RemoteClipboardNotification", "copy ok")
            NativeLogger.diagnostic("remote", "copy", "ok")
            true
        } catch (_: RuntimeException) {
            lastCopy = null
            NativeLogger.w("RemoteClipboardNotification", "copy failed")
            NativeLogger.diagnostic("remote", "copy", "failed")
            false
        }
    }

    @Synchronized
    private fun clearEcho(echo: Pair<String, Long>?) {
        if (lastCopy === echo) lastCopy = null
    }

    @Synchronized
    fun consumeCopy(text: String): Boolean {
        val marker = lastCopy ?: return false
        if (SystemClock.elapsedRealtime() > marker.second) {
            lastCopy = null
            return false
        }
        if (marker.first != text) return false
        lastCopy = null
        return true
    }
}

class RemoteClipboardCopyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!RemoteClipboardNotification.copy(context, intent.data?.schemeSpecificPart)) {
            NativeLogger.w("RemoteClipboardNotification", "copy unavailable: locked, expired or write rejected")
            Toast.makeText(context, R.string.remote_clipboard_copy_unavailable, Toast.LENGTH_SHORT).show()
        }
    }
}
