package com.nathanhanapps.nebulaThemePorter.iconset

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import com.nathanhanapps.nebulaThemePorter.core.AppComponent
import com.nathanhanapps.nebulaThemePorter.core.SourceIcon
import com.nathanhanapps.nebulaThemePorter.core.ZteSystemApps
import com.nathanhanapps.nebulaThemePorter.render.Bitmaps
import com.nathanhanapps.nebulaThemePorter.source.InstalledApps
import com.nathanhanapps.nebulaThemePorter.source.SourceKind
import com.nathanhanapps.nebulaThemePorter.source.ThemeSource
import com.nathanhanapps.nebulaThemePorter.source.ZmtpSource
import java.io.File
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Turns an icon source into the icon set the launcher hook reads: one PNG per installed launcher activity the
 * source covers, plus a glyph layer where the source has one, and `index.json`:
 *
 * ```
 * { "size": 192, "icons": [ { "c": "com.tencent.mm/com.tencent.mm.ui.LauncherUI", "f": "7", "fg": true }, ... ],
 *   "packages": { "com.tencent.mm": "7" } }
 * ```
 *
 * Keys are the exact `package/activity` the launcher reports, so the hook never has to guess from file names.
 * Files are `<f>.png` and `<f>.fg.png` next to the index.
 */
object IconSetWriter {
    const val INDEX = "index.json"
    const val SIZE = 192

    data class Result(val count: Int, val total: Int)

    fun write(source: ThemeSource, apps: List<InstalledApps.LauncherApp>, dir: File, onProgress: (Int, Int) -> Unit = { _, _ -> }): Result {
        dir.mkdirs()
        val match = Matcher(source)
        val icons = JSONArray()
        val packages = JSONObject()
        var n = 0
        for ((i, app) in apps.withIndex()) {
            onProgress(i, apps.size)
            val hit = match.find(app) ?: continue
            val name = (n + 1).toString()
            val written = runCatching { writeIcon(source, hit, File(dir, "$name.png"), File(dir, "$name.fg.png")) }.getOrNull() ?: continue
            n++
            icons.put(JSONObject().put("c", "${app.packageName}/${app.activityName}").put("f", name).put("fg", written))
            if (!packages.has(app.packageName)) packages.put(app.packageName, name)
        }
        File(dir, INDEX).writeText(JSONObject().put("size", SIZE).put("icons", icons).put("packages", packages).toString())
        onProgress(apps.size, apps.size)
        return Result(n, apps.size)
    }

    /** Writes the full icon and, for layered sources, the glyph. Returns whether a glyph layer was written. */
    private fun writeIcon(source: ThemeSource, icon: SourceIcon, full: File, fg: File): Boolean? {
        val layered = (source as? ZmtpSource)?.layers?.get(icon.key)
        if (layered != null) {
            val back = source.decode(layered.first, 512) ?: return null
            val front = source.decode(layered.second, 512) ?: return null
            // Adaptive layers: only the middle 2/3 is visible.
            val composed = Bitmaps.square(SIZE)
            Canvas(composed).apply {
                clipPath(roundedSquare(SIZE.toFloat()))
                drawBitmap(back, visible(back), RectF(0f, 0f, SIZE.toFloat(), SIZE.toFloat()), paint)
                drawBitmap(front, visible(front), RectF(0f, 0f, SIZE.toFloat(), SIZE.toFloat()), paint)
            }
            val glyph = Bitmaps.square(SIZE)
            Canvas(glyph).drawBitmap(front, visible(front), RectF(0f, 0f, SIZE.toFloat(), SIZE.toFloat()), paint)
            full.writeBytes(Bitmaps.png(composed))
            fg.writeBytes(Bitmaps.png(glyph))
            return true
        }
        val bmp = source.decode(icon.id, SIZE * 2) ?: return null
        full.writeBytes(Bitmaps.png(Bitmaps.fit(bmp, SIZE)))
        return false
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private fun visible(b: Bitmap): Rect {
        val ix = b.width / 6
        val iy = b.height / 6
        return Rect(ix, iy, b.width - ix, b.height - iy)
    }

    private fun roundedSquare(size: Float): Path =
        Path().apply { addRoundRect(RectF(0f, 0f, size, size), size * 0.225f, size * 0.225f, Path.Direction.CW) }

    /** Finds the source icon for an installed launcher activity. */
    internal class Matcher(private val source: ThemeSource) {
        private val byComponent = HashMap<String, SourceIcon>()
        private val byKey = HashMap<String, SourceIcon>()

        init {
            for (icon in source.icons) {
                icon.component?.let { c ->
                    c.className?.let { cls -> byComponent.putIfAbsent("${c.packageName}/${AppComponent.qualify(c.packageName, cls)}", icon) }
                }
                byKey.putIfAbsent(icon.key.lowercase(Locale.ROOT), icon)
            }
        }

        fun find(app: InstalledApps.LauncherApp): SourceIcon? {
            val pkg = app.packageName
            val cls = AppComponent.qualify(pkg, app.activityName)
            direct(pkg, cls)?.let { return it }
            // A NebulaAIOS system app the source names the way another ROM does.
            val stem = AppComponent(pkg, cls).stem
            val packageStem = AppComponent(pkg).stem
            val system = ZteSystemApps.all.firstOrNull { s -> stem in s.stems } ?: ZteSystemApps.all.firstOrNull { s ->
                s.stems.any { it.substringBefore('-') == packageStem }
            } ?: return null
            if (source.kind == SourceKind.ZMTP) system.stems.firstNotNullOfOrNull { byKey[it.lowercase(Locale.ROOT)] }?.let { return it }
            for (alias in system.aliases) {
                byKey[alias.lowercase(Locale.ROOT)]?.let { return it }
                byComponent.entries.firstOrNull { it.key.startsWith("$alias/") }?.let { return it.value }
            }
            return null
        }

        private fun direct(pkg: String, cls: String): SourceIcon? = when (source.kind) {
            SourceKind.ZMTP ->
                byKey[AppComponent(pkg, cls).stem.lowercase(Locale.ROOT)] ?: byKey[AppComponent(pkg).stem.lowercase(Locale.ROOT)]
            else ->
                byComponent["$pkg/$cls"] ?: byKey[cls.lowercase(Locale.ROOT)] ?: byKey[pkg.lowercase(Locale.ROOT)]
        }
    }
}
