package com.nathanhanapps.nebulaThemePorter.core

import com.nathanhanapps.nebulaThemePorter.iconset.IconSetWriter
import dev.nebula.glass.CurvePoint
import dev.nebula.glass.GrayscaleCurve
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IconAssignmentTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun copyingManualChoicesKeepsAutomaticMatchesAndAvoidsFileCollisions() {
        val old = temp.newFolder("old")
        val new = temp.newFolder("new")
        File(old, "index.json").writeText("""{"icons":[],"overrides":{"a.pkg/a.pkg.Main":{"f":"1","fg":true}}}""")
        File(old, "1.png").writeText("custom")
        File(old, "1.fg.png").writeText("glyph")
        File(new, "index.json").writeText("""{"size":192,"icons":[{"c":"a.pkg/a.pkg.Main","f":"1"},{"c":"b.pkg/b.pkg.Main","f":"2"}],"packages":{"a.pkg":"1"}}""")
        File(new, "1.png").writeText("automatic")
        val curve = GrayscaleCurve(listOf(CurvePoint(0f, 0.2f), CurvePoint(1f, 1f)))
        IconSetWriter.setCurve("a.pkg/a.pkg.Main", curve, old)

        val result = IconSetWriter.copyAssignments(old, new)
        val index = JSONObject(File(new, "index.json").readText())
        val entry = index.getJSONObject("overrides").getJSONObject("a.pkg/a.pkg.Main")
        assertEquals(2, result.count)
        assertEquals("3", entry.getString("f"))
        assertTrue(entry.getBoolean("fg"))
        assertEquals("custom", File(new, "3.png").readText())
        assertEquals("glyph", File(new, "3.fg.png").readText())
        assertEquals("automatic", File(new, "1.png").readText())
        assertEquals("1", index.getJSONObject("packages").getString("a.pkg"))

        val reset = IconSetWriter.removeAssignment("a.pkg/a.pkg.Main", new)
        assertEquals(2, reset.count)
        assertFalse(File(new, "3.png").exists())
        assertFalse(File(new, "3.fg.png").exists())
        assertEquals("1", JSONObject(File(new, "index.json").readText()).getJSONArray("icons").getJSONObject(0).getString("f"))
        val remaining = JSONObject(File(new, "index.json").readText()).getJSONObject("curves").getJSONArray("a.pkg/a.pkg.Main")
        assertEquals(curve, GrayscaleCurve.fromJson(remaining))
    }

    @Test fun manualOnlySetBecomesEmptyWhenReset() {
        val dir = temp.newFolder("manual")
        IconSetWriter.ensureIndex(dir)
        File(dir, "index.json").writeText("""{"icons":[],"packages":{},"overrides":{"p/p.A":{"f":"7","fg":false}}}""")
        File(dir, "7.png").writeText("icon")
        val result = IconSetWriter.removeAssignment("p/p.A", dir)
        assertTrue(result.empty)
        assertEquals(0, result.count)
        assertFalse(File(dir, "7.png").exists())
    }

    @Test fun copyingRejectsUnsafeAndMissingFiles() {
        val old = temp.newFolder("unsafe")
        val new = temp.newFolder("destination")
        File(old, "index.json").writeText("""{"overrides":{"bad":{"f":"../outside"},"missing":{"f":"4"}}}""")
        IconSetWriter.ensureIndex(new)
        assertTrue(IconSetWriter.copyAssignments(old, new).empty)
        assertEquals(0, JSONObject(File(new, "index.json").readText()).getJSONObject("overrides").length())
    }

    @Test fun curvesSurviveSourceChangesWithoutManualAssignmentAndResetIndependently() {
        val old = temp.newFolder("curves-old")
        val new = temp.newFolder("curves-new")
        IconSetWriter.ensureIndex(old)
        IconSetWriter.ensureIndex(new)
        val curve = GrayscaleCurve(listOf(CurvePoint(0f, 0.2f), CurvePoint(1f, 1f)))
        assertEquals(1, IconSetWriter.setCurve("p/p.A", curve, old).count)
        assertEquals(1, IconSetWriter.copyAssignments(old, new).count)
        val saved = JSONObject(File(new, "index.json").readText()).getJSONObject("curves").getJSONArray("p/p.A")
        assertEquals(curve, GrayscaleCurve.fromJson(saved))
        assertTrue(IconSetWriter.removeAssignment("p/p.A", new).count == 1)
        assertTrue(IconSetWriter.setCurve("p/p.A", GrayscaleCurve(), new).empty)
    }

    @Test(expected = org.json.JSONException::class)
    fun corruptIndexIsNotSilentlyReplaced() {
        val dir = temp.newFolder("corrupt")
        val index = File(dir, "index.json")
        index.writeText("not json")
        try {
            IconSetWriter.removeAssignment("p/p.A", dir)
        } finally {
            assertEquals("not json", index.readText())
        }
    }
}
