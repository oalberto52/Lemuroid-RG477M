package com.swordfish.lemuroid.app.mobile.feature.settings.general

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavController
import com.swordfish.lemuroid.R
import com.swordfish.lemuroid.app.mobile.shared.compose.ui.LemuroidScaffold
import com.swordfish.lemuroid.app.shared.library.LibraryIndexScheduler
import com.swordfish.lemuroid.app.shared.library.PendingOperationsMonitor
import com.swordfish.lemuroid.app.shared.settings.StorageFrameworkPickerLauncher
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsGroup
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsMenuLink
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsPage
import com.swordfish.lemuroid.lib.storage.local.RomDirectories
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun RomDirectoriesScreen(navController: NavController) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val entries by remember(appContext) { RomDirectories.observe(appContext) }
        .collectAsState(initial = RomDirectories.read(appContext))
    val monitor = remember(appContext) { PendingOperationsMonitor(appContext) }
    val scanning by remember(monitor) { monitor.isDirectoryScanInProgress() }.collectAsState(true)
    val busy by remember(monitor) { monitor.anyLibraryOperationInProgress() }.collectAsState(true)
    val scope = rememberCoroutineScope()
    var discovering by remember { mutableStateOf(false) }
    var discoveryMessage by remember { mutableStateOf<String?>(null) }
    var showHidden by remember { mutableStateOf(false) }
    val hiddenCount = entries.count { !it.isVisible }
    val available = !busy && !scanning && !discovering
    val orderedEntries = remember(entries, showHidden) {
        entries.filterNot { it.isShortcut }.sortedBy { it.documentId.length }.flatMap { root ->
            listOf(root) + entries.filter {
                it.isShortcut && it.owner == root.uri && (showHidden || it.isVisible)
            }.sortedBy { it.documentId.lowercase() }
        }
    }
    var removal by remember { mutableStateOf<RomDirectories.Entry?>(null) }

    LemuroidScaffold(
        modifier = Modifier,
        navController = navController,
        title = { Text(stringResource(R.string.settings_rom_directories_title)) },
        actions = {},
        content = { padding ->
            LemuroidSettingsPage(modifier = Modifier.padding(padding)) {
                LemuroidSettingsGroup(title = { Text(stringResource(R.string.roms)) }) {
                    LemuroidSettingsMenuLink(
                        title = { Text(stringResource(R.string.settings_rom_directories_add)) },
                        subtitle = { Text(stringResource(R.string.settings_rom_directories_add_desc)) },
                        onClick = { StorageFrameworkPickerLauncher.pickFolder(context) },
                        enabled = available,
                    )
                    LemuroidSettingsMenuLink(
                        title = { Text(stringResource(R.string.settings_rom_directories_discover)) },
                        subtitle = {
                            Text(if (discovering) {
                                stringResource(R.string.settings_rom_directories_discover_busy)
                            } else {
                                discoveryMessage ?: stringResource(R.string.settings_rom_directories_discover_filtered_desc)
                            })
                        },
                        enabled = available && entries.any { !it.isShortcut },
                        onClick = {
                            if (!discovering) {
                                discovering = true
                                discoveryMessage = null
                                scope.launch {
                                    try {
                                        val result = withContext(Dispatchers.IO) {
                                            RomDirectories.discoverSubdirectories(appContext)
                                        }
                                        discoveryMessage = appContext.getString(
                                            R.string.settings_rom_directories_discover_filtered_result,
                                            result.added, result.existing, result.skippedEmpty,
                                            result.unavailableRoots + result.unavailableFolders,
                                        )
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        timber.log.Timber.e(e, "ROM directory discovery failed")
                                        discoveryMessage = appContext.getString(R.string.settings_rom_directories_discover_error)
                                    } finally {
                                        discovering = false
                                    }
                                }
                            }
                        },
                    )
                    if (hiddenCount > 0) {
                        LemuroidSettingsMenuLink(
                            title = { Text(stringResource(
                                if (showHidden) R.string.settings_rom_directories_hide_empty
                                else R.string.settings_rom_directories_show_empty,
                            )) },
                            subtitle = { Text(stringResource(R.string.settings_rom_directories_hidden_count, hiddenCount)) },
                            onClick = { showHidden = !showHidden },
                        )
                    }
                    if (scanning) {
                        LemuroidSettingsMenuLink(
                            title = { Text(stringResource(R.string.stop)) },
                            onClick = { LibraryIndexScheduler.cancelLibrarySync(appContext) },
                        )
                    } else {
                        LemuroidSettingsMenuLink(
                            title = { Text(stringResource(R.string.settings_rom_directories_scan_all)) },
                            onClick = { LibraryIndexScheduler.scheduleLibrarySync(appContext) },
                            enabled = available,
                        )
                    }
                }
                orderedEntries.forEach { entry ->
                    val granted = RomDirectories.hasReadPermission(appContext, entry.owner)
                    LemuroidSettingsGroup(title = { Text(entry.documentId) }) {
                        LemuroidSettingsMenuLink(
                            title = { Text(stringResource(R.string.settings_rom_directories_scan)) },
                            subtitle = {
                                Text(stringResource(
                                    if (!granted) R.string.settings_rom_directories_no_permission
                                    else if (entry.isShortcut) R.string.settings_rom_directories_shortcut
                                    else R.string.settings_rom_directories_root,
                                ))
                            },
                            enabled = available && granted,
                            onClick = { LibraryIndexScheduler.scheduleLibrarySync(appContext, entry.uri) },
                        )
                        val protectedRoot = !entry.isShortcut &&
                            entries.any { !it.isShortcut && it.isAncestorOf(entry) }
                        LemuroidSettingsMenuLink(
                            title = { Text(stringResource(R.string.settings_rom_directories_remove)) },
                            subtitle = {
                                if (protectedRoot) Text(stringResource(R.string.settings_rom_directories_child_protected))
                            },
                            enabled = available && !protectedRoot,
                            onClick = { removal = entry },
                        )
                    }
                }
            }
        },
    )

    removal?.let { entry ->
        AlertDialog(
            onDismissRequest = { removal = null },
            title = { Text(stringResource(R.string.settings_rom_directories_remove)) },
            text = { Text(stringResource(
                if (entry.isShortcut) R.string.settings_rom_directories_remove_shortcut
                else R.string.settings_rom_directories_remove_root,
                entry.documentId,
            )) },
            confirmButton = {
                TextButton(
                    enabled = available,
                    onClick = {
                        removal = null
                        LibraryIndexScheduler.scheduleDirectoryRemoval(appContext, entry.uri)
                    },
                ) { Text(stringResource(R.string.settings_rom_directories_remove)) }
            },
            dismissButton = {
                TextButton(onClick = { removal = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}
