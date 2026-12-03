package dev.nebula.glass

import kotlin.math.cbrt
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * "Force separation": splits a flat (single-bitmap) icon into foreground artwork and background plate, so icon-pack
 * icons get the same layered treatment as adaptive icons. Pure Kotlin on ARGB `IntArray`s (unit-tested on the JVM).
 *
 * Pipeline:
 * 1. **Background model** — colours from a ring just inside the icon's edge, clustered with k-means in CIE Lab
 *    (up to 3 clusters), so gradients and two-tone plates are modelled, not averaged away.
 * 2. **Region growing** from the ring: a pixel joins the background if it matches a background cluster, or if it
 *    continues a smooth gradient from a background neighbour (small local step, moderate global distance).
 * 3. **Enclosed counters** (the hole in an "O") that match a cluster closely become background too.
 * 4. **Clean-up**: foreground specks below 0.3 % of the icon area are dropped; background pinholes inside the
 *    artwork are filled.
 * 5. **Soft edges + colour decontamination**: along the boundary, alpha follows the colour distance to the
 *    background, and the background colour is un-mixed from edge pixels so no halo of the old plate remains.
 */
object IconSegmenter {
    /** Lab distance below which a pixel matches a background cluster outright. */
    private const val MATCH = 11f
    /** Gradient following: max Lab step between neighbours, and max distance from any cluster. */
    private const val STEP = 5.5f
    private const val DRIFT = 34f
    /** Enclosed plate-coloured areas up to this share of the icon are holes; larger ones are art. */
    private const val MAX_COUNTER = 0.03f

    class Result(val foreground: IntArray, val plateTop: Int, val plateBottom: Int, val coverage: Float, val clusters: Int = 1)

    fun segment(px: IntArray, w: Int, h: Int): Result? {
        val n = w * h
        // Solid box.
        var l = w; var t = h; var r = -1; var b = -1
        for (i in 0 until n) if ((px[i] ushr 24) >= 160) {
            val x = i % w; val y = i / w
            if (x < l) l = x
            if (x > r) r = x
            if (y < t) t = y
            b = y
        }
        if (r < 0) return null
        val bw = r - l + 1
        val bh = b - t + 1
        if (bw < 16 || bh < 16) return null

        val lab = FloatArray(n * 3)
        for (i in 0 until n) toLab(px[i], lab, i * 3)

        // 1. Ring samples -> k-means clusters.
        val inLo = max(1, (min(bw, bh) * 0.02f).roundToInt())
        val inHi = max(inLo + 2, (min(bw, bh) * 0.08f).roundToInt())
        val ring = ArrayList<Int>()
        for (y in t..b) for (x in l..r) {
            val d = min(min(x - l, r - x), min(y - t, b - y))
            if (d in inLo..inHi && (px[y * w + x] ushr 24) >= 200) ring += y * w + x
        }
        if (ring.size < 24) return null
        val centres = kMeans(lab, ring, 3)
        if (centres.isEmpty()) return null
        // The plate must be explainable by a few colours: most of the ring sits close to a cluster.
        val fit = ring.count { nearest(lab, it, centres) < MATCH * 1.4f } / ring.size.toFloat()
        if (fit < 0.7f) return null

        // Distance of every pixel to the nearest background cluster.
        val dist = FloatArray(n) { i -> if ((px[i] ushr 24) == 0) 0f else nearest(lab, i, centres) }

        // 2. Region growing from the ring (4-neighbours).
        val bg = BooleanArray(n)
        val queue = IntArray(n)
        var head = 0; var tail = 0
        for (i in ring) if (dist[i] < DRIFT) { bg[i] = true; queue[tail++] = i }
        // Transparent surroundings are background as well (padded launcher bitmaps, round icons).
        for (i in 0 until n) if ((px[i] ushr 24) < 40 && !bg[i]) bg[i] = true
        while (head < tail) {
            val i = queue[head++]
            val x = i % w; val y = i / w
            fun visit(j: Int) {
                if (bg[j] || (px[j] ushr 24) < 40) return
                val ok = dist[j] < MATCH || (dist[j] < DRIFT && labStep(lab, i, j) < STEP)
                if (ok) { bg[j] = true; queue[tail++] = j }
            }
            if (x > 0) visit(i - 1)
            if (x < w - 1) visit(i + 1)
            if (y > 0) visit(i - w)
            if (y < h - 1) visit(i + w)
        }
        var solid = 0
        for (i in 0 until n) if ((px[i] ushr 24) >= 128) solid++
        // 3. Enclosed counters that match the plate closely (the hole of an "O", the rings of Baidu Netdisk). Large
        // enclosed areas on a white / light-grey plate are white art (QQ's belly, eMobile's "M") and stay; on a
        // coloured plate they are gaps in the art (Windy's sectors) and go.
        val counter = BooleanArray(n) { i -> !bg[i] && (px[i] ushr 24) >= 40 && dist[i] < MATCH * 0.7f }
        val lightPlate = centres.all { it[0] > 85f && sqrt(it[1] * it[1] + it[2] * it[2]) < 12f }
        markSmall(counter, w, h, maxArea = if (lightPlate) (solid * MAX_COUNTER).toInt() else n, into = bg)

        // 4. Clean-up by connected components.
        removeSmall(bg, w, h, target = false, minArea = max(4, (solid * 0.003f).toInt()))   // specks of foreground
        removeSmall(bg, w, h, target = true, minArea = max(3, (solid * 0.0012f).toInt()), keepTouchingEdge = true) // pinholes

        // 5. Soft edges + decontamination.
        val out = IntArray(n)
        var kept = 0f
        var total = 0f
        val rgbCentres = centres.map { labToRgb(it) }
        for (i in 0 until n) {
            val a = px[i] ushr 24
            if (a == 0) continue
            total += a
            if (bg[i]) continue
            val x = i % w; val y = i / w
            val edge = (x > 0 && bg[i - 1]) || (x < w - 1 && bg[i + 1]) || (y > 0 && bg[i - w]) || (y < h - 1 && bg[i + w])
            var c = px[i]
            var k = 1f
            if (edge) {
                // Matting: where does this pixel sit on the line from the plate colour to the solid foreground beside it?
                val plate = rgbCentres[nearestIndex(lab, i, centres)]
                val core = coreNeighbour(px, bg, dist, w, h, x, y) ?: c
                k = projection(c, plate, core).coerceIn(0f, 1f)
                if (k <= 0.04f) continue
                if (k < 0.97f) c = unmix(c, plate, k)
            }
            val na = (a * k).roundToInt().coerceIn(0, 255)
            kept += na
            out[i] = (na shl 24) or (c and 0xFFFFFF)
        }
        val coverage = if (total > 0f) kept / total else 0f
        if (coverage < 0.01f || coverage > 0.88f) return null

        // Plate colour at the top and bottom, for Dark's brand colouring and Tinted's plate.
        val top = ring.filter { it / w < (t + b) / 2 }
        val bottom = ring.filter { it / w >= (t + b) / 2 }
        return Result(out, meanRgb(px, top.ifEmpty { ring }), meanRgb(px, bottom.ifEmpty { ring }), coverage, centres.size)
    }

    // ---- k-means in Lab ----

    private fun kMeans(lab: FloatArray, idx: List<Int>, k: Int): List<FloatArray> {
        // Seed: first sample, then farthest-point picks.
        val centres = ArrayList<FloatArray>()
        centres += labAt(lab, idx[0])
        while (centres.size < k) {
            var best = -1; var bestD = 0f
            for (i in idx) {
                val d = centres.minOf { dist(lab, i, it) }
                if (d > bestD) { bestD = d; best = i }
            }
            if (best < 0 || bestD < MATCH) break
            centres += labAt(lab, best)
        }
        val counts = IntArray(centres.size)
        repeat(8) {
            val sum = Array(centres.size) { FloatArray(3) }
            counts.fill(0)
            for (i in idx) {
                val c = nearestIndex(lab, i, centres)
                counts[c]++
                sum[c][0] += lab[i * 3]; sum[c][1] += lab[i * 3 + 1]; sum[c][2] += lab[i * 3 + 2]
            }
            for (c in centres.indices) if (counts[c] > 0) {
                centres[c][0] = sum[c][0] / counts[c]; centres[c][1] = sum[c][1] / counts[c]; centres[c][2] = sum[c][2] / counts[c]
            }
        }
        // Clusters holding under 8 % of the ring are artwork touching the edge, not plate.
        return centres.filterIndexed { c, _ -> counts[c] >= idx.size * 0.08f }
    }

    private fun labAt(lab: FloatArray, i: Int) = floatArrayOf(lab[i * 3], lab[i * 3 + 1], lab[i * 3 + 2])

    private fun dist(lab: FloatArray, i: Int, c: FloatArray): Float {
        val dl = lab[i * 3] - c[0]; val da = lab[i * 3 + 1] - c[1]; val db = lab[i * 3 + 2] - c[2]
        return sqrt(dl * dl + da * da + db * db)
    }

    private fun nearest(lab: FloatArray, i: Int, cs: List<FloatArray>): Float = cs.minOf { dist(lab, i, it) }

    private fun nearestIndex(lab: FloatArray, i: Int, cs: List<FloatArray>): Int {
        var best = 0; var bd = Float.MAX_VALUE
        for ((k, c) in cs.withIndex()) { val d = dist(lab, i, c); if (d < bd) { bd = d; best = k } }
        return best
    }

    private fun labStep(lab: FloatArray, i: Int, j: Int): Float {
        val dl = lab[i * 3] - lab[j * 3]; val da = lab[i * 3 + 1] - lab[j * 3 + 1]; val db = lab[i * 3 + 2] - lab[j * 3 + 2]
        return sqrt(dl * dl + da * da + db * db)
    }

    // ---- Connected components ----

    /** Turns components of value [target] smaller than [minArea] into the opposite value. */
    private fun removeSmall(bg: BooleanArray, w: Int, h: Int, target: Boolean, minArea: Int, keepTouchingEdge: Boolean = false) {
        val seen = BooleanArray(bg.size)
        val stack = IntArray(bg.size)
        val comp = IntArray(bg.size)
        for (s in bg.indices) {
            if (seen[s] || bg[s] != target) continue
            var sp = 0; var cn = 0
            var edge = false
            stack[sp++] = s; seen[s] = true
            while (sp > 0) {
                val i = stack[--sp]
                comp[cn++] = i
                val x = i % w; val y = i / w
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) edge = true
                if (x > 0 && !seen[i - 1] && bg[i - 1] == target) { seen[i - 1] = true; stack[sp++] = i - 1 }
                if (x < w - 1 && !seen[i + 1] && bg[i + 1] == target) { seen[i + 1] = true; stack[sp++] = i + 1 }
                if (y > 0 && !seen[i - w] && bg[i - w] == target) { seen[i - w] = true; stack[sp++] = i - w }
                if (y < h - 1 && !seen[i + w] && bg[i + w] == target) { seen[i + w] = true; stack[sp++] = i + w }
            }
            if (cn < minArea && !(keepTouchingEdge && edge)) for (k in 0 until cn) bg[comp[k]] = !target
        }
    }

    /** Sets [into] for every pixel of each connected [mask] component no larger than [maxArea]. */
    private fun markSmall(mask: BooleanArray, w: Int, h: Int, maxArea: Int, into: BooleanArray) {
        val seen = BooleanArray(mask.size)
        val stack = IntArray(mask.size)
        val comp = IntArray(mask.size)
        for (s in mask.indices) {
            if (seen[s] || !mask[s]) continue
            var sp = 0; var cn = 0
            stack[sp++] = s; seen[s] = true
            while (sp > 0) {
                val i = stack[--sp]
                comp[cn++] = i
                val x = i % w; val y = i / w
                if (x > 0 && !seen[i - 1] && mask[i - 1]) { seen[i - 1] = true; stack[sp++] = i - 1 }
                if (x < w - 1 && !seen[i + 1] && mask[i + 1]) { seen[i + 1] = true; stack[sp++] = i + 1 }
                if (y > 0 && !seen[i - w] && mask[i - w]) { seen[i - w] = true; stack[sp++] = i - w }
                if (y < h - 1 && !seen[i + w] && mask[i + w]) { seen[i + w] = true; stack[sp++] = i + w }
            }
            if (cn <= maxArea) for (k in 0 until cn) into[comp[k]] = true
        }
    }

    /** The foreground pixel within 2 px that is farthest from the plate: the edge pixel's "pure" foreground colour. */
    private fun coreNeighbour(px: IntArray, bg: BooleanArray, dist: FloatArray, w: Int, h: Int, x: Int, y: Int): Int? {
        var best = -1; var bd = -1f
        for (dy in -2..2) for (dx in -2..2) {
            val xx = x + dx; val yy = y + dy
            if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
            val j = yy * w + xx
            if (bg[j] || (px[j] ushr 24) < 200) continue
            if (dist[j] > bd) { bd = dist[j]; best = j }
        }
        return if (best >= 0) px[best] else null
    }

    /** Fraction of the way from [from] to [to] that [c] lies, in RGB (least-squares projection). */
    private fun projection(c: Int, from: Int, to: Int): Float {
        var num = 0f; var den = 0f
        for (s in intArrayOf(16, 8, 0)) {
            val d = (((to shr s) and 0xFF) - ((from shr s) and 0xFF)).toFloat()
            num += (((c shr s) and 0xFF) - ((from shr s) and 0xFF)) * d
            den += d * d
        }
        return if (den < 1f) 1f else num / den
    }

    // ---- Colour ----

    /** Removes the background's share from an edge pixel: c = k*fg + (1-k)*bg  =>  fg = (c - (1-k)*bg) / k. */
    private fun unmix(c: Int, bg: Int, k: Float): Int {
        fun ch(s: Int) = ((((c shr s) and 0xFF) - (1f - k) * ((bg shr s) and 0xFF)) / k).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private fun meanRgb(px: IntArray, idx: List<Int>): Int {
        if (idx.isEmpty()) return 0xFFFFFFFF.toInt()
        var r = 0L; var g = 0L; var b = 0L
        for (i in idx) { val c = px[i]; r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF }
        val n = idx.size
        return (0xFF shl 24) or ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
    }

    private fun lin(v: Int): Float { val c = v / 255f; return if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f) }
    private fun f(t: Float) = if (t > 0.008856f) cbrt(t) else 7.787f * t + 16f / 116f

    fun toLab(c: Int, out: FloatArray, o: Int) {
        val r = lin((c shr 16) and 0xFF); val g = lin((c shr 8) and 0xFF); val b = lin(c and 0xFF)
        val x = (0.4124f * r + 0.3576f * g + 0.1805f * b) / 0.95047f
        val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
        val z = (0.0193f * r + 0.1192f * g + 0.9505f * b) / 1.08883f
        val fx = f(x); val fy = f(y); val fz = f(z)
        out[o] = 116f * fy - 16f; out[o + 1] = 500f * (fx - fy); out[o + 2] = 200f * (fy - fz)
    }

    private fun labToRgb(lab: FloatArray): Int {
        val fy = (lab[0] + 16f) / 116f
        val fx = fy + lab[1] / 500f
        val fz = fy - lab[2] / 200f
        fun inv(t: Float) = if (t * t * t > 0.008856f) t * t * t else (t - 16f / 116f) / 7.787f
        val x = inv(fx) * 0.95047f; val y = inv(fy); val z = inv(fz) * 1.08883f
        fun gam(v: Float): Int { val c = if (v <= 0.0031308f) 12.92f * v else 1.055f * v.pow(1f / 2.4f) - 0.055f; return (c * 255f).roundToInt().coerceIn(0, 255) }
        val r = gam(3.2406f * x - 1.5372f * y - 0.4986f * z)
        val g = gam(-0.9689f * x + 1.8758f * y + 0.0415f * z)
        val b = gam(0.0557f * x - 0.2040f * y + 1.0570f * z)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

}
