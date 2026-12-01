package dev.nebula.glass

import android.graphics.Path
import android.graphics.RectF
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * G2 ("continuous", iOS-style) rounded rectangles: each corner is straight edge → cubic → shortened circular arc →
 * mirrored cubic → straight edge, so curvature ramps in smoothly instead of jumping from 0 to 1/r where a plain
 * rounded rect's arc starts. Smoothing 0 is an ordinary rounded corner; iOS icons use about 0.6.
 *
 * The geometry is the widely used "smoothed corners" construction (as in Figma's corner smoothing).
 */
object SmoothCorners {
    const val IOS_SMOOTHING = 0.6f

    /** Per-corner measurements; all lengths in px. [p] is how far along each edge the corner reaches. */
    data class Params(val r: Float, val p: Float, val a: Float, val b: Float, val c: Float, val d: Float, val arcDegrees: Float)

    /** Pure geometry (unit-tested): radius [radius], smoothing [smoothing], corner budget [maxP] (half the short side). */
    fun params(radius: Float, smoothing: Float, maxP: Float): Params {
        val r = radius.coerceIn(0f, maxP)
        var s = smoothing.coerceIn(0f, 1f)
        var p = (1f + s) * r
        if (p > maxP) {
            // Not enough edge for the full smoothing: use what fits (down to a plain arc).
            s = if (r > 0f) (maxP / r - 1f).coerceIn(0f, s) else 0f
            p = maxP
        }
        val arc = 90f * (1f - s)
        val arcSection = sin(rad(arc / 2f)) * r * sqrt(2f)
        val alpha = (90f - arc) / 2f
        val p3p4 = r * tan(rad(alpha / 2f))
        val beta = 45f * s
        val c = p3p4 * cos(rad(beta))
        val d = c * tan(rad(beta))
        val b = ((p - arcSection - c - d) / 3f).coerceAtLeast(0f)
        return Params(r, p, 2f * b, b, c, d, arc)
    }

    /** Adds a G2 rounded rectangle for [rect] to [out] (clockwise, closed). */
    fun addTo(out: Path, rect: RectF, radius: Float, smoothing: Float = IOS_SMOOTHING) {
        val w = rect.width()
        val h = rect.height()
        if (w <= 0f || h <= 0f) return
        val k = params(radius, smoothing, min(w, h) / 2f)
        if (k.r <= 0f) { out.addRect(rect, Path.Direction.CW); return }
        val l = rect.left; val t = rect.top; val rt = rect.right; val bt = rect.bottom
        // Corner, incoming travel direction, outgoing travel direction (clockwise).
        val corners = arrayOf(
            floatArrayOf(rt, t, 1f, 0f, 0f, 1f),    // top-right
            floatArrayOf(rt, bt, 0f, 1f, -1f, 0f),  // bottom-right
            floatArrayOf(l, bt, -1f, 0f, 0f, -1f),  // bottom-left
            floatArrayOf(l, t, 0f, -1f, 1f, 0f),    // top-left
        )
        val oval = RectF()
        out.moveTo(l + k.p, t)
        for (cn in corners) {
            // Local (u along the incoming edge from where the corner starts, v toward the outgoing edge).
            fun x(u: Float, v: Float) = cn[0] + cn[2] * (u - k.p) + cn[4] * v
            fun y(u: Float, v: Float) = cn[1] + cn[3] * (u - k.p) + cn[5] * v
            out.lineTo(x(0f, 0f), y(0f, 0f))
            out.cubicTo(x(k.a, 0f), y(k.a, 0f), x(k.a + k.b, 0f), y(k.a + k.b, 0f), x(k.a + k.b + k.c, k.d), y(k.a + k.b + k.c, k.d))
            // Shortened arc of the corner circle.
            val cx = x(k.p - k.r, k.r); val cy = y(k.p - k.r, k.r)
            val sx = x(k.a + k.b + k.c, k.d); val sy = y(k.a + k.b + k.c, k.d)
            val ex = x(k.p - k.d, k.p - k.a - k.b - k.c); val ey = y(k.p - k.d, k.p - k.a - k.b - k.c)
            val start = deg(atan2(sy - cy, sx - cx))
            var sweep = deg(atan2(ey - cy, ex - cx)) - start
            while (sweep < 0f) sweep += 360f
            while (sweep > 180f) sweep -= 360f
            oval.set(cx - k.r, cy - k.r, cx + k.r, cy + k.r)
            if (sweep > 0.01f) out.arcTo(oval, start, sweep, false)
            out.cubicTo(x(k.p, k.p - k.a - k.b), y(k.p, k.p - k.a - k.b), x(k.p, k.p - k.a), y(k.p, k.p - k.a), x(k.p, k.p), y(k.p, k.p))
        }
        out.close()
    }

    fun path(rect: RectF, radius: Float, smoothing: Float = IOS_SMOOTHING): Path = Path().also { addTo(it, rect, radius, smoothing) }

    private fun rad(d: Float) = (d * PI / 180.0).toFloat()
    private fun deg(r: Float) = (r * 180.0 / PI).toFloat()
}
