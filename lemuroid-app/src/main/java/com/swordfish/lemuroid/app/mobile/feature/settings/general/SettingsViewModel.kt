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
) : ViewModel() {
    class Factory(
        private val context: Context,
        private val settingsInteractor: SettingsInteractor,
        private val saveSyncManager: SaveSyncManager,
        private val sharedPreferences: FlowSharedPreferences,
    ) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            SettingsViewModel(
                context,
                settingsInteractor,
                saveSyncManager,
                sharedPreferences,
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

    fun changeLocalStorageFolder() {
        settingsInteractor.changeLocalStorageFolder()
    }
}
