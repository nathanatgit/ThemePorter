package dev.nebula.glass

import android.graphics.BlendMode
import android.graphics.BlendModeColorFilter
import android.graphics.RenderEffect
import android.graphics.Shader

/** Compose the unmodified foreground over a soft, offset copy of its alpha mask. */
object StatusBarShadow {
    fun effect(strength: Int, density: Float, foreground: RenderEffect? = null): RenderEffect? {
        if (strength <= 0) return foreground
        val alpha = (strength.coerceAtMost(100) * 255 + 50) / 100
        val mask = RenderEffect.createColorFilterEffect(BlendModeColorFilter(alpha shl 24, BlendMode.SRC_IN))
        val radius = 1.35f * density
        val blur = RenderEffect.createBlurEffect(radius, radius, mask, Shader.TileMode.DECAL)
        return RenderEffect.createBlendModeEffect(
            RenderEffect.createOffsetEffect(0f, 0.8f * density, blur),
            foreground ?: RenderEffect.createOffsetEffect(0f, 0f),
            BlendMode.SRC_OVER,
        )
    }
}
