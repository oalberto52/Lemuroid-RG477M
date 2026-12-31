package com.swordfish.lemuroid.app.mobile.feature.settings.general

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fredporciuncula.flow.preferences.FlowSharedPreferences
import com.swordfish.lemuroid.R
import com.swordfish.lemuroid.app.shared.library.PendingOperationsMonitor
import com.swordfish.lemuroid.app.shared.settings.SettingsInteractor
import com.swordfish.lemuroid.lib.savesync.SaveSyncManager
import com.swordfish.lemuroid.lib.library.db.RetrogradeDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

class SettingsViewModel(
    context: Context,
    private val settingsInteractor: SettingsInteractor,
    saveSyncManager: SaveSyncManager,
    sharedPreferences: FlowSharedPreferences,
    private val retrogradeDb: RetrogradeDatabase? = null,
) : ViewModel() {
    class Factory(
        private val context: Context,
        private val settingsInteractor: SettingsInteractor,
        private val saveSyncManager: SaveSyncManager,
        private val sharedPreferences: FlowSharedPreferences,
        private val retrogradeDb: RetrogradeDatabase? = null,
    ) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            SettingsViewModel(
                context,
                settingsInteractor,
                saveSyncManager,
                sharedPreferences,
                retrogradeDb,
            ) as T
    }

    data class State(
        val currentDirectory: String = "",
        val isSaveSyncSupported: Boolean = false,
    )

    val indexingInProgress = PendingOperationsMonitor(context).anyLibraryOperationInProgress()

    val directoryScanInProgress = PendingOperationsMonitor(context).isDirectoryScanInProgress()

    val uiState =
        sharedPreferences
            .getString(context.getString(com.swordfish.lemuroid.lib.R.string.pref_key_extenral_folder))
            .asFlow()
            .flowOn(Dispatchers.IO)
            .stateIn(viewModelScope, SharingStarted.Lazily, "")
            .map { State(it, saveSyncManager.isSupported()) }

    private val backupContext = context.applicationContext
    private val backupManager = SaveBackupManager(backupContext)
    private val inventoryManager = SaveInventoryManager(backupContext)
    private val rawSaveManager = RawSaveManager(backupContext)
    private val _rawSaveTargets = MutableStateFlow<List<RawSaveManager.Target>>(emptyList())
    internal val rawSaveTargets = _rawSaveTargets.asStateFlow()
    private var pendingRawExport: SaveInventoryManager.Item? = null
    private var pendingRawImport: RawSaveManager.Target? = null

    fun refreshRawSaveTargets() = inventoryOperation {
        _rawSaveTargets.value = rawSaveManager.targets(
            checkNotNull(retrogradeDb).gameDao().selectAllForSaveManager(),
        )
        null
    }

    internal fun prepareRawSaveExport(item: SaveInventoryManager.Item) {
        pendingRawExport = item
    }

    fun finishRawSaveExport(uri: Uri?) {
        val item = pendingRawExport
        pendingRawExport = null
        if (uri != null && item != null) inventoryOperation {
            rawSaveManager.export(item, uri)
            backupContext.getString(R.string.settings_raw_save_export_done)
        }
    }

    internal fun prepareRawSaveImport(target: RawSaveManager.Target) {
        pendingRawImport = target
    }

    fun finishRawSaveImport(uri: Uri?) {
        val target = pendingRawImport
        pendingRawImport = null
        if (uri != null && target != null) inventoryOperation {
            val games = checkNotNull(retrogradeDb).gameDao().selectAllForSaveManager()
            val result = rawSaveManager.importSave(target, uri, games)
            inventoryRestoreMessage(result)
        }
    }
    private val _saveInventory = MutableStateFlow<List<SaveInventoryManager.Item>>(emptyList())
    internal val saveInventory = _saveInventory.asStateFlow()
    private val _saveTrash = MutableStateFlow<List<SaveInventoryManager.Trash>>(emptyList())
    internal val saveTrash = _saveTrash.asStateFlow()
    private val _saveInventoryMessage = MutableStateFlow<String?>(null)
    val saveInventoryMessage = _saveInventoryMessage.asStateFlow()
    private var pendingInventoryExport: SaveInventoryManager.Item? = null

    private suspend fun updateSaveInventory() {
        val games = retrogradeDb?.gameDao()?.selectAllForSaveManager().orEmpty()
        _saveInventory.value = inventoryManager.list(games)
        _saveTrash.value = inventoryManager.listTrash()
    }

    private fun inventoryOperation(action: suspend () -> String?) {
        if (!AutomaticBackupManager.tryBegin()) return
        _saveInventoryMessage.value = null
        viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                _saveInventoryMessage.value = withContext(Dispatchers.IO) {
                    val message = action()
                    updateSaveInventory()
                    message
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _saveInventoryMessage.value = backupContext.getString(
                    R.string.settings_backup_error, e.message ?: e.javaClass.simpleName,
                )
            } finally {
                AutomaticBackupManager.end()
            }
        }
    }

    fun refreshSaveInventory() = inventoryOperation { null }

    internal fun prepareSaveExport(item: SaveInventoryManager.Item) {
        pendingInventoryExport = item
    }

    fun finishSaveExport(uri: Uri?) {
        val item = pendingInventoryExport
        pendingInventoryExport = null
        if (uri != null && item != null) inventoryOperation {
            val n = inventoryManager.export(item, uri)
            backupContext.getString(R.string.settings_backup_export_done, n)
        }
    }

    fun importIndividualSave(uri: Uri) = inventoryOperation {
        inventoryRestoreMessage(inventoryManager.restore(uri))
    }

    internal fun trashSave(item: SaveInventoryManager.Item) = inventoryOperation {
        val games = retrogradeDb?.gameDao()?.selectAllForSaveManager().orEmpty()
        val fresh = inventoryManager.list(games).firstOrNull { it.id == item.id }
            ?: error("Save no longer exists")
        check(!fresh.ambiguous && fresh.files == item.files &&
            fresh.size == item.size && fresh.modified == item.modified) { "Save changed; refresh the list" }
        inventoryManager.trash(fresh)
        backupContext.getString(R.string.settings_save_inventory_trashed)
    }

    internal fun restoreTrashedSave(item: SaveInventoryManager.Trash) = inventoryOperation {
        inventoryRestoreMessage(inventoryManager.restoreTrash(item))
    }

    private fun inventoryRestoreMessage(result: SaveBackupManager.RestoreResult): String =
        if (result.conflicts > 0) {
            backupContext.getString(R.string.settings_backup_conflicts, result.conflicts)
        } else {
            backupContext.getString(R.string.settings_backup_restore_done, result.restored, result.identical)
        }
    init { AutomaticBackupManager.initialize(backupContext) }
    internal val autoBackupState = AutomaticBackupManager.state
    val backupOperationBusy = AutomaticBackupManager.busy

    fun chooseAutoBackupFolder(uri: Uri) = AutomaticBackupManager.chooseFolder(backupContext, uri)
    fun toggleAutoBackup() = AutomaticBackupManager.toggle(backupContext)
    fun nextAutoBackupInterval() = AutomaticBackupManager.nextInterval(backupContext)
    fun nextAutoBackupRetention() = AutomaticBackupManager.nextRetention(backupContext)
    fun runAutoBackupNow() = AutomaticBackupManager.runNow(backupContext)
    private val _backupBusy = MutableStateFlow(false)
    val backupBusy = _backupBusy.asStateFlow()
    private val _backupResult = MutableStateFlow<String?>(null)
    val backupResult = _backupResult.asStateFlow()

    fun exportBackup(uri: Uri) = runBackup {
        backupContext.getString(R.string.settings_backup_export_done, backupManager.export(uri))
    }

    fun restoreBackup(uri: Uri) = runBackup {
        val result = backupManager.restore(uri)
        if (result.conflicts > 0) {
            backupContext.getString(R.string.settings_backup_conflicts, result.conflicts)
        } else {
            backupContext.getString(R.string.settings_backup_restore_done, result.restored, result.identical)
        }
    }

    private fun runBackup(action: () -> String) {
        if (_backupBusy.value || !AutomaticBackupManager.tryBegin()) return
        _backupBusy.value = true
        _backupResult.value = null
        viewModelScope.launch {
            try {
                _backupResult.value = withContext(Dispatchers.IO) { action() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _backupResult.value = backupContext.getString(
                    R.string.settings_backup_error, e.message ?: e.javaClass.simpleName,
                )
            } finally {
                _backupBusy.value = false
                AutomaticBackupManager.end()
            }
        }
    }

    private val driveManager = DriveBackupManager(backupContext)
    init { DriveAutomaticBackupManager.initialize(backupContext) }
    internal val autoDriveState = DriveAutomaticBackupManager.state

    fun toggleDriveAuto() = DriveAutomaticBackupManager.toggle(backupContext)
    fun nextDriveAutoInterval() = DriveAutomaticBackupManager.nextInterval(backupContext)
    fun nextDriveAutoLimit() = DriveAutomaticBackupManager.nextLimit(backupContext)
    fun runDriveAutoNow() = DriveAutomaticBackupManager.runNow(backupContext)
    private val _driveBackups = MutableStateFlow<List<DriveBackupManager.RemoteBackup>>(emptyList())
    internal val driveBackups = _driveBackups.asStateFlow()
    private val _driveMessage = MutableStateFlow<String?>(null)
    val driveMessage = _driveMessage.asStateFlow()
    private var pendingDriveAction: String? = null

    fun beginDriveAuthorization(action: String): Boolean {
        if (!AutomaticBackupManager.tryBegin()) return false
        pendingDriveAction = action
        _driveMessage.value = backupContext.getString(R.string.settings_drive_authorizing)
        return true
    }

    fun driveAuthorizationFailed(message: String) {
        if (pendingDriveAction == null) return
        pendingDriveAction = null
        _driveMessage.value = message
        AutomaticBackupManager.end()
    }

    fun onDriveSignedOut() {
        if (pendingDriveAction != "disconnect") return
        DriveAutomaticBackupManager.disconnect(backupContext)
        _driveBackups.value = emptyList()
        driveAuthorizationFailed(backupContext.getString(R.string.settings_drive_signed_out))
    }

    fun onDriveAccountAuthorized(account: android.accounts.Account) {
        val action = pendingDriveAction ?: return
        pendingDriveAction = null
        _driveMessage.value = backupContext.getString(R.string.settings_drive_working)
        viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                _driveMessage.value = withContext(Dispatchers.IO) {
                    val token = com.google.android.gms.auth.GoogleAuthUtil.getToken(
                        backupContext, account, "oauth2:https://www.googleapis.com/auth/drive.file",
                    )
                    check(token.isNotBlank()) { "No Drive access token" }
                    when (action) {
                        "list" -> {
                            _driveBackups.value = emptyList()
                            val files = driveManager.list(token)
                            _driveBackups.value = files
                            backupContext.getString(R.string.settings_drive_list_done, files.size)
                        }
                        "upload" -> {
                            _driveBackups.value = emptyList()
                            val remote = driveManager.upload(token)
                            backupContext.getString(R.string.settings_drive_upload_done, remote.name)
                        }
                        else -> {
                            check(action.startsWith("restore:"))
                            val selected = _driveBackups.value.firstOrNull { it.id == action.removePrefix("restore:") }
                                ?: error("Refresh the backup list")
                            val result = driveManager.restore(token, selected)
                            if (result.conflicts > 0) {
                                backupContext.getString(R.string.settings_backup_conflicts, result.conflicts)
                            } else {
                                backupContext.getString(R.string.settings_backup_restore_done, result.restored, result.identical)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Network exceptions can contain the upload session URL; do not display it.
                val detail = e.message?.takeIf { it.matches(Regex("Google Drive HTTP [0-9]{3}")) }
                    ?: e.javaClass.simpleName
                _driveMessage.value = backupContext.getString(R.string.settings_backup_error, detail)
            } finally {
                AutomaticBackupManager.end()
            }
        }
    }

    override fun onCleared() {
        if (pendingDriveAction != null) {
            pendingDriveAction = null
            AutomaticBackupManager.end()
        }
        super.onCleared()
    }

    fun changeLocalStorageFolder() {
        settingsInteractor.changeLocalStorageFolder()
    }
}
