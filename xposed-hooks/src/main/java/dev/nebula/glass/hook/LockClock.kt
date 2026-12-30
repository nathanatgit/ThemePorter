package dev.nebula.glass.hook

import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import dev.nebula.glass.ClockFace
import dev.nebula.glass.ClockFonts
import dev.nebula.glass.GlassStyle
import dev.nebula.glass.GlassTextHost
import dev.nebula.glass.WallpaperBackdrop
import java.util.WeakHashMap

/**
 * The resized clock on Nubia's own `clock_view`, and on the digit rows of the other clock styles
 * (`hours`, `minute`, ...). The TextView keeps its layout box, which Nubia's notification limit is
 * measured from, and the digits draw past it, iOS-style ([ClockFace]: taller at the same stroke).
 * [LockArrange] and [LockEditor] say how tall; [KeyguardText] calls [draw] from its onDraw hook.
 */
internal object LockClock {
    /** The clock's box in px: [height] is the most digit height, [width] the most width. */
    private data class Spec(
        val height: Float,
        val width: Float,
        val boldness: Int,
        val gravity: Int,
        val animating: Boolean = false,
    )

    /** Last settled [ClockFace] + [ClockFace.Shape] for a TextView, reused during live height animations. */
    private class Anchor(
        val face: ClockFace,
        val shape: ClockFace.Shape,
        val specHeight: Float,
        val text: String,
        val width: Float,
        val boldness: Int,
    )

    private val specs = WeakHashMap<TextView, Spec>()
    private val anchors = WeakHashMap<TextView, Anchor>()
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG)
    private val liveRim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

    /** Where the digits' top sits, below the top of the TextView's box. */
    const val TOP_INSET = 8f

    /**
     * Nubia's one-shot lock <-> AOD morph (`MfvKeyguardFeature.updateClockPropertyNew`): 0 = lock
     * screen, 1 = the clock block shrunk onto the AOD clock. Nubia places the AOD clock on the
     * clock TextView's own (stock) digits, so the resized digits are morphed onto those.
     */
    @Volatile var aod = 0f
        private set
    /** True after the sleep morph ended: Nubia resets the block to the lock size behind the AOD. */
    @Volatile var parked = false
        private set

    fun onNubiaMorph(f: Float, wake: Boolean) {
        if (!wake && f == 0f && aod > 0.9f) { parked = true; aod = 1f; return }
        parked = false
        aod = f.coerceIn(0f, 1f)
    }

    /** The screen woke without Nubia's wake morph (or the user unlocked): back to the lock size. */
    fun unpark(): Boolean {
        if (!parked) return false
        parked = false
        aod = 0f
        return true
    }

    /** Nubia shows the AOD clock, on its stock digit spot, from [ARRIVE] on: the morph is done by then. */
    const val ARRIVE = 0.6f
    /** Morph progress: 0 at the lock clock, 1 on Nubia's stock digits (reached at [ARRIVE]). */
    fun progress(f: Float) = (f / ARRIVE).coerceIn(0f, 1f)
    /** How much of the glass shows at morph [f]: gone by 45 %, where Nubia's ink takes over. */
    fun glassWeight(f: Float) = (1f - f / 0.45f).coerceIn(0f, 1f)
    /** How much of Nubia's own digits show at morph [f]: 40 % to [ARRIVE], where the AOD clock covers them. */
    fun stockWeight(f: Float) = ((f - 0.4f) / (ARRIVE - 0.4f)).coerceIn(0f, 1f)

    private val morphPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** Nubia's own digits' box in the TextView's canvas, or null without a layout. */
    private fun stockBox(tv: TextView, text: String): android.graphics.RectF? {
        val layout = tv.layout ?: return null
        val r = android.graphics.Rect()
        tv.paint.getTextBounds(text, 0, text.length, r)
        if (r.isEmpty) return null
        val left = tv.compoundPaddingLeft + layout.getLineLeft(0)
        val base = tv.baseline.toFloat()
        return android.graphics.RectF(left + r.left, base + r.top, left + r.right, base + r.bottom)
    }

    /** Nubia's own text draw, at [alpha] of its current colour. */
    private fun drawStock(tv: TextView, canvas: Canvas, alpha: Float) {
        val layout = tv.layout ?: return
        val paint = tv.paint
        val old = paint.color
        val c = tv.currentTextColor
        paint.color = (((c ushr 24) * alpha).toInt().coerceIn(0, 255) shl 24) or (c and 0xFFFFFF)
        val save = canvas.save()
        canvas.translate(tv.compoundPaddingLeft.toFloat(), (tv.baseline - layout.getLineBaseline(0)).toFloat())
        layout.draw(canvas)
        canvas.restoreToCount(save)
        paint.color = old
    }

    /** Glass digits drawn into a fading layer; true when the glass drew. */
    private inline fun faded(canvas: Canvas, weight: Float, block: () -> Boolean): Boolean {
        if (weight >= 0.999f) return block()
        val sc = canvas.saveLayerAlpha(null, (weight * 255).toInt().coerceIn(0, 255))
        try { return block() } finally { canvas.restoreToCount(sc) }
    }

    /**
     * Glass on a clock that is not resized, during the morph: the glass fades out to Nubia's ink
     * (which Nubia animates to the AOD white). Draws the glass part only; the caller lets the stock
     * draw run at [stockAlpha].
     */
    fun fadeGlass(canvas: Canvas, f: Float, draw: () -> Boolean) {
        val g = glassWeight(f)
        if (g > 0f) faded(canvas, g) { draw() }
    }

    fun stockAlpha(f: Float) = 1f - glassWeight(f)

    /** [height] null = Nubia's own clock; [width] the box's width in px. */
    fun set(
        tv: TextView,
        height: Float?,
        boldness: Int,
        width: Float,
        gravity: Int = android.view.Gravity.CENTER_HORIZONTAL,
        animating: Boolean = false,
    ) {
        // The editor's style thumbnails keep Nubia's own small clock.
        val next = height?.takeIf { !GlassTextHost.inList(tv) }?.let { Spec(it, width, boldness, gravity, animating) }
        if (specs[tv] == next) return
        if (next == null) {
            specs.remove(tv)
            anchors.remove(tv)
        } else {
            specs[tv] = next
            // A view's own clipping follows its parent's clipChildren, so freeing clock_area and
            // depth_down_area takes their parents' too, up to the screen-sized ConstraintLayout.
            var child: View = tv
            // A fade through an offscreen layer is clipped to the view's box: fade draw by draw instead.
            child.forceHasOverlappingRendering(false)
            // Up to and including the screen-sized container (its clipping cuts its children): the
            // drawn digits can sit above or below a row's own box.
            val screen = tv.rootView.height
            for (level in 0 until 8) {
                val parent = child.parent as? ViewGroup ?: break
                if (parent.clipChildren) {
                    parent.clipChildren = false
                    parent.clipToPadding = false
                }
                parent.forceHasOverlappingRendering(false)
                parent.invalidate()
                if (screen > 0 && parent.height >= screen * 0.6f) break
                child = parent
            }
        }
        tv.invalidate()
    }

    /**
     * True when the resized clock drew, so the stock draw must be skipped.
     * @param glass the style to draw it as glass with, or null for plain digits
     */
    /**
     * The face for [tv], in the font picked in Nubia's editor so it matches the editor's previews:
     * the official variable version for Rubik and Oswald ([ClockFonts]), Nubia's own font otherwise.
     */
    private fun face(tv: TextView, height: Float, width: Float, boldness: Int, text: String): ClockFace? {
        // The font picked in Nubia's editor: its variable version where there is one, else itself.
        val name = nubiaFont(tv)
        val variable = ClockFonts.forNubia(name)?.let { ClockFonts.load(it) }
        if (variable != null) return ClockFace.of(variable, height, boldness, width, text)
        // Nubia's line digits are drawn as their lines, as in its previews.
        return ClockFace.ofFont(tv.typeface ?: return null, height, boldness, width, text, lineFont = name == "zline")
    }

    /** Nubia's name for the font on [tv] ("zdigit", "zoswald", ...), from its editor's font lists. */
    private val nubiaNames = WeakHashMap<android.graphics.Typeface, String>()

    private fun nubiaFont(tv: TextView): String? {
        val face = tv.typeface ?: return null
        nubiaNames[face]?.let { return it.ifEmpty { null } }
        val found = try {
            val util = Class.forName("com.zte.mifavor.keyguard.personalclock.FontResUtil", true, tv.context.classLoader)
            var name: String? = null
            fun check(item: Any?) {
                if (item == null || name != null) return
                if (item.javaClass.getField("typeface").get(item) == face) name = item.javaClass.getField("name").get(item) as? String
            }
            (util.getField("TEXT_FONT_ARRAYS").get(null) as? Array<*>)?.forEach { list -> (list as? Array<*>)?.forEach(::check) }
            if (name == null) (util.getField("DUAL_CLOCK_FONT_MAP").get(null) as? Map<*, *>)?.forEach { (k, v) -> if (name == null && v == face) name = k as? String }
            name
        } catch (t: Throwable) {
            android.util.Log.w("NebulaGlass", "nubia clock font", t); null
        }
        android.util.Log.i("NebulaGlass", "nubia clock font on ${tv.javaClass.simpleName}: $found")
        nubiaNames[face] = found ?: ""
        return found
    }

    /** The digit height actually drawn for [height]: less when the font would be wider than the screen. */
    fun fitted(tv: TextView, height: Float, width: Float, boldness: Int): Float {
        val text = tv.text?.toString()?.takeIf { it.isNotEmpty() } ?: return height
        return face(tv, height, width, boldness, text)?.height ?: height
    }

    /** Width and height of the digits [tv] draws in that box, or null when it has no text or face. */
    fun drawnSize(tv: TextView, height: Float, width: Float, boldness: Int): Pair<Float, Float>? {
        val text = tv.text?.toString()?.takeIf { it.isNotEmpty() } ?: return null
        val face = face(tv, height, width, boldness, text) ?: return null
        return face.shape(text).bounds.width() to face.height
    }

    fun draw(
        tv: TextView,
        canvas: Canvas,
        glass: GlassStyle?,
        host: GlassTextHost,
        filterTint: Int? = null,
        backdrop: () -> WallpaperBackdrop,
    ): Boolean {
        val spec = specs[tv] ?: return false
        val text = tv.text?.toString()?.takeIf { it.isNotEmpty() } ?: return false
        val tag = "$text|${spec.width.toInt()}|${spec.boldness}"
        val f = aod
        val isAodMorph = f > 0f && LockEditor.ACTIVITY != activityName(tv)

        val anchor = if (spec.animating && !isAodMorph) {
            anchors[tv]?.takeIf { it.text == text && it.width == spec.width && it.boldness == spec.boldness }
        } else null

        val face: ClockFace
        val shape: ClockFace.Shape
        val liveHeight: Float
        val bake: Boolean
        if (anchor != null) {
            // Native-refresh-rate height morph: skip synchronous ClockFace.of() solving and SDF
            // rebaking, and smoothly scale the live Liquid Glass SDF in the AGSL shader instead.
            face = anchor.face
            shape = anchor.shape
            liveHeight = if (anchor.face.height >= anchor.specHeight - 2f) spec.height else minOf(spec.height, anchor.face.height)
            bake = false
        } else {
            face = face(tv, spec.height, spec.width, spec.boldness, text) ?: return false
            shape = face.shape(text)
            anchors[tv] = Anchor(face, shape, spec.height, text, spec.width, spec.boldness)
            liveHeight = face.height
            bake = true
        }
        val top = LockClock.TOP_INSET + maxOf(0f, (spec.height - liveHeight) / 2)
        val b = shape.bounds
        val x = when (android.view.Gravity.getAbsoluteGravity(spec.gravity, tv.layoutDirection) and android.view.Gravity.HORIZONTAL_GRAVITY_MASK) {
            android.view.Gravity.LEFT -> tv.totalPaddingLeft - b.left
            android.view.Gravity.RIGHT -> tv.width - tv.totalPaddingRight - b.right
            else -> tv.width / 2f
        }
        if (isAodMorph) {
            drawMorph(tv, canvas, glass, host, filterTint, backdrop, face, shape, text, x, top, f, progress(f))
            return true
        }
        if (glass != null && host.drawShape(tv, canvas, backdrop(), glass, face, shape, x, top,
                neutral = true, filterTint = filterTint, tag = tag, liveHeight = liveHeight, bake = bake)) return true
        // First-time minute change (before any SDF for this text exists): draw a translucent
        // frosted body + specular white rim until the worker finishes.
        val pathScaleY = if (face.height > 0f) (liveHeight / face.height).coerceIn(0.25f, 4f) else 1f
        val save = canvas.save()
        canvas.translate(tv.scrollX + x, tv.scrollY + top)
        if (pathScaleY != 1f) canvas.scale(1f, pathScaleY)
        if (glass != null) {
            val base = filterTint ?: android.graphics.Color.WHITE
            val body = glass.body((0x68 shl 24) or (base and 0x00FFFFFF))
            solid.color = body
            canvas.drawPath(shape.path, solid)
            val dp = tv.resources.displayMetrics.density
            liveRim.strokeWidth = (1.2f * dp).coerceAtLeast(1f)
            val edge = glass.edgeRgb
            liveRim.color = android.graphics.Color.argb(
                (0xB0 * glass.glow).toInt().coerceIn(0, 255),
                android.graphics.Color.red(edge),
                android.graphics.Color.green(edge),
                android.graphics.Color.blue(edge),
            )
            canvas.save()
            canvas.clipPath(shape.path)
            canvas.drawPath(shape.path, liveRim)
            canvas.restore()
        } else {
            solid.color = tv.currentTextColor
            canvas.drawPath(shape.path, solid)
        }
        canvas.restoreToCount(save)
        return true
    }

    private fun activityName(tv: TextView): String? {
        var c: android.content.Context? = tv.context
        while (c is android.content.ContextWrapper) { if (c is android.app.Activity) return c.javaClass.name; c = c.baseContext }
        return null
    }

    /**
     * The resized digits at Nubia's morph [f]: moved and scaled from their own box onto Nubia's
     * stock digits (where the AOD clock lands), glass fading to Nubia's ink, then cross-faded into
     * Nubia's own digits so the hand-over to the AOD clock is exact.
     */
    private fun drawMorph(
        tv: TextView, canvas: Canvas, glass: GlassStyle?, host: GlassTextHost, filterTint: Int?,
        backdrop: () -> WallpaperBackdrop, face: ClockFace, shape: ClockFace.Shape, text: String,
        x: Float, top: Float, f: Float, e: Float,
    ) {
        val b = shape.bounds
        val ox = tv.scrollX + x
        val oy = tv.scrollY + top
        val ours = android.graphics.RectF(ox + b.left, oy + b.top, ox + b.right, oy + b.bottom)
        val stock = stockBox(tv, text)
        val s = if (stock != null && ours.height() > 0f) 1f + (stock.height() / ours.height() - 1f) * e else 1f
        val cx = ours.centerX() + ((stock?.centerX() ?: ours.centerX()) - ours.centerX()) * e
        val cy = ours.centerY() + ((stock?.centerY() ?: ours.centerY()) - ours.centerY()) * e
        val sw = if (stock != null) stockWeight(f) else 0f
        val gw = if (glass != null) glassWeight(f) else 0f
        // Per character: each cell of our digits moves its centre onto the same character of
        // Nubia's digits (their spacing differs from ours), scaled about its own centre.
        val ours0 = face.cells(text)
        val layout = tv.layout
        val n = text.length
        val stockCells = if (stock != null && layout != null && layout.getLineEnd(0) >= n) {
            FloatArray(n + 1) { i -> tv.compoundPaddingLeft + layout.getPrimaryHorizontal(i).let { h -> if (i == n) layout.getLineRight(0) else h } }
        } else null
        val hugeTop = -100000f
        val hugeBottom = 100000f
        val solidWeight = (1f - sw)
        val c = tv.currentTextColor
        for (i in 0 until n) {
            val l = ox + ours0[i]
            val r = ox + ours0[i + 1]
            val oc = (l + r) / 2
            val target = if (stockCells != null) (stockCells[i] + stockCells[i + 1]) / 2
                else oc + (cx - ours.centerX())
            // Width: this cell ends as wide as Nubia's same character; height as Nubia's digits.
            val sx = if (stockCells != null && r > l) 1f + ((stockCells[i + 1] - stockCells[i]) / (r - l) - 1f) * e else s
            val save = canvas.save()
            canvas.translate(oc + (target - oc) * e, cy)
            canvas.scale(sx, s)
            canvas.translate(-oc, -ours.centerY())
            // The cell, open at the outer ends so a glyph's overhang is not cut.
            canvas.clipRect(if (i == 0) l - 10000f else l, hugeTop, if (i == n - 1) r + 10000f else r, hugeBottom)
            var glassDrew = false
            if (glass != null && gw > 0f) {
                glassDrew = faded(canvas, gw * (1f - sw)) {
                    host.drawShape(tv, canvas, backdrop(), glass, face, shape, x, top, neutral = true, filterTint = filterTint)
                }
            }
            val w = (if (glassDrew) 1f - gw else 1f) * solidWeight
            if (w > 0.003f) {
                morphPaint.color = (((c ushr 24) * w).toInt().coerceIn(0, 255) shl 24) or (c and 0xFFFFFF)
                canvas.translate(ox, oy)
                canvas.drawPath(shape.path, morphPaint)
            }
            canvas.restoreToCount(save)
        }
        if (sw > 0f) drawStock(tv, canvas, sw)
    }
}
