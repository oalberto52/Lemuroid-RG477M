package com.swordfish.lemuroid.app.mobile.feature.settings.general

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.res.stringResource
import com.swordfish.lemuroid.R
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsGroup
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsMenuLink

@Composable
internal fun DriveAutomaticBackupSettings(viewModel: SettingsViewModel, libraryBusy: Boolean) {
    val state = viewModel.autoDriveState.collectAsState().value
    val busy = viewModel.backupOperationBusy.collectAsState().value
    val available = !busy && !libraryBusy

    LemuroidSettingsGroup(title = { Text(stringResource(R.string.settings_drive_auto_title)) }) {
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_drive_auto_toggle)) },
            subtitle = { Text(stringResource(if (state.enabled)
                R.string.settings_auto_backup_on else R.string.settings_auto_backup_off)) },
            enabled = available,
            onClick = { viewModel.toggleDriveAuto() },
        )
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_auto_backup_interval)) },
            subtitle = { Text(if (state.intervalHours == 0)
                stringResource(R.string.settings_drive_auto_each_game)
                else stringResource(R.string.settings_auto_backup_hours, state.intervalHours)) },
            enabled = available,
            onClick = { viewModel.nextDriveAutoInterval() },
        )
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_drive_auto_limit)) },
            subtitle = { Text(stringResource(R.string.settings_drive_auto_limit_desc, state.limit)) },
            enabled = available,
            onClick = { viewModel.nextDriveAutoLimit() },
        )
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_drive_auto_now)) },
            subtitle = { Text(stringResource(R.string.settings_drive_auto_now_desc)) },
            enabled = available && state.enabled,
            onClick = { viewModel.runDriveAutoNow() },
        )
        val last = if (state.lastSuccess > 0)
            java.text.DateFormat.getDateTimeInstance().format(java.util.Date(state.lastSuccess))
        else stringResource(R.string.none)
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_auto_backup_last, last)) },
            subtitle = { Text(state.message ?: stringResource(R.string.settings_drive_auto_explain)) },
            enabled = false,
            onClick = {},
        )
    }
}
