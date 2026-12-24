package dev.nebula.glass

import android.graphics.Bitmap
import kotlin.math.roundToInt

/** Bitmap operations shared by the settings preview and the launcher, run off the drawing thread. */
object IconCurve {
    fun apply(source: Bitmap, curve: GrayscaleCurve): Bitmap {
        if (curve.isIdentity) return source
        val bitmap = source.copy(Bitmap.Config.ARGB_8888, true) ?: error("Cannot copy icon bitmap")
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val lut = curve.lut()
        for (i in pixels.indices) if (pixels[i] ushr 24 != 0) pixels[i] = GrayscaleCurve.mapArgb(pixels[i], lut)
        bitmap.setPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return bitmap
    }

    fun histogram(bitmap: Bitmap): IntArray {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val bins = IntArray(256)
        for (pixel in pixels) {
            if (pixel ushr 24 < 16) continue
            val gray = (((pixel ushr 16) and 255) * 0.2126f + ((pixel ushr 8) and 255) * 0.7152f +
                (pixel and 255) * 0.0722f).roundToInt().coerceIn(0, 255)
            bins[gray]++
        }
        return bins
    }
}
