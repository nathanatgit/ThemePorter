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
import com.nathanhanapps.nebulaThemePorter.core.SourceIcon
import com.nathanhanapps.nebulaThemePorter.render.Bitmaps
import com.nathanhanapps.nebulaThemePorter.source.SourceExtras
import com.nathanhanapps.nebulaThemePorter.source.IconPackSource
import com.nathanhanapps.nebulaThemePorter.source.InstalledApps
import com.nathanhanapps.nebulaThemePorter.source.MtzSource
import com.nathanhanapps.nebulaThemePorter.source.SourceKind
import com.nathanhanapps.nebulaThemePorter.source.ThemeSource
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlassSkin
import dev.nebula.glass.GrayscaleCurve
import dev.nebula.glass.IconCurve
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
import kotlinx.coroutines.CancellationException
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

data class IndividualApp(
    val app: InstalledApps.LauncherApp,
    val icon: Bitmap,
    val manuallyAssigned: Boolean,
    /** Unadjusted art; curve editing always starts from these original pixels. */
    val baseIcon: Bitmap = icon,
    val curve: GrayscaleCurve = GrayscaleCurve(),
) {
    val component: String get() = "${app.packageName}/${app.activityName}"
}

data class SourceIconChoice(val index: Int, val label: String, val icon: Bitmap)

data class IconsUiState(
    val style: IconStyle = IconStyle(),
    /** Home-screen mock with real installed apps in the current style. */
    val preview: Bitmap? = null,
    /** Three rows of two icons without labels, for the Style tab's gallery. */
    val galleryPreview: Bitmap? = null,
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
    val individualApps: List<IndividualApp>? = null,
    val catalog: List<SourceIconChoice> = emptyList(),
    val catalogTotal: Int = 0,
    val catalogHasMore: Boolean = false,
    val catalogLabel: String? = null,
    val catalogReady: Boolean = false,
    val catalogLoading: Boolean = false,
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
    private var catalogJob: Job? = null
    private var catalogSource: ThemeSource? = null
    private var catalogMatches: List<SourceIcon> = emptyList()
    private var catalogNext = 0
    private var catalogGeneration = 0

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
        catalogSource?.close()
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

    fun importPack(pack: InstalledApps.IconPack) = import(pack.label, SourceDescriptor(SourceKind.ICON_PACK, path = pack.apkPath)) {
        IconPackSource.open(app, File(pack.apkPath))
    }
    fun importApk(uri: Uri) {
        persist(uri)
        import(null, SourceDescriptor(SourceKind.ICON_PACK, uri = uri.toString())) { IconPackSource.open(app, uri) }
    }
    fun importMtz(uri: Uri) {
        persist(uri)
        import(null, SourceDescriptor(SourceKind.MTZ, uri = uri.toString())) { MtzSource.open(app, uri) }
    }

    fun removeSource() {
        val ref = mutable.value.style.source ?: return
        if (ref.kind == KIND_CUSTOM || mutable.value.progress != null) return
        mutable.update { it.copy(progress = 0f, progressLabel = L("Updating icon source…")) }
        viewModelScope.launch {
            try {
                val id = "m" + java.util.UUID.randomUUID().toString().replace("-", "")
                val dir = File(setsDir(), id)
                val result = withContext(Dispatchers.IO) {
                    IconSetWriter.ensureIndex(dir)
                    IconSetWriter.copyAssignments(File(setsDir(), ref.id), dir)
                }
                val replacement = if (result.empty) null else IconSourceRef(id, L("Custom icons"), KIND_CUSTOM, result.count, System.currentTimeMillis())
                prepared.clear()
                edit { copy(source = replacement) }
                mutable.update { it.copy(individualApps = null) }
                withContext(Dispatchers.IO) {
                    if (result.empty) dir.deleteRecursively()
                    File(setsDir(), ref.id).deleteRecursively()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "remove icon source failed", t)
                mutable.update { it.copy(notice = t.message ?: L("This file could not be read.")) }
            } finally {
                mutable.update { it.copy(progress = null) }
            }
        }
    }

    private fun import(label: String?, descriptor: SourceDescriptor, open: suspend () -> ThemeSource) {
        if (mutable.value.progress != null) return
        val previous = mutable.value.style.source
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
                            File(dir, SOURCE_META).writeText(descriptor.toJson().toString())
                            val count = previous?.let { IconSetWriter.copyAssignments(File(setsDir(), it.id), dir).count } ?: result.count
                            IconSourceRef(id, label ?: source.suggestedLabel, kindOf(source.kind), count, System.currentTimeMillis())
                        }
                    }
                }
                if (ref == null) {
                    mutable.update { it.copy(notice = L("None of your apps has an icon in this source.")) }
                } else {
                    prepared.clear()
                    edit { copy(source = ref) }
                    mutable.update { it.copy(individualApps = null) }
                    previous?.takeIf { it.id != ref.id }?.let { old -> withContext(Dispatchers.IO) { File(setsDir(), old.id).deleteRecursively() } }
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

    // ---- Individual assignments ----

    fun loadIndividualApps() {
        if (mutable.value.individualApps != null) return
        viewModelScope.launch {
            val entries = withContext(Dispatchers.IO) {
                val sourceId = mutable.value.style.source?.id
                val index = sourceId?.let(::readIndex)
                val assigned = assignedComponents(sourceId)
                val pm = app.packageManager
                runCatching { InstalledApps.launcherApps(app) }.getOrDefault(emptyList())
                    .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
                    .mapNotNull { launcher ->
                        val drawable = runCatching { pm.getActivityIcon(ComponentName(launcher.packageName, launcher.activityName)) }.getOrNull()
                            ?: return@mapNotNull null
                        val bitmap = Bitmap.createBitmap(APP_ICON_PX, APP_ICON_PX, Bitmap.Config.ARGB_8888)
                        drawable.setBounds(0, 0, APP_ICON_PX, APP_ICON_PX)
                        drawable.draw(Canvas(bitmap))
                        val component = "${launcher.packageName}/${launcher.activityName}"
                        val assignedFile = assigned[component]
                        val entry = index?.optString("c:$component")?.ifEmpty { index.optString("p:${launcher.packageName}") }
                        val sourceFile = entry?.substringBefore('|')?.takeIf { it.matches(Regex("[0-9]{1,6}")) }
                        val base = if (sourceId != null && sourceFile != null) {
                            BitmapFactory.decodeFile(File(File(setsDir(), sourceId), "$sourceFile.png").path)
                        } else null
                        val raw = if (base != null && (base.width != APP_ICON_PX || base.height != APP_ICON_PX)) {
                            Bitmap.createScaledBitmap(base, APP_ICON_PX, APP_ICON_PX, true)
                        } else base ?: bitmap
                        val curve = GrayscaleCurve.fromJson(index?.optJSONArray("t:$component")) ?: GrayscaleCurve()
                        IndividualApp(launcher, IconCurve.apply(raw, curve), assignedFile != null, raw, curve)
                    }
            }
            mutable.update { it.copy(individualApps = entries) }
        }
    }

    fun openCurrentCatalog() {
        val ref = mutable.value.style.source ?: return
        val dir = File(setsDir(), ref.id)
        // Older imports have no source descriptor. Their cached automatic matches remain browsable.
        openCatalog(null) {
            val descriptor = runCatching { SourceDescriptor.fromJson(JSONObject(File(dir, SOURCE_META).readText())) }.getOrNull()
            if (descriptor == null) cachedCatalog(dir, ref.label) else try {
                descriptor.open(app)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                cachedCatalog(dir, ref.label)
            }
        }
    }

    fun openPackCatalog(pack: InstalledApps.IconPack) = openCatalog(pack.label) { IconPackSource.open(app, File(pack.apkPath)) }

    fun openApkCatalog(uri: Uri) {
        persist(uri)
        openCatalog(null) { IconPackSource.open(app, uri) }
    }

    fun openMtzCatalog(uri: Uri) {
        persist(uri)
        openCatalog(null) { MtzSource.open(app, uri) }
    }

    private fun openCatalog(label: String?, open: suspend () -> ThemeSource) {
        catalogJob?.cancel()
        catalogGeneration++
        val previous = catalogSource
        catalogSource = null
        mutable.update { it.copy(catalog = emptyList(), catalogTotal = 0, catalogHasMore = false, catalogLabel = label, catalogReady = false, catalogLoading = true) }
        catalogJob = viewModelScope.launch {
            try {
                if (previous != null) withContext(Dispatchers.IO) { synchronized(previous) { previous.close() } }
                val source = withContext(Dispatchers.IO) { open() }
                catalogSource = source
                catalogNext = 0
                catalogMatches = source.catalogIcons
                mutable.update { it.copy(catalogLabel = label ?: source.suggestedLabel, catalogTotal = catalogMatches.size, catalogHasMore = catalogMatches.isNotEmpty(), catalogReady = true, catalogLoading = false) }
                loadMoreCatalog()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.w(TAG, "catalog open failed", t)
                mutable.update { it.copy(catalogLoading = false, notice = t.message ?: L("This file could not be read.")) }
            }
        }
    }

    fun searchCatalog(query: String) {
        catalogJob?.cancel()
        catalogGeneration++
        catalogNext = 0
        val source = catalogSource ?: return
        val q = query.trim().lowercase()
        catalogMatches = if (q.isEmpty()) source.catalogIcons else source.catalogIcons.filter { icon ->
            q in icon.key.lowercase() || q in (icon.component?.packageName?.lowercase() ?: "") || q in (icon.component?.className?.lowercase() ?: "")
        }
        mutable.update { it.copy(catalog = emptyList(), catalogTotal = catalogMatches.size, catalogHasMore = catalogMatches.isNotEmpty(), catalogLoading = false) }
        loadMoreCatalog()
    }

    fun loadMoreCatalog() {
        if (mutable.value.catalogLoading) return
        val source = catalogSource ?: return
        val start = catalogNext
        if (start >= catalogMatches.size) return
        val end = minOf(start + CATALOG_PAGE, catalogMatches.size)
        val generation = catalogGeneration
        val page = catalogMatches.subList(start, end).mapIndexed { i, icon -> start + i to icon }
        mutable.update { it.copy(catalogLoading = true) }
        catalogJob = viewModelScope.launch {
            val decoded = withContext(Dispatchers.IO) {
                synchronized(source) {
                    page.mapNotNull { (index, icon) ->
                        runCatching { source.decode(icon.id, CATALOG_ICON_PX) }.getOrNull()?.let { bmp ->
                            SourceIconChoice(index, icon.component?.packageName ?: icon.key.substringAfterLast('/').substringBeforeLast('.'), Bitmaps.fit(bmp, CATALOG_ICON_PX))
                        }
                    }
                }
            }
            if (generation == catalogGeneration) {
                catalogNext = end
                mutable.update { it.copy(catalog = it.catalog + decoded, catalogHasMore = end < catalogMatches.size, catalogLoading = false) }
            }
        }
    }

    fun closeCatalog() {
        catalogJob?.cancel()
        catalogGeneration++
        val source = catalogSource
        catalogSource = null
        if (source != null) viewModelScope.launch(Dispatchers.IO) { synchronized(source) { source.close() } }
        catalogMatches = emptyList()
        catalogNext = 0
        mutable.update { it.copy(catalog = emptyList(), catalogTotal = 0, catalogHasMore = false, catalogLabel = null, catalogReady = false, catalogLoading = false) }
    }

    fun assignIcon(target: IndividualApp, choice: SourceIconChoice, onDone: () -> Unit = {}) {
        val source = catalogSource ?: return
        val icon = catalogMatches.getOrNull(choice.index) ?: return
        if (mutable.value.catalogLoading || mutable.value.progress != null) return
        mutable.update { it.copy(catalogLoading = true, progress = 0f, progressLabel = L("Assigning icon…")) }
        viewModelScope.launch {
            try {
                val current = mutable.value.style.source
                val id = current?.id ?: "m${java.util.UUID.randomUUID().toString().replace("-", "")}"
                val dir = File(setsDir(), id)
                val result = withContext(Dispatchers.IO) {
                    IconSetWriter.ensureIndex(dir)
                    synchronized(source) { IconSetWriter.assign(source, icon, target.app, dir) }
                }
                val ref = IconSourceRef(
                    id = id,
                    label = current?.label ?: L("Custom icons"),
                    kind = current?.kind ?: KIND_CUSTOM,
                    count = result.count,
                    version = maxOf(System.currentTimeMillis(), (current?.version ?: 0L) + 1),
                )
                prepared.clear()
                edit { copy(source = ref) }
                mutable.update { state ->
                    state.copy(
                        individualApps = null,
                        catalogLoading = false,
                        notice = L("Icon assigned to %s").replace("%s", target.app.label),
                    )
                }
                loadIndividualApps()
                onDone()
            } catch (t: Throwable) {
                Log.w(TAG, "manual icon assignment failed", t)
                mutable.update { it.copy(catalogLoading = false, notice = t.message ?: L("The selected icon could not be used.")) }
            } finally {
                mutable.update { it.copy(progress = null) }
            }
        }
    }

    fun resetAssignment(target: IndividualApp) {
        val current = mutable.value.style.source ?: return
        if (mutable.value.progress != null) return
        mutable.update { it.copy(progress = 0f, progressLabel = L("Updating icon source…")) }
        viewModelScope.launch {
            try {
                val dir = File(setsDir(), current.id)
                val result = withContext(Dispatchers.IO) { IconSetWriter.removeAssignment(target.component, dir) }
                prepared.clear()
                if (result.empty && current.kind == KIND_CUSTOM) {
                    edit { copy(source = null) }
                    withContext(Dispatchers.IO) { dir.deleteRecursively() }
                } else {
                    edit { copy(source = current.copy(count = result.count, version = maxOf(System.currentTimeMillis(), current.version + 1))) }
                }
                mutable.update { it.copy(individualApps = null) }
                loadIndividualApps()
            } catch (t: Throwable) {
                Log.w(TAG, "reset icon assignment failed", t)
                mutable.update { it.copy(notice = t.message ?: L("The selected icon could not be used.")) }
            } finally {
                mutable.update { it.copy(progress = null) }
            }
        }
    }

    fun setIndividualCurve(target: IndividualApp, curve: GrayscaleCurve, onDone: () -> Unit) {
        if (mutable.value.progress != null) return
        val current = mutable.value.style.source
        if (current == null && curve.isIdentity) { onDone(); return }
        mutable.update { it.copy(progress = 0f, progressLabel = L("Saving icon curve…")) }
        viewModelScope.launch {
            try {
                val id = current?.id ?: "m${java.util.UUID.randomUUID().toString().replace("-", "")}"
                val dir = File(setsDir(), id)
                val result = withContext(Dispatchers.IO) {
                    IconSetWriter.ensureIndex(dir)
                    IconSetWriter.setCurve(target.component, curve, dir)
                }
                val next = if (result.empty && (current == null || current.kind == KIND_CUSTOM)) null else IconSourceRef(
                    id, current?.label ?: L("Custom icons"), current?.kind ?: KIND_CUSTOM, result.count,
                    maxOf(System.currentTimeMillis(), (current?.version ?: 0L) + 1),
                )
                prepared.clear()
                edit { copy(source = next) }
                if (next == null) withContext(Dispatchers.IO) { dir.deleteRecursively() }
                mutable.update { it.copy(individualApps = null) }
                loadIndividualApps()
                onDone()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                Log.w(TAG, "save icon curve failed", t)
                mutable.update { it.copy(notice = t.message ?: L("Could not save the icon curve.")) }
            } finally {
                mutable.update { it.copy(progress = null) }
            }
        }
    }

    private fun assignedComponents(id: String?): Map<String, String> = id?.let { setId ->
        runCatching {
            val overrides = JSONObject(File(File(setsDir(), setId), IconSetWriter.INDEX).readText()).optJSONObject("overrides")
            buildMap {
                overrides?.keys()?.forEach { component ->
                    val file = overrides.optJSONObject(component)?.optString("f").orEmpty()
                    if (file.matches(Regex("[0-9]{1,6}"))) put(component, file)
                }
            }
        }.getOrDefault(emptyMap())
    } ?: emptyMap()

    private fun cachedCatalog(dir: File, label: String): ThemeSource {
        val index = JSONObject(File(dir, IconSetWriter.INDEX).readText())
        val entries = index.optJSONArray("icons")
        val icons = if (entries == null) emptyList() else (0 until entries.length()).mapNotNull { i ->
            val entry = entries.optJSONObject(i) ?: return@mapNotNull null
            val file = entry.optString("f")
            val component = entry.optString("c")
            if (!file.matches(Regex("[0-9]{1,6}"))) null else SourceIcon(file, component)
        }.distinctBy { it.id }
        return object : ThemeSource {
            override val kind = SourceKind.ICON_PACK
            override val fileName = label
            override val suggestedLabel = "$label · ${L("Matched icons only")}"
            override val author = ""
            override val description = ""
            override val icons = icons
            override val extras = SourceExtras()
            override fun readBytes(imageId: String): ByteArray? =
                if (imageId.matches(Regex("[0-9]{1,6}"))) File(dir, "$imageId.png").takeIf(File::isFile)?.readBytes() else null
            override fun close() = Unit
        }
    }

    private fun persist(uri: Uri) {
        runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    private data class SourceDescriptor(val kind: SourceKind, val uri: String? = null, val path: String? = null) {
        fun toJson() = JSONObject().put("kind", kind.name).putOpt("uri", uri).putOpt("path", path)
        suspend fun open(context: android.content.Context): ThemeSource = when (kind) {
            SourceKind.ICON_PACK -> uri?.let { IconPackSource.open(context, Uri.parse(it)) } ?: IconPackSource.open(context, File(requireNotNull(path)))
            SourceKind.MTZ -> uri?.let { MtzSource.open(context, Uri.parse(it)) } ?: MtzSource.open(context, File(requireNotNull(path)))
            SourceKind.ZMTP -> throw IllegalArgumentException("This source is not available for browsing")
        }
        companion object {
            fun fromJson(o: JSONObject) = SourceDescriptor(SourceKind.valueOf(o.getString("kind")), o.optString("uri").ifEmpty { null }, o.optString("path").ifEmpty { null })
        }
    }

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
                    val component = "${s.cn.packageName}/${s.cn.className}"
                    val curve = GrayscaleCurve.fromJson(index?.optJSONArray("t:$component"))
                    val key = if (entry != null) "${s.cn}|${st.source!!.id}:${st.source!!.version}|${st.forceSeparate}"
                        else "${s.cn}|own:${if (curve != null) st.source?.version else 0}|${st.forceSeparate}"
                    return prepared[key] ?: runCatching {
                        val full = entry?.let { BitmapFactory.decodeFile(File(File(setsDir(), st.source!!.id), "${it.substringBefore('|')}.png").path) } ?: s.raw
                        val fg = if (entry == null) s.fg else entry.takeIf { it.endsWith("|fg") }?.let {
                            BitmapFactory.decodeFile(File(File(setsDir(), st.source!!.id), "${it.substringBefore('|')}.fg.png").path)
                        }
                        val curved = if (curve != null) IconCurve.apply(full, curve) else full
                        val curvedFg = if (curve != null && fg != null) IconCurve.apply(fg, curve) else fg
                        IconComposer.prepare(curved, curvedFg, ICON_PX, force = st.forceSeparate)
                    }.getOrNull()?.also { prepared[key] = it }
                }
                val preps = samples.map { it to prep(it) }
                val render = st.render(night)
                val icons = preps.map { (s, p) -> Triple(s.label, p?.let { renderIcon(it, render, st) } ?: s.raw, p) }
                val preview = mock(icons, st, night)
                val galleryPreview = mock(icons, st, night, w = 540, h = 720, columns = 2, rows = 3, icon = 172f, top = 50f, rowStep = 224f, label = 0f)
                val tiles = (0 until 4).map { i ->
                    val p = preps.firstOrNull()?.second ?: return@map null
                    val t = st.copy(appearance = IconAppearance.values()[i])
                    tile(renderIcon(p, t.render(night), t), t.render(night), night)
                }
                Triple(preview, galleryPreview, tiles) to icons.map { dev.nebula.glass.ui.PreviewIcon(it.first, it.second) }
            }
            val (views, styled) = out
            mutable.update { it.copy(preview = views.first, galleryPreview = views.second, tiles = views.third, styledIcons = styled) }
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
        // Component-specific manual choices always win over automatic source matches.
        o.optJSONObject("overrides")?.let { overrides ->
            overrides.keys().forEach { component ->
                val e = overrides.optJSONObject(component) ?: return@forEach
                val f = e.optString("f")
                if (f.matches(Regex("[0-9]{1,6}"))) flat.put("c:$component", if (e.optBoolean("fg")) "$f|fg" else f)
            }
        }
        o.optJSONObject("curves")?.let { curves ->
            curves.keys().forEach { component ->
                GrayscaleCurve.fromJson(curves.optJSONArray(component))?.takeUnless { it.isIdentity }?.let { flat.put("t:$component", it.toJson()) }
            }
        }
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
        w: Int = 1080, h: Int = 600, columns: Int = 4, rows: Int = 2, icon: Float = 176f, top: Float = 56f, rowStep: Float = 272f, label: Float = 30f,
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
        for ((i, t) in icons.take(columns * rows).withIndex()) {
            val cx = cellW * (i % columns) + cellW / 2
            val y = top + (i / columns) * rowStep
            val box = RectF(cx - icon / 2, y, cx + icon / 2, y + icon)
            if (blurred != null) drawPlate(c, box, blurred, st, look, plateNight)
            if (st.isActive) outline(c, box, st, store.config.style(Surface.APP_ICONS, st.tone.dark(night)))
            c.drawBitmap(t.second, null, box, bmpPaint)
            if (label > 0f) c.drawText(t.first.take(10), cx, box.bottom + label * 1.45f, labelPaint)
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
        const val KIND_CUSTOM = "custom"
        private const val SOURCE_META = "source.json"
        private const val APP_ICON_PX = 96
        private const val CATALOG_ICON_PX = 96
        private const val CATALOG_PAGE = 80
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
