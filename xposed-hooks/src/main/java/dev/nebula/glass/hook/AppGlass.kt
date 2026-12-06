package dev.nebula.glass.hook

import android.app.Activity
import android.app.Dialog
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.PopupWindow
import dev.nebula.glass.GlassMotion
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlassSkin
import dev.nebula.glass.GlassStyle
import dev.nebula.glass.LensGlass
import dev.nebula.glass.Looks
import dev.nebula.glass.Surface
import dev.nebula.glass.hook.Host.TAG
import dev.nebula.glass.hook.xp.IXposedHookLoadPackage
import dev.nebula.glass.hook.xp.XC_LoadPackage
import dev.nebula.glass.hook.xp.XC_MethodHook
import dev.nebula.glass.hook.xp.XposedBridge
import dev.nebula.glass.hook.xp.XposedHelpers
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * iOS 26 style Liquid Glass for the stock (ZTE MiFavor) Phone, Contacts, Messages, Gallery, Search, Files and Settings
 * ([GlassSettings.SYSTEM_APPS]): the feel, not a copy. Every app is built on ZTE's MiFavor widget kit, so the hooks
 * target the kit and the framework rather than each screen:
 *
 *  - **Bars** (`TabLayoutZTE` / Material `TabLayout`, bottom navigation): a floating frosted capsule with a
 *    selection droplet that slides between tabs ([GlassMotion.Droplet]) in place of the tab's own pill.
 *  - **Fields** (`SearchViewZTE`, search bars): a glass capsule.
 *  - **Buttons** (toolbar actions, overflow, the kit's floating and island buttons): glass circles / capsules.
 *  - **Keys** (the dial pad, `one` … `pound`): glass circles.
 *  - **Accent** (the call buttons): the app's own colour fill, with the glass rim and sheen on top.
 *  - **Menus and dialogs** (framework `PopupWindow`, `Dialog`): a cross-window blur (the window behind, through
 *    `ViewRootImpl.createBackgroundBlurDrawable`) under the glass skin, and they grow out of their anchor.
 *
 * Pressing: floating glass swells under the finger and lights up there; a tab lifts a clear magnifying bubble out of
 * the bar; keys sink ([GlassMotion.Press]). Tab bars hug their tabs (iOS) instead of spanning the screen.
 *
 * The glass is drawn from `View.drawBackground` in place of the view's own background, which stays set and untouched
 * (the kit casts some of them), and only for views classified here. Every callback is guarded: on any error the app
 * draws stock. Settings switch: Glass look > System apps. Shell switch / tree dump:
 * `adb shell am broadcast -a com.nathanhanapps.nebulathemestudio.APPGLASS --es mode glass|stock|dump`.
 */
class AppGlass : IXposedHookLoadPackage {
    /**
     * [mirrored] controls are redrawn in the window's [GlassLayer] as refractive glass with the control on top, and
     * draw nothing in the content themselves. Never a lens drawn inside the content: it records the content as its
     * backdrop, which holds the other glass controls' render nodes while they hold its, and the render thread recurses
     * until the stack overflows (native SIGSEGV in libhwui, seen in Contacts and Messages). The rest draw the frosted
     * skin in place of their background, as do mirrored controls in windows without a layer (dialogs, popups).
     */
    private enum class Role(val pressable: Boolean, val mirrored: Boolean) {
        BAR(false, true), FIELD(true, true), BUTTON(true, true), KEY(true, false), ACCENT(true, false),
        MENU(false, false), SHEET(false, false),
        /** The app's header (ZTE's collapsing `AppBarLayout`): gradient glass from the window's top edge. */
        HEADER(false, true),
        /** A docked sheet (the dial pad): gradient glass, clearer at its top. */
        PANEL(false, true);

        /** Drawn under the floating controls in the glass layer. */
        val under: Boolean get() = this == HEADER || this == PANEL
    }

    private class Target(val role: Role) {
        var blur: Drawable? = null
        var blurTried = false
        val rect = RectF()
        val radii = FloatArray(8)
        val r4 = FloatArray(4)
        var droplet: GlassMotion.Droplet? = null
        /** MENU / SHEET: the original panel's corner (from its outline), or -1 when unknown. */
        var panelRadius = -1f
        /** Mirrored BAR: its tabs, drawn in compact slots of [slotW] starting at [slotLeft] (host px). */
        val tabs = ArrayList<View>()
        var slotW = 0f
        var slotLeft = 0f
        /** Compact BAR: the liquid droplet (Kyant's tab bar), the tab it last settled for, and the touch. */
        var liquid: GlassMotion.LiquidTabs? = null
        var lastSel = -1
        var touching = false
        var taken = false
        var downX = 0f
        var lastX = 0f
        var upAt = 0L
        /** HEADER: ZTE's page title views (siblings of the header), the toolbar, the list container scrolled under it. */
        var titles: List<View>? = null
        var titleSig = 0L
        var toolbar: View? = null
        var under: java.lang.ref.WeakReference<View>? = null
        var underMargin = 0
        var underAt = 0L
        /** A title picker in the toolbar (Gallery's album spinner) moved along with the centred title. */
        var picker: View? = null
        var pickerTried = false
    }

    private var enabled = true
    private var installed = false
    private val main = Handler(Looper.getMainLooper())
    private val targets = WeakHashMap<View, Target>()
    private val presses = WeakHashMap<View, GlassMotion.Press>()
    /** Mirrored buttons and fields: Kyant's interactive press (swell, rubber-band follow, light). */
    private val liquids = WeakHashMap<View, GlassMotion.LiquidPress>()
    private val xf = FloatArray(4)
    /** Page titles drawn by their header's mirror (hidden in the content while it shows). */
    private val hiddenTitles = WeakHashMap<View, Boolean>()
    private var drawingTitle: View? = null
    /** List containers that reach up under their header: px at their top that belong to the header's touches. */
    private val overlaid = WeakHashMap<View, Int>()
    /** Scrolling views given room at their top for the header (their own top padding before). */
    private val padded = WeakHashMap<View, Int>()
    /** Scrolling views given room at their bottom for a bottom bar (their own bottom padding before). */
    private val paddedBottom = WeakHashMap<View, Int>()
    /** translationY we set to lift a bottom tab bar (and the dial pad above it) off the screen's bottom edge. */
    private val lifted = WeakHashMap<View, Float>()
    /** The view a bar's lift is applied to (the bar or its wrapper). */
    private val liftedBy = WeakHashMap<View, View>()
    /** Lists raised to the top of a page under a header (Contacts' list below its search field): their top margin before. */
    private val raised = WeakHashMap<View, Int>()
    /** Per window (decor): the bottom tab bar's top before its lift (window px) and the lift (px). */
    private val barLifts = WeakHashMap<View, FloatArray>()
    /** Nubia's frosted bar backdrops (`RealtimeEffectView`): an opaque blurred bitmap behind a tab bar. */
    private val effects = WeakHashMap<View, Boolean>()
    /** Pill drawables measured as neutral (grey / white / black) or not. */
    private val neutralPills = WeakHashMap<Drawable, Boolean>()
    private val lightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tintPaint = Paint()
    private val checked = WeakHashMap<View, Boolean>()
    private val ids = HashMap<Int, String?>()
    private val classNames = HashMap<Class<*>, List<String>>()
    private val mirrors = WeakHashMap<View, GlassMirror>()
    private val layers = WeakHashMap<View, GlassLayer>()
    /** The host a mirror is drawing right now: the one time its own `draw` is let through. */
    private var drawingHost: View? = null
    private var drawingRole: Role? = null
    private val mirrorRect = RectF()
    private val visible = Rect()
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val highlight = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gradient = Paint()
    private val dstIn = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
    private val edgeRect = RectF()
    private val tabPos = FloatArray(2)
    private val bubble = RectF()
    private val bubbleRadii = FloatArray(8)
    private val bubbleR4 = FloatArray(4)
    private val skin = GlassSkin()
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dropletPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val pad = Rect()
    private val outline = Outline()
    private val drop = RectF()
    private val loc = IntArray(2)
    private var lastActivity: java.lang.ref.WeakReference<Activity>? = null

    override fun handleLoadPackage(app: XC_LoadPackage.LoadPackageParam) {
        if (app.packageName !in GlassSettings.SYSTEM_APPS || app.processName != app.packageName || installed) return
        installed = true
        HookSettings.load()
        GlassSettings.addListener { main.post { redrawAll() } }
        try {
            hookViews()
            hookPopups()
            hookDialogs()
            XposedHelpers.findAndHookMethod(Activity::class.java, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) = guard("app glass resume") {
                    val a = p.thisObject as Activity
                    lastActivity = java.lang.ref.WeakReference(a)
                    HookSettings.attach(a)
                    if (on()) a.window?.let { w ->
                        // The edge glass shows through the system bars instead of their solid colour.
                        w.statusBarColor = Color.TRANSPARENT
                        w.navigationBarColor = Color.TRANSPARENT
                        w.isNavigationBarContrastEnforced = false
                    }
                    registerModeSwitch(a.applicationContext, SWITCH) { i ->
                        when (i.getStringExtra("mode")) {
                            "glass" -> { enabled = true; redrawAll() }
                            "stock" -> { enabled = false; redrawAll() }
                            "dump" -> lastActivity?.get()?.window?.decorView?.let { dump(it, 0) }
                        }
                        Log.i(TAG, "app glass mode=${if (enabled) "glass" else "stock"}")
                    }
                }
            })
            Log.i(TAG, "app glass hooks installed in ${app.packageName}")
        } catch (t: Throwable) {
            Log.e(TAG, "app glass hooks failed in ${app.packageName}", t)
        }
    }

    private fun on(): Boolean = enabled && GlassSettings.config.isOn(Surface.SYSTEM_APPS)

    // ---- Finding the controls ----

    private fun hookViews() {
        XposedHelpers.findAndHookMethod(View::class.java, "onAttachedToWindow", object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) = guard("app glass attach") {
                val v = p.thisObject as View
                if (checked.containsKey(v)) {
                    // Re-attached (a page or list coming back): its glass follows it into its window again.
                    if (targets[v]?.role?.mirrored == true) mirror(v)
                    return@guard
                }
                checked[v] = true
                if ("RealtimeEffectView" in namesOf(v.javaClass)) { effects[v] = true; return@guard }
                val role = classify(v) ?: return@guard
                track(v, role)
            }
        })
        // The glass replaces the background's drawing (the drawable itself stays set and untouched).
        XposedHelpers.findAndHookMethod(View::class.java, "drawBackground", Canvas::class.java, object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                if (targets.isEmpty()) return
                val v = p.thisObject as View
                val t = targets[v]
                if (t == null) {
                    // A solid sheet behind a glass panel (the dial pad's one-hand frame).
                    if (v.id != View.NO_ID && on() && idOf(v) in PLAIN_IDS) { p.result = null; return }
                    // Inside a bar or field: its own pills (a tab's selection, a field's grey fill) give way to the
                    // glass and the droplet.
                    // Only neutral pills: a coloured one inside a field or bar is a button of its own (Gallery's
                    // search button), which keeps its fill.
                    val bg = v.background
                    // A field's plate may be a state list (Contacts' search_plate), not only a GradientDrawable.
                    if (bg != null && bg !is android.graphics.drawable.RippleDrawable && on() &&
                        (bg is GradientDrawable || drawingRole == Role.FIELD) &&
                        (drawingRole == Role.BUTTON ||
                            ((drawingRole == Role.BAR || drawingRole == Role.FIELD || (drawingRole == null && barOf(v) != null)) && neutral(bg))))
                        p.result = null
                    return
                }
                if (mirrors[v]?.active == true) { p.result = null; return }
                guard("app glass draw") {
                    if (!on() || t.role == Role.ACCENT) return@guard
                    if (drawGlass(v, t, p.args[0] as Canvas)) p.result = null
                }
            }
            override fun afterHookedMethod(p: MethodHookParam) {
                if (targets.isEmpty()) return
                val v = p.thisObject as View
                val t = targets[v] ?: return
                if (t.role != Role.ACCENT) return
                guard("app glass accent") { if (on()) drawAccentRim(v, t, p.args[0] as Canvas) }
            }
        })
        // Press: the whole control (glass and content) sinks toward the finger, as a canvas transform.
        XposedHelpers.findAndHookMethod(View::class.java, "draw", Canvas::class.java, object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                val v = p.thisObject as View
                // A mirrored control draws only inside its mirror (which draws it above the glass).
                if (mirrors.isNotEmpty()) {
                    if (drawingHost !== v && mirrors[v]?.active == true) { p.result = null; return }
                    // Nubia's own frosted bar effect (an opaque blurred bitmap): it would cover the glass in a mirror, and
                    // in the page it is a grey slab behind the glass bar once content scrolls under (user report).
                    if (effects[v] == true && (drawingHost != null || besideGlassBar(v))) { p.result = null; return }
                }
                if (hiddenTitles.isNotEmpty() && drawingTitle !== v && hiddenTitles[v] == true) { p.result = null; return }
                if (presses.isEmpty()) return
                if (!targets.containsKey(v)) return
                val pr = presses[v]?.takeIf { it.active && (it.scaleX != 1f || it.scaleY != 1f) } ?: return
                val c = p.args[0] as Canvas
                p.setObjectExtra("save", c.save())
                c.scale(pr.scaleX, pr.scaleY, v.width / 2f, v.height / 2f)
            }
            override fun afterHookedMethod(p: MethodHookParam) {
                val n = p.getObjectExtra("save") as? Int ?: return
                (p.args[0] as Canvas).restoreToCount(n)
            }
        })
        XposedHelpers.findAndHookMethod(View::class.java, "setPressed", Boolean::class.javaPrimitiveType, object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) {
                if (targets.isEmpty()) return
                val v = p.thisObject as View
                guard("app glass press") {
                    val host = pressHost(v) ?: return@guard
                    if (!on()) return@guard
                    val on = p.args[0] as Boolean
                    // Floating glass in the glass layer: Kyant's liquid press (the mirror draws it).
                    val role = targets[host]?.role
                    if ((role == Role.BUTTON || role == Role.FIELD) && mirrors[host]?.active == true) {
                        liquids.getOrPut(host) { GlassMotion.LiquidPress { host.invalidate() } }.setPressed(on)
                        return@guard
                    }
                    // In place (keys, glass in dialogs): sinks; there is no room around them to swell.
                    val pr = presses.getOrPut(host) {
                        GlassMotion.Press(if (role == Role.BUTTON) GlassMotion.SWELL_SCALE else GlassMotion.PRESS_SCALE) { host.invalidate() }
                    }
                    pr.setPressed(on, host.width, host.height)
                }
            }
        })
        XposedHelpers.findAndHookMethod(View::class.java, "drawableHotspotChanged",
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) {
                    if (targets.isEmpty()) return
                    val v = p.thisObject as View
                    guard("app glass touch") {
                        val x = p.args[0] as Float
                        val y = p.args[1] as Float
                        // Called before setPressed(true) with the touch-down point too: it is where the press starts.
                        val role = targets[v]?.role
                        if ((role == Role.BUTTON || role == Role.FIELD) && mirrors[v]?.active == true)
                            liquids.getOrPut(v) { GlassMotion.LiquidPress { v.invalidate() } }.touch(x, y)
                        presses[v]?.touch(x, y, v.width, v.height)
                    }
                }
            })
        // A tab bar's droplet follows the finger across the tabs (Kyant's liquid bottom tabs).
        XposedHelpers.findAndHookMethod(ViewGroup::class.java, "dispatchTouchEvent", MotionEvent::class.java, object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) {
                if (targets.isEmpty()) return
                val v = p.thisObject as ViewGroup
                // A list reaching up under its header: touches in the header's band are the header's.
                overlaid[v]?.let { band ->
                    val ev = p.args[0] as MotionEvent
                    if (ev.actionMasked == MotionEvent.ACTION_DOWN && ev.y < band) p.result = false
                    return
                }
                val t = targets[v] ?: return
                if (t.role != Role.BAR) return
                guard("app glass tabs touch") { if (barTouch(v, t, p.args[0] as MotionEvent, p.method)) p.result = true }
            }
        })
    }

    /**
     * Touches on a compact bar. Down lifts the droplet under the finger; a tap is left to the tab underneath (the
     * selection then settles the droplet); a horizontal drag takes the gesture over (the bar gets a cancel), carries
     * the droplet and selects the tab it is dropped on. True when the event is consumed.
     */
    private fun barTouch(bar: ViewGroup, t: Target, ev: MotionEvent, method: java.lang.reflect.Member): Boolean {
        val lt = t.liquid
        val n = t.tabs.size
        if (lt == null || n < 2 || t.slotW <= 0f || mirrors[bar]?.active != true || !on()) { t.touching = false; return false }
        fun pos(x: Float) = ((x - t.slotLeft) / t.slotW - 0.5f).coerceIn(0f, (n - 1).toFloat())
        val x = ev.x
        if (sysProp("debug.nebula.tabs") == "1")
            Log.i(TAG, "tabs touch a=${ev.actionMasked} x=$x pos=${pos(x)} taken=${t.taken} touching=${t.touching} v=${lt.value.value}->${lt.value.target} slot=${t.slotLeft}/${t.slotW}")
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                t.touching = x >= t.rect.left && x <= t.rect.right && ev.y >= t.rect.top - t.rect.height() / 2f
                if (!t.touching) return false
                t.taken = false
                t.downX = x; t.lastX = x
                lt.count = n
                lt.down(pos(x), x - t.rect.left, ev.y - t.rect.top)
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!t.touching) return false
                if (!t.taken && abs(x - t.downX) > android.view.ViewConfiguration.get(bar.context).scaledTouchSlop) {
                    t.taken = true
                    bar.parent?.requestDisallowInterceptTouchEvent(true)
                    // The tab under the first touch must not click.
                    val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    try { XposedBridge.invokeOriginalMethod(method, bar, arrayOf(cancel)) } finally { cancel.recycle() }
                }
                if (!t.taken) { lt.light.touch(x - t.rect.left, ev.y - t.rect.top); return false }
                lt.drag(pos(x), x - t.lastX, x - t.rect.left, ev.y - t.rect.top)
                t.lastX = x
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!t.touching) return false
                t.touching = false
                t.upAt = android.os.SystemClock.uptimeMillis()
                val sel = t.tabs.indexOfFirst { it.isSelected || it.isActivated }
                val idx = if (ev.actionMasked == MotionEvent.ACTION_CANCEL && !t.taken) sel.coerceAtLeast(0)
                    else lt.value.target.roundToInt().coerceIn(0, n - 1)
                lt.up(idx)
                if (!t.taken) return false
                t.taken = false
                if (ev.actionMasked == MotionEvent.ACTION_UP && idx != sel) t.tabs[idx].performClick()
                return true
            }
        }
        return t.taken
    }

    private fun idOf(v: View): String? {
        val id = v.id
        if (id == View.NO_ID) return null
        return ids.getOrPut(id) { idName(v) }
    }

    /** Simple names of [c] and its superclasses up to `View`. */
    private fun namesOf(c: Class<*>): List<String> = classNames.getOrPut(c) {
        val out = ArrayList<String>(6)
        var k: Class<*>? = c
        while (k != null && k != View::class.java && k != Any::class.java) { out.add(k.simpleName); k = k.superclass }
        out
    }

    private fun classify(v: View): Role? {
        val id = idOf(v)
        val names = namesOf(v.javaClass)
        val role = when {
            id != null && id in KEY_IDS && v is ViewGroup -> Role.KEY
            id != null && id in ACCENT_IDS -> Role.ACCENT
            id != null && id in PANEL_IDS -> Role.PANEL
            names.any { it == "AppBarLayout" } -> Role.HEADER
            names.any { it in BAR_CLASSES } || (id != null && id in BAR_IDS) -> Role.BAR
            names.any { it in FIELD_CLASSES } || (id != null && id in FIELD_IDS) -> Role.FIELD
            names.any { it in BUTTON_CLASSES } || (id != null && id in BUTTON_IDS) -> Role.BUTTON
            v is ImageButton && inToolbar(v) -> Role.BUTTON
            else -> null
        } ?: return null
        // Nothing inside another control: a search field's mic, a tab bar's items.
        var p = v.parent
        var depth = 0
        while (p is View && depth < 8) {
            val r = targets[p]?.role
            if (r == Role.BAR || r == Role.FIELD || r == Role.KEY || r == Role.BUTTON) return null
            p = p.parent; depth++
        }
        return role
    }

    private fun inToolbar(v: View): Boolean {
        var p = v.parent
        repeat(3) {
            val pv = p as? View ?: return false
            if (namesOf(pv.javaClass).any { it == "Toolbar" || it == "ActionMenuView" }) return true
            p = pv.parent
        }
        return false
    }

    private fun track(v: View, role: Role) {
        targets[v] = Target(role)
        v.setWillNotDraw(false)
        v.invalidate()
        if (role.mirrored) mirror(v)
    }

    // ---- Mirrors ----

    /** Gives [host] a mirror in its activity window's glass layer (created on first use); no-op elsewhere. */
    private fun mirror(host: View) {
        val decor = host.rootView as? ViewGroup ?: return
        val lp = decor.layoutParams as? WindowManager.LayoutParams ?: return
        // Activity windows only: dialogs and popups are small windows of their own; the skin is drawn there.
        if (lp.type != WindowManager.LayoutParams.TYPE_BASE_APPLICATION && lp.type != WindowManager.LayoutParams.TYPE_APPLICATION) return
        val content = decor.findViewById<View>(android.R.id.content) ?: return
        mirrors[host]?.let { if (it.parent === layers[decor]) return }
        val dp = host.resources.displayMetrics.density
        val m = GlassMirror(host.context, host, (MIRROR_MARGIN_DP * dp).toInt(), ::paintMirror)
        mirrors[host] = m
        // Not during the window's attach pass (it is walking the DecorView's children right now).
        decor.post {
            guard("app glass mirror add") {
                if (mirrors[host] !== m || host.rootView !== decor) return@guard
                val layer = layers[decor]?.takeIf { it.parent === decor } ?: GlassLayer(decor.context, decor, content, ::syncLayer, ::paintLayer).also {
                    layers[decor] = it
                    decor.addView(it, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                }
                (m.parent as? ViewGroup)?.removeView(m)
                // Headers and sheets under the floating controls (a header's buttons, the tab bar over the dial pad).
                var at = layer.childCount
                if (targets[host]?.role?.under == true) {
                    at = 0
                    while (at < layer.childCount && (layer.getChildAt(at) as? GlassMirror)?.let { targets[it.host]?.role?.under } == true) at++
                }
                layer.addView(m, at, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }
    }

    /**
     * Before every frame of a window: each mirror follows its control (position, size, visibility, alpha, clipping)
     * and redraws when the content changed (scrolling under it, the control's own state) or it moved.
     */
    private fun syncLayer(layer: GlassLayer) {
        val dirty = layer.content.isDirty
        val glassOn = on()
        layer.backdrop.layoutTo(layer.decor.width + layer.decor.left, layer.decor.height + layer.decor.top)
        // The bottom edge glass refracts whatever scrolls behind the navigation bar.
        if (dirty || layer.edgeLens == null) layer.invalidate()
        var i = layer.childCount - 1
        while (i >= 0) {
            val m = layer.getChildAt(i) as? GlassMirror
            i--
            m ?: continue
            val host = m.host
            if (mirrors[host] !== m || (host.isAttachedToWindow && host.rootView !== layer.decor)) { layer.removeView(m); continue }
            val st = if (glassOn) style(host).first else null
            val show = st != null && st.enabled && host.isAttachedToWindow && host.isShown && host.width > 0 && host.height > 0 &&
                host.getGlobalVisibleRect(visible)
            if (show != m.active) {
                m.active = show
                if (!show && targets[host]?.role == Role.HEADER) targets[host]?.let { releaseHeader(it) }
                if (!show && targets[host]?.role == Role.BAR) targets[host]?.let { releaseBar(it) }
                if (!show && targets[host]?.role.let { it == Role.BAR || it == Role.PANEL }) {
                    unlift(liftedBy.remove(host) ?: host)
                    if (targets[host]?.role == Role.BAR) barLifts.remove(layer.decor)
                }
                // Nubia's bar backdrop beside a bar is drawn (or not) by the new rule.
                (host.parent as? ViewGroup)?.let { g -> for (i in 0 until g.childCount) g.getChildAt(i).let { if (effects[it] == true) it.invalidate() } }
                // Measured again: the control may have changed colour or shape while hidden.
                m.accent = null
                shadowOff(m, show)
                // Its children's recordings are kept and reused: re-record them all so the parts the mirror leaves
                // out (Nubia's bar effect, inner pills) or puts back are drawn again under the new rules.
                invalidateTree(host)
            }
            if (!show) { if (m.visibility != View.GONE) m.visibility = View.GONE; continue }
            if (m.visibility != View.VISIBLE) m.visibility = View.VISIBLE
            when (targets[host]?.role) {
                Role.BAR -> liftBar(host, layer)
                Role.PANEL -> liftPanel(host, layer)
                else -> {}
            }
            host.getLocationInWindow(loc)
            val header = targets[host]?.role == Role.HEADER
            // Frame in window px: a header runs from the window's top edge (behind the status bar) to its visible
            // bottom; anything else is the control plus the shadow margin.
            val x = if (header) 0 else loc[0] - m.margin
            val y = if (header) 0 else loc[1] - m.margin
            val w = if (header) layer.decor.width else host.width + 2 * m.margin
            val h = if (header) visible.bottom else host.height + 2 * m.margin
            m.ox = (loc[0] - x).toFloat()
            m.oy = (loc[1] - y).toFloat()
            m.fw = w
            m.fh = h
            // The bar sits over scrolling content: it refracts every frame. Buttons and fields (mostly over a still
            // header) follow content changes at most every BACKDROP_MS, plus one catch-up once it stops; their own
            // changes (press, text, icon) and moves redraw them at once.
            var changed = host.isDirty
            if (dirty) {
                val now = android.os.SystemClock.uptimeMillis()
                if (targets[host]?.role == Role.BAR || now - m.drawnAt >= BACKDROP_MS) changed = true
                else if (!m.catchUp) {
                    m.catchUp = true
                    m.postDelayed({ m.catchUp = false; m.invalidate() }, BACKDROP_MS)
                }
            }
            if (m.width != w || m.height != h) {
                m.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                m.layout(0, 0, w, h)
                changed = true
            }
            if (header) {
                // Only the visible part of a collapsing header is drawn (its collapsed-away title stays hidden).
                val hc = Rect(visible.left - x, visible.top - y, visible.right - x, visible.bottom - y)
                if (hc != m.hostClip) { m.hostClip = hc; changed = true }
            }
            if (header && targets[host]?.let { syncHeader(host, it) } == true) changed = true
            targets[host]?.takeIf { it.role == Role.BAR }?.let { bt ->
                val now = android.os.SystemClock.uptimeMillis()
                if (now - bt.underAt > UNDER_CHECK_MS) { bt.underAt = now; contentUnderBar(host, bt) }
            }
            if (x != m.x0 || y != m.y0) {
                m.x0 = x; m.y0 = y
                m.translationX = x.toFloat(); m.translationY = y.toFloat()
                changed = true
            }
            var a = 1f
            var pv: View? = host
            while (pv != null && pv !== layer.decor) { a *= pv.alpha; pv = pv.parent as? View }
            if (m.alpha != a) m.alpha = a
            // Partly scrolled out of its parent: clip the glass to what is visible of the control.
            val full = header || (visible.width() >= host.width && visible.height() >= host.height)
            val clip = if (full) null else Rect(visible.left - x, visible.top - y, visible.right - x, visible.bottom - y)
            if (clip != m.clipBounds) m.clipBounds = clip
            if (changed) m.invalidate()
        }
    }

    private fun invalidateTree(v: View) {
        v.invalidate()
        if (v is ViewGroup) for (i in 0 until v.childCount) invalidateTree(v.getChildAt(i))
    }

    /** The control's own elevation shadow (drawn from its outline even when it draws nothing) is hidden under glass. */
    private fun shadowOff(m: GlassMirror, off: Boolean) {
        val h = m.host
        if (off && m.savedShadow == null) {
            m.savedShadow = intArrayOf(h.outlineAmbientShadowColor, h.outlineSpotShadowColor)
            h.outlineAmbientShadowColor = Color.TRANSPARENT
            h.outlineSpotShadowColor = Color.TRANSPARENT
        } else if (!off) m.savedShadow?.let {
            h.outlineAmbientShadowColor = it[0]
            h.outlineSpotShadowColor = it[1]
            m.savedShadow = null
        }
    }

    /** A mirror: shadow, refractive lens (frosted skin when unavailable), accent fill, droplet, then the control. */
    private fun paintMirror(m: GlassMirror, c: Canvas) {
        val host = m.host
        val t = targets[host] ?: return
        if (!m.active) return
        m.drawnAt = android.os.SystemClock.uptimeMillis()
        val dp = host.resources.displayMetrics.density
        val (st, night) = style(host)
        when (t.role) {
            Role.HEADER -> { paintHeader(m, host, t, c, dp, st, night); return }
            Role.PANEL -> { paintPanel(m, host, t, c, dp, st, night); return }
            else -> Unit
        }
        if (!shapeOf(host, t, dp)) return
        val bar = t.role == Role.BAR && compactBar(host, t, dp)
        mirrorRect.set(t.rect)
        mirrorRect.offset(m.ox, m.oy)
        // The whole control (glass and content) moves as one: a pressed bar swells and leans along a drag, pressed
        // floating glass swells and follows the finger (Kyant's liquid press).
        val outer = c.save()
        val lt = if (bar) liquidOf(host, t) else null
        val lp = liquids[host]?.takeIf { it.active }
        if (lt != null) {
            val p = lt.press.value.coerceIn(0f, 1f)
            val f = (lt.offset.value / mirrorRect.width()).coerceIn(-1f, 1f)
            val e = abs(f)
            c.translate(4 * dp * Math.signum(f) * (1f - (1f - e) * (1f - e)), 0f)
            val sc = 1f + 16 * dp / mirrorRect.width() * p
            c.scale(sc, sc, mirrorRect.centerX(), mirrorRect.centerY())
        } else if (lp != null) {
            lp.transform(mirrorRect.width(), mirrorRect.height(), (if (t.role == Role.FIELD) FIELD_GROW_DP else BUTTON_GROW_DP) * dp, xf)
            c.translate(xf[2], xf[3])
            c.scale(xf[0], xf[1], mirrorRect.centerX(), mirrorRect.centerY())
        }
        val save = c.save()
        drawShadow(c, mirrorRect, t.radii, SHADOW_DP * dp, night)
        if (m.lens == null || m.lensNight != night) { m.lens = Looks.base(Surface.SYSTEM_APPS, m.context, night); m.lensNight = night }
        val lens = m.lens!!
        Looks.style(lens, Surface.SYSTEM_APPS, dp, t.r4[0], night, st = st)
        lens.cornerRadii4 = t.r4
        val layer = m.parent as? GlassLayer
        val lensDrawn = layer != null && c.isHardwareAccelerated &&
            try { lens.draw(c, m, layer.backdrop, mirrorRect) } catch (e: Throwable) { Log.w(TAG, "app glass lens", e); false }
        val spec = Looks.specular(Surface.SYSTEM_APPS) * st.glow
        if (!lensDrawn) skin.draw(c, mirrorRect, t.radii, Looks.body(Surface.SYSTEM_APPS, st, night), spec, dp, st)
        val accent = m.accent ?: accentOf(host).also { m.accent = it }
        if (accent != 0) {
            // A coloured button (compose, call): tinted glass in its own colour, the rim on top.
            accentPaint.color = (accent and 0xFFFFFF) or (ACCENT_ALPHA shl 24)
            c.drawRoundRect(mirrorRect, t.radii[0], t.radii[0], accentPaint)
            skin.draw(c, mirrorRect, t.radii, 0, spec, dp, st)
        }
        if (lp != null) drawLight(c, mirrorRect, t.radii, lp.light, lp.touchX + m.ox, lp.touchY + m.oy, night)
        c.restoreToCount(save)
        if (lt != null) {
            drawingHost = host
            drawingRole = t.role
            try {
                c.translate(m.ox, m.oy)
                for (i in t.tabs.indices) drawTab(host, t, c, i, 1f)
                c.translate(-m.ox, -m.oy)
                drawLiquidDrop(m, host, t, lt, c, dp, st, night)
            } finally { drawingHost = null; drawingRole = null }
        } else {
            if (t.role == Role.BAR) { c.translate(m.ox, m.oy); drawDroplet(host, t, c, dp, night); c.translate(-m.ox, -m.oy) }
            drawHost(m, host, t, c)
        }
        c.restoreToCount(outer)
    }

    /** The control itself, at its place in the mirror, clipped to its visible part. */
    private fun drawHost(m: GlassMirror, host: View, t: Target, c: Canvas) {
        val save = c.save()
        m.hostClip?.let { c.clipRect(it) }
        c.translate(m.ox - host.scrollX, m.oy - host.scrollY)
        drawingHost = host
        drawingRole = t.role
        try { host.draw(c) } finally { drawingHost = null; drawingRole = null; c.restoreToCount(save) }
    }

    /** The window's own background colour (what the glass is tinted toward), white / black when it has none. */
    private fun windowColour(v: View, night: Boolean): Int =
        ((v.rootView.background as? android.graphics.drawable.ColorDrawable)?.color?.takeIf { Color.alpha(it) > 200 })
            ?: if (night) Color.BLACK else Color.WHITE

    /**
     * iOS 26 scroll-edge glass over [rect]: what is behind blurred by [lens], tinted toward [colour], dense at the
     * [fromTop] (else bottom) edge and fading to clear over the far 55 % ([dense] keeps the whole of it dense).
     */
    private fun edgeGlass(c: Canvas, glass: View, lens: LensGlass, backdrop: View?, rect: RectF, colour: Int, fromTop: Boolean,
                          dp: Float, st: GlassStyle, night: Boolean, hold: Float = 0.45f) {
        val save = c.saveLayer(rect, null)
        Looks.style(lens, Surface.SYSTEM_APPS, dp, 0f, night, st = st)
        lens.cornerRadii4 = ZERO4
        lens.cornerRadius = 0f
        lens.specular = 0f
        lens.outline = 0f
        lens.glassTint = 0
        val drawn = backdrop != null && c.isHardwareAccelerated &&
            try { lens.draw(c, glass, backdrop, rect) } catch (_: Throwable) { false }
        val edge = if (fromTop) rect.top else rect.bottom
        val far = if (fromTop) rect.bottom else rect.top
        val rgb = colour and 0xFFFFFF
        gradient.xfermode = null
        gradient.shader = android.graphics.LinearGradient(0f, edge, 0f, far,
            intArrayOf((if (drawn) EDGE_TINT_ALPHA else 0xF0) shl 24 or rgb, (0x40 shl 24) or rgb, rgb),
            floatArrayOf(0f, min(0.9f, hold + 0.1f), 1f), android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(rect, gradient)
        // Fade the blur itself out toward the far side: the edge is frosted, the inner side clear.
        gradient.shader = android.graphics.LinearGradient(0f, edge, 0f, far, intArrayOf(Color.BLACK, Color.BLACK, 0),
            floatArrayOf(0f, hold, 1f), android.graphics.Shader.TileMode.CLAMP)
        gradient.xfermode = dstIn
        c.drawRect(rect, gradient)
        gradient.xfermode = null
        gradient.shader = null
        c.restoreToCount(save)
    }

    /** A header: scroll-edge glass from the window's top edge (status bar included) down to it, then its content. */
    private fun paintHeader(m: GlassMirror, host: View, t: Target, c: Canvas, dp: Float, st: GlassStyle, night: Boolean) {
        if (m.lens == null || m.lensNight != night) { m.lens = Looks.base(Surface.SYSTEM_APPS, m.context, night); m.lensNight = night }
        mirrorRect.set(0f, 0f, m.fw.toFloat(), m.fh.toFloat())
        // The title band frosts what scrolls under it and clears only toward its lower edge.
        edgeGlass(c, m, m.lens!!, (m.parent as? GlassLayer)?.backdrop, mirrorRect, windowColour(host, night), true, dp, st, night,
            hold = HEADER_BLUR_HOLD)
        drawHost(m, host, t, c)
        t.titles?.forEach { drawTitle(m, it, c) }
    }

    /**
     * A ZTE page title (`base_sink_page_primary_title`: the large title that shrinks into the toolbar as the page
     * scrolls) drawn sharp over the header glass, as Nubia transforms it, centred on the window (iOS).
     */
    private fun drawTitle(m: GlassMirror, tv: View, c: Canvas) {
        if (!tv.isShown || tv.width == 0) return
        var a = 1f
        var pv: View? = tv
        while (pv != null && pv !is GlassLayer) { a *= pv.alpha; pv = pv.parent as? View }
        if (a <= 0.01f) return
        val dx = titleShift(tv, m.fw)
        val sx = tv.scaleX
        val sy = tv.scaleY
        val save = if (a < 0.99f) c.saveLayerAlpha(null, (255 * a).toInt()) else c.save()
        c.translate(loc[0] + dx, loc[1].toFloat())
        c.scale(sx, sy)
        drawingTitle = tv
        try { tv.draw(c) } finally { drawingTitle = null; c.restoreToCount(save) }
    }

    /** How far [tv]'s text moves to sit centred on a [width] px window (it is start-aligned in a wide view). */
    private fun titleShift(tv: View, width: Int): Float {
        tv.getLocationInWindow(loc)
        var centre = tv.width / 2f
        if (tv is android.widget.TextView) {
            val layout = tv.layout
            if (layout != null && layout.lineCount > 0) {
                var l = Float.MAX_VALUE; var r = -Float.MAX_VALUE
                for (i in 0 until layout.lineCount) { l = min(l, layout.getLineLeft(i)); r = max(r, layout.getLineRight(i)) }
                centre = tv.totalPaddingLeft + (l + r) / 2f
            }
        }
        return width / 2f - (loc[0] + centre * tv.scaleX)
    }

    /**
     * Every frame a header shows: its page titles move into its mirror, and the list below it is given the header's
     * toolbar band to scroll up into (under the glass). True when the titles moved or changed.
     */
    private fun syncHeader(host: View, t: Target): Boolean {
        val parent = host.parent as? ViewGroup ?: return false
        val titles = t.titles ?: ArrayList<View>().also { list ->
            for (i in 0 until parent.childCount) parent.getChildAt(i).let { if (idOf(it) in TITLE_IDS) list.add(it) }
            t.titles = list
        }
        var sig = 17L
        for (tv in titles) {
            if (hiddenTitles[tv] != true) { hiddenTitles[tv] = true; tv.invalidate() }
            tv.getLocationInWindow(loc)
            sig = sig * 31 + loc[0] * 7919L + loc[1] + (tv.scaleX * 1000).toLong() * 13 + (tv.alpha * 1000).toLong() * 17 +
                tv.visibility + ((tv as? android.widget.TextView)?.text?.hashCode() ?: 0)
        }
        // A title picker in the toolbar (an album spinner) follows the collapsed title to the centre.
        if (!t.pickerTried) {
            t.pickerTried = true
            val bar = findById(host, TOOLBAR_ID, 0) as? ViewGroup
            if (bar != null) for (i in 0 until bar.childCount) {
                val ch = bar.getChildAt(i)
                if (hasSpinner(ch, 0)) { t.picker = ch; break }
            }
        }
        t.picker?.let { pk ->
            val main = titles.firstOrNull { idOf(it) == TITLE_IDS.first() }
            if (main != null && main.width > 0 && abs(main.scaleX - 1f) < 0.02f) {
                val dx = titleShift(main, host.rootView.width)
                if (abs(pk.translationX - dx) > 0.5f) pk.translationX = dx
            }
        }
        val now = android.os.SystemClock.uptimeMillis()
        if (now - t.underAt > UNDER_CHECK_MS) { t.underAt = now; scrollUnder(host, t, parent) }
        val changed = sig != t.titleSig
        t.titleSig = sig
        return changed
    }

    /**
     * The list under a header reaches up into the header's toolbar band (a negative top margin: the scrolling
     * behaviour keeps it that far over the header while it collapses), and its scrolling views get the same room at
     * their top with `clipToPadding` off, so rows rest where they did and slide up under the title glass.
     */
    private fun scrollUnder(host: View, t: Target, parent: ViewGroup) {
        val bar = t.toolbar ?: findById(host, TOOLBAR_ID, 0)?.also { t.toolbar = it } ?: return
        val band = bar.height
        if (band <= 0) return
        var c = t.under?.get()
        if (c == null) {
            for (i in 0 until parent.childCount) {
                val ch = parent.getChildAt(i)
                if (ch === host || ch.visibility != View.VISIBLE || idOf(ch) in TITLE_IDS) continue
                if (ch.layoutParams !is ViewGroup.MarginLayoutParams || ch.height < parent.height / 3) continue
                if (abs(ch.top - host.bottom) > 2) continue
                c = ch
                break
            }
            c ?: return
            val lp = c.layoutParams as ViewGroup.MarginLayoutParams
            t.under = java.lang.ref.WeakReference(c)
            t.underMargin = lp.topMargin
            lp.topMargin = t.underMargin - band
            c.layoutParams = lp
            overlaid[c] = band
        }
        padScrollers(c as? ViewGroup ?: return, band, 0, 0)
    }

    /** Gives every vertical scroller that starts at the top of [g] (descendants at offset [y]) [band] px of room. */
    private fun padScrollers(g: ViewGroup, band: Int, y: Int, depth: Int) {
        if (depth > 7) return
        val pager = "ViewPager2" in namesOf(g.javaClass) || "ViewPager" in namesOf(g.javaClass)
        for (i in 0 until g.childCount) {
            val ch = g.getChildAt(i)
            if (ch.visibility == View.GONE) continue
            // Raised earlier: its own offset is its room.
            overlaid[ch]?.takeIf { raised.containsKey(ch) }?.let { off -> padScrollers(ch as ViewGroup, off, 0, depth + 1); continue }
            val cy = y + ch.top
            if (cy > 2) {
                // A list starting below something else inside the band (a search field): it reaches up to the page top,
                // its rows rest where they were, and touches above them go to what it now covers.
                if (!pager && cy <= band && ch is ViewGroup && ch.height > g.height / 3 && hasScrollerAtTop(ch, 0)) {
                    val lp = ch.layoutParams as? ViewGroup.MarginLayoutParams ?: continue
                    raised[ch] = lp.topMargin
                    lp.topMargin -= cy
                    ch.layoutParams = lp
                    overlaid[ch] = cy
                    padScrollers(ch, cy, 0, depth + 1)
                }
                continue
            }
            val names = namesOf(ch.javaClass)
            val scroller = !pager && ch is ViewGroup && ch !is android.widget.HorizontalScrollView &&
                names.any { it == "RecyclerView" || it == "AbsListView" || it == "ScrollView" || it == "NestedScrollView" }
            if (scroller) {
                if (padded[ch] == null) {
                    padded[ch] = ch.paddingTop
                    ch.setPadding(ch.paddingLeft, ch.paddingTop + band, ch.paddingRight, ch.paddingBottom)
                    (ch as ViewGroup).clipToPadding = false
                    // A RecyclerView keeps its first row where it was across a padding change: it scrolls back
                    // down so rows rest below the new room (the list clamps it at its top).
                    if ("RecyclerView" in names) ch.post { guard("app glass list room") { ch.scrollBy(0, -band) } }
                }
            } else if (ch is ViewGroup) padScrollers(ch, band, cy, depth + 1)
        }
    }

    private fun hasScrollerAtTop(v: View, depth: Int): Boolean {
        if (v.visibility == View.GONE || depth > 4) return false
        if (v !is ViewGroup || v is android.widget.HorizontalScrollView) return false
        if (namesOf(v.javaClass).any { it == "RecyclerView" || it == "AbsListView" || it == "ScrollView" || it == "NestedScrollView" }) return true
        for (i in 0 until v.childCount) { val ch = v.getChildAt(i); if (ch.top <= 2 && hasScrollerAtTop(ch, depth + 1)) return true }
        return false
    }

    /**
     * The page above a bottom tab bar reaches down behind it to the screen's bottom edge (a negative bottom margin),
     * its scrolling views get that room at their bottom with `clipToPadding` off: content scrolls on under the glass
     * bar instead of stopping at a solid strip (Gallery). Only where the bar is drawn over the page (it keeps its
     * touches).
     */
    private fun contentUnderBar(bar: View, t: Target) {
        val root = bar.rootView
        bar.getLocationInWindow(loc)
        // The page reaches down to the screen's edge from where the bar's slot starts (before its lift); its rows
        // keep clear of the lifted glass.
        val barTop = (loc[1] - (liftedBy[bar] ?: bar).translationY).toInt()
        val band = root.height - barTop
        val padBand = root.height - loc[1]
        if (band <= 0 || padBand > root.height / 4) return
        var c = t.under?.get()
        if (c == null) {
            var child: View = bar
            var p = bar.parent as? ViewGroup
            var depth = 0
            while (p != null && c == null && depth < 4) {
                val at = p.indexOfChild(child)
                for (i in 0 until at) {
                    val ch = p.getChildAt(i)
                    if (ch.visibility != View.VISIBLE || ch.height < root.height / 3 || ch.layoutParams !is ViewGroup.MarginLayoutParams) continue
                    ch.getLocationInWindow(loc)
                    if (abs(loc[1] + ch.height - barTop) <= 2) { c = ch; break }
                }
                child = p; p = p.parent as? ViewGroup; depth++
            }
            c ?: return
            val lp = c.layoutParams as ViewGroup.MarginLayoutParams
            t.under = java.lang.ref.WeakReference(c)
            t.underMargin = lp.bottomMargin
            lp.bottomMargin = t.underMargin - band
            c.layoutParams = lp
            return
        }
        padScrollersBottom(c as? ViewGroup ?: return, padBand, c.height, 0)
    }

    /** Gives every vertical scroller whose bottom is the bottom of the page ([bottom] px down from [g]) [band] px of room. */
    private fun padScrollersBottom(g: ViewGroup, band: Int, bottom: Int, depth: Int) {
        if (depth > 7) return
        val pager = "ViewPager2" in namesOf(g.javaClass) || "ViewPager" in namesOf(g.javaClass)
        for (i in 0 until g.childCount) {
            val ch = g.getChildAt(i)
            if (ch.visibility == View.GONE) continue
            // Bottom edge of the child, measured from g's top: it must be the page's bottom.
            if (abs(ch.bottom - bottom) > 2) continue
            val names = namesOf(ch.javaClass)
            val scroller = !pager && ch is ViewGroup && ch !is android.widget.HorizontalScrollView &&
                names.any { it == "RecyclerView" || it == "AbsListView" || it == "ScrollView" || it == "NestedScrollView" }
            if (scroller) {
                if (paddedBottom[ch] == null) {
                    paddedBottom[ch] = ch.paddingBottom
                    ch.setPadding(ch.paddingLeft, ch.paddingTop, ch.paddingRight, ch.paddingBottom + band)
                    (ch as ViewGroup).clipToPadding = false
                }
            } else if (ch is ViewGroup) padScrollersBottom(ch, band, ch.height, depth + 1)
        }
    }

    /**
     * A tab bar docked on the screen's bottom edge floats [BAR_GAP_DP] above it like iOS 26's (user request): the
     * bar view itself moves up (its touches follow), only while nothing else is animating its translation.
     */
    private fun liftBar(bar: View, layer: GlassLayer) {
        val root = bar.rootView
        val dp = bar.resources.displayMetrics.density
        bar.getLocationInWindow(loc)
        val ty = (liftedBy[bar] ?: bar).translationY
        val top = loc[1] - ty
        if (abs(top + bar.height - root.height) > 2 * dp) { unlift(liftedBy.remove(bar) ?: bar); barLifts.remove(layer.decor); return }
        val h = bar.height.toFloat()
        val by = max(0f, (h + BAR_HEIGHT_DP * dp) / 2f - h) + BAR_GAP_DP * dp
        // The outermost wrapper of just the bar moves (a bar lifted inside a parent of its own height is clipped).
        var v: View = bar
        while (true) {
            val p = v.parent as? ViewGroup ?: break
            if (p === layer.content || p.height > bar.height + 2 * dp) break
            p.getLocationInWindow(loc)
            if (abs(loc[1] - p.translationY + p.height - root.height) > 2 * dp) break
            v = p
        }
        if (liftTo(v, by)) { barLifts[layer.decor] = floatArrayOf(top, by); liftedBy[bar] = v }
    }

    /** A sheet docked on the bar (the dial pad) moves up with it, so the bar does not cover its bottom. */
    private fun liftPanel(panel: View, layer: GlassLayer) {
        val b = barLifts[layer.decor] ?: run { unlift(panel); return }
        val dp = panel.resources.displayMetrics.density
        panel.getLocationInWindow(loc)
        val bottom = loc[1] - panel.translationY + panel.height
        if (abs(bottom - b[0]) > 16 * dp) { unlift(panel); return }
        liftTo(panel, b[1])
    }

    /** Sets translationY to -[by] unless someone else (an app animation) owns it now; true when it is ours. */
    private fun liftTo(v: View, by: Float): Boolean {
        val ty = v.translationY
        val ours = lifted[v]
        if (ty != 0f && ty != ours) return false
        if (ty != -by) v.translationY = -by
        lifted[v] = -by
        return true
    }

    private fun unlift(v: View) {
        val ours = lifted.remove(v) ?: return
        if (v.translationY == ours) v.translationY = 0f
    }

    private fun releaseBar(t: Target) {
        val c = t.under?.get() ?: return
        (c.layoutParams as? ViewGroup.MarginLayoutParams)?.let { it.bottomMargin = t.underMargin; c.layoutParams = it }
        val it = paddedBottom.entries.iterator()
        while (it.hasNext()) {
            val (v, b) = it.next()
            if (!hasAncestorView(v, c)) continue
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, b)
            it.remove()
        }
        t.under = null
    }

    /** The header's glass is off: its titles draw in the content again and its list goes back below it. */
    private fun releaseHeader(t: Target) {
        t.titles?.forEach { if (hiddenTitles.remove(it) != null) it.invalidate() }
        t.picker?.translationX = 0f
        t.under?.get()?.let { c ->
            (c.layoutParams as? ViewGroup.MarginLayoutParams)?.let { it.topMargin = t.underMargin; c.layoutParams = it }
            overlaid.remove(c)
            val r = raised.entries.iterator()
            while (r.hasNext()) {
                val (v, m) = r.next()
                if (!hasAncestorView(v, c)) continue
                (v.layoutParams as? ViewGroup.MarginLayoutParams)?.let { it.topMargin = m; v.layoutParams = it }
                overlaid.remove(v)
                r.remove()
            }
            val it = padded.entries.iterator()
            while (it.hasNext()) {
                val (v, top) = it.next()
                if (!hasAncestorView(v, c)) continue
                v.setPadding(v.paddingLeft, top, v.paddingRight, v.paddingBottom)
                (v as? ViewGroup)?.clipToPadding = true
                it.remove()
            }
        }
        t.under = null
    }

    private fun hasSpinner(v: View, depth: Int): Boolean {
        if (v is android.widget.Spinner) return true
        if (v !is ViewGroup || depth > 2) return false
        for (i in 0 until v.childCount) if (hasSpinner(v.getChildAt(i), depth + 1)) return true
        return false
    }

    private fun hasAncestorView(v: View, a: View): Boolean {
        var p = v.parent
        while (p is View) { if (p === a) return true; p = p.parent }
        return false
    }

    private fun findById(v: View, id: String, depth: Int): View? {
        if (idOf(v) == id) return v
        if (v !is ViewGroup || depth > 5) return null
        for (i in 0 until v.childCount) findById(v.getChildAt(i), id, depth + 1)?.let { return it }
        return null
    }

    /**
     * A docked sheet (the dial pad): the content behind it refracted, a body that is clear at its top edge and frosted
     * at the bottom, the rim along its rounded top, then its keys.
     */
    private fun paintPanel(m: GlassMirror, host: View, t: Target, c: Canvas, dp: Float, st: GlassStyle, night: Boolean) {
        if (!shapeOf(host, t, dp)) return
        mirrorRect.set(t.rect)
        mirrorRect.offset(m.ox, m.oy)
        if (m.lens == null || m.lensNight != night) { m.lens = Looks.base(Surface.SYSTEM_APPS, m.context, night); m.lensNight = night }
        val lens = m.lens!!
        Looks.style(lens, Surface.SYSTEM_APPS, dp, t.r4[0], night, st = st)
        lens.cornerRadii4 = t.r4
        lens.glassTint = 0
        drawShadow(c, mirrorRect, t.radii, 8 * dp, night)
        val layer = m.parent as? GlassLayer
        val drawn = layer != null && c.isHardwareAccelerated &&
            try { lens.draw(c, m, layer.backdrop, mirrorRect) } catch (_: Throwable) { false }
        path.reset()
        path.addRoundRect(mirrorRect, t.radii, Path.Direction.CW)
        val save = c.save()
        c.clipPath(path)
        val rgb = windowColour(host, night) and 0xFFFFFF
        gradient.shader = android.graphics.LinearGradient(0f, mirrorRect.top, 0f, mirrorRect.bottom,
            intArrayOf(((if (drawn) 0x30 else 0x90) shl 24) or rgb, ((if (drawn) 0xA8 else 0xE0) shl 24) or rgb),
            null, android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(mirrorRect, gradient)
        gradient.shader = null
        c.restoreToCount(save)
        skin.draw(c, mirrorRect, t.radii, 0, Looks.specular(Surface.SYSTEM_APPS) * st.glow, dp, st)
        drawHost(m, host, t, c)
    }

    /**
     * The layer's own glass, under every mirror: the bottom edge (navigation bar up past the tab bar) as scroll-edge
     * glass, dense at the screen's bottom edge and clear upward.
     */
    private fun paintLayer(layer: GlassLayer, c: Canvas) {
        if (!on()) return
        val decor = layer.decor
        val (st, night) = style(decor)
        if (!st.enabled) return
        val dp = decor.resources.displayMetrics.density
        val h = decor.height.toFloat()
        var top = h
        // Up past a tab bar sitting at the bottom; else just the navigation bar and a little more.
        for (i in 0 until layer.childCount) {
            val m = layer.getChildAt(i) as? GlassMirror ?: continue
            if (!m.active || targets[m.host]?.role != Role.BAR) continue
            m.host.getLocationInWindow(loc)
            if (loc[1] + m.host.height >= h - 4 * dp) top = min(top, loc[1] - EDGE_ABOVE_BAR_DP * dp)
        }
        if (top >= h) {
            val nav = decor.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.navigationBars())?.bottom ?: 0
            if (nav <= 0) return
            top = h - nav - EDGE_ABOVE_NAV_DP * dp
        }
        if (layer.edgeLens == null || layer.edgeNight != night) { layer.edgeLens = Looks.base(Surface.SYSTEM_APPS, layer.context, night); layer.edgeNight = night }
        edgeRect.set(0f, top, decor.width.toFloat(), h)
        edgeGlass(c, layer, layer.edgeLens!!, layer.backdrop, edgeRect, windowColour(decor, night), false, dp, st, night)
    }

    /**
     * A mirrored bar's capsule hugs its tabs like iOS (each slot at most [TAB_SLOT_DP] wide, centred) instead of the
     * app's full-width bar; false when it has no tab row. The slots sit inside the original tabs, which still take the
     * touches, so a tap on a drawn tab lands on that tab.
     */
    private fun compactBar(host: View, t: Target, dp: Float): Boolean {
        val row = tabRow(host) ?: return false
        t.tabs.clear()
        for (i in 0 until row.childCount) {
            val ch = row.getChildAt(i)
            if (ch.visibility == View.VISIBLE && ch.width > 0) t.tabs.add(ch)
        }
        val n = t.tabs.size
        if (n < 2 || n > 5) return false
        t.slotW = min(t.tabs.minOf { it.width }.toFloat(), TAB_SLOT_DP * dp)
        val pad = TAB_PAD_DP * dp
        val w = n * t.slotW + 2 * pad
        t.slotLeft = (host.width - w) / 2f + pad
        t.rect.set(t.slotLeft - pad, t.rect.top, t.slotLeft - pad + w, t.rect.bottom)
        val r = t.rect.height() / 2f
        t.radii.fill(r)
        t.r4.fill(r)
        return true
    }

    private fun slotCentre(t: Target, i: Int) = t.slotLeft + t.slotW * (i + 0.5f)

    /** [v]'s top-left in [host]'s coordinates (through scrolls of the views between them). */
    private fun posIn(host: View, v: View, out: FloatArray) {
        var x = v.left.toFloat()
        var y = v.top.toFloat()
        var p = v.parent
        while (p is View && p !== host) { x += p.left - p.scrollX; y += p.top - p.scrollY; p = p.parent }
        out[0] = x; out[1] = y
    }

    /**
     * The bar's liquid droplet, kept on the selected tab: placed at once the first time, then (outside a touch) it
     * lifts, travels and settles whenever the app selects another tab.
     */
    private fun liquidOf(host: View, t: Target): GlassMotion.LiquidTabs {
        val lt = t.liquid ?: GlassMotion.LiquidTabs { host.invalidate() }.also { t.liquid = it }
        lt.count = t.tabs.size
        val sel = t.tabs.indexOfFirst { it.isSelected || it.isActivated }
        if (sel < 0) return lt
        if (!lt.placed) { lt.place(sel); t.lastSel = sel; return lt }
        val settled = android.os.SystemClock.uptimeMillis() - t.upAt > TAP_SETTLE_MS
        if (!lt.touching && (sel != t.lastSel || (settled && lt.value.target != sel.toFloat()))) {
            t.lastSel = sel
            lt.select(sel)
        }
        return lt
    }

    /** Tab [i] centred in its slot, scaled by [scale] about its centre. */
    private fun drawTab(host: View, t: Target, c: Canvas, i: Int, scale: Float) {
        val item = t.tabs[i]
        posIn(host, item, tabPos)
        val save = c.save()
        c.translate(slotCentre(t, i) - item.width / 2f, tabPos[1])
        if (scale != 1f) c.scale(scale, scale, item.width / 2f, item.height / 2f)
        item.draw(c)
        c.restoreToCount(save)
    }

    /**
     * Kyant's liquid tab droplet (mirror px): at rest a soft capsule under the selected tab; touched or travelling it
     * lifts into clear refracting glass ([GlassMotion.PRESSED_DROP] larger, stretched by its speed) with a shadow and
     * rim; the tabs beneath it show through in the accent colour, magnified; the bar lights up around it.
     */
    private fun drawLiquidDrop(m: GlassMirror, host: View, t: Target, lt: GlassMotion.LiquidTabs, c: Canvas, dp: Float,
                               st: GlassStyle, night: Boolean) {
        val p = lt.press.value.coerceIn(0f, 1f)
        val inset = 3 * dp
        val v = abs(lt.velocity) / 10f
        val w = (t.slotW - 2 * inset) * lt.scaleX.value / (1f - (v * 0.75f).coerceAtMost(0.2f))
        val h = (t.rect.height() - 2 * inset) * lt.scaleY.value * (1f - (v * 0.25f).coerceAtMost(0.2f))
        val cx = t.slotLeft + t.slotW * (lt.value.value + 0.5f) + m.ox
        val cy = t.rect.centerY() + m.oy
        bubble.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
        val r = h / 2f
        bubbleRadii.fill(r)
        bubbleR4.fill(r)
        // The bar lights up around the droplet while it is held.
        mirrorRect.set(t.rect); mirrorRect.offset(m.ox, m.oy)
        drawLight(c, mirrorRect, t.radii, lt.light.light, cx, cy, night)
        // At rest: a soft capsule, fading out as the droplet lifts.
        if (p < 0.99f) {
            dropletPaint.color = if (night) Color.argb((44 * (1f - p)).toInt(), 255, 255, 255)
                else Color.argb((22 * (1f - p)).toInt(), 0, 0, 0)
            c.drawRoundRect(bubble, r, r, dropletPaint)
        }
        path.reset()
        path.addRoundRect(bubble, bubbleRadii, Path.Direction.CW)
        if (p > 0.01f) {
            val a = (255 * p).toInt()
            val layerSave = c.saveLayerAlpha(bubble.left - 12 * dp, bubble.top - 12 * dp, bubble.right + 12 * dp, bubble.bottom + 12 * dp, a)
            drawShadow(c, bubble, bubbleRadii, 8 * dp, night)
            if (m.bubbleLens == null || m.lensNight != night) m.bubbleLens = Looks.base(Surface.SYSTEM_APPS, m.context, night)
            val lens = m.bubbleLens!!
            Looks.style(lens, Surface.SYSTEM_APPS, dp, r, night, st = st)
            // Clear glass: little frost, strong edge refraction.
            lens.frostScale = 0.2f
            lens.glassTint = if (night) 0x14000000 else 0x1EFFFFFF
            lens.refractionHeight *= 1.6f
            lens.cornerRadii4 = bubbleR4
            val layer = m.parent as? GlassLayer
            val drawn = layer != null && c.isHardwareAccelerated &&
                try { lens.draw(c, m, layer.backdrop, bubble) } catch (_: Throwable) { false }
            if (!drawn) skin.draw(c, bubble, bubbleRadii, if (night) 0x30000000 else 0x50FFFFFF, 1.2f, dp, st)
            c.restoreToCount(layerSave)
        }
        // The tabs under the droplet, in the accent colour and magnified as it lifts.
        val clip = c.save()
        c.clipPath(path)
        tintPaint.colorFilter = android.graphics.PorterDuffColorFilter(tabAccent(t, night), android.graphics.PorterDuff.Mode.SRC_IN)
        c.saveLayer(bubble, tintPaint)
        c.translate(m.ox, m.oy)
        for (i in t.tabs.indices) {
            val sc = slotCentre(t, i) + m.ox
            if (sc + t.slotW < bubble.left || sc - t.slotW > bubble.right) continue
            drawTab(host, t, c, i, 1f + 0.2f * p)
        }
        c.restoreToCount(clip)
        if (p > 0.01f) skin.draw(c, bubble, bubbleRadii, 0, Looks.specular(Surface.SYSTEM_APPS) * st.glow * 1.5f * p, dp, st)
    }

    /** The selected tab's own colour (its label's) when saturated, else the theme accent. */
    private fun tabAccent(t: Target, night: Boolean): Int {
        val sel = t.tabs.firstOrNull { it.isSelected || it.isActivated }
        val text = sel?.let { firstText(it, 0) }?.currentTextColor
        if (text != null) {
            val hsv = FloatArray(3).also { Color.colorToHSV(text, it) }
            if (hsv[1] > 0.3f && hsv[2] > 0.3f) return text or 0xFF000000.toInt()
        }
        val tv = android.util.TypedValue()
        val ctx = (sel ?: t.tabs.firstOrNull())?.context
        if (ctx != null && ctx.theme.resolveAttribute(android.R.attr.colorAccent, tv, true) && tv.type >= android.util.TypedValue.TYPE_FIRST_COLOR_INT)
            return tv.data or 0xFF000000.toInt()
        return if (night) 0xFF0A84FF.toInt() else 0xFF007AFF.toInt()
    }

    private fun firstText(v: View, depth: Int): android.widget.TextView? {
        if (v is android.widget.TextView && v.isShown && v.text.isNotEmpty()) return v
        if (v !is ViewGroup || depth > 4) return null
        for (i in 0 until v.childCount) firstText(v.getChildAt(i), depth + 1)?.let { return it }
        return null
    }

    /**
     * Kyant's interactive highlight: pressed glass is washed with white and lit brighter around ([x], [y]), at
     * strength [light] 0..1, inside the shape.
     */
    private fun drawLight(c: Canvas, rect: RectF, radii: FloatArray, light: Float, x: Float, y: Float, night: Boolean) {
        if (light <= 0.01f) return
        path.reset()
        path.addRoundRect(rect, radii, Path.Direction.CW)
        val save = c.save()
        c.clipPath(path)
        lightPaint.shader = null
        lightPaint.color = Color.argb((255 * light * (if (night) 0.08f else 0.10f)).toInt(), 255, 255, 255)
        c.drawRect(rect, lightPaint)
        val radius = min(rect.width(), rect.height()) * 1.5f
        lightPaint.shader = android.graphics.RadialGradient(x.coerceIn(rect.left, rect.right), y.coerceIn(rect.top, rect.bottom), radius,
            intArrayOf(Color.argb((255 * light * (if (night) 0.15f else 0.30f)).toInt(), 255, 255, 255),
                Color.argb((255 * light * (if (night) 0.15f else 0.30f)).toInt(), 255, 255, 255), Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f), android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(rect, lightPaint)
        lightPaint.shader = null
        c.restoreToCount(save)
    }

    /**
     * The control's own fill when it is a saturated colour (a compose or call button), else 0. Measured once by
     * drawing its background small; its bounds are put back.
     */
    private fun accentOf(host: View): Int {
        discOf(host)?.background?.let { d -> sampleAccent(d).takeIf { it != 0 }?.let { return it } }
        return sampleAccent(host.background ?: return 0)
    }

    /** [bg]'s fill when it is a saturated colour, else 0: drawn small and averaged, its bounds put back. */
    private fun sampleAccent(bg: Drawable): Int {
        return try {
            val bmp = android.graphics.Bitmap.createBitmap(12, 12, android.graphics.Bitmap.Config.ARGB_8888)
            val old = Rect(bg.bounds)
            bg.setBounds(0, 0, 12, 12)
            try { bg.draw(Canvas(bmp)) } finally { bg.bounds = old }
            var r = 0L; var g = 0L; var b = 0L; var n = 0
            for (y in 0 until 12) for (x in 0 until 12) {
                val px = bmp.getPixel(x, y)
                if (Color.alpha(px) < 160) continue
                r += Color.red(px); g += Color.green(px); b += Color.blue(px); n++
            }
            bmp.recycle()
            if (n < 20) return 0
            val col = Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
            val hsv = FloatArray(3).also { Color.colorToHSV(col, it) }
            if (hsv[1] > 0.35f && hsv[2] > 0.3f) col else 0
        } catch (_: Throwable) { 0 }
    }

    /**
     * The child of a button group that is its visible body: a shape-drawable child covering most of it (ZTE's
     * `floating_button` draws a 133 px disc in a 177 px frame whose rest is a bitmap shadow).
     */
    private fun discOf(v: View): View? {
        val g = v as? ViewGroup ?: return null
        for (i in 0 until g.childCount) {
            val ch = g.getChildAt(i)
            if (ch.visibility != View.VISIBLE || ch.background !is GradientDrawable) continue
            if (ch.width * ch.height >= v.width * v.height * 0.4f && (ch.width != v.width || ch.height != v.height)) return ch
        }
        return null
    }

    private fun neutral(d: Drawable): Boolean = neutralPills.getOrPut(d) { sampleAccent(d) == 0 }

    /**
     * A field's pill ends short of a glass button that sits over its row (Contacts' settings gear over the right end
     * of its search field), [FIELD_GAP_DP] from it; [rect] is in the field's px.
     */
    private fun clearOfButtons(field: View, rect: RectF, dp: Float) {
        field.getLocationInWindow(loc)
        val fx = loc[0]; val fy = loc[1]
        for ((b, bt) in targets) {
            if (bt.role != Role.BUTTON || mirrors[b]?.active != true || !b.isShown) continue
            b.getLocationInWindow(loc)
            val top = loc[1] - fy
            val bottom = top + b.height
            if (bottom < rect.top || top > rect.bottom) continue
            val left = loc[0] - fx
            // The button's glass disc (it is drawn a little inside its bounds), then the gap.
            if (left > rect.centerX() && left < rect.right) rect.right = left - FIELD_GAP_DP * dp
        }
    }

    /** A sibling of [v] is a tab bar whose glass shows. */
    private fun besideGlassBar(v: View): Boolean {
        val g = v.parent as? ViewGroup ?: return false
        for (i in 0 until g.childCount) {
            val ch = g.getChildAt(i)
            if (ch !== v && targets[ch]?.role == Role.BAR && mirrors[ch]?.active == true) return true
        }
        return false
    }

    /** The glass control a pressed view belongs to: the view itself, or a tab of a bar. */
    private fun pressHost(v: View): View? {
        // A tab's press is the bar's (its droplet lifts, see barTouch).
        targets[v]?.let { return if (it.role.pressable) v else null }
        return null
    }

    private fun barOf(v: View): View? {
        var p = v.parent
        repeat(6) { val pv = p as? View ?: return null; if (targets[pv]?.role == Role.BAR) return pv; p = pv.parent }
        return null
    }

    // ---- Drawing ----

    private fun style(v: View): Pair<GlassStyle, Boolean> {
        val night = isNight(v)
        return GlassSettings[Surface.SYSTEM_APPS, night] to night
    }

    /** The glass shape of [v] in its own px; false when the view is not a sensible size for its role. */
    private fun shapeOf(v: View, t: Target, dp: Float): Boolean {
        val w = v.width.toFloat()
        val h = v.height.toFloat()
        if (w < 8 * dp || h < 8 * dp) return false
        val screenW = v.resources.displayMetrics.widthPixels.toFloat()
        val r: Float
        when (t.role) {
            Role.BAR -> {
                // A floating capsule: in from the screen edges when the bar spans the screen.
                val side = if (w > screenW * 0.8f) 14 * dp else 2 * dp
                // iOS 26 proportions: a tall capsule (it may grow past the bar into the mirror's margin).
                val bh = BAR_HEIGHT_DP * dp
                t.rect.set(side, (h - bh) / 2f, w - side, (h + bh) / 2f)
                r = t.rect.height() / 2f
            }
            Role.FIELD -> {
                t.rect.set(2 * dp, 2 * dp, w - 2 * dp, h - 2 * dp)
                clearOfButtons(v, t.rect, dp)
                r = t.rect.height() / 2f
            }
            Role.BUTTON, Role.ACCENT -> {
                if (w > screenW * 0.5f) return false
                // A floating button drawn by a child disc (room for a shadow around it): the glass is that disc.
                discOf(v)?.let { d ->
                    posIn(v, d, tabPos)
                    t.rect.set(tabPos[0], tabPos[1], tabPos[0] + d.width, tabPos[1] + d.height)
                    val rr = min(d.width, d.height) / 2f
                    t.radii.fill(rr); t.r4.fill(rr)
                    return true
                }
                if (w / h < 1.35f && h / w < 1.35f) {
                    val d = min(w, h) - 2 * dp
                    t.rect.set((w - d) / 2f, (h - d) / 2f, (w + d) / 2f, (h + d) / 2f)
                } else t.rect.set(dp, dp, w - dp, h - dp)
                r = min(t.rect.width(), t.rect.height()) / 2f
            }
            Role.KEY -> {
                val d = min(w, h) * 0.9f
                t.rect.set((w - d) / 2f, (h - d) / 2f, (w + d) / 2f, (h + d) / 2f)
                r = d / 2f
            }
            Role.HEADER -> {
                t.rect.set(0f, 0f, w, h)
                r = 0f
            }
            Role.PANEL, Role.MENU, Role.SHEET -> {
                val bg = v.background
                if (bg != null && bg.getPadding(pad)) t.rect.set(pad.left.toFloat(), pad.top.toFloat(), w - pad.right, h - pad.bottom)
                else t.rect.set(0f, 0f, w, h)
                if (t.panelRadius < 0f) {
                    t.panelRadius = try {
                        outline.setEmpty(); bg?.getOutline(outline)
                        outline.radius.takeIf { it > 0f } ?: (if (t.role == Role.MENU) 16 * dp else 28 * dp)
                    } catch (_: Throwable) { 20 * dp }
                }
                r = t.panelRadius
            }
        }
        if (t.role == Role.PANEL) {
            // A floating sheet (user request): narrower than the screen, lifted off the bottom, all corners round.
            t.rect.inset(PANEL_SIDE_DP * dp, 0f)
            t.rect.bottom -= PANEL_BOTTOM_DP * dp
            val pr = min(PANEL_RADIUS_DP * dp, min(t.rect.width(), t.rect.height()) / 2f)
            t.radii.fill(pr)
            t.r4.fill(pr)
            return true
        }
        val rr = r.coerceAtMost(min(t.rect.width(), t.rect.height()) / 2f)
        t.radii.fill(rr)
        t.r4.fill(rr)
        return true
    }

    private fun drawGlass(v: View, t: Target, c: Canvas): Boolean {
        val dp = v.resources.displayMetrics.density
        val (st, night) = style(v)
        if (!st.enabled || !shapeOf(v, t, dp)) return false
        val body = Looks.body(Surface.SYSTEM_APPS, st, night)
        val spec = Looks.specular(Surface.SYSTEM_APPS) * st.glow
        when (t.role) {
            Role.MENU, Role.SHEET -> {
                drawWindowBlur(v, t, c, st)
                skin.draw(c, t.rect, t.radii, body, spec, dp, st)
            }
            Role.KEY -> skin.draw(c, t.rect, t.radii, keyBody(body, night), spec * 0.85f, dp, st)
            Role.HEADER, Role.PANEL -> return false
            else -> {
                val room = minOf(t.rect.left, t.rect.top, v.width - t.rect.right, v.height - t.rect.bottom)
                drawShadow(c, t.rect, t.radii, min(SHADOW_DP * dp, room * 0.8f), night)
                skin.draw(c, t.rect, t.radii, if (t.role == Role.BAR) barBody(body, night) else body, spec, dp, st)
                if (t.role == Role.BAR) drawDroplet(v, t, c, dp, night)
            }
        }
        return true
    }

    /** Dial keys sit on the app's plain page: a little more body than floating glass so they read as keys. */
    private fun keyBody(body: Int, night: Boolean): Int {
        val a = (Color.alpha(body) * 0.75f).toInt().coerceIn(0, 255)
        return if (night) Color.argb(a, 58, 58, 62) else Color.argb(a, 250, 250, 252)
    }

    /** Content scrolls under a bar: a denser body keeps its labels readable without a blur behind it. */
    private fun barBody(body: Int, night: Boolean): Int {
        val a = maxOf(Color.alpha(body), if (night) 0xE6 else 0xEE)
        return Color.argb(a, Color.red(body), Color.green(body), Color.blue(body))
    }

    /**
     * A soft shadow around floating glass (not under it: the body is translucent), [radius] px wide. A view clips at its
     * bounds, so in place the radius is limited to the room around the shape (a wider one is cut into a visible box).
     */
    private fun drawShadow(c: Canvas, rect: RectF, radii: FloatArray, radius: Float, night: Boolean) {
        if (radius < 6f) return
        path.reset()
        path.addRoundRect(rect, radii, Path.Direction.CW)
        val save = c.save()
        c.clipOutPath(path)
        shadow.color = 0x01FFFFFF
        shadow.setShadowLayer(radius, 0f, radius * 0.25f, if (night) 0x60000000 else 0x2C000000)
        c.drawPath(path, shadow)
        c.restoreToCount(save)
    }

    /** The selected tab's droplet: a brighter capsule that slides between tabs with an overshoot. */
    private fun drawDroplet(bar: View, t: Target, c: Canvas, dp: Float, night: Boolean) {
        val row = tabRow(bar) ?: return
        var sel: View? = null
        for (i in 0 until row.childCount) {
            val ch = row.getChildAt(i)
            if (ch.isShown && (ch.isSelected || ch.isActivated)) { sel = ch; break }
        }
        sel ?: return
        // The selected tab's box in the bar's coordinates.
        var x = sel.left.toFloat()
        var y = sel.top.toFloat()
        var p = sel.parent
        while (p is View && p !== bar) { x += p.left - p.scrollX; y += p.top - p.scrollY; p = p.parent }
        val inset = 3 * dp
        val left = (x + inset).coerceAtLeast(t.rect.left + inset)
        val right = (x + sel.width - inset).coerceAtMost(t.rect.right - inset)
        val d = t.droplet ?: GlassMotion.Droplet { bar.invalidate() }.also { t.droplet = it }
        d.moveTo(left, right)
        if (!d.placed) return
        val top = t.rect.top + inset
        val bottom = t.rect.bottom - inset
        val squash = d.squash * (bottom - top) * 0.12f
        drop.set(d.left, top + squash, d.right, bottom - squash)
        val pressed = presses[sel]?.depth ?: 0f
        dropletPaint.color = if (night) Color.argb((44 + 30 * pressed).toInt(), 255, 255, 255)
            else Color.argb((22 + 18 * pressed).toInt(), 0, 0, 0)
        val r = drop.height() / 2f
        c.drawRoundRect(drop, r, r, dropletPaint)
    }

    /**
     * The bar's row of tab views: the nearest descendant with several children one of which is selected (a bar can
     * also hold other things beside its tabs, e.g. Nubia's effect view), else the first with several children.
     */
    private fun tabRow(bar: View): ViewGroup? {
        var level = listOf(bar)
        var first: ViewGroup? = null
        repeat(6) {
            val next = ArrayList<View>()
            for (v in level) {
                val g = v as? ViewGroup ?: continue
                if (g.childCount >= 2) {
                    if (first == null) first = g
                    for (i in 0 until g.childCount) if (g.getChildAt(i).isSelected) return g
                }
                for (i in 0 until g.childCount) next.add(g.getChildAt(i))
            }
            if (next.isEmpty()) return first
            level = next
        }
        return first
    }

    /** Call buttons keep the app's colour; the glass adds its rim and sheen on top. */
    private fun drawAccentRim(v: View, t: Target, c: Canvas) {
        val dp = v.resources.displayMetrics.density
        val (st, _) = style(v)
        if (!st.enabled || !shapeOf(v, t, dp)) return
        skin.draw(c, t.rect, t.radii, 0, Looks.specular(Surface.SYSTEM_APPS) * st.glow, dp, st)
    }

    /**
     * Menus and dialogs are windows of their own: what is behind them is another window, which only the system
     * compositor can blur. [Target.blur] is the framework's own blur region drawable for this window (what
     * SystemUI uses), clipped to the panel's rounded shape. Unavailable: the skin alone (more body).
     */
    private fun drawWindowBlur(v: View, t: Target, c: Canvas, st: GlassStyle) {
        if (!c.isHardwareAccelerated) return
        if (!t.blurTried) {
            t.blurTried = true
            t.blur = try {
                val wm = v.context.getSystemService(WindowManager::class.java)
                if (wm?.isCrossWindowBlurEnabled != true) null else {
                    val root = View::class.java.getMethod("getViewRootImpl").invoke(v)
                    root?.javaClass?.getMethod("createBackgroundBlurDrawable")?.invoke(root) as? Drawable
                }
            } catch (e: Throwable) { Log.w(TAG, "app glass: no window blur (${e.javaClass.simpleName})"); null }
        }
        val b = t.blur ?: return
        try {
            val px = (MENU_BLUR_DP * v.resources.displayMetrics.density * st.blur / 100f).toInt().coerceAtLeast(1)
            b.javaClass.getMethod("setBlurRadius", Int::class.javaPrimitiveType).invoke(b, px)
            b.javaClass.getMethod("setCornerRadius", Float::class.javaPrimitiveType).invoke(b, t.radii[0])
            b.setBounds(t.rect.left.toInt(), t.rect.top.toInt(), t.rect.right.toInt(), t.rect.bottom.toInt())
            b.draw(c)
        } catch (_: Throwable) { t.blur = null }
    }

    // ---- Menus and dialogs ----

    private fun hookPopups() {
        // Our own entrance replaces the popup's window animation / transition.
        val beforeShow = object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) = guard("app glass popup") {
                if (!on()) return@guard
                val pw = p.thisObject as PopupWindow
                pw.animationStyle = 0
                pw.enterTransition = null
                pw.exitTransition = null
            }
        }
        XposedHelpers.findAndHookMethod(PopupWindow::class.java, "showAsDropDown", View::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, beforeShow)
        XposedHelpers.findAndHookMethod(PopupWindow::class.java, "showAtLocation", View::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, beforeShow)
        XposedHelpers.findAndHookMethod(PopupWindow::class.java, "invokePopup", WindowManager.LayoutParams::class.java, object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) = guard("app glass popup shown") {
                if (!on()) return@guard
                val pw = p.thisObject as PopupWindow
                val panel = XposedHelpers.getObjectField(pw, "mBackgroundView") as? View ?: return@guard
                if (panel.background == null) return@guard
                targets[panel] = Target(Role.MENU)
                panel.setWillNotDraw(false)
                // Grow out of the anchor: from the top when it drops down, from the bottom when it opens above.
                panel.post {
                    guard("app glass popup enter") {
                        val above = try { pw.isAboveAnchor } catch (_: Throwable) { false }
                        GlassMotion.enter(panel, panel.width / 2f, if (above) panel.height.toFloat() else 0f)
                    }
                }
            }
        })
    }

    private fun hookDialogs() {
        XposedHelpers.findAndHookMethod(Dialog::class.java, "show", object : XC_MethodHook() {
            override fun beforeHookedMethod(p: MethodHookParam) = guard("app glass dialog") {
                if (!on()) return@guard
                val d = p.thisObject as Dialog
                if (d.isShowing) return@guard
                d.window?.setWindowAnimations(0)
            }
            override fun afterHookedMethod(p: MethodHookParam) = guard("app glass dialog shown") {
                if (!on()) return@guard
                val d = p.thisObject as Dialog
                val decor = d.window?.decorView ?: return@guard
                val bg = decor.background ?: return@guard
                // Full-screen or transparent windows (pickers, bottom sheets drawn by their content) stay stock.
                if (bg.opacity == android.graphics.PixelFormat.TRANSPARENT) return@guard
                if (targets[decor] == null) { targets[decor] = Target(Role.SHEET); decor.invalidate() }
                val content = (decor as? ViewGroup)?.getChildAt(0) ?: decor
                content.post { guard("app glass dialog enter") { GlassMotion.enter(content) } }
            }
        })
    }

    private fun redrawAll() {
        for (v in targets.keys.toList()) v.invalidate()
    }

    /** One line per view: class chain, id, bounds, role; for tuning the rules on a device. */
    private fun dump(v: View, depth: Int) {
        if (depth > 40) return
        val at = IntArray(2).also { v.getLocationOnScreen(it) }
        val role = targets[v]?.role?.name ?: "-"
        Log.i(TAG, "apptree ${"  ".repeat(depth)}${namesOf(v.javaClass).take(3).joinToString("<")} #${idOf(v) ?: ""} " +
            "${at[0]},${at[1]} ${v.width}x${v.height} v=${v.visibility} bg=${v.background?.javaClass?.simpleName} role=$role" +
            (mirrors[v]?.let { " mirror=${if (it.active) "on" else "off"}@${it.parent?.javaClass?.simpleName}" } ?: "") +
            (if (v.isSelected) " sel" else ""))
        if (v is ViewGroup) for (i in 0 until v.childCount) dump(v.getChildAt(i), depth + 1)
    }

    companion object {
        const val SWITCH = "${GlassSettings.PKG}.APPGLASS"
        /** Room around a mirrored control for its shadow. */
        private const val MIRROR_MARGIN_DP = 14f
        private const val SHADOW_DP = 10f
        /** iOS tab bar: each tab's slot at most this wide, plus this much capsule beyond the outer slots. */
        private const val TAB_SLOT_DP = 76f
        /** The tab bar capsule's height (iOS 26's is about 62 dp; ZTE bars are 56 dp). */
        private const val BAR_HEIGHT_DP = 62f
    /** Space between a lifted tab bar's capsule and the screen's bottom edge. */
    private const val BAR_GAP_DP = 14f
        private const val TAB_PAD_DP = 4f
        /** How far a pressed tab's bubble rises above and below the bar. */
        /** How much pressed floating glass grows (Kyant's liquid button grows by 4 dp; iOS buttons swell more). */
        private const val BUTTON_GROW_DP = 6f
        private const val FIELD_GROW_DP = 2f
        /** After a tap, how long the droplet waits under the finger for the app to select that tab. */
        private const val TAP_SETTLE_MS = 400L
        /** Scroll-edge glass: its tint at the edge, and how far it reaches above a bottom tab bar / the navigation bar. */
        private const val EDGE_TINT_ALPHA = 0xB8
        private const val EDGE_ABOVE_BAR_DP = 18f
        private const val EDGE_ABOVE_NAV_DP = 20f
        private val ZERO4 = FloatArray(4)
        /** The dial pad (`BaseDialpadContainer`). */
        private val PANEL_IDS = setOf("dialpad_container")
        /** ZTE's page titles beside the header, and the header's toolbar (its height is the band a list scrolls under). */
        private val TITLE_IDS = setOf("base_sink_page_primary_title", "base_sink_page_secondary_title")
        private const val TOOLBAR_ID = "base_sink_toolbar"
        /** How often a header looks for new list pages (ViewPager2 adds them as it goes). */
        private const val UNDER_CHECK_MS = 400L
        /** Space between a search field's pill and a button beside it. */
        private const val FIELD_GAP_DP = 6f
        /** Share of a header's height that is fully frosted before the blur fades out. */
        private const val HEADER_BLUR_HOLD = 0.72f
        /** The dial pad sheet's inset from the screen sides and bottom, and its corner. */
        private const val PANEL_SIDE_DP = 16f
        private const val PANEL_BOTTOM_DP = 8f
        private const val PANEL_RADIUS_DP = 32f
        /** Solid backgrounds behind a glass panel, not drawn. */
        private val PLAIN_IDS = setOf("tokeylayout")
        /** Fastest a button's or field's lens follows content changing behind it. */
        private const val BACKDROP_MS = 50L
        /** Opacity of a coloured button's own colour over its glass. */
        private const val ACCENT_ALPHA = 0xD8
        /** Blur of what is behind a menu or dialog window at 100 % Blur. */
        private const val MENU_BLUR_DP = 30f
        private val BAR_CLASSES = setOf("TabLayoutZTE", "TabLayout", "BottomNavigationView", "NavigationBarView", "BottomBarViewZte")
        private val BAR_IDS = setOf("bottom_tablayout_zte", "tablayout_widget_zte", "bottom_navigation_view", "tabBar", "multi_tabbar")
        private val FIELD_CLASSES = setOf("SearchViewZTE", "SearchViewMiFavor", "VoiceSearchViewZTE", "SearchView")
        private val FIELD_IDS = setOf(
            "search_bar", "bottom_search_view", "conversation_list_search_view", "search_edit_layout", "search_bar_layout",
            "open_search_bar_text_view",
        )
        private val BUTTON_CLASSES = setOf("IslandActionButton", "FloatingActionButton", "ExtendedFloatingActionButton", "ActionMenuItemView")
        private val BUTTON_IDS = setOf("overflow_button", "floating_button", "floating_btn", "map_navigation_button", "extended_fab", "floating_back_button")
        /** Contacts' dial pad (`com.zte.dialpadview.NumberKeypadView`). */
        private val KEY_IDS = setOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "zero", "star", "pound")
        /** Its call buttons (`FunctionButtonsGatherView`: one SIM, SIM 1, SIM 2). */
        private val ACCENT_IDS = setOf("call1_text", "call2_text")
    }
}
