package dev.nebula.glass.hook

import dev.nebula.glass.hook.Host.TAG
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GrayscaleCurve
import dev.nebula.glass.IconCurve
import dev.nebula.glass.IconComposer
import dev.nebula.glass.IconRender
import dev.nebula.glass.IconStyle
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Launcher-side icon restyling: turns (app, launcher's own bitmap, [IconStyle]) into the bitmap to draw.
 *
 * Never blocks a draw: [styled] returns what is ready and queues the rest on one background thread; [onReady]
 * runs on the main thread when a batch has landed so the caller can redraw. Source icon sets are read from the
 * settings app through [GlassSettings.LAYOUT_AUTHORITY] (`/iconset/<id>/...`).
 */
internal class IconRestyler(private val ctx: Context, private val onReady: () -> Unit) {
    private val exec = dev.nebula.glass.Workers.serial("NebulaIcons", Thread.MIN_PRIORITY + 1)
    private val main = Handler(Looper.getMainLooper())

    /** Analysed icons, keyed by app + where the pixels came from. About 0.4 MB each: one home page and the dock. */
    private val prepared = LruCache<String, IconComposer.Prepared>(40)

    /** Finished bitmaps, keyed by app + render key; [UNCHANGED] marks "draw the original". */
    private val rendered = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = if (value === UNCHANGED) 1 else value.allocationByteCount
    }

    /** Where the visible icon sits inside each launcher bitmap, as fractions of its size. */
    private val frames = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Bitmap, RectF>())

    /** The visible icon's frame inside [original] (fractions), once it has been analysed. */
    fun frameOf(original: Bitmap): RectF? = frames[original]

    /** Last bitmap shown per icon, drawn while its replacement renders so editing never flashes the stock icon. */
    /** Bounded: keys carry the launcher bitmap's identity, and the launcher makes new ones over its lifetime. */
    private val latest = LruCache<String, Bitmap>(LATEST_MAX)

    /**
     * The newest finished render per app and look. A view that gets a fresh launcher bitmap for the same app (the
     * folder opening, a drag) shows this until its own render lands, instead of flashing the stock icon.
     */
    private val byApp = LruCache<String, Bitmap>(64)
    private val pending = HashSet<String>()
    private var redrawPosted = false

    /** Bumped on every style change; queued renders for an older style are skipped. */
    @Volatile private var generation = 0

    @Volatile private var index: SourceIndex? = null

    /** The bitmap to draw for [cn] instead of [original], or null to draw the original (now or for the time being). */
    fun styled(cn: ComponentName, original: Bitmap, style: IconStyle, night: Boolean): Bitmap? {
        if (!style.isActive) return null
        // Called for every icon on every frame: the key parts are cached, not rebuilt per draw.
        val styleKey = styleKey(style, night)
        val app = cn.flattenToShortString()
        val icon = iconKeys[original]?.takeIf { it.startsWith(app) && it.length > app.length && it[app.length] == '|' }
            ?: "$app|${System.identityHashCode(original)}".also { iconKeys[original] = it }
        val key = "$icon|$styleKey"
        rendered.get(key)?.let { return if (it === UNCHANGED) null else it }
        val appKey = "$app|$styleKey"
        if (pending.add(key)) {
            val render = style.render(night)
            val gen = generation
            exec.execute {
                val out = if (gen != generation) null else try { compute(cn, original, style, render) } catch (t: Throwable) {
                    Log.e(TAG, "restyle $cn", t); null
                }
                val stale = gen != generation
                main.post {
                    pending.remove(key)
                    if (stale) return@post
                    rendered.put(key, out ?: UNCHANGED)
                    if (out != null) { latest.put(icon, out); byApp.put(appKey, out) } else latest.remove(icon)
                    postRedraw()
                }
            }
        }
        return latest.get(icon) ?: byApp.get(appKey)
    }

    /** Launcher bitmap → "app|identity", reused while the bitmap lives. */
    private val iconKeys = java.util.WeakHashMap<Bitmap, String>()
    private var keyStyle: IconStyle? = null
    private var keyNight = false
    private var keyConfig: Any? = null
    private var keyCached = ""

    /** "renderKey|haloKey" for [style], recomputed only when the style, the mode or the settings change. */
    private fun styleKey(style: IconStyle, night: Boolean): String {
        val config = GlassSettings.config
        if (style !== keyStyle || night != keyNight || config !== keyConfig) {
            keyCached = "${style.renderKey(night)}|${haloKey(style, night)}"
            keyStyle = style; keyNight = night; keyConfig = config
        }
        return keyCached
    }

    private fun haloKey(style: IconStyle, night: Boolean): String {
        val (s, w) = style.glyphHalo(GlassSettings[dev.nebula.glass.Surface.APP_ICONS, darkPlate(style.render(night))])
        return "$s:$w"
    }

    /** The glyph ring follows the dark preset on dark plates (Dark, dark Clear / Tinted). */
    private fun darkPlate(r: IconRender) = r == IconRender.DARK || r == IconRender.CLEAR_DARK || r == IconRender.TINTED_DARK

    /** Synchronous render for the editor's preview tiles. Background thread only. */
    fun renderNow(cn: ComponentName, original: Bitmap, style: IconStyle, render: IconRender): Bitmap? =
        try { compute(cn, original, style, render) ?: if (render == IconRender.DEFAULT) original else null } catch (_: Throwable) { null }

    fun runInBackground(block: () -> Unit) = exec.execute(block)

    /**
     * Renders on the restyler's own thread and waits up to [timeoutMs] for it, for callers that must return a
     * drawable now (other apps' icon lookups). Null when the icon stays as it is or the render is not done in time;
     * a late render still lands in [whenLate]. Any thread but the restyler's.
     */
    fun renderBlocking(cn: ComponentName, original: Bitmap, style: IconStyle, render: IconRender, timeoutMs: Long,
                       whenLate: (Bitmap?) -> Unit): Bitmap? {
        val f = java.util.concurrent.FutureTask {
            try { compute(cn, original, style, render) } catch (t: Throwable) { Log.e(TAG, "restyle $cn", t); null }
        }
        exec.execute(f)
        return try {
            f.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            exec.execute { whenLate(try { f.get() } catch (_: Throwable) { null }) }
            null
        } catch (_: Throwable) { null }
    }

    /** The glyph ring's part of a render key (strength and thickness of the App icons look). */
    fun haloKeyOf(style: IconStyle, night: Boolean) = haloKey(style, night)

    /**
     * The style or source changed: rendered bitmaps are dropped (each icon keeps showing its last one until the new
     * one is ready), queued renders for the old style are skipped, and analysis of unchanged pixels is kept.
     */
    fun invalidate(styleActive: Boolean) {
        generation++
        rendered.evictAll()
        byApp.evictAll()
        pending.clear()
        if (!styleActive) latest.evictAll()
    }

    private fun compute(cn: ComponentName, original: Bitmap, style: IconStyle, render: IconRender): Bitmap? {
        val src = style.source?.let { ref -> sourceIndex(ref.id, ref.version)?.let { it to ref } }
        val entry = src?.first?.lookup(cn)
        val curve = src?.first?.curve("${cn.packageName}/${cn.className}")
        if (entry == null && curve == null && render == IconRender.DEFAULT && style.shape.isDefault) return null
        val size = original.width.coerceIn(48, 256)
        // Flat art is separated from its plate for source and stock icons alike (stock adaptive icons often carry
        // their whole art, plate included, in the foreground layer).
        val force = style.forceSeparate
        val pkey = if (entry != null) "${cn.flattenToShortString()}|src:${src!!.second.id}:${src.second.version}|$size|$force"
            else "${cn.flattenToShortString()}|own:${System.identityHashCode(original)}|curve:${if (curve != null) src?.second?.version else 0}|$size|$force"
        val p = prepared.get(pkey) ?: run {
            val own = original.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            // The launcher pads its bitmaps; remember where the icon really is (Clear plates, source placement).
            val found = IconComposer.contentBox(own)?.takeIf { it.width() >= 8f && it.height() >= 8f }
                ?: RectF(0f, 0f, own.width.toFloat(), own.height.toFloat())
            // Every icon gets the same plate: art that fills its bitmap (QQ邮箱) or carries a clone badge (dual apps)
            // reports a bigger or shifted box than the rest, which made those icons bigger or off-centre.
            val box = standardBox(own.width, found)
            val offBox = box != found
            frames[original] = RectF(box.left / own.width, box.top / own.height, box.right / own.width, box.bottom / own.height)
            val full: Bitmap
            var fg: Bitmap? = null
            if (entry != null) {
                val scale = size / own.width.toFloat()
                val at = RectF(box.left * scale, box.top * scale, box.right * scale, box.bottom * scale)
                full = IconComposer.placeInto(read(src.second.id, "${entry.file}.png") ?: return null, size, at)
                if (entry.fg) fg = read(src.second.id, "${entry.file}.fg.png")?.let { IconComposer.placeInto(it, size, at) }
            } else {
                // Stock icons: the app's real adaptive layers when it has them (iOS treats layered icons this way).
                val layers = adaptiveIcon(cn)?.let {
                    val k = size / own.width.toFloat()
                    IconComposer.adaptiveLayers(it, size, RectF(box.left * k, box.top * k, box.right * k, box.bottom * k))
                }
                full = when {
                    layers != null -> { fg = layers.second; layers.first }
                    // Own art off the standard box: its visible part, fitted (aspect kept) into the standard box.
                    offBox -> fitInto(own, found, box)
                    else -> own
                }
            }
            val k = size / own.width.toFloat()
            val curvedFull = if (curve != null) IconCurve.apply(full, curve) else full
            val curvedFg = if (curve != null && fg != null) IconCurve.apply(fg, curve) else fg
            IconComposer.prepare(curvedFull, curvedFg, size, RectF(box.left * k, box.top * k, box.right * k, box.bottom * k), force).also {
                prepared.put(pkey, it)
                dump(cn, own, full, fg, it)
            }
        }
        val (halo, haloDp) = style.glyphHalo(GlassSettings[dev.nebula.glass.Surface.APP_ICONS, darkPlate(render)])
        // Bitmap px per dp: the launcher draws these bitmaps about 60 dp wide, padding included.
        return IconComposer.render(p, render, style.tint, style.shape, style.glyphTint, halo, haloDp * size / 60f, style.tintIntensity)
    }

    /**
     * Debug (`setprop debug.nebula.icondump 1`): writes the launcher bitmap, the analysed full icon and its foreground
     * layer to the launcher's cache (`nebula_icons/<package>_*.png`) and logs the split decision, for tuning the
     * Dark / separation maths on real icons offline.
     */
    private fun dump(cn: ComponentName, own: Bitmap, full: Bitmap, fg: Bitmap?, p: IconComposer.Prepared) {
        try {
            if (sysProp("debug.nebula.icondump") != "1") return
            val g = p.glyph
            Log.i(TAG, "icondump ${cn.packageName} kind=${g.kind} plate=${Integer.toHexString(g.plateTop)}/${Integer.toHexString(g.plateBottom)} " +
                "lum=${"%.2f".format(g.luminance)} sat=${"%.2f".format(g.saturation)} adaptive=${fg != null} size=${p.size} frame=${p.frame}")
            val dir = java.io.File(ctx.cacheDir, "nebula_icons").apply { mkdirs() }
            fun save(b: Bitmap, n: String) = java.io.FileOutputStream(java.io.File(dir, "${cn.packageName}_$n.png")).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            save(own, "own"); save(full, "full"); fg?.let { save(it, "fg") }
        } catch (t: Throwable) { Log.w(TAG, "icondump", t) }
    }

    /** Votes for where the icon sits in the launcher's bitmaps, per bitmap width, bucketed to [BOX_BUCKET] px. */
    private val boxVotes = HashMap<String, Int>()

    /**
     * The box most icons of this bitmap width share (the launcher normalises icons to it), once [MIN_VOTES] icons
     * agree; [found] itself when it is close to that box (within [BOX_TOLERANCE] of the width per edge) or no box
     * has enough votes yet. Background thread only.
     */
    private fun standardBox(width: Int, found: RectF): RectF {
        fun q(v: Float) = (v / BOX_BUCKET).roundToInt()
        val key = "$width:${q(found.left)},${q(found.top)},${q(found.right)},${q(found.bottom)}"
        boxVotes[key] = (boxVotes[key] ?: 0) + 1
        val best = boxVotes.entries.filter { it.key.startsWith("$width:") }.maxByOrNull { it.value } ?: return found
        if (best.value < MIN_VOTES) return found
        val e = best.key.substringAfter(':').split(',').map { it.toFloat() * BOX_BUCKET }
        val std = RectF(e[0], e[1], e[2], e[3])
        val tol = width * BOX_TOLERANCE
        val close = kotlin.math.abs(found.left - std.left) <= tol && kotlin.math.abs(found.top - std.top) <= tol &&
            kotlin.math.abs(found.right - std.right) <= tol && kotlin.math.abs(found.bottom - std.bottom) <= tol
        return if (close) found else std
    }

    /** [src]'s [from] region scaled into [to] (centred, aspect kept) on a transparent bitmap of [src]'s size. */
    private fun fitInto(src: Bitmap, from: RectF, to: RectF): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val k = minOf(to.width() / from.width(), to.height() / from.height())
        val w = from.width() * k; val h = from.height() * k
        val dst = RectF(to.centerX() - w / 2, to.centerY() - h / 2, to.centerX() + w / 2, to.centerY() + h / 2)
        android.graphics.Canvas(out).drawBitmap(src, android.graphics.Rect(from.left.toInt(), from.top.toInt(), from.right.toInt(), from.bottom.toInt()),
            dst, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG or android.graphics.Paint.ANTI_ALIAS_FLAG))
        return out
    }

    /** The activity's own icon drawable (raw resources, so adaptive layers survive), or null. */
    private fun adaptiveIcon(cn: ComponentName): android.graphics.drawable.Drawable? = try {
        val pm = ctx.packageManager
        val ai = pm.getActivityInfo(cn, 0)
        val id = ai.iconResource.takeIf { it != 0 } ?: ai.applicationInfo.icon
        if (id == 0) null else pm.getResourcesForApplication(ai.applicationInfo)
            .getDrawableForDensity(id, android.util.DisplayMetrics.DENSITY_XXXHIGH, null)
            ?.takeIf { it is android.graphics.drawable.AdaptiveIconDrawable }
    } catch (_: Throwable) { null }

    private fun sourceIndex(id: String, version: Long): SourceIndex? {
        index?.let { if (it.id == id && it.version == version) return it }
        // A set named in the settings but gone from disk: ask the provider again only after a while, and log once
        // (each icon asked again, with a stack trace each, flooded the log and cost a provider round trip per icon).
        val missingKey = "$id@$version"
        if (missingKey == missing && SystemClock.uptimeMillis() - missingAt < MISSING_RETRY_MS) return null
        val json = try {
            ctx.contentResolver.openInputStream(uri(id, INDEX))?.use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (t: Throwable) {
            if (missingKey != missing) Log.w(TAG, "icon set $id unavailable: ${t.message}")
            missing = missingKey
            missingAt = SystemClock.uptimeMillis()
            null
        } ?: return null
        missing = null
        return SourceIndex.parse(id, version, json).also {
            index = it
            Log.i(TAG, "icon set $id loaded: ${it.size} icons")
        }
    }

    @Volatile private var missing: String? = null
    @Volatile private var missingAt = 0L

    private fun read(id: String, name: String): Bitmap? = try {
        ctx.contentResolver.openInputStream(uri(id, name))?.use { BitmapFactory.decodeStream(it) }
    } catch (t: Throwable) {
        Log.w(TAG, "icon $id/$name", t); null
    }

    private fun postRedraw() {
        if (redrawPosted) return
        redrawPosted = true
        main.postDelayed({ redrawPosted = false; onReady() }, 40)
    }

    /** `index.json` written by the settings app's IconSetWriter. */
    class SourceIndex private constructor(
        val id: String,
        val version: Long,
        private val byComponent: Map<String, Entry>,
        private val byPackage: Map<String, Entry>,
        private val curves: Map<String, GrayscaleCurve>,
    ) {
        data class Entry(val file: String, val fg: Boolean)

        val size get() = byComponent.size

        fun lookup(cn: ComponentName): Entry? =
            if (cn.className.endsWith(LauncherIcons.SHORTCUT_SUFFIX)) null
            else lookup("${cn.packageName}/${cn.className}", cn.packageName)

        internal fun lookup(component: String, packageName: String): Entry? =
            byComponent[component] ?: byPackage[packageName]

        internal fun curve(component: String): GrayscaleCurve? = curves[component]

        companion object {
            private val safe = Regex("[0-9]{1,6}")

            fun parse(id: String, version: Long, json: String): SourceIndex {
                val o = JSONObject(json)
                val byComponent = HashMap<String, Entry>()
                val files = HashMap<String, Entry>()
                val icons = o.optJSONArray("icons")
                if (icons != null) for (i in 0 until icons.length()) {
                    val e = icons.optJSONObject(i) ?: continue
                    val f = e.optString("f")
                    if (!safe.matches(f)) continue
                    val entry = Entry(f, e.optBoolean("fg", false))
                    files[f] = entry
                    byComponent[e.optString("c")] = entry
                }
                // Manual choices take precedence over both automatic component and package matches.
                o.optJSONObject("overrides")?.let { overrides ->
                    overrides.keys().forEach { component ->
                        val e = overrides.optJSONObject(component) ?: return@forEach
                        val f = e.optString("f")
                        if (safe.matches(f)) byComponent[component] = Entry(f, e.optBoolean("fg", false))
                    }
                }
                val byPackage = HashMap<String, Entry>()
                o.optJSONObject("packages")?.let { p -> p.keys().forEach { k -> files[p.optString(k)]?.let { byPackage[k] = it } } }
                val curves = HashMap<String, GrayscaleCurve>()
                o.optJSONObject("curves")?.let { values ->
                    values.keys().forEach { component ->
                        GrayscaleCurve.fromJson(values.optJSONArray(component))?.takeUnless { it.isIdentity }?.let { curves[component] = it }
                    }
                }
                return SourceIndex(id, version, byComponent, byPackage, curves)
            }
        }
    }

    companion object {
        /** Icons on every home page, the dock and open folders, with room to spare. */
        private const val LATEST_MAX = 200
        /** How long a missing icon set is taken as missing before the provider is asked again. */
        private const val MISSING_RETRY_MS = 30_000L
        const val INDEX = "index.json"
        private const val BOX_BUCKET = 2f
        private const val MIN_VOTES = 3
        private const val BOX_TOLERANCE = 0.03f
        private val UNCHANGED: Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ALPHA_8)

        fun uri(id: String, name: String): Uri = Uri.parse("content://${GlassSettings.LAYOUT_AUTHORITY}/iconset/$id/$name")
    }
}
