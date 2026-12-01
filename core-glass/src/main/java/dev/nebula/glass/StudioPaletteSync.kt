package dev.nebula.glass

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Unified palette extracted from any Studio wallpaper source (MTZ wallpaper, custom image,
 * GeneratedWallpaper 3-color gradient, or live device wallpaper) and mapped to both
 * ThemePorter icon-plate roles and Liquid Glass Light/Dark 3-channel presets.
 *
 * All color math is pure Kotlin (no android.graphics.Color runtime calls) so unit tests run
 * deterministically on the JVM without Robolectric.
 */
data class StudioPalette(
    val swatches: List<Int>,
    val primaryAccent: Int,
    val secondaryAccent: Int,
    val porterPadColor: Long,
    val porterGlyphTint: Long,
) {
    fun applyToLightGlass(base: GlobalStyle = GlobalStyle()): GlobalStyle {
        val body = StudioPaletteSync.tonedRgb(primaryAccent, 0.36f, 0.56f)
        val edge = StudioPaletteSync.tonedRgb(secondaryAccent, 0.74f, 0.86f)
        val glow = StudioPaletteSync.tonedRgb(primaryAccent, 0.54f, 0.68f)
        return base.copy(
            tinted = true,
            color = body,
            intensity = 42,
            edgeColor = edge,
            glowColor = glow,
        )
    }

    fun applyToDarkGlass(base: GlobalStyle = GlobalStyle()): GlobalStyle {
        val body = StudioPaletteSync.tonedRgb(primaryAccent, 0.22f, 0.38f)
        val edge = StudioPaletteSync.tonedRgb(secondaryAccent, 0.64f, 0.78f)
        val glow = StudioPaletteSync.tonedRgb(primaryAccent, 0.44f, 0.58f)
        return base.copy(
            tinted = true,
            color = body,
            intensity = 48,
            edgeColor = edge,
            glowColor = glow,
        )
    }

    fun toGlassIconSpec(
        glowAngle: Int = GlobalStyle.DEFAULT_GLOW_ANGLE,
        wallpaperBacked: Boolean = true,
    ): GlassIconSpec {
        val bodyTint = StudioPaletteSync.tonedRgb(primaryAccent, 0.34f, 0.54f)
        val edge = StudioPaletteSync.tonedRgb(secondaryAccent, 0.76f, 0.90f)
        val glow = StudioPaletteSync.tonedRgb(primaryAccent, 0.54f, 0.72f)
        val backing = StudioPaletteSync.tonedRgb(primaryAccent, 0.14f, 0.24f)
        return GlassIconSpec(
            frost = 100,
            glow = 115,
            glowAngle = ((glowAngle % 360) + 360) % 360,
            bodyAlpha = 44,
            tinted = true,
            tintColor = bodyTint,
            edgeColor = edge,
            glowColor = glow,
            wallpaperBacked = wallpaperBacked,
            backingColor = backing,
        )
    }
}

object StudioPaletteSync {
    private const val FALLBACK_PRIMARY = 0xFF4A6CF7.toInt()
    private const val FALLBACK_SECONDARY = 0xFFA78BFA.toInt()

    fun fromBitmap(bitmap: Bitmap): StudioPalette {
        val w = 48
        val h = (48f * bitmap.height / max(1, bitmap.width)).roundToInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        if (small !== bitmap) small.recycle()
        return fromPixels(pixels)
    }

    fun fromSeeds(colors: IntArray): StudioPalette {
        val expanded = ArrayList<Int>(colors.size * 4)
        for (c in colors) {
            val opaque = c or 0xFF000000.toInt()
            repeat(4) { expanded.add(opaque) }
        }
        return fromPixels(expanded.toIntArray())
    }

    fun fromPixels(pixels: IntArray): StudioPalette {
        if (pixels.isEmpty()) return buildPalette(listOf(FALLBACK_PRIMARY, FALLBACK_SECONDARY))

        // 5-bit per channel quantization (32768 max buckets; sparse HashMap keeps work tiny).
        class Bucket(var count: Int = 0, var rSum: Long = 0, var gSum: Long = 0, var bSum: Long = 0)
        val buckets = HashMap<Int, Bucket>()
        for (p in pixels) {
            val a = (p ushr 24) and 0xFF
            if (a < 128) continue
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            val key = ((r shr 3) shl 10) or ((g shr 3) shl 5) or (b shr 3)
            val bucket = buckets.getOrPut(key) { Bucket() }
            bucket.count++
            bucket.rSum += r
            bucket.gSum += g
            bucket.bSum += b
        }
        if (buckets.isEmpty()) return buildPalette(listOf(FALLBACK_PRIMARY, FALLBACK_SECONDARY))

        val hsv = FloatArray(3)
        data class Candidate(val rgb: Int, val score: Float, val hue: Float, val sat: Float, val valV: Float)
        val candidates = buckets.values.map { b ->
            val rgb = argb(
                255,
                (b.rSum / b.count).toInt(),
                (b.gSum / b.count).toInt(),
                (b.bSum / b.count).toInt(),
            )
            rgbToHsv(rgb, hsv)
            val satWeight = 0.25f + 1.6f * hsv[1]
            val lumBalance = 1f - abs(hsv[2] - 0.62f) * 0.7f
            Candidate(rgb, b.count * satWeight * lumBalance, hsv[0], hsv[1], hsv[2])
        }.sortedByDescending { it.score }

        val selected = ArrayList<Int>(6)
        for (c in candidates) {
            if (selected.none { colorDistance(it, c.rgb) < 58 }) {
                selected.add(c.rgb)
                if (selected.size == 6) break
            }
        }
        if (selected.isEmpty()) selected.add(candidates.first().rgb)
        return buildPalette(selected)
    }

    private fun buildPalette(swatches: List<Int>): StudioPalette {
        val hsv = FloatArray(3)
        val primaryRaw = swatches.maxByOrNull { c ->
            rgbToHsv(c, hsv)
            hsv[1] * 2f + (1f - abs(hsv[2] - 0.6f))
        } ?: FALLBACK_PRIMARY
        val primary = ensureMinimumChroma(primaryRaw)

        val secondaryRaw = swatches
            .filter { colorDistance(it, primary) >= 64 }
            .maxByOrNull { c ->
                rgbToHsv(c, hsv)
                hsv[1] * 2f + (1f - abs(hsv[2] - 0.65f))
            }
        val secondary = secondaryRaw?.let(::ensureMinimumChroma) ?: shiftHue(primary, 38f)

        val pad = tonedRgb(primary, 0.76f, 0.90f)
        val glyph = tonedRgb(primary, 0.14f, 0.26f)
        return StudioPalette(
            swatches = swatches.take(6),
            primaryAccent = primary,
            secondaryAccent = secondary,
            porterPadColor = pad.toLong() and 0xFFFFFFFFL,
            porterGlyphTint = glyph.toLong() and 0xFFFFFFFFL,
        )
    }

    private fun ensureMinimumChroma(rgb: Int): Int {
        val hsv = FloatArray(3)
        rgbToHsv(rgb, hsv)
        if (hsv[1] < 0.08f) {
            // Neutral wallpapers still yield a refined blue-slate accent instead of flat grey.
            hsv[0] = 222f
            hsv[1] = 0.28f
            hsv[2] = hsv[2].coerceIn(0.45f, 0.85f)
            return hsvToRgb(hsv[0], hsv[1], hsv[2])
        }
        hsv[1] = hsv[1].coerceAtLeast(0.28f)
        hsv[2] = hsv[2].coerceIn(0.35f, 0.95f)
        return hsvToRgb(hsv[0], hsv[1], hsv[2])
    }

    private fun shiftHue(rgb: Int, degrees: Float): Int {
        val hsv = FloatArray(3)
        rgbToHsv(rgb, hsv)
        return hsvToRgb((hsv[0] + degrees + 360f) % 360f, hsv[1].coerceAtLeast(0.30f), hsv[2].coerceIn(0.45f, 0.92f))
    }

    fun argb(a: Int, r: Int, g: Int, b: Int): Int =
        ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    fun relativeLuminance(rgb: Int): Float {
        fun lin(c: Int): Double {
            val v = (c and 0xFF) / 255.0
            return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
        }
        val r = lin(rgb shr 16)
        val g = lin(rgb shr 8)
        val b = lin(rgb)
        return (0.2126 * r + 0.7152 * g + 0.0722 * b).toFloat()
    }

    fun tonedRgb(rgb: Int, minLum: Float, maxLum: Float): Int {
        val l = relativeLuminance(rgb).coerceAtLeast(0.0001f)
        if (l in minLum..maxLum) return rgb or 0xFF000000.toInt()
        fun channel(shift: Int): Int {
            val v = ((rgb ushr shift) and 0xFF) / 255.0
            var linear = if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
            linear = if (l > maxLum) linear * maxLum / l else linear + (1.0 - linear) * (minLum - l) / (1.0 - l)
            val out = if (linear <= 0.0031308) linear * 12.92 else 1.055 * linear.pow(1.0 / 2.4) - 0.055
            return (out * 255.0).roundToInt().coerceIn(0, 255)
        }
        return argb(255, channel(16), channel(8), channel(0))
    }

    fun rgbToHsv(rgb: Int, out: FloatArray) {
        val r = ((rgb ushr 16) and 0xFF) / 255f
        val g = ((rgb ushr 8) and 0xFF) / 255f
        val b = (rgb and 0xFF) / 255f
        val cMax = max(r, max(g, b))
        val cMin = min(r, min(g, b))
        val delta = cMax - cMin
        var h = when {
            delta == 0f -> 0f
            cMax == r -> 60f * (((g - b) / delta) % 6f)
            cMax == g -> 60f * (((b - r) / delta) + 2f)
            else -> 60f * (((r - g) / delta) + 4f)
        }
        if (h < 0f) h += 360f
        val s = if (cMax == 0f) 0f else delta / cMax
        out[0] = h
        out[1] = s
        out[2] = cMax
    }

    fun hsvToRgb(h: Float, s: Float, v: Float): Int {
        val hue = ((h % 360f) + 360f) % 360f
        val sat = s.coerceIn(0f, 1f)
        val bri = v.coerceIn(0f, 1f)
        val c = bri * sat
        val x = c * (1f - abs((hue / 60f) % 2f - 1f))
        val m = bri - c
        val (rf, gf, bf) = when {
            hue < 60f -> Triple(c, x, 0f)
            hue < 120f -> Triple(x, c, 0f)
            hue < 180f -> Triple(0f, c, x)
            hue < 240f -> Triple(0f, x, c)
            hue < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        return argb(
            255,
            ((rf + m) * 255f).roundToInt().coerceIn(0, 255),
            ((gf + m) * 255f).roundToInt().coerceIn(0, 255),
            ((bf + m) * 255f).roundToInt().coerceIn(0, 255),
        )
    }

    private fun colorDistance(a: Int, b: Int): Int =
        abs(((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF)) +
            abs(((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF)) +
            abs((a and 0xFF) - (b and 0xFF))
}
