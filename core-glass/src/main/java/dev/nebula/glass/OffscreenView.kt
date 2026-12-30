package dev.nebula.glass

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/**
 * A view that is never attached: it is sized with [layoutTo] and drawn into a lens as the backdrop the glass
 * refracts (wallpaper, panel capture, lock scene...). Shared base of every backdrop source.
 */
@android.annotation.SuppressLint("ViewConstructor")
open class OffscreenView(context: Context) : View(context) {
    private val veilPaint = Paint()
    private var version = 1L

    /**
     * Monotonic token for static/cached backdrops, or [LIVE] when the backdrop must be re-recorded
     * on every draw. Subclasses that draw from a cached bitmap or RenderNode override this to return
     * [currentVersion] and call [bumpVersion] whenever their pixels, veil, or mapping change.
     */
    open val contentVersion: Long get() = LIVE

    protected val currentVersion: Long get() = version

    protected fun bumpVersion() {
        version++
    }

    /** Measures and lays the view out at [width] x [height]; no work when the size is unchanged. */
    open fun layoutTo(width: Int, height: Int) {
        if (width == this.width && height == this.height) return
        measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        layout(0, 0, width, height)
        bumpVersion()
    }

    /** Paints [colour] over everything drawn so far (a panel's dim); nothing when it is fully transparent. */
    protected fun drawVeil(c: Canvas, colour: Int) {
        if ((colour ushr 24) == 0) return
        veilPaint.color = colour
        c.drawPaint(veilPaint)
    }

    companion object {
        const val LIVE = -1L
    }
}
