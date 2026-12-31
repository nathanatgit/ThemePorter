@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.nathanhanapps.nebulathemestudio.ui

import com.nathanhanapps.nebulathemestudio.ui.liquid.GlassSlider
import com.nathanhanapps.nebulathemestudio.ui.liquid.GlassToggle
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.nathanhanapps.nebulathemestudio.R
import dev.nebula.glass.IconAppearance
import dev.nebula.glass.IconShape
import dev.nebula.glass.IconSourceRef
import dev.nebula.glass.IconTone
import dev.nebula.glass.ui.L
import kotlin.math.roundToInt

@Composable
fun IconsScreen(
    state: IconsUiState,
    swatches: List<Int>,
    vm: IconsViewModel,
    onBack: () -> Unit,
    onOpenPlateLook: () -> Unit,
) {
    val pickApk = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::importApk) }
    val pickMtz = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::importMtz) }
    var showPacks by remember { mutableStateOf(false) }
    var showAssignments by remember { mutableStateOf(false) }
    if (showAssignments) {
        IndividualIconsScreen(state, vm) { showAssignments = false }
        return
    }
    val style = state.style
    val busy = state.progress != null

    Column(Modifier.fillMaxSize()) {
        StudioTopBar(L("App icons"), onBack)
        // Pinned: the preview stays in view while the settings below scroll.
        Box(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 8.dp).aspectRatio(1080f / 600f)
                .clip(RoundedCornerShape(26.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh),
        ) {
            state.preview?.let { Image(it.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 40.dp)) {
            item {
                Button(
                    onClick = vm::editOnHomeScreen,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).height(50.dp),
                ) { Text(L("Edit on home screen")) }
            }

            item { SectionLabel(L("Appearance")) }
            item {
                GroupCard {
                    Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                        IconAppearance.values().forEachIndexed { i, a ->
                            AppearanceTile(appearanceName(a), state.tiles.getOrNull(i), style.appearance == a) { vm.setAppearance(a) }
                        }
                    }
                    if (style.appearance == IconAppearance.CLEAR || style.appearance == IconAppearance.TINTED) {
                        RowDivider()
                        IconToneControls(style.tone, vm::setTone)
                    }
                    if (style.appearance == IconAppearance.TINTED) {
                        TintControls(style, swatches, vm::setHue, vm::setSaturation, vm::setTint, vm::setTintIntensity)
                        RowDivider()
                        GlyphControls(style, vm::setGlyphOwn, vm::setGlyphHue, vm::setGlyphSaturation)
                    }
                    if (style.appearance != IconAppearance.DEFAULT) {
                        RowDivider()
                        GlyphOutlineControls(style, vm::setGlyphOutlineFollows, vm::setGlyphOutline, vm::setGlyphOutlineWidth)
                    }
                    if (style.appearance == IconAppearance.CLEAR) {
                        RowDivider()
                        SettingRow(L("Glass plate look"), L("Blur, frost and light of the plate behind each icon"),
                            R.drawable.ic_drop, 0xFF0A84FF, onClick = onOpenPlateLook)
                    }
                }
            }

            item { SectionLabel(L("Shape & size")) }
            item {
                GroupCard {
                    ShapeControls(style.shape, vm::setShape)
                }
            }

            item {
                GroupCard {
                    SettingRow(
                        L("Assign individual icons"), L("Choose a different icon for each app"),
                        R.drawable.ic_grid, 0xFF5E5CE6,
                        onClick = { if (!busy) { vm.loadIndividualApps(); showAssignments = true } },
                    )
                }
            }

            item { SectionLabel(L("Icon source")) }
            item {
                GroupCard {
                    val src = style.source?.takeUnless { it.kind == IconsViewModel.KIND_CUSTOM }
                    // No change: the icons of whatever theme is applied in Nubia's Themes app, restyled as above.
                    SettingRow(
                        title = L("Current theme icons"),
                        subtitle = L("Keep the icons of the theme applied in the Themes app"),
                        icon = R.drawable.ic_apps,
                        badgeColor = 0xFF8E8E93,
                        trailingText = if (src == null) "✓" else null,
                        onClick = { if (!busy && src != null) vm.removeSource() },
                    )
                    if (src != null) {
                        RowDivider()
                        SettingRow(src.label, "${kindLabel(src.kind)} · ${L("%d apps").replace("%d", src.count.toString())}",
                            R.drawable.ic_apps, 0xFF30D158, trailingText = "✓")
                    }
                    run {
                        RowDivider()
                        SettingRow(
                            title = L("Separate artwork from background"),
                            subtitle = L("Image recognition splits flat icon art from its plate, so Dark, Clear and Tinted treat it like a layered icon. Art that cannot be cut cleanly is dimmed instead."),
                            icon = R.drawable.ic_tune,
                            badgeColor = 0xFF5E5CE6,
                            checked = style.forceSeparate,
                            onCheckedChange = vm::setForceSeparate,
                        )
                    }
                    if (busy) {
                        Column(Modifier.padding(16.dp)) {
                            Text(state.progressLabel, style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(8.dp))
                            LinearProgressIndicator(progress = { state.progress ?: 0f }, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(12.dp)) }
            item {
                GroupCard {
                    SettingRow(L("Installed icon pack"), L("Nova / ADW packs on this phone"), R.drawable.ic_apps, 0xFF0A84FF,
                        onClick = { if (!busy) { showPacks = !showPacks; vm.loadInstalledPacks() } })
                    if (showPacks) {
                        val packs = state.packs
                        when {
                            packs == null -> Hint(L("Looking for icon packs…"))
                            packs.isEmpty() -> Hint(L("No icon packs installed."))
                            else -> packs.forEach { p ->
                                Text(p.label, Modifier.fillMaxWidth().clickable(enabled = !busy) { showPacks = false; vm.importPack(p) }
                                    .padding(start = 64.dp, end = 16.dp, top = 12.dp, bottom = 12.dp), style = MaterialTheme.typography.bodyLarge)
                            }
                        }
                    }
                    RowDivider()
                    SettingRow(L("Icon pack APK"), L("An icon pack file you have downloaded"), R.drawable.ic_import, 0xFF5E5CE6,
                        onClick = { if (!busy) pickApk.launch(arrayOf("application/vnd.android.package-archive", "application/octet-stream", "*/*")) })
                    RowDivider()
                    SettingRow(L("MIUI / HyperOS theme"), L(".mtz file"), R.drawable.ic_image, 0xFFFF9F0A,
                        onClick = { if (!busy) pickMtz.launch(arrayOf("*/*")) })
                }
            }
            item {
                Text(
                    L("Icons are matched to the apps installed now. Import again after installing new apps."),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun Hint(text: String) = Text(
    text,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.padding(start = 64.dp, end = 16.dp, top = 6.dp, bottom = 12.dp),
)

@Composable
private fun AppearanceTile(label: String, image: Bitmap?, selected: Boolean, onClick: () -> Unit) {
    val ring = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent
    Column(
        Modifier.clip(RoundedCornerShape(18.dp)).clickable(onClick = onClick).padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(68.dp).border(2.5.dp, ring, RoundedCornerShape(20.dp)).padding(5.dp)
                .clip(RoundedCornerShape(15.dp)).background(Color(0xFF6E7B9E)),
            contentAlignment = Alignment.Center,
        ) {
            image?.let { Image(it.asImageBitmap(), null, modifier = Modifier.fillMaxSize()) }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun IconToneControls(tone: IconTone, onTone: (IconTone) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(16.dp)) {
        val tones = listOf(IconTone.AUTO to L("Auto"), IconTone.LIGHT to L("Light"), IconTone.DARK to L("Dark"))
        tones.forEachIndexed { i, (t, label) ->
            SegmentedButton(
                selected = tone == t,
                onClick = { onTone(t) },
                shape = SegmentedButtonDefaults.itemShape(i, tones.size),
            ) { Text(label) }
        }
    }
}

@Composable
internal fun TintControls(
    style: dev.nebula.glass.IconStyle,
    swatches: List<Int>,
    onHue: (Float) -> Unit,
    onSaturation: (Float) -> Unit,
    onTint: (Int) -> Unit,
    onIntensity: (Int) -> Unit,
    foreground: Boolean = false,
) {
    val tint = style.tint
    val hsv = floatArrayOf(style.hue, dev.nebula.glass.IconStyle.hsvSaturation(tint), dev.nebula.glass.IconStyle.hsvValue(tint))
    Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (foreground) L("Icon hue") else L("Background hue"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text("${hsv[0].roundToInt()}°", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        GlassSlider(value = hsv[0], range = 0f..359f, onValueChange = { h ->
            onHue(h)
        })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (foreground) L("Icon saturation") else L("Background saturation"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text("${(hsv[1] * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        GlassSlider(value = hsv[1], range = 0f..1f, onValueChange = { s ->
            onSaturation(s)
        })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(L("Tint intensity"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text("${style.tintIntensity}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        GlassSlider(value = style.tintIntensity.toFloat(), range = 0f..100f, onValueChange = { onIntensity(it.roundToInt()) })
        if (swatches.isNotEmpty()) {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                swatches.distinct().take(8).forEach { c ->
                    val on = (c or 0xFF000000.toInt()) == tint
                    Box(
                        Modifier.size(32.dp).clip(CircleShape).background(Color(c or 0xFF000000.toInt()))
                            .border(if (on) 3.dp else 1.dp, if (on) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant, CircleShape)
                            .clickable { onTint(c) },
                    )
                }
            }
        }
    }
}

/** Tinted glyph colour: follows the plate (pale shade of the tint) unless switched to its own hue / saturation. */
@Composable
private fun GlyphControls(
    style: dev.nebula.glass.IconStyle,
    onOwn: (Boolean) -> Unit,
    onHue: (Float) -> Unit,
    onSaturation: (Float) -> Unit,
) {
    Column(Modifier.padding(horizontal = 16.dp).padding(top = 8.dp, bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(L("Own icon colour"), style = MaterialTheme.typography.bodyLarge)
                Text(L("Hue and saturation for the glyph, separate from the background"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            GlassToggle(checked = !style.glyphFollows, onCheckedChange = onOwn)
        }
        if (!style.glyphFollows) {
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(L("Icon hue"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Text("${style.glyphHue.roundToInt()}°", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            GlassSlider(value = style.glyphHue, range = 0f..359f, onValueChange = onHue)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(L("Icon saturation"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Text("${(style.glyphSaturation * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            GlassSlider(value = style.glyphSaturation, range = 0f..1f, onValueChange = onSaturation)
        }
    }
}

/** The thin dark ring around the glyph: follows the glass look's outline, or its own strength and thickness. */
@Composable
private fun GlyphOutlineControls(
    style: dev.nebula.glass.IconStyle,
    onFollow: (Boolean) -> Unit,
    onStrength: (Int) -> Unit,
    onWidth: (Int) -> Unit,
) {
    Column(Modifier.padding(horizontal = 16.dp).padding(top = 8.dp, bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(L("Icon outline"), style = MaterialTheme.typography.bodyLarge)
                Text(L("Thin dark ring around the icon's glyph"),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(L("Follow glass look"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            GlassToggle(checked = style.glyphOutlineFollows, onCheckedChange = onFollow)
        }
        if (!style.glyphOutlineFollows) {
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(L("Outline strength"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Text("${style.glyphOutline}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            GlassSlider(value = style.glyphOutline.toFloat(), range = 0f..dev.nebula.glass.GlobalStyle.MAX_OUTLINE.toFloat(),
                onValueChange = { onStrength(it.roundToInt()) })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(L("Outline thickness"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Text(if (style.glyphOutlineWidth == 0) L("Off") else "%.1f dp".format(style.glyphOutlineWidth / 10f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            GlassSlider(value = style.glyphOutlineWidth.toFloat(),
                range = dev.nebula.glass.GlobalStyle.MIN_OUTLINE_WIDTH.toFloat()..dev.nebula.glass.GlobalStyle.MAX_OUTLINE_WIDTH.toFloat(),
                onValueChange = { onWidth(it.roundToInt()) })
        }
    }
}

/** Corner (Nubia's, then 0–50 % of the side), G2 continuous corners, and size. */
@Composable
private fun ShapeControls(shape: IconShape, onShape: (IconShape) -> Unit) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        // Slider position 0 = Nubia's own outline; 1..51 = 0..50 %.
        val pos = if (shape.corner == IconShape.ORIGINAL) 0 else shape.corner + 1
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(L("Corner"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text(
                when {
                    shape.corner == IconShape.ORIGINAL -> L("Nubia's")
                    shape.corner >= IconShape.MAX_CORNER -> L("Circle")
                    else -> "${shape.corner}%"
                },
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        GlassSlider(
            value = pos.toFloat(),
            range = 0f..(IconShape.MAX_CORNER + 1).toFloat(),
            onValueChange = { v ->
                val p = v.roundToInt()
                onShape(shape.copy(corner = if (p <= 0) IconShape.ORIGINAL else p - 1))
            },
        )
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .clickable(enabled = shape.corner != IconShape.ORIGINAL) { onShape(shape.copy(smooth = !shape.smooth)) }
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(L("Continuous corners (G2)"), style = MaterialTheme.typography.bodyMedium)
                Text(L("Curvature eases in like iOS icons instead of a plain circular arc."),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            GlassToggle(
                checked = shape.smooth,
                enabled = shape.corner != IconShape.ORIGINAL,
                onCheckedChange = { onShape(shape.copy(smooth = it)) },
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(L("Size"), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text("${shape.scale}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        GlassSlider(
            value = shape.scale.toFloat(),
            range = IconShape.MIN_SCALE.toFloat()..IconShape.MAX_SCALE.toFloat(),
            onValueChange = { onShape(shape.copy(scale = it.roundToInt())) },
        )
    }
}

private fun kindLabel(kind: String) = when (kind) {
    IconSourceRef.KIND_MTZ -> L("MIUI / HyperOS theme")
    IconSourceRef.KIND_ZMTP -> L("Nubia theme")
    else -> L("Icon pack")
}
