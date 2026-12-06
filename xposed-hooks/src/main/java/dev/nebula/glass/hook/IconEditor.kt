package dev.nebula.glass.hook

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import dev.nebula.glass.hook.xp.XposedHelpers
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlassSkin
import dev.nebula.glass.IconAppearance
import dev.nebula.glass.IconRender
import dev.nebula.glass.IconShape
import kotlin.math.roundToInt
import dev.nebula.glass.IconStyle
import dev.nebula.glass.IconTone
import dev.nebula.glass.Looks
import dev.nebula.glass.Surface
import dev.nebula.glass.ui.L
import java.util.concurrent.Executors

/**
 * The home screen's own icon editor (like iOS "Customize"): a Liquid Glass sheet over the live home screen with
 * appearance tiles (Default · Dark · Clear · Tinted, each previewing a real icon from this page), Auto / Light /
 * Dark for Clear and Tinted, and hue / saturation for Tinted. Every change restyles the real icons immediately
 * ([GlassSettings.updateLocal]); Done saves through the settings app's provider, Cancel puts the old look back.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
internal class IconEditor private constructor(
    private val activity: Activity,
    private val restyler: IconRestyler,
    private val samples: List<Pair<ComponentName, Bitmap>>,
    private val onClosed: () -> Unit,
) : View(activity) {
    private val dp = resources.displayMetrics.density
    private val original: IconStyle = GlassSettings.config.icons
    private var draft: IconStyle = original
    private val main = Handler(Looper.getMainLooper())

    private val sheet = RectF()
    private val cancelBox = RectF()
    private val doneBox = RectF()
    private val tiles = Array(4) { RectF() }
    private val toneBar = RectF()
    private val tones = Array(3) { RectF() }
    private val hueBar = RectF()
    private val satBar = RectF()
    private val glyphHueBar = RectF()
    private val glyphSatBar = RectF()
    private val intensityBar = RectF()
    private val sizeBar = RectF()
    private val cornerBar = RectF()
    private var bottomInset = 0

    private val skin = GlassSkin()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private var blur: Drawable? = null
    private var previews = arrayOfNulls<Bitmap>(4)
    private var previewKey = ""

    private var dragging = NONE
    private var lastPush = 0L

    init {
        contentDescription = L("Home screen icons")
        isClickable = true
        isFocusable = true
    }

    // ---- Layout ----

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        bottomInset = insets.getInsets(WindowInsets.Type.systemBars()).bottom
        requestLayout()
        return insets
    }

    private val tinted get() = draft.appearance == IconAppearance.TINTED
    private val toned get() = draft.appearance == IconAppearance.CLEAR || draft.appearance == IconAppearance.TINTED

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = place()

    private fun place() {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f) return
        val pad = 20 * dp
        var content = HEADER_DP + TILES_DP
        if (toned) content += TONE_DP
        if (tinted) content += SLIDERS_DP
        content += SHAPE_DP
        val sheetH = content * dp + pad * 1.3f
        val margin = 10 * dp
        sheet.set(margin, h - bottomInset - margin - sheetH, w - margin, h - bottomInset - margin)
        var y = sheet.top + pad * 0.5f
        cancelBox.set(sheet.left + 8 * dp, y, sheet.left + 96 * dp, y + HEADER_DP * dp)
        doneBox.set(sheet.right - 96 * dp, y, sheet.right - 8 * dp, y + HEADER_DP * dp)
        y += HEADER_DP * dp
        val tw = (sheet.width() - 2 * pad) / 4f
        for (i in 0 until 4) tiles[i].set(sheet.left + pad + i * tw, y, sheet.left + pad + (i + 1) * tw, y + TILES_DP * dp)
        y += TILES_DP * dp
        if (toned) {
            toneBar.set(sheet.left + pad, y + 6 * dp, sheet.right - pad, y + (TONE_DP - 8) * dp)
            val cw = toneBar.width() / 3f
            for (i in 0 until 3) tones[i].set(toneBar.left + i * cw, toneBar.top, toneBar.left + (i + 1) * cw, toneBar.bottom)
            y += TONE_DP * dp
        }
        if (tinted) {
            // Plate (background) colour, then the glyph's own colour: a label column on the left, like Size / Corner.
            val left = sheet.left + pad + 52 * dp
            hueBar.set(left, y + 12 * dp, sheet.right - pad - 8 * dp, y + 26 * dp)
            satBar.set(left, y + 46 * dp, hueBar.right, y + 60 * dp)
            glyphHueBar.set(left, y + 84 * dp, hueBar.right, y + 98 * dp)
            glyphSatBar.set(left, y + 118 * dp, hueBar.right, y + 132 * dp)
            intensityBar.set(left, y + 156 * dp, hueBar.right, y + 170 * dp)
            y += SLIDERS_DP * dp
        }
        // Size and corner: a label column on the left, the track to its right.
        val labelW = 52 * dp
        sizeBar.set(sheet.left + pad + labelW, y + 14 * dp, sheet.right - pad - 8 * dp, y + 26 * dp)
        cornerBar.set(sizeBar.left, y + 52 * dp, sizeBar.right, y + 64 * dp)
    }

    // ---- Drawing ----

    override fun onDraw(c: Canvas) {
        if (sheet.isEmpty) place()
        val night = GlassSettings.isNight(context)
        val st = GlassSettings.shared(night)
        val r = 30 * dp
        // Window blur of the home screen behind the sheet, then the glass skin.
        try {
            val b = blur ?: (XposedHelpers.callMethod(XposedHelpers.callMethod(this, "getViewRootImpl"), "createBackgroundBlurDrawable") as Drawable).also { blur = it }
            XposedHelpers.callMethod(b, "setBlurRadius", (st.blurPx(60 * dp)).toInt().coerceAtLeast(1))
            XposedHelpers.callMethod(b, "setCornerRadius", r)
            b.setBounds(sheet.left.toInt(), sheet.top.toInt(), sheet.right.toInt(), sheet.bottom.toInt())
            b.draw(c)
        } catch (_: Throwable) {}
        val body = st.body(if (night) 0x8C1C1C22.toInt() else 0x9EF4F5F8.toInt())
        skin.drawPanel(c, sheet, GlassSkin.uniform(r), body, 1.1f * st.glow, dp, st)
        val ink = if (night) Color.WHITE else 0xFF16171C.toInt()
        val muted = if (night) 0x99FFFFFF.toInt() else 0x8816171C.toInt()

        // Header.
        text.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        text.textSize = 16 * dp
        text.color = ink
        c.drawText(L("Home screen icons"), sheet.centerX(), baseline(cancelBox), text)
        text.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        text.color = muted
        c.drawText(L("Cancel"), cancelBox.centerX(), baseline(cancelBox), text)
        text.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        text.color = accent()
        c.drawText(L("Done"), doneBox.centerX(), baseline(doneBox), text)

        // Appearance tiles.
        ensurePreviews(night)
        val labels = arrayOf(L("Default"), L("Dark"), L("Clear"), L("Tinted"))
        for (i in 0 until 4) {
            val t = tiles[i]
            val on = draft.appearance.ordinal == i
            if (on) {
                paint.color = if (night) 0x2EFFFFFF else 0x1F000000
                c.drawRoundRect(t.left + 4 * dp, t.top + 2 * dp, t.right - 4 * dp, t.bottom - 2 * dp, 20 * dp, 20 * dp, paint)
            }
            val s = 54 * dp
            val ix = t.centerX() - s / 2
            val iy = t.top + 12 * dp
            val box = RectF(ix, iy, ix + s, iy + s)
            if (i == IconAppearance.CLEAR.ordinal) {
                val dark = draft.copy(appearance = IconAppearance.CLEAR).tone.dark(night)
                val gs = GlassSettings[Surface.APP_ICONS, dark]
                val inset = s * dev.nebula.glass.IconComposer.PLATE_INSET
                val plate = RectF(box.left + inset, box.top + inset, box.right - inset, box.bottom - inset)
                skin.draw(c, plate, GlassSkin.uniform(plate.width() * 0.24f), Looks.body(Surface.APP_ICONS, gs, dark),
                    Looks.specular(Surface.APP_ICONS) * gs.glow, dp, st = gs)
            }
            val bmp = previews[i]
            if (bmp != null) c.drawBitmap(bmp, null, box, bmpPaint) else {
                paint.color = if (night) 0x22FFFFFF else 0x18000000
                c.drawRoundRect(box, s * 0.24f, s * 0.24f, paint)
            }
            text.typeface = Typeface.create(if (on) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            text.textSize = 13 * dp
            text.color = if (on) ink else muted
            c.drawText(labels[i], t.centerX(), box.bottom + 22 * dp, text)
        }

        // Tone segmented control.
        if (toned) {
            paint.color = if (night) 0x24FFFFFF else 0x14000000
            val rr = toneBar.height() / 2
            c.drawRoundRect(toneBar, rr, rr, paint)
            val sel = tones[draft.tone.ordinal]
            paint.color = if (night) 0x52FFFFFF else 0xE6FFFFFF.toInt()
            c.drawRoundRect(sel.left + 3 * dp, sel.top + 3 * dp, sel.right - 3 * dp, sel.bottom - 3 * dp, rr - 3 * dp, rr - 3 * dp, paint)
            val names = arrayOf(L("Auto"), L("Light"), L("Dark"))
            text.textSize = 13.5f * dp
            for (i in 0 until 3) {
                text.color = if (i == draft.tone.ordinal) ink else muted
                text.typeface = Typeface.create(if (i == draft.tone.ordinal) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
                c.drawText(names[i], tones[i].centerX(), baseline(tones[i]), text)
            }
        }

        // Hue and saturation.
        if (tinted) {
            val hsv = floatArrayOf(draft.hue, IconStyle.hsvSaturation(draft.tint), IconStyle.hsvValue(draft.tint))
            val hueColors = IntArray(7) { Color.HSVToColor(floatArrayOf(it * 60f, 0.85f, 0.95f)) }
            track(c, hueBar, LinearGradient(hueBar.left, 0f, hueBar.right, 0f, hueColors, null, Shader.TileMode.CLAMP))
            thumb(c, hueBar, hsv[0] / 360f, Color.HSVToColor(floatArrayOf(hsv[0], 0.85f, 0.95f)))
            val grey = Color.HSVToColor(floatArrayOf(hsv[0], 0f, 0.9f))
            val full = Color.HSVToColor(floatArrayOf(hsv[0], 1f, 0.9f))
            track(c, satBar, LinearGradient(satBar.left, 0f, satBar.right, 0f, grey, full, Shader.TileMode.CLAMP))
            thumb(c, satBar, hsv[1], draft.tint)
            // The glyph: follows the plate until one of its bars is moved.
            val gh = if (draft.glyphFollows) draft.hue else draft.glyphHue
            track(c, glyphHueBar, LinearGradient(glyphHueBar.left, 0f, glyphHueBar.right, 0f, hueColors, null, Shader.TileMode.CLAMP))
            thumb(c, glyphHueBar, gh / 360f, if (draft.glyphFollows) 0xFF8E8E93.toInt() else Color.HSVToColor(floatArrayOf(gh, 0.85f, 0.95f)))
            track(c, glyphSatBar, LinearGradient(glyphSatBar.left, 0f, glyphSatBar.right, 0f,
                Color.HSVToColor(floatArrayOf(gh, 0f, 0.95f)), Color.HSVToColor(floatArrayOf(gh, 1f, 0.95f)), Shader.TileMode.CLAMP))
            thumb(c, glyphSatBar, draft.glyphSaturation, if (draft.glyphFollows) 0xFF8E8E93.toInt() else draft.glyphTint)
            // Tint intensity: from the icon's own colours (grey end) to the full tint.
            track(c, intensityBar, LinearGradient(intensityBar.left, 0f, intensityBar.right, 0f,
                if (night) 0x33FFFFFF else 0x22000000, draft.tint, Shader.TileMode.CLAMP))
            thumb(c, intensityBar, draft.tintIntensity / 100f, draft.tint)
            text.textAlign = Paint.Align.LEFT
            text.textSize = 13 * dp
            text.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            text.color = muted
            c.drawText(L("Plate"), sheet.left + 20 * dp, baseline(hueBar), text)
            c.drawText(L("Icon"), sheet.left + 20 * dp, baseline(glyphHueBar), text)
            c.drawText(L("Tint"), sheet.left + 20 * dp, baseline(intensityBar), text)
            text.textAlign = Paint.Align.CENTER
        }

        // Size and corner.
        val shape = draft.shape
        text.textAlign = Paint.Align.LEFT
        text.textSize = 13 * dp
        text.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        text.color = muted
        c.drawText(L("Size"), sheet.left + 20 * dp, baseline(sizeBar), text)
        c.drawText(L("Corner"), sheet.left + 20 * dp, baseline(cornerBar), text)
        text.textAlign = Paint.Align.CENTER
        val trackShader = { r: RectF -> LinearGradient(r.left, 0f, r.right, 0f, if (night) 0x33FFFFFF else 0x22000000, if (night) 0x66FFFFFF else 0x44000000, Shader.TileMode.CLAMP) }
        track(c, sizeBar, trackShader(sizeBar))
        thumb(c, sizeBar, (shape.scale - IconShape.MIN_SCALE) / (IconShape.MAX_SCALE - IconShape.MIN_SCALE).toFloat(), if (night) Color.WHITE else 0xFF3A3B40.toInt())
        track(c, cornerBar, trackShader(cornerBar))
        // Leftmost notch = Nubia's own outline; the rest is 0..50 %.
        val cornerF = if (shape.corner == IconShape.ORIGINAL) 0f else (shape.corner + 1) / (IconShape.MAX_CORNER + 1f)
        thumb(c, cornerBar, cornerF, if (shape.corner == IconShape.ORIGINAL) 0xFF8E8E93.toInt() else accent())
    }

    private fun accent() = if (tinted) draft.tint else 0xFF0A84FF.toInt()

    private fun baseline(r: RectF) = r.centerY() - (text.ascent() + text.descent()) / 2

    private fun track(c: Canvas, r: RectF, shader: Shader) {
        paint.shader = shader
        c.drawRoundRect(r, r.height() / 2, r.height() / 2, paint)
        paint.shader = null
    }

    private fun thumb(c: Canvas, r: RectF, f: Float, color: Int) {
        val x = r.left + r.width() * f.coerceIn(0f, 1f)
        paint.color = 0x33000000
        c.drawCircle(x, r.centerY() + 1.5f * dp, 13 * dp, paint)
        paint.color = Color.WHITE
        c.drawCircle(x, r.centerY(), 13 * dp, paint)
        paint.color = color or 0xFF000000.toInt()
        c.drawCircle(x, r.centerY(), 9.5f * dp, paint)
    }

    /** Re-renders the four tile previews when the tone or tint changed (off the main thread). */
    private fun ensurePreviews(night: Boolean) {
        val sample = samples.firstOrNull() ?: return
        val key = "${draft.tone}:${draft.tint}:${draft.glyphTint}:${draft.tintIntensity}:$night:${draft.source?.version}:${draft.shape}"
        if (key == previewKey) return
        previewKey = key
        restyler.runInBackground {
            val out = arrayOfNulls<Bitmap>(4)
            for (i in 0 until 4) {
                val st = draft.copy(appearance = IconAppearance.values()[i])
                out[i] = restyler.renderNow(sample.first, sample.second, st, st.render(night))
            }
            main.post { if (previewKey == key) { previews = out; invalidate() } }
        }
    }

    fun refreshPreviews() = invalidate()

    // ---- Touch ----

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x = e.x
        val y = e.y
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = when {
                    tinted && hit(hueBar, x, y) -> HUE
                    tinted && hit(satBar, x, y) -> SAT
                    tinted && hit(glyphHueBar, x, y) -> GLYPH_HUE
                    tinted && hit(glyphSatBar, x, y) -> GLYPH_SAT
                    tinted && hit(intensityBar, x, y) -> INTENSITY
                    hit(sizeBar, x, y) -> SIZE
                    hit(cornerBar, x, y) -> CORNER
                    else -> NONE
                }
                if (dragging != NONE) { parent?.requestDisallowInterceptTouchEvent(true); slide(x, push = true) }
                return true
            }
            MotionEvent.ACTION_MOVE -> if (dragging != NONE) slide(x, push = e.eventTime - lastPush > 70)
            MotionEvent.ACTION_UP -> {
                if (dragging != NONE) { slide(x, push = true); dragging = NONE; return true }
                when {
                    !sheet.contains(x, y) -> finish(save = true)
                    cancelBox.contains(x, y) -> finish(save = false)
                    doneBox.contains(x, y) -> finish(save = true)
                    else -> {
                        tiles.indexOfFirst { it.contains(x, y) }.takeIf { it >= 0 }?.let { set(draft.copy(appearance = IconAppearance.values()[it])) }
                        if (toned) tones.indexOfFirst { it.contains(x, y) }.takeIf { it >= 0 }?.let { set(draft.copy(tone = IconTone.values()[it])) }
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> dragging = NONE
        }
        return true
    }

    private fun hit(r: RectF, x: Float, y: Float) = x >= r.left - 16 * dp && x <= r.right + 16 * dp && y >= r.top - 16 * dp && y <= r.bottom + 16 * dp

    private fun slide(x: Float, push: Boolean) {
        if (dragging == SIZE || dragging == CORNER) {
            val bar = if (dragging == SIZE) sizeBar else cornerBar
            val f = ((x - bar.left) / bar.width()).coerceIn(0f, 1f)
            val sh = draft.shape
            draft = draft.copy(shape = if (dragging == SIZE) {
                sh.copy(scale = (IconShape.MIN_SCALE + f * (IconShape.MAX_SCALE - IconShape.MIN_SCALE)).roundToInt())
            } else {
                val pos = (f * (IconShape.MAX_CORNER + 1)).roundToInt()
                sh.copy(corner = if (pos <= 0) IconShape.ORIGINAL else (pos - 1).coerceAtMost(IconShape.MAX_CORNER))
            })
            if (push) { lastPush = android.os.SystemClock.uptimeMillis(); apply() }
            invalidate()
            return
        }
        val bar = when (dragging) { HUE -> hueBar; SAT -> satBar; GLYPH_HUE -> glyphHueBar; INTENSITY -> intensityBar; else -> glyphSatBar }
        val f = ((x - bar.left) / bar.width()).coerceIn(0f, 1f)
        // Hue is kept in the style: a saturation drag never re-derives (and loses) it from the colour.
        draft = when (dragging) {
            HUE -> draft.withHue(f * 359.9f)
            SAT -> draft.withSaturation(f)
            GLYPH_HUE -> draft.withGlyphOwn(true).withGlyphHue(f * 359.9f)
            INTENSITY -> draft.copy(tintIntensity = (f * 100).roundToInt())
            else -> draft.withGlyphOwn(true).withGlyphSaturation(f)
        }
        if (push) { lastPush = android.os.SystemClock.uptimeMillis(); apply() }
        invalidate()
    }

    private fun set(next: IconStyle) {
        if (next == draft) return
        val relayout = (next.appearance == IconAppearance.TINTED) != tinted ||
            (next.appearance == IconAppearance.CLEAR || next.appearance == IconAppearance.TINTED) != toned
        draft = next
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        apply()
        if (relayout) place()
        invalidate()
    }

    /** Live preview on the real home screen, this process only. */
    private fun apply() = GlassSettings.updateLocal(GlassSettings.config.copy(icons = draft))

    private fun finish(save: Boolean) {
        if (save && draft != original) {
            apply()
            val values = Bundle().apply { putString(IconStyle.KEY, draft.toJson().toString()) }
            val resolver = activity.applicationContext.contentResolver
            io.execute {
                try {
                    resolver.call(Uri.parse("content://${GlassSettings.LAYOUT_AUTHORITY}"), IconStyle.CALL_SAVE, null, values)
                } catch (t: Throwable) { Log.e(TAG, "saving icon style", t) }
            }
        } else if (!save) {
            GlassSettings.updateLocal(GlassSettings.config.copy(icons = original))
        }
        animate().alpha(0f).translationY(24 * dp).setDuration(160).setInterpolator(DecelerateInterpolator()).withEndAction {
            (parent as? ViewGroup)?.removeView(this)
            onClosed()
        }.start()
    }

    companion object {
        private const val TAG = "NebulaGlass"
        const val SAMPLES = 4
        private const val HEADER_DP = 48
        private const val TILES_DP = 104
        private const val TONE_DP = 52
        private const val SLIDERS_DP = 178
        private const val SHAPE_DP = 80
        private const val NONE = 0
        private const val HUE = 1
        private const val SAT = 2
        private const val SIZE = 3
        private const val CORNER = 4
        private const val GLYPH_HUE = 5
        private const val GLYPH_SAT = 6
        private const val INTENSITY = 7
        private val io = Executors.newSingleThreadExecutor()

        fun open(a: Activity, restyler: IconRestyler, samples: List<Pair<ComponentName, Bitmap>>, onClosed: () -> Unit): IconEditor {
            val root = a.window.decorView as ViewGroup
            val e = IconEditor(a, restyler, samples, onClosed)
            root.addView(e, ViewGroup.LayoutParams(-1, -1))
            e.alpha = 0f
            e.translationY = 24 * e.dp
            e.animate().alpha(1f).translationY(0f).setDuration(200).setInterpolator(DecelerateInterpolator()).start()
            e.requestApplyInsets()
            Log.i(TAG, "icon editor opened (${samples.size} samples)")
            return e
        }

        /** Edit-mode bar button (beside 桌面设置): a translucent disc like Nubia's, four rounded squares in [color]. */
        fun menuButtonIcon(ctx: Context, color: Int, @Suppress("UNUSED_PARAMETER") template: Drawable?): Drawable {
            val dp = ctx.resources.displayMetrics.density
            return object : Drawable() {
                private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = (color and 0xFFFFFF) or 0x38000000 }
                private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.STROKE; strokeWidth = 1.8f * dp }
                override fun draw(c: Canvas) {
                    val b = bounds
                    val r = minOf(b.width(), b.height()) / 2f
                    c.drawCircle(b.exactCenterX(), b.exactCenterY(), r, disc)
                    val s = r * 0.78f
                    val g = s * 0.16f
                    val q = (s - g) / 2
                    val l = b.exactCenterX() - s / 2
                    val t = b.exactCenterY() - s / 2
                    for (i in 0 until 4) {
                        val x = l + (i % 2) * (q + g)
                        val y = t + (i / 2) * (q + g)
                        c.drawRoundRect(x, y, x + q, y + q, q * 0.32f, q * 0.32f, p)
                    }
                }
                override fun setAlpha(alpha: Int) { disc.alpha = alpha * 0x38 / 255; p.alpha = alpha }
                override fun setColorFilter(cf: ColorFilter?) { p.colorFilter = cf; disc.colorFilter = cf }
                @Deprecated("Deprecated in Java")
                override fun getOpacity() = PixelFormat.TRANSLUCENT
            }
        }

        /** Menu icon: four rounded squares in the menu's text colour. */
        fun menuIcon(ctx: Context): Drawable {
            val ta = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.textColorPrimary))
            val color = ta.getColor(0, Color.BLACK)
            ta.recycle()
            return object : Drawable() {
                private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    this.color = color
                    style = Paint.Style.STROKE
                    strokeWidth = 1.6f * ctx.resources.displayMetrics.density
                }
                override fun draw(c: Canvas) {
                    val b = bounds
                    val s = minOf(b.width(), b.height()) * 0.62f
                    val g = s * 0.14f
                    val q = (s - g) / 2
                    val l = b.exactCenterX() - s / 2
                    val t = b.exactCenterY() - s / 2
                    for (i in 0 until 4) {
                        val x = l + (i % 2) * (q + g)
                        val y = t + (i / 2) * (q + g)
                        c.drawRoundRect(x, y, x + q, y + q, q * 0.3f, q * 0.3f, p)
                    }
                }
                override fun setAlpha(alpha: Int) { p.alpha = alpha }
                override fun setColorFilter(cf: ColorFilter?) { p.colorFilter = cf }
                @Deprecated("Deprecated in Java")
                override fun getOpacity() = PixelFormat.TRANSLUCENT
            }
        }
    }
}
