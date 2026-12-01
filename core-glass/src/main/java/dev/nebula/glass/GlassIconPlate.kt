package dev.nebula.glass

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.SweepGradient
import org.json.JSONObject
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Shared optical specification for "Glassify Icons" — consumed by both Mode A (.zmtp offline baked
 * plates in :core-porter) and Mode B (preview / live Xposed icon plates).
 */
data class GlassIconSpec(
    val frost: Int = 100,
    val glow: Int = 100,
    val glowAngle: Int = GlobalStyle.DEFAULT_GLOW_ANGLE,
    val bodyAlpha: Int = 46,
    val tinted: Boolean = false,
    val tintColor: Int = 0xFFFFFFFF.toInt(),
    val edgeColor: Int = 0xFFFFFFFF.toInt(),
    val glowColor: Int = 0xFFFFFFFF.toInt(),
    val wallpaperBacked: Boolean = true,
    val backingColor: Int = 0xFF2B3550.toInt(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("frost", frost)
        .put("glow", glow)
        .put("glowAngle", glowAngle)
        .put("bodyAlpha", bodyAlpha)
        .put("tinted", tinted)
        .put("tintColor", tintColor)
        .put("edgeColor", edgeColor)
        .put("glowColor", glowColor)
        .put("wallpaperBacked", wallpaperBacked)
        .put("backingColor", backingColor)

    companion object {
        fun fromJson(o: JSONObject?): GlassIconSpec {
            o ?: return GlassIconSpec()
            val d = GlassIconSpec()
            val rawAngle = o.optInt("glowAngle", d.glowAngle)
            return GlassIconSpec(
                frost = o.optInt("frost", d.frost).coerceIn(0, GlobalStyle.MAX_FROST),
                glow = o.optInt("glow", d.glow).coerceIn(0, GlobalStyle.MAX_GLOW),
                glowAngle = ((rawAngle % 360) + 360) % 360,
                bodyAlpha = o.optInt("bodyAlpha", d.bodyAlpha).coerceIn(15, 95),
                tinted = o.optBoolean("tinted", d.tinted),
                tintColor = o.optInt("tintColor", d.tintColor) or 0xFF000000.toInt(),
                edgeColor = o.optInt("edgeColor", d.edgeColor) or 0xFF000000.toInt(),
                glowColor = o.optInt("glowColor", d.glowColor) or 0xFF000000.toInt(),
                wallpaperBacked = o.optBoolean("wallpaperBacked", d.wallpaperBacked),
                backingColor = o.optInt("backingColor", d.backingColor) or 0xFF000000.toInt(),
            )
        }

        fun fromGlobalStyle(
            g: GlobalStyle,
            backingColor: Int = 0xFF2B3550.toInt(),
            wallpaperBacked: Boolean = true,
        ): GlassIconSpec = GlassIconSpec(
            frost = g.frost,
            glow = g.glow,
            glowAngle = g.glowAngle,
            bodyAlpha = if (g.tinted) (30 + (g.intensity * 0.45f).roundToInt()).coerceIn(15, 95) else 46,
            tinted = g.tinted && g.color != GlassStyle.AUTO,
            tintColor = if (g.color != GlassStyle.AUTO) g.color or 0xFF000000.toInt() else 0xFFFFFFFF.toInt(),
            edgeColor = if (g.edgeColor != GlassStyle.AUTO) g.edgeColor or 0xFF000000.toInt() else 0xFFFFFFFF.toInt(),
            glowColor = if (g.glowColor != GlassStyle.AUTO) g.glowColor or 0xFF000000.toInt() else 0xFFFFFFFF.toInt(),
            wallpaperBacked = wallpaperBacked,
            backingColor = backingColor or 0xFF000000.toInt(),
        )
    }
}

/**
 * Pure Android Canvas renderer that produces frosted, directional two-lobe rim-lit Liquid Glass
 * icon plates along any arbitrary icon shape path (squircle, circle, cookie, clover, etc.).
 */
object GlassIconPlate {

    /**
     * Compass angle (0° = Top, 90° = Right, 300° = Upper-Left) to light travel vector (x, y),
     * matching [GlassStyle.lightX] / [GlassStyle.lightY].
     */
    fun lightVector(glowAngle: Int): Pair<Float, Float> {
        val rad = Math.toRadians((((glowAngle % 360) + 360) % 360).toDouble())
        return (-sin(rad)).toFloat() to cos(rad).toFloat()
    }

    fun render(
        size: Int,
        outline: Path,
        insetOutline: (insetPx: Float) -> Path,
        spec: GlassIconSpec,
    ): Bitmap {
        val s = size.coerceAtLeast(1)
        val plate = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(plate)
        val f = s.toFloat()
        val half = f * 0.5f
        val (lx, ly) = lightVector(spec.glowAngle)
        val specular = (spec.glow / 100f).coerceIn(0f, 3f)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        // 1. Optional tonal backing (ensures glass depth even if launcher composites over black).
        if (spec.wallpaperBacked) {
            val baseLit = StudioPaletteSync.tonedRgb(spec.backingColor, 0.22f, 0.34f)
            val baseDeep = StudioPaletteSync.tonedRgb(spec.backingColor, 0.10f, 0.19f)
            paint.shader = LinearGradient(
                half - lx * half, half - ly * half,
                half + lx * half, half + ly * half,
                baseLit, baseDeep, Shader.TileMode.CLAMP,
            )
            c.drawPath(outline, paint)
            paint.shader = null
        }

        // 2. Frosted body wash.
        val bodyBase = if (spec.tinted) spec.tintColor else 0xFFFFFFFF.toInt()
        val frostScale = (0.65f + 0.35f * (spec.frost / 100f)).coerceIn(0.25f, 1.45f)
        val bodyA = ((spec.bodyAlpha / 100f) * frostScale * 255f).roundToInt().coerceIn(18, 242)
        paint.color = Color.argb(bodyA, Color.red(bodyBase), Color.green(bodyBase), Color.blue(bodyBase))
        c.drawPath(outline, paint)

        if (specular > 0f) {
            val gr = Color.red(spec.glowColor)
            val gg = Color.green(spec.glowColor)
            val gb = Color.blue(spec.glowColor)
            val er = Color.red(spec.edgeColor)
            val eg = Color.green(spec.edgeColor)
            val eb = Color.blue(spec.edgeColor)
            val customGlow = (spec.glowColor and 0x00FFFFFF) != 0x00FFFFFF
            val customEdge = (spec.edgeColor and 0x00FFFFFF) != 0x00FFFFFF

            // 3. Directional inner sheen & opposite-side bevel shadow.
            val sheenA = ((if (customGlow) 0x56 else 0x2E) * specular).roundToInt().coerceIn(0, 235)
            paint.shader = LinearGradient(
                half - lx * half, half - ly * half,
                half + lx * 0.45f * half, half + ly * 0.45f * half,
                intArrayOf(Color.argb(sheenA, gr, gg, gb), Color.argb(0, gr, gg, gb), 0x24000000),
                floatArrayOf(0f, 0.58f, 1f),
                Shader.TileMode.CLAMP,
            )
            c.drawPath(outline, paint)
            paint.shader = null

            // 4. Two-lobe inward rim bloom.
            val litDeg = Math.toDegrees(atan2(-ly.toDouble(), -lx.toDouble())).toFloat()
            val gPeak = ((if (customGlow) 0x52 else 0x22) * specular).roundToInt().coerceIn(0, 225)
            val gLow = ((if (customGlow) 0x1A else 0x08) * specular).roundToInt().coerceIn(0, 165)
            val glowSweep = SweepGradient(
                half, half,
                intArrayOf(
                    Color.argb(gPeak, gr, gg, gb), Color.argb(gLow, gr, gg, gb), Color.argb(gLow, gr, gg, gb),
                    Color.argb(gPeak, gr, gg, gb), Color.argb(gLow, gr, gg, gb), Color.argb(gLow, gr, gg, gb),
                    Color.argb(gPeak, gr, gg, gb),
                ),
                floatArrayOf(0f, 0.16f, 0.34f, 0.5f, 0.66f, 0.84f, 1f),
            )
            val rot = Matrix().apply { setRotate(litDeg, half, half) }
            glowSweep.setLocalMatrix(rot)

            val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                shader = glowSweep
            }
            c.save()
            c.clipPath(outline)
            for (frac in GLOW_WIDTH_FRACTIONS) {
                rimPaint.strokeWidth = (f * frac).coerceAtLeast(2f)
                c.drawPath(outline, rimPaint)
            }
            c.restore()

            // 5. Crisp two-lobe specular hairline rim inset inside the outline.
            val sw = (f * (if (customEdge) 0.016f else 0.013f)).coerceAtLeast(1.5f)
            val rimPath = insetOutline(sw * 0.5f)
            val peak = ((if (customEdge) 0xF0 else 0xD8) * specular).roundToInt().coerceIn(0, 255)
            val low = ((if (customEdge) 0x56 else 0x2E) * specular).roundToInt().coerceIn(0, 255)
            val edgeSweep = SweepGradient(
                half, half,
                intArrayOf(
                    Color.argb(peak, er, eg, eb), Color.argb(low, er, eg, eb), Color.argb(low, er, eg, eb),
                    Color.argb(peak, er, eg, eb), Color.argb(low, er, eg, eb), Color.argb(low, er, eg, eb),
                    Color.argb(peak, er, eg, eb),
                ),
                floatArrayOf(0f, 0.16f, 0.34f, 0.5f, 0.66f, 0.84f, 1f),
            )
            edgeSweep.setLocalMatrix(rot)
            rimPaint.shader = edgeSweep
            rimPaint.strokeWidth = sw
            c.drawPath(rimPath, rimPaint)
        }

        // 6. Anti-aliased silhouette clip so outer edges stay razor-smooth after clipPath/strokes.
        val mask = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        Canvas(mask).drawPath(outline, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF000000.toInt() })
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
        c.drawBitmap(mask, 0f, 0f, maskPaint)
        mask.recycle()
        return plate
    }

    private val GLOW_WIDTH_FRACTIONS = floatArrayOf(0.026f, 0.055f, 0.092f, 0.138f)
}
