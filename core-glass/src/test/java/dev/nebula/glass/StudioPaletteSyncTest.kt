package dev.nebula.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class StudioPaletteSyncTest {

    @Test
    fun `extracts distinct swatches from colorful pixel field`() {
        val pixels = IntArray(400) { idx ->
            when {
                idx < 180 -> 0xFF1E88E5.toInt()
                idx < 320 -> 0xFFFF6D00.toInt()
                else -> 0xFF2E7D32.toInt()
            }
        }
        val palette = StudioPaletteSync.fromPixels(pixels)
        assertTrue(palette.swatches.size >= 3)
        assertTrue((palette.primaryAccent ushr 24) == 0xFF)
        assertNotEquals(palette.primaryAccent, palette.secondaryAccent)
    }

    @Test
    fun `neutral or empty input still yields valid non-grey accent palette`() {
        val empty = StudioPaletteSync.fromPixels(IntArray(0))
        assertTrue((empty.primaryAccent ushr 24) == 0xFF)
        assertTrue((empty.porterPadColor ushr 24) == 0xFFL)

        val greys = IntArray(100) { 0xFF787878.toInt() }
        val neutral = StudioPaletteSync.fromPixels(greys)
        val hsv = FloatArray(3)
        StudioPaletteSync.rgbToHsv(neutral.primaryAccent, hsv)
        assertTrue(hsv[1] >= 0.2f)
    }

    @Test
    fun `light and dark glass mappings keep distinct luminance bands`() {
        val palette = StudioPaletteSync.fromSeeds(intArrayOf(0xFF5B7CFA.toInt(), 0xFF1B2A6B.toInt(), 0xFFA78BFA.toInt()))
        val light = palette.applyToLightGlass()
        val dark = palette.applyToDarkGlass()

        assertTrue(light.tinted)
        assertTrue(dark.tinted)
        val lightLum = StudioPaletteSync.relativeLuminance(light.color)
        val darkLum = StudioPaletteSync.relativeLuminance(dark.color)
        assertTrue("Expected light luminance ($lightLum) > dark luminance ($darkLum)", lightLum > darkLum)
        assertEquals(0xFF, light.edgeColor ushr 24)
        assertEquals(0xFF, dark.glowColor ushr 24)
    }

    @Test
    fun `app icons surface and shapes serialize cleanly`() {
        val defaults = GlassConfig.defaults()
        assertEquals(false, defaults.isOn(Surface.APP_ICONS))
        assertTrue(Surface.APP_ICONS in Surface.PANELS)

        val edited = defaults.copy(
            on = defaults.on + (Surface.APP_ICONS to true),
            shapes = defaults.shapes.copy(iconCorner = 18, iconSkinOnly = true),
        )
        val restored = GlassConfig.parse(edited.toJson())
        assertTrue(restored.isOn(Surface.APP_ICONS))
        assertEquals(18, restored.shapes.corner(Surface.APP_ICONS))
        assertTrue(restored.shapes.iconSkinOnly)
    }
}
