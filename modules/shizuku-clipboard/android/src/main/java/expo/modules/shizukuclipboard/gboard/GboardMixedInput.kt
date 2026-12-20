package expo.modules.shizukuclipboard.gboard

import android.app.Application
import android.inputmethodservice.InputMethodService
import android.os.Parcel
import android.text.InputType
import android.view.inputmethod.EditorInfo
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile

internal object MixedInputRules {
    private const val SYMBOLS = "@._-+:/?&=%#~!"
    fun literal(c: Char): Boolean = ascii(c) || c in SYMBOLS
    private fun ascii(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'

    // Both the keyboard XML text action and LatinIme's decoder text action.
    // A long-press or swipe event may carry multiple actions. Only accept a
    // single unambiguous printable payload; never synthesize a character from
    // the Android keycode (which can represent a command or a composing key).
    fun key(code: Int, payload: Any?): Char? {
        val text = when (payload) {
            is CharSequence -> payload
            is Char -> payload.toString()
            else -> return null
        }
        if (text.length != 1 || !literal(text[0])) return null
        return text[0].takeIf {
            code == -10009 || code == -700005 || code in 29..54 || code in 7..16 ||
                code in setOf(55, 56, 68, 69, 70, 71, 72, 73, 74, 75, 76, 77, 81, 18)
        }
    }

    // Separate event classification from decoder state changes.
    fun event(candidates: Iterable<Char?>): Char? =
        candidates.filterNotNull().distinct().singleOrNull()

    fun classify(type: Int, options: Int, prefix: CharSequence?, key: Char,
                 field: CharSequence?, hint: CharSequence?): Int? {
        if (!eligible(type, options) || !literal(key)) return null
        if (nativeStructured(type)) return type and InputType.TYPE_MASK_VARIATION
        val explicitField = explicit(type, field, hint)
        if (prefix == null && !explicitField) return null
        if (!explicitField && !structured(prefix ?: "", key)) return null
        return variation(prefix ?: "", key)
    }


    fun eligible(type: Int, options: Int): Boolean {
        if (type and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT ||
            options and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0) return false
        return type and InputType.TYPE_MASK_VARIATION !in setOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, InputType.TYPE_TEXT_VARIATION_FILTER
        )
    }

    fun nativeStructured(type: Int): Boolean = type and InputType.TYPE_MASK_VARIATION in setOf(
        InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
        InputType.TYPE_TEXT_VARIATION_URI
    )

    fun explicit(type: Int, field: CharSequence?, hint: CharSequence?): Boolean =
        nativeStructured(type) || listOf(field, hint).any { value ->
            value?.toString()?.trim()?.lowercase(java.util.Locale.ROOT) in
                setOf("username", "user name", "用户名", "账号", "email", "email address", "邮箱", "网址", "url")
        }

    private fun token(prefix: CharSequence): String = prefix.takeLast(128).takeLastWhile(::literal).toString()

    /** Prose stays native; only a connector with an ASCII token starts structured mode. */
    fun starts(prefix: CharSequence, c: Char): Boolean {
        val token = token(prefix)
        if (token.isEmpty() || !token.any(::ascii)) return false
        return when (c) {
            '@', '_' -> true
            ':' -> token.equals("http", true) || token.equals("https", true)
            '.' -> token.equals("www", true)
            else -> false
        }
    }

    fun structured(prefix: CharSequence, c: Char): Boolean {
        if (!literal(c)) return false
        val token = token(prefix)
        val lower = token.lowercase(java.util.Locale.ROOT)
        return starts(prefix, c) || (token.any(::ascii) && (
            '@' in token || '_' in token || lower.startsWith("http:") ||
                lower.startsWith("https:") || lower.startsWith("www.")
            ))
    }

    fun variation(prefix: CharSequence, c: Char): Int =
        if (c == '@' || '@' in token(prefix)) InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
        else InputType.TYPE_TEXT_VARIATION_URI

    fun structuredType(type: Int, variation: Int): Int = (type and (InputType.TYPE_MASK_VARIATION or
        InputType.TYPE_TEXT_FLAG_AUTO_CORRECT or InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE or
        InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_CAP_WORDS or
        InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS).inv()) or variation
}

/**
 * 18.8.4: LatinIme.p -> L -> mgu.c -> mda.k -> Decoder.onKeyPress.
 * LatinIme.ae(EditorInfo, Laxrg) -> x -> mda.p -> Decoder.setRuntimeParams.
 * Reuse the decoder's native email/URI context, not a second composing buffer.
 * ProcessorBasedIme/AsyncChineseProcessorBasedIme still own their own composing
 * events. Their auto-space processor is scoped to a recognized literal event.
 */
internal class GboardMixedInput(
    private val module: XposedModule,
    private val policy: () -> GboardPolicy,
    private val loadDexKit: (Application) -> Boolean,
    private val log: (String) -> Unit
) {
    private companion object {
        const val LATIN = "com.google.android.apps.inputmethod.libs.latin5.LatinIme"
        const val ABSTRACT = "com.google.android.libraries.inputmethod.ime.AbstractIme"
        const val PROCESSOR = "com.google.android.libraries.inputmethod.ime.processor.ProcessorBasedIme"
        const val CHINESE = "com.google.android.apps.inputmethod.libs.chinese.ime.AsyncChineseProcessorBasedIme"
        const val SPACE = "com.google.android.libraries.inputmethod.ime.processor.AbstractAutoSpaceProcessor"
        const val CHINESE_SPACE = "com.google.android.apps.inputmethod.libs.chinese.ime.hmm.ChineseAutoSpaceProcessor"
        val OWNERS = listOf(LATIN, PROCESSOR, CHINESE)
    }

    val registered = AtomicInteger()
    val dynamic = AtomicBoolean()
    val handled = AtomicInteger()
    val rejected = AtomicInteger()
    val swipe = AtomicInteger()
    val seen = AtomicInteger()
    val passthrough = AtomicInteger()
    val unsupported = AtomicInteger()
    val noEditor = AtomicInteger()
    val modeChanges = AtomicInteger()
    val spaces = AtomicInteger()
    val boundary = AtomicInteger()
    private val workerEvents = AtomicInteger()
    private val workerOrigins = Array(ChineseMixedInputEvent.Origin.entries.size) { AtomicInteger() }
    private val workerLiteral = AtomicInteger()
    private val workerEditorMiss = AtomicInteger()
    private val editorEpoch = AtomicLong()
    private val processorEpoch = java.util.WeakHashMap<Any, Long>()
    private val loading = AtomicBoolean()
    private val attempted = AtomicBoolean()
    private val routes = HashSet<Method>()
    private val support = HashSet<Method>()
    private val activeKey = ThreadLocal<Char>()
    private val nativeBoundary = ThreadLocal<Boolean>()
    private val updating = ThreadLocal<Boolean>()
    @Volatile private var stopped = false
    @Volatile private var service = WeakReference<InputMethodService>(null)
    @Volatile private var runtime: Runtime? = null

    private class Runtime(owner: Any, val method: Method, val editor: EditorInfo, val variant: Any) {
        val owner = WeakReference(owner)
        var modified = false
        var variation = InputType.TYPE_TEXT_VARIATION_URI
    }

    fun isLoading(): Boolean = loading.get()

    private fun count(counter: AtomicInteger, stage: String) {
        val n = counter.incrementAndGet()
        if (n == 1 || n % 50 == 0) log("mixed input $stage count=$n")
    }

    private fun enabled(): Boolean = !stopped && policy().mixedInput

    // The native editor can be recreated during language/layout switches.
    // Only a matching live runtime is eligible for a temporary decoder swap.
    private fun liveRuntime(owner: Any?, info: EditorInfo?): Runtime? =
        runtime?.takeIf { state ->
            owner != null && info != null && state.owner.get() === owner &&
                sameEditor(state.editor, info)
        }

    fun installGeneric(loader: ClassLoader) {
        runCatching {
            val ime = loader.loadClass("com.android.inputmethod.latin.LatinIME")
            fun lifecycle(name: String, vararg params: Class<*>) =
                generateSequence(ime as Class<*>) { it.superclass }.mapNotNull {
                    runCatching { it.getDeclaredMethod(name, *params) }.getOrNull()
                }.first()
            module.hook(lifecycle("onStartInput", EditorInfo::class.java, Boolean::class.javaPrimitiveType!!))
                .intercept { chain ->
                    restoreRuntime()
                    runtime = null
                    editorEpoch.incrementAndGet()
                    (chain.thisObject as? InputMethodService)?.let { service = WeakReference(it) }
                    chain.proceed()
                }
            module.hook(lifecycle("onFinishInput")).intercept { chain ->
                restoreRuntime()
                runtime = null
                editorEpoch.incrementAndGet()
                chain.proceed()
            }
            module.hook(lifecycle("onCreate")).intercept { chain ->
                val result = chain.proceed()
                (chain.thisObject as? InputMethodService)?.let { service = WeakReference(it) }
                result
            }
        }.onFailure { log("mixed input lifecycle capture unavailable") }
        // Independent routes: an absent Chinese route must not prevent Latin registration.
        OWNERS.forEach { name ->
            runCatching {
                val owner = loader.loadClass(name)
                val entry = owner.declaredMethods.single { it.name == "p" && isRoute(it) }
                register(entry, false)
            }.onFailure { log("mixed input generic route unavailable: ${name.substringAfterLast('.')}") }
        }
        runCatching { installRuntime(loader.loadClass(LATIN), false) }
            .onFailure { log("mixed input native runtime context unavailable") }
        runCatching { installBoundary(loader.loadClass(LATIN), loader.loadClass("ajcb")) }
            .onFailure { log("mixed input native boundary unavailable") }
        runCatching { installSpace(loader.loadClass(SPACE)) }
            .onFailure { log("mixed input native auto-space unavailable") }
    }

    @Synchronized fun startDynamic(app: Application) {
        if (stopped || !attempted.compareAndSet(false, true)) return
        loading.set(true)
        Thread({
            try {
                if (!loadDexKit(app)) return@Thread
                val hits = linkedSetOf<Method>()
                val contextHits = linkedSetOf<Method>()
                val spaceHits = linkedSetOf<Method>()
                val owners = OWNERS.mapNotNull { runCatching { app.classLoader.loadClass(it) }.getOrNull() }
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
                                            .getOrNull()?.takeIf { it.declaringClass == owner && isRoute(it) && overridesRoute(it) }
                                            ?.let { hits.add(it) }
                                    }
                                }
                                bridge.findMethod { matcher {
                                    declaredClass(LATIN)
                                    paramCount(2)
                                    returnType("void")
                                } }.forEach { hit ->
                                    runCatching { hit.toDexMethod().getMethodInstance(app.classLoader) }
                                        .getOrNull()?.takeIf(::runtimeSchema)?.let { contextHits.add(it) }
                                }
                                bridge.findMethod { matcher {
                                    declaredClass(SPACE)
                                    paramCount(1)
                                    returnType("boolean")
                                    usingStrings(" ")
                                } }.forEach { hit ->
                                    runCatching { hit.toDexMethod().getMethodInstance(app.classLoader) }
                                        .getOrNull()?.takeIf { spaceSchema(it) != null }?.let { spaceHits.add(it) }
                                }
                            }
                        }
                    }
                owners.forEach { owner ->
                    val candidates = hits.filter { it.declaringClass == owner }
                    if (candidates.size == 1) register(candidates.single(), true)
                    else log("mixed input DexKit route ambiguous or absent: ${owner.simpleName}")
                }
                if (contextHits.size == 1) installRuntimeMethod(contextHits.single(), true)
                else log("mixed input DexKit runtime context ambiguous or absent")
                if (spaceHits.size == 1) installSpaceMethod(spaceHits.single(), true)
                else log("mixed input DexKit auto-space route ambiguous or absent")
            } catch (_: Throwable) {
                log("mixed input dynamic discovery unavailable")
            } finally { loading.set(false) }
        }, "YClipboard-MixedInputDiscovery").start()
    }

    private fun isRoute(method: Method): Boolean = method.parameterCount == 1 &&
        method.returnType == Boolean::class.javaPrimitiveType && keySchema(method.parameterTypes.single())

    // LatinIme also contains private boolean helpers with the same signature.
    // Only the AbstractIme override is an upstream event route.
    private fun overridesRoute(method: Method): Boolean = runCatching {
        val base = generateSequence<Class<*>>(method.declaringClass.superclass) { it.superclass }
            .first { it.name == ABSTRACT }
        base.declaredMethods.any { it.name == method.name && isRoute(it) &&
            it.parameterTypes.contentEquals(method.parameterTypes) }
    }.getOrDefault(false)

    private fun keySchema(key: Class<*>): Boolean = runCatching {
        val data = key.getDeclaredField("b").type.componentType ?: return@runCatching false
        data.getDeclaredField("d").type == Int::class.javaPrimitiveType &&
            data.getDeclaredField("f").type == Any::class.java &&
            key.declaredMethods.any { it.parameterCount == 0 && it.returnType == data } &&
            key.declaredMethods.any { it.parameterCount == 0 && it.returnType == Int::class.javaPrimitiveType }
    }.getOrDefault(false)

    private fun runtimeSchema(method: Method): Boolean = method.declaringClass.name == LATIN &&
        method.returnType == Void.TYPE && method.parameterCount == 2 &&
        method.parameterTypes[0] == EditorInfo::class.java && method.parameterTypes[1].isEnum &&
        method.declaringClass.declaredMethods.any {
            it.parameterTypes.contentEquals(method.parameterTypes) && !it.returnType.isPrimitive
        }

    private fun installRuntime(owner: Class<*>, dex: Boolean) {
        installRuntimeMethod(owner.declaredMethods.single { it.name == "ae" && runtimeSchema(it) }, dex)
    }

    @Synchronized private fun installRuntimeMethod(method: Method, dex: Boolean) {
        if (stopped || !runtimeSchema(method)) return
        if (method in support) { if (dex) dynamic.set(true); return }
        method.isAccessible = true
        module.hook(method).intercept { chain ->
            val result = chain.proceed()
            if (!stopped && updating.get() != true) {
                val owner = chain.thisObject
                val info = chain.args.getOrNull(0) as? EditorInfo
                val variant = chain.args.getOrNull(1)
                if (owner != null && info != null && variant != null) runtime = Runtime(owner, method, info, variant)
            }
            result
        }
        support.add(method)
        if (dex) dynamic.set(true)
        log("mixed input native decoder runtime registered")
    }

    /** Parcel creates an independent descriptor: never mutate the application's EditorInfo. */
    private fun copyStructured(info: EditorInfo, variation: Int): EditorInfo {
        val parcel = Parcel.obtain()
        try {
            info.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            return EditorInfo.CREATOR.createFromParcel(parcel).apply { inputType = MixedInputRules.structuredType(inputType, variation) }
        } finally { parcel.recycle() }
    }

    private fun sameEditor(a: EditorInfo, b: EditorInfo): Boolean =
        a.packageName == b.packageName && a.fieldId == b.fieldId && a.inputType == b.inputType && a.imeOptions == b.imeOptions

    private fun applyRuntime(state: Runtime, modified: Boolean, variation: Int = InputType.TYPE_TEXT_VARIATION_URI): Boolean {
        if (state.modified == modified && (!modified || state.variation == variation)) return true
        val owner = state.owner.get() ?: return false
        updating.set(true)
        return try {
            val descriptor = if (modified) copyStructured(state.editor, variation) else state.editor
            // A reflective call can fail after changing the decoder. Mark the
            // context dirty before invoking so the caller can still restore it.
            if (modified) state.modified = true
            state.method.invoke(owner, descriptor, state.variant)
            state.modified = modified
            if (modified) state.variation = variation
            count(modeChanges, "decoder runtime update")
            true
        } catch (_: Throwable) {
            count(rejected, "decoder runtime rejected")
            false
        } finally { updating.remove() }
    }

    private fun restoreRuntime() { runtime?.let { applyRuntime(it, false) } }

    private fun structuredVariation(ime: InputMethodService?, key: Char): Int? {
        ime ?: return null
        val info = ime.currentInputEditorInfo ?: return null
        if (!MixedInputRules.eligible(info.inputType, info.imeOptions)) return null
        if (MixedInputRules.nativeStructured(info.inputType)) return info.inputType and InputType.TYPE_MASK_VARIATION
        val ic = ime.currentInputConnection ?: return null
        if (!ic.getSelectedText(0).isNullOrEmpty()) return null
        val before = ic.getTextBeforeCursor(128, 0)
        return MixedInputRules.classify(info.inputType, info.imeOptions, before, key,
            info.fieldName, info.hintText)
    }

    @Synchronized private fun register(method: Method, dex: Boolean) {
        if (stopped) return
        if (method in routes) { if (dex) dynamic.set(true); return }
        runCatching {
            require(isRoute(method) && overridesRoute(method))
            val key = method.parameterTypes.single()
            val entries = key.getDeclaredField("b").apply { isAccessible = true }
            val data = entries.type.componentType!!
            val code = data.getDeclaredField("d").apply { isAccessible = true }
            val payload = data.getDeclaredField("f").apply { isAccessible = true }
            module.hook(method).intercept { chain ->
                if (!enabled() || activeKey.get() != null) return@intercept chain.proceed()
                count(seen, "upstream route seen")
                // This is queue acceptance, not a worker commit. Do not carry a
                // key or read editor text in the asynchronous producer.
                if (method.declaringClass.name == CHINESE) return@intercept chain.proceed()
                val literal = runCatching {
                    val items = entries.get(chain.args.firstOrNull()) as? Array<*>
                    // Gboard can attach auxiliary actions to a single physical key,
                    // especially for long-press and Chinese layouts. Inspect all entries
                    // rather than discarding the whole event when its array is not size 1.
                    // Never guess when multiple distinct literal candidates are present.
                    MixedInputRules.event(items.orEmpty().filterNotNull().map { item ->
                        MixedInputRules.key(code.getInt(item), payload.get(item))
                    })
                }.getOrNull()
                val ime = service.get()
                if (literal == null) count(unsupported, "non-literal event")
                if (ime?.currentInputEditorInfo == null) count(noEditor, "editor unavailable")
                val variation = literal?.let { runCatching { structuredVariation(ime, it) }.getOrNull() }
                val structured = variation != null
                val latin = method.declaringClass.name == LATIN
                val info = ime?.currentInputEditorInfo
                val state = if (latin) liveRuntime(chain.thisObject, info) else null
                // Native mode changes are scoped to one synchronous upstream key. No stale
                // classifier or fake editor type survives a cursor move, language switch or crash.
                if (latin && runtime?.modified == true) restoreRuntime()
                if (latin && structured && state != null && info != null &&
                    !MixedInputRules.nativeStructured(info.inputType)) {
                    applyRuntime(state, true, variation!!)
                } else if (latin && structured && state == null) {
                    count(rejected, "decoder context unavailable")
                }
                if (!structured) {
                    count(passthrough, "native passthrough")
                    return@intercept chain.proceed()
                }
                activeKey.set(literal!!)
                try {
                    val result = chain.proceed()
                    if (result == true) count(handled, "structured native event accepted")
                    else count(rejected, "structured native event declined")
                    result
                } finally {
                    activeKey.remove()
                    if (latin && runtime?.modified == true) restoreRuntime()
                }
            }
            routes.add(method)
            registered.incrementAndGet()
            if (dex) dynamic.set(true)
            log("mixed input upstream registered: ${method.declaringClass.simpleName}")
        }.onFailure { log("mixed input native schema rejected: ${method.declaringClass.simpleName}") }
    }

    @Synchronized private fun installBoundary(owner: Class<*>, classifier: Class<*>) {
        val internal = owner.declaredMethods.single { it.name == "L" && isRoute(it) }
        val check = classifier.getDeclaredMethod("c", Int::class.javaPrimitiveType!!)
        require(check.returnType == Boolean::class.javaPrimitiveType && java.lang.reflect.Modifier.isStatic(check.modifiers))
        if (internal !in support) {
            module.hook(internal).intercept { chain ->
                if (!enabled() || activeKey.get() == null) return@intercept chain.proceed()
                nativeBoundary.set(true)
                try { chain.proceed() } finally { nativeBoundary.remove() }
            }
            support.add(internal)
        }
        if (check !in support) {
            module.hook(check).intercept { chain ->
                val key = activeKey.get()
                if (enabled() && nativeBoundary.get() == true && key != null &&
                    chain.args.firstOrNull() == key.code && !key.isLetterOrDigit()) {
                    count(boundary, "native punctuation boundary bypass")
                    false
                } else chain.proceed()
            }
            support.add(check)
        }
        log("mixed input scoped punctuation classifier registered")
    }

    // The ASYNC producer wraps the press in a queue message. Its thread-local
    // scope cannot reach the worker; classify the worker's actual processor event.
    private class SpaceSchema(method: Method) {
        val flag = method.declaringClass.getDeclaredField("f").apply { isAccessible = true }
        private val event = method.parameterTypes.single()
        val kind = event.getDeclaredField("B").apply { isAccessible = true }
        val payload = event.getDeclaredField("p").apply { isAccessible = true }
        val editor = event.getDeclaredField("b").apply { isAccessible = true }
        val key = event.getDeclaredField("i").apply { isAccessible = true }
        private val action = key.type.getDeclaredField("b").type.componentType!!
        private val primary = key.type.getDeclaredMethod("g").apply { isAccessible = true }
        private val gesture = key.type.getDeclaredField("a").apply { isAccessible = true }
        private val code = action.getDeclaredField("d").apply { isAccessible = true }
        private val value = action.getDeclaredField("f").apply { isAccessible = true }
        init {
            require(method.declaringClass.name == SPACE &&
                method.returnType == Boolean::class.javaPrimitiveType &&
                flag.type == Boolean::class.javaPrimitiveType &&
                kind.type == Int::class.javaPrimitiveType &&
                editor.type == EditorInfo::class.java && payload.type == CharSequence::class.java &&
                primary.returnType == action && gesture.type.isEnum &&
                gesture.type.enumConstants.map { (it as Enum<*>).name }.containsAll(listOf("PRESS", "LONG_PRESS", "SLIDE_UP")) &&
                code.type == Int::class.javaPrimitiveType &&
                value.type == Any::class.java)
        }
        fun origin(kind: Int, message: Any): ChineseMixedInputEvent.Origin =
            ChineseMixedInputEvent.origin(kind,
                if (kind == ChineseMixedInputEvent.NATIVE_KEY)
                    key.get(message)?.let { (gesture.get(it) as? Enum<*>)?.name } else null)

        fun primaryKey(message: Any): Char? {
            val source = key.get(message) ?: return null
            val entry = primary.invoke(source) ?: return null
            return MixedInputRules.key(code.getInt(entry), value.get(entry))
        }
    }

    private fun spaceSchema(method: Method): SpaceSchema? = runCatching { SpaceSchema(method) }.getOrNull()

    private fun installSpace(owner: Class<*>) {
        val method = owner.declaredMethods.single { it.name == "cx" && spaceSchema(it) != null }
        installSpaceMethod(method, false)
    }

    @Synchronized private fun installSpaceMethod(method: Method, dex: Boolean) {
        if (stopped) return
        if (method in support) { if (dex) dynamic.set(true); return }
        val schema = spaceSchema(method) ?: return
        method.isAccessible = true
        module.hook(method).intercept { chain ->
            val instance = chain.thisObject ?: return@intercept chain.proceed()
            val message = chain.args.firstOrNull() ?: return@intercept chain.proceed()
            val chinese = generateSequence(instance.javaClass as Class<*>) { it.superclass }
                .any { it.name == CHINESE_SPACE }
            val local = if (chinese) runCatching {
                val kind = schema.kind.getInt(message)
                val epoch = editorEpoch.get()
                val ime = service.get()
                val current = ime?.currentInputEditorInfo
                if (kind == ChineseMixedInputEvent.START_EDITOR) {
                    val native = schema.editor.get(message) as? EditorInfo
                    synchronized(processorEpoch) {
                        if (native != null && current != null && !current.packageName.isNullOrBlank() && sameEditor(native, current)) {
                            processorEpoch[instance] = epoch
                        } else processorEpoch.remove(instance)
                    }
                    false
                } else if (enabled() && ChineseMixedInputEvent.supports(kind)) {
                    count(workerEvents, "Chinese worker event")
                    val origin = schema.origin(kind, message)
                    count(workerOrigins[origin.ordinal], "Chinese worker ${origin.diagnostic}")
                    val ownerEpoch = synchronized(processorEpoch) { processorEpoch[instance] }
                    if (!ChineseMixedInputEvent.sameSession(ownerEpoch, epoch) || current == null ||
                        !MixedInputRules.eligible(current.inputType, current.imeOptions)) {
                        count(workerEditorMiss, "Chinese worker editor unavailable")
                        false
                    } else {
                        val literal = ChineseMixedInputEvent.literal(kind,
                            if (kind == ChineseMixedInputEvent.NATIVE_KEY) schema.primaryKey(message) else null,
                            if (kind == ChineseMixedInputEvent.NATIVE_COMMIT) schema.payload.get(message) as? CharSequence else null)
                        if (literal == null) false else {
                            count(workerLiteral, "Chinese worker literal")
                            structuredVariation(ime, literal) != null && editorEpoch.get() == epoch &&
                                ime?.currentInputEditorInfo === current
                        }
                    }
                } else false
            }.getOrDefault(false) else enabled() && activeKey.get() != null
            if (!local || !enabled()) return@intercept chain.proceed()
            val field = schema.flag
            val previous = runCatching { field.getBoolean(instance) }.getOrNull()
            if (previous != true || !runCatching { field.setBoolean(instance, false) }.isSuccess) return@intercept chain.proceed()
            try {
                count(spaces, if (chinese) "Chinese worker auto-space scoped bypass" else "auto-space scoped bypass")
                chain.proceed()
            } finally { runCatching { field.setBoolean(instance, previous) } }
        }
        support.add(method)
        if (dex) dynamic.set(true)
        log("mixed input native auto-space processor registered")
    }

    /** Called after an independent Chinese swipe editor commit, never writes text. */
    fun recordSwipe(ime: InputMethodService?, value: String) {
        if (!enabled() || value.length != 1 || !MixedInputRules.literal(value[0])) return
        val info = (ime ?: service.get())?.currentInputEditorInfo ?: return
        if (MixedInputRules.eligible(info.inputType, info.imeOptions)) count(swipe, "swipe literal committed")
    }

    fun refresh() { if (!enabled()) restoreRuntime() }

    @Synchronized fun stop() {
        restoreRuntime()
        stopped = true
        runtime = null
        service.clear()
        editorEpoch.incrementAndGet()
        synchronized(processorEpoch) { processorEpoch.clear() }
    }
}
