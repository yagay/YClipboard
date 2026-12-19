package expo.modules.shizukuclipboard.gboard

import android.app.Application
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Build
import android.os.Process
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

/**
 * 原生列表适配：参考 KeyFlux 的 retention marker / 列表结构，以及
 * GboardTweaks 的版本结构校验。只处理 Gboard 原生加载器返回的列表，
 * 不替换界面、不修改数据库，也不读取其他应用的剪贴板。
 */
internal class GboardNativeList(
    private val module: XposedModule,
    private val policy: () -> GboardPolicy,
    private val extras: () -> List<String>,
    private val safe: (String, Boolean) -> Boolean,
    private val onObserved: (List<String>) -> Unit,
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
    private val session = ThreadLocal<Session>()
    @Volatile private var stopped = false

    // 每次加载独立收集真实 Cursor 的列和条目，不在日志中输出内容。
    private class Session {
        val hashes = HashSet<String>()
        val models = IdentityHashMap<Any, Boolean>()
        val recent = ArrayList<String>()
        var schema: Array<String>? = null
        var verifiedNulls = emptySet<String>()
        var sample: Pair<Any, Long>? = null
        var overflow = false
    }

    private data class Target(
        val loader: Method, val converter: Method, val factory: Method,
        val recentHeader: Any, val headers: List<Any>, val typeMethod: Method
    )

    fun inLoader(): Boolean = session.get() != null

    @Synchronized
    fun stop(): Boolean {
        if (loading.get()) return false
        stopped = true
        return true
    }

    @Synchronized
    fun start(app: Application) {
        if (stopped || registered.get() || !loading.compareAndSet(false, true)) return
        Thread({
            try {
                val target = discover(app)
                if (target == null) { log("native list discovery unavailable"); return@Thread }
                discovered.set(true)
                synchronized(this) {
                    if (!stopped) install(target)
                }
            } catch (_: Throwable) {
                log("native list installation unavailable")
            } finally {
                loading.set(false)
            }
        }, "YClipboard-GboardDiscovery").start()
    }

    private fun loadDexKit(app: Application): Boolean {
        if (runCatching { System.loadLibrary("dexkit") }.isSuccess) return true
        // API 102 热重载时 native library 可能已由上一代 ClassLoader 加载。
        // 从模块自己的 APK 提取对应 ABI，不从网络下载代码。
        val abi = (if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS)
            .firstOrNull() ?: return false
        var output: File? = null
        return try {
            val file = File.createTempFile("yclipboard-dexkit-", ".so", app.codeCacheDir)
            output = file
            ZipFile(module.moduleApplicationInfo.sourceDir).use { zip ->
                val entry = zip.getEntry("lib/$abi/libdexkit.so") ?: return false
                zip.getInputStream(entry).use { input -> file.outputStream().use { input.copyTo(it) } }
            }
            if (!file.setReadOnly()) return false
            System.load(file.absolutePath)
            true
        } catch (_: Throwable) { false }
        finally { output?.delete() }
    }

    private fun discover(app: Application): Target? {
        val loader = app.classLoader
        // 优先用稳定的功能字符串，而不是把混淆类名当作唯一入口。
        if (loadDexKit(app)) {
            val hits = runCatching {
                val paths = listOf(app.applicationInfo.sourceDir) + app.applicationInfo.splitSourceDirs.orEmpty()
                paths.filter { path ->
                    runCatching { ZipFile(path).use { it.getEntry("classes.dex") != null } }.getOrDefault(false)
                }.flatMap { path ->
                    runCatching {
                        DexKitBridge.create(path).use { bridge ->
                            bridge.findMethod {
                                matcher {
                                    usingStrings("getUnpinnedItemTimeLimitInMilliSeconds")
                                    returnType("long")
                                }
                            }.mapNotNull { hit ->
                                runCatching { hit.toDexMethod().getMethodInstance(loader).declaringClass }.getOrNull()
                            }
                        }
                    }.getOrDefault(emptyList())
                }.distinct().mapNotNull { runCatching { resolve(it) }.getOrNull() }
            }.getOrDefault(emptyList())
            if (hits.size == 1) {
                log("native list discovered by dex marker")
                return hits.single()
            }
        }
        // 已公开分析过的两种布局，仅在完整结构吻合时使用。
        val targets = listOf("fof", "fsi").mapNotNull { name ->
            runCatching { resolve(loader.loadClass(name)) }.getOrNull()
        }
        if (targets.size == 1) {
            log("native list discovered by structural fallback")
            return targets.single()
        }
        return null
    }

    private fun resolve(owner: Class<*>): Target? {
        val methods = owner.declaredMethods.filter { Modifier.isStatic(it.modifiers) }
        val load = methods.singleOrNull {
            it.parameterTypes.contentEquals(arrayOf(Context::class.java, Boolean::class.javaPrimitiveType)) &&
                List::class.java.isAssignableFrom(it.returnType)
        } ?: return null
        // 额外要求原生查询方法与转换器同属剪贴板工具类，排除误匹配。
        if (methods.none {
                it.parameterTypes.contentEquals(arrayOf(Context::class.java, String::class.java,
                    Array<String>::class.java, String::class.java)) &&
                    List::class.java.isAssignableFrom(it.returnType)
            }) return null
        val converter = methods.singleOrNull {
            it.parameterTypes.contentEquals(arrayOf(Context::class.java, Cursor::class.java)) &&
                !it.returnType.isPrimitive && it.returnType != Any::class.java
        } ?: return null
        val factory = load.returnType.declaredMethods.singleOrNull {
            Modifier.isStatic(it.modifiers) &&
                it.parameterTypes.contentEquals(arrayOf(Collection::class.java)) &&
                load.returnType.isAssignableFrom(it.returnType)
        } ?: return null
        val model = converter.returnType
        val headers = model.declaredFields.filter {
            Modifier.isStatic(it.modifiers) && it.type == model
        }.mapNotNull { it.isAccessible = true; it.get(null) }
        val mappings = model.declaredMethods.filter {
            !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 &&
                it.returnType == Int::class.javaPrimitiveType
        }.mapNotNull { method ->
            method.isAccessible = true
            val map = headers.mapNotNull { header ->
                val type = runCatching { method.invoke(header) as? Int }.getOrNull()
                if (type != null && type in 1..3) type to header else null
            }
            if (map.size == 3 && map.map { it.first }.toSet() == setOf(1, 2, 3))
                method to map.toMap() else null
        }
        val (type, headerMap) = mappings.firstOrNull() ?: return null
        if (mappings.any { (_, map) -> (1..3).any { map[it] !== headerMap[it] } }) return null
        listOf(load, converter, factory).forEach { it.isAccessible = true }
        return Target(load, converter, factory, headerMap.getValue(1), headerMap.values.toList(), type)
    }

    private fun install(target: Target) {
        module.hook(target.converter).intercept { chain ->
            val result = chain.proceed()
            val active = session.get()
            val cursor = chain.args.getOrNull(1) as? Cursor
            if (active != null && cursor != null && result != null) {
                runCatching { observe(active, cursor, result) }.onFailure { active.overflow = true }
            }
            result
        }
        module.hook(target.loader).intercept { chain ->
            val current = policy()
            if (stopped || !current.enabled || (!current.mergeHistory && !current.autoImport && !current.allowImport) ||
                session.get() != null) return@intercept chain.proceed()
            val active = Session()
            calls.incrementAndGet()
            injected.set(0)
            session.set(active)
            val original = try { chain.proceed() } finally { session.remove() }
            val context = chain.args.getOrNull(0) as? Context
            val withHeaders = chain.args.getOrNull(1) as? Boolean
            if (context == null || withHeaders == null || original !is List<*> || !policy().enabled)
                return@intercept original
            runCatching {
                if (active.overflow) { onReject(); return@runCatching original }
                onObserved(active.recent)
                merge(target, context, withHeaders, original, active)
            }.getOrElse { onReject(); original }
        }
        registered.set(true)
        log("native list loader and converter registered")
    }

    private fun observe(active: Session, cursor: Cursor, model: Any) {
        if (active.models.size >= 1500) { active.overflow = true; return }
        active.models[model] = true
        val textColumn = cursor.getColumnIndex("text")
        val typeColumn = cursor.getColumnIndex("item_type")
        val idColumn = cursor.getColumnIndex("_id")
        if (textColumn < 0 || typeColumn < 0 || idColumn < 0) { active.overflow = true; return }
        if (cursor.isNull(typeColumn) || cursor.isNull(idColumn)) { active.overflow = true; return }
        val id = cursor.getLong(idColumn)
        if (id <= GboardMerge.VIRTUAL_ID_BASE) return
        if (cursor.getType(textColumn) != Cursor.FIELD_TYPE_STRING) return
        val text = cursor.getString(textColumn) ?: return
        if (text.length > GboardMerge.MAX_TEXT) return
        active.hashes.add(GboardMerge.hash(text))
        val type = cursor.getLong(typeColumn)
        if (type != 0L) return
        if (active.recent.size < GboardMerge.MAX_ROWS && safe(text, policy().protectSensitive))
            active.recent.add(text)
        val columns = cursor.columnNames
        val verifiedNulls = columns.filterIndexed { index, _ -> cursor.isNull(index) }.toSet()
        if (GboardMerge.supportsSchema(columns, verifiedNulls)) {
            active.schema = columns.copyOf()
            active.verifiedNulls = verifiedNulls
            active.sample = model to id
        }
    }

    private fun merge(target: Target, context: Context, withHeaders: Boolean, original: List<*>, active: Session): Any {
        val current = policy()
        if (!current.enabled || !current.mergeHistory) return original
        val outgoing = GboardMerge.unique(extras().filter { safe(it, current.protectSensitive) },
            active.hashes, current.protectSensitive)
        if (outgoing.isEmpty()) { injected.set(0); return original }
        val columns = active.schema ?: run { onReject(); return original }
        val (sample, sampleId) = active.sample ?: run { onReject(); return original }
        // 真实条目用来校验 ID 字段；未验证的新布局不凭空构造条目。
        val idField: Field = sample.javaClass.declaredFields.filter {
            !Modifier.isStatic(it.modifiers) && it.type == Long::class.javaPrimitiveType
        }.singleOrNull {
            it.isAccessible = true
            runCatching { it.getLong(sample) == sampleId }.getOrDefault(false)
        } ?: run { onReject(); return original }
        val sampleType = target.typeMethod.invoke(sample)
        if (original.any { item ->
                item == null || !target.converter.returnType.isInstance(item) ||
                    (target.headers.none { it === item } && !active.models.containsKey(item))
            }) {
            onReject(); return original
        }
        val additions = ArrayList<Any>()
        val now = System.currentTimeMillis()
        val ids = HashSet<Long>()
        for ((index, text) in outgoing.withIndex()) {
            val id = GboardMerge.virtualId(text)
            if (!ids.add(id)) { onReject(); return original }
            val entry = MatrixCursor(columns, 1).use { cursor ->
                cursor.addRow(GboardMerge.virtualRow(columns, text, id, now - index, active.verifiedNulls))
                cursor.moveToFirst()
                target.converter.invoke(null, context, cursor)
            } ?: continue
            if (idField.getLong(entry) != id || target.typeMethod.invoke(entry) != sampleType) {
                onReject(); return original
            }
            additions.add(entry)
        }
        if (additions.size != outgoing.size) { onReject(); return original }
        converted.addAndGet(additions.size)
        val output = original.toMutableList()
        // 原生分区、置顶和推广条目一律不改，只在 recent header 后插入。
        if (withHeaders) {
            val header = output.indexOfFirst { it === target.recentHeader }
            if (header >= 0) output.addAll(header + 1, additions)
            else if (output.isEmpty() || target.headers.any { it === output.first() }) {
                output.add(0, target.recentHeader)
                output.addAll(1, additions)
            } else { onReject(); return original }
        } else {
            if (output.any { item -> target.headers.any { it === item } }) { onReject(); return original }
            output.addAll(0, additions)
        }
        val result = target.factory.invoke(null, output) as? List<*> ?: return original
        val latest = policy()
        if (result.size != output.size || stopped || !latest.enabled || !latest.mergeHistory ||
            outgoing.any { !safe(it, latest.protectSensitive) }) return original
        injected.set(additions.size)
        onMerged(additions.size)
        return result
    }
}
