package dev.nebula.glass.hook

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlassSkin
import dev.nebula.glass.GlassStyle
import dev.nebula.glass.Shapes
import dev.nebula.glass.ui.L
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Folder tiles and widget containers edited on the home screen itself, like [DockEditor]: tap a folder or a widget,
 * and its real glass gets an outline with handles. The values are shared by all folders / all widgets (the same
 * [Shapes] fields as the app's sliders), so every tile of that kind follows live ([GlassSettings.updateLocal]).
 *  - Folders: left / right change the width, top / bottom the height (both centred, linked), the arc handle the corner.
 *  - Widgets: left / right change the width (centred); top and bottom each move only their own edge; the arc handle
 *    sets the corner.
 * Done saves through the settings app's provider, Cancel puts the old shapes back, Reset returns the selected kind to
 * Nubia's. The bar is drawn in the app-wide Glass look ([GlassSettings.shared]).
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
internal class ShapeEditor private constructor(
    private val activity: Activity,
    private val onClosed: () -> Unit,
) : View(activity) {
    enum class Kind { FOLDER, WIDGET }

    /**
     * One folder tile or widget container on screen: its glass [rect] (screen px), its host's screen origin and width,
     * the bottom of the area above its name / title band (host px), and the corner it is drawn with now (px).
     */
    class Item(val kind: Kind, val rect: RectF, val hostLeft: Float, val hostTop: Float, val hostWidth: Float,
               val areaBottom: Float, val radius: Float)

    private val dp = resources.displayMetrics.density
    private val original: Shapes = GlassSettings.config.shapes
    private var draft: Shapes = original

    private val bar = RectF()
    private val cancelBox = RectF()
    private val resetBox = RectF()
    private val doneBox = RectF()
    private var topInset = 0
    private val at = IntArray(2)

    /** The selected item (re-found on every draw: tiles move and resize as the values change). */
    private var kind: Kind? = null
    private var selX = 0f
    private var selY = 0f
    private var sel: Item? = null
    private val local = RectF()

    private val skin = GlassSkin()
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        pathEffect = DashPathEffect(floatArrayOf(8f * resources.displayMetrics.density, 6f * resources.displayMetrics.density), 0f)
        setShadowLayer(3f, 0f, 1f, 0x66000000)
    }
    private val faint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0x99FFFFFF.toInt() }
    private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; setShadowLayer(6f, 0f, 1f, 0x55000000) }
    private val handleRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFF0A84FF.toInt() }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; color = Color.WHITE }
    private val scrim = Paint().apply { color = 0x33000000 }

    private var mode = NONE
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private var start: Shapes = original
    private var startItem: Item? = null

    init {
        contentDescription = L("Folder and widget shapes")
        isClickable = true
        isFocusable = true
        outline.strokeWidth = 1.6f * dp
        faint.strokeWidth = 1f * dp
        handleRing.strokeWidth = 2f * dp
        // Software layer: the outline and handles use shadow layers.
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        topInset = insets.getInsets(WindowInsets.Type.systemBars()).top
        place()
        return insets
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = place()

    private fun place() {
        val w = width.toFloat()
        if (w <= 0f) return
        val m = 12 * dp
        bar.set(m, topInset + m, w - m, topInset + m + BAR_DP * dp)
        cancelBox.set(bar.left, bar.top, bar.left + 88 * dp, bar.bottom)
        doneBox.set(bar.right - 88 * dp, bar.top, bar.right, bar.bottom)
        resetBox.set(bar.centerX() - 56 * dp, bar.top, bar.centerX() + 56 * dp, bar.bottom)
    }

    // ---- Items ----

    private fun items(): List<Item> =
        (LauncherFolders.instance?.items().orEmpty()) + (LauncherWidgets.instance?.items().orEmpty())

    /** The selected kind's item nearest the last selection point, in this view's coordinates in [local]. */
    private fun selected(): Item? {
        val k = kind ?: return null
        val it = items().filter { it.kind == k }.minByOrNull { (it.rect.centerX() - selX).let { d -> d * d } + (it.rect.centerY() - selY).let { d -> d * d } }
            ?: return null
        selX = it.rect.centerX(); selY = it.rect.centerY()
        getLocationOnScreen(at)
        local.set(it.rect); local.offset(-at[0].toFloat(), -at[1].toFloat())
        return it
    }

    // ---- Drawing ----

    override fun onDraw(c: Canvas) {
        c.drawPaint(scrim)
        val night = GlassSettings.isNight(context)
        val st = GlassSettings.shared(night)
        skin.drawPanel(c, bar, GlassSkin.uniform(bar.height() / 2f), st.body(if (night) 0xCC1C1C1E.toInt() else 0xD9F2F2F7.toInt()),
            0.9f * st.glow, dp, st)
        val ink = if (night) Color.WHITE else 0xFF1C1C1E.toInt()
        text.clearShadowLayer()
        text.textSize = 15 * dp
        text.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        text.color = ink
        c.drawText(L("Cancel"), cancelBox.centerX(), baseline(cancelBox), text)
        text.alpha = if (kind == null) 0x60 else 0xFF
        c.drawText(L("Reset"), resetBox.centerX(), baseline(resetBox), text)
        text.alpha = 0xFF
        text.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        text.color = 0xFF0A84FF.toInt()
        c.drawText(L("Done"), doneBox.centerX(), baseline(doneBox), text)

        text.color = Color.WHITE
        text.setShadowLayer(4f, 0f, 1f, 0x88000000.toInt())
        text.textSize = 13 * dp
        val all = items()
        if (all.isEmpty()) {
            c.drawText(L("Turn on folder or widget glass to edit them"), width / 2f, height / 2f, text)
            return
        }
        // Everything editable gets a faint outline, so it is clear what can be tapped.
        getLocationOnScreen(at)
        for (it in all) {
            local.set(it.rect); local.offset(-at[0].toFloat(), -at[1].toFloat())
            c.drawRoundRect(local, it.radius, it.radius, faint)
        }
        val s = selected()
        sel = s
        if (s == null) {
            c.drawText(L("Tap a folder or a widget"), width / 2f, bar.bottom + 28 * dp, text)
            return
        }
        val r = s.radius.coerceAtMost(minOf(local.width(), local.height()) / 2f)
        c.drawRoundRect(local, r, r, outline)
        for ((i, h) in handles(local, r).withIndex()) {
            val size = if (i == CORNER_HANDLE) HANDLE_DP * 0.75f * dp else HANDLE_DP * dp
            c.drawCircle(h.first, h.second, size, handle)
            c.drawCircle(h.first, h.second, size, handleRing)
        }
        val label = if (s.kind == Kind.FOLDER)
            "${L("All folders")}  ·  ${L("Width")} ${trimLabel(draft.folderWidth)}  ·  ${L("Height")} ${trimLabel(draft.folderHeight)}  ·  " +
                "${L("Corner")} ${cornerLabel(draft.folderCorner)}"
        else
            "${L("All widgets")}  ·  ${L("Width")} ${trimLabel(draft.widgetWidth)}  ·  ${L("Top")} ${edgeLabel(draft.widgetTop)}  ·  " +
                "${L("Bottom")} ${edgeLabel(draft.widgetBottom)}  ·  ${L("Corner")} ${cornerLabel(draft.widgetCorner)}"
        val y = if (local.top - 20 * dp > bar.bottom + 40 * dp) local.top - 20 * dp else local.bottom + 32 * dp
        c.drawText(label, width / 2f, y, text)
        c.drawText(L("Drag the handles: edges, width, corner"), width / 2f, bar.bottom + 28 * dp, text)
    }

    private fun trimLabel(v: Int) = if (v < 0) L("Nubia's") else "−$v dp"
    private fun edgeLabel(v: Int) = if (v == Shapes.EDGE_DEFAULT) L("Nubia's") else "$v dp"
    private fun cornerLabel(v: Int) = when {
        v < 0 -> L("Nubia's")
        v >= Shapes.PILL -> L("Pill")
        else -> "$v dp"
    }

    /** Left, right, top, bottom, then the corner handle on the top-right arc. */
    private fun handles(r: RectF, radius: Float): List<Pair<Float, Float>> {
        val k = radius * ARC_45
        return listOf(
            r.left to r.centerY(), r.right to r.centerY(),
            r.centerX() to r.top, r.centerX() to r.bottom,
            (r.right - k) to (r.top + k),
        )
    }

    private fun baseline(r: RectF) = r.centerY() - (text.descent() + text.ascent()) / 2

    // ---- Touch ----

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x = e.x
        val y = e.y
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mode = NONE
                moved = false
                downX = x; downY = y; start = draft
                if (bar.contains(x, y)) return true
                val s = selected()
                if (s != null) {
                    val r = s.radius.coerceAtMost(minOf(local.width(), local.height()) / 2f)
                    val grab = GRAB_DP * dp
                    val best = handles(local, r).withIndex()
                        .filter { abs(it.value.first - x) <= grab && abs(it.value.second - y) <= grab }
                        .minByOrNull { (it.value.first - x) * (it.value.first - x) + (it.value.second - y) * (it.value.second - y) }
                    mode = when (best?.index) {
                        0 -> LEFT; 1 -> RIGHT; 2 -> TOP; 3 -> BOTTOM; CORNER_HANDLE -> CORNER
                        else -> NONE
                    }
                    startItem = s
                }
                if (mode != NONE) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(x - downX) > 8 * dp || abs(y - downY) > 8 * dp) moved = true
                if (mode != NONE) drag(x - downX, y - downY)
            }
            MotionEvent.ACTION_UP -> {
                if (mode != NONE) { mode = NONE; return true }
                when {
                    cancelBox.contains(x, y) -> finish(save = false)
                    doneBox.contains(x, y) -> finish(save = true)
                    resetBox.contains(x, y) -> reset()
                    !moved -> pick(x, y)
                }
            }
            MotionEvent.ACTION_CANCEL -> mode = NONE
        }
        return true
    }

    /** Selects the folder or widget under the tap (the smallest one, if they overlap); a tap elsewhere deselects. */
    private fun pick(x: Float, y: Float) {
        getLocationOnScreen(at)
        val sx = x + at[0]; val sy = y + at[1]
        val hit = items().filter { it.rect.contains(sx, sy) }.minByOrNull { it.rect.width() * it.rect.height() }
        kind = hit?.kind
        if (hit != null) {
            selX = hit.rect.centerX(); selY = hit.rect.centerY()
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        invalidate()
    }

    private fun reset() {
        when (kind) {
            Kind.FOLDER -> set(draft.copy(folderWidth = GlassStyle.ORIGINAL, folderHeight = GlassStyle.ORIGINAL, folderCorner = GlassStyle.ORIGINAL))
            Kind.WIDGET -> set(draft.copy(widgetWidth = GlassStyle.ORIGINAL, widgetTop = Shapes.EDGE_DEFAULT, widgetBottom = Shapes.EDGE_DEFAULT,
                widgetCorner = GlassStyle.ORIGINAL))
            null -> {}
        }
    }

    /**
     * Widths and the folder height are trims off the host (centred), so an edge moved out by d px takes 2d off the
     * trim. A widget's top / bottom space is that edge's distance inside the host's top / above its title band.
     */
    private fun drag(dx: Float, dy: Float) {
        val it = startItem ?: return
        val s = start
        val folder = it.kind == Kind.FOLDER
        val next = when (mode) {
            LEFT, RIGHT -> {
                val grow = if (mode == RIGHT) dx else -dx
                val trim = ((it.hostWidth - it.rect.width() - 2 * grow) / dp).roundToInt().coerceIn(0, Shapes.MAX_TRIM)
                if (folder) s.copy(folderWidth = trim) else s.copy(widgetWidth = trim)
            }
            TOP, BOTTOM -> if (folder) {
                val grow = if (mode == BOTTOM) dy else -dy
                s.copy(folderHeight = ((it.areaBottom - it.rect.height() - 2 * grow) / dp).roundToInt().coerceIn(0, Shapes.MAX_TRIM))
            } else if (mode == TOP) {
                val top = ((it.rect.top - it.hostTop + dy) / dp).roundToInt().coerceIn(Shapes.MIN_EDGE, Shapes.MAX_EDGE)
                s.copy(widgetTop = top)
            } else {
                val bottom = ((it.areaBottom - (it.rect.bottom - it.hostTop) - dy) / dp).roundToInt().coerceIn(Shapes.MIN_EDGE, Shapes.MAX_EDGE)
                s.copy(widgetBottom = bottom)
            }
            CORNER -> {
                val maxDp = minOf(it.rect.width(), it.rect.height()) / 2f / dp
                val inward = (-dx + dy) / 2f
                val r = it.radius / dp + inward / dp / ARC_45
                val corner = if (r >= maxDp - 0.5f) Shapes.PILL else r.roundToInt().coerceIn(0, minOf(Shapes.MAX_CORNER.toFloat(), maxDp).toInt())
                if (folder) s.copy(folderCorner = corner) else s.copy(widgetCorner = corner)
            }
            else -> return
        }
        set(next)
    }

    private fun set(next: Shapes) {
        if (next == draft) return
        draft = next
        apply()
        // The tiles redraw on their next frame (widgets after a layout pass); the outline follows them then.
        post { invalidate() }
        postDelayed({ invalidate() }, 48)
        invalidate()
    }

    private fun apply() {
        GlassSettings.updateLocal(GlassSettings.config.copy(shapes = GlassSettings.config.shapes.copy(
            folderCorner = draft.folderCorner, folderWidth = draft.folderWidth, folderHeight = draft.folderHeight,
            widgetWidth = draft.widgetWidth, widgetTop = draft.widgetTop, widgetBottom = draft.widgetBottom, widgetCorner = draft.widgetCorner,
        )))
    }

    private fun finish(save: Boolean) {
        if (save && draft != original) {
            apply()
            val values = Bundle().apply { putString(Shapes.KEY_SHAPES, draft.toJson().toString()) }
            val resolver = activity.applicationContext.contentResolver
            io.execute {
                try {
                    resolver.call(Uri.parse("content://${GlassSettings.LAYOUT_AUTHORITY}"), Shapes.CALL_SAVE_SHAPES, null, values)
                } catch (t: Throwable) { Log.e(TAG, "saving shapes", t) }
            }
        } else if (!save) {
            draft = original
            apply()
        }
        animate().alpha(0f).setDuration(160).setInterpolator(DecelerateInterpolator()).withEndAction {
            (parent as? ViewGroup)?.removeView(this)
            onClosed()
        }.start()
    }

    companion object {
        private const val TAG = "NebulaGlass"
        private const val BAR_DP = 48
        private const val HANDLE_DP = 9
        private const val GRAB_DP = 32
        private const val NONE = 0
        private const val CORNER = 1
        private const val LEFT = 2
        private const val RIGHT = 3
        private const val TOP = 4
        private const val BOTTOM = 5
        private const val CORNER_HANDLE = 4
        /** 1 - cos 45 deg: how far in from the corner, on each axis, the arc's midpoint sits per unit of radius. */
        private const val ARC_45 = 0.29289f
        private val io = Executors.newSingleThreadExecutor()

        fun open(a: Activity, onClosed: () -> Unit): ShapeEditor {
            val root = a.window.decorView as ViewGroup
            val e = ShapeEditor(a, onClosed)
            root.addView(e, ViewGroup.LayoutParams(-1, -1))
            e.alpha = 0f
            e.animate().alpha(1f).setDuration(200).setInterpolator(DecelerateInterpolator()).start()
            e.requestApplyInsets()
            Log.i(TAG, "shape editor opened")
            return e
        }

        /** Edit-mode bar button: Nubia's translucent disc with a rounded tile and a corner handle. */
        fun menuIcon(ctx: Context, color: Int): Drawable {
            val dp = ctx.resources.displayMetrics.density
            return object : Drawable() {
                private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = (color and 0xFFFFFF) or 0x38000000 }
                private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.STROKE; strokeWidth = 1.8f * dp }
                private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
                override fun draw(c: Canvas) {
                    val b = bounds
                    val r = minOf(b.width(), b.height()) / 2f
                    val cx = b.exactCenterX(); val cy = b.exactCenterY()
                    c.drawCircle(cx, cy, r, disc)
                    val s = r * 0.5f
                    c.drawRoundRect(cx - s, cy - s, cx + s, cy + s, s * 0.45f, s * 0.45f, p)
                    c.drawCircle(cx + s - s * 0.45f * ARC_45, cy - s + s * 0.45f * ARC_45, r * 0.13f, dot)
                }
                override fun setAlpha(alpha: Int) { disc.alpha = alpha * 0x38 / 255; p.alpha = alpha; dot.alpha = alpha }
                override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf; disc.colorFilter = cf; dot.colorFilter = cf }
                @Deprecated("Deprecated in Java")
                override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
            }
        }
    }
}
