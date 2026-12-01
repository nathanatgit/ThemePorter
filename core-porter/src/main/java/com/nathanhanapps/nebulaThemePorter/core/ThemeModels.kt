package com.nathanhanapps.nebulaThemePorter.core


/**
 * An Android component as the launcher names it: dots become underscores, and package and activity are
 * joined with '-' ("com_tencent_mm-com_tencent_mm_ui_LauncherUI").
 */
data class AppComponent(val packageName: String, val className: String? = null) {
    val packageStem: String get() = sanitize(packageName)
    val classStem: String? get() = className?.let { sanitize(qualify(packageName, it)) }
    val stem: String get() = classStem?.let { "$packageStem-$it" } ?: packageStem

    companion object {
        private val unsafe = Regex("[^A-Za-z0-9_]")
        private val packagePattern = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
        private val stemPattern = Regex("^[A-Za-z0-9_]+(-[A-Za-z0-9_]+)?$")

        fun sanitize(value: String): String = value.trim().replace(unsafe, "_")

        fun qualify(packageName: String, className: String): String =
            if (className.startsWith('.')) packageName + className else className

        fun looksLikePackage(value: String): Boolean = packagePattern.matches(value)

        fun isSafeStem(stem: String): Boolean = stem.length <= 180 && stemPattern.matches(stem)
    }
}

/** One decodable image offered by a source (icon pack APK or MTZ). */
data class SourceIcon(
    val id: String,
    /** Package name for icon packs; the drawable name (package or MIUI alias) for MTZ themes. */
    val key: String,
    val component: AppComponent? = null,
)

/**
 * A [PlannedIcon.sourceId] can name either a real [SourceIcon] from the pack/theme, or, when neither has
 * artwork for an installed app, a temporary resource synthesized from that app's own launcher icon so it
 * still flows through the normal background and tint pipeline instead of being skipped.
 */
object DeviceIconId {
    private const val PREFIX = "device:"

    fun of(packageName: String, className: String?): String = PREFIX + packageName + (className?.let { "/$it" } ?: "")

    fun isDeviceIcon(sourceId: String): Boolean = sourceId.startsWith(PREFIX)

    fun packageName(sourceId: String): String = sourceId.removePrefix(PREFIX).substringBefore('/')

    fun className(sourceId: String): String? = sourceId.removePrefix(PREFIX).substringAfter('/', "").ifEmpty { null }
}
