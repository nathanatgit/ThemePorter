package com.nathanhanapps.nebulathemestudio.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.draw.drawBehind
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.nathanhanapps.nebulathemestudio.ui.liquid.LocalGlassBackdrop
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.nebula.glass.Surface as GlassSurface
import dev.nebula.glass.ui.L

/** Where the user is: the hub, the icons page, or the glass look editor for one part (or the shared look). */
sealed interface Page {
    data object Home : Page
    data object Icons : Page
    data object StatusBar : Page
    data class Glass(val scope: GlassSurface?) : Page
}

@Composable
fun StudioApp(glassViewModel: GlassViewModel, iconsViewModel: IconsViewModel) {
    val context = LocalContext.current
    val glass by glassViewModel.state.collectAsStateWithLifecycle()
    val icons by iconsViewModel.state.collectAsStateWithLifecycle()
    val stack = remember { mutableStateListOf<Page>(Page.Home) }
    val snackbar = remember { SnackbarHostState() }
    var tab by rememberSaveable { mutableStateOf(HubTab.STYLE) }

    fun open(p: Page) {
        if (p is Page.Glass) glassViewModel.setScope(p.scope)
        stack.add(p)
    }

    fun back() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
        // The Style tab edits the shared look; a part's page edits that part.
        when (val top = stack.last()) {
            is Page.Glass -> glassViewModel.setScope(top.scope)
            else -> glassViewModel.setScope(null)
        }
    }

    BackHandler(enabled = stack.size > 1) { back() }

    LifecycleResumeEffect(Unit) {
        glassViewModel.onResume()
        iconsViewModel.onResume()
        onPauseOrDispose { glassViewModel.onPause() }
    }
    // Lock-screen long-press "Nebula Studio lock screen" and Vector's module settings land here.
    LaunchedEffect(glass.openGlassTabRequest) {
        if (glass.openGlassTabRequest > 0) {
            val scope = glass.scope
            while (stack.size > 1) stack.removeAt(stack.lastIndex)
            tab = HubTab.STYLE
            if (scope != null) open(Page.Glass(scope))
        }
    }
    LaunchedEffect(glass.wallpaper) { iconsViewModel.setWallpaper(glass.wallpaper) }
    LaunchedEffect(glass.notice) {
        glass.notice?.let { snackbar.showSnackbar(it); glassViewModel.consumeNotice() }
    }
    LaunchedEffect(icons.notice) {
        icons.notice?.let { snackbar.showSnackbar(it); iconsViewModel.consumeNotice() }
    }

    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val ok = runCatching {
            context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(glassViewModel.exportJson().toByteArray()) } != null
        }.getOrDefault(false)
        glassViewModel.postNotice(if (ok) L("Settings exported") else L("Could not write the file"))
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val text = runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull()
        if (text != null) glassViewModel.importJson(text) else glassViewModel.postNotice(L("Could not read the file"))
        iconsViewModel.onResume()
    }

    val glassBackdrop = rememberLayerBackdrop()
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Box(Modifier.fillMaxSize()) {
            // What the glass controls refract: the page background, as its own layer behind every page.
            val surface = MaterialTheme.colorScheme.surface
            Box(Modifier.fillMaxSize().layerBackdrop(glassBackdrop).drawBehind { drawRect(surface) })
            CompositionLocalProvider(LocalGlassBackdrop provides glassBackdrop) {
            AnimatedContent(
                targetState = stack.last(),
                transitionSpec = {
                    val forward = stack.size > 1 && targetState == stack.last() && initialState != targetState && targetState !is Page.Home
                    if (forward) (slideInHorizontally { it / 4 } + fadeIn()) togetherWith (slideOutHorizontally { -it / 8 } + fadeOut())
                    else (slideInHorizontally { -it / 8 } + fadeIn()) togetherWith (slideOutHorizontally { it / 4 } + fadeOut())
                },
                label = "page",
            ) { page ->
                when (page) {
                    Page.Home -> HomeScreen(
                        tab = tab,
                        onTab = { tab = it },
                        glass = glass,
                        icons = icons,
                        glassViewModel = glassViewModel,
                        onOpenIcons = { open(Page.Icons) },
                        onOpenStatusBar = { open(Page.StatusBar) },
                        onOpenPart = { part -> open(Page.Glass(part.scope)) },
                        onTogglePart = { part, on -> glassViewModel.setSurfacesEnabled(part.surfaces, on) },
                        onRestart = glassViewModel::restartScopedPackages,
                        onExport = { export.launch("nebula-studio-settings.json") },
                        onImport = { import.launch(arrayOf("application/json", "text/plain", "*/*")) },
                    )
                    Page.Icons -> IconsScreen(
                        state = icons,
                        swatches = listOf(glass.systemAccent) + glass.wallpaperColours,
                        vm = iconsViewModel,
                        onBack = ::back,
                        onOpenPlateLook = { open(Page.Glass(GlassSurface.APP_ICONS)) },
                    )
                    Page.StatusBar -> StatusBarScreen(
                        state = glass,
                        previewIcons = icons.styledIcons,
                        vm = glassViewModel,
                        onBack = ::back,
                    )
                    is Page.Glass -> GlassStudioScreen(viewModel = glassViewModel, iconPreview = icons.preview, previewIcons = icons.styledIcons, onBack = ::back)
                }
            }
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
        }
    }
}
