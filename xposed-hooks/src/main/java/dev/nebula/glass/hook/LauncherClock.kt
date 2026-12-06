package dev.nebula.glass.hook

import dev.nebula.glass.hook.Host.LAUNCHER
import dev.nebula.glass.hook.Host.TAG
import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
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
 * Glass digits and date on Nubia's home-screen clock widget, the same look as the lock-screen clock
 * ([KeyguardText]). The widget is RemoteViews inflated in the launcher: two TextClocks,
 * `appwidget_text_time_mfvclr` and `appwidget_text_day_week_mfvclr`, under an AppWidgetHostView.
 *
 * The widget moves with workspace pages while the wallpaper does not, so a pre-draw check
 * re-records a bound clock whenever its screen position changes (as the folder tiles do).
 * Drag shadows and previews draw on software canvases, where glass declines and stock is drawn.
 *
 * Switch: adb shell am broadcast -a com.nathanhanapps.nebulacolorize.CLOCKWIDGET --es mode glass|stock
 */
class LauncherClock : IXposedHookLoadPackage {
    private var enabled = true
    private val glass = GlassTextHost()
    private val checked = WeakHashMap<TextView, Boolean>()
    /** Bound clocks and where their glass was recorded; a page move re-records it. */
    private val moves = MoveWatch("clock widget watch", active = { enabled }) { it.invalidate() }
    private var backdrop: WallpaperBackdrop? = null

    override fun handleLoadPackage(app: XC_LoadPackage.LoadPackageParam) {
        if (app.packageName != LAUNCHER || app.processName != LAUNCHER) return
        HookSettings.load()
        GlassSettings.addListener { for (t in moves.views) t.postInvalidate() }
        dev.nebula.glass.LightSourceController.addRedraw { for (t in moves.views) t.invalidate() }
        try {
            XposedHelpers.findAndHookMethod(TextView::class.java, "onDraw", Canvas::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    val tv = p.thisObject as TextView
                    val style = GlassSettings[Surface.HOME_CLOCK, tv.context]
                    if (!enabled || !style.enabled) return
                    try {
                        if (!isTarget(tv)) return
                        val canvas = p.args[0] as Canvas
                        val nightMode = GlassSettings.isNight(tv.context)
                        // Neutral: the glass body starts from white, not Nubia's text colour (grey glass ringed by the
                        // white hairline read as stamped metal, 浮雕). When Nubia picks dark text (a light wallpaper),
                        // the digits are dark glass instead, as in dark mode (user preference).
                        val darkText = android.graphics.Color.luminance(tv.currentTextColor or 0xFF000000.toInt()) < 0.5f
                        if (glass.draw(tv, canvas, source(tv), style, neutral = true, night = nightMode || darkText)) p.result = null
                        moves.recorded(tv)
                    } catch (t: Throwable) { Log.e(TAG, "clock widget", t) }
                }
            })
            Log.i(TAG, "clock widget hook installed")
        } catch (t: Throwable) {
            Log.e(TAG, "clock widget hook failed", t)
        }
    }

    private fun isTarget(tv: TextView): Boolean {
        checked[tv]?.let { return it }
        if (!tv.isAttachedToWindow) return false
        val id = GlassTextHost.idName(tv)
        var ok = false
        if (id != null && (id in IDS || (id.startsWith("appwidget_text_") && id.contains("mfvclr")))) {
            var p: ViewParent? = tv.parent
            while (p != null) {
                if (p is android.appwidget.AppWidgetHostView) { ok = true; break }
                p = p.parent
            }
        }
        checked[tv] = ok
        if (ok) {
            registerSwitch(tv.context.applicationContext)
            HookSettings.attach(tv.context)
            Log.i(TAG, "clock widget text bound: #$id")
        }
        return ok
    }

    private fun source(v: View): WallpaperBackdrop = backdrop ?: WallpaperBackdrop.shared(v.context).also { b ->
        backdrop = b
        b.addListener { for (t in moves.views) t.postInvalidate() }
    }


    private fun registerSwitch(ctx: Context) {
        registerModeSwitch(ctx, SWITCH) { i ->
            enabled = i.glassMode() ?: return@registerModeSwitch
            for (t in moves.views) t.postInvalidate()
            Log.i(TAG, "clock widget mode=${if (enabled) "glass" else "stock"}")
        }
    }

    companion object {
        private val IDS = setOf("appwidget_text_time_mfvclr", "appwidget_text_day_week_mfvclr")
        const val SWITCH = "${GlassSettings.PKG}.CLOCKWIDGET"
    }
}
