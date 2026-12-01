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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nathanhanapps.nebulaThemePorter.storage.StorageAccess
import com.nathanhanapps.nebulaThemePorter.ui.PorterApp
import com.nathanhanapps.nebulaThemePorter.ui.PorterLaunchKind
import com.nathanhanapps.nebulaThemePorter.ui.PorterLaunchRequest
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
    var launchRequest by remember { mutableStateOf<PorterLaunchRequest?>(null) }
    var launchNonce by rememberSaveable { mutableIntStateOf(0) }
    val snackbar = remember { SnackbarHostState() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    LifecycleResumeEffect(Unit) {
        porterViewModel.refreshFileAccess()
        glassViewModel.onResume()
        onPauseOrDispose { glassViewModel.onPause() }
    }

    LaunchedEffect(glassState.openGlassTabRequest) {
        if (glassState.openGlassTabRequest > 0) selectedTab = 2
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

    val hideBottomBar = selectedTab == 1 && (
        porterState.stage == Stage.LOADING ||
            porterState.stage == Stage.BUILDING ||
            porterState.selectedGridKeys.isNotEmpty()
        )

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (!hideBottomBar) {
                NavigationBar {
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = { Icon(painterResource(R.drawable.ic_grid), contentDescription = null, modifier = Modifier.size(22.dp)) },
                        label = { Text(stringResource(R.string.tab_studio)) },
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = { Icon(painterResource(R.drawable.ic_image), contentDescription = null, modifier = Modifier.size(22.dp)) },
                        label = { Text(stringResource(R.string.tab_theme_icons)) },
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        icon = { Icon(painterResource(R.drawable.ic_drop), contentDescription = null, modifier = Modifier.size(22.dp)) },
                        label = { Text(stringResource(R.string.tab_liquid_glass)) },
                    )
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (selectedTab) {
                0 -> StudioOverviewScreen(
                    porterState = porterState,
                    glassState = glassState,
                    onRequestFileAccess = requestFileAccess,
                    onDismissCrash = porterViewModel::dismissCrash,
                    onLaunchSource = { kind ->
                        launchNonce++
                        launchRequest = PorterLaunchRequest(kind, launchNonce)
                        selectedTab = 1
                    },
                    onOpenProject = { project, build ->
                        porterViewModel.openProject(project, build)
                        selectedTab = 1
                    },
                    onDeleteProject = porterViewModel::deleteProject,
                    onSyncBoth = { palette ->
                        porterViewModel.syncFromStudioPalette(palette)
                        glassViewModel.applyStudioPalette(palette)
                        scope.launch { snackbar.showSnackbar(context.getString(R.string.palette_synced_both)) }
                    },
                    onSyncGlassOnly = { palette ->
                        glassViewModel.applyStudioPalette(palette)
                    },
                    onSyncIconsOnly = { palette ->
                        porterViewModel.syncFromStudioPalette(palette)
                        scope.launch { snackbar.showSnackbar(context.getString(R.string.palette_synced_icons)) }
                    },
                    onApplyPairedGlass = { raw ->
                        glassViewModel.importJson(raw)
                        selectedTab = 2
                    },
                    onOpenLiquidGlass = { selectedTab = 2 },
                )
                1 -> PorterApp(
                    viewModel = porterViewModel,
                    launchRequest = launchRequest,
                    onConsumeLaunchRequest = { launchRequest = null },
                    liveGlassLookProvider = { glassViewModel.state.value.activeLook },
                    onSyncPaletteToGlass = { palette ->
                        glassViewModel.applyStudioPalette(palette)
                        scope.launch { snackbar.showSnackbar(context.getString(R.string.palette_synced_both)) }
                    },
                )
                2 -> GlassStudioScreen(viewModel = glassViewModel)
            }
        }
    }
}
