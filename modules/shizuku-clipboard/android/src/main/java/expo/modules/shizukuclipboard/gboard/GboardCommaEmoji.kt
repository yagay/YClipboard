package expo.modules.shizukuclipboard.gboard

import android.app.Application
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

/** APK 18.8.4: V9m.xml merges OPEN_EXTENSION/LONG_PRESS into the comma key.
 * The native ActionDef stores parallel keyDatas, popupLabels and popupIcons.
 * Work on the returned action, never mutate a cached SoftKeyDef or hide a View. */
internal object GboardCommaEmojiRules {
    const val COMMA = 55
    const val OPEN_EXTENSION = -10058
    const val EXTENSION = "com.google.android.apps.inputmethod.libs.expression.extension.IEmojiOrGifExtension"

    data class Key(val code: Int, val data: Any?)

    fun retained(press: List<Key>, longPress: List<Key>, labels: Int, icons: Int): List<Int>? {
        if (press.size != 1 || press[0].code != COMMA || press[0].data != ",") return null
        if (labels != longPress.size || icons != longPress.size) return null
        val kept = longPress.indices.filterNot {
            longPress[it].code == OPEN_EXTENSION && longPress[it].data == EXTENSION
        }
        return kept.takeIf { it.size != longPress.size }
    }
}

internal class GboardCommaEmoji(
    private val module: XposedModule,
    private val policy: () -> GboardPolicy,
    private val loadDexKit: (Application) -> Boolean,
    private val log: (String) -> Unit
) {
    private companion object {
        const val SOFT_KEY = "com.google.android.libraries.inputmethod.metadata.SoftKeyDef"
        const val ACTION = "com.google.android.libraries.inputmethod.metadata.ActionDef"
    }

    val discovered = AtomicBoolean()
    val registered = AtomicInteger()
    val filtered = AtomicInteger()
    val rejected = AtomicInteger()
    val dynamic = AtomicBoolean()
    private val loading = AtomicBoolean()
    private val attempted = AtomicBoolean()
    private val hooked = HashSet<Method>()
    @Volatile private var stopped = false

    /** Stable metadata classes + signature/enum checks; no obfuscated getter name required. */
    fun installGeneric(loader: ClassLoader) {
        runCatching {
            val key = loader.loadClass(SOFT_KEY)
            val action = loader.loadClass(ACTION)
            val methods = key.declaredMethods.filter {
                it.returnType == action && it.parameterCount == 1 && it.parameterTypes[0].isEnum &&
                    it.parameterTypes[0].enumConstants.any { e -> (e as Enum<*>).name == "LONG_PRESS" }
            }
            if (methods.size == 2) methods.forEach { register(it, false) }
        }.onFailure { log("comma emoji generic discovery unavailable") }
    }

    /** DexKit independently verifies the native getter by its iteration over ActionDef.
     * On changed builds, only the verified model shape is accepted; fail open. */
    @Synchronized fun startDynamic(app: Application) {
        if (stopped || !attempted.compareAndSet(false, true)) return
        loading.set(true)
        Thread({
            try {
                if (!loadDexKit(app)) {
                    log("comma emoji DexKit unavailable; generic path retained")
                    return@Thread
                }
                val methods = linkedSetOf<Method>()
                (listOf(app.applicationInfo.sourceDir) + app.applicationInfo.splitSourceDirs.orEmpty())
                    .distinct().filter { path ->
                        runCatching { ZipFile(path).use { it.getEntry("classes.dex") != null } }.getOrDefault(false)
                    }.forEach { path ->
                        runCatching {
                            DexKitBridge.create(path).use { bridge ->
                                bridge.findMethod { matcher {
                                    declaredClass(SOFT_KEY)
                                    returnType(ACTION)
                                    paramCount(1)
                                    addInvoke { declaredClass("java.lang.Iterable"); name("iterator") }
                                } }.forEach { hit ->
                                    runCatching { hit.toDexMethod().getMethodInstance(app.classLoader) }
                                        .getOrNull()?.takeIf { it.parameterTypes.singleOrNull()?.isEnum == true }
                                        ?.let { methods.add(it) }
                                }
                            }
                        }
                    }
                if (methods.size == 2) {
                    methods.forEach { register(it, true) }
                    log("comma emoji DexKit matched getters=${methods.size}")
                } else log("comma emoji DexKit no unique getter pair")
            } catch (_: Throwable) {
                log("comma emoji dynamic discovery unavailable")
            } finally { loading.set(false) }
        }, "YClipboard-CommaEmojiDiscovery").start()
    }

    @Synchronized private fun register(method: Method, dex: Boolean) {
        if (stopped) return
        if (method in hooked) {
            if (dex) dynamic.set(true)
            return
        }
        runCatching {
            val schema = Schema(method)
            discovered.set(true)
            module.hook(method).intercept { chain ->
                val original = chain.proceed()
                if (stopped || !policy().hideCommaEmoji || original == null ||
                    (chain.args.firstOrNull() as? Enum<*>)?.name != "LONG_PRESS")
                    return@intercept original
                val key = chain.thisObject ?: return@intercept original
                try {
                    val replacement = schema.filter(key, original)
                    if (replacement.changed) {
                        val n = filtered.incrementAndGet()
                        if (n == 1 || n % 100 == 0) log("comma emoji filtered calls=$n")
                    }
                    replacement.value
                } catch (_: Throwable) {
                    if (rejected.incrementAndGet() == 1) log("comma emoji model rejected; original action retained")
                    original
                }
            }
            hooked.add(method)
            registered.incrementAndGet()
            if (dex) dynamic.set(true)
            log("comma emoji hook registered source=${if (dex) "dexkit" else "generic"}")
        }.onFailure {
            rejected.incrementAndGet()
            log("comma emoji schema or hook registration rejected")
        }
    }

    fun isLoading(): Boolean = loading.get()

    @Synchronized fun stop() { stopped = true }

    private data class Replacement(val changed: Boolean, val value: Any?)

    /** Field/constructor layout verified in APK DEX: ActionDef.d..q, SoftKeyDef.g,
     * keyData.d/f. Verify types at registration, parallel lengths at every filtering.
     * Getter b falls back to PRESS when LONG_PRESS is absent; preserve that contract. */
    private class Schema(method: Method) {
        private val actionType = method.returnType
        private val actionFields = ('d'..'q').map { name ->
            actionType.getDeclaredField(name.toString()).apply { isAccessible = true }
        }
        private val ctor = actionType.getDeclaredConstructor(*actionFields.map { it.type }.toTypedArray())
            .apply { isAccessible = true }
        private val listType = actionFields[1].type
        private val copyList = listType.declaredMethods.single {
            Modifier.isStatic(it.modifiers) && it.returnType == listType &&
                it.parameterTypes.contentEquals(arrayOf(java.util.Collection::class.java))
        }.apply { isAccessible = true }
        private val keyActions = method.declaringClass.getDeclaredField("g").apply { isAccessible = true }
        private val pressFallback = method.name == "b"

        init {
            require(actionFields[0].type == method.parameterTypes[0])
            require(List::class.java.isAssignableFrom(listType) && actionFields[11].type == listType)
            require(actionFields[12].type == IntArray::class.java && keyActions.type == listType)
        }

        private fun data(action: Any): List<*> = actionFields[1].get(action) as List<*>
        private fun type(action: Any): String? = (actionFields[0].get(action) as? Enum<*>)?.name
        private fun keys(values: List<*>): List<GboardCommaEmojiRules.Key> = values.map { entry ->
            requireNotNull(entry)
            val code = entry.javaClass.getDeclaredField("d").apply { isAccessible = true }.getInt(entry)
            val payload = entry.javaClass.getDeclaredField("f").apply { isAccessible = true }.get(entry)
            GboardCommaEmojiRules.Key(code, payload)
        }

        fun filter(key: Any, original: Any): Replacement {
            if (type(original) != "LONG_PRESS") return Replacement(false, original)
            val values = data(original)
            val longPress = keys(values)
            if (longPress.none { it.code == GboardCommaEmojiRules.OPEN_EXTENSION &&
                    it.data == GboardCommaEmojiRules.EXTENSION }) return Replacement(false, original)
            val press = (keyActions.get(key) as List<*>).filterNotNull()
                .singleOrNull { actionType.isInstance(it) && type(it) == "PRESS" }
                ?: return Replacement(false, original)
            val labels = actionFields[11].get(original) as List<*>
            val icons = actionFields[12].get(original) as IntArray
            val pressKeys = keys(data(press))
            if (pressKeys.size != 1 || pressKeys[0].code != GboardCommaEmojiRules.COMMA || pressKeys[0].data != ",")
                return Replacement(false, original)
            require(labels.size == values.size && icons.size == values.size)
            val kept = GboardCommaEmojiRules.retained(pressKeys, longPress, labels.size, icons.size)
                ?: return Replacement(false, original)
            if (kept.isEmpty()) return Replacement(true, if (pressFallback) press else null)
            val args = actionFields.map { it.get(original) }.toTypedArray()
            args[1] = copyList.invoke(null, kept.map { values[it] })
            args[11] = copyList.invoke(null, kept.map { labels[it] })
            args[12] = kept.map { icons[it] }.toIntArray()
            return Replacement(true, ctor.newInstance(*args))
        }
    }
}
