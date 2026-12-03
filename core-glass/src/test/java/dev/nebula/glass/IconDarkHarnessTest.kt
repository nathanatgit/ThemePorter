package dev.nebula.glass

import java.awt.Color
import java.awt.GradientPaint
import java.awt.RenderingHints
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Offline check of the Dark appearance on real launcher icons. Inert unless `NEBULA_ICON_DIR` points at a folder of
 * `<package>_full.png` (+ optional `<package>_fg.png`) dumps from the launcher (`setprop debug.nebula.icondump 1`).
 * Writes `dark_sheet.png` there: launcher icon, then its Dark render, with the analysis kind.
 */
class IconDarkHarnessTest {
    @Test
    fun renderSheet() {
        val dir = System.getenv("NEBULA_ICON_DIR")?.let(::File)
        assumeTrue(dir != null && dir.isDirectory)
        val only = System.getenv("NEBULA_ICON_PKGS")?.split(',')?.map { it.trim() }?.toSet()
        val pkgs = dir!!.listFiles()!!.map { it.name }.filter { it.endsWith("_full.png") }.map { it.removeSuffix("_full.png") }
            .filter { only == null || it in only }.sorted()
            .let { all ->
                // NEBULA_ICON_SAMPLE=n: a fixed random sample of n icons (icon packs hold thousands).
                val n = System.getenv("NEBULA_ICON_SAMPLE")?.toIntOrNull() ?: return@let all
                all.shuffled(java.util.Random(7)).take(n).sorted()
            }
        val counts = HashMap<GlyphMath.Kind, Int>()
        val s = 166; val cell = s + 8; val cols = 4
        val rows = (pkgs.size + cols - 1) / cols
        val sheet = BufferedImage(cols * (2 * cell + 8), rows * (cell + 16), BufferedImage.TYPE_INT_RGB)
        val sg = sheet.createGraphics()
        sg.color = Color(110, 110, 120); sg.fillRect(0, 0, sheet.width, sheet.height)
        for ((k, p) in pkgs.withIndex()) {
            val full = load(File(dir, "${p}_full.png"), s) ?: continue
            val fg = load(File(dir, "${p}_fg.png"), s)
            val g = GlyphMath.analyse(full, fg, s, s, separate = true)
            counts[g.kind] = (counts[g.kind] ?: 0) + 1
            val x = (k % cols) * (2 * cell + 8); val y = (k / cols) * (cell + 16)
            sg.drawImage(img(full, s), x, y, null)
            sg.drawImage(dark(full, g, s), x + cell, y, null)
            sg.color = Color.WHITE
            sg.drawString("${p.takeLast(26)} ${g.kind}", x + 2, y + s + 12)
            val flat = GlyphMath.split(full, s, s)
            val seg = IconSegmenter.segment(full, s, s)
            println("dark $p kind=${g.kind} busy=${GlyphMath.busy(g.pixels)} plated=${fg?.let { GlyphMath.platedLayer(it, s, s) }} flat=${flat.kind} " +
                "seg=${seg?.let { "cov=%.2f k=%d".format(it.coverage, it.clusters) }}")
        }
        println("dark counts $counts")
        ImageIO.write(sheet, "png", File(dir, "dark_sheet.png"))
    }

    private fun load(f: File, s: Int): IntArray? {
        if (!f.exists()) return null
        val src = ImageIO.read(f)
        val b = BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB)
        b.createGraphics().apply { setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR); drawImage(src, 0, 0, s, s, null) }
        return b.getRGB(0, 0, s, s, null, 0, s)
    }

    private fun img(px: IntArray, s: Int) = BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB).apply { setRGB(0, 0, s, s, px, 0, s) }

    /** Mirrors IconComposer's DARK branch (frame inset 10 px as the launcher dumps). */
    private fun dark(full: IntArray, g: GlyphMath.Glyph, s: Int): BufferedImage {
        val out = BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB)
        val c = out.createGraphics()
        c.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val box = RoundRectangle2D.Float(12f, 12f, 142f, 142f, 66f, 66f)
        c.clip = box
        if (g.kind == GlyphMath.Kind.FULL) {
            val px = full.copyOf()
            for (i in px.indices) {
                val a = px[i] ushr 24
                var r = (px[i] shr 16) and 0xFF; var gg = (px[i] shr 8) and 0xFF; var b = px[i] and 0xFF
                val l = (0.2126f * r + 0.7152f * gg + 0.0722f * b)
                r = ((l + (r - l) * 0.88f) * IconComposer.DARK_DIM).toInt(); gg = ((l + (gg - l) * 0.88f) * IconComposer.DARK_DIM).toInt(); b = ((l + (b - l) * 0.88f) * IconComposer.DARK_DIM).toInt()
                px[i] = (a shl 24) or (r.coerceIn(0, 255) shl 16) or (gg.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
            }
            c.drawImage(img(px, s), 0, 0, null)
        } else {
            c.paint = GradientPaint(0f, 12f, Color(0x2B2B2F), 0f, 154f, Color(0x0C0C0E))
            c.fill(box)
            c.drawImage(img(GlyphMath.darkGlyph(g), s), 0, 0, null)
        }
        return out
    }
}
