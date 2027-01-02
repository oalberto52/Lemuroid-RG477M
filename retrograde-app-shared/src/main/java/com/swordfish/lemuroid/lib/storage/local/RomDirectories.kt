package com.swordfish.lemuroid.lib.storage.local

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import com.swordfish.lemuroid.lib.R
import com.swordfish.lemuroid.lib.library.GameSystem
import com.swordfish.lemuroid.lib.preferences.SharedPreferencesHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import org.json.JSONArray
import org.json.JSONObject

/** Registered SAF roots and optional shortcuts within a root. The owning tree is
 * kept stable because game URIs are also used as per-game profile keys. */
object RomDirectories {
    private const val KEY = "community_rom_directories_v1"
    private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"

    data class Entry(
        val uri: String,
        val owner: String,
        // Null preserves compatibility with the previous preference format.
        val manual: Boolean? = null,
        val hasRomFiles: Boolean? = null,
    ) {
        val isShortcut: Boolean get() = uri != owner
        val isVisible: Boolean get() = !isShortcut || manual == true || hasRomFiles != false
        val documentId: String get() = DocumentsContract.getTreeDocumentId(Uri.parse(uri))

        fun isAncestorOf(other: Entry): Boolean =
            Uri.parse(uri).authority == EXTERNAL_STORAGE &&
                Uri.parse(other.uri).authority == EXTERNAL_STORAGE &&
                documentId != other.documentId && within(documentId, other.documentId)

        fun matchesFile(fileUri: String): Boolean = runCatching {
            val file = Uri.parse(fileUri)
            val tree = Uri.parse(owner)
            file.scheme == "content" &&
                file.authority == tree.authority &&
                DocumentsContract.getTreeDocumentId(file) == DocumentsContract.getTreeDocumentId(tree) &&
                (!isShortcut || within(documentId, DocumentsContract.getDocumentId(file)))
        }.getOrDefault(false)
    }

    private fun prefs(context: Context) = SharedPreferencesHelper.getLegacySharedPreferences(context)
    private fun oldKey(context: Context) = context.getString(R.string.pref_key_extenral_folder)

    fun read(context: Context): List<Entry> {
        val prefs = prefs(context)
        val json = prefs.getString(KEY, null)
        if (json == null) {
            return prefs.getString(oldKey(context), null)
                ?.takeIf { it.isNotBlank() }
                ?.let { listOf(Entry(it, it)) }.orEmpty()
        }
        val array = JSONArray(json)
        return (0 until array.length()).map {
            val o = array.getJSONObject(it)
            Entry(
                o.getString("uri"),
                o.getString("owner"),
                manual = if (o.has("manual") && !o.isNull("manual")) o.getBoolean("manual") else null,
                hasRomFiles = if (o.has("hasRomFiles") && !o.isNull("hasRomFiles")) o.getBoolean("hasRomFiles") else null,
            )
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observe(context: Context): Flow<List<Entry>> = callbackFlow {
        val prefs = prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY || key == oldKey(context)) trySend(read(context))
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(read(context))
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    private fun save(context: Context, entries: List<Entry>) {
        val array = JSONArray()
        entries.forEach {
            val item = JSONObject().put("uri", it.uri).put("owner", it.owner)
            it.manual?.let { value -> item.put("manual", value) }
            it.hasRomFiles?.let { value -> item.put("hasRomFiles", value) }
            array.put(item)
        }
        val editor = prefs(context).edit().putString(KEY, array.toString())
        val first = entries.firstOrNull { !it.isShortcut }
        if (first == null) editor.remove(oldKey(context)) else editor.putString(oldKey(context), first.uri)
        check(editor.commit()) { "Could not save ROM directories" }
    }

    private fun within(parent: String, child: String): Boolean =
        parent == child || child.startsWith(if (parent.endsWith(":")) parent else parent.trimEnd('/') + "/")

    fun hasReadPermission(context: Context, uri: String): Boolean =
        context.contentResolver.persistedUriPermissions.any { it.uri == Uri.parse(uri) && it.isReadPermission }

    enum class AddResult { ADDED, ADDED_PARENT, ALREADY_PRESENT, PARENT_CONFLICT, UNSUPPORTED, PERMISSION_ERROR }

    @Synchronized
    fun add(context: Context, uri: Uri): Pair<AddResult, Entry?> {
        if (uri.scheme != "content" || !DocumentsContract.isTreeUri(uri)) {
            return AddResult.UNSUPPORTED to null
        }
        val entries = read(context)
        val existing = entries.firstOrNull { it.uri == uri.toString() }
        if (existing != null) {
            if (!existing.isShortcut) {
                if (!grant(context, uri)) return AddResult.PERMISSION_ERROR to null
            } else if (!hasReadPermission(context, existing.owner)) {
                return AddResult.PERMISSION_ERROR to null
            }
            val selected = existing.copy(manual = true)
            if (selected != existing) save(context, entries.map { if (it.uri == existing.uri) selected else it })
            return AddResult.ALREADY_PRESENT to selected
        }
        val id = DocumentsContract.getTreeDocumentId(uri)
        // Discovery constructs standard tree URIs; also compare document identity
        // when a picker returns a differently encoded URI for the same shortcut.
        val sameShortcut = entries.firstOrNull {
            it.isShortcut && Uri.parse(it.uri).authority == uri.authority && it.documentId == id
        }
        if (sameShortcut != null) {
            if (!hasReadPermission(context, sameShortcut.owner)) return AddResult.PERMISSION_ERROR to null
            val selected = sameShortcut.copy(manual = true)
            if (selected != sameShortcut) save(context, entries.map { if (it.uri == sameShortcut.uri) selected else it })
            return AddResult.ALREADY_PRESENT to selected
        }
        val sameProvider = entries.filter { !it.isShortcut && Uri.parse(it.uri).authority == uri.authority }
        // Android ExternalStorageProvider uses volume:path document IDs. Other
        // providers can have opaque IDs, so overlapping grants cannot be inferred.
        if (uri.authority != EXTERNAL_STORAGE && sameProvider.isNotEmpty()) {
            return AddResult.UNSUPPORTED to null
        }
        val sameDocument = sameProvider.firstOrNull { it.documentId == id }
        if (sameDocument != null) {
            if (!hasReadPermission(context, sameDocument.owner)) return AddResult.PERMISSION_ERROR to null
            return AddResult.ALREADY_PRESENT to sameDocument
        }
        val owner = sameProvider.filter { within(it.documentId, id) }.maxByOrNull { it.documentId.length }
        if (owner != null) {
            if (!hasReadPermission(context, owner.owner)) return AddResult.PERMISSION_ERROR to null
            val entry = Entry(uri.toString(), owner.owner, manual = true)
            save(context, entries + entry)
            return AddResult.ADDED to entry
        }
        // Keep every existing root as an independent owner. An ancestor is
        // registered as a new root, but its traversal skips the existing roots.
        // Do not automatically scan the ancestor when it is selected.
        val entry = Entry(uri.toString(), uri.toString(), manual = true)
        val containsExistingRoots = sameProvider.any { entry.isAncestorOf(it) }
        if (!grant(context, uri)) return AddResult.PERMISSION_ERROR to null
        save(context, entries + entry)
        return (if (containsExistingRoots) AddResult.ADDED_PARENT else AddResult.ADDED) to entry
    }

    data class DiscoveryResult(
        val added: Int,
        val existing: Int,
        val unavailableRoots: Int,
        val skippedEmpty: Int,
        val unavailableFolders: Int,
    )

    private data class Probe(val entry: Entry, val containsRom: Boolean?)

    // Use our actual GameSystem configuration, not a hard-coded core list.
    // ZIP is a candidate container; its contents are not opened by discovery.
    private val candidateExtensions: Set<String> by lazy {
        GameSystem.all().flatMap { it.uniqueExtensions + it.supportedExtensions }
            .map { it.lowercase(java.util.Locale.ROOT) }.toSet() + "zip"
    }

    /**
     * Discover direct child directories, then inspect only file names under
     * each candidate until a possible ROM is found. No checksums, game metadata,
     * ROM contents or indexing jobs are involved.
     */
    suspend fun discoverSubdirectories(context: Context): DiscoveryResult {
        val registered = read(context)
        val registeredRoots = registered.filterNot { it.isShortcut }
        val roots = registeredRoots.filter { root ->
            registeredRoots.none { other -> other.isAncestorOf(root) }
        }
        android.util.Log.i("LemuroidRomFolders", "Discovery: top-level roots=${roots.size}")
        // Recheck previous shortcuts too, including those registered by older
        // versions. Use existing owner URIs before newly discovered candidates.
        val candidates = registered.filter { it.isShortcut }.toMutableList()
        var unavailableRoots = 0

        roots.forEach { root ->
            currentCoroutineContext().ensureActive()
            try {
                candidates.addAll(listImmediateSubdirectories(context, root))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("LemuroidRomFolders", "Could not discover subdirectories of ${root.documentId}", e)
                unavailableRoots++
            }
        }

        val probes = candidates.distinctBy { Uri.parse(it.uri).authority to it.documentId }.map { candidate ->
            currentCoroutineContext().ensureActive()
            val containsRom = try {
                containsPotentialRom(context, candidate)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("LemuroidRomFolders", "Could not inspect ${candidate.documentId}", e)
                null // Inaccessible is not empty. Never hide from a failed query.
            }
            Probe(candidate, containsRom)
        }
        currentCoroutineContext().ensureActive()
        val result = mergeDiscovered(context, probes, unavailableRoots)
        android.util.Log.i("LemuroidRomFolders", "Added=${result.added}, existing=${result.existing}, without ROMs=${result.skippedEmpty}, unreadable=${result.unavailableFolders}")
        return result
    }

    private suspend fun containsPotentialRom(context: Context, entry: Entry): Boolean {
        check(hasReadPermission(context, entry.owner)) { "ROM folder permission missing" }
        val tree = Uri.parse(entry.owner)
        val pending = ArrayDeque<String>()
        val visited = mutableSetOf<String>()
        pending.add(entry.documentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        while (pending.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val id = pending.removeFirst()
            if (!visited.add(id)) continue
            val directoryUri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
            val directoryCursor = checkNotNull(context.contentResolver.query(
                directoryUri, arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null,
            )) { "ROM directory unavailable" }
            directoryCursor.use {
                check(it.moveToFirst() && it.getString(0) == DocumentsContract.Document.MIME_TYPE_DIR) {
                    "ROM directory not available"
                }
            }
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            val cursor = checkNotNull(context.contentResolver.query(children, projection, null, null, null)) {
                "Unable to inspect ROM directory"
            }
            cursor.use {
                check(!it.extras.getBoolean(DocumentsContract.EXTRA_LOADING, false)) { "Folder is still loading" }
                check(it.extras.getString(DocumentsContract.EXTRA_ERROR) == null) { "Folder returned an error" }
                val idColumn = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameColumn = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeColumn = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeColumn = it.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (it.moveToNext()) {
                    val name = it.getString(nameColumn) ?: continue
                    if (name.startsWith(".")) continue
                    if (it.getString(mimeColumn) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (!name.equals("bios", ignoreCase = true)) {
                            it.getString(idColumn)?.let { child -> pending.add(child) }
                        }
                    } else {
                        val extension = name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
                        // Zero-byte placeholders are not usable ROMs. Unknown
                        // sizes are allowed because some providers omit them.
                        val nonEmpty = sizeColumn < 0 || it.isNull(sizeColumn) || it.getLong(sizeColumn) > 0
                        if (nonEmpty && extension in candidateExtensions) return true
                    }
                }
            }
        }
        return false
    }

    private fun listImmediateSubdirectories(context: Context, root: Entry): List<Entry> {
        val tree = Uri.parse(root.owner)
        val authority = tree.authority
        require(authority == EXTERNAL_STORAGE) { "Unsupported document ID format" }
        check(hasReadPermission(context, root.owner)) { "ROM folder permission missing" }
        val rootId = root.documentId
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )

        val cursor = checkNotNull(context.contentResolver.query(children, projection, null, null, null)) {
            "Unable to list ROM subdirectories"
        }
        val result = mutableListOf<Entry>()
        cursor.use {
            check(!it.extras.getBoolean(DocumentsContract.EXTRA_LOADING, false)) { "Folder is still loading" }
            check(it.extras.getString(DocumentsContract.EXTRA_ERROR) == null) { "Folder returned an error" }
            val idColumn = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameColumn = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeColumn = it.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (it.moveToNext()) {
                if (it.getString(mimeColumn) != DocumentsContract.Document.MIME_TYPE_DIR) continue
                val id = it.getString(idColumn) ?: continue
                val name = it.getString(nameColumn) ?: continue
                // Skip non-ROM system folders and hidden directories. Do not
                // descend into individual game directories.
                if (name.startsWith(".") || name.equals("bios", ignoreCase = true)) continue
                // The SAF query already returns only direct children.
                if (id.isBlank() || id == rootId) continue
                val uri = DocumentsContract.buildTreeDocumentUri(authority, id).toString()
                result.add(Entry(uri, root.owner))
            }
        }
        android.util.Log.i("LemuroidRomFolders", "Root=$rootId detected=${result.size}")
        return result.distinctBy { it.documentId }
    }

    @Synchronized
    private fun mergeDiscovered(
        context: Context,
        probes: List<Probe>,
        unavailableRoots: Int,
    ): DiscoveryResult {
        val entries = read(context).toMutableList()
        var added = 0
        var existing = 0
        var skippedEmpty = 0
        var unavailableFolders = 0
        var changed = false
        probes.forEach { probe ->
            val candidate = probe.entry
            if (entries.none { !it.isShortcut && it.uri == candidate.owner }) return@forEach
            val index = entries.indexOfFirst {
                Uri.parse(it.uri).authority == Uri.parse(candidate.uri).authority &&
                    it.documentId == candidate.documentId
            }
            val hasRom = probe.containsRom
            when (hasRom) {
                null -> unavailableFolders++
                false -> skippedEmpty++
                true -> if (index >= 0) existing++
            }
            if (index >= 0) {
                val entry = entries[index]
                // Never replace a user's original owner/tree. Only update the
                // visibility hint of successfully inspected shortcuts.
                if (entry.isShortcut && hasRom != null && entry.hasRomFiles != hasRom) {
                    entries[index] = entry.copy(hasRomFiles = hasRom)
                    changed = true
                }
            } else if (hasRom == true) {
                entries.add(candidate.copy(manual = false, hasRomFiles = true))
                added++
                changed = true
            }
        }
        if (changed) save(context, entries)
        return DiscoveryResult(added, existing, unavailableRoots, skippedEmpty, unavailableFolders)
    }

    private fun grant(context: Context, uri: Uri): Boolean = runCatching {
        if (!hasReadPermission(context, uri.toString())) {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        true
    }.getOrDefault(false)

    /** Removing a root also removes its shortcuts. Do not revoke unrelated
     * persisted permissions: the same tree may be used for save backups. */
    @Synchronized
    fun remove(context: Context, entry: Entry) {
        val entries = read(context)
        check(entry.isShortcut || entries.none { !it.isShortcut && it.isAncestorOf(entry) }) {
            "Remove the ancestor first to preserve directory identity"
        }
        save(context, entries.filterNot {
            it.uri == entry.uri || (!entry.isShortcut && it.owner == entry.uri)
        })
    }
}
