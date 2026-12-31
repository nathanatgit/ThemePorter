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
import android.view.Gravity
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
        PANEL(false, true),
        /** Floating control layered over a mirrored panel (Contacts' `#new_call_button`), drawn stock above it. */
        OVERLAY(false, true);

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
        /**
         * MENU / SHEET: the activity window under this popup / dialog (its DecorView). The panel is in a window of
         * its own, so its lens refracts that window through [backdrop] (never its own window: no recording loop).
         */
        var owner: java.lang.ref.WeakReference<View>? = null
        var backdrop: SnapshotBackdrop? = null
        /** A snapshot of the owner window was requested (one per panel). */
        var snapAsked = false
        /** A dialog's dim behind it (ARGB), painted over the backdrop. */
        var veil = 0
        var lens: LensGlass? = null
        var lensNight = false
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
    /** Top search fields on their way to the bottom: drawn nowhere until they get there (no flash at the top). */
    private val pendingDocks = java.util.Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    /** Per window: where its last docked pill rested with the keyboard closed (a new one rises from there). */
    private val lastDockCy = WeakHashMap<View, Float>()
    /** A shown menu panel's anchor button, in the panel's px (where its exit morph flows back to). */
    private val morphAnchors = WeakHashMap<View, android.graphics.RectF>()
    private val xf = FloatArray(4)
    /** Page titles drawn by their header's mirror (hidden in the content while it shows). */
    private val hiddenTitles = WeakHashMap<View, Boolean>()
    private var drawingTitle: View? = null
    /** List containers that reach up under their header: px at their top that belong to the header's touches. */
    private val overlaid = WeakHashMap<View, Int>()
    /** Scrolling views given room at their top for the header (their own top padding before). */
    private val padded = WeakHashMap<View, Int>()
    /** The room (px) last added at the top of each [padded] view. */
    private val roomOf = WeakHashMap<View, Int>()
    /** Scrolling views given room at their bottom for a bottom bar (their own bottom padding before). */
    private val paddedBottom = WeakHashMap<View, Int>()
    /** translationY we set to lift a bottom tab bar (and the dial pad above it) off the screen's bottom edge. */
    private val lifted = WeakHashMap<View, Float>()
    /** Search fields moved to the bottom of their window (iOS 26): where they came from. */
    private class Dock(val parent: ViewGroup, val index: Int, val lp: ViewGroup.LayoutParams, val frame: android.widget.FrameLayout, val parentX: Int, val h0: Int, val parentH0: Int) {
        /** The parent's own layout height before it was held at its old size (it grew once the field left). */
        var parentLpH: Int? = null
        /** The field's own side padding before its controls were moved in from the pill's round ends. */
        var padL = 0
        var padR = 0
        /** The round button beside it, when it was moved up to line up with the field. */
        var fab: java.lang.ref.WeakReference<View>? = null
        /** Keyboard state last placed for (a change squashes the pill). */
        var imeOpen = false
        /** While the keyboard slides, the pill rides on it (window y of its centre with the keyboard closed). */
        var imeAnim = false
        var imeEndAt = 0L
        var closedCy = Float.NaN
        var gap = 0f
        /** Top (window px) of fixed content the pill must rest above (Files' storage line), MAX_VALUE when none. */
        var obstacle = Float.MAX_VALUE
        var obstacleAt = 0L
        /** A round button of ours beside the pill (Files' storage ring), and the app's view it replaces (hidden). */
        var accessory: View? = null
        var replaced: View? = null
        /** Moves (keyboard up / down, a lifted bar) spring from where the pill was; [sx] / [sy] its liquid squash. */
        val springs: GlassMotion.Springs = GlassMotion.Springs { if (!imeAnim) frame.translationY = y.value; frame.getChildAt(0)?.invalidate() }
        val y: GlassMotion.Spring = springs.add(0f, 0.82f, 320f, 0.5f)
        val sx = springs.add(1f, 0.5f, 380f, 0.001f)
        val sy = springs.add(1f, 0.5f, 380f, 0.001f)
    }
    private val docks = WeakHashMap<View, Dock>()
    /** Scrollers whose bottom padding no longer clips their rows (they run on under the bottom glass). */
    private val unclipped = WeakHashMap<View, Boolean>()
    /** Lists stretched down to the window's bottom: their bottom margin, padding and parent's clipToPadding before. */
    private val stretched = WeakHashMap<View, IntArray>()
    private val bottomsAt = WeakHashMap<View, Long>()
    /** The view a bar's lift is applied to (the bar or its wrapper). */
    private val liftedBy = WeakHashMap<View, View>()
    /** Lists raised to the top of a page under a header (Contacts' list below its search field): their top margin before. */
    private val raised = WeakHashMap<View, Int>()
    /** Per window (decor): the bottom tab bar's top before its lift (window px) and the lift (px). */
    private val barLifts = WeakHashMap<View, FloatArray>()
    /** Per window (decor): active lift (px) applied to a docked panel, so overlays above it stay aligned. */
    private val panelLifts = WeakHashMap<View, Float>()
    private val scaleBuf = FloatArray(2)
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
    private val layersByContent = WeakHashMap<View, GlassLayer>()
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
            if (app.packageName == CONTACTS_PKG) hookContactsDecor(app.classLoader)
            XposedHelpers.findAndHookMethod(Activity::class.java, "onResume", object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) = guard("app glass resume") {
                    val a = p.thisObject as Activity
                    lastActivity = java.lang.ref.WeakReference(a)
                    HookSettings.attach(a)
                    a.window?.decorView?.let { d ->
                        layers[d]?.let { l -> l.noteInteraction(); l.firstBackdropPending = true }
                    }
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
                            "dump" -> dumpWindows()
                        }
                        Log.i(TAG, "app glass mode=${if (enabled) "glass" else "stock"} night=${lastActivity?.get()?.window?.decorView?.let { isNight(it) }} sys=${GlassSettings.systemNight()} app=${(a.applicationContext.resources.configuration.uiMode and 0x30)}")
                    }
                }
            })
            Log.i(TAG, "app glass hooks installed in ${app.packageName}")
        } catch (t: Throwable) {
            Log.e(TAG, "app glass hooks failed in ${app.packageName}", t)
        }
    }

    private val hookedDecorClasses = HashSet<Class<*>>()

    /**
     * Contacts' section-header [ItemDecoration.onDrawOver] adds `parent.paddingTop` onto `child.top` (assuming
     * `paddingTop == 0`). When [padScrollers] gives `ContextMenuRecyclerView` top room to scroll under the glass
     * header, counter-translate `onDrawOver` by `-room` so `★` and letter headers stay aligned above each section.
     */
    private fun hookContactsDecor(cl: ClassLoader) {
        try {
            val rvClass = XposedHelpers.findClassIfExists("androidx.recyclerview.widget.RecyclerView", cl) ?: return
            XposedBridge.hookAllMethods(rvClass, "addItemDecoration", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) = guard("app glass contacts decor attach") {
                    val rv = p.thisObject as? View ?: return@guard
                    if ("ContextMenuRecyclerView" !in namesOf(rv.javaClass)) return@guard
                    val decor = p.args.firstOrNull() ?: return@guard
                    var owner: Class<*>? = decor.javaClass
                    while (owner != null && owner != Any::class.java &&
                        !owner.name.startsWith("androidx.") && !owner.name.startsWith("android.")) {
                        if (owner.declaredMethods.any { it.name == "onDrawOver" }) break
                        owner = owner.superclass
                    }
                    val cls = owner?.takeIf {
                        !it.name.startsWith("androidx.") && !it.name.startsWith("android.") &&
                            it.declaredMethods.any { m -> m.name == "onDrawOver" }
                    } ?: return@guard
                    if (!hookedDecorClasses.add(cls)) return@guard
                    Log.i(TAG, "app glass contacts decor hooked ${cls.name}")
                    XposedBridge.hookAllMethods(cls, "onDrawOver", object : XC_MethodHook() {
                        override fun beforeHookedMethod(dp: MethodHookParam) = guard("app glass contacts decor before") {
                            val list = dp.args.getOrNull(1) as? View ?: return@guard
                            val room = roomOf[list] ?: return@guard
                            if (room <= 0) return@guard
                            val c = dp.args.getOrNull(0) as? Canvas ?: return@guard
                            dp.setObjectExtra("save", c.save())
                            c.translate(0f, -room.toFloat())
                        }
                        override fun afterHookedMethod(dp: MethodHookParam) = guard("app glass contacts decor after") {
                            val save = dp.getObjectExtra("save") as? Int ?: return@guard
                            (dp.args.getOrNull(0) as? Canvas)?.restoreToCount(save)
                        }
                    })
                }
            })
        } catch (t: Throwable) {
            Log.w(TAG, "app glass contacts decor hook", t)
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
                    // Solid sheets behind a glass panel (the dial pad's one-hand frame and digits-area backdrop).
                    if (v.id != View.NO_ID && on() && isDialpadBackdrop(v)) { p.result = null; return }
                    // Inside a bar or field: its own pills (a tab's selection, a field's grey fill) give way to the
                    // glass and the droplet.
                    // Only neutral pills: a coloured one inside a field or bar is a button of its own (Gallery's
                    // search button), which keeps its fill.
                    val bg = v.background
                    // A field's plate may be a state list (Contacts' search_plate), not only a GradientDrawable.
                    // Recorded outside the mirror too: a child that alone changed (focus, hint) is re-recorded by the
                    // window's own traversal, with no mirror drawing; its glass ancestor still decides.
                    if (bg == null || bg is android.graphics.drawable.RippleDrawable || !on()) return
                    val role = drawingRole ?: when {
                        barOf(v) != null -> Role.BAR
                        fieldOf(v) != null -> Role.FIELD
                        headerOf(v) != null -> Role.HEADER
                        else -> null
                    }
                    if (role == Role.HEADER && v is ViewGroup && neutral(bg)) { p.result = null; return }
                    if ((bg is GradientDrawable || role == Role.FIELD) &&
                        (role == Role.BUTTON || ((role == Role.BAR || role == Role.FIELD) && neutral(bg))))
                        p.result = null
                    return
                }
                if (mirrors[v]?.active == true) {
                    if (t.role != Role.OVERLAY) p.result = null
                    return
                }
                guard("app glass draw") {
                    if (!on() || t.role == Role.ACCENT || t.role == Role.OVERLAY) return@guard
                    val c = p.args[0] as Canvas
                    if (!drawGlass(v, t, c)) return@guard
                    // A menu's or dialog's window root must still run its own background draw: skipping it on the
                    // root kept the window from ever showing (Settings' bottom sheets). It draws into an empty clip.
                    if (t.role == Role.MENU || t.role == Role.SHEET) {
                        p.setObjectExtra("clip", c.save())
                        c.clipRect(0f, 0f, 0f, 0f)
                    } else p.result = null
                }
            }
            override fun afterHookedMethod(p: MethodHookParam) {
                if (targets.isEmpty()) return
                (p.getObjectExtra("clip") as? Int)?.let { (p.args[0] as Canvas).restoreToCount(it); return }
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
                    if (drawingHost !== v && (mirrors[v]?.active == true || v in pendingDocks)) { p.result = null; return }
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
                val v = p.thisObject as ViewGroup
                if (layers.isNotEmpty()) {
                    try { (layers[v] ?: layersByContent[v])?.noteTouch(p.args[0] as MotionEvent) } catch (_: Throwable) {}
                }
                if (targets.isEmpty()) return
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
                val sel = t.tabs.indexOfFirst { tabOn(it) }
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
            // Calculator keys keep their own fills (on its white page frosted keys vanish), with the glass rim and sheen.
            v is android.widget.TextView && v.background != null && (v.parent as? View)?.let { idOf(it) } in CALC_PAD_IDS -> Role.ACCENT
            id != null && id in ACCENT_IDS -> Role.ACCENT
            id != null && id in PANEL_IDS -> Role.PANEL
            id != null && id in OVERLAY_IDS -> Role.OVERLAY
            names.any { it == "AppBarLayout" } -> Role.HEADER
            names.any { it == "Toolbar" } && !hasAncestorName(v, "AppBarLayout") &&
                v.context.packageName != CALC_PKG -> Role.HEADER
            names.any { it in BAR_CLASSES } || (id != null && id in BAR_IDS) -> Role.BAR
            // Settings opens SearchActivity through a sibling mask. Dock the whole
            // row so the mask and voice mic stay above the decorative SearchView.
            id == "search_bar_view" && v.context.packageName == "com.android.settings" &&
                v is ViewGroup && (0 until v.childCount).any { idOf(v.getChildAt(it)) == "search_view_mask" } -> Role.FIELD
            names.any { it in FIELD_CLASSES } || (id != null && id in FIELD_IDS) -> Role.FIELD
            names.any { it in BUTTON_CLASSES } || (id != null && id in BUTTON_IDS) -> Role.BUTTON
            v is ImageButton && inToolbar(v) -> Role.BUTTON
            v is android.widget.ImageView && v.isClickable && id != null && id in CALC_TOOLBAR_IDS && inToolbar(v) -> Role.BUTTON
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

    private fun hasAncestorName(v: View, simpleName: String): Boolean {
        var p = v.parent
        var depth = 0
        while (p is View && depth < 8) {
            if (namesOf(p.javaClass).any { it == simpleName }) return true
            p = p.parent; depth++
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
                    layersByContent[content] = it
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

    /** True while any glass motion animation in [layer] (springs, press, liquid tabs, droplet, IME ride) is active. */
    private fun hasActiveGlassAnimation(layer: GlassLayer): Boolean {
        for (i in 0 until layer.childCount) {
            val m = layer.getChildAt(i) as? GlassMirror ?: continue
            if (!m.active) continue
            val host = m.host
            if (liquids[host]?.active == true || presses[host]?.active == true) return true
            docks[host]?.let { d -> if (!d.springs.resting || d.imeAnim) return true }
            targets[host]?.let { t ->
                if (t.droplet?.animating == true) return true
                t.liquid?.let { lt ->
                    if (lt.touching || !lt.value.resting || !lt.press.resting || !lt.scaleX.resting || !lt.scaleY.resting || !lt.offset.resting || lt.light.active) {
                        return true
                    }
                }
            }
        }
        return false
    }

    /**
     * Before every frame of a window: each mirror follows its control (position, size, visibility, alpha, clipping).
     * Touch-triggered animations run at the full screen refresh rate (VSync) with no artificial fps cap. After touch
     * stops, updates continue at screen refresh rate while animations remain active (detected via active glass springs
     * and continuous dirty frames) up to [TOUCH_HOLD_MAX_MS] (5 s), then run one settle frame and drop to 0 fps idle.
     */
    private fun syncLayer(layer: GlassLayer) {
        val dirty = layer.content.isDirty
        val glassOn = on()
        val now = android.os.SystemClock.uptimeMillis()
        val ime = layer.decor.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0
        if (layer.lastImeBottom != ime) {
            if (layer.lastImeBottom >= 0) {
                layer.noteInteraction(now)
                layer.touchUpAt = now
            }
            layer.lastImeBottom = ime
        }
        val glassAnimating = hasActiveGlassAnimation(layer)
        val sinceUp = now - layer.touchUpAt
        val inGrace = layer.touchDown || (now - layer.lastTouchAt) <= TOUCH_GRACE_MS
        val animContinuing = !layer.touchDown && sinceUp <= TOUCH_HOLD_MAX_MS &&
            (glassAnimating || (dirty && (now - layer.lastDirtyAt) <= ANIM_GAP_MS))
        if (animContinuing) layer.lastTouchAt = now
        if (dirty) layer.lastDirtyAt = now
        val interacting = inGrace || animContinuing || glassAnimating
        val settle = !interacting && layer.settlePending && (now - layer.lastTouchAt) > TOUCH_GRACE_MS
        if (settle) layer.settlePending = false
        val initial = layer.firstBackdropPending && layer.decor.width > 0 && layer.decor.height > 0
        if (initial) layer.firstBackdropPending = false
        val liveBackdrop = initial || settle || (dirty && interacting)

        if (glassOn) {
            val prevOpen = bottomsAt[layer]
            if ((liveBackdrop || prevOpen == null) && now - (prevOpen ?: 0L) > UNDER_CHECK_MS) {
                bottomsAt[layer] = now
                openBottoms(layer.content, layer.decor.height, 0)
                if (layer.decor.context.packageName == ZSEARCH_PKG) openZSearchTop(layer.content, layer.decor)
            }
        } else if (unclipped.isNotEmpty() || stretched.isNotEmpty()) restoreBottoms(layer.content)
        layer.backdrop.layoutTo(layer.decor.width + layer.decor.left, layer.decor.height + layer.decor.top)
        if (liveBackdrop || layer.childCount != layer.lastGroupChildCount || now - layer.lastGroupAt > GROUP_IDLE_MS) {
            layer.lastGroupChildCount = layer.childCount
            layer.lastGroupAt = now
            groupButtons(layer)
        }
        if (liveBackdrop) layer.backdrop.markDirty()
        // The bottom edge glass refracts whatever scrolls behind the navigation bar (only while interacting or settling).
        if (liveBackdrop || layer.edgeLens == null) layer.invalidate()
        var anyGeometryChanged = false
        var i = layer.childCount - 1
        while (i >= 0) {
            val m = layer.getChildAt(i) as? GlassMirror
            i--
            m ?: continue
            val host = m.host
            if (mirrors[host] !== m || (host.isAttachedToWindow && host.rootView !== layer.decor)) { layer.removeView(m); continue }
            val st = if (glassOn) style(host).first else null
            val role = targets[host]?.role
            val scaledRole = role == Role.PANEL || role == Role.OVERLAY
            if (scaledRole) cumulativeScale(host, layer.decor, scaleBuf) else { scaleBuf[0] = 1f; scaleBuf[1] = 1f }
            val sx = scaleBuf[0]
            val sy = scaleBuf[1]
            val standaloneToolbar = role == Role.HEADER && namesOf(host.javaClass).any { it == "Toolbar" }
            val show = st != null && st.enabled && host.isAttachedToWindow && host.isShown && host.width > 0 && host.height > 0 &&
                sx > 0.01f && sy > 0.01f &&
                host.getGlobalVisibleRect(visible) &&
                (!standaloneToolbar || (host.width >= layer.decor.width * 0.8f && visible.top <= layer.decor.height * 0.15f))
            if (show != m.active) {
                m.active = show
                anyGeometryChanged = true
                if (!show && role == Role.HEADER) targets[host]?.let { releaseHeader(it) }
                if (!show && role == Role.BAR) targets[host]?.let { releaseBar(it) }
                if (!show && (role == Role.BAR || role == Role.PANEL || role == Role.OVERLAY)) {
                    unlift(liftedBy.remove(host) ?: host)
                    if (role == Role.BAR) barLifts.remove(layer.decor)
                    if (role == Role.PANEL) panelLifts.remove(layer.decor)
                }
                // Nubia's bar backdrop beside a bar is drawn (or not) by the new rule.
                (host.parent as? ViewGroup)?.let { g -> for (k in 0 until g.childCount) g.getChildAt(k).let { if (effects[it] == true) it.invalidate() } }
                // Measured again: the control may have changed colour or shape while hidden.
                m.accent = null
                shadowOff(m, show)
                // Its children's recordings are kept and reused: re-record them all so the parts the mirror leaves
                // out (Nubia's bar effect, inner pills) or puts back are drawn again under the new rules.
                invalidateTree(host)
                if (show) {
                    layer.noteInteraction(now)
                    layer.touchUpAt = now
                    layer.backdrop.markDirty()
                }
            }
            if (role == Role.FIELD) {
                if (st == null || !st.enabled) undock(host)
                else if (docks[host] != null) placeDock(host, layer)
                else if (host.isShown && host.width > 0) dockField(host, layer)
            }
            if (!show) { if (m.visibility != View.GONE) m.visibility = View.GONE; continue }
            if (m.visibility != View.VISIBLE) m.visibility = View.VISIBLE
            when (role) {
                Role.BAR -> liftBar(host, layer)
                Role.PANEL -> liftPanel(host, layer, sy)
                Role.OVERLAY -> liftOverlay(host, layer)
                else -> {}
            }
            host.getLocationInWindow(loc)
            val header = role == Role.HEADER
            // Frame in window px: a header runs from the window's top edge (behind the status bar) to its visible
            // bottom; anything else is the control plus the shadow margin.
            val group = groupOf[host]
            val state = if (group == null) 0 else if (group.members[0] === host) 1 else 2
            val u = group?.union?.takeIf { state == 1 }
            val sw = (host.width * sx).roundToInt()
            val sh = (host.height * sy).roundToInt()
            val x = if (header) 0 else (u?.left ?: loc[0]) - m.margin
            val y = if (header) 0 else (u?.top ?: loc[1]) - m.margin
            val w = if (header) layer.decor.width else (u?.width() ?: sw) + 2 * m.margin
            val h = if (header) visible.bottom else (u?.height() ?: sh) + 2 * m.margin
            m.ox = (loc[0] - x).toFloat()
            m.oy = (loc[1] - y).toFloat()
            m.fw = w
            m.fh = h
            // Own control changes (press, text, icon) and active touch-triggered animations run at the full screen
            // refresh rate (shared WindowBackdrop records content once per frame). Idle screens stay at 0 fps.
            var changed = host.isDirty || m.drawnAt == 0L || liveBackdrop
            if (sx != m.hostScaleX || sy != m.hostScaleY) {
                m.hostScaleX = sx
                m.hostScaleY = sy
                changed = true
                anyGeometryChanged = true
            }
            if (state != m.groupState) { m.groupState = state; changed = true; anyGeometryChanged = true }
            // A grouped button is drawn by its group's first one: its press / icon changes redraw that one.
            if (state == 2 && host.isDirty) group?.members?.get(0)?.let { mirrors[it]?.invalidate() }
            if (m.width != w || m.height != h) {
                m.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                m.layout(0, 0, w, h)
                changed = true
                anyGeometryChanged = true
            }
            if (header) {
                // Only the visible part of a collapsing header is drawn (its collapsed-away title stays hidden).
                val hc = Rect(visible.left - x, visible.top - y, visible.right - x, visible.bottom - y)
                if (hc != m.hostClip) { m.hostClip = hc; changed = true }
            }
            if (header && targets[host]?.let { syncHeader(host, it, liveBackdrop || it.underAt == 0L) } == true) changed = true
            targets[host]?.takeIf { it.role == Role.BAR }?.let { bt ->
                if ((liveBackdrop || bt.underAt == 0L) && now - bt.underAt > UNDER_CHECK_MS) {
                    bt.underAt = now
                    contentUnderBar(host, bt)
                }
            }
            if (x != m.x0 || y != m.y0) {
                m.x0 = x; m.y0 = y
                m.translationX = x.toFloat(); m.translationY = y.toFloat()
                changed = true
                anyGeometryChanged = true
            }
            var a = 1f
            var pv: View? = host
            while (pv != null && pv !== layer.decor) { a *= pv.alpha; pv = pv.parent as? View }
            if (m.alpha != a) m.alpha = a
            // Partly scrolled out of its parent: clip the glass to what is visible of the control.
            // Lifting a panel above its own wrapper (DialpadView) makes getGlobalVisibleRect clip the lifted top band
            // off the glass card; restore the portion attributable to our own upward lift while keeping real horizontal
            // (ViewPager2 swipe) and bottom clipping intact.
            if (role == Role.PANEL) {
                val liftPx = -(lifted[host] ?: 0f)
                if (liftPx > 0f && visible.top > loc[1] && visible.top - loc[1] <= liftPx + 4f) {
                    visible.top = loc[1].coerceAtLeast(0)
                }
            }
            val full = header || u != null || (visible.width() >= sw - 2 && visible.height() >= sh - 2)
            val clip = if (full) null else Rect(
                if (visible.left <= loc[0] + 1) 0 else visible.left - x,
                if (visible.top <= loc[1] + 1) 0 else visible.top - y,
                if (visible.right >= loc[0] + sw - 1) w else visible.right - x,
                if (visible.bottom >= loc[1] + sh - 1) h else visible.bottom - y,
            )
            if (clip != m.clipBounds) m.clipBounds = clip
            if (changed) m.invalidate()
        }
        syncOverlays(layer)
        if (liveBackdrop || anyGeometryChanged || now - layer.lastGroupAt < 50L) alignRows(layer)
    }

    private fun invalidateTree(v: View) {
        v.invalidate()
        if (v is ViewGroup) for (i in 0 until v.childCount) invalidateTree(v.getChildAt(i))
    }

    /** The control's own elevation shadow (drawn from its outline even when it draws nothing) is hidden under glass. */
    private fun shadowOff(m: GlassMirror, off: Boolean) {
        if (targets[m.host]?.role == Role.OVERLAY) return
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
        if (!m.active || host in pendingDocks) return
        m.drawnAt = android.os.SystemClock.uptimeMillis()
        val dp = host.resources.displayMetrics.density
        val (st, night) = style(host)
        when (t.role) {
            Role.HEADER -> { paintHeader(m, host, t, c, dp, st, night); return }
            Role.PANEL -> { paintPanel(m, host, t, c, dp, st, night); return }
            Role.OVERLAY -> { drawHost(m, host, t, c); return }
            else -> Unit
        }
        if (!shapeOf(host, t, dp)) return
        val group = groupOf[host]
        // A grouped button is drawn inside its group's capsule by the group's first button.
        if (group != null && group.members[0] !== host) return
        if (group != null) {
            host.getLocationInWindow(loc)
            val ra = rowAlign[host]
            val bh = ra?.height ?: (BUTTON_DIAM_DP * dp)
            val rr = bh / 2f
            val cy = (ra?.centerY ?: group.union.exactCenterY()) - loc[1]
            val left = min((group.union.left - loc[0]).toFloat() + dp, group.firstCx - rr - loc[0])
            val right = max((group.union.right - loc[0]).toFloat() - dp, group.lastCx + rr - loc[0])
            t.rect.set(left, cy - rr, right, cy + rr)
            t.radii.fill(rr); t.r4.fill(rr)
        }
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
        }
        docks[host]?.takeIf { !it.springs.resting }?.let { d ->
            c.scale(d.sx.value, d.sy.value, mirrorRect.centerX(), mirrorRect.centerY())
        }
        if (lt == null && lp != null && group == null) {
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
        if (group != null) drawGroupLights(m, group, c, dp, night)
        else if (lp != null) drawLight(c, mirrorRect, t.radii, lp.light, lp.touchX + m.ox, lp.touchY + m.oy, night)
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
            if (group != null) drawGroupHosts(m, group, t, c) else drawHost(m, host, t, c)
        }
        c.restoreToCount(outer)
    }

    /** Toolbar buttons that touch (their circles drawn side by side), drawn as one capsule; [union] in window px. */
    private class Group(val members: List<View>, val union: Rect, val firstCx: Float, val lastCx: Float)
    private val groupOf = WeakHashMap<View, Group>()
    private val groupRects = HashMap<View, Rect>()
    /** Same-row height & vertical-centre alignment (window px) for buttons, pills, fields, and bars sharing a row. */
    private class RowAlign(val height: Float, val centerY: Float)
    private val rowAlign = WeakHashMap<View, RowAlign>()
    private class RowItem(val host: View, val role: Role, val left: Float, val right: Float, val cy: Float)

    /**
     * iOS 26 groups neighbouring toolbar buttons in one glass capsule. Neutral round toolbar buttons of the same row
     * with less than [GROUP_GAP_DP] between them form a group (their circles would otherwise touch).
     */
    private fun groupButtons(layer: GlassLayer) {
        val hosts = ArrayList<View>(4)
        for (i in 0 until layer.childCount) {
            val m = layer.getChildAt(i) as? GlassMirror ?: continue
            val h = m.host
            groupOf.remove(h)
            if (!m.active || targets[h]?.role != Role.BUTTON || !h.isShown || h.width <= 0 || h.height <= 0) continue
            if ((m.accent ?: 0) != 0 || h.width.toFloat() / h.height > 1.35f || h.height.toFloat() / h.width > 1.35f) continue
            if (!inToolbar(h) || discOf(h) != null) continue
            hosts.add(h)
        }
        if (hosts.size < 2) return
        val dp = layer.resources.displayMetrics.density
        groupRects.clear()
        for (h in hosts) { h.getLocationInWindow(loc); groupRects[h] = Rect(loc[0], loc[1], loc[0] + h.width, loc[1] + h.height) }
        hosts.sortBy { groupRects[it]!!.left }
        var run = ArrayList<View>(4).also { it.add(hosts[0]) }
        fun close() {
            if (run.size < 2) return
            val u = Rect(groupRects[run[0]]!!)
            for (h in run) u.union(groupRects[h]!!)
            val firstCx = groupRects[run.first()]!!.exactCenterX()
            val lastCx = groupRects[run.last()]!!.exactCenterX()
            val g = Group(run, u, firstCx, lastCx)
            for (h in run) groupOf[h] = g
        }
        for (k in 1 until hosts.size) {
            val a = groupRects[run.last()]!!
            val b = groupRects[hosts[k]]!!
            val gap = b.left - a.right
            val sameRow = abs(a.centerY() - b.centerY()) <= 2 * dp && abs(a.height() - b.height()) <= 4 * dp
            if (sameRow && gap > -2 * dp && gap < GROUP_GAP_DP * dp) run.add(hosts[k])
            else { close(); run = ArrayList<View>(4).also { it.add(hosts[k]) } }
        }
        close()
    }

    /**
     * Unifies height and vertical centre for controls sitting side-by-side in the same horizontal row:
     * circle buttons, grouped button pills, search fields, and bars sharing a row all match the unified circle
     * diameter ([BUTTON_DIAM_DP]) and align to the same vertical centre.
     */
    private fun alignRows(layer: GlassLayer) {
        val dp = layer.resources.displayMetrics.density
        val diam = BUTTON_DIAM_DP * dp
        val items = ArrayList<RowItem>(8)
        for (i in 0 until layer.childCount) {
            val m = layer.getChildAt(i) as? GlassMirror ?: continue
            val h = m.host
            rowAlign.remove(h)
            if (!m.active || h in pendingDocks || !h.isShown || h.width <= 0 || h.height <= 0) continue
            val role = targets[h]?.role ?: continue
            if (role != Role.BUTTON && role != Role.FIELD && role != Role.BAR) continue
            val g = groupOf[h]
            if (g != null && g.members[0] !== h) continue
            if (g != null) {
                items.add(RowItem(h, Role.BUTTON, g.union.left.toFloat(), g.union.right.toFloat(), g.union.exactCenterY()))
                continue
            }
            h.getLocationInWindow(loc)
            if (role == Role.BUTTON) {
                val disc = discOf(h)
                if (disc != null) {
                    posIn(h, disc, tabPos)
                    val cx = loc[0] + tabPos[0] + disc.width / 2f
                    val cy = loc[1] + tabPos[1] + disc.height / 2f
                    items.add(RowItem(h, role, cx - diam / 2f, cx + diam / 2f, cy))
                } else {
                    val cx = loc[0] + h.width / 2f
                    val cy = loc[1] + h.height / 2f
                    val hw = if (h.width.toFloat() / h.height < 1.35f && h.height.toFloat() / h.width < 1.35f) diam / 2f else h.width / 2f
                    items.add(RowItem(h, role, cx - hw, cx + hw, cy))
                }
            } else {
                items.add(RowItem(h, role, loc[0].toFloat(), (loc[0] + h.width).toFloat(), loc[1] + h.height / 2f))
            }
        }
        val tol = ROW_ALIGN_TOL_DP * dp
        val overlapTol = 8 * dp
        val visited = BooleanArray(items.size)
        for (i in items.indices) {
            if (visited[i]) continue
            val cluster = ArrayList<RowItem>(4)
            val queue = ArrayDeque<Int>()
            visited[i] = true
            queue.add(i)
            while (queue.isNotEmpty()) {
                val cur = items[queue.removeFirst()]
                cluster.add(cur)
                for (j in items.indices) {
                    if (visited[j]) continue
                    val other = items[j]
                    val sameY = abs(cur.cy - other.cy) <= tol
                    val sideBySide = cur.right <= other.left + overlapTol || other.right <= cur.left + overlapTol
                    if (sameY && sideBySide) {
                        visited[j] = true
                        queue.add(j)
                    }
                }
            }
            if (cluster.size < 2) continue
            // Anchor vertical centre to a bar if present, else average of buttons (or all items).
            val bar = cluster.firstOrNull { it.role == Role.BAR }
            val buttons = cluster.filter { it.role == Role.BUTTON }
            val rowCy = when {
                bar != null -> bar.cy
                buttons.isNotEmpty() -> buttons.sumOf { it.cy.toDouble() }.toFloat() / buttons.size
                else -> cluster.sumOf { it.cy.toDouble() }.toFloat() / cluster.size
            }
            val align = RowAlign(diam, rowCy)
            for (it in cluster) rowAlign[it.host] = align
        }
        for (i in 0 until layer.childCount) {
            val m = layer.getChildAt(i) as? GlassMirror ?: continue
            val ra = rowAlign[m.host]
            val sig = if (ra == null) 0L else (ra.height.roundToInt().toLong() shl 32) or (ra.centerY.roundToInt().toLong() and 0xffffffffL)
            if (sig != m.rowSig) {
                m.rowSig = sig
                if (m.active) m.invalidate()
            }
        }
    }

    /** A pressed button of a group lights its own part of the capsule (the capsule does not swell). */
    private fun drawGroupLights(m: GlassMirror, g: Group, c: Canvas, dp: Float, night: Boolean) {
        val fx = g.union.left - m.margin
        val fy = g.union.top - m.margin
        val bh = rowAlign[g.members[0]]?.height ?: (BUTTON_DIAM_DP * dp)
        val r = bh / 2f
        val cy = (rowAlign[g.members[0]]?.centerY ?: g.union.exactCenterY()) - fy
        for (h in g.members) {
            val lp = liquids[h]?.takeIf { it.active } ?: continue
            h.getLocationInWindow(loc)
            val ox = (loc[0] - fx).toFloat()
            val oy = (loc[1] - fy).toFloat()
            val cx = ox + h.width / 2f
            groupLightRect.set(cx - r, cy - r, cx + r, cy + r)
            groupLightRadii.fill(r)
            drawLight(c, groupLightRect, groupLightRadii, lp.light, lp.touchX + ox, lp.touchY + oy, night)
        }
    }
    private val groupLightRect = RectF()
    private val groupLightRadii = FloatArray(8)

    /** Every button of a group at its own place in the group's mirror, aligned with the group's vertical centre. */
    private fun drawGroupHosts(m: GlassMirror, g: Group, t: Target, c: Canvas) {
        val fx = g.union.left - m.margin
        val fy = g.union.top - m.margin
        val groupCy = t.rect.centerY() + m.oy
        for (h in g.members) {
            h.getLocationInWindow(loc)
            val naturalCy = (loc[1] - fy) + h.height / 2f
            val dy = groupCy - naturalCy
            val save = c.save()
            c.translate((loc[0] - fx - h.scrollX).toFloat(), (loc[1] - fy - h.scrollY).toFloat() + dy)
            drawingHost = h
            drawingRole = Role.BUTTON
            try { h.draw(c) } finally { drawingHost = null; drawingRole = null; c.restoreToCount(save) }
        }
    }

    /** The control itself, at its place in the mirror, clipped to its visible part. */
    private fun drawHost(m: GlassMirror, host: View, t: Target, c: Canvas) {
        val save = c.save()
        m.hostClip?.let { c.clipRect(it) }
        val dy = if (rowAlign[host] != null && (t.role == Role.BUTTON || t.role == Role.FIELD || t.role == Role.BAR)) {
            val naturalCy = discOf(host)?.let { d -> posIn(host, d, tabPos); tabPos[1] + d.height / 2f } ?: (host.height / 2f)
            t.rect.centerY() - naturalCy
        } else 0f
        val sx = m.hostScaleX
        val sy = m.hostScaleY
        c.translate(m.ox - host.scrollX * sx, m.oy - host.scrollY * sy + dy)
        if (sx != 1f || sy != 1f) c.scale(sx, sy)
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
                          dp: Float, st: GlassStyle, night: Boolean, hold: Float = 0.45f, tintAlpha: Int = EDGE_TINT_ALPHA) {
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
            intArrayOf((if (drawn) tintAlpha else 0xF0) shl 24 or rgb, ((tintAlpha / 3).coerceIn(0, 0x40) shl 24) or rgb, rgb),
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
    private fun syncHeader(host: View, t: Target, checkUnder: Boolean): Boolean {
        val parent = host.parent as? ViewGroup ?: return false
        val standaloneToolbar = namesOf(host.javaClass).any { it == "Toolbar" }
        val titles = t.titles?.takeIf { it.isNotEmpty() } ?: ArrayList<View>().also { list ->
            for (i in 0 until parent.childCount) parent.getChildAt(i).let { if (idOf(it) in TITLE_IDS) list.add(it) }
            if (list.isEmpty() && standaloneToolbar && host is ViewGroup) {
                for (i in 0 until host.childCount) {
                    val ch = host.getChildAt(i)
                    if (ch is android.widget.TextView && ch !is android.widget.Button && targets[ch] == null && !ch.text.isNullOrEmpty()) {
                        list.add(ch)
                    }
                }
            }
            if (list.isNotEmpty() || !standaloneToolbar) t.titles = list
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
            val bar = (if (standaloneToolbar) host else findById(host, TOOLBAR_ID, 0)) as? ViewGroup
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
        if (checkUnder) {
            val now = android.os.SystemClock.uptimeMillis()
            if (now - t.underAt > UNDER_CHECK_MS) { t.underAt = now; scrollUnder(host, t, parent) }
        }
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
        val standaloneToolbar = namesOf(host.javaClass).any { it == "Toolbar" }
        val bar = t.toolbar ?: (if (standaloneToolbar) host else findById(host, TOOLBAR_ID, 0))?.also { t.toolbar = it } ?: return
        val band = bar.height
        if (band <= 0) return
        var c = t.under?.get()
        if (c == null) {
            for (i in 0 until parent.childCount) {
                val ch = parent.getChildAt(i)
                if (ch === host || ch.visibility != View.VISIBLE || idOf(ch) in TITLE_IDS) continue
                if (ch.layoutParams !is ViewGroup.MarginLayoutParams || ch.height < parent.height / 3) continue
                if (abs(ch.top - host.bottom) > 2) continue
                // Only content that starts with a list: fixed rows at its top (Settings' WLAN switch bar) would land
                // under the toolbar's buttons with no room above them. A standalone Toolbar's ViewPager (Clock) may
                // offset its list pages below a top dial while still scrolling them up to the toolbar.
                val pagerOk = standaloneToolbar &&
                    namesOf(ch.javaClass).any { it == "ViewPager" || it == "ViewPager2" } &&
                    hasScroller(ch, 0, UNDER_DEPTH)
                if (!pagerOk && !hasScrollerAtTop(ch, 0, UNDER_DEPTH)) return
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
        } else {
            val pagerOk = standaloneToolbar &&
                namesOf(c.javaClass).any { it == "ViewPager" || it == "ViewPager2" } &&
                hasScroller(c, 0, UNDER_DEPTH)
            if (!pagerOk && !hasScrollerAtTop(c, 0, UNDER_DEPTH)) {
                // Fixed rows appeared at its top since: it goes back below the header.
                releaseUnder(t)
                return
            }
        }
        val cg = c as? ViewGroup ?: return
        if (standaloneToolbar && namesOf(cg.javaClass).any { it == "ViewPager" || it == "ViewPager2" } && !hasScrollerAtTop(cg, 0, UNDER_DEPTH)) {
            if (padded[cg] == null) {
                padded[cg] = cg.paddingTop
                roomOf[cg] = band
                cg.setPadding(cg.paddingLeft, cg.paddingTop + band, cg.paddingRight, cg.paddingBottom)
                cg.clipToPadding = false
                cg.clipChildren = false
            }
            return
        }
        padScrollers(cg, cg, band, 0, 0)
    }

    /** [v]'s top inside [root] (layout positions: no transforms or scrolling), or null when [v] is not inside it. */
    private fun topIn(v: View, root: View): Int? {
        var y = 0
        var cur: View = v
        while (cur !== root) {
            y += cur.top
            cur = cur.parent as? View ?: return null
        }
        return y
    }

    /**
     * Gives every vertical scroller that starts at the top of [g] (descendants at offset [y]) room at its top so its
     * first row rests [band] px below the top of [root] (the container reaching up under the header): the band, plus
     * however far the app or we raised the scroller above [root]'s top (Settings' `main_content` sits 133 px up).
     */
    private fun padScrollers(root: ViewGroup, g: ViewGroup, band: Int, y: Int, depth: Int) {
        if (depth > 7) return
        val pager = "ViewPager2" in namesOf(g.javaClass) || "ViewPager" in namesOf(g.javaClass)
        for (i in 0 until g.childCount) {
            val ch = g.getChildAt(i)
            if (ch.visibility == View.GONE) continue
            // Raised earlier: its rows rest below the header, the band's room.
            if (raised.containsKey(ch)) { padScrollers(root, ch as ViewGroup, band, 0, depth + 1); continue }
            val cy = y + ch.top
            if (cy > 2) {
                // A list starting below something else inside the band (a search field): it reaches up to the page top,
                // its rows rest below the header, and touches above them go to what it now covers.
                if (!pager && cy <= band && ch is ViewGroup && ch.height > g.height / 3 && hasScrollerAtTop(ch, 0)) {
                    val lp = ch.layoutParams as? ViewGroup.MarginLayoutParams ?: continue
                    raised[ch] = lp.topMargin
                    lp.topMargin -= cy
                    ch.layoutParams = lp
                    overlaid[ch] = cy
                    // Its rows rest below the header (the field above it has moved to the bottom pill): the whole
                    // band, not only its own offset (Settings' list rested under its title with just 22 px).
                    padScrollers(root, ch, band, 0, depth + 1)
                }
                continue
            }
            val names = namesOf(ch.javaClass)
            val scroller = !pager && ch is ViewGroup && ch !is android.widget.HorizontalScrollView &&
                names.any { it == "RecyclerView" || it == "AbsListView" || it == "ScrollView" || it == "NestedScrollView" }
            if (scroller) {
                // Measured each check: the app may move the list after we padded it.
                val room = (band - (topIn(ch, root) ?: 0)).coerceIn(0, band * 3)
                val was = roomOf[ch]
                if (padded[ch] == null || was == null || abs(room - was) > 2) {
                    if (padded[ch] == null) padded[ch] = ch.paddingTop
                    val grow = room - (was ?: 0)
                    roomOf[ch] = room
                    ch.setPadding(ch.paddingLeft, padded[ch]!! + room, ch.paddingRight, ch.paddingBottom)
                    (ch as ViewGroup).clipToPadding = false
                    // A RecyclerView keeps its first row where it was across a padding change: it scrolls back
                    // down so rows rest below the new room (the list clamps it at its top). After the layout that
                    // applies the padding: before it, the scroll is lost (Settings opened under its title).
                    if (grow != 0 && "RecyclerView" in names) ch.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
                        override fun onGlobalLayout() {
                            if (ch.viewTreeObserver.isAlive) ch.viewTreeObserver.removeOnGlobalLayoutListener(this)
                            guard("app glass list room") { ch.scrollBy(0, -grow) }
                        }
                    })
                }
            } else if (ch is ViewGroup) padScrollers(root, ch, band, cy, depth + 1)
        }
    }

    /** True when [v] has no visible content or chrome (e.g. a collapsed search wrapper or a blank spacer View). */
    private fun isEmptySpacer(v: View): Boolean {
        if (v.visibility != View.VISIBLE || v.height <= 0 || v.width <= 0) return true
        if (v is ViewGroup) {
            val bg = v.background
            if (bg != null && bg.opacity != android.graphics.PixelFormat.TRANSPARENT) return false
            for (i in 0 until v.childCount) if (!isEmptySpacer(v.getChildAt(i))) return false
            return true
        }
        if (v.isClickable || v is android.widget.TextView || v is android.widget.ImageView ||
            v is android.widget.ProgressBar || v is android.widget.CompoundButton) return false
        val bg = v.background
        return bg == null || bg.opacity == android.graphics.PixelFormat.TRANSPARENT
    }

    private fun hasScroller(v: View, depth: Int, maxDepth: Int = 6): Boolean {
        if (v.visibility == View.GONE || depth > maxDepth) return false
        if (v !is ViewGroup || v is android.widget.HorizontalScrollView) return false
        if (namesOf(v.javaClass).any { it == "RecyclerView" || it == "AbsListView" || it == "ScrollView" || it == "NestedScrollView" }) return true
        for (i in 0 until v.childCount) if (hasScroller(v.getChildAt(i), depth + 1, maxDepth)) return true
        return false
    }

    private fun hasScrollerAtTop(v: View, depth: Int, maxDepth: Int = 4): Boolean {
        if (v.visibility == View.GONE || depth > maxDepth) return false
        if (v !is ViewGroup || v is android.widget.HorizontalScrollView) return false
        if (namesOf(v.javaClass).any { it == "RecyclerView" || it == "AbsListView" || it == "ScrollView" || it == "NestedScrollView" }) return true
        val spacerMax = (48 * v.resources.displayMetrics.density).toInt()
        for (i in 0 until v.childCount) {
            val ch = v.getChildAt(i)
            if (ch.visibility == View.GONE) continue
            if (ch.top <= 2) {
                if (hasScrollerAtTop(ch, depth + 1, maxDepth)) return true
            } else if (ch.top <= spacerMax) {
                // Allow a scroller right beneath blank spacers (e.g. Settings homepage's 22 px #search_bottom after
                // docking its search bar), while still rejecting real fixed headers like WLAN's switch bar.
                var onlySpacersAbove = true
                for (j in 0 until v.childCount) {
                    val sib = v.getChildAt(j)
                    if (sib === ch || sib.visibility == View.GONE) continue
                    if (sib.top < ch.top && !isEmptySpacer(sib)) { onlySpacersAbove = false; break }
                }
                if (onlySpacersAbove && hasScrollerAtTop(ch, depth + 1, maxDepth)) return true
            }
        }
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

    // ---- Bottom search (iOS 26) ----

    /**
     * A search field across the top of a window moves to the bottom (user request): the real view is re-parented into
     * a frame at the bottom of the content, so it keeps its touches, focus and keyboard; the place it left closes up.
     * Fields inside list rows stay (a list recycles its rows); a ViewPager2 page is fine.
     */
    private fun dockField(host: View, layer: GlassLayer) {
        val root = layer.decor
        val parent = host.parent as? ViewGroup ?: return
        val content = layer.content as? android.widget.FrameLayout ?: return
        if (host.width < root.width / 2 || sysProp("debug.nebula.nodock") == "1") return
        host.getLocationInWindow(loc)
        if (loc[1] > root.height * 0.3f) return
        var p: View? = parent
        while (p != null && p !== content) {
            val n = namesOf(p.javaClass)
            val pager = (p.parent as? View)?.let { pp -> namesOf(pp.javaClass).any { it == "ViewPager2" } } == true
            if (!pager && n.any { it == "RecyclerView" || it == "AbsListView" }) return
            p = p.parent as? View
        }
        if (!pendingDocks.add(host)) return
        host.post {
            pendingDocks.remove(host)
            host.invalidate()
            guard("app glass dock") {
                if (docks[host] != null || host.parent !== parent || !host.isAttachedToWindow) return@guard
                val dp = host.resources.displayMetrics.density
                parent.getLocationInWindow(loc)
                val px = loc[0]
                val index = parent.indexOfChild(host)
                val lp = host.layoutParams
                val h = host.height
                // Moving a view drops its focus: the field being typed into keeps it (and the keyboard).
                val focused = host.findFocus()
                parent.removeViewInLayout(host)
                parent.requestLayout()
                val frame = android.widget.FrameLayout(host.context).apply {
                    clipChildren = false
                    clipToPadding = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                }
                frame.addView(host, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h, Gravity.CENTER_VERTICAL).apply {
                    leftMargin = (DOCK_SIDE_DP * dp).toInt(); rightMargin = leftMargin
                })
                content.addView(frame, android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
                val dk = Dock(parent, index, lp, frame, px, h, parent.height)
                docks[host] = dk
                storageRing(dk, content, h, dp)
                // Every move of the frame (keyboard, bar) starts from where it was drawn and springs to its new place.
                frame.addOnLayoutChangeListener { f, _, top, _, bottom, _, oldTop, _, oldBottom ->
                    guard("app glass dock move") {
                        if (GlassMotion.reduced() || dk.imeAnim || f.visibility != View.VISIBLE) return@guard
                        // The keyboard's own animation already carried it there.
                        if (android.os.SystemClock.uptimeMillis() - dk.imeEndAt < 300) return@guard
                        var from = oldTop
                        if (oldBottom == 0) {
                            // A new search field (Messages' search mode) rises from where the window's last pill rested.
                            val last = lastDockCy[f.rootView] ?: return@guard
                            if (!dk.imeOpen) return@guard
                            f.getLocationInWindow(loc)
                            from = top + (last - (loc[1] - f.translationY + (bottom - top) / 2f)).toInt()
                            dk.sx.snap(0.9f); dk.sy.snap(1.14f); dk.sx.target = 1f; dk.sy.target = 1f
                        }
                        if (from == top) return@guard
                        dk.y.snap(dk.y.value + (from - top))
                        dk.y.target = 0f
                        f.translationY = dk.y.value
                        dk.springs.kick()
                    }
                }
                frame.setWindowInsetsAnimationCallback(imeRide(dk))
                // Its buttons (AI, camera, settings) keep clear of the pill's round ends.
                dk.padL = host.paddingLeft; dk.padR = host.paddingRight
                val inset = (DOCK_INSET_DP * dp).toInt()
                host.setPadding(dk.padL + inset, host.paddingTop, dk.padR + inset, host.paddingBottom)
                if (focused != null) {
                    focused.requestFocus()
                    if (focused.onCheckIsTextEditor()) {
                        focused.post {
                            guard("app glass dock ime") {
                                if (focused.hasFocus() && focused.isShown) {
                                    val imm = focused.context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                                    imm?.showSoftInput(focused, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                                }
                            }
                        }
                    }
                }
                // Its children keep what they last recorded in the page (the field's grey plate, drawn before the
                // mirror took over): re-record them all inside the mirror, where those plates give way to the glass.
                invalidateTree(host)
                // The list that had been raised under the field goes back; it is laid out again without the field.
                unraise(parent)
                // Re-check any header in this window right away so a list uncovered by docking scrolls under it.
                for (k in 0 until layer.childCount) {
                    val hm = layer.getChildAt(k) as? GlassMirror ?: continue
                    targets[hm.host]?.takeIf { it.role == Role.HEADER }?.let { it.underAt = 0L }
                }
                placeDock(host, layer)
            }
        }
    }

    /**
     * Where a docked field sits: beside a round button in the bottom-right corner, centred on it (Messages' +), else
     * above a bottom tab bar or the navigation bar; above the keyboard while it is open. It follows its page sideways
     * and shows only while that page is on screen.
     */
    private fun placeDock(host: View, layer: GlassLayer) {
        val d = docks[host] ?: return
        if (!d.parent.isAttachedToWindow) { undock(host); return }
        val root = layer.decor
        val dp = host.resources.displayMetrics.density
        // Its old place may be empty now (zero height): only whether it is visible inside content counts (ignoring
        // window-stop visibility so the frame stays VISIBLE when the activity resumes and auto-focuses an EditText);
        // a page sliding away takes the field with it through translationX below.
        val vis = if (visibleInContent(d.parent, layer.content)) View.VISIBLE else View.INVISIBLE
        // A wrap-content parent can grow once the field has left (Settings' search box filled the screen and pushed
        // the list out): it is held at what is left of it, nothing when only small bits remain (a mic). Never clamp a
        // full-page / MATCH_PARENT / scrollable parent (Messages' list container grows when scrollUnder lifts it, and
        // clamping it chopped 265 px off the bottom behind the docked search bar).
        if (d.parentLpH == null && d.parentH0 <= root.height / 3 && d.parent.height > d.parentH0 + 2) {
            val plp = d.parent.layoutParams
            if (plp != null && plp.height != ViewGroup.LayoutParams.MATCH_PARENT && !hasScroller(d.parent, 0)) {
                var keep = false
                for (i in 0 until d.parent.childCount) d.parent.getChildAt(i).let { if (it.visibility == View.VISIBLE && it.width > root.width / 4) keep = true }
                d.parentLpH = plp.height
                plp.height = if (keep) max(0, d.parentH0 - d.h0) else 0
                d.parent.layoutParams = plp
            }
        }
        if (d.frame.visibility != vis) d.frame.visibility = vis
        d.parent.getLocationInWindow(loc)
        val tx = (loc[0] - d.parentX).toFloat()
        if (d.frame.translationX != tx) d.frame.translationX = tx
        var h = d.h0
        val insets = root.rootWindowInsets
        val ime = insets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0
        val nav = insets?.getInsets(android.view.WindowInsets.Type.navigationBars())?.bottom ?: 0
        layer.content.getLocationInWindow(loc)
        val contentBottom = loc[1] + layer.content.height
        // Window y of the field's centre.
        var cy: Float
        var right = (DOCK_SIDE_DP * dp).toInt()
        d.accessory?.let { a ->
            // Our round button sits at the pill's right end, as tall as the pill; the pill stops a gap before it.
            val alp = a.layoutParams as? android.widget.FrameLayout.LayoutParams
            if (alp != null && (alp.width != h || alp.height != h)) { alp.width = h; alp.height = h; a.layoutParams = alp }
            right += h + (DOCK_GAP_DP * dp).toInt()
        }
        if ((ime > nav) != d.imeOpen) {
            d.imeOpen = ime > nav
            // iOS: the pill stretches as it rises with the keyboard (and squashes as it settles back down).
            if (!GlassMotion.reduced() && d.frame.visibility == View.VISIBLE) {
                if (d.imeOpen) { d.sx.snap(0.9f); d.sy.snap(1.14f) } else { d.sx.snap(1.04f); d.sy.snap(0.92f) }
                d.sx.target = 1f; d.sy.target = 1f
                d.springs.kick()
            }
        }
        if (ime > nav) {
            cy = root.height - ime - DOCK_GAP_DP * dp - h / 2f
        } else {
            var floor = (root.height - nav - DOCK_GAP_DP * dp).toFloat()
            barLifts[root]?.let { b -> floor = min(floor, b[0] - b[1] + (root.height - b[0]).let { bh -> (bh - BAR_HEIGHT_DP * dp) / 2f } - DOCK_GAP_DP * dp) }
            // Fixed content in the pill's way (not in a list: Files' storage line above its tab bar): rest above it.
            val now = android.os.SystemClock.uptimeMillis()
            if (now - d.obstacleAt > UNDER_CHECK_MS) {
                d.obstacleAt = now
                host.getLocationInWindow(loc)
                d.obstacle = dockObstacle(layer.content, d.frame, loc[0], root.width - (DOCK_SIDE_DP * dp).toInt(),
                    floor - h - DOCK_GAP_DP * dp, floor + DOCK_GAP_DP * dp, 0)
            }
            if (d.obstacle != Float.MAX_VALUE) floor = min(floor, d.obstacle - DOCK_GAP_DP * dp)
            cy = floor - h / 2f
            findFab(layer.content as ViewGroup, root, d.frame)?.let { f ->
                f.getLocationInWindow(loc)
                val disc = discOf(f)
                val fl = loc[0] + (disc?.left ?: 0)
                val ft = loc[1] + (disc?.top ?: 0)
                val fh = disc?.height ?: f.height
                val fc = ft + fh / 2f
                // As tall as the button beside it (iOS pairs a search pill with a round button of its height).
                if (fh in h..(h * 3 / 2)) h = fh
                // Where the button rests without our lift.
                val base = fc - (lifted[f] ?: 0f)
                if (base + fh / 2f <= floor + DOCK_GAP_DP * dp) {
                    cy = base
                    if (lifted[f] != null) { unlift(f); d.fab = null }
                } else {
                    // The button sits down by a lifted tab bar: field above the bar, button moved up beside it.
                    cy = floor - h / 2f
                    if (liftTo(f, base - cy)) d.fab = java.lang.ref.WeakReference(f)
                }
                right = root.width - fl + (DOCK_GAP_DP * dp).toInt()
            }
        }
        d.gap = DOCK_GAP_DP * dp
        if (ime <= nav) { d.closedCy = cy; lastDockCy[root] = cy }
        val bottom = (contentBottom - (cy + h / 2f)).roundToInt().coerceAtLeast(0)
        val flp = d.frame.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val hlp = host.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        if (flp.bottomMargin != bottom || hlp.rightMargin != right || hlp.height != h) {
            flp.bottomMargin = bottom
            hlp.rightMargin = right
            hlp.height = h
            d.frame.layoutParams = flp
            host.layoutParams = hlp
        }
    }

    /** True while [v] and every ancestor up to [content] is [View.VISIBLE] (ignores window stop/background visibility). */
    private fun visibleInContent(v: View, content: View): Boolean {
        var cur: View? = v
        while (cur != null && cur !== content) {
            if (cur.visibility != View.VISIBLE) return false
            cur = cur.parent as? View
        }
        return cur === content
    }

    private val obstacleRect = Rect()

    /**
     * Files: its storage line (`storage_detail_layout`: used / total and "details", right above the tab bar, where the
     * docked pill goes) becomes a round glass ring button beside the pill; the line is hidden while docked.
     */
    private fun storageRing(d: Dock, content: ViewGroup, h: Int, dp: Float) {
        val ctx = content.context
        if (ctx.packageName != FILES_PKG) return
        fun find(name: String): View? = ctx.resources.getIdentifier(name, "id", ctx.packageName).takeIf { it != 0 }?.let { content.findViewById(it) }
        val strip = find("storage_detail_layout") ?: return
        val bar = find("storage_progress_bar") as? android.widget.ProgressBar ?: return
        // What the "details" text does when tapped: it, or the nearest clickable view above it in the line.
        var target: View? = find("storage_analysis")
        while (target != null && target !== strip && !target.isClickable) target = target.parent as? View
        val click = target?.takeIf { it.isClickable } ?: strip
        val ring = StorageRing(ctx, bar, click, find("storage_info") as? android.widget.TextView)
        d.frame.addView(ring, android.widget.FrameLayout.LayoutParams(h, h, Gravity.END or Gravity.CENTER_VERTICAL).apply {
            rightMargin = (DOCK_SIDE_DP * dp).toInt()
        })
        strip.visibility = View.GONE
        d.replaced = strip
        d.accessory = ring
        track(ring, Role.BUTTON)
        Log.i(TAG, "app glass: storage ring beside the search pill (click ${idOf(click)})")
    }

    /**
     * The highest top (window px) of fixed content (text, progress, images; not in a scrolling list, not glass, not the
     * docked pill [frame]) shown across [x0]..[x1] between [y0] and [y1]; MAX_VALUE when none.
     */
    private fun dockObstacle(v: View, frame: View, x0: Int, x1: Int, y0: Float, y1: Float, depth: Int): Float {
        if (depth > 16 || v.visibility != View.VISIBLE || v.alpha <= 0.01f || v === frame || v is GlassLayer || v is GlassMirror) return Float.MAX_VALUE
        if (targets[v] != null) return Float.MAX_VALUE
        if (v is ViewGroup) {
            if (namesOf(v.javaClass).any { it == "RecyclerView" || it == "AbsListView" || it == "ScrollView" || it == "NestedScrollView" }) return Float.MAX_VALUE
            var best = Float.MAX_VALUE
            for (i in 0 until v.childCount) best = min(best, dockObstacle(v.getChildAt(i), frame, x0, x1, y0, y1, depth + 1))
            return best
        }
        val content = when (v) {
            is android.widget.TextView -> !v.text.isNullOrEmpty()
            is android.widget.ProgressBar -> true
            is android.widget.ImageView -> v.drawable != null
            else -> false
        }
        if (!content || v.width <= 0 || v.height <= 0 || !v.getGlobalVisibleRect(obstacleRect)) return Float.MAX_VALUE
        val r = obstacleRect
        if (r.right <= x0 || r.left >= x1 || r.bottom <= y0 || r.top >= y1) return Float.MAX_VALUE
        return r.top.toFloat()
    }

    /**
     * The keyboard reports its final height before it slides in: the pill follows the keyboard's own animation
     * instead, frame by frame, from where it rests with the keyboard closed (iOS: the field rides on the keyboard).
     */
    private fun imeRide(d: Dock) = object : android.view.WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
        private val ime = android.view.WindowInsets.Type.ime()
        override fun onPrepare(a: android.view.WindowInsetsAnimation) {
            if (a.typeMask and ime != 0) { d.imeAnim = true; d.y.snap(0f) }
        }
        override fun onProgress(insets: android.view.WindowInsets, running: MutableList<android.view.WindowInsetsAnimation>): android.view.WindowInsets {
            guard("app glass ime ride") {
                if (!d.imeAnim || running.none { it.typeMask and ime != 0 }) return@guard
                val f = d.frame
                val root = f.rootView
                val host = f.getChildAt(0) ?: return@guard
                if (d.closedCy.isNaN() || f.visibility != View.VISIBLE) return@guard
                val now = insets.getInsets(ime).bottom
                val want = min(d.closedCy, root.height - now - d.gap - host.height / 2f)
                f.getLocationInWindow(loc)
                val laidCy = loc[1] - f.translationY + f.height / 2f
                f.translationY = want - laidCy
            }
            return insets
        }
        override fun onEnd(a: android.view.WindowInsetsAnimation) {
            if (a.typeMask and ime == 0) return
            d.imeAnim = false
            d.imeEndAt = android.os.SystemClock.uptimeMillis()
            d.frame.translationY = 0f
        }
    }

    /** A round button in the window's bottom-right corner (a floating +), or null. */
    private fun findFab(g: ViewGroup, root: View, skip: View): View? {
        val dp = root.resources.displayMetrics.density
        var best: View? = null
        fun walk(v: View, depth: Int) {
            if (v === skip || v.visibility != View.VISIBLE || v.alpha < 0.1f || depth > 14) return
            // Not inside lists: their rows hold square buttons too (swipe menus parked off screen).
            if (v !== g && namesOf(v.javaClass).any { it == "RecyclerView" || it == "AbsListView" || it == "ScrollView" }) return
            if (v !== g && v.width in (36 * dp).toInt()..(96 * dp).toInt() && abs(v.width - v.height) < 16 * dp &&
                (v.isClickable || v.background is GradientDrawable) && targets[v]?.role != Role.BAR && barOf(v) == null) {
                v.getLocationInWindow(loc)
                if (loc[0] >= 0 && loc[0] + v.width <= root.width && loc[0] + v.width >= root.width - 40 * dp &&
                    loc[1] + v.height >= root.height * 0.7f && loc[1] + v.height <= root.height && v.isShown) {
                    if (best == null || v.width > best!!.width) best = v
                    return
                }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(g, 0)
        return best
    }

    /** Puts a docked field back where it came from. */
    private fun undock(host: View) {
        val d = docks.remove(host) ?: return
        d.replaced?.visibility = View.VISIBLE
        d.accessory?.let { targets.remove(it) }
        d.fab?.get()?.let { unlift(it) }
        d.parentLpH?.let { lh -> d.parent.layoutParams?.let { it.height = lh; d.parent.layoutParams = it } }
        (host.parent as? ViewGroup)?.removeView(host)
        host.setPadding(d.padL, host.paddingTop, d.padR, host.paddingBottom)
        (d.frame.parent as? ViewGroup)?.removeView(d.frame)
        guard("app glass undock") { d.parent.addView(host, d.index.coerceIn(0, d.parent.childCount), d.lp) }
    }

    /** Lists raised inside [parent] (under a field that has since moved away) go back to their own place. */
    private fun unraise(parent: ViewGroup) {
        val r = raised.entries.iterator()
        while (r.hasNext()) {
            val (v, m) = r.next()
            if (v.parent !== parent) continue
            (v.layoutParams as? ViewGroup.MarginLayoutParams)?.let { it.topMargin = m; v.layoutParams = it }
            overlaid.remove(v)
            val it = padded.entries.iterator()
            while (it.hasNext()) {
                val (pv, top) = it.next()
                if (pv !== v && !hasAncestorView(pv, v)) continue
                pv.setPadding(pv.paddingLeft, top, pv.paddingRight, pv.paddingBottom)
                roomOf.remove(pv)
                it.remove()
            }
            r.remove()
        }
    }

    /**
     * Lists reaching the window's bottom whose bottom padding (room for a bar or the navigation bar) clipped their rows
     * into a solid strip: the rows run on under the bottom glass ([clipToPadding] off; the padding stays, so the last
     * row still rests above the bar).
     */
    /**
     * Global Search (`com.zte.mifavor.zsearch`) has no AppBarLayout/Toolbar header; after [dockField] moves its top
     * search bar to the bottom, its results container (`SearchMainAtyLayout` / `GsMainLayout` / `GSRecyclerView`) still
     * clipped abruptly below the status bar. Unclip it and let the scroller reach behind the status bar so cards glide
     * smoothly under [paintLayer]'s top gradient blur.
     */
    private fun openZSearchTop(content: View, decor: View) {
        val statusH = decor.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.statusBars())?.top ?: 0
        if (statusH <= 0) return
        val g = content as? ViewGroup ?: return
        unclipTopSearch(g, statusH, 0)
    }

    private fun unclipTopSearch(g: ViewGroup, statusH: Int, depth: Int) {
        if (depth > 8) return
        val names = namesOf(g.javaClass)
        if (names.any { it == "SearchMainAtyLayout" || it == "GsMainLayout" }) {
            if (g.clipToPadding) g.clipToPadding = false
            if (g.clipChildren) g.clipChildren = false
            if (names.any { it == "SearchMainAtyLayout" } && g.paddingTop > 0 && padded[g] == null) {
                padded[g] = g.paddingTop
                g.setPadding(g.paddingLeft, 0, g.paddingRight, g.paddingBottom)
            }
        }
        val isScroller = g !is android.widget.HorizontalScrollView &&
            names.any { it == "GSRecyclerView" || it == "RecyclerView" || it == "ScrollView" || it == "NestedScrollView" }
        if (isScroller) {
            if (g.clipToPadding) g.clipToPadding = false
            if (g.clipChildren) g.clipChildren = false
            if (padded[g] == null) {
                padded[g] = g.paddingTop
                val wantTop = statusH + (12 * g.resources.displayMetrics.density).toInt()
                roomOf[g] = wantTop
                g.setPadding(g.paddingLeft, padded[g]!! + wantTop, g.paddingRight, g.paddingBottom)
            }
            return
        }
        for (i in 0 until g.childCount) {
            val ch = g.getChildAt(i)
            if (ch is ViewGroup && ch.visibility != View.GONE) unclipTopSearch(ch, statusH, depth + 1)
        }
    }

    private fun openBottoms(v: View, rootH: Int, depth: Int) {
        if (v !is ViewGroup || v.visibility != View.VISIBLE || depth > 14) return
        val names = namesOf(v.javaClass)
        if (names.any { it == "RecyclerView" || it == "AbsListView" || it == "ScrollView" || it == "NestedScrollView" } &&
            v !is android.widget.HorizontalScrollView && unclipped[v] == null && stretched[v] == null) {
            v.getLocationInWindow(loc)
            val bottom = loc[1] + v.height
            val parent = v.parent as? ViewGroup
            val gap = rootH - bottom
            if (gap <= 2) {
                if (v.clipToPadding && v.paddingBottom > 0) {
                    unclipped[v] = true
                    v.clipToPadding = false
                    v.invalidate()
                }
            } else if (gap <= rootH / 4 && parent != null && v.height > rootH / 3) {
                // Ends short of the bottom inside a parent that reaches it (Gallery's photos stop above the bar's
                // slot): it grows down to the edge and keeps the same room at its bottom for its last row.
                parent.getLocationInWindow(loc)
                val lp = v.layoutParams as? ViewGroup.MarginLayoutParams
                if (loc[1] + parent.height >= rootH - 2 && lp != null) {
                    stretched[v] = intArrayOf(lp.bottomMargin, v.paddingBottom, if (parent.clipToPadding) 1 else 0, if (v.clipToPadding) 1 else 0, lp.height)
                    // A height set in px (Gallery sets it in code) grows; a matched one follows the margin.
                    if (lp.height > 0) lp.height += gap else lp.bottomMargin -= gap
                    v.layoutParams = lp
                    v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, v.paddingBottom + gap)
                    v.clipToPadding = false
                    parent.clipToPadding = false
                }
            }
        }
        for (i in 0 until v.childCount) openBottoms(v.getChildAt(i), rootH, depth + 1)
    }

    private fun restoreBottoms(content: View) {
        val it = unclipped.keys.iterator()
        while (it.hasNext()) {
            val v = it.next()
            if (v.rootView !== content.rootView) continue
            (v as? ViewGroup)?.clipToPadding = true
            it.remove()
        }
        val st = stretched.entries.iterator()
        while (st.hasNext()) {
            val (v, o) = st.next()
            if (v.rootView !== content.rootView) continue
            (v.layoutParams as? ViewGroup.MarginLayoutParams)?.let { it.bottomMargin = o[0]; it.height = o[4]; v.layoutParams = it }
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, o[1])
            (v.parent as? ViewGroup)?.clipToPadding = o[2] == 1
            (v as? ViewGroup)?.clipToPadding = o[3] == 1
            st.remove()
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
        // [2]: how far the drawn capsule reaches above the bar's own top.
        if (liftTo(v, by)) { barLifts[layer.decor] = floatArrayOf(top, by, max(0f, (BAR_HEIGHT_DP * dp - h) / 2f)); liftedBy[bar] = v }
    }

    /** Solid backdrop sheets behind Contacts' glass dial pad (`#tokeylayout` and `#space` behind the digits bar). */
    private fun isDialpadBackdrop(v: View): Boolean {
        val id = idOf(v) ?: return false
        if (id in PLAIN_IDS) return true
        if (id == "space") {
            val gp = v.parent?.parent as? View ?: return false
            return idOf(gp) == "dialpad"
        }
        return false
    }

    /** Cumulative scale of [v] up to [stop], stored in [out] (`[scaleX, scaleY]`). */
    private fun cumulativeScale(v: View, stop: View, out: FloatArray) {
        var sx = 1f
        var sy = 1f
        var cur: View? = v
        while (cur != null && cur !== stop) {
            sx *= cur.scaleX
            sy *= cur.scaleY
            cur = cur.parent as? View
        }
        out[0] = sx
        out[1] = sy
    }

    /** A sheet docked on the bar (the dial pad) moves up with it, so the bar does not cover its bottom. */
    private fun liftPanel(panel: View, layer: GlassLayer, sy: Float) {
        val b = barLifts[layer.decor] ?: run { unlift(panel); panelLifts.remove(layer.decor); return }
        val dp = panel.resources.displayMetrics.density
        panel.getLocationInWindow(loc)
        val bottom = loc[1] - panel.translationY + panel.height * sy
        if (abs(bottom - b[0]) > 16 * dp) { unlift(panel); panelLifts.remove(layer.decor); return }
        // Its sheet (drawn PANEL_BOTTOM_DP above its bottom) rests a pill's gap above the bar's capsule.
        val by = b[1] + b.getOrElse(2) { 0f } + max(0f, (DOCK_GAP_DP - PANEL_BOTTOM_DP * sy) * dp)
        if (liftTo(panel, by)) panelLifts[layer.decor] = by else panelLifts.remove(layer.decor)
    }

    /** Floating overlays above a lifted panel (Contacts' `#new_call_button`) ride the same lift. */
    private fun liftOverlay(overlay: View, layer: GlassLayer) {
        val by = panelLifts[layer.decor]
        if (by == null) unlift(overlay) else liftTo(overlay, by)
    }

    /** Keeps overlays synchronized on the same frame if their panel's lift changed later in the loop. */
    private fun syncOverlays(layer: GlassLayer) {
        for (k in 0 until layer.childCount) {
            val m = layer.getChildAt(k) as? GlassMirror ?: continue
            if (!m.active || targets[m.host]?.role != Role.OVERLAY) continue
            val host = m.host
            val prevTy = host.translationY
            liftOverlay(host, layer)
            if (host.translationY != prevTy) {
                host.getLocationInWindow(loc)
                val x = loc[0] - m.margin
                val y = loc[1] - m.margin
                m.ox = (loc[0] - x).toFloat()
                m.oy = (loc[1] - y).toFloat()
                if (x != m.x0 || y != m.y0) {
                    m.x0 = x; m.y0 = y
                    m.translationX = x.toFloat(); m.translationY = y.toFloat()
                    m.invalidate()
                }
            }
        }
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
        releaseUnder(t)
    }

    /** The content raised under a header goes back below it, with its lists' room. */
    private fun releaseUnder(t: Target) {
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
                roomOf.remove(v)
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
        val sx = m.hostScaleX
        val sy = m.hostScaleY
        mirrorRect.set(t.rect.left * sx, t.rect.top * sy, t.rect.right * sx, t.rect.bottom * sy)
        mirrorRect.offset(m.ox, m.oy)
        val rs = min(sx, sy)
        if (rs != 1f) {
            val pr = min(t.r4[0] * rs, min(mirrorRect.width(), mirrorRect.height()) / 2f)
            t.radii.fill(pr)
            t.r4.fill(pr)
        }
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
        // Smooth top gradient-blur cover for headerless scrolling pages (e.g. Global Search after docking its bar).
        if (decor.context.packageName == ZSEARCH_PKG) {
            var hasHeader = false
            for (i in 0 until layer.childCount) {
                val m = layer.getChildAt(i) as? GlassMirror ?: continue
                if (m.active && targets[m.host]?.role == Role.HEADER) { hasHeader = true; break }
            }
            if (!hasHeader) {
                val statusH = decor.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.statusBars())?.top ?: 0
                if (statusH > 0) {
                    if (layer.topEdgeLens == null || layer.edgeNight != night) {
                        layer.topEdgeLens = Looks.base(Surface.SYSTEM_APPS, layer.context, night)
                        layer.edgeNight = night
                    }
                    edgeRect.set(0f, 0f, decor.width.toFloat(), statusH + TOP_EDGE_FADE_DP * dp)
                    val tint = if (night) 0x00141418 else 0x00F2F4F8
                    edgeGlass(c, layer, layer.topEdgeLens!!, layer.backdrop, edgeRect, tint, true, dp, st, night,
                        hold = 0.45f, tintAlpha = 0x56)
                }
            }
        }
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
        val inset = TAB_INSET_DP * dp
        val maxSlotW = (host.width - 2 * inset - 28 * dp) / n
        t.slotW = minOf(t.tabs.minOf { it.width }.toFloat(), TAB_SLOT_DP * dp, maxSlotW.coerceAtLeast(32 * dp))
        val w = n * t.slotW + 2 * inset
        t.slotLeft = (host.width - w) / 2f + inset
        t.rect.set(t.slotLeft - inset, t.rect.top, t.slotLeft - inset + w, t.rect.bottom)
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
        val sel = t.tabs.indexOfFirst { tabOn(it) }
        if (sel < 0) return lt
        if (!lt.placed) { lt.place(sel); t.lastSel = sel; return lt }
        val settled = android.os.SystemClock.uptimeMillis() - t.upAt > TAP_SETTLE_MS
        if (!lt.touching && (sel != t.lastSel || (settled && lt.value.target != sel.toFloat()))) {
            t.lastSel = sel
            lt.select(sel)
        }
        return lt
    }

    /** Tab [i] centred in its slot (horizontally and vertically inside the glass capsule), scaled by [scale]. */
    private fun drawTab(host: View, t: Target, c: Canvas, i: Int, scale: Float) {
        val item = t.tabs[i]
        val save = c.save()
        c.translate(slotCentre(t, i) - item.width / 2f, t.rect.centerY() - item.height / 2f)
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
        val inset = TAB_INSET_DP * dp
        val v = abs(lt.velocity) / 10f
        // Full slot width so at tab 0 and tab n-1 the inner pill sits exactly [inset] from every edge of the outer
        // capsule, making its end semicircle strictly concentric with the outer capsule's semicircle.
        val w = t.slotW * lt.scaleX.value / (1f - (v * 0.75f).coerceAtMost(0.2f))
        val h = (t.rect.height() - 2 * inset) * lt.scaleY.value * (1f - (v * 0.25f).coerceAtMost(0.2f))
        val cx = t.slotLeft + t.slotW * (lt.value.value + 0.5f) + m.ox
        val cy = t.rect.centerY() + m.oy
        bubble.set(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
        val r = min(w, h) / 2f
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
        var dropLensDrawn = false
        if (p > 0.01f) {
            val a = (255 * p).toInt()
            val layerSave = c.saveLayerAlpha(bubble.left - 12 * dp, bubble.top - 12 * dp, bubble.right + 12 * dp, bubble.bottom + 12 * dp, a)
            drawShadow(c, bubble, bubbleRadii, 8 * dp, night)
            if (m.bubbleLens == null || m.lensNight != night) m.bubbleLens = Looks.base(Surface.SYSTEM_APPS, m.context, night)
            val lens = m.bubbleLens!!
            Looks.style(lens, Surface.SYSTEM_APPS, dp, r, night, st = st)
            // Clear glass: no blur, little frost, strong edge refraction and a visible colour fringe (both still
            // scaled by the look's Refraction / Dispersion) on the bar and tabs it lifts over.
            lens.blurRadiusOverride = 0f
            lens.frostScale = 0.2f
            lens.glassTint = if (night) 0x14000000 else 0x1EFFFFFF
            lens.refractionHeight *= 1.6f
            lens.dispersion = (lens.dispersion * DROP_DISPERSION).coerceAtMost(0.85f)
            lens.cornerRadii4 = bubbleR4
            val layer = m.parent as? GlassLayer
            val drawn = layer != null && c.isHardwareAccelerated && try {
                layer.backdrop.let { w ->
                    val bd = m.bubbleBackdrop ?: PaintedBackdrop(m.context) { cv -> paintDropBackdrop(cv) }.also { m.bubbleBackdrop = it }
                    bd.layoutTo(w.width, w.height)
                    dropNow.set(layer, m, host, t, night, p, dp)
                    try { lens.draw(c, m, bd, bubble) } finally { dropNow.clear() }
                }
            } catch (e: Throwable) { Log.w(TAG, "app glass drop lens", e); false }
            dropLensDrawn = drawn
            if (!drawn) skin.draw(c, bubble, bubbleRadii, if (night) 0x30000000 else 0x50FFFFFF, 1.2f, dp, st)
            c.restoreToCount(layerSave)
        }
        // The tabs under the droplet, in the accent colour and magnified as it lifts. Once the lens draws they are
        // part of what it refracts (bent and fringed at its rim), so this flat copy fades out as it lifts.
        val flat = if (dropLensDrawn) 1f - p else 1f
        if (flat > 0.01f) {
            val clip = c.save()
            c.clipPath(path)
            drawAccentTabs(c, m, host, t, night, p, (255 * flat).toInt())
            c.restoreToCount(clip)
        }
        if (p > 0.01f) skin.draw(c, bubble, bubbleRadii, 0, Looks.specular(Surface.SYSTEM_APPS) * st.glow * 1.5f * p, dp, st)
    }

    /** The tabs under the droplet in the accent colour, magnified by the lift [p], at [alpha] (mirror canvas). */
    private fun drawAccentTabs(c: Canvas, m: GlassMirror, host: View, t: Target, night: Boolean, p: Float, alpha: Int) {
        tintPaint.colorFilter = android.graphics.PorterDuffColorFilter(tabAccent(t, night), android.graphics.PorterDuff.Mode.SRC_IN)
        tintPaint.alpha = alpha
        val save = c.saveLayer(bubble, tintPaint)
        c.translate(m.ox, m.oy)
        for (i in t.tabs.indices) {
            val sc = slotCentre(t, i) + m.ox
            if (sc + t.slotW < bubble.left || sc - t.slotW > bubble.right) continue
            drawTab(host, t, c, i, 1f + 0.2f * p)
        }
        c.restoreToCount(save)
        tintPaint.alpha = 255
    }

    /** The droplet being drawn, for [paintDropBackdrop] (set only while its lens records). */
    private class Drop {
        var layer: GlassLayer? = null
        var m: GlassMirror? = null
        var host: View? = null
        var t: Target? = null
        var night = false
        var p = 0f
        var dp = 1f
        fun set(layer: GlassLayer, m: GlassMirror, host: View, t: Target, night: Boolean, p: Float, dp: Float) {
            this.layer = layer; this.m = m; this.host = host; this.t = t; this.night = night; this.p = p; this.dp = dp
        }
        fun clear() { layer = null; m = null; host = null; t = null }
    }
    private val dropNow = Drop()
    private val dropLoc = IntArray(2)
    private val dropRect = RectF()
    private val dropFill = Paint(Paint.ANTI_ALIAS_FLAG)

    /**
     * What the lifted droplet refracts (screen px): the window, then the bar as it looks (its body, nearly opaque, and
     * its tabs), with the accent-coloured magnified tabs under the droplet. No lens in here: the bar's own lens is
     * the same glass view and would not record inside this one.
     */
    private fun paintDropBackdrop(c: Canvas) {
        val layer = dropNow.layer ?: return
        val m = dropNow.m ?: return
        val host = dropNow.host ?: return
        val t = dropNow.t ?: return
        layer.backdrop.draw(c)
        m.getLocationOnScreen(dropLoc)
        val save = c.save()
        c.translate(dropLoc[0].toFloat(), dropLoc[1].toFloat())
        dropRect.set(t.rect); dropRect.offset(m.ox, m.oy)
        val body = barBody(Looks.body(Surface.SYSTEM_APPS, GlassSettings[Surface.SYSTEM_APPS, dropNow.night], dropNow.night), dropNow.night)
        dropFill.color = (body and 0xFFFFFF) or (DROP_BAR_ALPHA shl 24)
        c.drawRoundRect(dropRect, t.radii[0], t.radii[0], dropFill)
        c.translate(m.ox, m.oy)
        for (i in t.tabs.indices) drawTab(host, t, c, i, 1f)
        c.translate(-m.ox, -m.oy)
        c.save()
        c.clipPath(path)
        c.drawRoundRect(dropRect, t.radii[0], t.radii[0], dropFill)
        drawAccentTabs(c, m, host, t, dropNow.night, dropNow.p, 255)
        c.restoreToCount(save)
    }

    /** The selected tab's own colour (its label's) when saturated, else the theme accent. */
    private fun tabAccent(t: Target, night: Boolean): Int {
        val sel = t.tabs.firstOrNull { tabOn(it) }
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

    /** The mirrored search field [v] is part of (a few levels up), or null. */
    private fun fieldOf(v: View): View? {
        var p = v.parent as? View
        repeat(6) {
            val pv = p ?: return null
            if (targets[pv]?.role == Role.FIELD && mirrors[pv]?.active == true) return pv
            p = pv.parent as? View
        }
        return null
    }

    private fun barOf(v: View): View? {
        var p = v.parent
        repeat(6) { val pv = p as? View ?: return null; if (targets[pv]?.role == Role.BAR) return pv; p = pv.parent }
        return null
    }

    private fun headerOf(v: View): View? {
        var p = v.parent
        repeat(4) {
            val pv = p as? View ?: return null
            if (targets[pv]?.role == Role.HEADER && mirrors[pv]?.active == true) return pv
            p = pv.parent
        }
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
        val ra = rowAlign[v]
        val mirrored = mirrors[v]?.active == true
        val alignedCy = ra?.let { v.getLocationInWindow(loc); it.centerY - loc[1] }
        when (t.role) {
            Role.BAR -> {
                // A floating capsule: in from the screen edges when the bar spans the screen.
                val side = if (w > screenW * 0.8f) 14 * dp else 2 * dp
                // iOS 26 proportions: a tall capsule when alone, or unified with a same-row circle button.
                val bh = ra?.height ?: (BAR_HEIGHT_DP * dp)
                val cy = alignedCy ?: (h / 2f)
                t.rect.set(side, cy - bh / 2f, w - side, cy + bh / 2f)
                r = t.rect.height() / 2f
            }
            Role.FIELD -> {
                val fh = (ra?.height ?: (BUTTON_DIAM_DP * dp)).let { if (mirrored) it else min(it, h - 2 * dp) }
                val cy = alignedCy ?: (h / 2f)
                t.rect.set(2 * dp, cy - fh / 2f, w - 2 * dp, cy + fh / 2f)
                clearOfButtons(v, t.rect, dp)
                r = t.rect.height() / 2f
            }
            Role.BUTTON, Role.ACCENT -> {
                if (w > screenW * 0.5f) return false
                // Calculator keys & call buttons keep their own cell/pill proportions.
                if (t.role == Role.ACCENT) {
                    if (w / h < 1.35f && h / w < 1.35f) {
                        val d = if (calcKey(v)) min(w, h) * 0.8f else min(w, h) - 2 * dp
                        t.rect.set((w - d) / 2f, (h - d) / 2f, (w + d) / 2f, (h + d) / 2f)
                    } else t.rect.set(dp, dp, w - dp, h - dp)
                    r = min(t.rect.width(), t.rect.height()) / 2f
                } else {
                    val diam = (ra?.height ?: (BUTTON_DIAM_DP * dp)).let { if (mirrored) it else min(it, min(w, h) - 2 * dp) }
                    val disc = discOf(v)
                    if (disc != null) {
                        posIn(v, disc, tabPos)
                        val cx = tabPos[0] + disc.width / 2f
                        val cy = alignedCy ?: (tabPos[1] + disc.height / 2f)
                        t.rect.set(cx - diam / 2f, cy - diam / 2f, cx + diam / 2f, cy + diam / 2f)
                        val rr = diam / 2f
                        t.radii.fill(rr); t.r4.fill(rr)
                        return true
                    }
                    if (w / h < 1.35f && h / w < 1.35f) {
                        val cx = w / 2f
                        val cy = alignedCy ?: (h / 2f)
                        t.rect.set(cx - diam / 2f, cy - diam / 2f, cx + diam / 2f, cy + diam / 2f)
                    } else {
                        val cy = alignedCy ?: (h / 2f)
                        t.rect.set(dp, cy - diam / 2f, w - dp, cy + diam / 2f)
                    }
                    r = min(t.rect.width(), t.rect.height()) / 2f
                }
            }
            Role.KEY -> {
                val d = min(w, h) * 0.9f
                t.rect.set((w - d) / 2f, (h - d) / 2f, (w + d) / 2f, (h + d) / 2f)
                r = d / 2f
            }
            Role.HEADER, Role.OVERLAY -> {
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
            Role.MENU, Role.SHEET -> if (!drawPanelLens(v, t, c, st, night, dp)) {
                // No owner window to refract (or no lens on this device): frosted skin over the window blur.
                drawWindowBlur(v, t, c, st)
                skin.draw(c, t.rect, t.radii, body, spec, dp, st)
            }
            Role.KEY -> skin.draw(c, t.rect, t.radii, keyBody(body, night), spec * 0.85f, dp, st)
            Role.HEADER, Role.PANEL, Role.OVERLAY -> return false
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
    /** A tab is the selected one when it, or (Clock) its icon or label, is marked selected / activated. */
    private fun tabOn(v: View): Boolean {
        if (v.isSelected || v.isActivated) return true
        val g = v as? ViewGroup ?: return false
        for (i in 0 until g.childCount) g.getChildAt(i).let { if (it.visibility == View.VISIBLE && (it.isSelected || it.isActivated)) return true }
        return false
    }

    private fun calcKey(v: View) = v !is ViewGroup && (v.parent as? View)?.let { idOf(it) } in CALC_PAD_IDS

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
            if (ch.isShown && tabOn(ch)) { sel = ch; break }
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
    /**
     * [p] when [g] is one of its equal-width visible children: the selection was found inside a tab (Clock marks a
     * tab's icon and label selected, not the tab), so the row is one level up.
     */
    private fun evenRow(p: ViewGroup?, g: View): ViewGroup? {
        p ?: return null
        var n = 0
        for (i in 0 until p.childCount) {
            val ch = p.getChildAt(i)
            if (ch.visibility != View.VISIBLE) continue
            if (abs(ch.width - g.width) > 4) return null
            n++
        }
        return if (n >= 2) p else null
    }

    private fun tabRow(bar: View): ViewGroup? {
        var level = listOf(bar)
        var first: ViewGroup? = null
        repeat(6) {
            val next = ArrayList<View>()
            for (v in level) {
                val g = v as? ViewGroup ?: continue
                if (g.childCount >= 2) {
                    if (first == null) first = g
                    for (i in 0 until g.childCount) if (g.getChildAt(i).isSelected) return evenRow(g.parent as? ViewGroup, g) ?: g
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
    /**
     * A menu / dialog panel as refractive glass like the mirrored controls (the look's Refraction, Dispersion, Blur...):
     * a lens over its owner activity window, recorded through [Target.backdrop]. False when there is no owner window
     * or the lens cannot draw; the caller then draws the frosted skin.
     */
    private fun drawPanelLens(v: View, t: Target, c: Canvas, st: GlassStyle, night: Boolean, dp: Float): Boolean {
        if (!c.isHardwareAccelerated) return false
        val owner = t.owner?.get()?.takeIf { it.isAttachedToWindow && it.width > 0 } ?: return false
        // Never the panel's own window: the lens would record itself.
        if (owner === v.rootView) return false
        // A still snapshot of the owner window, never its live views: recording another window's views inside this
        // one kept the panel redrawing every frame and the window never showed (Settings' bottom sheets).
        val bd = t.backdrop ?: run {
            if (!t.snapAsked) { t.snapAsked = true; snapshot(owner, v, t) }
            return false
        }
        bd.veil = t.veil
        bd.layoutTo(owner.width + owner.left, owner.height + owner.top)
        if (t.lens == null || t.lensNight != night) { t.lens = Looks.base(Surface.SYSTEM_APPS, v.context, night); t.lensNight = night }
        val lens = t.lens!!
        Looks.style(lens, Surface.SYSTEM_APPS, dp, t.r4[0], night, st = st)
        lens.cornerRadii4 = t.r4
        if (sysProp("debug.nebula.panellens") == "1") {
            val a = IntArray(2); v.getLocationOnScreen(a); val w = IntArray(2); v.getLocationInWindow(w)
            val o = IntArray(2); owner.getLocationOnScreen(o)
            Log.i(TAG, "panel lens ${t.role} screen=${a.toList()} inWin=${w.toList()} owner=${o.toList()} ${owner.width}x${owner.height} " +
                "v=${v.left},${v.top} ${v.width}x${v.height} tx=${v.translationX} sx=${v.scaleX} rect=${t.rect} root=${v.rootView.javaClass.simpleName}@${v.rootView.left},${v.rootView.top} bd=${bd.width}x${bd.height}")
        }
        // Where the panel sits once laid out, not where the open / close morph has scaled and moved it: the lens
        // records once and then scales with the panel, so it must be recorded for its resting place.
        restingScreen(v, panelAt)
        return try { lens.draw(c, v, bd, t.rect, panelAt) } catch (e: Throwable) { Log.w(TAG, "app glass panel lens", e); false }
    }

    private val panelAt = IntArray(2)

    /** Copies [owner]'s window surface (half size) into [t]'s backdrop, then redraws [panel]. */
    private fun snapshot(owner: View, panel: View, t: Target) {
        try {
            val root = View::class.java.getMethod("getViewRootImpl").invoke(owner) ?: return
            val surface = XposedHelpers.getObjectField(root, "mSurface") as? android.view.Surface ?: return
            if (!surface.isValid || owner.width <= 0 || owner.height <= 0) return
            val bmp = android.graphics.Bitmap.createBitmap(max(1, owner.width / 2), max(1, owner.height / 2), android.graphics.Bitmap.Config.ARGB_8888)
            val at = IntArray(2).also { owner.getLocationOnScreen(it) }
            android.view.PixelCopy.request(surface, bmp, { result ->
                guard("app glass panel snapshot") {
                    if (result != android.view.PixelCopy.SUCCESS) { Log.w(TAG, "app glass: panel snapshot failed ($result)"); return@guard }
                    t.backdrop = SnapshotBackdrop(panel.context, bmp, at[0], at[1], owner.width, owner.height)
                    panel.invalidate()
                }
            }, main)
        } catch (e: Throwable) { Log.w(TAG, "app glass: no panel snapshot (${e.javaClass.simpleName})") }
    }

    /** [v]'s screen position from layout alone (no view transforms on the way up), into [out]. */
    private fun restingScreen(v: View, out: IntArray) {
        var x = 0
        var y = 0
        var cur: View = v
        while (true) {
            x += cur.left
            y += cur.top
            val parent = cur.parent as? View ?: break
            x -= parent.scrollX
            y -= parent.scrollY
            cur = parent
        }
        // The window's own place on screen (the root is at 0,0 in it and untransformed).
        cur.getLocationOnScreen(out)
        out[0] += x - cur.left
        out[1] += y - cur.top
    }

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
                // Closing flows back into the button (a fresh transition each time: the popup adds its targets to it).
                val dp = (p.args[0] as? View)?.resources?.displayMetrics?.density ?: 3f
                pw.exitTransition = GlassMotion.morphOut(MORPH_BLUR_DP * dp) { morphAnchors[it] }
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
                val anchor = (XposedHelpers.getObjectField(pw, "mAnchor") as? java.lang.ref.WeakReference<*>)?.get() as? View
                // Refracts the window it opened over (the anchor's).
                targets[panel] = Target(Role.MENU).also { t -> anchor?.rootView?.let { t.owner = java.lang.ref.WeakReference(it) } }
                panel.setWillNotDraw(false)
                // Flows out of the button that opened it (iOS 26), once the panel is laid out and placed.
                panel.alpha = 0f
                panel.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                    override fun onPreDraw(): Boolean {
                        panel.viewTreeObserver.removeOnPreDrawListener(this)
                        guard("app glass popup enter") {
                            panel.alpha = 1f
                            val a = anchor?.takeIf { it.isAttachedToWindow }?.let { av ->
                                val at = IntArray(2).also { av.getLocationOnScreen(it) }
                                val pa = IntArray(2).also { panel.getLocationOnScreen(it) }
                                android.graphics.RectF((at[0] - pa[0]).toFloat(), (at[1] - pa[1]).toFloat(),
                                    (at[0] - pa[0] + av.width).toFloat(), (at[1] - pa[1] + av.height).toFloat())
                            }
                            if (a != null) morphAnchors[panel] = a
                            GlassMotion.morphIn(panel, a, MORPH_BLUR_DP * panel.resources.displayMetrics.density)
                        }
                        return true
                    }
                })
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
                if (targets[decor] == null) {
                    targets[decor] = Target(Role.SHEET).also { t ->
                        // Refracts the activity under the dialog, dimmed as the window dim shows it.
                        ownerActivity(d)?.window?.decorView?.let { t.owner = java.lang.ref.WeakReference(it) }
                        d.window?.attributes?.let { a ->
                            if (a.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND != 0)
                                t.veil = Color.argb((a.dimAmount * 255f).toInt().coerceIn(0, 255), 0, 0, 0)
                        }
                    }
                    decor.invalidate()
                }
                val content = (decor as? ViewGroup)?.getChildAt(0) ?: decor
                content.post { guard("app glass dialog enter") { GlassMotion.enter(content) } }
            }
        })
    }

    /** The activity a dialog was opened from: its owner, else the activity its context wraps. */
    private fun ownerActivity(d: Dialog): android.app.Activity? {
        d.ownerActivity?.let { return it }
        var c: android.content.Context? = d.context
        while (c is android.content.ContextWrapper) {
            if (c is android.app.Activity) return c
            c = c.baseContext
        }
        return null
    }

    private fun redrawAll() {
        for (v in targets.keys.toList()) v.invalidate()
        for (l in layers.values.toList()) {
            l.noteInteraction()
            l.backdrop.markDirty()
            l.invalidate()
            for (i in 0 until l.childCount) l.getChildAt(i).invalidate()
        }
    }

    /** Every window of this process (activities, dialogs, popups), for the `dump` mode. */
    private fun dumpWindows() {
        val roots = try {
            val g = Class.forName("android.view.WindowManagerGlobal")
            @Suppress("UNCHECKED_CAST")
            (XposedHelpers.getObjectField(g.getMethod("getInstance").invoke(null), "mViews") as List<View>).toList()
        } catch (e: Throwable) {
            Log.w(TAG, "app glass dump: no window list", e)
            listOfNotNull(lastActivity?.get()?.window?.decorView)
        }
        for (r in roots) {
            Log.i(TAG, "apptree window ${(r.layoutParams as? WindowManager.LayoutParams)?.let { "type=${it.type} ${it.title}" }}")
            dump(r, 0)
        }
    }

    /** One line per view: class chain, id, bounds, role; for tuning the rules on a device. */
    private fun dump(v: View, depth: Int) {
        if (depth > 40) return
        val at = IntArray(2).also { v.getLocationOnScreen(it) }
        val role = targets[v]?.role?.name ?: "-"
        Log.i(TAG, "apptree ${"  ".repeat(depth)}${namesOf(v.javaClass).take(3).joinToString("<")} #${idOf(v) ?: ""} " +
            "${at[0]},${at[1]} ${v.width}x${v.height} v=${v.visibility} bg=${v.background?.javaClass?.simpleName}${(v.background as? android.graphics.drawable.DrawableWrapper)?.drawable?.let { "(" + it.javaClass.name + ")" } ?: ""}${(v.background as? android.graphics.drawable.ColorDrawable)?.let { "#" + Integer.toHexString(it.color) } ?: ""}${if (v.alpha != 1f) " a=" + v.alpha else ""} role=$role" +
            (mirrors[v]?.let { " mirror=${if (it.active) "on" else "off"}@${it.parent?.javaClass?.simpleName}" } ?: "") +
            (if (v.isSelected) " sel" else "") +
            (if (v.paddingTop != 0 || v.paddingBottom != 0) " pt=${v.paddingTop} pb=${v.paddingBottom}" else "") +
            ((v.layoutParams as? ViewGroup.MarginLayoutParams)?.let { if (it.topMargin != 0 || it.bottomMargin != 0) " mt=${it.topMargin} mb=${it.bottomMargin}" else "" } ?: "") +
            (if (v.translationY != 0f) " ty=${v.translationY}" else "") +
            ((v as? android.view.ViewGroup)?.let { if (!it.clipToPadding) " noclip" else "" } ?: "") +
            (if (v is android.widget.TextView && v.text.isNotEmpty()) " \"${v.text.take(12)}\"" else ""))
        if (v is ViewGroup) for (i in 0 until v.childCount) dump(v.getChildAt(i), depth + 1)
    }

    companion object {
        const val SWITCH = "${GlassSettings.PKG}.APPGLASS"
        /** Room around a mirrored control for its shadow and unified button diameter. */
        private const val MIRROR_MARGIN_DP = 18f
        private const val SHADOW_DP = 10f
        /** Unified circle button diameter (dp); pills, search fields, and same-row bars match this height. */
        private const val BUTTON_DIAM_DP = 46f
        /** Max vertical-centre offset (dp) for two side-by-side controls to unify height and alignment in one row. */
        private const val ROW_ALIGN_TOL_DP = 24f
        /** Toolbar buttons closer than this share one capsule. */
        private const val GROUP_GAP_DP = 8f
        /** The lifted droplet's colour fringe: this many times the look's dispersion (clear glass shows it more). */
        private const val DROP_DISPERSION = 4f
        /** The bar's body as the droplet sees it: nearly opaque (the bar's frost hides what is behind it). */
        private const val DROP_BAR_ALPHA = 0xE6
        /** iOS tab bar: each tab's slot at most this wide, and equal inset on all four sides for concentric ends. */
        private const val TAB_SLOT_DP = 76f
        private const val TAB_INSET_DP = 4f
        /** The tab bar capsule's height when alone on its row (iOS 26's is about 62 dp; ZTE bars are 56 dp). */
        private const val BAR_HEIGHT_DP = 62f
    /** A bottom search field: in from the screen sides, and its gap to what is below or beside it. */
    private const val DOCK_SIDE_DP = 16f
    private const val FILES_PKG = "zte.com.cn.filer"
    private const val CALC_PKG = "com.android.calculator2"
    private const val CONTACTS_PKG = "com.android.contacts"
    private const val ZSEARCH_PKG = "com.zte.mifavor.zsearch"
    private const val TOP_EDGE_FADE_DP = 48f
    private const val DOCK_GAP_DP = 10f
    private const val DOCK_INSET_DP = 10f
    /** Space between a lifted tab bar's capsule and the screen's bottom edge. */
    private const val BAR_GAP_DP = 14f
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
        /** Floating overlays rendered above a mirrored panel (Contacts' call buttons over the dial pad). */
        private val OVERLAY_IDS = setOf("new_call_button")
        /** ZTE's page titles beside the header, and the header's toolbar (its height is the band a list scrolls under). */
        private val TITLE_IDS = setOf("base_sink_page_primary_title", "base_sink_page_secondary_title")
        private const val TOOLBAR_ID = "base_sink_toolbar"
        /** How often a header looks for new list pages (ViewPager2 adds them as it goes). */
        private const val UNDER_CHECK_MS = 400L
        /** How deep below a header's sibling a list may start and still count as starting at its top. */
        private const val UNDER_DEPTH = 8
        /** Out-of-focus radius of a menu while it is still a blob ([GlassMotion.morphIn]). */
        private const val MORPH_BLUR_DP = 14f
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
        /** Initial grace window after touch/IME/resume so tap-triggered transitions always start at full refresh rate. */
        private const val TOUCH_GRACE_MS = 1000L
        /** Maximum frame gap still considered part of a continuous animation (excludes 500 ms cursor blinks / 1 s ticks). */
        private const val ANIM_GAP_MS = 180L
        /** Keep full screen-refresh-rate updates up to 5 s after touch stops if animations are still running. */
        private const val TOUCH_HOLD_MAX_MS = 5000L
        /** Minimum interval between idle toolbar button-group checks when child count hasn't changed. */
        private const val GROUP_IDLE_MS = 1000L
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
        private val BUTTON_IDS = setOf(
            "overflow_button", "floating_button", "floating_btn", "map_navigation_button", "extended_fab", "floating_back_button",
            "add_button_alarm", "add_button_global_time", "start_button", "reset_button",
        )
        private val CALC_TOOLBAR_IDS = setOf("mod_change", "picinpic", "more_act")
        /** Contacts' dial pad (`com.zte.dialpadview.NumberKeypadView`). */
        private val KEY_IDS = setOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "zero", "star", "pound")
        /** Its call buttons (`FunctionButtonsGatherView`: one SIM, SIM 1, SIM 2). */
        private val ACCENT_IDS = setOf("call1_text", "call2_text")
        /** Calculator key grids. */
        private val CALC_PAD_IDS = setOf("pad_numeric", "pad_operator", "pad_advanced")
    }
}
