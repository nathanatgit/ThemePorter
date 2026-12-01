package com.nathanhanapps.nebulathemestudio.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.nathanhanapps.nebulathemestudio.R
import dev.nebula.glass.IconAppearance
import dev.nebula.glass.ui.L

/** The hub's two tabs: what is switched on, and how it looks. */
enum class HubTab { STYLE, SETTINGS }

/** The settings hub: a Style tab (icons, glass looks), then a Settings tab (module status, parts on/off, backup). */
@Composable
fun HomeScreen(
    tab: HubTab,
    onTab: (HubTab) -> Unit,
    glass: GlassUiState,
    icons: IconsUiState,
    onOpenIcons: () -> Unit,
    onEditOnHome: () -> Unit,
    onOpenGlass: () -> Unit,
    onOpenPart: (StudioPart) -> Unit,
    onTogglePart: (StudioPart, Boolean) -> Unit,
    onRestart: () -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) {
            when (tab) {
                HubTab.STYLE -> StyleTab(glass, icons, onOpenIcons, onEditOnHome, onOpenGlass, onOpenPart)
                HubTab.SETTINGS -> SettingsTab(glass, onTogglePart, onRestart, onExport, onImport)
            }
        }
        NavigationBar {
            NavigationBarItem(
                selected = tab == HubTab.STYLE,
                onClick = { onTab(HubTab.STYLE) },
                icon = { Icon(painterResource(R.drawable.ic_drop), contentDescription = null) },
                label = { Text(L("Style")) },
            )
            NavigationBarItem(
                selected = tab == HubTab.SETTINGS,
                onClick = { onTab(HubTab.SETTINGS) },
                icon = { Icon(painterResource(R.drawable.ic_tune), contentDescription = null) },
                label = { Text(L("Settings")) },
            )
        }
    }
}

@Composable
private fun HubHeader(glass: GlassUiState, onRestart: (() -> Unit)?) {
    Column(Modifier.statusBarsPadding().padding(start = 20.dp, end = 20.dp, top = 20.dp)) {
        Text(L("Nebula Studio"), style = MaterialTheme.typography.displaySmall)
        if (onRestart != null) {
            Spacer(Modifier.height(10.dp))
            StatusPill(glass.hooksCanRead, onRestart)
        }
    }
}

/** Every on/off switch in one place; tapping a row only toggles it. */
@Composable
private fun SettingsTab(
    glass: GlassUiState,
    onTogglePart: (StudioPart, Boolean) -> Unit,
    onRestart: () -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { HubHeader(glass, onRestart) }
        item { SectionLabel(L("Parts")) }
        item {
            GroupCard {
                val parts = StudioPart.all
                parts.forEachIndexed { i, part ->
                    val on = part.surfaces.any { glass.config.isOn(it) }
                    SettingRow(
                        title = part.title,
                        subtitle = part.subtitle,
                        icon = part.icon,
                        badgeColor = part.color,
                        checked = on,
                        onCheckedChange = { onTogglePart(part, it) },
                    )
                    if (i < parts.lastIndex) RowDivider()
                }
            }
        }
        item { SectionLabel(L("Backup")) }
        item {
            GroupCard {
                SettingRow(L("Export settings"), L("Every look, part, icon style and layout as one file"), R.drawable.ic_export, 0xFF8E8E93, onClick = onExport)
                RowDivider()
                SettingRow(L("Import settings"), L("Also reads nebulaColorize backups"), R.drawable.ic_import, 0xFF8E8E93, onClick = onImport)
            }
        }
    }
}

/** Everything that changes how things look: the real icon preview, the shared glass look, each part's look. */
@Composable
private fun StyleTab(
    glass: GlassUiState,
    icons: IconsUiState,
    onOpenIcons: () -> Unit,
    onEditOnHome: () -> Unit,
    onOpenGlass: () -> Unit,
    onOpenPart: (StudioPart) -> Unit,
) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
        item { HubHeader(glass, null) }
        item { SectionLabel(L("Home screen")) }
        item { IconsHero(icons, onOpenIcons, onEditOnHome) }

        item { SectionLabel(L("Liquid Glass")) }
        item {
            GroupCard {
                SettingRow(
                    title = L("Glass look"),
                    subtitle = L("Blur, tint, light and lens shared by every part"),
                    icon = R.drawable.ic_drop,
                    badgeColor = 0xFF0A84FF,
                    onClick = onOpenGlass,
                )
                val parts = StudioPart.all.filter { it.scope != null }
                parts.forEach { part ->
                    RowDivider()
                    val on = part.surfaces.any { glass.config.isOn(it) }
                    val own = !glass.config.follows(part.scope!!, glass.editingDark)
                    SettingRow(
                        title = part.title,
                        subtitle = when {
                            !on -> L("Off · switch on in Settings")
                            own -> L("Own look")
                            else -> L("Glass look")
                        },
                        icon = part.icon,
                        badgeColor = part.color,
                        onClick = { onOpenPart(part) },
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusPill(active: Boolean, onRestart: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(
            shape = CircleShape,
            color = if (active) Color(0x2230D158) else MaterialTheme.colorScheme.errorContainer,
        ) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(if (active) Color(0xFF30D158) else MaterialTheme.colorScheme.error))
                Spacer(Modifier.size(8.dp))
                Text(
                    if (active) L("Module active") else L("Enable in Vector / LSPosed"),
                    style = MaterialTheme.typography.labelLarge,
                    color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onRestart) { Text(L("Restart UI")) }
    }
}

@Composable
private fun IconsHero(icons: IconsUiState, onOpen: () -> Unit, onEditOnHome: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).clip(RoundedCornerShape(26.dp)).clickable(onClick = onOpen),
        shape = RoundedCornerShape(26.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
    ) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(1080f / 600f).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
                icons.preview?.let {
                    Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                }
            }
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column {
                    Text(L("App icons"), style = MaterialTheme.typography.titleMedium)
                    Text(
                        appearanceSummary(icons),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = onEditOnHome, modifier = Modifier.weight(1f)) { Text(L("Edit on home screen")) }
                    FilledTonalButton(onClick = onOpen, modifier = Modifier.weight(1f)) { Text(L("Icon source")) }
                }
            }
        }
    }
}

fun appearanceName(a: IconAppearance) = when (a) {
    IconAppearance.DEFAULT -> L("Default")
    IconAppearance.DARK -> L("Dark")
    IconAppearance.CLEAR -> L("Clear")
    IconAppearance.TINTED -> L("Tinted")
}

private fun appearanceSummary(icons: IconsUiState): String {
    val src = icons.style.source?.let { "${it.label} · ${it.count}" } ?: L("Current theme icons")
    return "${appearanceName(icons.style.appearance)} · $src"
}
