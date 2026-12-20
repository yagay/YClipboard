package expo.modules.shizukuclipboard.gboard

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.database.Cursor
import android.database.MatrixCursor
import android.content.ContentProvider
import android.os.Binder
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentHashMap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.util.Log
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

internal object GboardIpc {
    const val REQUEST = "com.yagay.yclipboard.GBOARD_HISTORY_REQUEST"
    const val PERMISSION = "com.yagay.yclipboard.permission.CLIPBOARD_REQUEST"
    const val APP = "com.yagay.yclipboard"
    const val REPLY = "reply"
    const val MAX_ROWS = 30
    const val MAX_TEXT = 4000
}

/**
 * Scoped LSPosed implementation. Uses declared Gboard provider authorities, not
 * globally matching arbitrary clipboard URIs or writing the private database.
 * The original operation is called exactly once even if a hook's option fails.
 */
internal class GboardHooks(private val module: XposedModule) {
    @Volatile private var policy = GboardPolicy()
    @Volatile private var authorities: Set<String> = emptySet()
    private var preferences: SharedPreferences? = null
    private var listener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var application: Application? = null
    private var receiver: BroadcastReceiver? = null
    @Volatile private var lastHistoryUri: Uri? = null
    @Volatile private var nativeHistoryUri: Uri? = null
    @Volatile private var exported = emptyList<GboardMerge.TimedText>()
    @Volatile private var exportedAt = 0L
    @Volatile private var observedTexts = emptyList<String>()
    @Volatile private var observedPinned = emptyList<String>()
    @Volatile private var observedAt = 0L
    private val mergeMatched = AtomicBoolean(false)
    private val observed = AtomicInteger()
    private val providerQueries = AtomicInteger()
    private val schemaRejected = AtomicInteger()
    private val merged = AtomicInteger()
    private val inside = ThreadLocal<Boolean>()
    private val hookedTypes = ConcurrentHashMap.newKeySet<Class<*>>()
    private val blockedHashes = ConcurrentHashMap.newKeySet<String>()
    private val installed = AtomicBoolean(false)
    private val queryMatched = AtomicBoolean(false)
    private val cleanupMatched = AtomicBoolean(false)
    private val sensitiveMatched = AtomicBoolean(false)
    @Volatile private var registeredCount = 0
    private val main = Handler(Looper.getMainLooper())
    private val importing = AtomicBoolean(false)
    private val expireExport = Runnable {
        exported = emptyList()
        exportedAt = 0
        if (!stopped) (lastHistoryUri ?: nativeHistoryUri)?.takeIf(::owns)?.let { uri ->
            runCatching { application?.contentResolver?.notifyChange(uri, null) }
        }
    }
    @Volatile private var activeImport: CancellationSignal? = null
    @Volatile private var stopped = false

    private val nativeList = GboardNativeList(module, { policy }, {
        if (SystemClock.elapsedRealtime() - exportedAt <= GboardMerge.TTL_MS) exported else emptyList()
    }, ::safeText, { texts ->
        if (policy.enabled && (policy.autoImport || policy.allowImport)) {
            observedTexts = GboardMerge.unique(texts.map { it.first }, emptySet(), policy.protectSensitive)
            observedPinned = texts.filter { it.second }.map { it.first }.filter { it in observedTexts }
            observedAt = SystemClock.elapsedRealtime()
        }
    }, { count ->
        if (count > 0) mergeMatched.set(true)
        merged.set(count)
        log("native list returned virtual entries count=$count")
    }, { schemaRejected.incrementAndGet(); log("native list validation rejected") }, ::log)

    private val spaceSwipe = GboardSpaceSwipe(module, { policy }, nativeList::loadDexKit, ::log)
    private val mixedInput = GboardMixedInput(module, { policy }, nativeList::loadDexKit, ::log)
    private val commaEmoji = GboardCommaEmoji(module, { policy }, nativeList::loadDexKit, ::log, mixedInput::recordSwipe)

    private fun log(message: String) {
        // Never include clipboard content, SQL arguments, filenames or exception messages.
        Log.i("YClipboardGboard", message)
        runCatching { module.log(Log.INFO, "YClipboardGboard", message) }
    }

    fun install(classLoader: ClassLoader, app: Application? = null) {
        if (!installed.compareAndSet(false, true)) return
        runCatching {
            val prefs = module.getRemotePreferences(GboardPolicy.GROUP)
            val callback = SharedPreferences.OnSharedPreferenceChangeListener { sp, _ ->
                val wasHidden = policy.hideCommaEmoji
                val wasSymbol = policy.symbolSwipe
                val wasMixed = policy.mixedInput
                policy = runCatching { GboardPolicy.from(sp.all) }.getOrDefault(GboardPolicy())
                if (wasMixed != policy.mixedInput && Application.getProcessName() == GboardPolicy.PACKAGE) {
                    main.post {
                        if (!stopped) {
                            mixedInput.refresh()
                            if (policy.mixedInput) application?.let(mixedInput::startDynamic)
                        }
                    }
                }
                if ((wasHidden != policy.hideCommaEmoji || wasSymbol != policy.symbolSwipe) && Application.getProcessName() == GboardPolicy.PACKAGE)
                    main.post { if (!stopped) commaEmoji.refreshBound() }
                if (!policy.enabled || !policy.allowImport) activeImport?.cancel()
                if (!policy.enabled || !policy.mergeHistory) {
                    val hadItems = exported.isNotEmpty()
                    exported = emptyList(); exportedAt = 0
                    main.removeCallbacks(expireExport)
                    if (hadItems) main.post {
                        (lastHistoryUri ?: nativeHistoryUri)?.takeIf(::owns)?.let { uri ->
                            runCatching { application?.contentResolver?.notifyChange(uri, null) }
                        }
                    }
                }
                if (!policy.enabled || (!policy.autoImport && !policy.allowImport)) { observedTexts = emptyList(); observedAt = 0 }
                if (policy.enabled && Application.getProcessName() == GboardPolicy.PACKAGE) {
                    application?.let { app -> main.post { if (!stopped) nativeList.start(app) } }
                }
                if (Application.getProcessName() == GboardPolicy.PACKAGE) {
                    application?.let { app -> main.post { if (!stopped && policy.spaceSwipe) spaceSwipe.startDynamic(app) } }
                }
                if ((policy.hideCommaEmoji || policy.symbolSwipe) && Application.getProcessName() == GboardPolicy.PACKAGE) {
                    application?.let { app -> main.post { if (!stopped) commaEmoji.startDynamic(app) } }
                }
                log("configuration changed enabled=${policy.enabled} hideCommaEmoji=${policy.hideCommaEmoji} symbolSwipe=${policy.symbolSwipe}")
            }
            preferences = prefs
            listener = callback
            prefs.registerOnSharedPreferenceChangeListener(callback)
            policy = GboardPolicy.from(prefs.all)
        }.onFailure { log("remote configuration unavailable; original Gboard behavior") }

        // Get actual declaring content provider names from PackageManager at application attach.
        if (app != null) initialize(app) else runCatching {
            val clazz = classLoader.loadClass("android.app.Application")
            val method = clazz.getDeclaredMethod("attach", Context::class.java)
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                (chain.thisObject as? Application)?.let { runCatching { initialize(it) } }
                result
            }
        }.onFailure { log("application attach hook unavailable") }

        if (Application.getProcessName() == GboardPolicy.PACKAGE) {
            commaEmoji.installGeneric(classLoader)
            spaceSwipe.installGeneric(classLoader)
            mixedInput.installGeneric(classLoader)
        }
        installResolverHooks()
        installProviderHooks(classLoader)
        installSensitiveHooks()
    }

    private fun initialize(app: Application) {
        if (stopped || application != null || app.packageName != GboardPolicy.PACKAGE) return
        application = app
        @Suppress("DEPRECATION")
        val providers = app.packageManager.getPackageInfo(GboardPolicy.PACKAGE, android.content.pm.PackageManager.GET_PROVIDERS).providers
        authorities = providers.orEmpty().flatMap { provider ->
            if (provider.packageName != GboardPolicy.PACKAGE) emptyList()
            else provider.authority.orEmpty().split(';').filter { authority ->
                authority.isNotBlank() && (authority.contains("clipboard", ignoreCase = true) ||
                    provider.name.orEmpty().contains("clipboard", ignoreCase = true))
            }
        }.toSet()
        providers.orEmpty().filter { provider ->
            provider.authority.orEmpty().split(';').any { it in authorities }
        }.forEach { provider -> runCatching {
            val type = app.classLoader.loadClass(provider.name)
            installProviderType(type)
        } }
        log("declared clipboard providers=${authorities.size}")
        // Only the main Gboard process responds; registration is delayed until attach completes.
        if (Application.getProcessName() == GboardPolicy.PACKAGE) main.post {
            if (!stopped) {
                runCatching { registerReceiver(app) }.onFailure { log("history request receiver unavailable") }
                if (policy.hideCommaEmoji || policy.symbolSwipe) commaEmoji.startDynamic(app)
                if (policy.spaceSwipe) spaceSwipe.startDynamic(app)
                if (policy.mixedInput) mixedInput.startDynamic(app)
                if (policy.enabled) nativeList.start(app)
            }
        }
    }

    private fun owns(uri: Uri?): Boolean = uri != null && uri.scheme == ContentResolver.SCHEME_CONTENT &&
        uri.authority in authorities

    /** Resolver and concrete provider overloads share the same exact query recognition.
     * Nested framework delegation is bypassed so a cursor is processed only once.
     */
    private fun installResolverHooks() {
        installQueryHooks(ContentResolver::class.java, false)
        installMutationHooks(ContentResolver::class.java, false)
    }

    private fun installProviderHooks(loader: ClassLoader) {
        val names = listOf(
            "com.google.android.apps.inputmethod.libs.clipboard.ClipboardContentProvider",
            "com.google.android.inputmethod.latin.clipboard.ClipboardContentProvider",
            "com.google.android.apps.inputmethod.latin.clipboard.ClipboardContentProvider"
        )
        for (name in names) runCatching {
            val type = loader.loadClass(name)
            installProviderType(type)
        }
        log("query and mutation hooks registered=$registeredCount")
    }

    private fun installProviderType(type: Class<*>) {
        if (ContentProvider::class.java.isAssignableFrom(type) && hookedTypes.add(type)) {
            installQueryHooks(type, true)
            installMutationHooks(type, true)
        }
    }

    private fun installQueryHooks(type: Class<*>, provider: Boolean) {
        for (method in type.declaredMethods.filter {
            it.name == "query" && it.parameterTypes.firstOrNull() == Uri::class.java &&
                Cursor::class.java.isAssignableFrom(it.returnType) &&
                (it.parameterTypes.getOrNull(2) == String::class.java ||
                    it.parameterTypes.getOrNull(2) == Bundle::class.java)
        }) runCatching {
            module.hook(method).intercept { chain ->
                val args = chain.args
                val uri = args.getOrNull(0) as? Uri
                if (inside.get() == true || !policy.enabled || !owns(uri) ||
                    (provider && Binder.getCallingUid() != Process.myUid())) return@intercept chain.proceed()
                providerQueries.incrementAndGet()
                if (nativeList.inLoader() && uri?.lastPathSegment?.toLongOrNull() == null) nativeHistoryUri = uri
                val bundle = args.getOrNull(2) as? Bundle
                val selection = if (bundle != null) bundle.getString(ContentResolver.QUERY_ARG_SQL_SELECTION) else args.getOrNull(2) as? String
                @Suppress("UNCHECKED_CAST")
                val selectionArgs = if (bundle != null) bundle.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS) else args.getOrNull(3) as? Array<String>
                val order = if (bundle != null) {
                    bundle.getString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER) ?: if (
                        bundle.getStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS)?.contentEquals(arrayOf("timestamp")) == true &&
                        bundle.getInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, -1) == ContentResolver.QUERY_SORT_DIRECTION_DESCENDING
                    ) "timestamp DESC" else null
                } else args.getOrNull(4) as? String
                val current = policy
                val match = GboardHistoryRules.query(selection, selectionArgs, order,
                    current.copy(enabled = true, extendHistory = true), System.currentTimeMillis())
                if (match == null) return@intercept chain.proceed()
                lastHistoryUri = uri
                observed.incrementAndGet()
                val updated = args.toTypedArray()
                if (queryMatched.compareAndSet(false, true)) log("native history query recognized")
                if (current.extendHistory) {
                    if (bundle != null) updated[2] = Bundle(bundle).apply {
                        putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, match.args)
                        if (match.recentOnly) {
                            remove(ContentResolver.QUERY_ARG_SORT_COLUMNS)
                            remove(ContentResolver.QUERY_ARG_SORT_DIRECTION)
                            remove(ContentResolver.QUERY_ARG_LIMIT)
                            remove(ContentResolver.QUERY_ARG_SQL_LIMIT)
                            putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, match.order)
                        }
                    } else { updated[3] = match.args; updated[4] = match.order }
                }
                inside.set(true)
                try {
                    val result = if (current.extendHistory) chain.proceed(updated) else chain.proceed()
                    if (result is Cursor && match.recentOnly && !nativeList.inLoader() && (current.mergeHistory || current.autoImport))
                        mergeCursor(result, uri!!, current)
                    else result
                } finally { inside.remove() }
            }
            registeredCount++
        }
    }

    private fun installMutationHooks(type: Class<*>, provider: Boolean) {
        // 原生固定操作可能以 insert/bulkInsert 实现；在 Provider 末端再防护一次。
        // 动态模型集合入口会保留真实条目，避免正常 applyBatch 被虚拟项影响。
        for (method in type.declaredMethods.filter {
            it.name in setOf("insert", "bulkInsert") && it.parameterTypes.firstOrNull() == Uri::class.java &&
                (it.parameterTypes.getOrNull(1) == ContentValues::class.java ||
                    it.parameterTypes.getOrNull(1) == Array<ContentValues>::class.java)
        }) runCatching {
            module.hook(method).intercept { chain ->
                val uri = chain.args.getOrNull(0) as? Uri
                if (!owns(uri) || (provider && Binder.getCallingUid() != Process.myUid()))
                    return@intercept chain.proceed()
                val arg = chain.args.getOrNull(1)
                if (arg is ContentValues && reservedValues(arg)) return@intercept null
                @Suppress("UNCHECKED_CAST")
                val values = arg as? Array<ContentValues> ?: return@intercept chain.proceed()
                val safe = values.filterNot(::reservedValues)
                if (safe.size == values.size) chain.proceed()
                else if (safe.isEmpty()) 0
                else chain.proceed(chain.args.toTypedArray().apply { this[1] = safe.toTypedArray() })
            }
            registeredCount++
        }
        for (method in type.declaredMethods.filter {
            it.name in setOf("delete", "update") && it.returnType == Int::class.javaPrimitiveType &&
                it.parameterTypes.firstOrNull() == Uri::class.java
        }) runCatching {
            module.hook(method).intercept { chain ->
                val args = chain.args
                val uri = args.getOrNull(0) as? Uri
                if (!owns(uri) || (provider && Binder.getCallingUid() != Process.myUid())) return@intercept chain.proceed()
                val offset = if (method.name == "update") 2 else 1
                val bundle = args.getOrNull(offset) as? Bundle
                val selection = if (bundle != null) bundle.getString(ContentResolver.QUERY_ARG_SQL_SELECTION) else args.getOrNull(offset) as? String
                @Suppress("UNCHECKED_CAST")
                val values = if (bundle != null) bundle.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS) else args.getOrNull(offset + 1) as? Array<String>
                // Negative IDs are reserved for virtual rows. Never forward their pin/delete
                // operation to Gboard, even if the feature was disabled since rendering.
                val virtual = uri?.lastPathSegment?.toLongOrNull()?.let { it <= GboardMerge.VIRTUAL_ID_BASE } == true ||
                    ((selection?.contains("_id", true) == true || selection?.contains("group_id", true) == true) &&
                        (values.orEmpty().any { it.toLongOrNull()?.let { n -> n <= GboardMerge.VIRTUAL_ID_BASE } == true } ||
                            Regex("-[0-9]+").findAll(selection.orEmpty()).any { it.value.toLongOrNull()?.let { n -> n <= GboardMerge.VIRTUAL_ID_BASE } == true }))
                if (virtual || (method.name == "update" &&
                        (args.getOrNull(1) as? ContentValues)?.let(::reservedValues) == true)) return@intercept 0
                if (method.name != "delete") return@intercept chain.proceed()
                val rewrite = GboardHistoryRules.cleanup(selection, values, policy, System.currentTimeMillis())
                    ?: return@intercept chain.proceed()
                if (cleanupMatched.compareAndSet(false, true)) log("native age cleanup matched")
                val updated = args.toTypedArray()
                if (bundle != null) updated[offset] = Bundle(bundle).apply {
                    putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, rewrite)
                } else updated[offset + 1] = rewrite
                chain.proceed(updated)
            }
            registeredCount++
        }
    }

    private fun reservedValues(values: ContentValues): Boolean =
        listOf("_id", "group_id").any { key ->
            runCatching { values.getAsLong(key)?.let(GboardMerge::isVirtualId) == true }.getOrDefault(false)
        }

    // 如果开启敏感保护，未知或缺失原生标志不能被当作非敏感。
    private fun cursorTextAllowed(cursor: Cursor, protect: Boolean): Boolean {
        if (!protect) return true
        val index = cursor.getColumnIndex("sensitive")
        return index >= 0 && !cursor.isNull(index) && cursor.getInt(index) == 0
    }

    private fun safeText(text: String, protect: Boolean): Boolean =
        GboardMerge.eligible(text, protect) && (!protect || GboardMerge.hash(text) !in blockedHashes)

    private fun mergeCursor(original: Cursor, uri: Uri, current: GboardPolicy): Cursor {
        val position = original.position
        return try {
            val columns = original.columnNames
            val textIndex = original.getColumnIndex("text")
            if (textIndex < 0 || original.count > 500) {
                schemaRejected.incrementAndGet(); return original
            }
            val nativeTexts = ArrayList<String>()
            val nativeHashes = HashSet<String>()
            // Read only text rows, keep native rows and metadata unchanged.
            val typeIndex = original.getColumnIndex("item_type")
            val idIndex = original.getColumnIndex("_id")
            if (typeIndex < 0 || idIndex < 0) { schemaRejected.incrementAndGet(); return original }
            original.moveToPosition(-1)
            while (original.moveToNext()) {
                if (original.getType(textIndex) == Cursor.FIELD_TYPE_STRING && original.getLong(typeIndex) == 0L &&
                    !GboardMerge.isVirtualId(original.getLong(idIndex))) {
                    val text = original.getString(textIndex) ?: continue
                    nativeHashes.add(GboardMerge.hash(text))
                    if (cursorTextAllowed(original, current.protectSensitive) && safeText(text, current.protectSensitive)) nativeTexts.add(text)
                }
            }
            if (current.autoImport && policy.autoImport) {
                observedTexts = GboardMerge.unique(nativeTexts, emptySet(), current.protectSensitive)
                observedAt = SystemClock.elapsedRealtime()
            }
            if (nativeList.inLoader() || nativeList.handlesPanel() || !current.mergeHistory || !policy.mergeHistory ||
                SystemClock.elapsedRealtime() - exportedAt > GboardMerge.TTL_MS || exported.isEmpty()) return original
            // Read native pinned texts for dedup; failure means no virtual injection.
            val resolver = application?.contentResolver ?: return original
            val pinned = resolver.query(uri, arrayOf("text"), "(item_type & 1) != 0", null, "timestamp DESC")
                ?: return original
            pinned.use {
                val index = it.getColumnIndex("text")
                if (index < 0 || it.count > 500) return original
                while (it.moveToNext()) if (it.getType(index) == Cursor.FIELD_TYPE_STRING) {
                    it.getString(index)?.let { text -> nativeHashes.add(GboardMerge.hash(text)) }
                }
            }
            if (!GboardMerge.supportsSchema(columns)) {
                schemaRejected.incrementAndGet(); return original
            }
            val extras = GboardMerge.uniqueTimed(exported.filter { safeText(it.text, current.protectSensitive) },
                nativeHashes, current.protectSensitive)
            if (extras.isEmpty()) return original
            val stampIndex = original.getColumnIndex("timestamp")
            if (stampIndex < 0) return original
            val rows = ArrayList<Array<Any?>>(original.count + extras.size)
            original.moveToPosition(-1)
            while (original.moveToNext()) {
                if (original.isNull(stampIndex) || original.getType(stampIndex) != Cursor.FIELD_TYPE_INTEGER) return original
                rows.add(Array<Any?>(columns.size) { index -> when (original.getType(index)) {
                    Cursor.FIELD_TYPE_INTEGER -> original.getLong(index)
                    Cursor.FIELD_TYPE_FLOAT -> original.getDouble(index)
                    Cursor.FIELD_TYPE_STRING -> original.getString(index)
                    Cursor.FIELD_TYPE_BLOB -> original.getBlob(index)
                    else -> null
                } })
            }
            // Native records go first on timestamp ties; never give old virtual records a fresh timestamp.
            extras.forEach { entry ->
                rows.add(GboardMerge.virtualRow(columns, entry.text, GboardMerge.virtualId(entry.text), entry.timestamp))
            }
            val result = MatrixCursor(columns, rows.size)
            GboardMerge.newestFirst(rows) { (it[stampIndex] as Number).toLong() }.forEach { result.addRow(it) }
            original.close()
            mergeMatched.set(true)
            merged.set(extras.size)
            log("virtual history rows merged count=${extras.size}")
            result
        } catch (_: Throwable) {
            schemaRejected.incrementAndGet()
            original
        } finally {
            if (!original.isClosed) runCatching { original.moveToPosition(position) }
        }
    }

    private fun blocked(description: ClipDescription?): Boolean =
        policy.enabled && policy.protectSensitive && runCatching {
            description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true
        }.getOrDefault(false)

    private fun installSensitiveHooks() {
        for (name in listOf("getPrimaryClip", "getPrimaryClipDescription")) runCatching {
            module.hook(ClipboardManager::class.java.getDeclaredMethod(name)).intercept { chain ->
                val result = chain.proceed()
                val hide = runCatching {
                    if (!policy.enabled || !policy.protectSensitive) false
                    else when (name) {
                        "getPrimaryClip" -> blocked((result as? ClipData)?.description)
                        "getPrimaryClipDescription" -> blocked(result as? ClipDescription)
                        else -> false
                    }
                }.getOrDefault(false)
                if (hide) {
                    (result as? ClipData)?.let { clip ->
                        for (index in 0 until clip.itemCount.coerceAtMost(30)) {
                            clip.getItemAt(index).text?.toString()?.takeIf { it.length <= GboardMerge.MAX_TEXT }?.let {
                                if (blockedHashes.size < 1000) blockedHashes.add(GboardMerge.hash(it))
                            }
                        }
                    }
                    if (sensitiveMatched.compareAndSet(false, true)) log("sensitive clipboard metadata respected")
                    // Never suppress Android's real clipboard return value. A null
                    // getPrimaryClip breaks Gboard's own paste and clipboard UI.
                    // Protection applies only to YClipboard history exchange.
                    result
                } else result
            }
        }
    }

    private fun registerReceiver(app: Application) {
        if (receiver != null) return
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != GboardIpc.REQUEST) return
                // Signature-permission protected broadcast; API 34 sender UID checked when available.
                if (Build.VERSION.SDK_INT >= 34 && sentFromUid >= 0) {
                    val uid = runCatching { context.packageManager.getApplicationInfo(GboardIpc.APP, 0).uid }.getOrNull()
                    if (uid != sentFromUid) return
                }
                @Suppress("DEPRECATION")
                val reply = intent.getParcelableExtra<ResultReceiver>(GboardIpc.REPLY) ?: return
                if (intent.getStringExtra("op") == "probe") {
                    runCatching {
                        reply.send(0, Bundle().apply {
                            putString("status", "ok")
                            putBoolean("enabled", policy.enabled)
                            putInt("registered", registeredCount + nativeList.hookCount.get() + commaEmoji.registered.get() + commaEmoji.symbolRegistered.get() + commaEmoji.symbolTouchRegistered.get() + spaceSwipe.registered.get())
                            putBoolean("commaEmojiDiscovered", commaEmoji.discovered.get())
                            putInt("commaEmojiRegistered", commaEmoji.registered.get())
                            putInt("commaEmojiFiltered", commaEmoji.filtered.get())
                            putInt("commaEmojiRejected", commaEmoji.rejected.get())
                            putInt("commaEmojiBoundCalls", commaEmoji.boundCalls.get())
                            putInt("commaEmojiLongPressCalls", commaEmoji.longPressCalls.get())
                            putInt("commaEmojiCandidates", commaEmoji.candidates.get())
                            putInt("commaEmojiCommaSeen", commaEmoji.commaSeen.get())
                            putInt("commaEmojiEmojiSeen", commaEmoji.emojiSeen.get())
                            putInt("commaEmojiBoundFiltered", commaEmoji.boundFiltered.get())
                            putBoolean("commaEmojiDynamic", commaEmoji.dynamic.get())
                            putBoolean("hideCommaEmoji", policy.hideCommaEmoji)
                            putInt("spaceSwipeSameLanguage", spaceSwipe.sameLanguage.get())
                            putInt("spaceSwipeRejected", spaceSwipe.rejected.get())
                            putInt("spaceSwipeNative", spaceSwipe.nativePassed.get())
                            putInt("spaceSwipeSwitched", spaceSwipe.switched.get())
                            putInt("spaceSwipeConfirmed", spaceSwipe.confirmed.get())
                            putInt("spaceSwipeCandidates", spaceSwipe.candidates.get())
                            putBoolean("spaceSwipeDynamic", spaceSwipe.dynamic.get())
                            putInt("spaceSwipeRegistered", spaceSwipe.registered.get())
                            putBoolean("spaceSwipe", policy.spaceSwipe)
                            putBoolean("mixedInput", policy.mixedInput)
                            putInt("mixedInputRegistered", mixedInput.registered.get())
                            putBoolean("mixedInputDynamic", mixedInput.dynamic.get())
                            putInt("mixedInputHandled", mixedInput.handled.get())
                            putInt("mixedInputRejected", mixedInput.rejected.get())
                            putInt("mixedInputSwipe", mixedInput.swipe.get())
                            putInt("mixedInputSeen", mixedInput.seen.get())
                            putInt("mixedInputPassthrough", mixedInput.passthrough.get())
                            putInt("mixedInputUnsupported", mixedInput.unsupported.get())
                            putInt("mixedInputNoEditor", mixedInput.noEditor.get())
                            putInt("mixedInputRuntimeUpdates", mixedInput.modeChanges.get())
                            putInt("mixedInputBoundary", mixedInput.boundary.get())
                            putInt("mixedInputAutoSpace", mixedInput.spaces.get())
                            putBoolean("symbolSwipe", policy.symbolSwipe)
                            putInt("symbolSwipeRegistered", commaEmoji.symbolRegistered.get())
                            putBoolean("symbolSwipeDynamic", commaEmoji.symbolDynamic.get())
                            putInt("symbolSwipeCandidates", commaEmoji.symbolCandidates.get())
                            putInt("symbolSwipeBound", commaEmoji.symbolBound.get())
                            putInt("symbolSwipeDispatched", commaEmoji.symbolDispatched.get())
                            putInt("symbolSwipeRejected", commaEmoji.symbolRejected.get())
                            putInt("symbolSwipeGated", commaEmoji.symbolGated.get())
                            putInt("symbolSwipeTouchRegistered", commaEmoji.symbolTouchRegistered.get())
                            putInt("symbolSwipeTouchDown", commaEmoji.symbolTouchDown.get())
                            putInt("symbolSwipeTouchCandidates", commaEmoji.symbolTouchCandidates.get())
                            putInt("symbolSwipeTouchUp", commaEmoji.symbolTouchUp.get())
                            putInt("symbolSwipeDirect", commaEmoji.symbolDirect.get())
                            putInt("symbolSwipeTouchRejected", commaEmoji.symbolTouchRejected.get())
                            putBoolean("queryMatched", queryMatched.get())
                            putBoolean("cleanupMatched", cleanupMatched.get())
                            putBoolean("sensitiveMatched", sensitiveMatched.get())
                            putBoolean("mergeMatched", mergeMatched.get())
                            putInt("observed", observed.get())
                            putInt("schemaRejected", schemaRejected.get())
                            putInt("merged", merged.get())
                            putInt("providerQueries", providerQueries.get())
                            putBoolean("nativeDiscovered", nativeList.discovered.get())
                            putBoolean("nativeRegistered", nativeList.registered.get())
                            putInt("nativeLoads", nativeList.calls.get())
                            putInt("nativeConverted", nativeList.converted.get())
                            putInt("nativeInjected", nativeList.injected.get())
                            putInt("nativePanelCalls", nativeList.panelCalls.get())
                            putInt("nativeTrimCalls", nativeList.trimCalls.get())
                            putInt("nativeRetentionCalls", nativeList.retentionCalls.get())
                            putInt("nativeGuardedWrites", nativeList.guardedWrites.get())
                            putInt("accepted", if (SystemClock.elapsedRealtime() - exportedAt <= GboardMerge.TTL_MS) exported.size else 0)
                        })
                    }
                    return
                }
                val current = policy
                if (intent.getStringExtra("op") == "exchange") {
                    if (current.enabled && current.mergeHistory) {
                        val next = GboardMerge.uniqueTimed(
                            GboardMerge.fromWire(intent.getStringArrayListExtra("items").orEmpty(),
                                intent.getLongArrayExtra("timestamps"), intent.getBooleanArrayExtra("pinned")).filter { safeText(it.text, current.protectSensitive) },
                            emptySet(), current.protectSensitive)
                        val changed = next != exported || SystemClock.elapsedRealtime() - exportedAt > GboardMerge.TTL_MS
                        exported = next
                        exportedAt = SystemClock.elapsedRealtime()
                        main.removeCallbacks(expireExport)
                        if (next.isNotEmpty()) main.postDelayed(expireExport, GboardMerge.TTL_MS)
                        if (changed) (lastHistoryUri ?: nativeHistoryUri)?.takeIf(::owns)?.let { uri ->
                            // 通知原生观察者重新加载，不写入 Gboard 私有数据库。
                            runCatching { application?.contentResolver?.notifyChange(uri, null) }
                        }
                    }
                    val incoming = if (current.enabled && current.autoImport &&
                        SystemClock.elapsedRealtime() - observedAt <= GboardMerge.TTL_MS) observedTexts.filter { safeText(it, current.protectSensitive) } else emptyList()
                    runCatching { reply.send(0, statusBundle("ok").apply {
                        putStringArrayList("items", ArrayList(incoming))
                        putStringArrayList("pinnedItems", ArrayList(incoming.filter { it in observedPinned }))
                        putInt("accepted", if (current.enabled && current.mergeHistory) exported.size else 0)
                    }) }
                    log("history exchange received=${exported.size} returned=${incoming.size}")
                    return
                }
                if (current.enabled && current.allowImport && lastHistoryUri == null &&
                    observedAt > 0 && SystemClock.elapsedRealtime() - observedAt <= GboardMerge.TTL_MS) {
                    val preview = observedTexts.filter { safeText(it, current.protectSensitive) }
                    runCatching { reply.send(0, statusBundle("ok").apply {
                        putStringArrayList("items", ArrayList(preview))
                    }) }
                    return
                }
                val status = when {
                    !current.enabled || !current.allowImport -> "disabled"
                    lastHistoryUri == null -> "openHistory"
                    else -> null
                }
                if (status != null) {
                    runCatching { reply.send(0, statusBundle(status)) }
                    return
                }
                if (!importing.compareAndSet(false, true)) {
                    runCatching { reply.send(0, statusBundle("busy")) }
                    return
                }
                val uri = lastHistoryUri
                val pending = goAsync()
                val cancel = CancellationSignal()
                activeImport = cancel
                val timeout = Runnable { cancel.cancel() }
                main.postDelayed(timeout, 3000)
                // One bounded, user-requested read only; never a periodic/background history scraper.
                Thread {
                    try {
                        val data = runCatching {
                            if (uri == null || !owns(uri) || stopped || !policy.enabled || !policy.allowImport)
                                statusBundle("disabled")
                            else {
                                inside.set(true)
                                try { readPreview(context, uri, cancel) } finally { inside.remove() }
                            }
                        }.getOrElse { statusBundle("unsupported") }
                        if (stopped || !policy.enabled || !policy.allowImport)
                            runCatching { reply.send(0, statusBundle("disabled")) }
                        else runCatching { reply.send(0, data) }
                    } finally {
                        main.removeCallbacks(timeout)
                        activeImport = null
                        importing.set(false)
                        pending.finish()
                    }
                }.apply { name = "YClipboard-GboardPreview"; start() }
            }
        }
        if (Build.VERSION.SDK_INT >= 33)
            app.registerReceiver(rx, IntentFilter(GboardIpc.REQUEST), GboardIpc.PERMISSION, null, Context.RECEIVER_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            app.registerReceiver(rx, IntentFilter(GboardIpc.REQUEST), GboardIpc.PERMISSION, null)
        }
        receiver = rx
    }

    private fun statusBundle(status: String) = Bundle().apply { putString("status", status) }

    private fun readPreview(context: Context, uri: Uri, cancel: CancellationSignal): Bundle {
        // Only the verified collection URI and recognizable schema. No URI/file/image export.
        val selection = "(item_type & 1) = 0 AND (item_type & 2) = 0 AND timestamp >= ?"
        val result = LinkedHashSet<String>()
        val columns = if (policy.protectSensitive) arrayOf("_id", "text", "timestamp", "item_type", "sensitive")
            else arrayOf("_id", "text", "timestamp", "item_type")
        context.contentResolver.query(uri, columns, selection,
            arrayOf(policy.cutoff(System.currentTimeMillis()).toString()), "timestamp DESC LIMIT ${GboardIpc.MAX_ROWS}", cancel)
            ?.use { cursor ->
                val index = cursor.getColumnIndex("text")
                if (index < 0) return statusBundle("unsupported")
                var scanned = 0
                while (scanned++ < GboardIpc.MAX_ROWS && cursor.moveToNext()) {
                    cancel.throwIfCanceled()
                    if (cursor.getType(index) != Cursor.FIELD_TYPE_STRING || !cursorTextAllowed(cursor, policy.protectSensitive)) continue
                    val id = cursor.getColumnIndex("_id")
                    if (id < 0 || GboardMerge.isVirtualId(cursor.getLong(id))) continue
                    val text = cursor.getString(index)
                    if (text != null && safeText(text, policy.protectSensitive)) result.add(text)
                }
            } ?: return statusBundle("unsupported")
        log("manual history preview completed count=${result.size}")
        return statusBundle("ok").apply { putStringArrayList("items", ArrayList(result)) }
    }

    /** Stop external callbacks before API 102 replaces this generation. */
    fun stop(): Boolean {
        // Reject hot reload while a bounded request is still running instead of retaining old code.
        if (importing.get() || commaEmoji.isLoading() || spaceSwipe.isLoading() || mixedInput.isLoading() || !spaceSwipe.canStop() || !nativeList.stop()) return false
        commaEmoji.stop()
        spaceSwipe.stop()
        mixedInput.stop()
        stopped = true
        exported = emptyList()
        observedTexts = emptyList()
        policy = GboardPolicy()
        main.removeCallbacksAndMessages(null)
        val rx = receiver
        if (rx != null && runCatching { application?.unregisterReceiver(rx) }.isFailure) return false
        receiver = null
        listener?.let { current ->
            if (runCatching { preferences?.unregisterOnSharedPreferenceChangeListener(current) }.isFailure) return false
        }
        listener = null
        preferences = null
        application = null
        authorities = emptySet()
        lastHistoryUri = null
        nativeHistoryUri = null
        return true
    }
}
