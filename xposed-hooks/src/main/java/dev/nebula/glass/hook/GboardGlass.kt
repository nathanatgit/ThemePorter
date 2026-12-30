package dev.nebula.glass.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.BlendModeColorFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.widget.ImageView
import dev.nebula.glass.GlassAccessibility
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlassSkin
import dev.nebula.glass.GlassStyle
import dev.nebula.glass.Looks
import dev.nebula.glass.Surface
import dev.nebula.glass.hook.Host.TAG
import dev.nebula.glass.hook.xp.IXposedHookLoadPackage
import dev.nebula.glass.hook.xp.XC_LoadPackage
import dev.nebula.glass.hook.xp.XC_MethodHook
import dev.nebula.glass.hook.xp.XposedHelpers
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * iOS 26 style Liquid Glass for Gboard (`com.google.android.inputmethod.latin`) across all three
 * keyboard modes:
 *
 *  - **Vertical (portrait) docked**: unified rounded-top glass sheet (`28 dp` default) spanning
 *    `.keyboard-base-area` seamlessly through `NavigationBarFrame` to the bottom edge.
 *  - **Horizontal (landscape) docked**: rounded-top glass sheet (`22 dp` default) matching
 *    `.keyboard-base-area` (respecting display cutouts / side padding) + `NavigationBarFrame`,
 *    plus frosted glass on `extractArea` / `fullscreenArea` when fullscreen extract UI is visible.
 *  - **Floating**: 4-corner rounded floating glass card (`24 dp` default) with drop shadow and
 *    live VSync tracking (`OnPreDrawListener`) during drag and resize.
 *
 * Live cross-window blur behind the IME uses `ViewRootImpl.createBackgroundBlurDrawable()` (native
 * SurfaceFlinger blur regions with 4 independent corner radii + Nubia saturation) layered under
 * [GlassSkin.drawPanel]. Inner opaque container backgrounds are suppressed non-destructively in
 * `View.drawBackground`, while letter keys (`.keytop*`, `.space_bar`), Material 3 pill modifiers
 * and action keys (`.background-icon*`), sub-panel chips, and key popups are drawn as translucent
 * Liquid Glass keycaps.
 *
 * Debug toggle / view-tree dump (requires `DUMP` permission):
 * `adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.GBOARDGLASS --es mode glass|stock|dump`
 */
class GboardGlass : IXposedHookLoadPackage {

    private enum class Mode { PORTRAIT, LANDSCAPE, FLOATING }

    private enum class Role {
        NONE,
        CLEAR,
        KEY_REGULAR,
        KEY_MODIFIER,
        KEY_ACTION,
        KEY_CHIP,
        EXTRACT_INPUT,
        EXTRACT_ACTION,
        POPUP,
        POPUP_HIGHLIGHT,
        MODAL_SCRIM,
    }

    private class BlurSlot {
        var root: Any? = null
        var drawable: Drawable? = null
        var broken = false
        var colorCleared = false
        var lastRadius = -1
        var lastAlpha = -1
        var lastSat = Float.NaN
        val lastCorners = FloatArray(4) { -1f }
        val lastBounds = Rect()

        fun hide() {
            val d = drawable ?: return
            if (lastAlpha != 0 || lastRadius != 0 || !lastBounds.isEmpty) {
                lastAlpha = 0
                lastRadius = 0
                lastBounds.setEmpty()
                try { XposedHelpers.callMethod(d, "setBlurRadius", 0) } catch (_: Throwable) {}
                try { d.alpha = 0 } catch (_: Throwable) {}
                try { d.setBounds(0, 0, 0, 0) } catch (_: Throwable) {}
            }
        }
    }

    private class RootState(val decor: View) {
        val sheetBlur = BlurSlot()
        val extractBlur = BlurSlot()
        var baseRef: WeakReference<View>? = null
        var navRef: WeakReference<View>? = null
        var extractRef: WeakReference<View>? = null
        var preDrawInstalled = false
        var detectedNight: Boolean? = null
        var extractNight: Boolean? = null
        var lastL = Float.NaN
        var lastT = Float.NaN
        var lastR = Float.NaN
        var lastB = Float.NaN
        var lastAlpha = -1f
        var lastMode: Mode? = null
        var lastExtL = Float.NaN
        var lastExtT = Float.NaN
        var lastExtR = Float.NaN
        var lastExtB = Float.NaN

        fun hideAll() {
            sheetBlur.hide()
            extractBlur.hide()
            lastL = Float.NaN
            lastExtL = Float.NaN
        }
    }

    private var installed = false
    private var shellEnabled = true
    private var receiverAttached = false
    private val main = Handler(Looper.getMainLooper())
    private val roots = WeakHashMap<View, RootState>()
    private val imeRootCache = WeakHashMap<View, Boolean>()
    private val stockNavColors = WeakHashMap<Window, Int>()
    private val stockElevation = WeakHashMap<View, Float>()
    private val wrapperCslField = HashMap<Class<*>, java.lang.reflect.Field?>()
    private val skin = GlassSkin()

    // Reusable scratch geometry / paints (main thread only).
    private val sheetRect = RectF()
    private val baseRect = RectF()
    private val navRect = RectF()
    private val extractRect = RectF()
    private val keyRect = RectF()
    private val innerRect = RectF()
    private val tmpRect = Rect()
    private val padRect = Rect()
    private val radii = FloatArray(8)
    private val extractRadii = FloatArray(8)
    private val outline = Outline()
    private val keyPath = Path()
    private val imgMatrix = Matrix()
    private val keyFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val keyRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val keySheen = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var shadowBlur: android.graphics.BlurMaskFilter? = null
    private var shadowBlurPx = 0f
    private val hsv = FloatArray(3)
    private var blurSupported: Boolean? = null
    private val fullscreenAreaId: Int by lazy {
        try { android.content.res.Resources.getSystem().getIdentifier("fullscreenArea", "id", "android") } catch (_: Throwable) { 0 }
    }

    override fun handleLoadPackage(app: XC_LoadPackage.LoadPackageParam) {
        if (app.packageName != PKG || app.processName != PKG || installed) return
        installed = true
        HookSettings.load()
        GlassSettings.addListener { main.post { redrawAll() } }
        try {
            hookDecorDispatchDraw()
            hookDecorNavStrip()
            hookInputViewBottomStrip(app.classLoader)
            hookViewBackground()
            hookImageViewDraw()
            hookForeground()
            hookWindowVisibility()
            hookImeLifecycle()
            Log.i(TAG, "gboard glass hooks installed in ${app.packageName}")
        } catch (t: Throwable) {
            Log.e(TAG, "gboard glass hook install failed", t)
        }
    }

    private fun on(): Boolean = shellEnabled && GlassSettings.config.isOn(Surface.KEYBOARD)

    private inline fun guard(where: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            Log.e(TAG, where, t)
        }
    }

    private fun attachContext(ctx: Context) {
        HookSettings.attach(ctx)
        if (receiverAttached) return
        receiverAttached = true
        try {
            ctx.applicationContext.registerReceiver(
                object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) = guard("gboard glass broadcast") {
                        when (i.getStringExtra("mode")) {
                            "stock" -> {
                                shellEnabled = false
                                hideAllBlurs()
                                redrawAll()
                                Log.i(TAG, "gboard glass: stock")
                            }
                            "glass" -> {
                                shellEnabled = true
                                redrawAll()
                                Log.i(TAG, "gboard glass: glass")
                            }
                            "dump" -> dumpAllRoots()
                        }
                    }
                },
                IntentFilter(ACTION_DEBUG),
                android.Manifest.permission.DUMP,
                null,
                Context.RECEIVER_EXPORTED,
            )
        } catch (t: Throwable) {
            receiverAttached = false
            Log.w(TAG, "gboard glass debug receiver failed", t)
        }
    }

    // ---- Hooks ----

    private fun hookDecorDispatchDraw() {
        XposedHelpers.findAndHookMethod(
            ViewGroup::class.java,
            "dispatchDraw",
            Canvas::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) = guard("gboard dispatchDraw") {
                    val vg = p.thisObject as ViewGroup
                    if (vg.parent is View) return@guard
                    if (!isImeRoot(vg)) return@guard
                    attachContext(vg.context)
                    val state = stateOf(vg)
                    ensurePreDraw(state)
                    val c = p.args[0] as Canvas
                    if (!on() || GlassAccessibility.reducedTransparency(vg.context)) {
                        restoreNavBarWindow(vg)
                        state.hideAll()
                        return@guard
                    }
                    clearNavBarWindow(vg)
                    drawKeyboardBackdrop(state, c)
                }
            },
        )
    }

    /**
     * Suppresses the opaque system keyboard navigation-bar background strip (`Window.setNavigationBarColor`,
     * contrast scrim, and `DecorView.onDraw` / legacy nav-bar background draw) so our unified glass sheet flows
     * seamlessly down behind the collapse arrow and IME switcher buttons to the bottom edge.
     */
    private fun hookDecorNavStrip() {
        val phoneWindow = XposedHelpers.findClassIfExists("com.android.internal.policy.PhoneWindow", null)
        if (phoneWindow != null) {
            try {
                XposedHelpers.findAndHookMethod(
                    phoneWindow,
                    "setNavigationBarColor",
                    Int::class.javaPrimitiveType,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(p: MethodHookParam) = guard("gboard navColor") {
                            val w = p.thisObject as? Window ?: return@guard
                            if (!isImeWindow(w)) return@guard
                            val c = p.args[0] as Int
                            if (c != Color.TRANSPARENT) stockNavColors[w] = c
                            if (on()) p.args[0] = Color.TRANSPARENT
                        }
                    },
                )
            } catch (t: Throwable) { Log.w(TAG, "gboard setNavigationBarColor hook", t) }
            try {
                XposedHelpers.findAndHookMethod(
                    phoneWindow,
                    "setNavigationBarDividerColor",
                    Int::class.javaPrimitiveType,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(p: MethodHookParam) = guard("gboard navDivider") {
                            val w = p.thisObject as? Window ?: return@guard
                            if (!isImeWindow(w)) return@guard
                            if (on()) p.args[0] = Color.TRANSPARENT
                        }
                    },
                )
            } catch (_: Throwable) {}
        }
        val decorCls = XposedHelpers.findClassIfExists("com.android.internal.policy.DecorView", null)
        if (decorCls != null) {
            // Never skip DecorView draw methods (skipping them on a window root can leave the window buffer
            // uncommitted — showing only SurfaceFlinger's empty blur). Run them into an empty clip instead.
            val emptyClipHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) = guard("gboard decor clip") {
                    if (!on()) return@guard
                    val v = p.thisObject as View
                    if (!isImeRoot(v) || GlassAccessibility.reducedTransparency(v.context)) return@guard
                    val c = p.args[0] as Canvas
                    p.setObjectExtra("clip", c.save())
                    c.clipRect(0f, 0f, 0f, 0f)
                }
                override fun afterHookedMethod(p: MethodHookParam) {
                    (p.getObjectExtra("clip") as? Int)?.let { (p.args[0] as Canvas).restoreToCount(it) }
                }
            }
            try {
                XposedHelpers.findAndHookMethod(decorCls, "onDraw", Canvas::class.java, emptyClipHook)
            } catch (t: Throwable) { Log.w(TAG, "gboard decor onDraw hook", t) }
            try {
                XposedHelpers.findAndHookMethod(
                    decorCls,
                    "drawLegacyNavigationBarBackground",
                    android.graphics.RecordingCanvas::class.java,
                    emptyClipHook,
                )
            } catch (_: Throwable) {}
        }
    }

    private fun isImeWindow(w: Window): Boolean =
        w.attributes?.type == WindowManager.LayoutParams.TYPE_INPUT_METHOD

    private fun windowOf(decor: View): Window? = try {
        XposedHelpers.getObjectField(decor, "mWindow") as? Window
    } catch (_: Throwable) { null }

    private fun clearNavBarWindow(decor: View) {
        val w = windowOf(decor) ?: return
        try {
            @Suppress("DEPRECATION")
            val cur = w.navigationBarColor
            if (cur != Color.TRANSPARENT) {
                stockNavColors[w] = cur
                @Suppress("DEPRECATION")
                w.navigationBarColor = Color.TRANSPARENT
            }
            @Suppress("DEPRECATION")
            if (w.navigationBarDividerColor != Color.TRANSPARENT) {
                w.navigationBarDividerColor = Color.TRANSPARENT
            }
            if (w.isNavigationBarContrastEnforced) {
                w.isNavigationBarContrastEnforced = false
            }
        } catch (_: Throwable) {}
    }

    private fun restoreNavBarWindow(decor: View) {
        val w = windowOf(decor) ?: return
        val stock = stockNavColors.remove(w) ?: return
        try {
            @Suppress("DEPRECATION")
            w.navigationBarColor = stock
        } catch (_: Throwable) {}
    }

    /**
     * Gboard's `InputView.onDraw(Canvas)` paints an opaque solid `drawRect(0, height - paddingBottom, width, height)`
     * directly over the IME navigation bar region (`paddingBottom = 99px` in normal portrait/landscape mode).
     * Skipping it while glass is active lets our unified DecorView glass sheet flow seamlessly to the bottom edge.
     */
    private fun hookInputViewBottomStrip(cl: ClassLoader) {
        val cls = XposedHelpers.findClassIfExists(
            "com.google.android.libraries.inputmethod.inputview.InputView",
            cl,
        ) ?: return
        try {
            XposedHelpers.findAndHookMethod(
                cls,
                "onDraw",
                Canvas::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) = guard("gboard InputView onDraw") {
                        if (!on()) return@guard
                        val v = p.thisObject as View
                        if (GlassAccessibility.reducedTransparency(v.context)) return@guard
                        val root = v.rootView ?: return@guard
                        if (!isImeRoot(root)) return@guard
                        p.result = null
                    }
                },
            )
        } catch (t: Throwable) {
            Log.w(TAG, "gboard InputView.onDraw hook", t)
        }
    }

    private fun hookImeLifecycle() {
        val hideHook = object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) = guard("gboard ime hide") {
                hideAllBlursAndInvalidate()
            }
        }
        try {
            XposedHelpers.findAndHookMethod(InputMethodService::class.java, "onWindowHidden", hideHook)
        } catch (_: Throwable) {}
        try {
            XposedHelpers.findAndHookMethod(InputMethodService::class.java, "hideWindow", hideHook)
        } catch (_: Throwable) {}
    }

    private fun hookViewBackground() {
        XposedHelpers.findAndHookMethod(
            View::class.java,
            "drawBackground",
            Canvas::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) = guard("gboard drawBackground") {
                    if (!on()) return@guard
                    val v = p.thisObject as View
                    if (v.width <= 0 || v.height <= 0) return@guard
                    val root = v.rootView ?: return@guard
                    val ime = isImeRoot(root)
                    val popupWin = !ime && isGboardPopupWindow(root)
                    if (!ime && !popupWin) return@guard
                    if (GlassAccessibility.reducedTransparency(v.context)) return@guard

                    val bg = v.background ?: return@guard
                    val tag = v.tag as? String
                    val role = classifyBackgroundView(v, tag, popupWin)
                    if (role == Role.NONE) return@guard

                    val state = if (ime) stateOf(root) else null
                    // Peek at stock base/body fill to detect manual dark/light Gboard themes.
                    if (state != null && tag != null && (tag.contains(".keyboard-base-area") || tag.contains(".keyboard-body-area") || tag.contains(".keyboard-background"))) {
                        sampleThemeLuminance(state, bg)
                    } else if (state != null && isExtractLayoutClass(v.javaClass.name)) {
                        sampleExtractLuminance(state, bg)
                    }

                    if (role == Role.CLEAR) {
                        // Never skip drawBackground on a window root (DecorView): run into an empty clip so
                        // HWUI / WindowManager always commits the window buffer across mode & orientation changes.
                        if (v === root) {
                            val c = p.args[0] as Canvas
                            p.setObjectExtra("clip", c.save())
                            c.clipRect(0f, 0f, 0f, 0f)
                        } else {
                            p.result = null
                        }
                        return@guard
                    }
                    if (role != Role.EXTRACT_INPUT && !isDrawableVisible(bg)) return@guard

                    val c = p.args[0] as Canvas
                    val night = if (role == Role.EXTRACT_INPUT || role == Role.EXTRACT_ACTION) {
                        resolveExtractNight(v.context, state)
                    } else {
                        resolveNight(v.context, state)
                    }
                    val st = GlassSettings[Surface.KEYBOARD, night]
                    if (drawKeyBackground(v, bg, role, c, st, night, tag)) {
                        p.result = null
                    }
                }
                override fun afterHookedMethod(p: MethodHookParam) {
                    (p.getObjectExtra("clip") as? Int)?.let { (p.args[0] as Canvas).restoreToCount(it) }
                }
            },
        )
    }

    private fun hookImageViewDraw() {
        XposedHelpers.findAndHookMethod(
            ImageView::class.java,
            "onDraw",
            Canvas::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) = guard("gboard image onDraw") {
                    if (!on()) return@guard
                    val iv = p.thisObject as ImageView
                    val tag = iv.tag as? String ?: return@guard
                    val isDivider = tag.contains(".divider.horizontal.top.for-keyboard-base-area")
                    val isBgIcon = !isDivider && tag.contains(".background-icon")
                    if (!isDivider && !isBgIcon) return@guard
                    val root = iv.rootView ?: return@guard
                    if (!isImeRoot(root)) return@guard
                    if (GlassAccessibility.reducedTransparency(iv.context)) return@guard

                    if (isDivider) {
                        p.result = null
                        return@guard
                    }
                    val d = iv.drawable ?: return@guard
                    if (iv.width <= 0 || iv.height <= 0 || !isDrawableVisible(d)) return@guard

                    val role = when {
                        tag.contains(".for-action-key") -> Role.KEY_ACTION
                        tag.contains(".for-modifier-key") || tag.contains(".for-capslock-key") -> Role.KEY_MODIFIER
                        else -> Role.KEY_CHIP
                    }
                    val state = stateOf(root)
                    val night = resolveNight(iv.context, state)
                    val st = GlassSettings[Surface.KEYBOARD, night]
                    if (drawImageKeycap(iv, d, role, p.args[0] as Canvas, st, night, tag)) {
                        p.result = null
                    }
                }
            },
        )
    }

    private fun hookForeground() {
        XposedHelpers.findAndHookMethod(
            View::class.java,
            "onDrawForeground",
            Canvas::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) = guard("gboard onDrawForeground") {
                    if (!on()) return@guard
                    val v = p.thisObject as View
                    val root = v.rootView ?: return@guard
                    if (!isImeRoot(root)) return@guard
                    if (GlassAccessibility.reducedTransparency(v.context)) return@guard
                    // Suppress DecorView foreground via empty clip (never skip root draw); skip base-area 1dp border.
                    if (v === root) {
                        val c = p.args[0] as Canvas
                        p.setObjectExtra("clip", c.save())
                        c.clipRect(0f, 0f, 0f, 0f)
                        return@guard
                    }
                    val tag = v.tag as? String ?: return@guard
                    if (!tag.contains(".keyboard-base-area")) return@guard
                    if (v.foreground != null) p.result = null
                }
                override fun afterHookedMethod(p: MethodHookParam) {
                    (p.getObjectExtra("clip") as? Int)?.let { (p.args[0] as Canvas).restoreToCount(it) }
                }
            },
        )
    }

    private fun hookWindowVisibility() {
        XposedHelpers.findAndHookMethod(
            View::class.java,
            "onWindowVisibilityChanged",
            Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) = guard("gboard window vis") {
                    val v = p.thisObject as View
                    if (v.parent is View) return@guard
                    val state = roots[v] ?: return@guard
                    val vis = p.args[0] as Int
                    if (vis != View.VISIBLE) {
                        state.hideAll()
                        v.invalidate()
                    }
                }
            },
        )
    }

    // ---- Root & Mode detection ----

    private fun isImeRoot(root: View): Boolean {
        imeRootCache[root]?.let { return it }
        val lp = root.layoutParams as? WindowManager.LayoutParams
        if (lp != null) {
            val isIme = lp.type == WindowManager.LayoutParams.TYPE_INPUT_METHOD
            imeRootCache[root] = isIme
            return isIme
        }
        return false
    }

    private fun isGboardPopupWindow(root: View): Boolean {
        val lp = root.layoutParams as? WindowManager.LayoutParams ?: return false
        val t = lp.type
        if (t != WindowManager.LayoutParams.TYPE_APPLICATION_PANEL &&
            t != WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL &&
            t != WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG
        ) return false
        return findPopupIn(root, 0)
    }

    private fun findPopupIn(v: View, depth: Int): Boolean {
        if (depth > 5) return false
        val cls = v.javaClass.name
        if (cls.startsWith("com.google.android.libraries.inputmethod.popup.") ||
            cls.contains("PopupView") ||
            (v.tag as? String)?.contains(".popup") == true
        ) return true
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                if (findPopupIn(v.getChildAt(i), depth + 1)) return true
            }
        }
        return false
    }

    private fun stateOf(decor: View): RootState = roots.getOrPut(decor) { RootState(decor) }

    private fun ensurePreDraw(state: RootState) {
        if (state.preDrawInstalled) return
        state.preDrawInstalled = true
        val decor = state.decor
        decor.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                guard("gboard preDraw") {
                    if (!decor.isAttachedToWindow || decor.visibility != View.VISIBLE || !decor.isShown) {
                        if (!state.lastL.isNaN()) {
                            state.hideAll()
                            decor.invalidate()
                        }
                        return@guard
                    }
                    if (!on() || GlassAccessibility.reducedTransparency(decor.context)) {
                        if (!state.lastL.isNaN()) {
                            restoreNavBarWindow(decor)
                            state.hideAll()
                            decor.invalidate()
                        }
                        return@guard
                    }
                    val base = findBaseArea(state)
                    if (base == null || !base.isShown || base.width <= 0 || base.height <= 0 ||
                        base.alpha <= 0.01f || !hasVisibleKeyboardContent(base)
                    ) {
                        if (!state.lastL.isNaN()) {
                            state.hideAll()
                            decor.invalidate()
                        }
                        return@guard
                    }
                    val dp = decor.resources.displayMetrics.density
                    val mode = computeSheetBounds(state, base, dp, sheetRect)
                    val hasExt = computeExtractBounds(state, sheetRect.top, dp, extractRect)
                    val extMoved = if (hasExt) {
                        state.lastExtL.isNaN() ||
                            abs(extractRect.left - state.lastExtL) > 0.5f ||
                            abs(extractRect.top - state.lastExtT) > 0.5f ||
                            abs(extractRect.right - state.lastExtR) > 0.5f ||
                            abs(extractRect.bottom - state.lastExtB) > 0.5f
                    } else {
                        !state.lastExtL.isNaN()
                    }
                    val a = base.alpha
                    val moved = state.lastL.isNaN() ||
                        abs(sheetRect.left - state.lastL) > 0.5f ||
                        abs(sheetRect.top - state.lastT) > 0.5f ||
                        abs(sheetRect.right - state.lastR) > 0.5f ||
                        abs(sheetRect.bottom - state.lastB) > 0.5f ||
                        abs(a - state.lastAlpha) > 0.01f ||
                        mode != state.lastMode ||
                        extMoved
                    if (moved) {
                        decor.invalidate()
                    }
                }
                return true
            }
        })
    }

    private fun findBaseArea(state: RootState): View? {
        state.baseRef?.get()?.let { cached ->
            if (cached.isAttachedToWindow && cached.rootView === state.decor && cached.isShown && cached.width > 0 && cached.height > 0) {
                return cached
            }
        }
        val found = dfsFind(state.decor, 0) { v ->
            v.visibility == View.VISIBLE &&
                v.width > 0 && v.height > 0 &&
                (v.tag as? String)?.contains(".keyboard-base-area") == true
        }
        state.baseRef = found?.let { WeakReference(it) }
        return found
    }

    private fun findNavBar(state: RootState): View? {
        state.navRef?.get()?.let { cached ->
            if (cached.isAttachedToWindow && cached.rootView === state.decor) return cached
        }
        val decor = state.decor as? ViewGroup ?: return null
        for (i in 0 until decor.childCount) {
            val child = decor.getChildAt(i)
            val cls = child.javaClass.name
            if (cls.endsWith("NavigationBarFrame") || child.id == android.R.id.navigationBarBackground) {
                state.navRef = WeakReference(child)
                return child
            }
        }
        return null
    }

    private fun findExtractArea(state: RootState): View? {
        state.extractRef?.get()?.let { cached ->
            if (cached.isAttachedToWindow && cached.rootView === state.decor) return cached
        }
        val found = state.decor.findViewById<View>(android.R.id.extractArea)
            ?: fullscreenAreaId.takeIf { it != 0 }?.let { state.decor.findViewById<View>(it) }
        state.extractRef = found?.let { WeakReference(it) }
        return found
    }

    private fun dfsFind(v: View, depth: Int, predicate: (View) -> Boolean): View? {
        if (depth > 12 || v.visibility != View.VISIBLE) return null
        if (predicate(v)) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                dfsFind(v.getChildAt(i), depth + 1, predicate)?.let { return it }
            }
        }
        return null
    }

    /** Prevents drawing an empty blur box before Gboard attaches/shows any actual keyboard content view. */
    private fun hasVisibleKeyboardContent(base: View): Boolean =
        dfsFind(base, 0) { v ->
            if (v === base || v.visibility != View.VISIBLE || v.width <= 0 || v.height <= 0 || v.alpha <= 0.01f) {
                false
            } else {
                val cls = v.javaClass.name
                (cls.endsWith(".SoftKeyboardView") && (v as? ViewGroup)?.childCount?.let { it > 0 } == true) ||
                    cls.endsWith(".SoftKeyView") ||
                    (v.tag as? String)?.contains(".keyboard-body-area") == true
            }
        } != null

    /** Compute [v]'s transformed visual bounds inside [ancestor] coordinates. */
    private fun boundsInAncestor(v: View, ancestor: View, out: RectF): Boolean {
        var l = 0f
        var t = 0f
        var r = v.width.toFloat()
        var b = v.height.toFloat()
        if (r <= 0f || b <= 0f) return false
        var cur: View = v
        while (cur !== ancestor) {
            val sx = cur.scaleX
            val sy = cur.scaleY
            if (sx != 1f || sy != 1f) {
                val px = cur.pivotX
                val py = cur.pivotY
                l = px + (l - px) * sx
                r = px + (r - px) * sx
                t = py + (t - py) * sy
                b = py + (b - py) * sy
            }
            val dx = cur.left + cur.translationX
            val dy = cur.top + cur.translationY
            l += dx; r += dx; t += dy; b += dy
            val p = cur.parent as? View ?: return false
            l -= p.scrollX; r -= p.scrollX; t -= p.scrollY; b -= p.scrollY
            cur = p
        }
        out.set(min(l, r), min(t, b), max(l, r), max(t, b))
        return !out.isEmpty
    }

    private fun computeSheetBounds(state: RootState, base: View, dp: Float, out: RectF): Mode {
        if (!boundsInAncestor(base, state.decor, baseRect)) {
            out.setEmpty()
            return Mode.PORTRAIT
        }
        val decor = state.decor
        val tag = base.tag as? String ?: ""
        val nav = findNavBar(state)
        val navVisible = nav != null && nav.visibility == View.VISIBLE && nav.height > 0 &&
            boundsInAncestor(nav, decor, navRect)

        // Docked portrait/landscape uses `.keyboard-base-area.keyboard-outline`; floating uses `.keyboard-base-area`
        // without `.keyboard-outline` (and hides NavigationBarFrame).
        val floatingByTag = !tag.contains(".keyboard-outline")
        val floatingByGeom = !navVisible &&
            (decor.height - baseRect.bottom > 20f * dp) &&
            (baseRect.width() < decor.width * 0.94f)
        val mode = when {
            floatingByTag || floatingByGeom -> Mode.FLOATING
            decor.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
                decor.width > decor.height -> Mode.LANDSCAPE
            else -> Mode.PORTRAIT
        }

        out.set(baseRect)
        if (mode != Mode.FLOATING) {
            if (navVisible &&
                navRect.top >= baseRect.bottom - 8f * dp &&
                navRect.top <= baseRect.bottom + 12f * dp &&
                navRect.right > baseRect.left && navRect.left < baseRect.right
            ) {
                out.bottom = max(out.bottom, navRect.bottom)
            }
            if (out.left <= 4f * dp && decor.width - out.right <= 4f * dp) {
                out.left = 0f
                out.right = decor.width.toFloat()
            }
            if (decor.height - out.bottom <= 4f * dp) {
                out.bottom = decor.height.toFloat()
            }
        }
        out.left = out.left.coerceIn(0f, decor.width.toFloat())
        out.top = out.top.coerceIn(0f, decor.height.toFloat())
        out.right = out.right.coerceIn(out.left, decor.width.toFloat())
        out.bottom = out.bottom.coerceIn(out.top, decor.height.toFloat())
        return mode
    }

    private fun findExtractContent(ext: View): View {
        if (ext is ViewGroup) {
            for (i in 0 until ext.childCount) {
                val ch = ext.getChildAt(i)
                if (ch.visibility == View.VISIBLE && ch.width > 0 && ch.height > 0) return ch
            }
        }
        return ext
    }

    private fun computeExtractBounds(state: RootState, sheetTop: Float, dp: Float, out: RectF): Boolean {
        val ext = findExtractArea(state)
        if (ext == null || !ext.isShown || ext.width <= 0 || ext.height <= 0) {
            out.setEmpty()
            return false
        }
        val content = findExtractContent(ext)
        if (!boundsInAncestor(content, state.decor, out)) {
            out.setEmpty()
            return false
        }
        val decor = state.decor
        out.left = out.left.coerceIn(0f, decor.width.toFloat())
        out.top = out.top.coerceIn(0f, decor.height.toFloat())
        out.right = out.right.coerceIn(out.left, decor.width.toFloat())
        out.bottom = out.bottom.coerceIn(out.top, decor.height.toFloat())
        // Leave a subtle 4dp gap between the extract glass panel and the rounded keyboard sheet below so
        // their specular rims and SurfaceFlinger blur regions never collide.
        val gap = 4f * dp
        if (sheetTop > 0f && out.bottom > sheetTop - gap && out.height() > 56f * dp) {
            out.bottom = (sheetTop - gap).coerceAtLeast(out.top)
        }
        return out.width() > 2f && out.height() > 2f
    }

    // ---- Main Sheet Rendering (DecorView) ----

    private fun drawKeyboardBackdrop(state: RootState, c: Canvas) {
        val decor = state.decor
        if (decor.visibility != View.VISIBLE || !decor.isShown) {
            state.hideAll()
            return
        }
        val base = findBaseArea(state)
        if (base == null || !base.isShown || base.width <= 0 || base.height <= 0 ||
            base.alpha <= 0.01f || !hasVisibleKeyboardContent(base)
        ) {
            state.hideAll()
            return
        }
        val dp = decor.resources.displayMetrics.density
        val mode = computeSheetBounds(state, base, dp, sheetRect)
        if (sheetRect.width() <= 2f || sheetRect.height() <= 2f) {
            state.hideAll()
            return
        }

        val alpha = base.alpha.coerceIn(0f, 1f)
        val night = resolveNight(decor.context, state)
        val st = GlassSettings[Surface.KEYBOARD, night]

        val defaultCornerDp = when (mode) {
            Mode.PORTRAIT -> CORNER_PORTRAIT_DP
            Mode.LANDSCAPE -> CORNER_LANDSCAPE_DP
            Mode.FLOATING -> CORNER_FLOATING_DP
        }
        val wantRadiusPx = (if (st.cornerDp >= 0) st.cornerDp.toFloat() else defaultCornerDp) * dp
        val maxSafe = (min(sheetRect.width(), sheetRect.height()) / 2f - 1f).coerceAtLeast(0f)
        val r = wantRadiusPx.coerceIn(0f, maxSafe)

        if (mode == Mode.FLOATING) {
            radii[0] = r; radii[1] = r; radii[2] = r; radii[3] = r
            radii[4] = r; radii[5] = r; radii[6] = r; radii[7] = r
        } else {
            radii[0] = r; radii[1] = r; radii[2] = r; radii[3] = r
            radii[4] = 0f; radii[5] = 0f; radii[6] = 0f; radii[7] = 0f
        }

        val blurPx = KEYBOARD_BLUR_PX * st.blur / 100f
        val sat = Looks.panelSaturation(st)
        val alpha255 = (alpha * 255f).toInt().coerceIn(0, 255)

        // Floating mode drop shadow behind the glass card, and suppress Gboard's own elevation shadow
        // (which otherwise casts a dark perimeter band underneath the translucent floating glass).
        if (mode == Mode.FLOATING) {
            if (base.elevation != 0f) {
                if (!stockElevation.containsKey(base)) stockElevation[base] = base.elevation
                base.elevation = 0f
            }
            if (base.translationZ != 0f) base.translationZ = 0f
            drawFloatingShadow(c, sheetRect, r, dp, night, alpha)
        } else {
            stockElevation.remove(base)?.let { if (base.elevation == 0f) base.elevation = it }
        }

        val blurred = drawBlurRegion(decor, state.sheetBlur, c, sheetRect, radii, blurPx, sat, alpha255)
        val bodyTint = resolveSheetTint(st, night, blurred, alpha)
        val spec = Looks.specular(Surface.KEYBOARD) * st.glow * alpha
        skin.drawPanel(c, sheetRect, radii, bodyTint, spec, dp, st)

        // Fullscreen landscape extract area (horizontal text input box above the keyboard).
        val hasExtract = computeExtractBounds(state, sheetRect.top, dp, extractRect)
        if (hasExtract) {
            val extNight = resolveExtractNight(decor.context, state)
            val extSt = GlassSettings[Surface.KEYBOARD, extNight]
            val extCornerDp = if (extSt.cornerDp >= 0) extSt.cornerDp.toFloat() else CORNER_LANDSCAPE_DP
            val maxExtSafe = (min(extractRect.width(), extractRect.height()) / 2f - 1f).coerceAtLeast(0f)
            val er = (extCornerDp * dp).coerceIn(0f, maxExtSafe)
            val topFloating = extractRect.top > 4f * dp
            val topR = if (topFloating) er else 0f
            extractRadii[0] = topR; extractRadii[1] = topR; extractRadii[2] = topR; extractRadii[3] = topR
            extractRadii[4] = er; extractRadii[5] = er; extractRadii[6] = er; extractRadii[7] = er
            val extBlurPx = KEYBOARD_BLUR_PX * extSt.blur / 100f
            val extSat = Looks.panelSaturation(extSt)
            val extBlur = drawBlurRegion(decor, state.extractBlur, c, extractRect, extractRadii, extBlurPx, extSat, alpha255)
            val extTint = resolveSheetTint(extSt, extNight, extBlur, alpha)
            val extSpec = Looks.specular(Surface.KEYBOARD) * extSt.glow * alpha * 0.85f
            skin.drawPanel(c, extractRect, extractRadii, extTint, extSpec, dp, extSt)
            state.lastExtL = extractRect.left
            state.lastExtT = extractRect.top
            state.lastExtR = extractRect.right
            state.lastExtB = extractRect.bottom
        } else {
            state.extractBlur.hide()
            state.lastExtL = Float.NaN
        }

        state.lastL = sheetRect.left
        state.lastT = sheetRect.top
        state.lastR = sheetRect.right
        state.lastB = sheetRect.bottom
        state.lastAlpha = alpha
        state.lastMode = mode
    }

    private fun resolveSheetTint(st: GlassStyle, night: Boolean, hasLiveBlur: Boolean, alpha: Float): Int {
        val base = if (hasLiveBlur) {
            Looks.body(Surface.KEYBOARD, st, night)
        } else {
            val fallback = if (Looks.dark(night)) FALLBACK_SHEET_NIGHT else FALLBACK_SHEET_DAY
            Looks.body(Surface.KEYBOARD, st, night, builtIn = fallback)
        }
        return scaleAlpha(base, alpha)
    }

    /** Smooth single-pass outer ambient drop shadow strictly outside [rect] (never darkens inside the glass). */
    private fun drawFloatingShadow(c: Canvas, rect: RectF, r: Float, dp: Float, night: Boolean, alpha: Float) {
        val blurPx = (10f * dp).coerceAtLeast(1f)
        if (shadowBlur == null || shadowBlurPx != blurPx) {
            shadowBlur = android.graphics.BlurMaskFilter(blurPx, android.graphics.BlurMaskFilter.Blur.OUTER)
            shadowBlurPx = blurPx
        }
        val a = ((if (night) 0x46 else 0x20) * alpha).toInt().coerceIn(0, 255)
        if (a <= 0) return
        val save = c.save()
        try {
            keyPath.reset()
            keyPath.addRoundRect(rect, r, r, Path.Direction.CW)
            c.clipOutPath(keyPath)
            shadowPaint.maskFilter = shadowBlur
            shadowPaint.color = Color.argb(a, 0, 0, 0)
            innerRect.set(rect.left, rect.top + 2f * dp, rect.right, rect.bottom + 2f * dp)
            c.drawRoundRect(innerRect, r, r, shadowPaint)
        } finally {
            shadowPaint.maskFilter = null
            c.restoreToCount(save)
        }
    }

    private fun drawBlurRegion(
        host: View,
        slot: BlurSlot,
        c: Canvas,
        rect: RectF,
        radii: FloatArray,
        radiusPx: Float,
        saturation: Float,
        alpha: Int,
    ): Boolean {
        if (slot.broken || !c.isHardwareAccelerated) return false
        if (radiusPx < 1f || alpha <= 0) {
            slot.hide()
            return false
        }
        val supported = blurSupported ?: run {
            val wm = host.context.getSystemService(WindowManager::class.java)
            (wm?.isCrossWindowBlurEnabled == true).also { blurSupported = it }
        }
        if (!supported) return false
        return try {
            val root = XposedHelpers.callMethod(host, "getViewRootImpl") ?: return false
            if (slot.drawable == null || slot.root !== root) {
                slot.drawable = XposedHelpers.callMethod(root, "createBackgroundBlurDrawable") as? Drawable
                slot.root = root
                slot.colorCleared = false
                slot.lastRadius = -1
                slot.lastAlpha = -1
                slot.lastSat = Float.NaN
                slot.lastCorners.fill(-1f)
                slot.lastBounds.setEmpty()
            }
            val b = slot.drawable ?: return false
            val rInt = radiusPx.toInt().coerceAtLeast(1)
            if (rInt != slot.lastRadius) {
                XposedHelpers.callMethod(b, "setBlurRadius", rInt)
                slot.lastRadius = rInt
            }
            val cTL = radii[0]; val cTR = radii[2]; val cBR = radii[4]; val cBL = radii[6]
            val lc = slot.lastCorners
            if (lc[0] != cTL || lc[1] != cTR || lc[2] != cBL || lc[3] != cBR) {
                lc[0] = cTL; lc[1] = cTR; lc[2] = cBL; lc[3] = cBR
                try {
                    XposedHelpers.callMethod(b, "setCornerRadius", cTL, cTR, cBL, cBR)
                } catch (_: Throwable) {
                    XposedHelpers.callMethod(b, "setCornerRadius", max(cTL, cTR))
                }
            }
            if (!slot.colorCleared) {
                slot.colorCleared = true
                try { XposedHelpers.callMethod(b, "setColor", 0) } catch (_: Throwable) {}
            }
            if (saturation != slot.lastSat) {
                slot.lastSat = saturation
                try { XposedHelpers.callMethod(b, "setSaturation", saturation) } catch (_: Throwable) {}
            }
            if (alpha != slot.lastAlpha) {
                b.alpha = alpha
                slot.lastAlpha = alpha
            }
            val bl = rect.left.toInt(); val bt = rect.top.toInt()
            val br = rect.right.toInt(); val bb = rect.bottom.toInt()
            if (slot.lastBounds.left != bl || slot.lastBounds.top != bt ||
                slot.lastBounds.right != br || slot.lastBounds.bottom != bb
            ) {
                slot.lastBounds.set(bl, bt, br, bb)
                b.setBounds(bl, bt, br, bb)
            }
            b.draw(c)
            true
        } catch (t: Throwable) {
            slot.broken = true
            Log.w(TAG, "gboard live blur unavailable (${t.javaClass.simpleName})")
            false
        }
    }

    // ---- View classification ----

    private fun isExtractLayoutClass(cls: String): Boolean =
        cls.endsWith(".EmojiExtractTextLayout") ||
            cls.endsWith(".ExtractTextLayout") ||
            cls.endsWith(".ExtractEditLayout")

    private fun classifyBackgroundView(v: View, tag: String?, inPopupWindow: Boolean): Role {
        val cls = v.javaClass.name
        // Framework / Gboard container views whose opaque backgrounds must be transparent so the unified glass sheet shows.
        if (v.parent !is View && !inPopupWindow) return Role.CLEAR
        val parentView = v.parent as? View
        if (!inPopupWindow && (parentView?.parent !is View || parentView.id == android.R.id.content)) {
            if (v.id != android.R.id.inputExtractEditText && v.id != android.R.id.inputExtractAction) {
                return Role.CLEAR
            }
        }
        if (cls.endsWith("NavigationBarFrame") ||
            cls.endsWith("NavigationBarView") ||
            cls.endsWith("NavigationBarInflaterView") ||
            cls.endsWith(".InputView") ||
            cls.endsWith(".KeyboardHolder") ||
            cls.endsWith(".KeyboardViewHolder") ||
            cls.endsWith(".KeyboardSideFrame") ||
            isExtractLayoutClass(cls) ||
            v.id == android.R.id.content ||
            v.id == android.R.id.inputArea ||
            v.id == android.R.id.extractArea ||
            v.id == android.R.id.candidatesArea ||
            v.id == android.R.id.inputExtractAccessories ||
            (fullscreenAreaId != 0 && v.id == fullscreenAreaId) ||
            v.id == android.R.id.statusBarBackground ||
            v.id == android.R.id.navigationBarBackground ||
            (v is ViewGroup && parentView != null && isExtractLayoutClass(parentView.javaClass.name))
        ) return Role.CLEAR

        if (v.id == android.R.id.inputExtractEditText ||
            cls.endsWith(".EmojiExtractEditText") ||
            cls.endsWith(".ExtractEditText")
        ) return Role.EXTRACT_INPUT

        if (v.id == android.R.id.inputExtractAction ||
            cls.endsWith(".MaterialExtractButton") ||
            cls.endsWith(".ExtractButton")
        ) return Role.EXTRACT_ACTION

        if (tag != null) {
            if (tag.contains(".keyboard-base-area") ||
                tag.contains(".keyboard-background") ||
                tag.contains(".keyboard-body-area") ||
                tag.contains(".keyboard-header-area") ||
                tag.contains(".expression-keyboard-background") ||
                tag.contains(".navbar.for-expression-footer") ||
                tag.contains(".keyboard-free-cursor-bg")
            ) return Role.CLEAR

            if (tag.contains(".modal-backdrop")) return Role.MODAL_SCRIM
            if (tag.contains(".popup-highlight")) return Role.POPUP_HIGHLIGHT
            if (tag.contains(".popup-item") || tag.contains(".for-popup-content-inner")) return Role.NONE
            if (tag.contains(".popup") || tag.contains(".floating-tooltip-background")) return Role.POPUP

            if (tag.contains(".keytop")) {
                return when {
                    // Outer wrapper around `.space_bar`: clear it so only `.space_bar` draws a single crisp keycap.
                    tag.contains(".for-space-bar") -> Role.CLEAR
                    tag.contains(".for-action-key") -> Role.KEY_ACTION
                    tag.contains(".for-modifier-key") || tag.contains(".for-capslock-key") ||
                        tag.contains(".dark") || tag.contains(".pill-colored") -> Role.KEY_MODIFIER
                    tag.contains(".for-candidate-key") || tag.contains(".for-candidates-expansion-key") ||
                        tag.contains(".for-ja-candidate") -> Role.NONE
                    else -> Role.KEY_REGULAR
                }
            }
            if (tag.contains(".background-icon")) {
                return when {
                    tag.contains(".for-action-key") -> Role.KEY_ACTION
                    tag.contains(".for-modifier-key") || tag.contains(".for-capslock-key") -> Role.KEY_MODIFIER
                    else -> Role.KEY_CHIP
                }
            }
            if (tag.contains(".space_bar")) return Role.KEY_REGULAR
            if (tag.contains(".access-point-item-background") ||
                tag.contains(".keyboard-clipboard-item") ||
                tag.contains(".translate.language_entry") ||
                tag.contains(".featured-sticker-pack-background")
            ) return Role.KEY_CHIP
        }

        if (cls.startsWith("com.google.android.libraries.inputmethod.popup.") ||
            (inPopupWindow && v.parent !is View)
        ) return Role.POPUP

        // SoftKeyboardView itself (when style sets background without explicit tag on view instance).
        if (cls.endsWith(".SoftKeyboardView")) return Role.CLEAR

        // Regular SoftKeyView whose background sits directly on SoftKeyView rather than a `.keytop` child.
        if (cls.endsWith(".SoftKeyView") || cls.endsWith(".ShadowedSoftKeyView") || cls.endsWith(".EnterSoftKeyView")) {
            if (cls.endsWith(".EnterSoftKeyView")) return Role.KEY_ACTION
            return Role.KEY_REGULAR
        }

        return Role.NONE
    }

    // ---- Keycap & Popup rendering ----

    private fun drawKeyBackground(
        v: View,
        bg: Drawable,
        role: Role,
        c: Canvas,
        st: GlassStyle,
        night: Boolean,
        tag: String?,
    ): Boolean {
        val dp = v.resources.displayMetrics.density
        if (role == Role.MODAL_SCRIM) {
            val scrim = if (Looks.dark(night)) 0x44000000 else 0x1A000000
            val topR = (if (st.cornerDp >= 0) st.cornerDp.toFloat() else CORNER_PORTRAIT_DP) * dp
            val maxR = min(v.width.toFloat(), v.height.toFloat()) / 2f
            val cr = topR.coerceIn(0f, maxR)
            radii[0] = cr; radii[1] = cr; radii[2] = cr; radii[3] = cr
            radii[4] = 0f; radii[5] = 0f; radii[6] = 0f; radii[7] = 0f
            keyPath.reset()
            keyRect.set(0f, 0f, v.width.toFloat(), v.height.toFloat())
            keyPath.addRoundRect(keyRect, radii, Path.Direction.CW)
            keyFill.color = scrim
            c.drawPath(keyPath, keyFill)
            return true
        }
        if (role == Role.EXTRACT_INPUT) {
            val w = v.width.toFloat()
            val h = v.height.toFloat()
            if (w <= 4f || h <= 4f) return false
            val insetL = min(10f * dp, max(4f * dp, v.paddingLeft * 0.45f))
            val insetT = min(8f * dp, max(4f * dp, v.paddingTop * 0.45f))
            val insetR = min(6f * dp, max(2f * dp, v.paddingRight * 0.45f))
            val insetB = min(8f * dp, max(4f * dp, v.paddingBottom * 0.45f))
            keyRect.set(insetL, insetT, (w - insetR).coerceAtLeast(insetL + 2f), (h - insetB).coerceAtLeast(insetT + 2f))
            if (keyRect.width() <= 4f || keyRect.height() <= 4f) return false
            val r = (16f * dp).coerceAtMost(min(keyRect.width(), keyRect.height()) / 2f)
            val sx = v.scrollX
            val sy = v.scrollY
            val save = if ((sx or sy) != 0) c.save().also { c.translate(sx.toFloat(), sy.toFloat()) } else -1
            try {
                paintExtractInput(c, keyRect, r, dp, st, night)
            } finally {
                if (save >= 0) c.restoreToCount(save)
            }
            return true
        }
        if (role == Role.EXTRACT_ACTION) {
            if (v.elevation != 0f) v.elevation = 0f
            resolveKeyBoundsAndRadius(v, bg, dp, keyRect)
            if (keyRect.width() <= 2f || keyRect.height() <= 2f) return false
            val radius = min(keyRect.width(), keyRect.height()) / 2f
            val pressed = v.isPressed || hasPressedState(bg)
            val tintAccent = v.backgroundTintList?.let { csl ->
                csl.getColorForState(v.drawableState, csl.defaultColor)
            }?.let { saturatedOrNull(it) }
            val accent = tintAccent ?: extractAccentRgb(bg)
            paintKeycap(c, keyRect, radius, Role.KEY_ACTION, pressed, active = false, accentRgb = accent, dp, st, night)
            return true
        }
        var radius = resolveKeyBoundsAndRadius(v, bg, dp, keyRect)
        if (keyRect.width() <= 2f || keyRect.height() <= 2f) return false
        if (tag != null && (tag.contains(".pill-shaped") || tag.contains(".background-icon"))) {
            radius = min(keyRect.width(), keyRect.height()) / 2f
        } else if (role == Role.POPUP_HIGHLIGHT) {
            radius = min(keyRect.width(), keyRect.height()) / 2f
        } else if (role == Role.POPUP) {
            radius = max(radius, 16f * dp)
        } else if (role == Role.KEY_REGULAR || role == Role.KEY_MODIFIER || role == Role.KEY_ACTION) {
            radius = max(radius, MIN_KEY_RADIUS_DP * dp)
        }
        val pressed = v.isPressed || hasPressedState(bg)
        val active = isKeyActive(v, tag)
        val accent = if (role == Role.KEY_ACTION || role == Role.POPUP_HIGHLIGHT) extractAccentRgb(bg) else null
        paintKeycap(c, keyRect, radius, role, pressed, active, accent, dp, st, night)
        return true
    }

    private fun drawImageKeycap(
        iv: ImageView,
        d: Drawable,
        role: Role,
        c: Canvas,
        st: GlassStyle,
        night: Boolean,
        tag: String?,
    ): Boolean {
        val dp = iv.resources.displayMetrics.density
        val availL = iv.paddingLeft.toFloat()
        val availT = iv.paddingTop.toFloat()
        val availR = (iv.width - iv.paddingRight).toFloat()
        val availB = (iv.height - iv.paddingBottom).toFloat()
        if (availR - availL <= 2f || availB - availT <= 2f) return false

        val dw = d.intrinsicWidth
        val dh = d.intrinsicHeight
        if (dw > 0 && dh > 0) {
            keyRect.set(0f, 0f, dw.toFloat(), dh.toFloat())
            imgMatrix.set(iv.imageMatrix)
            imgMatrix.mapRect(keyRect)
            keyRect.offset(availL, availT)
            keyRect.intersect(availL, availT, availR, availB)
        } else {
            val db = d.bounds
            if (!db.isEmpty) {
                keyRect.set(
                    availL + db.left,
                    availT + db.top,
                    min(availR, availL + db.right),
                    min(availB, availT + db.bottom),
                )
            } else {
                keyRect.set(availL, availT, availR, availB)
            }
        }
        if (keyRect.width() <= 2f || keyRect.height() <= 2f) return false

        val stockRadius = extractCornerRadius(d)
        val maxR = min(keyRect.width(), keyRect.height()) / 2f
        val radius = if (stockRadius >= 0f) stockRadius.coerceAtMost(maxR) else maxR

        val pressed = iv.isPressed || (iv.parent as? View)?.isPressed == true || hasPressedState(d)
        val active = isKeyActive(iv, tag) || isKeyActive(iv.parent as? View, tag)
        val accent = if (role == Role.KEY_ACTION) {
            iv.imageTintList?.getColorForState(iv.drawableState, 0)?.let { saturatedOrNull(it) }
                ?: extractAccentRgb(d)
        } else null

        paintKeycap(c, keyRect, radius, role, pressed, active, accent, dp, st, night)
        return true
    }

    private fun paintKeycap(
        c: Canvas,
        rect: RectF,
        radius: Float,
        role: Role,
        pressed: Boolean,
        active: Boolean,
        accentRgb: Int?,
        dp: Float,
        st: GlassStyle,
        night: Boolean,
    ) {
        val r = radius.coerceIn(0f, min(rect.width(), rect.height()) / 2f)

        if (role == Role.POPUP) {
            // Keep key-press and long-press popups crisp & high-contrast (never faded out by low Frost)
            // so popped characters and accent choices never blend into the keys underneath.
            val popupBase = if (Looks.dark(night)) POPUP_NIGHT else POPUP_DAY
            val fillColor = harmonizeKeyTint(popupBase, night, st, 0.22f)
            drawFloatingShadow(c, rect, r, dp * 0.8f, night, 1f)
            skin.drawPanel(c, rect, GlassSkin.uniform(r), fillColor, Looks.specular(Surface.KEYBOARD) * max(st.glow, 0.65f), dp, st)
            return
        }

        if (role == Role.POPUP_HIGHLIGHT) {
            // Active selection pill inside long-press accent/symbol popup: vivid high-contrast pill.
            val rgb = when {
                st.tinted -> st.color
                accentRgb != null -> accentRgb
                Looks.dark(night) -> 0xFF3A82F6.toInt()
                else -> 0xFF0A84FF.toInt()
            }
            val fillColor = (rgb and 0x00FFFFFF) or (if (Looks.dark(night)) 0xD8000000.toInt() else 0xD4000000.toInt())
            keyFill.color = fillColor
            c.drawRoundRect(rect, r, r, keyFill)
            val sw = (1f * dp).coerceAtLeast(1.2f)
            innerRect.set(rect.left + sw / 2f, rect.top + sw / 2f, rect.right - sw / 2f, rect.bottom - sw / 2f)
            keyRim.strokeWidth = sw
            keyRim.shader = LinearGradient(
                innerRect.left, innerRect.top, innerRect.left, innerRect.bottom,
                0xA8FFFFFF.toInt(), 0x30FFFFFF, Shader.TileMode.CLAMP,
            )
            c.drawRoundRect(innerRect, (r - sw / 2f).coerceAtLeast(0f), (r - sw / 2f).coerceAtLeast(0f), keyRim)
            return
        }

        val fillColor = when (role) {
            Role.KEY_ACTION -> {
                if (accentRgb != null) {
                    val rgb = if (st.tinted) st.color else accentRgb
                    val a = if (pressed) 0xEC else 0xCC
                    (rgb and 0x00FFFFFF) or (a shl 24)
                } else {
                    modifierFill(night, pressed, active, st)
                }
            }
            Role.KEY_MODIFIER -> modifierFill(night, pressed, active, st)
            Role.KEY_CHIP -> chipFill(night, pressed, st)
            else -> regularKeyFill(night, pressed, st)
        }

        // Soft 1dp underside contact shadow in light mode (matches iOS 26 light keyboard tactile depth).
        if (!Looks.dark(night)) {
            innerRect.set(rect.left, rect.top + 0.8f * dp, rect.right, rect.bottom + 0.8f * dp)
            keyFill.color = if (pressed) 0x0C000000 else 0x18000000
            c.drawRoundRect(innerRect, r, r, keyFill)
        }

        // Main translucent glass keycap body.
        keyFill.color = fillColor
        c.drawRoundRect(rect, r, r, keyFill)

        // Subtle top-to-bottom directional glass sheen.
        val glowStrength = (st.glow * 0.85f).coerceIn(0f, 1.8f)
        if (glowStrength > 0.01f) {
            val er = Color.red(st.edgeRgb); val eg = Color.green(st.edgeRgb); val eb = Color.blue(st.edgeRgb)
            val gr = Color.red(st.glowRgb); val gg = Color.green(st.glowRgb); val gb = Color.blue(st.glowRgb)

            val sheenTop = when {
                role == Role.KEY_ACTION && accentRgb != null -> 0x3A
                Looks.dark(night) -> if (pressed) 0x34 else 0x1C
                else -> if (pressed) 0x40 else 0x26
            }
            keyPath.reset()
            keyPath.addRoundRect(rect, r, r, Path.Direction.CW)
            keySheen.shader = LinearGradient(
                rect.left, rect.top, rect.left, rect.top + rect.height() * 0.55f,
                Color.argb((sheenTop * glowStrength).toInt().coerceIn(0, 220), gr, gg, gb),
                Color.argb(0, gr, gg, gb),
                Shader.TileMode.CLAMP,
            )
            c.drawPath(keyPath, keySheen)

            // Crisp top-lit specular hairline rim around the keycap.
            val sw = (0.9f * dp).coerceAtLeast(1f)
            innerRect.set(rect.left + sw / 2f, rect.top + sw / 2f, rect.right - sw / 2f, rect.bottom - sw / 2f)
            val topRimA = when {
                role == Role.KEY_ACTION && accentRgb != null -> 0xB8
                Looks.dark(night) -> if (role == Role.KEY_MODIFIER && !active) 0x3C else 0x58
                else -> if (role == Role.KEY_MODIFIER && !active) 0x88 else 0xC8
            }
            val botRimA = (topRimA * 0.25f).toInt()
            keyRim.strokeWidth = sw
            keyRim.shader = LinearGradient(
                innerRect.left, innerRect.top, innerRect.left, innerRect.bottom,
                Color.argb((topRimA * glowStrength).toInt().coerceIn(0, 255), er, eg, eb),
                Color.argb((botRimA * glowStrength).toInt().coerceIn(0, 255), er, eg, eb),
                Shader.TileMode.CLAMP,
            )
            c.drawRoundRect(innerRect, (r - sw / 2f).coerceAtLeast(0f), (r - sw / 2f).coerceAtLeast(0f), keyRim)
        }
    }

    /** Liquid Glass text input capsule inside the horizontal fullscreen extract bar. */
    private fun paintExtractInput(
        c: Canvas,
        rect: RectF,
        radius: Float,
        dp: Float,
        st: GlassStyle,
        night: Boolean,
    ) {
        val r = radius.coerceIn(0f, min(rect.width(), rect.height()) / 2f)
        val base = if (Looks.dark(night)) 0x28FFFFFF else 0x7EFFFFFF
        val fillColor = harmonizeKeyTint(base, night, st, 0.25f)
        keyFill.color = fillColor
        c.drawRoundRect(rect, r, r, keyFill)

        val glowStrength = (st.glow * 0.9f).coerceIn(0f, 1.8f)
        if (glowStrength > 0.01f) {
            val er = Color.red(st.edgeRgb); val eg = Color.green(st.edgeRgb); val eb = Color.blue(st.edgeRgb)
            val gr = Color.red(st.glowRgb); val gg = Color.green(st.glowRgb); val gb = Color.blue(st.glowRgb)

            val sheenTop = if (Looks.dark(night)) 0x1A else 0x2E
            keyPath.reset()
            keyPath.addRoundRect(rect, r, r, Path.Direction.CW)
            keySheen.shader = LinearGradient(
                rect.left, rect.top, rect.left, rect.top + rect.height() * 0.45f,
                Color.argb((sheenTop * glowStrength).toInt().coerceIn(0, 220), gr, gg, gb),
                Color.argb(0, gr, gg, gb),
                Shader.TileMode.CLAMP,
            )
            c.drawPath(keyPath, keySheen)

            val sw = (1.0f * dp).coerceAtLeast(1.1f)
            innerRect.set(rect.left + sw / 2f, rect.top + sw / 2f, rect.right - sw / 2f, rect.bottom - sw / 2f)
            val topRimA = if (Looks.dark(night)) 0x52 else 0xC4
            val botRimA = if (Looks.dark(night)) 0x22 else 0x54
            keyRim.strokeWidth = sw
            keyRim.shader = LinearGradient(
                innerRect.left, innerRect.top, innerRect.left, innerRect.bottom,
                Color.argb((topRimA * glowStrength).toInt().coerceIn(0, 255), er, eg, eb),
                Color.argb((botRimA * glowStrength).toInt().coerceIn(0, 255), er, eg, eb),
                Shader.TileMode.CLAMP,
            )
            c.drawRoundRect(innerRect, (r - sw / 2f).coerceAtLeast(0f), (r - sw / 2f).coerceAtLeast(0f), keyRim)
        }
    }

    private fun regularKeyFill(night: Boolean, pressed: Boolean, st: GlassStyle): Int {
        val base = if (Looks.dark(night)) {
            if (pressed) 0x7AFFFFFF else 0x44FFFFFF
        } else {
            if (pressed) 0xE6FFFFFF.toInt() else 0xAEFFFFFF.toInt()
        }
        return harmonizeKeyTint(base, night, st, 0.25f)
    }

    private fun modifierFill(night: Boolean, pressed: Boolean, active: Boolean, st: GlassStyle): Int {
        if (active) {
            val base = if (Looks.dark(night)) 0x84FFFFFF.toInt() else 0xDCFFFFFF.toInt()
            return harmonizeKeyTint(base, night, st, 0.35f)
        }
        val base = if (Looks.dark(night)) {
            if (pressed) 0x4EFFFFFF else 0x24FFFFFF
        } else {
            if (pressed) 0xA6CBD4E2.toInt() else 0x7ADCE3EE
        }
        return harmonizeKeyTint(base, night, st, 0.3f)
    }

    private fun chipFill(night: Boolean, pressed: Boolean, st: GlassStyle): Int {
        val base = if (Looks.dark(night)) {
            if (pressed) 0x5AFFFFFF else 0x2EFFFFFF
        } else {
            if (pressed) 0xCAFFFFFF.toInt() else 0x82FFFFFF.toInt()
        }
        return harmonizeKeyTint(base, night, st, 0.25f)
    }

    /** Gently blends user's Tinted accent into keycaps when Tinted mode is active, preserving key contrast. */
    private fun harmonizeKeyTint(base: Int, night: Boolean, st: GlassStyle, weight: Float): Int {
        if (!st.tinted || st.look.intensity == 0) return base
        val t = (st.look.intensity / 100f) * weight
        val tone = if (Looks.dark(night)) Looks.toned(st.color, 0.14f, 0.36f) else Looks.toned(st.color, 0.72f, 0.96f)
        val a = base ushr 24
        val r = ((Color.red(base) * (1f - t)) + (Color.red(tone) * t)).toInt().coerceIn(0, 255)
        val g = ((Color.green(base) * (1f - t)) + (Color.green(tone) * t)).toInt().coerceIn(0, 255)
        val b = ((Color.blue(base) * (1f - t)) + (Color.blue(tone) * t)).toInt().coerceIn(0, 255)
        return Color.argb(a, r, g, b)
    }

    // ---- Drawable / geometry introspection ----

    private fun resolveKeyBoundsAndRadius(v: View, bg: Drawable, dp: Float, out: RectF): Float {
        // 1. Prefer stock Outline (captures exact InsetDrawable / GradientDrawable rect & corner radius).
        try {
            outline.setEmpty()
            v.outlineProvider?.getOutline(v, outline)
            if (outline.getRect(tmpRect) && !tmpRect.isEmpty) {
                out.set(tmpRect)
                val or = outline.radius
                if (or > 0.5f) return or
                val cr = extractCornerRadius(bg)
                return if (cr > 0.5f) cr else DEFAULT_KEY_RADIUS_DP * dp
            }
        } catch (_: Throwable) {}

        // 2. Fallback: view bounds minus any drawable inset/padding.
        out.set(0f, 0f, v.width.toFloat(), v.height.toFloat())
        applyDrawableInsets(bg, out)
        val cr = extractCornerRadius(bg)
        return if (cr > 0.5f) cr else DEFAULT_KEY_RADIUS_DP * dp
    }

    private fun applyDrawableInsets(d: Drawable, out: RectF, depth: Int = 0) {
        if (depth > 5) return
        val cur = d.current
        if (cur !== d) {
            applyDrawableInsets(cur, out, depth + 1)
            return
        }
        when (d) {
            is InsetDrawable -> {
                if (d.getPadding(padRect)) {
                    out.left += padRect.left
                    out.top += padRect.top
                    out.right -= padRect.right
                    out.bottom -= padRect.bottom
                }
                d.drawable?.let { applyDrawableInsets(it, out, depth + 1) }
            }
            is LayerDrawable -> {
                if (d.numberOfLayers > 0) {
                    val i = 0
                    val l = d.getLayerInsetLeft(i)
                    val t = d.getLayerInsetTop(i)
                    val r = d.getLayerInsetRight(i)
                    val b = d.getLayerInsetBottom(i)
                    if (l > 0 || t > 0 || r > 0 || b > 0) {
                        out.left += l; out.top += t; out.right -= r; out.bottom -= b
                    }
                    d.getDrawable(i)?.let { applyDrawableInsets(it, out, depth + 1) }
                }
            }
            is DrawableWrapper -> d.drawable?.let { applyDrawableInsets(it, out, depth + 1) }
        }
    }

    private fun extractCornerRadius(d: Drawable?, depth: Int = 0): Float {
        if (d == null || depth > 6) return -1f
        val cur = d.current
        if (cur !== d) return extractCornerRadius(cur, depth + 1)
        return when (d) {
            is GradientDrawable -> {
                if (d.shape == GradientDrawable.OVAL) Float.MAX_VALUE
                else {
                    val arr = try { d.cornerRadii } catch (_: Throwable) { null }
                    if (arr != null && arr.isNotEmpty()) arr[0] else d.cornerRadius
                }
            }
            is RippleDrawable -> {
                for (i in 0 until d.numberOfLayers) {
                    val r = extractCornerRadius(d.getDrawable(i), depth + 1)
                    if (r >= 0f) return r
                }
                -1f
            }
            is LayerDrawable -> {
                for (i in 0 until d.numberOfLayers) {
                    val r = extractCornerRadius(d.getDrawable(i), depth + 1)
                    if (r >= 0f) return r
                }
                -1f
            }
            is StateListDrawable -> extractCornerRadius(d.current, depth + 1)
            is DrawableWrapper -> extractCornerRadius(d.drawable, depth + 1)
            else -> -1f
        }
    }

    private fun extractSolidColor(d: Drawable?, depth: Int = 0): Int? {
        if (d == null || depth > 6) return null
        val cur = d.current
        if (cur !== d) return extractSolidColor(cur, depth + 1)
        (d.colorFilter as? BlendModeColorFilter)?.let { cf ->
            if ((cf.color ushr 24) >= 0x40) return cf.color
        }
        (d.colorFilter as? PorterDuffColorFilter)?.let { cf ->
            try {
                val c = XposedHelpers.callMethod(cf, "getColor") as Int
                if ((c ushr 24) >= 0x40) return c
            } catch (_: Throwable) {}
        }
        if (d is DrawableWrapper) {
            extractWrapperCslColor(d)?.let { return it }
            extractSolidColor(d.drawable, depth + 1)?.let { return it }
        }
        return when (d) {
            is ColorDrawable -> d.color.takeIf { (it ushr 24) >= 0x40 }
            is GradientDrawable -> d.color?.defaultColor?.takeIf { (it ushr 24) >= 0x40 }
            is LayerDrawable -> {
                for (i in d.numberOfLayers - 1 downTo 0) {
                    extractSolidColor(d.getDrawable(i), depth + 1)?.let { return it }
                }
                null
            }
            else -> null
        }
    }

    /** Reads Gboard's `DrawableWrapper` theme tint `ColorStateList` (e.g. `rtp.a`) when no ColorFilter is exposed. */
    private fun extractWrapperCslColor(d: DrawableWrapper): Int? {
        val cls = d.javaClass
        if (cls == DrawableWrapper::class.java || cls == InsetDrawable::class.java) return null
        val field = wrapperCslField.getOrPut(cls) {
            try {
                cls.declaredFields.firstOrNull { ColorStateList::class.java.isAssignableFrom(it.type) }?.apply {
                    isAccessible = true
                }
            } catch (_: Throwable) { null }
        } ?: return null
        return try {
            val csl = field.get(d) as? ColorStateList ?: return null
            csl.getColorForState(d.state, csl.defaultColor).takeIf { (it ushr 24) >= 0x40 }
        } catch (_: Throwable) { null }
    }

    private fun extractAccentRgb(d: Drawable?): Int? = extractSolidColor(d)?.let { saturatedOrNull(it) }

    private fun saturatedOrNull(argb: Int): Int? {
        if ((argb ushr 24) < 0x40) return null
        Color.colorToHSV(argb, hsv)
        return if (hsv[1] >= 0.08f) (argb or 0xFF000000.toInt()) else null
    }

    private fun isDrawableVisible(d: Drawable): Boolean {
        if (d.alpha <= 2) return false
        @Suppress("DEPRECATION")
        if (d.opacity == PixelFormat.TRANSPARENT) {
            if (d is ColorDrawable && (d.color ushr 24) <= 2) return false
            if (d is GradientDrawable && (d.color?.defaultColor?.ushr(24) ?: 255) <= 2) return false
        }
        return true
    }

    private fun hasPressedState(d: Drawable): Boolean {
        for (s in d.state) if (s == android.R.attr.state_pressed) return true
        return false
    }

    private fun isKeyActive(v: View?, tag: String?): Boolean {
        if (v != null && (v.isSelected || v.isActivated)) return true
        if (tag != null && (tag.contains(".for-modifier-active") || tag.contains(".for-capslock-active"))) return true
        return false
    }

    private fun sampleThemeLuminance(state: RootState, bg: Drawable) {
        val c = extractSolidColor(bg) ?: return
        val lum = Color.luminance(c)
        state.detectedNight = when {
            lum < 0.30f -> true
            lum > 0.60f -> false
            else -> state.detectedNight
        }
    }

    private fun sampleExtractLuminance(state: RootState, bg: Drawable) {
        val c = extractSolidColor(bg) ?: return
        val lum = Color.luminance(c)
        state.extractNight = when {
            lum < 0.30f -> true
            lum > 0.60f -> false
            else -> state.extractNight
        }
    }

    private fun resolveNight(ctx: Context, state: RootState?): Boolean =
        state?.detectedNight ?: GlassSettings.isNight(ctx)

    private fun resolveExtractNight(ctx: Context, state: RootState?): Boolean =
        state?.extractNight ?: resolveNight(ctx, state)

    private fun scaleAlpha(argb: Int, factor: Float): Int {
        val a = ((argb ushr 24) * factor).toInt().coerceIn(0, 255)
        return (argb and 0x00FFFFFF) or (a shl 24)
    }

    // ---- Refresh & Debug ----

    private fun hideAllBlurs() {
        for (s in roots.values.toList()) s.hideAll()
    }

    private fun hideAllBlursAndInvalidate() {
        for ((decor, s) in roots.entries.toList()) {
            s.hideAll()
            try { decor.invalidate() } catch (_: Throwable) {}
        }
    }

    private fun redrawAll() {
        for (root in roots.keys.toList()) {
            try { invalidateTree(root) } catch (_: Throwable) {}
        }
    }

    private fun invalidateTree(v: View) {
        v.invalidate()
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) invalidateTree(v.getChildAt(i))
        }
    }

    private fun dumpAllRoots() {
        Log.i(TAG, "gboard dump: roots=${roots.size} on=${on()} enabled=$shellEnabled")
        for ((decor, state) in roots.entries.toList()) {
            val dp = decor.resources.displayMetrics.density
            val base = findBaseArea(state)
            val mode = if (base != null) computeSheetBounds(state, base, dp, sheetRect) else null
            val hasExt = computeExtractBounds(state, sheetRect.top, dp, extractRect)
            Log.i(
                TAG,
                "gboard root=${decor.javaClass.simpleName} ${decor.width}x${decor.height} " +
                    "ori=${decor.resources.configuration.orientation} mode=$mode " +
                    "sheet=$sheetRect extract=${if (hasExt) extractRect else "none"} " +
                    "night=${resolveNight(decor.context, state)} extNight=${resolveExtractNight(decor.context, state)} " +
                    "blurBroken=${state.sheetBlur.broken} blurR=${state.sheetBlur.lastRadius} " +
                    "blurA=${state.sheetBlur.lastAlpha} extBlurR=${state.extractBlur.lastRadius}",
            )
            dumpTree(decor, 0)
        }
    }

    private fun dumpTree(v: View, depth: Int) {
        if (depth > 16 || v.visibility == View.GONE) return
        val indent = "  ".repeat(depth)
        val tag = (v.tag as? String)?.let { " tag=$it" } ?: ""
        val bg = v.background?.let { " bg=${it.javaClass.simpleName}" } ?: ""
        val img = (v as? ImageView)?.drawable?.let { " src=${it.javaClass.simpleName}" } ?: ""
        val vis = if (v.visibility == View.VISIBLE) "V" else "I"
        if (depth <= 4 || tag.isNotEmpty() || bg.isNotEmpty() || img.isNotEmpty()) {
            Log.i(
                TAG,
                "gboardtree $indent$vis ${v.javaClass.simpleName} " +
                    "[${v.left},${v.top}-${v.right},${v.bottom}]" +
                    (if (v.translationX != 0f || v.translationY != 0f) " t=(${v.translationX.toInt()},${v.translationY.toInt()})" else "") +
                    "$tag$bg$img",
            )
        }
        if (v is ViewGroup) {
            var shown = 0
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i)
                if (c.visibility == View.GONE) continue
                dumpTree(c, depth + 1)
                shown++
                if (depth >= 8 && shown >= 3) break
            }
        }
    }

    companion object {
        const val PKG = "com.google.android.inputmethod.latin"
        const val ACTION_DEBUG = "${GlassSettings.PKG}.GBOARDGLASS"
        /** Blur radius at 100 % Blur slider (so the default iOS preset at 30 % yields ~48 px creamy frost). */
        private const val KEYBOARD_BLUR_PX = 160f
        private const val CORNER_PORTRAIT_DP = 28f
        private const val CORNER_LANDSCAPE_DP = 22f
        private const val CORNER_FLOATING_DP = 24f
        private const val DEFAULT_KEY_RADIUS_DP = 8f
        private const val MIN_KEY_RADIUS_DP = 7.5f
        private const val FALLBACK_SHEET_DAY = 0xDCF0F2F6.toInt()
        private const val FALLBACK_SHEET_NIGHT = 0xDC1A1A20.toInt()
        private const val POPUP_DAY = 0xF4FAFBFD.toInt()
        private const val POPUP_NIGHT = 0xF224242A.toInt()
    }
}
