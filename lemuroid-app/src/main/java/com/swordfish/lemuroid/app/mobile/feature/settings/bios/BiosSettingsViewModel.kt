package com.swordfish.lemuroid.app.mobile.feature.settings.bios

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.swordfish.lemuroid.R
import com.swordfish.lemuroid.lib.bios.BiosManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

class BiosSettingsViewModel(
    private val biosManager: BiosManager,
) : ViewModel() {
    class Factory
        @Inject
        constructor(
            private val biosManager: BiosManager,
        ) : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                BiosSettingsViewModel(biosManager) as T
        }

    private val _uiState =
        MutableStateFlow(BiosManager.BiosInfo(emptyList(), emptyList()))

    val uiState = _uiState.asStateFlow()

    private val _importing = MutableStateFlow(false)
    val importing = _importing.asStateFlow()

    private val _importResult = MutableStateFlow<String?>(null)
    val importResult = _importResult.asStateFlow()

    init {
        viewModelScope.launch {
            _uiState.value = biosManager.getBiosInfoAsync()
        }
    }

    fun importBiosFolder(context: Context, uri: Uri) {
        if (_importing.value) return

        val appContext = context.applicationContext
        _importing.value = true
        _importResult.value = null

        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val folder = DocumentFile.fromTreeUri(appContext, uri)
                        ?: error(appContext.getString(R.string.settings_bios_folder_error))

                    var imported = 0
                    var skipped = 0

                    folder.listFiles()
                        .filter { it.isFile }
                        .forEach { file ->
                            val success = runCatching {
                                appContext.contentResolver
                                    .openInputStream(file.uri)
                                    ?.let { stream ->
                                        biosManager.importDedicatedBios(
                                            file.name ?: "BIOS",
                                            stream,
                                            System.currentTimeMillis(),
                                        )
                                    } ?: false
                            }.getOrDefault(false)

                            if (success) imported++ else skipped++
                        }

                    appContext.getString(R.string.settings_bios_import_result, imported, skipped)
                }

                _uiState.value = biosManager.getBiosInfoAsync()
                _importResult.value = result
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _importResult.value = appContext.getString(R.string.settings_bios_import_error, e.localizedMessage.orEmpty())
            } finally {
                _importing.value = false
            }
        }
    }
}
