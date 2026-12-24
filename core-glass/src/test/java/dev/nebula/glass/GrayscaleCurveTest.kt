package dev.nebula.glass

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GrayscaleCurveTest {
    @Test fun identityAndLinearCurves() {
        assertTrue(GrayscaleCurve().lut().contentEquals(IntArray(256) { it }))
        val curve = GrayscaleCurve(listOf(CurvePoint(0f, 0.25f), CurvePoint(1f, 0.75f)))
        assertEquals(64, curve.lut()[0])
        assertEquals(128, curve.lut()[128])
        assertEquals(191, curve.lut()[255])
    }

    @Test fun movedEndpointsFlatExtrapolateWithoutCrashing() {
        val lut = GrayscaleCurve(listOf(CurvePoint(0.2f, 0.3f), CurvePoint(0.8f, 0.7f))).lut()
        assertEquals(77, lut[0])
        assertEquals(179, lut[255])
    }

    @Test fun splineHandlesLocalMaximumWithoutOvershoot() {
        val curve = GrayscaleCurve(listOf(CurvePoint(0f, 0f), CurvePoint(0.5f, 0.9f), CurvePoint(1f, 0.2f)))
        val lut = curve.lut()
        assertTrue((1..127).all { lut[it] >= lut[it - 1] })
        assertTrue((129..255).all { lut[it] <= lut[it - 1] })
        assertTrue(lut.all { it <= 230 })
    }

    @Test fun jsonRoundTripAndInvalidData() {
        val curve = GrayscaleCurve(listOf(CurvePoint(0f, 0f), CurvePoint(0.5f, 0.8f), CurvePoint(1f, 1f)))
        assertEquals(curve, GrayscaleCurve.fromJson(curve.toJson()))
        assertNull(GrayscaleCurve.fromJson(JSONArray("[[0,0],[0,1]]")))
        assertNull(GrayscaleCurve.fromJson(JSONArray("[[0,0],[2,1]]")))
        assertNull(GrayscaleCurve.fromJson(JSONArray("[[0,0]]")))
    }

    @Test fun channelMappingPreservesAlpha() {
        val invert = IntArray(256) { 255 - it }
        assertEquals(0x40DFBF7F, GrayscaleCurve.mapArgb(0x40204080, invert))
    }
}
