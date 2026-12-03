package dev.nebula.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IconSegmenterTest {
    private val n = 96

    private fun at(px: IntArray, x: Int, y: Int) = px[y * n + x] ushr 24

    /** A ring ("O") glyph of [glyph] on a background given per pixel by [bg]. */
    private fun ring(glyph: Int, bg: (Int, Int) -> Int): IntArray = IntArray(n * n) { i ->
        val x = i % n; val y = i / n
        val d2 = (x - 48) * (x - 48) + (y - 48) * (y - 48)
        if (d2 in 16 * 16..26 * 26) glyph else bg(x, y)
    }

    @Test
    fun `separates a ring on a vertical gradient and keeps its counter as background`() {
        val px = ring(0xFFFFFFFF.toInt()) { _, y -> GlyphMath.mix(0xFF3A7BD5.toInt(), 0xFF00D2FF.toInt(), y / (n - 1f)) }
        val r = IconSegmenter.segment(px, n, n)
        assertNotNull(r)
        r!!
        assertEquals(255, at(r.foreground, 48, 48 - 21))   // on the ring
        assertEquals(0, at(r.foreground, 48, 48))          // counter (hole) -> background
        assertEquals(0, at(r.foreground, 4, 4))            // plate corner
        assertEquals(0, at(r.foreground, 4, n - 5))        // plate, other end of the gradient
    }

    @Test
    fun `keeps a large white area enclosed by art on a white plate`() {
        // QQ: a black ring around a white belly, on a white plate. The belly is art, not a hole.
        val px = ring(0xFF111111.toInt()) { _, _ -> 0xFFFFFFFF.toInt() }
        val r = IconSegmenter.segment(px, n, n)!!
        assertEquals(255, at(r.foreground, 48, 48))
        assertEquals(0, at(r.foreground, 4, 4))
    }

    @Test
    fun `handles a two-tone plate`() {
        val px = ring(0xFFFFFFFF.toInt()) { _, y -> if (y < n / 2) 0xFFE53935.toInt() else 0xFF1E88E5.toInt() }
        val r = IconSegmenter.segment(px, n, n)!!
        assertEquals(0, at(r.foreground, 10, 10))
        assertEquals(0, at(r.foreground, 10, n - 10))
        assertEquals(255, at(r.foreground, 48 + 21, 48))
    }

    @Test
    fun `edge pixels are decontaminated from the plate colour`() {
        // Anti-aliased edge: 50 % white glyph over pure red plate.
        val red = 0xFFFF0000.toInt()
        val px = ring(0xFFFFFFFF.toInt()) { _, _ -> red }
        // Soften one edge pixel just outside the ring.
        val ex = 48 + 27
        px[48 * n + ex] = GlyphMath.mix(red, 0xFFFFFFFF.toInt(), 0.5f)
        val r = IconSegmenter.segment(px, n, n)!!
        val c = r.foreground[48 * n + ex]
        if ((c ushr 24) > 0) {
            // Whatever alpha it got, its colour must lean back to white, not stay pink.
            assertTrue("g=${(c shr 8) and 0xFF}", ((c shr 8) and 0xFF) > 150)
        }
    }

    @Test
    fun `refuses noise`() {
        var seed = 11
        val px = IntArray(n * n) {
            seed = seed * 1103515245 + 12345
            0xFF000000.toInt() or (seed ushr 8 and 0xFFFFFF)
        }
        assertNull(IconSegmenter.segment(px, n, n))
    }

    @Test
    fun `clear layer makes bright parts white and dark parts glass`() {
        val px = ring(0xFFFFFFFF.toInt()) { _, _ -> 0xFF1565C0.toInt() }
        val tone = GlyphMath.tones(px)
        val clear = GlyphMath.clearLayer(px, tone, dark = false)
        assertTrue(at(clear, 48, 48 - 21) > 230)   // white ring -> opaque white
        assertTrue(at(clear, 6, 6) < 30)            // blue plate -> see-through
        assertEquals(0xFFFFFF, clear[(48 - 21) * n + 48] and 0xFFFFFF)
    }

    @Test
    fun `tinted layer maps dark to deep and light to pale`() {
        val px = ring(0xFFFFFFFF.toInt()) { _, _ -> 0xFF202020.toInt() }
        val tone = GlyphMath.tones(px)
        val t = GlyphMath.tintLayer(px, tone, 0xFF2E7DFF.toInt(), dark = false)
        val plate = GlyphMath.luminance(t[6 * n + 6])
        val glyph = GlyphMath.luminance(t[(48 - 21) * n + 48])
        assertTrue("plate $plate glyph $glyph", glyph > plate + 0.4f)
    }
}
