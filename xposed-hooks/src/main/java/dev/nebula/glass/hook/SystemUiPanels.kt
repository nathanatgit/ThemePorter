package dev.nebula.glass.hook

import dev.nebula.glass.hook.Host.LAUNCHER
import dev.nebula.glass.hook.Host.SYSTEMUI
import dev.nebula.glass.hook.Host.TAG
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.SystemClock
import android.util.Log
import android.view.View
import dev.nebula.glass.hook.xp.IXposedHookLoadPackage
import dev.nebula.glass.hook.xp.XC_MethodHook
import dev.nebula.glass.hook.xp.XposedBridge
import dev.nebula.glass.hook.xp.XposedHelpers
import dev.nebula.glass.hook.xp.XC_LoadPackage
import dev.nebula.glass.GlassAccessibility
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlassSkin
import dev.nebula.glass.GlassStyle
import dev.nebula.glass.LensGlass
import dev.nebula.glass.OffscreenView
import dev.nebula.glass.Looks
import dev.nebula.glass.Surface
import dev.nebula.glass.WallpaperBackdrop
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * Liquid Glass for the notification shade and Nubia's control centre (SystemUI).
 *
 * Trace (docs/LIQUID_GLASS_PORT.md): both panels sit over a system window blur of whatever is behind
 * (another app or home), which cannot be sampled in-process, so they get a [GlassSkin]: translucent
 * body + specular rim + sheen, with the system blur providing the frost.
 *  - The dim is a layer beneath each window ([PanelDim]), never the window's blur colour.
 *  - Notification cards: the background drawable of `NotificationBackgroundView` (live corner radii;
 *    grouped cards round only some corners).
 *  - Control centre (`com.zte.controlcenter`): GradientDrawable fills of `QSTileViewWide`, the inner
 *    circle of `QSTileViewCircle` and `ControlCenterMediaPlayerView`. Translucent (off) tiles become
 *    glass in Nubia's own colour; solid (on) tiles keep their accent fill. Sliders are left alone.
 *
 * Nubia's own drawables are never replaced (its code may cast them, e.g. to GradientDrawable to
 * recolour a tile; a wrong type there would crash SystemUI). Instead `draw()` of their classes is
 * hooked and filtered to the exact instances tracked here. Any failure draws the original.
 */
class SystemUiPanels : IXposedHookLoadPackage {

    private class Target(host: View, val surface: Surface, val radii: () -> FloatArray?, val ownShape: Boolean = false) {
        val host = WeakReference(host)
    }

    private val tracked = WeakHashMap<Drawable, Target>()
    private val hostsByDrawable get() = tracked.values.mapNotNull { it.host.get() }
    private val hookedDraws = HashSet<Method>()
    private val skin = GlassSkin()
    private val dim = PanelDim()
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }   // no main Looper yet when the hook class is created
    private val rect = RectF()
    private var bgField: Field? = null
    private var radiiField: Field? = null
    private var clipTopField: Field? = null
    private var clipBottomField: Field? = null
    private var settingsAttached = false

    override fun handleLoadPackage(app: XC_LoadPackage.LoadPackageParam) {
        if (app.packageName != SYSTEMUI || app.processName != SYSTEMUI) return
        // This is called twice in SystemUI (the second time with another classloader). Hooking twice
        // applies every scale twice: the blur radius was squared down and the dim squared up.
        if (installed) return
        installed = true
        HookSettings.load()
        GlassSettings.addListener { redrawPanels() }
        dev.nebula.glass.LightSourceController.addRedraw { redrawCards() }
        val notif = XposedHelpers.findClassIfExists("com.android.systemui.statusbar.notification.row.NotificationBackgroundView", app.classLoader)
        if (notif != null) {
            bgField = XposedHelpers.findFieldIfExists(notif, "mBackground")
            radiiField = XposedHelpers.findFieldIfExists(notif, "mCornerRadii")
            clipTopField = XposedHelpers.findFieldIfExists(notif, "mClipTopAmount")
            clipBottomField = XposedHelpers.findFieldIfExists(notif, "mClipBottomAmount")
            Log.i(TAG, "notification bg field=${bgField?.name} radii=${radiiField?.name}")
        } else Log.w(TAG, "NotificationBackgroundView not found")
        hookPanelBlur()   // first: the panel windows set their blur at creation, before the slower view hooks finish
        hookVolume(app.classLoader)
        try {
            val refresh = object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    try { refresh(p.thisObject as View, notif) } catch (t: Throwable) { Log.e(TAG, "panel track", t) }
                }
            }
            XposedHelpers.findAndHookMethod(View::class.java, "onAttachedToWindow", refresh)
            // Hide signals for the live blur regions (see updateBlursUnder).
            val hide = object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) { hideBlursLater(p.thisObject as View) }
            }
            XposedHelpers.findAndHookMethod(View::class.java, "onDetachedFromWindow", hide)
            XposedHelpers.findAndHookMethod(View::class.java, "onVisibilityAggregated", Boolean::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    if (p.args[0] == false) hideBlursLater(p.thisObject as View)
                    if (p.args[0] == true && p.thisObject.javaClass.simpleName == "NotificationShadeWindowView") refreshShadeText(p.thisObject as View)
                }
            })
            XposedHelpers.findAndHookMethod(View::class.java, "setAlpha", Float::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    if (p.thisObject is android.view.ViewGroup) try { updateBlursUnder(p.thisObject as View, false) } catch (t: Throwable) { Log.e(TAG, "blur alpha", t) }
                }
            })
            XposedHelpers.findAndHookMethod(android.view.ViewGroup::class.java, "dispatchTouchEvent", android.view.MotionEvent::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    if (windowsOpen.values.none { it }) return
                    try {
                        val v = p.thisObject as View
                        val match = v === volumeHost?.get() || v === assistHost?.get() || panelRoots[v] == true ||
                            (v.parent !is View && (v.javaClass.simpleName == SHADE_WINDOW || v.javaClass.simpleName == CC_WINDOW))
                        if (!match) return
                        val ev = p.args[0] as? android.view.MotionEvent ?: return
                        panelMotionAt = SystemClock.uptimeMillis()
                        when (ev.actionMasked) {
                            android.view.MotionEvent.ACTION_DOWN,
                            android.view.MotionEvent.ACTION_MOVE,
                            android.view.MotionEvent.ACTION_POINTER_DOWN,
                            android.view.MotionEvent.ACTION_POINTER_UP -> panelTouchDown = true
                            android.view.MotionEvent.ACTION_UP,
                            android.view.MotionEvent.ACTION_CANCEL -> panelTouchDown = false
                        }
                    } catch (_: Throwable) {}
                }
            })
            // Same for the control centre's tile and media-button icons: drawn into a layer that is composited
            // as white (keeps each icon's shape and alpha). Sliders and album art are not tile / small icons.
            // Icons take light or dark ink, whichever reads better on what is behind them ([lightInk]).
            XposedHelpers.findAndHookMethod(android.widget.ImageView::class.java, "onDraw", Canvas::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try {
                        val iv = p.thisObject as android.widget.ImageView
                        if (!(isPanelIcon(iv) || isStatusIcon(iv) || isPanelButton(iv) || isVolumeGlyph(iv)) || !glassPanel(iv)) return
                        if (inTileDetail(iv)) return
                        val paint = iconInk(iv) ?: return
                        val c = p.args[0] as Canvas
                        p.setObjectExtra("layer", c.saveLayer(0f, 0f, iv.width.toFloat(), iv.height.toFloat(), paint))
                    } catch (_: Throwable) {}
                }
                override fun afterHookedMethod(p: MethodHookParam) {
                    val n = p.getObjectExtra("layer") as? Int ?: return
                    (p.args[0] as Canvas).restoreToCount(n)
                }
            })
            // The control centre is dimmed now, so its dark (light-mode) text is drawn white. Done at draw time on
            // the text's colour field, so Nubia's own colours and states are untouched.
            XposedHelpers.findAndHookMethod(android.widget.TextView::class.java, "onDraw", Canvas::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try {
                        val tv = p.thisObject as android.widget.TextView
                        if (!(inControlCenter(tv) || inCCHeader(tv) || inShade(tv) || inVolume(tv)) || !glassPanel(tv)) return
                        if (inTileDetail(tv)) return
                        val cur = XposedHelpers.getIntField(tv, "mCurTextColor")
                        if (Color.alpha(cur) == 0) return
                        // Light or dark, whichever contrasts with what is behind; before the first capture, the
                        // old rule (white in light mode, Nubia's own in dark mode).
                        val want = lightInk(tv) ?: if (isNight(tv)) return else true
                        val isLight = Color.luminance(cur or 0xFF000000.toInt()) > 0.4f
                        if (want == isLight) return
                        p.setObjectExtra("textColor", cur)
                        XposedHelpers.setIntField(tv, "mCurTextColor", (cur and 0xFF000000.toInt()) or (if (want) 0xFFFFFF else 0x000000))
                    } catch (_: Throwable) {}
                }
                override fun afterHookedMethod(p: MethodHookParam) {
                    val cur = p.getObjectExtra("textColor") as? Int ?: return
                    XposedHelpers.setIntField(p.thisObject, "mCurTextColor", cur)
                }
            })
            // The shade media player's seek bar is black on black, in both modes. The control centre's
            // brightness and volume sliders get a glass track under Nubia's own fill.
            // Because those SeekBars have rotation=270, HWUI's BlurRegion drops corner radii to 0 on them
            // (leaving a rectangular ghost outside pill corners); host their liveBlur on the unrotated parent!
            XposedHelpers.findAndHookMethod(android.view.ViewGroup::class.java, "dispatchDraw", Canvas::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    val vg = p.thisObject as View
                    val spec = sliderParents[vg] ?: return
                    try {
                        drawSliderParentBlur(vg, p.args[0] as Canvas, spec)
                    } catch (t: Throwable) { Log.e(TAG, "slider blur", t) }
                }
            })
            XposedHelpers.findAndHookMethod(android.widget.ProgressBar::class.java, "onDraw", Canvas::class.java, object : XC_MethodHook() {
                private val white = android.graphics.Paint().apply { colorFilter = android.graphics.PorterDuffColorFilter(Color.WHITE, android.graphics.PorterDuff.Mode.SRC_IN) }
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try {
                        val bar = p.thisObject as View
                        if (bar is android.widget.SeekBar && isControlCenterSlider(bar)) {
                            drawSliderTrack(bar, p.args[0] as Canvas)?.let { p.setObjectExtra("track", it) }
                            return
                        }
                        if (idName(bar) != "media_seek_bar" || !whiteSeekBar(bar)) return
                        p.setObjectExtra("layer", (p.args[0] as Canvas).saveLayer(0f, 0f, bar.width.toFloat(), bar.height.toFloat(), white))
                    } catch (t: Throwable) { Log.e(TAG, "slider", t) }
                }
                override fun afterHookedMethod(p: MethodHookParam) {
                    (p.getObjectExtra("track") as? HiddenTrack)?.restore()
                    val n = p.getObjectExtra("layer") as? Int ?: return
                    (p.args[0] as Canvas).restoreToCount(n)
                }
            })
            // Tiles swap or recolour their background on state changes; notifications set custom ones.
            XposedHelpers.findAndHookMethod(View::class.java, "setBackgroundDrawable", Drawable::class.java, refresh)
            if (notif != null) XposedBridge.hookAllMethods(notif, "setCustomBackground", refresh)
            if (notif != null) hookNotificationBackground(notif, app.classLoader)
            hookGroupHeader()
            Log.i(TAG, "notification / control centre glass hooks installed")
        } catch (t: Throwable) {
            Log.e(TAG, "panel hooks failed", t)
        }
    }

    /** NotificationBackgroundView's geometry fields (see its getActualHeight / draw(Canvas, Drawable)). */
    private class NotifFields(private val cls: Class<*>) {
        private fun f(n: String) = XposedHelpers.findField(cls, n)
        val actualH = f("mActualHeight"); val actualW = f("mActualWidth")
        val expanding = f("mExpandAnimationRunning"); val expandH = f("mExpandAnimationHeight"); val expandW = f("mExpandAnimationWidth")
        val bottomRounded = f("mBottomIsRounded"); val bottomClips = f("mBottomAmountClips")
        val clipTop = f("mClipTopAmount"); val clipBottom = f("mClipBottomAmount")
    }

    /**
     * Notification cards: replace `NotificationBackgroundView.onDraw` itself rather than one of its
     * drawables. Nubia swaps `mBackground` on refreshes (a new RippleDrawable, the heads-up
     * `mBlurBgNormal` via setCustomBackgroundForBlur 50 ms later, the lock screen's async blurred
     * LayerDrawable 40 ms later): any frame drawn with an untracked drawable showed the stock opaque
     * card, which is the flicker seen when an ongoing notification updates every second. Drawing
     * from the view's own geometry makes the glass independent of whatever drawable is current, and
     * Nubia's competing CPU blurs are skipped while glass is on.
     */
    private fun hookNotificationBackground(notif: Class<*>, cl: ClassLoader) {
        val fields = try { NotifFields(notif) } catch (t: Throwable) { Log.w(TAG, "notification bg fields", t); null }
        if (fields != null) {
            XposedHelpers.findAndHookMethod(notif, "onDraw", Canvas::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try { if (drawNotificationBackground(p.thisObject as View, p.args[0] as Canvas, fields)) p.result = null }
                    catch (t: Throwable) { Log.e(TAG, "notification bg", t) }
                }
            })
            Log.i(TAG, "notification background onDraw hooked")
        }
        val gauss = XposedHelpers.findClassIfExists("com.zte.utils.GaussBlur", cl) ?: return
        fun glassOn(row: Any?, s: Surface): Boolean {
            val v = row as? View ?: return false
            return GlassSettings[cardSurface(s, v), isNight(v)].enabled && !GlassAccessibility.reducedTransparency(v.context)
        }
        try {
            XposedBridge.hookAllMethods(gauss, "blurRowNormal", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try { if (glassOn(p.args.getOrNull(0), Surface.NOTIFICATION)) p.result = null } catch (_: Throwable) {}
                }
            })
            XposedBridge.hookAllMethods(gauss, "blurKeyguardNotificationView", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try {
                        val v = p.args.getOrNull(0) as? View ?: return
                        if (GlassSettings[Surface.LOCK_CARD, isNight(v)].enabled && !GlassAccessibility.reducedTransparency(v.context)) p.result = null
                    } catch (_: Throwable) {}
                }
            })
            Log.i(TAG, "GaussBlur row blurs skipped while glass is on")
        } catch (t: Throwable) { Log.w(TAG, "GaussBlur hooks", t) }
    }

    /**
     * An expanded notification group gives its header an opaque fill
     * (`NotificationChildrenContainer.updateHeaderForExpansion` -> `setHeaderBackgroundDrawable(ColorDrawable)`,
     * `notification_children_container_header_bg_color`). `NotificationHeaderView` paints it in its own
     * onDraw from a private field, so it is not the view's background: it was the light strip covering the
     * group title. With card glass on, the header sits on the summary's glass and gets no fill.
     */
    private fun hookGroupHeader() {
        try {
            val cls = Class.forName("android.view.NotificationHeaderView")
            XposedHelpers.findAndHookMethod(cls, "setHeaderBackgroundDrawable", Drawable::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    if (p.args[0] == null) return
                    try {
                        val v = p.thisObject as View
                        val st = GlassSettings[cardSurface(Surface.NOTIFICATION, v), isNight(v)]
                        if (st.enabled && !GlassAccessibility.reducedTransparency(v.context)) p.args[0] = null
                    } catch (t: Throwable) { Log.e(TAG, "group header", t) }
                }
            })
        } catch (t: Throwable) { Log.w(TAG, "group header hook", t) }
    }

    private val notifViews = WeakHashMap<View, Boolean>()

    private fun drawNotificationBackground(v: View, c: Canvas, f: NotifFields): Boolean {
        if (!PANEL_SKIN_DRAW) return false
        notifViews[v] = true
        val surface = cardSurface(Surface.NOTIFICATION, v)
        val st = withCardCorner(GlassSettings[surface, isNight(v)], surface)
        if (!st.enabled || GlassAccessibility.reducedTransparency(v.context)) { dropBlur(v); matchRowShadow(v, false); return false }
        // Translucent glass shows the row's drop shadow through it as a dark band along the lower edge and corners,
        // whatever the corner (the outline never matches the glass exactly: clipping, lock-card lens, overrides).
        matchRowShadow(v, true)
        if (!settingsAttached) { settingsAttached = true; HookSettings.attach(v.context); followLockState(v.context) }
        // A row has two background views (normal and dimmed); the invisible one must not paint a second glass.
        if (v.alpha < 0.02f || v.visibility != View.VISIBLE) { traceLog(v) { "skip hidden a=${v.alpha} vis=${v.visibility}" }; return true }
        // Children of a notification group sit inside the summary's glass: they must not paint panes of their own.
        if ((v.parent as? View)?.parent?.javaClass?.simpleName == "NotificationChildrenContainer") { dropBlur(v); return true }
        // Normal and dimmed backgrounds are both visible and stacked: the upper one paints, the lower must not.
        (v.parent as? android.view.ViewGroup)?.let { g ->
            for (i in g.indexOfChild(v) + 1 until g.childCount) {
                val o = g.getChildAt(i)
                if (o.javaClass == v.javaClass && o.visibility == View.VISIBLE && o.alpha >= 0.02f) { traceLog(v) { "skip covered" }; dropBlur(v); return true }
            }
        }
        val expand = f.expanding.getBoolean(v)
        val h = f.actualH.getInt(v).let { a -> f.expandH.getInt(v).takeIf { expand && it > -1 } ?: if (a > -1) a else rowHeight(v) }
        val w = f.actualW.getInt(v).let { a -> f.expandW.getInt(v).takeIf { expand && it > -1 } ?: if (a > -1) a else v.width }
        val clipT = f.clipTop.getInt(v)
        val clipB = f.clipBottom.getInt(v)
        if (clipT + clipB >= h && !expand) { dropBlur(v); return true }
        val bgH = if (f.bottomRounded.getBoolean(v) && f.bottomClips.getBoolean(v) && !expand) h - clipB else h
        val rtl = v.layoutDirection == View.LAYOUT_DIRECTION_RTL
        var l = if (rtl) v.width - w else 0
        var r = if (rtl) v.width else w
        if (expand) { l = ((v.width - w) / 2f).toInt(); r = l + w }
        if (bgH <= 0 || r <= l) { dropBlur(v); return true }
        val dp = v.resources.displayMetrics.density
        val save = c.save()
        try {
            if (!expand) c.clipRect(0, clipT, v.width, h)
            rect.set(l.toFloat(), 0f, r.toFloat(), bgH.toFloat())
            val radii = insetForOutline(rect, if (st.cornerDp != GlassStyle.ORIGINAL) cornerOverride(st, rect, dp)
                else cardRadii(v, dp), st, dp)
            drawGlass(v, c, rect, radii, surface, st, null, dp)
        } finally {
            c.restoreToCount(save)
        }
        return true
    }

    /** Stock (ambient, spot) shadow colours of rows whose shadow was hidden, restored when the override goes. */
    private val stockShadows = WeakHashMap<View, Pair<Int, Int>>()

    /**
     * A row casts its elevation shadow from Nubia's outline. Through translucent glass it showed as black edges
     * (heads-up cards with a corner override, lock-screen cards with Nubia's corner). Glass cards need no drop
     * shadow: hidden while card glass is on, Nubia's colours restored when it is off.
     */
    private fun matchRowShadow(v: View, hide: Boolean) {
        val row = stackRowOf(v) ?: (v.parent as? View) ?: return
        if (hide) {
            if (row !in stockShadows) {
                stockShadows[row] = row.outlineAmbientShadowColor to row.outlineSpotShadowColor
                row.outlineAmbientShadowColor = Color.TRANSPARENT
                row.outlineSpotShadowColor = Color.TRANSPARENT
            }
        } else {
            stockShadows.remove(row)?.let { (ambient, spot) ->
                row.outlineAmbientShadowColor = ambient
                row.outlineSpotShadowColor = spot
            }
        }
    }

    /** Height the row really shows: its own getActualHeight, which a background view reports as -1 while collapsed. */
    private fun rowHeight(v: View): Int {
        val row = v.parent as? View ?: return v.height
        return try { (XposedHelpers.callMethod(row, "getActualHeight") as? Int)?.takeIf { it > 0 }?.coerceAtMost(v.height) ?: v.height }
        catch (_: Throwable) { v.height }
    }

    /** Stock radii of a card: the view's own field, else its current background drawable, else a default. */
    private fun cardRadii(v: View, dp: Float): FloatArray {
        fun ok(a: FloatArray?) = a?.takeIf { it.size == 8 && it.any { x -> x > 0.5f } }
        val base = ok(radiiField?.get(v) as? FloatArray) ?: ok((bgField?.get(v) as? Drawable)?.let { radiiOf(it) })
        base?.max()?.let { stockCardRadius = it }
        // Cards are separate glass panes with gaps between them: round all four corners.
        return GlassSkin.uniform(base?.max() ?: (20 * dp))
    }

    /** Nubia's corner of a full notification card, as last seen on one: the media card uses it too. */
    @Volatile private var stockCardRadius = 0f

    /**
     * The corner setting a card follows: Notification corner in the shade, Lock card corner on the lock
     * screen (its own surface), Heads-up corner for a card shown over an app (the shade window closed).
     */
    private fun withCardCorner(st: GlassStyle, surface: Surface): GlassStyle =
        if (surface == Surface.NOTIFICATION && !shadeOpen()) st.copy(cornerDp = GlassSettings.config.shapes.headsUpCorner) else st

    private val blurSeen = HashSet<String>()
    private val panelLayerIds = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val redrawScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun layerIdOf(sc: android.view.SurfaceControl): Int = try {
        XposedHelpers.callMethod(sc, "getLayerId") as Int
    } catch (_: Throwable) { -1 }

    private fun scheduleCardRedraw() {
        if (!redrawScheduled.compareAndSet(false, true)) return
        main.post {
            redrawScheduled.set(false)
            try { redrawCards() } catch (t: Throwable) { Log.e(TAG, "panel redraw", t) }
        }
    }

    /** Scale the window blur and wash behind the shade and control centre. */
    private fun hookPanelBlur() {
        val int = Int::class.javaPrimitiveType!!
        // Nubia's framework adds Transaction.setBackgroundBlurRadiusAndAlphaColor(sc, radius, argb) and calls
        // it by reflection for the control_center / NotificationShade windows: that is the blur *and* the
        // grey-white wash of both panels. Scale both here.
        try {
            XposedHelpers.findAndHookMethod(android.view.SurfaceControl.Transaction::class.java, "setBackgroundBlurRadiusAndAlphaColor",
                android.view.SurfaceControl::class.java, int, int, object : XC_MethodHook() {
                    override fun beforeHookedMethod(p: MethodHookParam) {
                        try {
                            val name = p.args[0].toString()
                            val surface = when {
                                "control_center" in name -> Surface.CONTROL_CENTER
                                "NotificationShade" in name -> Surface.NOTIFICATION
                                else -> return
                            }
                            val st = GlassSettings[surface, HookContext.application()]
                            val radius = p.args[1] as Int
                            val argb = p.args[2] as Int
                            val key = surface.key
                            if (blurSeen.add(key)) Log.i(TAG, "panel blur ${surface.key} radius=$radius argb=#${Integer.toHexString(argb)}")
                            val t = p.thisObject as android.view.SurfaceControl.Transaction
                            val window = p.args[0] as android.view.SurfaceControl
                            val winName = if (surface == Surface.CONTROL_CENTER) CC_WINDOW else SHADE_WINDOW
                            val layerId = layerIdOf(window)
                            val trackedSurface = panelSurfaces[winName]
                            val trackedId = panelLayerIds[winName]
                            // Ignore a teardown radius=0 transaction from a replaced surface while a newer layer is active.
                            if (radius <= 0 && layerId >= 0 && trackedId != null && trackedId != layerId && trackedSurface?.isValid == true) {
                                return
                            }
                            val prevRadius = openRadius.put(surface, radius)
                            if (prevRadius != radius) panelMotionAt = SystemClock.uptimeMillis()
                            panelSurfaces[winName] = window
                            if (layerId >= 0) panelLayerIds[winName] = layerId
                            // Nubia drives radius from 0 (closed) to ~150 (open); argb's alpha can remain non-zero at radius 0.
                            setWindowOpen(winName, radius > 0)
                            if (radius > 0) {
                                if (!captureActive) captureBehindPanels()
                                if (prevRadius != radius) {
                                    if (panelCapture != null) scheduleCardRedraw()
                                    scheduleInkSettle()
                                }
                            }
                            if (!st.enabled) {
                                dim.set(t, window, surface, 0f)
                                return
                            }
                            p.args[1] = (radius * Looks.PANEL_BLUR_SCALE * st.blur / 100f).toInt()
                            // The radius is the open progress in both themes; the scrim's alpha is not.
                            val scrim = windowScrim(surface, st)
                            p.args[2] = if (dim.set(t, window, surface, scrim)) 0 else (scrim * 255).toInt() shl 24
                        } catch (t: Throwable) { Log.e(TAG, "panel blur", t) }
                    }
                })
        } catch (t: Throwable) { Log.w(TAG, "panel blur hook", t) }
    }

    /**
     * The shade's media player background (`NotificationMediaPanelNoBlurBg`) is 561 px tall inside a
     * 395 px container that clips it, so Nubia's own card shows square, cut-off edges (seen with no
     * hooks at all). Draw a glass card fitted to the visible container instead.
     */
    private val mediaHooked = HashSet<Class<*>>()

    /**
     * The lock screen draws its media card with `NotificationMediaPanelBackground`, the same 561 px
     * panel in a 395 px container, so it needs the same fit (its square, cut-off edges were visible).
     */
    private val mediaClassNames = setOf(
        "com.zte.feature.dynamicisland.NotificationMediaPanelNoBlurBg",
        "com.zte.feature.dynamicisland.NotificationMediaPanelBackground",
    )

    /** The classes live in Nubia's feature classloader, so each is hooked from its first live instance. */
    private fun hookMediaPanel(cls: Class<*>) {
        if (!mediaHooked.add(cls)) return
        val m = XposedHelpers.findMethodExactIfExists(cls, "onDraw", Canvas::class.java)
            ?: XposedHelpers.findMethodExactIfExists(cls, "draw", Canvas::class.java)
            ?: XposedHelpers.findMethodExactIfExists(View::class.java, "draw", Canvas::class.java)
        Log.i(TAG, "media panel hook on ${m?.declaringClass?.name}.${m?.name}")
        m ?: return
        XposedBridge.hookMethod(m, object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                val v = p.thisObject as? View ?: return
                if (!cls.isInstance(v)) return
                try { if (drawMediaPanel(v, p.args[0] as Canvas)) p.result = null } catch (t: Throwable) { Log.e(TAG, "media panel", t) }
            }
        })
    }

    private val mediaRect = RectF()
    /** Media cards seen so far: they have no tracked drawable to redraw them by. */
    private val mediaViews = WeakHashMap<View, Boolean>()
    /** Media containers re-shaped for the glass: their stock outline provider and clip, restored when glass is off. */
    private val stockOutlines = WeakHashMap<View, Pair<android.view.ViewOutlineProvider?, Boolean>>()
    private val stockOutlineRadius = WeakHashMap<View, Float?>()
    private val glassOutlineRadius = WeakHashMap<View, Float>()

    /**
     * The media panel is taller than its container, which hides the overflow with a rounded outline clip.
     * Turning that clip off showed the overflow under the card; keeping Nubia's outline cut the glass to
     * Nubia's radius. So the container clips to the glass's own rounded box instead.
     */
    private fun clipContainerTo(container: View, radius: Float, stockRadius: Float?) {
        if (container !in stockOutlines) {
            stockOutlines[container] = container.outlineProvider to container.clipToOutline
            stockOutlineRadius[container] = stockRadius
        }
        val ours = container.outlineProvider === glassOutline
        if (ours && glassOutlineRadius[container] == radius && container.clipToOutline) return
        glassOutlineRadius[container] = radius
        if (!ours) container.outlineProvider = glassOutline
        container.clipToOutline = true
        container.invalidateOutline()
    }

    private val glassOutline = object : android.view.ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) {
            val r = glassOutlineRadius[view] ?: 0f
            outline.setRoundRect(0, 0, view.width, view.height, r.coerceAtMost(minOf(view.width, view.height) / 2f))
        }
    }
    private var mediaLogged = false

    /** Corner radius of the container's outline, when it clips to a rounded shape. */
    private fun containerRadius(container: View): Float? = try {
        val o = android.graphics.Outline()
        container.outlineProvider?.getOutline(container, o)
        o.radius.takeIf { it > 0f }
            ?: (container.background as? android.graphics.drawable.GradientDrawable)?.let { d ->
                (d.cornerRadii?.maxOrNull() ?: d.cornerRadius).takeIf { it > 0f }
            }
    } catch (_: Throwable) { null }

    private fun drawMediaPanel(v: View, c: Canvas): Boolean {
        mediaViews[v] = true
        val surf = cardSurface(Surface.NOTIFICATION, v)
        val st = withCardCorner(GlassSettings[surf, isNight(v)], surf)
        val container = v.parent as? View ?: return false
        if (!st.enabled || GlassAccessibility.reducedTransparency(v.context)) {
            dropBlur(v)
            stockOutlines.remove(container)?.let { (provider, clip) ->
                container.outlineProvider = provider; container.clipToOutline = clip
            }
            matchRowShadow(v, false)
            return false
        }
        matchRowShadow(v, true)
        val dp = v.resources.displayMetrics.density
        // Visible part = the container's box, in this view's coordinates, on both axes (the panel is
        // wider and taller than the container that clips it, so square corners were being cut off).
        val left = (-v.left).toFloat().coerceAtLeast(0f)
        val top = (-v.top).toFloat().coerceAtLeast(0f)
        mediaRect.set(left, top,
            (left + container.width).coerceAtMost(v.width.toFloat()),
            (top + container.height).coerceAtMost(v.height.toFloat()))
        // Corners: exactly those of the notification cards around it. The user's corner setting for this
        // place (shade, lock screen, heads-up), else Nubia's card radius; the container's own rounded
        // clip only when no card has been seen yet.
        val own = if (container in stockOutlines) stockOutlineRadius[container] else containerRadius(container)
        val radius = stockCardRadius.takeIf { it > 0f } ?: own ?: (20 * dp)
        val radii = if (st.cornerDp != GlassStyle.ORIGINAL) cornerOverride(st, mediaRect, dp)
            else GlassSkin.uniform(radius)
        clipContainerTo(container, radii[0], own)
        if (!mediaLogged) {
            mediaLogged = true
            Log.i(TAG, "media panel rect=$mediaRect view=${v.left},${v.top} ${v.width}x${v.height} container=${container.width}x${container.height} " +
                "bg=${container.background?.javaClass?.name} outlineR=$own cornerR=$radius")
        }
        // The container clips to the full rounded box; the ring around the inset glass stays just inside it.
        val glassRadii = insetForOutline(mediaRect, radii, st, dp)
        drawGlass(v, c, mediaRect, glassRadii, cardSurface(Surface.NOTIFICATION, v), st, null, dp)
        return true
    }

    /** Track the current background drawable of a notification card or control-centre panel. */
    private fun refresh(v: View, notif: Class<*>?) {
        if (v.javaClass.simpleName == "ChargeIndicator" && v.javaClass !in statusDrawHooked) hookStatusDraw(v.javaClass)
        if (MEDIA_CARD_GLASS && v.javaClass.name in mediaClassNames && v.javaClass !in mediaHooked) {
            hookMediaPanel(v.javaClass); v.invalidate()
        }
        when {
            notif != null && notif.isInstance(v) -> {
                val d = bgField?.get(v) as? Drawable ?: return
                track(d, v, Surface.NOTIFICATION) { (radiiField?.get(v) as? FloatArray)?.takeIf { it.size == 8 } ?: radiiOf(d) }
            }
            isControlCenterPanel(v) -> {
                val d = v.background ?: return
                // Circle buttons stay circles; the tile corner applies to the card tiles and the player.
                val circle = v.parent?.javaClass?.name?.startsWith("com.zte.qs.tileimpl.QSTileViewCircle") == true
                if (d is GradientDrawable) track(d, v, Surface.CONTROL_CENTER, ownShape = circle) { radiiOf(d) }
            }
            // Long-press tile sheet (Bluetooth / Wi-Fi device list): QSDetail with QsDetailModule$RoundCornerDrawable.
            v.javaClass.name == "com.zte.mifavor.qs.QSDetail" -> {
                val d = v.background ?: return
                val dp = v.resources.displayMetrics.density
                track(d, v, Surface.CONTROL_CENTER, ownShape = true) { radiiOf(d) ?: GlassSkin.uniform(24 * dp) }
            }
        }
    }

    private fun track(d: Drawable, host: View, surface: Surface, ownShape: Boolean = false, radii: () -> FloatArray?) {
        if (tracked[d]?.host?.get() === host) return
        if (!settingsAttached) { settingsAttached = true; HookSettings.attach(host.context); followLockState(host.context) }
        tracked[d] = Target(host, surface, radii, ownShape)
        val draw = d.javaClass.getMethod("draw", Canvas::class.java)
        if (hookedDraws.add(draw)) {
            XposedBridge.hookMethod(draw, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    val t = tracked[p.thisObject] ?: return
                    try {
                        if (drawSkin(p.thisObject as Drawable, p.args[0] as Canvas, t)) p.result = null
                    } catch (e: Throwable) {
                        Log.e(TAG, "skin draw", e)   // original draw continues
                    }
                }
            })
            Log.i(TAG, "skin hook on ${draw.declaringClass.name}.draw for ${surface.key}")
        }
        host.invalidate()
    }

    /** True when the skin replaced the original draw. */
    private fun drawSkin(d: Drawable, c: Canvas, t: Target): Boolean {
        if (!PANEL_SKIN_DRAW) return false
        val host = t.host.get() ?: return false
        val surface = cardSurface(t.surface, host)
        val st = GlassSettings[surface, isNight(host)]
        if (!st.enabled || GlassAccessibility.reducedTransparency(host.context)) { dropBlur(host); return false }
        val color = colorOf(d, host)
        val dp = host.resources.displayMetrics.density
        rect.set(d.bounds)
        var radii = if (st.cornerDp != GlassStyle.ORIGINAL && !t.ownShape) cornerOverride(st, rect, dp)
            else t.radii() ?: GlassSkin.uniform(16 * dp)
        radii = insetForOutline(rect, radii, st, dp)
        // On-state tiles are a solid accent fill: keep them as a strong tint.
        val active = color?.takeIf { t.surface == Surface.CONTROL_CENTER && isSolid(it) }
        drawGlass(host, c, rect, radii, surface, st, active, dp)   // keyed by the view: Nubia swaps a row's drawable on every content refresh
        return true
    }

    /**
     * The outline ring is drawn outside the glass, but tiles and cards fill their views edge to edge and the views
     * clip at their bounds (the ring was cut along the straight edges and only showed at the rounded corners).
     * Pulls [rect] in by the ring's width and returns the matching radii, so the ring lands inside the view.
     */
    private fun insetForOutline(rect: RectF, radii: FloatArray, st: GlassStyle, dp: Float): FloatArray {
        if (st.outline <= 0.01f || st.outlineWidthDp <= 0.02f) return radii
        val inset = st.outlineWidthDp * dp + 0.5f
        if (rect.width() <= 4 * inset || rect.height() <= 4 * inset) return radii
        rect.inset(inset, inset)
        return FloatArray(8) { (radii[it] - inset).coerceAtLeast(0f) }
    }

    /** A notification card on the lock screen is the lock screen's: its own switch, look and material. */
    private fun cardSurface(s: Surface, host: View): Surface =
        if (s == Surface.NOTIFICATION && isLocked(host)) Surface.LOCK_CARD else s

    /**
     * One card or tile. Notification cards appear over three backdrops:
     *  - the open shade (dimmed): light panel glass, white text;
     *  - the lock screen (undimmed): frosted glass in the tone of Nubia's text;
     *  - an app, as a heads-up (undimmed): a dark body, white text.
     */
    private fun drawGlass(host: View, c: Canvas, r: RectF, radii: FloatArray, surface: Surface, st: GlassStyle, active: Int?, dp: Float, withBlur: Boolean = true) {
        val night = isNight(host)
        val body = when {
            surface == Surface.LOCK_CARD -> Looks.lockCardBody(st, night)
            // A heads-up over an app: frosted glass in the tone of Nubia's own text, as on the lock screen.
            surface == Surface.NOTIFICATION && !shadeOpen() -> Looks.headsUpBody(st, night)
            else -> Looks.panelBody(surface, st, night, active)
        }
        if ((surface == Surface.NOTIFICATION && shadeOpen()) || surface == Surface.CONTROL_CENTER) {
            noteGlassArea(host, r, surface, body, active != null)
        }
        if (surface == Surface.LOCK_CARD && withBlur && drawLockCardLens(host, c, r, radii, st, body, dp)) {
            return
        }
        if ((surface == Surface.NOTIFICATION || surface == Surface.CONTROL_CENTER) && withBlur &&
            drawPanelLens(host, c, r, radii, surface, st, body, dp)) {
            dropBlur(host)
            return
        }
        // Without the dim layer the scrim is in the window, and a blur region would be dimmed twice.
        if (withBlur && dim.available) {
            val window = if (surface == Surface.CONTROL_CENTER) CC_WINDOW else SHADE_WINDOW
            val px = if ((surface == Surface.NOTIFICATION || surface == Surface.CONTROL_CENTER) && windowOpen(window)) cardBlurPx(surface, st)
                else st.blurPx(Looks.PANEL_CARD_BLUR_PX)
            liveBlur(host, c, r, radii, px, Looks.panelSaturation(st))
        }
        val rot = host.rotation
        if (kotlin.math.abs(rot) > 1f) {
            val rad = Math.toRadians((-rot).toDouble())
            val cos = kotlin.math.cos(rad).toFloat()
            val sin = kotlin.math.sin(rad).toFloat()
            val lx = st.lightX * cos - st.lightY * sin
            val ly = st.lightX * sin + st.lightY * cos
            skin.drawPanel(c, r, radii, body, Looks.specular(surface) * st.glow, dp, st.edgeRgb, st.glowRgb, lx, ly)
        } else {
            skin.drawPanel(c, r, radii, body, Looks.specular(surface) * st.glow, dp, st)
        }
    }

    // ---- Refractive lens on notification cards and control-centre tiles, over the home screen ----

    private val panelLenses = WeakHashMap<View, LensGlass>()
    private val panelLensRadii = WeakHashMap<View, FloatArray>()
    private val panelLensAt = WeakHashMap<View, Long>()
    private val watchedPanelRoots = WeakHashMap<View, Boolean>()
    private var panelBackdrop: PanelBackdrop? = null
    /** Per window (shade / control centre): is the home screen behind it? Checked once each time it opens. */
    private val homeBehind = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * What the panel shows behind its cards over the home screen: the pre-blurred home wallpaper under the panel's
     * dim, the backdrop dock, folders and widgets use. Not attached; drawn into each card's lens.
     */
    @android.annotation.SuppressLint("ViewConstructor")
    private class PanelBackdrop(ctx: android.content.Context) : OffscreenView(ctx) {
        var veil = 0
            set(value) { if (field != value) { field = value; bumpVersion() } }
        private val paint = android.graphics.Paint()

        var capture: android.graphics.Bitmap? = null
            set(value) { if (field !== value) { field = value; bumpVersion() } }
        var blur: PanelBlur? = null
            set(value) { if (field !== value) { field = value; bumpVersion() } }

        override val contentVersion: Long
            get() {
                val b = blur
                val inner = if (capture != null && b != null && b.w > 0 && b.node.hasDisplayList()) {
                    b.version
                } else {
                    WallpaperBackdrop.sharedBlurred(context).contentVersion
                }
                if (inner == LIVE) return LIVE
                return (currentVersion * 1000003L) xor inner
            }

        override fun onDraw(c: Canvas) {
            val b = blur
            if (capture != null && b != null && b.w > 0 && b.node.hasDisplayList() && c.isHardwareAccelerated) {
                val save = c.save()
                c.scale(width / b.w.toFloat(), height / b.h.toFloat())
                c.drawRenderNode(b.node)
                c.restoreToCount(save)
            } else {
                val wp = WallpaperBackdrop.sharedBlurred(context)
                wp.layoutTo(width, height)
                wp.draw(c)
            }
            drawVeil(c, veil)
        }
    }

    // ---- The volume flyout ----

    /**
     * Nubia's volume dialog root (`VolumeDialogBackView`) has a `ClipRectsDrawable` background that paints, under the
     * slider panel, the optional second panel and the ringer button (its three rects, in the view's coordinates), a
     * blurred screenshot taken once plus a dark wash and a soft shadow. With [Surface.VOLUME] on, the drawable draws a
     * refractive lens per rect instead, over the live capture of what is behind the dialog: the dialog's window counts
     * as an open panel window ([VOLUME_WINDOW]) while it is attached, so the panel capture loop runs and leaves it out.
     */
    private fun hookVolume(cl: ClassLoader) {
        val back = XposedHelpers.findClassIfExists("com.zte.mifavor.views.VolumeDialogBackView", cl)
        val clip = XposedHelpers.findClassIfExists("com.zte.mifavor.views.ClipRectsDrawable", cl)
        if (back == null || clip == null) { Log.w(TAG, "volume dialog classes not found"); return }
        try {
            XposedHelpers.findAndHookMethod(back, "onAttachedToWindow", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    val v = p.thisObject as View
                    // The window surface exists after the first traversal.
                    v.post { try { volumeShown(v, true) } catch (t: Throwable) { Log.e(TAG, "volume open", t) } }
                }
            })
            XposedHelpers.findAndHookMethod(back, "onDetachedFromWindow", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    try { volumeShown(p.thisObject as View, false) } catch (t: Throwable) { Log.e(TAG, "volume close", t) }
                }
            })
            XposedHelpers.findAndHookMethod(clip, "draw", Canvas::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try { if (drawVolume(p.thisObject as Drawable, p.args[0] as Canvas)) p.result = null } catch (t: Throwable) {
                        Log.e(TAG, "volume draw", t)   // Nubia's own background draws
                    }
                }
            })
            Log.i(TAG, "volume dialog hooks installed")
        } catch (t: Throwable) {
            Log.e(TAG, "volume hooks", t)
        }
        hookVolumeAssist(cl)
        hookVolumeSlider(cl)
    }

    /**
     * The music button beside the flyout (`MultiAppVolumesEntranceWindow`, its own window): `VolumeAssistIconContainer`
     * with a `ShadowDrawable` background painting a shadow ring and a solid circle. With [Surface.VOLUME] on it is a
     * refractive glass circle like the flyout's panels; the window is left out of the capture while attached.
     */
    private fun hookVolumeAssist(cl: ClassLoader) {
        val box = XposedHelpers.findClassIfExists("com.zte.feature.volume.zsound.VolumeAssistIconContainer", cl)
        val shadow = XposedHelpers.findClassIfExists("com.zte.feature.volume.zsound.ShadowDrawable", cl)
        if (box == null || shadow == null) { Log.w(TAG, "volume music button classes not found"); return }
        try {
            XposedHelpers.findAndHookMethod(box, "onAttachedToWindow", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    val v = p.thisObject as View
                    v.post { try { assistShown(v, true) } catch (t: Throwable) { Log.e(TAG, "volume music open", t) } }
                }
            })
            XposedHelpers.findAndHookMethod(box, "onDetachedFromWindow", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    try { assistShown(p.thisObject as View, false) } catch (t: Throwable) { Log.e(TAG, "volume music close", t) }
                }
            })
            XposedHelpers.findAndHookMethod(shadow, "draw", Canvas::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try { if (drawAssist(p.thisObject as Drawable, p.args[0] as Canvas)) p.result = null } catch (t: Throwable) {
                        Log.e(TAG, "volume music draw", t)
                    }
                }
            })
            Log.i(TAG, "volume music button hooks installed")
        } catch (t: Throwable) {
            Log.e(TAG, "volume music hooks", t)
        }
    }

    private var assistHost: java.lang.ref.WeakReference<View>? = null
    /** The button's round face (ring + disc), which the glass circle takes the place of. */
    private var assistFace: java.lang.ref.WeakReference<View>? = null
    private val assistFaces = WeakHashMap<Drawable, Boolean>()
    private var assistFacesHooked = false
    private var faceSkipLogged = false

    /** Skips the ring and disc drawables (by identity) while the music button is glass. */
    private fun hookAssistFaces() {
        if (assistFacesHooked) return
        assistFacesHooked = true
        val skip = object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                if (assistFaces.isEmpty() || assistFaces[p.thisObject] != true) return
                try {
                    val host = assistHost?.get() ?: return
                    if (GlassSettings[Surface.VOLUME, isNight(host)].enabled && !GlassAccessibility.reducedTransparency(host.context)) {
                        p.result = null
                        if (!faceSkipLogged) { faceSkipLogged = true; Log.i(TAG, "volume music face skipped: ${p.thisObject.javaClass.name}") }
                    }
                } catch (t: Throwable) { Log.e(TAG, "volume music face", t) }
            }
        }
        try {
            XposedHelpers.findAndHookMethod(android.graphics.drawable.GradientDrawable::class.java, "draw", Canvas::class.java, skip)
            XposedHelpers.findAndHookMethod(android.graphics.drawable.LayerDrawable::class.java, "draw", Canvas::class.java, skip)
        } catch (t: Throwable) { Log.e(TAG, "volume music face hooks", t) }
    }

    private fun assistShown(v: View, shown: Boolean) {
        followMoves(v, shown && v.isAttachedToWindow)
        if (shown) {
            if (!v.isAttachedToWindow) return
            assistHost = java.lang.ref.WeakReference(v)
            val sc = try {
                XposedHelpers.callMethod(XposedHelpers.callMethod(v, "getViewRootImpl"), "getSurfaceControl") as? android.view.SurfaceControl
            } catch (t: Throwable) { Log.w(TAG, "volume music surface", t); null }
            if (sc != null && sc.isValid) panelSurfaces[ASSIST_WINDOW] = sc
            setWindowOpen(ASSIST_WINDOW, true)
            // Nubia's button face: a white ring (volume_assist_bg's image) and a blue disc (volume_assist_icon's
            // background) over the shadow drawable. Glass replaces both; the note on top stays and takes the ink.
            fun walk(x: View) {
                when (idName(x)) {
                    "volume_assist_bg" -> (x as? android.widget.ImageView)?.drawable?.let { assistFaces[it] = true }
                    "volume_assist_icon" -> x.background?.let { assistFaces[it] = true }
                    "volume_assist_icon_container" -> assistFace = java.lang.ref.WeakReference(x)
                }
                if (x is android.view.ViewGroup) for (k in 0 until x.childCount) walk(x.getChildAt(k))
            }
            walk(v)
            hookAssistFaces()
            Log.i(TAG, "volume music button: ${assistFaces.size} face drawables, face view ${assistFace?.get() != null}")
            for (d in assistFaces.keys) d.invalidateSelf()
            v.invalidate()
        } else {
            if (assistHost?.get() === v) assistHost = null
            panelSurfaces.remove(ASSIST_WINDOW)
            setWindowOpen(ASSIST_WINDOW, false)
        }
    }

    private fun drawAssist(d: Drawable, c: Canvas): Boolean {
        val host = assistHost?.get() ?: return false
        if (host.background !== d) return false
        val night = isNight(host)
        val st = GlassSettings[Surface.VOLUME, night]
        if (!st.enabled || GlassAccessibility.reducedTransparency(host.context)) return false
        val dp = host.resources.displayMetrics.density
        val face = assistFace?.get()?.takeIf { it.width > 0 && it.isAttachedToWindow }
        val r: Float
        if (face != null) {
            // The glass circle is the button's own face, where Nubia's ring and disc were.
            val a = IntArray(2).also { face.getLocationInWindow(it) }
            val h = IntArray(2).also { host.getLocationInWindow(it) }
            r = face.width / 2f
            val cx = a[0] - h[0] + face.width / 2f
            val cy = a[1] - h[1] + face.height / 2f
            volumeRect.set(cx - r, cy - r, cx + r, cy + r)
        } else {
            r = (XposedHelpers.getFloatField(d, "radius")).takeIf { it > 1f } ?: return false
            val b = d.bounds
            volumeRect.set(b.exactCenterX() - r, b.exactCenterY() - r, b.exactCenterX() + r, b.exactCenterY() + r)
        }
        val body = Looks.panelBody(Surface.CONTROL_CENTER, st, night, null)
        noteGlassArea(host, volumeRect, Surface.VOLUME, body, false)
        val cap = panelCapture?.takeIf { !it.isRecycled }
        if (cap != null && c.isHardwareAccelerated && drawVolumeLens(host, c, 3, volumeRect, r, st, body, dp, night)) return true
        skin.drawPanel(c, volumeRect, GlassSkin.uniform(r), body, Looks.specular(Surface.CONTROL_CENTER) * st.glow, dp, st)
        return true
    }

    /**
     * The flyout's volume bars (`ColorSeekBarZTE`, rotated 270°): Nubia draws a flat track, a gradient fill bitmap and
     * a thumb dot. With [Surface.VOLUME] on, track and fill are glass skins (the fill tinted in Nubia's stream colour,
     * so it reads as coloured glass) and the dot is kept.
     */
    private fun hookVolumeSlider(cl: ClassLoader) {
        val bar = XposedHelpers.findClassIfExists("com.zte.mifavor.widget.ColorSeekBarZTE", cl) ?: run {
            Log.w(TAG, "volume slider class not found"); return
        }
        try {
            XposedHelpers.findAndHookMethod(bar, "onDraw", Canvas::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try { if (drawVolumeBar(p.thisObject as View, p.args[0] as Canvas)) p.result = null } catch (t: Throwable) {
                        Log.e(TAG, "volume bar draw", t)
                    }
                }
            })
            Log.i(TAG, "volume slider hook installed")
        } catch (t: Throwable) {
            Log.e(TAG, "volume slider hook", t)
        }
    }

    private fun drawVolumeBar(v: View, c: Canvas): Boolean {
        if (!inVolume(v) || GlassAccessibility.reducedTransparency(v.context)) return false
        return VolumeBars.draw(v, c)
    }

    /** The volume dialog's root while shown: the host the lenses are drawn for. */
    private var volumeHost: java.lang.ref.WeakReference<View>? = null
    /** The flyout's three panels, then the music button (index 3). */
    private val volumeLenses = arrayOfNulls<LensGlass>(4)
    private val volumeRadii = Array(4) { FloatArray(4) }
    private val volumeRect = RectF()

    /** Volume flyout views whose glass is re-recorded when they move ([followMoves]), with their listener. */
    private val moveWatch = WeakHashMap<View, Pair<android.view.ViewTreeObserver, android.view.ViewTreeObserver.OnPreDrawListener>>()

    /**
     * The flyout and the music button slide in and out by their translation (a property animation), which moves the
     * recorded drawing without drawing it again: the glass then showed what was behind the panel where it last drew,
     * sliding along with it, and snapped back when the animation ended (the flyout's blink, seen frame by frame in a
     * screen recording). Each frame its screen position changed, the view is redrawn so the lens samples the backdrop
     * where the panel is now.
     */
    private fun followMoves(v: View, on: Boolean) {
        moveWatch.remove(v)?.let { (vto, l) -> try { if (vto.isAlive) vto.removeOnPreDrawListener(l) } catch (_: Throwable) {} }
        if (!on) return
        val at = IntArray(2).also { v.getLocationOnScreen(it) }
        val now = IntArray(2)
        val l = android.view.ViewTreeObserver.OnPreDrawListener {
            try {
                v.getLocationOnScreen(now)
                if (now[0] != at[0] || now[1] != at[1]) { at[0] = now[0]; at[1] = now[1]; v.invalidate() }
            } catch (_: Throwable) {}
            true
        }
        val vto = v.viewTreeObserver
        vto.addOnPreDrawListener(l)
        moveWatch[v] = vto to l
    }

    private fun volumeShown(v: View, shown: Boolean) {
        followMoves(v, shown && v.isAttachedToWindow)
        if (shown) {
            if (!v.isAttachedToWindow) return
            volumeHost = java.lang.ref.WeakReference(v)
            val sc = try {
                XposedHelpers.callMethod(XposedHelpers.callMethod(v, "getViewRootImpl"), "getSurfaceControl") as? android.view.SurfaceControl
            } catch (t: Throwable) { Log.w(TAG, "volume surface", t); null }
            if (sc != null && sc.isValid) panelSurfaces[VOLUME_WINDOW] = sc
            setWindowOpen(VOLUME_WINDOW, true)
            v.invalidate()
        } else {
            if (volumeHost?.get() === v) volumeHost = null
            panelSurfaces.remove(VOLUME_WINDOW)
            setWindowOpen(VOLUME_WINDOW, false)
        }
    }

    /** True when the volume panels were drawn as glass (Nubia's drawable is skipped). */
    private fun drawVolume(d: Drawable, c: Canvas): Boolean {
        val host = volumeHost?.get() ?: return false
        if (host.background !== d) return false
        val night = isNight(host)
        val st = GlassSettings[Surface.VOLUME, night]
        if (!st.enabled || GlassAccessibility.reducedTransparency(host.context)) return false
        val dp = host.resources.displayMetrics.density
        val rad = (XposedHelpers.callMethod(d, "getRad") as Number).toFloat()
        val radExpanded = (XposedHelpers.callMethod(d, "getRadExpaned") as Number).toFloat()
        val rects = arrayOf("rowsRect", "rows2Rect", "ringerRect").map { XposedHelpers.getObjectField(d, it) as RectF }
        // The control centre's body for the mode (light glass in light mode, user report); the glyphs then take light
        // or dark ink by contrast ([lightInk]), so the glass area of each panel is noted for it.
        val body = Looks.panelBody(Surface.CONTROL_CENTER, st, night, null)
        val cap = panelCapture?.takeIf { !it.isRecycled }
        // One area per host view: the union of the flyout's panels (same body, so the ink estimate is the same).
        val all = RectF()
        rects.forEach { if (!it.isEmpty) all.union(it) }
        if (!all.isEmpty) noteGlassArea(host, all, Surface.VOLUME, body, false)
        rects.forEachIndexed { i, src ->
            if (src.isEmpty) return@forEachIndexed
            val corner = when {
                st.cornerDp != GlassStyle.ORIGINAL -> cornerOverride(st, src, dp)[0]
                i == 0 && src.width() > rad * 2 -> radExpanded
                else -> rad
            }.coerceAtMost(minOf(src.width(), src.height()) / 2f)
            volumeRect.set(src)
            val radii = GlassSkin.uniform(corner)
            if (cap != null && c.isHardwareAccelerated && drawVolumeLens(host, c, i, volumeRect, corner, st, body, dp, night)) return@forEachIndexed
            skin.drawPanel(c, volumeRect, radii, body, Looks.specular(Surface.CONTROL_CENTER) * st.glow, dp, st)
        }
        return true
    }

    /**
     * Blur under the volume flyout. Unlike the control centre's tiles there is no window blur behind it, so the lens
     * carries all of it: Nubia's full panel radius, scaled by the volume look's Blur.
     */
    private fun volumeBlurPx(st: GlassStyle): Float =
        Looks.NUBIA_BLUR_PX * st.blur / 100f

    private fun drawVolumeLens(host: View, c: Canvas, i: Int, r: RectF, corner: Float, st: GlassStyle, body: Int, dp: Float, night: Boolean): Boolean {
        val root = host.rootView ?: return false
        if (root.width <= 0 || root.height <= 0) return false
        val back = panelBackdrop ?: PanelBackdrop(host.context.applicationContext).also {
            panelBackdrop = it
            WallpaperBackdrop.sharedBlurred(host.context).addListener { redrawCards() }
        }
        // The capture is display-sized; the backdrop is laid out to the display so the lens maps screen to capture.
        val dm = android.util.DisplayMetrics()
        @Suppress("DEPRECATION") (host.display ?: return false).getRealMetrics(dm)
        val cap = panelCapture?.takeIf { !it.isRecycled }
        val blur = panelBlurFor(Surface.VOLUME)
        if (cap != null) blur.update(cap, volumeBlurPx(st) * CAPTURE_SCALE)
        back.layoutTo(dm.widthPixels, dm.heightPixels)
        back.capture = cap
        back.blur = blur
        back.veil = Looks.volumeVeil(st, night)
        val lens = volumeLenses[i] ?: Looks.base(Surface.CONTROL_CENTER, host.context, night).also { volumeLenses[i] = it }
        Looks.style(lens, Surface.CONTROL_CENTER, dp, corner, night = night, preBlurred = true, st = st)
        lens.glassTint = body
        lens.frostCoat = !st.tinted
        val r4 = volumeRadii[i]
        r4.fill(corner)
        lens.cornerRadii4 = r4
        return lens.draw(c, host, back, r)
    }

    // ---- What is behind the shade / control centre, for their cards' lens ----

    /** The panels' window surfaces, from the blur call: left out of the capture so only what is behind remains. */
    private val panelSurfaces = java.util.concurrent.ConcurrentHashMap<String, android.view.SurfaceControl>()
    /** The display under the open panels, shrunk and blurred once; null while closed or when capture failed. */
    @Volatile private var panelCapture: android.graphics.Bitmap? = null
    private val captureGen = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var captureActive = false
    private var captureFailed = false
    /** Last time a panel window's blur moved or was touched: capture at the screen refresh rate for 5 s. */
    @Volatile private var panelMotionAt = 0L
    @Volatile private var panelTouchDown = false
    private var frameIntervalAt = 0L
    private var cachedFrameIntervalMs = CAPTURE_INTERVAL_MS
    private val captureExec = dev.nebula.glass.Workers.serial("NebulaCapture")

    /** Current display frame interval in ms (tracks 60 / 90 / 120 / 144 Hz refresh rate settings), cached for 2 s. */
    private fun screenFrameIntervalMs(): Long {
        val now = SystemClock.uptimeMillis()
        if (now - frameIntervalAt > REFRESH_POLL_MS) {
            frameIntervalAt = now
            val hz = try {
                val app = HookContext.application()
                val dm = app?.getSystemService(android.hardware.display.DisplayManager::class.java)
                dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.refreshRate?.takeIf { it >= 30f } ?: 60f
            } catch (_: Throwable) { 60f }
            cachedFrameIntervalMs = Math.round(1000f / hz).toLong().coerceIn(6L, 33L)
        }
        return cachedFrameIntervalMs
    }

    /**
     * While a panel is open, keep capturing the display without the panel windows (SystemUI may, it takes the
     * screenshots), so the cards refract the live app or home screen behind them, the way the lock cards refract the
     * lock screen. One capture at a time, off the main thread, aiming at [CAPTURE_INTERVAL_MS] (60 Hz) while a panel
     * moves and [CAPTURE_IDLE_INTERVAL_MS] while it is still: the next one
     * starts only after the last was delivered, so a slow frame lowers the rate instead of queueing work. Each capture
     * is quarter size and blurred once on the GPU, so no card runs a GPU blur.
     */
    private fun captureBehindPanels() {
        if (captureFailed) return
        val gen = captureGen.incrementAndGet()
        captureActive = true
        // Let the window manager settle the panel's first frame before capturing under it.
        main.postDelayed({ captureLoop(gen) }, CAPTURE_DELAY_MS)
    }

    @Volatile private var screenInteractive = true

    private fun captureLoop(gen: Int) {
        if (gen != captureGen.get() || captureFailed || !screenInteractive || windowsOpen.values.none { it }) {
            if (gen == captureGen.get()) captureActive = false
            return
        }
        val excludes = panelSurfaces.values.filter { it.isValid }.toTypedArray()
        if (excludes.isEmpty()) {
            // SurfaceControls may be transiently invalid while a panel window recreates; retry while open.
            main.postDelayed({ captureLoop(gen) }, CAPTURE_DELAY_MS)
            return
        }
        val started = SystemClock.uptimeMillis()
        val inMotion = panelTouchDown || (started - panelMotionAt < CAPTURE_MOTION_HOLD_MS)
        val lumaGap = if (inMotion || inkRefreshPending) LUMA_INTERVAL_MS else LUMA_IDLE_INTERVAL_MS
        captureExec.execute {
            val t0 = SystemClock.elapsedRealtimeNanos()
            val out = try { captureDisplay(excludes) } catch (t: Throwable) {
                if (!captureFailed) Log.w(TAG, "panel capture unavailable, cards fall back to the wallpaper", t)
                captureFailed = true
                null
            }
            noteCaptureTime((SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000f)
            val luma = if (out != null && started - lumaAt >= lumaGap) { lumaAt = started; measureLuma(excludes) } else null
            main.post {
                if (luma != null && gen == captureGen.get()) setBackLuma(luma)
                if (gen != captureGen.get() || !screenInteractive || windowsOpen.values.none { it }) {
                    if (gen == captureGen.get()) captureActive = false
                    return@post
                }
                // Never recycled here: the render thread may still draw the previous capture; the GC frees it.
                panelCapture = out
                if (out != null) {
                    // Each open panel surface keeps its own blurred RenderNode so control-centre / shade / volume
                    // radii never leak into each other (e.g. a closed or unseen control centre zeroing shade cards).
                    val appCtx = HookContext.application()
                    val shadeOpen = windowsOpen[SHADE_WINDOW] == true
                    val ccOpen = windowsOpen[CC_WINDOW] == true
                    val volOpen = windowsOpen[VOLUME_WINDOW] == true
                    val assistOpen = windowsOpen[ASSIST_WINDOW] == true
                    if (shadeOpen) {
                        val st = GlassSettings[Surface.NOTIFICATION, appCtx]
                        panelBlurFor(Surface.NOTIFICATION).update(out, cardBlurPx(Surface.NOTIFICATION, st) * CAPTURE_SCALE)
                    }
                    if (ccOpen) {
                        val st = GlassSettings[Surface.CONTROL_CENTER, appCtx]
                        panelBlurFor(Surface.CONTROL_CENTER).update(out, cardBlurPx(Surface.CONTROL_CENTER, st) * CAPTURE_SCALE)
                    }
                    if (volOpen || assistOpen) {
                        val st = GlassSettings[Surface.VOLUME, appCtx]
                        panelBlurFor(Surface.VOLUME).update(out, volumeBlurPx(st) * CAPTURE_SCALE)
                    }
                    if (shadeOpen || ccOpen) redrawOpenPanelCards(shadeOpen, ccOpen)
                    if (volOpen) volumeHost?.get()?.invalidate()
                    if (assistOpen) assistHost?.get()?.invalidate()
                }
                // Touch / motion: target the current screen refresh rate for up to 5 s after touch stops so
                // animations play out at full framerate; once idle, drop to 10 Hz for live background video.
                val highRate = panelTouchDown || (started - panelMotionAt < CAPTURE_MOTION_HOLD_MS)
                val interval = if (highRate) screenFrameIntervalMs() else CAPTURE_IDLE_INTERVAL_MS
                val wait = (interval - (SystemClock.uptimeMillis() - started)).coerceAtLeast(0L)
                main.postDelayed({ captureLoop(gen) }, wait)
            }
        }
    }

    private var captureCount = 0
    private var captureMsSum = 0f

    /** Logs the average capture + blur time every 120 captures (about 2 s at 60 Hz). */
    private fun noteCaptureTime(ms: Float) {
        captureCount++
        captureMsSum += ms
        if (captureCount >= 120) {
            Log.i(TAG, "panel capture avg %.1f ms over %d".format(captureMsSum / captureCount, captureCount))
            captureCount = 0
            captureMsSum = 0f
        }
    }

    // Cached for the capture loop: the display token and the hidden ScreenCapture calls.
    private var captureToken: android.os.IBinder? = null
    private var builderCtor: java.lang.reflect.Constructor<*>? = null
    private var setExcludes: Method? = null
    private var setScale: Method? = null
    private var buildArgs: Method? = null
    private var captureCall: Method? = null
    private var asBitmap: Method? = null

    private fun captureDisplay(excludes: Array<android.view.SurfaceControl>, scale: Float = CAPTURE_SCALE): android.graphics.Bitmap? {
        val token = captureToken ?: run {
            val app = HookContext.application() ?: return null
            val dm = app.getSystemService(android.hardware.display.DisplayManager::class.java) ?: return null
            (android.hardware.display.DisplayManager::class.java.getMethod("getDisplayToken", Int::class.javaPrimitiveType)
                .invoke(dm, android.view.Display.DEFAULT_DISPLAY) as? android.os.IBinder)?.also { captureToken = it } ?: return null
        }
        if (builderCtor == null) {
            val builderCls = Class.forName("android.window.ScreenCapture\$DisplayCaptureArgs\$Builder")
            val baseCls = Class.forName("android.window.ScreenCapture\$CaptureArgs\$Builder")
            val argsCls = Class.forName("android.window.ScreenCapture\$DisplayCaptureArgs")
            setExcludes = baseCls.getMethod("setExcludeLayers", Array<android.view.SurfaceControl>::class.java)
            setScale = baseCls.getMethod("setFrameScale", Float::class.javaPrimitiveType)
            buildArgs = builderCls.declaredMethods.first { it.name == "build" && it.returnType == argsCls }
            captureCall = Class.forName("android.window.ScreenCapture").getMethod("captureDisplay", argsCls)
            builderCtor = builderCls.getConstructor(android.os.IBinder::class.java)
        }
        val b = builderCtor!!.newInstance(token)
        setExcludes!!.invoke(b, excludes)
        setScale!!.invoke(b, scale)
        val shot = captureCall!!.invoke(null, buildArgs!!.invoke(b)) ?: return null
        val getBitmap = asBitmap ?: shot.javaClass.getMethod("asBitmap").also { asBitmap = it }
        // A hardware bitmap over the capture's buffer: drawn and blurred on the GPU ([panelBlur]), never copied.
        return getBitmap.invoke(shot) as? android.graphics.Bitmap
    }

    /**
     * The latest capture in a render node that blurs it on the GPU once (at capture size, so the blur is small),
     * shared by every card's lens backdrop of the same panel surface. Main thread.
     */
    private class PanelBlur(name: String) {
        val node = android.graphics.RenderNode(name)
        var w = 0
        var h = 0
        var version = 1L
            private set
        private var bitmap: android.graphics.Bitmap? = null
        private var radius = -1f

        fun update(b: android.graphics.Bitmap, radiusPx: Float) {
            val r = radiusPx.coerceAtLeast(0f)
            var changed = false
            if (b !== bitmap || w != b.width || h != b.height || !node.hasDisplayList()) {
                bitmap = b
                w = b.width
                h = b.height
                node.setPosition(0, 0, w, h)
                val c = node.beginRecording(w, h)
                try { c.drawBitmap(b, 0f, 0f, null) } finally { node.endRecording() }
                changed = true
            }
            if (r != radius) {
                radius = r
                node.setRenderEffect(if (r > 0.1f)
                    android.graphics.RenderEffect.createBlurEffect(r, r, android.graphics.Shader.TileMode.CLAMP) else null)
                changed = true
            }
            if (changed) version++
        }

        fun clear() {
            bitmap = null
            w = 0
            h = 0
            radius = -1f
            version++
            node.setRenderEffect(null)
            node.discardDisplayList()
        }
    }

    private val panelBlurs = java.util.EnumMap<Surface, PanelBlur>(Surface::class.java)

    private fun panelBlurFor(s: Surface): PanelBlur =
        panelBlurs.getOrPut(s) { PanelBlur("nebulaPanelCapture_${s.key}") }

    // ---- Text and icon colour by contrast with what is really behind them ----

    /** Relative luminance (linear, 0..1) of what is behind the panels, at [LUMA_SCALE] of the display. */
    private class LumaMap(val w: Int, val h: Int, val l: FloatArray) {
        val displayW: Float get() = w / LUMA_SCALE
        val displayH: Float get() = h / LUMA_SCALE

        /** Mean over the screen rect, in display px. */
        fun mean(left: Float, top: Float, right: Float, bottom: Float): Float {
            val x0 = (left * LUMA_SCALE).toInt().coerceIn(0, w - 1)
            val x1 = (right * LUMA_SCALE).toInt().coerceIn(x0, w - 1)
            val y0 = (top * LUMA_SCALE).toInt().coerceIn(0, h - 1)
            val y1 = (bottom * LUMA_SCALE).toInt().coerceIn(y0, h - 1)
            var sum = 0f
            for (y in y0..y1) for (x in x0..x1) sum += l[y * w + x]
            return sum / ((x1 - x0 + 1) * (y1 - y0 + 1))
        }

        fun differs(o: LumaMap?): Boolean {
            if (o == null || o.w != w || o.h != h) return true
            var d = 0f
            for (i in l.indices) d += kotlin.math.abs(l[i] - o.l[i])
            return d / l.size > LUMA_CHANGE
        }
    }

    @Volatile private var backLuma: LumaMap? = null
    @Volatile private var lumaAt = 0L
    @Volatile private var inkRefreshPending = false
    private var inkTraceAt = 0L
    private var inkTraceOn = false

    /** `adb shell setprop debug.nebula.inktrace 1` logs panel foreground ink decisions (re-read every 2 s). */
    private fun inkTrace(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - inkTraceAt > 2000) {
            inkTraceAt = now
            inkTraceOn = try { XposedHelpers.callStaticMethod(Class.forName("android.os.SystemProperties"), "getBoolean", "debug.nebula.inktrace", false) == true } catch (_: Throwable) { false }
        }
        return inkTraceOn
    }

    private inline fun inkTraceLog(what: () -> String) {
        if (inkTrace()) Log.i(TAG, "inktrace ${SystemClock.uptimeMillis()} ${what()}")
    }

    private val inkSettleCheck = Runnable {
        if (windowsOpen[SHADE_WINDOW] != true && windowsOpen[CC_WINDOW] != true) return@Runnable
        panelLumaCache.clear()
        val roots = activePanelRoots().filter { it.isShown }
        inkTraceLog { "settleCheck roots=${roots.size} backLuma=${backLuma != null}" }
        try {
            for (r in roots) redrawContent(r, progress = true)
        } catch (t: Throwable) {
            Log.e(TAG, "ink settle redraw", t)
        }
    }

    private fun scheduleInkSettle() {
        main.removeCallbacks(inkSettleCheck)
        main.postDelayed(inkSettleCheck, INK_SETTLE_DELAY_MS)
    }

    private fun activePanelRoots(): Set<View> {
        val out = HashSet<View>()
        for (r in panelRoots.keys) if (r.isAttachedToWindow) out.add(r)
        for (h in hostsByDrawable) if (h.isAttachedToWindow) out.add(h.rootView)
        for (h in notifViews.keys) if (h.isAttachedToWindow) out.add(h.rootView)
        for (h in glassAreas.keys) if (h.isAttachedToWindow) out.add(h.rootView)
        return out
    }

    private val linear = FloatArray(256) { i ->
        val v = i / 255.0
        (if (v <= 0.04045) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4)).toFloat()
    }

    /** A tiny capture of what is behind the panels, as luminance. Capture thread. */
    private fun measureLuma(excludes: Array<android.view.SurfaceControl>): LumaMap? = try {
        val hw = captureDisplay(excludes, LUMA_SCALE)
        val sw = hw?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
        if (sw == null) null else {
            val px = IntArray(sw.width * sw.height)
            sw.getPixels(px, 0, sw.width, 0, 0, sw.width, sw.height)
            val l = FloatArray(px.size) { i ->
                val c = px[i]
                0.2126f * linear[(c shr 16) and 0xFF] + 0.7152f * linear[(c shr 8) and 0xFF] + 0.0722f * linear[c and 0xFF]
            }
            LumaMap(sw.width, sw.height, l).also { sw.recycle() }
        }
    } catch (t: Throwable) {
        Log.w(TAG, "panel luma", t); null
    }

    /** New luminance under the panels: text and icons whose best colour may have changed are redrawn. Main thread. */
    private fun setBackLuma(m: LumaMap) {
        val force = inkRefreshPending
        val changed = force || m.differs(backLuma)
        backLuma = m
        panelLumaCache.clear()
        if (!changed) return
        inkRefreshPending = false
        val roots = activePanelRoots().filter { it.isShown }
        inkTraceLog { "setBackLuma force=$force roots=${roots.size}" }
        for (root in roots) redrawContent(root, progress = true)
    }

    /** Where a card or tile's glass is (host-local rect), its glass body, and whether it is an on-state tile. */
    private class GlassArea(val r: RectF = RectF(), var surface: Surface = Surface.NOTIFICATION, var body: Int = 0, var active: Boolean = false)

    private val glassAreas = WeakHashMap<View, GlassArea>()
    private val inkLight = WeakHashMap<View, Boolean>()
    private val panelRoots = WeakHashMap<View, Boolean>()
    private val inkAt = IntArray(2)
    private val areaAt = IntArray(2)

    private fun noteGlassArea(host: View, r: RectF, surface: Surface, body: Int, active: Boolean) {
        if (kotlin.math.abs(host.rotation) > 1f) return   // the rotated sliders carry no text
        val a = glassAreas.getOrPut(host) { GlassArea() }
        a.r.set(r); a.surface = surface; a.body = body; a.active = active
    }

    private val whiteInk = android.graphics.Paint().apply { colorFilter = android.graphics.PorterDuffColorFilter(Color.WHITE, android.graphics.PorterDuff.Mode.SRC_IN) }
    private val darkInk = android.graphics.Paint().apply { colorFilter = android.graphics.PorterDuffColorFilter(0xFF111114.toInt(), android.graphics.PorterDuff.Mode.SRC_IN) }

    /**
     * The layer paint that recolours an icon at [v], or null to keep Nubia's own (dark in light mode, light in dark
     * mode; on-state tiles keep theirs). Before the first capture: white in light mode, as before.
     */
    private fun iconInk(v: View): android.graphics.Paint? {
        val night = isNight(v)
        // The volume flyout's own glyphs are white in both modes.
        if (inVolume(v)) return if (lightInk(v) ?: true) null else darkInk
        val want = lightInk(v) ?: if (night) return null else true
        if (want == night) return null
        return if (want) whiteInk else darkInk
    }

    /** The smallest visible card / tile glass under the screen point in [root], or null over the panel's own background. */
    private fun glassAreaAt(root: View?, x: Float, y: Float): GlassArea? {
        var best: GlassArea? = null
        var bestSize = Float.MAX_VALUE
        for ((host, a) in glassAreas) {
            if (root != null && host.rootView !== root) continue
            if (!host.isAttachedToWindow || !host.isShown || effectiveAlpha(host) <= 0.05f) continue
            host.getLocationOnScreen(areaAt)
            val l = areaAt[0] + a.r.left; val t = areaAt[1] + a.r.top
            if (x < l || y < t || x > l + a.r.width() || y > t + a.r.height()) continue
            val size = a.r.width() * a.r.height()
            if (size < bestSize) { best = a; bestSize = size }
        }
        return best
    }

    /**
     * Whether light ink reads better than dark at [v], from the luminance of what is behind it after the panel's
     * settled dim and, on a card or tile, its glass body. Null when unknown (no capture yet) or on an on-state tile,
     * whose solid fill keeps Nubia's own colours. A little hysteresis keeps text from flickering on busy backdrops.
     */
    private fun lightInk(v: View): Boolean? {
        val map = backLuma ?: return null
        if (v.width <= 0 || v.height <= 0) return null
        v.getLocationOnScreen(inkAt)
        val root = v.rootView
        val area = glassAreaAt(root, inkAt[0] + v.width / 2f, inkAt[1] + v.height / 2f)
        if (area?.active == true) return null
        val night = isNight(v)
        val volume = area?.surface == Surface.VOLUME || (area == null && inVolume(v))
        // Off the glass in dark mode (tile labels, headers): Nubia's dark panel window adds its own wash, which the
        // estimate below does not model, so a light home screen behind turned the labels dark on a dark panel
        // (user report). The dark panel is dark by design there: keep light ink.
        if (area == null && night && !volume) return true
        val surface = if (area?.surface == Surface.CONTROL_CENTER || (area == null && inControlCenter(v))) Surface.CONTROL_CENTER else Surface.NOTIFICATION
        val st = GlassSettings[surface, night]
        val pad = 24f * v.resources.displayMetrics.density
        var l = map.mean(inkAt[0] - pad, inkAt[1] - pad, inkAt[0] + v.width + pad, inkAt[1] + v.height + pad)
        if (volume) {
            // The flyout has no window wash: only the lens veil ([Looks.volumeVeil]) and, on its glass, the body.
            val veil = Looks.volumeVeil(GlassSettings[Surface.VOLUME, night], night)
            val va = Color.alpha(veil) / 255f
            l = va * Color.luminance(veil or 0xFF000000.toInt()) + (1f - va) * l
            if (area != null) {
                val a = Color.alpha(area.body) / 255f
                l = a * Color.luminance(area.body or 0xFF000000.toInt()) + (1f - a) * l
            }
        } else if (area == null) {
            l *= 1f - settledWindowScrim(surface, st)
        } else {
            // One ink for every card / tile of the panel: deciding per view under each card gave white text on some
            // cards and black on the next (user report). What is behind all of them, weighted by visible area, decides.
            val rawL = panelCardLuma(map, area.surface, root) ?: map.mean(0f, 0f, map.displayW, map.displayH)
            val scrim = settledCardScrim(surface, st)
            val body = Looks.panelBody(surface, st, night, null)
            val a = Color.alpha(body) / 255f
            l = a * Color.luminance(body or 0xFF000000.toInt()) + (1f - a) * (rawL * (1f - scrim))
            val prev = panelInk[area.surface]
            val light = when (prev) {
                true -> l < INK_EDGE * INK_HYSTERESIS
                false -> l < INK_EDGE / INK_HYSTERESIS
                null -> l < INK_EDGE
            }
            panelInk[area.surface] = light
            if (prev != light) {
                inkTraceLog { "panelInk ${area.surface.key} $prev->$light rawL=%.3f scrim=%.2f l=%.3f openR=${openRadius[surface]}".format(rawL, scrim, l) }
            }
            // Each view applies the ink when it draws: after a flip (swiping to the control centre and back moves
            // the cards over a different backdrop) the views not drawn since kept the old ink, so cards disagreed
            // until a refresh (user report). Redraw the whole panel's text on a change.
            if (prev != null && prev != light) redrawPanelInk(area.surface)
            return light
        }
        val light = when (inkLight[v]) {
            true -> l < INK_EDGE * INK_HYSTERESIS
            false -> l < INK_EDGE / INK_HYSTERESIS
            null -> l < INK_EDGE
        }
        inkLight[v] = light
        return light
    }

    /** Text and glyphs of every card / tile of [s], redrawn on the next frame (after the current draw). */
    private fun redrawPanelInk(s: Surface) {
        // From the window root: a card's glass host can be its background view, beside its text rather than above it.
        val roots = glassAreas.entries.filter { it.value.surface == s && it.key.isAttachedToWindow }.map { it.key.rootView }.toSet()
            .ifEmpty { activePanelRoots() }
        if (roots.isEmpty()) return
        main.post { try { for (h in roots) if (h.isShown) redrawContent(h, progress = true) } catch (t: Throwable) { Log.e(TAG, "ink redraw", t) } }
    }

    /** The ink last chosen for each panel's cards / tiles (hysteresis is per panel, not per view). */
    private val panelInk = java.util.EnumMap<Surface, Boolean>(Surface::class.java)
    private val panelLumaCache = java.util.EnumMap<Surface, Float>(Surface::class.java)
    private var panelLumaMap: LumaMap? = null
    private var panelLumaAt = 0L

    /**
     * Mean luminance behind every visible, on-screen, non-active card / tile of [s], weighted by visible area;
     * null when none is on-screen yet. Cached per luminance map for [PANEL_LUMA_MS].
     */
    private fun panelCardLuma(map: LumaMap, s: Surface, root: View?): Float? {
        val now = SystemClock.uptimeMillis()
        if (panelLumaMap !== map || now - panelLumaAt > PANEL_LUMA_MS) {
            panelLumaMap = map; panelLumaAt = now; panelLumaCache.clear()
        }
        panelLumaCache[s]?.let { return it }
        var sum = 0f
        var weight = 0f
        val maxW = map.displayW
        val maxH = map.displayH
        for ((host, a) in glassAreas) {
            if (a.surface != s || a.active) continue
            if (root != null && host.rootView !== root) continue
            if (!host.isAttachedToWindow || !host.isShown || effectiveAlpha(host) <= 0.05f) continue
            host.getLocationOnScreen(areaAt)
            val l = areaAt[0] + a.r.left; val t = areaAt[1] + a.r.top
            val cl = l.coerceIn(0f, maxW)
            val ct = t.coerceIn(0f, maxH)
            val cr = (l + a.r.width()).coerceIn(0f, maxW)
            val cb = (t + a.r.height()).coerceIn(0f, maxH)
            val visW = (cr - cl) * (cb - ct)
            if (visW <= 1f) continue
            sum += map.mean(cl, ct, cr, cb) * visW
            weight += visW
        }
        if (weight <= 0f) return null
        return (sum / weight).also { panelLumaCache[s] = it }
    }

    /** Settled (fully open) window scrim for ink contrast, independent of slide-down animation progress. */
    private fun settledWindowScrim(s: Surface, st: GlassStyle): Float = Looks.panelDim(s, st)

    /** Settled (fully open) card scrim for ink contrast, independent of slide-down animation progress. */
    private fun settledCardScrim(s: Surface, st: GlassStyle): Float =
        (settledWindowScrim(s, st) * GlassSettings.config.shapes.cardDimFactor(s)).coerceIn(0f, 1f)

    /** Nubia's blur radius per panel window as last set: it is the panel's open progress (full open ~150 px). */
    private val openRadius = java.util.concurrent.ConcurrentHashMap<Surface, Int>()

    /** The blur the panel window [s] shows behind its cards now, full-resolution px. */
    private fun windowBlurPx(s: Surface, st: GlassStyle): Float =
        (openRadius[s] ?: Looks.NUBIA_BLUR_PX.toInt()) * Looks.PANEL_BLUR_SCALE * st.blur / 100f

    /** The blur behind [s]'s cards / tiles: the window's, unless set apart in the part's settings. */
    private fun cardBlurPx(s: Surface, st: GlassStyle): Float = windowBlurPx(s, st) * GlassSettings.config.shapes.cardBlurFactor(s)

    /** The scrim over what [s]'s cards / tiles show: the window's, unless set apart. */
    private fun cardScrim(s: Surface, st: GlassStyle): Float =
        (windowScrim(s, st) * GlassSettings.config.shapes.cardDimFactor(s)).coerceIn(0f, 1f)

    /** The black scrim under panel window [s] now (0..1): its Dim, scaled by how far it is open. */
    private fun windowScrim(s: Surface, st: GlassStyle): Float =
        Looks.panelDim(s, st) * ((openRadius[s] ?: Looks.NUBIA_BLUR_PX.toInt()) / Looks.NUBIA_BLUR_PX).coerceIn(0f, 1f)

    /**
     * The lock cards' lens for the shade and control centre. Only over the home screen: their window blur shows
     * whatever is behind, and SystemUI can sample the wallpaper but not another app's window, so over an app (and
     * for heads-up cards) the frosted skin stays. The wallpaper is pre-blurred once, so no card runs a GPU blur.
     */
    private fun drawPanelLens(host: View, c: Canvas, r: RectF, radii: FloatArray, surface: Surface, st: GlassStyle, body: Int, dp: Float): Boolean {
        if (!c.isHardwareAccelerated || kotlin.math.abs(host.rotation) > 1f) return false
        val window = if (surface == Surface.CONTROL_CENTER) CC_WINDOW else SHADE_WINDOW
        if (!windowOpen(window) || isLocked(host)) return false
        val cap = panelCapture?.takeIf { !it.isRecycled }
        if (cap == null) {
            val home = homeBehind[window] ?: topIsLauncher(host.context).also { homeBehind[window] = it }
            if (!home) return false
            val wp = WallpaperBackdrop.sharedBlurred(host.context)
            if (wp.isLive || wp.bitmap == null) return false
        }
        val root = host.rootView ?: return false
        if (root.width <= 0 || root.height <= 0) return false
        val back = panelBackdrop ?: PanelBackdrop(host.context.applicationContext).also {
            panelBackdrop = it
            WallpaperBackdrop.sharedBlurred(host.context).addListener { redrawCards() }
        }
        val blur = panelBlurFor(surface)
        if (cap != null) blur.update(cap, cardBlurPx(surface, st) * CAPTURE_SCALE)
        back.layoutTo(root.width, root.height)
        back.capture = cap
        back.blur = blur
        back.veil = Color.argb((cardScrim(surface, st) * 255).toInt(), 0, 0, 0)
        watchPanelLenses(root)
        host.getLocationOnScreen(hostAt)
        panelLensAt[host] = (hostAt[0].toLong() shl 32) or (hostAt[1].toLong() and 0xffffffffL)

        val night = isNight(host)
        val lens = panelLenses.getOrPut(host) { Looks.base(surface, host.context, night) }
        // The backdrop already carries the window's blur and scrim: the lens adds no blur of its own.
        Looks.style(lens, surface, dp, radii[0], night = night, preBlurred = true, st = st)
        lens.glassTint = body
        lens.frostCoat = !st.tinted
        val r4 = panelLensRadii.getOrPut(host) { FloatArray(4) }
        r4[0] = radii[0]; r4[1] = radii[2]; r4[2] = radii[4]; r4[3] = radii[6]
        lens.cornerRadii4 = r4
        return lens.draw(c, host, back, r)
    }

    /** Whether the launcher is the top task (the home screen is what the panel blurs). */
    private fun topIsLauncher(ctx: android.content.Context): Boolean = try {
        @Suppress("DEPRECATION")
        val top = ctx.getSystemService(android.app.ActivityManager::class.java)?.getRunningTasks(1)?.firstOrNull()?.topActivity
        top?.packageName == LAUNCHER
    } catch (t: Throwable) {
        Log.w(TAG, "top task", t); false
    }

    /** Cards scroll and tiles animate without redrawing themselves: re-record a lens when its card moved. */
    private fun watchPanelLenses(root: View) {
        if (watchedPanelRoots.put(root, true) != null) return
        root.viewTreeObserver.addOnPreDrawListener {
            if (panelLensAt.isNotEmpty() && (windowsOpen[SHADE_WINDOW] == true || windowsOpen[CC_WINDOW] == true)) try {
                for ((h, prev) in panelLensAt.entries) {
                    if (!h.isAttachedToWindow || !h.isShown) continue
                    h.getLocationOnScreen(hostAt)
                    val now = (hostAt[0].toLong() shl 32) or (hostAt[1].toLong() and 0xffffffffL)
                    if (now != prev) h.invalidate()
                }
            } catch (_: Throwable) {}
            true
        }
    }

    /**
     * Per-depth lock-card backdrop pool so a front card capturing a peeking card behind it lets the
     * behind card record its real [LensGlass] display list rather than poisoning its `mRenderNode`
     * with flat `skin.drawPanel`. Sibling traversal follows strictly decreasing `(Z, childIndex)`
     * and is guarded by [capturingLockRows], so recursion is bounded and cycle-free.
     */
    private var lockCardCaptureDepth = 0
    private val capturingLockRows = HashSet<View>()
    private val lockCardLenses = WeakHashMap<View, LensGlass>()
    private val lockCardAt = WeakHashMap<View, Long>()
    private val lockCardClipRects = Array(MAX_LOCK_CARD_DEPTH) { RectF() }
    private val lockCardRadii4s = Array(MAX_LOCK_CARD_DEPTH) { FloatArray(4) }
    private val lockCardHostAts = Array(MAX_LOCK_CARD_DEPTH) { IntArray(2) }
    private val lockCardBackdrops = arrayOfNulls<LockSceneBackdrop>(MAX_LOCK_CARD_DEPTH)
    private var lockWpListening = false

    @android.annotation.SuppressLint("ViewConstructor")
    private inner class LockSceneBackdrop(ctx: android.content.Context) : OffscreenView(ctx) {
        var shadeRoot: android.view.ViewGroup? = null
        var cardRow: View? = null
        val wantScreen = RectF()
        private val loc = IntArray(2)
        private val veil = android.graphics.Paint()

        private fun overlaps(v: View): Boolean {
            if (!v.isShown || v.alpha <= 0.02f || v.width <= 0 || v.height <= 0) return false
            v.getLocationOnScreen(loc)
            val l = loc[0].toFloat()
            val t = loc[1].toFloat()
            val r = l + v.width * v.scaleX.coerceAtLeast(0.5f)
            val b = t + v.height * v.scaleY.coerceAtLeast(0.5f)
            return r > wantScreen.left && l < wantScreen.right && b > wantScreen.top && t < wantScreen.bottom
        }

        private fun drawBranch(c: Canvas, v: View) {
            if (!overlaps(v)) return
            v.getLocationOnScreen(loc)
            val save = c.save()
            val a = v.alpha
            if (a < 0.99f) {
                c.saveLayerAlpha(loc[0].toFloat(), loc[1].toFloat(), loc[0] + v.width.toFloat(), loc[1] + v.height.toFloat(), (a * 255).toInt())
            }
            c.translate(loc[0].toFloat(), loc[1].toFloat())
            if (v.scaleX != 1f || v.scaleY != 1f) c.scale(v.scaleX, v.scaleY, 0f, 0f)
            v.draw(c)
            c.restoreToCount(save)
        }

        override fun onDraw(c: Canvas) {
            val root = shadeRoot ?: return
            val wp = WallpaperBackdrop.sharedLock(context)
            wp.layoutTo(width, height)
            wp.draw(c)
            val lw = GlassSettings[Surface.LOCK_WIDGET, context]
            if (lw.enabled) {
                val dimA = Looks.backdropDim(Surface.LOCK_WIDGET, lw)
                if (dimA > 0f) {
                    veil.color = Color.argb((dimA * 255).toInt(), 0, 0, 0)
                    c.drawPaint(veil)
                }
            }
            fun named(n: String): View? {
                val id = root.resources.getIdentifier(n, "id", SYSTEMUI)
                return if (id != 0) root.findViewById(id) else null
            }
            val statusRoot = named("keyguard_status_view") ?: named("clock_status_view") ?: named("keyguard_clock_container")
            if (statusRoot != null) drawBranch(c, statusRoot)
            val widgetBox = named("keyguard_widget_container_id")
            if (widgetBox != null && (statusRoot == null || !isDescendant(widgetBox, statusRoot))) {
                drawBranch(c, widgetBox)
            }

            val row = cardRow
            val stack = row?.parent as? android.view.ViewGroup
            if (stack != null && lockCardCaptureDepth < MAX_LOCK_CARD_DEPTH - 1) {
                val added = capturingLockRows.add(row)
                lockCardCaptureDepth++
                try {
                    val myZ = row.translationZ + row.elevation
                    val myIdx = stack.indexOfChild(row)
                    for (i in 0 until stack.childCount) {
                        val sib = stack.getChildAt(i)
                        if (sib === row || sib in capturingLockRows || !sib.isShown || sib.alpha <= 0.02f) continue
                        val sibZ = sib.translationZ + sib.elevation
                        val behind = sibZ < myZ - 0.05f || (kotlin.math.abs(sibZ - myZ) <= 0.05f && i < myIdx)
                        if (behind) drawBranch(c, sib)
                    }
                } finally {
                    lockCardCaptureDepth--
                    if (added) capturingLockRows.remove(row)
                }
            }
        }

        private fun isDescendant(child: View, ancestor: View): Boolean {
            var p = child.parent
            while (p is View) { if (p === ancestor) return true; p = p.parent }
            return false
        }
    }

    private fun stackRowOf(v: View): View? {
        var cur: View? = v
        while (cur != null) {
            val p = cur.parent as? View
            if (p?.javaClass?.simpleName == "NotificationStackScrollLayout") return cur
            cur = p
        }
        return null
    }

    private fun drawLockCardLens(host: View, c: Canvas, r: RectF, radii: FloatArray, st: GlassStyle, body: Int, dp: Float): Boolean {
        if (!c.isHardwareAccelerated) return false
        val shadeRoot = host.rootView as? android.view.ViewGroup ?: return false
        if (shadeRoot.width <= 0 || shadeRoot.height <= 0) return false
        watchLockCards(shadeRoot)

        val wp = WallpaperBackdrop.sharedLock(host.context)
        val cutTopPx = maxOf(r.top, clipAmount(clipTopField, host).toFloat())
        val cutBotPx = r.bottom - clipAmount(clipBottomField, host)
        if (cutTopPx >= cutBotPx) { dropBlur(host); return true }

        val depth = lockCardCaptureDepth.coerceIn(0, MAX_LOCK_CARD_DEPTH - 1)
        val at = lockCardHostAts[depth]
        host.getLocationOnScreen(at)
        lockCardAt[host] = (at[0].toLong() shl 32) or (at[1].toLong() and 0xffffffffL)

        val lens = lockCardLenses.getOrPut(host) { Looks.base(Surface.LOCK_CARD, host.context, isNight(host)) }
        if (!wp.isLive && wp.bitmap != null && lens.isAvailable) {
            dropBlur(host)
            val back = lockCardBackdrops[depth] ?: LockSceneBackdrop(host.context.applicationContext).also {
                lockCardBackdrops[depth] = it
            }
            if (!lockWpListening) {
                lockWpListening = true
                wp.addListener { redrawCards() }
            }
            back.layoutTo(shadeRoot.width, shadeRoot.height)
            back.shadeRoot = shadeRoot
            back.cardRow = stackRowOf(host)
            val pad = 96f
            back.wantScreen.set(
                at[0] + r.left - pad,
                at[1] + cutTopPx - pad,
                at[0] + r.right + pad,
                at[1] + cutBotPx + pad,
            )

            val clipRect = lockCardClipRects[depth]
            clipRect.set(r.left, cutTopPx, r.right, cutBotPx)
            val cutAbove = cutTopPx > r.top + 0.5f
            val cutBelow = cutBotPx < r.bottom - 0.5f
            val r4 = lockCardRadii4s[depth]
            r4[0] = if (cutAbove) 0f else radii[0]
            r4[1] = if (cutAbove) 0f else radii[2]
            r4[2] = if (cutBelow) 0f else radii[4]
            r4[3] = if (cutBelow) 0f else radii[6]

            Looks.style(lens, Surface.LOCK_CARD, dp, radii[0], night = isNight(host), st = st)
            lens.glassTint = body
            lens.frostCoat = !st.tinted
            lens.cornerRadii4 = r4
            if (cutAbove || cutBelow) lens.outline = 0f
            lens.blurRadiusOverride = st.blurPx(14f * dp).coerceIn(0f, 80f)
            if (lens.draw(c, host, back, clipRect)) return true
        }
        return false
    }

    private val watchedLockRoots = WeakHashMap<View, Boolean>()
    private val lockVisRect = android.graphics.Rect()

    private fun watchLockCards(root: View) {
        if (watchedLockRoots.put(root, true) != null) return
        root.viewTreeObserver.addOnPreDrawListener {
            if (lockCardAt.isNotEmpty() && isLocked(root)) {
                try {
                    for ((h, prev) in lockCardAt.entries) {
                        if (!h.isAttachedToWindow || !h.isShown || !h.getGlobalVisibleRect(lockVisRect)) continue
                        h.getLocationOnScreen(hostAt)
                        val now = (hostAt[0].toLong() shl 32) or (hostAt[1].toLong() and 0xffffffffL)
                        if (now != prev) h.invalidate()
                    }
                } catch (_: Throwable) {}
            }
            true
        }
    }

    private class LiveBlur(val root: Any, val drawable: Drawable, host: View) {
        val host = WeakReference(host)
        var scroller: WeakReference<View>? = null
        var rectTop = 0f
        var cutTop = 0
        var lastAlpha = -1
        var windowName = ""
        // Last values handed to the BackgroundBlurDrawable: every setter call marks the blur region dirty
        // and schedules another compositor update, which blinked cards refreshed once a second.
        var appliedAlpha = -1
        var lastRadius = -1
        var lastSat = Float.NaN
        val lastCorners = FloatArray(4) { -1f }
        val lastBounds = android.graphics.Rect()
        var colorCleared = false
    }

    private var traceAt = 0L
    private var traceOn = false
    private var traceStacks = 0

    /** `adb shell setprop debug.nebula.blurtrace 1` logs every blur-region change (re-read every 2 s). */
    private fun trace(): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - traceAt > 2000) {
            traceAt = now
            val was = traceOn
            traceOn = try { XposedHelpers.callStaticMethod(Class.forName("android.os.SystemProperties"), "getBoolean", "debug.nebula.blurtrace", false) == true } catch (_: Throwable) { false }
            if (traceOn && !was) traceStacks = 0
        }
        return traceOn
    }

    private inline fun traceLog(host: View, what: () -> String) {
        if (trace()) Log.i(TAG, "blurtrace ${SystemClock.uptimeMillis()} ${host.javaClass.simpleName}@${Integer.toHexString(System.identityHashCode(host))} ${what()}")
    }

    /** Keyed by the drawable (cards, tiles) or the view (media cards). Guarded by itself: draws come from several threads. */
    private val liveBlurs = WeakHashMap<Any, LiveBlur>()
    private var liveBlurBroken = false

    /**
     * A real cross-window blur of whatever is behind the card or tile (another app, home): the same
     * `ViewRootImpl.createBackgroundBlurDrawable()` Nubia's lock-screen widgets use, drawn under the
     * skin. The compositor does the blur, so nothing is sampled in-process. A radius of 0 draws no blur.
     *
     * The compositor ignores the canvas clip, so a region inside a scroll view is cut to it here;
     * otherwise a scrolled tile's blur shows over the header.
     */
    private fun liveBlur(host: View, c: Canvas, rect: RectF, radii: FloatArray, radiusPx: Float, saturation: Float) {
        if (liveBlurBroken) return
        if (radiusPx < 1f) { dropBlur(host); return }
        try {
            val root = XposedHelpers.callMethod(host, "getViewRootImpl") ?: return
            val lb = synchronized(liveBlurs) {
                var x = liveBlurs[host]
                if (x == null || x.root !== root) {
                    traceLog(host) { "new region (replacing=${x != null})" }
                    x = LiveBlur(root, XposedHelpers.callMethod(root, "createBackgroundBlurDrawable") as Drawable, host).also {
                        it.windowName = topName(host)
                        scrollerOf(host)?.let { s -> it.scroller = WeakReference(s); followScroll(host.rootView) }
                    }
                    liveBlurs[host] = x
                }
                x
            }
            val b = lb.drawable
            lb.rectTop = rect.top
            lb.cutTop = cutTop(lb, host)
            // Rows sliding under each other or the shelf clip their canvas, which the compositor ignores too.
            val top = maxOf(rect.top + lb.cutTop, clipAmount(clipTopField, host).toFloat())
            val bottom = rect.bottom - clipAmount(clipBottomField, host)
            lb.lastAlpha = regionAlpha(lb, host)
            val wantAlpha = if (top >= bottom) 0 else lb.lastAlpha
            if (wantAlpha != lb.appliedAlpha) { traceLog(host) { "alpha ${lb.appliedAlpha}->$wantAlpha rect=$rect top=$top bottom=$bottom" }; b.alpha = wantAlpha; lb.appliedAlpha = wantAlpha }
            if (top >= bottom) return
            if (radiusPx.toInt() != lb.lastRadius) { XposedHelpers.callMethod(b, "setBlurRadius", radiusPx.toInt()); lb.lastRadius = radiusPx.toInt() }
            // Per corner (grouped cards round only some); square where the scroll view cuts.
            val cut = top > rect.top
            val cutBelow = bottom < rect.bottom
            // A radius of half the side or more is dropped by the compositor (square corners showed
            // behind pill sliders), so stay just under it.
            val most = (minOf(rect.width(), bottom - top) / 2f - 1f).coerceAtLeast(0f)
            fun r(i: Int) = radii[i].coerceAtMost(most)
            val cTL = if (cut) 0f else r(0); val cTR = if (cut) 0f else r(2)
            val cBL = if (cutBelow) 0f else r(6); val cBR = if (cutBelow) 0f else r(4)
            val lc = lb.lastCorners
            if (lc[0] != cTL || lc[1] != cTR || lc[2] != cBL || lc[3] != cBR) {
                traceLog(host) { "corners $cTL $cTR $cBL $cBR" }
                lc[0] = cTL; lc[1] = cTR; lc[2] = cBL; lc[3] = cBR
                XposedHelpers.callMethod(b, "setCornerRadius", cTL, cTR, cBL, cBR)
            }
            if (!lb.colorCleared) { lb.colorCleared = true; try { XposedHelpers.callMethod(b, "setColor", 0) } catch (_: Throwable) {} }   // no tint of its own: the skin supplies the body
            if (saturation != lb.lastSat) { lb.lastSat = saturation; try { XposedHelpers.callMethod(b, "setSaturation", saturation) } catch (_: Throwable) {} }   // Nubia's addition to the AOSP drawable
            val bl = rect.left.toInt(); val bt = top.toInt(); val br = rect.right.toInt(); val bb = bottom.toInt()
            if (lb.lastBounds.left != bl || lb.lastBounds.top != bt || lb.lastBounds.right != br || lb.lastBounds.bottom != bb) {
                traceLog(host) { "bounds ${lb.lastBounds} -> $bl,$bt,$br,$bb" }
                lb.lastBounds.set(bl, bt, br, bb)
                b.setBounds(bl, bt, br, bb)
            }
            b.draw(c)
        } catch (t: Throwable) {
            liveBlurBroken = true
            Log.e(TAG, "live blur unavailable", t)
        }
    }

    /**
     * Forget a view's region when it stops drawing one (glass off, blur 0). A stale entry would keep
     * an outdated scroll cut, and [followScroll] would redraw that view on every frame.
     */
    private fun dropBlur(host: View) {
        val lb = synchronized(liveBlurs) { liveBlurs.remove(host) } ?: return
        traceLog(host) { "drop" }
        try { lb.drawable.alpha = 0 } catch (_: Throwable) {}
    }

    private fun clipAmount(f: Field?, host: View): Int =
        if (f != null && f.declaringClass.isInstance(host)) f.getInt(host).coerceAtLeast(0) else 0

    private fun scrollerOf(v: View): View? {
        var p: Any? = v.parent
        while (p is View) {
            if (p.javaClass.simpleName.endsWith("ScrollView")) return p
            p = p.parent
        }
        return null
    }

    private val hostAt = IntArray(2)
    private val scrollerAt = IntArray(2)

    /** Pixels of the glass hidden above its scroll view. */
    private fun cutTop(lb: LiveBlur, host: View): Int {
        val s = lb.scroller?.get() ?: return 0
        host.getLocationInWindow(hostAt)
        s.getLocationInWindow(scrollerAt)
        return (scrollerAt[1] - hostAt[1] - lb.rectTop).toInt().coerceAtLeast(0)
    }

    private val followedRoots = WeakHashMap<View, Boolean>()

    /** Scrolling moves tiles without redrawing them, so redraw the ones whose cut changed. */
    private fun followScroll(root: View) {
        if (followedRoots.put(root, true) != null) return
        root.viewTreeObserver.addOnPreDrawListener {
            try {
                synchronized(liveBlurs) {
                    for (lb in liveBlurs.values) {
                        if (lb.scroller == null) continue
                        val host = lb.host.get()?.takeIf { it.isAttachedToWindow } ?: continue
                        if (cutTop(lb, host) != lb.cutTop) host.invalidate()
                    }
                }
            } catch (t: Throwable) { Log.e(TAG, "blur clip", t) }
            true
        }
    }

    /**
     * Nubia drives each panel window's scrim (blur radius + wash) with the panel's open progress and ends it at
     * radius 0 / alpha 0 when the panel is closed. That is the one signal that is always in step with the
     * animation, so the card and tile blurs of a window follow it: closed means every blur region is faded out,
     * whatever happened to the views (hidden, clipped, re-parented, a gesture cancelled halfway).
     * The exception is the lock screen, which is the shade window with no scrim: see [regionAlpha].
     */
    private val windowsOpen = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private fun windowOpen(name: String) = windowsOpen[name] ?: true

    /** The shade is pulled down (dimmed). Closed, its window shows only heads-ups. */
    private fun shadeOpen() = windowOpen(SHADE_WINDOW)

    private val headsUpMethods = java.util.concurrent.ConcurrentHashMap<Class<*>, Array<Method>>()

    /** A card of a heads-up notification: its row says it is pinned or heads-up. */
    private fun isHeadsUp(host: View): Boolean {
        var p: Any? = host
        repeat(4) {
            val v = p as? View ?: return false
            val ms = headsUpMethods.getOrPut(v.javaClass) {
                listOfNotNull(
                    XposedHelpers.findMethodExactIfExists(v.javaClass, "isPinned"),
                    XposedHelpers.findMethodExactIfExists(v.javaClass, "isHeadsUp"),
                ).toTypedArray()
            }
            if (ms.isNotEmpty()) return try { ms.any { it.invoke(v) == true } } catch (_: Throwable) { false }
            p = v.parent
        }
        return false
    }

    private fun setWindowOpen(name: String, open: Boolean) {
        if (windowsOpen.put(name, open) == open) return
        // What is behind the panel is checked again the next time it opens, and captured for the cards' lens.
        if (open) {
            homeBehind.remove(name)
            panelMotionAt = SystemClock.uptimeMillis()
            lumaAt = 0L
            inkRefreshPending = true
            captureBehindPanels()
        } else if (windowsOpen.values.none { it }) {
            captureActive = false
            panelTouchDown = false
            lumaAt = 0L
            inkRefreshPending = false
            main.removeCallbacks(inkSettleCheck)
            main.post {
                if (windowsOpen.values.none { it }) {
                    panelCapture = null
                    backLuma = null
                    panelInk.clear()
                    inkLight.clear()
                    panelLumaCache.clear()
                    panelLumaMap = null
                    for (b in panelBlurs.values) b.clear()
                }
            }
        }
        // A card's material and foreground ink depend on which panel window is open.
        if (name == SHADE_WINDOW || name == CC_WINDOW) main.post { redrawPanels() }
        val updateRegions = {
            synchronized(liveBlurs) {
                for (lb in liveBlurs.values) {
                    if (lb.windowName != name) continue
                    val host = lb.host.get() ?: continue
                    val a = regionAlpha(lb, host)
                    if (a == lb.lastAlpha) continue
                    lb.lastAlpha = a
                    traceLog(host) { "window $name alpha $a" }
                    try { lb.drawable.alpha = a; lb.appliedAlpha = a } catch (_: Throwable) {}
                }
            }
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) updateRegions()
        else main.post(updateRegions)
    }

    private fun topName(v: View): String {
        var p: Any? = v
        var name = ""
        while (p is View) { name = p.javaClass.simpleName; p = p.parent }
        return name
    }

    private fun followLockState(ctx: android.content.Context) {
        val filter = android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_SCREEN_ON)
            addAction(android.content.Intent.ACTION_SCREEN_OFF)
            addAction(android.content.Intent.ACTION_USER_PRESENT)
        }
        try {
            ctx.applicationContext.registerReceiver(object : android.content.BroadcastReceiver() {
                override fun onReceive(c: android.content.Context, i: android.content.Intent) {
                    val on = i.action != android.content.Intent.ACTION_SCREEN_OFF
                    screenInteractive = on
                    keyguardAt = 0
                    if (!on) {
                        captureActive = false
                    } else if (windowsOpen.values.any { it } && !captureActive) {
                        captureBehindPanels()
                    }
                    redrawPanels()
                }
            }, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
        } catch (t: Throwable) { Log.e(TAG, "lock state receiver", t) }
    }

    /**
     * Invalidates only the visible views belonging to the currently open panel(s), so real-time
     * captures for e.g. the volume flyout or control centre never force hidden shade / lock cards
     * (or vice versa) to re-record their RenderNodes.
     */
    private fun redrawOpenPanelCards(shadeOpen: Boolean, ccOpen: Boolean) {
        if (shadeOpen) {
            for (h in notifViews.keys) if (h.isAttachedToWindow && h.isShown) h.invalidate()
            for (h in mediaViews.keys) if (h.isAttachedToWindow && h.isShown) h.invalidate()
        }
        if (ccOpen) {
            for (h in sliders.keys) if (h.isAttachedToWindow && h.isShown) h.invalidate()
            for (h in sliderParents.keys) if (h.isAttachedToWindow && h.isShown) h.invalidate()
        }
        for (t in tracked.values) {
            val h = t.host.get() ?: continue
            if (!h.isAttachedToWindow || !h.isShown) continue
            val match = (shadeOpen && t.surface == Surface.NOTIFICATION) || (ccOpen && t.surface == Surface.CONTROL_CENTER)
            if (match) h.invalidate()
        }
        for (h in panelLenses.keys) {
            if (!h.isAttachedToWindow || !h.isShown) continue
            val isCc = inControlCenter(h)
            if ((ccOpen && isCc) || (shadeOpen && !isCc)) h.invalidate()
        }
    }

    private fun redrawCards() {
        val blurred = synchronized(liveBlurs) { liveBlurs.values.mapNotNull { it.host.get() } }
        for (h in hostsByDrawable + blurred + notifViews.keys + lockCardLenses.keys + panelLenses.keys + mediaViews.keys + sliders.keys + sliderParents.keys) h.invalidate()
    }

    /** After a settings or open-state change: cards and tiles, plus the text and icons whose colour follows them. */
    private fun redrawPanels() {
        redrawCards()
        for (root in activePanelRoots()) redrawContent(root, progress = true)
    }

    /** A region's strength: its view's fade, while its window is open or is showing the lock screen. */
    private fun regionAlpha(lb: LiveBlur, host: View): Int {
        val showing = windowOpen(lb.windowName) ||
            (lb.windowName == SHADE_WINDOW && (isLocked(host) || isHeadsUp(host)))
        if (!showing) return 0
        return (effectiveAlpha(host) * 255).toInt().coerceIn(0, 255).let { if (it < 4) 0 else it }
    }

    /** Product of the alphas from [v] up to the window: what the user actually sees of a card or tile. */
    private fun effectiveAlpha(v: View): Float {
        var a = 1f
        var p: Any? = v
        while (p is View) { a *= p.alpha; p = p.parent }
        return a
    }

    /**
     * A blur region does not inherit its view's fade. Nubia fades the panels by setting an ancestor's
     * alpha (the cards are not redrawn), so without this the compositor keeps blurring the full-strength
     * shapes where the tiles have already faded: ghosts while sliding, and after the panel hides.
     * Called when a view under [root] changes alpha (blur follows it) or hides / detaches ([hide]: alpha 0).
     */
    private fun updateBlursUnder(root: View, hide: Boolean) {
        synchronized(liveBlurs) {
            if (liveBlurs.isEmpty()) return
            for (lb in liveBlurs.values) {
                val host = lb.host.get() ?: continue
                var p: Any? = host
                while (p != null && p !== root) p = (p as? View)?.parent
                if (p == null) continue
                val a = if (hide) 0 else regionAlpha(lb, host)
                // Small steps are skipped: every change invalidates the card, so a fade is followed in coarse steps.
                if (a == lb.lastAlpha || (a != 0 && lb.lastAlpha != 0 && kotlin.math.abs(a - lb.lastAlpha) < 8)) continue
                lb.lastAlpha = a
                traceLog(host) { "under ${root.javaClass.simpleName}@${Integer.toHexString(System.identityHashCode(root))} hide=$hide alpha $a" }
                if (hide && trace() && traceStacks++ < 4) Log.i(TAG, "blurtrace stack", Throwable())
                try { lb.drawable.alpha = a; lb.appliedAlpha = a } catch (_: Throwable) {}
            }
        }
    }
    private val pendingHides = java.util.Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    /**
     * A detach or hide is acted on only if it is still true a moment later. Every list rebuild (any
     * notification update: a speed meter, a media position) reorders rows with
     * `NotificationStackScrollLayout.changeViewPosition`, a `removeView` + `addView` of the row in one
     * call. Zeroing the blur regions on that transient detach left every card without its blur for one
     * frame: the dim flash on each update.
     */
    private fun hideBlursLater(v: View) {
        if (synchronized(liveBlurs) { liveBlurs.isEmpty() }) return
        if (!pendingHides.add(v)) return
        main.post {
            pendingHides.remove(v)
            if (v.isAttachedToWindow && v.isShown) return@post
            try { updateBlursUnder(v, true) } catch (t: Throwable) { Log.e(TAG, "blur drop", t) }
        }
    }

    private val inControlCenterCache = WeakHashMap<View, Boolean>()

    private fun inControlCenter(v: View): Boolean {
        inControlCenterCache[v]?.let { return it }
        var p: Any? = v
        var hit = false
        var attached = false
        while (p is View) {
            if (p.javaClass.name == "com.zte.controlcenter.ControlPanelWindowView") { hit = true; panelRoots[p] = true; break }
            attached = p.parent == null && p.isAttachedToWindow
            p = p.parent
        }
        if (attached || hit) inControlCenterCache[v] = hit
        return hit
    }

    private val panelIconCache = WeakHashMap<View, Boolean>()

    /** A small icon inside a control-centre tile or the media player (not the sliders, not album art). */
    private fun isPanelIcon(v: View): Boolean {
        panelIconCache[v]?.let { return it }
        if (v.width == 0) return false
        val dp = v.resources.displayMetrics.density
        // Icons are at most about 76 x 44 dp (tile icon views are wider than tall); album art and its badge are excluded.
        var ok = v.width <= 76 * dp && v.height <= 44 * dp && v.javaClass.simpleName != "MediaHeaderIconView" && inControlCenter(v)
        if (ok) { val par = v.parent as? android.view.ViewGroup; if (par != null) for (i in 0 until par.childCount) if (par.getChildAt(i).javaClass.simpleName == "MediaHeaderIconView") ok = false }
        if (ok) {
            ok = false
            var p: Any? = v.parent
            while (p is View) {
                val n = p.javaClass.name
                if (n.startsWith("com.zte.qs.tileimpl.QSTileView") || n == "com.zte.controlcenter.view.ControlCenterMediaPlayerView") { ok = true; break }
                p = p.parent
            }
        }
        if (v.isAttachedToWindow) panelIconCache[v] = ok
        return ok
    }

    private val statusIconCache = WeakHashMap<View, Boolean>()

    /**
     * A status-bar style icon (signal, NFC, Bluetooth, charging) in the header of the control centre or the
     * notification shade. Those headers sit on the dimmed background now, so the icons are drawn white.
     */
    private fun isStatusIcon(v: View): Boolean {
        statusIconCache[v]?.let { return it }
        if (v.width == 0 || !v.isAttachedToWindow) return false
        val names = ArrayList<String>()
        var p: Any? = v.parent
        while (p is View) { names.add(p.javaClass.simpleName); p = p.parent }
        val inStatus = names.any { it == "StatusIconContainer" || it == "MFVBatteryViewLayout" || it.startsWith("ModernStatusBar") }

        val ok = inStatus && v.javaClass.simpleName != "MFVBatteryMeterView" && names.any { it == "CCHeaderView" || it.contains("QuickStatusBarHeader") || it.contains("QSHeader") }
        statusIconCache[v] = ok
        return ok
    }

    /** White on the shade's glass, and on the lock screen's only in dark mode (its light-mode card is pale). */
    private fun whiteSeekBar(bar: View): Boolean =
        if (isLocked(bar)) isNight(bar) && GlassSettings[Surface.LOCK_CARD, isNight(bar)].enabled && !GlassAccessibility.reducedTransparency(bar.context)
        else inShade(bar) && glassPanel(bar)

    private val panelButtonCache = WeakHashMap<View, Boolean>()

    /** Dark controls outside the tiles: the shade's media buttons and chevrons, the headers' buttons. */
    private fun isPanelButton(v: View): Boolean {
        val named = panelButtonCache[v] ?: (idName(v) in PANEL_BUTTONS).also { panelButtonCache[v] = it }
        return named && (inControlCenter(v) || inShade(v))
    }

    private val inVolumeCache = WeakHashMap<View, Boolean>()
    private val inDetailCache = WeakHashMap<View, Boolean>()

    /**
     * Inside a tile's detail menu (long-press WLAN / Bluetooth...: `qs_detail`). Nubia paints that card itself, light
     * in light mode and dark in dark mode, with text and icons coloured for it; ink chosen from what is behind the
     * panel gave white rows over a dark patch and black rows over a light one on the same card (user report).
     */
    private fun inTileDetail(v: View): Boolean = inDetailCache.getOrPut(v) {
        var p: Any? = v
        var found = false
        while (p is View) { if (idName(p) == "qs_detail") { found = true; break }; p = p.parent }
        found
    }

    /** Inside the volume flyout (`VolumeDialogBackView`); its root is registered for ink redraws. */
    private fun inVolume(v: View): Boolean {
        inVolumeCache[v]?.let { return it }
        var p: Any? = v
        var hit = false
        while (p is View) {
            if (p.javaClass.name == VOLUME_BACK || p.javaClass.name == ASSIST_ROOT) { hit = true; panelRoots[p] = true; break }
            p = p.parent
        }
        if (v.isAttachedToWindow) inVolumeCache[v] = hit
        return hit
    }

    /**
     * A volume-flyout glyph that follows the ink: neutral ones only (no tint, or a grey / white one). Nubia's
     * accent-tinted stream and ringer icons keep their colour, which reads on light and dark glass alike.
     */
    private fun isVolumeGlyph(iv: android.widget.ImageView): Boolean {
        if (!inVolume(iv)) return false
        // The music button's ring and disc are its face (replaced by glass), not glyphs.
        val id = idName(iv)
        if (id == "volume_assist_bg" || id == "volume_assist_icon") return false
        val tint = iv.imageTintList?.defaultColor ?: return true
        val hsv = FloatArray(3).also { Color.colorToHSV(tint, it) }
        return hsv[1] < 0.2f
    }

    /** Whether the panel holding [v] is glass, so dimmed and in need of light text and icons. */
    private fun glassPanel(v: View): Boolean {
        val surface = if (inVolume(v)) Surface.VOLUME else if (inControlCenter(v)) Surface.CONTROL_CENTER else Surface.NOTIFICATION
        return GlassSettings[surface, isNight(v)].enabled && !GlassAccessibility.reducedTransparency(v.context)
    }

    private val ccHeaderCache = WeakHashMap<View, Boolean>()

    /** Inside the header (clock, date, status icons) shared by the control centre and the notification shade. */
    private fun inCCHeader(v: View): Boolean {
        ccHeaderCache[v]?.let { return it }
        var p: Any? = v
        var hit = false
        while (p is View) { if (p.javaClass.simpleName == "CCHeaderView") { hit = true; break }; p = p.parent }
        if (hit && v.isAttachedToWindow) panelRoots[v.rootView] = true
        if (v.isAttachedToWindow) ccHeaderCache[v] = hit
        return hit
    }

    private val statusDrawHooked = HashSet<Class<*>>()

    /** Custom status views (the charging bolt) draw themselves, so hook their own draw, from the first live instance. */
    private fun hookStatusDraw(cls: Class<*>) {
        if (!statusDrawHooked.add(cls)) return
        val m = XposedHelpers.findMethodExactIfExists(cls, "onDraw", Canvas::class.java) ?: return
        XposedBridge.hookMethod(m, object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                try {
                    val v = p.thisObject as View
                    if (!isStatusIcon(v) || !glassPanel(v)) return
                    val paint = iconInk(v) ?: return
                    p.setObjectExtra("layer", (p.args[0] as Canvas).saveLayer(0f, 0f, v.width.toFloat(), v.height.toFloat(), paint))
                } catch (_: Throwable) {}
            }
            override fun afterHookedMethod(p: MethodHookParam) {
                val n = p.getObjectExtra("layer") as? Int ?: return
                (p.args[0] as Canvas).restoreToCount(n)
            }
        })
        Log.i(TAG, "status draw hook on ${cls.name}")
    }

    private val inShadeCache = WeakHashMap<View, Boolean>()
    private var keyguardAt = 0L
    private var keyguardLocked = true

    /**
     * A view in the notification shade (cards, media card, "manage"), on an unlocked phone. The shade is dimmed
     * there, so its dark text is drawn white. On the lock screen the wallpaper decides the text colour, so it is
     * left to Nubia; the lock state is re-read at most once a second.
     */
    private fun inShade(v: View): Boolean {
        if (isLocked(v) || !shadeOpen()) return false
        inShadeCache[v]?.let { return it }
        var p: Any? = v
        var hit = false
        while (p is View) { if (p.javaClass.simpleName == "NotificationShadeWindowView") { hit = true; panelRoots[p] = true; break }; p = p.parent }
        if (v.isAttachedToWindow) inShadeCache[v] = hit
        return hit
    }

    private fun isLocked(v: View): Boolean {
        val now = SystemClock.uptimeMillis()
        if (now - keyguardAt > 1000) {
            keyguardAt = now
            val was = keyguardLocked
            keyguardLocked = try {
                (v.context.getSystemService(android.content.Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked
            } catch (_: Throwable) { true }
            if (was != keyguardLocked) main.post { redrawPanels() }
        }
        return keyguardLocked
    }

    /**
     * Notification rows are drawn once and cached, so text that was drawn while the phone was locked stays dark
     * after unlocking. When the shade window becomes visible, re-read the lock state and redraw every text and
     * icon under it (twice: the lock state settles a moment after the window shows).
     */
    private fun refreshShadeText(root: View) {
        keyguardAt = 0
        root.post { redrawCards(); redrawContent(root, progress = true) }
        root.postDelayed({ keyguardAt = 0; redrawCards(); redrawContent(root, progress = true) }, 350)
    }

    /** A drawable hidden for one draw, without invalidating its view (that would redraw forever). */
    private class HiddenTrack(val d: Drawable, val alpha: Int, val callback: Drawable.Callback?) {
        /** Canvas save count of the clip that shapes Nubia's fill to the user's corner, or 0. */
        var clip = 0
        var canvas: Canvas? = null

        fun restore() {
            canvas?.takeIf { clip > 0 }?.restoreToCount(clip)
            d.callback = null
            d.alpha = alpha
            d.callback = callback
        }
    }

    private val sliderCache = WeakHashMap<View, Boolean>()
    private var sliderLogged = false

    /** A brightness or volume slider inside the control centre (not a tile's or the media player's bar). */
    private fun isControlCenterSlider(bar: View): Boolean {
        sliderCache[bar]?.let { return it }
        if (!bar.isAttachedToWindow) return false
        val ok = inControlCenter(bar) && idName(bar) != "media_seek_bar"
        sliderCache[bar] = ok
        return ok
    }

    private class SliderParentSpec(val bar: WeakReference<android.widget.SeekBar>)
    private val sliderParents = WeakHashMap<View, SliderParentSpec>()
    private val sliderParentRect = RectF()

    /** Draws the slider's cross-window blur on its unrotated FrameLayout wrapper so BlurRegion keeps pill corners. */
    private fun drawSliderParentBlur(vg: View, c: Canvas, spec: SliderParentSpec) {
        val bar = spec.bar.get() ?: run { dropBlur(vg); return }
        val st = GlassSettings[Surface.CONTROL_CENTER, isNight(vg)]
        if (!st.enabled || GlassAccessibility.reducedTransparency(vg.context) || !dim.available || vg.width <= 0 || vg.height <= 0) {
            dropBlur(vg); return
        }
        val d = bar.progressDrawable ?: return
        val track = (d as? LayerDrawable)?.let { it.findDrawableByLayerId(android.R.id.background) ?: it.getDrawable(0) } ?: return
        if (track.bounds.isEmpty) return
        val dp = vg.resources.displayMetrics.density
        // SeekBar is rotated 270 deg and centred in vg: swap width/height into unrotated wrapper space.
        val uw = if (kotlin.math.abs(bar.rotation % 180f) > 45f) track.bounds.height().toFloat() else track.bounds.width().toFloat()
        val uh = if (kotlin.math.abs(bar.rotation % 180f) > 45f) track.bounds.width().toFloat() else track.bounds.height().toFloat()
        val l = (vg.width - uw) / 2f
        val t = (vg.height - uh) / 2f
        sliderParentRect.set(l, t, l + uw, t + uh)
        val radii = if (st.cornerDp != GlassStyle.ORIGINAL) cornerOverride(st, sliderParentRect, dp)
            else radiiOf(track) ?: GlassSkin.uniform(minOf(uw, uh) / 2f)
        liveBlur(vg, c, sliderParentRect, radii, st.blurPx(Looks.PANEL_CARD_BLUR_PX), Looks.panelSaturation(st))
    }

    /**
     * Draws glass where the slider's track is and hides Nubia's track for this draw, keeping its
     * progress fill and thumb. Null when nothing was drawn (the original track draws).
     */
    private fun drawSliderTrack(bar: android.widget.SeekBar, c: Canvas): HiddenTrack? {
        val st = GlassSettings[Surface.CONTROL_CENTER, isNight(bar)]
        if (!st.enabled || GlassAccessibility.reducedTransparency(bar.context)) {
            dropBlur(bar)
            (bar.parent as? View)?.let { dropBlur(it) }
            return null
        }
        val d = bar.progressDrawable ?: return null
        val track = (d as? LayerDrawable)?.let { it.findDrawableByLayerId(android.R.id.background) ?: it.getDrawable(0) } ?: return null
        if (!sliderLogged) {
            sliderLogged = true
            Log.i(TAG, "cc slider ${bar.javaClass.name} ${bar.width}x${bar.height} rot=${bar.rotation} progress=${d.javaClass.simpleName}" +
                " layers=${(d as? LayerDrawable)?.numberOfLayers} track=${track.javaClass.simpleName} ${track.bounds}" +
                " parentBg=${(bar.parent as? View)?.background?.javaClass?.simpleName}")
        }
        val b = track.bounds
        if (b.isEmpty) return null
        if (!settingsAttached) { settingsAttached = true; HookSettings.attach(bar.context); followLockState(bar.context) }
        sliders[bar] = true
        val unrotatedParent = (bar.parent as? View)?.takeIf { kotlin.math.abs(bar.rotation) > 1f && kotlin.math.abs(it.rotation) < 1f }
        if (unrotatedParent != null) {
            dropBlur(bar)
            if (sliderParents[unrotatedParent]?.bar?.get() !== bar) {
                sliderParents[unrotatedParent] = SliderParentSpec(WeakReference(bar))
                unrotatedParent.setWillNotDraw(false)
                unrotatedParent.invalidate()
            }
        }
        val dp = bar.resources.displayMetrics.density
        val left = (bar.paddingLeft - bar.scrollX).toFloat()
        val top = (bar.paddingTop - bar.scrollY).toFloat()
        rect.set(b.left + left, b.top + top, b.right + left, b.bottom + top)
        val radii = if (st.cornerDp != GlassStyle.ORIGINAL) cornerOverride(st, rect, dp)
            else radiiOf(track) ?: GlassSkin.uniform(minOf(rect.width(), rect.height()) / 2)
        // Clip both skin and Nubia's progress fill strictly to the pill/rounded shape so no square ears leak.
        val hidden = HiddenTrack(track, track.alpha, track.callback)
        hidden.canvas = c
        hidden.clip = c.save()
        sliderClip.reset()
        sliderClip.addRoundRect(rect, radii, android.graphics.Path.Direction.CW)
        c.clipPath(sliderClip)
        drawGlass(bar, c, rect, radii, Surface.CONTROL_CENTER, st, null, dp, withBlur = unrotatedParent == null)
        track.callback = null
        track.alpha = 0
        track.callback = hidden.callback
        return hidden
    }

    private val sliderClip = android.graphics.Path()

    /** Control-centre sliders seen so far, redrawn with the cards. */
    private val sliders = WeakHashMap<View, Boolean>()

    /** The user's tile corner: large values make 2x1 / 1x2 tiles and sliders pills (see [GlassSkin.tileCorner]). */
    private fun cornerOverride(st: GlassStyle, r: RectF, dp: Float): FloatArray =
        GlassSkin.uniform(GlassSkin.tileCorner(st.cornerDp * dp, r.width(), r.height()))

    private fun isControlCenterPanel(v: View): Boolean {
        val n = v.javaClass.name
        if (n.startsWith("com.zte.qs.tileimpl.QSTileViewWide") || n == "com.zte.controlcenter.view.ControlCenterMediaPlayerView") return true
        val p = v.parent ?: return false
        return v is android.widget.LinearLayout && p.javaClass.name.startsWith("com.zte.qs.tileimpl.QSTileViewCircle")
    }

    private fun radiiOf(d: Drawable): FloatArray? {
        val g = (d as? GradientDrawable)
            ?: ((d as? LayerDrawable)?.takeIf { it.numberOfLayers > 0 }?.getDrawable(0) as? GradientDrawable) ?: return null
        g.cornerRadii?.takeIf { it.size == 8 }?.let { return it }
        return g.cornerRadius.takeIf { it > 0f }?.let { GlassSkin.uniform(it) }
    }

    private val loggedSources = HashSet<String>()

    /**
     * The fill colour the user currently sees. Nubia colours tile states several ways, so check in
     * order: a colour filter on the drawable, the drawable's tint (GradientDrawable state `mTint`),
     * the view's background tint list, then the drawable's own colour.
     */
    private fun colorOf(d: Drawable, host: View): Int? {
        val state = host.drawableState
        val (src, c) = run {
            when (val f = d.colorFilter) {
                is android.graphics.BlendModeColorFilter -> return@run "filter" to f.color
                is android.graphics.PorterDuffColorFilter -> return@run "filter" to (XposedHelpers.callMethod(f, "getColor") as Int)
            }
            try {
                val gs = XposedHelpers.getObjectField(d, "mGradientState")
                (XposedHelpers.getObjectField(gs, "mTint") as? android.content.res.ColorStateList)?.let {
                    return@run "tint" to it.getColorForState(state, it.defaultColor)
                }
            } catch (_: Throwable) {}
            if (host.background === d) host.backgroundTintList?.let { return@run "viewTint" to it.getColorForState(state, it.defaultColor) }
            if (d !is GradientDrawable) {
                val f = XposedHelpers.findFieldIfExists(d.javaClass, "mColors")
                (f?.get(d) as? IntArray)?.firstOrNull()?.let { return@run "mColors" to it }
                return null
            }
            val g = d
            g.color?.let { return@run "color" to it.getColorForState(state, it.defaultColor) }
            // Nubia's tiles fill with a gradient colour array (setColors), not a solid colour.
            g.colors?.takeIf { it.isNotEmpty() }?.let { cs ->
                return@run "colors" to (if (cs.size == 1) cs[0] else cs.maxByOrNull { Color.alpha(it) }!!)
            }
            return null
        }
        if (loggedSources.add("$src ${host.javaClass.simpleName}")) Log.i(TAG, "tile colour from $src: #${Integer.toHexString(c)} on ${host.javaClass.simpleName}")
        return c
    }

    /** On-state control-centre tiles are solid accent fills; keep them. */
    private fun isSolid(c: Int) = Color.alpha(c) >= 0xE0 && !(Color.red(c) > 0xF0 && Color.green(c) > 0xF0 && Color.blue(c) > 0xF0)

    companion object {
        private var installed = false
        private const val SHADE_WINDOW = "NotificationShadeWindowView"
        private const val MAX_LOCK_CARD_DEPTH = 4
        private const val CC_WINDOW = "ControlPanelWindowView"
        private const val VOLUME_WINDOW = "VolumeDialog"
        private const val VOLUME_BACK = "com.zte.mifavor.views.VolumeDialogBackView"
        /** The music button window beside the volume flyout. */
        private const val ASSIST_WINDOW = "MultiAppVolumesEntranceWindow"
        private const val PANEL_LUMA_MS = 120L
        private const val INK_SETTLE_DELAY_MS = 140L
        private const val ASSIST_ROOT ="com.zte.feature.volume.zsound.VolumeAssistIconContainer"
        /** The behind-panel capture: quarter size, GPU-blurred like the window blur (40 px at 100 %), first after 60 ms, then every frame. */
        private const val CAPTURE_SCALE = 0.25f
        private const val CAPTURE_DELAY_MS = 60L
        /** Fallback frame interval when display refresh rate is unavailable (60 Hz). */
        private const val CAPTURE_INTERVAL_MS = 16L
        /** Once the panel has not been touched or moved for [CAPTURE_MOTION_HOLD_MS] (5 s), capture 10 times a second. */
        private const val CAPTURE_IDLE_INTERVAL_MS = 100L
        private const val CAPTURE_MOTION_HOLD_MS = 5000L
        private const val REFRESH_POLL_MS = 2000L
        /** Luminance map of what is behind the panels: 1/16 of the display, 4 Hz during motion, ~1.7 Hz while settled. */
        private const val LUMA_SCALE = 1f / 16f
        private const val LUMA_INTERVAL_MS = 250L
        private const val LUMA_IDLE_INTERVAL_MS = 600L
        /** Mean luminance change that redraws the panels' text and icons. */
        private const val LUMA_CHANGE = 0.012f
        /** Background luminance where white and black text have equal contrast (WCAG): lighter → dark ink. */
        private const val INK_EDGE = 0.179f
        private const val INK_HYSTERESIS = 1.35f
        private val PANEL_BUTTONS = setOf(
            "settings_button", "control_center_menu_button", "search_button",
            "actionPrev", "actionPlayPause", "actionNext", "expand_button_icon",
        )

        /** Glass on the shade's centre media card and the lock screen's media card. */
        private const val MEDIA_CARD_GLASS = true

        /**
         * Glass skin on notification cards and control-centre tiles/panels (white tint, body and
         * sheen). Off while their own background blur is examined: Nubia's original drawables draw.
         * Tracking and hooks stay installed, so this only gates the draw.
         */
        private const val PANEL_SKIN_DRAW = true
    }
}
