/*
 * GameLibrary.kt
 *
 * Copyright (C) 2017 Retrograde Project
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.swordfish.lemuroid.lib.library

import android.net.Uri
import com.swordfish.lemuroid.common.coroutines.batchWithSizeAndTime
import com.swordfish.lemuroid.lib.bios.BiosManager
import com.swordfish.lemuroid.lib.library.covers.CustomCoverManager
import com.swordfish.lemuroid.lib.library.db.RetrogradeDatabase
import com.swordfish.lemuroid.lib.library.db.entity.DataFile
import com.swordfish.lemuroid.lib.library.db.entity.Game
import com.swordfish.lemuroid.lib.library.metadata.GameMetadata
import com.swordfish.lemuroid.lib.library.metadata.GameMetadataProvider
import com.swordfish.lemuroid.lib.storage.BaseStorageFile
import com.swordfish.lemuroid.lib.storage.GroupedStorageFiles
import com.swordfish.lemuroid.lib.storage.RomFiles
import com.swordfish.lemuroid.lib.storage.StorageFile
import com.swordfish.lemuroid.lib.storage.StorageProvider
import com.swordfish.lemuroid.lib.storage.StorageProviderRegistry
import com.swordfish.lemuroid.lib.storage.local.LocalStorageProvider
import com.swordfish.lemuroid.lib.storage.local.StorageAccessFrameworkProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import dagger.Lazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapConcat
import kotlinx.coroutines.flow.flatMapMerge
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withContext
import timber.log.Timber

@OptIn(ExperimentalCoroutinesApi::class)
class LemuroidLibrary(
    private val retrogradedb: RetrogradeDatabase,
    private val storageProviderRegistry: Lazy<StorageProviderRegistry>,
    private val gameMetadataProvider: Lazy<GameMetadataProvider>,
    private val biosManager: BiosManager,
    private val customCoverManager: CustomCoverManager,
) {
    data class IndexProgress(
        val filesProcessed: Int,
        val gamesFound: Int,
    )

    fun indexLibrary(directoryUri: String? = null, removeDirectory: Boolean = false): Flow<IndexProgress> =
        flow {
            val registry = storageProviderRegistry.get()
            val saf = registry.providers.filterIsInstance<StorageAccessFrameworkProvider>().firstOrNull()
            if (removeDirectory) {
                val provider = checkNotNull(saf)
                val entry = provider.registeredDirectories().firstOrNull { it.uri == directoryUri }
                    ?: return@flow
                currentCoroutineContext().ensureActive()
                if (!entry.isShortcut) {
                    check(provider.registeredDirectories().none { !it.isShortcut && it.isAncestorOf(entry) }) {
                        "Remove the ancestor first to preserve directory identity"
                    }
                    // Explicitly confirmed removal: remove library records only,
                    // never ROMs, BIOS, or save files.
                    cleanUpScope(Long.MAX_VALUE, entry::matchesFile)
                }
                provider.removeDirectory(entry)
                emit(IndexProgress(0, 0))
                return@flow
            }

            val startedAtMs = System.currentTimeMillis()
            val metadata = gameMetadataProvider.get()
            var filesProcessed = 0
            var gamesFound = 0
            var firstFailure: Exception? = null

            suspend fun scan(
                provider: StorageProvider,
                files: Flow<List<BaseStorageFile>>,
                belongsToScope: ((String) -> Boolean)?,
            ) {
                try {
                    indexSingleProvider(provider, files, startedAtMs, metadata).collect { batch ->
                        filesProcessed += batch.filesProcessed
                        gamesFound += batch.gamesFound
                        emit(IndexProgress(filesProcessed, gamesFound))
                    }
                    currentCoroutineContext().ensureActive()
                    // Only a fully enumerated scope may prune stale records.
                    belongsToScope?.let { cleanUpScope(startedAtMs, it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "ROM directory scan failed; retaining its existing records")
                    if (firstFailure == null) firstFailure = e
                }
            }

            if (directoryUri != null) {
                val provider = checkNotNull(saf)
                val entry = provider.registeredDirectories().firstOrNull { it.uri == directoryUri }
                    ?: return@flow // A queued scan of a removed directory.
                provider.scanScopes(entry).forEach { scope ->
                    scan(provider, provider.listBaseStorageFiles(scope), scope::matchesFile)
                }
            } else {
                registry.enabledProviders.forEach { provider ->
                    when (provider) {
                        is StorageAccessFrameworkProvider -> {
                            provider.registeredDirectories().filterNot { it.isShortcut }.forEach { entry ->
                                scan(provider, provider.listBaseStorageFiles(entry), entry::matchesFile)
                            }
                        }
                        is LocalStorageProvider -> {
                            val root = provider.scanRoot().absolutePath.trimEnd(File.separatorChar)
                            scan(provider, provider.listBaseStorageFiles()) { uriString ->
                                val uri = Uri.parse(uriString)
                                uri.scheme == "file" &&
                                    uri.path?.let { it == root || it.startsWith(root + File.separator) } == true
                            }
                        }
                        else -> scan(provider, provider.listBaseStorageFiles(), null)
                    }
                }
            }

            // BIOS are installed assets, not scoped ROM records. Never prune
            // them as a side effect of a directory scan.
            firstFailure?.let { throw it }
            Timber.i("Library indexing completed in: ${System.currentTimeMillis() - startedAtMs} ms")
        }

    @OptIn(FlowPreview::class)
    private fun indexSingleProvider(
        provider: StorageProvider,
        filesFlow: Flow<List<BaseStorageFile>>,
        startedAtMs: Long,
        gameMetadata: GameMetadataProvider,
    ): Flow<IndexProgress> =
        filesFlow
            .flatMapConcat { files ->
                val (biosFiles, gameFiles) = files.partition { file ->
                    file.path
                        ?.substringBeforeLast('/')
                        ?.split('/', ':')
                        ?.any { it.equals("bios", ignoreCase = true) } == true
                }

                biosFiles.forEach { file ->
                    runCatching {
                        provider.getInputStream(file.uri)?.let { stream ->
                            biosManager.importDedicatedBios(
                                file.name,
                                stream,
                                startedAtMs,
                            )
                        }
                    }.onFailure {
                        Timber.e(it, "Failed to import BIOS: ${file.name}")
                    }
                }

                StorageFilesMerger.mergeDataFiles(provider, gameFiles).asFlow()
            }
            .batchWithSizeAndTime(MAX_BUFFER_SIZE, MAX_TIME)
            .flatMapMerge { processBatch(it, provider, startedAtMs, gameMetadata) }

    private fun processBatch(
        batch: List<GroupedStorageFiles>,
        provider: StorageProvider,
        startedAtMs: Long,
        gameMetadata: GameMetadataProvider,
    ) = flow {
        val entries = batch.map { fetchEntriesFromDatabase(it) }
        val existingEntries =
            entries.filterIsInstance<ScanEntry.GameFile>().map { entry ->
                // Recheck PS1 ISO entries without deleting their existing database row.
                if (entry.game.systemId == SystemID.PSX.dbname &&
                    entry.file.primaryFile.extension.equals("iso", ignoreCase = true)
                ) {
                    val refreshed = try {
                        buildEntryFromMetadata(
                            entry.file, provider, gameMetadata, startedAtMs,
                        ) as? ScanEntry.GameFile
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.w(e, "Could not recheck ISO: ${entry.game.fileName}")
                        null
                    }
                    if (refreshed?.game?.systemId == SystemID.PS2.dbname) {
                        Timber.i("Reclassified PS1 to PS2: ${entry.game.fileName}")
                        entry.copy(game = entry.game.copy(systemId = SystemID.PS2.dbname))
                    } else {
                        entry
                    }
                } else {
                    entry
                }
            }
        handleExistingEntries(existingEntries, startedAtMs)

        val newEntries =
            entries
                .filterIsInstance<ScanEntry.File>()
                .map { buildEntryFromMetadata(it.file, provider, gameMetadata, startedAtMs) }
        handleNewEntries(newEntries, startedAtMs, provider)
        emit(
            IndexProgress(
                batch.sumOf { it.allFiles().size },
                existingEntries.size + newEntries.filterIsInstance<ScanEntry.GameFile>().size,
            ),
        )
    }

    private fun fetchEntriesFromDatabase(storageFile: GroupedStorageFiles): ScanEntry {
        Timber.d("Retrieving scan entry for uri: ${storageFile.primaryFile}")
        val game = retrogradedb.gameDao().selectByFileUri(storageFile.primaryFile.uri.toString())
        return buildScanEntry(storageFile, game)
    }

    private fun buildScanEntry(
        storageFile: GroupedStorageFiles,
        game: Game?,
    ): ScanEntry =
        if (game != null) {
            ScanEntry.GameFile(storageFile, game)
        } else {
            ScanEntry.File(storageFile)
        }

    private fun handleExistingEntries(
        entries: List<ScanEntry.GameFile>,
        startedAtMs: Long,
    ) {
        updateGames(entries, startedAtMs)
        updateDataFiles(entries, startedAtMs)
    }

    private fun updateGames(
        entries: List<ScanEntry.GameFile>,
        startedAtMs: Long,
    ) {
        val updatedGames =
            entries
                .map { it.game.copy(lastIndexedAt = startedAtMs) }

        updatedGames
            .forEach { Timber.d("Updating game: $it") }

        retrogradedb.gameDao().update(updatedGames)
    }

    private fun updateDataFiles(
        entries: List<ScanEntry.GameFile>,
        startedAtMs: Long,
    ) {
        val dataFiles =
            entries.flatMap { (storageFile, game) ->
                storageFile.dataFiles.map { convertIntoDataFile(game.id, it, startedAtMs) }
            }

        dataFiles
            .forEach { Timber.d("Updating data file: $it") }

        retrogradedb.dataFileDao().insert(dataFiles)
    }

    private fun convertIntoDataFile(
        gameId: Int,
        baseStorageFile: BaseStorageFile,
        startedAtMs: Long,
    ): DataFile =
        DataFile(
            gameId = gameId,
            fileUri = baseStorageFile.uri.toString(),
            fileName = baseStorageFile.name,
            lastIndexedAt = startedAtMs,
            path = baseStorageFile.path,
        )

    private fun handleNewEntries(
        entries: List<ScanEntry>,
        startedAtMs: Long,
        provider: StorageProvider,
    ) {
        val gameFiles =
            entries
                .filterIsInstance<ScanEntry.GameFile>()

        val unknownFiles =
            entries
                .filterIsInstance<ScanEntry.File>()
                .flatMap { it.file.allFiles() }

        handleNewGames(gameFiles, startedAtMs)
        handleUnknownFiles(provider, unknownFiles, startedAtMs)
    }

    private fun handleNewGames(
        pairs: List<ScanEntry.GameFile>,
        startedAtMs: Long,
    ) {
        val games =
            pairs
                .map { it.game }

        games.forEach { Timber.d("Insert: $it") }

        val gameIds = retrogradedb.gameDao().insert(games)
        val dataFiles =
            pairs
                .map { it.file.dataFiles }
                .zip(gameIds)
                .flatMap { (files, gameId) ->
                    files.map {
                        convertIntoDataFile(gameId.toInt(), it, startedAtMs)
                    }
                }

        retrogradedb.dataFileDao().insert(dataFiles)
    }

    private fun handleUnknownFiles(
        provider: StorageProvider,
        files: List<BaseStorageFile>,
        startedAtMs: Long,
    ) {
        files.forEach { baseStorageFile ->
            val storageFile = safeStorageFile(provider, baseStorageFile)
            val inputStream = storageFile?.uri?.let { provider.getInputStream(it) }

            if (storageFile != null && inputStream != null) {
                biosManager.tryAddBiosAfter(storageFile, inputStream, startedAtMs)
            }
        }
    }

    private suspend fun buildEntryFromMetadata(
        groupedStorageFile: GroupedStorageFiles,
        provider: StorageProvider,
        metadataProvider: GameMetadataProvider,
        startedAtMs: Long,
    ): ScanEntry {
        val game =
            sortedFilesForScanning(groupedStorageFile)
                .asFlow()
                .mapNotNull { safeStorageFile(provider, it) }
                .mapNotNull { storageFile ->
                    val metadata = metadataProvider.retrieveMetadata(storageFile)
                    convertGameMetadataToGame(groupedStorageFile, storageFile, metadata, startedAtMs)
                }.firstOrNull()

        return buildScanEntry(groupedStorageFile, game)
    }

    private fun safeStorageFile(
        provider: StorageProvider,
        baseStorageFile: BaseStorageFile,
    ): StorageFile? =
        runCatching { provider.getStorageFile(baseStorageFile) }
            .getOrNull()

    private fun cleanUpScope(startedAtMs: Long, belongsToScope: (String) -> Boolean) {
        val games = retrogradedb.gameDao().selectByLastIndexedAtLessThan(startedAtMs)
            .filter { belongsToScope(it.fileUri) }
        val dataFiles = retrogradedb.dataFileDao().selectByLastIndexedAtLessThan(startedAtMs)
            .filter { belongsToScope(it.fileUri) }

        retrogradedb.runInTransaction {
            retrogradedb.dataFileDao().delete(dataFiles)
            retrogradedb.gameDao().delete(games)
        }
        // Do not delete a cover until its database row was successfully removed.
        runCatching { customCoverManager.deleteCoversForGames(games) }
            .onFailure { Timber.w(it, "Could not clean unused custom covers") }
    }

    private fun sortedFilesForScanning(groupedStorageFile: GroupedStorageFiles): List<BaseStorageFile> =
        groupedStorageFile.dataFiles.sortedBy {
            it.name
        } + listOf(groupedStorageFile.primaryFile)

    private fun convertGameMetadataToGame(
        groupedStorageFile: GroupedStorageFiles,
        storageFile: StorageFile,
        gameMetadata: GameMetadata?,
        lastIndexedAt: Long,
    ): Game? {
        if (gameMetadata == null) {
            return null
        }

        val gameSystem = GameSystem.findById(gameMetadata.system!!)
        // If the databased matched a data file (as with bin/cue) we force link the primary filename
        val fileName =
            if (groupedStorageFile.dataFiles.isNotEmpty()) {
                groupedStorageFile.primaryFile.name
            } else {
                storageFile.name
            }

        return Game(
            fileName = fileName,
            fileUri = groupedStorageFile.primaryFile.uri.toString(),
            title = gameMetadata.name ?: groupedStorageFile.primaryFile.name,
            systemId = gameSystem.id.dbname,
            developer = gameMetadata.developer,
            coverFrontUrl = gameMetadata.thumbnail,
            lastIndexedAt = lastIndexedAt,
        )
    }

    suspend fun updateGamePresentation(
        original: Game,
        draft: Game,
        pickedImage: Uri?,
    ) = withContext(Dispatchers.IO) {
        val cover = pickedImage?.let { customCoverManager.importCover(original.id, it) } ?: draft.coverFrontUrl
        try {
            retrogradedb.gameDao().updatePresentation(
                gameId = original.id,
                title = draft.title.trim(),
                developer = draft.developer?.trim()?.takeIf { it.isNotEmpty() },
                coverUrl = cover,
            )
        } catch (exception: Exception) {
            if (pickedImage != null) customCoverManager.deleteCoverUri(cover)
            throw exception
        }
        if (original.coverFrontUrl != cover) customCoverManager.deleteCoverUri(original.coverFrontUrl)
    }

    suspend fun resolveDefaultGame(game: Game): Game =
        withContext(Dispatchers.IO) {
            val provider = storageProviderRegistry.get().getProvider(game)
            val files = if (provider is StorageAccessFrameworkProvider) {
                provider.listBaseStorageFilesForGame(game)
            } else {
                provider.listBaseStorageFiles()
            }
            val groupedFile =
                files
                    .mapNotNull { files ->
                        StorageFilesMerger
                            .mergeDataFiles(provider, files)
                            .firstOrNull { it.primaryFile.uri.toString() == game.fileUri }
                    }.firstOrNull() ?: error("Game file is no longer available")
            val entry = buildEntryFromMetadata(groupedFile, provider, gameMetadataProvider.get(), game.lastIndexedAt)
            (entry as? ScanEntry.GameFile)?.game ?: error("Could not identify game")
        }

    fun getGameFiles(
        game: Game,
        dataFiles: List<DataFile>,
        allowVirtualFiles: Boolean,
    ): RomFiles {
        val provider = storageProviderRegistry.get()
        return provider.getProvider(game).getGameRomFiles(game, dataFiles, allowVirtualFiles)
    }

    private sealed class ScanEntry {
        data class GameFile(
            val file: GroupedStorageFiles,
            val game: Game,
        ) : ScanEntry()

        data class File(
            val file: GroupedStorageFiles,
        ) : ScanEntry()
    }

    companion object {
        // We batch database updates to avoid unnecessary UI updates.
        const val MAX_BUFFER_SIZE = 200
        const val MAX_TIME = 5000
    }
}
