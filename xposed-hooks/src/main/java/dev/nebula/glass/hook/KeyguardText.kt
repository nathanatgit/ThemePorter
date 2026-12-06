package dev.nebula.glass.hook

import dev.nebula.glass.hook.xp.XposedBridge
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.util.Log
import android.view.View
import android.view.ViewParent
import android.widget.TextView
import dev.nebula.glass.hook.xp.IXposedHookLoadPackage
import dev.nebula.glass.hook.xp.XC_MethodHook
import dev.nebula.glass.hook.xp.XposedHelpers
import dev.nebula.glass.hook.xp.XC_LoadPackage
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlassTextHost
import dev.nebula.glass.Surface
import dev.nebula.glass.WallpaperBackdrop
import java.util.Collections
import java.util.WeakHashMap

/**
 * Glass clock digits and date/lunar texts on the live lock screen (SystemUI `NotificationShade`).
 *
 * The host TextView keeps its layout, time updates and accessibility. Only `TextView.onDraw` is
 * intercepted, and only for bound instances: the glass glyphs are drawn by [GlassText] and the
 * stock draw is skipped. Whenever glass cannot draw (SDF still building, API < 33, shader failure,
 * live wallpaper) the stock text is drawn, so the clock is never blank.
 *
 * Targets, by id under `keyguard_clock_container` / `LockScreenClock*` (docs/reference/nebulaos/lockscreen-trace):
 * `clock_view` (mifavor TextClock), `date_view` (DateView), `lunar_date_widget_horiz`.
 * The editor activity is left alone (different window and backdrop).
 *
 * Switch: adb shell am broadcast -a com.nathanhanapps.nebulacolorize.KEYGUARDTEXT --es mode glass|stock
 */
class KeyguardText : IXposedHookLoadPackage {
    private var enabled = true
    private val glass = GlassTextHost()
    private val checked = WeakHashMap<TextView, Boolean>()
    private val live: MutableSet<TextView> = Collections.newSetFromMap(WeakHashMap())
    private var switchRegistered = false
    private var listening = false

    override fun handleLoadPackage(app: XC_LoadPackage.LoadPackageParam) {
        if (app.packageName != SYSTEMUI || app.processName != SYSTEMUI) return
        if (installed) return   // SystemUI calls this twice, the second time with another classloader
        installed = true
        HookSettings.load()
        GlassSettings.addListener { for (t in live.toList()) t.postInvalidate() }
        dev.nebula.glass.LightSourceController.addRedraw { for (t in live.toList()) t.invalidate() }
        try {
            XposedHelpers.findAndHookMethod(TextView::class.java, "onDraw", Canvas::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    val tv = p.thisObject as TextView
                    val style = GlassSettings[Surface.LOCK_CLOCK, tv.context]
                    try {
                        val glassy = enabled && style.enabled && isTarget(tv)
                        val filterTint = activeFilterTint(tv)
                        // The resized clock draws with or without glass, and in the editor too.
                        if (LockClock.draw(tv, p.args[0] as Canvas, if (glassy) style else null, glass, filterTint) { source(tv) }) {
                            p.result = null
                            return
                        }
                        if (!glassy) return
                        val morph = LockClock.aod
                        if (morph > 0f && activityOf(tv.context) == null) {
                            // Lock -> AOD morph: glass fades into Nubia's own ink, which it turns AOD white.
                            val canvas = p.args[0] as Canvas
                            LockClock.fadeGlass(canvas, morph) {
                                glass.draw(tv, canvas, source(tv), style, neutral = true, filterTint = filterTint)
                            }
                            val a = LockClock.stockAlpha(morph)
                            val saved = XposedHelpers.getIntField(tv, "mCurTextColor")
                            p.setObjectExtra("savedColor", saved)
                            XposedHelpers.setIntField(tv, "mCurTextColor",
                                (((saved ushr 24) * a).toInt().coerceIn(0, 255) shl 24) or (saved and 0xFFFFFF))
                            return
                        }
                        if (glass.draw(tv, p.args[0] as Canvas, source(tv), style, neutral = true, filterTint = filterTint)) {
                            p.result = null
                            return
                        }
                        // While a resized text's SDF is baking mid-drag, draw crisp translucent white/tinted text so size updates at 120 fps.
                        val fallbackColor = (if (style.tinted) style.color else (filterTint ?: android.graphics.Color.WHITE))
                        val saved = XposedHelpers.getIntField(tv, "mCurTextColor")
                        p.setObjectExtra("savedColor", saved)
                        XposedHelpers.setIntField(tv, "mCurTextColor", (0xCC shl 24) or (fallbackColor and 0x00FFFFFF))
                    } catch (t: Throwable) { Log.e(TAG, "keyguard text", t) }
                }
                override fun afterHookedMethod(p: MethodHookParam) {
                    val saved = p.getObjectExtra("savedColor") as? Int ?: return
                    try { XposedHelpers.setIntField(p.thisObject, "mCurTextColor", saved) } catch (_: Throwable) {}
                }
            })
            Log.i(TAG, "keyguard text hook installed")
        } catch (t: Throwable) {
            Log.e(TAG, "keyguard text hook failed", t)
        }
        // Nubia's one-shot lock <-> AOD morph scales the clock block onto the AOD clock, which it
        // places on the clock TextView's stock digits: the resized / glass digits follow ([LockClock.aod]).
        try {
            val feature = XposedHelpers.findClass("com.zte.feature.keyguard.MfvKeyguardFeature", app.classLoader)
            val hooks = XposedBridge.hookAllMethods(feature, "updateClockPropertyNew", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try {
                        val f = p.args.getOrNull(3) as? Float ?: return
                        val wake = p.args.getOrNull(12) as? Boolean ?: false
                        val before = LockClock.aod
                        LockClock.onNubiaMorph(f, wake)
                        if (LockClock.aod != before) for (t in live.toList()) t.invalidate()
                        registerWake(p.args.getOrNull(1) as? View)
                    } catch (t: Throwable) { Log.e(TAG, "lock aod morph", t) }
                }
            })
            Log.i(TAG, "lock aod morph hook: ${hooks.size}")
        } catch (t: Throwable) {
            Log.e(TAG, "lock aod morph hook failed", t)
        }
        // Nubia's lock-screen magazine (swipe left) shows pictures over the lock wallpaper without setting
        // it: hand its page views to the lock backdrop so every lock glass refracts the picture on screen.
        try {
            XposedHelpers.findAndHookMethod(android.widget.ImageView::class.java, "setImageDrawable",
                android.graphics.drawable.Drawable::class.java, object : XC_MethodHook() {
                    override fun afterHookedMethod(p: MethodHookParam) {
                        val v = p.thisObject as android.widget.ImageView
                        if (!v.javaClass.name.endsWith(MAGAZINE_VIEW)) return
                        try {
                            WallpaperBackdrop.sharedLock(v.context).trackScene(v)
                            if (tracked.add(v)) Log.i(TAG, "lock magazine page tracked (${tracked.size})")
                        } catch (t: Throwable) { Log.e(TAG, "lock magazine", t) }
                    }
                })
        } catch (t: Throwable) {
            Log.e(TAG, "lock magazine hook failed", t)
        }
    }

    private val tracked: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())

    private fun isTarget(tv: TextView): Boolean {
        checked[tv]?.let { return it }
        if (!tv.isAttachedToWindow) return false
        var ok = false
        val id = idName(tv)
        // Every text clock style's digits (default, incarnation, horizontal, vertical, clip), the
        // calendar lines, and the custom text under the clock ("owner_info").
        // Not the editor's style thumbnails: they stay stock ([GlassTextHost.inList]).
        val wanted = (id in IDS || tv is android.widget.TextClock) && !GlassTextHost.inList(tv)
        // AOD lives in its own DecorView window: leave it stock. Nubia's editor shows the lock
        // screen full size over the same wallpaper, so it gets glass too (user request 2026-11-24).
        val activity = activityOf(tv.context)
        val host = if (activity == null) tv.rootView.javaClass.simpleName.startsWith("NotificationShade")
            else activity.javaClass.name == LockEditor.ACTIVITY
        if (wanted && host) {
            var p: ViewParent? = tv.parent
            while (p != null) {
                if (p is View && (idName(p) in CONTAINERS ||
                        p.javaClass.name.contains("LockScreenClock") || p.javaClass.simpleName == "ClockStatusView")) { ok = true; break }
                p = p.parent
            }
        }
        checked[tv] = ok
        if (ok) {
            live.add(tv)
            registerSwitch(tv.context.applicationContext)
            HookSettings.attach(tv.context)
            Log.i(TAG, "keyguard text bound: ${tv.javaClass.simpleName}#$id")
        }
        return ok
    }

    private fun source(v: View): WallpaperBackdrop {
        val b = WallpaperBackdrop.sharedLock(v.context)
        if (!listening) {
            listening = true
            b.addListener { for (t in live.toList()) t.postInvalidate() }
        }
        return b
    }

    private fun registerSwitch(ctx: Context) {
        if (switchRegistered) return
        switchRegistered = true
        ctx.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                enabled = when (i.getStringExtra("mode")) { "glass" -> true; "stock" -> false; else -> return }
                for (t in live.toList()) t.postInvalidate()
                Log.i(TAG, "keyguard text mode=${if (enabled) "glass" else "stock"}")
            }
        }, IntentFilter(SWITCH), android.Manifest.permission.DUMP, null, Context.RECEIVER_EXPORTED)
    }

    private var wakeRegistered = false

    /**
     * After the sleep morph the clock stays parked on the AOD spot (Nubia's end reset would pop it
     * back to full size behind the AOD). Nubia's wake morph takes it from there; a wake without it,
     * or an unlock, returns it to the lock size.
     */
    private fun registerWake(v: View?) {
        if (wakeRegistered || v == null) return
        wakeRegistered = true
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val release = Runnable { if (LockClock.unpark()) for (t in live.toList()) t.invalidate() }
        v.context.applicationContext.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                main.removeCallbacks(release)
                if (i.action == Intent.ACTION_USER_PRESENT) main.post(release) else main.postDelayed(release, 900)
            }
        }, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT) })
    }

    private fun activityOf(c0: Context): Activity? {
        var c: Context? = c0
        while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
        return null
    }

    private fun activeFilterTint(tv: TextView): Int? {
        val act = activityOf(tv.context)
        val layout = if (act != null && act.javaClass.name == LockEditor.ACTIVITY) {
            LockEditor.currentDraft(act) ?: GlassSettings.config.lock
        } else GlassSettings.config.lock
        return dev.nebula.glass.WallpaperFilter.textTint(layout.filterMode, layout.filterColor)
    }

    private fun idName(v: View): String? = GlassTextHost.idName(v)

    companion object {
        private const val TAG = "NebulaGlass"
        private var installed = false
        private const val SYSTEMUI = "com.android.systemui"
        const val SWITCH = "${GlassSettings.PKG}.KEYGUARDTEXT"
        /** `com.zte.mfvkeyguard.lockView` in SystemUI's MFVKeyguardPlayer plugin, `com.zte.lockscreen.base.lockView` in the stand-alone app. */
        private const val MAGAZINE_VIEW = ".lockView.CustomImageView"
        private val IDS = setOf(
            "clock_view", "date_view", "lunar_date_widget_horiz", "lunar_date_widget", "owner_info",
            "hours", "minute", "month", "day", "clock_hour_view", "clock_minute_view",
        )
        private val CONTAINERS = setOf("keyguard_clock_container", "clock_status_view", "keyguard_status_view")
    }
}
