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
import dev.nebula.glass.GrayscaleCurve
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
    data class AssignmentResult(val count: Int, val empty: Boolean)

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

    /**
     * Adds or replaces a component-specific manual choice without disturbing the source's automatic matches.
     * Manual entries live in a separate object so removing one restores the original source match immediately.
     */
    @Synchronized
    fun assign(source: ThemeSource, icon: SourceIcon, app: InstalledApps.LauncherApp, dir: File): AssignmentResult {
        dir.mkdirs()
        val indexFile = File(dir, INDEX)
        val root = readIndex(indexFile)
        val next = nextFile(root)
        val written = try {
            writeIcon(source, icon, File(dir, "$next.png"), File(dir, "$next.fg.png"))
                ?: throw IllegalArgumentException("The selected icon could not be decoded")
        } catch (t: Throwable) {
            File(dir, "$next.png").delete()
            File(dir, "$next.fg.png").delete()
            throw t
        }
        val component = "${app.packageName}/${app.activityName}"
        val overrides = root.optJSONObject("overrides") ?: JSONObject().also { root.put("overrides", it) }
        val previous = overrides.optJSONObject(component)?.optString("f")?.takeIf(::safeFile)
        overrides.put(component, JSONObject().put("f", next).put("fg", written))
        writeIndex(indexFile, root)
        previous?.let { old ->
            File(dir, "$old.png").delete()
            File(dir, "$old.fg.png").delete()
        }
        return stats(root)
    }

    /** Removes a manual choice. The source's automatic component/package match remains intact. */
    @Synchronized
    fun removeAssignment(component: String, dir: File): AssignmentResult {
        val indexFile = File(dir, INDEX)
        val root = readIndex(indexFile)
        val overrides = root.optJSONObject("overrides")
        val previous = overrides?.optJSONObject(component)?.optString("f")?.takeIf(::safeFile)
        overrides?.remove(component)
        writeIndex(indexFile, root)
        previous?.let { old ->
            File(dir, "$old.png").delete()
            File(dir, "$old.fg.png").delete()
        }
        return stats(root)
    }

    /** Updates a component's non-destructive curve independently of its source icon assignment. */
    @Synchronized
    fun setCurve(component: String, curve: GrayscaleCurve, dir: File): AssignmentResult {
        // Validate before touching the index, including points received from UI gestures.
        requireNotNull(GrayscaleCurve.fromJson(curve.toJson())) { "Invalid icon curve" }
        dir.mkdirs()
        val file = File(dir, INDEX)
        val root = readIndex(file)
        val curves = root.optJSONObject("curves") ?: JSONObject().also { root.put("curves", it) }
        if (curve.isIdentity) curves.remove(component) else curves.put(component, curve.toJson())
        writeIndex(file, root)
        return stats(root)
    }

    /** Copy manual choices and curves when changing the automatic source. Files and index stay self-contained. */
    fun copyAssignments(from: File, to: File): AssignmentResult {
        val sourceRoot = readIndex(File(from, INDEX))
        val original = sourceRoot.optJSONObject("overrides")
        val file = File(to, INDEX)
        val root = readIndex(file)
        val dest = root.optJSONObject("overrides") ?: JSONObject().also { root.put("overrides", it) }
        original?.keys()?.forEach { component ->
            val entry = original.optJSONObject(component) ?: return@forEach
            val old = entry.optString("f")
            if (!safeFile(old)) return@forEach
            val full = File(from, "$old.png")
            if (!full.isFile) return@forEach
            val name = nextFile(root)
            full.copyTo(File(to, "$name.png"), overwrite = true)
            val fg = entry.optBoolean("fg") && File(from, "$old.fg.png").isFile
            if (fg) File(from, "$old.fg.png").copyTo(File(to, "$name.fg.png"), overwrite = true)
            dest.put(component, JSONObject().put("f", name).put("fg", fg))
        }
        sourceRoot.optJSONObject("curves")?.let { originalCurves ->
            val destCurves = root.optJSONObject("curves") ?: JSONObject().also { root.put("curves", it) }
            originalCurves.keys().forEach { component ->
                val curve = GrayscaleCurve.fromJson(originalCurves.optJSONArray(component))
                if (curve != null && !curve.isIdentity) destCurves.put(component, curve.toJson())
            }
        }
        writeIndex(file, root)
        return stats(root)
    }

    /** Creates an index for a set made only of manual assignments. */
    fun ensureIndex(dir: File) {
        dir.mkdirs()
        val file = File(dir, INDEX)
        if (!file.exists()) writeIndex(file, JSONObject().put("size", SIZE).put("icons", JSONArray()).put("packages", JSONObject()))
    }

    private fun readIndex(file: File): JSONObject =
        if (file.exists()) JSONObject(file.readText())
        else JSONObject().put("size", SIZE).put("icons", JSONArray()).put("packages", JSONObject())

    private fun nextFile(root: JSONObject): String {
        var max = 0
        val icons = root.optJSONArray("icons")
        if (icons != null) for (i in 0 until icons.length()) max = maxOf(max, icons.optJSONObject(i)?.optString("f")?.toIntOrNull() ?: 0)
        root.optJSONObject("overrides")?.let { o -> o.keys().forEach { k -> max = maxOf(max, o.optJSONObject(k)?.optString("f")?.toIntOrNull() ?: 0) } }
        return (max + 1).toString()
    }

    private fun stats(root: JSONObject): AssignmentResult {
        val components = HashSet<String>()
        root.optJSONArray("icons")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.optString("c")?.takeIf(String::isNotEmpty)?.let(components::add) }
        root.optJSONObject("overrides")?.keys()?.forEach(components::add)
        root.optJSONObject("curves")?.keys()?.forEach(components::add)
        return AssignmentResult(components.size, components.isEmpty())
    }

    private fun safeFile(name: String) = name.matches(Regex("[0-9]{1,6}"))

    private fun writeIndex(file: File, root: JSONObject) {
        val tmp = File(file.parentFile, "$INDEX.tmp")
        tmp.writeText(root.toString())
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw java.io.IOException("Could not update icon index")
        }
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

    private val paint by lazy { Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG) }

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
