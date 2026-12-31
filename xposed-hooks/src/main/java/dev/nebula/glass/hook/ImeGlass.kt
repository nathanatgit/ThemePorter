package dev.nebula.glass.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.BlendModeColorFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.NinePatchDrawable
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
 * Multi-IME iOS 26 style Liquid Glass engine covering third-party and OEM Android IMEs:
 * QQ (`com.tencent.qqpinyin`), WeType / WeChat (`com.tencent.wetype`, service in `:hld`),
 * Sogou (`com.sohu.inputmethod.sogou`, `com.sohu.inputmethod.sogou.nubia`),
 * Doubao (`com.bytedance.android.doubaoime`), and iFlytek (`com.iflytek.inputmethod`).
 *
 * Handles both View-based and custom Canvas-drawn keyboard architectures across:
 *  - **Portrait docked**: unified rounded-top glass sheet seamlessly spanning the IME nav bar.
 *  - **Landscape docked**: rounded-top glass sheet + Liquid Glass fullscreen extract text input area.
 *  - **Floating**: 4-corner rounded floating glass card with outer shadow and live drag/resize tracking
 *    (both in-window floating layouts and separate floating IME windows).
 *
 * Debug toggle / view-tree & 1-frame Canvas draw tracer (requires `DUMP` permission):
 * `adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.IMEGLASS --es mode glass|stock|dump`
 */
class ImeGlass : IXposedHookLoadPackage {

    private enum class Mode { PORTRAIT, LANDSCAPE, FLOATING }

    private enum class Role {
        NONE,
        CLEAR,
        KEY_REGULAR,
        KEY_MODIFIER,
        KEY_ACTION,
        EXTRACT_INPUT,
        EXTRACT_ACTION,
        POPUP,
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

    // Leave host layout and gestures intact while a glass overlay covers a sibling.
    private class CoveredLayer {
        private var hidden: View? = null
        private var previousAlpha = 1f

        fun cover(view: View?) {
            if (hidden !== view) {
                hidden?.let { if (it.transitionAlpha == 0f) it.transitionAlpha = previousAlpha }
                hidden = null
            }
            if (view != null && view.transitionAlpha != 0f) {
                previousAlpha = view.transitionAlpha
                hidden = view
                view.transitionAlpha = 0f
            }
        }
    }

    private class RootState(val decor: View) {
        val sheetBlur = BlurSlot()
        val extractBlur = BlurSlot()
        var inputAreaRef: WeakReference<View>? = null
        var candAreaRef: WeakReference<View>? = null
        var navRef: WeakReference<View>? = null
        var extractRef: WeakReference<View>? = null
        var preDrawInstalled = false
        val coveredGrid = CoveredLayer()
        val coveredToolbar = CoveredLayer()

        var detectedNight: Boolean? = null
        var extractNight: Boolean? = null
        var bgLuminance: Float = Float.NaN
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
        var activeSheetW = 0f
        var activeSheetH = 0f
        var activeSheetTop = 0f
        var activeSheetBottom = 0f
        var activeMode: Mode = Mode.PORTRAIT

        fun hideAll() {
            coveredGrid.cover(null)
            coveredToolbar.cover(null)
            sheetBlur.hide()
            extractBlur.hide()
            lastL = Float.NaN
            lastExtL = Float.NaN
        }
    }

    private class DrawCtx {
        var view: View? = null
        var state: RootState? = null
        var dp: Float = 3f
        var night: Boolean = false
        var style: GlassStyle = GlassSettings[Surface.KEYBOARD, false]
        var inExtract: Boolean = false
        var inPopup: Boolean = false
        var depth: Int = 0
    }

    private var installed = false
    private var hostPkg = ""
    private var isSogou = false
    private var hostProc = ""
    private var shellEnabled = true
    private var receiverAttached = false
    private var paintingGlass = false
    private var traceBudget = 0
    private val main = Handler(Looper.getMainLooper())
    private val roots = WeakHashMap<View, RootState>()
    private val stockNavColors = WeakHashMap<Window, Int>()
    private val stockElevation = WeakHashMap<View, Float>()
    private val bitmapColorCache = WeakHashMap<Bitmap, Int>()
    private val uniformBgCache = WeakHashMap<Bitmap, Boolean>()
    private val ninePatchCache = WeakHashMap<Drawable.ConstantState, Int>()
    private val skin = GlassSkin()
    private val drawCtx = DrawCtx()

    // Reusable scratch geometry / paints (main thread only).
    private val sheetRect = RectF()
    private val contentRect = RectF()
    private val candRect = RectF()
    private val navRect = RectF()
    private val extractRect = RectF()
    private val keyRect = RectF()
    private val innerRect = RectF()
    private val tmpRect = Rect()
    private val tmpRectF = RectF()
    private val padRect = Rect()
    private val radii = FloatArray(8)
    private val extractRadii = FloatArray(8)
    private val outline = Outline()
    private val keyPath = Path()
    private val keyFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val keyRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val keySheen = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clearPaint = Paint().apply {
        color = Color.TRANSPARENT
        xfermode = android.graphics.PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var shadowBlur: android.graphics.BlurMaskFilter? = null
    private var shadowBlurPx = 0f
    private val hsv = FloatArray(3)
    private var blurSupported: Boolean? = null
    private val fullscreenAreaId: Int by lazy {
        try { android.content.res.Resources.getSystem().getIdentifier("fullscreenArea", "id", "android") } catch (_: Throwable) { 0 }
    }

    override fun handleLoadPackage(app: XC_LoadPackage.LoadPackageParam) {
        if (app.packageName !in SUPPORTED_PKGS || installed) return
        installed = true
        hostPkg = app.packageName
        isSogou = hostPkg == "com.sohu.inputmethod.sogou" || hostPkg == "com.sohu.inputmethod.sogou.nubia"
        hostProc = app.processName
        HookSettings.load()
        GlassSettings.addListener { main.post { redrawAll() } }
        try {
            hookDecorDispatchDraw()
            hookDecorNavStrip()
            hookViewDrawScope()
            hookViewBackground()
            hookImageViewDraw()
            hookCanvasDraws()
            hookDrawableDraws()
            hookForeground()
            hookWindowVisibility()
            hookImeLifecycle()
            Log.i(TAG, "ime glass hooks installed in $hostPkg (proc=$hostProc)")
        } catch (t: Throwable) {
            Log.e(TAG, "ime glass hook install failed in $hostPkg", t)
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
                    override fun onReceive(c: Context, i: Intent) = guard("ime glass broadcast") {
                        val target = i.getStringExtra("pkg")
                        if (!target.isNullOrEmpty() && target != hostPkg) return@guard
                        when (i.getStringExtra("mode")) {
                            "stock" -> {
                                shellEnabled = false
                                hideAllBlurs()
                                redrawAll()
                                Log.i(TAG, "ime glass [$hostPkg]: stock")
                            }
                            "glass" -> {
                                shellEnabled = true
                                redrawAll()
                                Log.i(TAG, "ime glass [$hostPkg]: glass")
                            }
                            "dump" -> {
                                traceBudget = 160
                                dumpAllRoots()
                                redrawAll()
                            }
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
            Log.w(TAG, "ime glass debug receiver failed ($hostPkg)", t)
        }
    }

    // ---- Hooks ----

    private fun hookDecorDispatchDraw() {
        XposedHelpers.findAndHookMethod(
            ViewGroup::class.java,
            "dispatchDraw",
            Canvas::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) = guard("ime dispatchDraw") {
                    val vg = p.thisObject as ViewGroup
                    if (vg.parent is View) return@guard
                    val isIme = isImeRoot(vg)
                    val isFloatWin = !isIme && isFloatingImeWindow(vg)
                    if (!isIme && !isFloatWin) return@guard
                    attachContext(vg.context)
                    val state = stateOf(vg)
                    ensurePreDraw(state, isFloatWin)
                    val c = p.args[0] as Canvas
                    if (!on() || GlassAccessibility.reducedTransparency(vg.context)) {
                        if (isIme) restoreNavBarWindow(vg)
                        state.hideAll()
                        return@guard
                    }
                    if (isIme) clearNavBarWindow(vg)
                    drawKeyboardBackdrop(state, c, isFloatWin)
                }
            },
        )
    }

    private fun hookDecorNavStrip() {
        val phoneWindow = XposedHelpers.findClassIfExists("com.android.internal.policy.PhoneWindow", null)
        if (phoneWindow != null) {
            try {
                XposedHelpers.findAndHookMethod(
                    phoneWindow,
                    "setNavigationBarColor",
                    Int::class.javaPrimitiveType,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(p: MethodHookParam) = guard("ime navColor") {
                            val w = p.thisObject as? Window ?: return@guard
                            if (!isImeWindow(w)) return@guard
                            val c = p.args[0] as Int
                            if (c != Color.TRANSPARENT) stockNavColors[w] = c
                            if (on()) p.args[0] = Color.TRANSPARENT
                        }
                    },
                )
            } catch (t: Throwable) { Log.w(TAG, "ime setNavigationBarColor hook", t) }
            try {
                XposedHelpers.findAndHookMethod(
                    phoneWindow,
                    "setNavigationBarDividerColor",
                    Int::class.javaPrimitiveType,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(p: MethodHookParam) = guard("ime navDivider") {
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
            // Never skip DecorView root draw methods (skipping them can prevent HWUI from committing the
            // IME window buffer across orientation/mode changes). Run into an empty clip instead.
            val emptyClipHook = object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) = guard("ime decor clip") {
                    if (!on()) return@guard
                    val v = p.thisObject as View
                    if ((!isImeRoot(v) && !isFloatingImeWindow(v)) || GlassAccessibility.reducedTransparency(v.context)) return@guard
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
            } catch (t: Throwable) { Log.w(TAG, "ime decor onDraw hook", t) }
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

    /**
     * Tracks the currently drawing View inside an active IME window so our Canvas/Drawable hooks
     * know exact view bounds, sheet geometry, and theme state with zero tree walks per draw call.
     *
     * Hooks both `View.updateDisplayListIfDirty()` (which wraps every hardware-rendered View/ViewGroup
     * even when `PFLAG_SKIP_DRAW` bypasses `View.draw` or a subclass overrides `draw(Canvas)` without
     * calling `super.draw`, such as QQ `InputView` and Baidu `InputContainerView`) and `View.draw(Canvas)`.
     */
    private fun hookViewDrawScope() {
        val scopeHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                if (!on() || paintingGlass) return
                val v = p.thisObject as View
                if (v.parent !is View || v.width <= 0 || v.height <= 0) return
                if (p.args.isNotEmpty()) {
                    val c = p.args[0] as? Canvas ?: return
                    if (!c.isHardwareAccelerated) return
                }
                val root = v.rootView ?: return
                val ime = isImeRoot(root)
                val floatWin = !ime && isFloatingImeWindow(root)
                val popupWin = !ime && !floatWin && isImePopupWindow(root)
                if (!ime && !floatWin && !popupWin) return
                if (GlassAccessibility.reducedTransparency(v.context)) return
                val prevView = drawCtx.view
                val prevState = drawCtx.state
                val prevNight = drawCtx.night
                val prevStyle = drawCtx.style
                val prevExtract = drawCtx.inExtract
                val prevPopup = drawCtx.inPopup
                val state = if (ime || floatWin) stateOf(root) else null
                val inExt = ime && isInsideExtractArea(v, root)
                val night = if (inExt) resolveExtractNight(v.context, state) else resolveNight(v.context, state)
                drawCtx.view = v
                drawCtx.state = state
                drawCtx.dp = v.resources.displayMetrics.density
                drawCtx.night = night
                drawCtx.style = GlassSettings[Surface.KEYBOARD, night]
                drawCtx.inExtract = inExt
                drawCtx.inPopup = popupWin
                drawCtx.depth++
                p.setObjectExtra("prev", arrayOf(prevView, prevState, prevNight, prevStyle, prevExtract, prevPopup))
            }

            override fun afterHookedMethod(p: MethodHookParam) {
                @Suppress("UNCHECKED_CAST")
                val prev = p.getObjectExtra("prev") as? Array<Any?> ?: return
                drawCtx.depth = (drawCtx.depth - 1).coerceAtLeast(0)
                drawCtx.view = prev[0] as? View
                drawCtx.state = prev[1] as? RootState
                drawCtx.night = prev[2] as Boolean
                drawCtx.style = prev[3] as GlassStyle
                drawCtx.inExtract = prev[4] as Boolean
                drawCtx.inPopup = prev[5] as Boolean
            }
        }
        try {
            XposedHelpers.findAndHookMethod(View::class.java, "updateDisplayListIfDirty", scopeHook)
        } catch (t: Throwable) {
            Log.w(TAG, "ime updateDisplayListIfDirty hook", t)
        }
        XposedHelpers.findAndHookMethod(View::class.java, "draw", Canvas::class.java, scopeHook)
    }

    private fun hookViewBackground() {
        XposedHelpers.findAndHookMethod(
            View::class.java,
            "drawBackground",
            Canvas::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) = guard("ime drawBackground") {
                    if (!on() || paintingGlass) return@guard
                    val v = p.thisObject as View
                    if (v.width <= 0 || v.height <= 0) return@guard
                    val root = v.rootView ?: return@guard
                    val ime = isImeRoot(root)
                    val floatWin = !ime && isFloatingImeWindow(root)
                    val popupWin = !ime && !floatWin && isImePopupWindow(root)
                    if (!ime && !floatWin && !popupWin) return@guard
                    if (GlassAccessibility.reducedTransparency(v.context)) return@guard

                    val bg = v.background ?: return@guard
                    val state = if (ime || floatWin) stateOf(root) else null
                    val role = classifyBackgroundView(v, bg, root, state, popupWin)
                    if (traceBudget > 0 && role != Role.NONE) {
                        trace("bg ${v.javaClass.simpleName} ${v.width}x${v.height} role=$role bg=${bg.javaClass.simpleName}")
                    }
                    if (role == Role.NONE) return@guard

                    if (state != null && role == Role.CLEAR) {
                        if (isExtractLayoutClass(v.javaClass.name)) {
                            sampleExtractLuminance(state, bg)
                        } else if (v !== root) {
                            sampleThemeLuminance(state, bg)
                        }
                    }

                    if (role == Role.CLEAR) {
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
                    if (drawKeyBackground(v, bg, role, c, st, night, state)) {
                        p.result = null
                    }
                }

                override fun afterHookedMethod(p: MethodHookParam) {
                    (p.getObjectExtra("clip") as? Int)?.let { (p.args[0] as Canvas).restoreToCount(it) }
                }
            },
        )
    }

    /**
     * Many third-party Chinese IMEs paint their skin background using a full-keyboard ImageView behind keys.
     * Suppressing only keyboard-sized background ImageViews lets our live SurfaceFlinger blur shine through
     * while leaving all key icons, toolbar glyphs, stickers, and GIFs untouched.
     */
    private fun hookImageViewDraw() {
        XposedHelpers.findAndHookMethod(
            ImageView::class.java,
            "onDraw",
            Canvas::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) = guard("ime image onDraw") {
                    if (!on() || paintingGlass) return@guard
                    val iv = p.thisObject as ImageView
                    if (iv.width <= 0 || iv.height <= 0) return@guard
                    val d = iv.drawable ?: return@guard
                    val root = iv.rootView ?: return@guard
                    val ime = isImeRoot(root)
                    val floatWin = !ime && isFloatingImeWindow(root)
                    if (!ime && !floatWin) return@guard
                    if (GlassAccessibility.reducedTransparency(iv.context)) return@guard
                    val state = stateOf(root)
                    val sw = state.activeSheetW
                    val sh = state.activeSheetH
                    if (sw <= 1f || sh <= 1f) return@guard
                    val dp = iv.resources.displayMetrics.density
                    val coversKeyboard = iv.width >= sw * 0.78f && iv.height >= sh * 0.50f
                    val coversStrip = iv.width >= sw * 0.85f && iv.height.toFloat() in (14f * dp)..(68f * dp) &&
                        !looksLikeIconView(iv)
                    if (coversKeyboard || coversStrip) {
                        sampleDrawableLuminance(state, d)
                        if (traceBudget > 0) {
                            trace("skipImgBg ${iv.javaClass.simpleName} ${iv.width}x${iv.height} src=${d.javaClass.simpleName}")
                        }
                        p.result = null
                    }
                }
            },
        )
    }

    private var lastKnownSheetW = 0f
    private var lastKnownSheetH = 0f
    private var lastKnownNight = false
    private var lastKnownState: WeakReference<RootState>? = null

    /**
     * Resolves an active [Canvas] context for either:
     *  - hardware-accelerated IME `View.draw` (`drawCtx.depth > 0 && c.isHardwareAccelerated`), or
     *  - software offscreen keyboard-bake `Canvas(bitmap)` (`!c.isHardwareAccelerated` on the main thread
     *    whose dimensions match a full-width keyboard or toolbar surface, used by QQ Pinyin, Baidu, Doubao).
     */
    private fun prepareCanvasContext(c: Canvas): Boolean {
        if (!on() || paintingGlass) return false
        if (c.isHardwareAccelerated) return drawCtx.depth > 0 && !isSogouToolkit(drawCtx.view)
        if (Looper.myLooper() != Looper.getMainLooper()) return false
        val cw = c.width
        val ch = c.height
        if (cw <= 0 || ch <= 0) return false
        val dm = android.content.res.Resources.getSystem().displayMetrics
        val dp = dm.density
        val refW = if (lastKnownSheetW > 1f) lastKnownSheetW else min(dm.widthPixels, dm.heightPixels).toFloat()
        if (cw < refW * 0.72f || ch < 36f * dp || ch > 540f * dp) return false
        val st = lastKnownState?.get()
        val night = st?.detectedNight ?: lastKnownNight.takeIf { lastKnownSheetW > 1f } ?: GlassSettings.systemNight()
        drawCtx.view = null
        drawCtx.state = st
        drawCtx.dp = dp
        drawCtx.night = night
        drawCtx.style = GlassSettings[Surface.KEYBOARD, night]
        drawCtx.inExtract = false
        drawCtx.inPopup = false
        return true
    }

    private fun clearSoftwareRect(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        if (c.isHardwareAccelerated) return
        paintGlassRun {
            if (l <= 1f && t <= 1f && r >= c.width - 1f && b >= c.height - 1f) {
                c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            } else {
                c.drawRect(l, t, r, b, clearPaint)
            }
        }
    }

    private fun activeWidthFor(c: Canvas, state: RootState?): Float =
        if (!c.isHardwareAccelerated) c.width.toFloat()
        else state?.activeSheetW?.takeIf { it > 1f } ?: lastKnownSheetW

    private fun activeHeightFor(c: Canvas, state: RootState?): Float =
        if (!c.isHardwareAccelerated) c.height.toFloat()
        else state?.activeSheetH?.takeIf { it > 1f } ?: lastKnownSheetH

    /**
     * Intercepts Canvas-drawn keyboard backdrops and keycaps inside custom IME KeyboardViews —
     * both hardware-accelerated (`BaseRecordingCanvas`) and software offscreen keyboard-bake
     * bitmaps (`BaseCanvas` / `Canvas`, used by QQ Pinyin, Baidu, and Doubao).
     */
    private fun hookCanvasDraws() {
        val hwCls = XposedHelpers.findClassIfExists("android.graphics.BaseRecordingCanvas", null)
        val swCls = XposedHelpers.findClassIfExists("android.graphics.BaseCanvas", null) ?: Canvas::class.java
        if (hwCls != null) hookCanvasClass(hwCls)
        if (swCls != hwCls) hookCanvasClass(swCls)
    }

    // iFlytek uses one oversized private-use glyph for each modifier label.
    // Keep the host's alignment and color, including the two halves of 中/英.
    private fun hookFlyLabels(canvasCls: Class<*>) {
        try {
            XposedHelpers.findAndHookMethod(
                canvasCls, "drawText", String::class.java, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
                Paint::class.java, object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) = guard("iFlytek key label") {
                        if (!on() || paintingGlass || drawCtx.depth == 0 || drawCtx.inPopup || drawCtx.inExtract) return@guard
                        val original = p.args[0] as? String ?: return@guard
                        if (original.length != 1 || p.args[1] != 0 || p.args[2] != 1) return@guard
                        val label = when (original[0].code) {
                            61019 -> "ab"
                            61021 -> "123"
                            61025 -> "符"
                            61034 -> "中"
                            61035 -> "/英"
                            61018 -> "搜索"
                            61010 -> "，"
                            61011 -> "。"
                            else -> return@guard
                        }
                        val source = p.args[5] as Paint
                        if (source.textSize < 48f * drawCtx.dp ||
                            drawCtx.view?.javaClass?.simpleName != "InputGridRootView") return@guard
                        val bounds = Rect()
                        source.getTextBounds(original, 0, 1, bounds)
                        val center = (p.args[4] as Float) + bounds.exactCenterY()
                        val font = Paint(source).apply {
                            typeface = Typeface.DEFAULT
                            textSize = source.textSize * 0.205f
                            isFakeBoldText = false
                        }
                        font.getTextBounds(label, 0, label.length, bounds)
                        p.args[0] = label
                        p.args[2] = label.length
                        p.args[4] = center - bounds.exactCenterY()
                        p.args[5] = font
                    }
                },
            )
        } catch (t: Throwable) { Log.w(TAG, "iFlytek label hook unavailable", t) }
    }

    private fun hookCanvasClass(canvasCls: Class<*>) {
        if (hostPkg == "com.iflytek.inputmethod" && canvasCls.name == "android.graphics.BaseRecordingCanvas") {
            hookFlyLabels(canvasCls)
        }
        // 1. drawColor / drawRGB / drawARGB / drawPaint
        val drawColorHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) = guard("ime drawColor") {
                val c = p.thisObject as Canvas
                if (!prepareCanvasContext(c)) return@guard
                if (drawCtx.inPopup) return@guard
                // Respect PorterDuff/BlendMode CLEAR / DST clears.
                if (p.args.size >= 2) {
                    val m = p.args[1]
                    if (m == PorterDuff.Mode.CLEAR || m == BlendMode.CLEAR || m == PorterDuff.Mode.DST || m == BlendMode.DST) return@guard
                }
                val color = when (p.method.name) {
                    "drawRGB" -> Color.rgb(p.args[0] as Int, p.args[1] as Int, p.args[2] as Int)
                    "drawARGB" -> Color.argb(p.args[0] as Int, p.args[1] as Int, p.args[2] as Int, p.args[3] as Int)
                    "drawPaint" -> (p.args[0] as? Paint)?.color ?: return@guard
                    else -> when (val a0 = p.args[0]) {
                        is Int -> a0
                        is Long -> Color.toArgb(a0)
                        else -> return@guard
                    }
                }
                if ((color ushr 24) < 0x80) return@guard
                val state = drawCtx.state
                val v = drawCtx.view
                val sw = activeWidthFor(c, state)
                val targetW = if (c.isHardwareAccelerated) (v?.width?.toFloat() ?: 0f) else c.width.toFloat()
                if (sw > 1f && targetW >= sw * 0.72f) {
                    if (state != null) sampleColorLuminance(state, color, drawCtx.inExtract)
                    if (traceBudget > 0) trace("skipColor ${v?.javaClass?.simpleName ?: "swBmp"} ${p.method.name} #${Integer.toHexString(color)}")
                    clearSoftwareRect(c, 0f, 0f, c.width.toFloat(), c.height.toFloat())
                    p.result = null
                }
            }
        }
        try { XposedHelpers.findAndHookMethod(canvasCls, "drawColor", Int::class.javaPrimitiveType, drawColorHook) } catch (_: Throwable) {}
        try { XposedHelpers.findAndHookMethod(canvasCls, "drawColor", Int::class.javaPrimitiveType, PorterDuff.Mode::class.java, drawColorHook) } catch (_: Throwable) {}
        try { XposedHelpers.findAndHookMethod(canvasCls, "drawColor", Int::class.javaPrimitiveType, BlendMode::class.java, drawColorHook) } catch (_: Throwable) {}
        try { XposedHelpers.findAndHookMethod(canvasCls, "drawColor", Long::class.javaPrimitiveType, BlendMode::class.java, drawColorHook) } catch (_: Throwable) {}
        try { XposedHelpers.findAndHookMethod(canvasCls, "drawRGB", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, drawColorHook) } catch (_: Throwable) {}
        try { XposedHelpers.findAndHookMethod(canvasCls, "drawARGB", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, drawColorHook) } catch (_: Throwable) {}
        try { XposedHelpers.findAndHookMethod(canvasCls, "drawPaint", Paint::class.java, drawColorHook) } catch (_: Throwable) {}

        // 2. drawRect(float, float, float, float, Paint) & drawRect(RectF/Rect, Paint)
        val drawRectHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) = guard("ime drawRect") {
                val c = p.thisObject as Canvas
                if (!prepareCanvasContext(c)) return@guard
                val paint = p.args[p.args.size - 1] as? Paint ?: return@guard
                if (paint.style == Paint.Style.STROKE) return@guard
                val l: Float; val t: Float; val r: Float; val b: Float
                when (p.args.size) {
                    5 -> {
                        l = p.args[0] as Float; t = p.args[1] as Float
                        r = p.args[2] as Float; b = p.args[3] as Float
                    }
                    2 -> when (val box = p.args[0]) {
                        is RectF -> { l = box.left; t = box.top; r = box.right; b = box.bottom }
                        is Rect -> { l = box.left.toFloat(); t = box.top.toFloat(); r = box.right.toFloat(); b = box.bottom.toFloat() }
                        else -> return@guard
                    }
                    else -> return@guard
                }
                if (handleCanvasBox(c, l, t, r, b, -1f, paint)) {
                    p.result = null
                }
            }
        }
        try {
            XposedHelpers.findAndHookMethod(
                canvasCls, "drawRect",
                Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
                Paint::class.java, drawRectHook,
            )
        } catch (_: Throwable) {}
        try { XposedHelpers.findAndHookMethod(canvasCls, "drawRect", RectF::class.java, Paint::class.java, drawRectHook) } catch (_: Throwable) {}
        try { XposedHelpers.findAndHookMethod(canvasCls, "drawRect", Rect::class.java, Paint::class.java, drawRectHook) } catch (_: Throwable) {}

        // 3. drawRoundRect(float, float, float, float, rx, ry, Paint) & drawRoundRect(RectF, rx, ry, Paint)
        val drawRoundRectHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) = guard("ime drawRoundRect") {
                val c = p.thisObject as Canvas
                if (!prepareCanvasContext(c)) return@guard
                val paint = p.args[p.args.size - 1] as? Paint ?: return@guard
                if (paint.style == Paint.Style.STROKE) return@guard
                val l: Float; val t: Float; val r: Float; val b: Float; val rx: Float
                when (p.args.size) {
                    7 -> {
                        l = p.args[0] as Float; t = p.args[1] as Float
                        r = p.args[2] as Float; b = p.args[3] as Float
                        rx = min(p.args[4] as Float, p.args[5] as Float)
                    }
                    4 -> {
                        val box = p.args[0] as? RectF ?: return@guard
                        l = box.left; t = box.top; r = box.right; b = box.bottom
                        rx = min(p.args[1] as Float, p.args[2] as Float)
                    }
                    else -> return@guard
                }
                if (handleCanvasBox(c, l, t, r, b, rx, paint)) {
                    p.result = null
                }
            }
        }
        try {
            XposedHelpers.findAndHookMethod(
                canvasCls, "drawRoundRect",
                Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
                Paint::class.java, drawRoundRectHook,
            )
        } catch (_: Throwable) {}
        try {
            XposedHelpers.findAndHookMethod(
                canvasCls, "drawRoundRect",
                RectF::class.java, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
                Paint::class.java, drawRoundRectHook,
            )
        } catch (_: Throwable) {}

        // 4. Full-keyboard background bitmap draws inside KeyboardView.onDraw or software bake Canvas
        val drawBitmapRectHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) = guard("ime drawBitmap") {
                val c = p.thisObject as Canvas
                if (!prepareCanvasContext(c)) return@guard
                val state = drawCtx.state
                if (drawCtx.inPopup) return@guard
                val sw = activeWidthFor(c, state)
                val sh = activeHeightFor(c, state)
                if (sw <= 1f || sh <= 1f) return@guard
                val bmp = p.args[0] as? Bitmap ?: return@guard
                val dstL: Float; val dstT: Float; val dstR: Float; val dstB: Float
                when {
                    p.args.size == 4 && p.args[2] is Rect -> {
                        val dst = p.args[2] as Rect
                        dstL = dst.left.toFloat(); dstT = dst.top.toFloat(); dstR = dst.right.toFloat(); dstB = dst.bottom.toFloat()
                    }
                    p.args.size == 4 && p.args[2] is RectF -> {
                        val dst = p.args[2] as RectF
                        dstL = dst.left; dstT = dst.top; dstR = dst.right; dstB = dst.bottom
                    }
                    p.args.size == 3 && p.args[1] is android.graphics.Matrix -> {
                        tmpRectF.set(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
                        (p.args[1] as android.graphics.Matrix).mapRect(tmpRectF)
                        dstL = tmpRectF.left; dstT = tmpRectF.top; dstR = tmpRectF.right; dstB = tmpRectF.bottom
                    }
                    else -> {
                        dstL = (p.args[1] as? Float) ?: 0f
                        dstT = (p.args[2] as? Float) ?: 0f
                        dstR = dstL + bmp.width
                        dstB = dstT + bmp.height
                    }
                }
                val dstW = abs(dstR - dstL); val dstH = abs(dstB - dstT)
                val dp = drawCtx.dp
                val viewCls = drawCtx.view?.javaClass?.name ?: ""
                val isCandIconBg = viewCls.contains("Candidate", ignoreCase = true) &&
                    dstW in (32f * dp)..(110f * dp) && dstH in (32f * dp)..(80f * dp) &&
                    isUniformBackdropBitmap(bmp)
                if (isCandIconBg || (dstW >= sw * 0.78f && (dstH >= sh * 0.45f || dstH in (14f * dp)..(76f * dp)))) {
                    if (isUniformBackdropBitmap(bmp)) {
                        if (state != null) sampleBitmapLuminance(state, bmp)
                        if (traceBudget > 0) trace("skipBmpBg ${drawCtx.view?.javaClass?.simpleName ?: "swBmp"} ${dstW.toInt()}x${dstH.toInt()} bmp=${bmp.width}x${bmp.height}")
                        clearSoftwareRect(c, dstL, dstT, dstR, dstB)
                        p.result = null
                    } else if (traceBudget > 0) {
                        trace("keepBmp ${drawCtx.view?.javaClass?.simpleName ?: "swBmp"} ${dstW.toInt()}x${dstH.toInt()} bmp=${bmp.width}x${bmp.height}")
                    }
                }
            }
        }
        try {
            XposedHelpers.findAndHookMethod(
                canvasCls, "drawBitmap",
                Bitmap::class.java, Rect::class.java, Rect::class.java, Paint::class.java, drawBitmapRectHook,
            )
        } catch (_: Throwable) {}
        try {
            XposedHelpers.findAndHookMethod(
                canvasCls, "drawBitmap",
                Bitmap::class.java, Rect::class.java, RectF::class.java, Paint::class.java, drawBitmapRectHook,
            )
        } catch (_: Throwable) {}
        try {
            XposedHelpers.findAndHookMethod(
                canvasCls, "drawBitmap",
                Bitmap::class.java, Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, Paint::class.java, drawBitmapRectHook,
            )
        } catch (_: Throwable) {}
        try {
            XposedHelpers.findAndHookMethod(
                canvasCls, "drawBitmap",
                Bitmap::class.java, android.graphics.Matrix::class.java, Paint::class.java, drawBitmapRectHook,
            )
        } catch (_: Throwable) {}

        // 4b. Direct drawPatch(NinePatch, Rect/RectF, Paint)
        val drawPatchHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) = guard("ime drawPatch") {
                val c = p.thisObject as Canvas
                if (!prepareCanvasContext(c)) return@guard
                if (drawCtx.inPopup) return@guard
                val np = p.args[0] as? android.graphics.NinePatch ?: return@guard
                val dst = p.args[1]
                when (dst) {
                    is Rect -> tmpRect.set(dst)
                    is RectF -> tmpRect.set(dst.left.toInt(), dst.top.toInt(), dst.right.toInt(), dst.bottom.toInt())
                    else -> return@guard
                }
                if (tmpRect.isEmpty) return@guard
                val bmp = try { np.bitmap } catch (_: Throwable) { null }
                val sampled = if (bmp != null) sampleBitmapBoxColor(bmp) else NINEPATCH_NOT_BOX
                val paintColor = (p.args[2] as? Paint)?.colorFilter?.let { cf ->
                    (cf as? BlendModeColorFilter)?.color
                }
                val color = paintColor ?: (if (sampled != NINEPATCH_NOT_BOX) sampled else 0)
                if (handleNinePatchBox(c, tmpRect, color, sampled != NINEPATCH_NOT_BOX)) {
                    p.result = null
                }
            }
        }
        try {
            XposedHelpers.findAndHookMethod(
                canvasCls, "drawPatch",
                android.graphics.NinePatch::class.java, Rect::class.java, Paint::class.java, drawPatchHook,
            )
        } catch (_: Throwable) {}
        try {
            XposedHelpers.findAndHookMethod(
                canvasCls, "drawPatch",
                android.graphics.NinePatch::class.java, RectF::class.java, Paint::class.java, drawPatchHook,
            )
        } catch (_: Throwable) {}

        // 5. drawPath(Path, Paint) — catches rounded-rect keycaps & backdrop paths drawn via Path.
        try {
            XposedHelpers.findAndHookMethod(
                canvasCls,
                "drawPath",
                Path::class.java,
                Paint::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) = guard("ime drawPath") {
                        val c = p.thisObject as Canvas
                        if (!prepareCanvasContext(c)) return@guard
                        val path = p.args[0] as? Path ?: return@guard
                        val paint = p.args[1] as? Paint ?: return@guard
                        if (paint.style == Paint.Style.STROKE) return@guard
                        val color = paint.color
                        val alpha = if (paint.shader != null) paint.alpha else (color ushr 24)
                        if (alpha < 0x80) return@guard
                        path.computeBounds(tmpRectF, true)
                        val rw = tmpRectF.width(); val rh = tmpRectF.height()
                        val state = drawCtx.state
                        val dp = drawCtx.dp
                        val sw = activeWidthFor(c, state); val sh = activeHeightFor(c, state)
                        if (sw <= 1f || sh <= 1f) return@guard
                        if (!drawCtx.inPopup && rw >= sw * 0.78f && rh >= 14f * dp &&
                            (rh >= sh * 0.35f || rh <= 76f * dp || drawCtx.inExtract)
                        ) {
                            if (paint.shader == null && state != null) sampleColorLuminance(state, color, drawCtx.inExtract)
                            if (traceBudget > 0) trace("skipPathBg ${drawCtx.view?.javaClass?.simpleName ?: "swBmp"} ${rw.toInt()}x${rh.toInt()}")
                            clearSoftwareRect(c, tmpRectF.left, tmpRectF.top, tmpRectF.right, tmpRectF.bottom)
                            p.result = null
                            return@guard
                        }
                        @Suppress("DEPRECATION")
                        if (!drawCtx.inPopup && !drawCtx.inExtract &&
                            rw >= 28f * dp && rw <= sw * 0.68f &&
                            rh >= 32f * dp && rh <= 210f * dp &&
                            path.isConvex &&
                            !looksLikeInkGlyphColor(color, drawCtx.night)
                        ) {
                            val accent = if (paint.shader == null) saturatedOrNull(color) else null
                            val role = classifyColorToKeyRole(color, accent, drawCtx.night, state)
                            if (traceBudget > 0) trace("glassPathKey ${drawCtx.view?.javaClass?.simpleName ?: "swBmp"} ${rw.toInt()}x${rh.toInt()} role=$role")
                            paintGlassRun {
                                paintKeycap(
                                    c, tmpRectF, DEFAULT_KEY_RADIUS_DP * dp, role,
                                    pressed = false, active = false, accentRgb = accent,
                                    dp = dp, st = drawCtx.style, night = drawCtx.night,
                                )
                            }
                            p.result = null
                        }
                    }
                },
            )
        } catch (_: Throwable) {}
    }

    /**
     * Intercepts direct `Drawable.draw(Canvas)` calls inside custom Canvas-based IME KeyboardViews
     * (e.g., Sogou / Baidu / QQ / iFlytek skins drawing background/keycap `GradientDrawable`,
     * `ColorDrawable`, or `NinePatchDrawable` directly in `onDraw`).
     */
    private fun hookDrawableDraws() {
        // ColorDrawable.draw
        try {
            XposedHelpers.findAndHookMethod(
                ColorDrawable::class.java,
                "draw",
                Canvas::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) = guard("ime ColorDrawable") {
                        val c = p.args[0] as Canvas
                        if (!prepareCanvasContext(c)) return@guard
                        val d = p.thisObject as ColorDrawable
                        val b = d.bounds
                        if (b.isEmpty) return@guard
                        val color = d.color
                        if ((color ushr 24) < 0x60) return@guard
                        if (handleDrawableBox(c, b, -1f, color, d, isNinePatch = false)) {
                            p.result = null
                        }
                    }
                },
            )
        } catch (_: Throwable) {}

        // GradientDrawable.draw
        try {
            XposedHelpers.findAndHookMethod(
                GradientDrawable::class.java,
                "draw",
                Canvas::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) = guard("ime GradientDrawable") {
                        val c = p.args[0] as Canvas
                        if (!prepareCanvasContext(c)) return@guard
                        val d = p.thisObject as GradientDrawable
                        if (d.shape == GradientDrawable.LINE || d.shape == GradientDrawable.RING) return@guard
                        val b = d.bounds
                        if (b.isEmpty) return@guard
                        val color = extractSolidColor(d) ?: return@guard
                        if ((color ushr 24) < 0x60) return@guard
                        val r = extractCornerRadius(d)
                        if (handleDrawableBox(c, b, r, color, d, isNinePatch = false)) {
                            p.result = null
                        }
                    }
                },
            )
        } catch (_: Throwable) {}

        // NinePatchDrawable.draw
        try {
            XposedHelpers.findAndHookMethod(
                NinePatchDrawable::class.java,
                "draw",
                Canvas::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) = guard("ime NinePatchDrawable") {
                        val c = p.args[0] as Canvas
                        if (!prepareCanvasContext(c)) return@guard
                        val d = p.thisObject as NinePatchDrawable
                        val b = d.bounds
                        if (b.isEmpty) return@guard
                        val sampled = sampleNinePatchSolidColor(d)
                        val color = extractSolidColor(d) ?: (if (sampled != NINEPATCH_NOT_BOX) sampled else 0)
                        if (handleDrawableBox(c, b, -1f, color, d, isNinePatch = true, isSolidNinePatch = (sampled != NINEPATCH_NOT_BOX))) {
                            p.result = null
                        }
                    }
                },
            )
        } catch (_: Throwable) {}

        // BitmapDrawable.draw — suppresses full-keyboard skin wallpapers drawn directly in onDraw or software bake.
        try {
            XposedHelpers.findAndHookMethod(
                android.graphics.drawable.BitmapDrawable::class.java,
                "draw",
                Canvas::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) = guard("ime BitmapDrawable") {
                        val c = p.args[0] as Canvas
                        if (!prepareCanvasContext(c)) return@guard
                        val state = drawCtx.state
                        if (drawCtx.inPopup) return@guard
                        val d = p.thisObject as android.graphics.drawable.BitmapDrawable
                        val b = d.bounds
                        if (b.isEmpty) return@guard
                        val sw = activeWidthFor(c, state); val sh = activeHeightFor(c, state)
                        if (sw <= 1f || sh <= 1f) return@guard
                        val dp = drawCtx.dp
                        val viewCls = drawCtx.view?.javaClass?.name ?: ""
                        val isCandSubBox = viewCls.contains("Candidate", ignoreCase = true) &&
                            b.width().toFloat() in (32f * dp)..(110f * dp) && b.height().toFloat() in (32f * dp)..(80f * dp)
                        if (isCandSubBox || (b.width() >= sw * 0.78f && (b.height() >= sh * 0.40f || b.height().toFloat() in (14f * dp)..(76f * dp)))) {
                            val bmp = d.bitmap
                            if (bmp == null || isUniformBackdropBitmap(bmp)) {
                                if (bmp != null && state != null) sampleBitmapLuminance(state, bmp)
                                if (traceBudget > 0) trace("skipBmpDrawBg ${drawCtx.view?.javaClass?.simpleName ?: "swBmp"} ${b.width()}x${b.height()}")
                                clearSoftwareRect(c, b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
                                p.result = null
                            }
                        }
                    }
                },
            )
        } catch (_: Throwable) {}
    }

    /**
     * Evaluates a Canvas-drawn box (`drawRect` / `drawRoundRect`) during an active IME View draw.
     * Returns `true` if handled (either suppressed as backdrop slab or repainted as a Liquid Glass keycap).
     */
    private fun handleCanvasBox(
        c: Canvas,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        rx: Float,
        paint: Paint,
    ): Boolean {
        val state = drawCtx.state
        val dp = drawCtx.dp
        val x1 = min(l, r); val y1 = min(t, b); val x2 = max(l, r); val y2 = max(t, b)
        val rw = x2 - x1; val rh = y2 - y1
        if (rw <= 2f || rh <= 2f) return false

        val color = paint.color
        val alpha = if (paint.shader != null) paint.alpha else (color ushr 24)
        // WeType varies shadow opacity by theme. Its underlay is a key-wide strip
        // one dp taller than the corner diameter, below the 22dp key height cutoff.
        if (hostPkg == "com.tencent.wetype" && !drawCtx.inPopup && !drawCtx.inExtract &&
            rx >= 3f * dp && rw >= 18f * dp && rh < 22f * dp &&
            abs(rh - 2f * rx - dp) <= 1.5f && paint.shader == null &&
            alpha in 1..254 && (color and 0x00FFFFFF) == 0 &&
            drawCtx.view?.javaClass?.simpleName?.endsWith("Keyboard") == true
        ) {
            if (traceBudget > 0) trace("wetShadow ${rw.toInt()}x${rh.toInt()} #${Integer.toHexString(color)}")
            return true
        }
        if (alpha < 0x78) return false

        // Popup window key-preview / long-press popup body.
        if (drawCtx.inPopup) {
            if (rx >= 2f * dp && rw >= 30f * dp && rh >= 32f * dp) {
                tmpRectF.set(x1, y1, x2, y2)
                paintGlassRun {
                    paintKeycap(
                        c, tmpRectF, max(rx, 14f * dp), Role.POPUP,
                        pressed = false, active = false, accentRgb = null,
                        dp = dp, st = drawCtx.style, night = drawCtx.night,
                    )
                }
                return true
            }
            return false
        }

        val sw = activeWidthFor(c, state)
        val sh = activeHeightFor(c, state)
        if (sw <= 1f || sh <= 1f) return false

        // 1. Suppress opaque keyboard / toolbar / bottom-strip backdrop slabs.
        val isFullBackdrop = rw >= sw * 0.78f && rh >= 14f * dp &&
            (rh >= sh * 0.35f || rh <= 76f * dp || drawCtx.inExtract)
        if (isFullBackdrop) {
            if (paint.shader == null && state != null) sampleColorLuminance(state, color, drawCtx.inExtract)
            if (traceBudget > 0) {
                trace("skipBox ${drawCtx.view?.javaClass?.simpleName ?: "swBmp"} ${rw.toInt()}x${rh.toInt()} rx=${rx.toInt()} #${Integer.toHexString(color)}")
            }
            clearSoftwareRect(c, x1, y1, x2, y2)
            return true
        }

        // 1b. Suppress opaque square sub-boxes inside toolbar / candidate bar (e.g. Sogou collapse arrow).
        val viewCls = drawCtx.view?.javaClass?.name ?: ""
        if (!drawCtx.inExtract && rx < 4f * dp &&
            (viewCls.contains("Candidate", ignoreCase = true) || viewCls.contains("Toolbar", ignoreCase = true)) &&
            rw in (32f * dp)..(110f * dp) && rh in (32f * dp)..(80f * dp)
        ) {
            if (traceBudget > 0) trace("skipCandRect ${drawCtx.view?.javaClass?.simpleName} ${rw.toInt()}x${rh.toInt()}")
            clearSoftwareRect(c, x1, y1, x2, y2)
            return true
        }

        // 2. Transform rounded keycap rects inside the keyboard body into Liquid Glass keycaps.
        if (!drawCtx.inExtract && rx >= 1.5f * dp &&
            rw >= 18f * dp && rw <= sw * 0.68f &&
            rh >= 22f * dp && rh <= 210f * dp
        ) {
            val accent = if (paint.shader == null) saturatedOrNull(color) else null
            val role = classifyColorToKeyRole(color, accent, drawCtx.night, state)
            tmpRectF.set(x1, y1, x2, y2)
            val rad = max(rx, MIN_KEY_RADIUS_DP * dp)
            if (traceBudget > 0) {
                trace("glassKey ${drawCtx.view?.javaClass?.simpleName ?: "swBmp"} ${rw.toInt()}x${rh.toInt()} role=$role #${Integer.toHexString(color)}")
            }
            clearSoftwareRect(c, x1, y1, x2, y2)
            paintGlassRun {
                paintKeycap(
                    c, tmpRectF, rad, role,
                    pressed = false, active = false, accentRgb = accent,
                    dp = dp, st = drawCtx.style, night = drawCtx.night,
                )
            }
            return true
        }

        return false
    }

    private fun handleDrawableBox(
        c: Canvas,
        b: Rect,
        radiusPx: Float,
        color: Int,
        d: Drawable,
        isNinePatch: Boolean,
        isSolidNinePatch: Boolean = false,
    ): Boolean {
        val state = drawCtx.state
        if (drawCtx.inPopup) return false
        val dp = drawCtx.dp
        val sw = activeWidthFor(c, state)
        val sh = activeHeightFor(c, state)
        if (sw <= 1f || sh <= 1f) return false
        val rw = b.width().toFloat()
        val rh = b.height().toFloat()

        // Large nine-key mode splits the opaque candidate skin across the logo and toolbar.
        // Neither piece reaches the full-width backdrop threshold.
        val view = drawCtx.view
        if (isSogou && !drawCtx.inExtract && view != null && rw >= sw * 0.30f &&
            ((isNinePatch && rh in (32f * dp)..(80f * dp)) ||
                (d is ColorDrawable && rh in (8f * dp)..(16f * dp))) &&
            rw >= view.width * 0.70f &&
            view.javaClass.simpleName in SOGOU_CANDIDATE_VIEWS
        ) return true

        // 1. Suppress full-keyboard / toolbar / bottom-strip opaque drawable backdrops.
        val isFullBackdrop = rw >= sw * 0.78f && rh >= 8f * dp &&
            (rh >= sh * 0.35f || rh <= 76f * dp || drawCtx.inExtract)
        if (isFullBackdrop) {
            if (color != 0 && state != null) sampleColorLuminance(state, color, drawCtx.inExtract)
            if (traceBudget > 0) {
                trace("skipDrawBg ${drawCtx.view?.javaClass?.simpleName ?: "swBmp"} ${d.javaClass.simpleName} ${rw.toInt()}x${rh.toInt()}")
            }
            clearSoftwareRect(c, b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
            return true
        }

        // 1b. Suppress opaque background slabs on toolbar / candidate bar sub-buttons (e.g. Sogou collapse arrow box).
        val viewCls = drawCtx.view?.javaClass?.name ?: ""
        if ((viewCls.contains("Candidate", ignoreCase = true) || viewCls.contains("Toolbar", ignoreCase = true)) &&
            rw in (32f * dp)..(110f * dp) && rh in (32f * dp)..(80f * dp) &&
            (!isNinePatch || isSolidNinePatch)
        ) {
            if (traceBudget > 0) trace("skipCandBox ${drawCtx.view?.javaClass?.simpleName} ${d.javaClass.simpleName} ${rw.toInt()}x${rh.toInt()}")
            clearSoftwareRect(c, b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
            return true
        }

        // 2. Transform key-sized GradientDrawable / ColorDrawable / uniform-box NinePatchDrawable keycaps.
        val keySizeOk = !drawCtx.inExtract &&
            rw >= 20f * dp && rw <= sw * 0.68f &&
            rh >= 24f * dp && rh <= 240f * dp
        val shapeOk = if (isNinePatch) {
            isSolidNinePatch && color != 0 && !looksLikeInkGlyphColor(color, drawCtx.night)
        } else {
            radiusPx >= 1.5f * dp || (d is GradientDrawable && d.shape == GradientDrawable.OVAL)
        }
        if (keySizeOk && shapeOk) {
            val accent = saturatedOrNull(color)
            val role = classifyColorToKeyRole(color, accent, drawCtx.night, state)
            tmpRectF.set(b)
            // QQ's bitmap and Sogou's nine-key patches include the gutter. Inset
            // only the painted face and still clear the entire cached cell below.
            if (hostPkg == "com.tencent.qqpinyin" && isNinePatch && !c.isHardwareAccelerated) {
                tmpRectF.inset(2.5f * dp, 3.5f * dp)
            } else if (isSogou && isNinePatch && view?.javaClass?.simpleName == "KeyboardRootComponentView" &&
                rw >= 54f * dp && rh >= 38f * dp
            ) {
                tmpRectF.inset(3f * dp, 3f * dp)
            } else if (isNinePatch && d.getPadding(padRect)) {
                val maxPadX = (rw * 0.14f).toInt()
                val maxPadY = (rh * 0.14f).toInt()
                val pl = padRect.left.coerceIn(0, maxPadX)
                val pt = padRect.top.coerceIn(0, maxPadY)
                val pr = padRect.right.coerceIn(0, maxPadX)
                val pb = padRect.bottom.coerceIn(0, maxPadY)
                if (pl + pr < rw * 0.35f && pt + pb < rh * 0.35f) {
                    tmpRectF.set(b.left + pl.toFloat(), b.top + pt.toFloat(), b.right - pr.toFloat(), b.bottom - pb.toFloat())
                }
            }
            val rad = if (radiusPx == Float.MAX_VALUE) min(tmpRectF.width(), tmpRectF.height()) / 2f
            else if (radiusPx > 0.5f) max(radiusPx, MIN_KEY_RADIUS_DP * dp)
            else DEFAULT_KEY_RADIUS_DP * dp
            val pressed = hasPressedState(d)
            if (traceBudget > 0) {
                trace("glassDrawKey ${drawCtx.view?.javaClass?.simpleName ?: "swBmp"} ${d.javaClass.simpleName} ${rw.toInt()}x${rh.toInt()} role=$role #${Integer.toHexString(color)}")
            }
            clearSoftwareRect(c, b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
            paintGlassRun {
                paintKeycap(
                    c, tmpRectF, rad, role,
                    pressed = pressed, active = false, accentRgb = accent,
                    dp = dp, st = drawCtx.style, night = drawCtx.night,
                )
            }
            return true
        }

        if (isNinePatch && traceBudget > 0 && rw >= 20f * dp && rh >= 24f * dp) {
            trace("9patchSkip ${drawCtx.view?.javaClass?.simpleName ?: "swBmp"} ${rw.toInt()}x${rh.toInt()} solid=$isSolidNinePatch #${Integer.toHexString(color)}")
        }
        return false
    }

    private fun handleNinePatchBox(c: Canvas, b: Rect, color: Int, isSolidBox: Boolean): Boolean {
        val state = drawCtx.state
        val dp = drawCtx.dp
        val sw = activeWidthFor(c, state); val sh = activeHeightFor(c, state)
        if (sw <= 1f || sh <= 1f) return false
        val rw = b.width().toFloat(); val rh = b.height().toFloat()
        if (rw >= sw * 0.78f && rh >= 8f * dp && (rh >= sh * 0.35f || rh <= 76f * dp || drawCtx.inExtract)) {
            if (color != 0 && state != null) sampleColorLuminance(state, color, drawCtx.inExtract)
            if (traceBudget > 0) trace("skipPatchBg ${drawCtx.view?.javaClass?.simpleName ?: "swBmp"} ${rw.toInt()}x${rh.toInt()}")
            clearSoftwareRect(c, b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
            return true
        }
        if (!drawCtx.inExtract && isSolidBox && color != 0 &&
            rw >= 20f * dp && rw <= sw * 0.68f && rh >= 24f * dp && rh <= 210f * dp &&
            !looksLikeInkGlyphColor(color, drawCtx.night)
        ) {
            val accent = saturatedOrNull(color)
            val role = classifyColorToKeyRole(color, accent, drawCtx.night, state)
            tmpRectF.set(b)
            if (traceBudget > 0) trace("glassPatchKey ${drawCtx.view?.javaClass?.simpleName ?: "swBmp"} ${rw.toInt()}x${rh.toInt()} role=$role #${Integer.toHexString(color)}")
            clearSoftwareRect(c, b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
            paintGlassRun {
                paintKeycap(
                    c, tmpRectF, DEFAULT_KEY_RADIUS_DP * dp, role,
                    pressed = false, active = false, accentRgb = accent,
                    dp = dp, st = drawCtx.style, night = drawCtx.night,
                )
            }
            return true
        }
        return false
    }

    private inline fun paintGlassRun(block: () -> Unit) {
        val prev = paintingGlass
        paintingGlass = true
        try {
            block()
        } finally {
            paintingGlass = prev
        }
    }

    private fun hookForeground() {
        XposedHelpers.findAndHookMethod(
            View::class.java,
            "onDrawForeground",
            Canvas::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) = guard("ime onDrawForeground") {
                    if (!on()) return@guard
                    val v = p.thisObject as View
                    if (v.parent is View) return@guard
                    if ((!isImeRoot(v) && !isFloatingImeWindow(v)) || GlassAccessibility.reducedTransparency(v.context)) return@guard
                    val c = p.args[0] as Canvas
                    p.setObjectExtra("clip", c.save())
                    c.clipRect(0f, 0f, 0f, 0f)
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
                override fun afterHookedMethod(p: MethodHookParam) = guard("ime window vis") {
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

    private fun hookImeLifecycle() {
        val hideHook = object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) = guard("ime hide") {
                hideAllBlursAndInvalidate()
            }
        }
        try { XposedHelpers.findAndHookMethod(InputMethodService::class.java, "onWindowHidden", hideHook) } catch (_: Throwable) {}
        try { XposedHelpers.findAndHookMethod(InputMethodService::class.java, "hideWindow", hideHook) } catch (_: Throwable) {}
    }

    // ---- Root, Window & Mode detection ----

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

    private fun isImeRoot(root: View): Boolean {
        val lp = root.layoutParams as? WindowManager.LayoutParams ?: return false
        return lp.type == WindowManager.LayoutParams.TYPE_INPUT_METHOD
    }

    /** Detects a separate floating keyboard window (used by several third-party Chinese IMEs). */
    private fun isFloatingImeWindow(root: View): Boolean {
        val lp = root.layoutParams as? WindowManager.LayoutParams ?: return false
        val t = lp.type
        if (t != WindowManager.LayoutParams.TYPE_APPLICATION_PANEL &&
            t != WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL &&
            t != WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG &&
            t != WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY &&
            t != WindowManager.LayoutParams.TYPE_INPUT_METHOD_DIALOG
        ) return false
        val dp = root.resources.displayMetrics.density
        return root.width >= (200f * dp) && root.height >= (150f * dp)
    }

    /** Detects small key-preview / long-press popup windows inside the IME process. */
    private fun isImePopupWindow(root: View): Boolean {
        val lp = root.layoutParams as? WindowManager.LayoutParams ?: return false
        val t = lp.type
        if (t != WindowManager.LayoutParams.TYPE_APPLICATION_PANEL &&
            t != WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL &&
            t != WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG
        ) return false
        val dp = root.resources.displayMetrics.density
        return root.width > 0 && root.height > 0 && (root.width < 200f * dp || root.height < 150f * dp)
    }

    private fun stateOf(decor: View): RootState = roots.getOrPut(decor) { RootState(decor) }

    private var flyGridId = -1
    private var flySpeechId = -1

    // Reuse the live sheet behind the speech overlay. Keep the keyboard laid out
    // and receiving the original long press, hiding only its visual layer.
    private fun updateFlySpeech(state: RootState) {
        val decor = state.decor
        if (flyGridId == -1) {
            flyGridId = decor.resources.getIdentifier("input_content_linearlayout", "id", hostPkg)
            flySpeechId = decor.resources.getIdentifier("space_speech_menus", "id", hostPkg)
        }
        if (flyGridId <= 0 || flySpeechId <= 0) return
        val menu = decor.findViewById<View>(flySpeechId)
        val grid = if (menu?.isShown == true && menu.width > 0 && menu.height > 0)
            decor.findViewById<View>(flyGridId) else null
        state.coveredGrid.cover(grid)
    }

    private var doubaoBoardId = -1

    // Doubao mounts its toolbox above both the cached key bitmap and the candidate bar.
    private fun updateDoubaoToolbox(state: RootState) {
        val decor = state.decor
        if (doubaoBoardId == -1) {
            doubaoBoardId = decor.resources.getIdentifier("keyboard_main_container_area", "id", hostPkg)
        }
        val board = if (doubaoBoardId > 0) decor.findViewById<View>(doubaoBoardId) as? ViewGroup else null
        var grid: View? = null
        var toolbar: View? = null
        var open = false
        if (board != null && board.isShown) {
            for (i in 0 until board.childCount) {
                val child = board.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                when (child.javaClass.simpleName) {
                    "KeyboardView" -> grid = child
                    "CandidateToolbarHostLayout" -> toolbar = child
                    "ToolboxKeyboardView" -> open = child.alpha > 0f && child.width > 0 && child.height > 0
                }
            }
        }
        state.coveredGrid.cover(if (open) grid else null)
        state.coveredToolbar.cover(if (open) toolbar else null)
    }

    private fun ensurePreDraw(state: RootState, isFloatWin: Boolean) {
        if (state.preDrawInstalled) return
        state.preDrawInstalled = true
        val decor = state.decor
        decor.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                guard("ime preDraw") {
                    if (!decor.isAttachedToWindow || decor.visibility != View.VISIBLE || !decor.isShown) {
                        if (!state.lastL.isNaN()) {
                            state.hideAll()
                            decor.invalidate()
                        }
                        return@guard
                    }
                    if (!on() || GlassAccessibility.reducedTransparency(decor.context)) {
                        if (!state.lastL.isNaN()) {
                            if (!isFloatWin) restoreNavBarWindow(decor)
                            state.hideAll()
                            decor.invalidate()
                        }
                        return@guard
                    }
                    val dp = decor.resources.displayMetrics.density
                    val mode = computeSheetBounds(state, isFloatWin, dp, sheetRect)
                    if (sheetRect.width() <= 40f * dp || sheetRect.height() <= 40f * dp) {
                        if (!state.lastL.isNaN()) {
                            state.hideAll()
                            decor.invalidate()
                        }
                        return@guard
                    }
                    if (!isFloatWin) when (hostPkg) {
                        "com.iflytek.inputmethod" -> updateFlySpeech(state)
                        "com.bytedance.android.doubaoime" -> updateDoubaoToolbox(state)
                    }
                    val hasExt = !isFloatWin && computeExtractBounds(state, sheetRect.top, dp, extractRect)
                    val extMoved = if (hasExt) {
                        state.lastExtL.isNaN() ||
                            abs(extractRect.left - state.lastExtL) > 0.5f ||
                            abs(extractRect.top - state.lastExtT) > 0.5f ||
                            abs(extractRect.right - state.lastExtR) > 0.5f ||
                            abs(extractRect.bottom - state.lastExtB) > 0.5f
                    } else {
                        !state.lastExtL.isNaN()
                    }
                    val a = resolveKeyboardAlpha(state, isFloatWin)
                    val moved = state.lastL.isNaN() ||
                        abs(sheetRect.left - state.lastL) > 0.5f ||
                        abs(sheetRect.top - state.lastT) > 0.5f ||
                        abs(sheetRect.right - state.lastR) > 0.5f ||
                        abs(sheetRect.bottom - state.lastB) > 0.5f ||
                        abs(a - state.lastAlpha) > 0.01f ||
                        mode != state.lastMode ||
                        extMoved
                    if (moved) decor.invalidate()
                }
                return true
            }
        })
    }

    private fun findInputArea(state: RootState): View? {
        state.inputAreaRef?.get()?.let { cached ->
            if (cached.isAttachedToWindow && cached.rootView === state.decor) return cached
        }
        val found = state.decor.findViewById<View>(android.R.id.inputArea)
        state.inputAreaRef = found?.let { WeakReference(it) }
        return found
    }

    private fun findCandArea(state: RootState): View? {
        state.candAreaRef?.get()?.let { cached ->
            if (cached.isAttachedToWindow && cached.rootView === state.decor) return cached
        }
        val found = state.decor.findViewById<View>(android.R.id.candidatesArea)
        state.candAreaRef = found?.let { WeakReference(it) }
        return found
    }

    private fun findNavBar(state: RootState): View? {
        state.navRef?.get()?.let { cached ->
            if (cached.isAttachedToWindow && cached.rootView === state.decor && cached.visibility == View.VISIBLE && cached.height > 0) {
                return cached
            }
        }
        val decor = state.decor as? ViewGroup ?: return null
        var fallback: View? = null
        for (i in 0 until decor.childCount) {
            val child = decor.getChildAt(i)
            val cls = child.javaClass.name
            if (cls.endsWith("NavigationBarFrame")) {
                if (child.visibility == View.VISIBLE && child.height > 0) {
                    state.navRef = WeakReference(child)
                    return child
                }
                fallback = child
            } else if (fallback == null && child.id == android.R.id.navigationBarBackground &&
                child.visibility == View.VISIBLE && child.height > 0
            ) {
                fallback = child
            }
        }
        if (fallback != null) state.navRef = WeakReference(fallback)
        return fallback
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

    private fun isInsideExtractArea(v: View, root: View): Boolean {
        var cur: View? = v
        var steps = 0
        while (cur != null && cur !== root && steps < 10) {
            if (cur.id == android.R.id.extractArea || (fullscreenAreaId != 0 && cur.id == fullscreenAreaId)) return true
            if (isExtractLayoutClass(cur.javaClass.name)) return true
            cur = cur.parent as? View
            steps++
        }
        return false
    }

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

    /**
     * Descends through transparent full-screen wrapper containers inside `inputArea` to find the
     * tight visible keyboard bounds (handling both docked portrait/landscape and floating cards).
     */
    private fun computeTightKeyboardContent(container: View, decor: View, dp: Float, out: RectF): View? {
        if (!container.isShown || container.width <= 0 || container.height <= 0 || container.alpha <= 0.01f) {
            out.setEmpty()
            return null
        }
        // Walk down single-child or full-screen transparent wrapper layers.
        var target = container
        for (depth in 0 until 6) {
            val vg = target as? ViewGroup ?: break
            var bestChild: View? = null
            var visibleCount = 0
            for (i in 0 until vg.childCount) {
                val ch = vg.getChildAt(i)
                if (ch.visibility != View.VISIBLE || ch.width <= 0 || ch.height <= 0 || ch.alpha <= 0.01f) continue
                if (ch.width < 24f * dp || ch.height < 24f * dp) continue
                visibleCount++
                if (bestChild == null || (ch.width.toLong() * ch.height) > (bestChild.width.toLong() * bestChild.height)) {
                    bestChild = ch
                }
            }
            if (visibleCount == 0) {
                out.setEmpty()
                return null
            }
            if (visibleCount == 1 && bestChild != null) {
                target = bestChild
                continue
            }
            // If target spans nearly the entire decor height (>80%) with no background, compute union of
            // its visible non-fullscreen children (typical in-window floating keyboard container).
            val targetNearFull = target.height >= decor.height * 0.80f && target.background == null
            if (targetNearFull) {
                var uL = Float.MAX_VALUE; var uT = Float.MAX_VALUE
                var uR = -Float.MAX_VALUE; var uB = -Float.MAX_VALUE
                var primary: View? = null
                for (i in 0 until vg.childCount) {
                    val ch = vg.getChildAt(i)
                    if (ch.visibility != View.VISIBLE || ch.width <= 0 || ch.height <= 0 || ch.alpha <= 0.01f) continue
                    // Skip full-screen invisible touch interceptors.
                    if (ch.height >= decor.height * 0.80f && ch.background == null && (ch !is ViewGroup || ch.childCount == 0)) continue
                    if (boundsInAncestor(ch, decor, tmpRectF)) {
                        uL = min(uL, tmpRectF.left); uT = min(uT, tmpRectF.top)
                        uR = max(uR, tmpRectF.right); uB = max(uB, tmpRectF.bottom)
                        if (primary == null || (ch.width.toLong() * ch.height) > (primary.width.toLong() * primary.height)) {
                            primary = ch
                        }
                    }
                }
                if (uL < uR && uT < uB) {
                    out.set(uL, uT, uR, uB)
                    return primary ?: target
                }
            }
            break
        }
        return if (boundsInAncestor(target, decor, out)) target else null
    }

    private fun computeSheetBounds(state: RootState, isFloatWin: Boolean, dp: Float, out: RectF): Mode {
        val decor = state.decor
        if (isFloatWin) {
            out.set(0f, 0f, decor.width.toFloat(), decor.height.toFloat())
            return Mode.FLOATING
        }
        val inputArea = findInputArea(state)
        var contentView: View? = null
        contentRect.setEmpty()
        if (inputArea != null && inputArea.isShown && inputArea.width > 0 && inputArea.height > 0) {
            contentView = computeTightKeyboardContent(inputArea, decor, dp, contentRect)
        }
        // Some IMEs (QQ Pinyin) place the entire keyboard inside #candidatesArea, and others (Baidu)
        // place the toolbar inside #candidatesArea directly above #inputArea.
        val candArea = findCandArea(state)
        if (candArea != null && candArea.isShown && candArea.width > 0 && candArea.height > 0) {
            val candView = computeTightKeyboardContent(candArea, decor, dp, candRect)
            if (candView != null && candRect.width() > 40f * dp && candRect.height() > 24f * dp &&
                candRect.height() < decor.height * 0.85f
            ) {
                if (contentRect.isEmpty) {
                    contentRect.set(candRect)
                    contentView = candView
                } else if (candRect.bottom >= contentRect.top - 16f * dp && candRect.top < contentRect.top) {
                    contentRect.union(candRect)
                }
            }
        }
        // Some IMEs (Baidu SceneLayout) also attach a keyboard-sized backdrop sibling directly on DecorView
        // spanning both toolbar and keyboard body.
        if (decor is ViewGroup) {
            for (i in 0 until decor.childCount) {
                val ch = decor.getChildAt(i)
                if (ch.visibility != View.VISIBLE || ch.width <= 0 || ch.height <= 0) continue
                val cname = ch.javaClass.name
                if (cname.endsWith("NavigationBarFrame") || cname == "android.widget.LinearLayout" ||
                    cname == "android.widget.FrameLayout" ||
                    ch.id == android.R.id.navigationBarBackground || ch.id == android.R.id.statusBarBackground
                ) continue
                if (ch.height < decor.height * 0.85f && ch.width >= 60f * dp && ch.height >= 60f * dp &&
                    boundsInAncestor(ch, decor, tmpRectF)
                ) {
                    if (contentRect.isEmpty) {
                        contentRect.set(tmpRectF)
                        contentView = ch
                    } else if (tmpRectF.bottom >= contentRect.top - 16f * dp && tmpRectF.top <= contentRect.bottom + 16f * dp) {
                        contentRect.union(tmpRectF)
                    }
                }
            }
        }
        if (contentView == null || contentRect.width() <= 40f * dp || contentRect.height() <= 40f * dp) {
            out.setEmpty()
            return Mode.PORTRAIT
        }
        val nav = findNavBar(state)
        val navVisible = nav != null && nav.visibility == View.VISIBLE && nav.height > 0 &&
            boundsInAncestor(nav, decor, navRect)

        val floatingByGeom = (decor.height - contentRect.bottom > 24f * dp && (!navVisible || contentRect.bottom < navRect.top - 20f * dp)) ||
            (contentRect.width() < decor.width * 0.90f && contentRect.left > 12f * dp && (decor.width - contentRect.right) > 12f * dp)

        val mode = when {
            floatingByGeom -> Mode.FLOATING
            decor.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
                decor.width > decor.height -> Mode.LANDSCAPE
            else -> Mode.PORTRAIT
        }

        out.set(contentRect)
        if (mode != Mode.FLOATING) {
            if (navVisible &&
                navRect.top >= contentRect.bottom - 10f * dp &&
                navRect.top <= contentRect.bottom + 14f * dp &&
                navRect.right > contentRect.left && navRect.left < contentRect.right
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
            // Suppress stock hardware elevation on floating card when switching back.
            stockElevation.remove(contentView)?.let { if (contentView.elevation == 0f) contentView.elevation = it }
        } else {
            if (contentView.elevation != 0f) {
                if (!stockElevation.containsKey(contentView)) stockElevation[contentView] = contentView.elevation
                contentView.elevation = 0f
            }
        }
        out.left = out.left.coerceIn(0f, decor.width.toFloat())
        out.top = out.top.coerceIn(0f, decor.height.toFloat())
        out.right = out.right.coerceIn(out.left, decor.width.toFloat())
        out.bottom = out.bottom.coerceIn(out.top, decor.height.toFloat())
        return mode
    }

    private fun resolveKeyboardAlpha(state: RootState, isFloatWin: Boolean): Float {
        if (isFloatWin) return state.decor.alpha.coerceIn(0f, 1f)
        val ia = findInputArea(state) ?: return 1f
        return (state.decor.alpha * ia.alpha).coerceIn(0f, 1f)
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
        val gap = 4f * dp
        if (sheetTop > 0f && out.bottom > sheetTop - gap && out.height() > 56f * dp) {
            out.bottom = (sheetTop - gap).coerceAtLeast(out.top)
        }
        return out.width() > 2f && out.height() > 2f
    }

    // ---- Main Sheet Rendering (DecorView) ----

    private fun drawKeyboardBackdrop(state: RootState, c: Canvas, isFloatWin: Boolean) {
        val decor = state.decor
        if (decor.visibility != View.VISIBLE || !decor.isShown) {
            state.hideAll()
            return
        }
        val dp = decor.resources.displayMetrics.density
        val mode = computeSheetBounds(state, isFloatWin, dp, sheetRect)
        if (sheetRect.width() <= 40f * dp || sheetRect.height() <= 40f * dp) {
            state.hideAll()
            return
        }
        val alpha = resolveKeyboardAlpha(state, isFloatWin)
        if (alpha <= 0.01f) {
            state.hideAll()
            return
        }

        state.activeSheetW = sheetRect.width()
        state.activeSheetH = sheetRect.height()
        state.activeSheetTop = sheetRect.top
        state.activeSheetBottom = sheetRect.bottom
        state.activeMode = mode

        val night = resolveNight(decor.context, state)
        lastKnownSheetW = state.activeSheetW
        lastKnownSheetH = state.activeSheetH
        lastKnownNight = night
        lastKnownState = WeakReference(state)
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

        paintGlassRun {
            if (mode == Mode.FLOATING && !isFloatWin) {
                drawFloatingShadow(c, sheetRect, r, dp, night, alpha)
            }
            val blurred = drawBlurRegion(decor, state.sheetBlur, c, sheetRect, radii, blurPx, sat, alpha255)
            val bodyTint = resolveSheetTint(st, night, blurred, alpha)
            val spec = Looks.specular(Surface.KEYBOARD) * st.glow * alpha
            skin.drawPanel(c, sheetRect, radii, bodyTint, spec, dp, st)

            // Fullscreen landscape extract text input area above the keyboard.
            val hasExtract = !isFloatWin && computeExtractBounds(state, sheetRect.top, dp, extractRect)
            if (hasExtract) {
                val extNight = resolveExtractNight(decor.context, state)
                val extSt = GlassSettings[Surface.KEYBOARD, extNight]
                val extCornerDp = if (extSt.cornerDp >= 0) extSt.cornerDp.toFloat() else CORNER_LANDSCAPE_DP
                val maxExtSafe = (min(extractRect.width(), extractRect.height()) / 2f - 1f).coerceAtLeast(0f)
                val er = (extCornerDp * dp).coerceIn(0f, maxExtSafe)
                val topR = if (extractRect.top > 4f * dp) er else 0f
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
            val fallback = if (Looks.dark(night)) FALLBACK_SHEET_NIGHT else Looks.KEYBOARD_FALLBACK_DAY
            Looks.body(Surface.KEYBOARD, st, night, builtIn = fallback)
        }
        return scaleAlpha(base, alpha)
    }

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
            Log.w(TAG, "ime [$hostPkg] live blur unavailable (${t.javaClass.simpleName})")
            false
        }
    }

    // ---- View classification ----

    private fun isExtractLayoutClass(cls: String): Boolean =
        cls.endsWith(".ExtractEditLayout") ||
            cls.endsWith(".ExtractTextLayout") ||
            cls.endsWith(".EmojiExtractTextLayout") ||
            cls.contains("ExtractTextLayout") ||
            cls.contains("ExtractEditLayout")

    // The toolkit clips its pager to the outline of its background. Skipping the
    // initial background draw can leave that outline empty until the next layout.
    private fun isSogouToolkit(v: View?) =
        isSogou && v?.javaClass?.simpleName == "ToolkitBounceContainer"

    private fun classifyBackgroundView(
        v: View,
        bg: Drawable,
        root: View,
        state: RootState?,
        inPopupWindow: Boolean,
    ): Role {
        if (isSogouToolkit(v)) return Role.NONE
        if (inPopupWindow) {
            if (v === root) return Role.CLEAR
            val dp = v.resources.displayMetrics.density
            if (v.width >= 28f * dp && v.height >= 28f * dp && isDrawableVisible(bg)) {
                return Role.POPUP
            }
            return Role.NONE
        }

        val cls = v.javaClass.name
        val parentView = v.parent as? View
        if (isSogou && cls.endsWith(".IMEInputCandidateViewContainer")) return Role.CLEAR

        // 1. Window root & framework IME containers.
        if (v === root) return Role.CLEAR
        if (parentView === root || parentView?.id == android.R.id.content) {
            if (v.id != android.R.id.inputExtractEditText && v.id != android.R.id.inputExtractAction) {
                return Role.CLEAR
            }
        }
        if (cls.endsWith("NavigationBarFrame") ||
            cls.endsWith("NavigationBarView") ||
            cls.endsWith("NavigationBarInflaterView") ||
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

        // 2. Horizontal fullscreen extract text input & action button.
        if (v.id == android.R.id.inputExtractEditText || cls.endsWith("ExtractEditText")) {
            return Role.EXTRACT_INPUT
        }
        if (v.id == android.R.id.inputExtractAction || cls.endsWith("ExtractButton")) {
            return Role.EXTRACT_ACTION
        }

        if (state == null) return Role.NONE
        val sw = state.activeSheetW
        val sh = state.activeSheetH
        if (sw <= 1f || sh <= 1f) return Role.NONE
        val dp = v.resources.displayMetrics.density

        // 3. Large keyboard body / toolbar / candidate bar / bottom nav-spacer / top divider backgrounds.
        val coversWidth = v.width >= sw * 0.72f
        if (coversWidth) {
            val isBodyPanel = v.height >= sh * 0.35f
            val isBarOrNavStrip = v.height.toFloat() in (14f * dp)..(76f * dp) && (v is ViewGroup || !looksLikeIconView(v))
            val isThinDivider = v.width >= sw * 0.85f && v.height <= 6f * dp
            if (isBodyPanel || isBarOrNavStrip || isThinDivider) return Role.CLEAR
        }

        // 3b. Suppress opaque square backgrounds on candidate/toolbar sub-buttons (e.g. Sogou collapse arrow).
        val pCls = parentView?.javaClass?.name ?: ""
        if ((pCls.contains("Candidate", ignoreCase = true) || pCls.contains("Toolbar", ignoreCase = true)) &&
            v.width.toFloat() in (36f * dp)..(100f * dp) && v.height.toFloat() in (32f * dp)..(76f * dp) &&
            (bg is ColorDrawable || bg is NinePatchDrawable)
        ) return Role.CLEAR

        // 4. Individual keycap Views (for View-based IMEs such as WeType / Doubao / sub-panel grids).
        if (v.width >= 18f * dp && v.width <= sw * 0.68f &&
            v.height >= 22f * dp && v.height <= 210f * dp &&
            !isInsideExtractArea(v, root) &&
            isBoxLikeKeyDrawable(bg)
        ) {
            val solid = extractSolidColor(bg)
                ?: v.backgroundTintList?.let { it.getColorForState(v.drawableState, it.defaultColor) }
            if (solid != null && (solid ushr 24) >= 0x70) {
                val accent = saturatedOrNull(solid)
                val night = resolveNight(v.context, state)
                return classifyColorToKeyRole(solid, accent, night, state)
            }
        }

        return Role.NONE
    }

    private fun looksLikeIconView(v: View): Boolean {
        val w = v.width; val h = v.height
        if (w <= 0 || h <= 0) return false
        val dp = v.resources.displayMetrics.density
        return w <= 56f * dp && h <= 56f * dp
    }

    private fun isBoxLikeKeyDrawable(d: Drawable, depth: Int = 0): Boolean {
        if (depth > 4) return false
        val cur = d.current
        if (cur !== d) return isBoxLikeKeyDrawable(cur, depth + 1)
        return when (d) {
            is GradientDrawable -> d.shape == GradientDrawable.RECTANGLE || d.shape == GradientDrawable.OVAL
            is ColorDrawable -> true
            is RippleDrawable, is StateListDrawable -> true
            is InsetDrawable -> d.drawable?.let { isBoxLikeKeyDrawable(it, depth + 1) } ?: false
            is LayerDrawable -> (0 until d.numberOfLayers).any { i ->
                d.getDrawable(i)?.let { isBoxLikeKeyDrawable(it, depth + 1) } == true
            }
            is DrawableWrapper -> d.drawable?.let { isBoxLikeKeyDrawable(it, depth + 1) } ?: false
            else -> false
        }
    }

    private fun classifyColorToKeyRole(argb: Int, accentRgb: Int?, night: Boolean, state: RootState?): Role {
        if (accentRgb != null) return Role.KEY_ACTION
        val lum = Color.luminance(argb)
        val bgLum = state?.bgLuminance ?: Float.NaN
        return if (Looks.dark(night)) {
            when {
                !bgLum.isNaN() && lum < bgLum + 0.045f -> Role.KEY_MODIFIER
                lum < 0.06f -> Role.KEY_MODIFIER
                else -> Role.KEY_REGULAR
            }
        } else {
            when {
                !bgLum.isNaN() && lum < bgLum + 0.04f -> Role.KEY_MODIFIER
                lum < 0.78f -> Role.KEY_MODIFIER
                else -> Role.KEY_REGULAR
            }
        }
    }

    // ---- Keycap, Extract & Popup rendering ----

    private fun drawKeyBackground(
        v: View,
        bg: Drawable,
        role: Role,
        c: Canvas,
        st: GlassStyle,
        night: Boolean,
        state: RootState?,
    ): Boolean {
        val dp = v.resources.displayMetrics.density
        if (role == Role.EXTRACT_INPUT) {
            val w = v.width.toFloat(); val h = v.height.toFloat()
            if (w <= 4f || h <= 4f) return false
            val insetL = min(10f * dp, max(4f * dp, v.paddingLeft * 0.45f))
            val insetT = min(8f * dp, max(4f * dp, v.paddingTop * 0.45f))
            val insetR = min(6f * dp, max(2f * dp, v.paddingRight * 0.45f))
            val insetB = min(8f * dp, max(4f * dp, v.paddingBottom * 0.45f))
            keyRect.set(insetL, insetT, (w - insetR).coerceAtLeast(insetL + 2f), (h - insetB).coerceAtLeast(insetT + 2f))
            if (keyRect.width() <= 4f || keyRect.height() <= 4f) return false
            val r = (16f * dp).coerceAtMost(min(keyRect.width(), keyRect.height()) / 2f)
            val sx = v.scrollX; val sy = v.scrollY
            val save = if ((sx or sy) != 0) c.save().also { c.translate(sx.toFloat(), sy.toFloat()) } else -1
            try {
                paintGlassRun { paintExtractInput(c, keyRect, r, dp, st, night) }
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
            paintGlassRun {
                paintKeycap(c, keyRect, radius, Role.KEY_ACTION, pressed, active = false, accentRgb = accent, dp, st, night)
            }
            return true
        }
        var radius = resolveKeyBoundsAndRadius(v, bg, dp, keyRect)
        if (keyRect.width() <= 2f || keyRect.height() <= 2f) return false
        radius = if (role == Role.POPUP) {
            max(radius, 14f * dp)
        } else {
            max(radius, MIN_KEY_RADIUS_DP * dp)
        }
        val pressed = v.isPressed || hasPressedState(bg)
        val active = v.isSelected || v.isActivated
        val accent = if (role == Role.KEY_ACTION) {
            v.backgroundTintList?.let { it.getColorForState(v.drawableState, it.defaultColor) }?.let { saturatedOrNull(it) }
                ?: extractAccentRgb(bg)
        } else null
        paintGlassRun {
            paintKeycap(c, keyRect, radius, role, pressed, active, accent, dp, st, night)
        }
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
            val popupBase = if (Looks.dark(night)) POPUP_NIGHT else POPUP_DAY
            val fillColor = harmonizeKeyTint(popupBase, night, st, 0.22f)
            skin.drawPanel(c, rect, GlassSkin.uniform(r), fillColor, Looks.specular(Surface.KEYBOARD) * max(st.glow, 0.65f), dp, st)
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
            else -> regularKeyFill(night, pressed, st)
        }

        // Subtle 1dp underside contact shadow in light mode.
        if (!Looks.dark(night)) {
            innerRect.set(rect.left, rect.top + 0.8f * dp, rect.right, rect.bottom + 0.8f * dp)
            keyFill.color = if (pressed) 0x0C000000 else 0x18000000
            c.drawRoundRect(innerRect, r, r, keyFill)
        }

        keyFill.color = fillColor
        c.drawRoundRect(rect, r, r, keyFill)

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

    // ---- Drawable / geometry / theme introspection ----

    private fun resolveKeyBoundsAndRadius(v: View, bg: Drawable, dp: Float, out: RectF): Float {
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
                    out.left += padRect.left; out.top += padRect.top
                    out.right -= padRect.right; out.bottom -= padRect.bottom
                }
                d.drawable?.let { applyDrawableInsets(it, out, depth + 1) }
            }
            is LayerDrawable -> {
                if (d.numberOfLayers > 0) {
                    val l = d.getLayerInsetLeft(0); val t = d.getLayerInsetTop(0)
                    val r = d.getLayerInsetRight(0); val b = d.getLayerInsetBottom(0)
                    if (l > 0 || t > 0 || r > 0 || b > 0) {
                        out.left += l; out.top += t; out.right -= r; out.bottom -= b
                    }
                    d.getDrawable(0)?.let { applyDrawableInsets(it, out, depth + 1) }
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
            is RippleDrawable -> (0 until d.numberOfLayers).firstNotNullOfOrNull { i ->
                extractCornerRadius(d.getDrawable(i), depth + 1).takeIf { it >= 0f }
            } ?: -1f
            is LayerDrawable -> (0 until d.numberOfLayers).firstNotNullOfOrNull { i ->
                extractCornerRadius(d.getDrawable(i), depth + 1).takeIf { it >= 0f }
            } ?: -1f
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
            extractSolidColor(d.drawable, depth + 1)?.let { return it }
        }
        return when (d) {
            is ColorDrawable -> d.color.takeIf { (it ushr 24) >= 0x40 }
            is GradientDrawable -> d.color?.defaultColor?.takeIf { (it ushr 24) >= 0x40 }
            is LayerDrawable -> (d.numberOfLayers - 1 downTo 0).firstNotNullOfOrNull { i ->
                extractSolidColor(d.getDrawable(i), depth + 1)
            }
            else -> null
        }
    }

    private fun extractAccentRgb(d: Drawable?): Int? = extractSolidColor(d)?.let { saturatedOrNull(it) }

    private fun saturatedOrNull(argb: Int): Int? {
        if ((argb ushr 24) < 0x40) return null
        Color.colorToHSV(argb, hsv)
        return if (hsv[1] >= 0.14f) (argb or 0xFF000000.toInt()) else null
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

    /** True if [argb] looks like foreground glyph/icon ink rather than a keycap surface color. */
    private fun looksLikeInkGlyphColor(argb: Int, night: Boolean): Boolean {
        if (saturatedOrNull(argb) != null) return false
        val lum = Color.luminance(argb)
        return if (Looks.dark(night)) lum > 0.80f else lum < 0.16f
    }

    private fun sampleBitmapBoxColor(bmp: Bitmap): Int {
        if (bmp.isRecycled || bmp.width < 4 || bmp.height < 4 || bmp.config == Bitmap.Config.HARDWARE) {
            return NINEPATCH_NOT_BOX
        }
        bitmapColorCache[bmp]?.let { return it }
        val result = try {
            val w = bmp.width; val h = bmp.height
            val cx = w / 2; val cy = h / 2
            val center = bmp.getPixel(cx, cy)
            if ((center ushr 24) < 0xA0) {
                NINEPATCH_NOT_BOX
            } else {
                val cr = Color.red(center); val cg = Color.green(center); val cb = Color.blue(center)
                val pts = intArrayOf(
                    bmp.getPixel(w / 4, cy),
                    bmp.getPixel((w * 3) / 4, cy),
                    bmp.getPixel(cx, h / 4),
                    bmp.getPixel(cx, (h * 3) / 4),
                )
                var matches = 0
                for (p in pts) {
                    if ((p ushr 24) >= 0x80 &&
                        abs(Color.red(p) - cr) <= 45 &&
                        abs(Color.green(p) - cg) <= 45 &&
                        abs(Color.blue(p) - cb) <= 45
                    ) matches++
                }
                if (matches >= 3) center else NINEPATCH_NOT_BOX
            }
        } catch (_: Throwable) {
            NINEPATCH_NOT_BOX
        }
        bitmapColorCache[bmp] = result
        return result
    }

    /**
     * True if [bmp] is a uniform solid/gradient skin backdrop rather than a pre-baked keyboard+text bitmap.
     *  - Very thin stretched bitmaps (`w <= 8 || h <= 8`, e.g. Baidu's `1x642` skin gradient strip) are always backdrops.
     *  - Normal bitmaps sample a 7x5 interior grid (inset 12% from edges to ignore 1-3px hairline borders) and
     *    require high uniformity so pre-baked keyboard+text bitmaps (which contain gaps, borders, and labels)
     *    are never falsely skipped.
     */
    private fun isUniformBackdropBitmap(bmp: Bitmap): Boolean {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return false
        if (bmp.width <= 8 || bmp.height <= 8) return true
        if (bmp.config == Bitmap.Config.HARDWARE) return false
        uniformBgCache[bmp]?.let { return it }
        val result = try {
            val w = bmp.width; val h = bmp.height
            val ref = bmp.getPixel(w / 2, h / 2)
            if ((ref ushr 24) < 0xA0) {
                false
            } else {
                val rr = Color.red(ref); val rg = Color.green(ref); val rb = Color.blue(ref)
                var total = 0
                var match = 0
                for (yi in 0 until 5) {
                    val y = ((h * (15 + yi * 17)) / 100).coerceIn(0, h - 1)
                    for (xi in 0 until 7) {
                        val x = ((w * (10 + xi * 13)) / 100).coerceIn(0, w - 1)
                        val p = bmp.getPixel(x, y)
                        total++
                        if ((p ushr 24) >= 0x90 &&
                            abs(Color.red(p) - rr) <= 36 &&
                            abs(Color.green(p) - rg) <= 36 &&
                            abs(Color.blue(p) - rb) <= 36
                        ) match++
                    }
                }
                match >= (total * 88) / 100
            }
        } catch (_: Throwable) {
            false
        }
        uniformBgCache[bmp] = result
        return result
    }

    /**
     * Samples a [NinePatchDrawable]'s underlying bitmap once per [Drawable.ConstantState] to check whether
     * it is a uniform solid/rounded keycap box (returning its center ARGB) or an icon/complex graphic
     * (returning [NINEPATCH_NOT_BOX]).
     */
    private fun sampleNinePatchSolidColor(d: NinePatchDrawable): Int {
        val cs = d.constantState ?: return NINEPATCH_NOT_BOX
        ninePatchCache[cs]?.let { return it }
        val result = try {
            val np = XposedHelpers.getObjectField(cs, "mNinePatch")
            val bmp = (np?.let { XposedHelpers.callMethod(it, "getBitmap") } as? Bitmap)
                ?: (np?.let { XposedHelpers.getObjectField(it, "mBitmap") } as? Bitmap)
            if (bmp == null) NINEPATCH_NOT_BOX else sampleBitmapBoxColor(bmp)
        } catch (_: Throwable) {
            NINEPATCH_NOT_BOX
        }
        ninePatchCache[cs] = result
        return result
    }

    private fun sampleColorLuminance(state: RootState, argb: Int, isExtract: Boolean = false) {
        if ((argb ushr 24) < 0x80) return
        val lum = Color.luminance(argb)
        if (isExtract) {
            state.extractNight = when {
                lum < 0.30f -> true
                lum > 0.60f -> false
                else -> state.extractNight
            }
        } else {
            state.bgLuminance = lum
            state.detectedNight = when {
                lum < 0.30f -> true
                lum > 0.60f -> false
                else -> state.detectedNight
            }
        }
    }

    private fun sampleThemeLuminance(state: RootState, bg: Drawable) {
        extractSolidColor(bg)?.let { sampleColorLuminance(state, it, isExtract = false) }
    }

    private fun sampleExtractLuminance(state: RootState, bg: Drawable) {
        extractSolidColor(bg)?.let { sampleColorLuminance(state, it, isExtract = true) }
    }

    private fun sampleDrawableLuminance(state: RootState, d: Drawable) {
        extractSolidColor(d)?.let { sampleColorLuminance(state, it, isExtract = false) }
    }

    private fun sampleBitmapLuminance(state: RootState, bmp: Bitmap) {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return
        val cached = bitmapColorCache[bmp]
        if (cached != null) {
            sampleColorLuminance(state, cached, isExtract = false)
            return
        }
        if (bmp.config == Bitmap.Config.HARDWARE) return
        try {
            val px = bmp.getPixel(bmp.width / 2, bmp.height / 2)
            bitmapColorCache[bmp] = px
            sampleColorLuminance(state, px, isExtract = false)
        } catch (_: Throwable) {}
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

    private fun trace(msg: String) {
        if (traceBudget <= 0) return
        traceBudget--
        Log.i(TAG, "imetrace [$hostPkg] $msg")
    }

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
        Log.i(TAG, "ime dump [$hostPkg/$hostProc]: roots=${roots.size} on=${on()} enabled=$shellEnabled")
        for ((decor, state) in roots.entries.toList()) {
            val dp = decor.resources.displayMetrics.density
            val isFloatWin = isFloatingImeWindow(decor)
            val mode = computeSheetBounds(state, isFloatWin, dp, sheetRect)
            val hasExt = !isFloatWin && computeExtractBounds(state, sheetRect.top, dp, extractRect)
            Log.i(
                TAG,
                "ime root [$hostPkg]=${decor.javaClass.simpleName} ${decor.width}x${decor.height} " +
                    "ori=${decor.resources.configuration.orientation} mode=$mode floatWin=$isFloatWin " +
                    "sheet=$sheetRect extract=${if (hasExt) extractRect else "none"} " +
                    "night=${resolveNight(decor.context, state)} bgLum=${state.bgLuminance} " +
                    "blurBroken=${state.sheetBlur.broken} blurR=${state.sheetBlur.lastRadius} " +
                    "blurA=${state.sheetBlur.lastAlpha} extBlurR=${state.extractBlur.lastRadius}",
            )
            dumpTree(decor, 0)
        }
    }

    private fun dumpTree(v: View, depth: Int) {
        if (depth > 14 || v.visibility == View.GONE) return
        val indent = "  ".repeat(depth)
        val idName = try {
            if (v.id != View.NO_ID && v.id > 0) " #${v.resources.getResourceEntryName(v.id)}" else ""
        } catch (_: Throwable) { "" }
        val bg = v.background?.let { " bg=${it.javaClass.simpleName}" } ?: ""
        val img = (v as? ImageView)?.drawable?.let { " src=${it.javaClass.simpleName}" } ?: ""
        val vis = if (v.visibility == View.VISIBLE) "V" else "I"
        if (depth <= 10 || bg.isNotEmpty() || img.isNotEmpty() || idName.isNotEmpty()) {
            Log.i(
                TAG,
                "imetree [$hostPkg] $indent$vis ${v.javaClass.simpleName}$idName " +
                    "[${v.left},${v.top}-${v.right},${v.bottom}]" +
                    (if (v.translationX != 0f || v.translationY != 0f) " t=(${v.translationX.toInt()},${v.translationY.toInt()})" else "") +
                    "$bg$img",
            )
        }
        if (v is ViewGroup) {
            var shown = 0
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i)
                if (c.visibility == View.GONE) continue
                dumpTree(c, depth + 1)
                shown++
                if (depth >= 10 && shown >= 5) break
            }
        }
    }

    companion object {
        val SUPPORTED_PKGS = setOf(
            "com.tencent.qqpinyin",
            "com.tencent.wetype",
            "com.sohu.inputmethod.sogou",
            "com.sohu.inputmethod.sogou.nubia",
            "com.bytedance.android.doubaoime",
            "com.iflytek.inputmethod",
        )
        const val ACTION_DEBUG = "${GlassSettings.PKG}.IMEGLASS"
        private const val KEYBOARD_BLUR_PX = 160f
        private const val CORNER_PORTRAIT_DP = 28f
        private const val CORNER_LANDSCAPE_DP = 22f
        private const val CORNER_FLOATING_DP = 24f
        private const val DEFAULT_KEY_RADIUS_DP = 8f
        private val SOGOU_CANDIDATE_VIEWS = setOf(
            "FirstCandidateContainer", "IMEInputCandidateViewContainer", "ImeInputCandidateRootView",
        )
        private const val MIN_KEY_RADIUS_DP = 7.5f
        private const val FALLBACK_SHEET_NIGHT = 0xDC1A1A20.toInt()
        private const val POPUP_DAY = 0xF4FAFBFD.toInt()
        private const val POPUP_NIGHT = 0xF224242A.toInt()
        private const val NINEPATCH_NOT_BOX = 0x00000000
    }
}
