package dev.nebula.glass

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure pixel math behind [IconComposer] (ARGB `IntArray`s, no `android.graphics`), so it is unit-tested on the JVM.
 *
 * Splitting a flat icon into plate + glyph: most icons are a glyph on a near-uniform plate (white, a brand
 * colour, or a gentle vertical gradient). The plate colour is read from a ring just inside the icon's edge and
 * every pixel close to it is keyed out. Icons that are not like that (photos, busy art) are reported as [Kind.FULL]
 * and the renderer falls back to treating the whole icon as the glyph.
 */
object GlyphMath {
    enum class Kind {
        /** A plate was found and keyed out; [Glyph.pixels] holds just the glyph. */
        KEYED,

        /** The input has no plate of its own (already a glyph on transparency). */
        GLYPH_ONLY,

        /** No uniform plate; [Glyph.pixels] is the whole icon. */
        FULL,

        /**
         * True foreground / background layers: from the icon itself (adaptive icon, Nubia `_front`/`_back`) or from
         * [segment] (force separation). [Glyph.pixels] is the foreground with clean, background-free edges.
         */
        LAYERED,
    }

    class Glyph(
        val pixels: IntArray,
        val kind: Kind,
        /** Plate colour at the top and bottom of the icon (opaque RGB), or 0 when there is none. */
        val plateTop: Int,
        val plateBottom: Int,
        /** Mean luminance (0..1) of the glyph, weighted by its alpha. */
        val luminance: Float,
        /** Mean HSL saturation (0..1) of the glyph, weighted by its alpha. */
        val saturation: Float,
    ) {
        val hasPlate get() = kind == Kind.KEYED || kind == Kind.LAYERED
        val plate get() = mix(plateTop, plateBottom, 0.5f)
    }

    /** Below this keyed distance a pixel is plate; above [KEY_HI] it is glyph. RGB Euclidean, 0..441. */
    const val KEY_LO = 24f
    const val KEY_HI = 72f
    private const val MAX_RING_SPREAD = 38f

    fun split(px: IntArray, w: Int, h: Int): Glyph {
        require(px.size == w * h)
        // Bounding box of solid pixels.
        var l = w; var t = h; var r = -1; var b = -1
        var solid = 0
        for (y in 0 until h) for (x in 0 until w) {
            if ((px[y * w + x] ushr 24) >= 160) {
                solid++
                if (x < l) l = x
                if (x > r) r = x
                if (y < t) t = y
                b = y
            }
        }
        if (r < 0) return Glyph(px.copyOf(), Kind.GLYPH_ONLY, 0, 0, 0f, 0f)
        val bw = r - l + 1
        val bh = b - t + 1
        // A plate fills its box (square ~1.0, squircle ~0.95, circle ~0.79); a bare glyph rarely does.
        val filled = solid.toFloat() / (bw * bh)
        // Measured against the icon's own box: launchers pad their bitmaps (Nubia: icon is ~51 % of a 149 px bitmap).
        val bigEnough = bw >= 16 && bh >= 16 && bw >= w * 0.25f && bh >= h * 0.25f
        if (!bigEnough || filled < 0.72f || holed(px, w, l, t, r, b)) return stats(px.copyOf(), Kind.GLYPH_ONLY, 0, 0)

        // Ring 3-9 % inside the box edge, solid pixels only, split into top and bottom halves.
        val inLo = (min(bw, bh) * 0.03f).roundToInt().coerceAtLeast(1)
        val inHi = (min(bw, bh) * 0.09f).roundToInt().coerceAtLeast(inLo + 1)
        val top = Samples()
        val bottom = Samples()
        val cy = (t + b) / 2f
        for (y in t..b) for (x in l..r) {
            val d = min(min(x - l, r - x), min(y - t, b - y))
            if (d < inLo || d > inHi) continue
            val c = px[y * w + x]
            if ((c ushr 24) < 200) continue
            if (y < cy) top.add(c) else bottom.add(c)
        }
        if (top.n < 8 || bottom.n < 8) return stats(px.copyOf(), Kind.FULL, 0, 0)
        val pt = top.median()
        val pb = bottom.median()
        // How well the ring matches a top-to-bottom gradient between the two medians.
        var spread = 0f
        var count = 0
        for (y in t..b) for (x in l..r) {
            val d = min(min(x - l, r - x), min(y - t, b - y))
            if (d < inLo || d > inHi) continue
            val c = px[y * w + x]
            if ((c ushr 24) < 200) continue
            spread += dist(c, plateAt(pt, pb, y, t, bh))
            count++
        }
        if (count == 0 || spread / count > MAX_RING_SPREAD) return stats(px.copyOf(), Kind.FULL, pt, pb)

        val out = IntArray(px.size)
        var kept = 0f
        var total = 0f
        for (y in 0 until h) {
            val plate = plateAt(pt, pb, y, t, bh)
            for (x in 0 until w) {
                val i = y * w + x
                val c = px[i]
                val a = c ushr 24
                if (a == 0) continue
                val k = smoothstep(KEY_LO, KEY_HI, dist(c, plate))
                val na = (a * k).roundToInt()
                total += a
                kept += na
                if (na > 0) out[i] = (na shl 24) or (c and 0xFFFFFF)
            }
        }
        val coverage = if (total > 0f) kept / total else 0f
        // Nothing left, or nearly everything left: the plate guess was wrong.
        if (coverage < 0.012f || coverage > 0.82f) return stats(px.copyOf(), Kind.FULL, pt, pb)
        return stats(out, Kind.KEYED, pt, pb)
    }

    /**
     * The whole analysis [IconComposer.prepare] runs: [full] is the icon, [fg] its foreground layer when it has one.
     *
     * - A foreground layer that carries its own plate (many adaptive icons put all their art, background included,
     *   into the foreground: Taobao, Hevy, Play Store, a white square in Google Maps) is not a glyph: the icon is
     *   analysed as flat instead.
     * - Flat icons with [separate] are split by [IconSegmenter] (enclosed areas such as QQ's white belly stay art);
     *   when that fails, the simple plate key ([split]) is used.
     * - Art that cannot be cut cleanly (photos, soft gradient pictures, busy game art) is [Kind.FULL] (Dark dims it).
     */
    fun analyse(full: IntArray, fg: IntArray?, w: Int, h: Int, separate: Boolean): Glyph {
        if (fg != null && !platedLayer(fg, w, h)) {
            // Real layers, but painted art (game characters) reads better dimmed whole than cut onto black.
            return if (busy(fg)) stats(full.copyOf(), Kind.FULL, 0, 0) else layered(fg, full, w, h)
        }
        val flat = split(full, w, h)
        if (flat.kind == Kind.GLYPH_ONLY || flat.kind == Kind.FULL && !separate) return flat
        if (separate) {
            IconSegmenter.segment(full, w, h)?.let { s ->
                // A background that needs three colours and leaves little art was a picture (Gallery's sky and
                // hills, Duolingo's full-bleed owl), not a plate.
                val picture = s.clusters >= 3 && s.coverage < 0.2f || s.coverage < 0.05f
                if (picture) return stats(full.copyOf(), Kind.FULL, s.plateTop, s.plateBottom)
                if (!busy(s.foreground)) return ofLayer(s.foreground, s.plateTop, s.plateBottom)
            }
        }
        if (flat.kind == Kind.KEYED && (soft(full, flat.pixels) || busy(flat.pixels))) return stats(full.copyOf(), Kind.FULL, flat.plateTop, flat.plateBottom)
        return flat
    }

    /** Notification masks often use thin white strokes on a solid coloured tile. Preserve
     * those strokes even when Dark would reject them as too small or too busy. */
    fun notificationMask(full: IntArray, size: Int): IntArray? {
        val simple = split(full, size, size)
        if (simple.kind == Kind.KEYED) return simple.pixels
        if (simple.kind == Kind.GLYPH_ONLY) return full.takeIf { it.any { p -> p ushr 24 > 0 } }
        val segmented = IconSegmenter.segment(full, size, size)
        return segmented?.foreground?.takeIf { it.any { p -> p ushr 24 > 0 } }
    }

    /** Keep real adaptive art even when Dark would dim the full picture instead. */
    fun notificationForeground(full: IntArray, fg: IntArray?, size: Int): IntArray? {
        if (fg != null && !platedLayer(fg, size, size) && fg.any { it ushr 24 > 0 }) return fg
        val art = analyse(full, null, size, size, separate = true)
        return art.pixels.takeIf { art.kind != Kind.FULL && it.any { p -> p ushr 24 > 0 } }
    }

    /**
     * True when a foreground layer is really a whole icon: its solid part is a large, filled rectangle (at least half
     * the bitmap each way, 90 % of its box solid). A real glyph rarely fills its box like that (a disc fills 79 %).
     */
    fun platedLayer(fg: IntArray, w: Int, h: Int): Boolean {
        var l = w; var t = h; var r = -1; var b = -1; var solid = 0
        for (y in 0 until h) for (x in 0 until w) if ((fg[y * w + x] ushr 24) >= 160) {
            solid++
            if (x < l) l = x
            if (x > r) r = x
            if (y < t) t = y
            b = y
        }
        if (r < 0) return false
        val bw = r - l + 1; val bh = b - t + 1
        return bw >= w * 0.5f && bh >= h * 0.5f && solid >= bw * bh * 0.9f
    }

    /**
     * Keying that left much of the art half-transparent: the "plate" was really a soft picture (Gallery's sky and
     * hills), so the cut would be fragments.
     */
    private fun soft(full: IntArray, keyed: IntArray): Boolean {
        var partial = 0; var kept = 0
        for (i in keyed.indices) {
            if ((full[i] ushr 24) < 200) continue
            val a = keyed[i] ushr 24
            if (a > 25) kept++
            if (a in 26..229) partial++
        }
        return kept > 0 && partial > kept * SOFT_SHARE
    }

    /**
     * Painted / photographic art (game characters, 3D mascots): many distinct colours in the cut foreground. Such
     * icons read better dimmed whole than cut onto black. Counts 4-bit-per-channel colour buckets holding at least
     * 0.2 % of the art.
     */
    fun busy(fg: IntArray): Boolean {
        val hist = IntArray(4096)
        var n = 0
        for (c in fg) {
            if ((c ushr 24) < 200) continue
            hist[(((c shr 20) and 0xF) shl 8) or (((c shr 12) and 0xF) shl 4) or ((c shr 4) and 0xF)]++
            n++
        }
        if (n == 0) return false
        val min = max(3, (n * 0.002f).toInt())
        return hist.count { it >= min } > BUSY_COLOURS
    }

    /** See [soft]: share of the kept art that may be half-transparent. */
    private const val SOFT_SHARE = 0.45f
    /** See [busy]. */
    const val BUSY_COLOURS = 90

    /**
     * See-through pixels well inside the solid box: the art is several shapes with gaps (a grid of tiles), not a
     * glyph on a plate. Any plate (square, squircle, circle) is solid 18 % in from its box.
     */
    private fun holed(px: IntArray, w: Int, l: Int, t: Int, r: Int, b: Int): Boolean {
        val ix = ((r - l) * 0.18f).roundToInt(); val iy = ((b - t) * 0.18f).roundToInt()
        var clear = 0; var n = 0
        for (y in t + iy..b - iy) for (x in l + ix..r - ix) {
            n++
            if ((px[y * w + x] ushr 24) < 100) clear++
        }
        return n > 0 && clear > n * 0.02f
    }

    /**
     * For sources that ship the glyph as its own layer (Nubia `_front`, adaptive foregrounds): [fg] is the glyph,
     * and the plate colour is still read from [full] so Dark can borrow it.
     */
    fun layered(fg: IntArray, full: IntArray, w: Int, h: Int): Glyph {
        val probe = split(full, w, h)
        val pt = if (probe.plateTop != 0) probe.plateTop else average(full)
        val pb = if (probe.plateBottom != 0) probe.plateBottom else pt
        return stats(fg.copyOf(), Kind.LAYERED, pt, pb)
    }

    /** A separated foreground (from [IconSegmenter]) as a layered glyph over a plate of [plateTop]..[plateBottom]. */
    fun ofLayer(fg: IntArray, plateTop: Int, plateBottom: Int): Glyph = stats(fg, Kind.LAYERED, plateTop, plateBottom)

    /** Alpha-weighted mean colour (opaque), white when fully transparent. */
    fun average(px: IntArray): Int {
        var r = 0f; var g = 0f; var b = 0f; var n = 0f
        for (c in px) {
            val a = (c ushr 24) / 255f
            if (a <= 0f) continue
            r += a * ((c shr 16) and 0xFF); g += a * ((c shr 8) and 0xFF); b += a * (c and 0xFF); n += a
        }
        if (n <= 0f) return 0xFFFFFFFF.toInt()
        return (0xFF shl 24) or ((r / n).roundToInt() shl 16) or ((g / n).roundToInt() shl 8) or (b / n).roundToInt()
    }

    private fun stats(glyph: IntArray, kind: Kind, pt: Int, pb: Int): Glyph {
        var wsum = 0f
        var lum = 0f
        var sat = 0f
        val hsl = FloatArray(3)
        for (c in glyph) {
            val a = (c ushr 24) / 255f
            if (a <= 0f) continue
            rgbToHsl(c, hsl)
            wsum += a
            lum += a * luminance(c)
            sat += a * hsl[1]
        }
        return if (wsum <= 0f) Glyph(glyph, kind, pt, pb, 0f, 0f)
        else Glyph(glyph, kind, pt, pb, lum / wsum, sat / wsum)
    }

    private fun plateAt(top: Int, bottom: Int, y: Int, boxTop: Int, boxH: Int): Int =
        mix(top, bottom, ((y - boxTop) / max(1f, boxH - 1f)).coerceIn(0f, 1f))

    // ---- Recolouring passes used by IconComposer. All keep each pixel's alpha shape. ----

    /**
     * Glyph for the Dark appearance: dark ink is flipped light; light, neutral glyphs on a coloured plate take
     * the plate's colour (as iOS does for e.g. a white phone receiver on green).
     */
    fun darkGlyph(g: Glyph): IntArray {
        val out = g.pixels.copyOf()
        val hsl = FloatArray(3)
        val plate = g.plate
        val plateHsl = FloatArray(3).also { rgbToHsl(plate, it) }
        val brand = g.hasPlate && g.saturation < 0.18f && g.luminance > 0.68f && plateHsl[1] > 0.28f
        // Only one-colour dark ink flips (black text on white); multi-colour art (QQ's penguin) keeps its colours.
        // (HSL saturation of near-black pixels is noise, so very dark glyphs flip whatever it says.)
        val flip = g.luminance < 0.32f && (g.saturation < 0.25f || g.luminance < 0.22f)
        if (!brand && !flip) return out
        for (i in out.indices) {
            val c = out[i]
            val a = c ushr 24
            if (a == 0) continue
            rgbToHsl(c, hsl)
            if (brand) {
                // Keep the glyph's shading, borrow hue and saturation from the plate, lift it so it reads on black.
                // Wide lightness range: dark details inside the glyph (a camera's lens) stay readable.
                val l = (0.28f + 0.52f * hsl[2]).coerceIn(0f, 1f)
                out[i] = (a shl 24) or (hslToRgb(plateHsl[0], max(plateHsl[1], 0.55f), l) and 0xFFFFFF)
            } else {
                out[i] = (a shl 24) or (hslToRgb(hsl[0], hsl[1], 1f - hsl[2] * 0.85f) and 0xFFFFFF)
            }
        }
        return out
    }

    /**
     * One-colour glyph: every pixel becomes [color], its alpha scaled by how much "ink" it carries, so detail
     * inside the glyph survives as lighter and darker areas. Dark glyphs count their dark parts as ink.
     */
    fun monoGlyph(g: Glyph, color: Int, floor: Float = 0.38f): IntArray {
        val out = IntArray(g.pixels.size)
        val rgb = color and 0xFFFFFF
        if (g.kind == Kind.FULL) return contrastGlyph(g, rgb, out)
        val darkInk = g.luminance < 0.42f
        for (i in out.indices) {
            val c = g.pixels[i]
            val a = c ushr 24
            if (a == 0) continue
            val lum = luminance(c)
            val ink = if (darkInk) 1f - lum else lum
            val na = (a * (floor + (1f - floor) * ink)).roundToInt().coerceIn(0, 255)
            out[i] = (na shl 24) or rgb
        }
        return out
    }

    /**
     * Busy icons with no separable plate: a straight luminance mono glyph would be a solid blob. Ink is instead how far
     * each pixel's luminance is from the icon's background tone, stretched to the icon's own range, so the shapes
     * inside read and the background fades to a faint fill.
     */
    private fun contrastGlyph(g: Glyph, rgb: Int, out: IntArray): IntArray {
        val ref = if (g.plateTop != 0) luminance(g.plate) else g.luminance
        var maxDev = 0.15f
        for (c in g.pixels) if ((c ushr 24) > 0) maxDev = max(maxDev, abs(luminance(c) - ref))
        for (i in out.indices) {
            val c = g.pixels[i]
            val a = c ushr 24
            if (a == 0) continue
            val ink = (abs(luminance(c) - ref) / maxDev).coerceIn(0f, 1f)
            out[i] = ((a * (0.16f + 0.84f * ink)).roundToInt().coerceIn(0, 255) shl 24) or rgb
        }
        return out
    }

    // ---- iOS 26 Clear / Tinted: the whole icon's brightness drives the result (no glyph cut-out) ----

    /**
     * Per-pixel tone 0..1: luminance stretched to this icon's own range (5th..97th percentile of its solid pixels),
     * so a blue plate with a white glyph and a white plate with a blue glyph both use the full range.
     * Transparent pixels get 0.
     */
    fun tones(px: IntArray): FloatArray {
        val hist = IntArray(256)
        var n = 0
        for (c in px) if ((c ushr 24) >= 128) { hist[(luminance(c) * 255f).roundToInt().coerceIn(0, 255)]++; n++ }
        val out = FloatArray(px.size)
        if (n == 0) return out
        fun pct(p: Float): Float {
            var acc = 0
            val target = (n * p).roundToInt()
            for (i in 0..255) { acc += hist[i]; if (acc >= target) return i / 255f }
            return 1f
        }
        var lo = pct(0.05f)
        var hi = pct(0.97f)
        if (hi - lo < 0.3f) {
            // Nearly flat icon: keep its absolute brightness instead of blowing up noise.
            val mid = (hi + lo) / 2f
            lo = (mid - 0.5f).coerceAtLeast(0f); hi = (lo + 1f).coerceAtMost(1f)
        }
        val span = hi - lo
        for (i in px.indices) {
            val c = px[i]
            if ((c ushr 24) == 0) continue
            out[i] = ((luminance(c) - lo) / span).coerceIn(0f, 1f)
        }
        return out
    }

    /**
     * Clear: white whose opacity follows the tone. Bright parts read as milky white, dark and coloured parts become
     * see-through glass (Safari's blue plate vanishes, its compass stays; Stream's white plate stays a milky tile).
     */
    fun clearLayer(px: IntArray, tone: FloatArray, dark: Boolean): IntArray {
        val out = IntArray(px.size)
        val floor = if (dark) 0.02f else 0.05f
        val top = if (dark) 0.94f else 0.97f
        for (i in px.indices) {
            val a = px[i] ushr 24
            if (a == 0) continue
            val t = tone[i]
            val k = floor + (top - floor) * (t * t * (3f - 2f * t))
            out[i] = ((a * k).roundToInt().coerceIn(0, 255) shl 24) or 0xFFFFFF
        }
        return out
    }

    /** Deep and pale shades of [tint] that Tinted maps an icon between. */
    /**
     * Deep (plate) and pale (glyph) shades. [glyph] is the user's own glyph colour, or [IconStyle.FOLLOW] for a
     * pale shade of [tint]. An own colour keeps its saturation (so it reads as that colour) and stays light
     * enough to stand off the deep plate.
     */
    fun tintPair(tint: Int, dark: Boolean, glyph: Int = IconStyle.FOLLOW): Pair<Int, Int> {
        val hsl = FloatArray(3).also { rgbToHsl(tint, it) }
        val s = hsl[1].coerceAtLeast(0.25f)
        val deep = if (dark) hslToRgb(hsl[0], s, 0.17f) else hslToRgb(hsl[0], s * 0.85f, 0.40f)
        val pale = if (glyph != IconStyle.FOLLOW) {
            val g = FloatArray(3).also { rgbToHsl(glyph, it) }
            val gs = IconStyle.hsvSaturation(glyph)
            hslToRgb(g[0], gs, if (dark) 0.80f - 0.18f * gs else 0.95f - 0.27f * gs)
        } else if (dark) hslToRgb(hsl[0], s * 0.55f, 0.80f) else hslToRgb(hsl[0], s * 0.35f, 0.95f)
        return deep to pale
    }

    /** Clear for a layered icon: the foreground becomes white, keeping some of its shading; the plate is glass. */
    fun clearForeground(fg: IntArray, tone: FloatArray, dark: Boolean): IntArray {
        val out = IntArray(fg.size)
        val floor = if (dark) 0.60f else 0.66f
        for (i in fg.indices) {
            val a = fg[i] ushr 24
            if (a == 0) continue
            val k = floor + (1f - floor) * tone[i]
            out[i] = ((a * k).roundToInt().coerceIn(0, 255) shl 24) or 0xFFFFFF
        }
        return out
    }

    /** Tinted for a layered icon: the foreground in pale tint, its own shading kept as a lighter-to-paler ramp. */
    fun tintForeground(fg: IntArray, tone: FloatArray, tint: Int, dark: Boolean, glyph: Int = IconStyle.FOLLOW): IntArray {
        val (deep, pale) = tintPair(tint, dark, glyph)
        // An own glyph colour stays close to that colour in the shadows; the default ramps from the plate's tone.
        val mid = mix(deep, pale, if (glyph != IconStyle.FOLLOW) 0.85f else 0.62f)
        val out = IntArray(fg.size)
        for (i in fg.indices) {
            val a = fg[i] ushr 24
            if (a == 0) continue
            out[i] = (a shl 24) or (mix(mid, pale, tone[i]) and 0xFFFFFF)
        }
        return out
    }

    /** Tinted: a two-tone map from a deep to a pale shade of [tint], slightly translucent so the wallpaper glows through. */
    fun tintLayer(px: IntArray, tone: FloatArray, tint: Int, dark: Boolean, glyph: Int = IconStyle.FOLLOW): IntArray {
        val (deep, pale) = tintPair(tint, dark, glyph)
        val base = if (dark) 0.88f else 0.80f
        val out = IntArray(px.size)
        for (i in px.indices) {
            val a = px[i] ushr 24
            if (a == 0) continue
            val t = tone[i]
            val rgb = mix(deep, pale, t) and 0xFFFFFF
            out[i] = ((a * (base + (1f - base) * t)).roundToInt().coerceIn(0, 255) shl 24) or rgb
        }
        return out
    }

    // ---- Colour helpers ----

    fun luminance(c: Int): Float {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
    }

    fun dist(a: Int, b: Int): Float {
        val dr = ((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)
        val dg = ((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)
        val db = (a and 0xFF) - (b and 0xFF)
        return sqrt((dr * dr + dg * dg + db * db).toFloat())
    }

    /** Opaque mix of two colours' RGB, [f] = 0 gives [a]. */
    fun mix(a: Int, b: Int, f: Float): Int {
        val t = f.coerceIn(0f, 1f)
        fun ch(s: Int) = ((((a shr s) and 0xFF) * (1f - t)) + (((b shr s) and 0xFF) * t)).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    fun smoothstep(lo: Float, hi: Float, v: Float): Float {
        val x = ((v - lo) / (hi - lo)).coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    fun rgbToHsl(c: Int, out: FloatArray) {
        val r = ((c shr 16) and 0xFF) / 255f
        val g = ((c shr 8) and 0xFF) / 255f
        val b = (c and 0xFF) / 255f
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val l = (mx + mn) / 2f
        val d = mx - mn
        if (d < 1e-5f) { out[0] = 0f; out[1] = 0f; out[2] = l; return }
        val s = if (l > 0.5f) d / (2f - mx - mn) else d / (mx + mn)
        val h = when (mx) {
            r -> ((g - b) / d + (if (g < b) 6f else 0f))
            g -> ((b - r) / d + 2f)
            else -> ((r - g) / d + 4f)
        } * 60f
        out[0] = h; out[1] = s; out[2] = l
    }

    fun hslToRgb(h: Float, s: Float, l: Float): Int {
        val c = (1f - abs(2f * l - 1f)) * s
        val hp = ((h % 360f) + 360f) % 360f / 60f
        val x = c * (1f - abs(hp % 2f - 1f))
        val (r1, g1, b1) = when (hp.toInt()) {
            0 -> Triple(c, x, 0f)
            1 -> Triple(x, c, 0f)
            2 -> Triple(0f, c, x)
            3 -> Triple(0f, x, c)
            4 -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        val m = l - c / 2f
        fun ch(v: Float) = ((v + m) * 255f).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(r1) shl 16) or (ch(g1) shl 8) or ch(b1)
    }

    /** Per-channel median of up to a few thousand opaque samples. */
    private class Samples {
        private val r = IntArray(256)
        private val g = IntArray(256)
        private val b = IntArray(256)
        var n = 0
            private set

        fun add(c: Int) {
            r[(c shr 16) and 0xFF]++
            g[(c shr 8) and 0xFF]++
            b[c and 0xFF]++
            n++
        }

        fun median(): Int {
            fun med(h: IntArray): Int {
                var acc = 0
                for (i in 0..255) { acc += h[i]; if (acc * 2 >= n) return i }
                return 255
            }
            return (0xFF shl 24) or (med(r) shl 16) or (med(g) shl 8) or med(b)
        }
    }
}
