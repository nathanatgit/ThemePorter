@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.nathanhanapps.nebulathemestudio.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nathanhanapps.nebulathemestudio.R
import dev.nebula.glass.GlassStyle
import dev.nebula.glass.GlobalStyle
import dev.nebula.glass.Shapes
import dev.nebula.glass.Surface as GlassSurface
import dev.nebula.glass.ui.InkPicker
import dev.nebula.glass.ui.L
import dev.nebula.glass.ui.Palette
import dev.nebula.glass.ui.PreviewStage
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private const val SYSTEM_UI_PKG = "com.android.systemui"
private const val LOCK_EDITOR_CLASS = "com.zte.mifavor.keyguard.personalclock.MyLockScreenSettingsActivity"

@Composable
fun GlassStudioScreen(viewModel: GlassViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    var showScopeMenu by remember { mutableStateOf(false) }
    var showHexDialog by rememberSaveable { mutableStateOf(false) }
    var showRestartConfirm by rememberSaveable { mutableStateOf(false) }
    var showResetConfirm by rememberSaveable { mutableStateOf(false) }
    var showExportMenu by rememberSaveable { mutableStateOf(false) }
    var showImportMenu by rememberSaveable { mutableStateOf(false) }
    var helpDialog by remember { mutableStateOf<Pair<String, String>?>(null) }

    val pickImageForDropper = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let(viewModel::loadImageForPicker)
    }
    val exportDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val ok = runCatching {
            context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(viewModel.exportJson().toByteArray()) } != null
        }.getOrDefault(false)
        viewModel.postNotice(L(if (ok) "Settings exported" else "Export failed"))
    }
    val importDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val raw = runCatching {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull()
        if (raw.isNullOrBlank()) viewModel.postNotice(L("Import failed"))
        else viewModel.importJson(raw)
    }

    LaunchedEffect(state.notice) {
        state.notice?.let { msg ->
            snackbar.showSnackbar(msg)
            viewModel.consumeNotice()
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            // Top Studio header + Scope selector + Optics/Apply segmented switcher.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    L("Liquid Glass"),
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.weight(1f),
                )
                Box {
                    FilterChip(
                        selected = state.scope != null,
                        onClick = { showScopeMenu = true },
                        label = { Text("${scopeLabel(state.scope)} ▾", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    )
                    DropdownMenu(expanded = showScopeMenu, onDismissRequest = { showScopeMenu = false }) {
                        (listOf<GlassSurface?>(null) + GlassSurface.PANELS).forEach { s ->
                            val own = s != null && !state.config.follows(s, state.editingDark)
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(scopeLabel(s), style = MaterialTheme.typography.bodyMedium)
                                        if (s != null) {
                                            Text(
                                                L(if (own) "Own look" else "Follows all surfaces"),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                },
                                onClick = {
                                    showScopeMenu = false
                                    viewModel.setScope(s)
                                    viewModel.setSubPage(0)
                                },
                            )
                        }
                    }
                }
            }

            SingleChoiceSegmentedButtonRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 10.dp),
            ) {
                SegmentedButton(
                    selected = state.subPage == 0,
                    onClick = { viewModel.setSubPage(0) },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                ) { Text(L("Glass")) }
                SegmentedButton(
                    selected = state.subPage == 1,
                    onClick = { viewModel.setSubPage(1) },
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                ) { Text(L("Apply to")) }
            }

            if (state.subPage == 0) {
                // Hardware-accelerated AGSL PreviewStage embedded cleanly via AndroidView.
                val stageHeight = if (state.scope == null) 252.dp else 196.dp
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 10.dp)
                        .height(stageHeight),
                ) {
                    var renderedScope by remember { mutableStateOf<Any?>(Unit) }
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            PreviewStage(
                                context = ctx,
                                style = { s -> viewModel.previewStyle(s) },
                                shapes = { viewModel.state.value.config.shapes },
                                wallpaper = { viewModel.state.value.wallpaper },
                                nightMode = { viewModel.state.value.editingDark },
                                pick = { s -> viewModel.setScope(s) },
                            ).apply {
                                show(state.scope)
                                renderedScope = state.scope
                            }
                        },
                        update = { stage ->
                            if (renderedScope != state.scope) {
                                stage.show(state.scope)
                                renderedScope = state.scope
                            } else {
                                stage.refresh()
                            }
                            // Read previewTick so Compose invalidates this AndroidView whenever settings/tilt change.
                            state.previewTick
                        },
                    )
                }

                OpticsControlsList(
                    state = state,
                    viewModel = viewModel,
                    onHelp = { title, body -> helpDialog = title to body },
                    onOpenHex = { showHexDialog = true },
                    onEyedropper = {
                        if (state.wallpaper != null) viewModel.openInkPicker(state.colorChannel)
                        else pickImageForDropper.launch("image/*")
                    },
                    onOpenNubiaLockEditor = {
                        val ok = runCatching {
                            context.startActivity(Intent().setClassName(SYSTEM_UI_PKG, LOCK_EDITOR_CLASS))
                            true
                        }.getOrDefault(false)
                        if (!ok) {
                            Toast.makeText(context, L("Long-press the lock screen to edit it"), Toast.LENGTH_SHORT).show()
                        }
                    },
                )
            } else {
                ApplyControlsList(
                    state = state,
                    viewModel = viewModel,
                    onRequestRestart = { showRestartConfirm = true },
                    onRequestReset = { showResetConfirm = true },
                    onExport = { showExportMenu = true },
                    onImport = { showImportMenu = true },
                    onGrantAllFiles = {
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}")),
                            )
                        }
                    },
                )
            }
        }

        SnackbarHost(
            hostState = snackbar,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(16.dp),
        )
    }

    if (state.showInkPicker && state.wallpaper != null) {
        val bmp = state.wallpaper!!
        Dialog(
            onDismissRequest = viewModel::dismissInkPicker,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    InkPicker(ctx, bmp, state.channelColor(state.activeLook, state.pendingDropperChannel)) { picked ->
                        if (picked != null) viewModel.applyChannelColor(state.pendingDropperChannel, picked)
                        viewModel.dismissInkPicker()
                    }
                },
            )
        }
    }

    if (showHexDialog) {
        HexColorDialog(
            initialHex = Palette.hex(state.channelColor()),
            onApply = { parsed ->
                viewModel.applyChannelColor(state.colorChannel, parsed)
                showHexDialog = false
            },
            onDismiss = { showHexDialog = false },
        )
    }

    if (showRestartConfirm) {
        AlertDialog(
            onDismissRequest = { showRestartConfirm = false },
            title = { Text(L("Restart apps?")) },
            text = { Text(L("System UI, launcher, lock screen and widget board restart. Needs root; the screen blanks briefly.")) },
            confirmButton = {
                TextButton(onClick = { showRestartConfirm = false; viewModel.restartScopedPackages() }) {
                    Text(L("Restart"))
                }
            },
            dismissButton = {
                TextButton(onClick = { showRestartConfirm = false }) { Text(L("Cancel")) }
            },
        )
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text(L("Reset the glass look?")) },
            text = { Text(L("Clear style with Blur, Glow, Dim and Optics at 100 %, for the selected Light or Dark preset. Switches and shapes stay as they are.")) },
            confirmButton = {
                TextButton(onClick = { showResetConfirm = false; viewModel.resetActiveLook() }) {
                    Text(L("Reset"))
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetConfirm = false }) { Text(L("Cancel")) }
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
                        cm?.setPrimaryClip(ClipData.newPlainText("Nebula Theme Studio glass settings", viewModel.exportJson()))
                        viewModel.postNotice(L("Settings copied"))
                    }) { Text(L("Copy to clipboard")) }
                    TextButton(onClick = {
                        showExportMenu = false
                        val name = "nebula-glass-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".json"
                        runCatching { exportDocument.launch(name) }
                            .onFailure { viewModel.postNotice(L("Export failed")) }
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
                        if (clip.isNullOrBlank()) viewModel.postNotice(L("Not a valid Nebula Theme Studio settings file"))
                        else viewModel.importJson(clip)
                    }) { Text(L("Paste from clipboard")) }
                    TextButton(onClick = {
                        showImportMenu = false
                        runCatching { importDocument.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }
                            .onFailure { viewModel.postNotice(L("Import failed")) }
                    }) { Text(L("Choose file")) }
                }
            },
            dismissButton = {
                TextButton(onClick = { showImportMenu = false }) { Text(L("Cancel")) }
            },
        )
    }

    helpDialog?.let { (title, body) ->
        AlertDialog(
            onDismissRequest = { helpDialog = null },
            title = { Text(title) },
            text = { Text(body) },
            confirmButton = {
                TextButton(onClick = { helpDialog = null }) { Text(stringResource(android.R.string.ok)) }
            },
        )
    }
}

@Composable
private fun OpticsControlsList(
    state: GlassUiState,
    viewModel: GlassViewModel,
    onHelp: (String, String) -> Unit,
    onOpenHex: () -> Unit,
    onEyedropper: () -> Unit,
    onOpenNubiaLockEditor: () -> Unit,
) {
    val scope = state.scope
    val look = state.activeLook
    val ownLook = scope == null || !state.followsAll
    val shapes = state.config.shapes

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!state.hooksCanRead) {
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                ) {
                    Text(
                        L("Enable Nebula Theme Studio in Vector, then reopen this app."),
                        modifier = Modifier.padding(14.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        if (scope in setOf(GlassSurface.FOLDER, GlassSurface.CONTROL_CENTER, GlassSurface.DOCK, GlassSurface.NOTIFICATION, GlassSurface.LOCK_WIDGET, GlassSurface.HOME_WIDGET)) {
            item {
                GlassCard(title = L("Shapes")) {
                    when (scope) {
                        GlassSurface.HOME_WIDGET -> {
                            TrimRow(L("Widget width"), shapes.widgetWidth) { v -> viewModel.setShapes { copy(widgetWidth = v) } }
                            TrimRow(L("Widget height"), shapes.widgetHeight) { v -> viewModel.setShapes { copy(widgetHeight = v) } }
                            CornerRow(L("Widget corner"), shapes.widgetCorner) { v -> viewModel.setShapes { copy(widgetCorner = v) } }
                        }
                        GlassSurface.FOLDER -> {
                            TrimRow(L("Folder width"), shapes.folderWidth) { v -> viewModel.setShapes { copy(folderWidth = v) } }
                            TrimRow(L("Folder height"), shapes.folderHeight) { v -> viewModel.setShapes { copy(folderHeight = v) } }
                            CornerRow(L("Folder corner"), shapes.folderCorner) { v -> viewModel.setShapes { copy(folderCorner = v) } }
                        }
                        GlassSurface.CONTROL_CENTER -> {
                            CornerRow(L("Tile corner"), shapes.tileCorner) { v -> viewModel.setShapes { copy(tileCorner = v) } }
                        }
                        GlassSurface.NOTIFICATION -> {
                            CornerRow(L("Card corner"), shapes.cardCorner) { v -> viewModel.setShapes { copy(cardCorner = v) } }
                            CornerRow(L("Heads-up corner"), shapes.headsUpCorner) { v -> viewModel.setShapes { copy(headsUpCorner = v) } }
                        }
                        GlassSurface.LOCK_WIDGET -> {
                            CornerRow(L("Notification corner"), shapes.lockCardCorner) { v -> viewModel.setShapes { copy(lockCardCorner = v) } }
                        }
                        GlassSurface.DOCK -> {
                            IntSliderRow(L("Dock width"), shapes.dockWidth, Shapes.MIN_DOCK_WIDTH..100, "${shapes.dockWidth}%") { v ->
                                viewModel.setShapes { copy(dockWidth = v) }
                            }
                            IntSliderRow(L("Dock height"), shapes.dockPad, 0..Shapes.MAX_DOCK_PAD, "${shapes.dockPad} dp") { v ->
                                viewModel.setShapes { copy(dockPad = v) }
                            }
                            CornerRow(L("Dock corner"), shapes.dockCorner) { v -> viewModel.setShapes { copy(dockCorner = v) } }
                        }
                        else -> Unit
                    }
                }
            }
        }

        if (scope == GlassSurface.LOCK_WIDGET) {
            item {
                GlassCard(title = L("Lock screen layout")) {
                    GlassSwitchRow(L("Widgets and shortcuts at bottom"), state.config.lock.bottomWidgets) { on ->
                        viewModel.setLock { copy(bottomWidgets = on) }
                    }
                    GlassSwitchRow(L("Notifications at bottom"), state.config.lock.bottomNotifications) { on ->
                        viewModel.setLock { copy(bottomNotifications = on) }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .clickable(onClick = onOpenNubiaLockEditor)
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(L("Clock, date and custom text"), style = MaterialTheme.typography.bodyMedium)
                            Text(
                                L("Box size, boldness and wallpaper colour filters, in the lock screen editor"),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text("›", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        if (scope != null) {
            item {
                GlassCard {
                    GlassSwitchRow(
                        title = L("Follow all surfaces"),
                        checked = state.followsAll,
                        subtitle = L("Uses the All surfaces look. Switch off to tune this one on its own."),
                    ) { on ->
                        viewModel.setFollowAll(on)
                    }
                }
            }
        }

        item {
            GlassCard(
                title = L("Theme preset"),
                trailing = {
                    TextButton(onClick = viewModel::copyFromOppositePreset) {
                        Text(if (state.editingDark) L("Copy from Light") else L("Copy from Dark"))
                    }
                },
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !state.editingDark,
                        onClick = { viewModel.setEditingDark(false) },
                        label = { Text("☀ ${L("Light theme")}") },
                        modifier = Modifier.weight(1f),
                    )
                    FilterChip(
                        selected = state.editingDark,
                        onClick = { viewModel.setEditingDark(true) },
                        label = { Text("☾ ${L("Dark theme")}") },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        if (ownLook) {
            item {
                StyleChannelsCard(
                    state = state,
                    look = look,
                    viewModel = viewModel,
                    onOpenHex = onOpenHex,
                    onEyedropper = onEyedropper,
                )
            }
            item {
                GlassCard {
                    IntSliderRow(L("Blur"), look.blur, 0..GlobalStyle.MAX_BLUR, "${look.blur}%") { v ->
                        viewModel.editLook { copy(blur = v) }
                    }
                    IntSliderRow(L("Glow"), look.glow, 0..GlobalStyle.MAX_GLOW, "${look.glow}%") { v ->
                        viewModel.editLook { copy(glow = v) }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(L("Glow direction"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            onHelp(
                                L("Glow direction"),
                                L("Static angle: the lit edges stay at the glow angle. Device tilt: they follow how you hold and turn the phone; the glow angle is where they sit when the phone is upright."),
                            )
                        }) { Text("?") }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !look.glowSensor,
                            onClick = { viewModel.editLook { copy(glowSensor = false) } },
                            label = { Text(L("Static angle")) },
                            modifier = Modifier.weight(1f),
                        )
                        FilterChip(
                            selected = look.glowSensor,
                            onClick = { viewModel.editLook { copy(glowSensor = true) } },
                            label = { Text(L("Device tilt")) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    IntSliderRow(L("Glow angle"), look.glowAngle, 0..GlobalStyle.MAX_GLOW_ANGLE, "${look.glowAngle}°") { v ->
                        viewModel.editLook { copy(glowAngle = v) }
                    }
                    if (scope?.hasDim != false) {
                        IntSliderRow(L("Dim"), look.dim, 0..GlobalStyle.MAX_DIM, "${look.dim}%") { v ->
                            viewModel.editLook { copy(dim = v) }
                        }
                    }
                }
            }
            item {
                GlassCard(title = L("Optics")) {
                    if (scope == null || scope.hasLensOptics) {
                        IntSliderRow(L("Refraction"), look.refraction, 0..GlobalStyle.MAX_REFRACTION, "${look.refraction}%") { v ->
                            viewModel.editLook { copy(refraction = v) }
                        }
                        IntSliderRow(L("Dispersion"), look.dispersion, 0..GlobalStyle.MAX_DISPERSION, "${look.dispersion}%") { v ->
                            viewModel.editLook { copy(dispersion = v) }
                        }
                    }
                    if (scope != GlassSurface.WIDGET_BOARD) {
                        IntSliderRow(L("Vibrancy"), look.vibrancy, 0..GlobalStyle.MAX_VIBRANCY, "${look.vibrancy}%") { v ->
                            viewModel.editLook { copy(vibrancy = v) }
                        }
                    }
                    IntSliderRow(L("Frost"), look.frost, 0..GlobalStyle.MAX_FROST, "${look.frost}%") { v ->
                        viewModel.editLook { copy(frost = v) }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
private fun StyleChannelsCard(
    state: GlassUiState,
    look: GlobalStyle,
    viewModel: GlassViewModel,
    onOpenHex: () -> Unit,
    onEyedropper: () -> Unit,
) {
    val activeColor = state.channelColor(look, state.colorChannel)
    val hsv = remember(activeColor) { FloatArray(3).also { android.graphics.Color.colorToHSV(activeColor, it) } }

    GlassCard(
        title = L("Colour channels"),
        trailing = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (state.colorChannel != GlassUiState.CH_ACCENT) {
                    TextButton(onClick = viewModel::resetChannelToWhite) { Text(L("White")) }
                }
                Surface(
                    onClick = onOpenHex,
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                ) {
                    Text(
                        Palette.hex(activeColor),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        },
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = !look.tinted,
                onClick = { viewModel.setTinted(false) },
                label = { Text(L("Clear")) },
                modifier = Modifier.weight(1f),
            )
            FilterChip(
                selected = look.tinted,
                onClick = { viewModel.setTinted(true) },
                label = { Text(L("Tinted")) },
                modifier = Modifier.weight(1f),
            )
        }

        val chLabels = listOf(L("Accent"), L("Edge"), L("Edge glow"))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            chLabels.forEachIndexed { ch, label ->
                val dotColor = if (ch == GlassUiState.CH_ACCENT && !look.tinted) 0x80FFFFFF.toInt() else state.channelColor(look, ch)
                FilterChip(
                    selected = state.colorChannel == ch,
                    onClick = { viewModel.setColorChannel(ch) },
                    label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = {
                        Box(
                            Modifier
                                .size(12.dp)
                                .clip(CircleShape)
                                .background(Color(dotColor))
                                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), CircleShape),
                        )
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        if (state.colorChannel != GlassUiState.CH_ACCENT || look.tinted) {
            IntSliderRow(L("Hue"), hsv[0].roundToInt(), 0..359, "${hsv[0].roundToInt()}°") { h ->
                val next = floatArrayOf(h.toFloat(), hsv[1].coerceAtLeast(0.08f), hsv[2].coerceAtLeast(0.20f))
                viewModel.applyChannelColor(state.colorChannel, android.graphics.Color.HSVToColor(next))
            }
            IntSliderRow(L("Saturation"), (hsv[1] * 100).roundToInt(), 0..100, "${(hsv[1] * 100).roundToInt()}%") { s ->
                val next = floatArrayOf(hsv[0], s / 100f, hsv[2].coerceAtLeast(0.25f))
                viewModel.applyChannelColor(state.colorChannel, android.graphics.Color.HSVToColor(next))
            }
            if (state.colorChannel == GlassUiState.CH_ACCENT) {
                IntSliderRow(L("Tint intensity"), look.intensity, 0..GlobalStyle.MAX_INTENSITY, "${look.intensity}%") { v ->
                    viewModel.editLook { copy(intensity = v) }
                }
            } else {
                val br = (((hsv[2] - 0.20f) / 0.80f) * 100f).roundToInt().coerceIn(0, 100)
                IntSliderRow(L("Brightness"), br, 0..100, "${(hsv[2] * 100).roundToInt()}%") { v ->
                    val vNorm = (0.20f + 0.80f * (v / 100f)).coerceIn(0.20f, 1f)
                    viewModel.applyChannelColor(state.colorChannel, android.graphics.Color.HSVToColor(floatArrayOf(hsv[0], hsv[1], vNorm)))
                }
            }

            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                QuickColorChip(state.systemAccent, L("System colour"), activeColor) {
                    viewModel.applyChannelColor(state.colorChannel, state.systemAccent)
                }
                state.wallpaperColours.take(3).forEachIndexed { idx, col ->
                    QuickColorChip(col, if (idx == 0) L("Wallpaper colour") else "${L("Wallpaper colour")} ${idx + 1}", activeColor) {
                        viewModel.applyChannelColor(state.colorChannel, col)
                    }
                }
                FilledTonalButton(onClick = onEyedropper) {
                    Icon(painterResource(R.drawable.ic_dropper), contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(L("Pick from the wallpaper or an image"))
                }
            }
        }
    }
}

@Composable
private fun ApplyControlsList(
    state: GlassUiState,
    viewModel: GlassViewModel,
    onRequestRestart: () -> Unit,
    onRequestReset: () -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
    onGrantAllFiles: () -> Unit,
) {
    val areas = remember {
        listOf(
            L("Home screen") to listOf(GlassSurface.FOLDER, GlassSurface.POPUP, GlassSurface.HOME_CLOCK, GlassSurface.HOME_WIDGET),
            L("Dock") to listOf(GlassSurface.DOCK),
            L("Widget board") to listOf(GlassSurface.WIDGET_BOARD),
            L("Lock screen") to listOf(GlassSurface.LOCK_CLOCK, GlassSurface.LOCK_WIDGET, GlassSurface.LOCK_SHORTCUT, GlassSurface.LOCK_CARD),
            L("Notifications") to listOf(GlassSurface.NOTIFICATION),
            L("Control centre") to listOf(GlassSurface.CONTROL_CENTER),
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            GlassCard {
                areas.forEachIndexed { idx, (areaTitle, surfaces) ->
                    var expanded by rememberSaveable(areaTitle) { mutableStateOf(false) }
                    val anyOn = surfaces.any { state.config.isOn(it) }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (surfaces.size > 1) expanded = !expanded
                                else viewModel.setSurfacesEnabled(surfaces, !anyOn)
                            }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(areaTitle, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        if (surfaces.size > 1) {
                            Text(if (expanded) "⌃" else "⌄", modifier = Modifier.padding(horizontal = 10.dp))
                        }
                        Switch(
                            checked = anyOn,
                            onCheckedChange = { on -> viewModel.setSurfacesEnabled(surfaces, on) },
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
                                Text(surface.title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                                Switch(
                                    checked = state.config.isOn(surface),
                                    onCheckedChange = { on -> viewModel.setSurfacesEnabled(listOf(surface), on) },
                                )
                            }
                        }
                    }
                    if (idx < areas.lastIndex) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }

        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(onClick = onRequestRestart, modifier = Modifier.weight(1f).height(48.dp)) {
                    Icon(painterResource(R.drawable.ic_restart), contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(L("Restart apps"))
                }
                OutlinedButton(onClick = onRequestReset, modifier = Modifier.weight(1f).height(48.dp)) {
                    Icon(painterResource(R.drawable.ic_reset), contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(L("Reset look"))
                }
            }
        }

        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(onClick = onExport, modifier = Modifier.weight(1f).height(48.dp)) {
                    Icon(painterResource(R.drawable.ic_export), contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(L("Export settings"))
                }
                OutlinedButton(onClick = onImport, modifier = Modifier.weight(1f).height(48.dp)) {
                    Icon(painterResource(R.drawable.ic_import), contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(L("Import settings"))
                }
            }
        }

        if (state.wallpaper == null) {
            item {
                TextButton(onClick = onGrantAllFiles, modifier = Modifier.fillMaxWidth()) {
                    Text(L("Use my real wallpaper in previews and the eyedropper"))
                }
            }
        }
    }
}

@Composable
private fun GlassCard(
    title: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (title != null || trailing != null) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (title != null) {
                        Text(
                            title,
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Spacer(Modifier.weight(1f))
                    }
                    trailing?.invoke()
                }
            }
            content()
        }
    }
}

@Composable
private fun GlassSwitchRow(
    title: String,
    checked: Boolean,
    subtitle: String? = null,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            subtitle?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun IntSliderRow(
    label: String,
    value: Int,
    range: IntRange,
    display: String,
    onChange: (Int) -> Unit,
) {
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(display, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Slider(
            value = value.coerceIn(range.first, range.last).toFloat(),
            onValueChange = { onChange(it.roundToInt().coerceIn(range.first, range.last)) },
            valueRange = range.first.toFloat()..range.last.toFloat(),
        )
    }
}

@Composable
private fun TrimRow(label: String, value: Int, onChange: (Int) -> Unit) {
    val progress = if (value < 0) 0 else value + 1
    val text = if (value < 0) L("Nubia's") else "−$value dp"
    IntSliderRow(label, progress, 0..(Shapes.MAX_TRIM + 1), text) { p ->
        onChange(if (p <= 0) GlassStyle.ORIGINAL else p - 1)
    }
}

@Composable
private fun CornerRow(label: String, value: Int, onChange: (Int) -> Unit) {
    val progress = when {
        value < 0 -> 0
        value >= Shapes.PILL -> Shapes.MAX_CORNER + 2
        else -> value + 1
    }
    val text = when {
        value < 0 -> L("Nubia's")
        value >= Shapes.PILL -> L("Pill")
        else -> "$value dp"
    }
    IntSliderRow(label, progress, 0..(Shapes.MAX_CORNER + 2), text) { p ->
        onChange(
            when {
                p <= 0 -> GlassStyle.ORIGINAL
                p >= Shapes.MAX_CORNER + 2 -> Shapes.PILL
                else -> p - 1
            },
        )
    }
}

@Composable
private fun QuickColorChip(color: Int, label: String, activeColor: Int, onClick: () -> Unit) {
    val selected = Palette.rgb(color) == Palette.rgb(activeColor)
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, maxLines = 1) },
        leadingIcon = {
            Box(
                Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(Color(Palette.rgb(color)))
                    .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f), CircleShape),
            )
        },
    )
}

@Composable
private fun HexColorDialog(initialHex: String, onApply: (Int) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var text by rememberSaveable { mutableStateOf(initialHex) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(L("Hex colour (#RRGGBB)")) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { if (it.length <= 9) text = it },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = {
                val raw = text.trim().let { if (it.startsWith("#")) it else "#$it" }
                runCatching { android.graphics.Color.parseColor(raw) }
                    .onSuccess(onApply)
                    .onFailure { Toast.makeText(context, L("Invalid hex colour"), Toast.LENGTH_SHORT).show() }
            }) { Text(stringResource(android.R.string.ok)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(L("Cancel")) }
        },
    )
}

private fun scopeLabel(s: GlassSurface?) = when (s) {
    GlassSurface.FOLDER -> L("Folders")
    GlassSurface.HOME_WIDGET -> L("Home widgets")
    GlassSurface.DOCK -> L("Dock panel")
    GlassSurface.NOTIFICATION -> L("Notifications")
    GlassSurface.CONTROL_CENTER -> L("Control centre")
    GlassSurface.WIDGET_BOARD -> L("Widget board")
    GlassSurface.LOCK_WIDGET -> L("Lock screen")
    else -> L("All surfaces")
}
