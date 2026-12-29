package expo.modules.nativeutil

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Native fallback owned by the existing Android service, not by a React context.
 * The JS runtime remains the full-featured sync owner. A stale/missing successful
 * JS delivery activates native profile reception; native records are drained into
 * the existing SQLite history by JS after recovery.
 */
object NativeRemoteReceiver {
    private const val TAG = "NativeRemoteReceiver"
    private const val MAX_QUEUE = 64
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private var app: Context? = null
    private var config: JSONObject? = null
    private var configLoaded = false
    private var generation = 0L
    private var owner: Any? = null
    private var scheduled: ScheduledFuture<*>? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastJsDelivery = -1L
    private var nextAttempt = 0L
    private var retry = 0L
    private var lastOutcome = ""
    private var snapshot: JSONObject? = null
    private var push: NativeSignalRSubscription? = null
    private var pushTicket = 0L
    private var pushConnected = false
    private var pushBackoff = 0L
    private var nextPushAttempt = 0L
    private var eventRevision = 0L
    private var eventWake: ScheduledFuture<*>? = null
    private var uploadRevision = 0L
    private var uploadRunning = false

    private fun configStore(ctx: Context) = NativeRemoteEncryptedStore(ctx, "native-remote-config", 128 * 1024)
    private fun inboxStore(ctx: Context) = NativeRemoteEncryptedStore(ctx, "native-remote-inbox", 8 * 1024 * 1024)
    private fun receipts(ctx: Context) = ctx.getSharedPreferences("native_remote_receipts", Context.MODE_PRIVATE)
    private fun log(stage: String, outcome: String) {
        NativeLogger.i(TAG, "stage=$stage outcome=$outcome")
        val action = when (stage) {
            "configure" -> "settings"
            "restore", "network" -> "recover"
            "start", "stop", "preview" -> stage
            "persist", "inbox", "ack", "previewReceipt" -> "write"
            "fetch" -> "poll"
            "push" -> "connect"
            "upload" -> "upload"
            else -> "refresh"
        }
        val result = when (outcome) {
            "ok" -> "ok"
            "available" -> "connected"
            "disabled" -> "stopped"
            "full" -> "blocked"
            else -> "failed"
        }
        NativeLogger.diagnostic("remote", action, result, "native")
    }

    @Synchronized
    fun configure(context: Context, encoded: String?): Boolean {
        val ctx = context.applicationContext
        restoreConfig(ctx)
        val previousScope = uploadScope(config)
        val previousServer = config?.optJSONObject("server")?.toString()
        val before = generation
        val configured = replaceConfig(ctx, encoded)
        if (generation != before) resetPush()
        if (uploadScope(config) == null || previousScope != uploadScope(config) ||
            previousServer != config?.optJSONObject("server")?.toString()) {
            clearUpload(ctx)
        }
        val scheduled = configured && config?.optBoolean("scheduled") == true
        val persisted = scheduled && config?.optBoolean("persisted") == true
        val reconciled = NativeRemotePollJob.reconcile(ctx, scheduled, persisted)
        if (scheduled && !reconciled) log("job", "failed")
        return configured && reconciled
    }

    // The foreground notification writes this marker synchronously before stopping JS.
    private fun uploadStopped(ctx: Context): Boolean =
        ctx.getSharedPreferences("sync_foreground_runtime", Context.MODE_PRIVATE).contains("stop_reason")

    private fun uploadScope(cfg: JSONObject?): String? =
        cfg?.takeIf { it.optBoolean("uploadAllowed") && !it.optBoolean("scheduled") }
            ?.optString("uploadScope")?.takeUnless { it.isBlank() }?.uppercase(java.util.Locale.ROOT)

    private fun clearUpload(ctx: Context) {
        uploadRevision++
        runCatching { NativeUploadOutbox(ctx).clear() }
        NativeUploadJob.cancel(ctx)
    }

    @Synchronized
    fun offerUpload(context: Context, encoded: String): Boolean {
        val ctx = context.applicationContext
        restoreConfig(ctx)
        val scope = uploadScope(config) ?: return false
        if (uploadStopped(ctx)) return false
        val accepted = runCatching {
            val item = NativeUploadOutbox.decode(encoded)
            if (!item.validFor(scope, System.currentTimeMillis())) return false
            uploadRevision++
            NativeUploadOutbox(ctx).put(item)
            if (NativeUploadJob.schedule(ctx, item.initial)) true else {
                clearUpload(ctx)
                false
            }
        }.getOrElse {
            clearUpload(ctx)
            false
        }
        log("upload", if (accepted) "ok" else "failed")
        return accepted
    }

    @Synchronized
    fun cancelUpload(context: Context) = clearUpload(context.applicationContext)

    @Synchronized
    fun ownsUpload(context: Context, id: String): Boolean {
        val ctx = context.applicationContext
        restoreConfig(ctx)
        val scope = uploadScope(config) ?: return false
        val value = runCatching { NativeUploadOutbox(ctx).get() }.getOrNull() ?: return false
        return value.id == id && value.validFor(scope, System.currentTimeMillis())
    }

    /** App-owned OS job; false means terminal, true requests a bounded retry. */
    fun runQueuedUpload(context: Context, cancelled: () -> Boolean): Boolean {
        val ctx = context.applicationContext
        if (cancelled() || uploadStopped(ctx)) return false
        if (ctx.getSystemService(android.os.UserManager::class.java)?.isUserUnlocked != true)
            return false
        val scope: String
        val target: NativeRemoteTransport.Server
        val item: NativeUploadIntent
        val revision: Long
        synchronized(this) {
            NativeLogger.init(ctx)
            restoreConfig(ctx)
            val cfg = config ?: return false
            scope = uploadScope(cfg) ?: return false
            target = server(cfg)
            item = runCatching { NativeUploadOutbox(ctx).get() }.getOrNull() ?: return false
            if (!item.validFor(scope, System.currentTimeMillis())) {
                runCatching { NativeUploadOutbox(ctx).clear() }
                return false
            }
            if (uploadRunning) return true
            uploadRunning = true
            revision = uploadRevision
        }
        try {
            fun eligible() = synchronized(this) {
                !cancelled() && !uploadStopped(ctx) && revision == uploadRevision && uploadScope(config) == scope &&
                    item.validFor(scope, System.currentTimeMillis())
            }
            val outcome = NativeTextUploadTransport.upload(target, item.baseline, item.text, ::eligible)
            synchronized(this) {
                if (!eligible()) return false
                if (outcome == NativeTextUploadTransport.Outcome.CANCELLED) return false
                if (outcome == NativeTextUploadTransport.Outcome.SENT ||
                    outcome == NativeTextUploadTransport.Outcome.ALREADY_PRESENT) {
                    stampSeen(ctx, target.id, item.hash)
                }
                NativeUploadOutbox(ctx).clear()
                log("upload", if (outcome == NativeTextUploadTransport.Outcome.CONFLICT) "conflict" else "ok")
            }
            return false
        } catch (_: Exception) {
            log("upload", "failed")
            return synchronized(this) {
                !cancelled() && !uploadStopped(ctx) && revision == uploadRevision && uploadScope(config) == scope &&
                    item.validFor(scope, System.currentTimeMillis())
            }
        } finally {
            synchronized(this) { uploadRunning = false }
        }
    }

    private fun replaceConfig(ctx: Context, encoded: String?): Boolean {
        val next = try { encoded?.let(::JSONObject)?.also { server(it) } } catch (_: Exception) {
            runCatching { configStore(ctx).clear() }
            config = null
            configLoaded = true
            generation++
            log("configure", "invalid")
            return false
        }
        try {
            if (next == null) configStore(ctx).clear()
            else if (!configLoaded || config?.toString() != next.toString()) configStore(ctx).write(next.toString())
        } catch (_: Exception) {
            // Do not keep a previous persisted endpoint active after a failed settings update.
            runCatching { configStore(ctx).clear() }
            config = null
            configLoaded = true
            generation++
            log("configure", "failed")
            return false
        }
        if (config?.toString() != next?.toString()) {
            config = next
            generation++
            lastJsDelivery = -1L
            nextAttempt = 0L
            retry = 0L
            lastOutcome = ""
            log("configure", if (next == null) "disabled" else "ok")
        }
        configLoaded = true
        return true
    }

    @Synchronized
    fun start(context: Context, token: Any) {
        val ctx = context.applicationContext
        if (owner === token) return
        if (owner != null) detach()
        app = ctx
        owner = token
        NativeLogger.init(ctx)
        restoreConfig(ctx)
        generation++
        nextAttempt = 0L
        scheduled = worker.scheduleWithFixedDelay({ runCatching { tick() }.onFailure { log("tick", "failed") } },
            0, 2, TimeUnit.SECONDS)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(this@NativeRemoteReceiver) {
                    if (owner === token) {
                        resetPush()
                        eventRevision++
                        nextAttempt = 0L
                        retry = 0L
                        log("network", "available")
                    }
                }
            }
        }
        runCatching { ctx.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(callback) }
            .onSuccess { networkCallback = callback }
        log("start", "ok")
    }

    @Synchronized
    fun isActive(): Boolean = owner != null && config != null

    @Synchronized
    fun stop(token: Any) {
        if (owner !== token) return
        detach()
        log("stop", "ok")
    }

    private fun detach() {
        resetPush()
        generation++
        scheduled?.cancel(false)
        scheduled = null
        val callback = networkCallback
        if (callback != null) runCatching { app?.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(callback) }
        networkCallback = null
        owner = null
        app = null
    }

    private fun restoreConfig(ctx: Context) {
        if (configLoaded) return
        config = runCatching { configStore(ctx).read()?.let(::JSONObject)?.also { server(it) } }
            .onFailure { log("restore", "failed") }.getOrNull()
        configLoaded = true
    }

    /** Uses the same encrypted inbox and receipt deduplication as the foreground fallback. */
    fun pollScheduled(context: Context, cancelled: () -> Boolean) {
        val ctx = context.applicationContext
        val unlocked = ctx.getSystemService(android.os.UserManager::class.java)?.isUserUnlocked
        if (unlocked != true || cancelled()) return
        val work = synchronized(this) {
            NativeLogger.init(ctx)
            restoreConfig(ctx)
            val cfg = config?.takeIf { it.optBoolean("scheduled") } ?: return
            Work(ctx, cfg, generation, 0)
        }
        val target = server(work.config)
        val result = runCatching { JSONObject(NativeRemoteTransport.fetch(target)) }
        synchronized(this) {
            if (cancelled() || generation != work.generation || config?.optBoolean("scheduled") != true) return
            result.onSuccess { profile ->
                runCatching { accept(ctx, work.config, target.id, profile) }
                    .onSuccess { log("job", "ok") }
                    .onFailure { log("persist", "failed") }
            }.onFailure { log("job", "failed") }
        }
    }

    private fun server(json: JSONObject): NativeRemoteTransport.Server {
        val s = json.getJSONObject("server")
        return NativeRemoteTransport.Server(s.getString("id").also { require(it.isNotBlank()) },
            s.getString("type"), s.optString("url"), s.optString("username"), s.optString("password"),
            s.optString("region"), s.optString("bucketName"), s.optString("objectPrefix"),
            s.optBoolean("forcePathStyle")).also { NativeRemoteTransport.request(it) }
    }

    private fun resetPush() {
        closePush()
        pushBackoff = 0L
        nextPushAttempt = 0L
    }

    private fun closePush() {
        pushTicket++
        pushConnected = false
        eventWake?.cancel(false)
        eventWake = null
        val previous = push
        push = null
        if (previous != null) worker.execute { runCatching { previous.stop() } }
    }

    // Receiver synchronization owns state. Transport callbacks are dispatched to
    // the worker before any connection lifecycle calls.
    private fun ensurePush(target: NativeRemoteTransport.Server, now: Long) {
        if (push != null || now < nextPushAttempt) return
        val request = NativeRemoteTransport.pushRequest(target) ?: return
        val ticket = ++pushTicket
        try {
            val subscription = NativeSignalRSubscription(request, { invalidateFromPush(ticket) }, {
                worker.execute { pushFailed(ticket) }
            })
            push = subscription
            subscription.start(
                ready = { worker.execute {
                    synchronized(this) {
                        if (ticket == pushTicket && push != null) {
                            pushConnected = true
                            pushBackoff = 0L
                            log("push", "ok")
                        }
                    }
                } },
                failure = { worker.execute { pushFailed(ticket) } }
            )
        } catch (_: Exception) {
            pushFailed(ticket)
        }
    }

    @Synchronized
    private fun pushFailed(ticket: Long) {
        if (ticket != pushTicket) return
        closePush()
        pushBackoff = if (pushBackoff == 0L) 5_000L else (pushBackoff * 2).coerceAtMost(60_000L)
        nextPushAttempt = SystemClock.elapsedRealtime() + pushBackoff
        nextAttempt = minOf(nextAttempt, SystemClock.elapsedRealtime())
        log("push", "failed")
    }

    @Synchronized
    private fun invalidateFromPush(ticket: Long) {
        if (ticket != pushTicket || push == null || owner == null) return
        eventRevision++
        if (eventWake != null) return
        // Coalesce bursts and let HTTP failures retain their normal backoff.
        eventWake = worker.schedule({
            synchronized(this) {
                if (ticket != pushTicket) return@schedule
                eventWake = null
                if (retry == 0L) nextAttempt = 0L
            }
            runCatching { tick() }.onFailure { log("tick", "failed") }
        }, NativeRealtimeReadPolicy.EVENT_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    private data class Work(
        val context: Context,
        val config: JSONObject,
        val generation: Long,
        val interval: Long,
        val eventRevision: Long = 0L,
    )

    private fun tick() {
        val work = synchronized(this) {
            val ctx = app ?: return
            val cfg = config?.takeUnless {
                it.optBoolean("scheduled") || !it.optBoolean("receiveAllowed", true)
            } ?: return
            val now = SystemClock.elapsedRealtime()
            val interval = cfg.optLong("interval", 3000).coerceIn(2000, 60000)
            if (NativeRealtimeReadPolicy.jsOwns(now, lastJsDelivery, interval)) {
                if (push != null) resetPush()
                return
            }
            ensurePush(server(cfg), now)
            if (now < nextAttempt) return
            Work(ctx, cfg, generation, interval, eventRevision)
        }
        val target = server(work.config)
        val result = runCatching { JSONObject(NativeRemoteTransport.fetch(target)) }
        synchronized(this) {
            if (generation != work.generation || owner == null) return
            if (NativeRealtimeReadPolicy.jsOwns(SystemClock.elapsedRealtime(), lastJsDelivery, work.interval)) return
            val success = result.fold(
                onSuccess = { profile -> runCatching { accept(work.context, work.config, target.id, profile) }
                    .onFailure { log("persist", "failed") }.isSuccess },
                onFailure = {
                    val reason = if (it is NativeRemoteTransport.HttpFailure) "http_${it.status}" else "network"
                    if (lastOutcome != reason) log("fetch", reason)
                    lastOutcome = reason
                    false
                })
            if (success && lastOutcome != "ok") { log("fetch", "ok"); lastOutcome = "ok" }
            retry = if (success) 0 else (if (retry == 0L) work.interval else retry * 2).coerceAtMost(60_000)
            nextAttempt = SystemClock.elapsedRealtime() + NativeRealtimeReadPolicy.delay(
                work.interval, retry, pushConnected, eventRevision != work.eventRevision
            )
        }
    }

    private fun loadInbox(ctx: Context): JSONObject {
        snapshot?.let { return it }
        return (inboxStore(ctx).read()?.let(::JSONObject) ?: JSONObject().put("entries", JSONArray())
            .put("seen", JSONObject())).also { snapshot = it }
    }

    private fun commitInbox(ctx: Context, state: JSONObject) {
        inboxStore(ctx).write(state.toString())
        snapshot = state
    }

    private fun accept(ctx: Context, cfg: JSONObject, id: String, profile: JSONObject) {
        val type = profile.getString("type")
        require(type in setOf("Text", "Image", "File", "Group"))
        val text = profile.getString("text")
        val data = profile.getBoolean("hasData")
        if (data) require(profile.optString("dataName").isNotBlank())
        val hash = (if (profile.isNull("hash")) "" else profile.optString("hash")).ifBlank { if (type == "Text" && !data) NativeRemoteTransport.hash(text) else "" }
        if (hash.isBlank()) return
        // Only plain text is independently delivered; binary profiles remain on the
        // existing JS file-download workflow (no partial files presented as complete).
        if (type != "Text" || data || text.isBlank()) return
        val key = hash.uppercase(java.util.Locale.ROOT)
        val state = loadInbox(ctx)
        val seen = state.getJSONObject("seen")
        val changed = seen.optString(id) != key
        if (changed) {
            val entries = state.getJSONArray("entries")
            if (entries.length() >= MAX_QUEUE) { log("inbox", "full"); return }
            val next = JSONObject(state.toString())
            val sanitized = JSONObject().put("type", type).put("text", text).put("hash", hash).put("hasData", false)
            next.getJSONArray("entries").put(JSONObject().put("id", UUID.randomUUID().toString())
                .put("serverId", id).put("timestamp", System.currentTimeMillis()).put("profile", sanitized))
            next.getJSONObject("seen").put(id, key)
            commitInbox(ctx, next)
            log("persist", "ok")
        }
        // A JS-acknowledged profile (including a local upload) is never re-notified.
        val rows = loadInbox(ctx).getJSONArray("entries")
        val queued = (0 until rows.length()).any { i ->
            val row = rows.getJSONObject(i)
            row.optString("serverId") == id && row.getJSONObject("profile").optString("hash").equals(key, ignoreCase = true)
        }
        if (queued && cfg.optBoolean("notify")) publishPreview(ctx, id, key, text, cfg.getString("title"),
            cfg.getString("channel"), cfg.getString("copy"))
    }

    /** Only after JS processed the content successfully. Also invalidates in-flight native polls. */
    @Synchronized
    fun delivered(context: Context, serverId: String, hash: String) {
        if (config?.optJSONObject("server")?.optString("id") != serverId) return
        lastJsDelivery = SystemClock.elapsedRealtime()
        if (push != null) resetPush()
        if (hash.isBlank()) return
        stampSeen(context.applicationContext, serverId, hash)
    }

    private fun stampSeen(ctx: Context, serverId: String, hash: String) {
        runCatching {
            val state = loadInbox(ctx)
            val key = hash.uppercase(java.util.Locale.ROOT)
            if (state.getJSONObject("seen").optString(serverId) != key) {
                val next = JSONObject(state.toString())
                next.getJSONObject("seen").put(serverId, key)
                commitInbox(ctx, next)
            }
        }.onFailure { log("ack", "failed") }
    }

    @Synchronized
    fun readInbox(context: Context): String {
        val state = loadInbox(context.applicationContext).getJSONArray("entries")
        return JSONArray().apply { for (i in 0 until minOf(state.length(), 8)) put(state.getJSONObject(i)) }.toString()
    }

    @Synchronized
    fun acknowledge(context: Context, id: String): Boolean {
        val ctx = context.applicationContext
        return runCatching {
            val next = JSONObject(loadInbox(ctx).toString())
            val rows = next.getJSONArray("entries")
            val remaining = JSONArray()
            for (i in 0 until rows.length()) if (rows.getJSONObject(i).getString("id") != id) remaining.put(rows.getJSONObject(i))
            next.put("entries", remaining)
            commitInbox(ctx, next)
            true
        }.onFailure { log("ack", "failed") }.getOrDefault(false)
    }

    /** Single receipt shared by the JS and native notification paths. */
    @Synchronized
    fun publishPreview(context: Context, serverId: String, hash: String, text: String,
                       title: String, channel: String, copy: String): Boolean {
        val key = NativeRemoteTransport.hash(serverId)
        val value = hash.uppercase(java.util.Locale.ROOT)
        if (receipts(context).getString(key, null) == value) return true
        if (!RemoteClipboardNotification.show(context, text, title, channel, copy)) return false
        if (!receipts(context).edit().putString(key, value).commit()) log("previewReceipt", "failed")
        log("preview", "ok")
        return true
    }
}
