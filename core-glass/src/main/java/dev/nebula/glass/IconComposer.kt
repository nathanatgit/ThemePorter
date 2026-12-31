package dev.nebula.glass

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader

/**
 * Renders the iOS 26 icon appearances ([IconRender]) from one app icon. Shared by the settings app preview and the
 * launcher hook so both draw the same pixels. Framework-only: safe inside the launcher process.
 *
 * What iOS does (from device references):
 * - **Clear** — the whole icon's brightness becomes white opacity on frosted glass: bright parts are milky white,
 *   dark and coloured parts turn to see-through glass. Glyphs are white in both light and dark.
 * - **Tinted** — a two-tone map of the whole icon from a deep to a pale shade of the tint, slightly translucent.
 * - **Dark** — near-black plate, the glyph keeps its colours (white glyphs take the brand colour). Art that cannot be
 *   cut from its plate (photos, busy game art) keeps its own artwork, dimmed.
 * - Every non-default icon carries a Liquid Glass bezel: a thin rim lit from the top-left with a softer reflection
 *   at the bottom-right.
 *
 * Everything is baked into the bitmap, so folders and previews get the full look at no extra draw cost; only
 * workspace and dock icons add a live frosted backdrop behind Clear icons.
 *
 * [prepare] does the expensive analysis once per icon; [render] is then a few canvas draws.
 */
object IconComposer {
    /** The plate sits this much inside the icon's frame, on every appearance; the launcher's live glass uses the same. */
    const val PLATE_INSET = 0.015f
    const val PLATE_CORNER = 0.235f
    /** How big a bare glyph is drawn on a plate. */
    const val GLYPH_ON_PLATE = 0.70f

    class Prepared internal constructor(
        val size: Int,
        /** The icon as the source draws it, scaled to [size]. */
        val full: Bitmap,
        val glyph: GlyphMath.Glyph,
        /** Bounds of the plate in px (before [IconShape.scale]); the Clear glass plate is drawn here. */
        val plateBox: RectF,
        /** Where the icon sits in the bitmap (launchers pad theirs). */
        val frame: RectF,
        /** Pixels the Clear / Tinted tone map reads (bare glyphs are first set white on a black plate). */
        internal val tonePx: IntArray,
        internal val tone: FloatArray,
        /** Tone of the foreground layer alone, for layered icons. */
        internal val fgTone: FloatArray?,
    ) {
        val layered get() = glyph.kind == GlyphMath.Kind.LAYERED

        /** Plate mask for the last [IconShape] rendered (the shape rarely changes, the render often does). */
        internal var maskShape: IconShape? = null
        internal var mask: Bitmap? = null
    }

    private val filter = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    /** Brightness of an unsplittable icon in Dark: whole icon darkened and slightly desaturated (iOS). */
    const val DARK_DIM = 0.70f

    private val dimmed = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply {
            setSaturation(0.88f)
            postConcat(android.graphics.ColorMatrix().apply { setScale(DARK_DIM, DARK_DIM, DARK_DIM, 1f) })
        })
    }
    private val dstIn = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }

    /**
     * [full] is the whole icon; [fg] its foreground layer when the icon has real layers (adaptive icon, Nubia
     * `_front`), in the same frame. With [force], flat icons are split by [IconSegmenter] and then treated as layered.
     */
    fun prepare(full: Bitmap, fg: Bitmap?, size: Int, frame: RectF? = null, force: Boolean = false): Prepared {
        val fr = frame ?: RectF(0f, 0f, size.toFloat(), size.toFloat())
        val f = scaled(full, size)
        val px = IntArray(size * size)
        f.getPixels(px, 0, size, 0, 0, size, size)
        val fgPx = fg?.let { IntArray(size * size).also { g -> scaled(it, size).getPixels(g, 0, size, 0, 0, size, size) } }
        val glyph = GlyphMath.analyse(px, fgPx, size, size, force)
        val side = minOf(fr.width(), fr.height())
        val inset = side * PLATE_INSET
        val box = RectF(fr.left + inset, fr.top + inset, fr.right - inset, fr.bottom - inset)

        // Bare glyph art: tone-map it as a white glyph on a black plate, so Clear/Tinted read it like any other icon.
        val tonePx = if (glyph.kind == GlyphMath.Kind.GLYPH_ONLY) {
            val t = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(t)
            c.drawRoundRect(box, corner(box), corner(box), Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt() })
            val whiteGlyph = Paint(filter).apply {
                colorFilter = android.graphics.PorterDuffColorFilter(0xFFFFFFFF.toInt(), PorterDuff.Mode.SRC_IN)
            }
            c.drawBitmap(f, null, shrunk(fr, size), whiteGlyph)
            IntArray(size * size).also { t.getPixels(it, 0, size, 0, 0, size, size) }
        } else px
        val fgTone = if (glyph.kind == GlyphMath.Kind.LAYERED) GlyphMath.tones(glyph.pixels) else null
        return Prepared(size, f, glyph, box, fr, tonePx, GlyphMath.tones(tonePx), fgTone)
    }

    /** A notification has no replacement plate. Never return unsplit artwork as a solid square. */
    fun notificationForeground(full: Bitmap, fg: Bitmap?, size: Int): Bitmap? {
        fun pixels(b: Bitmap) = IntArray(size * size).also {
            scaled(b, size).getPixels(it, 0, size, 0, 0, size, size)
        }
        val art = GlyphMath.notificationForeground(pixels(full), fg?.let(::pixels), size) ?: return null
        return Bitmap.createBitmap(art, size, size, Bitmap.Config.ARGB_8888)
    }

    /**
     * Full icon and foreground layer of an adaptive icon, drawn into [frame] of a size x size bitmap the way the
     * system shows them (each layer is 1.5x the visible icon; only the middle shows). Null when [d] is not adaptive.
     */
    fun adaptiveLayers(d: android.graphics.drawable.Drawable, size: Int, frame: RectF): Pair<Bitmap, Bitmap>? {
        val a = d as? android.graphics.drawable.AdaptiveIconDrawable ?: return null
        val extra = android.graphics.drawable.AdaptiveIconDrawable.getExtraInsetFraction()
        val w = frame.width() * (1f + 2f * extra)
        val h = frame.height() * (1f + 2f * extra)
        val l = (frame.centerX() - w / 2f).toInt()
        val t = (frame.centerY() - h / 2f).toInt()
        fun layer(dr: android.graphics.drawable.Drawable?): Bitmap {
            val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            c.clipRect(frame)
            dr?.setBounds(l, t, l + w.toInt(), t + h.toInt())
            dr?.draw(c)
            return out
        }
        val bg = layer(a.background)
        val fg = layer(a.foreground)
        val full = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        Canvas(full).apply {
            drawRect(frame, Paint().apply { color = 0xFF000000.toInt() })
            val src = Paint(filter).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN) }
            val l2 = saveLayer(0f, 0f, size.toFloat(), size.toFloat(), src)
            drawBitmap(bg, 0f, 0f, null)
            drawBitmap(fg, 0f, 0f, null)
            restoreToCount(l2)
        }
        bg.recycle()
        return full to fg
    }

    /**
     * The icon for [r] in [shape]. [IconRender.DEFAULT] with the launcher's own shape and size returns
     * [Prepared.full] itself.
     */
    /**
     * @param halo strength of the thin dark ring around the glyph ([GlassOutline]'s look, 0 = none)
     * @param haloPx that ring's thickness in this bitmap's pixels
     */
    fun render(p: Prepared, r: IconRender, tint: Int, shape: IconShape = IconShape(), glyph: Int = IconStyle.FOLLOW,
               halo: Float = 0f, haloPx: Float = 0f, intensity: Int = 100): Bitmap {
        if (r == IconRender.DEFAULT && shape.isDefault) return p.full
        val n = p.size
        val out = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val k = scaleFactor(p.frame, n, shape)
        c.save()
        c.scale(k, k, p.frame.centerX(), p.frame.centerY())
        val mask = maskFor(p, shape)
        val tinted = r == IconRender.TINTED_LIGHT || r == IconRender.TINTED_DARK
        val t = intensity.coerceIn(0, 100)
        if (tinted && t < 100) {
            // Tint intensity: the icon's own colours underneath, the tinted icon over them at t %.
            draw(c, p, IconRender.DEFAULT, tint, shape, mask, glyph, Halo(halo, haloPx))
            if (t > 0) {
                val layer = c.saveLayerAlpha(null, Math.round(t * 2.55f))
                draw(c, p, r, tint, shape, mask, glyph, Halo(halo, haloPx))
                c.restoreToCount(layer)
            }
        } else {
            draw(c, p, r, tint, shape, mask, glyph, Halo(halo, haloPx))
        }
        c.restore()
        return out
    }

    /** [IconShape.scale] as a factor, limited so the enlarged icon still fits its bitmap. */
    fun scaleFactor(frame: RectF, size: Int, shape: IconShape): Float {
        val want = shape.scale / 100f
        if (want <= 1f) return want
        val hx = frame.width() / 2f; val hy = frame.height() / 2f
        if (hx <= 0f || hy <= 0f) return 1f
        val room = minOf(frame.centerX() / hx, (size - frame.centerX()) / hx, frame.centerY() / hy, (size - frame.centerY()) / hy)
        return want.coerceAtMost(room)
    }

    private fun maskFor(p: Prepared, shape: IconShape): Bitmap {
        val key = shape.copy(scale = 100)
        p.mask?.let { if (p.maskShape == key) return it }
        val m = Bitmap.createBitmap(p.size, p.size, Bitmap.Config.ARGB_8888)
        Canvas(m).drawPath(shape.path(p.plateBox), Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt() })
        p.mask?.recycle()
        p.mask = m
        p.maskShape = key
        return m
    }

    private class Halo(val strength: Float, val px: Float) {
        val on get() = strength > 0.01f && px > 0.2f
    }

    /** The glyph's thin dark ring: its alpha, blurred by [Halo.px], drawn under it at [dst]. */
    private fun halo(c: Canvas, glyph: Bitmap, dst: RectF?, h: Halo) {
        if (!h.on) return
        val a = glyph.extractAlpha()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            color = ((0x5A * h.strength.coerceAtMost(2.5f)).toInt().coerceIn(0, 255) shl 24)
            maskFilter = BlurMaskFilter(h.px, BlurMaskFilter.Blur.OUTER)
        }
        if (dst == null) c.drawBitmap(a, 0f, 0f, paint) else c.drawBitmap(a, null, dst, paint)
        a.recycle()
    }

    private fun draw(c: Canvas, p: Prepared, r: IconRender, tint: Int, shape: IconShape, mask: Bitmap, glyph: Int, h: Halo) {
        val n = p.size
        val g = p.glyph
        when (r) {
            IconRender.DARK -> {
                // Icons with a plate (layered, keyed or separated) get the black plate; art that cannot be cut
                // cleanly ([GlyphMath.analyse]) keeps its artwork, dimmed as a whole like iOS does in dark mode.
                if (g.kind == GlyphMath.Kind.FULL) {
                    masked(c, p, mask) {
                        val l = it.saveLayer(null, dimmed)
                        backfill(it, p)
                        it.drawBitmap(p.full, 0f, 0f, filter)
                        it.restoreToCount(l)
                    }
                    rim(c, p, mask, shape, 0.45f)
                } else {
                    masked(c, p, mask) {
                        fillPlate(it, p, 0xFF2B2B2F.toInt(), 0xFF0C0C0E.toInt())
                        drawGlyph(it, p, GlyphMath.darkGlyph(g), h)
                    }
                    rim(c, p, mask, shape, 0.55f)
                }
            }
            IconRender.CLEAR_LIGHT, IconRender.CLEAR_DARK -> {
                val dark = r == IconRender.CLEAR_DARK
                // Layered: the background turns to glass and only the foreground becomes white.
                val px = if (p.layered) GlyphMath.clearForeground(g.pixels, p.fgTone!!, dark) else GlyphMath.clearLayer(p.tonePx, p.tone, dark)
                val layer = Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888)
                masked(c, p, mask) {
                    // Frosted veil: milky in light, smoky in dark.
                    if (dark) fillPlate(it, p, 0x47000000, 0x5C000000) else fillPlate(it, p, 0x45FFFFFF, 0x24FFFFFF)
                    // Soft shadow under the white parts gives them the raised, etched-glass depth.
                    val shadow = layer.extractAlpha()
                    val sp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = if (dark) 0x66000000 else 0x3A000000
                        maskFilter = BlurMaskFilter(p.plateBox.width() * 0.03f, BlurMaskFilter.Blur.NORMAL)
                    }
                    it.drawBitmap(shadow, 0f, p.plateBox.height() * 0.014f, sp)
                    shadow.recycle()
                    halo(it, layer, null, h)
                    it.drawBitmap(layer, 0f, 0f, filter)
                }
                layer.recycle()
                rim(c, p, mask, shape, if (dark) 0.8f else 1f)
            }
            IconRender.TINTED_LIGHT, IconRender.TINTED_DARK -> {
                val dark = r == IconRender.TINTED_DARK
                if (p.layered) {
                    // Layered: deep tinted plate, pale tinted foreground.
                    val (deep, pale) = GlyphMath.tintPair(tint, dark)
                    val fgLayer = Bitmap.createBitmap(GlyphMath.tintForeground(g.pixels, p.fgTone!!, tint, dark, glyph), n, n, Bitmap.Config.ARGB_8888)
                    masked(c, p, mask) {
                        fillPlate(it, p, GlyphMath.mix(deep, pale, 0.10f) and 0xE6FFFFFF.toInt(), deep and 0xEBFFFFFF.toInt())
                        halo(it, fgLayer, null, h)
                        it.drawBitmap(fgLayer, 0f, 0f, filter)
                    }
                    fgLayer.recycle()
                    rim(c, p, mask, shape, 0.75f)
                    return
                }
                val layer = Bitmap.createBitmap(GlyphMath.tintLayer(p.tonePx, p.tone, tint, dark, glyph), n, n, Bitmap.Config.ARGB_8888)
                masked(c, p, mask) { it.drawBitmap(layer, 0f, 0f, filter) }
                layer.recycle()
                rim(c, p, mask, shape, 0.75f)
            }
            IconRender.DEFAULT -> {
                // Reshaped / resized but otherwise untouched. Bare glyph art has no plate to cut.
                if (g.kind == GlyphMath.Kind.GLYPH_ONLY) c.drawBitmap(p.full, 0f, 0f, filter)
                else masked(c, p, mask) {
                    backfill(it, p)
                    it.drawBitmap(p.full, 0f, 0f, filter)
                }
            }
        }
    }

    /**
     * Flat icons carry their own rounded outline: when the new outline is squarer, fill the uncovered corners with
     * the icon's plate colour so no transparent notches show.
     */
    private fun backfill(c: Canvas, p: Prepared) {
        val g = p.glyph
        if (p.layered || !g.hasPlate) return
        fillPlate(c, p, g.plateTop, g.plateBottom)
    }

    /** Bounds of the solid part of [b] (alpha >= 128), or null when it is empty. Launchers pad icon bitmaps. */
    fun contentBox(b: Bitmap): RectF? {
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        var l = w; var t = h; var r = -1; var bt = -1
        for (i in px.indices) if ((px[i] ushr 24) >= 128) {
            val x = i % w; val y = i / w
            if (x < l) l = x
            if (x > r) r = x
            if (y < t) t = y
            bt = y
        }
        return if (r < 0) null else RectF(l.toFloat(), t.toFloat(), (r + 1).toFloat(), (bt + 1).toFloat())
    }

    /** [src] (full-bleed) drawn into [box] of a new size x size bitmap, so it lines up with the icon it replaces. */
    fun placeInto(src: Bitmap, size: Int, box: RectF): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(src, null, box, filter)
        return out
    }

    /** Corner radius for a plate of [box]; the launcher's live glass uses the same so both outlines coincide. */
    fun corner(box: RectF): Float = minOf(box.width(), box.height()) * PLATE_CORNER

    /** Corner radius, in px of [Prepared.size], for the Clear glass plate drawn behind [p]. */
    fun plateCorner(p: Prepared): Float = corner(p.plateBox)

    private fun scaled(src: Bitmap, size: Int): Bitmap {
        if (src.width == size && src.height == size && src.config == Bitmap.Config.ARGB_8888) return src
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(src, null, RectF(0f, 0f, size.toFloat(), size.toFloat()), filter)
        return out
    }

    private fun shrunk(f: RectF, n: Int): RectF {
        val cx = f.centerX(); val cy = f.centerY()
        val k = GLYPH_ON_PLATE
        return RectF(cx - cx * k, cy - cy * k, cx + (n - cx) * k, cy + (n - cy) * k)
    }

    /** Draws [block] and keeps only what falls inside the rounded plate (antialiased). */
    private inline fun masked(c: Canvas, p: Prepared, mask: Bitmap, block: (Canvas) -> Unit) {
        val n = p.size.toFloat()
        val layer = c.saveLayer(0f, 0f, n, n, null)
        block(c)
        c.drawBitmap(mask, 0f, 0f, dstIn)
        c.restoreToCount(layer)
    }

    private fun fillPlate(c: Canvas, p: Prepared, top: Int, bottom: Int) {
        val b = p.plateBox
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f, b.top, 0f, b.bottom, top, bottom, Shader.TileMode.CLAMP)
        c.drawRect(b, paint)
    }

    private fun drawGlyph(c: Canvas, p: Prepared, px: IntArray, h: Halo = Halo(0f, 0f)) {
        val n = p.size
        val bmp = Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888)
        val dst = if (p.glyph.kind == GlyphMath.Kind.GLYPH_ONLY) shrunk(p.frame, n) else RectF(0f, 0f, n.toFloat(), n.toFloat())
        halo(c, bmp, dst, h)
        c.drawBitmap(bmp, null, dst, filter)
        bmp.recycle()
    }

    /**
     * Liquid Glass bezel: a thin rim lit from the top-left, dimmer along the sides, with a softer reflection at the
     * bottom-right, plus a faint inner sheen along the top edge.
     */
    private fun rim(c: Canvas, p: Prepared, mask: Bitmap, shape: IconShape, strength: Float) {
        val b = p.plateBox
        val side = minOf(b.width(), b.height())
        val sw = (side * 0.022f).coerceAtLeast(1.2f)
        fun a(v: Float) = ((v * strength).coerceIn(0f, 1f) * 255f).toInt() shl 24 or 0xFFFFFF
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = sw * 2f
            shader = LinearGradient(b.left, b.top, b.right, b.bottom,
                intArrayOf(a(0.85f), a(0.14f), a(0.10f), a(0.50f)), floatArrayOf(0f, 0.42f, 0.62f, 1f), Shader.TileMode.CLAMP)
        }
        val sheen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = sw * 5f
            shader = LinearGradient(0f, b.top, 0f, b.top + side * 0.32f, a(0.16f), 0x00FFFFFF, Shader.TileMode.CLAMP)
        }
        // Strokes centred on the outline, kept inside it by the plate mask: an inner bezel of exactly the shape.
        val outline = shape.path(b)
        masked(c, p, mask) {
            it.drawPath(outline, line)
            it.drawPath(outline, sheen)
        }
    }
}
