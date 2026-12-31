@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.nathanhanapps.nebulathemestudio.ui

import com.nathanhanapps.nebulathemestudio.ui.liquid.GlassIntSlider
import com.nathanhanapps.nebulathemestudio.ui.liquid.GlassToggle
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import dev.nebula.glass.ui.PreviewIcon
import dev.nebula.glass.ui.PreviewStage
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.rememberUpdatedState
import kotlin.math.roundToInt

private const val SYSTEM_UI_PKG = "com.android.systemui"
private const val LOCK_EDITOR_CLASS = "com.zte.mifavor.keyguard.personalclock.MyLockScreenSettingsActivity"

/** What the look editor's rows open; the dialogs themselves live in [GlassEditorHost]. */
class GlassEditorActions(
    val onHelp: (String, String) -> Unit,
    val onOpenHex: () -> Unit,
    val onEyedropper: () -> Unit,
    val onOpenNubiaLockEditor: () -> Unit,
    val onRequestReset: () -> Unit,
)

/** Holds the look editor's dialogs (hex colour, reset, help, eyedropper) around [content]. */
@Composable
fun GlassEditorHost(viewModel: GlassViewModel, content: @Composable (GlassEditorActions) -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var showHexDialog by rememberSaveable { mutableStateOf(false) }
    var showResetConfirm by rememberSaveable { mutableStateOf(false) }
    var helpDialog by remember { mutableStateOf<Pair<String, String>?>(null) }

    val pickImageForDropper = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let(viewModel::loadImageForPicker)
    }
    val actions = GlassEditorActions(
        onHelp = { title, body -> helpDialog = title to body },
        onOpenHex = { showHexDialog = true },
        onEyedropper = {
            val s = viewModel.state.value
            if (s.wallpaper != null) viewModel.openInkPicker(s.colorChannel)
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
        onRequestReset = { showResetConfirm = true },
    )

    content(actions)

    GlassEditorDialogs(
        state = state,
        viewModel = viewModel,
        showHexDialog = showHexDialog,
        onHexDone = { showHexDialog = false },
        showResetConfirm = showResetConfirm,
        onResetDone = { showResetConfirm = false },
        helpDialog = helpDialog,
        onHelpDone = { helpDialog = null },
    )
}

/**
 * One part ([surface]; null = all parts) drawn live on the phone's real screen: current wallpaper, the chosen icon
 * source's icons in the current style, and the glass in the look being edited.
 */
@Composable
fun PartPreview(viewModel: GlassViewModel, surface: GlassSurface?, icons: List<PreviewIcon>, modifier: Modifier = Modifier, gallery: Boolean = false) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val latestIcons = rememberUpdatedState(icons)
    var rendered by remember { mutableStateOf<Any?>(Unit) }
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            PreviewStage(
                context = ctx,
                style = { s -> viewModel.previewStyle(s) },
                shapes = { viewModel.state.value.config.shapes },
                wallpaper = { viewModel.state.value.wallpaper },
                nightMode = { viewModel.state.value.editingDark },
                pick = { s -> viewModel.setScope(s) },
                icons = { latestIcons.value },
                gallery = gallery,
            ).apply {
                show(surface)
                rendered = surface
            }
        },
        update = { stage ->
            state.previewTick
            latestIcons.value
            if (rendered != surface) {
                stage.show(surface)
                rendered = surface
            } else {
                stage.refresh()
            }
        },
    )
}

@Composable
fun GlassStudioScreen(
    viewModel: GlassViewModel,
    iconPreview: android.graphics.Bitmap?,
    previewIcons: List<PreviewIcon>,
    onBack: () -> Unit,
) = GlassEditorHost(viewModel) { actions ->
    val state by viewModel.state.collectAsStateWithLifecycle()
    val part = StudioPart.forScope(state.scope)
    Column(Modifier.fillMaxSize()) {
            StudioTopBar(
                title = when {
                    state.scope == GlassSurface.APP_ICONS -> L("Icon glass plate")
                    part != null -> part.title
                    else -> L("Glass look")
                },
                onBack = onBack,
            ) {
                FilterChip(
                    selected = state.editingDark,
                    onClick = { viewModel.setEditingDark(!state.editingDark) },
                    label = { Text(if (state.editingDark) "☾ ${L("Dark")}" else "☀ ${L("Light")}", maxLines = 1) },
                    modifier = Modifier.padding(end = 12.dp),
                )
            }

            if (state.scope == GlassSurface.APP_ICONS) {
                // The one real icon preview: installed apps rendered by IconComposer with these plate settings.
                Box(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 8.dp)
                        .aspectRatio(1080f / 600f).clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                ) {
                    iconPreview?.let { Image(it.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                }
            } else {
                // The whole phone screen in portrait (nothing cropped), left; the part's switches and buttons beside it.
                PartHeader(state, viewModel, actions, previewIcons)
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(top = 2.dp, bottom = 16.dp),
            ) {
                glassLookItems(state, viewModel, actions, togglesOutside = state.scope != null && state.scope != GlassSurface.APP_ICONS)
            }
    }
}

/** Width of a part page's portrait preview; its height follows the phone's own screen ratio. */
private val PartPreviewWidth = 132.dp

/**
 * A part page's pinned header: the part drawn on the full portrait phone screen (the phone's real aspect ratio, so
 * the scene is never cropped around a guessed focus), with the part's switches and on-home-screen buttons beside it.
 * The column scrolls on its own when it is taller than the preview.
 */
@Composable
private fun PartHeader(state: GlassUiState, viewModel: GlassViewModel, actions: GlassEditorActions, icons: List<PreviewIcon>) {
    val ctx = LocalContext.current
    val ratio = remember {
        val b = ctx.getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
        minOf(b.width(), b.height()).toFloat() / maxOf(b.width(), b.height()).coerceAtLeast(1)
    }
    val previewHeight = PartPreviewWidth / ratio
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 8.dp).height(previewHeight),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.width(PartPreviewWidth).fillMaxSize().clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            PartPreview(viewModel, state.scope, icons, Modifier.fillMaxSize())
        }
        Surface(
            modifier = Modifier.weight(1f).fillMaxSize(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            PartToggles(
                state, viewModel, actions,
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 10.dp),
            )
        }
    }
}

/** The part's on/off switches, Follow all surfaces, and the buttons that open its editor on the real screen. */
@Composable
private fun PartToggles(state: GlassUiState, viewModel: GlassViewModel, actions: GlassEditorActions, modifier: Modifier) {
    val scope = state.scope ?: return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        StudioPart.forScope(scope)?.let { part ->
            Text(L("Show glass on"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            part.surfaces.forEach { s ->
                GlassSwitchRow(StudioPart.surfaceLabel(s), state.config.isOn(s)) { on -> viewModel.setSurfacesEnabled(listOf(s), on) }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
        GlassSwitchRow(L("Follow all surfaces"), state.followsAll) { on -> viewModel.setFollowAll(on) }
        when (scope) {
            GlassSurface.HOME_WIDGET, GlassSurface.FOLDER ->
                FilledTonalButton(onClick = viewModel::editShapesOnHomeScreen, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                    Text(L("Edit on home screen"), maxLines = 2)
                }
            GlassSurface.DOCK ->
                FilledTonalButton(onClick = viewModel::editDockOnHomeScreen, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                    Text(L("Edit on home screen"), maxLines = 2)
                }
            GlassSurface.SYSTEM_APPS -> AppScopeRow(viewModel)
            GlassSurface.KEYBOARD -> KeyboardScopeRow(viewModel)
            else -> Unit
        }
    }
}

/**
 * The stock apps (Phone, Contacts, Messages, Gallery, Search, Files, Settings, Clock, Calculator) need to be ticked in Vector's scope for
 * the module: this names the ones still missing and asks Vector to add them (Vector shows its own prompt).
 */
@Composable
private fun AppScopeRow(viewModel: GlassViewModel) {
    val ctx = LocalContext.current
    var missing by remember { mutableStateOf(viewModel.missingAppScope()) }
    if (missing.isEmpty()) return
    Text(
        L("Not yet in Vector's scope: %d apps").format(missing.size),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp),
    )
    FilledTonalButton(
        onClick = {
            viewModel.requestAppScope { ok ->
                missing = viewModel.missingAppScope()
                if (!ok) Toast.makeText(ctx, L("Tick the apps in Vector, then restart them"), Toast.LENGTH_LONG).show()
            }
        },
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    ) { Text(L("Add to scope"), maxLines = 2) }
}

@Composable
private fun KeyboardScopeRow(viewModel: GlassViewModel) {
    val ctx = LocalContext.current
    var missing by remember { mutableStateOf(viewModel.missingKeyboardScope()) }
    if (missing.isEmpty()) return
    Text(
        L("Not yet in Vector's scope: %d keyboards").format(missing.size),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp),
    )
    FilledTonalButton(
        onClick = {
            viewModel.requestKeyboardScope { ok ->
                missing = viewModel.missingKeyboardScope()
                if (!ok) Toast.makeText(ctx, L("Tick the keyboards in Vector, then restart them"), Toast.LENGTH_LONG).show()
            }
        },
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    ) { Text(L("Add to scope"), maxLines = 2) }
}

@Composable
private fun GlassEditorDialogs(
    state: GlassUiState,
    viewModel: GlassViewModel,
    showHexDialog: Boolean,
    onHexDone: () -> Unit,
    showResetConfirm: Boolean,
    onResetDone: () -> Unit,
    helpDialog: Pair<String, String>?,
    onHelpDone: () -> Unit,
) {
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
                onHexDone()
            },
            onDismiss = onHexDone,
        )
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = onResetDone,
            title = { Text(L("Reset the glass look?")) },
            text = { Text(L("Clear style with Blur, Glow, Dim and Optics at 100 %, for the selected Light or Dark preset. Switches and shapes stay as they are.")) },
            confirmButton = {
                TextButton(onClick = { onResetDone(); viewModel.resetActiveLook() }) {
                    Text(L("Reset"))
                }
            },
            dismissButton = {
                TextButton(onClick = onResetDone) { Text(L("Cancel")) }
            },
        )
    }

    helpDialog?.let { (title, body) ->
        AlertDialog(
            onDismissRequest = onHelpDone,
            title = { Text(title) },
            text = { Text(body) },
            confirmButton = {
                TextButton(onClick = onHelpDone) { Text(stringResource(android.R.string.ok)) }
            },
        )
    }
}

/** Spacing for one card of the look editor inside any list. */
private val CardPad = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)

/**
 * The look editor's cards for [GlassUiState.scope] (null = the shared Glass look): part switches and shape, the
 * part's Dim, colour, blur and light, lens optics. Used by a part's page and inline on the Style tab.
 */
fun LazyListScope.glassLookItems(state: GlassUiState, viewModel: GlassViewModel, actions: GlassEditorActions, togglesOutside: Boolean = false) {
    val onHelp = actions.onHelp
    val onOpenHex = actions.onOpenHex
    val onEyedropper = actions.onEyedropper
    val onOpenNubiaLockEditor = actions.onOpenNubiaLockEditor
    val onRequestReset = actions.onRequestReset
    val scope = state.scope
    val look = state.activeLook
    val ownLook = scope == null || !state.followsAll
    val shapes = state.config.shapes

    run {
        if (!state.hooksCanRead) {
            item {
                Surface(
                    modifier = CardPad.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                ) {
                    Text(
                        L("Xposed inactive — live preview active; enable in Vector for system hooks."),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        StudioPart.forScope(scope)?.takeIf { !togglesOutside && it.surfaces.size > 1 }?.let { part ->
            item {
                GlassCard(title = L("Show glass on")) {
                    part.surfaces.forEach { s ->
                        GlassSwitchRow(StudioPart.surfaceLabel(s), state.config.isOn(s)) { on -> viewModel.setSurfacesEnabled(listOf(s), on) }
                    }
                }
            }
        }

        if (scope != null) {
            item {
                GlassCard(title = "${scopeLabel(scope)} · ${L("Surface settings")}") {
                    if (!togglesOutside) GlassSwitchRow(
                        title = L("Follow all surfaces"),
                        checked = state.followsAll,
                        subtitle = L("Uses the All surfaces look. Switch off to tune this one on its own."),
                    ) { on ->
                        viewModel.setFollowAll(on)
                    }
                    // This part's own Dim: kept here (not in the shared look) whether the part follows it or not.
                    if (scope.hasDim) {
                        IntSliderRow(L("Dim"), look.dim, 0..GlobalStyle.MAX_DIM, "${look.dim}%") { v -> viewModel.setDim(v) }
                    }
                    val sep = !togglesOutside || scope.hasDim
                    when (scope) {
                        GlassSurface.APP_ICONS -> {
                            // Corner and size live on the App icons page (IconShape); this card only picks the plate kind.
                            if (sep) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            GlassSwitchRow(
                                L("Featherweight icon skin (no refraction)"),
                                shapes.iconSkinOnly,
                            ) { on -> viewModel.setShapes { copy(iconSkinOnly = on) } }
                        }
                        GlassSurface.HOME_WIDGET -> {
                            if (sep) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            if (!togglesOutside) androidx.compose.material3.FilledTonalButton(
                                onClick = viewModel::editShapesOnHomeScreen,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            ) { Text(L("Edit on home screen")) }
                            TrimRow(L("Widget width"), shapes.widgetWidth) { v -> viewModel.setShapes { copy(widgetWidth = v) } }
                            EdgeRow(L("Space above widget"), shapes.widgetTop) { v -> viewModel.setShapes { copy(widgetTop = v) } }
                            EdgeRow(L("Space below widget"), shapes.widgetBottom) { v -> viewModel.setShapes { copy(widgetBottom = v) } }
                            CornerRow(L("Widget corner"), shapes.widgetCorner) { v -> viewModel.setShapes { copy(widgetCorner = v) } }
                            WidgetInkRow(shapes.widgetInk) { v -> viewModel.setShapes { copy(widgetInk = v) } }
                        }
                        GlassSurface.FOLDER -> {
                            if (sep) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            if (!togglesOutside) androidx.compose.material3.FilledTonalButton(
                                onClick = viewModel::editShapesOnHomeScreen,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            ) { Text(L("Edit on home screen")) }
                            TrimRow(L("Folder width"), shapes.folderWidth) { v -> viewModel.setShapes { copy(folderWidth = v) } }
                            TrimRow(L("Folder height"), shapes.folderHeight) { v -> viewModel.setShapes { copy(folderHeight = v) } }
                            CornerRow(L("Folder corner"), shapes.folderCorner) { v -> viewModel.setShapes { copy(folderCorner = v) } }
                        }
                        GlassSurface.CONTROL_CENTER -> {
                            if (sep) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            CornerRow(L("Tile corner"), shapes.tileCorner) { v -> viewModel.setShapes { copy(tileCorner = v) } }
                            CardGlassRows(
                                L("Buttons match background"),
                                L("Buttons blur"), L("Buttons dim"),
                                shapes.tileBlur, shapes.tileDim,
                            ) { b, d -> viewModel.setShapes { copy(tileBlur = b, tileDim = d) } }
                        }
                        GlassSurface.NOTIFICATION -> {
                            if (sep) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            CornerRow(L("Card corner"), shapes.cardCorner) { v -> viewModel.setShapes { copy(cardCorner = v) } }
                            CornerRow(L("Heads-up corner"), shapes.headsUpCorner) { v -> viewModel.setShapes { copy(headsUpCorner = v) } }
                            CardGlassRows(
                                L("Cards match background"),
                                L("Cards blur"), L("Cards dim"),
                                shapes.cardBlur, shapes.cardDim,
                            ) { b, d -> viewModel.setShapes { copy(cardBlur = b, cardDim = d) } }
                        }
                        GlassSurface.LOCK_WIDGET -> {
                            if (sep) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            CornerRow(L("Notification corner"), shapes.lockCardCorner) { v -> viewModel.setShapes { copy(lockCardCorner = v) } }
                            run {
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
                                    .padding(vertical = 6.dp),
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
                        GlassSurface.DOCK -> {
                            if (sep) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            if (!togglesOutside) androidx.compose.material3.FilledTonalButton(
                                onClick = viewModel::editDockOnHomeScreen,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            ) { Text(L("Edit on home screen")) }
                            IntSliderRow(L("Dock width"), shapes.dockWidth, Shapes.MIN_DOCK_WIDTH..100, "${shapes.dockWidth}%") { v ->
                                viewModel.setShapes { copy(dockWidth = v) }
                            }
                            IntSliderRow(L("Dock height"), shapes.dockPad, 0..Shapes.MAX_DOCK_PAD, "${shapes.dockPad} dp") { v ->
                                viewModel.setShapes { copy(dockPad = v) }
                            }
                            IntSliderRow(L("Dock horizontal offset"), shapes.dockOffsetX, -Shapes.MAX_DOCK_OFFSET..Shapes.MAX_DOCK_OFFSET, "${shapes.dockOffsetX} dp") { v ->
                                viewModel.setShapes { copy(dockOffsetX = v) }
                            }
                            IntSliderRow(L("Dock vertical offset"), shapes.dockOffsetY, -Shapes.MAX_DOCK_OFFSET..Shapes.MAX_DOCK_OFFSET, "${shapes.dockOffsetY} dp") { v ->
                                viewModel.setShapes { copy(dockOffsetY = v) }
                            }
                            CornerRow(L("Dock corner"), shapes.dockCorner) { v -> viewModel.setShapes { copy(dockCorner = v) } }
                        }
                        GlassSurface.KEYBOARD -> {
                            if (sep) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            KeyboardCornerRow(L("Keyboard top corner"), shapes.keyboardCorner) { v ->
                                viewModel.setShapes { copy(keyboardCorner = v) }
                            }
                        }
                        else -> Unit
                    }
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
                GlassCard(title = L("Blur & lighting")) {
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
                }
            }
            item {
                GlassCard(
                    title = L("Lens optics"),
                    trailing = {
                        TextButton(onClick = viewModel::copyFromOppositePreset) {
                            Text(if (state.editingDark) L("Copy from Light") else L("Copy from Dark"))
                        }
                    },
                ) {
                    // Every part follows these: lens surfaces in the shader, panels (notifications, control centre,
                    // widget board) through GlassSkin's bevel band and rim fringe.
                    IntSliderRow(L("Refraction"), look.refraction, 0..GlobalStyle.MAX_REFRACTION, "${look.refraction}%") { v ->
                        viewModel.editLook { copy(refraction = v) }
                    }
                    IntSliderRow(L("Dispersion"), look.dispersion, 0..GlobalStyle.MAX_DISPERSION, "${look.dispersion}%") { v ->
                        viewModel.editLook { copy(dispersion = v) }
                    }
                    if (scope != GlassSurface.WIDGET_BOARD) {
                        IntSliderRow(L("Vibrancy"), look.vibrancy, 0..GlobalStyle.MAX_VIBRANCY, "${look.vibrancy}%") { v ->
                            viewModel.editLook { copy(vibrancy = v) }
                        }
                    }
                    IntSliderRow(L("Frost"), look.frost, 0..GlobalStyle.MAX_FROST, "${look.frost}%") { v ->
                        viewModel.editLook { copy(frost = v) }
                    }
                    // The thin soft dark ring just outside the glass (iOS draws one around every glass shape).
                    IntSliderRow(L("Outline strength"), look.outline, 0..GlobalStyle.MAX_OUTLINE, "${look.outline}%") { v ->
                        viewModel.editLook { copy(outline = v) }
                    }
                    IntSliderRow(L("Outline thickness"), look.outlineWidth, GlobalStyle.MIN_OUTLINE_WIDTH..GlobalStyle.MAX_OUTLINE_WIDTH,
                        if (look.outlineWidth == 0) L("Off") else "%.1f dp".format(look.outlineWidth / 10f)) { v ->
                        viewModel.editLook { copy(outlineWidth = v) }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = onRequestReset) { Text(L("Reset look")) }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(10.dp)) }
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
        title = L("Colour & tint"),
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
private fun GlassCard(
    title: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = CardPad.fillMaxWidth(),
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
        GlassToggle(checked = checked, onCheckedChange = onCheckedChange)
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
        GlassIntSlider(value = value.coerceIn(range.first, range.last), onValueChange = onChange, range = range)
    }
}

/**
 * Cards / buttons over a panel: the same blur and dim as the panel background (default), or their own, in percent
 * of the background's.
 */
@Composable
private fun CardGlassRows(
    matchLabel: String,
    blurLabel: String,
    dimLabel: String,
    blur: Int,
    dim: Int,
    onChange: (blur: Int, dim: Int) -> Unit,
) {
    val same = blur == Shapes.SAME && dim == Shapes.SAME
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    GlassSwitchRow(matchLabel, same, L("Same blur and dim as the panel behind them")) { on ->
        if (on) onChange(Shapes.SAME, Shapes.SAME) else onChange(100, 100)
    }
    if (!same) {
        val b = if (blur == Shapes.SAME) 100 else blur
        val d = if (dim == Shapes.SAME) 100 else dim
        IntSliderRow(blurLabel, b, 0..Shapes.MAX_CARD_PERCENT, "$b%") { v -> onChange(v, d) }
        IntSliderRow(dimLabel, d, 0..Shapes.MAX_CARD_PERCENT, "$d%") { v -> onChange(b, v) }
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

/** Widget edge space: -30..30 dp; the far right notch (31) is Nubia's own edge. */
@Composable
private fun EdgeRow(label: String, value: Int, onChange: (Int) -> Unit) {
    val progress = if (value == Shapes.EDGE_DEFAULT) Shapes.MAX_EDGE + 1 else value
    val text = if (value == Shapes.EDGE_DEFAULT) L("Nubia's") else "$value dp"
    IntSliderRow(label, progress, Shapes.MIN_EDGE..(Shapes.MAX_EDGE + 1), text) { p ->
        onChange(if (p > Shapes.MAX_EDGE) Shapes.EDGE_DEFAULT else p)
    }
}

/** Home widgets' text and small glyph colour ([Shapes.widgetInk]). */
@Composable
private fun WidgetInkRow(value: Int, onChange: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(L("Widget text"), style = MaterialTheme.typography.bodyLarge)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for ((v, label) in listOf(
                Shapes.INK_AUTO to L("Auto"),
                Shapes.INK_LABELS to L("Like app labels"),
                Shapes.INK_WHITE to L("White text"),
                Shapes.INK_BLACK to L("Black text"),
            )) FilterChip(selected = value == v, onClick = { onChange(v) }, label = { Text(label, maxLines = 1) })
        }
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
private fun KeyboardCornerRow(label: String, value: Int, onChange: (Int) -> Unit) {
    val progress = if (value < 0) 0 else (value + 1).coerceIn(1, Shapes.MAX_CORNER + 1)
    val text = if (value < 0) L("Auto") else "$value dp"
    IntSliderRow(label, progress, 0..(Shapes.MAX_CORNER + 1), text) { p ->
        onChange(if (p <= 0) GlassStyle.ORIGINAL else (p - 1).coerceIn(0, Shapes.MAX_CORNER))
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
    GlassSurface.APP_ICONS -> L("App icons")
    GlassSurface.FOLDER -> L("Folders")
    GlassSurface.HOME_WIDGET -> L("Home widgets")
    GlassSurface.DOCK -> L("Dock panel")
    GlassSurface.NOTIFICATION -> L("Notifications")
    GlassSurface.CONTROL_CENTER -> L("Control centre")
    GlassSurface.VOLUME -> L("Volume panel")
    GlassSurface.WIDGET_BOARD -> L("Widget board")
    GlassSurface.LOCK_WIDGET -> L("Lock screen")
    GlassSurface.SYSTEM_APPS -> L("System apps (Experimental)")
    GlassSurface.KEYBOARD -> L("Keyboard")
    else -> L("All surfaces")
}
