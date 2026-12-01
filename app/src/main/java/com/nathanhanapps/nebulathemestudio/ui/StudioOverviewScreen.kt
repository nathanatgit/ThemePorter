package com.nathanhanapps.nebulathemestudio.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nathanhanapps.nebulaThemePorter.ui.PorterState
import com.nathanhanapps.nebulaThemePorter.ui.openThemesApp
import com.nathanhanapps.nebulaThemePorter.ui.themesAppIntent
import com.nathanhanapps.nebulathemestudio.R
import dev.nebula.glass.StudioPalette
import dev.nebula.glass.Surface as GlassSurface
import dev.nebula.glass.ui.L
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.nathanhanapps.nebulaThemePorter.R as PorterR

@Composable
fun StudioApplySyncScreen(
    porterState: PorterState,
    glassViewModel: GlassViewModel,
    onRequestFileAccess: () -> Unit,
    onSyncBoth: (StudioPalette) -> Unit,
    onSyncIconsOnly: (StudioPalette) -> Unit,
) {
    val glassState by glassViewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val canOpenThemes = remember(context) { themesAppIntent(context) != null }

    var showRestartConfirm by rememberSaveable { mutableStateOf(false) }
    var showExportMenu by rememberSaveable { mutableStateOf(false) }
    var showImportMenu by rememberSaveable { mutableStateOf(false) }

    val activePalette = porterState.studioPalette ?: glassState.studioPalette
    val activeWallpaper = porterState.wallpaperPreview ?: glassState.wallpaper

    val exportDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val ok = runCatching {
            context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(glassViewModel.exportJson().toByteArray()) } != null
        }.getOrDefault(false)
        glassViewModel.postNotice(L(if (ok) "Settings exported" else "Export failed"))
    }
    val importDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val raw = runCatching {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull()
        if (raw.isNullOrBlank()) glassViewModel.postNotice(L("Import failed"))
        else glassViewModel.importJson(raw)
    }

    val areas = remember {
        listOf(
            L("Home screen") to listOf(
                GlassSurface.APP_ICONS,
                GlassSurface.FOLDER,
                GlassSurface.POPUP,
                GlassSurface.HOME_CLOCK,
                GlassSurface.HOME_WIDGET,
            ),
            L("Dock") to listOf(GlassSurface.DOCK),
            L("Widget board") to listOf(GlassSurface.WIDGET_BOARD),
            L("Lock screen") to listOf(
                GlassSurface.LOCK_CLOCK,
                GlassSurface.LOCK_WIDGET,
                GlassSurface.LOCK_SHORTCUT,
                GlassSurface.LOCK_CARD,
            ),
            L("Notifications") to listOf(GlassSurface.NOTIFICATION),
            L("Control centre") to listOf(GlassSurface.CONTROL_CENTER),
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
            item {
                Text(
                    stringResource(R.string.tab_apply_sync),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            // Card 1: System hook status + Restart / Open Themes actions.
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                stringResource(R.string.apply_status_title),
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Surface(
                                shape = CircleShape,
                                color = if (glassState.hooksCanRead) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = if (glassState.hooksCanRead) MaterialTheme.colorScheme.onPrimaryContainer
                                else MaterialTheme.colorScheme.onSecondaryContainer,
                            ) {
                                Text(
                                    text = if (glassState.hooksCanRead) stringResource(R.string.studio_status_xposed_on)
                                    else stringResource(R.string.studio_status_rootless),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                        Text(
                            text = if (glassState.hooksCanRead) stringResource(R.string.apply_active_detail)
                            else stringResource(R.string.studio_rootless_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FilledTonalButton(
                                onClick = { showRestartConfirm = true },
                                modifier = Modifier.weight(1f).height(46.dp),
                            ) {
                                Icon(painterResource(R.drawable.ic_restart), contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(L("Restart apps"), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (canOpenThemes) {
                                OutlinedButton(
                                    onClick = { openThemesApp(context) },
                                    modifier = Modifier.weight(1f).height(46.dp),
                                ) {
                                    Text(stringResource(PorterR.string.open_themes_app), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }

            // Card 2: Wallpaper & Palette Sync.
            if (activePalette != null) {
                item {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(stringResource(R.string.palette_sync_title), style = MaterialTheme.typography.titleMedium)
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(48.dp)
                                        .aspectRatio(9f / 19f)
                                        .clip(MaterialTheme.shapes.small)
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                ) {
                                    if (activeWallpaper != null && !activeWallpaper.isRecycled) {
                                        Image(
                                            activeWallpaper.asImageBitmap(),
                                            contentDescription = null,
                                            modifier = Modifier.fillMaxSize(),
                                            contentScale = ContentScale.Crop,
                                        )
                                    }
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        stringResource(R.string.palette_sync_detail),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        activePalette.swatches.take(6).forEach { swatch ->
                                            Box(
                                                Modifier
                                                    .size(24.dp)
                                                    .clip(CircleShape)
                                                    .background(Color(swatch))
                                                    .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f), CircleShape),
                                            )
                                        }
                                    }
                                }
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilledTonalButton(
                                    onClick = { onSyncBoth(activePalette) },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(stringResource(R.string.palette_sync_both), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                OutlinedButton(onClick = { glassViewModel.applyStudioPalette(activePalette) }) {
                                    Text(stringResource(R.string.palette_sync_glass))
                                }
                                OutlinedButton(onClick = { onSyncIconsOnly(activePalette) }) {
                                    Text(stringResource(R.string.palette_sync_icons))
                                }
                            }
                        }
                    }
                }
            }

            // Card 3: Enabled Surfaces (per-area toggles with expandable sub-surfaces).
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(L("Enabled surfaces"), style = MaterialTheme.typography.titleMedium)
                        areas.forEachIndexed { idx, (areaTitle, surfaces) ->
                            var expanded by rememberSaveable(areaTitle) { mutableStateOf(false) }
                            val enabledCount = surfaces.count { glassState.config.isOn(it) }
                            val anyOn = enabledCount > 0
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (surfaces.size > 1) expanded = !expanded
                                        else glassViewModel.setSurfacesEnabled(surfaces, !anyOn)
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(areaTitle, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                                if (surfaces.size > 1) {
                                    Text(
                                        "$enabledCount/${surfaces.size} ${if (expanded) "⌃" else "⌄"}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 10.dp),
                                    )
                                }
                                Switch(
                                    checked = anyOn,
                                    onCheckedChange = { on -> glassViewModel.setSurfacesEnabled(surfaces, on) },
                                )
                            }
                            if (expanded && surfaces.size > 1) {
                                surfaces.forEach { surface ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 16.dp, top = 2.dp, bottom = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(L(surface.title), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                        Switch(
                                            checked = glassState.config.isOn(surface),
                                            onCheckedChange = { on -> glassViewModel.setSurfacesEnabled(listOf(surface), on) },
                                        )
                                    }
                                }
                            }
                            if (idx < areas.lastIndex) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
            }

            // Card 4: Backup & Restore (+ storage shortcut if not yet granted).
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(L("Backup & restore"), style = MaterialTheme.typography.titleMedium)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FilledTonalButton(onClick = { showExportMenu = true }, modifier = Modifier.weight(1f).height(46.dp)) {
                                Icon(painterResource(R.drawable.ic_export), contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(L("Export settings"), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            OutlinedButton(onClick = { showImportMenu = true }, modifier = Modifier.weight(1f).height(46.dp)) {
                                Icon(painterResource(R.drawable.ic_import), contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(L("Import settings"), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (!porterState.hasFileAccess || glassState.wallpaper == null) {
                            TextButton(onClick = onRequestFileAccess, modifier = Modifier.fillMaxWidth()) {
                                Text(L("Use my real wallpaper in previews and the eyedropper"))
                            }
                        }
                    }
                }
            }
        }

    if (showRestartConfirm) {
        AlertDialog(
            onDismissRequest = { showRestartConfirm = false },
            title = { Text(L("Restart apps?")) },
            text = { Text(L("System UI, launcher, lock screen and widget board restart. Needs root; the screen blanks briefly.")) },
            confirmButton = {
                TextButton(onClick = { showRestartConfirm = false; glassViewModel.restartScopedPackages() }) {
                    Text(L("Restart"))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRestartConfirm = false }) { Text(L("Cancel")) }
            },
        )
    }

    if (showExportMenu) {
        AlertDialog(
            onDismissRequest = { showExportMenu = false },
            title = { Text(L("Export settings")) },
            text = { Text(L("Export saves every setting: Light and Dark looks, every surface, switches, shapes and the lock screen layout.")) },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        showExportMenu = false
                        val cm = context.getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText("Nebula Theme Studio glass settings", glassViewModel.exportJson()))
                        glassViewModel.postNotice(L("Settings copied"))
                    }) { Text(L("Copy to clipboard")) }
                    TextButton(onClick = {
                        showExportMenu = false
                        val name = "nebula-glass-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".json"
                        runCatching { exportDocument.launch(name) }
                            .onFailure { glassViewModel.postNotice(L("Export failed")) }
                    }) { Text(L("Save as a file")) }
                }
            },
            dismissButton = {
                TextButton(onClick = { showExportMenu = false }) { Text(L("Cancel")) }
            },
        )
    }

    if (showImportMenu) {
        AlertDialog(
            onDismissRequest = { showImportMenu = false },
            title = { Text(L("Import settings")) },
            text = { Text(L("Importing replaces all current settings.")) },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        showImportMenu = false
                        val cm = context.getSystemService(ClipboardManager::class.java)
                        val clip = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
                        if (clip.isNullOrBlank()) glassViewModel.postNotice(L("Not a valid Nebula Theme Studio settings file"))
                        else glassViewModel.importJson(clip)
                    }) { Text(L("Paste from clipboard")) }
                    TextButton(onClick = {
                        showImportMenu = false
                        runCatching { importDocument.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
                            .onFailure { glassViewModel.postNotice(L("Import failed")) }
                    }) { Text(L("Choose file")) }
                }
            },
            dismissButton = {
                TextButton(onClick = { showImportMenu = false }) { Text(L("Cancel")) }
            },
        )
    }
}
