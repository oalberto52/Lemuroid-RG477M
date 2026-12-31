package com.swordfish.lemuroid.app.mobile.feature.settings.general

// Legacy Drive authorization uses the Activity Result contract.
import androidx.activity.compose.rememberLauncherForActivityResult
// No IntentSender authorization request in the legacy test.
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import com.swordfish.lemuroid.R
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsGroup
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsMenuLink

@Composable
internal fun DriveBackupSettings(viewModel: SettingsViewModel, libraryBusy: Boolean) {
    val context = LocalContext.current
    val busy = viewModel.backupOperationBusy.collectAsState().value
    val message = viewModel.driveMessage.collectAsState().value
    val backups = viewModel.driveBackups.collectAsState().value
    val available = !busy && !libraryBusy
    val selected = remember { mutableStateOf<DriveBackupManager.RemoteBackup?>(null) }

    fun fail(e: Exception) {
        val detail = if (e is ApiException) "Google API " + e.statusCode else e.javaClass.simpleName
        viewModel.driveAuthorizationFailed(context.getString(R.string.settings_backup_error, detail))
    }

    val scope = Scope("https://www.googleapis.com/auth/drive.file")

    fun complete(account: com.google.android.gms.auth.api.signin.GoogleSignInAccount?) {
        val androidAccount = account?.account
        if (androidAccount == null || !GoogleSignIn.hasPermissions(account, scope)) {
            viewModel.driveAuthorizationFailed(context.getString(R.string.settings_drive_no_token))
        } else {
            viewModel.onDriveAccountAuthorized(androidAccount)
        }
    }

    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        try {
            val account = GoogleSignIn.getSignedInAccountFromIntent(result.data)
                .getResult(ApiException::class.java)
            complete(account)
        } catch (e: Exception) {
            fail(e)
        }
    }

    fun authorize(action: String) {
        if (!viewModel.beginDriveAuthorization(action)) return
        try {
            val last = GoogleSignIn.getLastSignedInAccount(context)
            if (last != null && GoogleSignIn.hasPermissions(last, scope)) {
                complete(last)
            } else {
                val options = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
                    .requestEmail()
                    .requestScopes(scope)
                    .build()
                val availability = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context)
                android.util.Log.i("LemuroidDriveAuth", "Legacy Google Play availability: $availability")
                launcher.launch(GoogleSignIn.getClient(context, options).signInIntent)
            }
        } catch (e: Exception) {
            fail(e)
        }
    }

    fun changeAccount() {
        if (!viewModel.beginDriveAuthorization("disconnect")) return
        try {
            val options = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
                .requestEmail()
                .requestScopes(scope)
                .build()
            GoogleSignIn.getClient(context, options).signOut()
                .addOnSuccessListener { viewModel.onDriveSignedOut() }
                .addOnFailureListener { fail(it) }
                .addOnCanceledListener {
                    viewModel.driveAuthorizationFailed(context.getString(R.string.settings_drive_cancelled))
                }
        } catch (e: Exception) {
            fail(e)
        }
    }

    LemuroidSettingsGroup(title = { Text(stringResource(R.string.settings_drive_title)) }) {
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_drive_change_account)) },
            subtitle = {
                Text(GoogleSignIn.getLastSignedInAccount(context)?.email
                    ?: stringResource(R.string.settings_drive_change_account_desc))
            },
            enabled = available,
            onClick = { changeAccount() },
        )
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_drive_upload)) },
            subtitle = { Text(stringResource(R.string.settings_drive_upload_desc)) },
            enabled = available,
            onClick = { authorize("upload") },
        )
        LemuroidSettingsMenuLink(
            title = { Text(stringResource(R.string.settings_drive_list)) },
            subtitle = { Text(stringResource(R.string.settings_drive_list_desc)) },
            enabled = available,
            onClick = { authorize("list") },
        )
        if (message != null) {
            LemuroidSettingsMenuLink(
                title = { Text(message) },
                enabled = false,
                onClick = {},
            )
        }
        backups.forEach { file ->
            LemuroidSettingsMenuLink(
                title = { Text(file.name) },
                subtitle = { Text(android.text.format.Formatter.formatFileSize(context, file.size)) },
                enabled = available,
                onClick = { selected.value = file },
            )
        }
    }

    selected.value?.let { file ->
        AlertDialog(
            onDismissRequest = { selected.value = null },
            title = { Text(stringResource(R.string.settings_drive_restore)) },
            text = { Text(stringResource(R.string.settings_drive_confirm, file.name)) },
            confirmButton = {
                TextButton(onClick = {
                    selected.value = null
                    if (available) authorize("restore:" + file.id)
                }, enabled = available) {
                    Text(stringResource(R.string.settings_drive_restore))
                }
            },
            dismissButton = {
                TextButton(onClick = { selected.value = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}
