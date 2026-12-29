package expo.modules.xposedclipboard.gboard

import android.app.Application
import android.content.ContextWrapper
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import io.github.libxposed.api.XposedModule
import org.luckypray.dexkit.DexKitBridge
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import kotlin.math.abs

internal object SpaceSwipeRules {
    // Use the total displacement, horizontal dominance, and elapsed time; never
    // classify a hold, an ordinary tap, or a vertical/multitouch gesture as a switch.
    fun fast(dx: Float, dy: Float, elapsed: Long, distance: Float, duration: Int): Boolean =
        elapsed in 1L..duration.toLong() && abs(dx) >= distance && abs(dx) >= abs(dy) * 1.8f

    fun target(mode: String, current: String, dx: Float): String? {
        if (current !in setOf("zh", "en") || dx == 0f) return null
        return when (mode) {
            "toggle" -> if (current == "zh") "en" else "zh"
            "reverse" -> if (dx < 0) "en" else "zh"
            "direction" -> if (dx < 0) "zh" else "en"
            else -> null
        }
    }
}

/**
 * APK 18.8.4: SoftKeyboardView.dispatchTouchEvent is upstream of
 * ScrubMoveMotionEventHandler (SPACE=62, SCRUB_MOVE=-10053). The actual key
 * comes from the native hit test, not screen coordinates. Slow gestures are
 * replayed synchronously to the original dispatcher; native down is immediate.
 * Switch the existing Gboard subtype through InputMethodService, which enters
 * Gboard's onCurrentInputMethodSubtypeChanged notification path. No fake key tap.
 */
internal class GboardSpaceSwipe(
    private val module: XposedModule,
    private val policy: () -> GboardPolicy,
    private val loadDexKit: (Application) -> Boolean,
    private val log: (String) -> Unit
) {
    private companion object {
        const val KEYBOARD = "com.google.android.libraries.inputmethod.widgets.SoftKeyboardView"
        const val KEY = "com.google.android.libraries.inputmethod.widgets.SoftKeyView"
        const val DEFINITION = "com.google.android.libraries.inputmethod.metadata.SoftKeyDef"
        const val ACTION = "com.google.android.libraries.inputmethod.metadata.ActionDef"
    }
    val registered = AtomicInteger()
    val dynamic = AtomicBoolean()
    val candidates = AtomicInteger()
    val switched = AtomicInteger()
    val confirmed = AtomicInteger()
    val nativePassed = AtomicInteger()
    val rejected = AtomicInteger()
    val sameLanguage = AtomicInteger()
    private val attempted = AtomicBoolean()
    private val loading = AtomicBoolean()
    private val handler = Handler(Looper.getMainLooper())
    private val replaying = ThreadLocal<Boolean>()
    private val activeCount = AtomicInteger()
    @Volatile private var pendingTarget: Pair<String, Long>? = null
    // Accessed only on the keyboard UI thread.
    private val active = WeakHashMap<View, Gesture>()
    private val hooked = HashSet<Method>()
    @Volatile private var stopped = false
    @Volatile private var serviceRef = WeakReference<InputMethodService>(null)

    private class Gesture(val x: Float, val y: Float, val time: Long, val pointer: Int,
                          val distance: Float, val duration: Int, val mode: String) {
        val pending = ArrayList<MotionEvent>()
        var timeout: Runnable? = null
    }

    fun installGeneric(loader: ClassLoader) {
        runCatching {
            val type = loader.loadClass(KEYBOARD)
            register(type.getDeclaredMethod("dispatchTouchEvent", MotionEvent::class.java), loader, false)
        }.onFailure { log("space swipe generic dispatch unavailable") }
        // Stable service lifecycle on the APK's actual LatinIME superclass.
        runCatching {
            val ime = loader.loadClass("com.android.inputmethod.latin.LatinIME")
            val method = generateSequence(ime as Class<*>) { it.superclass }
                .mapNotNull { runCatching { it.getDeclaredMethod("onCreate") }.getOrNull() }
                .first()
            module.hook(method).intercept { chain ->
                val result = chain.proceed()
                (chain.thisObject as? InputMethodService)?.let { serviceRef = WeakReference(it) }
                result
            }
        }.onFailure { log("space swipe service capture unavailable; context lookup retained") }
        runCatching {
            val ime = loader.loadClass("com.android.inputmethod.latin.LatinIME")
            val callback = generateSequence(ime as Class<*>) { it.superclass }.mapNotNull {
                runCatching { it.getDeclaredMethod("onCurrentInputMethodSubtypeChanged", InputMethodSubtype::class.java) }.getOrNull()
            }.first()
            module.hook(callback).intercept { chain ->
                val result = chain.proceed()
                val target = pendingTarget
                val subtype = chain.args.firstOrNull() as? InputMethodSubtype
                if (target != null && subtype != null &&
                    android.os.SystemClock.uptimeMillis() - target.second in 0L..3000L &&
                    language(subtype) == target.first) {
                    pendingTarget = null
                    confirmed.incrementAndGet()
                    log("space swipe native subtype change confirmed")
                }
                result
            }
        }.onFailure { log("space swipe confirmation callback unavailable") }
    }

    @Synchronized fun startDynamic(app: Application) {
        if (stopped || !attempted.compareAndSet(false, true)) return
        loading.set(true)
        Thread({
            try {
                if (!loadDexKit(app)) return@Thread
                val hits = linkedSetOf<Method>()
                (listOf(app.applicationInfo.sourceDir) + app.applicationInfo.splitSourceDirs.orEmpty())
                    .distinct().filter { runCatching { ZipFile(it).use { z -> z.getEntry("classes.dex") != null } }.getOrDefault(false) }
                    .forEach { path ->
                        runCatching {
                            DexKitBridge.create(path).use { bridge ->
                                bridge.findMethod { matcher {
                                    declaredClass(KEYBOARD)
                                    usingStrings("SoftKeyboardView.dispatchTouchEvent")
                                    paramCount(1)
                                    returnType("boolean")
                                } }.forEach { hit ->
                                    runCatching { hit.toDexMethod().getMethodInstance(app.classLoader) }
                                        .getOrNull()?.let { hits.add(it) }
                                }
                            }
                        }
                    }
                if (hits.size == 1) register(hits.single(), app.classLoader, true)
                else log("space swipe DexKit no unique dispatch")
            } catch (_: Throwable) {
                log("space swipe dynamic discovery unavailable")
            } finally { loading.set(false) }
        }, "SyncClipboard-SpaceSwipeDiscovery").start()
    }

    @Synchronized private fun register(method: Method, loader: ClassLoader, dex: Boolean) {
        if (stopped) return
        if (method in hooked) { if (dex) dynamic.set(true); return }
        runCatching {
            require(method.returnType == Boolean::class.javaPrimitiveType &&
                method.parameterTypes.contentEquals(arrayOf(MotionEvent::class.java)))
            val key = loader.loadClass(KEY)
            val definition = loader.loadClass(DEFINITION)
            val action = loader.loadClass(ACTION)
            val hitTest = method.declaringClass.declaredMethods.single {
                it.returnType == View::class.java &&
                    it.parameterTypes.contentEquals(arrayOf(MotionEvent::class.java, Int::class.javaPrimitiveType))
            }.apply { isAccessible = true }
            val defField = key.declaredFields.single { it.type == definition }.apply { isAccessible = true }
            val actionList = definition.getDeclaredField("g").apply { isAccessible = true }
            val typeField = action.getDeclaredField("d").apply { isAccessible = true }
            val dataField = action.getDeclaredField("e").apply { isAccessible = true }
            require(List::class.java.isAssignableFrom(actionList.type) && List::class.java.isAssignableFrom(dataField.type))
            fun isSpace(view: View, event: MotionEvent): Boolean {
                val hit = hitTest.invoke(view, event, event.actionIndex) as? View ?: return false
                if (!key.isInstance(hit) || !hit.isEnabled) return false
                val def = defField.get(hit) ?: return false
                val press = (actionList.get(def) as? List<*>)?.singleOrNull {
                    action.isInstance(it) && (typeField.get(it) as? Enum<*>)?.name == "PRESS"
                } ?: return false
                val data = (dataField.get(press) as? List<*>)?.singleOrNull() ?: return false
                return data.javaClass.getDeclaredField("d").apply { isAccessible = true }.getInt(data) == 62
            }
            method.isAccessible = true
            module.hook(method).intercept { chain ->
                val view = chain.thisObject as? View ?: return@intercept chain.proceed()
                val event = chain.args.firstOrNull() as? MotionEvent ?: return@intercept chain.proceed()
                if (stopped || replaying.get() == true || Looper.myLooper() != Looper.getMainLooper())
                    return@intercept chain.proceed()
                val old = active[view]
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    if (old != null) release(view, old, method, false)
                    // Hit-test before native DOWN mutates key state. Never consume DOWN:
                    // Gboard must still receive it for long press and cursor movement.
                    val p = policy()
                    val spaceDown = p.spaceSwipe && event.pointerCount == 1 &&
                        runCatching { isSpace(view, event) }.getOrDefault(false)
                    val result = chain.proceed()
                    if (spaceDown && result == true) {
                        runCatching {
                            candidates.incrementAndGet()
                            if (plan(view, p.spaceSwipeMode, -1f) == null) {
                                if (rejected.incrementAndGet() == 1) log("space swipe Chinese/English subtype unavailable; original gesture retained")
                                return@runCatching
                                val item = Gesture(event.x, event.y, event.eventTime, event.getPointerId(0),
                                    p.spaceSwipeDistance * view.resources.displayMetrics.density,
                                    p.spaceSwipeDuration, p.spaceSwipeMode)
                                active[view] = item
                                activeCount.incrementAndGet()
                                val timeout = Runnable {
                                    if (active[view] === item) release(view, item, method, true)
                                }
                                item.timeout = timeout
                                handler.postDelayed(timeout, (item.duration - (android.os.SystemClock.uptimeMillis() - item.time)).coerceAtLeast(0L))
                            }
                        }.onFailure { rejected.incrementAndGet() }
                    }
                    return@intercept result
                }
                if (old == null) return@intercept chain.proceed()
                if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    release(view, old, method, false)
                    return@intercept chain.proceed()
                }
                val index = event.findPointerIndex(old.pointer)
                val elapsed = event.eventTime - old.time
                if (!policy().spaceSwipe || event.pointerCount != 1 || index < 0 ||
                    elapsed > old.duration || old.pending.size >= 32 ||
                    event.actionMasked !in setOf(MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP)) {
                    release(view, old, method, true)
                    return@intercept chain.proceed()
                }
                val dx = event.getX(index) - old.x
                val dy = event.getY(index) - old.y
                if (abs(dy) > old.distance / 2 && abs(dy) * 1.8f > abs(dx)) {
                    release(view, old, method, true)
                    return@intercept chain.proceed()
                }
                if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                    old.pending.add(MotionEvent.obtain(event))
                    return@intercept true
                }
                val next = if (SpaceSwipeRules.fast(dx, dy, elapsed, old.distance, old.duration))
                    runCatching { plan(view, old.mode, dx) }.getOrNull() else null
                if (next == null) {
                    release(view, old, method, true)
                    return@intercept chain.proceed()
                }
                release(view, old, method, false)
                // Cancel the original DOWN before invoking the language action:
                // none of the buffered cursor-move events were delivered.
                val cancel = MotionEvent.obtain(event)
                try { cancel.action = MotionEvent.ACTION_CANCEL; chain.proceed(arrayOf<Any?>(cancel)) }
                finally { cancel.recycle() }
                runCatching {
                    if (next.alreadySelected) sameLanguage.incrementAndGet()
                    else {
                        pendingTarget = language(next.subtype) to android.os.SystemClock.uptimeMillis()
                        next.service.switchInputMethod(next.imeId, next.subtype)
                        val n = switched.incrementAndGet()
                        if (n == 1 || n % 50 == 0) log("space swipe language switch dispatched count=$n")
                    }
                }.onFailure { pendingTarget = null; rejected.incrementAndGet(); log("space swipe language switch rejected") }
                true
            }
            hooked.add(method)
            registered.incrementAndGet()
            if (dex) dynamic.set(true)
            log("space swipe dispatch registered")
        }.onFailure { rejected.incrementAndGet(); log("space swipe dispatch schema unavailable") }
    }

    private fun release(view: View, item: Gesture, method: Method, replay: Boolean) {
        if (active.remove(view) === item) activeCount.decrementAndGet()
        item.timeout?.let(handler::removeCallbacks)
        replaying.set(true)
        try {
            if (replay && view.isAttachedToWindow) {
                nativePassed.incrementAndGet()
                for (event in item.pending) {
                    runCatching { method.invoke(view, event) }.onFailure { rejected.incrementAndGet() }
                }
            }
        } finally {
            replaying.remove()
            item.pending.forEach(MotionEvent::recycle)
            item.pending.clear()
        }
    }

    private data class Plan(val service: InputMethodService, val imeId: String,
                            val subtype: InputMethodSubtype, val alreadySelected: Boolean)
    @Suppress("DEPRECATION")
    private fun plan(view: View, mode: String, dx: Float): Plan? {
        val service = generateSequence(view.context) { (it as? ContextWrapper)?.baseContext?.takeIf { base -> base !== it } }
            .take(12).filterIsInstance<InputMethodService>().firstOrNull()
            ?: serviceRef.get() ?: return null
        if (service.packageName != GboardPolicy.PACKAGE) return null
        val manager = service.getSystemService(InputMethodManager::class.java) ?: return null
        val ime = manager.enabledInputMethodList.singleOrNull { it.packageName == GboardPolicy.PACKAGE } ?: return null
        val subtypes = manager.getEnabledInputMethodSubtypeList(ime, true)
            .filter { it.mode.equals("keyboard", ignoreCase = true) && !it.isAuxiliary }
        // Some Gboard builds return a null/stale current subtype while the
        // service already has the active subtype. Never guess between layouts.
        val current = manager.currentInputMethodSubtype ?: return null
        val lang = language(current)
        val target = SpaceSwipeRules.target(mode, lang, dx) ?: return null
        // Only require the target subtype. Requiring both languages in the
        // enabled list rejects valid transitions on some Gboard configurations.
        val subtype = if (target == lang) current else
            subtypes.firstOrNull { language(it) == target } ?: return null
        return Plan(service, ime.id, subtype, target == lang)
    }

    @Suppress("DEPRECATION")
    private fun language(value: InputMethodSubtype): String =
        java.util.Locale.forLanguageTag(value.languageTag.ifBlank { value.locale.replace('_', '-') }).language

    fun isLoading(): Boolean = loading.get()
    fun canStop(): Boolean = activeCount.get() == 0
    @Synchronized fun stop() { stopped = true; pendingTarget = null; serviceRef.clear() }
}
