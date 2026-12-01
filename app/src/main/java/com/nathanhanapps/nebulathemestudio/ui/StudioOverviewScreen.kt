package com.nathanhanapps.nebulathemestudio.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nathanhanapps.nebulaThemePorter.core.GlassIconMode
import com.nathanhanapps.nebulaThemePorter.storage.SavedProject
import com.nathanhanapps.nebulaThemePorter.storage.StorageAccess
import com.nathanhanapps.nebulaThemePorter.ui.CrashNoticeCard
import com.nathanhanapps.nebulaThemePorter.ui.NoticeCard
import com.nathanhanapps.nebulaThemePorter.ui.PorterLaunchKind
import com.nathanhanapps.nebulaThemePorter.ui.PorterState
import com.nathanhanapps.nebulaThemePorter.ui.SavedProjectCard
import com.nathanhanapps.nebulaThemePorter.ui.SavedProjectSheet
import com.nathanhanapps.nebulaThemePorter.ui.openThemesApp
import com.nathanhanapps.nebulaThemePorter.ui.themesAppIntent
import com.nathanhanapps.nebulathemestudio.R
import dev.nebula.glass.StudioPalette
import com.nathanhanapps.nebulaThemePorter.R as PorterR

@Composable
fun StudioOverviewScreen(
    porterState: PorterState,
    glassState: GlassUiState,
    onRequestFileAccess: () -> Unit,
    onDismissCrash: () -> Unit,
    onLaunchSource: (PorterLaunchKind) -> Unit,
    onOpenProject: (SavedProject, Boolean) -> Unit,
    onDeleteProject: (String) -> Unit,
    onSyncBoth: (StudioPalette) -> Unit,
    onSyncGlassOnly: (StudioPalette) -> Unit,
    onSyncIconsOnly: (StudioPalette) -> Unit,
    onApplyPairedGlass: (String) -> Unit,
    onOpenLiquidGlass: () -> Unit,
) {
    val context = LocalContext.current
    val canOpenThemes = remember(context) { themesAppIntent(context) != null }
    var projectMenu by remember { mutableStateOf<SavedProject?>(null) }
    var projectToRemove by remember { mutableStateOf<SavedProject?>(null) }

    val activePalette = porterState.studioPalette ?: glassState.studioPalette
    val activeWallpaper = porterState.wallpaperPreview ?: glassState.wallpaper
    val iconModeLabel = when (porterState.options.glassIconMode) {
        GlassIconMode.OFF -> stringResource(R.string.glassify_mode_off)
        GlassIconMode.BAKED_ZMTP -> stringResource(R.string.glassify_mode_baked)
        GlassIconMode.XPOSED_LIVE -> stringResource(R.string.glassify_mode_xposed)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ) {
                            Text(
                                text = if (glassState.hooksCanRead) stringResource(R.string.studio_status_xposed_on)
                                else stringResource(R.string.studio_status_rootless),
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.72f),
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ) {
                            Text(
                                text = iconModeLabel,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Text(
                        stringResource(R.string.studio_app_name),
                        style = MaterialTheme.typography.headlineMedium,
                    )
                    Text(
                        stringResource(R.string.studio_hero_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (!glassState.hooksCanRead) {
                        Text(
                            stringResource(R.string.studio_rootless_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                        )
                    }
                }
            }
        }

        porterState.lastCrash?.let { crash ->
            item {
                CrashNoticeCard(
                    report = crash,
                    onCopy = { report ->
                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
                            ?.setPrimaryClip(ClipData.newPlainText(context.getString(PorterR.string.last_crash_title), report))
                        Toast.makeText(context, PorterR.string.crash_copied, Toast.LENGTH_SHORT).show()
                    },
                    onDismiss = onDismissCrash,
                )
            }
        }

        if (!porterState.hasFileAccess) {
            item {
                NoticeCard(
                    title = stringResource(PorterR.string.all_files_access_title),
                    detail = stringResource(PorterR.string.all_files_access_detail),
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    actionLabel = stringResource(PorterR.string.open_settings),
                    onAction = onRequestFileAccess,
                )
            }
        }

        if (activePalette != null) {
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.palette_sync_title), style = MaterialTheme.typography.titleMedium)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .width(56.dp)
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
                                                .size(26.dp)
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
                            OutlinedButton(
                                onClick = { onSyncGlassOnly(activePalette) },
                            ) {
                                Text(stringResource(R.string.palette_sync_glass))
                            }
                            OutlinedButton(
                                onClick = { onSyncIconsOnly(activePalette) },
                            ) {
                                Text(stringResource(R.string.palette_sync_icons))
                            }
                        }
                    }
                }
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(stringResource(PorterR.string.create_theme), style = MaterialTheme.typography.titleLarge)
                Text(
                    stringResource(PorterR.string.choose_source),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            StudioActionCard(
                badge = "APP",
                title = stringResource(PorterR.string.installed_icon_pack),
                subtitle = stringResource(PorterR.string.installed_icon_pack_detail),
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                onClick = { onLaunchSource(PorterLaunchKind.INSTALLED_PACK) },
            )
        }
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StudioCompactCard(
                    modifier = Modifier.weight(1f),
                    badge = "APK",
                    title = stringResource(PorterR.string.icon_pack_apk),
                    onClick = { onLaunchSource(PorterLaunchKind.ICON_PACK_APK) },
                )
                StudioCompactCard(
                    modifier = Modifier.weight(1f),
                    badge = "MTZ",
                    title = stringResource(PorterR.string.miui_theme),
                    onClick = { onLaunchSource(PorterLaunchKind.MTZ) },
                )
            }
        }

        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(
                    onClick = onOpenLiquidGlass,
                    modifier = Modifier.weight(1f).height(48.dp),
                    shape = MaterialTheme.shapes.large,
                ) {
                    Text(stringResource(R.string.tab_liquid_glass))
                }
                if (canOpenThemes) {
                    OutlinedButton(
                        onClick = { openThemesApp(context) },
                        modifier = Modifier.weight(1f).height(48.dp),
                        shape = MaterialTheme.shapes.large,
                    ) {
                        Text(stringResource(PorterR.string.open_themes_app), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        if (porterState.savedProjects.isNotEmpty()) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(PorterR.string.saved_tweaks), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(PorterR.string.saved_tweaks_detail),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(porterState.savedProjects.chunked(2)) { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { project ->
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            SavedProjectCard(
                                project = project,
                                onClick = { onOpenProject(project, false) },
                                onLongClick = { projectMenu = project },
                            )
                            val badgeText = buildString {
                                if (project.options.glassIconMode == GlassIconMode.BAKED_ZMTP) append(stringResource(R.string.glassify_badge_baked))
                                else if (project.options.glassIconMode == GlassIconMode.XPOSED_LIVE) append(stringResource(R.string.glassify_badge_xposed))
                                if (project.glassConfigJson != null) {
                                    if (isNotEmpty()) append(" · ")
                                    append(stringResource(R.string.glassify_badge_paired))
                                }
                            }
                            if (badgeText.isNotEmpty()) {
                                Text(
                                    badgeText,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(horizontal = 6.dp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }

        item {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(PorterR.string.private_by_design), style = MaterialTheme.typography.titleSmall)
                    Text(
                        stringResource(PorterR.string.offline_detail),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        if (porterState.hasFileAccess) stringResource(PorterR.string.themes_save_to, StorageAccess.friendlyPath(porterState.outputDir))
                        else stringResource(PorterR.string.save_then_apply),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    projectMenu?.let { project ->
        val rawGlass = project.glassConfigJson
        if (rawGlass != null) {
            AlertDialog(
                onDismissRequest = { projectMenu = null },
                title = { Text(project.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                text = { Text(project.source.fileName, style = MaterialTheme.typography.bodySmall) },
                confirmButton = {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = { projectMenu = null; onApplyPairedGlass(rawGlass) }) {
                            Text(stringResource(R.string.apply_paired_glass))
                        }
                        TextButton(onClick = { projectMenu = null; onOpenProject(project, false) }) {
                            Text(stringResource(PorterR.string.project_edit))
                        }
                        TextButton(onClick = { projectMenu = null; onOpenProject(project, true) }) {
                            Text(stringResource(PorterR.string.project_build))
                        }
                    }
                },
                dismissButton = {
                    TextButton(onClick = { projectMenu = null; projectToRemove = project }) {
                        Text(stringResource(PorterR.string.project_remove))
                    }
                },
            )
        } else {
            SavedProjectSheet(
                project = project,
                onEdit = { projectMenu = null; onOpenProject(project, false) },
                onBuild = { projectMenu = null; onOpenProject(project, true) },
                onRemove = { projectMenu = null; projectToRemove = project },
                onDismiss = { projectMenu = null },
            )
        }
    }

    projectToRemove?.let { project ->
        AlertDialog(
            onDismissRequest = { projectToRemove = null },
            title = { Text(stringResource(PorterR.string.project_remove_title, project.name)) },
            text = { Text(stringResource(PorterR.string.project_remove_detail)) },
            confirmButton = {
                TextButton(onClick = { projectToRemove = null; onDeleteProject(project.id) }) {
                    Text(stringResource(PorterR.string.project_remove))
                }
            },
            dismissButton = {
                TextButton(onClick = { projectToRemove = null }) { Text(stringResource(PorterR.string.cancel)) }
            },
        )
    }
}

@Composable
private fun StudioActionCard(
    badge: String,
    title: String,
    subtitle: String,
    containerColor: Color,
    contentColor: Color,
    onClick: () -> Unit,
) {
    ElevatedCard(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.elevatedCardColors(containerColor = containerColor, contentColor = contentColor),
        elevation = CardDefaults.elevatedCardElevation(defaultElevation = 0.dp),
    ) {
        Row(
            modifier = Modifier.padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(shape = CircleShape, color = contentColor.copy(alpha = 0.14f), contentColor = contentColor) {
                Box(Modifier.size(46.dp), contentAlignment = Alignment.Center) {
                    Text(badge, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = contentColor.copy(alpha = 0.8f))
            }
            Text("›", style = MaterialTheme.typography.headlineSmall)
        }
    }
}

@Composable
private fun StudioCompactCard(
    modifier: Modifier,
    badge: String,
    title: String,
    onClick: () -> Unit,
) {
    ElevatedCard(
        onClick = onClick,
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        elevation = CardDefaults.elevatedCardElevation(defaultElevation = 0.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                Text(badge, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall)
            }
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
