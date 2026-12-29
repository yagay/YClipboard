package expo.modules.xposedclipboard.gboard

import android.app.Application
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Build
import android.os.Looper
import android.os.Process
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.Callable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

/**
 * 优先使用面板最终数据回调，兼容 Callable 和统一加载器。
 * 参考 KeyFlux 的语义 DexKit 特征和 Adapter trim，以及 GboardTweaks
 * 的原生条目构造；不依赖混淆类名、不直接修改私有库。
 */
internal class GboardNativeList(
    private val module: XposedModule,
    private val policy: () -> GboardPolicy,
    private val extras: () -> List<GboardMerge.TimedText>,
    private val safe: (String, Boolean) -> Boolean,
    private val onObserved: (List<Pair<String, Boolean>>) -> Unit,
    private val onMerged: (Int) -> Unit,
    private val onReject: () -> Unit,
    private val log: (String) -> Unit
) {
    val discovered = AtomicBoolean(false)
    val registered = AtomicBoolean(false)
    val loading = AtomicBoolean(false)
    val calls = AtomicInteger()
    val converted = AtomicInteger()
    val injected = AtomicInteger()
    val panelCalls = AtomicInteger()
    val trimCalls = AtomicInteger()
    val retentionCalls = AtomicInteger()
    val guardedWrites = AtomicInteger()
    val hookCount = AtomicInteger()
    private val session = ThreadLocal<Boolean>()
    @Volatile private var stopped = false
    @Volatile private var writeGuardReady = false

    private data class Target(
        val loader: Method, val converter: Method, val query: Method, val factory: Method?,
        val retention: Method?, val recentHeader: Any, val pinnedHeader: Any, val promoHeader: Any,
        val id: Field, val text: Method, val itemType: Method, val sensitive: Method?,
        val model: Class<*>, val pin: Method?, val mutationMethods: List<Method>, val timestamp: Field?
    ) {
        val headers get() = listOf(recentHeader, pinnedHeader, promoHeader)
    }

    private data class Scan(
        val converters: MutableSet<Method> = linkedSetOf(),
        val retention: MutableSet<Method> = linkedSetOf(),
        val callbacks: MutableSet<Class<*>> = linkedSetOf(),
        val callables: MutableSet<Method> = linkedSetOf(),
        val adapters: MutableSet<Class<*>> = linkedSetOf(),
        val trims: MutableSet<Method> = linkedSetOf()
    )

    private data class Panel(val method: Method, val source: Field, val listener: Field)
    private data class Trim(val method: Method, val list: Field, val recount: Method, val notify: Method)

    fun inLoader(): Boolean = session.get() == true
    fun handlesPanel(): Boolean = registered.get() && (panelCalls.get() > 0 || calls.get() > 0)
    @Synchronized fun stop(): Boolean {
        if (loading.get()) return false
        stopped = true
        return true
    }

    @Synchronized fun start(app: Application) {
        if (stopped || registered.get() || !loading.compareAndSet(false, true)) return
        Thread({
            try {
                val scan = discover(app)
                val target = scan.converters.mapNotNull { runCatching { resolve(app, it, scan.retention) }.getOrNull() }
                    .singleOrNull()
                if (target == null) { log("native model discovery or probe unavailable; provider fallback"); return@Thread }
                discovered.set(true)
                if (target.timestamp == null) { log("native timestamp discovery unavailable; provider fallback"); return@Thread }
                synchronized(this) {
                    if (!stopped) install(app, target, scan)
                }
            } catch (_: Throwable) {
                log("native discovery or registration unavailable")
            } finally { loading.set(false) }
        }, "SyncClipboard-GboardDiscovery").start()
    }

    private var dexKitLoaded = false

    @Synchronized internal fun loadDexKit(app: Application): Boolean {
        if (dexKitLoaded) return true
        if (runCatching { System.loadLibrary("dexkit") }.isSuccess) {
            dexKitLoaded = true
            return true
        }
        val abi = (if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS)
            .firstOrNull() ?: return false
        var output: File? = null
        return try {
            val file = File.createTempFile("syncclipboard-dexkit-", ".so", app.codeCacheDir)
            output = file
            // ABI 拆分安装时原生库位于 split APK 中，需要同时检查 base 与 split。
            val apkPaths = listOfNotNull(module.moduleApplicationInfo.sourceDir) +
                module.moduleApplicationInfo.splitSourceDirs.orEmpty()
            val copied = apkPaths.any { path ->
                runCatching {
                    ZipFile(path).use { zip ->
                        val entry = zip.getEntry("lib/$abi/libdexkit.so") ?: return@use false
                        zip.getInputStream(entry).use { input -> file.outputStream().use { input.copyTo(it) } }
                        true
                    }
                }.getOrDefault(false)
            }
            if (!copied) return false
            if (!file.setReadOnly()) return false
            System.load(file.absolutePath)
            dexKitLoaded = true
            true
        } catch (_: Throwable) { false }
        finally { output?.delete() }
    }

    private fun discover(app: Application): Scan {
        val scan = Scan()
        if (!loadDexKit(app)) return scan
        val loader = app.classLoader
        val paths = listOf(app.applicationInfo.sourceDir) + app.applicationInfo.splitSourceDirs.orEmpty()
        paths.distinct().filter { path ->
            runCatching { ZipFile(path).use { it.getEntry("classes.dex") != null } }.getOrDefault(false)
        }.forEach { path ->
            runCatching {
                DexKitBridge.create(path).use { bridge ->
                    // 数据转换器的字段常量比 retention 的日志文字更稳定。
                    bridge.findMethod { matcher { usingStrings("_id", "text", "item_type", "timestamp") } }
                        .forEach { hit -> runCatching { hit.toDexMethod().getMethodInstance(loader) }.getOrNull()
                            ?.takeIf { it.parameterTypes.contentEquals(arrayOf(Context::class.java, Cursor::class.java)) &&
                                Modifier.isStatic(it.modifiers) }?.let { scan.converters.add(it) } }
                    bridge.findMethod { matcher {
                        usingStrings("getUnpinnedItemTimeLimitInMilliSeconds")
                        returnType("long")
                    } }.forEach { hit -> runCatching { hit.toDexMethod().getMethodInstance(loader) }.getOrNull()
                        ?.let { scan.retention.add(it) } }
                    bridge.findMethod { matcher { usingStrings("Failed to load data from data source.") } }
                        .forEach { hit -> runCatching { hit.toDexMethod().getMethodInstance(loader).declaringClass }
                            .getOrNull()?.let { scan.callbacks.add(it) } }
                    bridge.findMethod { matcher { usingStrings("ClipItemDataSource\$1") } }
                        .forEach { hit -> runCatching { hit.toDexMethod().getMethodInstance(loader).declaringClass }
                            .getOrNull()?.let { scan.callbacks.add(it) } }
                    bridge.findMethod { matcher {
                        usingStrings("timestamp DESC limit %d")
                        returnType("java.lang.Object")
                        paramCount(0)
                    } }.forEach { hit -> runCatching { hit.toDexMethod().getMethodInstance(loader) }.getOrNull()
                        ?.takeIf { Callable::class.java.isAssignableFrom(it.declaringClass) }?.let { scan.callables.add(it) } }
                    // Adapter 的结构特征来自开源分析，不依赖 class name 或固定方法名。
                    bridge.findMethod { matcher {
                        returnType("void")
                        paramCount(0)
                        addInvoke { declaredClass("java.util.HashSet"); name("<init>") }
                        addInvoke { declaredClass("java.util.List"); name("remove"); paramTypes("int") }
                    } }.forEach { hit -> runCatching { hit.toDexMethod().getMethodInstance(loader) }.getOrNull()
                        ?.let { scan.trims.add(it); scan.adapters.add(it.declaringClass) } }
                }
            }.onFailure { log("dex scan incomplete for one APK split") }
        }
        // 第二条动态定位途径：retention 语义标记所在类的结构。
        scan.retention.map { it.declaringClass }.distinct().forEach { owner ->
            owner.declaredMethods.filter {
                Modifier.isStatic(it.modifiers) && it.parameterTypes.contentEquals(arrayOf(Context::class.java, Cursor::class.java))
            }.forEach { scan.converters.add(it) }
        }
        return scan
    }

    private fun resolve(context: Context, converter: Method, retention: Set<Method>): Target? {
        val owner = converter.declaringClass
        val methods = owner.declaredMethods.filter { Modifier.isStatic(it.modifiers) }
        val load = methods.singleOrNull {
            it.parameterTypes.contentEquals(arrayOf(Context::class.java, Boolean::class.javaPrimitiveType)) &&
                List::class.java.isAssignableFrom(it.returnType)
        } ?: return null
        val query = methods.singleOrNull {
            it.parameterTypes.contentEquals(arrayOf(Context::class.java, String::class.java,
                Array<String>::class.java, String::class.java)) && List::class.java.isAssignableFrom(it.returnType)
        } ?: return null
        val factory = load.returnType.declaredMethods.singleOrNull {
            Modifier.isStatic(it.modifiers) && it.parameterTypes.contentEquals(arrayOf(Collection::class.java)) &&
                load.returnType.isAssignableFrom(it.returnType)
        }
        val model = converter.returnType
        if (model.isPrimitive || model == Any::class.java) return null
        val headerObjects = model.declaredFields.filter { Modifier.isStatic(it.modifiers) && it.type == model }
            .mapNotNull { it.isAccessible = true; it.get(null) }
        if (headerObjects.size < 3) return null
        val getters = model.declaredMethods.filter { !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 }
            .onEach { it.isAccessible = true }
        val headerMaps = getters.filter { it.returnType == Int::class.javaPrimitiveType }.mapNotNull { getter ->
            val map = headerObjects.mapNotNull { header ->
                val n = runCatching { getter.invoke(header) as? Int }.getOrNull()
                if (n != null && n in 1..3) n to header else null
            }.toMap()
            map.takeIf { it.keys == setOf(1, 2, 3) }
        }
        val headers = headerMaps.firstOrNull() ?: return null
        if (headerMaps.any { map -> (1..3).any { map[it] !== headers[it] } }) return null
        listOfNotNull(load, query, converter, factory).forEach { it.isAccessible = true }

        // 只使用自造文本和内存 Cursor 验证真实转换器；不读取数据库或要求有历史样本。
        val a = modelFrom(context, converter, "SyncClipboard_probe_a", -1_111_111_111L, 101L) ?: return null
        val b = modelFrom(context, converter, "SyncClipboard_probe_b", -1_111_111_112L, 102L, sensitive = true) ?: return null
        val pinned = modelFrom(context, converter, "SyncClipboard_probe_p", -1_111_111_113L, 103L, itemType = 1) ?: return null
        val promo = modelFrom(context, converter, "SyncClipboard_probe_q", -1_111_111_114L, 104L, itemType = 2) ?: return null
        val id = model.declaredFields.filter { !Modifier.isStatic(it.modifiers) && it.type == Long::class.javaPrimitiveType }
            .singleOrNull { f -> f.isAccessible = true; f.getLong(a) == -1_111_111_111L && f.getLong(b) == -1_111_111_112L } ?: return null
        val text = getters.filter { it.returnType == String::class.java || it.returnType == CharSequence::class.java }
            .singleOrNull { runCatching { it.invoke(a) == "SyncClipboard_probe_a" && it.invoke(b) == "SyncClipboard_probe_b" }.getOrDefault(false) }
            ?: return null
        val type = getters.filter { it.returnType == Int::class.javaPrimitiveType }.singleOrNull {
            runCatching { it.invoke(a) == 0 && it.invoke(b) == 0 && it.invoke(pinned) == 1 && it.invoke(promo) == 2 }
                .getOrDefault(false)
        } ?: return null
        val sensitivity = getters.filter { it.returnType == Boolean::class.javaPrimitiveType }.singleOrNull {
            runCatching { it.invoke(a) == false && it.invoke(b) == true && it.invoke(pinned) == false }.getOrDefault(false)
        }
        // 只在探针能确认语义时阻止虚拟条目固定；真实条目照常执行。
        val pin = model.declaredMethods.filter {
            !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType))
        }.singleOrNull { it.isAccessible = true; runCatching {
            val probe = modelFrom(context, converter, "SyncClipboard_probe_pin", -1_111_111_115L, 105L) ?: return@runCatching false
            it.invoke(probe, true)
            val set = type.invoke(probe) == 1
            it.invoke(probe, false)
            set && type.invoke(probe) == 0
        }.getOrDefault(false) }
        val keep = retention.singleOrNull { it.declaringClass == owner &&
            it.parameterTypes.contentEquals(arrayOf(Context::class.java)) && Modifier.isStatic(it.modifiers) }
        val timestamp = model.declaredFields.filter { !Modifier.isStatic(it.modifiers) && it.type.simpleName == "Instant" }
            .singleOrNull { field -> runCatching {
                field.isAccessible = true
                val epoch = field.type.getMethod("toEpochMilli")
                epoch.invoke(field.get(a)) == 101L && epoch.invoke(field.get(b)) == 102L
            }.getOrDefault(false) }
        val mutations = methods.filter { it.returnType == Void.TYPE &&
            it.parameterTypes.contentEquals(arrayOf(Context::class.java, Collection::class.java)) }
        log("native converter verified: full text schema; sensitive=${sensitivity != null}")
        return Target(load, converter, query, factory, keep, headers.getValue(1), headers.getValue(2), headers.getValue(3),
            id, text, type, sensitivity, model, pin, mutations, timestamp)
    }

    private fun modelFrom(context: Context, converter: Method, text: String, id: Long, time: Long,
        sensitive: Boolean = false, itemType: Int = 0): Any? {
        val columns = GboardMerge.nativeColumns
        return MatrixCursor(columns, 1).use { cursor ->
            cursor.addRow(GboardMerge.virtualRow(columns, text, id, time, sensitive = sensitive, itemType = itemType))
            cursor.moveToFirst()
            converter.invoke(null, context, cursor)
        }
    }

    private fun panel(scan: Scan): Panel? {
        return scan.callbacks.mapNotNull { clazz ->
            val method = clazz.declaredMethods.singleOrNull { !Modifier.isStatic(it.modifiers) &&
                it.returnType == Void.TYPE && it.parameterTypes.contentEquals(arrayOf(Any::class.java)) }
                ?: return@mapNotNull null
            val source = clazz.declaredFields.singleOrNull { !Modifier.isStatic(it.modifiers) &&
                it.type.declaredFields.any { field -> Context::class.java.isAssignableFrom(field.type) } }
                ?: return@mapNotNull null
            val fields = source.type.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
            val listener = fields.singleOrNull { field -> scan.adapters.any { field.type.isAssignableFrom(it) } }
                ?: fields.singleOrNull { it.type.isInterface && it.type.declaredMethods.isEmpty() }
                ?: return@mapNotNull null
            source.isAccessible = true; listener.isAccessible = true
            Panel(method, source, listener)
        }.singleOrNull()
    }

    private fun callable(scan: Scan, panel: Panel?): Method? = scan.callables.singleOrNull { method ->
        method.declaringClass.declaredFields.any { field ->
            !Modifier.isStatic(field.modifiers) &&
                (panel?.source?.type == field.type || field.type.declaredFields.any { Context::class.java.isAssignableFrom(it.type) })
        }
    }

    private fun trim(scan: Scan, panel: Panel?): Trim? {
        // 只有已经证实属于原生 Clipboard 数据源的 Adapter 才允许修改。
        if (panel == null) return null
        return scan.trims.mapNotNull { method ->
            val owner = method.declaringClass
            if (!panel.listener.type.isAssignableFrom(owner)) return@mapNotNull null
            val list = owner.declaredFields.singleOrNull { !Modifier.isStatic(it.modifiers) && it.type == List::class.java }
                ?: return@mapNotNull null
            val recount = owner.declaredMethods.singleOrNull { Modifier.isPrivate(it.modifiers) &&
                !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE && it.parameterCount == 0 }
                ?: return@mapNotNull null
            val notify = runCatching { owner.getMethod("notifyDataSetChanged") }.getOrNull()
                ?: owner.superclass?.declaredMethods?.singleOrNull { Modifier.isPublic(it.modifiers) &&
                    !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE && it.parameterCount == 0 }
                ?: return@mapNotNull null
            list.isAccessible = true; recount.isAccessible = true; notify.isAccessible = true
            Trim(method, list, recount, notify)
        }.singleOrNull()
    }

    private fun active(): Boolean = !stopped && policy().enabled

    private fun install(app: Application, target: Target, scan: Scan) {
        // 所有持久化入口先装好防护。混合操作只过滤虚拟项，原生项原样交回。
        var guards = 0
        target.mutationMethods.forEach { method ->
            runCatching {
                module.hook(method).intercept { chain ->
                    val collection = chain.args.getOrNull(1) as? Collection<*> ?: return@intercept chain.proceed()
                    val filtered = collection.filterNot { item -> item != null && target.model.isInstance(item) &&
                        runCatching { GboardMerge.isVirtualId(target.id.getLong(item)) }.getOrDefault(false) }
                    if (filtered.size == collection.size) chain.proceed()
                    else {
                        guardedWrites.addAndGet(collection.size - filtered.size)
                        if (filtered.isEmpty()) null else chain.proceed(arrayOf<Any?>(chain.args[0], filtered))
                    }
                }
                guards++; hookCount.incrementAndGet()
            }
        }
        writeGuardReady = guards > 0 && guards == target.mutationMethods.size
        target.pin?.let { method -> runCatching {
            module.hook(method).intercept { chain ->
                val item = chain.thisObject
                if (item != null && runCatching { GboardMerge.isVirtualId(target.id.getLong(item)) }.getOrDefault(false)) { guardedWrites.incrementAndGet(); null }
                else chain.proceed()
            }
            hookCount.incrementAndGet()
        } }
        target.retention?.let { method -> runCatching {
            module.hook(method).intercept { chain ->
                val original = chain.proceed()
                val p = policy()
                if (active() && p.extendHistory && original is Long) {
                    retentionCalls.incrementAndGet()
                    maxOf(original, p.days * 86_400_000L)
                } else original
            }
            hookCount.incrementAndGet()
        } }
        val panel = panel(scan)
        var panelInstalled = false
        if (panel != null) runCatching {
            module.hook(panel.method).intercept { chain ->
                val input = chain.args.getOrNull(0) as? List<*> ?: return@intercept chain.proceed()
                val callback = chain.thisObject ?: return@intercept chain.proceed()
                val adapter = runCatching { panel.listener.get(panel.source.get(callback)) }.getOrNull()
                if (!active() || adapter == null) return@intercept chain.proceed()
                val structurallyValid = runCatching {
                    val fields = adapter.javaClass.declaredFields
                    fields.count { !Modifier.isStatic(it.modifiers) && it.type == List::class.java } == 1 &&
                        fields.any { !Modifier.isStatic(it.modifiers) && it.type == panel.source.type }
                }.getOrDefault(false)
                if (!scan.adapters.any { it.isInstance(adapter) } && !structurallyValid)
                    return@intercept chain.proceed()
                panelCalls.incrementAndGet()
                calls.incrementAndGet()
                val output = runCatching { merge(app, target, input) }.getOrElse { onReject(); input }
                if (output === input) chain.proceed() else chain.proceed(arrayOf<Any?>(output))
            }
            panelInstalled = true; hookCount.incrementAndGet()
            log("native panel callback registered")
        }
        val worker = callable(scan, panel)
        var workerInstalled = false
        if (worker != null) runCatching {
            module.hook(worker).intercept { chain ->
                if (!active() || inLoader()) return@intercept chain.proceed()
                session.set(true)
                try {
                    val original = chain.proceed()
                    if (original !is List<*>) original
                    else runCatching {
                        val expanded = extend(app, target, original)
                        if (panelInstalled) expanded else { calls.incrementAndGet(); merge(app, target, expanded) }
                    }.getOrElse { onReject(); original }
                } finally { session.remove() }
            }
            workerInstalled = true; hookCount.incrementAndGet()
            log("legacy and unified panel worker registered")
        }
        // 新版统一加载器的安全后备：只处理明确包含面板标题的调用。
        if (!workerInstalled) runCatching {
            module.hook(target.loader).intercept { chain ->
                if (!active() || inLoader() || chain.args.getOrNull(1) != true) return@intercept chain.proceed()
                session.set(true)
                try {
                    val original = chain.proceed()
                    if (original !is List<*>) original
                    else runCatching {
                        val expanded = extend(app, target, original)
                        val output = if (panelInstalled) expanded else { calls.incrementAndGet(); merge(app, target, expanded) }
                        if (output === original) original
                        else target.factory?.invoke(null, output) ?: if (target.loader.returnType.isInstance(output)) output else original
                    }.getOrElse { onReject(); original }
                } finally { session.remove() }
            }
            workerInstalled = true; hookCount.incrementAndGet()
        }
        trim(scan, panel)?.let { tr -> runCatching {
            module.hook(tr.method).intercept { chain ->
                val adapter = chain.thisObject ?: return@intercept chain.proceed()
                val p = policy()
                if (!active() || (!p.extendHistory && !p.mergeHistory)) return@intercept chain.proceed()
                val raw = runCatching { tr.list.get(adapter) as? MutableList<*> }.getOrNull()
                    ?: return@intercept chain.proceed()
                val range = recentRange(target, raw) ?: return@intercept chain.proceed()
                val recent = raw.subList(range.first, range.second).toList()
                val removal = runCatching {
                    val groups = HashSet<Any>()
                    var native = 0
                    val pinnedCount = raw.indexOfFirst { it === target.promoHeader } - range.second - 1
                    val nativeCap = maxOf(1, 100 - pinnedCount)
                    recent.indices.filter { i ->
                        val item = recent[i] ?: return@filter false
                        val virtual = GboardMerge.isVirtualId(target.id.getLong(item))
                        if (virtual) !p.mergeHistory
                        else if (p.extendHistory) ++native > p.limit
                        else {
                            // 原生通常按五个不同时间分组裁剪，而不是五条文本。
                            val timestamp = target.timestamp?.get(item) ?: error("unknown native timestamp")
                            groups.add(timestamp)
                            ++native > nativeCap || groups.size > 5
                        }
                    }
                }.getOrElse { return@intercept chain.proceed() }
                trimCalls.incrementAndGet()
                // 不再让原生五组上限裁掉虚拟文本。仅修改已校验的 recent 分区。
                if (removal.isEmpty()) return@intercept null
                @Suppress("UNCHECKED_CAST")
                val list = raw as MutableList<Any?>
                val before = list.toList()
                try {
                    removal.asReversed().forEach { list.removeAt(range.first + it) }
                    tr.recount.invoke(adapter)
                    tr.notify.invoke(adapter)
                    null
                } catch (_: Throwable) {
                    runCatching { list.clear(); list.addAll(before); tr.recount.invoke(adapter); tr.notify.invoke(adapter) }
                    onReject()
                    chain.proceed()
                }
            }
            hookCount.incrementAndGet()
            log("native adapter trim registered")
        } }
        registered.set(panelInstalled || workerInstalled)
        log("native integration registered panel=$panelInstalled worker=$workerInstalled writeGuard=$writeGuardReady hooks=${hookCount.get()}")
    }

    private fun recentRange(target: Target, list: List<*>): Pair<Int, Int>? {
        if (list.any { it == null || !target.model.isInstance(it) }) return null
        val recent = list.indexOfFirst { it === target.recentHeader }
        val pinned = list.indexOfFirst { it === target.pinnedHeader }
        val promo = list.indexOfFirst { it === target.promoHeader }
        if (recent < 0 || pinned <= recent || promo <= pinned) return null
        return (recent + 1) to pinned
    }

    private fun epoch(target: Target, item: Any?): Long {
        val field = target.timestamp ?: error("unverified native timestamp")
        val value = field.get(item) ?: error("missing native timestamp")
        return (field.type.getMethod("toEpochMilli").invoke(value) as Number).toLong()
    }

    private fun sortRecent(target: Target, original: List<*>, range: Pair<Int, Int>, recent: List<*>): List<*> {
        val sorted = GboardMerge.newestFirst(recent) { epoch(target, it) }
        // Identity comparison avoids native model equals() masking a real ordering change.
        if (sorted.size == range.second - range.first &&
            sorted.indices.all { sorted[it] === original[range.first + it] }) return original
        return ArrayList<Any?>(original.size + recent.size).apply {
            addAll(original.subList(0, range.first)); addAll(sorted); addAll(original.subList(range.second, original.size))
        }
    }

    // 只在原生后台工作线程使用原生查询工具补足近期条目，不在主线程读取私有 DB。
    private fun extend(context: Context, target: Target, original: List<*>): List<*> {
        val p = policy()
        if (!active() || !p.extendHistory || Looper.myLooper() == Looper.getMainLooper()) return original
        val range = recentRange(target, original) ?: return original
        val rows = target.query.invoke(null, context,
            "(item_type & 1) = 0 AND (item_type & 2) = 0 AND timestamp >= ?",
            arrayOf(p.cutoff(System.currentTimeMillis()).toString()), "timestamp DESC LIMIT ${p.limit}") as? List<*>
            ?: return original
        val result = ArrayList<Any?>()
        val seen = HashSet<Long>()
        val oldRecent = original.subList(range.first, range.second)
        if (rows.any { it == null || !target.model.isInstance(it) || target.headers.any { header -> header === it } })
            return original
        // 保留原生特殊条目（如当前剪贴板）；补足近期列表时不删除原先显示的条目。
        for (item in oldRecent + rows) {
            if (item == null || !target.model.isInstance(item)) continue
            val id = target.id.getLong(item)
            if (GboardMerge.isVirtualId(id) || !seen.add(id)) continue
            result.add(item)
            if (result.size >= maxOf(p.limit, oldRecent.size)) break
        }
        if (target.timestamp == null) return original
        if (result.size <= oldRecent.size) return sortRecent(target, original, range, oldRecent)
        return sortRecent(target, original, range, result)
    }

    private fun merge(context: Context, target: Target, original: List<*>): List<*> {
        val p = policy()
        if (!active()) return original
        val range = recentRange(target, original) ?: return original
        val hashes = HashSet<String>()
        val observed = ArrayList<Pair<String, Boolean>>()
        // 始终保留真实条目及原生分组；不把模块自己的虚拟项再次导入。
        for (item in original) {
            if (item == null || target.headers.any { it === item }) continue
            val id = target.id.getLong(item)
            if (GboardMerge.isVirtualId(id)) continue
            val text = target.text.invoke(item)?.toString() ?: continue
            if (text.isBlank() || text.length > GboardMerge.MAX_TEXT) continue
            hashes.add(GboardMerge.hash(text))
            val marked = target.sensitive?.invoke(item) as? Boolean
            if (((target.itemType.invoke(item) as? Int)?.let { it == 0 || it == 1 } == true) && (!p.protectSensitive || marked == false) &&
                (p.allowImport || p.autoImport) && safe(text, p.protectSensitive) && observed.size < GboardMerge.MAX_ROWS)
                observed.add(text to (target.itemType.invoke(item) == 1))
        }
        onObserved(observed)
        if (target.timestamp == null) { onReject(); return original }
        val nativeRecent = original.subList(range.first, range.second).filterNot {
            it != null && GboardMerge.isVirtualId(target.id.getLong(it))
        }
        if (!p.mergeHistory || !writeGuardReady)
            return if (p.extendHistory) sortRecent(target, original, range, nativeRecent) else original
        val outgoing = GboardMerge.uniqueTimed(extras().filter { safe(it.text, p.protectSensitive) }, hashes, p.protectSensitive)
        val additions = ArrayList<Any>()
        val ids = HashSet<Long>()
        outgoing.forEach { item ->
            val id = GboardMerge.virtualId(item.text)
            if (!ids.add(id)) return original
            val entry = modelFrom(context, target.converter, item.text, id, item.timestamp, itemType = if (item.pinned) 1 else 0) ?: return original
            if (target.id.getLong(entry) != id || target.text.invoke(entry)?.toString() != item.text ||
                target.itemType.invoke(entry) != (if (item.pinned) 1 else 0) || (target.sensitive?.invoke(entry) == true) ||
                epoch(target, entry) != item.timestamp) return original
            additions.add(entry)
        }
        if (!active() || !policy().mergeHistory || outgoing.any { !safe(it.text, policy().protectSensitive) }) return original
        // Sort only the recent section using real native/virtual timestamps.
        // Pinned and promotional sections keep their native order and objects.
        val pinnedAdditions = additions.filter { (target.itemType.invoke(it) as? Int) == 1 }
        val recentAdditions = additions.filter { (target.itemType.invoke(it) as? Int) == 0 }
        val withRecent = sortRecent(target, original, range, nativeRecent + recentAdditions)
        val pinHeader = withRecent.indexOfFirst { it === target.pinnedHeader }
        if (pinHeader < 0) return original
        val output = ArrayList<Any?>(withRecent.size + pinnedAdditions.size).apply {
            addAll(withRecent.subList(0, pinHeader + 1))
            addAll(pinnedAdditions)
            addAll(withRecent.subList(pinHeader + 1, withRecent.size))
        }
        converted.addAndGet(additions.size)
        injected.set(additions.size)
        onMerged(additions.size)
        return output
    }
}

