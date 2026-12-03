package com.nathanhanapps.nebulathemestudio.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nathanhanapps.nebulaThemePorter.iconset.IconSetWriter
import com.nathanhanapps.nebulaThemePorter.source.IconPackSource
import com.nathanhanapps.nebulaThemePorter.source.InstalledApps
import com.nathanhanapps.nebulaThemePorter.source.MtzSource
import com.nathanhanapps.nebulaThemePorter.source.SourceKind
import com.nathanhanapps.nebulaThemePorter.source.ThemeSource
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlassSkin
import dev.nebula.glass.IconAppearance
import dev.nebula.glass.IconComposer
import dev.nebula.glass.IconRender
import dev.nebula.glass.IconSourceRef
import dev.nebula.glass.IconStyle
import dev.nebula.glass.Looks
import dev.nebula.glass.Surface
import dev.nebula.glass.ui.L
import dev.nebula.glass.ui.SettingsStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class IconsUiState(
    val style: IconStyle = IconStyle(),
    /** Home-screen mock with real installed apps in the current style. */
    val preview: Bitmap? = null,
    /** The same mock in portrait (3 columns), for the Style tab's gallery. */
    val portrait: Bitmap? = null,
    /** Installed apps' icons in the current style, for the glass previews' folders, dock and cards. */
    val styledIcons: List<dev.nebula.glass.ui.PreviewIcon> = emptyList(),
    /** One sample icon in each appearance, for the appearance picker (Default, Dark, Clear, Tinted). */
    val tiles: List<Bitmap?> = listOf(null, null, null, null),
    val night: Boolean = false,
    /** Import progress 0..1, or null when idle. */
    val progress: Float? = null,
    val progressLabel: String = "",
    val packs: List<InstalledApps.IconPack>? = null,
    val notice: String? = null,
)

/** Home screen icons: appearance, tint, icon source import, and the launcher editor entry. */
class IconsViewModel(application: Application) : AndroidViewModel(application) {
    private val app get() = getApplication<Application>()
    private val store = SettingsStore.of(application)
    private val state0 = IconsUiState(
        style = store.icons,
        night = (application.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES,
    )
    private val mutable = MutableStateFlow(state0)
    val state: StateFlow<IconsUiState> = mutable.asStateFlow()

    /** A real installed app; [fg] is its adaptive foreground when the icon is layered. */
    private class Sample(val cn: ComponentName, val label: String, val raw: Bitmap, val fg: Bitmap?)

    private var samples: List<Sample> = emptyList()
    private val prepared = ConcurrentHashMap<String, IconComposer.Prepared>()
    private var wallpaper: Bitmap? = null
    private var renderJob: Job? = null

    /** The Clear plates' glass look, so the preview re-renders when the glass page changes it. */
    private var plateLook: Pair<dev.nebula.glass.GlassStyle, dev.nebula.glass.GlassStyle>? = null
    private val onStore: (dev.nebula.glass.GlassConfig) -> Unit = { c ->
        val now = c.style(Surface.APP_ICONS, false) to c.style(Surface.APP_ICONS, true)
        if (now != plateLook) { plateLook = now; rerender(debounce = 60) }
    }

    init {
        plateLook = store.config.style(Surface.APP_ICONS, false) to store.config.style(Surface.APP_ICONS, true)
        store.addListener(onStore)
        viewModelScope.launch {
            samples = withContext(Dispatchers.IO) { loadSamples() }
            rerender()
        }
    }

    override fun onCleared() {
        store.removeListener(onStore)
        super.onCleared()
    }

    fun onResume() {
        store.reload()
        mutable.update { it.copy(style = store.icons) }
        rerender()
    }

    fun setWallpaper(bmp: Bitmap?) {
        if (bmp === wallpaper) return
        wallpaper = bmp
        rerender()
    }

    fun setAppearance(a: IconAppearance) = edit { copy(appearance = a) }
    fun setTone(t: dev.nebula.glass.IconTone) = edit { copy(tone = t) }
    fun setTint(rgb: Int) = edit { withTint(rgb) }
    fun setHue(h: Float) = edit { withHue(h) }
    fun setSaturation(s: Float) = edit { withSaturation(s) }
    fun setTintIntensity(v: Int) = edit { copy(tintIntensity = v.coerceIn(0, 100)) }
    fun setGlyphOwn(own: Boolean) = edit { withGlyphOwn(own) }
    fun setGlyphHue(h: Float) = edit { withGlyphHue(h) }
    fun setGlyphSaturation(s: Float) = edit { withGlyphSaturation(s) }
    fun setGlyphOutlineFollows(on: Boolean) = edit { copy(glyphOutlineFollows = on) }
    fun setGlyphOutline(v: Int) = edit { copy(glyphOutline = v) }
    fun setGlyphOutlineWidth(v: Int) = edit { copy(glyphOutlineWidth = v) }
    fun setForceSeparate(on: Boolean) = edit { copy(forceSeparate = on) }
    fun setShape(shape: dev.nebula.glass.IconShape) = edit { copy(shape = shape) }

    private fun edit(t: IconStyle.() -> IconStyle) {
        val next = mutable.value.style.t()
        store.setIcons(next)
        mutable.update { it.copy(style = next) }
        rerender(debounce = 60)
    }

    fun consumeNotice() = mutable.update { it.copy(notice = null) }

    /** Opens the launcher's own editor over the home screen. */
    fun editOnHomeScreen() {
        app.sendBroadcast(Intent(GlassSettings.ACTION_EDIT_ICONS).setPackage(LAUNCHER).addFlags(Intent.FLAG_RECEIVER_FOREGROUND))
        app.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // ---- Sources ----

    fun loadInstalledPacks() {
        if (mutable.value.packs != null) return
        viewModelScope.launch {
            val packs = withContext(Dispatchers.IO) { runCatching { InstalledApps.iconPacks(app) }.getOrDefault(emptyList()) }
            mutable.update { it.copy(packs = packs) }
        }
    }

    fun importPack(pack: InstalledApps.IconPack) = import(pack.label) { IconPackSource.open(app, File(pack.apkPath)) }
    fun importApk(uri: Uri) = import(null) { IconPackSource.open(app, uri) }
    fun importMtz(uri: Uri) = import(null) { MtzSource.open(app, uri) }

    fun removeSource() {
        val ref = mutable.value.style.source ?: return
        edit { copy(source = null) }
        viewModelScope.launch(Dispatchers.IO) { File(setsDir(), ref.id).deleteRecursively() }
    }

    private fun import(label: String?, open: suspend () -> ThemeSource) {
        if (mutable.value.progress != null) return
        mutable.update { it.copy(progress = 0f, progressLabel = L("Reading the icon source…")) }
        viewModelScope.launch {
            try {
                val ref = withContext(Dispatchers.IO) {
                    open().use { source ->
                        val apps = InstalledApps.launcherApps(app)
                        val id = "s" + System.currentTimeMillis().toString(36)
                        val dir = File(setsDir(), id)
                        val result = IconSetWriter.write(source, apps, dir) { done, total ->
                            mutable.update { it.copy(progress = done / total.coerceAtLeast(1).toFloat(), progressLabel = L("Matching icons to your apps…")) }
                        }
                        if (result.count == 0) {
                            dir.deleteRecursively()
                            null
                        } else {
                            // Only the newest set is kept.
                            setsDir().listFiles()?.filter { it.name != id }?.forEach { it.deleteRecursively() }
                            IconSourceRef(id, label ?: source.suggestedLabel, kindOf(source.kind), result.count, System.currentTimeMillis())
                        }
                    }
                }
                if (ref == null) {
                    mutable.update { it.copy(notice = L("None of your apps has an icon in this source.")) }
                } else {
                    prepared.clear()
                    edit { copy(source = ref) }
                    mutable.update { it.copy(notice = L("%d app icons ready").replace("%d", ref.count.toString())) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "icon import failed", t)
                mutable.update { it.copy(notice = t.message ?: L("This file could not be read.")) }
            } finally {
                mutable.update { it.copy(progress = null) }
            }
        }
    }

    private fun kindOf(k: SourceKind) = when (k) {
        SourceKind.ICON_PACK -> IconSourceRef.KIND_PACK
        SourceKind.MTZ -> IconSourceRef.KIND_MTZ
        SourceKind.ZMTP -> IconSourceRef.KIND_ZMTP
    }

    private fun setsDir() = File(app.filesDir, GlassSettings.ICONSET_DIR).apply { mkdirs() }

    // ---- Preview ----

    private fun loadSamples(): List<Sample> {
        val pm = app.packageManager
        val all = runCatching { InstalledApps.launcherApps(app) }.getOrDefault(emptyList())
        val ranked = all.sortedBy { a ->
            val i = FAVOURITES.indexOfFirst { a.packageName.startsWith(it) }
            if (i >= 0) i else 1000 + (if (a.isSystem) 0 else 1)
        }.filter { it.packageName != app.packageName }.take(SAMPLE_COUNT)
        return ranked.mapNotNull { a ->
            val cn = ComponentName(a.packageName, a.activityName)
            // Raw resources first (same as the launcher hook): keeps adaptive layers, and avoids a blank
            // re-themed icon some system apps return from getActivityIcon.
            val d = runCatching {
                val ai = pm.getActivityInfo(cn, 0)
                val id = ai.iconResource.takeIf { it != 0 } ?: ai.applicationInfo.icon
                pm.getResourcesForApplication(ai.applicationInfo).getDrawableForDensity(id, android.util.DisplayMetrics.DENSITY_XXXHIGH, null)
            }.getOrNull() ?: runCatching { pm.getActivityIcon(cn) }.getOrNull() ?: return@mapNotNull null
            val frame = RectF(0f, 0f, ICON_PX.toFloat(), ICON_PX.toFloat())
            val layers = IconComposer.adaptiveLayers(d, ICON_PX, frame)
            val bmp = layers?.first ?: Bitmap.createBitmap(ICON_PX, ICON_PX, Bitmap.Config.ARGB_8888).also {
                d.setBounds(0, 0, ICON_PX, ICON_PX)
                d.draw(Canvas(it))
            }
            Sample(cn, a.label, bmp, layers?.second)
        }
    }

    private fun rerender(debounce: Long = 0) {
        renderJob?.cancel()
        renderJob = viewModelScope.launch {
            if (debounce > 0) delay(debounce)
            val st = mutable.value.style
            val night = mutable.value.night
            val out = withContext(Dispatchers.Default) {
                val index = st.source?.let { readIndex(it.id) }
                fun prep(s: Sample): IconComposer.Prepared? {
                    val entry = index?.let { it.optString("c:${s.cn.packageName}/${s.cn.className}").ifEmpty { it.optString("p:${s.cn.packageName}") } }
                        ?.takeIf { it.isNotEmpty() }
                    val key = if (entry != null) "${s.cn}|${st.source!!.id}|${st.forceSeparate}" else "${s.cn}|own|${st.forceSeparate}"
                    return prepared[key] ?: runCatching {
                        val full = entry?.let { BitmapFactory.decodeFile(File(File(setsDir(), st.source!!.id), "${it.substringBefore('|')}.png").path) } ?: s.raw
                        val fg = if (entry == null) s.fg else entry.takeIf { it.endsWith("|fg") }?.let {
                            BitmapFactory.decodeFile(File(File(setsDir(), st.source!!.id), "${it.substringBefore('|')}.fg.png").path)
                        }
                        IconComposer.prepare(full, fg, ICON_PX, force = st.forceSeparate)
                    }.getOrNull()?.also { prepared[key] = it }
                }
                val preps = samples.map { it to prep(it) }
                val render = st.render(night)
                val icons = preps.map { (s, p) -> Triple(s.label, p?.let { renderIcon(it, render, st) } ?: s.raw, p) }
                val preview = mock(icons, st, night)
                val portrait = mock(icons, st, night, w = 540, h = 960, columns = 3, icon = 120f, top = 150f, rowStep = 210f, label = 24f)
                val tiles = (0 until 4).map { i ->
                    val p = preps.firstOrNull()?.second ?: return@map null
                    val t = st.copy(appearance = IconAppearance.values()[i])
                    tile(renderIcon(p, t.render(night), t), t.render(night), night)
                }
                Triple(preview, portrait, tiles) to icons.map { dev.nebula.glass.ui.PreviewIcon(it.first, it.second) }
            }
            val (views, styled) = out
            mutable.update { it.copy(preview = views.first, portrait = views.second, tiles = views.third, styledIcons = styled) }
        }
    }

    /** index.json flattened to "c:<pkg/cls>" / "p:<pkg>" -> "<file>|fg?" for quick lookups. */
    private fun readIndex(id: String): JSONObject? = runCatching {
        val o = JSONObject(File(File(setsDir(), id), IconSetWriter.INDEX).readText())
        val flat = JSONObject()
        val icons = o.optJSONArray("icons")
        val fgOf = HashMap<String, Boolean>()
        if (icons != null) for (i in 0 until icons.length()) {
            val e = icons.getJSONObject(i)
            val f = e.getString("f")
            fgOf[f] = e.optBoolean("fg")
            flat.put("c:" + e.getString("c"), if (e.optBoolean("fg")) "$f|fg" else f)
        }
        o.optJSONObject("packages")?.let { p -> p.keys().forEach { k -> val f = p.getString(k); flat.put("p:$k", if (fgOf[f] == true) "$f|fg" else f) } }
        flat
    }.getOrNull()

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setShadowLayer(3f, 0f, 1f, 0x66000000)
    }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val skin = GlassSkin()

    /** Home-screen grid (4 x 2 by default) over the wallpaper (or a soft gradient when it cannot be read). */
    private fun mock(
        icons: List<Triple<String, Bitmap, IconComposer.Prepared?>>, st: IconStyle, night: Boolean,
        w: Int = 1080, h: Int = 600, columns: Int = 4, icon: Float = 176f, top: Float = 56f, rowStep: Float = 272f, label: Float = 30f,
    ): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val wp = wallpaper
        if (wp != null) {
            val scale = maxOf(w / wp.width.toFloat(), h / wp.height.toFloat())
            val sw = wp.width * scale
            val sh = wp.height * scale
            c.drawBitmap(wp, null, RectF((w - sw) / 2, (h - sh) / 2, (w + sw) / 2, (h + sh) / 2), bmpPaint)
        } else {
            c.drawPaint(Paint().apply {
                shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), 0xFF5B7CFA.toInt(), 0xFFA78BFA.toInt(), Shader.TileMode.CLAMP)
            })
        }
        val cellW = w / columns.toFloat()
        labelPaint.textSize = label
        // Clear: the launcher puts a Liquid Glass plate behind each icon, in the App icons glass look (blur, frost,
        // tint, light). Same here, so the glass page's sliders show up in this preview too.
        val clear = st.appearance == IconAppearance.CLEAR
        val plateNight = st.tone.dark(night)
        val look = store.config.style(Surface.APP_ICONS, plateNight)
        val blurred = if (clear) blurredCopy(out, PLATE_BLUR_PX * look.blur / 100f) else null
        for ((i, t) in icons.take(8).withIndex()) {
            val cx = cellW * (i % columns) + cellW / 2
            val y = top + (i / columns) * rowStep
            val box = RectF(cx - icon / 2, y, cx + icon / 2, y + icon)
            if (blurred != null) drawPlate(c, box, blurred, st, look, plateNight)
            if (st.isActive) outline(c, box, st, store.config.style(Surface.APP_ICONS, st.tone.dark(night)))
            c.drawBitmap(t.second, null, box, bmpPaint)
            c.drawText(t.first.take(10), cx, box.bottom + label * 1.45f, labelPaint)
        }
        return out
    }

    /** Same as the launcher's IconRestyler: the glyph ring in the App icons look, sized for this bitmap. */
    private fun renderIcon(p: IconComposer.Prepared, r: IconRender, st: IconStyle): Bitmap {
        val (halo, haloDp) = st.glyphHalo(store.config.style(Surface.APP_ICONS, darkPlate(r)))
        return IconComposer.render(p, r, st.tint, st.shape, st.glyphTint, halo, haloDp * ICON_PX / 60f, st.tintIntensity)
    }

    private fun darkPlate(r: IconRender) = r == IconRender.DARK || r == IconRender.CLEAR_DARK || r == IconRender.TINTED_DARK

    /** The thin dark ring outside each icon (LauncherIcons.drawIconOutline). */
    private fun outline(c: Canvas, box: RectF, st: IconStyle, look: dev.nebula.glass.GlassStyle) {
        val r = RectF(box)
        val inset = minOf(r.width(), r.height()) * IconComposer.PLATE_INSET
        r.inset(inset, inset)
        val k = IconComposer.scaleFactor(RectF(0f, 0f, 1f, 1f), 1, st.shape)
        if (k != 1f) {
            val cx = r.centerX(); val cy = r.centerY()
            r.set(cx - r.width() * k / 2f, cy - r.height() * k / 2f, cx + r.width() * k / 2f, cy + r.height() * k / 2f)
        }
        dev.nebula.glass.GlassOutline.draw(c, st.shape.path(r), look.outline, look.outlineWidthDp * MOCK_DENSITY)
    }

    /** The launcher's Clear plate (LauncherIcons.drawPlate), drawn on the CPU: blurred backdrop, body, rim. */
    private fun drawPlate(c: Canvas, box: RectF, blurred: Bitmap, st: IconStyle, look: dev.nebula.glass.GlassStyle, night: Boolean) {
        val r = RectF(box)
        val inset = minOf(r.width(), r.height()) * IconComposer.PLATE_INSET
        r.inset(inset, inset)
        val k = IconComposer.scaleFactor(RectF(0f, 0f, 1f, 1f), 1, st.shape)
        if (k != 1f) {
            val cx = r.centerX(); val cy = r.centerY()
            r.set(cx - r.width() * k / 2f, cy - r.height() * k / 2f, cx + r.width() * k / 2f, cy + r.height() * k / 2f)
        }
        val radius = st.shape.radius(minOf(r.width(), r.height()))
        c.save()
        c.clipPath(st.shape.path(r))
        c.drawBitmap(blurred, null, RectF(0f, 0f, c.width.toFloat(), c.height.toFloat()), bmpPaint)
        skin.draw(c, r, GlassSkin.uniform(radius), Looks.body(Surface.APP_ICONS, look, night),
            Looks.specular(Surface.APP_ICONS) * look.glow, MOCK_DENSITY, st = look)
        c.restore()
    }

    /** A soft blur of [src] by about [radiusPx]: downscaled in two filtered steps, drawn back up filtered. */
    private fun blurredCopy(src: Bitmap, radiusPx: Float): Bitmap {
        if (radiusPx < 1.5f) return src.copy(Bitmap.Config.ARGB_8888, false)
        val d = (radiusPx / 2f).coerceIn(1f, 48f)
        val mid = kotlin.math.sqrt(d)
        val a = Bitmap.createScaledBitmap(src, maxOf(1, (src.width / mid).toInt()), maxOf(1, (src.height / mid).toInt()), true)
        val b = Bitmap.createScaledBitmap(a, maxOf(1, (src.width / d).toInt()), maxOf(1, (src.height / d).toInt()), true)
        val up = Bitmap.createScaledBitmap(b, a.width, a.height, true)
        return Bitmap.createScaledBitmap(up, src.width, src.height, true)
    }

    private fun tile(icon: Bitmap, render: IconRender, night: Boolean): Bitmap {
        val s = ICON_PX
        val out = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        // Tiles sit on a neutral swatch in the UI; the veil and bezel are baked into the icon itself.
        c.drawBitmap(icon, null, RectF(0f, 0f, s.toFloat(), s.toFloat()), bmpPaint)
        return out
    }

    companion object {
        private const val TAG = "NebulaGlass"
        private const val LAUNCHER = "com.zte.mifavor.launcher"
        private const val ICON_PX = 192
        private const val SAMPLE_COUNT = 8
        /** The launcher's plate backdrop is pre-blurred by 40 px (WallpaperBackdrop.sharedBlurred) at 100 % blur. */
        private const val PLATE_BLUR_PX = 40f
        /** The 1080 px mock is drawn at about a phone's 3x density. */
        private const val MOCK_DENSITY = 3f
        private val FAVOURITES = listOf(
            "com.android.contacts", "com.android.mms", "com.android.messaging", "com.zte.camera", "com.android.camera",
            "com.android.gallery3d", "com.android.settings", "com.tencent.mm", "com.android.deskclock", "com.zte.weather",
            "com.android.calendar", "com.ume.browser", "com.android.chrome", "com.zte.filemanager",
        )
    }
}
