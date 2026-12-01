package dev.nebula.glass

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF

/**
 * The thin soft dark ring iOS draws just outside every Liquid Glass shape (folders, dock, widgets, icons), which
 * separates the glass from a busy wallpaper. Three nested strokes centred on the outline, clipped to its outside,
 * so the ring is darkest at the edge and fades out over [widthPx]. No blur pass: it costs three path strokes.
 *
 * [strength] 1 = the iOS-like default ([GlobalStyle.outline] 100 %), 0 = off.
 */
object GlassOutline {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFF000000.toInt() }
    private val path = Path()
    private val radii = FloatArray(8)
    private val box = RectF()

    /** Per-stroke alpha at strength 1; three strokes stack to about 0x5A at the edge. */
    private const val BASE_ALPHA = 0x1E
    private val STEPS = floatArrayOf(1f, 0.55f, 0.22f)

    /** Ring around [outline] (any shape: G2 icon outlines, folder tiles). Main thread only. */
    fun draw(c: Canvas, outline: Path, strength: Float, widthPx: Float) {
        if (strength <= 0.01f || widthPx <= 0.2f) return
        val save = c.save()
        try {
            c.clipOutPath(outline)
            val a = (BASE_ALPHA * strength.coerceAtMost(2.5f)).toInt().coerceIn(0, 255)
            paint.alpha = a
            for (f in STEPS) {
                paint.strokeWidth = (2f * widthPx * f).coerceAtLeast(1f)
                c.drawPath(outline, paint)
            }
        } finally {
            c.restoreToCount(save)
        }
    }

    /** Ring around a rounded rect with per-corner radii (top-left, top-right, bottom-right, bottom-left). */
    fun draw(c: Canvas, rect: RectF, tl: Float, tr: Float, br: Float, bl: Float, strength: Float, widthPx: Float) {
        if (strength <= 0.01f || widthPx <= 0.2f) return
        radii[0] = tl; radii[1] = tl; radii[2] = tr; radii[3] = tr
        radii[4] = br; radii[5] = br; radii[6] = bl; radii[7] = bl
        box.set(rect)
        path.reset()
        path.addRoundRect(box, radii, Path.Direction.CW)
        draw(c, path, strength, widthPx)
    }

    /** Ring around a rounded rect with [GlassSkin]-style 8-value radii. */
    fun draw(c: Canvas, rect: RectF, radii8: FloatArray, strength: Float, widthPx: Float) =
        draw(c, rect, radii8[0], radii8[2], radii8[4], radii8[6], strength, widthPx)
}
