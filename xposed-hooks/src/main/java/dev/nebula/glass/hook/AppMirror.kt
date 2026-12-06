package dev.nebula.glass.hook

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import dev.nebula.glass.LensGlass
import dev.nebula.glass.OffscreenView

/**
 * The glass layer of one activity window: a child of the DecorView drawn above the app's content, holding one
 * [GlassMirror] per tab bar, search field and button. Each mirror draws the Liquid Glass shape and then the app's own
 * control (its icons and labels) on top; the original control keeps its layout, touches and logic but draws nothing
 * in the content (see AppGlass).
 *
 * Why outside the content: a lens refracts what is behind it by recording a backdrop. Inside the content, that
 * backdrop holds the other glass controls' render nodes and they hold its, a loop the render thread recurses through
 * until it crashes. Up here no glass is part of anything a lens records.
 *
 * Touches pass straight through (nothing here is clickable) to the real controls underneath.
 */
@SuppressLint("ViewConstructor")
internal class GlassLayer(
    context: Context,
    val decor: View,
    val content: View,
    private val onSync: (GlassLayer) -> Unit,
    private val onPaint: (GlassLayer, Canvas) -> Unit,
) : FrameLayout(context) {
    /** What every mirror in this window refracts: the window background and the content. */
    val backdrop = WindowBackdrop(context, decor, content)
    private val preDraw = ViewTreeObserver.OnPreDrawListener { guard("app glass layer") { onSync(this) }; true }
    /** The bottom edge glass (behind the navigation bar and the tab bar), drawn under every mirror. */
    var edgeLens: LensGlass? = null
    var edgeNight = false

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        isClickable = false
        isFocusable = false
        clipChildren = false
        setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) = guard("app glass edge") { onPaint(this, canvas) }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnPreDrawListener(preDraw)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnPreDrawListener(preDraw)
        super.onDetachedFromWindow()
    }

    override fun onInterceptTouchEvent(ev: android.view.MotionEvent?) = false
}

/**
 * One control's glass, sized to the control plus [margin] on every side for the shadow, moved over it by translation
 * every frame. [painter] draws the glass and the control itself.
 */
@SuppressLint("ViewConstructor")
internal class GlassMirror(context: Context, val host: View, val margin: Int, private val painter: (GlassMirror, Canvas) -> Unit) :
    View(context) {
    var lens: LensGlass? = null
    var lensNight = false
    /** A tab bar's press bubble. */
    var bubbleLens: LensGlass? = null
    /** The control's own fill colour when it is a coloured (accent) button, 0 when neutral; null until measured. */
    var accent: Int? = null
    /** Showing: the host is visible and glass is on. The host draws nothing in the content only while this is true. */
    var active = false
    var x0 = Int.MIN_VALUE
    var y0 = Int.MIN_VALUE
    /** When the mirror last drew (uptime ms), and whether a catch-up redraw is queued. */
    var drawnAt = 0L
    var catchUp = false
    /** The host's elevation shadow colours before they were made transparent (the mirror draws its own). */
    var savedShadow: IntArray? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        isFocusable = false
        setWillNotDraw(false)
    }

    /**
     * Its frame (size [fw] x [fh]) and where the host's top-left sits in it ([ox], [oy]): the host plus [margin] on
     * every side for most controls, the window's top down to the control's visible bottom for a header.
     */
    var fw = 0
    var fh = 0
    var ox = 0f
    var oy = 0f
    /** The part of the host to draw (mirror px), or null for all of it: a collapsing header's hidden part stays hidden. */
    var hostClip: android.graphics.Rect? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = setMeasuredDimension(fw, fh)

    override fun onDraw(canvas: Canvas) = guard("app glass mirror") { painter(this, canvas) }

    override fun onTouchEvent(event: android.view.MotionEvent?) = false
}

/**
 * The window as a lens backdrop: the DecorView's background (the content view has none, so a bar at the bottom would
 * otherwise refract transparent black) and the content, in screen coordinates. Never attached; the content is drawn
 * through its public `draw`, which does not touch its own render node.
 */
internal class WindowBackdrop(context: Context, private val decor: View, private val content: View) : OffscreenView(context) {
    private val at = IntArray(2)

    override fun draw(canvas: Canvas) {
        val save = canvas.save()
        decor.getLocationOnScreen(at)
        canvas.translate(at[0].toFloat(), at[1].toFloat())
        decor.background?.draw(canvas)
        canvas.restoreToCount(save)
        content.getLocationOnScreen(at)
        canvas.translate(at[0].toFloat() - content.scrollX, at[1].toFloat() - content.scrollY)
        content.draw(canvas)
        canvas.restoreToCount(save)
    }
}
