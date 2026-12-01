package dev.nebula.glass

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmoothCornersTest {
    private val eps = 1e-3f

    @Test
    fun `zero smoothing is a plain circular corner`() {
        val k = SmoothCorners.params(20f, 0f, 100f)
        assertEquals(20f, k.p, eps)
        assertEquals(90f, k.arcDegrees, eps)
        assertEquals(0f, k.b, eps)
        assertEquals(0f, k.c, eps)
        assertEquals(0f, k.d, eps)
    }

    @Test
    fun `ios smoothing reaches further along the edge and shortens the arc`() {
        val k = SmoothCorners.params(20f, SmoothCorners.IOS_SMOOTHING, 100f)
        assertEquals(32f, k.p, eps)              // (1 + 0.6) * r
        assertEquals(36f, k.arcDegrees, eps)     // 90 * (1 - 0.6)
        assertTrue(k.a > 0f && k.b > 0f && k.c > 0f && k.d > 0f)
        // The pieces add up to the corner's edge budget.
        val arcSection = kotlin.math.sin(Math.toRadians(18.0)).toFloat() * 20f * kotlin.math.sqrt(2f)
        assertEquals(k.p, k.a + k.b + k.c + k.d + arcSection, 0.05f)
    }

    @Test
    fun `smoothing gives way when the edge is too short`() {
        // Circle: radius is half the side, so no room for smoothing at all.
        val k = SmoothCorners.params(50f, SmoothCorners.IOS_SMOOTHING, 50f)
        assertEquals(50f, k.p, eps)
        assertEquals(90f, k.arcDegrees, eps)
    }

    @Test
    fun `saturation never moves the hue, even through grey`() {
        val start = IconStyle().withHue(212f).withSaturation(0.7f)
        val grey = start.withSaturation(0f)
        assertEquals(212f, grey.hue, eps)
        val back = grey.withSaturation(0.8f)
        assertEquals(212f, back.hue, eps)
        assertEquals(212f, IconStyle.hueOf(back.tint), 1.5f)
        // Fine steps near grey used to make the derived hue jump; the stored one is untouched.
        var s = back
        for (k in 0..20) s = s.withSaturation(k / 200f)
        assertEquals(212f, s.hue, eps)
        // Old saves without "hue" take it from the colour once; new saves keep it exactly.
        assertEquals(212f, IconStyle.fromJson(JSONObject(back.toJson().toString())).hue, eps)
        val legacy = IconStyle.fromJson(JSONObject().put("tint", 0xFF33CC66.toInt()))
        assertEquals(IconStyle.hueOf(0xFF33CC66.toInt()), legacy.hue, eps)
        // A grey swatch keeps the current hue.
        assertEquals(212f, back.withTint(0xFF808080.toInt()).hue, eps)
    }

    @Test
    fun `icon shape round trips and only counts as active when changed`() {
        assertTrue(IconShape().isDefault)
        assertFalse(IconStyle().isActive)
        val style = IconStyle(shape = IconShape(corner = 28, smooth = false, scale = 112))
        assertTrue(style.isActive)
        val back = IconStyle.fromJson(JSONObject(style.toJson().toString()))
        assertEquals(style.shape, back.shape)
        // Out-of-range values are clamped.
        val wild = IconStyle.fromJson(JSONObject().put("corner", 99).put("scale", 400))
        assertEquals(IconShape.MAX_CORNER, wild.shape.corner)
        assertEquals(IconShape.MAX_SCALE, wild.shape.scale)
    }
}
