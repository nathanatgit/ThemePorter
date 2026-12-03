package dev.nebula.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlyphMathTest {
    private val n = 64

    /** A full-bleed [plate] square with a [glyph]-coloured disc of radius [r] in the middle. */
    private fun icon(plate: Int, glyph: Int, r: Int = 14, bottomPlate: Int = plate): IntArray = IntArray(n * n) { i ->
        val x = i % n; val y = i / n
        val dx = x - n / 2; val dy = y - n / 2
        if (dx * dx + dy * dy <= r * r) glyph else GlyphMath.mix(plate, bottomPlate, y / (n - 1f))
    }

    private fun alphaAt(px: IntArray, x: Int, y: Int) = px[y * n + x] ushr 24

    @Test
    fun `keys a white plate out and keeps the glyph`() {
        val g = GlyphMath.split(icon(0xFFFFFFFF.toInt(), 0xFF1E88E5.toInt()), n, n)
        assertEquals(GlyphMath.Kind.KEYED, g.kind)
        assertEquals(0, alphaAt(g.pixels, 3, 3))
        assertEquals(255, alphaAt(g.pixels, n / 2, n / 2))
        assertEquals(0xFFFFFFFF.toInt(), g.plate)
    }

    @Test
    fun `follows a vertical plate gradient`() {
        val g = GlyphMath.split(icon(0xFF4CAF50.toInt(), 0xFFFFFFFF.toInt(), bottomPlate = 0xFF1B5E20.toInt()), n, n)
        assertEquals(GlyphMath.Kind.KEYED, g.kind)
        assertEquals(0, alphaAt(g.pixels, n / 2, 4))
        assertEquals(0, alphaAt(g.pixels, n / 2, n - 5))
        assertEquals(255, alphaAt(g.pixels, n / 2, n / 2))
    }

    @Test
    fun `transparent glyph art is reported as glyph only`() {
        // An "L": strokes on transparency, nowhere near filling its box.
        val px = IntArray(n * n) { i ->
            val x = i % n; val y = i / n
            if ((x in 24..28 && y in 10..54) || (y in 50..54 && x in 24..50)) 0xFF000000.toInt() else 0
        }
        assertEquals(GlyphMath.Kind.GLYPH_ONLY, GlyphMath.split(px, n, n).kind)
    }

    @Test
    fun `keys a plate inside a padded launcher bitmap`() {
        // Nubia: a 149 px bitmap whose icon spans only pixels 36..112.
        val w = 149
        val px = IntArray(w * w) { i ->
            val x = i % w; val y = i / w
            when {
                x !in 36..112 || y !in 36..112 -> 0
                (x - 74) * (x - 74) + (y - 74) * (y - 74) <= 15 * 15 -> 0xFF1E88E5.toInt()
                else -> 0xFFFFFFFF.toInt()
            }
        }
        val g = GlyphMath.split(px, w, w)
        assertEquals(GlyphMath.Kind.KEYED, g.kind)
        assertEquals(0, g.pixels[40 * w + 40] ushr 24)
        assertEquals(255, g.pixels[74 * w + 74] ushr 24)
    }

    @Test
    fun `busy art without a uniform plate falls back to full`() {
        var seed = 7
        val px = IntArray(n * n) {
            seed = seed * 1103515245 + 12345
            0xFF000000.toInt() or (seed ushr 8 and 0xFFFFFF)
        }
        assertEquals(GlyphMath.Kind.FULL, GlyphMath.split(px, n, n).kind)
    }

    @Test
    fun `dark glyph takes a white plate's place as light ink`() {
        val g = GlyphMath.split(icon(0xFFFFFFFF.toInt(), 0xFF101010.toInt()), n, n)
        val dark = GlyphMath.darkGlyph(g)
        assertTrue(GlyphMath.luminance(dark[(n / 2) * n + n / 2]) > 0.7f)
    }

    @Test
    fun `white glyph on a brand plate borrows the plate colour in dark`() {
        val green = 0xFF25D366.toInt()
        val g = GlyphMath.split(icon(green, 0xFFFFFFFF.toInt()), n, n)
        val c = GlyphMath.darkGlyph(g)[(n / 2) * n + n / 2]
        val hsl = FloatArray(3).also { GlyphMath.rgbToHsl(c, it) }
        val plateHsl = FloatArray(3).also { GlyphMath.rgbToHsl(green, it) }
        assertTrue("hue ${hsl[0]} vs ${plateHsl[0]}", kotlin.math.abs(hsl[0] - plateHsl[0]) < 4f)
        assertTrue(hsl[1] > 0.4f)
    }

    @Test
    fun `mono glyph uses one colour and keeps shape`() {
        val g = GlyphMath.split(icon(0xFFFFFFFF.toInt(), 0xFF1E88E5.toInt()), n, n)
        val mono = GlyphMath.monoGlyph(g, 0xFFFF0000.toInt())
        assertEquals(0xFF0000, mono[(n / 2) * n + n / 2] and 0xFFFFFF)
        assertEquals(0, alphaAt(mono, 2, 2))
    }

    @Test
    fun `busy icons keep their shapes as a mono glyph instead of a blob`() {
        var seed = 3
        // Noisy mid-grey background with a bright square in the middle.
        val px = IntArray(n * n) { i ->
            val x = i % n; val y = i / n
            seed = seed * 1103515245 + 12345
            if (x in 24..40 && y in 24..40) 0xFFFFFFFF.toInt()
            else { val v = 90 + ((seed ushr 16) and 0x3F); 0xFF000000.toInt() or (v shl 16) or ((seed ushr 8 and 0xFF) shl 8) or (v / 2) }
        }
        val g = GlyphMath.split(px, n, n)
        assertEquals(GlyphMath.Kind.FULL, g.kind)
        val mono = GlyphMath.monoGlyph(g, 0xFFFFFFFF.toInt())
        val centre = mono[32 * n + 32] ushr 24
        val edge = mono[4 * n + 4] ushr 24
        assertTrue("centre $centre should be much stronger than edge $edge", centre > edge + 80)
    }

    @Test
    fun `hsl round trips`() {
        val hsl = FloatArray(3)
        for (c in intArrayOf(0xFF336699.toInt(), 0xFFFF8800.toInt(), 0xFF00FF00.toInt(), 0xFF808080.toInt())) {
            GlyphMath.rgbToHsl(c, hsl)
            assertTrue(GlyphMath.dist(c, GlyphMath.hslToRgb(hsl[0], hsl[1], hsl[2])) <= 2f)
        }
    }

    @Test
    fun `icon style round trips inside the config`() {
        val style = IconStyle(
            appearance = IconAppearance.TINTED,
            tone = IconTone.DARK,
            tint = 0xFFAA3377.toInt(),
            source = IconSourceRef("pack_1", "Pack", IconSourceRef.KIND_PACK, 412, 99L),
        )
        val restored = GlassConfig.parse(GlassConfig.defaults().copy(icons = style).toJson()).icons
        assertEquals(style, restored)
        assertEquals(IconRender.TINTED_DARK, restored.render(night = false))
        assertEquals(IconRender.CLEAR_LIGHT, IconStyle(IconAppearance.CLEAR).render(night = false))
        assertEquals(IconRender.CLEAR_DARK, IconStyle(IconAppearance.CLEAR).render(night = true))
        assertNull(IconSourceRef.fromJson(org.json.JSONObject().put("id", "../evil")))
    }

    @Test
    fun `a foreground layer that carries its own plate is analysed as a flat icon`() {
        // Hevy / Taobao: the adaptive foreground is the whole icon, background included.
        val whole = icon(0xFF000000.toInt(), 0xFFFFFFFF.toInt())
        assertTrue(GlyphMath.platedLayer(whole, n, n))
        val g = GlyphMath.analyse(whole, whole, n, n, separate = true)
        assertTrue(g.hasPlate)
        assertEquals(0, alphaAt(g.pixels, 3, 3))
        assertEquals(255, alphaAt(g.pixels, n / 2, n / 2))
        // White glyph on a black plate stays white in Dark (no flip).
        assertEquals(0xFFFFFF, GlyphMath.darkGlyph(g)[(n / 2) * n + n / 2] and 0xFFFFFF)
    }

    @Test
    fun `a real foreground glyph stays a layer`() {
        val disc = IntArray(n * n) { i ->
            val dx = i % n - n / 2; val dy = i / n - n / 2
            if (dx * dx + dy * dy <= 28 * 28) 0xFF1E88E5.toInt() else 0
        }
        assertTrue(!GlyphMath.platedLayer(disc, n, n))
        assertEquals(GlyphMath.Kind.LAYERED, GlyphMath.analyse(icon(0xFFFFFFFF.toInt(), 0xFF1E88E5.toInt(), r = 28), disc, n, n, true).kind)
    }

    @Test
    fun `a white plate icon is separated, not dimmed`() {
        val g = GlyphMath.analyse(icon(0xFFFFFFFF.toInt(), 0xFF1E88E5.toInt()), null, n, n, separate = true)
        assertTrue(g.kind != GlyphMath.Kind.FULL)
        assertEquals(0, alphaAt(g.pixels, 3, 3))
    }

    @Test
    fun `near-black multi-colour ink is lifted in Dark`() {
        val g = GlyphMath.ofLayer(IntArray(n * n) { 0xFF101418.toInt() }, 0xFFFFFFFF.toInt(), 0xFFFFFFFF.toInt())
        assertTrue(GlyphMath.luminance(GlyphMath.darkGlyph(g)[0]) > 0.7f)
    }
}
