@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.nathanhanapps.nebulathemestudio.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.nathanhanapps.nebulathemestudio.R
import dev.nebula.glass.ui.L

/** Select an installed activity, then a source and an individual piece of artwork. */
@Composable
fun IndividualIconsScreen(state: IconsUiState, vm: IconsViewModel, onBack: () -> Unit) {
    var target by remember { mutableStateOf<IndividualApp?>(null) }
    var curveTarget by remember { mutableStateOf<IndividualApp?>(null) }
    var browsing by remember { mutableStateOf(false) }
    var appQuery by remember { mutableStateOf("") }
    var iconQuery by remember { mutableStateOf("") }
    var showPacks by remember { mutableStateOf(false) }
    val busy = state.progress != null
    val apk = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { browsing = true; iconQuery = ""; vm.openApkCatalog(uri) }
    }
    val mtz = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { browsing = true; iconQuery = ""; vm.openMtzCatalog(uri) }
    }
    fun back() {
        if (busy) return
        when {
            browsing -> { vm.closeCatalog(); browsing = false }
            target != null -> target = null
            else -> onBack()
        }
    }
    BackHandler { back() }

    Column(Modifier.fillMaxSize()) {
        StudioTopBar(if (browsing) L("Choose an icon") else if (target != null) L("Choose an icon source") else L("Assign individual icons"), ::back)
        when {
            browsing -> {
                OutlinedTextField(
                    value = iconQuery,
                    onValueChange = { iconQuery = it; vm.searchCatalog(it) },
                    label = { Text(L("Search icons")) },
                    enabled = state.catalogReady && !busy,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
                Text(
                    "${state.catalogLabel.orEmpty()} · ${state.catalogTotal}",
                    Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 32.dp)) {
                    items(state.catalog.chunked(4)) { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            row.forEach { icon ->
                                Column(
                                    Modifier.weight(1f).clickable(enabled = !busy && !state.catalogLoading) {
                                        target?.let { selected -> vm.assignIcon(selected, icon) { vm.closeCatalog(); browsing = false; target = null } }
                                    }.padding(vertical = 10.dp, horizontal = 2.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Image(icon.icon.asImageBitmap(), null, Modifier.size(58.dp))
                                    Spacer(Modifier.height(4.dp))
                                    Text(icon.label, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                    if (state.catalogLoading) item {
                        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(28.dp)) }
                    }
                    if (state.catalogHasMore && !state.catalogLoading) item {
                        Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                            TextButton(onClick = vm::loadMoreCatalog) { Text(L("Load more icons")) }
                        }
                    }
                    if (state.catalog.isEmpty() && !state.catalogLoading && !state.catalogHasMore) item {
                        Text(L("No icons found."), Modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            target != null -> {
                val selected = target!!
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp)) {
                    item {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Image(selected.icon.asImageBitmap(), null, Modifier.size(48.dp))
                            Column(Modifier.padding(start = 14.dp)) {
                                Text(selected.app.label, style = MaterialTheme.typography.titleMedium)
                                Text(selected.app.packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    if (selected.manuallyAssigned) item {
                        Button(onClick = { vm.resetAssignment(selected); target = null }, enabled = !busy,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                            Text(L("Restore automatic icon"))
                        }
                    }
                    item { SectionLabel(L("Choose an icon source")) }
                    item {
                        GroupCard {
                            val source = state.style.source
                            if (source != null && source.kind != IconsViewModel.KIND_CUSTOM) {
                                SettingRow(L("Current icon source"), source.label, R.drawable.ic_apps, 0xFF30D158,
                                    onClick = { if (!busy) { browsing = true; iconQuery = ""; vm.openCurrentCatalog() } })
                                RowDivider()
                            }
                            SettingRow(L("Installed icon pack"), L("Nova / ADW packs on this phone"), R.drawable.ic_apps, 0xFF0A84FF,
                                onClick = { if (!busy) { showPacks = !showPacks; vm.loadInstalledPacks() } })
                            if (showPacks) {
                                val packs = state.packs
                                when {
                                    packs == null -> Text(L("Looking for icon packs…"), Modifier.padding(16.dp))
                                    packs.isEmpty() -> Text(L("No icon packs installed."), Modifier.padding(16.dp))
                                    else -> packs.forEach { pack ->
                                        Text(pack.label, Modifier.fillMaxWidth().clickable(enabled = !busy) {
                                            browsing = true; iconQuery = ""; vm.openPackCatalog(pack)
                                        }.padding(start = 64.dp, end = 16.dp, top = 12.dp, bottom = 12.dp))
                                    }
                                }
                            }
                            RowDivider()
                            SettingRow(L("Icon pack APK"), L("An icon pack file you have downloaded"), R.drawable.ic_import, 0xFF5E5CE6,
                                onClick = { if (!busy) apk.launch(arrayOf("application/vnd.android.package-archive", "application/octet-stream", "*/*")) })
                            RowDivider()
                            SettingRow(L("MIUI / HyperOS theme"), L(".mtz file"), R.drawable.ic_image, 0xFFFF9F0A,
                                onClick = { if (!busy) mtz.launch(arrayOf("*/*")) })
                        }
                    }
                }
            }
            else -> {
                OutlinedTextField(
                    value = appQuery,
                    onValueChange = { appQuery = it },
                    label = { Text(L("Search apps")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
                val filtered = state.individualApps?.filter {
                    it.app.label.contains(appQuery, ignoreCase = true) || it.app.packageName.contains(appQuery, ignoreCase = true)
                }
                if (filtered == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(4),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 32.dp),
                    ) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Text(L("Tap an app to choose its icon; long-press to edit its tone curve."),
                                Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            Text(L("Icon images are saved on this device and are not included in settings backups."),
                                Modifier.padding(horizontal = 8.dp, vertical = 8.dp),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        items(filtered, key = { it.component }) { entry ->
                            Column(
                                Modifier.fillMaxWidth().combinedClickable(
                                    enabled = !busy,
                                    onClick = { target = entry },
                                    onLongClick = { curveTarget = entry },
                                    onLongClickLabel = L("Edit tone curve"),
                                ).padding(horizontal = 4.dp, vertical = 10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Image(entry.icon.asImageBitmap(), entry.app.label, Modifier.size(58.dp))
                                Spacer(Modifier.height(5.dp))
                                Text(entry.app.label, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (entry.manuallyAssigned || !entry.curve.isIdentity) {
                                    Text(
                                        if (!entry.curve.isIdentity) L("Curve adjusted") else L("Custom"),
                                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    curveTarget?.let { app ->
        IconCurveDialog(
            app = app,
            busy = busy,
            onDismiss = { if (!busy) curveTarget = null },
            onSave = { curve -> vm.setIndividualCurve(app, curve) { curveTarget = null } },
        )
    }
}
