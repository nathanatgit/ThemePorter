package com.nathanhanapps.nebulathemestudio.ui

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nathanhanapps.nebulaThemePorter.core.GlassIconMode
import com.nathanhanapps.nebulaThemePorter.storage.StorageAccess
import com.nathanhanapps.nebulaThemePorter.ui.PorterApp
import com.nathanhanapps.nebulaThemePorter.ui.PorterViewModel
import com.nathanhanapps.nebulaThemePorter.ui.Stage
import com.nathanhanapps.nebulathemestudio.R
import kotlinx.coroutines.launch

@Composable
fun StudioApp(
    porterViewModel: PorterViewModel,
    glassViewModel: GlassViewModel,
) {
    val context = LocalContext.current
    val porterState by porterViewModel.state.collectAsStateWithLifecycle()
    val glassState by glassViewModel.state.collectAsStateWithLifecycle()

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    LifecycleResumeEffect(Unit) {
        porterViewModel.refreshFileAccess()
        glassViewModel.onResume()
        onPauseOrDispose { glassViewModel.onPause() }
    }

    LaunchedEffect(glassState.openGlassTabRequest) {
        if (glassState.openGlassTabRequest > 0) selectedTab = 1
    }

    LaunchedEffect(glassState.notice) {
        glassState.notice?.let { msg ->
            snackbar.showSnackbar(msg)
            glassViewModel.consumeNotice()
        }
    }

    LaunchedEffect(porterState.stage, porterState.options.glassIconMode) {
        if (porterState.stage == Stage.DONE && porterState.options.glassIconMode == GlassIconMode.XPOSED_LIVE) {
            glassViewModel.setSurfacesEnabled(listOf(dev.nebula.glass.Surface.APP_ICONS), true)
        }
    }

    val allFilesAccess = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        porterViewModel.refreshFileAccess()
    }
    val legacyAccess = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        porterViewModel.refreshFileAccess()
    }
    val requestFileAccess: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { allFilesAccess.launch(StorageAccess.appSettingsIntent(context)) }
                .onFailure { runCatching { allFilesAccess.launch(StorageAccess.generalSettingsIntent()) } }
        } else {
            legacyAccess.launch(StorageAccess.legacyPermissions)
        }
    }

    val showBottomBar = !(selectedTab == 0 && porterState.stage != Stage.HOME)
    val statusBadgeText = if (glassState.hooksCanRead) stringResource(R.string.studio_status_xposed_on)
    else stringResource(R.string.studio_status_rootless)

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (showBottomBar) {
                NavigationBar {
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = { Icon(painterResource(R.drawable.ic_image), contentDescription = null, modifier = Modifier.size(22.dp)) },
                        label = { Text(stringResource(R.string.tab_themes)) },
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = { Icon(painterResource(R.drawable.ic_drop), contentDescription = null, modifier = Modifier.size(22.dp)) },
                        label = { Text(stringResource(R.string.tab_liquid_glass)) },
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        icon = { Icon(painterResource(R.drawable.ic_grid), contentDescription = null, modifier = Modifier.size(22.dp)) },
                        label = { Text(stringResource(R.string.tab_apply_sync)) },
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (selectedTab) {
                0 -> PorterApp(
                    viewModel = porterViewModel,
                    statusBadgeText = statusBadgeText,
                    liveGlassLookProvider = { glassViewModel.state.value.activeLook },
                    onSyncPaletteToGlass = { palette ->
                        glassViewModel.applyStudioPalette(palette)
                        glassViewModel.postNotice(context.getString(R.string.palette_synced_both))
                    },
                    onApplyPairedGlass = { raw ->
                        glassViewModel.importJson(raw)
                        selectedTab = 1
                    },
                )
                1 -> GlassStudioScreen(viewModel = glassViewModel)
                2 -> StudioApplySyncScreen(
                    porterState = porterState,
                    glassViewModel = glassViewModel,
                    onRequestFileAccess = requestFileAccess,
                    onSyncBoth = { palette ->
                        porterViewModel.syncFromStudioPalette(palette)
                        glassViewModel.applyStudioPalette(palette)
                        glassViewModel.postNotice(context.getString(R.string.palette_synced_both))
                    },
                    onSyncIconsOnly = { palette ->
                        porterViewModel.syncFromStudioPalette(palette)
                        glassViewModel.postNotice(context.getString(R.string.palette_synced_icons))
                    },
                )
            }
        }
    }
}
