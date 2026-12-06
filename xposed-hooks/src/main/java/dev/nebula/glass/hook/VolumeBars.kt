package dev.nebula.glass.hook

import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.RectF
import android.view.View
import dev.nebula.glass.hook.xp.XposedHelpers
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlassSkin
import dev.nebula.glass.Looks
import dev.nebula.glass.Surface

/**
 * Nubia's volume bars (`com.zte.mifavor.widget.ColorSeekBarZTE`, rotated 270°) as glass, for the SystemUI volume flyout
 * and ZSound's per-app volume panel alike. Nubia draws a flat track, a gradient fill bitmap and a thumb dot from the
 * fields read here; this draws the track as a faint glass groove and the fill as glass tinted in the stream's colour,
 * with the panels' own skin and strength (so the look's Glow applies to them as to the panels), and keeps the dot.
 * Main thread only.
 */
internal object VolumeBars {
    private val skin = GlassSkin()
    private val rect = RectF()

    /** True when [v] was drawn as glass (Nubia's onDraw is then skipped). */
    fun draw(v: View, c: Canvas): Boolean {
        val night = (v.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val st = GlassSettings[Surface.VOLUME, night]
        if (!st.enabled) return false
        fun f(n: String) = XposedHelpers.getFloatField(v, n)
        fun i(n: String) = XposedHelpers.getIntField(v, n)
        val radii = XposedHelpers.getObjectField(v, "mRadii") as? FloatArray ?: return false
        val colors = XposedHelpers.getObjectField(v, "mColorsProgress") as? IntArray ?: return false
        val delta = f("mDelta").takeIf { it != 0f } ?: return false
        val left = i("mLeftPadding").toFloat(); val top = i("mTopPadding").toFloat()
        val length = i("mLength").toFloat(); val track = i("mTrackSize").toFloat()
        if (length <= 0f || track <= 0f) return false
        val thumbR = i("mThumbRadius")
        var progress = f("mProgress")
        val definedMax = f("mDefinedMax")
        if (definedMax > 0.1f && definedMax < progress) progress = definedMax
        progress = maxOf(progress, f("mDefinedMin"))
        val thumbX = minOf(f("mSBLeft") + f("mTrackLength") / delta * (progress - f("mMin")), f("mSBRight"))
        XposedHelpers.setFloatField(v, "mThumbCenterX", thumbX)
        val dp = v.resources.displayMetrics.density
        val spec = Looks.specular(Surface.CONTROL_CENTER) * st.glow
        rect.set(left, top, left + length, top + track)
        skin.drawPanel(c, rect, radii, if (Looks.dark(night)) Looks.VOLUME_GROOVE_NIGHT else Looks.VOLUME_GROOVE_DAY, 0.5f * spec, dp, st)
        val w = minOf(thumbX - left + thumbR, length)
        if (w > 0.5f) {
            rect.set(left, top, left + w, top + track)
            val tint = (colors.firstOrNull() ?: 0xFF3D7BF7.toInt()) and 0x00FFFFFF or (Looks.VOLUME_FILL_ALPHA shl 24)
            skin.drawPanel(c, rect, radii, tint, spec, dp, st)
        }
        val paint = XposedHelpers.getObjectField(v, "mPaint") as? android.graphics.Paint
        if (paint != null) {
            paint.color = i("mThumbInnerColor")
            c.drawCircle(thumbX, f("mYTop"), i("mThumbInnerRadius").toFloat(), paint)
        }
        v.alpha = if (XposedHelpers.getBooleanField(v, "mIsEnable")) 1f else 0.26f
        XposedHelpers.setIntField(v, "mPreProgress", progress.toInt())
        return true
    }
}
