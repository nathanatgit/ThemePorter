package dev.nebula.glass.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import android.os.BatteryManager
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.graphics.PathParser
import dev.nebula.glass.GlassSkin
import dev.nebula.glass.GlassStyle
import dev.nebula.glass.GlassText
import dev.nebula.glass.Looks
import dev.nebula.glass.Shapes
import dev.nebula.glass.Surface
import java.util.Date
import java.util.Locale

/** An installed app in the current icon style (from the chosen icon source), for the previews. */
data class PreviewIcon(val label: String, val bitmap: Bitmap)

/** The phone every preview is drawn as: NX733J's screen in px and its density. */
internal object Phone {
    const val W = 1216f
    const val H = 2688f
    const val DENSITY = 442f / 160f

    /** Home screen grid: 4 columns, icon side and the top of each row, px. */
    const val CELL = W / 4f
    const val ICON = 168f
    fun rowTop(r: Int) = 250f + r * 400f
}

/** Maps phone px onto a preview view: the width is filled, and the view is centred on [fit]'s focus (phone px). */
internal class PhoneMap {
    var k = 1f
        private set
    var oy = 0f
        private set

    fun fit(w: Int, h: Int, focus: Float) {
        k = w / Phone.W
        val full = Phone.H * k
        oy = if (full <= h) (h - full) / 2f else (h / 2f - focus * k).coerceIn(h - full, 0f)
    }

    /** Phone dp in view px. */
    val dp get() = Phone.DENSITY * k

    fun x(v: Float) = v * k
    fun y(v: Float) = oy + v * k
    fun rect(l: Float, t: Float, r: Float, b: Float) = RectF(l * k, oy + t * k, r * k, oy + b * k)
}

private fun roundOff(v: View, radiusDp: Float) {
    v.outlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, o: Outline) =
            o.setRoundRect(0, 0, view.width, view.height, radiusDp * view.resources.displayMetrics.density)
    }
    v.clipToOutline = true
}

/** The current wallpaper, centre-cropped to the phone's screen. */
private fun drawWallpaper(c: Canvas, map: PhoneMap, wallpaper: Bitmap?, paint: Paint) {
    c.drawColor(0xFF1E1F23.toInt())
    if (wallpaper == null || wallpaper.isRecycled) return
    val screen = map.rect(0f, 0f, Phone.W, Phone.H)
    val s = maxOf(screen.width() / wallpaper.width, screen.height() / wallpaper.height)
    val w = wallpaper.width * s
    val h = wallpaper.height * s
    c.drawBitmap(wallpaper, null, RectF(screen.centerX() - w / 2, screen.centerY() - h / 2, screen.centerX() + w / 2, screen.centerY() + h / 2), paint)
}

private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = Color.WHITE
    textAlign = Paint.Align.CENTER
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

/** Icon [i] of the list, cycling; null when there are none yet. */
private fun List<PreviewIcon>.at(i: Int): PreviewIcon? = if (isEmpty()) null else this[((i % size) + size) % size]

private fun drawIcon(c: Canvas, icon: PreviewIcon?, box: RectF, paint: Paint) {
    val b = icon?.bitmap ?: return
    if (!b.isRecycled) c.drawBitmap(b, null, box, paint)
}

/** One home-screen app: its icon at cell ([col], [row]) and its label underneath. */
private fun drawApp(c: Canvas, map: PhoneMap, icon: PreviewIcon?, col: Int, row: Int, paint: Paint, label: Boolean = true) {
    icon ?: return
    val cx = Phone.CELL * col + Phone.CELL / 2
    val top = Phone.rowTop(row)
    drawIcon(c, icon, map.rect(cx - Phone.ICON / 2, top, cx + Phone.ICON / 2, top + Phone.ICON), paint)
    if (!label) return
    labelPaint.textSize = 38f * map.k
    labelPaint.setShadowLayer(4f * map.k, 0f, 1.5f * map.k, 0x80000000.toInt())
    c.drawText(icon.label.take(8), map.x(cx), map.y(top + Phone.ICON + 58f), labelPaint)
}

/** Material glyphs (24 x 24 viewport) for tiles, shortcuts and the player. */
internal object Glyphs {
    const val WIFI = "M1,9l2,2c4.97,-4.97 13.03,-4.97 18,0l2,-2C16.93,2.93 7.08,2.93 1,9zM9,17l3,3 3,-3c-1.65,-1.66 -4.34,-1.66 -6,0zM5,13l2,2c2.76,-2.76 7.24,-2.76 10,0l2,-2C15.14,9.14 8.87,9.14 5,13z"
    const val BLUETOOTH = "M17.71,7.71L12,2h-1v7.59L6.41,5 5,6.41 10.59,12 5,17.59 6.41,19 11,14.41V22h1l5.71,-5.71 -4.3,-4.29 4.3,-4.29zM13,5.83l1.88,1.88L13,9.59V5.83zM14.88,16.29L13,18.17v-3.76l1.88,1.88z"
    const val AIRPLANE = "M21,16v-2l-8,-5V3.5c0,-0.83 -0.67,-1.5 -1.5,-1.5S10,2.67 10,3.5V9l-8,5v2l8,-2.5V19l-2,1.5V22l3.5,-1 3.5,1v-1.5L13,19v-5.5l8,2.5z"
    const val FLASHLIGHT = "M6,2h12v3H6zM6,7v1l2,3v11h8V11l2,-3V7H6zM12,15.5c-0.83,0 -1.5,-0.67 -1.5,-1.5s0.67,-1.5 1.5,-1.5 1.5,0.67 1.5,1.5 -0.67,1.5 -1.5,1.5z"
    const val MOON = "M12,3c-4.97,0 -9,4.03 -9,9s4.03,9 9,9 9,-4.03 9,-9c0,-0.46 -0.04,-0.92 -0.1,-1.36 -0.98,1.37 -2.58,2.26 -4.4,2.26 -2.98,0 -5.4,-2.42 -5.4,-5.4 0,-1.81 0.89,-3.42 2.26,-4.4 -0.44,-0.06 -0.9,-0.1 -1.36,-0.1z"
    const val ROTATE = "M7.11,8.53L5.7,7.11C4.8,8.27 4.24,9.61 4.07,11h2.02c0.14,-0.87 0.49,-1.72 1.02,-2.47zM6.09,13H4.07c0.17,1.39 0.72,2.73 1.62,3.89l1.41,-1.42c-0.52,-0.75 -0.87,-1.59 -1.01,-2.47zM7.1,18.32c1.16,0.9 2.51,1.44 3.9,1.61V17.9c-0.87,-0.15 -1.71,-0.49 -2.46,-1.03L7.1,18.32zM13,4.07V1L8.45,5.55 13,10V6.09c2.84,0.48 5,2.94 5,5.91s-2.16,5.43 -5,5.91v2.02c3.95,-0.49 7,-3.85 7,-7.93s-3.05,-7.44 -7,-7.93z"
    const val LOCATION = "M12,2C8.13,2 5,5.13 5,9c0,5.25 7,13 7,13s7,-7.75 7,-13c0,-3.87 -3.13,-7 -7,-7zM12,11.5c-1.38,0 -2.5,-1.12 -2.5,-2.5s1.12,-2.5 2.5,-2.5 2.5,1.12 2.5,2.5 -1.12,2.5 -2.5,2.5z"
    const val SUN = "M20,8.69V4h-4.69L12,0.69 8.69,4H4v4.69L0.69,12 4,15.31V20h4.69L12,23.31 15.31,20H20v-4.69L23.31,12 20,8.69zM12,18c-3.31,0 -6,-2.69 -6,-6s2.69,-6 6,-6 6,2.69 6,6 -2.69,6 -6,6z"
    const val VOLUME = "M3,9v6h4l5,5V4L7,9H3zM16.5,12c0,-1.77 -1.02,-3.29 -2.5,-4.03v8.05c1.48,-0.73 2.5,-2.25 2.5,-4.02zM14,3.23v2.06c2.89,0.86 5,3.54 5,6.71s-2.11,5.85 -5,6.71v2.06c4.01,-0.91 7,-4.49 7,-8.77s-2.99,-7.86 -7,-8.77z"
    const val NOTE = "M12,3v10.55c-0.59,-0.34 -1.27,-0.55 -2,-0.55 -2.21,0 -4,1.79 -4,4s1.79,4 4,4 4,-1.79 4,-4V7h4V3h-6z"
    const val PLAY = "M8,5v14l11,-7z"
    const val PREV = "M6,6h2v12H6zM9.5,12l8.5,6V6z"
    const val NEXT = "M6,18l8.5,-6L6,6v12zM16,6v12h2V6h-2z"
    const val BELL = "M12,22c1.1,0 2,-0.9 2,-2h-4c0,1.1 0.89,2 2,2zM18,16v-5c0,-3.07 -1.64,-5.64 -4.5,-6.32V4c0,-0.83 -0.67,-1.5 -1.5,-1.5s-1.5,0.67 -1.5,1.5v0.68C7.63,5.36 6,7.92 6,11v5l-2,2v1h16v-1l-2,-2z"
    const val CAMERA ="M9,2L7.17,4H4c-1.1,0 -2,0.9 -2,2v12c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V6c0,-1.1 -0.9,-2 -2,-2h-3.17L15,2H9zM12,17c-2.76,0 -5,-2.24 -5,-5s2.24,-5 5,-5 5,2.24 5,5 -2.24,5 -5,5zM12,15.2c1.77,0 3.2,-1.43 3.2,-3.2S13.77,8.8 12,8.8 8.8,10.23 8.8,12s1.43,3.2 3.2,3.2z"

    private val cache = HashMap<String, Path>()
    private val m = Matrix()
    private val out = Path()

    /** [data] drawn [size] px wide, centred on ([cx], [cy]). */
    fun draw(c: Canvas, data: String, cx: Float, cy: Float, size: Float, paint: Paint) {
        val p = cache.getOrPut(data) { PathParser.createPathFromPathData(data).apply { fillType = Path.FillType.EVEN_ODD } }
        val s = size / 24f
        m.setScale(s, s)
        m.postTranslate(cx - size / 2, cy - size / 2)
        out.reset()
        p.transform(m, out)
        out.fillType = Path.FillType.EVEN_ODD
        c.drawPath(out, paint)
    }
}

/** The clock and date as the phone shows them now. */
private object Now {
    fun time(ctx: Context): String = android.text.format.DateFormat.getTimeFormat(ctx).format(Date())
    fun date(): String {
        val loc = Locale.getDefault()
        val pattern = android.text.format.DateFormat.getBestDateTimePattern(loc, "MMMdEEEE")
        return java.text.SimpleDateFormat(pattern, loc).format(Date())
    }
    fun battery(ctx: Context): Int = try {
        ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let {
            val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (level < 0) null else level * 100 / scale.coerceAtLeast(1)
        } ?: 80
    } catch (_: Throwable) { 80 }
}

/**
 * A screen of the phone: the wallpaper (plus whatever [drawScene] adds) as the backdrop view, and glass elements
 * placed over it in phone px with [put]. The lens samples the backdrop view, as on the device.
 */
@SuppressLint("ViewConstructor")
internal open class PhoneScene(context: Context, protected val wallpaper: () -> Bitmap?, private val focus: Float) : FrameLayout(context) {
    protected val map = PhoneMap()
    protected val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val placed = ArrayList<Pair<View, RectF>>()

    val scene: View = object : View(context) {
        override fun onDraw(c: Canvas) {
            drawWallpaper(c, map, wallpaper(), paint)
            drawScene(c)
        }
    }

    /**
     * The wallpaper alone, under [scene]: what the launcher's folder, widget and dock glass sample (the shared
     * wallpaper backdrop, never the icons around them). Attached, so the lens finds its offset on screen.
     */
    val wallpaperOnly: View = object : View(context) {
        override fun onDraw(c: Canvas) = drawWallpaper(c, map, wallpaper(), paint)
    }

    init {
        roundOff(this, 20f)
        addView(wallpaperOnly, LayoutParams(-1, -1))
        addView(scene, LayoutParams(-1, -1))
        // Glass outline rings are drawn just outside each element, as on the device: not clipped to the element.
        clipChildren = false
    }

    protected open fun drawScene(c: Canvas) {}

    /** A glass element over the backdrop at the phone rect [l], [t], [r], [b]; [body] draws it in its own px. */
    protected fun put(l: Float, t: Float, r: Float, b: Float, body: View.(Canvas) -> Unit): View {
        val v = object : View(context) {
            override fun onDraw(c: Canvas) = body(c)
        }
        placed += v to RectF(l, t, r, b)
        addView(v, LayoutParams(-2, -2))
        return v
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = right - left
        val h = bottom - top
        map.fit(w, h, focus)
        fun place(v: View, r: RectF) {
            v.measure(MeasureSpec.makeMeasureSpec(r.width().toInt().coerceAtLeast(1), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(r.height().toInt().coerceAtLeast(1), MeasureSpec.EXACTLY))
            v.layout(r.left.toInt(), r.top.toInt(), r.left.toInt() + v.measuredWidth, r.top.toInt() + v.measuredHeight)
        }
        place(wallpaperOnly, RectF(0f, 0f, w.toFloat(), h.toFloat()))
        place(scene, RectF(0f, 0f, w.toFloat(), h.toFloat()))
        for ((v, d) in placed) place(v, map.rect(d.left, d.top, d.right, d.bottom))
    }

    open fun refresh() {
        for (i in 0 until childCount) getChildAt(i).invalidate()
    }
}

@SuppressLint("ViewConstructor")
class PreviewStage(
    context: Context,
    private val style: (Surface) -> GlassStyle,
    private val shapes: () -> Shapes,
    private val wallpaper: () -> Bitmap?,
    private val nightMode: () -> Boolean = { false },
    private val pick: (Surface) -> Unit = {},
    private val icons: () -> List<PreviewIcon> = { emptyList() },
    private val gallery: Boolean = false,
) : LinearLayout(context) {
    private val parts = ArrayList<View>()

    init { orientation = VERTICAL }

    fun show(scope: Surface?) {
        removeAllViews()
        parts.clear()
        fun panel(s: Surface): View = when (s) {
            Surface.LOCK_WIDGET -> LockPreview(context, style, wallpaper, nightMode, icons, gallery)
            Surface.FOLDER -> HomePreview(context, { style(Surface.FOLDER) }, wallpaper, nightMode, icons, gallery)
            Surface.HOME_WIDGET -> WidgetPreview(context, { style(Surface.HOME_WIDGET) }, wallpaper, nightMode, shapes)
            Surface.DOCK -> DockPreview(context, { style(Surface.DOCK) }, shapes, wallpaper, nightMode, icons, gallery)
            else -> PanelPreview(context, s, { style(s) }, shapes, wallpaper, nightMode, icons, gallery)
        }.also { parts.add(it) }
        if (scope != null) {
            addView(panel(scope), LayoutParams(-1, -1))
            return
        }
        val gap = (7 * resources.displayMetrics.density).toInt()
        val grid = listOf(
            listOf(Surface.CONTROL_CENTER, Surface.NOTIFICATION),
            listOf(Surface.LOCK_WIDGET, Surface.FOLDER),
            listOf(Surface.HOME_WIDGET, Surface.DOCK),
        )
        for ((r, surfaces) in grid.withIndex()) {
            val row = LinearLayout(context)
            for ((i, s) in surfaces.withIndex()) {
                val v = panel(s)
                v.contentDescription = "${s.title}: edit"
                v.isClickable = true
                v.setOnClickListener { pick(s) }
                row.addView(v, LayoutParams(0, -1, 1f).apply { if (i < surfaces.lastIndex) marginEnd = gap })
            }
            addView(row, LayoutParams(-1, 0, 1f).apply { if (r < grid.lastIndex) bottomMargin = gap })
        }
    }

    fun refresh() {
        for (p in parts) if (p is PhoneScene) p.refresh() else p.invalidate()
    }
}

/** The lock screen: dimmed wallpaper, glass clock, date, two widgets, a notification card, the shortcuts. */
@SuppressLint("ViewConstructor")
internal class LockPreview(
    context: Context,
    private val style: (Surface) -> GlassStyle,
    wallpaper: () -> Bitmap?,
    private val nightMode: () -> Boolean,
    private val icons: () -> List<PreviewIcon>,
    gallery: Boolean,
) : PhoneScene(context, wallpaper, focus = if (gallery) 890f else 1150f) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }

    override fun drawScene(c: Canvas) {
        val st = style(Surface.LOCK_WIDGET)
        if (st.enabled) c.drawColor(Color.argb((Looks.backdropDim(Surface.LOCK_WIDGET, st) * 255).toInt(), 0, 0, 0))
        ink.color = Color.WHITE
        ink.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        ink.textSize = 50f * map.k
        ink.setShadowLayer(4f * map.k, 0f, 1f * map.k, 0x66000000)
        c.drawText(Now.date(), map.x(Phone.W / 2), map.y(330f), ink)
    }

    init {
        // Clock: glass digits of the time now.
        val glass = GlassText().apply { onReady = { postInvalidate() } }
        val type = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
        }
        put(0f, 360f, Phone.W, 760f) { c ->
            val st = style(Surface.LOCK_CLOCK)
            type.textSize = height * 0.86f
            val text = Now.time(context)
            type.textSize *= minOf(1f, width * 0.9f / type.measureText(text))
            val x = (width - type.measureText(text)) / 2
            val baseline = height * 0.86f
            var drawn = false
            if (st.enabled && glass.isAvailable) {
                glass.tint = st.body(glass.tuneFor(DEVICE_CLOCK_PX, Color.WHITE, 0.6f, st.glow, st.refraction, st.dispersion, st.vibrancy))
                glass.edgeColor = st.edgeRgb
                glass.glowColor = st.glowRgb
                glass.lightX = st.lightX
                glass.lightY = st.lightY
                glass.blurRadius = st.blurPx(20f) * map.k
                glass.setText(text, type)
                drawn = glass.draw(c, this, scene, x, baseline)
            }
            if (!drawn) c.drawText(text, x, baseline, type)
        }
        // Widgets under the clock: battery and today's date.
        dot(Surface.LOCK_WIDGET, 380f, 860f) { "${Now.battery(context)}%" }
        dot(Surface.LOCK_WIDGET, 660f, 860f) { java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_MONTH).toString() }
        // A notification card.
        val lens = Looks.base(Surface.LOCK_CARD, context)
        val skin = GlassSkin()
        val box = RectF()
        val text = Paint(Paint.ANTI_ALIAS_FLAG)
        val cardTop = if (gallery) 1210f else 1880f
        put(48f, cardTop, Phone.W - 48f, cardTop + 260f) { c ->
            if (!c.isHardwareAccelerated) return@put
            val st = style(Surface.LOCK_CARD)
            val night = nightMode()
            val r = 30f * map.dp
            box.set(0f, 0f, width.toFloat(), height.toFloat())
            if (st.enabled) {
                Looks.style(lens, Surface.LOCK_CARD, map.dp, r, night = night, st = st)
                lens.glassTint = Looks.lockCardBody(st, night)
                lens.frostCoat = !st.tinted
                lens.blurRadiusOverride = st.blurPx(14f * Phone.DENSITY) * map.k
                if (!lens.draw(c, this, scene, box)) {
                    skin.drawPanel(c, box, GlassSkin.uniform(r), Looks.lockCardBody(st, night),
                        Looks.specular(Surface.LOCK_CARD) * st.glow, map.dp, st)
                }
            } else {
                text.color = if (night) 0xD91C1C1E.toInt() else 0xD9FFFFFF.toInt()
                c.drawRoundRect(box, r, r, text)
            }
            val app = icons().at(2)
            val side = 120f * map.k
            val left = 44f * map.k
            drawIcon(c, app, RectF(left, (height - side) / 2, left + side, (height + side) / 2), paint)
            text.color = if (night) Color.WHITE else 0xFF141418.toInt()
            text.textSize = 46f * map.k
            text.isFakeBoldText = true
            val tx = left + side + 36f * map.k
            c.drawText(app?.label ?: "", tx, height * 0.43f, text)
            text.isFakeBoldText = false
            text.textSize = 40f * map.k
            text.alpha = 0xB0
            c.drawText(Now.time(context), tx, height * 0.72f, text)
            text.alpha = 0xFF
        }
        // Bottom shortcuts: torch and camera.
        shortcut(110f, Glyphs.FLASHLIGHT)
        shortcut(Phone.W - 110f - 170f, Glyphs.CAMERA)
    }

    private fun dot(surface: Surface, l: Float, t: Float, label: () -> String) {
        val d = 180f
        put(l, t, l + d, t + d) { c ->
            val st = style(surface)
            val r = width / 2f
            if (!st.enabled) {
                ink.color = 0x40FFFFFF
                c.drawCircle(r, r, r, ink)
            }
            ink.color = Color.WHITE
            ink.textSize = r * 0.62f
            ink.isFakeBoldText = true
            ink.clearShadowLayer()
            c.drawText(label(), r, r - (ink.ascent() + ink.descent()) / 2, ink)
            ink.isFakeBoldText = false
        }
    }

    private fun shortcut(l: Float, glyph: String) {
        val lens = Looks.base(Surface.LOCK_SHORTCUT, context)
        val d = 170f
        put(l, 2400f, l + d, 2400f + d) { c ->
            val st = style(Surface.LOCK_SHORTCUT)
            val night = nightMode()
            val r = width / 2f
            if (st.enabled) {
                Looks.style(lens, Surface.LOCK_SHORTCUT, map.dp, r, night = night, st = st)
                lens.blurRadiusOverride = st.blurPx(lens.defaultBlurPx) * map.k
                lens.draw(c, this, scene, null)
            } else {
                ink.color = 0x40000000
                c.drawCircle(r, r, r, ink)
            }
            ink.color = Color.WHITE
            Glyphs.draw(c, glyph, r, r, r * 0.9f, ink)
        }
    }

    private companion object {
        const val DEVICE_CLOCK_PX = 300f
    }
}

/**
 * Glass folder tile on the home screen ([Surface.FOLDER]), with its apps' icons: the launcher's look (Nubia's 16 dp
 * corner unless set, the wallpaper alone behind it).
 */
private fun PhoneScene.folderBody(
    c: Canvas, v: View, lens: dev.nebula.glass.LensGlass, st: GlassStyle, night: Boolean, map: PhoneMap, fill: Paint,
) {
    val r = minOf(16f * map.dp, v.width / 2f)
    if (st.enabled) {
        Looks.style(lens, Surface.FOLDER, map.dp, r, night = night, st = st)
        lens.blurRadiusOverride = st.blurPx(Looks.FOLDER_PREBLUR_PX * map.k)
        lens.draw(c, v, wallpaperOnly, null)
    } else {
        fill.color = if (night) 0xB0303034.toInt() else 0xB0EDEDF0.toInt()
        c.drawRoundRect(0f, 0f, v.width.toFloat(), v.height.toFloat(), r, r, fill)
    }
}

/** The home screen with a large and a small folder ([Surface.FOLDER]) among real apps. */
@SuppressLint("ViewConstructor")
internal class HomePreview(
    context: Context,
    private val style: () -> GlassStyle,
    wallpaper: () -> Bitmap?,
    private val nightMode: () -> Boolean,
    private val icons: () -> List<PreviewIcon>,
    gallery: Boolean,
) : PhoneScene(context, wallpaper, focus = if (gallery) 950f else 1000f) {
    override fun drawScene(c: Canvas) {
        val list = icons()
        for (col in 0 until 4) drawApp(c, map, list.at(col), col, 0, paint)
        drawApp(c, map, list.at(4), 3, 1, paint)
        drawApp(c, map, list.at(5), 3, 2, paint)
        for (col in 0 until 4) drawApp(c, map, list.at(6 + col), col, 3, paint)
        labelPaint.textSize = 38f * map.k
        c.drawText(L("Folders"), map.x(Phone.CELL), map.y(Phone.rowTop(2) + Phone.ICON + 58f), labelPaint)
    }

    init {
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val big = Looks.base(Surface.FOLDER, context)
        // Large folder: 2 x 2 cells, four apps.
        val bl = Phone.CELL / 2 - Phone.ICON / 2
        val bt = Phone.rowTop(1)
        val bs = Phone.CELL + Phone.ICON
        put(bl, bt, bl + bs, bt + bs) { c ->
            folderBody(c, this, big, style(), nightMode(), map, fill)
            val list = icons()
            val side = width * 0.36f
            val gap = width * 0.08f
            for (i in 0 until 4) {
                val x = width / 2f + (if (i % 2 == 0) -side - gap / 2 else gap / 2)
                val y = height / 2f + (if (i < 2) -side - gap / 2 else gap / 2)
                drawIcon(c, list.at(10 + i), RectF(x, y, x + side, y + side), paint)
            }
        }
        // Small folder: one cell, nine apps.
        val small = Looks.base(Surface.FOLDER, context)
        val sl = Phone.CELL * 2 + Phone.CELL / 2 - Phone.ICON / 2
        val st0 = Phone.rowTop(1)
        put(sl, st0, sl + Phone.ICON, st0 + Phone.ICON) { c ->
            folderBody(c, this, small, style(), nightMode(), map, fill)
            val list = icons()
            val side = width * 0.24f
            val gap = width * 0.06f
            val start = (width - 3 * side - 2 * gap) / 2
            for (i in 0 until 9) {
                val x = start + (i % 3) * (side + gap)
                val y = start + (i / 3) * (side + gap)
                drawIcon(c, list.at(i), RectF(x, y, x + side, y + side), paint)
            }
        }
    }
}

/** A single clock widget, with each line fitted to the live container. */
@SuppressLint("ViewConstructor")
internal class WidgetPreview(
    context: Context,
    private val style: () -> GlassStyle,
    wallpaper: () -> Bitmap?,
    private val nightMode: () -> Boolean,
    private val shapes: () -> Shapes,
) : PhoneScene(context, wallpaper, focus = Phone.H / 2f) {
    init {
        val lens = Looks.base(Surface.HOME_WIDGET, context)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        val box = RectF()
        put(0f, Phone.H / 2f - 600f, Phone.W, Phone.H / 2f + 600f) { c ->
            val st = style()
            val night = nightMode()
            val sh = shapes()
            val w = width.toFloat()
            val h = minOf(height, this@WidgetPreview.height).toFloat()
            if (w <= 0f || h <= 0f) return@put
            val side = w * 0.06f + sh.widgetWidth.coerceAtLeast(0) * map.dp / 2f
            val half = minOf(w * 0.39f, h * 0.40f)
            fun edge(dp: Int) = if (dp == Shapes.EDGE_DEFAULT) 0f else
                (dp * map.dp).coerceIn(-h * 0.09f, half * 0.4f)
            box.set(side, height / 2f - half + edge(sh.widgetTop),
                w - side, height / 2f + half - edge(sh.widgetBottom))
            val r = 28f * map.dp
            if (st.enabled) {
                Looks.style(lens, Surface.HOME_WIDGET, map.dp, r, night = night, st = st)
                lens.blurRadiusOverride = st.blurPx(Looks.FOLDER_PREBLUR_PX * map.k)
                lens.draw(c, this, wallpaperOnly, box)
            } else {
                ink.color = if (night) 0xD91C1C1E.toInt() else 0xD9F4F5F7.toInt()
                c.drawRoundRect(box, r, r, ink)
            }
            ink.color = when (if (st.enabled) sh.widgetInk else Shapes.INK_AUTO) {
                Shapes.INK_WHITE, Shapes.INK_LABELS -> Color.WHITE
                Shapes.INK_BLACK -> Color.BLACK
                else -> if (Looks.dark(night)) Color.WHITE else 0xFF1A1B20.toInt()
            }
            fun line(value: String, center: Float, size: Float, bold: Boolean) {
                ink.isFakeBoldText = bold
                ink.textSize = box.height() * size
                ink.textSize *= minOf(1f, box.width() * 0.84f / ink.measureText(value))
                val baseline = box.top + box.height() * center - (ink.ascent() + ink.descent()) / 2f
                c.drawText(value, box.centerX(), baseline, ink)
            }
            line(Now.time(context), 0.40f, 0.39f, true)
            line(Now.date(), 0.73f, 0.13f, false)
        }
    }
}

/** The dock ([Surface.DOCK]) with the live width, height, offsets and corner, under real app icons. */
@SuppressLint("ViewConstructor")
internal class DockPreview(
    context: Context,
    private val style: () -> GlassStyle,
    private val shapes: () -> Shapes,
    wallpaper: () -> Bitmap?,
    private val nightMode: () -> Boolean,
    private val icons: () -> List<PreviewIcon>,
    private val gallery: Boolean,
) : PhoneScene(context, wallpaper, focus = 2050f) {
    override fun drawScene(c: Canvas) {
        val list = icons()
        for (row in (if (gallery) 3 else 2)..4) for (col in 0 until 4) drawApp(c, map, list.at(row * 4 + col), col, row, paint)
    }

    init {
        val lens = Looks.base(Surface.DOCK, context)
        val box = RectF()
        put(0f, 2150f, Phone.W, Phone.H) { c ->
            val st = style()
            val sh = shapes()
            val night = nightMode()
            val k = map.k
            val cy = (DOCK_ICON_CENTRE - 2150f) * k
            val icon = Phone.ICON * k
            val pad = sh.dockPad * map.dp
            // As LauncherDock: full width less 24 dp, hugging the icon row by the pad. The X / Y offsets are not
            // shown: they are relative to Nubia's real icon row, which this mock does not reproduce.
            val dockW = (width - 24f * map.dp) * (sh.dockWidth / 100f)
            box.set((width - dockW) / 2f, cy - icon / 2f - pad, (width + dockW) / 2f, cy + icon / 2f + pad)
            if (st.enabled) {
                val origR = minOf(box.height() / 2f, 30f * map.dp)
                Looks.style(lens, Surface.DOCK, map.dp, origR, night = night, st = st)
                if (st.cornerDp >= 0) lens.cornerRadius = minOf(st.cornerDp * map.dp, minOf(box.width(), box.height()) / 2f)
                lens.blurRadiusOverride = st.blurPx(Looks.FOLDER_PREBLUR_PX * k)
                lens.draw(c, this, wallpaperOnly, box)
            }
            val list = icons()
            for (i in 0 until 4) {
                val cx = Phone.CELL * i + Phone.CELL / 2
                drawIcon(c, list.at(i), RectF(cx * k - icon / 2, cy - icon / 2, cx * k + icon / 2, cy + icon / 2), paint)
            }
        }
    }

    private companion object {
        const val DOCK_ICON_CENTRE = 2440f
    }
}

/** Notification shade, control centre or widget board over the home screen, drawn in one view. */
@SuppressLint("ViewConstructor")
internal class PanelPreview(
    context: Context,
    private val surface: Surface,
    private val style: () -> GlassStyle,
    private val shapes: () -> Shapes,
    private val wallpaper: () -> Bitmap?,
    private val nightMode: () -> Boolean,
    private val icons: () -> List<PreviewIcon>,
    private val gallery: Boolean,
) : View(context) {
    private val skin = GlassSkin()
    private val window = RenderNode("preview window blur")
    private val card = RenderNode("preview card blur")
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val map = PhoneMap()
    private val k get() = map.k

    init { roundOff(this, 20f) }

    override fun onDraw(c: Canvas) {
        if (width == 0 || height == 0 || !c.isHardwareAccelerated) return
        // A 3:4 tile shows about 1621 vertical phone pixels.
        val focus = when (surface) {
            Surface.WIDGET_BOARD -> if (gallery) 830f else 1000f
            Surface.VOLUME -> 1350f
            Surface.KEYBOARD -> Phone.H
            Surface.CONTROL_CENTER -> if (gallery) 810f else 900f
            else -> 900f
        }
        map.fit(width, height, focus)
        val st = style()
        val night = nightMode()
        val board = surface == Surface.WIDGET_BOARD
        val amount = if (st.enabled) st.blur / 100f else 1f
        if (surface == Surface.VOLUME) {
            // The flyout has no window blur: the home screen stays sharp, its panels blur it themselves
            // (Nubia's full panel radius x Blur, the control centre's Dim), as in SystemUiPanels.drawVolumeLens.
            record(window, 0f, 1f, 0f)
            c.drawRenderNode(window)
            record(card, if (st.enabled) Looks.NUBIA_BLUR_PX * amount * k else Looks.NUBIA_BLUR_PX * k, 1f, 0f,
                if (st.enabled) Looks.volumeVeil(st, night) else 0)
            c.save()
            c.translate(0f, map.oy)
            volume(c, st)
            c.restore()
            return
        }
        if (surface == Surface.KEYBOARD) {
            record(window, 0f, 1f, 0f)
            c.drawRenderNode(window)
            val kbBlur = if (st.enabled) KEYBOARD_BLUR_PX * amount * k else 0f
            record(card, kbBlur, if (st.enabled && amount > 0f) Looks.panelSaturation(st) else 1f, 0f)
            c.save()
            c.translate(0f, map.oy)
            keyboard(c, st)
            c.restore()
            return
        }
        val windowPx = when {
            board -> if (st.enabled) BOARD_BLUR_PX * amount else BOARD_BLUR_PX
            st.enabled -> Looks.NUBIA_BLUR_PX * Looks.PANEL_BLUR_SCALE * amount
            else -> Looks.NUBIA_BLUR_PX
        }
        val dim = when {
            !st.enabled -> 0f
            board -> Looks.backdropDim(surface, st, night)
            else -> Looks.panelDim(surface, st)
        }
        record(window, windowPx * k, 1f, dim)
        c.drawRenderNode(window)
        if (!board) {
            // Cards and tiles show the background's own blur and dim, unless set apart on the part's page (as on the phone).
            val sh = shapes()
            record(card, windowPx * k * (if (st.enabled) sh.cardBlurFactor(surface) else 1f),
                if (amount > 0f) Looks.panelSaturation(st) else 1f, (dim * sh.cardDimFactor(surface)).coerceIn(0f, 1f))
            if (!st.enabled) c.drawColor(if (night) 0xB0101012.toInt() else 0x8AD8D8DC.toInt())
        }
        c.save()
        c.translate(0f, map.oy)
        when (surface) {
            Surface.CONTROL_CENTER -> controlCentre(c, st)
            Surface.NOTIFICATION -> shade(c, st)
            Surface.SYSTEM_APPS -> if (gallery) settings(c, st) else board(c, st)
            else -> board(c, st)
        }
        c.restore()
    }

    /** The home screen behind the panel (wallpaper and apps), blurred and dimmed like the panel's window. */
    private fun record(node: RenderNode, radiusPx: Float, saturation: Float, dim: Float, veil: Int = 0) {
        node.setPosition(0, 0, width, height)
        val colour = RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(saturation) }))
        node.setRenderEffect(if (radiusPx >= 0.5f)
            RenderEffect.createChainEffect(colour, RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP))
        else colour)
        val c = node.beginRecording()
        try {
            drawWallpaper(c, map, wallpaper(), fill)
            // Keep the small gallery cards and the volume flyout free of background app icons.
            if (surface != Surface.VOLUME && !gallery) {
                val list = icons()
                for (row in 0..4) for (col in 0 until 4) drawApp(c, map, list.at(row * 4 + col), col, row, fill, label = false)
            }
            c.drawColor(Color.argb((dim * 255).toInt(), 0, 0, 0))
            if (veil != 0) c.drawColor(veil)
        } finally {
            node.endRecording()
        }
    }

    private fun header(c: Canvas, st: GlassStyle) {
        text(c, st, Now.time(context), 110f, 250f, 150f, bold = false, forceWhite = true)
        text(c, st, Now.date(), 112f, 345f, 52f, forceWhite = true)
    }

    private fun controlCentre(c: Canvas, st: GlassStyle) {
        header(c, st)
        // Player.
        glass(c, st, RectF(97f, 420f, 552f, 810f), 64f)
        art(c, 130f, 452f, 140f)
        for ((i, g) in listOf(Glyphs.PREV, Glyphs.PLAY, Glyphs.NEXT).withIndex()) glyph(c, st, g, 176f + i * 148f, 740f, 70f)
        // Brightness and volume.
        for ((i, x) in floatArrayOf(664f, 948f).withIndex()) {
            val track = RectF(x, 420f, x + 171, 810f)
            glass(c, st, track, 86f)
            val r = tileRadius(st, track, 86f) * k
            path.reset()
            path.addRoundRect(x * k, 420 * k, (x + 171) * k, 810 * k, r, r, Path.Direction.CW)
            c.save()
            c.clipPath(path)
            fill.color = Color.WHITE
            c.drawRect(x * k, (if (i == 0) 630 else 730) * k, (x + 171) * k, 810 * k, fill)
            c.restore()
            fill.color = if (i == 0) NUBIA_BLUE else 0xFF3A3A3E.toInt()
            Glyphs.draw(c, if (i == 0) Glyphs.SUN else Glyphs.VOLUME, (x + 85) * k, 720 * k, 70 * k, fill)
        }
        // Wide tiles.
        val wide = listOf(Triple(Glyphs.WIFI, "WLAN", true), Triple(Glyphs.BLUETOOTH, L("Bluetooth"), true))
        for ((i, t) in wide.withIndex()) {
            val x = if (i == 0) 97f else 664f
            glass(c, st, RectF(x, 860f, x + 455, 1030f), 85f, t.third)
            glyph(c, st, t.first, x + 82, 945f, 72f, t.third)
            text(c, st, t.second, x + 150, 965f, 54f, on = t.third, maxWidth = 270f)
        }
        // Round buttons with labels.
        val round = listOf(Glyphs.AIRPLANE to false, Glyphs.MOON to false, Glyphs.FLASHLIGHT to false, Glyphs.LOCATION to true,
            Glyphs.ROTATE to false, Glyphs.WIFI to false, Glyphs.BLUETOOTH to false, Glyphs.SUN to false)
        for ((i, b) in round.withIndex()) {
            val x = 97f + (i % 4) * 284
            val y = 1090f + (i / 4) * 290
            glass(c, st, RectF(x, y, x + 171, y + 171), 85.5f, b.second)
            glyph(c, st, b.first, x + 85.5f, y + 85.5f, 70f, b.second)
        }
    }

    /** The volume flyout as Nubia lays it out: music button on the left, slider panel and ringer button on the right. */
    private fun volume(c: Canvas, st: GlassStyle) {
        glass(c, st, RectF(60f, 840f, 208f, 988f), 74f)
        accent(c, Glyphs.NOTE, 134f, 914f, 64f)
        glass(c, st, RectF(968f, 848f, 1160f, 1640f), 96f)
        val bar = RectF(1016f * k, 900f * k, 1112f * k, 1440f * k)
        val level = RectF(bar.left, 1200f * k, bar.right, bar.bottom)
        val radii = GlassSkin.uniform(bar.width() / 2f)
        if (st.enabled) {
            val spec = Looks.specular(Surface.CONTROL_CENTER) * st.glow
            skin.drawPanel(c, bar, radii, if (Looks.dark(nightMode())) Looks.VOLUME_GROOVE_NIGHT else Looks.VOLUME_GROOVE_DAY,
                0.5f * spec, map.dp, st)
            skin.drawPanel(c, level, radii, NUBIA_BLUE and 0x00FFFFFF or (Looks.VOLUME_FILL_ALPHA shl 24), spec, map.dp, st)
        } else {
            fill.color = 0x40000000
            c.drawRoundRect(bar, radii[0], radii[0], fill)
            fill.color = NUBIA_BLUE
            c.drawRoundRect(level, radii[0], radii[0], fill)
        }
        accent(c, Glyphs.VOLUME, 1064f, 1540f, 70f)
        glass(c, st, RectF(968f, 1660f, 1160f, 1852f), 96f)
        accent(c, Glyphs.BELL, 1064f, 1756f, 70f)
    }

    /** iOS 26 / Gboard Liquid Glass keyboard preview at the bottom of the screen. */
    private fun keyboard(c: Canvas, st: GlassStyle) {
        val night = nightMode()
        val sheet = RectF(0f, 1760f * k, Phone.W * k, Phone.H * k)
        val topR = (if (st.cornerDp >= 0) st.cornerDp * Phone.DENSITY else 28f * Phone.DENSITY) * k
        val radii = floatArrayOf(topR, topR, topR, topR, 0f, 0f, 0f, 0f)
        if (st.enabled) {
            path.reset()
            path.addRoundRect(sheet, radii, Path.Direction.CW)
            c.save()
            c.clipPath(path)
            c.translate(0f, -map.oy)
            c.drawRenderNode(card)
            c.restore()
            skin.drawPanel(c, sheet, radii, Looks.body(Surface.KEYBOARD, st, night), Looks.specular(Surface.KEYBOARD) * st.glow, map.dp, st)
        } else {
            fill.color = if (night) 0xFF1F2124.toInt() else 0xFFEFF3FA.toInt()
            c.drawRect(sheet, fill)
        }

        val keyBg = when {
            !st.enabled -> if (night) 0xFF3A3C40.toInt() else 0xFFFFFFFF.toInt()
            Looks.dark(night) -> 0x44FFFFFF
            else -> 0xAEFFFFFF.toInt()
        }
        val modBg = when {
            !st.enabled -> if (night) 0xFF2D3036.toInt() else 0xFFD4E2F7.toInt()
            Looks.dark(night) -> 0x24FFFFFF
            else -> 0x24000000
        }
        val keyInk = if (night) Color.WHITE else 0xFF1C1C1E.toInt()
        val keyR = 22f * k
        val rows = listOf("QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM")
        val rowTops = floatArrayOf(1900f, 2060f, 2220f)
        val keyH = 128f
        val gap = 16f

        fun drawKey(l: Float, t: Float, r: Float, b: Float, bg: Int, ch: String, pill: Boolean = false) {
            val kr = RectF(l * k, t * k, r * k, b * k)
            val rad = if (pill) kr.height() / 2f else keyR
            fill.color = bg
            c.drawRoundRect(kr, rad, rad, fill)
            label.color = keyInk
            label.alpha = 0xFF
            label.textSize = (if (ch.length > 1) 40f else 54f) * k
            label.isFakeBoldText = false
            label.textAlign = Paint.Align.CENTER
            c.drawText(ch, kr.centerX(), kr.centerY() + label.textSize * 0.35f, label)
        }

        val cellW = (Phone.W - 44f - gap * 9f) / 10f
        for (i in rows[0].indices) {
            val x = 22f + i * (cellW + gap)
            drawKey(x, rowTops[0], x + cellW, rowTops[0] + keyH, keyBg, rows[0][i].toString())
        }
        val row2Start = 22f + (cellW + gap) * 0.5f
        for (i in rows[1].indices) {
            val x = row2Start + i * (cellW + gap)
            drawKey(x, rowTops[1], x + cellW, rowTops[1] + keyH, keyBg, rows[1][i].toString())
        }
        drawKey(22f, rowTops[2], 22f + cellW * 1.45f, rowTops[2] + keyH, modBg, "⇧", pill = true)
        val row3Start = 22f + cellW * 1.45f + gap * 1.4f
        for (i in rows[2].indices) {
            val x = row3Start + i * (cellW + gap)
            drawKey(x, rowTops[2], x + cellW, rowTops[2] + keyH, keyBg, rows[2][i].toString())
        }
        drawKey(Phone.W - 22f - cellW * 1.45f, rowTops[2], Phone.W - 22f, rowTops[2] + keyH, modBg, "⌫", pill = true)

        val bTop = 2380f
        drawKey(22f, bTop, 210f, bTop + keyH, modBg, "?123", pill = true)
        drawKey(230f, bTop, 940f, bTop + keyH, keyBg, "Gboard")
        val actionBg = if (st.enabled) ((NUBIA_BLUE and 0x00FFFFFF) or 0xCC000000.toInt()) else NUBIA_BLUE
        drawKey(960f, bTop, Phone.W - 22f, bTop + keyH, actionBg, "↵", pill = true)
    }

    /** Nubia's flyout glyphs are tinted in its accent blue, on light and dark glass alike. */
    private fun accent(c: Canvas, data: String, x: Float, y: Float, size: Float) {
        fill.color = NUBIA_BLUE
        Glyphs.draw(c, data, x * k, y * k, size * k, fill)
    }

    private fun shade(c: Canvas, st: GlassStyle) {
        header(c, st)
        glass(c, st, RectF(52f, 420f, 1164f, 720f), 40f)
        art(c, 92f, 460f, 150f)
        for ((i, g) in listOf(Glyphs.PREV, Glyphs.PLAY, Glyphs.NEXT).withIndex()) glyph(c, st, g, 420f + i * 210f, 640f, 72f)
        val list = icons()
        for (i in 0 until 3) {
            val top = 760f + i * 220f
            glass(c, st, RectF(52f, top, 1164f, top + 190), 40f)
            val app = list.at(i)
            drawIcon(c, app, RectF(92 * k, (top + 35) * k, 212 * k, (top + 155) * k), fill)
            text(c, st, app?.label ?: "", 250f, top + 82, 50f, maxWidth = 860f)
            text(c, st, Now.time(context), 250f, top + 145, 42f, bold = false, alpha = 0xB0)
        }
    }

    private fun settings(c: Canvas, st: GlassStyle) {
        text(c, st, L("Settings"), 110f, 464f, 128f, maxWidth = 980f)
        val rows = listOf(Glyphs.WIFI to "WLAN", Glyphs.BLUETOOTH to L("Bluetooth"), Glyphs.BELL to L("Notification bar"))
        for ((i, row) in rows.withIndex()) {
            val y = 700f + i * 300f
            glass(c, st, RectF(88f, y - 124f, 1128f, y + 124f), 78f)
            glyph(c, st, row.first, 228f, y, 104f)
            text(c, st, row.second, 346f, y + 30f, 84f, maxWidth = 710f)
        }
    }

    private fun board(c: Canvas, st: GlassStyle) {
        if (gallery && surface == Surface.WIDGET_BOARD) {
            fun tile(y: Float, value: String, caption: String) {
                glass(c, st, RectF(116f, y - 292f, 1100f, y + 292f), 72f)
                text(c, st, value, 608f, y + 28f, 204f, centre = true)
                text(c, st, caption, 608f, y + 176f, 86f, centre = true, bold = false, maxWidth = 860f)
            }
            tile(494f, "${Now.battery(context)}%", L("Battery"))
            val now = java.util.Date()
            tile(1166f, android.text.format.DateFormat.format("d", now).toString(),
                Now.date())
            return
        }
        val list = icons()
        glass(c, st, RectF(52f, 300f, 1164f, 620f), 52f)
        for (i in 0 until 4) {
            val cx = 52f + (1112f / 4) * (i + 0.5f)
            drawIcon(c, list.at(i), RectF((cx - 70) * k, 350 * k, (cx + 70) * k, 490 * k), fill)
            text(c, st, (list.at(i)?.label ?: "").take(6), cx, 570f, 40f, centre = true, bold = false)
        }
        glass(c, st, RectF(52f, 660f, 588f, 1000f), 52f)
        glass(c, st, RectF(628f, 660f, 1164f, 1000f), 52f)
        text(c, st, "${Now.battery(context)}%", 100f, 830f, 110f)
        text(c, st, L("Battery"), 100f, 930f, 50f, bold = false)
        text(c, st, java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_MONTH).toString(), 676f, 830f, 110f)
        text(c, st, Now.date().take(12), 676f, 930f, 50f, bold = false)
        glass(c, st, RectF(52f, 1040f, 1164f, 1380f), 52f)
        for (i in 0 until 2) {
            val top = 1080f + i * 140f
            drawIcon(c, list.at(4 + i), RectF(100 * k, top * k, 210 * k, (top + 110) * k), fill)
            text(c, st, list.at(4 + i)?.label ?: "", 250f, top + 72, 48f)
        }
    }

    private fun tileRadius(st: GlassStyle, box: RectF, default: Float): Float =
        if ((surface != Surface.CONTROL_CENTER && surface != Surface.NOTIFICATION) || st.cornerDp < 0) default
        else GlassSkin.tileCorner(st.cornerDp * Phone.DENSITY, box.width(), box.height())

    private fun glass(c: Canvas, st: GlassStyle, box: RectF, design: Float, on: Boolean = false) {
        val radius = tileRadius(st, box, design)
        val r = RectF(box.left * k, box.top * k, box.right * k, box.bottom * k)
        val night = nightMode()
        if (!st.enabled) {
            fill.color = when {
                on -> NUBIA_BLUE
                night -> 0xD91C1C1E.toInt()
                else -> 0xD9FFFFFF.toInt()
            }
            c.drawRoundRect(r, radius * k, radius * k, fill)
            return
        }
        val radii = GlassSkin.uniform(radius * k)
        // The volume flyout shares the control centre's material.
        val surface = if (surface == Surface.VOLUME) Surface.CONTROL_CENTER else surface
        val strength = Looks.specular(surface) * st.glow
        if (surface == Surface.WIDGET_BOARD) {
            skin.draw(c, r, radii, Looks.body(surface, st, night), strength, map.dp, st)
            return
        }
        path.reset()
        path.addRoundRect(r, radius * k, radius * k, Path.Direction.CW)
        c.save()
        c.clipPath(path)
        c.translate(0f, -map.oy)
        c.drawRenderNode(card)
        c.restore()
        skin.drawPanel(c, r, radii, Looks.panelBody(surface, st, night, if (on) NUBIA_BLUE else null), strength, map.dp, st)
    }

    private fun ink(st: GlassStyle, on: Boolean): Int {
        val whiteText = on || nightMode() || (st.enabled && surface != Surface.WIDGET_BOARD)
        return if (whiteText) Color.WHITE else 0xFF202024.toInt()
    }

    private fun text(c: Canvas, st: GlassStyle, s: String, x: Float, y: Float, size: Float, on: Boolean = false,
                     bold: Boolean = true, forceWhite: Boolean = false, centre: Boolean = false, alpha: Int = 0xFF, maxWidth: Float? = null) {
        label.color = if (forceWhite) Color.WHITE else ink(st, on)
        label.alpha = alpha
        label.textSize = size * k
        label.isFakeBoldText = bold
        label.textAlign = if (centre) Paint.Align.CENTER else Paint.Align.LEFT
        if (maxWidth != null && s.isNotEmpty()) label.textSize *= minOf(1f, maxWidth * k / label.measureText(s))
        c.drawText(s, x * k, y * k, label)
    }

    private fun glyph(c: Canvas, st: GlassStyle, data: String, x: Float, y: Float, size: Float, on: Boolean = false) {
        fill.color = ink(st, on)
        Glyphs.draw(c, data, x * k, y * k, size * k, fill)
    }

    /** No music playing: Nubia's grey album square with a note. */
    private fun art(c: Canvas, x: Float, y: Float, side: Float) {
        fill.color = 0xFFDADADF.toInt()
        c.drawRoundRect(x * k, y * k, (x + side) * k, (y + side) * k, 18 * k, 18 * k, fill)
        fill.color = 0xFF55555A.toInt()
        Glyphs.draw(c, Glyphs.NOTE, (x + side / 2) * k, (y + side / 2) * k, side * 0.55f * k, fill)
    }

    private companion object {
        const val BOARD_BLUR_PX = 100f
        const val KEYBOARD_BLUR_PX = 160f
        val NUBIA_BLUE = 0xFF008CE6.toInt()
    }
}
