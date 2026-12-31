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
import androidx.compose.material3.MaterialTheme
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
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsMenuLink

@Composable
internal fun RawSaveImportSettings(viewModel: SettingsViewModel, libraryBusy: Boolean) {
    val targets = viewModel.rawSaveTargets.collectAsState().value
    val busy = viewModel.backupOperationBusy.collectAsState().value
    val message = viewModel.saveInventoryMessage.collectAsState().value
    val available = !busy && !libraryBusy
    val open = remember { mutableStateOf(false) }
    val query = remember { mutableStateOf("") }
    val selected = remember { mutableStateOf<RawSaveManager.Target?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        viewModel.finishRawSaveImport(it)
    }

    LemuroidSettingsMenuLink(
        title = { Text(stringResource(R.string.settings_raw_save_import)) },
        subtitle = { Text(stringResource(R.string.settings_raw_save_import_desc)) },
        enabled = available,
        onClick = {
            query.value = ""
            open.value = true
            viewModel.refreshRawSaveTargets()
        },
    )

    if (open.value && selected.value == null) {
        val filtered = targets.filter {
            it.title.contains(query.value, ignoreCase = true) ||
                it.romName.contains(query.value, ignoreCase = true) ||
                it.system.contains(query.value, ignoreCase = true)
        }
        AlertDialog(
            onDismissRequest = { open.value = false },
            title = { Text(stringResource(R.string.settings_raw_save_select_game)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = query.value,
                        onValueChange = { query.value = it },
                        label = { Text(stringResource(R.string.settings_save_inventory_search)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (busy) Text(stringResource(R.string.settings_backup_busy))
                    if (message != null) Text(message)
                    Text(stringResource(R.string.settings_save_inventory_count, filtered.size))
                    LazyColumn(modifier = Modifier.heightIn(max = 205.dp)) {
                        items(filtered, key = { it.id }) { target ->
                            TextButton(
                                enabled = available,
                                onClick = { selected.value = target },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    Text(target.title)
                                    Text(target.romName, style = MaterialTheme.typography.bodySmall)
                                    Text(target.system + " · " + stringResource(if (target.exists)
                                        R.string.settings_raw_save_exists else R.string.settings_raw_save_empty),
                                        style = MaterialTheme.typography.bodySmall)
                                    if (target.sharedCount > 1) {
                                        Text(stringResource(R.string.settings_raw_save_shared, target.sharedCount),
                                            style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }
                    Text(stringResource(R.string.settings_raw_save_systems), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = { open.value = false }) {
                    Text(stringResource(R.string.settings_save_inventory_close))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.refreshRawSaveTargets() }, enabled = available) {
                    Text(stringResource(R.string.settings_save_inventory_refresh))
                }
            },
        )
    }

    selected.value?.let { target ->
        AlertDialog(
            onDismissRequest = { selected.value = null },
            title = { Text(target.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(target.romName)
                    Text(target.targetName)
                    if (target.sharedCount > 1) {
                        Text(stringResource(R.string.settings_raw_save_shared, target.sharedCount))
                    }
                    Text(stringResource(R.string.settings_raw_save_confirm))
                    if (target.exists) Text(stringResource(R.string.settings_raw_save_exists_warning))
                }
            },
            confirmButton = {
                TextButton(enabled = available, onClick = {
                    viewModel.prepareRawSaveImport(target)
                    selected.value = null
                    open.value = false
                    picker.launch(arrayOf("*/*"))
                }) { Text(stringResource(R.string.settings_raw_save_choose)) }
            },
            dismissButton = {
                TextButton(onClick = { selected.value = null }) {
                    Text(stringResource(R.string.settings_save_inventory_close))
                }
            },
        )
    }
}
