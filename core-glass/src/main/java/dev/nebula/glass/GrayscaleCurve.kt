package dev.nebula.glass

import kotlin.math.hypot
import kotlin.math.roundToInt
import org.json.JSONArray

/** Normalized input and output brightness of a tone-curve control point. */
data class CurvePoint(val x: Float, val y: Float)

/**
 * Theme Porter's per-icon tone curve. Each RGB channel is mapped through the same spline before icon styling;
 * alpha is unchanged. The saved points are validated because hook processes read them from an external provider.
 */
data class GrayscaleCurve(val points: List<CurvePoint> = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f))) {
    val isIdentity: Boolean get() = points == listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f))

    fun toJson(): JSONArray = JSONArray().also { array ->
        points.forEach { array.put(JSONArray().put(it.x.toDouble()).put(it.y.toDouble())) }
    }

    /** Fritsch-Carlson-limited cubic Hermite interpolation, with flat extrapolation outside the endpoints. */
    fun lut(): IntArray {
        if (isIdentity) return IntArray(256) { it }
        val n = points.size
        require(n in 2..MAX_POINTS)
        val xs = FloatArray(n) { points[it].x }
        val ys = FloatArray(n) { points[it].y }
        require((0 until n).all { xs[it].isFinite() && ys[it].isFinite() && xs[it] in 0f..1f && ys[it] in 0f..1f })
        require((1 until n).all { xs[it] - xs[it - 1] >= MIN_SPACING - 0.00001f })
        val secants = FloatArray(n - 1) { i -> (ys[i + 1] - ys[i]) / (xs[i + 1] - xs[i]) }
        val tangents = FloatArray(n)
        tangents[0] = secants[0]
        tangents[n - 1] = secants[n - 2]
        for (i in 1 until n - 1) tangents[i] = if (secants[i - 1] * secants[i] <= 0f) 0f else (secants[i - 1] + secants[i]) / 2f
        for (i in 0 until n - 1) {
            if (secants[i] == 0f) {
                tangents[i] = 0f
                tangents[i + 1] = 0f
            } else {
                val a = tangents[i] / secants[i]
                val b = tangents[i + 1] / secants[i]
                val magnitude = hypot(a.toDouble(), b.toDouble()).toFloat()
                if (magnitude > 3f) {
                    val factor = 3f / magnitude
                    tangents[i] = factor * a * secants[i]
                    tangents[i + 1] = factor * b * secants[i]
                }
            }
        }
        return IntArray(256) { level ->
            val x = level / 255f
            val y = when {
                x <= xs.first() -> ys.first()
                x >= xs.last() -> ys.last()
                else -> {
                    val i = (0 until n - 1).last { xs[it] <= x }
                    val h = xs[i + 1] - xs[i]
                    val t = (x - xs[i]) / h
                    val t2 = t * t
                    val t3 = t2 * t
                    (2 * t3 - 3 * t2 + 1) * ys[i] + (t3 - 2 * t2 + t) * h * tangents[i] +
                        (-2 * t3 + 3 * t2) * ys[i + 1] + (t3 - t2) * h * tangents[i + 1]
                }
            }
            (y * 255f).roundToInt().coerceIn(0, 255)
        }
    }

    companion object {
        const val MAX_POINTS = 12
        const val MIN_SPACING = 0.01f

        /** Applies a lookup table to RGB independently while retaining the input alpha exactly. */
        fun mapArgb(pixel: Int, lut: IntArray): Int = (pixel and -0x1000000) or
            (lut[(pixel ushr 16) and 255] shl 16) or (lut[(pixel ushr 8) and 255] shl 8) or lut[pixel and 255]

        /** Returns null for corrupt, unsorted, out-of-range, or excessively large provider data. */
        fun fromJson(array: JSONArray?): GrayscaleCurve? {
            array ?: return null
            if (array.length() !in 2..MAX_POINTS) return null
            val points = ArrayList<CurvePoint>(array.length())
            for (i in 0 until array.length()) {
                val p = array.optJSONArray(i) ?: return null
                val x = p.optDouble(0, Double.NaN).toFloat()
                val y = p.optDouble(1, Double.NaN).toFloat()
                if (!x.isFinite() || !y.isFinite() || x !in 0f..1f || y !in 0f..1f ||
                    (points.isNotEmpty() && x - points.last().x < MIN_SPACING - 0.00001f)) return null
                points.add(CurvePoint(x, y))
            }
            return GrayscaleCurve(points)
        }
    }
}
