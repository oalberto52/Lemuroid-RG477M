package com.swordfish.lemuroid.app.mobile.feature.settings.general

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.swordfish.lemuroid.R
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsGroup
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsMenuLink

private fun readableDate(time: Long): String =
    java.text.DateFormat.getDateTimeInstance().format(java.util.Date(time))

private fun archiveName(item: SaveInventoryManager.Item): String {
    val name = item.title.replace(Regex("[^\\p{L}\\p{N} ._-]"), "_")
        .take(36).trim().ifBlank { "save" }
    val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.ROOT)
        .format(java.util.Date())
    return "Lemuroid-save-$name-$stamp.zip"
}

@Composable
private fun itemDescription(item: SaveInventoryManager.Item): String {
    val kind = when {
        item.isSram -> stringResource(R.string.settings_save_inventory_sram)
        item.slot == null -> stringResource(R.string.settings_save_inventory_auto)
        else -> stringResource(R.string.settings_save_inventory_slot, item.slot)
    }
    val association = if (item.ambiguous) stringResource(R.string.settings_save_inventory_ambiguous)
        else item.system ?: stringResource(R.string.settings_save_inventory_unmapped)
    val size = android.text.format.Formatter.formatShortFileSize(
        androidx.compose.ui.platform.LocalContext.current, item.size,
    )
    return listOfNotNull(kind, association, item.core, size, readableDate(item.modified)).joinToString(" · ")
}

@Composable
internal fun SaveInventorySettings(viewModel: SettingsViewModel, libraryBusy: Boolean) {
    val inventory = viewModel.saveInventory.collectAsState().value
    val trash = viewModel.saveTrash.collectAsState().value
    val message = viewModel.saveInventoryMessage.collectAsState().value
    val busy = viewModel.backupOperationBusy.collectAsState().value
    val available = !busy && !libraryBusy
    val mode = remember { mutableStateOf("") }
    val query = remember { mutableStateOf("") }
    val selected = remember { mutableStateOf<SaveInventoryManager.Item?>(null) }
    val confirmTrash = remember { mutableStateOf<SaveInventoryManager.Item?>(null) }
    val confirmRestore = remember { mutableStateOf<SaveInventoryManager.Trash?>(null) }

    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) {
        viewModel.finishSaveExport(it)
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        it?.let { uri -> viewModel.importIndividualSave(uri) }
    }
    val rawExporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {
        viewModel.finishRawSaveExport(it)
    }

    LemuroidSettingsGroup(title = { Text(stringResource(R.string.settings_save_inventory_title)) }) {
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_save_inventory_open)) },
            subtitle = { Text(stringResource(R.string.settings_save_inventory_open_desc)) },
            enabled = available,
            onClick = {
                query.value = ""
                mode.value = "list"
                viewModel.refreshSaveInventory()
            },
        )
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_save_inventory_import)) },
            subtitle = { Text(stringResource(R.string.settings_save_inventory_import_desc)) },
            enabled = available,
            onClick = { importer.launch(arrayOf("*/*")) },
        )
        RawSaveImportSettings(viewModel, libraryBusy)
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_save_inventory_trash)) },
            subtitle = { Text(stringResource(R.string.settings_save_inventory_trash_desc)) },
            enabled = available,
            onClick = {
                query.value = ""
                mode.value = "trash"
                viewModel.refreshSaveInventory()
            },
        )
        if (message != null) {
            LemuroidSettingsMenuLink(
                title = { Text(message) }, enabled = false, onClick = {},
            )
        }
    }

    if (mode.value.isNotEmpty() && selected.value == null &&
        confirmTrash.value == null && confirmRestore.value == null) {
        val inventoryMode = mode.value == "list"
        AlertDialog(
            onDismissRequest = { mode.value = "" },
            title = { Text(stringResource(if (inventoryMode) R.string.settings_save_inventory_title
                else R.string.settings_save_inventory_trash)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = query.value,
                        onValueChange = { query.value = it },
                        label = { Text(stringResource(R.string.settings_save_inventory_search)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (busy) Text(stringResource(R.string.settings_backup_busy))
                    if (message != null) Text(message)
                    if (inventoryMode) {
                        val filtered = inventory.filter {
                            it.title.contains(query.value, ignoreCase = true) ||
                                it.id.contains(query.value, ignoreCase = true) ||
                                it.system.orEmpty().contains(query.value, ignoreCase = true) ||
                                it.core.orEmpty().contains(query.value, ignoreCase = true)
                        }
                        Text(stringResource(R.string.settings_save_inventory_count, filtered.size))
                        LazyColumn(modifier = Modifier.heightIn(max = 205.dp)) {
                            items(filtered, key = { it.id }) { entry ->
                                TextButton(
                                    onClick = { selected.value = entry },
                                    enabled = available,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        Text(entry.title)
                                        Text(itemDescription(entry), style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                        Text(stringResource(R.string.settings_save_inventory_protected),
                            style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                    } else {
                        val filtered = trash.filter { it.name.contains(query.value, ignoreCase = true) }
                        Text(stringResource(R.string.settings_save_inventory_count, filtered.size))
                        LazyColumn(modifier = Modifier.heightIn(max = 205.dp)) {
                            items(filtered, key = { it.name }) { entry ->
                                TextButton(
                                    onClick = { confirmRestore.value = entry },
                                    enabled = available,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        Text(entry.name)
                                        Text(readableDate(entry.modified))
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { mode.value = "" }) {
                    Text(stringResource(R.string.settings_save_inventory_close))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.refreshSaveInventory() }, enabled = available) {
                    Text(stringResource(R.string.settings_save_inventory_refresh))
                }
            },
        )
    }

    selected.value?.let { entry ->
        AlertDialog(
            onDismissRequest = { selected.value = null },
            title = { Text(entry.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(itemDescription(entry))
                    Text(entry.id)
                    if (entry.ambiguous) Text(stringResource(R.string.settings_save_inventory_ambiguous_desc))
                    if (entry.isSram) {
                        TextButton(
                            enabled = available,
                            onClick = {
                                viewModel.prepareRawSaveExport(entry)
                                selected.value = null
                                rawExporter.launch(entry.id.substringAfterLast('/'))
                            },
                        ) { Text(stringResource(R.string.settings_raw_save_export)) }
                    }
                    TextButton(
                        enabled = available && !entry.ambiguous,
                        onClick = {
                            selected.value = null
                            confirmTrash.value = entry
                        },
                    ) { Text(stringResource(R.string.settings_save_inventory_remove)) }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = available,
                    onClick = {
                        viewModel.prepareSaveExport(entry)
                        selected.value = null
                        exporter.launch(archiveName(entry))
                    },
                ) { Text(stringResource(R.string.settings_save_inventory_export)) }
            },
            dismissButton = {
                TextButton(onClick = { selected.value = null }) {
                    Text(stringResource(R.string.settings_save_inventory_close))
                }
            },
        )
    }

    confirmTrash.value?.let { entry ->
        AlertDialog(
            onDismissRequest = { confirmTrash.value = null },
            title = { Text(stringResource(R.string.settings_save_inventory_remove)) },
            text = { Text(stringResource(R.string.settings_save_inventory_remove_confirm, entry.title)) },
            confirmButton = {
                TextButton(enabled = available, onClick = {
                    confirmTrash.value = null
                    viewModel.trashSave(entry)
                }) { Text(stringResource(R.string.settings_save_inventory_remove)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmTrash.value = null }) {
                    Text(stringResource(R.string.settings_save_inventory_close))
                }
            },
        )
    }

    confirmRestore.value?.let { entry ->
        AlertDialog(
            onDismissRequest = { confirmRestore.value = null },
            title = { Text(stringResource(R.string.settings_save_inventory_restore_trash)) },
            text = { Text(stringResource(R.string.settings_save_inventory_restore_confirm, entry.name)) },
            confirmButton = {
                TextButton(enabled = available, onClick = {
                    confirmRestore.value = null
                    viewModel.restoreTrashedSave(entry)
                }) { Text(stringResource(R.string.settings_save_inventory_restore_trash)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRestore.value = null }) {
                    Text(stringResource(R.string.settings_save_inventory_close))
                }
            },
        )
    }
}
