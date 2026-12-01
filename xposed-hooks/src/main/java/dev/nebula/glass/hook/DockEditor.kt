package dev.nebula.glass.hook

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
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
import dev.nebula.glass.Shapes
import dev.nebula.glass.ui.L
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The dock panel edited on the home screen itself, like [IconEditor]: the real panel gets an outline with handles.
 * The panel itself does not move freely. The top and bottom handles each move only their own edge (the other edge
 * stays put); the left and right handles are linked and change the width symmetrically; the corner handle on the
 * top-right arc sets the corner radius. Every change redraws the real panel ([GlassSettings.updateLocal]); Done
 * saves through the settings app's provider, Cancel puts the old shape back, Reset returns to the auto-fitted panel.
 * The bar is drawn in the app-wide Glass look ([GlassSettings.shared]).
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
internal class DockEditor private constructor(
    private val activity: Activity,
    private val onClosed: () -> Unit,
) : View(activity) {
    private val dp = resources.displayMetrics.density
    private val original: Shapes = GlassSettings.config.shapes
    private var draft: Shapes = original

    private val panel = RectF()
    private val bar = RectF()
    private val cancelBox = RectF()
    private val resetBox = RectF()
    private val doneBox = RectF()
    private var topInset = 0

    private val skin = GlassSkin()
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        pathEffect = DashPathEffect(floatArrayOf(8f * resources.displayMetrics.density, 6f * resources.displayMetrics.density), 0f)
        setShadowLayer(3f, 0f, 1f, 0x66000000)
    }
    private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; setShadowLayer(6f, 0f, 1f, 0x55000000) }
    private val handleRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0xFF0A84FF.toInt() }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; color = Color.WHITE; setShadowLayer(4f, 0f, 1f, 0x88000000.toInt()) }
    private val scrim = Paint().apply { color = 0x33000000 }

    private var mode = NONE
    private var downX = 0f
    private var downY = 0f
    private var start: Shapes = original
    private var startRadiusDp = 0f
    private var maxRadiusDp = 0f

    init {
        contentDescription = L("Dock panel")
        isClickable = true
        isFocusable = true
        outline.strokeWidth = 1.6f * dp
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

    // ---- Drawing ----

    override fun onDraw(c: Canvas) {
        c.drawPaint(scrim)
        // The bar: a Liquid Glass strip with Cancel · Reset · Done and the hint under it.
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
        c.drawText(L("Reset"), resetBox.centerX(), baseline(resetBox), text)
        text.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        text.color = 0xFF0A84FF.toInt()
        c.drawText(L("Done"), doneBox.centerX(), baseline(doneBox), text)

        if (!LauncherDock.panelOnScreen(panel)) {
            text.color = Color.WHITE
            text.setShadowLayer(4f, 0f, 1f, 0x88000000.toInt())
            c.drawText(L("Turn on the dock panel to edit it"), width / 2f, height / 2f, text)
            return
        }
        val loc = IntArray(2).also { getLocationOnScreen(it) }
        panel.offset(-loc[0].toFloat(), -loc[1].toFloat())

        val r = radiusPx(draft, panel.height())
        c.drawRoundRect(panel, r, r, outline)
        for ((i, h) in handles().withIndex()) {
            // The corner handle is smaller, so it reads as a different control from the edge handles.
            val size = if (i == CORNER_HANDLE) HANDLE_DP * 0.75f * dp else HANDLE_DP * dp
            c.drawCircle(h.first, h.second, size, handle)
            c.drawCircle(h.first, h.second, size, handleRing)
        }
        // Readout above the panel.
        text.color = Color.WHITE
        text.setShadowLayer(4f, 0f, 1f, 0x88000000.toInt())
        text.textSize = 13 * dp
        text.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val topDp = draft.dockPad - draft.dockOffsetY
        val bottomDp = draft.dockPad + draft.dockOffsetY
        val label = "${L("Width")} ${draft.dockWidth}%  ·  ${L("Top")} $topDp dp  ·  ${L("Bottom")} $bottomDp dp  ·  " +
            "${L("Corner")} ${cornerLabel(draft.dockCorner)}"
        c.drawText(label, width / 2f, panel.top - 20 * dp, text)
        c.drawText(L("Drag the handles: edges, width, corner"), width / 2f, bar.bottom + 28 * dp, text)
    }

    private fun cornerLabel(v: Int) = when {
        v < 0 -> L("Nubia's")
        v >= Shapes.PILL -> L("Pill")
        else -> "$v dp"
    }

    /** The corner radius the panel is drawn with (LensGlass clamps to half the height the same way). */
    private fun radiusPx(s: Shapes, h: Float): Float = when {
        s.dockCorner < 0 -> minOf(30 * dp, h / 2f)
        s.dockCorner >= Shapes.PILL -> h / 2f
        else -> minOf(s.dockCorner * dp, h / 2f)
    }

    /** Left, right, top, bottom, then the corner handle sitting on the top-right arc. */
    private fun handles(): List<Pair<Float, Float>> {
        val k = radiusPx(draft, panel.height()) * ARC_45
        return listOf(
            panel.left to panel.centerY(), panel.right to panel.centerY(),
            panel.centerX() to panel.top, panel.centerX() to panel.bottom,
            (panel.right - k) to (panel.top + k),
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
                if (bar.contains(x, y)) return true
                if (LauncherDock.panelOnScreen(panel)) {
                    val loc = IntArray(2).also { getLocationOnScreen(it) }
                    panel.offset(-loc[0].toFloat(), -loc[1].toFloat())
                    // Nearest handle within reach; the panel body itself is not draggable.
                    val grab = GRAB_DP * dp
                    val best = handles().withIndex()
                        .filter { near(it.value, x, y, grab) }
                        .minByOrNull { (it.value.first - x) * (it.value.first - x) + (it.value.second - y) * (it.value.second - y) }
                    mode = when (best?.index) {
                        0 -> LEFT
                        1 -> RIGHT
                        2 -> TOP
                        3 -> BOTTOM
                        CORNER_HANDLE -> CORNER
                        else -> NONE
                    }
                    startRadiusDp = radiusPx(draft, panel.height()) / dp
                    maxRadiusDp = panel.height() / 2f / dp
                }
                downX = x; downY = y; start = draft
                if (mode != NONE) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
            MotionEvent.ACTION_MOVE -> if (mode != NONE) drag(x - downX, y - downY)
            MotionEvent.ACTION_UP -> {
                if (mode != NONE) { mode = NONE; return true }
                when {
                    cancelBox.contains(x, y) -> finish(save = false)
                    doneBox.contains(x, y) -> finish(save = true)
                    resetBox.contains(x, y) -> set(draft.copy(dockWidth = 100, dockPad = Shapes.DOCK_PAD, dockOffsetX = 0, dockOffsetY = 0,
                        dockCorner = dev.nebula.glass.GlassStyle.ORIGINAL))
                }
            }
            MotionEvent.ACTION_CANCEL -> mode = NONE
        }
        return true
    }

    private fun near(h: Pair<Float, Float>, x: Float, y: Float, r: Float) = abs(h.first - x) <= r && abs(h.second - y) <= r

    /**
     * Left / right are linked: the width changes on both sides at once. Top and bottom move only their own edge:
     * the panel is the icon row grown by [Shapes.dockPad] on each side, shifted by [Shapes.dockOffsetY], so the top
     * edge sits at `offset - pad` and the bottom at `offset + pad`. Growing one edge by 2k dp changes pad by k and the
     * offset by k towards that edge, which keeps the other edge exactly where it was (hence 2 dp steps).
     */
    private fun drag(dx: Float, dy: Float) {
        val full = LauncherDock.fullWidthPx().takeIf { it > 0f } ?: (width - 24 * dp)
        val s = start
        val next = when (mode) {
            LEFT, RIGHT -> {
                val grow = if (mode == RIGHT) dx else -dx
                s.copy(dockWidth = (s.dockWidth + 2 * grow / full * 100f).roundToInt().coerceIn(Shapes.MIN_DOCK_WIDTH, 100))
            }
            TOP, BOTTOM -> {
                // k > 0 grows the panel past the dragged edge; the offset moves towards that edge.
                val towards = if (mode == TOP) -1 else 1
                val want = ((if (mode == TOP) -dy else dy) / dp / 2f).roundToInt()
                val max = Shapes.MAX_DOCK_OFFSET
                val k = want
                    .coerceIn(-s.dockPad, Shapes.MAX_DOCK_PAD - s.dockPad)
                    .let { if (towards > 0) it.coerceIn(-max - s.dockOffsetY, max - s.dockOffsetY) else it.coerceIn(s.dockOffsetY - max, s.dockOffsetY + max) }
                s.copy(dockPad = s.dockPad + k, dockOffsetY = s.dockOffsetY + towards * k)
            }
            CORNER -> {
                // The handle sits ARC_45 * r in from the corner on both axes; dragging it inwards grows r.
                val inward = (-dx + dy) / 2f
                val r = startRadiusDp + inward / dp / ARC_45
                val cap = minOf(Shapes.MAX_CORNER.toFloat(), maxRadiusDp)
                val corner = if (r >= maxRadiusDp - 0.5f) Shapes.PILL else r.roundToInt().coerceIn(0, cap.toInt())
                s.copy(dockCorner = corner)
            }
            else -> return
        }
        set(next)
    }

    private fun set(next: Shapes) {
        if (next == draft) return
        val edge = (next.dockWidth != draft.dockWidth && (next.dockWidth == 100 || next.dockWidth == Shapes.MIN_DOCK_WIDTH)) ||
            (next.dockPad != draft.dockPad && (next.dockPad == 0 || next.dockPad == Shapes.MAX_DOCK_PAD)) ||
            (next.dockCorner != draft.dockCorner && (next.dockCorner == 0 || next.dockCorner == Shapes.PILL))
        draft = next
        if (edge) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        apply()
        // The panel redraws on its next frame; the outline follows it then.
        post { invalidate() }
        invalidate()
    }

    private fun apply() {
        GlassSettings.updateLocal(GlassSettings.config.copy(shapes = GlassSettings.config.shapes.copy(
            dockWidth = draft.dockWidth, dockPad = draft.dockPad, dockOffsetX = draft.dockOffsetX, dockOffsetY = draft.dockOffsetY,
            dockCorner = draft.dockCorner,
        )))
        LauncherDock.redraw()
    }

    private fun finish(save: Boolean) {
        if (save && draft != original) {
            apply()
            val values = Bundle().apply { putString(Shapes.KEY_DOCK, draft.toJson().toString()) }
            val resolver = activity.applicationContext.contentResolver
            io.execute {
                try {
                    resolver.call(Uri.parse("content://${GlassSettings.LAYOUT_AUTHORITY}"), Shapes.CALL_SAVE_DOCK, null, values)
                } catch (t: Throwable) { Log.e(TAG, "saving dock", t) }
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
        private const val CORNER_HANDLE = 4
        /** 1 - cos 45 deg: how far in from the corner, on each axis, the arc's midpoint sits per unit of radius. */
        private const val ARC_45 = 0.29289f
        private const val LEFT = 2
        private const val RIGHT = 3
        private const val TOP = 4
        private const val BOTTOM = 5
        private val io = Executors.newSingleThreadExecutor()

        fun open(a: Activity, onClosed: () -> Unit): DockEditor {
            val root = a.window.decorView as ViewGroup
            val e = DockEditor(a, onClosed)
            root.addView(e, ViewGroup.LayoutParams(-1, -1))
            e.alpha = 0f
            e.animate().alpha(1f).setDuration(200).setInterpolator(DecelerateInterpolator()).start()
            e.requestApplyInsets()
            Log.i(TAG, "dock editor opened")
            return e
        }
    }
}
