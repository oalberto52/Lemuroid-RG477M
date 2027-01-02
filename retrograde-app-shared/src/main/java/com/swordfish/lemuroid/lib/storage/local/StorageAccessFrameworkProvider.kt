package com.swordfish.lemuroid.lib.storage.local

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import androidx.leanback.preference.LeanbackPreferenceFragment
import com.swordfish.lemuroid.common.kotlin.extractEntryToFile
import com.swordfish.lemuroid.common.kotlin.isZipped
import com.swordfish.lemuroid.common.kotlin.writeToFile
import com.swordfish.lemuroid.lib.R
import com.swordfish.lemuroid.lib.library.db.entity.DataFile
import com.swordfish.lemuroid.lib.library.db.entity.Game
import com.swordfish.lemuroid.lib.storage.BaseStorageFile
import com.swordfish.lemuroid.lib.storage.RomFiles
import com.swordfish.lemuroid.lib.storage.StorageFile
import com.swordfish.lemuroid.lib.storage.StorageProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import timber.log.Timber
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

class StorageAccessFrameworkProvider(
    private val context: Context,
) : StorageProvider {
    override val id: String = "access_framework"

    override val name: String = context.getString(R.string.local_storage)

    override val uriSchemes = listOf("content")

    override val prefsFragmentClass: Class<LeanbackPreferenceFragment>? = null

    override val enabledByDefault = true

    fun registeredDirectories() = RomDirectories.read(context)

    fun removeDirectory(entry: RomDirectories.Entry) = RomDirectories.remove(context, entry)

    override fun listBaseStorageFiles(): Flow<List<BaseStorageFile>> = flow {
        registeredDirectories().filterNot { it.isShortcut }.forEach { entry ->
            listBaseStorageFiles(entry).collect { emit(it) }
        }
    }

    fun scanScopes(entry: RomDirectories.Entry): List<RomDirectories.Entry> =
        listOf(entry) + registeredDirectories().filter {
            !it.isShortcut && it.uri != entry.owner && entry.isAncestorOf(it)
        }

    fun listBaseStorageFiles(entry: RomDirectories.Entry): Flow<List<BaseStorageFile>> = flow {
        check(RomDirectories.hasReadPermission(context, entry.owner)) { "ROM folder permission missing: ${entry.documentId}" }
        val separatelyOwned = scanScopes(entry).drop(1).map { it.documentId }.toSet()
        traverseDirectoryEntries(Uri.parse(entry.owner), entry.documentId, separatelyOwned).collect { emit(it) }
    }

    fun listBaseStorageFilesForGame(game: Game): Flow<List<BaseStorageFile>> {
        val root = registeredDirectories().firstOrNull { !it.isShortcut && it.matchesFile(game.fileUri) }
            ?: error("Game folder is not registered")
        return listBaseStorageFiles(root)
    }

    override fun getStorageFile(baseStorageFile: BaseStorageFile): StorageFile? =
        DocumentFileParser.parseDocumentFile(context, baseStorageFile)

    private fun traverseDirectoryEntries(
        rootUri: Uri,
        rootDocumentId: String,
        separatelyOwned: Set<String>,
    ): Flow<List<BaseStorageFile>> =
        flow {
            val directoryDocumentIds = ArrayDeque<String>()
            val visited = mutableSetOf<String>()
            directoryDocumentIds.add(rootDocumentId)

            while (directoryDocumentIds.isNotEmpty()) {
                val currentDirectoryDocumentId = directoryDocumentIds.removeFirst()
                if (!visited.add(currentDirectoryDocumentId)) continue
                // Do not index a previously registered child via the new
                // ancestor grant: that would change its game identity.
                if (currentDirectoryDocumentId in separatelyOwned) continue

                // Listing errors must reach the indexer. An unavailable SD card
                // must never be interpreted as an empty directory.
                val (files, directories) = listBaseStorageFiles(rootUri, currentDirectoryDocumentId)
                emit(files)
                directoryDocumentIds.addAll(directories)
            }
        }

    private fun listBaseStorageFiles(
        treeUri: Uri,
        rootDocumentId: String,
    ): Pair<List<BaseStorageFile>, List<String>> {
        val directoryUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocumentId)
        val directoryCursor = checkNotNull(context.contentResolver.query(
            directoryUri, arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null,
        )) { "ROM directory unavailable: $directoryUri" }
        directoryCursor.use {
            check(it.moveToFirst() && it.getString(0) == DocumentsContract.Document.MIME_TYPE_DIR) {
                "ROM directory is not available: $directoryUri"
            }
        }
        val resultFiles = mutableListOf<BaseStorageFile>()
        val resultDirectories = mutableListOf<String>()

        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocumentId)

        Timber.d("Querying files in directory: $childrenUri")

        val projection =
            arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
        val cursor = checkNotNull(context.contentResolver.query(childrenUri, projection, null, null, null)) {
            "Unable to list ROM directory: $childrenUri"
        }
        cursor.use {
            check(!it.extras.getBoolean(DocumentsContract.EXTRA_LOADING, false)) { "ROM directory is still loading" }
            check(it.extras.getString(DocumentsContract.EXTRA_ERROR) == null) { "ROM directory returned an error" }
            while (it.moveToNext()) {
                val documentId = it.getString(0)
                val documentName = it.getString(1)
                val documentSize = it.getLong(2)
                val mimeType = it.getString(3)

                if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                    resultDirectories.add(documentId)
                } else {
                    val documentUri =
                        DocumentsContract.buildDocumentUriUsingTree(
                            treeUri,
                            documentId,
                        )
                    resultFiles.add(
                        BaseStorageFile(
                            name = documentName,
                            size = documentSize,
                            uri = documentUri,
                            path = documentUri.path,
                        ),
                    )
                }
            }
        }

        return resultFiles to resultDirectories
    }

    override fun getGameRomFiles(
        game: Game,
        dataFiles: List<DataFile>,
        allowVirtualFiles: Boolean,
    ): RomFiles {
        val originalDocumentUri = Uri.parse(game.fileUri)
        val originalDocument = DocumentFile.fromSingleUri(context, originalDocumentUri)!!

        val isZipped = originalDocument.isZipped() && originalDocument.name != game.fileName

        return when {
            isZipped && dataFiles.isEmpty() -> getGameRomFilesZipped(game, originalDocument)
            allowVirtualFiles -> getGameRomFilesVirtual(game, dataFiles)
            else -> getGameRomFilesStandard(game, dataFiles, originalDocument)
        }
    }

    private fun getGameRomFilesStandard(
        game: Game,
        dataFiles: List<DataFile>,
        originalDocument: DocumentFile,
    ): RomFiles {
        val gameEntry = getGameRomStandard(game, originalDocument)
        val dataEntries = dataFiles.map { getDataFileStandard(game, it) }
        return RomFiles.Standard(listOf(gameEntry) + dataEntries)
    }

    private fun getGameRomFilesZipped(
        game: Game,
        originalDocument: DocumentFile,
    ): RomFiles {
        val cacheFile = GameCacheUtils.getCacheFileForGame(SAF_CACHE_SUBFOLDER, context, game)
        if (cacheFile.exists()) {
            return RomFiles.Standard(listOf(cacheFile))
        }

        val stream =
            ZipInputStream(
                context.contentResolver.openInputStream(originalDocument.uri),
            )
        stream.extractEntryToFile(game.fileName, cacheFile)
        return RomFiles.Standard(listOf(cacheFile))
    }

    private fun getGameRomFilesVirtual(
        game: Game,
        dataFiles: List<DataFile>,
    ): RomFiles {
        val gameEntry = getGameRomVirtual(game)
        val dataEntries = dataFiles.map { getDataFileVirtual(it) }
        return RomFiles.Virtual(listOf(gameEntry) + dataEntries)
    }

    private fun getDataFileVirtual(dataFile: DataFile): RomFiles.Virtual.Entry =
        RomFiles.Virtual.Entry(
            "$VIRTUAL_FILE_PATH/${dataFile.fileName}",
            context.contentResolver.openFileDescriptor(Uri.parse(dataFile.fileUri), "r")!!,
        )

    private fun getDataFileStandard(
        game: Game,
        dataFile: DataFile,
    ): File {
        val cacheFile =
            GameCacheUtils.getDataFileForGame(
                SAF_CACHE_SUBFOLDER,
                context,
                game,
                dataFile,
            )

        if (cacheFile.exists()) {
            return cacheFile
        }

        val stream = context.contentResolver.openInputStream(Uri.parse(dataFile.fileUri))!!
        stream.writeToFile(cacheFile)
        return cacheFile
    }

    private fun getGameRomVirtual(game: Game): RomFiles.Virtual.Entry =
        RomFiles.Virtual.Entry(
            "$VIRTUAL_FILE_PATH/${game.fileName}",
            context.contentResolver.openFileDescriptor(Uri.parse(game.fileUri), "r")!!,
        )

    private fun getGameRomStandard(
        game: Game,
        originalDocument: DocumentFile,
    ): File {
        val cacheFile = GameCacheUtils.getCacheFileForGame(SAF_CACHE_SUBFOLDER, context, game)

        if (cacheFile.exists()) {
            return cacheFile
        }

        val stream = context.contentResolver.openInputStream(originalDocument.uri)!!
        stream.writeToFile(cacheFile)
        return cacheFile
    }

    override fun getInputStream(uri: Uri): InputStream? = context.contentResolver.openInputStream(uri)

    companion object {
        const val SAF_CACHE_SUBFOLDER = "storage-framework-games"
        const val VIRTUAL_FILE_PATH = "/virtual/file/path"
    }
}
