package dev.nebula.glass

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.transition.TransitionValues
import android.transition.Visibility
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Liquid Glass motion, after QWEA0/Liquid-Glass-Android's `LiquidGlassView` / `LiquidGlassDialogBuilder` /
 * `LiquidGlassTabBar` (MIT, third_party/liquidglass): the press response (the glass sinks to [PRESS_SCALE], leans
 * toward the finger, then springs back), the menu / dialog entrance (grows out of its
 * anchor with an overshoot) and the tab bar's sliding droplet. Framework-only, so the hooks can use it in host apps.
 *
 * Nothing here sets a host view's own scale / alpha properties for the press: hosts animate those themselves
 * (ZTE's click-scale helper). [Press] only reports a transform the caller applies on its canvas.
 */
object GlassMotion {
    const val PRESS_SCALE = 0.95f
    /** iOS 26 glass buttons swell under the finger instead of sinking. */
    const val SWELL_SCALE = 1.12f
    private const val PRESS_IN_MS = 180L
    private const val PRESS_OUT_MS = 320L
    private const val ENTER_MS = 300L
    private const val EXIT_MS = 160L
    private const val ENTER_SCALE = 0.86f
    /** Shortest press shown for a tap ([LiquidPress]). */
    const val MIN_PRESS_MS = 180L
    private const val MORPH_OUT_MS = 260L

    /** System "remove animations" (or animator scale 0): jump to the end state. */
    fun reduced(): Boolean = !ValueAnimator.areAnimatorsEnabled()

    /**
     * One view's press state. [onFrame] runs on every animation frame (invalidate the view there).
     * [depth] 0..1 is the press depth; [scaleX] / [scaleY] the canvas transform, toward [peak] at full depth
     * ([PRESS_SCALE] sinks, [SWELL_SCALE] swells; a swell needs room around the view, it is not clamped).
     */
    class Press(private val peak: Float = PRESS_SCALE, private val onFrame: () -> Unit) {
        var depth = 0f
            private set
        var pressed = false
            private set
        /** Touch point in the view's own px, for the lean. */
        var touchX = 0f
            private set
        var touchY = 0f
            private set
        var scaleX = 1f
            private set
        var scaleY = 1f
            private set
        private var stretchX = 1f
        private var stretchY = 1f
        private var anim: ValueAnimator? = null

        val active: Boolean get() = pressed || depth > 0.001f

        fun setPressed(on: Boolean, w: Int, h: Int) {
            if (on == pressed) return
            pressed = on
            if (!on) { stretchX = 1f; stretchY = 1f }
            // A quick tap lets the press finish first: the glass always visibly answers the touch.
            val running = anim
            if (!on && running != null && running.isRunning && pressingIn) {
                running.addListener(object : AnimatorListenerAdapter() {
                    private var done = false
                    override fun onAnimationEnd(a: Animator) { if (!done && !pressed) { done = true; animateTo(0f, w, h) } }
                })
                return
            }
            animateTo(if (on) 1f else 0f, w, h)
        }

        private var pressingIn = false

        /** The finger moved (or went down) at [x], [y] inside a [w] x [h] view. */
        fun touch(x: Float, y: Float, w: Int, h: Int) {
            touchX = x; touchY = y
            if (!pressed || w <= 0 || h <= 0) return
            // Lean toward the finger: stretch along the axis it moved out on, squeeze the other (upstream's elastic
            // scale, capped so the glass never grows past its bounds where the parent would clip it).
            val dx = x - w / 2f
            val dy = y - h / 2f
            val dist = hypot(dx, dy)
            if (dist < 1f) { stretchX = 1f; stretchY = 1f } else {
                val k = min(dist / (min(w, h) * 1.5f), 1f)
                stretchX = (1f + abs(dx / dist) * k * 0.05f - abs(dy / dist) * k * 0.03f).coerceIn(0.94f, 1.06f)
                stretchY = (1f + abs(dy / dist) * k * 0.05f - abs(dx / dist) * k * 0.03f).coerceIn(0.94f, 1.06f)
            }
            apply()
            onFrame()
        }

        private fun apply() {
            val base = 1f + (peak - 1f) * depth
            val sx = base * (1f + (stretchX - 1f) * depth)
            val sy = base * (1f + (stretchY - 1f) * depth)
            // A sink never grows past the view's bounds (its parent would clip it).
            scaleX = if (peak < 1f) min(1f, sx) else sx
            scaleY = if (peak < 1f) min(1f, sy) else sy
        }

        private fun animateTo(target: Float, w: Int, h: Int) {
            anim?.cancel()
            pressingIn = target > 0f
            if (reduced()) { depth = target; apply(); onFrame(); return }
            anim = ValueAnimator.ofFloat(depth, target).apply {
                duration = if (target > 0f) PRESS_IN_MS else PRESS_OUT_MS
                interpolator = if (target > 0f) OvershootInterpolator(1.6f) else OvershootInterpolator(2.2f)
                addUpdateListener {
                    // Both ways overshoot: past full depth on touch-down (a little extra swell), past 0 on release.
                    depth = (it.animatedValue as Float).coerceIn(-0.35f, 1.15f)
                    apply()
                    onFrame()
                }
                start()
            }
        }

        fun cancel() { anim?.cancel(); depth = 0f; pressed = false; scaleX = 1f; scaleY = 1f }
    }

    /**
     * A menu, popup or dialog content view growing out of ([pivotX], [pivotY]) in its own px: from [ENTER_SCALE] and
     * transparent to full size with an overshoot. Leaves the view at scale 1 / alpha 1 when done or cancelled.
     */
    fun enter(v: View, pivotX: Float = v.width / 2f, pivotY: Float = v.height / 2f) {
        if (reduced()) return
        v.pivotX = pivotX
        v.pivotY = pivotY
        v.alpha = 0f
        v.scaleX = ENTER_SCALE
        v.scaleY = ENTER_SCALE
        v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(ENTER_MS)
            .setInterpolator(OvershootInterpolator(1.25f))
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) { v.alpha = 1f; v.scaleX = 1f; v.scaleY = 1f }
                override fun onAnimationCancel(a: Animator) { v.alpha = 1f; v.scaleX = 1f; v.scaleY = 1f }
            }).start()
    }

    /** The reverse of [enter], quicker and without overshoot; [end] runs once it is gone (or at once when reduced). */
    fun exit(v: View, end: () -> Unit) {
        if (reduced() || !v.isAttachedToWindow) { end(); return }
        v.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).setDuration(EXIT_MS)
            .setInterpolator(DecelerateInterpolator())
            .setListener(object : AnimatorListenerAdapter() {
                private var done = false
                private fun finish() { if (!done) { done = true; end() } }
                override fun onAnimationEnd(a: Animator) = finish()
                override fun onAnimationCancel(a: Animator) = finish()
            }).start()
    }

    // ---- Menu morph (iOS 26: a menu flows out of the button that opened it) ----

    /**
     * Places [v] at the morph's progress: [px] across, [py] down (0 = a blob of [anchor]'s size at the anchor, 1 = the
     * view itself; the spring may overshoot past 1). [anchor] is in [v]'s own px (null: a small blob in the centre);
     * the blob is kept inside the view (its window clips the rest). Out-of-focus while small ([blurPx] at 0).
     */
    fun morph(v: View, anchor: RectF?, px: Float, py: Float, blurPx: Float) {
        val w = v.width.toFloat()
        val h = v.height.toFloat()
        if (w <= 0f || h <= 0f) return
        val sx0 = ((anchor?.width() ?: (w * 0.3f)) / w).coerceIn(0.08f, 1f)
        val sy0 = ((anchor?.height() ?: (h * 0.3f)) / h).coerceIn(0.08f, 1f)
        val ax = (anchor?.centerX() ?: (w / 2f)).coerceIn(w * sx0 / 2f, w - w * sx0 / 2f)
        val ay = (anchor?.centerY() ?: (h / 2f)).coerceIn(h * sy0 / 2f, h - h * sy0 / 2f)
        v.pivotX = w / 2f
        v.pivotY = h / 2f
        v.scaleX = sx0 + (1f - sx0) * px
        v.scaleY = sy0 + (1f - sy0) * py
        v.translationX = (1f - px) * (ax - w / 2f)
        v.translationY = (1f - py) * (ay - h / 2f)
        val p = min(px, py).coerceIn(0f, 1f)
        v.alpha = (p * 2.5f).coerceIn(0f, 1f)
        val r = blurPx * (1f - p)
        v.setRenderEffect(if (r > 0.5f) RenderEffect.createBlurEffect(r, r, Shader.TileMode.DECAL) else null)
    }

    private fun unmorph(v: View) {
        v.scaleX = 1f; v.scaleY = 1f; v.translationX = 0f; v.translationY = 0f; v.alpha = 1f
        v.setRenderEffect(null)
        // A lens in the panel recorded its backdrop where the panel was drawn mid-morph (moving it does not redraw).
        v.invalidate()
    }

    /**
     * Opens [v] (a menu panel) out of [anchor] (its px): a blurred blob of the button's size that drops down first
     * (a teardrop hanging from the button), then widens and comes into focus with a small settle (~0.4 s).
     */
    fun morphIn(v: View, anchor: RectF?, blurPx: Float) {
        if (reduced()) return
        lateinit var s: Springs
        lateinit var x: Spring
        lateinit var y: Spring
        s = Springs {
            morph(v, anchor, x.value, y.value, blurPx)
            if (s.resting || !v.isAttachedToWindow) unmorph(v)
        }
        x = s.add(0f, 0.66f, 240f, 0.002f)
        y = s.add(0f, 0.74f, 420f, 0.002f)
        x.target = 1f
        y.target = 1f
        morph(v, anchor, 0f, 0f, blurPx)
        s.kick()
    }

    /**
     * The popup's exit transition: the menu narrows back into a blob and flows up into [anchorOf]'s rect (the
     * view's px), going out of focus; the popup is dismissed when it ends.
     */
    fun morphOut(blurPx: Float, anchorOf: (View) -> RectF?): android.transition.Transition = object : Visibility() {
        override fun onDisappear(root: ViewGroup, view: View, start: TransitionValues?, end: TransitionValues?): Animator? {
            if (reduced() || view.width <= 0) return null
            val anchor = anchorOf(view)
            return ValueAnimator.ofFloat(0f, 1f).apply {
                duration = MORPH_OUT_MS
                interpolator = android.view.animation.AccelerateDecelerateInterpolator()
                addUpdateListener {
                    val t = it.animatedValue as Float
                    // Width goes first, the height last: it is a tall drop when it reaches the button.
                    morph(view, anchor, 1f - min(1f, t * 1.25f), 1f - t * t, blurPx)
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(a: Animator) { unmorph(view) }
                    override fun onAnimationCancel(a: Animator) { unmorph(view) }
                })
            }
        }
    }

    /**
     * The tab bar's selection droplet: a capsule that slides to the selected tab with an overshoot, stretching
     * sideways and flattening while it travels. [left] / [right] are the current capsule edges; [onFrame] redraws.
     */
    class Droplet(private val onFrame: () -> Unit) {
        var left = Float.NaN
            private set
        var right = Float.NaN
            private set
        /** 0 at rest, up to 1 mid-flight: flatten the capsule by this much. */
        var squash = 0f
            private set
        private var anim: ValueAnimator? = null
        private var toL = Float.NaN
        private var toR = Float.NaN

        val placed: Boolean get() = !left.isNaN()
        val animating: Boolean get() = anim?.isRunning == true

        fun moveTo(l: Float, r: Float) {
            if (l == toL && r == toR) return
            toL = l; toR = r
            if (left.isNaN() || reduced()) { anim?.cancel(); left = l; right = r; squash = 0f; onFrame(); return }
            val fromL = left
            val fromR = right
            anim?.cancel()
            anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 380
                interpolator = OvershootInterpolator(1.1f)
                addUpdateListener {
                    val t = it.animatedValue as Float
                    // The leading edge goes first, the trailing one follows: the droplet stretches mid-way.
                    val lead = min(1f, t * 1.35f)
                    val movingRight = l > fromL
                    left = fromL + (l - fromL) * (if (movingRight) t else lead)
                    right = fromR + (r - fromR) * (if (movingRight) lead else t)
                    squash = max(0f, 1f - abs(2f * t - 1f)) * 0.5f
                    onFrame()
                }
                start()
            }
        }
    }

    // ---- Springs (after Kyant0/AndroidLiquidGlass's catalog: DampedDragAnimation, InteractiveHighlight; Apache-2.0) ----

    /** A critically / under-damped spring toward [target], as Compose's `spring(dampingRatio, stiffness)`. */
    class Spring(var value: Float, private val damping: Float, private val stiffness: Float, private val threshold: Float) {
        var velocity = 0f
            private set
        var target = value
        val resting: Boolean get() = value == target && velocity == 0f

        fun snap(v: Float) { value = v; target = v; velocity = 0f }

        /** Advances by [dt] s; false once settled. */
        fun step(dt: Float): Boolean {
            if (resting) return false
            val c = 2f * damping * sqrt(stiffness)
            var left = dt
            while (left > 0f) {
                val h = min(left, 1f / 240f)
                velocity += (-stiffness * (value - target) - c * velocity) * h
                value += velocity * h
                left -= h
            }
            if (abs(value - target) < threshold && abs(velocity) < threshold * 10f) { value = target; velocity = 0f; return false }
            return true
        }
    }

    /** Steps a set of [Spring]s on the main thread's frames; [onFrame] redraws. UI thread only. */
    class Springs(private val onFrame: () -> Unit) : Choreographer.FrameCallback {
        private val all = ArrayList<Spring>(6)
        private var last = 0L
        private var posted = false
        /** Runs before each step (targets that follow other springs). */
        var onStep: (() -> Unit)? = null

        fun add(value: Float, damping: Float, stiffness: Float, threshold: Float) =
            Spring(value, damping, stiffness, threshold).also { all.add(it) }

        val resting: Boolean get() = all.all { it.resting }

        fun kick() {
            if (reduced()) { onStep?.invoke(); for (s in all) s.snap(s.target); onFrame(); return }
            if (posted) return
            posted = true
            last = 0L
            Choreographer.getInstance().postFrameCallback(this)
        }

        override fun doFrame(now: Long) {
            posted = false
            val dt = if (last == 0L) 1f / 120f else ((now - last) / 1e9f).coerceIn(0f, 1f / 30f)
            last = now
            onStep?.invoke()
            var moving = false
            for (s in all) if (s.step(dt)) moving = true
            onFrame()
            if (moving || !resting) { posted = true; Choreographer.getInstance().postFrameCallback(this) }
        }
    }

    /**
     * Kyant's interactive press for floating glass: the glass swells by a few px, follows the finger like rubber
     * (tanh-limited) and stretches along the drag; a white light washes over it with a brighter spot under the
     * finger, which springs back to where the touch began on release.
     */
    class LiquidPress(private val onFrame: () -> Unit) {
        private val springs = Springs(onFrame)
        val progress = springs.add(0f, 0.5f, 300f, 0.001f)
        private val x = springs.add(0f, 0.5f, 300f, 0.5f)
        private val y = springs.add(0f, 0.5f, 300f, 0.5f)
        private var startX = 0f
        private var startY = 0f
        var pressed = false
            private set
        val active: Boolean get() = pressed || !springs.resting
        val touchX: Float get() = x.value
        val touchY: Float get() = y.value
        /** 0..1 light strength (the spring overshoots below 0 on release). */
        val light: Float get() = progress.value.coerceIn(0f, 1f)

        /** The finger is at [px], [py] (the control's px); before a press this is where it starts. */
        fun touch(px: Float, py: Float) {
            if (!pressed) { startX = px; startY = py }
            x.snap(px); y.snap(py)
            if (pressed) onFrame()
        }

        private var downAt = 0L
        private val release = Runnable { if (pressed) { pressed = false; progress.target = 0f; x.target = startX; y.target = startY; springs.kick() } }
        private val handler by lazy { Handler(Looper.getMainLooper()) }

        fun setPressed(on: Boolean) {
            if (on) {
                handler.removeCallbacks(release)
                if (pressed) return
                pressed = true
                downAt = SystemClock.uptimeMillis()
                x.snap(startX); y.snap(startY); progress.target = 1f
                springs.kick()
                return
            }
            if (!pressed) return
            // A quick tap still lights and swells the glass fully before it lets go (iOS: about 0.2 s of glow).
            val held = SystemClock.uptimeMillis() - downAt
            if (held < MIN_PRESS_MS && !reduced()) { handler.removeCallbacks(release); handler.postDelayed(release, MIN_PRESS_MS - held) }
            else release.run()
        }

        /** The layer transform of a [w] x [h] control that grows by [grow] px when pressed: [out] = sx, sy, tx, ty. */
        fun transform(w: Float, h: Float, grow: Float, out: FloatArray) {
            val p = progress.value
            val scale = 1f + grow / h * p
            val maxOffset = min(w, h)
            val ox = x.value - startX
            val oy = y.value - startY
            out[2] = maxOffset * tanh(0.05f * ox / maxOffset)
            out[3] = maxOffset * tanh(0.05f * oy / maxOffset)
            val maxDrag = grow / h
            val angle = atan2(oy, ox)
            val big = max(w, h)
            out[0] = scale + maxDrag * abs(cos(angle) * ox / big) * min(w / h, 1f)
            out[1] = scale + maxDrag * abs(sin(angle) * oy / big) * min(h / w, 1f)
        }
    }

    /**
     * Kyant's liquid tab bar: the selection droplet sits at [value] (a fractional tab index). Touching the bar lifts it
     * into clear glass ([press] 0..1, grown by [scaleX] / [scaleY]) under the finger; dragging carries it across the
     * tabs (the bar leans along by [offset] px); on release it settles on a tab and sinks back into the bar.
     */
    class LiquidTabs(private val onFrame: () -> Unit) {
        private val springs = Springs(onFrame)
        val value = springs.add(0f, 1f, 1000f, 0.001f)
        private val speed = springs.add(0f, 0.5f, 300f, 0.01f)
        val press = springs.add(0f, 1f, 1000f, 0.001f)
        val scaleX = springs.add(1f, 0.6f, 250f, 0.001f)
        val scaleY = springs.add(1f, 0.7f, 250f, 0.001f)
        val offset = springs.add(0f, 1f, 300f, 0.5f)
        val light = LiquidPress(onFrame)
        var placed = false
            private set
        var dragging = false
            private set
        var touching = false
            private set
        /** Tab count, for the settle distance. */
        var count = 2
        private var releasing = false

        /** Tabs per second the droplet is travelling (smoothed). */
        val velocity: Float get() = speed.value

        init {
            springs.onStep = {
                speed.target = value.velocity
                if (releasing && abs(value.value - value.target) < 0.025f * max(1, count - 1)) { releasing = false; settle() }
            }
        }

        fun place(index: Int) { value.snap(index.toFloat()); placed = true; onFrame() }

        private fun lift() { press.target = 1f; scaleX.target = PRESSED_DROP; scaleY.target = PRESSED_DROP }
        private fun settle() { press.target = 0f; scaleX.target = 1f; scaleY.target = 1f }

        /** The app selected tab [index]: the droplet lifts, travels there and sinks back. */
        fun select(index: Int) {
            lift()
            value.target = index.toFloat()
            releasing = true
            springs.kick()
        }

        /** Finger down at fractional tab [pos] (the touch point [x], [y] in bar px, for the light). */
        fun down(pos: Float, x: Float, y: Float) {
            touching = true
            dragging = false
            releasing = false
            light.touch(x, y); light.setPressed(true)
            lift()
            value.target = pos
            springs.kick()
        }

        fun drag(pos: Float, dxPx: Float, x: Float, y: Float) {
            dragging = true
            value.target = pos
            offset.snap(offset.value + dxPx)
            light.touch(x, y)
            springs.kick()
        }

        /** Finger up: settle on tab [index]. */
        fun up(index: Int) {
            touching = false
            dragging = false
            light.setPressed(false)
            offset.target = 0f
            value.target = index.toFloat()
            releasing = true
            springs.kick()
        }
    }

    /** A pressed tab droplet grows from a 56 to a 78 px tall capsule (Kyant's bottom tabs). */
    const val PRESSED_DROP = 78f / 56f
}
