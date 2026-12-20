package expo.modules.shizukuclipboard.gboard

import android.app.Application
import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

internal object MixedInputRules {
    private const val SYMBOLS = "@._-+:/?&=%#~!"
    fun literal(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' ||
        c in '0'..'9' || c in SYMBOLS

    fun key(code: Int, payload: Any?): Char? {
        val text = payload as? CharSequence ?: return null
        if (text.length != 1 || !literal(text[0])) return null
        return text[0].takeIf {
            code == -10009 || code in 29..54 || code in 7..16 ||
                code in setOf(55, 56, 68, 69, 70, 71, 72, 73, 74, 75, 76, 77, 81, 18)
        }
    }

    fun eligible(type: Int, options: Int): Boolean {
        if (type and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT ||
            options and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0) return false
        return type and InputType.TYPE_MASK_VARIATION !in setOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, InputType.TYPE_TEXT_VARIATION_FILTER
        )
    }

    fun explicit(type: Int, field: CharSequence?, hint: CharSequence?): Boolean =
        type and InputType.TYPE_MASK_VARIATION in setOf(
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_URI
        ) || listOf(field, hint).any { value ->
            value?.toString()?.trim()?.lowercase(java.util.Locale.ROOT) in
                setOf("username", "user name", "用户名", "账号", "email", "email address", "邮箱", "网址", "url")
        }

    /** Ordinary prose stays native until an unambiguous ASCII token boundary. */
    fun starts(prefix: CharSequence, c: Char): Boolean {
        val token = prefix.takeLast(128).takeLastWhile(::literal).toString()
        if (token.isEmpty() || !token.any { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }) return false
        return when (c) {
            '@', '_' -> true
            ':' -> token.equals("http", true) || token.equals("https", true)
            '.' -> token.equals("www", true)
            else -> false
        }
    }
}

/**
 * Gboard 18.8.4 classes3.dex ProcessorBasedIme.p(Ladat;)Z is the upstream key
 * router: it creates a type-4 Laema and invokes Laelz.a before the composing
 * and auto-space processors. classes2.dex ComposingTextProcessor.cx delegates
 * to Laehn.gb; AbstractAutoSpaceProcessor.cx emits separate space events.
 * Consume only single literal keys before that pipeline, never suppress
 * finishComposingText globally or intercept candidate selection.
 */
internal class GboardMixedInput(
    private val module: XposedModule,
    private val policy: () -> GboardPolicy,
    private val loadDexKit: (Application) -> Boolean,
    private val log: (String) -> Unit
) {
    private companion object {
        const val PROCESSOR = "com.google.android.libraries.inputmethod.ime.processor.ProcessorBasedIme"
        const val CHINESE = "com.google.android.apps.inputmethod.libs.chinese.ime.AsyncChineseProcessorBasedIme"
        const val COMPOSING = "com.google.android.libraries.inputmethod.ime.processor.ComposingTextProcessor"
        const val MAX_COMPOSING = 256
    }

    val registered = AtomicInteger()
    val dynamic = AtomicBoolean()
    val handled = AtomicInteger()
    val rejected = AtomicInteger()
    val swipe = AtomicInteger()
    private val loading = AtomicBoolean()
    private val attempted = AtomicBoolean()
    private val hooked = HashSet<Method>()
    private val delegating = ThreadLocal<Boolean>()
    @Volatile private var stopped = false
    @Volatile private var service = WeakReference<InputMethodService>(null)
    private var connection: InputConnection? = null
    private var editor: EditorInfo? = null
    // Only the current composing segment; never persisted, exported or logged.
    private var segment: String? = null

    fun isLoading(): Boolean = loading.get()

    fun installGeneric(loader: ClassLoader) {
        runCatching {
            val ime = loader.loadClass("com.android.inputmethod.latin.LatinIME")
            fun lifecycle(name: String, vararg params: Class<*>) =
                generateSequence(ime as Class<*>) { it.superclass }.mapNotNull {
                    runCatching { it.getDeclaredMethod(name, *params) }.getOrNull()
                }.first()
            module.hook(lifecycle("onStartInput", EditorInfo::class.java, Boolean::class.javaPrimitiveType!!))
                .intercept { chain ->
                    clear(false)
                    (chain.thisObject as? InputMethodService)?.let { service = WeakReference(it) }
                    chain.proceed()
                }
            module.hook(lifecycle("onFinishInput")).intercept { chain ->
                clear(false)
                chain.proceed()
            }
            module.hook(lifecycle("onCreate")).intercept { chain ->
                val result = chain.proceed()
                (chain.thisObject as? InputMethodService)?.let { service = WeakReference(it) }
                result
            }
        }.onFailure { log("mixed input lifecycle capture unavailable") }
        runCatching {
            val owner = loader.loadClass(PROCESSOR)
            val event = loader.loadClass(COMPOSING).declaredMethods.single {
                it.name == "cx" && it.parameterCount == 1 && it.returnType == Boolean::class.javaPrimitiveType
            }.parameterTypes.single()
            val key = event.getDeclaredField("i").type
            register(owner.getDeclaredMethod("p", key), false)
            runCatching { register(loader.loadClass(CHINESE).getDeclaredMethod("p", key), false) }
                .onFailure { log("mixed input Chinese upstream route unavailable") }
        }.onFailure { log("mixed input generic route unavailable") }
    }

    @Synchronized fun startDynamic(app: Application) {
        if (stopped || !attempted.compareAndSet(false, true)) return
        loading.set(true)
        Thread({
            try {
                if (!loadDexKit(app)) return@Thread
                val hits = linkedSetOf<Method>()
                val owners = listOf(PROCESSOR, CHINESE).mapNotNull {
                    runCatching { app.classLoader.loadClass(it) }.getOrNull()
                }
                (listOf(app.applicationInfo.sourceDir) + app.applicationInfo.splitSourceDirs.orEmpty())
                    .distinct().filter { runCatching { ZipFile(it).use { z -> z.getEntry("classes.dex") != null } }.getOrDefault(false) }
                    .forEach { path ->
                        runCatching {
                            DexKitBridge.create(path).use { bridge ->
                                owners.forEach { owner ->
                                    bridge.findMethod { matcher {
                                        declaredClass(owner.name)
                                        paramCount(1)
                                        returnType("boolean")
                                    } }.forEach { hit ->
                                        runCatching { hit.toDexMethod().getMethodInstance(app.classLoader) }
                                            .getOrNull()?.takeIf {
                                                it.declaringClass == owner &&
                                                    it.parameterCount == 1 && keySchema(it.parameterTypes.single())
                                            }?.let { hits.add(it) }
                                    }
                                }
                            }
                        }
                    }
                owners.forEach { owner ->
                    val candidates = hits.filter { it.declaringClass == owner }
                    if (candidates.size == 1) register(candidates.single(), true)
                    else log("mixed input DexKit route ambiguous or absent")
                }
            } catch (_: Throwable) {
                log("mixed input dynamic discovery unavailable")
            } finally { loading.set(false) }
        }, "YClipboard-MixedInputDiscovery").start()
    }

    // Validate the APK key-event shape before accepting a DexKit candidate.
    private fun keySchema(key: Class<*>): Boolean = runCatching {
        val array = key.getDeclaredField("b").type
        val data = array.componentType ?: return@runCatching false
        data.getDeclaredField("d").type == Int::class.javaPrimitiveType &&
            data.getDeclaredField("f").type == Any::class.java &&
            key.declaredMethods.any { it.parameterCount == 0 && it.returnType == data } &&
            key.declaredMethods.any { it.parameterCount == 0 && it.returnType == Int::class.javaPrimitiveType }
    }.getOrDefault(false)

    @Synchronized private fun register(method: Method, dex: Boolean) {
        if (stopped) return
        if (method in hooked) { if (dex) dynamic.set(true); return }
        runCatching {
            require(method.returnType == Boolean::class.javaPrimitiveType && method.parameterCount == 1)
            val key = method.parameterTypes.single()
            require(keySchema(key))
            val entries = key.getDeclaredField("b").apply { isAccessible = true }
            require(entries.type.isArray)
            val data = entries.type.componentType!!
            val code = data.getDeclaredField("d").apply { isAccessible = true }
            val payload = data.getDeclaredField("f").apply { isAccessible = true }
            require(code.type == Int::class.javaPrimitiveType && payload.type == Any::class.java)
            module.hook(method).intercept { chain ->
                if (stopped || !policy().mixedInput || delegating.get() == true) return@intercept chain.proceed()
                val parsed = runCatching {
                    val items = entries.get(chain.args.firstOrNull()) as? Array<*>
                    val item = items?.singleOrNull() ?: return@runCatching null
                    code.getInt(item) to payload.get(item)
                }.getOrNull()
                val used = if (parsed == null) {
                    clear(true)
                    false
                } else input(service.get(), MixedInputRules.key(parsed.first, parsed.second), parsed.first == 67)
                if (used) true else {
                    delegating.set(true)
                    try { chain.proceed() } finally { delegating.remove() }
                }
            }
            hooked.add(method)
            registered.incrementAndGet()
            if (dex) dynamic.set(true)
            log("mixed input native route registered")
        }.onFailure { log("mixed input native schema rejected") }
    }

    /** Upstream swipe path shares the same composing session and never writes twice. */
    fun insertSwipe(ime: InputMethodService?, value: String): Boolean {
        if (value.length != 1 || !MixedInputRules.literal(value[0])) return false
        return input(ime ?: service.get(), value[0], false).also { if (it) swipe.incrementAndGet() }
    }

    @Synchronized private fun input(ime: InputMethodService?, char: Char?, backspace: Boolean): Boolean {
        if (stopped || !policy().mixedInput) return false
        val info = ime?.currentInputEditorInfo
        val ic = ime?.currentInputConnection
        if (info == null || ic == null || !MixedInputRules.eligible(info.inputType, info.imeOptions)) {
            clear(false)
            return false
        }
        if (connection !== ic || editor !== info) clear(false)
        var current = segment
        // Reconcile with the actual editor before replacing any composing text.
        if (current != null) {
            val size = current.length
            val before = runCatching { ic.getTextBeforeCursor(size, 0) }.getOrNull()
            if (before?.toString() != current || !runCatching { ic.getSelectedText(0).isNullOrEmpty() }.getOrDefault(false)) {
                clear(true)
                current = null
            }
        }
        if (char == null && !(backspace && current != null)) {
            clear(true)
            return false
        }
        if (current == null) {
            if (char == null || !runCatching { ic.getSelectedText(0).isNullOrEmpty() }.getOrDefault(false)) return false
            val explicit = MixedInputRules.explicit(info.inputType, info.fieldName, info.hintText)
            if (!explicit) {
                val before = runCatching { ic.getTextBeforeCursor(128, 0) }.getOrNull() ?: return false
                if (!MixedInputRules.starts(before, char)) return false
            }
            // Finalize any native composing region first; commitText would replace it.
            if (!runCatching { ic.finishComposingText() }.getOrDefault(false)) return false
            current = ""
        }
        val previous = current ?: return false
        val next = if (backspace) previous.dropLast(1) else previous + char!!
        if (next.length > MAX_COMPOSING) {
            clear(true)
            return false
        }
        val ok = runCatching { ic.setComposingText(next, 1) }.getOrDefault(false)
        if (!ok) {
            rejected.incrementAndGet()
            clear(true)
            return false
        }
        connection = ic
        editor = info
        segment = next
        if (next.isEmpty()) clear(true)
        val n = handled.incrementAndGet()
        if (n == 1 || n % 50 == 0) log("mixed input handled count=$n")
        return true
    }

    @Synchronized private fun clear(finish: Boolean) {
        val active = connection
        val owned = segment != null
        segment = null
        connection = null
        editor = null
        if (finish && owned) runCatching { active?.finishComposingText() }
    }

    fun refresh() { if (!policy().mixedInput) clear(true) }

    @Synchronized fun stop() {
        stopped = true
        clear(true)
        service.clear()
    }
}
