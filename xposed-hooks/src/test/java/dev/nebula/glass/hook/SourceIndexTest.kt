package dev.nebula.glass.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceIndexTest {
    @Test fun manualComponentOverridesAutomaticAndPackageFallback() {
        val index = IconRestyler.SourceIndex.parse("set", 1, """
            {"icons":[{"c":"p/p.Main","f":"1","fg":false}],"packages":{"p":"1"},
             "overrides":{"p/p.Main":{"f":"2","fg":true},"p/p.Other":{"f":"3"}}}
        """.trimIndent())
        assertEquals("2", index.lookup("p/p.Main", "p")?.file)
        assertTrue(index.lookup("p/p.Main", "p")!!.fg)
        assertEquals("3", index.lookup("p/p.Other", "p")?.file)
        assertEquals("1", index.lookup("p/p.Third", "p")?.file)
        assertNull(index.lookup("q/q.Main", "q"))
    }

    @Test fun curvesAreExactComponentSpecificAndInvalidDataIsIgnored() {
        val index = IconRestyler.SourceIndex.parse("set", 1, """
            {"icons":[],"curves":{"p/p.A":[[0,0.2],[1,1]],"p/p.Bad":[[0,0],[0,1]]}}
        """.trimIndent())
        assertEquals(51, index.curve("p/p.A")!!.lut()[0])
        assertNull(index.curve("p/p.Other"))
        assertNull(index.curve("p/p.Bad"))
    }

    @Test fun invalidManualFileDoesNotOverrideAutomaticMatch() {
        val index = IconRestyler.SourceIndex.parse("set", 1, """
            {"icons":[{"c":"p/p.Main","f":"1"}],"packages":{},
             "overrides":{"p/p.Main":{"f":"../bad"}}}
        """.trimIndent())
        assertEquals("1", index.lookup("p/p.Main", "p")?.file)
    }
}
