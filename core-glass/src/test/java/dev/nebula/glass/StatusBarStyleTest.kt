package dev.nebula.glass

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusBarStyleTest {
    @Test
    fun `shadow strengths are independent bounded and optional`() {
        val style = StatusBarStyle(iconShadow = 35, textShadow = 0, indicatorShadow = 85)
        assertEquals(style, StatusBarStyle.fromJson(JSONObject(style.toJson().toString())))
        assertTrue(StatusBarStyle(textShadow = 25).isActive)
        assertTrue(StatusBarStyle(iconShadow = 1).isActive)
        assertTrue(StatusBarStyle(indicatorShadow = 1).isActive)
        assertFalse(StatusBarStyle.fromJson(JSONObject()).hasShadows)
        val raw = JSONObject().put("iconShadow", -5).put("textShadow", 150).put("indicatorShadow", 101)
        assertEquals(StatusBarStyle(textShadow = 100, indicatorShadow = 100), StatusBarStyle.fromJson(raw))
    }

    @Test
    fun `defaults and isActive track every field`() {
        val def = StatusBarStyle()
        assertEquals(NotifIconMode.SYSTEM, def.notifIconMode)
        assertFalse(def.notifPanel)
        assertEquals(StatusBarStyle.MAX_SYSTEM, def.maxNotifIcons)
        assertFalse(def.iosStyleIcons)
        assertFalse(def.isActive)

        assertTrue(StatusBarStyle(notifIconMode = NotifIconMode.APP_ICON).isActive)
        assertTrue(StatusBarStyle(notifIconMode = NotifIconMode.MONOCOLOR).isActive)
        assertTrue(StatusBarStyle(notifPanel = true).isActive)
        assertTrue(StatusBarStyle(maxNotifIcons = StatusBarStyle.MAX_NONE).isActive)
        assertTrue(StatusBarStyle(maxNotifIcons = 3).isActive)
        assertTrue(StatusBarStyle(iosStyleIcons = true).isActive)
    }

    @Test
    fun `json round trip clamps out of range values and handles invalid mode`() {
        val original = StatusBarStyle(
            notifIconMode = NotifIconMode.MONOCOLOR,
            notifPanel = true,
            maxNotifIcons = 5,
            iosStyleIcons = true,
        )
        assertEquals(original, StatusBarStyle.fromJson(JSONObject(original.toJson().toString())))
        assertEquals(StatusBarStyle(), StatusBarStyle.fromJson(null))
        assertEquals(StatusBarStyle(), StatusBarStyle.fromJson(JSONObject()))

        val clampedLow = StatusBarStyle.fromJson(JSONObject().put("maxNotifIcons", -5))
        assertEquals(StatusBarStyle.MAX_SYSTEM, clampedLow.maxNotifIcons)

        val clampedHigh = StatusBarStyle.fromJson(JSONObject().put("maxNotifIcons", 99))
        assertEquals(StatusBarStyle.MAX_CUSTOM, clampedHigh.maxNotifIcons)

        val invalidMode = StatusBarStyle.fromJson(JSONObject().put("notifIconMode", "bogus"))
        assertEquals(NotifIconMode.SYSTEM, invalidMode.notifIconMode)
    }

    @Test
    fun `GlassConfig backwards compatibility and round trip`() {
        val legacyJson = JSONObject(GlassConfig.defaults().toJson()).apply { remove(StatusBarStyle.KEY) }.toString()
        val legacyParsed = GlassConfig.parse(legacyJson)
        assertEquals(StatusBarStyle(), legacyParsed.statusBar)

        val custom = GlassConfig.defaults().copy(
            statusBar = StatusBarStyle(
                notifIconMode = NotifIconMode.APP_ICON,
                notifPanel = true,
                maxNotifIcons = 3,
                iosStyleIcons = true,
            ),
        )
        val parsed = GlassConfig.parse(custom.toJson())
        assertEquals(custom.statusBar, parsed.statusBar)
    }

    @Test
    fun `overflow planner handles none system exact fit and narrow containers`() {
        // Empty and zero max
        assertEquals(OverflowPlan(0, false), StatusBarOverflow.plan(0, 5, 5))
        assertEquals(OverflowPlan(0, true), StatusBarOverflow.plan(4, StatusBarStyle.MAX_NONE, 5))
        assertEquals(OverflowPlan(0, false), StatusBarOverflow.plan(4, 3, 0))

        // System limit (-1)
        assertEquals(OverflowPlan(4, false), StatusBarOverflow.plan(4, StatusBarStyle.MAX_SYSTEM, 5))
        assertEquals(OverflowPlan(5, true), StatusBarOverflow.plan(8, StatusBarStyle.MAX_SYSTEM, 5))

        // Exact fit vs overflow (3, 5, custom 7)
        assertEquals(OverflowPlan(3, false), StatusBarOverflow.plan(3, 3, 5))
        assertEquals(OverflowPlan(3, true), StatusBarOverflow.plan(4, 3, 5))
        assertEquals(OverflowPlan(5, false), StatusBarOverflow.plan(5, 5, 5))
        assertEquals(OverflowPlan(4, true), StatusBarOverflow.plan(7, 5, 5))
        assertEquals(OverflowPlan(7, false), StatusBarOverflow.plan(7, 7, 10))
        assertEquals(OverflowPlan(7, true), StatusBarOverflow.plan(9, 7, 10))

        // Narrow container (maxFitIcons = 2 -> maxFitWithDots = 1)
        assertEquals(OverflowPlan(2, false), StatusBarOverflow.plan(2, 5, 2))
        assertEquals(OverflowPlan(1, true), StatusBarOverflow.plan(5, 3, 2))
        assertEquals(OverflowPlan(1, true), StatusBarOverflow.plan(3, 5, 2))
    }

    @Test
    fun `symbol weight preserves legacy defaults and clamps imported values`() {
        fun read(value: Int) = StatusBarStyle.fromJson(JSONObject().put("symbolWeight", value))
        assertEquals(400, StatusBarStyle.fromJson(JSONObject()).symbolWeight)
        assertEquals(100, read(-1).symbolWeight)
        assertEquals(900, read(1001).symbolWeight)
        assertFalse(read(700).isActive)
        val custom = StatusBarStyle(iosStyleIcons = true, symbolWeight = 637)
        assertEquals(custom, StatusBarStyle.fromJson(JSONObject(custom.toJson().toString())))
    }

    @Test
    fun `zero reserves only an overflow slot when notifications exist`() {
        assertEquals(OverflowPlan(0, false), StatusBarOverflow.plan(0, 0, 5))
        assertEquals(OverflowPlan(0, true), StatusBarOverflow.plan(1, 0, 1))
        assertEquals(OverflowPlan(0, false), StatusBarOverflow.plan(4, 0, 0))
        assertEquals(OverflowPlan(0, true), StatusBarOverflow.plan(4, 0, 0, canFitDots = true))
    }

    @Test
    fun `whole bar tint follows monochrome mode independently of iOS styling`() {
        val mono = IconStyle(tone = IconTone.DARK, tintIntensity = 50).withHue(140f).withSaturation(0.7f)
        val style = StatusBarStyle(notifIconMode = NotifIconMode.MONOCOLOR, mono = mono)
        assertEquals(null, style.copy(notifIconMode = NotifIconMode.SYSTEM).barTint(false))
        assertEquals(null, style.copy(notifIconMode = NotifIconMode.APP_ICON).barTint(true))
        assertEquals(null, style.copy(mono = mono.copy(tintIntensity = 0)).barTint(false))

        val half = requireNotNull(style.barTint(false))
        val fullStyle = style.copy(iosStyleIcons = true, mono = mono.copy(tintIntensity = 100))
        val full = requireNotNull(fullStyle.barTint(true))
        assertEquals(128, half ushr 24)
        assertEquals(255, full ushr 24)
        assertEquals(full and 0xffffff, half and 0xffffff)
        assertEquals(fullStyle.monoColor(-1, true), full)
        val digits = requireNotNull(fullStyle.barTint(true, insideBattery = true))
        assertEquals(255, digits ushr 24)
        assertTrue(digits != full)
        assertEquals(null, StatusBarStyle().barTint(false, insideBattery = true))
        val auto = style.copy(mono = mono.copy(tone = IconTone.AUTO))
        assertTrue(auto.barTint(false) != auto.barTint(true))
    }

    @Test
    fun `notification tint is independent and follows tone and intensity`() {
        val mono = IconStyle(tone = IconTone.DARK, tintIntensity = 73).withHue(140f).withSaturation(0.7f)
        val style = StatusBarStyle(mono = mono)
        assertFalse(style.isActive)
        assertEquals(style, StatusBarStyle.fromJson(JSONObject(style.toJson().toString())))
        val auto = style.copy(mono = mono.copy(tone = IconTone.AUTO))
        assertEquals(style.monoColor(-1, false), auto.monoColor(-1, true))
        assertTrue(auto.monoColor(-1, false) != auto.monoColor(-1, true))
        assertEquals(-1, style.copy(mono = mono.copy(tintIntensity = 0)).monoColor(-1, true))
    }

    @Test
    fun `zero saturation stays neutral and preserves status bar opacity`() {
        val style = StatusBarStyle(mono = IconStyle().withHue(120f).withSaturation(0f))
        for (night in listOf(false, true)) {
            val color = style.monoColor(0x77ffffff, night)
            assertEquals(0x77, color ushr 24)
            assertEquals(color and 255, (color ushr 8) and 255)
            assertEquals(color and 255, (color ushr 16) and 255)
        }
    }

    @Test
    fun `foreground removes flat plates and preserves adaptive alpha`() {
        val n = 64
        val art = IntArray(n * n) { i ->
            if (i % n in 20..43 && i / n in 20..43) 0x80ffffff.toInt() else 0
        }
        val full = IntArray(n * n) { if (art[it] == 0) 0xff0066aa.toInt() else -1 }
        val cut = requireNotNull(GlyphMath.notificationForeground(full, null, n))
        assertEquals(0, cut[0] ushr 24)
        assertEquals(255, cut[32 * n + 32] ushr 24)
        assertTrue(art.contentEquals(GlyphMath.notificationForeground(full, art, n)))
        assertTrue(art.contentEquals(GlyphMath.notificationForeground(art, null, n)))
        assertEquals(null, GlyphMath.notificationForeground(IntArray(n * n), null, n))
    }

    @Test
    fun `thin notification strokes survive coloured plate removal`() {
        val n = 64
        val tile = IntArray(n * n) { 0xff40c5ce.toInt() }
        for (i in 12..51) {
            tile[20 * n + i] = -1
            tile[i * n + 32] = -1
        }
        val mask = requireNotNull(GlyphMath.notificationMask(tile, n))
        assertEquals(0, mask[n * 10 + 32] ushr 24)
        assertEquals(255, mask[n * 20 + 32] ushr 24)
        assertEquals(null, GlyphMath.notificationMask(IntArray(n * n), n))
    }

    @Test
    fun `signal parser handles NX733J and AOSP mobile and wifi names`() {
        assertEquals(3, StatusBarSignalParser.parseMobileLevel("signal_cellular_3_bar_single"))
        assertEquals(4, StatusBarSignalParser.parseMobileLevel("statusbar_signal_5"))
        assertEquals(3, StatusBarSignalParser.parseMobileLevel("statusbar_signal_4"))
        assertEquals(3, StatusBarSignalParser.parseMobileLevel("statusbar_signal_3"))
        assertEquals(2, StatusBarSignalParser.parseMobileLevel("statusbar_signal_2"))
        assertEquals(1, StatusBarSignalParser.parseMobileLevel("statusbar_signal_1"))
        assertEquals(0, StatusBarSignalParser.parseMobileLevel("statusbar_signal_0"))
        assertEquals(2, StatusBarSignalParser.parseMobileLevel("stat_sys_signal_2"))
        assertEquals(0, StatusBarSignalParser.parseMobileLevel("no_signal"))
        assertEquals(0, StatusBarSignalParser.parseMobileLevel(null))
        assertEquals(0, StatusBarSignalParser.parseMobileLevel("   "))
        assertEquals(4, StatusBarSignalParser.parseMobileLevel("stat_sys_data_connected_5g"))

        assertEquals(3, StatusBarSignalParser.parseWifiLevel("ic_wifi_signal_3"))
        assertEquals(4, StatusBarSignalParser.parseWifiLevel("wifi_4"))
        assertEquals(0, StatusBarSignalParser.parseWifiLevel("wifi_signal_0"))
        assertEquals(0, StatusBarSignalParser.parseWifiLevel("no_wifi"))
        assertEquals(0, StatusBarSignalParser.parseWifiLevel(null))
        assertEquals(0, StatusBarSignalParser.parseWifiLevel(""))
        assertEquals(4, StatusBarSignalParser.parseWifiLevel("ic_wifi_connected_custom"))
    }
}
