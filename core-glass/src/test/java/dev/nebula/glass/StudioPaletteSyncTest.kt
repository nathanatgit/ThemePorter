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
    fun `glass icon spec round trips json and light vectors match compass angles`() {
        val spec = GlassIconSpec(
            frost = 135,
            glow = 180,
            glowAngle = 300,
            bodyAlpha = 55,
            tinted = true,
            tintColor = 0xFF3366FF.toInt(),
            edgeColor = 0xFF99CCFF.toInt(),
            glowColor = 0xFFFF66CC.toInt(),
            wallpaperBacked = false,
            backingColor = 0xFF121824.toInt(),
        )
        val restored = GlassIconSpec.fromJson(spec.toJson())
        assertEquals(spec, restored)

        val (x0, y0) = GlassIconPlate.lightVector(0)
        assertTrue(abs(x0) < 1e-4f && abs(y0 - 1f) < 1e-4f)
        val (x90, y90) = GlassIconPlate.lightVector(90)
        assertTrue(abs(x90 + 1f) < 1e-4f && abs(y90) < 1e-4f)
        val (x180, y180) = GlassIconPlate.lightVector(180)
        assertTrue(abs(x180) < 1e-4f && abs(y180 + 1f) < 1e-4f)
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
