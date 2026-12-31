package dev.nebula.glass

import org.json.JSONObject

/** How notification icons are rendered in the status bar. */
enum class NotifIconMode(val key: String) {
    /** Keep the system's stock status bar notification icons. */
    SYSTEM("system"),

    /** Show each notification app's launcher icon. */
    APP_ICON("app_icon"),

    /** Render monochrome status bar notification glyphs. */
    MONOCOLOR("monocolor");

    companion object {
        fun of(key: String?) = values().firstOrNull { it.key == key } ?: SYSTEM
    }
}

/** Status bar notification & system icon customization settings. Stored under [KEY] in [GlassConfig]. */
data class StatusBarStyle(
    val notifIconMode: NotifIconMode = NotifIconMode.SYSTEM,
    val notifPanel: Boolean = false,
    val maxNotifIcons: Int = MAX_SYSTEM,
    val iosStyleIcons: Boolean = false,
    val symbolWeight: Int = REGULAR_WEIGHT,
    val iconShadow: Int = 0,
    val textShadow: Int = 0,
    val indicatorShadow: Int = 0,
    val mono: IconStyle = IconStyle(),
) {
    val hasShadows get() = iconShadow > 0 || textShadow > 0 || indicatorShadow > 0

    val isActive: Boolean
        get() = notifIconMode != NotifIconMode.SYSTEM ||
            notifPanel ||
            maxNotifIcons != MAX_SYSTEM ||
            iosStyleIcons || hasShadows

    // HSV/HSL conversion is independent of the animated decor tint. Keep it off the draw path.
    private val lightTint by lazy { notificationTint(false) }
    private val darkTint by lazy { notificationTint(true) }

    private fun notificationTint(dark: Boolean): Int {
        val pair = GlyphMath.tintPair(mono.tint, dark, mono.tint)
        // The launcher plate has a saturation floor. A zero-saturation notification must stay neutral.
        return if (dark) pair.second else IconStyle.hsv(
            mono.hue, IconStyle.hsvSaturation(mono.tint), IconStyle.hsvValue(pair.first),
        )
    }

    /** SRC_ATOP uses the source alpha as tint strength and keeps the bar's original opacity. */
    fun barTint(night: Boolean, insideBattery: Boolean = false): Int? {
        if (notifIconMode != NotifIconMode.MONOCOLOR || mono.tintIntensity <= 0) return null
        val alpha = (mono.tintIntensity.coerceAtMost(100) * 255 + 50) / 100
        val target = tintTarget(night)
        // Use the same hue at a contrasting lightness for text printed over a tinted fill.
        val rgb = if (insideBattery) {
            val luma = 299 * (target shr 16 and 255) + 587 * (target shr 8 and 255) + 114 * (target and 255)
            GlyphMath.mix(target, if (luma >= 140000) 0xff000000.toInt() else -1, 0.90f)
        } else target
        return (alpha shl 24) or (rgb and 0xffffff)
    }

    private fun tintTarget(night: Boolean) = if (mono.tone.dark(night)) darkTint else lightTint

    fun monoColor(decor: Int, night: Boolean): Int {
        val target = tintTarget(night)
        val color = GlyphMath.mix(decor, target, mono.tintIntensity / 100f)
        return (decor and 0xff000000.toInt()) or (color and 0xffffff)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("notifIconMode", notifIconMode.key)
        .put("notifPanel", notifPanel)
        .put("mono", mono.toJson())
        .put("maxNotifIcons", maxNotifIcons)
        .put("iosStyleIcons", iosStyleIcons)
        .put("iconShadow", iconShadow)
        .put("textShadow", textShadow)
        .put("indicatorShadow", indicatorShadow)
        .put("symbolWeight", symbolWeight)

    companion object {
        const val KEY = "statusBar"
        const val MAX_SYSTEM = -1
        const val MAX_NONE = 0
        const val MAX_CUSTOM = 10
        const val REGULAR_WEIGHT = 400
        val WEIGHTS = 100..900

        fun fromJson(o: JSONObject?): StatusBarStyle {
            o ?: return StatusBarStyle()
            return StatusBarStyle(
                notifIconMode = NotifIconMode.of(o.optString("notifIconMode")),
                mono = IconStyle.fromJson(o.optJSONObject("mono")),
                notifPanel = o.optBoolean("notifPanel", false),
                maxNotifIcons = o.optInt("maxNotifIcons", MAX_SYSTEM).coerceIn(MAX_SYSTEM, MAX_CUSTOM),
                iconShadow = o.optInt("iconShadow", 0).coerceIn(0, 100),
                textShadow = o.optInt("textShadow", 0).coerceIn(0, 100),
                indicatorShadow = o.optInt("indicatorShadow", 0).coerceIn(0, 100),
                symbolWeight = o.optInt("symbolWeight", REGULAR_WEIGHT).coerceIn(WEIGHTS),
                iosStyleIcons = o.optBoolean("iosStyleIcons", false),
            )
        }
    }
}

/** Result of planning how many notification icons and whether overflow dots fit in the status bar. */
data class OverflowPlan(val shownIcons: Int, val showThreeDots: Boolean)

/** Computes notification icon count and three-dot overflow visibility. */
object StatusBarOverflow {
    fun plan(
        totalCount: Int,
        maxAllowed: Int,
        maxFitIcons: Int,
        maxFitWithDots: Int = (maxFitIcons - 1).coerceAtLeast(0),
        canFitDots: Boolean = maxFitIcons > 0,
    ): OverflowPlan {
        if (maxAllowed == 0) return OverflowPlan(0, totalCount > 0 && canFitDots)
        if (totalCount <= 0 || maxFitIcons <= 0) {
            return OverflowPlan(0, false)
        }
        if (maxAllowed < 0) {
            return OverflowPlan(totalCount.coerceAtMost(maxFitIcons), totalCount > maxFitIcons)
        }
        if (totalCount <= maxAllowed && totalCount <= maxFitIcons) {
            return OverflowPlan(totalCount, false)
        }
        val shown = minOf(maxAllowed, maxFitWithDots, totalCount).coerceAtLeast(0)
        return OverflowPlan(shown, totalCount > shown && canFitDots)
    }
}

/** Parses NX733J / AOSP cellular and Wi-Fi drawable resource names into normalized iOS 0..4 levels. */
object StatusBarSignalParser {
    private val FIVE_BAR_PREFIX_DIGIT = Regex("""^statusbar_signal_([0-5])(?:_|$)""")
    private val BAR_DIGIT = Regex("""(\d)_bar|bar_(\d)""")
    private val UNDERSCORE_DIGIT = Regex("""_(\d)(?:_|$)""")
    private val TRAILING_DIGIT = Regex("""(\d)$""")

    fun parseMobileLevel(resEntryName: String?): Int {
        if (resEntryName.isNullOrBlank()) return 0
        val name = resEntryName.lowercase()
        if (name.contains("no_signal") ||
            name.contains("none") ||
            name.contains("empty") ||
            name.contains("null")
        ) {
            return 0
        }

        val isFiveBar = name.startsWith("statusbar_signal_") || name.contains("5_bar")
        if (isFiveBar) {
            val digit = FIVE_BAR_PREFIX_DIGIT.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: extractDigit(name)
                ?: return 4
            return when (digit) {
                5 -> 4
                4 -> 3
                3 -> 3
                2 -> 2
                1 -> 1
                0 -> 0
                else -> 4
            }
        }

        val digit = extractDigit(name) ?: return 4
        return digit.coerceIn(0, 4)
    }

    fun parseWifiLevel(resEntryName: String?): Int {
        if (resEntryName.isNullOrBlank()) return 0
        val name = resEntryName.lowercase()
        if (name.contains("no_wifi") ||
            name.contains("none") ||
            name.contains("off") ||
            name.contains("disconnected")
        ) {
            return 0
        }
        val digit = extractDigit(name) ?: return 4
        return digit.coerceIn(0, 4)
    }

    private fun extractDigit(name: String): Int? {
        BAR_DIGIT.find(name)?.let { m ->
            val d = m.groupValues[1].ifEmpty { m.groupValues[2] }.toIntOrNull()
            if (d != null) return d
        }
        UNDERSCORE_DIGIT.findAll(name).lastOrNull()?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return TRAILING_DIGIT.find(name)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }
}
