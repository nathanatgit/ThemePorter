package com.nathanhanapps.nebulaThemePorter.render

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

object Bitmaps {
    private val filterPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    fun decode(bytes: ByteArray, maxSize: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSize) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        if (decoded.config == Bitmap.Config.ARGB_8888) return decoded
        return decoded.copy(Bitmap.Config.ARGB_8888, false).also { decoded.recycle() }
    }

    fun png(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().use { out ->
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        out.toByteArray()
    }

    fun square(size: Int): Bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)

    /**
     * Rasterizes a drawable (an installed app's own icon) into a size x size bitmap. An [AdaptiveIconDrawable]'s
     * layers are drawn directly, skipping its own `draw()`, so the platform mask is not baked in; with
     * [includeBackground] false only the foreground glyph is kept.
     */
    fun fromDrawable(drawable: Drawable, size: Int, includeBackground: Boolean = false): Bitmap {
        val adaptive = drawable as? AdaptiveIconDrawable
        if (adaptive == null) {
            val out = square(size)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(Canvas(out))
            return out
        }
        // Layers are drawn on a canvas (1 + 2 * extraInsetFraction) times the visible size; crop back to it.
        val outer = (size * (1f + 2f * AdaptiveIconDrawable.getExtraInsetFraction())).roundToInt().coerceAtLeast(size)
        val raw = square(outer)
        val canvas = Canvas(raw)
        if (includeBackground) {
            adaptive.background?.let {
                it.setBounds(0, 0, outer, outer)
                it.draw(canvas)
            }
        }
        adaptive.foreground.setBounds(0, 0, outer, outer)
        adaptive.foreground.draw(canvas)
        val inset = (outer - size) / 2
        return Bitmap.createBitmap(raw, inset, inset, size, size)
    }

    /** Draws [src] into a size x size canvas, preserving aspect ratio, occupying [fraction] of the side. */
    fun fit(src: Bitmap, size: Int, fraction: Float = 1f): Bitmap {
        val out = square(size)
        val scale = size * fraction / max(src.width, src.height)
        val w = src.width * scale
        val h = src.height * scale
        Canvas(out).drawBitmap(src, null, RectF((size - w) / 2f, (size - h) / 2f, (size + w) / 2f, (size + h) / 2f), filterPaint)
        return out
    }

    fun alphaBounds(src: Bitmap, threshold: Int = 12): Rect? {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        var left = w
        var top = h
        var right = -1
        var bottom = -1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if ((pixels[row + x] ushr 24) > threshold) {
                    if (x < left) left = x
                    if (x > right) right = x
                    if (y < top) top = y
                    bottom = y
                }
            }
        }
        return if (right < 0) null else Rect(left, top, right + 1, bottom + 1)
    }
}
