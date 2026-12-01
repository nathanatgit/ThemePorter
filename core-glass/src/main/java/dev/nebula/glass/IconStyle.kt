package dev.nebula.glass

import org.json.JSONObject

/** iOS-style home-screen icon appearance. */
enum class IconAppearance(val key: String) {
    /** The icon as the source (or the launcher) draws it. */
    DEFAULT("default"),

    /** Glyph on a dark plate; white glyphs take the app's own colour. */
    DARK("dark"),

    /** Glyph only, over a live Liquid Glass plate. */
    CLEAR("clear"),

    /** Monochrome glyph in the tint colour. */
    TINTED("tinted");

    companion object {
        fun of(key: String?) = values().firstOrNull { it.key == key } ?: DEFAULT
    }
}

/** Light / dark variant of [IconAppearance.CLEAR] and [IconAppearance.TINTED]. */
enum class IconTone(val key: String) {
    AUTO("auto"),
    LIGHT("light"),
    DARK("dark");

    fun dark(night: Boolean) = when (this) {
        AUTO -> night
        LIGHT -> false
        DARK -> true
    }

    companion object {
        fun of(key: String?) = values().firstOrNull { it.key == key } ?: AUTO
    }
}

/** What actually gets drawn once [IconTone] has been resolved against the current day/night mode. */
enum class IconRender { DEFAULT, DARK, CLEAR_LIGHT, CLEAR_DARK, TINTED_LIGHT, TINTED_DARK;

    val isClear get() = this == CLEAR_LIGHT || this == CLEAR_DARK
}

/**
 * An imported icon set the app has written to its icon cache. [version] changes on every re-import so the
 * launcher knows to reload. [id] is the cache folder name.
 */
data class IconSourceRef(
    val id: String,
    val label: String,
    val kind: String,
    val count: Int,
    val version: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("label", label).put("kind", kind).put("count", count).put("version", version)

    companion object {
        const val KIND_PACK = "pack"
        const val KIND_MTZ = "mtz"
        const val KIND_ZMTP = "zmtp"

        fun fromJson(o: JSONObject?): IconSourceRef? {
            o ?: return null
            val id = o.optString("id", "")
            if (id.isEmpty() || !id.matches(Regex("[A-Za-z0-9_-]{1,64}"))) return null
            return IconSourceRef(
                id = id,
                label = o.optString("label", id).take(80),
                kind = o.optString("kind", KIND_PACK),
                count = o.optInt("count", 0).coerceAtLeast(0),
                version = o.optLong("version", 0L),
            )
        }
    }
}

/**
 * Outline and size of restyled icons. [corner] is the corner radius as a percentage of the icon side (0 = square,
 * 50 = circle) or [ORIGINAL] for the launcher's own outline; [smooth] uses G2 continuous corners ([SmoothCorners]);
 * [scale] is the icon size in percent.
 */
data class IconShape(val corner: Int = ORIGINAL, val smooth: Boolean = true, val scale: Int = 100) {
    /** Nothing to reshape: Default icons can be drawn exactly as the launcher has them. */
    val isDefault get() = corner == ORIGINAL && scale == 100

    fun radius(side: Float): Float = if (corner == ORIGINAL) side * ORIGINAL_FRACTION else side * corner / 100f

    val smoothing: Float get() = if (corner != ORIGINAL && smooth) SmoothCorners.IOS_SMOOTHING else 0f

    fun path(rect: android.graphics.RectF): android.graphics.Path =
        SmoothCorners.path(rect, radius(minOf(rect.width(), rect.height())), smoothing)

    companion object {
        const val ORIGINAL = -1
        const val MAX_CORNER = 50
        const val MIN_SCALE = 70
        const val MAX_SCALE = 130
        /** The rounded outline used when the launcher's own is kept (close to Nubia's default icon shape). */
        const val ORIGINAL_FRACTION = 0.235f
    }
}

/** The home-screen icon look. Part of [GlassConfig]; edited in the app and in the launcher's own editor. */
data class IconStyle(
    val appearance: IconAppearance = IconAppearance.DEFAULT,
    val tone: IconTone = IconTone.AUTO,
    /** Opaque RGB used by [IconAppearance.TINTED]. */
    val tint: Int = DEFAULT_TINT,
    /** Imported icon set used instead of the launcher's own icons, where it has one. */
    val source: IconSourceRef? = null,
    /**
     * Separate icon-source artwork from its background with [IconSegmenter] (icon packs ship flat bitmaps), so it
     * gets the layered Dark / Clear / Tinted treatment. Stock icons use their real adaptive layers either way.
     */
    val forceSeparate: Boolean = true,
    val shape: IconShape = IconShape(),
    /**
     * The tint's hue in degrees, kept on its own: HSV hue is undefined for greys and unstable near them, so deriving
     * it back from [tint] made the saturation slider drag the hue around.
     */
    val hue: Float = hueOf(DEFAULT_TINT),
    /**
     * Tinted glyph (foreground) colour, opaque RGB, or [FOLLOW] for a pale shade of [tint] (the iOS two-tone).
     * Its hue is kept in [glyphHue] for the same reason as [hue].
     */
    val glyphTint: Int = FOLLOW,
    val glyphHue: Float = hueOf(DEFAULT_TINT),
    /**
     * The thin dark ring around the glyph (Dark, Clear, Tinted): [glyphOutlineFollows] takes the App icons glass
     * look's outline; otherwise [glyphOutline] (percent, 0 = off) and [glyphOutlineWidth] (tenths of a dp).
     */
    val glyphOutlineFollows: Boolean = true,
    val glyphOutline: Int = GlobalStyle.DEFAULT_OUTLINE,
    val glyphOutlineWidth: Int = GlobalStyle.DEFAULT_OUTLINE_WIDTH,
    /** Tinted only: 0..100 % of the tint over the icon's own colours (100 = fully tinted, 0 = original colours). */
    val tintIntensity: Int = 100,
) {
    /** Glyph ring (strength, thickness dp) for an App icons glass [look]. */
    fun glyphHalo(look: GlassStyle): Pair<Float, Float> =
        if (glyphOutlineFollows) look.outline to look.outlineWidthDp else glyphOutline / 100f to glyphOutlineWidth / 10f

    /** Tint saturation 0..1, as the sliders show it. */
    val saturation: Float get() = hsvSaturation(tint)

    /** The glyph follows the plate tint. */
    val glyphFollows: Boolean get() = glyphTint == FOLLOW

    /** Glyph saturation 0..1 (0 = white glyph). */
    val glyphSaturation: Float get() = if (glyphFollows) 0f else hsvSaturation(glyphTint)

    /** Own glyph colour on or off; switching on starts from a white glyph in the plate's hue. */
    fun withGlyphOwn(own: Boolean): IconStyle =
        if (!own) copy(glyphTint = FOLLOW) else if (!glyphFollows) this else copy(glyphTint = hsv(hue, 0f, 1f), glyphHue = hue)

    fun withGlyphHue(h: Float): IconStyle {
        val hh = ((h % 360f) + 360f) % 360f
        return copy(glyphHue = hh, glyphTint = hsv(hh, glyphSaturation, 1f))
    }

    fun withGlyphSaturation(s: Float): IconStyle = copy(glyphTint = hsv(glyphHue, s, 1f))

    /** Same hue, new saturation (0..1). */
    fun withSaturation(s: Float): IconStyle = copy(tint = hsv(hue, s, hsvValue(tint).coerceAtLeast(MIN_VALUE)))

    /** New hue (degrees), same saturation. */
    fun withHue(h: Float): IconStyle {
        val hh = ((h % 360f) + 360f) % 360f
        return copy(hue = hh, tint = hsv(hh, hsvSaturation(tint), hsvValue(tint).coerceAtLeast(MIN_VALUE)))
    }

    /** A picked colour (swatch, wallpaper): its own hue, unless it is grey and has none. */
    fun withTint(rgb: Int): IconStyle {
        val c = rgb or 0xFF000000.toInt()
        return copy(tint = c, hue = if (hsvSaturation(c) > 0.02f) hueOf(c) else hue)
    }

    /** Whether the launcher has anything to change at all. */
    val isActive get() = appearance != IconAppearance.DEFAULT || source != null || !shape.isDefault

    fun render(night: Boolean): IconRender = when (appearance) {
        IconAppearance.DEFAULT -> IconRender.DEFAULT
        IconAppearance.DARK -> IconRender.DARK
        IconAppearance.CLEAR -> if (tone.dark(night)) IconRender.CLEAR_DARK else IconRender.CLEAR_LIGHT
        IconAppearance.TINTED -> if (tone.dark(night)) IconRender.TINTED_DARK else IconRender.TINTED_LIGHT
    }

    /** Changes whenever the pixels of a restyled icon would change; used as a cache key. */
    fun renderKey(night: Boolean): String = "${render(night)}:${Integer.toHexString(tint)}:${Integer.toHexString(glyphTint)}:${source?.id}:${source?.version}:$forceSeparate:${shape.corner}:${shape.smooth}:${shape.scale}:$tintIntensity"

    fun toJson(): JSONObject = JSONObject()
        .put("appearance", appearance.key)
        .put("tone", tone.key)
        .put("tint", tint)
        .put("hue", hue.toDouble())
        .put("glyphTint", glyphTint)
        .put("glyphHue", glyphHue.toDouble())
        .put("glyphOutlineFollows", glyphOutlineFollows)
        .put("glyphOutline", glyphOutline)
        .put("glyphOutlineWidth", glyphOutlineWidth)
        .put("tintIntensity", tintIntensity)
        .put("separate", forceSeparate)
        .put("corner", shape.corner)
        .put("smooth", shape.smooth)
        .put("scale", shape.scale)
        .also { o -> source?.let { o.put("source", it.toJson()) } }

    companion object {
        const val KEY = "icons"
        const val CALL_SAVE = "saveIcons"
        const val DEFAULT_TINT = 0xFF5B8DEF.toInt()
        /** Tints never go darker than this HSV value, so Tinted icons keep some colour. */
        const val MIN_VALUE = 0.55f
        /** [glyphTint] value meaning "derive the glyph from the plate tint" (never a valid opaque colour). */
        const val FOLLOW = 0

        // Pure HSV helpers (no android.graphics.Color), so this stays JVM-testable.
        fun hueOf(rgb: Int): Float = FloatArray(3).also { GlyphMath.rgbToHsl(rgb, it) }[0]

        fun hsvValue(rgb: Int): Float = maxOf((rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF) / 255f

        fun hsvSaturation(rgb: Int): Float {
            val mx = maxOf((rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF)
            val mn = minOf((rgb shr 16) and 0xFF, (rgb shr 8) and 0xFF, rgb and 0xFF)
            return if (mx == 0) 0f else (mx - mn) / mx.toFloat()
        }

        fun hsv(h: Float, s: Float, v: Float): Int {
            val hh = ((h % 360f) + 360f) % 360f / 60f
            val c = v * s.coerceIn(0f, 1f)
            val x = c * (1f - kotlin.math.abs(hh % 2f - 1f))
            val (r, g, b) = when (hh.toInt()) {
                0 -> Triple(c, x, 0f); 1 -> Triple(x, c, 0f); 2 -> Triple(0f, c, x)
                3 -> Triple(0f, x, c); 4 -> Triple(x, 0f, c); else -> Triple(c, 0f, x)
            }
            val m = v - c
            fun ch(f: Float) = ((f + m) * 255f).let { kotlin.math.round(it).toInt() }.coerceIn(0, 255)
            return (0xFF shl 24) or (ch(r) shl 16) or (ch(g) shl 8) or ch(b)
        }

        fun fromJson(o: JSONObject?): IconStyle {
            o ?: return IconStyle()
            return IconStyle(
                appearance = IconAppearance.of(o.optString("appearance")),
                tone = IconTone.of(o.optString("tone")),
                tint = (o.optInt("tint", DEFAULT_TINT) or 0xFF000000.toInt()),
                // Older saves have only the colour: take its hue once.
                hue = if (o.has("hue")) o.optDouble("hue").toFloat().coerceIn(0f, 360f) else hueOf(o.optInt("tint", DEFAULT_TINT) or 0xFF000000.toInt()),
                glyphTint = o.optInt("glyphTint", FOLLOW).let { if (it == FOLLOW) FOLLOW else it or 0xFF000000.toInt() },
                glyphHue = o.optDouble("glyphHue", 0.0).toFloat().coerceIn(0f, 360f),
                glyphOutlineFollows = o.optBoolean("glyphOutlineFollows", true),
                glyphOutline = o.optInt("glyphOutline", GlobalStyle.DEFAULT_OUTLINE).coerceIn(0, GlobalStyle.MAX_OUTLINE),
                glyphOutlineWidth = o.optInt("glyphOutlineWidth", GlobalStyle.DEFAULT_OUTLINE_WIDTH)
                    .coerceIn(GlobalStyle.MIN_OUTLINE_WIDTH, GlobalStyle.MAX_OUTLINE_WIDTH),
                tintIntensity = o.optInt("tintIntensity", 100).coerceIn(0, 100),
                source = IconSourceRef.fromJson(o.optJSONObject("source")),
                forceSeparate = o.optBoolean("separate", true),
                shape = IconShape(
                    corner = o.optInt("corner", IconShape.ORIGINAL).let { if (it < 0) IconShape.ORIGINAL else it.coerceAtMost(IconShape.MAX_CORNER) },
                    smooth = o.optBoolean("smooth", true),
                    scale = o.optInt("scale", 100).coerceIn(IconShape.MIN_SCALE, IconShape.MAX_SCALE),
                ),
            )
        }
    }
}
