package expo.modules.shizukuclipboard.gboard

import android.app.Application
import android.view.View
import java.util.WeakHashMap
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

/** APK 18.8.4: V9m.xml merges OPEN_EXTENSION/LONG_PRESS into the comma key.
 * The native ActionDef stores parallel keyDatas, popupLabels and popupIcons.
 * Copy the native model before binding, never mutate a cached SoftKeyDef or hide a View. */
internal object GboardCommaEmojiRules {
    const val COMMA = 55
    const val OPEN_EXTENSION = -10058
    const val EXTENSION = "com.google.android.apps.inputmethod.libs.expression.extension.IEmojiOrGifExtension"

    data class Key(val code: Int, val data: Any?)

    fun isComma(press: List<Key>): Boolean = press.size == 1 && press[0].let {
        val text = it.data as? CharSequence
        // Gboard XML supports both explicit COMMA and implicit press_data=,.
        (text?.toString() == "," || text?.toString() == "，") ||
            (it.code == COMMA && (it.data == null || text?.isEmpty() == true))
    }

    fun isEmoji(key: Key): Boolean = key.code == OPEN_EXTENSION &&
        (key.data == EXTENSION || (key.data as? Class<*>)?.name == EXTENSION ||
            (key.data as? CharSequence)?.toString() == EXTENSION)

    fun retained(press: List<Key>, longPress: List<Key>, labels: Int, icons: Int): List<Int>? {
        if (!isComma(press)) return null
        if ((labels != 0 && labels != longPress.size) || icons != longPress.size) return null
        val kept = longPress.indices.filterNot {
            isEmoji(longPress[it])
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
        const val KEY_VIEW = "com.google.android.libraries.inputmethod.widgets.SoftKeyView"
    }

    val discovered = AtomicBoolean()
    val registered = AtomicInteger()
    val filtered = AtomicInteger()
    val rejected = AtomicInteger()
    val dynamic = AtomicBoolean()
    val boundCalls = AtomicInteger()
    val longPressCalls = AtomicInteger()
    val candidates = AtomicInteger()
    val commaSeen = AtomicInteger()
    val emojiSeen = AtomicInteger()
    val boundFiltered = AtomicInteger()
    private data class Bound(val original: Any, val effective: Any, val stamp: Long)
    private val bound = WeakHashMap<View, Bound>()
    @Volatile private var binding: Method? = null
    private val loading = AtomicBoolean()
    private val attempted = AtomicBoolean()
    private val hooked = HashSet<Method>()
    @Volatile private var stopped = false

    /** Native key binding is the primary path, including direct field consumers.
     * Getter hooks remain as fallback for the touch pipeline.
     */
    fun installGeneric(loader: ClassLoader) {
        runCatching {
            val key = loader.loadClass(SOFT_KEY)
            val action = loader.loadClass(ACTION)
            val view = loader.loadClass(KEY_VIEW)
            val methods = key.declaredMethods.filter {
                it.returnType == action && it.parameterCount == 1 && it.parameterTypes[0].isEnum &&
                    it.parameterTypes[0].enumConstants.any { e -> (e as Enum<*>).name == "LONG_PRESS" }
            }
            if (methods.size != 2) return@runCatching
            val gesture = methods.first().parameterTypes[0]
            methods.forEach { register(it, false, key) }
            view.declaredMethods.filter {
                it.returnType == action && it.parameterTypes.contentEquals(arrayOf(gesture))
            }.forEach { register(it, false, key) }
            view.declaredMethods.singleOrNull {
                it.returnType == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes.contentEquals(arrayOf(key, Long::class.javaPrimitiveType))
            }?.let { registerBinding(it, key, action, gesture, false) }
            // 18.8.4 motion dispatch delegates to SoftKeyView/SoftKeyDef, but can be
            // inlined by ART. Add the actual controller getters as independent consumers.
            runCatching {
                val motion = loader.loadClass("agzc")
                motion.declaredMethods.filter {
                    it.returnType == action && it.parameterTypes.contentEquals(arrayOf(gesture))
                }.forEach { register(it, false, key) }
            }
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
                                bridge.findMethod { matcher {
                                    declaredClass(KEY_VIEW)
                                    usingStrings("SoftKeyView.setSoftKeyDef")
                                    paramCount(2)
                                    returnType("boolean")
                                } }.forEach { hit ->
                                    runCatching {
                                        val method = hit.toDexMethod().getMethodInstance(app.classLoader)
                                        val key = app.classLoader.loadClass(SOFT_KEY)
                                        val action = app.classLoader.loadClass(ACTION)
                                        val gesture = key.declaredMethods.first {
                                            it.returnType == action && it.parameterCount == 1 && it.parameterTypes[0].isEnum
                                        }.parameterTypes[0]
                                        registerBinding(method, key, action, gesture, true)
                                    }
                                }
                            }
                        }
                    }
                if (methods.size == 2) {
                    methods.forEach { register(it, true, app.classLoader.loadClass(SOFT_KEY)) }
                    log("comma emoji DexKit matched getters=${methods.size}")
                } else log("comma emoji DexKit no unique getter pair")
            } catch (_: Throwable) {
                log("comma emoji dynamic discovery unavailable")
            } finally { loading.set(false) }
        }, "YClipboard-CommaEmojiDiscovery").start()
    }

    @Synchronized private fun register(method: Method, dex: Boolean, keyType: Class<*>) {
        if (stopped) return
        if (method in hooked) {
            if (dex) dynamic.set(true)
            return
        }
        runCatching {
            val schema = Schema(keyType, method.returnType, method.parameterTypes[0])
            val owner = method.declaringClass
            val viewType = if (owner.name == KEY_VIEW) owner else
                owner.declaredFields.singleOrNull { it.type.name == KEY_VIEW }?.type
            val viewField = if (owner.name == KEY_VIEW || owner == keyType) null else
                owner.declaredFields.singleOrNull { it.type == viewType }?.apply { isAccessible = true }
            val definitionField = viewType?.declaredFields?.singleOrNull { it.type == keyType }
                ?.apply { isAccessible = true }
            require(owner == keyType || definitionField != null)
            if (owner != keyType && owner.name != KEY_VIEW) require(viewField != null)
            discovered.set(true)
            module.hook(method).intercept { chain ->
                val original = chain.proceed()
                if (stopped || !policy().hideCommaEmoji || original == null ||
                    (chain.args.firstOrNull() as? Enum<*>)?.name != "LONG_PRESS")
                    return@intercept original
                longPressCalls.incrementAndGet()
                val receiver = chain.thisObject ?: return@intercept original
                try {
                    val key = if (owner == keyType) receiver else
                        definitionField?.get(if (owner.name == KEY_VIEW) receiver else viewField?.get(receiver))
                        ?: return@intercept original
                    val replacement = schema.filter(key, original)
                    if (replacement.changed) {
                        val n = filtered.incrementAndGet()
                        if (n == 1 || n % 100 == 0) log("comma emoji filtered calls=$n")
                    }
                    if (replacement.changed && replacement.value == null && method.name in setOf("b", "g", "k"))
                        schema.press(key) else replacement.value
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

    @Synchronized private fun registerBinding(method: Method, keyType: Class<*>, actionType: Class<*>,
                                               gesture: Class<*>, dex: Boolean) {
        if (stopped || method in hooked) {
            if (dex && method in hooked) dynamic.set(true)
            return
        }
        runCatching {
            require(method.returnType == Boolean::class.javaPrimitiveType &&
                method.parameterTypes.contentEquals(arrayOf(keyType, Long::class.javaPrimitiveType)))
            val schema = Schema(keyType, actionType, gesture)
            method.isAccessible = true
            module.hook(method).intercept { chain ->
                if (stopped) return@intercept chain.proceed()
                val view = chain.thisObject as? View ?: return@intercept chain.proceed()
                val incoming = chain.args.getOrNull(0)
                val stamp = chain.args.getOrNull(1) as? Long ?: return@intercept chain.proceed()
                boundCalls.incrementAndGet()
                val effective = try {
                    val previous = synchronized(bound) { bound[view] }
                    val original = if (previous != null && incoming === previous.effective) previous.original else incoming
                    val comma = original != null && schema.isComma(original)
                    val emoji = original != null && (comma || policy().hideCommaEmoji) && schema.hasEmoji(original)
                    if (comma) commaSeen.incrementAndGet()
                    if (emoji) emojiSeen.incrementAndGet()
                    if (original == null || !comma || !emoji) {
                        synchronized(bound) { bound.remove(view) }
                        incoming
                    } else {
                        candidates.incrementAndGet()
                        val replacement = if (policy().hideCommaEmoji) schema.filterModel(original) else original
                        synchronized(bound) { bound[view] = Bound(original, replacement, stamp) }
                        if (replacement !== original) {
                            boundFiltered.incrementAndGet()
                            filtered.incrementAndGet()
                        }
                        replacement
                    }
                } catch (_: Throwable) {
                    if (rejected.incrementAndGet() == 1) log("comma emoji binding schema rejected")
                    incoming
                }
                if (effective === incoming) chain.proceed()
                else chain.proceed(chain.args.toTypedArray().apply { this[0] = effective })
            }
            hooked.add(method)
            registered.incrementAndGet()
            discovered.set(true)
            if (dex) dynamic.set(true)
            binding = method
            log("comma emoji native binding registered")
        }.onFailure { rejected.incrementAndGet(); log("comma emoji native binding unavailable") }
    }

    /** Called on main by preferences listener; restore the original key definition
     * on disable, and update existing views without waiting for a keyboard rebuild. */
    fun refreshBound() {
        val method = binding ?: return
        val entries = synchronized(bound) { bound.entries.map { it.key to it.value } }
        entries.forEach { (view, item) ->
            if (view.isAttachedToWindow) runCatching { method.invoke(view, item.original, item.stamp) }
                .onFailure { rejected.incrementAndGet() }
        }
    }

    fun isLoading(): Boolean = loading.get()
    @Synchronized fun stop() { stopped = true; synchronized(bound) { bound.clear() } }

    private data class Replacement(val changed: Boolean, val value: Any?)

    /** Field/constructor layout verified in APK DEX: ActionDef.d..q, SoftKeyDef.g,
     * keyData.d/f. Verify types at registration, parallel lengths at every filtering.
     * Getter b falls back to PRESS when LONG_PRESS is absent; preserve that contract. */
    private class Schema(private val keyType: Class<*>, private val actionType: Class<*>, gesture: Class<*>) {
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
        private val keyFields = ('e'..'x').map {
            keyType.getDeclaredField(it.toString()).apply { isAccessible = true }
        }
        private val keyCtor = keyType.getDeclaredConstructor(*keyFields.map { it.type }.toTypedArray())
            .apply { isAccessible = true }
        private val keyActions = keyFields[2]

        init {
            require(actionFields[0].type == gesture)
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

        private fun actions(key: Any): List<Any> = (keyActions.get(key) as List<*>).filterNotNull()
        fun press(key: Any): Any? = actions(key).singleOrNull { actionType.isInstance(it) && type(it) == "PRESS" }
        fun isComma(key: Any): Boolean = press(key)?.let { GboardCommaEmojiRules.isComma(keys(data(it))) } == true
        fun hasEmoji(key: Any): Boolean = actions(key).any {
            type(it) == "LONG_PRESS" && keys(data(it)).any(GboardCommaEmojiRules::isEmoji)
        }

        fun filterModel(key: Any): Any {
            val actions = actions(key)
            val replaced = actions.map { action ->
                if (type(action) == "LONG_PRESS") filter(key, action) else Replacement(false, action)
            }
            if (replaced.none { it.changed }) return key
            val args = keyFields.map { it.get(key) }.toTypedArray()
            args[2] = copyList.invoke(null, replaced.mapNotNull { it.value })
            return keyCtor.newInstance(*args)
        }

        fun filter(key: Any, original: Any): Replacement {
            if (type(original) != "LONG_PRESS") return Replacement(false, original)
            val values = data(original)
            val longPress = keys(values)
            if (longPress.none(GboardCommaEmojiRules::isEmoji)) return Replacement(false, original)
            val press = press(key) ?: return Replacement(false, original)
            val pressKeys = keys(data(press))
            if (!GboardCommaEmojiRules.isComma(pressKeys)) return Replacement(false, original)
            val labels = actionFields[11].get(original) as List<*>
            val icons = actionFields[12].get(original) as IntArray
            require((labels.isEmpty() || labels.size == values.size) && icons.size == values.size)
            val kept = GboardCommaEmojiRules.retained(pressKeys, longPress, labels.size, icons.size)
                ?: return Replacement(false, original)
            if (kept.isEmpty()) return Replacement(true, null)
            val args = actionFields.map { it.get(original) }.toTypedArray()
            args[1] = copyList.invoke(null, kept.map { values[it] })
            if (labels.isNotEmpty()) args[11] = copyList.invoke(null, kept.map { labels[it] })
            args[12] = kept.map { icons[it] }.toIntArray()
            return Replacement(true, ctor.newInstance(*args))
        }
    }
}
