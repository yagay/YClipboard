package expo.modules.shizukuclipboard.gboard

import android.app.Application
import android.content.ContextWrapper
import android.inputmethodservice.InputMethodService
import android.view.View
import android.view.MotionEvent
import android.os.SystemClock
import android.os.Handler
import android.os.Looper
import kotlin.math.abs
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

    fun isEnter(press: List<Key>): Boolean = press.size == 1 && press[0].let {
        it.code == 66 || it.data?.toString() == "\\n"
    }

    fun isEmoji(key: Key): Boolean = key.code == OPEN_EXTENSION &&
        (key.data == EXTENSION || (key.data as? Class<*>)?.name == EXTENSION ||
            (key.data as? CharSequence)?.toString() == EXTENSION)

    fun retained(press: List<Key>, longPress: List<Key>, labels: Int, icons: Int): List<Int>? {
        if (!isComma(press) && !isEnter(press)) return null
        if ((labels != 0 && labels != longPress.size) || icons != longPress.size) return null
        val kept = longPress.indices.filterNot {
            isEmoji(longPress[it])
        }
        return kept.takeIf { it.size != longPress.size }
    }
}

/** Native text only: never turn a keyboard command, accented letter, emoji
 * extension, or multi-character macro into a symbol swipe. */
internal object GboardSymbolSwipeRules {
    const val PLAIN_TEXT = -10009
    fun symbol(code: Int, payload: Any?): Boolean {
        val value = payload as? CharSequence ?: return false
        val string = value.toString()
        if (string.isEmpty() || Character.codePointCount(string, 0, string.length) != 1) return false
        val cp = Character.codePointAt(string, 0)
        if (code != PLAIN_TEXT && code !in 7..16 && code !in setOf(55, 56, 68, 69, 70, 71, 72, 73, 74, 75, 76, 77, 81, 18)) return false
        return Character.isDigit(cp) || (cp in 0x00a0..0x00ff && Character.getType(cp) == Character.OTHER_SYMBOL.toInt()) || Character.getType(cp) in setOf(
            Character.CONNECTOR_PUNCTUATION.toInt(), Character.DASH_PUNCTUATION.toInt(),
            Character.START_PUNCTUATION.toInt(), Character.END_PUNCTUATION.toInt(),
            Character.INITIAL_QUOTE_PUNCTUATION.toInt(), Character.FINAL_QUOTE_PUNCTUATION.toInt(),
            Character.OTHER_PUNCTUATION.toInt(), Character.MATH_SYMBOL.toInt(),
            Character.CURRENCY_SYMBOL.toInt(), Character.MODIFIER_SYMBOL.toInt()
        )
    }
    fun select(values: List<GboardCommaEmojiRules.Key>): Int =
        values.indexOfFirst { symbol(it.code, it.data) }
    // Native directional actions may already be present on Chinese layouts.
    // Only a single non-command symbol is safe to dispatch without a popup.
    fun singleSymbol(values: List<GboardCommaEmojiRules.Key>): Boolean =
        values.size == 1 && symbol(values[0].code, values[0].data)

    fun fast(dx: Float, dy: Float, elapsed: Long, distance: Float, duration: Int): Boolean =
        elapsed in 0L..duration.toLong() && -dy >= distance && -dy >= abs(dx) * 1.5f
}

internal class GboardCommaEmoji(
    private val module: XposedModule,
    private val policy: () -> GboardPolicy,
    private val loadDexKit: (Application) -> Boolean,
    private val log: (String) -> Unit,
    private val mixedInputSwipe: (InputMethodService?, String) -> Unit = { _, _ -> }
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
    val symbolRegistered = AtomicInteger()
    val symbolDynamic = AtomicBoolean()
    val symbolCandidates = AtomicInteger()
    val symbolBound = AtomicInteger()
    val symbolDispatched = AtomicInteger()
    val symbolRejected = AtomicInteger()
    val symbolGated = AtomicInteger()
    val symbolTouchDown = AtomicInteger()
    val symbolTouchUp = AtomicInteger()
    val symbolTouchCandidates = AtomicInteger()
    val symbolDirect = AtomicInteger()
    val symbolTouchRejected = AtomicInteger()
    val symbolTouchRegistered = AtomicInteger()
    private val directDispatch = ThreadLocal<Boolean>()
    private data class TouchStart(val view: View, val model: Any, val action: Any, val stamp: Long,
                                  val x: Float, val y: Float, val time: Long, val pointer: Int, var disqualified: Boolean = false)
    private val touchStarts = WeakHashMap<Any, TouchStart>()
    private data class ChineseTouch(val controller: Any, val initial: TouchStart, val dispatch: Method,
                                    val modelField: java.lang.reflect.Field, val cleanup: Method,
                                    val pending: MutableList<MotionEvent> = ArrayList(), var timeout: Runnable? = null)
    // Confined to the keyboard UI thread; pending MotionEvents are owned copies.
    private val chineseTouches = WeakHashMap<View, ChineseTouch>()
    private val chineseReplay = ThreadLocal<Boolean>()
    private data class KeyboardDown(val view: View, val x: Float, val y: Float, val time: Long, val pointer: Int)
    private val chineseFrame = ThreadLocal<KeyboardDown>()
    private val uiHandler = Handler(Looper.getMainLooper())
    private val chineseDispatched = AtomicInteger()
    private val chineseCommitted = AtomicInteger()
    private val chineseCommitUnavailable = AtomicInteger()
    private val chineseCandidates = AtomicInteger()
    @Volatile private var chineseReady = false
    @Volatile private var touchReady = false
    private data class Bound(val original: Any, val effective: Any, val stamp: Long, val symbol: Any?)
    private data class Start(val view: View, val x: Float, val y: Float, val time: Long)
    private val starts = WeakHashMap<Any, Start>()
    @Volatile private var motionReady = false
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
            runCatching {
                val controller = loader.loadClass("agzc")
                registerSymbolMotion(controller, key, action, view, gesture, false)
                registerSymbolTouch(loader.loadClass("agyt"), controller, key, action, view, false)
                val keyboard = loader.loadClass("com.google.android.libraries.inputmethod.widgets.SoftKeyboardView")
                registerChineseTouch(keyboard.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java), false)
            }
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
                                    usingStrings("TouchActionBundle.updateTargetView")
                                    paramCount(2)
                                } }.forEach { hit ->
                                    runCatching {
                                        val owner = hit.toDexMethod().getMethodInstance(app.classLoader).declaringClass
                                        val key = app.classLoader.loadClass(SOFT_KEY)
                                        val action = app.classLoader.loadClass(ACTION)
                                        val view = app.classLoader.loadClass(KEY_VIEW)
                                        val gesture = key.declaredMethods.first {
                                            it.returnType == action && it.parameterCount == 1 && it.parameterTypes[0].isEnum
                                        }.parameterTypes[0]
                                        registerSymbolMotion(owner, key, action, view, gesture, true)
                                    }
                                }
                                bridge.findMethod { matcher {
                                    usingStrings("TouchActionBundle.handleActionUp")
                                    paramCount(3)
                                } }.forEach { hit ->
                                    runCatching {
                                        val method = hit.toDexMethod().getMethodInstance(app.classLoader)
                                        val controller = method.parameterTypes.first()
                                        val key = app.classLoader.loadClass(SOFT_KEY)
                                        val action = app.classLoader.loadClass(ACTION)
                                        val view = app.classLoader.loadClass(KEY_VIEW)
                                        registerSymbolTouch(method.declaringClass, controller, key, action, view, true)
                                    }
                                }
                                bridge.findMethod { matcher {
                                    declaredClass("com.google.android.libraries.inputmethod.widgets.SoftKeyboardView")
                                    usingStrings("SoftKeyboardView.dispatchTouchEvent")
                                    paramCount(1)
                                    returnType("boolean")
                                } }.forEach { hit ->
                                    runCatching { registerChineseTouch(hit.toDexMethod().getMethodInstance(app.classLoader), true) }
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
                    if (original == null) {
                        synchronized(bound) { bound.remove(view) }
                        incoming
                    } else {
                        val comma = schema.isComma(original)
                        val emoji = (comma || schema.isEnter(original)) && schema.hasEmoji(original)
                        if (comma) commaSeen.incrementAndGet()
                        if (emoji) emojiSeen.incrementAndGet()
                        val symbolCandidate = runCatching { schema.symbolIndex(original) >= 0 }.getOrElse {
                            if (policy().symbolSwipe) symbolRejected.incrementAndGet()
                            false
                        }
                        if (symbolCandidate) symbolCandidates.incrementAndGet()
                        if (!symbolCandidate && !((comma || schema.isEnter(original)) && emoji)) {
                            synchronized(bound) { bound.remove(view) }
                            incoming
                        } else {
                            var replacement = original
                            if ((comma || schema.isEnter(original)) && emoji) {
                                candidates.incrementAndGet()
                                if (policy().hideCommaEmoji) {
                                    replacement = schema.filterModel(original)
                                    if (replacement !== original) {
                                        boundFiltered.incrementAndGet()
                                        filtered.incrementAndGet()
                                    }
                                }
                            }
                            var synthetic: Any? = null
                            if (symbolCandidate && policy().symbolSwipe && (motionReady || touchReady)) {
                                try {
                                    val added = schema.addSymbol(replacement)
                                    if (added != null) {
                                        replacement = added.first
                                        synthetic = added.second
                                        symbolBound.incrementAndGet()
                                    }
                                } catch (_: Throwable) { symbolRejected.incrementAndGet() }
                            }
                            synchronized(bound) { bound[view] = Bound(original, replacement, stamp, synthetic) }
                            replacement
                        }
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

    /** 18.8.4 TouchActionBundle controller: D binds the target and down position,
     * i selects the native directional gesture, s actually emits the native ActionDef.
     * Only gate our synthesized actions; pre-existing SLIDE_UP stays untouched. */
    @Synchronized private fun registerSymbolMotion(owner: Class<*>, key: Class<*>, action: Class<*>,
                                                    viewType: Class<*>, gesture: Class<*>, dex: Boolean) {
        if (stopped) return
        runCatching {
            val start = owner.declaredMethods.single {
                it.returnType == Void.TYPE && it.parameterTypes.contentEquals(arrayOf(viewType,
                    Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, Long::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType))
            }
            val direction = owner.declaredMethods.single {
                it.returnType == gesture && it.parameterTypes.contentEquals(arrayOf(Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType, gesture))
            }
            val dispatch = owner.declaredMethods.single {
                it.returnType == Void.TYPE && it.parameterTypes.contentEquals(arrayOf(action, key,
                    Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType))
            }
            val viewField = owner.declaredFields.single { it.type == viewType }.apply { isAccessible = true }
            val press = gesture.enumConstants.single { (it as Enum<*>).name == "PRESS" }
            val up = gesture.enumConstants.single { (it as Enum<*>).name == "SLIDE_UP" }
            if (start !in hooked) {
                module.hook(start).intercept { chain ->
                    val result = chain.proceed()
                    if (!stopped && policy().symbolSwipe) runCatching {
                        val controller = chain.thisObject ?: return@runCatching
                        val view = chain.args[0] as? View ?: return@runCatching
                        val x = chain.args[1] as Float
                        val y = chain.args[2] as Float
                        val time = chain.args[3] as Long
                        synchronized(starts) { starts[controller] = Start(view, x, y, time) }
                    }
                    result
                }
                hooked.add(start); symbolRegistered.incrementAndGet()
            }
            if (direction !in hooked) {
                module.hook(direction).intercept { chain ->
                    val result = chain.proceed()
                    if (stopped || result !== up) return@intercept result
                    try {
                        val controller = chain.thisObject ?: return@intercept result
                        val view = viewField.get(controller) as? View ?: return@intercept result
                        if (synchronized(bound) { bound[view]?.symbol } == null) return@intercept result
                        val down = synchronized(starts) { starts[controller] }
                        val p = policy()
                        if (touchReady && synchronized(touchStarts) { touchStarts[controller] } != null)
                            return@intercept press
                        if (!p.symbolSwipe || down == null || down.view !== view ||
                            !GboardSymbolSwipeRules.fast((chain.args[0] as Float) - down.x,
                                (chain.args[1] as Float) - down.y, SystemClock.uptimeMillis() - down.time,
                                p.symbolSwipeDistance * view.resources.displayMetrics.density, p.symbolSwipeDuration)) {
                            symbolGated.incrementAndGet()
                            press
                        } else result
                    } catch (_: Throwable) { symbolRejected.incrementAndGet(); result }
                }
                hooked.add(direction); symbolRegistered.incrementAndGet()
            }
            if (dispatch !in hooked) {
                module.hook(dispatch).intercept { chain ->
                    val matched = runCatching {
                        val view = viewField.get(chain.thisObject) as? View ?: return@runCatching false
                        val synthetic = synchronized(bound) { bound[view]?.symbol }
                        synthetic != null && synthetic === chain.args.firstOrNull()
                    }.getOrDefault(false)
                    val result = chain.proceed()
                    if (matched && !stopped && directDispatch.get() != true) {
                        val count = symbolDispatched.incrementAndGet()
                        if (count == 1 || count % 50 == 0) log("symbol swipe native dispatch count=$count")
                    }
                    result
                }
                hooked.add(dispatch); symbolRegistered.incrementAndGet()
            }
            val wasReady = motionReady
            motionReady = true
            if (dex) symbolDynamic.set(true)
            if (!wasReady && policy().symbolSwipe) android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (!stopped) refreshBound()
            }
        }.onFailure { symbolRejected.incrementAndGet(); log("symbol swipe motion schema unavailable") }
    }

    /**
     * APK 18.8.4: agyt.c(MotionEvent,boolean) returns the actual controller after
     * hit testing; agyt.s(agzc,MotionEvent,int) is TouchActionBundle.handleActionUp.
     * Stock directional recognition can return PRESS for every synthetic action
     * despite the model being bound. Observe physical down/up at this native
     * boundary and dispatch the selected native ActionDef exactly once, through
     * agzc.s, then execute the same controller cleanup C as the original up.
     */
    @Synchronized private fun registerSymbolTouch(bundle: Class<*>, controller: Class<*>, key: Class<*>,
                                                   action: Class<*>, viewType: Class<*>, dex: Boolean) {
        if (stopped) return
        runCatching {
            val down = bundle.declaredMethods.single {
                it.returnType == controller &&
                    it.parameterTypes.contentEquals(arrayOf(MotionEvent::class.java, Boolean::class.javaPrimitiveType))
            }
            val up = bundle.declaredMethods.single {
                Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                    it.parameterTypes.contentEquals(arrayOf(controller, MotionEvent::class.java, Int::class.javaPrimitiveType))
            }
            val dispatch = controller.declaredMethods.single {
                it.returnType == Void.TYPE && it.parameterTypes.contentEquals(arrayOf(action, key,
                    Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType))
            }.apply { isAccessible = true }
            // Verified C(J,I) at the end of actual handleActionUp. t(J,I) is
            // a different action method; do not select by parameter types alone.
            val cleanup = controller.getDeclaredMethod("C", Long::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .apply { isAccessible = true }
            require(cleanup.returnType == Void.TYPE)
            val viewField = controller.declaredFields.single { it.type == viewType }.apply { isAccessible = true }
            val modelField = viewType.declaredFields.single { it.type == key }.apply { isAccessible = true }
            val actionFields = action.getDeclaredField("f").apply { isAccessible = true }
            val gesture = key.declaredMethods.first {
                it.returnType == action && it.parameterCount == 1 && it.parameterTypes[0].isEnum
            }.parameterTypes[0]
            val schema = Schema(key, action, gesture)
            val chineseContext = runCatching {
                val context = bundle.getDeclaredField("d").apply { isAccessible = true }
                val ime = context.type.declaredMethods.single {
                    it.parameterCount == 0 && it.returnType.name == "com.google.android.libraries.inputmethod.metadata.ImeDef"
                }.apply { isAccessible = true }
                val language = ime.returnType.getDeclaredField("f").apply { isAccessible = true }
                val keyboard = bundle.declaredFields.single {
                    it.type.name == "com.google.android.libraries.inputmethod.widgets.SoftKeyboardView"
                }.apply { isAccessible = true }
                val lookup: (Any) -> View? = { receiver ->
                    val lang = language.get(ime.invoke(context.get(receiver))) as? String
                    if (lang == "zh" || lang?.startsWith("zh-") == true || lang?.startsWith("zh_") == true)
                        keyboard.get(receiver) as? View else null
                }
                lookup
            }.getOrNull()
            if (down !in hooked) {
                module.hook(down).intercept { chain ->
                    val result = chain.proceed()
                    if (!stopped && policy().symbolSwipe && result != null) runCatching {
                        synchronized(touchStarts) { touchStarts.remove(result) }
                        val event = chain.args.firstOrNull() as? MotionEvent ?: return@runCatching
                        if (event.actionMasked != MotionEvent.ACTION_DOWN || event.pointerCount != 1) return@runCatching
                        symbolTouchDown.incrementAndGet()
                        val view = viewField.get(result) as? View ?: return@runCatching
                        val actual = modelField.get(view) ?: return@runCatching
                        val item = synchronized(bound) { bound[view] }
                        // Prefer the exact bound action; if the binder has not
                        // run, derive it from the actual live native definition.
                        val synthetic = if (item != null && item.effective === actual) item.symbol else null
                        val keyboard = if (chineseReady && Looper.myLooper() == Looper.getMainLooper())
                            chain.thisObject?.let { receiver -> runCatching { chineseContext?.invoke(receiver) }.getOrNull() }
                        else null
                        val frame = chineseFrame.get()?.takeIf { it.view === keyboard }
                        val candidate = if (frame != null)
                            schema.nativeDirectional(if (item != null && item.effective === actual) item.original else actual) ?: synthetic ?: schema.addSymbol(actual)?.second
                        else synthetic ?: schema.addSymbol(actual)?.second
                        if (candidate == null) return@runCatching
                        // PRESS that commits on DOWN cannot be intercepted at UP.
                        val pressAction = schema.press(actual) ?: return@runCatching
                        if (actionFields.getBoolean(pressAction)) return@runCatching
                        val stamp = if (item != null && item.effective === actual) item.stamp else
                            viewType.getDeclaredField("f").apply { isAccessible = true }.getLong(view)
                        val initial = TouchStart(view, actual, candidate, stamp,
                            event.x, event.y, event.eventTime, event.getPointerId(0))
                        // Chinese Pinyin gesture handler can consume MOVE before the
                        // TouchActionBundle sees UP. Reserve only eligible symbol gestures.
                        if (keyboard != null && frame != null) {
                            val nativeMethod = chineseDispatchMethod
                            if (nativeMethod != null) {
                                chineseTouches[keyboard]?.let { releaseChinese(keyboard, it, nativeMethod, true) }
                                val gestureStart = ChineseTouch(result, initial.copy(x = frame.x, y = frame.y,
                                    time = frame.time, pointer = frame.pointer), dispatch, modelField, cleanup)
                                chineseTouches[keyboard] = gestureStart
                                val timeout = Runnable {
                                    if (chineseTouches[keyboard] === gestureStart)
                                        releaseChinese(keyboard, gestureStart, nativeMethod, true)
                                }
                                gestureStart.timeout = timeout
                                uiHandler.postDelayed(timeout, (policy().symbolSwipeDuration -
                                    (SystemClock.uptimeMillis() - initial.time)).coerceAtLeast(0L))
                                val n = chineseCandidates.incrementAndGet()
                                if (n == 1 || n % 50 == 0) log("symbol swipe Chinese native candidate count=$n")
                            }
                        }
                        synchronized(touchStarts) { touchStarts[result] = initial }
                        symbolTouchCandidates.incrementAndGet()
                    }.onFailure { symbolTouchRejected.incrementAndGet() }
                    result
                }
                hooked.add(down); symbolTouchRegistered.incrementAndGet()
            }
            if (up !in hooked) {
                module.hook(up).intercept { chain ->
                    if (stopped) return@intercept chain.proceed()
                    val target = chain.args.getOrNull(0) ?: return@intercept chain.proceed()
                    val event = chain.args.getOrNull(1) as? MotionEvent ?: return@intercept chain.proceed()
                    if (policy().symbolSwipe && event.actionMasked == MotionEvent.ACTION_UP) symbolTouchUp.incrementAndGet()
                    val initial = synchronized(touchStarts) { touchStarts[target] }
                        ?: return@intercept chain.proceed()
                    fun passthrough(): Any? = try { chain.proceed() }
                        finally { synchronized(touchStarts) { touchStarts.remove(target) } }
                    val p = policy()
                    val index = event.findPointerIndex(initial.pointer)
                    if (!p.symbolSwipe || initial.disqualified || index < 0 || event.actionMasked != MotionEvent.ACTION_UP ||
                        event.pointerCount != 1 || !initial.view.isAttachedToWindow ||
                        !GboardSymbolSwipeRules.fast(event.getX(index) - initial.x,
                            event.getY(index) - initial.y, event.eventTime - initial.time,
                            p.symbolSwipeDistance * initial.view.resources.displayMetrics.density, p.symbolSwipeDuration)) {
                        symbolGated.incrementAndGet()
                        return@intercept passthrough()
                    }
                    val stillBound = runCatching {
                        modelField.get(initial.view) === initial.model
                    }.getOrDefault(false)
                    if (!stillBound) {
                        symbolTouchRejected.incrementAndGet()
                        return@intercept passthrough()
                    }
                    // Never replay native UP as well: that would type the base
                    // letter a second time. Cleanup always runs after dispatch.
                    directDispatch.set(true)
                    try {
                        dispatch.invoke(target, initial.action, initial.model, initial.stamp,
                            false, event.eventTime, event.deviceId)
                        symbolDirect.incrementAndGet()
                        val n = symbolDispatched.incrementAndGet()
                        if (n == 1 || n % 50 == 0) log("symbol swipe direct native action count=$n")
                    } catch (_: Throwable) {
                        symbolTouchRejected.incrementAndGet()
                        log("symbol swipe direct native dispatch rejected")
                    } finally {
                        synchronized(touchStarts) { touchStarts.remove(target) }
                        directDispatch.remove()
                        runCatching { cleanup.invoke(target, event.eventTime, event.deviceId) }
                            .onFailure { symbolTouchRejected.incrementAndGet() }
                    }
                    null
                }
                hooked.add(up); symbolTouchRegistered.incrementAndGet()
            }
            // Optional APK 18.8.4 move handler: reject a gesture that has
            // wandered sideways even if it ends vertically above the start.
            runCatching {
                val move = bundle.getDeclaredMethod("h", MotionEvent::class.java)
                require(move.returnType == Void.TYPE)
                if (move !in hooked) {
                    module.hook(move).intercept { chain ->
                        val event = chain.args.firstOrNull() as? MotionEvent
                        if (event != null && !stopped) synchronized(touchStarts) {
                            touchStarts.values.forEach { initial ->
                                val i = event.findPointerIndex(initial.pointer)
                                if (i < 0 || event.pointerCount != 1) initial.disqualified = true
                                else {
                                    val dx = abs(event.getX(i) - initial.x)
                                    val dy = abs(event.getY(i) - initial.y)
                                    val distance = policy().symbolSwipeDistance * initial.view.resources.displayMetrics.density
                                    if (dx >= distance && dx * 1.5f > dy) initial.disqualified = true
                                }
                            }
                        }
                        chain.proceed()
                    }
                    hooked.add(move); symbolTouchRegistered.incrementAndGet()
                }
            }
            val first = !touchReady
            touchReady = true
            if (dex) symbolDynamic.set(true)
            if (first && policy().symbolSwipe) android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (!stopped) refreshBound()
            }
            log("symbol swipe native touch down/up registered")
        }.onFailure { symbolTouchRejected.incrementAndGet(); log("symbol swipe native touch schema unavailable") }
    }

    @Volatile private var chineseDispatchMethod: Method? = null

    @Synchronized private fun registerChineseTouch(method: Method, dex: Boolean) {
        if (stopped) return
        if (method in hooked) { if (dex) symbolDynamic.set(true); return }
        runCatching {
            require(method.returnType == Boolean::class.javaPrimitiveType &&
                method.parameterTypes.contentEquals(arrayOf(MotionEvent::class.java)))
            method.isAccessible = true
            module.hook(method).intercept { chain ->
                val keyboard = chain.thisObject as? View ?: return@intercept chain.proceed()
                val event = chain.args.firstOrNull() as? MotionEvent ?: return@intercept chain.proceed()
                if (chineseReplay.get() == true || Looper.myLooper() != Looper.getMainLooper())
                    return@intercept chain.proceed()
                val old = chineseTouches[keyboard]
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    if (old != null) releaseChinese(keyboard, old, method, false)
                    if (stopped || !policy().symbolSwipe || event.pointerCount != 1)
                        return@intercept chain.proceed()
                    chineseFrame.set(KeyboardDown(keyboard, event.x, event.y, event.eventTime, event.getPointerId(0)))
                    return@intercept try { chain.proceed() } finally { chineseFrame.remove() }
                }
                if (old == null) return@intercept chain.proceed()
                val initial = old.initial
                if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    releaseChinese(keyboard, old, method, false)
                    return@intercept chain.proceed()
                }
                val p = policy()
                val i = event.findPointerIndex(initial.pointer)
                val elapsed = event.eventTime - initial.time
                if (stopped || !p.symbolSwipe || i < 0 || event.pointerCount != 1 ||
                    elapsed !in 0L..p.symbolSwipeDuration.toLong() || old.pending.size >= 32 ||
                    event.actionMasked !in setOf(MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP)) {
                    releaseChinese(keyboard, old, method, true)
                    return@intercept chain.proceed()
                }
                val dx = event.getX(i) - initial.x
                val dy = event.getY(i) - initial.y
                val distance = p.symbolSwipeDistance * initial.view.resources.displayMetrics.density
                // Hand the stream straight back to native for horizontal or down gestures.
                if (dy > distance / 2 || (abs(dx) >= distance / 2 && abs(dx) * 1.5f > -dy)) {
                    releaseChinese(keyboard, old, method, true)
                    return@intercept chain.proceed()
                }
                if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                    old.pending.add(MotionEvent.obtain(event))
                    return@intercept true
                }
                val sameModel = runCatching {
                    initial.view.isAttachedToWindow &&
                        old.modelField.get(initial.view) === initial.model
                }.getOrDefault(false)
                if (!sameModel || !GboardSymbolSwipeRules.fast(dx, dy, elapsed, distance, p.symbolSwipeDuration)) {
                    releaseChinese(keyboard, old, method, true)
                    return@intercept chain.proceed()
                }
                releaseChinese(keyboard, old, method, false)
                symbolTouchUp.incrementAndGet()
                // Chinese Pinyin can silently ignore the synthetic directional ActionDef.
                // The gesture owns the editor commit independently of mixed-input mode.
                // Finalize existing editor composition before adding the literal symbol.
                val symbol = runCatching { Schema.symbolText(initial.action) }.getOrNull()
                val ime = generateSequence(keyboard.context) { context ->
                    (context as? ContextWrapper)?.baseContext?.takeIf { it !== context }
                }.take(12).filterIsInstance<InputMethodService>().firstOrNull()
                val committed = symbol != null && runCatching {
                    val ic = ime?.currentInputConnection ?: return@runCatching false
                    ic.beginBatchEdit()
                    try {
                        ic.finishComposingText() && ic.commitText(symbol, 1)
                    } finally { runCatching { ic.endBatchEdit() } }
                }.getOrDefault(false)
                if (committed) {
                    if (symbol != null) runCatching { mixedInputSwipe(ime, symbol) }
                    val n = chineseCommitted.incrementAndGet()
                    if (n == 1 || n % 50 == 0) log("symbol swipe Chinese editor commit count=$n")
                } else {
                    val n = chineseCommitUnavailable.incrementAndGet()
                    if (n == 1 || n % 50 == 0) log("symbol swipe Chinese editor unavailable; native fallback count=$n")
                }
                directDispatch.set(true)
                try {
                    if (!committed) {
                        old.dispatch.invoke(old.controller, initial.action, initial.model, initial.stamp,
                            false, event.eventTime, event.deviceId)
                        symbolDirect.incrementAndGet()
                        symbolDispatched.incrementAndGet()
                        val n = chineseDispatched.incrementAndGet()
                        if (n == 1 || n % 50 == 0) log("symbol swipe Chinese native fallback count=$n")
                    }
                } catch (_: Throwable) {
                    symbolTouchRejected.incrementAndGet()
                    log("symbol swipe Chinese native dispatch rejected")
                } finally {
                    directDispatch.remove()
                    runCatching { old.cleanup.invoke(old.controller, event.eventTime, event.deviceId) }
                        .onFailure { symbolTouchRejected.incrementAndGet(); log("symbol swipe Chinese cleanup rejected") }
                    val cancel = MotionEvent.obtain(event)
                    try { cancel.action = MotionEvent.ACTION_CANCEL; chain.proceed(arrayOf<Any?>(cancel)) }
                    finally { cancel.recycle() }
                }
                true
            }
            chineseDispatchMethod = method
            hooked.add(method)
            chineseReady = true
            symbolTouchRegistered.incrementAndGet()
            if (dex) symbolDynamic.set(true)
            log("symbol swipe Chinese upstream dispatch registered")
        }.onFailure { log("symbol swipe Chinese upstream dispatch unavailable") }
    }

    private fun releaseChinese(keyboard: View, item: ChineseTouch, method: Method, replay: Boolean) {
        if (chineseTouches[keyboard] === item) chineseTouches.remove(keyboard)
        item.timeout?.let(uiHandler::removeCallbacks)
        synchronized(touchStarts) { touchStarts.remove(item.controller) }
        chineseReplay.set(true)
        try {
            if (replay && keyboard.isAttachedToWindow) item.pending.forEach { event ->
                runCatching { method.invoke(keyboard, event) }.onFailure { symbolTouchRejected.incrementAndGet() }
            }
        } finally {
            chineseReplay.remove()
            item.pending.forEach(MotionEvent::recycle)
            item.pending.clear()
        }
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
    @Synchronized fun stop() { stopped = true; synchronized(bound) { bound.clear() }; synchronized(starts) { starts.clear() }; synchronized(touchStarts) { touchStarts.clear() }; uiHandler.post {
        chineseDispatchMethod?.let { method -> chineseTouches.entries.toList().forEach { releaseChinese(it.key, it.value, method, true) } }
    } }

    private data class Replacement(val changed: Boolean, val value: Any?)

    /** Field/constructor layout verified in APK DEX: ActionDef.d..q, SoftKeyDef.g,
     * keyData.d/f. Verify types at registration, parallel lengths at every filtering.
     * Getter b falls back to PRESS when LONG_PRESS is absent; preserve that contract. */
    private class Schema(private val keyType: Class<*>, private val actionType: Class<*>, gesture: Class<*>) {
        companion object {
            fun symbolText(action: Any): String? = runCatching {
                val values = action.javaClass.getDeclaredField("e").apply { isAccessible = true }.get(action) as? List<*>
                val entry = values?.singleOrNull() ?: return@runCatching null
                val code = entry.javaClass.getDeclaredField("d").apply { isAccessible = true }.getInt(entry)
                val payload = entry.javaClass.getDeclaredField("f").apply { isAccessible = true }.get(entry)
                if (GboardSymbolSwipeRules.symbol(code, payload)) payload.toString() else null
            }.getOrNull()
        }
        private val slideUp = gesture.enumConstants.singleOrNull { (it as Enum<*>).name == "SLIDE_UP" }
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
        fun isEnter(key: Any): Boolean = press(key)?.let { GboardCommaEmojiRules.isEnter(keys(data(it))) } == true
        fun hasEmoji(key: Any): Boolean = actions(key).any {
            type(it) == "LONG_PRESS" && keys(data(it)).any(GboardCommaEmojiRules::isEmoji)
        }

        fun nativeDirectional(key: Any): Any? {
            val primary = press(key) ?: return null
            val value = keys(data(primary)).singleOrNull() ?: return null
            if (value.code !in 29..54 && value.code !in 7..16 &&
                (value.data as? CharSequence)?.let { it.length == 1 && Character.isLetterOrDigit(it[0]) } != true) return null
            val existing = actions(key)
            fun safe(action: Any): Boolean = GboardSymbolSwipeRules.singleSymbol(keys(data(action))) &&
                !actionFields[2].getBoolean(action) && !actionFields[3].getBoolean(action)
            // Preserve an unrelated existing upper action, even if DOWN is text.
            val up = existing.filter { type(it) == "SLIDE_UP" }
            if (up.isNotEmpty()) return up.singleOrNull()?.takeIf(::safe)
            return existing.singleOrNull { type(it) == "SLIDE_DOWN" }?.takeIf(::safe)
        }

        fun symbolIndex(key: Any): Int {
            if (slideUp == null) return -1
            val existing = actions(key)
            if (existing.any { type(it) == "SLIDE_UP" }) return -1
            val primary = press(key) ?: return -1
            val pressKey = keys(data(primary)).singleOrNull() ?: return -1
            val primaryText = (pressKey.data as? CharSequence)?.toString()
            val textual = primaryText != null && primaryText.isNotEmpty() &&
                Character.codePointCount(primaryText, 0, primaryText.length) == 1 &&
                Character.isLetterOrDigit(Character.codePointAt(primaryText, 0))
            if (!textual && !(primaryText.isNullOrEmpty() && (pressKey.code in 29..54 || pressKey.code in 7..16)))
                return -1
            val longPress = existing.singleOrNull { type(it) == "LONG_PRESS" } ?: return -1
            return GboardSymbolSwipeRules.select(keys(data(longPress)))
        }

        fun addSymbol(key: Any): Pair<Any, Any>? {
            val index = symbolIndex(key)
            if (index < 0) return null
            val longPress = actions(key).single { type(it) == "LONG_PRESS" }
            val values = data(longPress)
            val labels = actionFields[11].get(longPress) as List<*>
            val icons = actionFields[12].get(longPress) as IntArray
            require((labels.isEmpty() || labels.size == values.size) && icons.size == values.size)
            // Exact native ActionDef layout; keep the native KeyData (including
            // decode/commit intention). One item only, so no secondary popup.
            val args = actionFields.map { it.get(longPress) }.toTypedArray()
            args[0] = slideUp
            args[1] = copyList.invoke(null, listOf(values[index]))
            args[2] = false // no action on down for synthetic direction
            args[3] = false // no repeated trigger
            args[5] = false // no forced popup
            if (labels.isNotEmpty()) args[11] = copyList.invoke(null, listOf(labels[index]))
            args[12] = intArrayOf(icons[index])
            val synthetic = ctor.newInstance(*args)
            val model = keyFields.map { it.get(key) }.toTypedArray()
            model[2] = copyList.invoke(null, actions(key) + synthetic)
            return keyCtor.newInstance(*model) to synthetic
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
            if (!GboardCommaEmojiRules.isComma(pressKeys) && !GboardCommaEmojiRules.isEnter(pressKeys)) return Replacement(false, original)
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
