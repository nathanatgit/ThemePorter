package dev.nebula.glass.hook

import dev.nebula.glass.hook.Host.LAUNCHER
import dev.nebula.glass.hook.Host.TAG
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.graphics.Bitmap
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.NinePatchDrawable
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import dev.nebula.glass.hook.xp.IXposedHookLoadPackage
import dev.nebula.glass.hook.xp.XC_MethodHook
import dev.nebula.glass.hook.xp.XposedBridge
import dev.nebula.glass.hook.xp.XposedHelpers
import dev.nebula.glass.hook.xp.XC_LoadPackage
import dev.nebula.glass.GlassDrawable
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlassSkin
import dev.nebula.glass.Looks
import dev.nebula.glass.Shapes
import dev.nebula.glass.Surface
import dev.nebula.glass.WallpaperBackdrop
import dev.nebula.glass.WidgetTweak
import java.util.WeakHashMap
import kotlin.math.roundToInt

/**
 * Glass backgrounds, containers and per-widget settings for home-screen app widgets ([Surface.HOME_WIDGET]).
 *
 * Trace (docs/LIQUID_GLASS_PORT.md): widget hosts are `AppWidgetHostView` subclasses (obfuscated
 * `launcher3.widget.U`) whose host background is the launcher's press/focus StateListDrawable. The host
 * spans the widget's cells; its children are the RemoteViews root and Nubia's title
 * (`launcher_widget_title_text_view_mfvclr`, below the content, hidden for some widgets).
 * Widgets paint their card themselves: a flat root background, flat panel images, or a one-colour
 * bitmap. Those layers are hidden and a glass panel is drawn under the host's own background.
 *
 * Containers ([Shapes.widgetWidth] / [Shapes.widgetHeight]) are laid out from the cell span, the same way
 * as large folders ([LauncherFolders]), so equal values line them up. Each widget's [WidgetTweak]
 * (long-press menu, [WidgetMenu]) sets its title, a zoom (content laid out at container / zoom and scaled
 * up, like a per-widget dpi) and a margin; the content is clipped to the container's rounded shape.
 * Every provider is made resizable both ways down to one cell. Everything is restorable.
 */
class LauncherWidgets : IXposedHookLoadPackage {
    private class Styled(val hostBackground: Drawable?) {
        var glass: GlassDrawable? = null
        var insets: IntArray? = null
        val hiddenBackgrounds = WeakHashMap<View, Drawable>()
        val hiddenImages = WeakHashMap<ImageView, Int>()
        val hiddenCards: MutableSet<Drawable> = java.util.Collections.newSetFromMap(WeakHashMap())
        /** Nubia's blur views behind its own widgets, and their alpha. */
        val hiddenViews = WeakHashMap<View, Float>()
        /** The glass container in host coordinates; empty until laid out. */
        val container = Rect()
        /** Where Nubia put the content, from the last layout pass that used Nubia's measurement. */
        val nubia = Rect()
        /** Content transformed by [arrange]: its measured size, and what to restore. */
        var transformed = false
        var ourW = -1
        var ourH = -1
        var outline: android.view.ViewOutlineProvider? = null
        var clipped = false
        var hostClipped = false
        /** The clip in content coordinates, and its radius. */
        val clip = android.graphics.RectF()
        var clipRadius = 0f
        /** The content's scale: the user's zoom times the fit into a smaller box. */
        var scale = 1f
        /** Corner of the glass, px. */
        var corner = 0f
        /** Nubia's title as it was before a tweak changed it. */
        var titleText: CharSequence? = null
        var titleVisibility: Int? = null
        /** A title view added for a widget Nubia shows none for. */
        var ownTitle: TextView? = null
    }

    private val hosts = WeakHashMap<AppWidgetHostView, Styled>()

    /** Inner flat elements (task rows, day cells, chips) drawn as glass skins, by drawable identity. */
    private enum class LayerKind { CONTROL, NOTE_ROW, OFFICE_BACKGROUND, ARTWORK }

    private class Inner(view: View, host: AppWidgetHostView, val kind: LayerKind) {
        val view = java.lang.ref.WeakReference(view)
        val host = java.lang.ref.WeakReference(host)
        var generation = -1
        var artwork: Bitmap? = null
    }
    private val inner = WeakHashMap<Drawable, Inner>()
    private val innerDraws = HashSet<java.lang.reflect.Method>()
    private val skin = GlassSkin()
    private val skinRect = android.graphics.RectF()
    private val watchedBackdrops: MutableSet<WallpaperBackdrop> = java.util.Collections.newSetFromMap(WeakHashMap())
    private var attached = false

    private fun watchBackdrop(b: WallpaperBackdrop): WallpaperBackdrop {
        if (watchedBackdrops.add(b)) b.addListener { guard("widget") { for (s in hosts.values.toList()) s.glass?.invalidateSelf() } }
        return b
    }

    override fun handleLoadPackage(app: XC_LoadPackage.LoadPackageParam) {
        if (app.packageName != LAUNCHER || app.processName != LAUNCHER) return
        HookSettings.load()
        instance = this
        freeResize()
        GlassSettings.addListener {
            for (h in hosts.keys.toList()) guard("widget") { applyTitle(h); h.requestLayout(); style(h) }
            for (t in inner.values.toList()) t.view.get()?.invalidate()   // their skins are cached draws
        }
        dev.nebula.glass.LightSourceController.addRedraw {
            for (s in hosts.values.toList()) s.glass?.invalidateSelf()
            for (t in inner.values.toList()) t.view.get()?.invalidate()
        }
        val popup = XposedHelpers.findClassIfExists("com.android.launcher3.popup.PopupContainerWithArrow", app.classLoader)
        try {
            XposedHelpers.findAndHookMethod(View::class.java, "onAttachedToWindow", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    // The long-press menu, before Nubia measures and places it.
                    if (popup != null && popup.isInstance(p.thisObject)) { guard("widget") { WidgetMenu.extend(p.thisObject as ViewGroup) }; return }
                    val v = p.thisObject as? AppWidgetHostView ?: return
                    if (isTopLevel(v)) v.post { guard("widget") { track(v) } }
                    else v.post { guard("widget") { topHost(v)?.let { h -> if (hosts[h]?.glass != null) styleInner(h, v) } } }
                }
            })
            XposedHelpers.findAndHookMethod(AppWidgetHostView::class.java, "updateAppWidget", RemoteViews::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        val v = p.thisObject as AppWidgetHostView
                        if (hosts.containsKey(v)) v.post { guard("widget") { applyTitle(v); style(v) } }
                    }
                })
            hookInk()
            Log.i(TAG, "widget glass hooks installed")
        } catch (t: Throwable) {
            Log.e(TAG, "widget hooks failed", t)
        }
    }

    private fun track(host: AppWidgetHostView) {
        if (hosts.containsKey(host)) return
        hosts[host] = Styled(host.background)
        if (!attached) { attached = true; HookSettings.attach(host.context) }
        hookLayout(host.javaClass)
        host.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> guard("widget") { style(v as AppWidgetHostView) } }
        WallpaperBackdrop.sharedBlurred(host.context).addListener { guard("widget") { style(host) } }
        applyTitle(host)
        host.requestLayout()
        style(host)
    }

    /** (Re)apply or remove the glass for one widget host to match the current settings. */
    private fun style(host: AppWidgetHostView) {
        val state = hosts[host] ?: return
        val tweak = tweakOf(host)
        // The Home widgets look, with this widget's own corner when it has one (widget settings dialog).
        val st = tweak.style(GlassSettings[Surface.HOME_WIDGET, isNight(host)])
        val content = contentOf(host)
        val backdrop = WallpaperBackdrop.sharedBlurred(host.context)
        val usable = st.enabled && tweak.glass && content != null && content.width > 0 && !backdrop.isLive && backdrop.bitmap != null
        val panels = if (usable) findPanels(host, content!!, state) else emptyList()
        // Picture-only widgets (one bitmap, e.g. KWGT) have no separable card: left stock (user decision),
        // unless containers are normalised, where every widget gets the same glass container.
        if (!usable || (panels.isEmpty() && !normalised(host))) { restore(host, state); return }

        // Nubia's own widgets (sleep, steps) sit on a blur view of Nubia's beside the content: the glass
        // replaces it, so its frosted card fades out (it would also stay put when the content moves).
        val blurViews = (0 until host.childCount).map { host.getChildAt(it) }.filter(::isBlurView)
        for (v in blurViews) {
            // It paints its own wallpaper copy over the glass: hidden while the glass is on.
            if (!state.hiddenViews.containsKey(v)) state.hiddenViews[v] = v.alpha
            if (v.alpha != 0f) v.alpha = 0f
        }
        // Hide the widget's own flat card layers (re-applied RemoteViews bring them back each update).
        for (v in panels + blurViews) {
            val bg = v.background
            if (bg != null && isBlurCard(bg)) {
                // Nubia rebuilds a removed blur card every frame: keep it, faded out. Its blur is a
                // compositor region, so the alpha (not skipping the draw) is what removes it.
                if (hiddenCards.add(bg)) state.hiddenCards.add(bg)
                (bg as InsetDrawable).drawable?.let { fadeBlur(it, true); bg.invalidateSelf() }
            } else if (isNubiaArt(host, v)) {
                trackInner((v as ImageView).drawable, v, host, LayerKind.ARTWORK)
            } else if (v is ImageView && isFlat(v.drawable)) {
                if (!state.hiddenImages.containsKey(v)) state.hiddenImages[v] = v.imageAlpha
                v.imageAlpha = 0
            } else if ((isFlat(v.background) || isSearchPlate(host, v)) && v.background !== state.hiddenBackgrounds[v]) {
                state.hiddenBackgrounds[v] = v.background
                v.background = null
            }
        }

        // Glass under the host's own press/focus background, inset to the container.
        val c = if (state.container.isEmpty) Rect(content!!.left, content.top, content.right, content.bottom) else Rect(state.container)
        val insets = intArrayOf(c.left, c.top, host.width - c.right, host.height - c.bottom)
        val dp = host.resources.displayMetrics.density
        val own = cornerOf(panels) ?: outlineRadius(content!!) ?: outlineRadius(host) ?: systemWidgetRadius(host) ?: (16 * dp)
        val corner = if (st.cornerDp >= 0) minOf(st.cornerDp * dp, minOf(c.width(), c.height()) / 2f) else own
        if (corner != state.corner) {
            state.corner = corner
            if (state.transformed) { state.clipRadius = corner / state.scale; content!!.invalidateOutline() }
        }
        if (state.glass == null || !insets.contentEquals(state.insets)) {
            val glass = GlassDrawable(host, Looks.base(Surface.HOME_WIDGET, host.context, isNight(host)), null,
                prepare = { l ->
                    val n = isNight(host)
                    val s = tweakOf(host).style(GlassSettings[Surface.HOME_WIDGET, n])
                    val blurPx = s.blurPx(Looks.FOLDER_PREBLUR_PX)
                    val pre = blurPx < 1f || WallpaperBackdrop.sharedBlurred(host.context, blurPx).bitmap != null
                    Looks.style(l, Surface.HOME_WIDGET, dp, own, n, preBlurred = pre, st = s)
                }) {
                val s = GlassSettings[Surface.HOME_WIDGET, isNight(host)]
                if (!s.enabled) null
                else {
                    val blurPx = s.blurPx(Looks.FOLDER_PREBLUR_PX)
                    val wanted = watchBackdrop(if (blurPx < 1f) WallpaperBackdrop.shared(host.context) else WallpaperBackdrop.sharedBlurred(host.context, blurPx))
                    val b = if (blurPx < 1f || wanted.bitmap != null) wanted else watchBackdrop(WallpaperBackdrop.shared(host.context))
                    b.also { wp -> host.rootView.takeIf { it.width > 0 }?.let { wp.layoutTo(it.width, it.height) } }
                }
            }
            val layers = listOfNotNull(InsetDrawable(glass, insets[0], insets[1], insets[2], insets[3]), state.hostBackground)
            state.glass = glass
            state.insets = insets
            // A background with insets would change the host's padding and shift the widget: keep it.
            val pad = intArrayOf(host.paddingLeft, host.paddingTop, host.paddingRight, host.paddingBottom)
            host.background = LayerDrawable(layers.toTypedArray())
            host.setPadding(pad[0], pad[1], pad[2], pad[3])
            Log.i(TAG, "widget glass on ${host.appWidgetId} ${c.width()}x${c.height()} panels=${panels.size} corner=$corner")
        } else {
            state.glass?.invalidateSelf()
        }
        styleInner(host, content!!)
        updateInk(host, state, st)
    }

    // ---- Text and glyph colour by contrast with the glass behind them ----

    /** Per glass widget: true = light ink reads better on its card, false = dark. Absent = leave the widget's own. */
    private val inks = WeakHashMap<AppWidgetHostView, Boolean>()
    private val inkRect = android.graphics.RectF()
    private val inkAt = IntArray(2)

    /**
     * The widget's ink, from the blurred wallpaper under its card (screen position) and the card's glass body, with
     * hysteresis so a card near the edge does not flip on every scroll. Widgets drew their own light text for their own
     * dark cards; on light glass it was barely readable (user report, Apple Music). Redraws the content on a change.
     */
    private fun updateInk(host: AppWidgetHostView, state: Styled, st: dev.nebula.glass.GlassStyle) {
        // A fixed choice from the Home widgets page wins over the estimate (user: match the app / folder names).
        titleOf(host)?.invalidate()
        val fixed = when (tweakOf(host).ink(GlassSettings.config.shapes)) {
            Shapes.INK_WHITE -> true
            Shapes.INK_BLACK -> false
            Shapes.INK_LABELS -> labelColour(host)?.let { android.graphics.Color.luminance(it) > 0.5f }
            else -> null
        }
        if (fixed != null) {
            if (inks.put(host, fixed) != fixed) contentOf(host)?.let { redrawContent(it) }
            return
        }
        val wp = WallpaperBackdrop.sharedBlurred(host.context)
        val c = if (state.container.isEmpty) contentOf(host)?.let { Rect(it.left, it.top, it.right, it.bottom) } ?: return
            else state.container
        host.getLocationOnScreen(inkAt)
        inkRect.set(c); inkRect.offset(inkAt[0].toFloat(), inkAt[1].toFloat())
        var l = wp.luminance(inkRect) ?: return
        val body = Looks.body(Surface.HOME_WIDGET, st, isNight(host))
        val a = android.graphics.Color.alpha(body) / 255f
        l = a * android.graphics.Color.luminance(body or 0xFF000000.toInt()) + (1f - a) * l
        val light = when (inks[host]) {
            true -> l < INK_EDGE * INK_HYSTERESIS
            false -> l < INK_EDGE / INK_HYSTERESIS
            null -> l < INK_EDGE
        }
        if (inks.put(host, light) != light) contentOf(host)?.let { redrawContent(it) }
    }

    /** An app or folder name on the workspace, remembered weakly; its current colour is what the launcher gives labels. */
    private var label: java.lang.ref.WeakReference<TextView>? = null

    private fun labelColour(host: AppWidgetHostView): Int? {
        label?.get()?.takeIf { it.isAttachedToWindow }?.let { return it.currentTextColor }
        val found = findLabel(host.rootView) ?: return null
        label = java.lang.ref.WeakReference(found)
        return found.currentTextColor
    }

    private fun findLabel(v: View): TextView? {
        if (v is TextView && v.javaClass.name.endsWith("BubbleTextView") && v.isShown && !v.text.isNullOrEmpty()) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findLabel(v.getChildAt(i))?.let { return it }
        return null
    }

    private fun dropInk(host: AppWidgetHostView) {
        if (inks.remove(host) != null) contentOf(host)?.let { redrawContent(it) }
    }

    private val inkHostCache = WeakHashMap<View, AppWidgetHostView>()

    /** The glass widget [v] is drawn in, with an ink chosen; null otherwise (titles below the card included). */
    private fun inkHost(v: View): AppWidgetHostView? {
        val h = inkHostCache[v] ?: topHost(v)?.also { if (v.isAttachedToWindow) inkHostCache[v] = it } ?: return null
        if (!inks.containsKey(h) || isTitle(v)) return null
        return h
    }

    /**
     * A widget's title (Nubia's or one switched on in Widget settings) sits on the wallpaper below the card, beside the
     * app and folder names: Auto and "Like app labels" draw it in the names' colour and shadow, White / Black force
     * that colour. Titles switched on by hand drew in white with a shadow whatever the wallpaper (user report).
     * Applies whether or not the widget has glass; the colour field and shadow are put back after the draw.
     */
    private fun titleInk(tv: TextView, p: XC_MethodHook.MethodHookParam) {
        if (!GlassSettings[Surface.HOME_WIDGET, isNight(tv)].enabled) return
        val h = topHost(tv) ?: return
        val labelView = label?.get()?.takeIf { it.isAttachedToWindow } ?: findLabel(tv.rootView)?.also { label = java.lang.ref.WeakReference(it) }
        val colour = when (tweakOf(h).ink(GlassSettings.config.shapes)) {
            Shapes.INK_WHITE -> android.graphics.Color.WHITE
            Shapes.INK_BLACK -> DARK_INK
            else -> labelView?.currentTextColor ?: return
        }
        val cur = XposedHelpers.getIntField(tv, "mCurTextColor")
        if (android.graphics.Color.alpha(cur) == 0) return
        p.setObjectExtra("ink", cur)
        XposedHelpers.setIntField(tv, "mCurTextColor", (cur and 0xFF000000.toInt()) or (colour and 0xFFFFFF))
        // The names' shadow (none on a light wallpaper); for a forced colour, a soft shadow only under white text.
        p.setObjectExtra("shadow", true)
        val paint = tv.paint
        when {
            labelView != null && colour == labelView.currentTextColor ->
                paint.setShadowLayer(labelView.shadowRadius, labelView.shadowDx, labelView.shadowDy, labelView.shadowColor)
            colour == android.graphics.Color.WHITE -> paint.setShadowLayer(4f, 0f, 1f, 0x66000000)
            else -> paint.clearShadowLayer()
        }
    }

    private fun neutral(c: Int): Boolean {
        val hsv = FloatArray(3).also { android.graphics.Color.colorToHSV(c, it) }
        return hsv[1] < NEUTRAL_SAT || hsv[2] < 0.15f
    }

    private val whiteInk = android.graphics.Paint().apply {
        colorFilter = android.graphics.PorterDuffColorFilter(android.graphics.Color.WHITE, android.graphics.PorterDuff.Mode.SRC_IN)
    }
    private val darkInk = android.graphics.Paint().apply {
        colorFilter = android.graphics.PorterDuffColorFilter(DARK_INK, android.graphics.PorterDuff.Mode.SRC_IN)
    }

    /** Neutral text in a glass widget: white or near-black at draw time (its own colour field is restored after). */
    private fun hookInk() {
        XposedHelpers.findAndHookMethod(TextView::class.java, "onDraw", android.graphics.Canvas::class.java, object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                try {
                    val tv = p.thisObject as TextView
                    if (isTitle(tv)) { titleInk(tv, p); return }
                    val h = inkHost(tv) ?: return
                    val light = inks[h] ?: return
                    val cur = XposedHelpers.getIntField(tv, "mCurTextColor")
                    if (android.graphics.Color.alpha(cur) == 0 || !neutral(cur)) return
                    if (light && tv.shadowRadius == 0f) {
                        p.setObjectExtra("shadow", true)
                        val dp = tv.resources.displayMetrics.density
                        tv.paint.setShadowLayer(1.6f * dp, 0f, 0.45f * dp, 0x80000000.toInt())
                    }
                    val luminance = android.graphics.Color.luminance(cur or 0xFF000000.toInt())
                    if (if (light) luminance > 0.92f else luminance < 0.08f) return
                    p.setObjectExtra("ink", cur)
                    XposedHelpers.setIntField(tv, "mCurTextColor", (cur and 0xFF000000.toInt()) or ((if (light) android.graphics.Color.WHITE else DARK_INK) and 0xFFFFFF))
                } catch (_: Throwable) {}
            }
            override fun afterHookedMethod(p: MethodHookParam) {
                try {
                    val tv = p.thisObject as TextView
                    (p.getObjectExtra("ink") as? Int)?.let { XposedHelpers.setIntField(tv, "mCurTextColor", it) }
                    // The title's own shadow back on its paint.
                    if (p.getObjectExtra("shadow") != null) tv.paint.setShadowLayer(tv.shadowRadius, tv.shadowDx, tv.shadowDy, tv.shadowColor)
                } catch (_: Throwable) {}
            }
        })
        // Small glyph images (play / skip / app marks): vector art or a neutral tint, recoloured as a whole through a
        // layer. Pictures (album art, bitmaps) and hidden card images are left alone.
        XposedHelpers.findAndHookMethod(ImageView::class.java, "onDraw", android.graphics.Canvas::class.java, object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                try {
                    val iv = p.thisObject as ImageView
                    val h = inkHost(iv) ?: return
                    val light = inks[h] ?: return
                    if (iv.imageAlpha == 0) return
                    val d = iv.drawable ?: return
                    val dp = iv.resources.displayMetrics.density
                    if (iv.width > GLYPH_MAX_DP * dp || iv.height > GLYPH_MAX_DP * dp) return
                    val tint = iv.imageTintList?.defaultColor
                    val glyph = if (tint != null) neutral(tint) else d is android.graphics.drawable.VectorDrawable
                    if (!glyph) return
                    val c = p.args[0] as android.graphics.Canvas
                    p.setObjectExtra("layer", c.saveLayer(0f, 0f, iv.width.toFloat(), iv.height.toFloat(), if (light) whiteInk else darkInk))
                } catch (_: Throwable) {}
            }
            override fun afterHookedMethod(p: MethodHookParam) {
                val n = p.getObjectExtra("layer") as? Int ?: return
                (p.args[0] as android.graphics.Canvas).restoreToCount(n)
            }
        })
    }

    /**
     * Inner elements: views smaller than the card (task rows, calendar day cells, chips, buttons)
     * whose fill is flat (a shape or a plain colour, optionally under a ripple) become glass skins,
     * keeping their own shape. Solid saturated marks (today's dot, an accent button) stay solid.
     * Nothing is replaced: draw() of the drawable's class is hooked and filtered by identity.
     */
    private fun styleInner(host: AppWidgetHostView, root: View) {
        val dp = host.resources.displayMetrics.density
        val content = contentOf(host) ?: return
        val cardArea = content.width.toLong() * content.height
        val pkg = host.appWidgetInfo?.provider?.packageName
        // Tasks overlays transparent Glance hit targets and ripple masks on its glyphs.
        // Drawing glass on those masks stacks offset rectangles over each checkbox and +.
        if (pkg == "com.google.android.apps.tasks" &&
            host.appWidgetInfo?.provider?.className == "com.google.android.apps.tasks.features.widgetlarge.ListWidgetProvider"
        ) return
        val provider = host.appWidgetInfo?.provider?.className
        val oneNote = pkg == "com.microsoft.office.onenote" &&
            (provider == "com.microsoft.office.onenote.ui.widget.ONMRecentsWidgetReceiver" ||
                provider == "com.microsoft.office.onenote.ui.widget.ONMFullWidgetReceiver")
        val agenda = pkg == "com.microsoft.office.outlook" && provider == "com.acompli.acompli.AgendaWidgetProvider"
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            val small = v.width >= 16 * dp && v.height >= 16 * dp && v.width.toLong() * v.height * 4 < cardArea
            val bg = v.background
            // Adapter children arrive after RemoteViews layout and can be taller than
            // a quarter of the card. Keep their state lists for presses and recycling.
            val noteRow = (pkg == "cn.nubia.notepad.preset" || pkg == "com.tencent.androidqqmail") &&
                v.width >= content.width * 0.8f && v.height >= 24 * dp &&
                (bg?.current as? ColorDrawable)?.color == android.graphics.Color.WHITE
            // Office actions sit directly on the widget glass in their idle state.
            val kind = when {
                noteRow -> LayerKind.NOTE_ROW
                oneNote && v is android.widget.ImageButton -> LayerKind.OFFICE_BACKGROUND
                agenda -> when (idName(v)) {
                    "agenda_widget_header_root", "agenda_widget_footer_root" -> LayerKind.OFFICE_BACKGROUND
                    "agenda_widget_v2_header_date_section", "agenda_new_event_button", "footer_text" -> LayerKind.OFFICE_BACKGROUND
                    else -> null
                }
                else -> null
            }
            if (bg != null && kind != null) {
                trackInner(bg, v, host, kind)
            } else if (small) {
                val d = (v as? ImageView)?.drawable?.takeIf { innerFill(it) != null } ?: v.background?.takeIf { innerFill(it) != null }
                if (d != null) trackInner(d, v, host)
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
    }

    /** The flat shape behind a drawable: itself, or the first layer of a ripple / layer list. */
    private fun innerFill(d: Drawable): Drawable? = when (d) {
        is GradientDrawable -> d
        is ColorDrawable -> d.takeIf { (it.color ushr 24) > 0 }
        is LayerDrawable -> (0 until d.numberOfLayers).asSequence().map { d.getDrawable(it) }
            .firstOrNull { it is GradientDrawable || (it is ColorDrawable && (it.color ushr 24) > 0) }
        else -> null
    }

    private fun trackInner(d: Drawable, v: View, host: AppWidgetHostView, kind: LayerKind = LayerKind.CONTROL) {
        val previous = inner[d]
        if (previous?.view?.get() === v && previous.kind == kind && previous.host.get() === host) return
        inner[d] = Inner(v, host, kind)
        val draw = d.javaClass.getMethod("draw", android.graphics.Canvas::class.java)
        if (innerDraws.add(draw)) {
            XposedBridge.hookMethod(draw, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    val t = inner[p.thisObject] ?: return
                    try {
                        if (drawInner(p.thisObject as Drawable, p.args[0] as android.graphics.Canvas, t)) p.result = null
                    } catch (e: Throwable) { Log.e(TAG, "widget inner", e) }
                }
            })
            Log.i(TAG, "widget inner glass on ${draw.declaringClass.name}.draw")
        }
        v.invalidate()
    }

    private fun drawInner(d: Drawable, c: android.graphics.Canvas, t: Inner): Boolean {
        val v = t.view.get() ?: return false
        val host = t.host.get() ?: return false
        val st = GlassSettings[Surface.HOME_WIDGET, isNight(v)]
        if (!st.enabled || hosts[host]?.glass == null) return false
        if (t.kind == LayerKind.ARTWORK) {
            return d is BitmapDrawable && (v as? ImageView)?.drawable === d && drawArtwork(d, c, t)
        }
        if (t.kind != LayerKind.CONTROL && (v.isPressed || v.isFocused || v.isSelected)) return false
        if (t.kind == LayerKind.NOTE_ROW) {
            return v.background === d && (d.current as? ColorDrawable)?.color == android.graphics.Color.WHITE
        }
        if (t.kind == LayerKind.OFFICE_BACKGROUND) return v.background === d && innerFill(d.current) != null
        val fill = innerFill(d) ?: return false
        val color = when (fill) {
            is ColorDrawable -> fill.color
            is GradientDrawable -> fill.color?.defaultColor ?: fill.colors?.firstOrNull()
            else -> null
        }
        if (color != null && isSolidAccent(color)) return false
        val dp = v.resources.displayMetrics.density
        skinRect.set(d.bounds)
        if (skinRect.isEmpty) return false
        val flush = insetFromCard(v, host, skinRect, dp)
        val inner = tweakOf(host).innerCorner
        // A panel shaped to fit the card (mixed corners) becomes its own shape: keep it off its neighbours too.
        val mixed = inner < 0 && fill is GradientDrawable && fill.cornerRadii?.let { r -> r.size == 8 && r.any { it != r[0] } } == true
        if (mixed) {
            val g = INNER_SIDE_GAP_DP * dp
            if (flush and FLUSH_L == 0) skinRect.left += g
            if (flush and FLUSH_R == 0) skinRect.right -= g
        }
        if (skinRect.width() < 8 * dp || skinRect.height() < 8 * dp) return false
        val half = minOf(skinRect.width(), skinRect.height()) / 2f
        val r = when {
            // The widget settings dialog's inner corner overrides every element's own shape.
            inner >= Shapes.PILL -> GlassSkin.uniform(half)
            inner >= 0 -> GlassSkin.uniform(minOf(inner * dp, half))
            fill is GradientDrawable && fill.shape == GradientDrawable.OVAL -> GlassSkin.uniform(half)
            fill is GradientDrawable -> evenCorners(fill.cornerRadii?.takeIf { it.size == 8 } ?: GlassSkin.uniform(fill.cornerRadius), half, dp)
            else -> GlassSkin.uniform(outlineRadius(v) ?: (10 * dp))
        }
        val base = if (Looks.dark(isNight(v)) || inks[host] == true) 0x38FFFFFF else 0x73FFFFFF
        val tint = Looks.body(Surface.HOME_WIDGET, st, isNight(v), base, INNER_TINT_ALPHA)
        skin.draw(c, skinRect, r, tint, 0.6f * st.glow, dp, st)
        return true
    }

    /**
     * Some widgets (Glance ones such as Apple Music) shape inner panels to fit the card: one corner rounded to the
     * card's, the rest square. As glass that reads as an odd slab, so mixed corners become even: a pill for a bar
     * at least twice as long as it is high, else every corner at the largest one (at least [EVEN_CORNER_DP]).
     */
    private fun evenCorners(radii: FloatArray, half: Float, dp: Float): FloatArray {
        if (radii.all { it == radii[0] }) return radii
        val long = maxOf(skinRect.width(), skinRect.height())
        if (long >= 4 * half) return GlassSkin.uniform(half)
        return GlassSkin.uniform(minOf(maxOf(radii.max(), EVEN_CORNER_DP * dp), half))
    }

    /**
     * An inner element flush with the card's edge is pulled in by [INNER_GAP_DP] on that side, so it floats as its own
     * shape inside the card instead of merging with the card's rim. [r] is in the element's own coordinates.
     */
    private fun insetFromCard(v: View, host: AppWidgetHostView, r: android.graphics.RectF, dp: Float): Int {
        val state = hosts[host] ?: return 0
        val card = if (state.container.isEmpty) contentOf(host)?.let { Rect(it.left, it.top, it.right, it.bottom) } ?: return 0
            else state.container
        val a = IntArray(2).also { v.getLocationInWindow(it) }
        val b = IntArray(2).also { host.getLocationInWindow(it) }
        val ox = (a[0] - b[0]).toFloat()
        val oy = (a[1] - b[1]).toFloat()
        val near = 2 * dp
        val gap = INNER_GAP_DP * dp
        // The card glass can be narrower than the widget's own layout (set widths), so clamp to it, not just shift.
        val cl = card.left - ox; val ct = card.top - oy; val cr = card.right - ox; val cb = card.bottom - oy
        var flush = 0
        if (r.left - cl < near) { r.left = maxOf(r.left, cl) + gap; flush = flush or FLUSH_L }
        if (r.top - ct < near) r.top = maxOf(r.top, ct) + gap
        if (cr - r.right < near) { r.right = minOf(r.right, cr) - gap; flush = flush or FLUSH_R }
        if (cb - r.bottom < near) r.bottom = minOf(r.bottom, cb) - gap
        return flush
    }

    /** A saturated opaque fill is a deliberate mark (today, an accent button): keep it. */
    private fun isSolidAccent(c: Int): Boolean {
        if ((c ushr 24) < 0xE0) return false
        val hsv = FloatArray(3).also { android.graphics.Color.colorToHSV(c, it) }
        return hsv[1] > 0.25f && hsv[2] > 0.2f
    }

    private fun topHost(v: View): AppWidgetHostView? {
        var p = v.parent
        while (p is View) { if (p is AppWidgetHostView && hosts.containsKey(p)) return p; p = p.parent }
        return null
    }

    // ---- Containers, title, zoom and margin ----

    /** Nubia's titled widget layout, px: content left, top, right insets and the title band. 0 = not seen yet. */
    private val titled = IntArray(4)

    /** Containers are set (all widgets, or this one): every such widget gets the glass container. */
    private fun normalised(host: AppWidgetHostView): Boolean {
        val sh = GlassSettings.config.shapes
        val tw = tweakOf(host)
        return sh.widgetWidth >= 0 || sh.widgetTop != Shapes.EDGE_DEFAULT || sh.widgetBottom != Shapes.EDGE_DEFAULT || tw.width >= 0 ||
            tw.top != Shapes.EDGE_DEFAULT || tw.bottom != Shapes.EDGE_DEFAULT
    }

    /** Every glass widget container on screen now, for [ShapeEditor]. Main thread. */
    internal fun items(): List<ShapeEditor.Item> {
        val out = ArrayList<ShapeEditor.Item>()
        val loc = IntArray(2)
        val visible = Rect()
        for ((host, state) in hosts) {
            if (state.glass == null || state.container.isEmpty) continue
            if (!host.isAttachedToWindow || !host.isShown || !host.getGlobalVisibleRect(visible)) continue
            host.getLocationOnScreen(loc)
            val dp = host.resources.displayMetrics.density
            // The band [arrange] keeps for a title once the edges are set.
            val band = if (titleOf(host)?.visibility == View.VISIBLE) Shapes.LABEL_BAND * dp else 0f
            val r = android.graphics.RectF(state.container).apply { offset(loc[0].toFloat(), loc[1].toFloat()) }
            out += ShapeEditor.Item(ShapeEditor.Kind.WIDGET, r, loc[0].toFloat(), loc[1].toFloat(), host.width.toFloat(),
                host.height - band, state.corner)
        }
        return out
    }

    fun tweakOf(host: AppWidgetHostView): WidgetTweak = GlassSettings.config.widgets[host.appWidgetId] ?: WidgetTweak()

    private var titleId = 0

    private fun isTitle(v: View): Boolean {
        if (v !is TextView) return false
        if (v.tag == OWN_TITLE) return true
        if (titleId == 0) titleId = v.resources.getIdentifier(TITLE_ID, "id", LAUNCHER)
        return titleId != 0 && v.id == titleId
    }

    /** The title shown now: ours, or Nubia's when visible. */
    private fun titleOf(host: ViewGroup): TextView? {
        var nubia: TextView? = null
        for (i in 0 until host.childCount) {
            val c = host.getChildAt(i)
            if (!isTitle(c)) continue
            if (c.tag == OWN_TITLE) return c as TextView
            nubia = c as TextView
        }
        return nubia
    }

    private fun nubiaTitleOf(host: ViewGroup): TextView? {
        for (i in 0 until host.childCount) { val c = host.getChildAt(i); if (isTitle(c) && c.tag != OWN_TITLE) return c as TextView }
        return null
    }

    /** The widget's RemoteViews root: re-added on updates, so not always child 0. */
    private fun contentOf(host: ViewGroup): View? {
        for (i in 0 until host.childCount) { val c = host.getChildAt(i); if (!isTitle(c) && !isBlurView(c)) return c }
        return null
    }

    /** Nubia's blur backing view behind its own widgets (`launcher3.blur.a`, the host's getBgBlurImageView). */
    private fun isBlurView(v: View) = v.javaClass.name.startsWith("com.android.launcher3.blur.")

    /** A Nubia title, kept to style the titles added for widgets without one. */
    private var sampleTitle: java.lang.ref.WeakReference<TextView>? = null

    /** Show, hide or rename the title per the widget's tweak. Not during layout: it changes visibility. */
    fun applyTitle(host: AppWidgetHostView) {
        val state = hosts[host] ?: return
        val tw = tweakOf(host)
        val enabled = GlassSettings[Surface.HOME_WIDGET, isNight(host)].enabled
        val show = if (!enabled) null else when (tw.title) { WidgetTweak.TITLE_SHOW -> true; WidgetTweak.TITLE_HIDE -> false; else -> null }
        val label = if (enabled) tw.label else ""
        val nubia = nubiaTitleOf(host)
        if (nubia != null && nubia.visibility == View.VISIBLE && nubia.text.isNotEmpty()) sampleTitle = java.lang.ref.WeakReference(nubia)
        // Does Nubia show a title for this widget by itself? Un-hiding one Nubia hides changes how its host
        // draws the widget (a KWGT picture vanished), so such widgets get a title view of our own instead.
        val nubiaShows = nubia != null && (state.titleVisibility ?: nubia.visibility) == View.VISIBLE
        val own = show == true && !nubiaShows
        if (!own && state.ownTitle != null) { host.removeView(state.ownTitle); state.ownTitle = null }
        if (own) {
            val t = state.ownTitle ?: newTitle(host).also { t ->
                state.ownTitle = t
                val dp = host.resources.displayMetrics.density
                host.addView(t, FrameLayout.LayoutParams(-1, (Shapes.LABEL_BAND * dp).roundToInt(), android.view.Gravity.BOTTOM))
            }
            val text = label.ifEmpty { nubia?.text?.toString().orEmpty().ifEmpty { providerLabel(host) } }
            if (t.text.toString() != text) t.text = text
        }
        val t = nubia ?: return
        val managed = !own && (show != null || label.isNotEmpty())
        if (!managed) {
            // Back to Nubia's own title.
            state.titleText?.let { if (t.text.toString() != it.toString()) t.text = it }
            state.titleVisibility?.let { if (t.visibility != it) t.visibility = it }
            state.titleText = null; state.titleVisibility = null
            return
        }
        if (state.titleText == null) { state.titleText = t.text; state.titleVisibility = t.visibility }
        val text = label.ifEmpty { state.titleText?.toString().orEmpty().ifEmpty { providerLabel(host) } }
        if (t.text.toString() != text) t.text = text
        val vis = when (show) { true -> View.VISIBLE; false -> View.GONE; null -> state.titleVisibility ?: t.visibility }
        if (t.visibility != vis) t.visibility = vis
        if (vis == View.VISIBLE && t.alpha == 0f) t.alpha = 1f
    }

    private fun newTitle(host: AppWidgetHostView): TextView = TextView(host.context).apply {
        tag = OWN_TITLE
        gravity = android.view.Gravity.CENTER
        isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
        val sample = sampleTitle?.get()
        if (sample != null) {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, sample.textSize)
            setTextColor(sample.textColors)
            typeface = sample.typeface
            setShadowLayer(sample.shadowRadius, sample.shadowDx, sample.shadowDy, sample.shadowColor)
        } else {
            textSize = 13f
            setTextColor(android.graphics.Color.WHITE)
            setShadowLayer(4f, 0f, 1f, 0x66000000)
        }
    }

    fun providerLabel(host: AppWidgetHostView): String = try {
        host.appWidgetInfo?.loadLabel(host.context.packageManager)?.toString().orEmpty()
    } catch (_: Throwable) { "" }

    /** The title the widget shows now (for the menu's hint). */
    fun titleText(host: AppWidgetHostView): String =
        hosts[host]?.titleText?.toString()?.takeIf { it.isNotEmpty() }
            ?: titleOf(host)?.text?.toString()?.takeIf { it.isNotEmpty() && titleOf(host)?.tag != OWN_TITLE }
            ?: providerLabel(host)

    private val layoutHooked = HashSet<Class<*>>()

    /** After the host's own onLayout (the most derived one), re-place the content in its container. */
    private fun hookLayout(cls: Class<*>) {
        var k: Class<*>? = cls
        val int = Int::class.javaPrimitiveType
        while (k != null && k != View::class.java) {
            val m = try { k.getDeclaredMethod("onLayout", Boolean::class.javaPrimitiveType, int, int, int, int) } catch (_: NoSuchMethodException) { null }
            if (m != null) {
                if (layoutHooked.add(k)) {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun afterHookedMethod(p: MethodHookParam) {
                            val h = p.thisObject as? AppWidgetHostView ?: return
                            if (hosts.containsKey(h)) guard("widget") { arrange(h) }
                        }
                    })
                    Log.i(TAG, "widget layout hook on ${k.name}")
                }
                return
            }
            k = k.superclass
        }
    }


    private fun arrange(host: AppWidgetHostView) {
        val state = hosts[host] ?: return
        val content = contentOf(host) ?: return
        val enabled = GlassSettings[Surface.HOME_WIDGET, isNight(host)].enabled
        val sh = GlassSettings.config.shapes
        val tw = tweakOf(host)
        // Nubia's placement, unless the content still carries our measurement (a layout pass without a measure).
        val ours = state.transformed && content.measuredWidth == state.ourW && content.measuredHeight == state.ourH
        if (!ours || state.nubia.isEmpty) state.nubia.set(content.left, content.top, content.right, content.bottom)
        val title = titleOf(host)?.takeIf { it.visibility == View.VISIBLE }
        // Learn Nubia's titled layout (content box and title band) from a widget Nubia titles itself.
        val nubiaTitled = title != null && title.tag != OWN_TITLE && (state.titleVisibility ?: View.VISIBLE) == View.VISIBLE
        if (nubiaTitled && !ours && !state.transformed && title!!.height > 0 && title.top >= state.nubia.bottom - 1) {
            val seen = intArrayOf(state.nubia.left, state.nubia.top, host.width - state.nubia.right, host.height - title.top)
            if (!seen.contentEquals(titled)) {
                seen.copyInto(titled)
                // Widgets whose title was switched on wait for these numbers.
                host.post { for ((h, s) in hosts) if (s.transformed && h !== host) h.requestLayout() }
            }
        }
        val trimW = if (tw.width >= 0) tw.width else sh.widgetWidth
        val trimTop = if (tw.top != Shapes.EDGE_DEFAULT) tw.top else sh.widgetTop
        val trimBottom = if (tw.bottom != Shapes.EDGE_DEFAULT) tw.bottom else sh.widgetBottom
        val setTop = trimTop != Shapes.EDGE_DEFAULT
        val setBottom = trimBottom != Shapes.EDGE_DEFAULT
        val normW = enabled && trimW >= 0
        val normH = enabled && (setTop || setBottom)
        val active = enabled && (normW || normH || tw.scale != 100 || tw.marginX != 0 || tw.marginY != 0 ||
            tw.title != WidgetTweak.TITLE_AUTO)
        if (!active) {
            if (state.transformed) undo(host, content, state)
            state.container.set(state.nubia)
            return
        }
        val dp = host.resources.displayMetrics.density
        val w = host.width
        val h = host.height
        // With set heights every title gets the same band (folders use it too); otherwise Nubia's band.
        val band = when {
            title == null -> 0
            normH || titled[3] <= 0 -> (Shapes.LABEL_BAND * dp).roundToInt()
            else -> titled[3]
        }
        val areaBottom = h - band
        val c = Rect(state.nubia)
        if (title == null) {
            // A hidden title frees its band.
            c.bottom = maxOf(c.bottom, h - (c.top - host.paddingTop).coerceAtLeast(0) - host.paddingBottom)
        } else if (!nubiaTitled) {
            // A title switched on for a widget Nubia shows without one: Nubia's titled box, above the band.
            if (titled[3] > 0) { c.left = titled[0]; c.top = titled[1]; c.right = w - titled[2] }
            c.bottom = minOf(c.bottom, areaBottom)
        }
        if (normW) {
            val cw = (w - trimW * dp).roundToInt().coerceIn(1, w)
            c.left = (w - cw) / 2; c.right = c.left + cw
        }
        if (normH) {
            // Each edge on its own: that many dp inside the span's top edge / the title band (negative reaches past
            // it, outside the host's bounds); unset keeps Nubia's edge.
            val reach = (-Shapes.MIN_EDGE * dp).roundToInt()
            if (setTop) c.top = (trimTop * dp).roundToInt().coerceIn(-reach, maxOf(-reach, areaBottom - 1))
            if (setBottom) c.bottom = (areaBottom - trimBottom * dp).roundToInt()
            c.bottom = c.bottom.coerceIn(c.top + 1, maxOf(c.top + 1, areaBottom + reach))
        }
        if (title != null && (normH || !nubiaTitled)) {
            title.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(band, View.MeasureSpec.EXACTLY))
            title.layout(0, areaBottom, w, h)
        }
        state.container.set(c)

        val r = Rect(c.left + tw.marginX, c.top + tw.marginY, c.right - tw.marginX, c.bottom - tw.marginY)
        if (r.width() < 8 || r.height() < 8) r.set(c)
        // Never lay the content out smaller than Nubia does: pictures (KWGT) and fixed layouts don't
        // reflow. A smaller box scales the content down to fit; the user's zoom multiplies on top.
        val n = state.nubia
        val fit = if (n.width() > 0 && n.height() > 0)
            minOf(1f, r.width().toFloat() / n.width(), r.height().toFloat() / n.height()).coerceAtLeast(0.2f) else 1f
        val s = tw.scale / 100f * fit
        state.scale = s
        val cw = maxOf(1, (r.width() / s).roundToInt())
        val ch = maxOf(1, (r.height() / s).roundToInt())
        content.measure(View.MeasureSpec.makeMeasureSpec(cw, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(ch, View.MeasureSpec.EXACTLY))
        content.layout(r.left, r.top, r.left + cw, r.top + ch)
        state.ourW = cw; state.ourH = ch
        content.pivotX = 0f; content.pivotY = 0f
        content.scaleX = s; content.scaleY = s
        if (!state.transformed) {
            state.transformed = true
            state.outline = content.outlineProvider
            state.clipped = content.clipToOutline
            state.hostClipped = host.clipToOutline
        }
        // Nubia clips the host to an outline from its own layout (for a KWGT widget with a title it was
        // only the bottom 124 px): the content carries our clip instead.
        if (host.clipToOutline) host.clipToOutline = false
        // Clip to the container's rounded shape, in the content's own (unscaled) coordinates.
        state.clip.set((c.left - r.left) / s, (c.top - r.top) / s, (c.right - r.left) / s, (c.bottom - r.top) / s)
        val corner = if (state.corner > 0f) state.corner else (systemWidgetRadius(host) ?: 16 * dp)
        state.clipRadius = corner / s
        if (content.outlineProvider !is ClipOutline) content.outlineProvider = ClipOutline(state)
        content.clipToOutline = true
        content.invalidateOutline()
        if (DEBUG) Log.i(TAG, "arrange ${host.appWidgetId} host=${w}x$h nubia=${state.nubia} c=$c r=$r s=$s measured=${cw}x$ch")
    }

    private class ClipOutline(val state: Styled) : android.view.ViewOutlineProvider() {
        override fun getOutline(v: View, o: Outline) {
            val r = state.clip
            o.setRoundRect(r.left.roundToInt(), r.top.roundToInt(), r.right.roundToInt(), r.bottom.roundToInt(), state.clipRadius)
        }
    }

    private fun undo(host: AppWidgetHostView, content: View, state: Styled) {
        state.transformed = false
        state.ourW = -1; state.ourH = -1
        content.scaleX = 1f; content.scaleY = 1f
        content.outlineProvider = state.outline
        content.clipToOutline = state.clipped
        host.clipToOutline = state.hostClipped
        host.post { host.requestLayout() }
    }

    /** Called by [WidgetMenu] for a live preview: re-runs title, layout and glass. */
    fun refresh(host: AppWidgetHostView) {
        applyTitle(host)
        host.requestLayout()
        host.post { guard("widget") { style(host); invalidateTree(host) } }
    }

    /** Inner glass pills are drawn by the widget's own views: redraw them so an inner-corner change shows. */
    private fun invalidateTree(v: View) {
        v.invalidate()
        if (v is ViewGroup) for (i in 0 until v.childCount) invalidateTree(v.getChildAt(i))
    }

    /** The widget a long-press menu was opened for, if it is one. */
    fun hostFor(popup: View): AppWidgetHostView? {
        try {
            (XposedHelpers.callMethod(popup, "getOriginalIcon") as? AppWidgetHostView)?.let { if (hosts.containsKey(it)) return it }
        } catch (_: Throwable) {}
        for (field in listOf("mOriginalIcon", "mIcon")) try {
            (XposedHelpers.getObjectField(popup, field) as? AppWidgetHostView)?.let { if (hosts.containsKey(it)) return it }
        } catch (_: Throwable) {}
        return null
    }

    /**
     * Every provider resizes both ways down to one cell. The launcher copies these fields from the
     * framework's AppWidgetProviderInfo, so they are changed where the launcher fetches them.
     */
    private fun freeResize() {
        val free = object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                when (val r = p.result) {
                    is AppWidgetProviderInfo -> loosen(r)
                    is List<*> -> for (i in r) (i as? AppWidgetProviderInfo)?.let(::loosen)
                }
            }
        }
        for (name in listOf("getAppWidgetInfo", "getInstalledProviders", "getInstalledProvidersForProfile", "getInstalledProvidersForPackage")) {
            try { XposedBridge.hookAllMethods(AppWidgetManager::class.java, name, free) }
            catch (t: Throwable) { Log.w(TAG, "free resize: $name", t) }
        }
    }

    private fun loosen(i: AppWidgetProviderInfo) {
        i.resizeMode = AppWidgetProviderInfo.RESIZE_BOTH
        i.minResizeWidth = 1
        i.minResizeHeight = 1
        i.maxResizeWidth = 0
        i.maxResizeHeight = 0
    }

    private fun restore(host: AppWidgetHostView, state: Styled) {
        dropInk(host)
        if (state.glass == null && state.hiddenBackgrounds.isEmpty() && state.hiddenImages.isEmpty() &&
            state.hiddenCards.isEmpty() && state.hiddenViews.isEmpty()) return
        for ((v, d) in state.hiddenBackgrounds) if (v.background == null) v.background = d
        for ((v, a) in state.hiddenImages) v.imageAlpha = a
        for (d in state.hiddenCards) { hiddenCards.remove(d); (d as? InsetDrawable)?.drawable?.let { fadeBlur(it, false) }; d.invalidateSelf() }
        for ((v, a) in state.hiddenViews) v.alpha = a
        state.hiddenBackgrounds.clear(); state.hiddenImages.clear(); state.hiddenCards.clear(); state.hiddenViews.clear()
        state.glass = null; state.insets = null
        val pad = intArrayOf(host.paddingLeft, host.paddingTop, host.paddingRight, host.paddingBottom)
        host.background = state.hostBackground
        host.setPadding(pad[0], pad[1], pad[2], pad[3])
    }

    private fun isSearchPlate(host: AppWidgetHostView, v: View): Boolean =
        v.background is LayerDrawable && host.appWidgetInfo?.provider?.packageName == "com.zte.mifavor.zsearch" &&
            idName(v) == "background"

    private fun isNubiaArt(host: AppWidgetHostView, v: View): Boolean =
        v is ImageView && v.drawable is BitmapDrawable && idName(v) == "content" &&
            host.appWidgetInfo?.provider?.let {
                it.packageName == "com.zte.mifavor.variablewidget" &&
                    it.className.substringAfterLast('.') in NUBIA_ART_PROVIDERS
            } == true

    // These providers bake glyphs and the card into a single image. Sample the
    // dominant perimeter colour and soften only matching pixels in a cached copy.
    private fun drawArtwork(d: BitmapDrawable, canvas: android.graphics.Canvas, t: Inner): Boolean {
        val b = d.bitmap ?: return false
        if (b.isRecycled || b.config == Bitmap.Config.HARDWARE || b.width < 32 || b.height < 32 ||
            b.width.toLong() * b.height > 512_000L || d.colorFilter != null) return false
        if (t.generation != b.generationId) {
            t.artwork = translucentCard(b)
            t.generation = b.generationId
        }
        val art = t.artwork ?: return false
        canvas.drawBitmap(art, null, d.bounds, d.paint)
        return true
    }

    private fun translucentCard(b: Bitmap): Bitmap? {
        val w = b.width
        val h = b.height
        val samples = IntArray(64) { i ->
            val u = 2 + i % 16
            when (i / 16) {
                0 -> b.getPixel(w * u / 20, h / 16)
                1 -> b.getPixel(w * u / 20, h * 15 / 16)
                2 -> b.getPixel(w / 16, h * u / 20)
                else -> b.getPixel(w * 15 / 16, h * u / 20)
            }
        }
        val base = samples.filter { it ushr 24 >= 192 }.maxByOrNull { p ->
            samples.count { colourDistance(p, it) <= 24 }
        } ?: return null
        if (samples.count { it ushr 24 >= 192 && colourDistance(it, base) <= 32 } < 32) return null
        val pixels = IntArray(w * h)
        b.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val delta = colourDistance(p, base)
            if (delta >= 68) continue
            val alpha = (p ushr 24) * (32 + delta) / 100
            pixels[i] = (p and 0xFFFFFF) or (alpha shl 24)
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    /**
     * The widget's card: views inside the widget, covering at least a quarter of it, whose background
     * (or ImageView image) is a flat fill. Photos, icons and text are never touched.
     */
    private fun findPanels(host: AppWidgetHostView, content: View, state: Styled): List<View> {
        val area = content.width.toLong() * content.height
        val out = ArrayList<View>()
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            val big = v.width.toLong() * v.height * 4 >= area
            val hidden = state.hiddenBackgrounds.containsKey(v) && v.background == null
            val hiddenImage = v is ImageView && state.hiddenImages.containsKey(v)
            // A blur card is the widget's card only when it is (nearly) the whole widget, not a tile inside it.
            val blur = v.background?.let(::isBlurCard) == true
            val whole = v.width.toLong() * v.height * 4 >= area * 3
            if (blur) { if (whole) out.add(v) }
            else if (big && (hidden || hiddenImage || isNubiaArt(host, v) || isSearchPlate(host, v) ||
                    isFlat(v.background) || (v is ImageView && isFlat(v.drawable)))) out.add(v)
            if (v is ViewGroup && v !is android.widget.AdapterView<*>) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(content)
        return out
    }

    /**
     * Nubia's frosted card (sleep, steps, dashboard tiles): a BackgroundBlurDrawable in X1.a, whose draw
     * [LauncherFolders] hooks, so it can be skipped there.
     */
    private fun isBlurCard(d: Drawable): Boolean = d is InsetDrawable && d.drawable?.javaClass?.name == BLUR_CARD

    /** Original colour and blur radius of each faded BackgroundBlurDrawable. */
    private val blurOriginals = WeakHashMap<Drawable, IntArray>()

    /**
     * Fade a BackgroundBlurDrawable out (or back). Its blur is a compositor region whose colour, radius
     * and alpha come from these setters, so all three go to zero.
     */
    private fun fadeBlur(d: Drawable, hide: Boolean) {
        try {
            if (hide) {
                if (!blurOriginals.containsKey(d)) {
                    val paint = XposedHelpers.getObjectField(d, "mPaint") as? android.graphics.Paint
                    blurOriginals[d] = intArrayOf(paint?.color ?: 0, XposedHelpers.getIntField(d, "mBlurRadius"), d.alpha)
                }
                if (d.alpha != 0) d.alpha = 0
                XposedHelpers.callMethod(d, "setColor", 0)
                XposedHelpers.callMethod(d, "setBlurRadius", 0)
            } else {
                val o = blurOriginals.remove(d) ?: return
                XposedHelpers.callMethod(d, "setColor", o[0])
                XposedHelpers.callMethod(d, "setBlurRadius", o[1])
                d.alpha = o[2]
            }
        } catch (t: Throwable) {
            if (hide) d.alpha = 0 else d.alpha = 255
            Log.w(TAG, "blur card fade", t)
        }
    }

    private fun isFlat(d: Drawable?): Boolean = when (d) {
        null -> false
        is ColorDrawable -> d.alpha > 0 && (d.color ushr 24) > 0
        is GradientDrawable, is NinePatchDrawable -> true
        // A card shipped as a picture: a bitmap that is one opaque colour across its inner area.
        is BitmapDrawable -> flatBitmap(d.bitmap)
        // Wrapped cards: a flat fill under an inset, a ripple or a layer list is still a flat card.
        // Nubia's own widgets (sleep, steps) wrap a system frosted card, BackgroundBlurDrawable, in X1.a.
        is InsetDrawable -> isFlat(d.drawable) || flatPixels(d)
        is LayerDrawable -> d.numberOfLayers in 1..3 && (0 until d.numberOfLayers).all { i ->
            d.getDrawable(i).let { it == null || isFlat(it) || it is android.graphics.drawable.ShapeDrawable }
        } && (0 until d.numberOfLayers).any { isFlat(d.getDrawable(it)) }
        // Press feedback, state lists and vectors are not cards.
        is android.graphics.drawable.RippleDrawable, is android.graphics.drawable.StateListDrawable,
        is android.graphics.drawable.VectorDrawable, is android.graphics.drawable.AnimatedVectorDrawable -> false
        // Nubia's own widget views paint their card with custom drawable classes: look at what they draw.
        else -> flatPixels(d)
    }

    private val flatDrawables = WeakHashMap<Drawable, Boolean>()

    /** A drawable that renders one opaque colour across its inner area (a card), sampled small. */
    private fun flatPixels(d: Drawable): Boolean {
        val b = d.bounds
        if (b.width() < 32 || b.height() < 32) return false
        return flatDrawables.getOrPut(d) {
            try {
                val bmp = android.graphics.Bitmap.createBitmap(48, 48, android.graphics.Bitmap.Config.ARGB_8888)
                val c = android.graphics.Canvas(bmp)
                c.scale(48f / b.width(), 48f / b.height())
                c.translate(-b.left.toFloat(), -b.top.toFloat())
                d.draw(c)
                val flat = flatBitmap(bmp)
                if (DEBUG) Log.i(TAG, "flatPixels ${d.javaClass.name} flat=$flat " + (1..3).joinToString(" ") { i ->
                    (1..3).joinToString(",") { j -> Integer.toHexString(bmp.getPixel(48 * (i * 2 + 1) / 8, 48 * (j * 2 + 1) / 8)) } })
                bmp.recycle()
                flat
            } catch (t: Throwable) { if (DEBUG) Log.w(TAG, "flatPixels ${d.javaClass.name}", t); false }
        }
    }

    private val flatBitmaps = WeakHashMap<android.graphics.Bitmap, Boolean>()

    private fun flatBitmap(b: android.graphics.Bitmap?): Boolean {
        if (b == null || b.isRecycled || b.width < 32 || b.height < 32) return false
        return flatBitmaps.getOrPut(b) {
            try {
                if (b.config == android.graphics.Bitmap.Config.HARDWARE) return@getOrPut false
                // A 5 × 5 grid from 10 % to 90 %: a card is one colour almost to its edges, while a
                // picture (a KWGT dashboard of white tiles) has gaps or detail somewhere.
                val first = b.getPixel(b.width / 2, b.height / 2)
                if ((first ushr 24) < 0xC0) return@getOrPut false
                for (i in 0..4) for (j in 0..4) {
                    val px = b.getPixel(b.width * (1 + 2 * i) / 10, b.height * (1 + 2 * j) / 10)
                    if ((px ushr 24) < 0xC0 || colourDistance(px, first) > 12) return@getOrPut false
                }
                true
            } catch (_: Throwable) { false }
        }
    }

    private fun colourDistance(a: Int, b: Int): Int = maxOf(
        Math.abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)),
        Math.abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)),
        Math.abs((a and 0xFF) - (b and 0xFF)))

    private fun cornerOf(panels: List<View>): Float? {
        for (v in panels) {
            val d = (if (v is ImageView && isFlat(v.drawable)) v.drawable else v.background) as? GradientDrawable ?: continue
            (d.cornerRadii?.maxOrNull() ?: d.cornerRadius).takeIf { it > 0f }?.let { return it }
        }
        return null
    }

    private fun outlineRadius(v: View): Float? = try {
        if (v.outlineProvider is ClipOutline) null else {
            val o = Outline()
            v.outlineProvider?.getOutline(v, o)
            o.radius.takeIf { it > 0f && v.clipToOutline }
        }
    } catch (_: Throwable) { null }

    /** Android 12+ widget corner radius (system_app_widget_background_radius). */
    private fun systemWidgetRadius(v: View): Float? = try {
        val id = v.resources.getIdentifier("system_app_widget_background_radius", "dimen", "android")
        if (id != 0) v.resources.getDimension(id) else null
    } catch (_: Throwable) { null }

    /** A widget host directly in the launcher, not a list-item host inside another widget. */
    private fun isTopLevel(v: View): Boolean {
        var p = v.parent
        while (p is View) { if (p is AppWidgetHostView) return false; p = p.parent }
        return v.javaClass.name.startsWith("com.android.launcher3")
    }

    companion object {
        private val NUBIA_ART_PROVIDERS = setOf(
            "BirthdayWidgetProvider", "TextAppWidgetProviderMedium", "ClockWidgetProviderMedium",
            "StepAppWidgetProviderMedium", "AppEntryWidgetProviderMedium",
        )

        /** The colour's opacity on an inner element at full intensity. */
        private const val INNER_TINT_ALPHA = 0x6B
        /** WCAG crossover between white and black text (relative luminance), and the band either side kept. */
        private const val INK_EDGE = 0.179f
        private const val INK_HYSTERESIS = 1.25f
        private const val DARK_INK = 0xFF1C1C1E.toInt()
        /** Below this HSV saturation a text / tint colour is neutral (follows the ink); coloured ones keep theirs. */
        private const val NEUTRAL_SAT = 0.25f
        /** Images larger than this are pictures, not glyphs. */
        private const val GLYPH_MAX_DP = 72f
        /** Smallest corner for an inner element whose own corners were mixed. */
        private const val EVEN_CORNER_DP = 12f
        /** Gap between an inner element and the card edge it was flush with. */
        private const val INNER_GAP_DP = 10f
        /** Gap a mixed-corner panel keeps from neighbours on its sides away from the card edge. */
        private const val INNER_SIDE_GAP_DP = 6f
        private const val FLUSH_L = 1
        private const val FLUSH_R = 2
        private const val TITLE_ID = "launcher_widget_title_text_view_mfvclr"
        private const val OWN_TITLE = "nebula.widgetTitle"
        private const val BLUR_CARD = "com.android.internal.graphics.drawable.BackgroundBlurDrawable"
        private val DEBUG = try { (Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, "debug.nebula.widgettrace") as String) == "1" } catch (_: Throwable) { false }

        /** Widget cards to skip drawing (blur cards kept in place); [LauncherFolders] checks it in X1.a.draw. */
        val hiddenCards: MutableSet<Drawable> = java.util.Collections.newSetFromMap(WeakHashMap())

        /** The live hook, for [LauncherPopup] and [WidgetMenu]. */
        @Volatile var instance: LauncherWidgets? = null
            private set
    }
}
