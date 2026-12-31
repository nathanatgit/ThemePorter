package dev.nebula.glass

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Typeface
import kotlin.math.min

/**
 * Pure `android.graphics` renderers for iOS-style status bar glyphs, overflow dots, and notification panel backing.
 * Uses thread-local scratch objects to avoid per-draw allocations.
 */
object IosStatusBarGlyphs {

    private const val COLOR_CHARGING = 0xFF34C759.toInt()
    private const val COLOR_POWER_SAVE = 0xFFFFCC00.toInt()
    private const val COLOR_LOW_BATTERY = 0xFFFF3B30.toInt()

    private class Scratch {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val digits = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
        }
        val textBounds = android.graphics.Rect()
        val path = Path()
        val rect = RectF()
        private var cached: SfStatusSymbols? = null

        fun symbols(weight: Int): SfStatusSymbols {
            val current = cached
            if (current != null && current.weight == weight) return current
            return SfStatusSymbols(weight.coerceIn(StatusBarStyle.WEIGHTS)).also { cached = it }
        }
    }

    private val threadScratch = ThreadLocal.withInitial { Scratch() }

    private fun scaleAlpha(argb: Int, factor: Float): Int {
        val f = factor.coerceIn(0f, 1f)
        val a = ((argb ushr 24) * f + 0.5f).toInt().coerceIn(0, 255)
        return (argb and 0x00FFFFFF) or (a shl 24)
    }

    private fun resetPaint(
        paint: Paint,
        style: Paint.Style,
        argb: Int,
        strokeWidth: Float = 0f,
        cap: Paint.Cap = Paint.Cap.ROUND,
        join: Paint.Join = Paint.Join.ROUND,
    ) {
        paint.style = style
        paint.color = argb
        paint.strokeWidth = strokeWidth
        paint.strokeCap = cap
        paint.strokeJoin = join
        paint.textAlign = Paint.Align.LEFT
        paint.textScaleX = 1f
        paint.typeface = null
        paint.pathEffect = null
    }

    private fun tooSmall(r: RectF): Boolean = r.isEmpty || r.width() < 2f || r.height() < 2f

    /** Draws 3 crisp horizontal overflow dots centered at ([cx], [cy]). */
    fun drawThreeDots(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        dotRadius: Float,
        spacing: Float,
        color: Int,
        alpha: Float = 1f,
    ) {
        if (dotRadius <= 0f || alpha <= 0f) return
        val s = threadScratch.get()!!
        resetPaint(s.paint, Paint.Style.FILL, scaleAlpha(color, alpha))
        canvas.drawCircle(cx - spacing, cy, dotRadius, s.paint)
        canvas.drawCircle(cx, cy, dotRadius, s.paint)
        canvas.drawCircle(cx + spacing, cy, dotRadius, s.paint)
    }

    /** Draws a subtle rounded-squircle backing panel behind status bar notification icons. */
    fun drawNotifPanel(canvas: Canvas, rect: RectF, decorColor: Int, alpha: Float = 1f) {
        if (tooSmall(rect) || alpha <= 0f) return
        val s = threadScratch.get()!!
        val a = alpha.coerceIn(0f, 1f)
        val minSide = min(rect.width(), rect.height())
        val rx = minSide * 0.28f
        val lum = (0.2126f * Color.red(decorColor) +
            0.7152f * Color.green(decorColor) +
            0.0722f * Color.blue(decorColor)) / 255f
        val fillColor = if (lum >= 0.5f) 0x30FFFFFF else 0x1E000000
        val borderColor = if (lum >= 0.5f) 0x44FFFFFF else 0x2C000000
        val strokeW = maxOf(1f, minSide * 0.035f)

        val save = canvas.save()
        try {
            resetPaint(s.paint, Paint.Style.FILL, scaleAlpha(fillColor, a))
            canvas.drawRoundRect(rect, rx, rx, s.paint)

            s.rect.set(rect)
            val inset = strokeW * 0.5f
            s.rect.inset(inset, inset)
            if (!tooSmall(s.rect)) {
                val borderRx = (rx - inset).coerceAtLeast(0f)
                resetPaint(s.paint, Paint.Style.STROKE, scaleAlpha(borderColor, a), strokeW)
                canvas.drawRoundRect(s.rect, borderRx, borderRx, s.paint)
            }
        } finally {
            canvas.restoreToCount(save)
        }
    }

    fun drawMobileSignal(
        canvas: Canvas, bounds: RectF, level: Int, color: Int, secondary: Int?, weight: Int,
    ) {
        if (tooSmall(bounds)) return
        val s = threadScratch.get()!!
        val bars = s.symbols(weight).cellular
        val dim = scaleAlpha(color, 0.30f)
        bars.last().computeBounds(s.rect, true)
        val width = s.rect.right
        val scale = min(bounds.width() / width, bounds.height() / 1000f)
        drawInSave(canvas) {
            canvas.translate(bounds.centerX() - width * scale / 2f, bounds.centerY() - 500f * scale)
            canvas.scale(scale, scale)
            bars.forEachIndexed { i, bar ->
                resetPaint(s.paint, Paint.Style.FILL, if (i < level) color else dim)
                if (secondary == null) {
                    canvas.drawPath(bar, s.paint)
                } else {
                    // Shorten the top row without distorting its caps. Match the dot to each bar.
                    bar.computeBounds(s.rect, true)
                    val radius = s.rect.width() * 0.5f
                    val baseline = 1000f - 2f * radius - 120f
                    val top = min(285f - i * 95f, baseline - 2f * radius)
                    canvas.drawRoundRect(s.rect.left, top, s.rect.right, baseline, radius, radius, s.paint)
                    resetPaint(s.paint, Paint.Style.FILL, if (i < secondary) color else dim)
                    canvas.drawCircle(s.rect.centerX(), 1000f - radius, radius, s.paint)
                }
            }
        }
    }

    fun drawWifiSignal(canvas: Canvas, bounds: RectF, level: Int, color: Int, weight: Int) {
        if (tooSmall(bounds)) return
        val s = threadScratch.get()!!
        val wifi = s.symbols(weight).wifi
        wifi.last().computeBounds(s.rect, true)
        val scale = min(bounds.width() / s.rect.width(), bounds.height() / 1000f)
        val dim = scaleAlpha(color, 0.30f)
        drawInSave(canvas) {
            canvas.translate(bounds.centerX() - s.rect.centerX() * scale, bounds.centerY() - 500f * scale)
            canvas.scale(scale, scale)
            wifi.forEachIndexed { i, path ->
                resetPaint(s.paint, Paint.Style.FILL, if (level > i) color else dim)
                canvas.drawPath(path, s.paint)
            }
        }
    }

    /** Draws an iOS-style battery capsule and right terminal nub. */
    fun drawBattery(
        canvas: Canvas,
        bounds: RectF,
        level: Int,
        charging: Boolean,
        powerSave: Boolean,
        tintColor: Int,
        showPercentInside: Boolean,
        weight: Int,
        previewDigits: Boolean = false,
    ) {
        if (tooSmall(bounds)) return
        val s = threadScratch.get()!!
        val lvl = level.coerceIn(0, 100)
        val w = bounds.width()
        val h = bounds.height()
        val fillColor = when {
            charging -> COLOR_CHARGING
            powerSave -> COLOR_POWER_SAVE
            lvl <= 20 -> COLOR_LOW_BATTERY
            else -> tintColor
        }

        val (body, frame, inner, terminal) = s.symbols(weight).battery
        terminal.computeBounds(s.rect, true)
        drawInSave(canvas) {
            canvas.translate(bounds.left, bounds.top)
            canvas.scale(w / s.rect.right, h / 1000f)
            resetPaint(s.paint, Paint.Style.FILL, scaleAlpha(tintColor, 0.50f))
            canvas.drawPath(terminal, s.paint)
            // MFVBatteryViewLayout draws its own hollow digits after dispatching its children.
            // Only the Studio preview needs a synthetic label.
            val drawDigits = showPercentInside && previewDigits
            val layer = if (drawDigits) canvas.saveLayer(0f, 0f, s.rect.right, 1000f, null) else -1
            try {
                if (showPercentInside) {
                    s.paint.color = scaleAlpha(tintColor, 0.42f)
                    canvas.drawPath(body, s.paint)
                } else {
                    canvas.drawPath(frame, s.paint)
                }
                val fill = if (showPercentInside) body else inner
                fill.computeBounds(s.rect, true)
                if (lvl > 0) drawInSave(canvas) {
                    canvas.clipRect(s.rect.left, 0f, s.rect.left + s.rect.width() * lvl / 100f, 1000f)
                    s.paint.color = fillColor
                    canvas.drawPath(fill, s.paint)
                }
                if (drawDigits) {
                    // Knock the numbers out of both parts without clearing the underlying status bar.
                    val label = lvl.toString()
                    val digits = s.digits
                    digits.textSize = 820f
                    digits.textSize *= min(1f, 0.85f * s.rect.width() / digits.measureText(label))
                    digits.getTextBounds(label, 0, label.length, s.textBounds)
                    canvas.drawText(label, s.rect.centerX(), 500f - s.textBounds.exactCenterY(), digits)
                }
            } finally {
                if (layer >= 0) canvas.restoreToCount(layer)
            }
        }
    }

    /**
     * Draws an iOS SF-Symbol-style glyph for known system status bar slots.
     * Returns `false` for unknown slots without drawing anything.
     */
    fun drawSystemSlot(canvas: Canvas, bounds: RectF, slot: String, color: Int, weight: Int): Boolean {
        if (tooSmall(bounds)) return false
        val symbols = threadScratch.get()!!.symbols(weight)
        val path = when (slot) {
            "vpn" -> symbols.vpn
            "alarm_clock" -> symbols.alarm
            "zen" -> symbols.moon
            "volume", "mute" -> symbols.mute
            "bluetooth" -> return drawInSave(canvas) { drawBluetooth(canvas, bounds, color, weight) }
            "location" -> symbols.location
            "hotspot" -> symbols.hotspot
            "airplane" -> symbols.airplane
            "nfc" -> symbols.nfc
            "screen_record" -> symbols.record
            "cast" -> symbols.cast
            else -> return false
        }
        val s = threadScratch.get()!!
        path.computeBounds(s.rect, true)
        val scale = min(bounds.width() / s.rect.width(), bounds.height() / s.rect.height())
        return drawInSave(canvas) {
            resetPaint(s.paint, Paint.Style.FILL, color)
            canvas.translate(bounds.centerX(), bounds.centerY())
            canvas.scale(scale, scale)
            canvas.translate(-s.rect.centerX(), -s.rect.centerY())
            canvas.drawPath(path, s.paint)
        }
    }

    private inline fun drawInSave(canvas: Canvas, block: () -> Unit): Boolean {
        val save = canvas.save()
        try {
            block()
        } finally {
            canvas.restoreToCount(save)
        }
        return true
    }

    private fun drawBluetooth(canvas: Canvas, bounds: RectF, color: Int, weight: Int) {
        val s = threadScratch.get()!!
        val size = min(bounds.width(), bounds.height())
        val cx = bounds.centerX()
        val cy = bounds.centerY()
        val strokeW = (size * (0.045f + weight * 0.0001f)).coerceAtLeast(1f)
        val dx = size * 0.23f
        val dy = size * 0.38f

        s.path.reset()
        s.path.moveTo(cx - dx * 0.9f, cy - dy * 0.48f)
        s.path.lineTo(cx + dx, cy + dy * 0.48f)
        s.path.lineTo(cx, cy + dy)
        s.path.lineTo(cx, cy - dy)
        s.path.lineTo(cx + dx, cy - dy * 0.48f)
        s.path.lineTo(cx - dx * 0.9f, cy + dy * 0.48f)

        resetPaint(s.paint, Paint.Style.STROKE, color, strokeW, Paint.Cap.ROUND, Paint.Join.ROUND)
        canvas.drawPath(s.path, s.paint)
    }
}
