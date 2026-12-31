@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.nathanhanapps.nebulathemestudio.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderNode
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.nebula.glass.IconComposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.nathanhanapps.nebulathemestudio.ui.liquid.GlassIntSlider
import dev.nebula.glass.IosStatusBarGlyphs
import dev.nebula.glass.NotifIconMode
import dev.nebula.glass.StatusBarOverflow
import dev.nebula.glass.StatusBarStyle
import dev.nebula.glass.StatusBarShadow
import dev.nebula.glass.ui.L
import dev.nebula.glass.ui.PreviewIcon
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

private const val MOCK_NOTIF_COUNT = 6

/** Concise dot-separated description of active status bar customizations. */
fun statusBarSummary(s: StatusBarStyle): String {
    if (!s.isActive) return L("System default")
    val parts = buildList {
        when (s.notifIconMode) {
            NotifIconMode.APP_ICON -> add(L("App icons"))
            NotifIconMode.MONOCOLOR -> add(L("Monocolor"))
            NotifIconMode.SYSTEM -> Unit
        }
        if (s.notifPanel) add(L("Panels"))
        when {
            s.maxNotifIcons >= 0 -> add(L("Max %d").format(s.maxNotifIcons))
        }
        if (s.hasShadows) add(L("Shadows"))
        if (s.iosStyleIcons) add(L("iOS"))
    }
    return if (parts.isEmpty()) L("System default") else parts.joinToString(" · ")
}

@Composable
fun StatusBarPreviewStrip(
    style: StatusBarStyle,
    previewIcons: List<PreviewIcon>,
    wallpaper: Bitmap?,
    darkBar: Boolean,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val cutout = style.notifIconMode == NotifIconMode.APP_ICON && !style.notifPanel
    val samples by produceState(if (cutout) emptyList() else previewIcons, previewIcons, cutout) {
        if (cutout) value = emptyList()
        value = if (!cutout) previewIcons else withContext(Dispatchers.Default) {
            previewIcons.take(MOCK_NOTIF_COUNT).mapNotNull { icon ->
                runCatching { IconComposer.notificationForeground(icon.bitmap, null, 64) }
                    .getOrNull()?.let { icon.copy(bitmap = it) }
            }
        }
    }
    AndroidView(
        factory = { ctx ->
            StatusBarPreviewView(ctx).apply {
                update(style, samples, wallpaper, darkBar, compact)
            }
        },
        update = { view ->
            view.update(style, samples, wallpaper, darkBar, compact)
        },
        modifier = modifier,
    )
}

private class StatusBarPreviewView(context: Context) : View(context) {
    private var style = StatusBarStyle()
    private var previewIcons: List<PreviewIcon> = emptyList()
    private var wallpaper: Bitmap? = null
    private var darkBar = true
    private var compact = false

    private val density = context.resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val srcRect = Rect()
    private val dstRect = RectF()
    private val slotRect = RectF()
    private val innerRect = RectF()
    private val auxRect = RectF()
    private val clipPath = Path()
    private val glyphPath = Path()
    private val fm = Paint.FontMetrics()

    private var cachedGradient: LinearGradient? = null
    private var gradW = 0
    private var gradH = 0
    private var gradDark = true

    fun update(
        style: StatusBarStyle,
        previewIcons: List<PreviewIcon>,
        wallpaper: Bitmap?,
        darkBar: Boolean,
        compact: Boolean,
    ) {
        if (this.style == style &&
            this.previewIcons === previewIcons &&
            this.wallpaper === wallpaper &&
            this.darkBar == darkBar &&
            this.compact == compact
        ) {
            return
        }
        this.style = style
        this.previewIcons = previewIcons
        this.wallpaper = wallpaper
        this.darkBar = darkBar
        this.compact = compact
        invalidate()
    }

    private val layers = Array(3) { RenderNode("Status preview $it") }

    private fun beginLayer(target: Canvas, index: Int, strength: Int): Canvas {
        if (!target.isHardwareAccelerated || strength == 0) return target
        val node = layers[index]
        node.setPosition(0, 0, width, height)
        node.setRenderEffect(StatusBarShadow.effect(strength, density))
        return node.beginRecording()
    }

    private fun finishLayer(target: Canvas, canvas: Canvas, index: Int) {
        if (target === canvas) return
        layers[index].endRecording()
        target.drawRenderNode(layers[index])
    }

    override fun onDraw(target: Canvas) {
        super.onDraw(target)
        if (width <= 0 || height <= 0) return

        val w = width.toFloat()
        val h = height.toFloat()
        val cy = h * 0.5f

        drawBackground(target, w, h)
        var canvas = beginLayer(target, 0, style.textShadow)

        val stockColor = if (darkBar) Color.WHITE else 0xDF111111.toInt()
        val fgColor = if (style.notifIconMode == NotifIconMode.MONOCOLOR) style.monoColor(stockColor, darkBar) else stockColor
        val scale = if (compact) 0.62f else 1f
        val padH = (if (compact) 8f else 16f) * density
        val iconSize = (if (compact) 12.5f else 18.5f) * density
        val iconGap = (if (compact) 2.5f else 5f) * density
        val rightGap = (if (compact) 3.5f else 6f) * density
        val sysH = (if (compact) 10.5f else 14f) * density

        // Clock on the left
        clockPaint.color = fgColor
        clockPaint.textSize = (if (compact) 10f else 14.5f) * density
        clockPaint.getFontMetrics(fm)
        val clockText = "9:52"
        val clockY = cy - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText(clockText, padH, clockY, clockPaint)
        val clockRight = padH + clockPaint.measureText(clockText)

        finishLayer(target, canvas, 0)
        canvas = beginLayer(target, 1, style.indicatorShadow)
        // System icons on the right (laid out right-to-left)
        var rx = w - padH
        val battW = sysH * (if (style.iosStyleIcons) 1.95f else 0.78f)
        val battH = if (style.iosStyleIcons) sysH * 0.96f else sysH * 1.05f
        slotRect.set(rx - battW, cy - battH * 0.5f, rx, cy + battH * 0.5f)
        if (style.iosStyleIcons) {
            IosStatusBarGlyphs.drawBattery(canvas, slotRect, 78, false, false, fgColor, true, style.symbolWeight, previewDigits = true)
        } else {
            drawStockBattery(canvas, slotRect, 78, fgColor)
        }
        rx = slotRect.left - rightGap

        val wifiW = sysH * if (style.iosStyleIcons) 1.37f else 1.24f
        slotRect.set(rx - wifiW, cy - sysH * 0.5f, rx, cy + sysH * 0.5f)
        if (style.iosStyleIcons) {
            IosStatusBarGlyphs.drawWifiSignal(canvas, slotRect, 4, fgColor, style.symbolWeight)
        } else {
            drawStockWifi(canvas, slotRect, fgColor)
        }
        rx = slotRect.left - rightGap

        val sigW = sysH * if (style.iosStyleIcons) 1.42f else 1.18f
        slotRect.set(rx - sigW, cy - sysH * 0.5f, rx, cy + sysH * 0.5f)
        if (style.iosStyleIcons) {
            IosStatusBarGlyphs.drawMobileSignal(canvas, slotRect, 3, fgColor, 3, style.symbolWeight)
        } else {
            drawStockMobileSignal(canvas, slotRect, fgColor)
        }
        rx = slotRect.left - rightGap

        if (!compact) {
            val vpnW = sysH * if (style.iosStyleIcons) 0.83f else 1.68f
            slotRect.set(rx - vpnW, cy - sysH * 0.5f, rx, cy + sysH * 0.5f)
            if (style.iosStyleIcons) {
                IosStatusBarGlyphs.drawSystemSlot(canvas, slotRect, "vpn", fgColor, style.symbolWeight)
            } else {
                drawStockVpn(canvas, slotRect, fgColor)
            }
            rx = slotRect.left - rightGap

            val alarmW = sysH * 1.02f
            slotRect.set(rx - alarmW, cy - sysH * 0.5f, rx, cy + sysH * 0.5f)
            if (style.iosStyleIcons) {
                IosStatusBarGlyphs.drawSystemSlot(canvas, slotRect, "alarm_clock", fgColor, style.symbolWeight)
            } else {
                drawStockAlarm(canvas, slotRect, fgColor)
            }
            rx = slotRect.left - rightGap
        }

        finishLayer(target, canvas, 1)
        canvas = beginLayer(target, 2, style.iconShadow)
        // Notification icons between clock and system icons
        val notifLeft = clockRight + (if (compact) 5f else 10f) * density
        val notifAvail = (rx - notifLeft).coerceAtLeast(0f)
        val step = iconSize + iconGap
        val maxFit = if (step > 0f) {
            ((notifAvail + iconGap) / step).toInt().coerceIn(0, MOCK_NOTIF_COUNT)
        } else {
            0
        }
        val dotsW = (11f * scale) * density
        val maxFitWithDots = if (step > 0f) {
            ((notifAvail - dotsW) / step).toInt().coerceIn(0, MOCK_NOTIF_COUNT)
        } else {
            0
        }
        val plan = StatusBarOverflow.plan(MOCK_NOTIF_COUNT, style.maxNotifIcons, maxFit, maxFitWithDots, notifAvail >= dotsW)

        var nx = notifLeft
        for (i in 0 until plan.shownIcons) {
            slotRect.set(nx, cy - iconSize * 0.5f, nx + iconSize, cy + iconSize * 0.5f)
            if (style.notifPanel) {
                IosStatusBarGlyphs.drawNotifPanel(canvas, slotRect, fgColor, 1f)
                val inset = iconSize * 0.18f
                innerRect.set(slotRect.left + inset, slotRect.top + inset, slotRect.right - inset, slotRect.bottom - inset)
            } else {
                innerRect.set(slotRect)
            }

            if (style.notifIconMode == NotifIconMode.APP_ICON) {
                val bmp = previewIcons.takeIf { it.isNotEmpty() }?.let { it[i % it.size].bitmap }
                if (bmp != null && !bmp.isRecycled) {
                    if (!style.notifPanel) {
                        canvas.drawBitmap(bmp, null, innerRect, bmpPaint)
                    } else {
                        val corner = min(innerRect.width(), innerRect.height()) * 0.24f
                        val save = canvas.save()
                        clipPath.reset()
                        clipPath.addRoundRect(innerRect, corner, corner, Path.Direction.CW)
                        canvas.clipPath(clipPath)
                        canvas.drawBitmap(bmp, null, innerRect, bmpPaint)
                        canvas.restoreToCount(save)
                    }
                } else if (style.notifPanel) {
                    drawFallbackTile(canvas, innerRect, i)
                } else {
                    drawMonoNotifGlyph(canvas, innerRect, i, FALLBACK_TILE_COLORS[i % FALLBACK_TILE_COLORS.size])
                }
            } else {
                drawMonoNotifGlyph(canvas, innerRect, i, fgColor)
            }
            nx += step
        }

        if (plan.showThreeDots) {
            val dotR = (if (compact) 1.15f else 1.55f) * density
            val dotSpacing = dotR * 2.5f
            val dotsCx = nx + dotSpacing + dotR * 0.5f
            if (dotsCx + dotSpacing <= rx + dotR) {
                IosStatusBarGlyphs.drawThreeDots(canvas, dotsCx, cy, dotR, dotSpacing, fgColor, 1f)
            }
        }
        finishLayer(target, canvas, 2)
    }

    private fun drawBackground(canvas: Canvas, w: Float, h: Float) {
        dstRect.set(0f, 0f, w, h)
        val bmp = wallpaper
        if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
            val viewAspect = w / h
            val bmpAspect = bmp.width.toFloat() / bmp.height.toFloat()
            if (bmpAspect > viewAspect) {
                val cropW = (bmp.height * viewAspect).toInt().coerceIn(1, bmp.width)
                val left = (bmp.width - cropW) / 2
                srcRect.set(left, 0, left + cropW, bmp.height)
            } else {
                val cropH = (bmp.width / viewAspect).toInt().coerceIn(1, bmp.height)
                val top = (bmp.height - cropH) / 6
                srcRect.set(0, top, bmp.width, (top + cropH).coerceAtMost(bmp.height))
            }
            bgPaint.shader = null
            canvas.drawBitmap(bmp, srcRect, dstRect, bmpPaint)
        } else {
            if (cachedGradient == null || gradW != width || gradH != height || gradDark != darkBar) {
                gradW = width
                gradH = height
                gradDark = darkBar
                val c0 = if (darkBar) 0xFF1F2430.toInt() else 0xFFD8E4F2.toInt()
                val c1 = if (darkBar) 0xFF3A4660.toInt() else 0xFFF2F5FA.toInt()
                cachedGradient = LinearGradient(0f, 0f, w, h, c0, c1, Shader.TileMode.CLAMP)
            }
            bgPaint.shader = cachedGradient
            canvas.drawRect(dstRect, bgPaint)
            bgPaint.shader = null
        }

        scrimPaint.color = if (darkBar) 0x38000000 else 0x24FFFFFF
        canvas.drawRect(dstRect, scrimPaint)
    }

    private fun drawFallbackTile(canvas: Canvas, r: RectF, index: Int) {
        val color = FALLBACK_TILE_COLORS[index % FALLBACK_TILE_COLORS.size]
        val corner = min(r.width(), r.height()) * 0.26f
        iconPaint.style = Paint.Style.FILL
        iconPaint.color = color
        canvas.drawRoundRect(r, corner, corner, iconPaint)
        iconPaint.color = 0xCCFFFFFF.toInt()
        canvas.drawCircle(r.centerX(), r.centerY(), min(r.width(), r.height()) * 0.22f, iconPaint)
    }

    private fun drawMonoNotifGlyph(canvas: Canvas, r: RectF, index: Int, color: Int) {
        val cx = r.centerX()
        val cy = r.centerY()
        val s = min(r.width(), r.height())
        val stroke = (s * 0.11f).coerceAtLeast(1f)
        iconPaint.strokeCap = Paint.Cap.ROUND
        iconPaint.strokeJoin = Paint.Join.ROUND
        iconPaint.color = color

        when (index % 6) {
            0 -> { // Envelope
                auxRect.set(cx - s * 0.38f, cy - s * 0.26f, cx + s * 0.38f, cy + s * 0.26f)
                iconPaint.style = Paint.Style.STROKE
                iconPaint.strokeWidth = stroke
                canvas.drawRoundRect(auxRect, s * 0.08f, s * 0.08f, iconPaint)
                glyphPath.reset()
                glyphPath.moveTo(auxRect.left + s * 0.04f, auxRect.top + s * 0.05f)
                glyphPath.lineTo(cx, cy + s * 0.04f)
                glyphPath.lineTo(auxRect.right - s * 0.04f, auxRect.top + s * 0.05f)
                canvas.drawPath(glyphPath, iconPaint)
            }
            1 -> { // Message bubble
                auxRect.set(cx - s * 0.36f, cy - s * 0.29f, cx + s * 0.36f, cy + s * 0.21f)
                iconPaint.style = Paint.Style.FILL
                canvas.drawRoundRect(auxRect, s * 0.15f, s * 0.15f, iconPaint)
                glyphPath.reset()
                glyphPath.moveTo(cx - s * 0.16f, cy + s * 0.17f)
                glyphPath.lineTo(cx - s * 0.26f, cy + s * 0.34f)
                glyphPath.lineTo(cx + s * 0.02f, cy + s * 0.17f)
                glyphPath.close()
                canvas.drawPath(glyphPath, iconPaint)
            }
            2 -> { // Bell
                iconPaint.style = Paint.Style.FILL
                glyphPath.reset()
                glyphPath.moveTo(cx - s * 0.32f, cy + s * 0.20f)
                glyphPath.lineTo(cx - s * 0.24f, cy - s * 0.04f)
                glyphPath.cubicTo(
                    cx - s * 0.23f, cy - s * 0.32f,
                    cx + s * 0.23f, cy - s * 0.32f,
                    cx + s * 0.24f, cy - s * 0.04f,
                )
                glyphPath.lineTo(cx + s * 0.32f, cy + s * 0.20f)
                glyphPath.close()
                canvas.drawPath(glyphPath, iconPaint)
                canvas.drawCircle(cx, cy + s * 0.26f, s * 0.09f, iconPaint)
            }
            3 -> { // Star
                iconPaint.style = Paint.Style.FILL
                glyphPath.reset()
                val outerR = s * 0.38f
                val innerR = s * 0.17f
                for (k in 0 until 10) {
                    val rad = if (k % 2 == 0) outerR else innerR
                    val angle = Math.toRadians((k * 36 - 90).toDouble())
                    val px = cx + (cos(angle) * rad).toFloat()
                    val py = cy + (sin(angle) * rad).toFloat()
                    if (k == 0) glyphPath.moveTo(px, py) else glyphPath.lineTo(px, py)
                }
                glyphPath.close()
                canvas.drawPath(glyphPath, iconPaint)
            }
            4 -> { // Play triangle
                iconPaint.style = Paint.Style.FILL
                glyphPath.reset()
                glyphPath.moveTo(cx - s * 0.22f, cy - s * 0.30f)
                glyphPath.lineTo(cx + s * 0.30f, cy)
                glyphPath.lineTo(cx - s * 0.22f, cy + s * 0.30f)
                glyphPath.close()
                canvas.drawPath(glyphPath, iconPaint)
            }
            else -> { // Camera
                auxRect.set(cx - s * 0.36f, cy - s * 0.22f, cx + s * 0.36f, cy + s * 0.26f)
                iconPaint.style = Paint.Style.STROKE
                iconPaint.strokeWidth = stroke
                canvas.drawRoundRect(auxRect, s * 0.09f, s * 0.09f, iconPaint)
                canvas.drawCircle(cx, cy + s * 0.02f, s * 0.14f, iconPaint)
                auxRect.set(cx - s * 0.14f, cy - s * 0.31f, cx + s * 0.14f, cy - s * 0.22f)
                iconPaint.style = Paint.Style.FILL
                canvas.drawRoundRect(auxRect, s * 0.04f, s * 0.04f, iconPaint)
            }
        }
    }

    private fun drawStockBattery(canvas: Canvas, r: RectF, level: Int, color: Int) {
        val w = r.width()
        val h = r.height()
        val nubH = h * 0.12f
        val nubW = w * 0.48f
        val stroke = (w * 0.14f).coerceAtLeast(1f)
        iconPaint.style = Paint.Style.FILL
        iconPaint.color = color
        auxRect.set(r.centerX() - nubW * 0.5f, r.top, r.centerX() + nubW * 0.5f, r.top + nubH)
        canvas.drawRect(auxRect, iconPaint)

        auxRect.set(r.left, r.top + nubH, r.right, r.bottom)
        iconPaint.style = Paint.Style.STROKE
        iconPaint.strokeWidth = stroke
        iconPaint.color = scaleAlpha(color, 0.5f)
        canvas.drawRect(auxRect, iconPaint)

        val pad = stroke * 1.1f
        val innerTop = auxRect.top + pad
        val innerBottom = auxRect.bottom - pad
        val fillH = (innerBottom - innerTop) * (level.coerceIn(0, 100) / 100f)
        iconPaint.style = Paint.Style.FILL
        iconPaint.color = color
        auxRect.set(auxRect.left + pad, innerBottom - fillH, auxRect.right - pad, innerBottom)
        canvas.drawRect(auxRect, iconPaint)
    }

    private fun drawStockWifi(canvas: Canvas, r: RectF, color: Int) {
        val u = min(r.width() / 1.2f, r.height())
        val cx = r.centerX()
        val apexY = r.bottom - u * 0.12f
        val stroke = (u * 0.16f).coerceAtLeast(1.2f)
        iconPaint.style = Paint.Style.STROKE
        iconPaint.strokeCap = Paint.Cap.BUTT
        iconPaint.strokeWidth = stroke
        iconPaint.color = color
        for (mul in floatArrayOf(0.32f, 0.56f, 0.80f)) {
            val rad = u * mul
            auxRect.set(cx - rad, apexY - rad, cx + rad, apexY + rad)
            canvas.drawArc(auxRect, -135f, 90f, false, iconPaint)
        }
        iconPaint.style = Paint.Style.FILL
        canvas.drawCircle(cx, apexY, stroke * 0.65f, iconPaint)
    }

    private fun drawStockMobileSignal(canvas: Canvas, r: RectF, color: Int) {
        val pad = r.height() * 0.08f
        val left = r.left
        val right = r.right
        val top = r.top + pad
        val bottom = r.bottom - pad

        // Dimmed background triangle wedge
        glyphPath.reset()
        glyphPath.moveTo(left, bottom)
        glyphPath.lineTo(right, bottom)
        glyphPath.lineTo(right, top)
        glyphPath.close()
        iconPaint.style = Paint.Style.FILL
        iconPaint.color = scaleAlpha(color, 0.34f)
        canvas.drawPath(glyphPath, iconPaint)

        // 3/4 filled wedge
        val fillRight = left + (right - left) * 0.75f
        val fillTop = bottom - (bottom - top) * 0.75f
        glyphPath.reset()
        glyphPath.moveTo(left, bottom)
        glyphPath.lineTo(fillRight, bottom)
        glyphPath.lineTo(fillRight, fillTop)
        glyphPath.close()
        iconPaint.color = color
        canvas.drawPath(glyphPath, iconPaint)
    }

    private fun drawStockVpn(canvas: Canvas, r: RectF, color: Int) {
        val s = min(r.width(), r.height())
        val cx = r.centerX()
        val cy = r.centerY()
        val stroke = (s * 0.14f).coerceAtLeast(1.1f)
        iconPaint.style = Paint.Style.STROKE
        iconPaint.strokeCap = Paint.Cap.BUTT
        iconPaint.strokeWidth = stroke
        iconPaint.color = color
        canvas.drawCircle(cx - s * 0.24f, cy, s * 0.20f, iconPaint)
        canvas.drawLine(cx - s * 0.04f, cy, cx + s * 0.44f, cy, iconPaint)
        canvas.drawLine(cx + s * 0.24f, cy, cx + s * 0.24f, cy + s * 0.20f, iconPaint)
        canvas.drawLine(cx + s * 0.39f, cy, cx + s * 0.39f, cy + s * 0.16f, iconPaint)
    }

    private fun drawStockAlarm(canvas: Canvas, r: RectF, color: Int) {
        val s = min(r.width(), r.height())
        val cx = r.centerX()
        val cy = r.centerY()
        val rad = s * 0.36f
        val stroke = (s * 0.11f).coerceAtLeast(1f)
        iconPaint.style = Paint.Style.STROKE
        iconPaint.strokeCap = Paint.Cap.ROUND
        iconPaint.strokeWidth = stroke
        iconPaint.color = color
        canvas.drawCircle(cx, cy, rad, iconPaint)
        canvas.drawLine(cx, cy, cx, cy - rad * 0.56f, iconPaint)
        canvas.drawLine(cx, cy, cx + rad * 0.40f, cy + rad * 0.16f, iconPaint)
    }

    private fun scaleAlpha(argb: Int, factor: Float): Int {
        val a = ((argb ushr 24) * factor + 0.5f).toInt().coerceIn(0, 255)
        return (argb and 0x00FFFFFF) or (a shl 24)
    }

    companion object {
        private val FALLBACK_TILE_COLORS = intArrayOf(
            0xFF0A84FF.toInt(),
            0xFF34C759.toInt(),
            0xFFFF9F0A.toInt(),
            0xFFFF375F.toInt(),
            0xFFAF52DE.toInt(),
            0xFF30B0C7.toInt(),
        )
    }
}

@Composable
fun StatusBarScreen(
    state: GlassUiState,
    previewIcons: List<PreviewIcon>,
    vm: GlassViewModel,
    onBack: () -> Unit,
) {
    var darkBar by rememberSaveable { mutableStateOf(state.editingDark) }
    val style = state.config.statusBar

    Column(Modifier.fillMaxSize()) {
        StudioTopBar(L("Notification bar"), onBack) {
            FilterChip(
                selected = darkBar,
                onClick = { darkBar = !darkBar },
                label = {
                    Text(if (darkBar) "☾ ${L("Dark bar")}" else "☀ ${L("Light bar")}", maxLines = 1)
                },
                modifier = Modifier.padding(end = 12.dp),
            )
        }

        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 8.dp)
                .height(76.dp)
                .clip(RoundedCornerShape(22.dp)),
        ) {
            StatusBarPreviewStrip(
                style = style,
                previewIcons = previewIcons,
                wallpaper = state.wallpaper,
                darkBar = darkBar,
                modifier = Modifier.fillMaxSize(),
            )
        }

        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 40.dp)) {
            item { SectionLabel(L("Notification icons")) }
            item {
                GroupCard {
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(16.dp)) {
                        val modes = listOf(
                            NotifIconMode.SYSTEM to L("System default"),
                            NotifIconMode.APP_ICON to L("App icons"),
                            NotifIconMode.MONOCOLOR to L("Monocolor"),
                        )
                        modes.forEachIndexed { index, (mode, label) ->
                            SegmentedButton(
                                selected = style.notifIconMode == mode,
                                onClick = { vm.setStatusBar { copy(notifIconMode = mode) } },
                                shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                            ) { Text(label, maxLines = 1) }
                        }
                    }
                    if (style.notifIconMode == NotifIconMode.MONOCOLOR) {
                        RowDivider()
                        Text(
                            L("Tint applies to all status bar icons and text, including the clock."),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
                        )
                        IconToneControls(style.mono.tone) { vm.setStatusBar { copy(mono = mono.copy(tone = it)) } }
                        TintControls(
                            style.mono, listOf(state.systemAccent) + state.wallpaperColours,
                            onHue = { vm.setStatusBar { copy(mono = mono.withHue(it)) } },
                            onSaturation = { vm.setStatusBar { copy(mono = mono.withSaturation(it)) } },
                            onTint = { vm.setStatusBar { copy(mono = mono.withTint(it)) } },
                            onIntensity = { vm.setStatusBar { copy(mono = mono.copy(tintIntensity = it)) } },
                            foreground = true,
                        )
                    }
                    RowDivider()
                    SettingRow(
                        title = L("Background panels"),
                        subtitle = L("Rounded plate behind each notification icon"),
                        checked = style.notifPanel,
                        onCheckedChange = { vm.setStatusBar { copy(notifPanel = it) } },
                    )
                }
            }

            item { SectionLabel(L("Icon limit")) }
            item {
                GroupCard {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val isCustom = style.maxNotifIcons > 0 && style.maxNotifIcons != 3 && style.maxNotifIcons != 5
                        FilterChip(
                            selected = style.maxNotifIcons == StatusBarStyle.MAX_SYSTEM,
                            onClick = { vm.setStatusBar { copy(maxNotifIcons = StatusBarStyle.MAX_SYSTEM) } },
                            label = { Text(L("System"), maxLines = 1) },
                        )
                        FilterChip(
                            selected = style.maxNotifIcons == StatusBarStyle.MAX_NONE,
                            onClick = { vm.setStatusBar { copy(maxNotifIcons = StatusBarStyle.MAX_NONE) } },
                            label = { Text("0", maxLines = 1) },
                        )
                        FilterChip(
                            selected = style.maxNotifIcons == 3,
                            onClick = { vm.setStatusBar { copy(maxNotifIcons = 3) } },
                            label = { Text("3", maxLines = 1) },
                        )
                        FilterChip(
                            selected = style.maxNotifIcons == 5,
                            onClick = { vm.setStatusBar { copy(maxNotifIcons = 5) } },
                            label = { Text("5", maxLines = 1) },
                        )
                        FilterChip(
                            selected = isCustom,
                            onClick = {
                                vm.setStatusBar {
                                    copy(maxNotifIcons = if (maxNotifIcons > 0) maxNotifIcons else 4)
                                }
                            },
                            label = { Text(L("Custom"), maxLines = 1) },
                        )
                    }

                    if (style.maxNotifIcons > 0) {
                        RowDivider()
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, top = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(L("Icon limit"), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                if (style.maxNotifIcons == 1) L("1 icon") else L("%d icons").format(style.maxNotifIcons),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        GlassIntSlider(
                            value = style.maxNotifIcons,
                            onValueChange = { n -> vm.setStatusBar { copy(maxNotifIcons = n) } },
                            range = 1..StatusBarStyle.MAX_CUSTOM,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
            item {
                Text(
                    L("Shows three dots (…) when there are more notifications than the limit."),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                )
            }

            item { SectionLabel(L("Shadows")) }
            item {
                GroupCard {
                    ShadowSlider(L("Notification icons"), style.iconShadow) { vm.setStatusBar { copy(iconShadow = it) } }
                    RowDivider()
                    ShadowSlider(L("Clock and text"), style.textShadow) { vm.setStatusBar { copy(textShadow = it) } }
                    RowDivider()
                    ShadowSlider(L("Status indicators"), style.indicatorShadow) { vm.setStatusBar { copy(indicatorShadow = it) } }
                }
            }

            item { SectionLabel(L("iOS style")) }
            item {
                GroupCard {
                    SettingRow(
                        title = L("iOS-style status bar icons"),
                        subtitle = L("Redraw signal, Wi-Fi, battery, VPN, alarm and system icons in iOS style"),
                        checked = style.iosStyleIcons,
                        onCheckedChange = { vm.setStatusBar { copy(iosStyleIcons = it) } },
                    )
                    if (style.iosStyleIcons) {
                        RowDivider()
                        Row(
                            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(L("Symbol weight"), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                style.symbolWeight.toString(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        GlassIntSlider(
                            value = style.symbolWeight,
                            onValueChange = { n ->
                                if (n != style.symbolWeight) vm.setStatusBar { copy(symbolWeight = n) }
                            },
                            range = StatusBarStyle.WEIGHTS,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }

            if (style.isActive) {
                item {
                    Box(
                        Modifier.fillMaxWidth().padding(top = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        TextButton(onClick = { vm.setStatusBar { StatusBarStyle() } }) {
                            Text(L("Reset to system defaults"))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShadowSlider(label: String, value: Int, change: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text("$value%", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        GlassIntSlider(value = value, onValueChange = { if (it != value) change(it) },
            range = 0..100, modifier = Modifier.fillMaxWidth())
    }
}
