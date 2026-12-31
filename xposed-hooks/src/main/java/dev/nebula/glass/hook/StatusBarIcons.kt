package dev.nebula.glass.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.service.notification.StatusBarNotification
import android.util.Log
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlyphMath
import dev.nebula.glass.IconComposer
import dev.nebula.glass.IosStatusBarGlyphs
import dev.nebula.glass.NotifIconMode
import dev.nebula.glass.StatusBarOverflow
import dev.nebula.glass.StatusBarSignalParser
import dev.nebula.glass.StatusBarStyle
import dev.nebula.glass.StatusBarShadow
import dev.nebula.glass.hook.Host.SYSTEMUI
import dev.nebula.glass.hook.Host.TAG
import dev.nebula.glass.hook.xp.IXposedHookLoadPackage
import dev.nebula.glass.hook.xp.XC_LoadPackage
import dev.nebula.glass.hook.xp.XC_MethodHook
import dev.nebula.glass.hook.xp.XposedBridge
import dev.nebula.glass.hook.xp.XposedHelpers
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.min

/**
 * Customizes status bar notification icons and system status icons in SystemUI:
 *  - Notification icon style: stock system, native app icons (lightweight async cache), or monocolor glyphs.
 *  - Optional rounded squircle backing panel behind each notification icon.
 *  - Custom max icon count (0..10 / System) with crisp three-dot overflow indicator.
 *  - Optional iOS-style redraw of cellular signal, Wi-Fi, battery, VPN, alarm, and system status slots.
 *
 * Host Drawables are never replaced (SystemUI may cast them); rendering is overridden inside `onDraw(Canvas)`
 * with full `try/catch` guards and stock fallback.
 */
class StatusBarIcons : IXposedHookLoadPackage {

    private var installed = false
    private var settingsAttached = false
    private val main by lazy { Handler(Looper.getMainLooper()) }

    private val loader = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nebula-sb-icons").apply { isDaemon = true }
    }

    // Tracked live views (weakly held so detached views are reclaimed).
    private data class BarEffect(val tint: Int?, val shadow: Int, val density: Float)
    private val barEffects = WeakHashMap<View, BarEffect>()
    private val bars = WeakHashMap<ViewGroup, Boolean>()
    private val statusSlots = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val notifContainers = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val notifIconViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val systemIconViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val overlayViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private var wifiActivityId = 0
    private var wifiSignalId = 0
    private var mobileTypeId = 0
    private val mobileViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val wifiViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private val batteryViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    private val stockVisibility = WeakHashMap<View, Int>()
    private val stockMaxIcons = WeakHashMap<View, Int>()
    private val stockBatteryBg = WeakHashMap<View, Drawable>()
    private val mobileLevels = WeakHashMap<View, Int>()
    private val secondaryLevels = WeakHashMap<View, Int>()
    private val collapsedWidths = WeakHashMap<View, Int>()
    private val wifiLevels = WeakHashMap<View, Int>()
    private val isStatusBarContainerCache = WeakHashMap<View, Boolean>()

    // Lightweight async caches (64x64 ARGB_8888 ≈ 16 KB each; 2 MB holds ~128 icons).
    private val appIconCache = object : LruCache<String, Bitmap>(2 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = if (value === NONE) 1 else value.allocationByteCount
    }
    private val smallIconCache = object : LruCache<String, Bitmap>(2 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = if (value === NONE) 1 else value.allocationByteCount
    }
    private val pendingAppIcons = ConcurrentHashMap.newKeySet<String>()
    private val pendingSmallIcons = ConcurrentHashMap.newKeySet<String>()

    // Reusable drawing scratch (main thread only).
    private val drawRect = RectF()
    private val iconRect = RectF()
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val monoPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var lastMonoColor = 0
    private var monoFilter: PorterDuffColorFilter? = null

    // Cached reflection handles.
    private var fNicIconStates: Field? = null
    private var fNicMaxIcons: Field? = null
    private var fNicIconSize: Field? = null
    private var fNicDotPadding: Field? = null
    private var fNicShowingDot: Field? = null
    private var mNicGetLeftBound: Method? = null
    private var mNicGetRightBound: Method? = null
    private var mNicUpdateState: Method? = null

    private var fStateVisibleState: Field? = null
    private var fStateIconAppear: Field? = null
    private var fStateXTranslation: Field? = null
    private var mStateSetXTranslation: Method? = null

    private var fSbiVisibleState: Field? = null
    private var fSbiDotAppear: Field? = null
    private var fSbiIconAppear: Field? = null
    private var fSbiDecorColor: Field? = null
    private var fSbiCurrentColor: Field? = null
    private var fSbiStaticColor: Field? = null
    private var fSbiSlot: Field? = null
    private var fSbiNotif: Field? = null

    // Note ZTE field typos verified via dexdump: mBateryLevel, mIsCharing.
    private var batteryCls: Class<*>? = null
    private var fBattLevel: Field? = null
    private var fBattCharging: Field? = null
    private var fBattPowerSave: Field? = null
    private var fBattStatusBarColor: Field? = null
    private var fBattContentColor: Field? = null

    override fun handleLoadPackage(app: XC_LoadPackage.LoadPackageParam) {
        if (app.packageName != SYSTEMUI || app.processName != SYSTEMUI) return
        if (installed) return
        installed = true
        guard("status bar icons init") {
            HookSettings.load()
            GlassSettings.addListener { onSettingsChanged() }
            resolveFields(app.classLoader)
            guard("statusBar.tint") { hookBarTint(app.classLoader) }
            guard("statusBar.container") { hookNotificationContainer(app.classLoader) }
            guard("statusBar.icons") { hookStatusBarIconView(app.classLoader) }
            guard("statusBar.plates") { hookNotificationPlates() }
            guard("statusBar.signals") { hookSignalImageViews() }
            guard("statusBar.battery") { hookBatteryView(app.classLoader) }
            Log.i(TAG, "status bar icon hooks installed")
        }
    }

    // Filter the foreground subtree once, including OEM text, traffic indicators and stock slots.
    // The window background, notification shade and keyguard live outside this container.
    private fun hookBarTint(cl: ClassLoader) {
        val cls = XposedHelpers.findClassIfExists("com.android.systemui.statusbar.phone.PhoneStatusBarView", cl) ?: return
        val bind = object : XC_MethodHook() {
            override fun afterHookedMethod(p: MethodHookParam) = guard("statusBar.bindTint") {
                val root = p.thisObject as? ViewGroup ?: return@guard
                val id = root.resources.getIdentifier("status_bar_contents", "id", SYSTEMUI)
                if (id == 0) return@guard
                val contents = root.findViewById<ViewGroup>(id) ?: return@guard
                attachSettingsOnce(root.context)
                bindBarContents(contents)
            }
        }
        XposedBridge.hookAllMethods(cls, "onFinishInflate", bind)
        XposedBridge.hookAllMethods(cls, "onAttachedToWindow", bind)
        XposedBridge.hookAllMethods(cls, "onConfigurationChanged", bind)
    }

    private fun bindBarContents(contents: ViewGroup) {
        val style = GlassSettings.config.statusBar
        val wasSplit = bars.put(contents, style.hasShadows)
        val night = GlassSettings.isNight(contents.context)
        val tint = style.barTint(night)
        val density = contents.resources.displayMetrics.density
        val labelId = contents.resources.getIdentifier("mfv_battery_level_inside", "id", SYSTEMUI)
        val label = if (labelId != 0) contents.findViewById<View>(labelId) else null

        // Switching between group tint and per-category effects must clear the previous
        // layers first. Only remove effects installed by this hook in this bar.
        if (wasSplit != null && wasSplit != style.hasShadows) {
            for (view in barEffects.keys.toList()) {
                var ancestor: View? = view
                while (ancestor != null && ancestor !== contents) ancestor = ancestor.parent as? View
                if (ancestor === contents) applyBarEffect(view, null, 0, density)
            }
        }
        if (!style.hasShadows) {
            if (label == null) {
                applyBarEffect(contents, tint, 0, density)
                return
            }
            applyBarEffect(label, style.barTint(night, true), 0, density)
            var child: View = label
            while (child !== contents) {
                val group = child.parent as? ViewGroup ?: break
                for (i in 0 until group.childCount) {
                    val sibling = group.getChildAt(i)
                    if (sibling !== child) applyBarEffect(sibling, tint, 0, density)
                }
                child = group
            }
            return
        }

        // Stop at stable groups so changing notification counts and signal levels need no rebinding.
        // Split the battery down to its inside label to preserve its contrasting foreground.
        fun visit(v: View) {
            val name = idName(v)
            if (name == "statusIcons" && statusSlots.add(v)) {
                // SystemUI can insert new slots after inflation, e.g. when joining Wi-Fi.
                v.addOnLayoutChangeListener { slots, _, _, _, _, _, _, _, _ ->
                    guard("statusBar.slots") {
                        if (GlassSettings.config.statusBar.hasShadows && slots.isAttachedToWindow) {
                            bindBarContents(contents)
                        }
                    }
                }
            }
            val strength = when {
                v === label -> style.indicatorShadow
                name == "notification_icon_area" || name == "notificationIcons" -> style.iconShadow
                name == "speed_view_group" || v is android.widget.TextView -> style.textShadow
                name == "wifi_combo" || name == "mobile_combo" || v !is ViewGroup -> style.indicatorShadow
                else -> null
            }
            val color = if (v === label) style.barTint(night, true) else tint
            if (strength != null) {
                applyBarEffect(v, color, strength, density)
            } else if (v is ViewGroup) {
                for (i in 0 until v.childCount) visit(v.getChildAt(i))
            }
        }
        visit(contents)
    }

    private fun applyBarEffect(view: View, tint: Int?, shadow: Int, density: Float) {
        val previous = barEffects[view]
        if (previous == null && tint == null && shadow == 0) return
        val desired = BarEffect(tint, shadow, density)
        if (previous == desired) return
        val foreground = tint?.let {
            RenderEffect.createColorFilterEffect(PorterDuffColorFilter(it, PorterDuff.Mode.SRC_ATOP))
        }
        view.setRenderEffect(StatusBarShadow.effect(shadow, density, foreground))
        if (tint == null && shadow == 0) barEffects.remove(view) else barEffects[view] = desired
    }

    private fun resolveFields(cl: ClassLoader) {
        val nicCls = XposedHelpers.findClassIfExists(NIC_CLASS, cl)
        if (nicCls != null) {
            fNicIconStates = XposedHelpers.findFieldIfExists(nicCls, "mIconStates")
            fNicMaxIcons = XposedHelpers.findFieldIfExists(nicCls, "mMaxIcons")
            fNicIconSize = XposedHelpers.findFieldIfExists(nicCls, "mIconSize")
            fNicDotPadding = XposedHelpers.findFieldIfExists(nicCls, "mDotPadding")
            fNicShowingDot = XposedHelpers.findFieldIfExists(nicCls, "mIsShowingOverflowDot")
            mNicGetLeftBound = runCatching { nicCls.getDeclaredMethod("getLeftBound").apply { isAccessible = true } }.getOrNull()
            mNicGetRightBound = runCatching { nicCls.getDeclaredMethod("getRightBound").apply { isAccessible = true } }.getOrNull()
            mNicUpdateState = runCatching { nicCls.getDeclaredMethod("updateState").apply { isAccessible = true } }.getOrNull()
        }

        val stateCls = XposedHelpers.findClassIfExists(ICON_STATE_CLASS, cl)
        if (stateCls != null) {
            fStateVisibleState = XposedHelpers.findFieldIfExists(stateCls, "visibleState")
            fStateIconAppear = XposedHelpers.findFieldIfExists(stateCls, "iconAppearAmount")
            fStateXTranslation = XposedHelpers.findFieldIfExists(stateCls, "mXTranslation")
            mStateSetXTranslation = runCatching {
                stateCls.getMethod("setXTranslation", Float::class.javaPrimitiveType)
            }.getOrNull()
        }

        val sbiCls = XposedHelpers.findClassIfExists(SBI_CLASS, cl)
        if (sbiCls != null) {
            fSbiVisibleState = XposedHelpers.findFieldIfExists(sbiCls, "mVisibleState")
            fSbiDotAppear = XposedHelpers.findFieldIfExists(sbiCls, "mDotAppearAmount")
            fSbiIconAppear = XposedHelpers.findFieldIfExists(sbiCls, "mIconAppearAmount")
            fSbiDecorColor = XposedHelpers.findFieldIfExists(sbiCls, "mDecorColor")
            fSbiCurrentColor = XposedHelpers.findFieldIfExists(sbiCls, "mCurrentSetColor")
            fSbiStaticColor = XposedHelpers.findFieldIfExists(sbiCls, "mStaticDrawableColor")
            fSbiSlot = XposedHelpers.findFieldIfExists(sbiCls, "mSlot")
            fSbiNotif = XposedHelpers.findFieldIfExists(sbiCls, "mNotification")
        }

        val battCls = XposedHelpers.findClassIfExists(BATTERY_CLASS, cl)
        batteryCls = battCls
        if (battCls != null) {
            fBattLevel = XposedHelpers.findFieldIfExists(battCls, "mBateryLevel")
            fBattCharging = XposedHelpers.findFieldIfExists(battCls, "mIsCharing")
            fBattPowerSave = XposedHelpers.findFieldIfExists(battCls, "mIsPowerSave")
            fBattStatusBarColor = XposedHelpers.findFieldIfExists(battCls, "mStatusBarColor")
            fBattContentColor = XposedHelpers.findFieldIfExists(battCls, "mContentColor")
        }
    }

    private fun hookNotificationContainer(cl: ClassLoader) {
        val nicCls = XposedHelpers.findClassIfExists(NIC_CLASS, cl) ?: return
        if (fStateVisibleState == null || fNicIconStates == null) return
        XposedHelpers.findAndHookMethod(
            nicCls, "calculateIconXTranslations",
            object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) = guard("nic.calcX") {
                    val nic = p.thisObject as? ViewGroup ?: return@guard
                    if (!isStatusBarNotifContainer(nic)) return@guard
                    attachSettingsOnce(nic.context)
                    notifContainers.add(nic)
                    applyNotificationOverflow(nic)
                }
            },
        )
        guard("statusBar.maxIcons") { hookMaxIcons(nicCls) }
    }

    private fun hookMaxIcons(nicCls: Class<*>) {
        XposedHelpers.findAndHookMethod(
            nicCls, "setMaxIconsAmount", Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) = guard("nic.setMaxIconsAmount") {
                    val v = p.thisObject as? View ?: return@guard
                    if (!isStatusBarNotifContainer(v)) return@guard
                    attachSettingsOnce(v.context)
                    notifContainers.add(v)
                    val incoming = p.args[0] as Int
                    stockMaxIcons[v] = incoming
                    val max = GlassSettings.config.statusBar.maxNotifIcons
                    if (max != StatusBarStyle.MAX_SYSTEM) {
                        // Allow +1 so SystemUI doesn't cull the max-th icon before our overflow plan runs.
                        p.args[0] = max + 1
                    }
                }
            },
        )
    }

    private fun applyNotificationOverflow(nic: ViewGroup) {
        val style = GlassSettings.config.statusBar
        syncJoinView(nic, hideJoin = style.maxNotifIcons != StatusBarStyle.MAX_SYSTEM)
        if (style.maxNotifIcons == StatusBarStyle.MAX_SYSTEM) return

        val states = fNicIconStates?.get(nic) as? Map<*, *> ?: return
        val childCount = nic.childCount
        val dp = nic.resources.displayMetrics.density
        val rawIconSize = fNicIconSize?.getInt(nic) ?: 0
        val rawDotPad = fNicDotPadding?.getInt(nic) ?: 0
        val baseSize = if (rawIconSize > 0) rawIconSize.toFloat() else 18f * dp
        val slotW = if (style.notifPanel) maxOf(baseSize, 20f * dp) else baseSize
        val gap = (if (rawDotPad > 0) rawDotPad.toFloat() else 2f * dp).coerceAtMost(6f * dp) +
            (if (style.notifPanel) 2.5f * dp else 1.5f * dp)
        val stride = slotW + gap
        val dotW = 14f * dp

        val leftBound = runCatching { (mNicGetLeftBound?.invoke(nic) as? Float) }.getOrNull()
            ?: nic.paddingStart.toFloat()
        val rightBound = runCatching { (mNicGetRightBound?.invoke(nic) as? Float) }.getOrNull()
            ?: (nic.width - nic.paddingEnd).toFloat()
        val availW = (rightBound - leftBound).takeIf { it > 0f }
            ?: (nic.width - nic.paddingStart - nic.paddingEnd).toFloat()
        if (availW <= 0f) return

        val maxFit = (availW / stride).toInt().coerceAtLeast(0)
        val maxFitWithDots = ((availW - dotW) / stride).toInt().coerceAtLeast(0)
        val plan = StatusBarOverflow.plan(childCount, style.maxNotifIcons, maxFit, maxFitWithDots, availW >= dotW)
        val isRtl = nic.layoutDirection == View.LAYOUT_DIRECTION_RTL

        for (i in 0 until childCount) {
            val child = nic.getChildAt(i) ?: continue
            val st = states[child] ?: continue
            notifIconViews.add(child)
            when {
                i < plan.shownIcons -> {
                    fStateVisibleState?.setInt(st, STATE_ICON)
                    fStateIconAppear?.setFloat(st, 1f)
                    val x = if (isRtl) rightBound - slotW - i * stride else leftBound + i * stride
                    setStateXTranslation(st, x)
                }
                i == plan.shownIcons && plan.showThreeDots -> {
                    fStateVisibleState?.setInt(st, STATE_DOT)
                    fStateIconAppear?.setFloat(st, 0f)
                    val center = if (isRtl) rightBound - i * stride - dotW / 2f else leftBound + i * stride + dotW / 2f
                    val x = center - child.width / 2f
                    setStateXTranslation(st, x)
                }
                else -> {
                    fStateVisibleState?.setInt(st, STATE_HIDDEN)
                }
            }
        }
        fNicShowingDot?.setBoolean(nic, plan.showThreeDots)
    }

    private fun setStateXTranslation(state: Any, x: Float) {
        val m = mStateSetXTranslation
        if (m != null) {
            m.invoke(state, x)
        } else {
            fStateXTranslation?.setFloat(state, x)
        }
    }

    private fun syncJoinView(nic: ViewGroup, hideJoin: Boolean) {
        val parent = nic.parent as? ViewGroup ?: return
        for (i in 0 until parent.childCount) {
            val ch = parent.getChildAt(i) ?: continue
            if (idName(ch) == "ll_notification_icon_join") {
                if (hideJoin) {
                    if (ch.visibility != View.GONE) {
                        stockVisibility[ch] = ch.visibility
                        ch.visibility = View.GONE
                    }
                    if (nic.visibility != View.VISIBLE && stockVisibility.containsKey(ch)) {
                        stockVisibility[nic] = nic.visibility
                        nic.visibility = View.VISIBLE
                    }
                } else {
                    stockVisibility.remove(ch)?.let { if (ch.visibility == View.GONE) ch.visibility = it }
                    stockVisibility.remove(nic)?.let { if (nic.visibility == View.VISIBLE) nic.visibility = it }
                }
                return
            }
        }
    }

    /** Nubia gives some notifications a separate coloured plate behind the small icon.
     * Suppress only that draw. Keeping the same background preserves padding, callbacks
     * and SystemUI's ability to recolour or reuse it when the setting changes. */
    private fun hookNotificationPlates() {
        val notification = fSbiNotif ?: return
        val iconClass = notification.declaringClass
        XposedHelpers.findAndHookMethod(GradientDrawable::class.java, "draw", Canvas::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) = guard("statusBar.plate") {
                    if (GlassSettings.config.statusBar.notifIconMode == NotifIconMode.SYSTEM) return@guard
                    val plate = p.thisObject as? GradientDrawable ?: return@guard
                    val view = plate.callback as? ImageView ?: return@guard
                    if (!iconClass.isInstance(view) || view.background !== plate) return@guard
                    if (notification.get(view) is StatusBarNotification && isStatusBarNotifContainer(view.parent as? View)) {
                        p.result = null
                    }
                }
            },
        )
    }

    private fun hookStatusBarIconView(cl: ClassLoader) {
        val sbiCls = XposedHelpers.findClassIfExists(SBI_CLASS, cl) ?: return
        XposedHelpers.findAndHookMethod(
            sbiCls, "onDraw", Canvas::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) = guard("sbi.onDraw.before") {
                    val v = p.thisObject as? View ?: return@guard
                    val canvas = p.args[0] as? Canvas ?: return@guard
                    val style = GlassSettings.config.statusBar
                    if (!style.isActive) return@guard
                    val sbn = fSbiNotif?.get(v) as? StatusBarNotification
                    if (sbn != null) {
                        handleNotifIconDraw(p, v, canvas, sbn, style)
                    } else if (style.iosStyleIcons) {
                        handleSystemSlotDraw(p, v, canvas)
                    }
                }

                override fun afterHookedMethod(p: MethodHookParam) = guard("sbi.onDraw.after") {
                    val saved = p.getObjectExtra(EXTRA_SAVED) as? Int ?: return@guard
                    val canvas = p.args[0] as? Canvas ?: return@guard
                    canvas.restoreToCount(saved)
                }
            },
        )
    }

    private fun handleNotifIconDraw(
        p: XC_MethodHook.MethodHookParam,
        v: View,
        canvas: Canvas,
        sbn: StatusBarNotification,
        style: StatusBarStyle,
    ) {
        if (!isStatusBarNotifContainer(v.parent as? View)) return
        attachSettingsOnce(v.context)
        notifIconViews.add(v)
        val w = v.width.toFloat()
        val h = v.height.toFloat()
        if (w <= 0f || h <= 0f) return

        val visibleState = fSbiVisibleState?.getInt(v) ?: STATE_ICON
        val dotAppear = fSbiDotAppear?.getFloat(v) ?: 0f
        val iconAppear = fSbiIconAppear?.getFloat(v) ?: 1f
        val decorColor = resolveDecorColor(v)
        val dp = v.resources.displayMetrics.density

        // Three-dot overflow indicator.
        if ((visibleState == STATE_DOT || (dotAppear > 0.01f && iconAppear <= 0.01f)) && style.maxNotifIcons >= 0) {
            val a = if (dotAppear > 0.01f) dotAppear.coerceIn(0f, 1f) else 1f
            IosStatusBarGlyphs.drawThreeDots(canvas, w * 0.5f, h * 0.5f, 1.55f * dp, 4.4f * dp, decorColor, a)
            p.result = null
            return
        }

        if (iconAppear <= 0.01f) return
        if (style.notifIconMode == NotifIconMode.SYSTEM && !style.notifPanel) return

        val maxSide = if (style.notifPanel) 19f * dp else 16f * dp
        val side = min(min(w, h) * 0.85f, maxSide) * iconAppear
        if (side < 2f) return
        val cx = w * 0.5f
        val cy = h * 0.5f
        drawRect.set(cx - side * 0.5f, cy - side * 0.5f, cx + side * 0.5f, cy + side * 0.5f)

        if (style.notifPanel) {
            IosStatusBarGlyphs.drawNotifPanel(canvas, drawRect, decorColor, iconAppear)
        }

        iconRect.set(drawRect)
        if (style.notifPanel) {
            val inset = side * 0.14f
            iconRect.inset(inset, inset)
        }

        when (style.notifIconMode) {
            NotifIconMode.APP_ICON -> {
                val pkg = sbn.packageName
                val key = "$pkg:${style.notifPanel}"
                val bmp = appIconCache.get(key)
                when {
                    bmp != null && bmp !== NONE && !bmp.isRecycled -> {
                        bitmapPaint.alpha = (iconAppear * 255f + 0.5f).toInt().coerceIn(0, 255)
                        canvas.drawBitmap(bmp, null, iconRect, bitmapPaint)
                        p.result = null
                        return
                    }
                    bmp === NONE -> {
                        if (style.notifPanel) scaleStockIcon(p, canvas, cx, cy, 0.72f)
                    }
                    else -> {
                        if (pkg != null) enqueueAppIconLoad(v, pkg, key, style.notifPanel)
                        if (style.notifPanel) scaleStockIcon(p, canvas, cx, cy, 0.72f)
                    }
                }
            }
            NotifIconMode.MONOCOLOR -> {
                val smallIcon = sbn.notification?.smallIcon
                val key = smallIcon?.let {
                    val id = if (it.type == android.graphics.drawable.Icon.TYPE_RESOURCE) it.resId else it.hashCode()
                    "${sbn.user.hashCode()}:${sbn.packageName}:${it.type}:$id"
                }
                val bmp = if (key != null) smallIconCache.get(key) else null
                when {
                    bmp != null && bmp !== NONE && !bmp.isRecycled -> {
                        // The parent blends the tint once. Retain per-icon tint on ROMs without that parent.
                        val color = if (barEffects.isEmpty() || !hasTintedParent(v)) {
                            style.monoColor(decorColor, GlassSettings.isNight(v.context))
                        } else decorColor
                        if (monoFilter == null || lastMonoColor != color) {
                            lastMonoColor = color
                            monoFilter = PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN)
                        }
                        monoPaint.colorFilter = monoFilter
                        monoPaint.alpha = (iconAppear * 255f + 0.5f).toInt().coerceIn(0, 255)
                        canvas.drawBitmap(bmp, null, iconRect, monoPaint)
                        p.result = null
                        return
                    }
                    bmp === NONE -> {
                        if (style.notifPanel) scaleStockIcon(p, canvas, cx, cy, 0.72f)
                    }
                    else -> {
                        if (smallIcon != null && key != null) {
                            enqueueSmallIconLoad(v, key, smallIcon)
                        }
                        if (style.notifPanel) scaleStockIcon(p, canvas, cx, cy, 0.72f)
                    }
                }
            }
            NotifIconMode.SYSTEM -> {
                // Panel-only: scale stock icon down cleanly so it fits inside the panel.
                scaleStockIcon(p, canvas, cx, cy, 0.72f)
            }
        }
    }

    private fun scaleStockIcon(p: XC_MethodHook.MethodHookParam, canvas: Canvas, cx: Float, cy: Float, factor: Float) {
        val save = canvas.save()
        canvas.scale(factor, factor, cx, cy)
        p.setObjectExtra(EXTRA_SAVED, save)
    }

    private fun handleSystemSlotDraw(p: XC_MethodHook.MethodHookParam, v: View, canvas: Canvas) {
        val slot = fSbiSlot?.get(v) as? String ?: return
        val visibleState = fSbiVisibleState?.getInt(v) ?: STATE_ICON
        val iconAppear = fSbiIconAppear?.getFloat(v) ?: 1f
        if (visibleState != STATE_ICON || iconAppear <= 0.01f) return
        attachSettingsOnce(v.context)
        systemIconViews.add(v)

        val w = v.width.toFloat()
        val h = v.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val dp = v.resources.displayMetrics.density
        val iconH = min(h * 0.72f, 16f * dp)
        val iconW = min(w * 0.92f, iconH * 1.5f)
        val cx = w * 0.5f
        val cy = h * 0.5f
        drawRect.set(cx - iconW * 0.5f, cy - iconH * 0.5f, cx + iconW * 0.5f, cy + iconH * 0.5f)
        val tint = resolveSystemTint(v)
        if (IosStatusBarGlyphs.drawSystemSlot(canvas, drawRect, slot, tint, GlassSettings.config.statusBar.symbolWeight)) {
            p.result = null
        }
    }

    private fun hookSignalImageViews() {
        XposedHelpers.findAndHookMethod(
            ImageView::class.java, "setImageResource", Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) = guard("iv.setImageResource") {
                    val v = p.thisObject as? ImageView ?: return@guard
                    if (v.id == View.NO_ID) return@guard
                    val name = idName(v) ?: return@guard
                    if (name == "mobile_signal" && hasAncestorNamed(v, "ModernStatusBarMobileView")) {
                        attachSettingsOnce(v.context)
                        trackMobile(v)
                        val resId = p.args[0] as Int
                        val entry = if (resId != 0) runCatching { v.resources.getResourceEntryName(resId) }.getOrNull() else null
                        mobileLevels[v] = StatusBarSignalParser.parseMobileLevel(entry)
                    } else if (name == "wifi_signal" && hasAncestorNamed(v, "ModernStatusBarWifiView")) {
                        attachSettingsOnce(v.context)
                        wifiViews.add(v)
                        val resId = p.args[0] as Int
                        val entry = if (resId != 0) runCatching { v.resources.getResourceEntryName(resId) }.getOrNull() else null
                        wifiLevels[v] = StatusBarSignalParser.parseWifiLevel(entry)
                    }
                }
            },
        )

        XposedHelpers.findAndHookMethod(
            ImageView::class.java, "setImageDrawable", Drawable::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) = guard("iv.setImageDrawable") {
                    val v = p.thisObject as? ImageView ?: return@guard
                    if (v.id == View.NO_ID) return@guard
                    val name = idName(v) ?: return@guard
                    val d = p.args[0] as? Drawable
                    if (name == "mobile_signal" && hasAncestorNamed(v, "ModernStatusBarMobileView")) {
                        attachSettingsOnce(v.context)
                        trackMobile(v)
                        if (d != null && d.javaClass.simpleName.contains("SignalDrawable")) {
                            // AOSP SignalDrawable packs level in low 8 bits when valid.
                            val raw = d.level and 0xFF
                            mobileLevels[v] = raw.coerceIn(0, 4)
                        } else if (!mobileLevels.containsKey(v)) {
                            mobileLevels[v] = 4
                        }
                    } else if (name == "wifi_signal" && hasAncestorNamed(v, "ModernStatusBarWifiView")) {
                        attachSettingsOnce(v.context)
                        wifiViews.add(v)
                        // A drawable binding has no resource name. Leave unknown levels to SystemUI.
                        wifiLevels.remove(v)
                    }
                }
            },
        )

        XposedHelpers.findAndHookMethod(
            ImageView::class.java, "onDraw", Canvas::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) = guard("iv.onDraw") {
                    if (!GlassSettings.config.statusBar.iosStyleIcons) return@guard
                    val v = p.thisObject as? ImageView ?: return@guard
                    val isBattery = batteryCls?.isInstance(v) == true
                    if (isBattery) {
                        attachSettingsOnce(v.context)
                        batteryViews.add(v)
                        handleBatteryDraw(p, v)
                        return@guard
                    }
                    if (wifiSignalId == 0) {
                        wifiActivityId = v.resources.getIdentifier("wifi_inout", "id", SYSTEMUI)
                        wifiSignalId = v.resources.getIdentifier("wifi_signal", "id", SYSTEMUI).takeIf { it != 0 } ?: View.NO_ID
                        mobileTypeId = v.resources.getIdentifier("mobile_type", "id", SYSTEMUI).takeIf { it != 0 } ?: View.NO_ID
                    }
                    // The host overlays traffic arrows on the right arc of the replacement symbol.
                    if (v.id == wifiActivityId && wifiActivityId != 0 && hasAncestorNamed(v, "ModernStatusBarWifiView")) {
                        overlayViews.add(v)
                        p.result = null
                        return@guard
                    }
                    if (v.id == mobileTypeId && mobileTypeId != View.NO_ID && hasAncestorNamed(v, "ModernStatusBarMobileView")) {
                        overlayViews.add(v)
                        val canvas = p.args[0] as? Canvas ?: return@guard
                        // Nubia overlays the type artwork on the full signal frame. Keep its left anchor.
                        val save = canvas.save()
                        p.setObjectExtra(EXTRA_SAVED, save)
                        canvas.scale(0.62f, 0.62f, 0f, v.height * 0.5f)
                        return@guard
                    }
                    if (v.id == wifiSignalId && wifiSignalId != View.NO_ID && !wifiViews.contains(v) &&
                        hasAncestorNamed(v, "ModernStatusBarWifiView")) {
                        wifiViews.add(v)
                    }
                    val isMobile = mobileViews.contains(v)
                    val isWifi = !isMobile && wifiViews.contains(v)
                    if (!isMobile && !isWifi) return@guard
                    if (isMobile && collapsedWidths.isNotEmpty() &&
                        collapsedWidths.containsKey(ancestorNamed(v, "ModernStatusBarMobileView"))) {
                        p.result = null
                        return@guard
                    }
                    val canvas = p.args[0] as? Canvas ?: return@guard
                    val left = v.paddingLeft.toFloat()
                    val top = v.paddingTop.toFloat()
                    val right = (v.width - v.paddingRight).toFloat()
                    val bottom = (v.height - v.paddingBottom).toFloat()
                    val w = right - left
                    val h = bottom - top
                    if (w < 4f || h < 4f) return@guard
                    val dp = v.resources.displayMetrics.density
                    val tint = v.imageTintList?.defaultColor?.takeIf { Color.alpha(it) > 0 }
                        ?: if (GlassSettings.isNight(v.context)) Color.WHITE else 0xD9000000.toInt()

                    if (isMobile) {
                        val level = mobileLevel(v)
                        val secondary = secondaryLevels[v]
                        val glyphH = min(h * 0.72f, 12.5f * dp)
                        val hasTypeOverlay = hasVisibleMobileTypeSibling(v)
                        val glyphW = min(w * (if (hasTypeOverlay) 0.62f else 0.92f), glyphH * 1.45f)
                        val bx = if (hasTypeOverlay) right - glyphW - dp else left + (w - glyphW) * 0.5f
                        val by = top + (h - glyphH) * 0.5f
                        drawRect.set(bx, by, bx + glyphW, by + glyphH)
                        IosStatusBarGlyphs.drawMobileSignal(canvas, drawRect, level, tint, secondary, GlassSettings.config.statusBar.symbolWeight)
                    } else {
                        val level = wifiLevels[v] ?: v.drawable?.level?.takeIf { it in 1..4 } ?: return@guard
                        val glyphH = min(h * 0.74f, 13f * dp)
                        val glyphW = min(w * 0.92f, glyphH * 1.37f)
                        val bx = left + (w - glyphW) * 0.5f
                        val by = top + (h - glyphH) * 0.5f
                        drawRect.set(bx, by, bx + glyphW, by + glyphH)
                        IosStatusBarGlyphs.drawWifiSignal(canvas, drawRect, level, tint, GlassSettings.config.statusBar.symbolWeight)
                    }
                    p.result = null
                }

                override fun afterHookedMethod(p: MethodHookParam) = guard("mobile.type.restore") {
                    val save = p.getObjectExtra(EXTRA_SAVED) as? Int ?: return@guard
                    (p.args[0] as Canvas).restoreToCount(save)
                }
            },
        )
    }

    private fun mobileLevel(v: ImageView): Int {
        val d = v.drawable
        // SignalDrawable can change level without replacing the drawable.
        return if (d != null && d.javaClass.simpleName.contains("SignalDrawable")) {
            (d.level and 0xff).coerceAtMost(4)
        } else mobileLevels[v] ?: 4
    }

    private fun trackMobile(v: ImageView) {
        if (!mobileViews.add(v)) return
        val watcher = MobileWatcher(v)
        v.addOnAttachStateChangeListener(watcher)
        if (v.isAttachedToWindow) watcher.onViewAttachedToWindow(v)
    }

    /** Pair only visible sibling slots. Separate status bars (e.g. lock screen) must never share a SIM. */
    private inner class MobileWatcher(private val signal: ImageView) :
        View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener {
        private var host: View? = null

        override fun onViewAttachedToWindow(v: View) = guard("mobile.attach") {
            host = ancestorNamed(signal, "ModernStatusBarMobileView") ?: return@guard
            v.viewTreeObserver.addOnPreDrawListener(this)
        }

        override fun onViewDetachedFromWindow(v: View) = guard("mobile.detach") {
            v.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
            host?.let { setCollapsed(it, false) }
            secondaryLevels.remove(signal)
            host = null
        }

        override fun onPreDraw(): Boolean {
            guard("mobile.pair") {
                val slot = host ?: return@guard
                if (!GlassSettings.config.statusBar.iosStyleIcons) return@guard
                val group = slot.parent as? ViewGroup
                var second: Int? = null
                var collapse = false
                if (group != null && signal.isShown &&
                    signal.drawable != null && slot.alpha > 0f && signal.alpha > 0f) {
                    for (other in mobileViews) {
                        if (other === signal || other !is ImageView || !other.isShown ||
                            other.drawable == null || other.alpha <= 0f) continue
                        val peer = ancestorNamed(other, "ModernStatusBarMobileView") ?: continue
                        if (peer === slot || peer.parent !== group || peer.alpha <= 0f) continue
                        // With more than two active slots leave the host layout intact.
                        if (second != null || collapse) {
                            second = null
                            collapse = false
                            break
                        }
                        if (group.indexOfChild(slot) < group.indexOfChild(peer)) {
                            second = mobileLevel(other)
                        } else {
                            collapse = true
                        }
                    }
                }
                if (secondaryLevels[signal] != second) {
                    if (second == null) secondaryLevels.remove(signal) else secondaryLevels[signal] = second
                    signal.invalidate()
                }
                val wasCollapsed = collapsedWidths.containsKey(slot)
                setCollapsed(slot, collapse)
                if (wasCollapsed != collapsedWidths.containsKey(slot)) signal.invalidate()
            }
            return true
        }
    }

    private fun setCollapsed(slot: View, collapse: Boolean) {
        val params = slot.layoutParams ?: return
        if (collapse) {
            if (params.width == 0) return
            collapsedWidths[slot] = params.width
            params.width = 0
        } else {
            val saved = collapsedWidths.remove(slot) ?: return
            if (params.width != 0) return
            params.width = saved
        }
        slot.layoutParams = params
    }

    private fun hookBatteryView(cl: ClassLoader) {
        val battCls = batteryCls ?: XposedHelpers.findClassIfExists(BATTERY_CLASS, cl) ?: return
        // MFVBatteryMeterView inherits ImageView.onDraw (handled in hookSignalImageViews).
        // Hook updateBattery to hide its stock capsule background when iOS style is active.
        XposedHelpers.findAndHookMethod(
            battCls, "updateBattery",
            object : XC_MethodHook() {
                override fun afterHookedMethod(p: MethodHookParam) = guard("battery.updateBattery") {
                    val v = p.thisObject as? View ?: return@guard
                    attachSettingsOnce(v.context)
                    batteryViews.add(v)
                    v.background?.let { stockBatteryBg[v] = it }
                    if (GlassSettings.config.statusBar.iosStyleIcons && v.background != null) {
                        v.background = null
                    }
                    v.invalidate()
                }
            },
        )
    }

    private fun handleBatteryDraw(p: XC_MethodHook.MethodHookParam, v: View) {
        val canvas = p.args[0] as? Canvas ?: return
        val left = v.paddingLeft.toFloat()
        val top = v.paddingTop.toFloat()
        val right = (v.width - v.paddingRight).toFloat()
        val bottom = (v.height - v.paddingBottom).toFloat()
        val w = right - left
        val h = bottom - top
        if (w < 6f || h < 6f) return
        val dp = v.resources.displayMetrics.density

        val level = fBattLevel?.getInt(v) ?: 50
        val charging = fBattCharging?.getBoolean(v) ?: false
        val powerSave = fBattPowerSave?.getBoolean(v) ?: false
        val label = insideLabel(v)
        val showPercentInside = label != null && label.visibility == View.VISIBLE
        val tint = fBattContentColor?.getInt(v)?.takeIf { Color.alpha(it) > 0 }
            ?: fBattStatusBarColor?.getInt(v)?.takeIf { Color.alpha(it) > 0 }
            ?: if (GlassSettings.isNight(v.context)) Color.WHITE else Color.BLACK

        val glyphH = min(h * 0.80f, 14f * dp)
        val glyphW = min(w * 0.94f, glyphH * 2.15f)
        val bx = left + (w - glyphW) * 0.5f
        val by = top + (h - glyphH) * 0.5f
        drawRect.set(bx, by, bx + glyphW, by + glyphH)
        val ink = if (showPercentInside) tint or Color.BLACK else tint
        IosStatusBarGlyphs.drawBattery(canvas, drawRect, level, charging, powerSave, ink, showPercentInside, GlassSettings.config.statusBar.symbolWeight)
        p.result = null
    }

    private fun hasVisibleMobileTypeSibling(mobileSignalView: View): Boolean {
        val group = mobileSignalView.parent as? ViewGroup ?: return false
        for (i in 0 until group.childCount) {
            val ch = group.getChildAt(i) ?: continue
            val n = idName(ch)
            if (n == "mobile_type_container" && ch is ViewGroup && ch.visibility == View.VISIBLE) {
                for (j in 0 until ch.childCount) {
                    val inner = ch.getChildAt(j) ?: continue
                    if (idName(inner) == "mobile_type" && inner.visibility == View.VISIBLE) return true
                }
            } else if (n == "mobile_type" && ch.visibility == View.VISIBLE) {
                return true
            }
        }
        return false
    }

    private fun insideLabel(battView: View): View? {
        val parent = battView.parent as? ViewGroup ?: return null
        for (i in 0 until parent.childCount) {
            val ch = parent.getChildAt(i) ?: continue
            if (idName(ch) == "mfv_battery_level_inside") return ch
        }
        return null
    }

    private fun hasTintedParent(view: View): Boolean {
        var parent = view.parent
        while (parent is View) {
            if (barEffects[parent]?.tint != null) return true
            parent = parent.parent
        }
        return false
    }

    private fun resolveDecorColor(v: View): Int {
        val c = fSbiDecorColor?.getInt(v) ?: 0
        if (Color.alpha(c) > 0) return c
        return if (GlassSettings.isNight(v.context)) Color.WHITE else 0xD9000000.toInt()
    }

    private fun resolveSystemTint(v: View): Int {
        val cur = fSbiCurrentColor?.getInt(v) ?: 0
        if (Color.alpha(cur) > 0) return cur
        val stat = fSbiStaticColor?.getInt(v) ?: 0
        if (Color.alpha(stat) > 0) return stat
        return resolveDecorColor(v)
    }

    private fun isStatusBarNotifContainer(v: View?): Boolean {
        v ?: return false
        isStatusBarContainerCache[v]?.let { return it }
        if (idName(v) != "notificationIcons") {
            return false
        }
        var foundArea = false
        var p: Any? = v.parent
        var depth = 0
        while (p is View && depth < 10) {
            val simple = p.javaClass.simpleName
            if (simple.contains("Shelf", ignoreCase = true) ||
                simple.contains("Keyguard", ignoreCase = true) ||
                simple.contains("Aod", ignoreCase = true)
            ) {
                isStatusBarContainerCache[v] = false
                return false
            }
            val n = idName(p)
            if (n == "notification_icon_area" || n == "status_bar_contents") {
                foundArea = true
            }
            p = p.parent
            depth++
        }
        if (foundArea && v.isAttachedToWindow) isStatusBarContainerCache[v] = true
        return foundArea
    }

    private fun hasAncestorNamed(v: View, simpleName: String) = ancestorNamed(v, simpleName) != null

    private fun ancestorNamed(v: View, simpleName: String): View? {
        var p: Any? = v.parent
        var depth = 0
        while (p is View && depth < 6) {
            if (p.javaClass.simpleName == simpleName) return p
            p = p.parent
            depth++
        }
        return null
    }

    private fun enqueueAppIconLoad(v: View, pkg: String, key: String, panel: Boolean) {
        val ctx = v.context.applicationContext
        enqueueIcon(key, appIconCache, pendingAppIcons) {
            SystemAppIcons.runUnstyled {
                val d = ctx.packageManager.getApplicationIcon(pkg)
                if (panel) rasterizeSquircle(d, ICON_PX) else foreground(d)
            }
        }
    }

    private fun enqueueSmallIconLoad(v: View, key: String, icon: android.graphics.drawable.Icon) {
        val ctx = v.context.applicationContext
        val fallback = (v as? ImageView)?.drawable?.constantState
        enqueueIcon(key, smallIconCache, pendingSmallIcons) {
            SystemAppIcons.runUnstyled {
                val d = icon.loadDrawable(ctx) ?: fallback?.newDrawable(ctx.resources) ?: return@runUnstyled null
                if (d is android.graphics.drawable.AdaptiveIconDrawable) {
                    foreground(d)?.let { return@runUnstyled it }
                }
                val raw = if (d is android.graphics.drawable.BitmapDrawable && d.bitmap?.config == Bitmap.Config.HARDWARE) {
                    val software = d.bitmap.copy(Bitmap.Config.ARGB_8888, false)
                    Bitmap.createScaledBitmap(software, ICON_PX, ICON_PX, true).copy(Bitmap.Config.ARGB_8888, true)
                } else rasterizePlain(d, ICON_PX)
                val pixels = IntArray(ICON_PX * ICON_PX)
                raw.getPixels(pixels, 0, ICON_PX, 0, 0, ICON_PX, ICON_PX)
                val mask = GlyphMath.notificationMask(pixels, ICON_PX)
                if (mask != null) raw.setPixels(mask, 0, ICON_PX, 0, 0, ICON_PX, ICON_PX)
                raw
            }
        }
    }

    private fun foreground(d: Drawable): Bitmap? {
        val layers = IconComposer.adaptiveLayers(d, ICON_PX, RectF(0f, 0f, ICON_PX.toFloat(), ICON_PX.toFloat()))
        val full = layers?.first ?: rasterizePlain(d, ICON_PX)
        return IconComposer.notificationForeground(full, layers?.second, ICON_PX)
    }

    private fun enqueueIcon(
        key: String, cache: LruCache<String, Bitmap>, pending: MutableSet<String>, load: () -> Bitmap?,
    ) {
        if (!pending.add(key)) return
        loader.execute {
            try {
                cache.put(key, load() ?: NONE)
                // Multiple notifications may be waiting for the same package.
                main.post { guard("statusBar.iconReady") { notifIconViews.forEach { it.invalidate() } } }
            } catch (t: Throwable) {
                Log.w(TAG, "Unable to load status bar icon", t)
                cache.put(key, NONE)
            } finally {
                pending.remove(key)
            }
        }
    }

    private fun rasterizePlain(d: Drawable, size: Int): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val old = d.copyBounds()
        try {
            d.setBounds(0, 0, size, size)
            d.draw(c)
        } finally {
            d.bounds = old
        }
        return out
    }

    private fun rasterizeSquircle(d: Drawable, size: Int): Bitmap {
        val raw = rasterizePlain(d, size)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = BitmapShader(raw, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val r = size * 0.235f
        c.drawRoundRect(0f, 0f, size.toFloat(), size.toFloat(), r, r, p)
        raw.recycle()
        return out
    }

    private fun onSettingsChanged() = guard("statusBar.onSettingsChanged") {
        val style = GlassSettings.config.statusBar
        for (bar in bars.keys.toList()) guard("statusBar.updateTint") { bindBarContents(bar) }
        for (nic in notifContainers.toList()) {
            val field = fNicMaxIcons
            if (field != null && fStateVisibleState != null && fNicIconStates != null) {
                val current = field.getInt(nic)
                val stock = stockMaxIcons.getOrPut(nic) { current }
                val desired = if (style.maxNotifIcons == StatusBarStyle.MAX_SYSTEM) stock else style.maxNotifIcons + 1
                if (current != desired) field.setInt(nic, desired)
            }
            if (nic is ViewGroup) {
                syncJoinView(nic, hideJoin = style.maxNotifIcons != StatusBarStyle.MAX_SYSTEM)
                runCatching { mNicUpdateState?.invoke(nic) }
                nic.requestLayout()
                nic.invalidate()
                for (i in 0 until nic.childCount) nic.getChildAt(i)?.invalidate()
            }
        }
        for (v in notifIconViews.toList()) v.invalidate()
        for (v in systemIconViews.toList()) v.invalidate()
        if (!style.iosStyleIcons) {
            collapsedWidths.keys.toList().forEach { setCollapsed(it, false) }
            secondaryLevels.clear()
        }
        for (v in overlayViews.toList()) v.invalidate()
        for (v in mobileViews.toList()) v.invalidate()
        for (v in wifiViews.toList()) v.invalidate()
        for (v in batteryViews.toList()) {
            if (style.iosStyleIcons) {
                v.background?.let { bg ->
                    stockBatteryBg[v] = bg
                    v.background = null
                }
            } else {
                stockBatteryBg[v]?.let { orig ->
                    if (v.background == null) v.background = orig
                }
            }
            v.invalidate()
        }
    }

    private fun attachSettingsOnce(ctx: Context?) {
        if (settingsAttached || ctx == null) return
        settingsAttached = true
        main.post { guard("statusBar.attachSettings") { HookSettings.attach(ctx) } }
    }

    private companion object {
        const val NIC_CLASS = "com.android.systemui.statusbar.phone.NotificationIconContainer"
        const val ICON_STATE_CLASS = "com.android.systemui.statusbar.phone.NotificationIconContainer\$IconState"
        const val SBI_CLASS = "com.android.systemui.statusbar.StatusBarIconView"
        const val BATTERY_CLASS = "com.zte.mifavor.views.MFVBatteryMeterView"

        const val STATE_ICON = 0
        const val STATE_DOT = 1
        const val STATE_HIDDEN = 2
        const val ICON_PX = 64
        const val EXTRA_SAVED = "nebula_sb_saved"

        val NONE: Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ALPHA_8)
    }
}
