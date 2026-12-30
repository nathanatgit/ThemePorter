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
    /** The top edge gradient-blur glass for headerless scrolling pages (e.g. Search after docking its bar). */
    var topEdgeLens: LensGlass? = null
    var edgeNight = false
    /** Touch / interaction state so idle screens keep cached RenderNodes without real-time re-recording. */
    var touchDown = false
    var lastTouchAt = android.os.SystemClock.uptimeMillis()
    var touchUpAt = lastTouchAt
    var lastDirtyAt = 0L
    var settlePending = true
    var firstBackdropPending = true
    var lastImeBottom = -1
    var lastGroupChildCount = -1
    var lastGroupAt = 0L

    fun noteTouch(ev: android.view.MotionEvent) {
        val now = android.os.SystemClock.uptimeMillis()
        lastTouchAt = now
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN,
            android.view.MotionEvent.ACTION_MOVE,
            android.view.MotionEvent.ACTION_POINTER_DOWN,
            android.view.MotionEvent.ACTION_POINTER_UP -> touchDown = true
            android.view.MotionEvent.ACTION_UP,
            android.view.MotionEvent.ACTION_CANCEL -> {
                touchDown = false
                touchUpAt = now
                settlePending = true
            }
        }
    }

    fun noteInteraction(now: Long = android.os.SystemClock.uptimeMillis()) {
        lastTouchAt = now
        settlePending = true
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        // Our glass picks its own light / dark colours: the system's force-dark must not flip them.
        isForceDarkAllowed = false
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
        backdrop.release()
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
    /** What the bubble refracts: the window, the bar's surface and its tabs (not only what is behind the bar). */
    var bubbleBackdrop: PaintedBackdrop? = null
    /** In a button group (one capsule for touching toolbar buttons): 0 alone, 1 the group's first (draws it), 2 another. */
    var groupState = 0
    /** Packed same-row alignment (height + centerY), so peer changes redraw this mirror. */
    var rowSig = 0L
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
        isForceDarkAllowed = false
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
    /** Cumulative scale of [host] inside its window (e.g. Contacts' one-hand dial pad). */
    var hostScaleX = 1f
    var hostScaleY = 1f
    /** The part of the host to draw (mirror px), or null for all of it: a collapsing header's hidden part stays hidden. */
    var hostClip: android.graphics.Rect? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = setMeasuredDimension(fw, fh)

    override fun onDraw(canvas: Canvas) = guard("app glass mirror") { painter(this, canvas) }

    override fun onTouchEvent(event: android.view.MotionEvent?) = false
}

/** A lens backdrop drawn by [painter] in screen coordinates, at record time (glass drawn above other glass). */
internal class PaintedBackdrop(context: Context, private val painter: (Canvas) -> Unit) : OffscreenView(context) {
    override fun draw(canvas: Canvas) = painter(canvas)
}

/**
 * The window as a lens backdrop:the DecorView's background (the content view has none, so a bar at the bottom would
 * otherwise refract transparent black) and the content, in screen coordinates. Never attached; the content is drawn
 * through its public `draw`, which does not touch its own render node.
 */
internal class WindowBackdrop(context: Context, private val decor: View, private val content: View) : OffscreenView(context) {
    private val at = IntArray(2)
    private val frameNode = android.graphics.RenderNode("NebulaWindowBackdrop")
    private var recordedVersion = -1L
    private var recordedW = 0
    private var recordedH = 0
    private var recordedAtX = Int.MIN_VALUE
    private var recordedAtY = Int.MIN_VALUE

    /** Painted over the window (a dialog's dim behind it, so the glass refracts the scene as it is seen). */
    var veil = 0
        set(value) { if (field != value) { field = value; bumpVersion() } }

    override val contentVersion: Long get() = currentVersion

    /** Marks the cached window snapshot stale so the next interactive frame records content once for all mirrors. */
    fun markDirty() = bumpVersion()

    fun release() {
        frameNode.discardDisplayList()
        recordedVersion = -1L
    }

    override fun draw(canvas: Canvas) {
        if (!canvas.isHardwareAccelerated) {
            drawDirect(canvas)
            drawVeil(canvas, veil)
            return
        }
        decor.getLocationOnScreen(at)
        val dx = at[0]
        val dy = at[1]
        val w = maxOf(width, dx + decor.width)
        val h = maxOf(height, dy + decor.height)
        if (w <= 0 || h <= 0) return
        val ver = currentVersion
        if (ver != recordedVersion || w != recordedW || h != recordedH ||
            dx != recordedAtX || dy != recordedAtY || !frameNode.hasDisplayList()
        ) {
            frameNode.setPosition(0, 0, w, h)
            val rc = frameNode.beginRecording(w, h)
            try {
                drawDirect(rc)
            } finally {
                frameNode.endRecording()
            }
            recordedVersion = ver
            recordedW = w
            recordedH = h
            recordedAtX = dx
            recordedAtY = dy
        }
        canvas.drawRenderNode(frameNode)
        drawVeil(canvas, veil)
    }

    private fun drawDirect(canvas: Canvas) {
        val s1 = canvas.save()
        decor.getLocationOnScreen(at)
        canvas.translate(at[0].toFloat(), at[1].toFloat())
        decor.background?.draw(canvas)
        canvas.restoreToCount(s1)
        val s2 = canvas.save()
        content.getLocationOnScreen(at)
        canvas.translate(at[0].toFloat() - content.scrollX, at[1].toFloat() - content.scrollY)
        content.draw(canvas)
        canvas.restoreToCount(s2)
    }
}

/**
 * A menu's or dialog's backdrop: a still snapshot of the window it opened over ([bitmap], scaled to the owner's
 * [ownerW] x [ownerH] at screen [x], [y]), with the dialog's dim ([veil]) on top. A separate window must not record
 * another window's live views.
 */
internal class SnapshotBackdrop(context: Context, private val bitmap: android.graphics.Bitmap, private val x: Int,
                                private val y: Int, private val ownerW: Int, private val ownerH: Int) : OffscreenView(context) {
    var veil = 0
        set(value) { if (field != value) { field = value; bumpVersion() } }
    private val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
    private val dst = android.graphics.Rect()

    override val contentVersion: Long get() = currentVersion

    override fun draw(canvas: Canvas) {
        dst.set(x, y, x + ownerW, y + ownerH)
        canvas.drawBitmap(bitmap, null, dst, paint)
        drawVeil(canvas, veil)
    }
}

/**
 * Files' storage in one round glass button beside its docked search pill (iOS battery-ring style): a ring filled to
 * the used share of [bar] with the percentage inside. Its storage line under the pill is hidden; a tap does what
 * that line's "details" did ([target]).
 */
@SuppressLint("ViewConstructor")
internal class StorageRing(context: Context, private val bar: android.widget.ProgressBar, private val target: View,
                           private val info: android.widget.TextView?) : View(context) {
    private val track = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE; strokeCap = android.graphics.Paint.Cap.ROUND
    }
    private val arc = android.graphics.Paint(track)
    private val text = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = android.graphics.Paint.Align.CENTER
        typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD)
    }
    private val oval = android.graphics.RectF()

    init {
        isClickable = true
        isFocusable = true
        isForceDarkAllowed = false
        setOnClickListener { guard("app glass storage ring") { target.performClick() } }
    }

    /** Used share, 0..1. */
    private fun used(): Float {
        val span = bar.max - bar.min
        return if (span <= 0) 0f else ((bar.progress - bar.min).toFloat() / span).coerceIn(0f, 1f)
    }

    override fun onDraw(c: Canvas) = guard("app glass storage ring draw") {
        val dp = resources.displayMetrics.density
        val s = kotlin.math.min(width, height).toFloat()
        if (s <= 0f) return@guard
        val night = isNight(this)
        val ink = if (night) android.graphics.Color.WHITE else 0xFF1C1C1E.toInt()
        val f = used()
        val stroke = 3.5f * dp
        val r = s / 2f - 7f * dp
        val cx = width / 2f
        val cy = height / 2f
        track.strokeWidth = stroke
        track.color = (ink and 0xFFFFFF) or (0x24 shl 24)
        c.drawCircle(cx, cy, r, track)
        // iOS ring colours: the system blue, red when nearly full.
        arc.strokeWidth = stroke
        arc.color = if (f >= 0.9f) (if (night) 0xFFFF453A.toInt() else 0xFFFF3B30.toInt()) else (if (night) 0xFF0A84FF.toInt() else 0xFF007AFF.toInt())
        oval.set(cx - r, cy - r, cx + r, cy + r)
        if (f > 0f) c.drawArc(oval, -90f, 360f * f, false, arc)
        text.color = ink
        text.textSize = r * 0.72f
        val pct = Math.round(f * 100f)
        c.drawText("$pct%", cx, cy - (text.descent() + text.ascent()) / 2f, text)
        contentDescription = info?.text ?: "$pct%"
    }
}
