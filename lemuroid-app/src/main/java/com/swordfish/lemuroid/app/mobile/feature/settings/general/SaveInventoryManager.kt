package com.swordfish.lemuroid.app.mobile.feature.settings.general

import android.content.Context
import android.net.Uri
import com.swordfish.lemuroid.lib.library.db.entity.Game
import com.swordfish.lemuroid.lib.storage.DirectoriesManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** Only Lemuroid-owned flat SRAM and state bundles are writable here.
 *  Native core directories and shared memory cards stay outside this manager.
 */
internal class SaveInventoryManager(context: Context) {
    private val app = context.applicationContext
    private val backup = SaveBackupManager(app)
    private val dirs = DirectoriesManager(app)

    data class Item(
        val id: String,
        val title: String,
        val system: String?,
        val core: String?,
        val slot: Int?,
        val files: Set<String>,
        val size: Long,
        val modified: Long,
        val ambiguous: Boolean,
    ) {
        val isSram: Boolean get() = core == null
    }

    data class Trash(val name: String, val size: Long, val modified: Long)
    private data class Part(val path: String, val size: Long, val modified: Long)

    private fun external(): File =
        checkNotNull(app.getExternalFilesDir(null)) { "App storage unavailable" }

    private fun roots(): Map<String, File> {
        external()
        return mapOf(
            "saves" to dirs.getSavesDirectory(),
            "states" to dirs.getStatesDirectory(),
            "state-previews" to dirs.getStatesPreviewDirectory(),
        )
    }

    private fun checked(root: File, relative: String): File {
        require(safePath(relative)) { "Invalid save path" }
        val target = File(root, relative)
        require(target.canonicalPath == File(root.canonicalFile, relative).absolutePath) {
            "Invalid save location"
        }
        return target
    }

    private fun file(path: String): File {
        val root = roots()[path.substringBefore('/')] ?: error("Unknown save folder")
        return checked(root, path.substringAfter('/', ""))
    }

    private fun regular(root: File, file: File): Boolean =
        file.isFile && file.canonicalPath == File(root.canonicalFile, file.name).absolutePath

    private fun snapshot(paths: Set<String>): List<Part> =
        paths.sorted().map { path ->
            val f = file(path)
            check(f.isFile) { "Save no longer exists" }
            Part(path, f.length(), f.lastModified())
        }

    fun list(games: List<Game>): List<Item> {
        val roots = roots()
        val byName = games.groupBy { it.fileName.lowercase(Locale.ROOT) }
        val byStem = games.groupBy { it.fileName.substringBeforeLast(".").lowercase(Locale.ROOT) }
        val items = mutableListOf<Item>()
        val saves = roots.getValue("saves")
        for (f in saves.listFiles() ?: error("Cannot list SRAM files")) {
            val path = "saves/${f.name}"
            if (!regular(saves, f) || !isIndividualBundle(setOf(path))) continue
            val stem = f.name.removeSuffix(".srm")
            val matches = byStem[stem.lowercase(Locale.ROOT)].orEmpty()
            items.add(item(path, stem, matches, null, null, setOf(path)))
        }
        val states = roots.getValue("states")
        val previews = roots.getValue("state-previews")
        for (folder in states.listFiles() ?: error("Cannot list states")) {
            if (!folder.isDirectory || !safePath(folder.name) ||
                folder.canonicalPath != File(states.canonicalFile, folder.name).absolutePath) continue
            for (f in folder.listFiles() ?: error("Cannot list state folder")) {
                if (!regular(folder, f)) continue
                val match = STATE_NAME.matchEntire(f.name) ?: continue
                val fileName = match.groupValues[1]
                val suffix = match.groupValues[2]
                val slot = suffix.removePrefix("slot").toIntOrNull()
                val main = "states/${folder.name}/${f.name}"
                if (!isIndividualBundle(setOf(main))) continue
                val paths = linkedSetOf(main)
                if (file("$main.metadata").isFile) paths.add("$main.metadata")
                if (slot != null) {
                    val relative = "${folder.name}/${f.name}.jpg"
                    if (checked(previews, relative).isFile) paths.add("state-previews/$relative")
                }
                if (!isIndividualBundle(paths)) continue
                items.add(item(main, fileName, byName[fileName.lowercase(Locale.ROOT)].orEmpty(), folder.name, slot, paths))
            }
        }
        return items.sortedWith(compareBy<Item> { it.title.lowercase(Locale.ROOT) }
            .thenBy { it.core.orEmpty() }.thenBy { it.slot ?: 0 })
    }

    private fun item(
        id: String, fallback: String, games: List<Game>, core: String?, slot: Int?, paths: Set<String>,
    ): Item {
        val unique = games.singleOrNull()
        val parts = snapshot(paths)
        return Item(id, unique?.title ?: fallback, unique?.systemId, core, slot,
            paths, parts.sumOf { it.size }, parts.maxOf { it.modified }, games.size > 1)
    }

    private fun current(item: Item): List<Part> {
        check(isIndividualBundle(item.files) && item.id in item.files)
        val found = list(emptyList()).firstOrNull { it.id == item.id }
            ?: error("Save no longer exists")
        check(found.files == item.files && found.size == item.size && found.modified == item.modified) {
            "Save changed; refresh the list"
        }
        return snapshot(found.files)
    }

    fun export(item: Item, uri: Uri): Int {
        current(item)
        return backup.export(uri, verify = true, selectedPaths = item.files)
    }

    fun restore(uri: Uri): SaveBackupManager.RestoreResult = backup.restore(uri, individual = true)

    private fun trashRoot(): File = File(external(), "save-trash").apply {
        check(isDirectory || mkdirs()) { "Cannot create save trash" }
        check(canonicalPath == File(external().canonicalFile, "save-trash").absolutePath)
    }

    fun listTrash(): List<Trash> {
        val root = trashRoot()
        return (root.listFiles() ?: error("Cannot list save trash"))
            .filter { regular(root, it) && it.name.startsWith("Lemuroid-trash-") && it.name.endsWith(".zip") }
            .map { Trash(it.name, it.length(), it.lastModified()) }
            .sortedByDescending { it.modified }
    }

    fun trash(item: Item) {
        // Never remove an ambiguous SRAM association or state mapping automatically.
        check(!item.ambiguous) { "Save is shared by multiple library entries" }
        val parts = current(item)
        val name = item.title.replace(Regex("[^\\p{L}\\p{N} ._-]"), "_").take(36).trim().ifBlank { "save" }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        val target = checked(trashRoot(), "Lemuroid-trash-$stamp-$name-${UUID.randomUUID()}.zip")
        val temporary = File.createTempFile("save-trash-", ".tmp", trashRoot())
        try {
            backup.export(Uri.fromFile(temporary), verify = true, selectedPaths = item.files)
            check(snapshot(item.files) == parts) { "Save changed; nothing was removed" }
            check(!target.exists() && temporary.renameTo(target)) { "Cannot store recovery ZIP" }
            // A complete verified recovery archive exists before removing any original.
            // If an I/O error occurs mid-removal the archive is retained for manual recovery.
            for (part in parts) {
                check(snapshot(setOf(part.path)).single() == part) { "Save changed; recovery ZIP retained" }
                check(file(part.path).delete()) { "Could not remove save; recovery ZIP retained" }
            }
        } finally {
            temporary.delete()
        }
    }

    fun restoreTrash(item: Trash): SaveBackupManager.RestoreResult {
        val target = checked(trashRoot(), item.name)
        check(item.name.startsWith("Lemuroid-trash-") && item.name.endsWith(".zip") &&
            target.isFile && target.length() == item.size && target.lastModified() == item.modified) {
            "Recovery archive changed"
        }
        // Do not remove recovery ZIP after restoring. It can be managed manually.
        return restore(Uri.fromFile(target))
    }

    companion object {
        private val STATE_NAME = Regex("(.+)\\.(state|slot[1-4])")

        private fun safePath(path: String): Boolean = path.split('/').all {
            it.isNotEmpty() && it != "." && it != ".." && '\\' !in it &&
                ':' !in it && '\u0000' !in it
        }

        fun isIndividualBundle(paths: Set<String>): Boolean {
            if (paths.isEmpty() || paths.any { !safePath(it) }) return false
            if (paths.size == 1) {
                val p = paths.single().split('/')
                if (p.size == 2 && p[0] == "saves" && p[1].endsWith(".srm") && p[1].length > 4) return true
            }
            val mains = paths.filter {
                val p = it.split('/')
                p.size == 3 && p[0] == "states" && STATE_NAME.matches(p[2])
            }
            if (mains.size != 1) return false
            val main = mains.single()
            val match = STATE_NAME.matchEntire(main.substringAfterLast('/')) ?: return false
            val allowed = mutableSetOf(main, "$main.metadata")
            if (match.groupValues[2].startsWith("slot")) {
                allowed.add("state-previews/" + main.substringAfter('/') + ".jpg")
            }
            return paths.all { it in allowed }
        }
    }
}
