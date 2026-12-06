package dev.nebula.glass.ui

import android.graphics.Color

/** Colour helpers shared by the settings app. All colours are opaque RGB. */
object Palette {
    fun rgb(c: Int) = c or 0xFF000000.toInt()
    fun hex(c: Int) = String.format("#%06X", c and 0xFFFFFF)
    fun alpha(c: Int, a: Float) = Color.argb((a * 255).toInt(), Color.red(c), Color.green(c), Color.blue(c))
}
