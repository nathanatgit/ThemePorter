package dev.nebula.glass.hook

import dev.nebula.glass.hook.Host.TAG
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.Log
import android.view.View
import dev.nebula.glass.hook.xp.IXposedHookLoadPackage
import dev.nebula.glass.hook.xp.XC_MethodHook
import dev.nebula.glass.hook.xp.XposedHelpers
import dev.nebula.glass.hook.xp.XC_LoadPackage
import dev.nebula.glass.GlassAccessibility
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlassSkin
import dev.nebula.glass.LensGlass
import dev.nebula.glass.Looks
import dev.nebula.glass.Surface
import java.util.WeakHashMap

/**
 * ZSound's per-app volume panel (`MultiAppVolumesWindow`, opened from the music button beside the volume flyout), in
 * the `com.zte.zsound` process. Its card is a `GaussWithShadowDrawable`: a soft shadow, then, clipped to the rounded
 * `rowsRect`, a blurred crop of what is behind the card (`bitmap`, taken as the panel opens) flooded with Nubia's
 * near-opaque white. With [Surface.VOLUME] on, the card is a refractive lens over that same blurred crop, in the volume
 * look (the control centre's, light frost / dark scrim as on the flyout), and its bars are [VolumeBars] glass.
 */
class ZSoundPanels : IXposedHookLoadPackage {
    private val lenses = WeakHashMap<View, LensGlass>()
    private val hosts = WeakHashMap<View, Boolean>()
    private val skin = GlassSkin()
    private val rect = RectF()
    private val radii4 = FloatArray(4)
    private var back: CardBackdrop? = null

    override fun handleLoadPackage(app: XC_LoadPackage.LoadPackageParam) {
        if (app.packageName != PKG) return
        HookSettings.load()
        val cl = app.classLoader
        val gauss = XposedHelpers.findClassIfExists("com.zte.zsound.volumes.GaussWithShadowDrawable", cl)
        if (gauss == null) Log.w(TAG, "zsound: card drawable not found") else try {
            XposedHelpers.findAndHookMethod(gauss, "draw", Canvas::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try { if (drawCard(p.thisObject as Drawable, p.args[0] as Canvas)) p.result = null } catch (t: Throwable) {
                        Log.e(TAG, "zsound card", t)   // Nubia's own card draws
                    }
                }
            })
            Log.i(TAG, "zsound card hook installed")
        } catch (t: Throwable) { Log.e(TAG, "zsound card hook", t) }
        val bar = XposedHelpers.findClassIfExists("com.zte.mifavor.widget.ColorSeekBarZTE", cl)
        if (bar == null) Log.w(TAG, "zsound: slider class not found") else try {
            XposedHelpers.findAndHookMethod(bar, "onDraw", Canvas::class.java, object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    try {
                        val v = p.thisObject as View
                        if (!GlassAccessibility.reducedTransparency(v.context) && VolumeBars.draw(v, p.args[0] as Canvas)) p.result = null
                    } catch (t: Throwable) { Log.e(TAG, "zsound bar", t) }
                }
            })
            Log.i(TAG, "zsound slider hook installed")
        } catch (t: Throwable) { Log.e(TAG, "zsound slider hook", t) }
        GlassSettings.addListener { for (h in hosts.keys.toList()) h.post { h.invalidate() } }
    }

    private fun drawCard(d: Drawable, c: Canvas): Boolean {
        val host = d.callback as? View ?: return false
        HookSettings.attach(host.context)
        hosts[host] = true
        val night = GlassSettings.isNight(host.context)
        val st = GlassSettings[Surface.VOLUME, night]
        if (!st.enabled || GlassAccessibility.reducedTransparency(host.context)) return false
        val rows = XposedHelpers.getObjectField(d, "rowsRect") as? RectF
        if (rows != null && !rows.isEmpty) rect.set(rows) else rect.set(d.bounds)
        if (rect.isEmpty) return false
        val radius = ((XposedHelpers.callMethod(d, "getRadius") as Number).toFloat())
            .coerceAtMost(minOf(rect.width(), rect.height()) / 2f)
        val dp = host.resources.displayMetrics.density
        val body = Looks.panelBody(Surface.CONTROL_CENTER, st, night, null)
        val bmp = (XposedHelpers.getObjectField(d, "bitmap") as? Bitmap)?.takeIf { !it.isRecycled }
        if (bmp != null && c.isHardwareAccelerated && drawLens(host, d, c, bmp, radius, st, body, dp, night)) return true
        // No blurred crop (Nubia's no-blur mode) or software canvas: the frosted skin, opaque enough to read on.
        skin.drawPanel(c, rect, GlassSkin.uniform(radius), if (Looks.dark(night)) FALLBACK_NIGHT else FALLBACK_DAY,
            Looks.specular(Surface.CONTROL_CENTER) * st.glow, dp, st)
        return true
    }

    private fun drawLens(host: View, d: Drawable, c: Canvas, bmp: Bitmap, radius: Float, st: dev.nebula.glass.GlassStyle,
                         body: Int, dp: Float, night: Boolean): Boolean {
        val dm = android.util.DisplayMetrics()
        @Suppress("DEPRECATION") (host.display ?: return false).getRealMetrics(dm)
        val b = back ?: CardBackdrop(host.context.applicationContext).also { back = it }
        b.layoutTo(dm.widthPixels, dm.heightPixels)
        // Nubia's mapping: the crop's left part, scaled from the screenshot width to the card, stretched to bounds.
        val shotW = (XposedHelpers.callMethod(d, "getScreenShotWidth") as Number).toFloat().takeIf { it > 0f } ?: rect.width()
        val srcW = minOf(bmp.width, (bmp.width * rect.width() / shotW).toInt()).coerceAtLeast(1)
        val at = IntArray(2).also { host.getLocationOnScreen(it) }
        val bounds = d.bounds
        b.setMapping(0, 0, srcW, bmp.height, at[0].toFloat(), at[1].toFloat(), at[0] + bounds.width().toFloat(), at[1] + bounds.height().toFloat())
        b.setBitmap(bmp)
        b.veil = Looks.volumeVeil(st, night)
        val lens = lenses.getOrPut(host) { Looks.base(Surface.CONTROL_CENTER, host.context, night) }
        Looks.style(lens, Surface.CONTROL_CENTER, dp, radius, night = night, preBlurred = true, st = st)
        lens.glassTint = body
        lens.frostCoat = !st.tinted
        radii4.fill(radius)
        lens.cornerRadii4 = radii4
        return lens.draw(c, host, b, rect)
    }

    /**
     * What the card's lens samples: Nubia's blurred crop placed where the card is on screen, the rest of the display
     * in the crop's average colour (refraction near the rim samples just outside the card), then the volume veil.
     * Not attached; drawn into the lens.
     */
    @android.annotation.SuppressLint("ViewConstructor")
    private class CardBackdrop(ctx: android.content.Context) : dev.nebula.glass.OffscreenView(ctx) {
        val src = Rect()
        val dst = RectF()
        var veil = 0
            set(value) { if (field != value) { field = value; bumpVersion() } }
        private var bitmap: Bitmap? = null
        private var average = 0
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val fill = Paint()

        override val contentVersion: Long
            get() = if (bitmap?.isRecycled == false) currentVersion else LIVE

        fun setMapping(sl: Int, st: Int, sr: Int, sb: Int, dl: Float, dt: Float, dr: Float, db: Float) {
            if (src.left == sl && src.top == st && src.right == sr && src.bottom == sb &&
                dst.left == dl && dst.top == dt && dst.right == dr && dst.bottom == db
            ) return
            src.set(sl, st, sr, sb)
            dst.set(dl, dt, dr, db)
            bumpVersion()
        }

        fun setBitmap(b: Bitmap) {
            if (b === bitmap) return
            bitmap = b
            bumpVersion()
            average = try {
                val sw = if (b.config == Bitmap.Config.HARDWARE) b.copy(Bitmap.Config.ARGB_8888, false) ?: b else b
                val one = Bitmap.createScaledBitmap(sw, 1, 1, true)
                (one.getPixel(0, 0) or 0xFF000000.toInt()).also { one.recycle(); if (sw !== b) sw.recycle() }
            } catch (_: Throwable) { 0xFF808080.toInt() }
        }

        override fun onDraw(c: Canvas) {
            val b = bitmap ?: return
            fill.color = average
            c.drawPaint(fill)
            if (!b.isRecycled) c.drawBitmap(b, src, dst, paint)
            drawVeil(c, veil)
        }
    }

    companion object {
        private const val PKG = "com.zte.zsound"
        /** Card fill when there is no blurred crop to refract. */
        private const val FALLBACK_DAY = 0xD9F4F4F6.toInt()
        private const val FALLBACK_NIGHT = 0xD91C1C1E.toInt()
    }
}
