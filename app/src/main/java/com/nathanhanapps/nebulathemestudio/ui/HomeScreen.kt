@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.nathanhanapps.nebulathemestudio.ui

import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.layout.widthIn
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.nathanhanapps.nebulathemestudio.ui.liquid.LiquidBottomTab
import com.nathanhanapps.nebulathemestudio.ui.liquid.LiquidBottomTabs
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.width
import androidx.compose.material3.FilterChip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.nathanhanapps.nebulathemestudio.R
import dev.nebula.glass.IconAppearance
import dev.nebula.glass.ui.L

/** Space under a hub page's last row for the floating tab bar. */
private val TabBarRoom = 112.dp

/** The hub's two tabs: what is switched on, and how it looks. */
enum class HubTab { STYLE, SETTINGS }

/** The settings hub: a Style tab (icons, glass looks), then a Settings tab (module status, parts on/off, backup). */
@Composable
fun HomeScreen(
    tab: HubTab,
    onTab: (HubTab) -> Unit,
    glass: GlassUiState,
    icons: IconsUiState,
    glassViewModel: GlassViewModel,
    onOpenIcons: () -> Unit,
    onOpenStatusBar: () -> Unit,
    onOpenPart: (StudioPart) -> Unit,
    onTogglePart: (StudioPart, Boolean) -> Unit,
    onRestart: () -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
) {
    // The page scrolls under a floating Liquid Glass tab bar that refracts it.
    val pageBackdrop = rememberLayerBackdrop()
    // LiquidBottomTabs watches the index through snapshotFlow: give it one lambda that reads state.
    val tabNow = rememberUpdatedState(tab)
    val selectedIndex = remember { { tabNow.value.ordinal } }
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().layerBackdrop(pageBackdrop)) {
            when (tab) {
                HubTab.STYLE -> StyleTab(glass, icons, glassViewModel, onOpenIcons, onOpenStatusBar, onOpenPart)
                HubTab.SETTINGS -> SettingsTab(glass, onOpenStatusBar, onTogglePart, onRestart, onExport, onImport)
            }
        }
        LiquidBottomTabs(
            selectedTabIndex = selectedIndex,
            onTabSelected = { onTab(HubTab.entries[it]) },
            backdrop = pageBackdrop,
            tabsCount = HubTab.entries.size,
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                .padding(start = 24.dp, end = 24.dp, bottom = 12.dp).widthIn(max = 260.dp),
        ) {
            LiquidBottomTab(onClick = { onTab(HubTab.STYLE) }) {
                Icon(painterResource(R.drawable.ic_drop), contentDescription = null, modifier = Modifier.size(24.dp))
                Text(L("Style"), style = MaterialTheme.typography.labelSmall)
            }
            LiquidBottomTab(onClick = { onTab(HubTab.SETTINGS) }) {
                Icon(painterResource(R.drawable.ic_tune), contentDescription = null, modifier = Modifier.size(24.dp))
                Text(L("Settings"), style = MaterialTheme.typography.labelSmall)
            }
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
    onOpenStatusBar: () -> Unit,
    onTogglePart: (StudioPart, Boolean) -> Unit,
    onRestart: () -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = TabBarRoom)) {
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
        item {
            Spacer(Modifier.height(10.dp))
            GroupCard {
                SettingRow(
                    title = L("Notification bar"),
                    subtitle = if (glass.config.statusBar.isActive) {
                        statusBarSummary(glass.config.statusBar)
                    } else {
                        L("Icons, count limit and iOS-style status bar")
                    },
                    icon = R.drawable.ic_bell,
                    badgeColor = 0xFF0A84FF,
                    onClick = onOpenStatusBar,
                )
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
        item { SectionLabel(L("About")) }
        item { AboutCard() }
    }
}

/** This project: the Nebula Theme Studio branch of the ThemePorter repository. */
private const val GITHUB_URL = "https://github.com/nathanatgit/ThemePorter/tree/nebula-theme-studio"


/**
 * App version, update check and the project's GitHub page. "Check for updates" is the app's only network access:
 * one request to GitHub's releases API, made only when tapped ([UpdateCheck]); a found update opens its release page.
 */
@Composable
private fun AboutCard() {
    val ctx = LocalContext.current
    val info = remember(ctx) {
        try { ctx.packageManager.getPackageInfo(ctx.packageName, 0) } catch (_: Exception) { null }
    }
    val versionName = info?.versionName ?: "?"
    val version = if (info == null) "?" else "$versionName (${info.longVersionCode})"
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<UpdateCheck.Result?>(null) }
    var support by remember { mutableStateOf(false) }
    if (support) SupportDialog { support = false }
    val open = { url: String ->
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            // No browser installed: nothing to open.
        }
    }
    GroupCard {
        SettingRow(L("Version"), icon = R.drawable.ic_info, badgeColor = 0xFF8E8E93, trailingText = version)
        RowDivider()
        val found = result as? UpdateCheck.Result.Available
        SettingRow(
            title = L("Check for updates"),
            subtitle = when {
                checking -> L("Checking GitHub…")
                found != null -> L("New version available · tap to open")
                result is UpdateCheck.Result.UpToDate -> L("You have the latest version")
                result is UpdateCheck.Result.Failed -> L("Could not reach GitHub")
                else -> L("Asks GitHub for a newer release")
            },
            icon = R.drawable.ic_import,
            badgeColor = 0xFF0A84FF,
            trailingText = found?.let { "v${it.version}" },
            onClick = {
                when {
                    checking -> Unit
                    found != null -> open(found.url)
                    else -> {
                        checking = true
                        scope.launch {
                            result = withContext(Dispatchers.IO) { UpdateCheck.check(versionName) }
                            checking = false
                        }
                    }
                }
            },
        )
        RowDivider()
        SettingRow(
            title = L("Support"),
            subtitle = L("WeChat Pay"),
            icon = R.drawable.ic_heart,
            badgeColor = 0xFF07C160,
            onClick = { support = true },
        )
        RowDivider()
        SettingRow(
            title = "GitHub",
            subtitle = "nathanatgit/ThemePorter · nebula-theme-studio",
            icon = R.drawable.ic_github,
            badgeColor = 0xFF24292F,
            onClick = { open(GITHUB_URL) },
        )
    }
}

/**
 * Everything that changes how things look: a gallery of 3:4 portrait previews (app icons and each glass part, drawn on
 * the real screen over the current wallpaper; tap one to adjust it), then the shared Glass look's controls.
 */
@Composable
private fun StyleTab(
    glass: GlassUiState,
    icons: IconsUiState,
    glassViewModel: GlassViewModel,
    onOpenIcons: () -> Unit,
    onOpenStatusBar: () -> Unit,
    onOpenPart: (StudioPart) -> Unit,
) = GlassEditorHost(glassViewModel) { actions ->
  // The previews stay pinned at the top (as on the App icons page) while the glass controls scroll under them.
  Column(Modifier.fillMaxSize()) {
    HubHeader(glass, null)
    SectionLabel(L("Preview"))
    PreviewGallery(glass, icons, glassViewModel, onOpenIcons, onOpenStatusBar, onOpenPart)
    Text(
        L("Tap a preview to adjust that part"),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
    )
    LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = TabBarRoom)) {
        item {
            Row(Modifier.fillMaxWidth().padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    SectionLabel(L("Glass look"))
                }
                FilterChip(
                    selected = glass.editingDark,
                    onClick = { glassViewModel.setEditingDark(!glass.editingDark) },
                    label = { Text(if (glass.editingDark) "☾ ${L("Dark")}" else "☀ ${L("Light")}", maxLines = 1) },
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        }
        item {
            Text(
                L("Shared by every part that follows it"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 4.dp),
            )
        }
        // The shared look is edited here; a part's page edits that part.
        if (glass.scope == null) glassLookItems(glass, glassViewModel, actions)
    }
  }
}

/** Portrait previews of every part, side by side; each opens its settings. */
@Composable
private fun PreviewGallery(
    glass: GlassUiState,
    icons: IconsUiState,
    vm: GlassViewModel,
    onOpenIcons: () -> Unit,
    onOpenStatusBar: () -> Unit,
    onOpenPart: (StudioPart) -> Unit,
) {
    val parts = StudioPart.all.filter { it.scope != null }
    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            GalleryCard(L("App icons"), appearanceSummary(icons), onOpenIcons) {
                icons.galleryPreview?.let {
                    Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                }
            }
        }
        item {
            val statusBar = glass.config.statusBar
            GalleryCard(L("Notification bar"), statusBarSummary(statusBar), onOpenStatusBar) {
                StatusBarPreviewStrip(
                    style = statusBar,
                    previewIcons = icons.styledIcons,
                    wallpaper = glass.wallpaper,
                    darkBar = glass.editingDark,
                    compact = true,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        items(parts, key = { it.scope!!.key }) { part ->
            val on = part.surfaces.any { glass.config.isOn(it) }
            val own = !glass.config.follows(part.scope!!, glass.editingDark)
            GalleryCard(
                title = part.title,
                subtitle = when {
                    !on -> L("Off · switch on in Settings")
                    own -> L("Own look")
                    else -> L("Follows glass look")
                },
                onClick = { onOpenPart(part) },
            ) {
                PartPreview(vm, part.scope, icons.styledIcons, Modifier.fillMaxSize(), gallery = true)
            }
        }
    }
}

@Composable
private fun GalleryCard(title: String, subtitle: String, onClick: () -> Unit, preview: @Composable () -> Unit) {
    Column(Modifier.width(144.dp)) {
        Box(
            Modifier.fillMaxWidth().aspectRatio(3f / 4f).clip(RoundedCornerShape(22.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            preview()
            // Above the preview view, so a tap anywhere opens the part.
            Box(Modifier.matchParentSize().clickable(onClick = onClick))
        }
        Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 4.dp, top = 8.dp))
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 4.dp))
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
