package com.nathanhanapps.nebulathemestudio.ui

import android.app.Application
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.nathanhanapps.nebulathemestudio.R
import dev.nebula.glass.GlassConfig
import dev.nebula.glass.GlassSettings
import dev.nebula.glass.GlassStyle
import dev.nebula.glass.GlobalStyle
import dev.nebula.glass.LightSourceController
import dev.nebula.glass.LockLayout
import dev.nebula.glass.Shapes
import dev.nebula.glass.StatusBarStyle
import dev.nebula.glass.StudioPalette
import dev.nebula.glass.StudioPaletteSync
import dev.nebula.glass.Surface
import dev.nebula.glass.ui.LockWallpaper
import dev.nebula.glass.ui.Palette
import dev.nebula.glass.ui.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class GlassUiState(
    val config: GlassConfig = GlassConfig.defaults(),
    val hooksCanRead: Boolean = true,
    val scope: Surface? = null,
    val editingDark: Boolean = false,
    val colorChannel: Int = CH_ACCENT,
    val subPage: Int = 0,
    val systemAccent: Int = 0xFF425B8E.toInt(),
    val wallpaper: Bitmap? = null,
    val wallpaperColours: List<Int> = emptyList(),
    val studioPalette: StudioPalette? = null,
    val showInkPicker: Boolean = false,
    val pendingDropperChannel: Int = CH_ACCENT,
    val previewTick: Int = 0,
    val notice: String? = null,
    val openGlassTabRequest: Int = 0,
) {
    val activeLook: GlobalStyle
        get() = if (scope == null) config.preset(editingDark).global else config.look(scope, editingDark)

    val followsAll: Boolean
        get() = scope?.let { config.follows(it, editingDark) } ?: true

    fun channelColor(g: GlobalStyle = activeLook, ch: Int = colorChannel): Int = when (ch) {
        CH_EDGE -> if (g.edgeColor != GlassStyle.AUTO) Palette.rgb(g.edgeColor) else 0xFFFFFFFF.toInt()
        CH_GLOW -> if (g.glowColor != GlassStyle.AUTO) Palette.rgb(g.glowColor) else 0xFFFFFFFF.toInt()
        else -> if (g.color != GlassStyle.AUTO) g.color else wallpaperColours.firstOrNull() ?: systemAccent
    }

    companion object {
        const val CH_ACCENT = 0
        const val CH_EDGE = 1
        const val CH_GLOW = 2
    }
}

class GlassViewModel(application: Application) : AndroidViewModel(application) {
    private val app get() = getApplication<Application>()
    private val store = SettingsStore.of(application)
    private val systemNight =
        (application.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    private val systemAccent = Palette.rgb(application.getColor(android.R.color.system_accent1_500))

    private val mutableState = MutableStateFlow(
        GlassUiState(
            config = store.config,
            hooksCanRead = store.hooksCanRead,
            editingDark = systemNight,
            systemAccent = systemAccent,
        ),
    )
    val state: StateFlow<GlassUiState> = mutableState.asStateFlow()

    private var resumed = false
    private val tiltRedraw: () -> Unit = {
        mutableState.update { it.copy(previewTick = it.previewTick + 1) }
    }

    private val moduleStatus: (Boolean) -> Unit = { active -> mutableState.update { it.copy(hooksCanRead = active) } }

    init {
        store.addStatusListener(moduleStatus)
        LightSourceController.addRedraw(tiltRedraw)
        LightSourceController.start(app) { resumed && mutableState.value.config.anySensor() }
        loadWallpaper()
    }

    override fun onCleared() {
        LightSourceController.removeRedraw(tiltRedraw)
        store.removeStatusListener(moduleStatus)
        super.onCleared()
    }

    fun onResume() {
        resumed = true
        store.reload()
        mutableState.update {
            it.copy(
                config = store.config,
                hooksCanRead = store.hooksCanRead,
                previewTick = it.previewTick + 1,
            )
        }
        if (mutableState.value.wallpaper == null) loadWallpaper()
        LightSourceController.update()
    }

    fun onPause() {
        resumed = false
        LightSourceController.update()
    }

    fun handleLaunchIntent(intent: Intent?) {
        intent ?: return
        val isModuleSettings = intent.hasCategory("de.robv.android.xposed.category.MODULE_SETTINGS")
        val sectionLock = intent.getStringExtra("section") == "lock"
        if (isModuleSettings || sectionLock) {
            mutableState.update {
                it.copy(
                    scope = if (sectionLock) Surface.LOCK_WIDGET else it.scope,
                    subPage = 0,
                    openGlassTabRequest = it.openGlassTabRequest + 1,
                )
            }
        }
    }

    fun setSubPage(page: Int) = mutableState.update { it.copy(subPage = page.coerceIn(0, 1)) }

    fun setScope(s: Surface?) = mutableState.update { it.copy(scope = s?.lookKey, previewTick = it.previewTick + 1) }

    fun setEditingDark(dark: Boolean) = mutableState.update { it.copy(editingDark = dark, previewTick = it.previewTick + 1) }

    fun copyFromOppositePreset() {
        val editingDark = mutableState.value.editingDark
        store.copyPreset(fromNight = !editingDark, toNight = editingDark)
        syncFromStore()
    }

    fun setFollowAll(follow: Boolean) {
        val s = mutableState.value.scope ?: return
        store.setFollow(s, mutableState.value.editingDark, follow)
        syncFromStore()
    }

    fun setColorChannel(channel: Int) {
        val cur = mutableState.value
        if (channel == GlassUiState.CH_ACCENT && !cur.activeLook.tinted) {
            val resolved = cur.channelColor(cur.activeLook, GlassUiState.CH_ACCENT)
            editLook { copy(tinted = true, color = resolved) }
        }
        mutableState.update { it.copy(colorChannel = channel) }
    }

    fun setTinted(tinted: Boolean) {
        val cur = mutableState.value
        if (tinted) {
            val resolved = cur.channelColor(cur.activeLook, GlassUiState.CH_ACCENT)
            mutableState.update { it.copy(colorChannel = GlassUiState.CH_ACCENT) }
            editLook { copy(tinted = true, color = resolved) }
        } else {
            editLook { copy(tinted = false) }
        }
    }

    fun applyChannelColor(channel: Int, rgb: Int) {
        val c = Palette.rgb(rgb)
        editLook {
            when (channel) {
                GlassUiState.CH_EDGE -> copy(edgeColor = c)
                GlassUiState.CH_GLOW -> copy(glowColor = c)
                else -> copy(tinted = true, color = c)
            }
        }
    }

    fun resetChannelToWhite() {
        val ch = mutableState.value.colorChannel
        editLook {
            when (ch) {
                GlassUiState.CH_EDGE -> copy(edgeColor = GlassStyle.AUTO)
                GlassUiState.CH_GLOW -> copy(glowColor = GlassStyle.AUTO)
                else -> copy(tinted = false)
            }
        }
    }

    fun editLook(transform: GlobalStyle.() -> GlobalStyle) {
        val cur = mutableState.value
        store.setLook(cur.scope, cur.editingDark, cur.activeLook.transform())
        syncFromStore()
    }

    /** The open part's own Dim (notification centre, control centre, lock screen, widget board). */
    fun setDim(dim: Int) {
        val cur = mutableState.value
        val s = cur.scope ?: return
        store.setDim(s, cur.editingDark, dim)
        syncFromStore()
    }

    fun setShapes(transform: Shapes.() -> Shapes) {
        store.setShapes(store.shapes.transform())
        syncFromStore()
    }

    fun setStatusBar(transform: StatusBarStyle.() -> StatusBarStyle) {
        store.setStatusBar(store.statusBar.transform())
        syncFromStore()
    }

    /** Opens the launcher's dock editor over the home screen (drag the panel and its handles). */
    fun editDockOnHomeScreen() {
        app.sendBroadcast(Intent(GlassSettings.ACTION_EDIT_DOCK).setPackage("com.zte.mifavor.launcher").addFlags(Intent.FLAG_RECEIVER_FOREGROUND))
        app.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Opens the launcher's folder / widget shape editor over the home screen (tap a tile, drag its handles). */
    fun editShapesOnHomeScreen() {
        app.sendBroadcast(Intent(GlassSettings.ACTION_EDIT_SHAPES).setPackage("com.zte.mifavor.launcher").addFlags(Intent.FLAG_RECEIVER_FOREGROUND))
        app.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Stock system apps the module is not yet allowed into (empty when all are in, or the framework is not bound). */
    fun missingAppScope(): List<String> = store.missingScope(GlassSettings.SYSTEM_APPS)

    /** Asks Vector to add the missing stock apps to the module's scope; [done] gets whether it approved. */
    fun requestAppScope(done: (Boolean) -> Unit) {
        val missing = missingAppScope()
        if (missing.isEmpty()) return done(true)
        store.requestScope(missing, done)
    }

    /** Installed supported keyboard apps not yet in Vector's scope. */
    fun missingKeyboardScope(): List<String> {
        val installed = try {
            app.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.inputMethodList?.map { it.packageName }?.toSet()
        } catch (_: Throwable) { null }
        val targets = if (!installed.isNullOrEmpty()) {
            GlassSettings.KEYBOARD_APPS.filter { it in installed }
        } else {
            GlassSettings.KEYBOARD_APPS
        }
        return store.missingScope(targets)
    }

    /** Asks Vector to add missing installed keyboard apps to the module's scope; [done] gets whether it approved. */
    fun requestKeyboardScope(done: (Boolean) -> Unit) {
        val missing = missingKeyboardScope()
        if (missing.isEmpty()) return done(true)
        store.requestScope(missing, done)
    }

    fun setLock(transform: LockLayout.() -> LockLayout) {
        store.setLock(store.lock.transform())
        syncFromStore()
    }

    fun setSurfacesEnabled(surfaces: List<Surface>, enabled: Boolean) {
        store.setOn(surfaces, enabled)
        syncFromStore()
    }

    fun resetActiveLook() {
        store.resetGlobal(mutableState.value.editingDark)
        mutableState.update { it.copy(scope = null) }
        syncFromStore()
    }

    fun openInkPicker(channel: Int) {
        mutableState.update { it.copy(pendingDropperChannel = channel, showInkPicker = true) }
    }

    fun dismissInkPicker() = mutableState.update { it.copy(showInkPicker = false) }

    fun loadImageForPicker(uri: Uri) {
        viewModelScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                LockWallpaper.load(app, uri, maxOf(app.resources.displayMetrics.heightPixels, 1600))
            }
            if (bmp != null) {
                applyLoadedWallpaper(bmp)
                mutableState.update { it.copy(showInkPicker = true) }
            }
        }
    }

    fun applyStudioPalette(palette: StudioPalette) {
        val light = palette.applyToLightGlass(store.config.preset(false).global)
        val dark = palette.applyToDarkGlass(store.config.preset(true).global)
        store.setGlobalPresets(light, dark)
        syncFromStore()
        postNotice(app.getString(R.string.palette_synced_glass))
    }

    fun exportJson(): String = store.exportJson()

    fun importJson(raw: String): Boolean {
        val ok = store.importJson(raw)
        if (ok) {
            syncFromStore()
            postNotice(app.getString(R.string.glass_settings_imported))
        } else {
            postNotice(app.getString(R.string.glass_settings_invalid))
        }
        return ok
    }

    fun restartScopedPackages() {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                val other = listOf("com.zte.mifavor.launcher", "com.zte.mfvkeyguard", "com.zte.mifavor.miboard")
                val script = other.joinToString("; ") { "am force-stop $it" } + "; kill \$(pidof com.android.systemui)"
                try {
                    val p = ProcessBuilder("su", "-c", script).redirectErrorStream(true).start()
                    p.inputStream.readBytes()
                    p.waitFor() == 0
                } catch (_: Exception) {
                    false
                }
            }
            postNotice(
                app.getString(if (ok) R.string.glass_restarted else R.string.glass_restart_failed),
            )
        }
    }

    fun previewStyle(s: Surface): GlassStyle = mutableState.value.config.style(s, mutableState.value.editingDark)

    fun postNotice(message: String) = mutableState.update { it.copy(notice = message) }

    fun consumeNotice() = mutableState.update { it.copy(notice = null) }

    private fun syncFromStore() {
        mutableState.update {
            it.copy(
                config = store.config,
                hooksCanRead = store.hooksCanRead,
                previewTick = it.previewTick + 1,
            )
        }
        LightSourceController.update()
    }

    private fun loadWallpaper() {
        val sysCols = LockWallpaper.systemColors(app)
        val sysPalette = StudioPaletteSync.fromSeeds(
            if (sysCols.isNotEmpty()) sysCols else intArrayOf(systemAccent),
        )
        mutableState.update {
            it.copy(
                wallpaperColours = sysCols.toList(),
                studioPalette = it.studioPalette ?: sysPalette,
            )
        }
        viewModelScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                LockWallpaper.load(app, maxOf(app.resources.displayMetrics.heightPixels, 1600))
            }
            if (bmp != null) applyLoadedWallpaper(bmp)
        }
    }

    private suspend fun applyLoadedWallpaper(bmp: Bitmap) {
        val domAndPalette = withContext(Dispatchers.Default) {
            val dom = LockWallpaper.dominant(bmp)
            val pal = StudioPaletteSync.fromBitmap(bmp)
            dom to pal
        }
        val merged = (mutableState.value.wallpaperColours + domAndPalette.first.toList()).distinct()
        mutableState.update {
            it.copy(
                wallpaper = bmp,
                wallpaperColours = merged,
                studioPalette = domAndPalette.second,
                previewTick = it.previewTick + 1,
            )
        }
    }
}
