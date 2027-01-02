package com.swordfish.lemuroid.app.mobile.feature.settings.general

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavController
import com.swordfish.lemuroid.R
import com.swordfish.lemuroid.app.mobile.feature.main.MainRoute
import com.swordfish.lemuroid.app.mobile.feature.main.navigateToRoute
import com.swordfish.lemuroid.app.mobile.shared.compose.ui.LemuroidScaffold
import com.swordfish.lemuroid.app.shared.library.LibraryIndexScheduler
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsGroup
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsList
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsMenuLink
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsPage
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsSlider
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsSwitch
import com.swordfish.lemuroid.app.utils.android.settings.booleanPreferenceState
import com.swordfish.lemuroid.app.utils.android.settings.indexPreferenceState
import com.swordfish.lemuroid.app.utils.android.settings.intPreferenceState
import com.swordfish.lemuroid.app.utils.android.stringListResource

@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
    commonActions: @Composable RowScope.() -> Unit,
    viewModel: SettingsViewModel,
    navController: NavController,
) {
    LemuroidScaffold(
        modifier = modifier,
        navController = navController,
        title = { Text(stringResource(R.string.title_settings)) },
        actions = commonActions,
        content = { padding ->
            SettingsScreenContent(Modifier.padding(padding), viewModel, navController)
        },
    )
}

@Composable
private fun SettingsScreenContent(
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel,
    navController: NavController,
) {
    val scanInProgress =
        viewModel.directoryScanInProgress
            .collectAsState(false)
            .value

    val indexingInProgress =
        viewModel.indexingInProgress
            .collectAsState(false)
            .value

    LemuroidSettingsPage(modifier = modifier) {
        RomsSettings(
            onManageDirectories = { navController.navigateToRoute(MainRoute.SETTINGS_ROM_DIRECTORIES) },
            indexingInProgress = indexingInProgress,
            scanInProgress = scanInProgress,
        )
        GeneralSettings()
        InputSettings(navController = navController)
        MiscSettings(
            indexingInProgress = indexingInProgress,
            navController = navController,
        )
    }
}

@Composable
fun SaveManagementScreen(
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel,
    navController: NavController,
) {
    val state = viewModel.uiState.collectAsState(SettingsViewModel.State()).value
    val scanInProgress = viewModel.directoryScanInProgress.collectAsState(false).value
    val indexingInProgress = viewModel.indexingInProgress.collectAsState(false).value
    val libraryBusy = indexingInProgress || scanInProgress

    LemuroidScaffold(
        modifier = modifier,
        navController = navController,
        title = { Text(stringResource(R.string.settings_save_hub_title)) },
        actions = {},
        content = { padding ->
            LemuroidSettingsPage(modifier = Modifier.padding(padding)) {
                SaveInventorySettings(viewModel, libraryBusy)
                SaveBackupSettings(viewModel, libraryBusy)
                AutomaticBackupSettings(viewModel, libraryBusy)
                DriveBackupSettings(viewModel, libraryBusy)
                DriveAutomaticBackupSettings(viewModel, libraryBusy)
                if (state.isSaveSyncSupported) {
                    LemuroidSettingsGroup(
                        title = { Text(stringResource(R.string.settings_save_hub_legacy_title)) },
                    ) {
                        LemuroidSettingsMenuLink(
                            title = { Text(stringResource(R.string.settings_title_save_sync)) },
                            subtitle = { Text(stringResource(R.string.settings_description_save_sync)) },
                            onClick = { navController.navigateToRoute(MainRoute.SETTINGS_SAVE_SYNC) },
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun SaveBackupSettings(
    viewModel: SettingsViewModel,
    libraryBusy: Boolean,
) {
    val busy = viewModel.backupOperationBusy.collectAsState().value
    val result = viewModel.backupResult.collectAsState().value
    val exportPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        uri?.let { viewModel.exportBackup(it) }
    }
    val importPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        uri?.let { viewModel.restoreBackup(it) }
    }
    LemuroidSettingsGroup(
        title = { Text(stringResource(R.string.settings_backup_title)) },
    ) {
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_backup_export)) },
            subtitle = { Text(stringResource(R.string.settings_backup_export_desc)) },
            enabled = !busy && !libraryBusy,
            onClick = {
                val stamp = java.text.SimpleDateFormat(
                    "yyyyMMdd-HHmmss", java.util.Locale.ROOT,
                ).format(java.util.Date())
                exportPicker.launch("Lemuroid-backup-$stamp.zip")
            },
        )
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_backup_restore)) },
            subtitle = { Text(stringResource(R.string.settings_backup_restore_desc)) },
            enabled = !busy && !libraryBusy,
            onClick = { importPicker.launch(arrayOf("*/*")) },
        )
        if (busy || result != null) {
            LemuroidSettingsMenuLink(
                title = {
                    Text(if (busy) stringResource(R.string.settings_backup_busy) else result.orEmpty())
                },
                enabled = false,
                onClick = {},
            )
        }
    }
}

@Composable
private fun AutomaticBackupSettings(viewModel: SettingsViewModel, libraryBusy: Boolean) {
    val state = viewModel.autoBackupState.collectAsState().value
    val busy = viewModel.backupOperationBusy.collectAsState().value
    val available = !busy && !libraryBusy
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri -> uri?.let { viewModel.chooseAutoBackupFolder(it) } }

    LemuroidSettingsGroup(
        title = { Text(stringResource(R.string.settings_auto_backup_title)) },
    ) {
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_auto_backup_folder)) },
            subtitle = {
                Text(state.folderName.ifBlank { stringResource(R.string.settings_auto_backup_choose) })
            },
            enabled = available,
            onClick = { picker.launch(null) },
        )
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_auto_backup_toggle)) },
            subtitle = {
                Text(stringResource(
                    if (state.enabled) R.string.settings_auto_backup_on else R.string.settings_auto_backup_off,
                ))
            },
            enabled = available && state.folder != null,
            onClick = { viewModel.toggleAutoBackup() },
        )
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_auto_backup_interval)) },
            subtitle = { Text(stringResource(R.string.settings_auto_backup_hours, state.intervalHours)) },
            enabled = available,
            onClick = { viewModel.nextAutoBackupInterval() },
        )
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_auto_backup_retention)) },
            subtitle = { Text(stringResource(R.string.settings_auto_backup_keep, state.keep)) },
            enabled = available,
            onClick = { viewModel.nextAutoBackupRetention() },
        )
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_auto_backup_now)) },
            subtitle = { Text(stringResource(R.string.settings_auto_backup_now_desc)) },
            enabled = available && state.folder != null,
            onClick = { viewModel.runAutoBackupNow() },
        )
        val last = if (state.lastSuccess > 0)
            java.text.DateFormat.getDateTimeInstance().format(java.util.Date(state.lastSuccess))
        else stringResource(R.string.none)
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_auto_backup_last, last)) },
            subtitle = { Text(state.message ?: stringResource(R.string.settings_auto_backup_explain)) },
            enabled = false,
            onClick = {},
        )
    }
}

@Composable
private fun MiscSettings(
    indexingInProgress: Boolean,
    navController: NavController,
) {
    LemuroidSettingsGroup(
        title = { Text(text = stringResource(id = R.string.settings_category_misc)) },
    ) {
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_save_hub_title)) },
            subtitle = { Text(stringResource(R.string.settings_save_hub_description)) },
            onClick = { navController.navigateToRoute(MainRoute.SETTINGS_SAVE_HUB) },
        )
        LemuroidSettingsMenuLink(
            title = { Text(text = stringResource(id = R.string.settings_title_open_cores_selection)) },
            subtitle = {
                Text(text = stringResource(id = R.string.settings_description_open_cores_selection))
            },
            onClick = { navController.navigateToRoute(MainRoute.SETTINGS_CORES_SELECTION) },
        )
        LemuroidSettingsMenuLink(
            title = { Text(text = stringResource(id = R.string.settings_title_display_bios_info)) },
            subtitle = {
                Text(text = stringResource(id = R.string.settings_description_display_bios_info))
            },
            enabled = !indexingInProgress,
            onClick = { navController.navigateToRoute(MainRoute.SETTINGS_BIOS) },
        )
        LemuroidSettingsMenuLink(
            title = { Text(text = stringResource(id = R.string.settings_title_advanced_settings)) },
            subtitle = {
                Text(text = stringResource(id = R.string.settings_description_advanced_settings))
            },
            onClick = { navController.navigateToRoute(MainRoute.SETTINGS_ADVANCED) },
        )
    }
}

@Composable
private fun InputSettings(navController: NavController) {
    LemuroidSettingsGroup(
        title = { Text(text = stringResource(id = R.string.settings_category_input)) },
    ) {
        LemuroidSettingsList(
            state =
                indexPreferenceState(
                    R.string.pref_key_haptic_feedback_mode,
                    "press",
                    stringListResource(R.array.pref_key_haptic_feedback_mode_values),
                ),
            title = {
                Text(text = stringResource(id = R.string.settings_title_enable_touch_feedback))
            },
            items = stringListResource(R.array.pref_key_haptic_feedback_mode_display_names),
        )
        LemuroidSettingsMenuLink(
            title = { Text(text = stringResource(id = R.string.settings_title_gamepad_settings)) },
            subtitle = {
                Text(text = stringResource(id = R.string.settings_description_gamepad_settings))
            },
            onClick = { navController.navigateToRoute(MainRoute.SETTINGS_INPUT_DEVICES) },
        )
    }
}

@Composable
private fun GeneralSettings() {
    val hdMode = booleanPreferenceState(R.string.pref_key_hd_mode, false)
    val immersiveMode = booleanPreferenceState(R.string.pref_key_enable_immersive_mode, false)

    LemuroidSettingsGroup(
        title = { Text(text = stringResource(id = R.string.settings_category_general)) },
    ) {
        LemuroidSettingsSwitch(
            state = booleanPreferenceState(R.string.pref_key_autosave, true),
            title = { Text(text = stringResource(id = R.string.settings_title_enable_autosave)) },
            subtitle = { Text(text = stringResource(id = R.string.settings_description_enable_autosave)) },
        )
        LemuroidSettingsSwitch(
            state = immersiveMode,
            title = { Text(text = stringResource(id = R.string.settings_title_immersive_mode)) },
            subtitle = { Text(text = stringResource(id = R.string.settings_description_immersive_mode)) },
        )
        LemuroidSettingsSwitch(
            state = hdMode,
            title = { Text(text = stringResource(id = R.string.settings_title_hd_mode)) },
            subtitle = { Text(text = stringResource(id = R.string.settings_description_hd_mode)) },
        )
        LemuroidSettingsSlider(
            enabled = hdMode.value,
            state =
                intPreferenceState(
                    key = stringResource(id = R.string.pref_key_hd_mode_quality),
                    default = 2,
                ),
            steps = 1,
            valueRange = 0f..2f,
            title = { Text(text = stringResource(R.string.settings_title_hd_quality)) },
            subtitle = { Text(text = stringResource(id = R.string.settings_description_hd_quality)) },
        )
        LemuroidSettingsList(
            enabled = !hdMode.value,
            state =
                indexPreferenceState(
                    R.string.pref_key_shader_filter,
                    "auto",
                    stringListResource(R.array.pref_key_shader_filter_values).toList(),
                ),
            title = { Text(text = stringResource(id = R.string.display_filter)) },
            items = stringListResource(R.array.pref_key_shader_filter_display_names),
        )

    }
}

@Composable
private fun RomsSettings(
    onManageDirectories: () -> Unit,
    indexingInProgress: Boolean,
    scanInProgress: Boolean,
) {
    val context = LocalContext.current

    LemuroidSettingsGroup(title = { Text(text = stringResource(id = R.string.roms)) }) {
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_rom_directories_title)) },
            subtitle = { Text(stringResource(R.string.settings_rom_directories_description)) },
            onClick = onManageDirectories,
        )
        if (scanInProgress) {
            LemuroidSettingsMenuLink(
                title = { Text(text = stringResource(id = R.string.stop)) },
                onClick = { LibraryIndexScheduler.cancelLibrarySync(context) },
            )
        } else {
            LemuroidSettingsMenuLink(
                title = { Text(text = stringResource(id = R.string.rescan)) },
                onClick = { LibraryIndexScheduler.scheduleLibrarySync(context) },
                enabled = !indexingInProgress,
            )
        }
    }
}
