package com.swordfish.lemuroid.app.mobile.feature.settings.general

import android.content.Context
import android.net.Uri
import com.swordfish.lemuroid.lib.storage.DirectoriesManager
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Versioned, manual backup. Restoring never replaces existing files. */
internal class SaveBackupManager(context: Context) {
    private val app = context.applicationContext

    data class RestoreResult(val restored: Int, val identical: Int, val conflicts: Int)

    private fun roots(): Map<String, File> {
        check(app.getExternalFilesDir(null) != null) { "App storage unavailable" }
        val directories = DirectoriesManager(app)
        return linkedMapOf(
            "saves" to directories.getSavesDirectory(),
            "states" to directories.getStatesDirectory(),
            "state-previews" to directories.getStatesPreviewDirectory(),
        ).also { map ->
            check(map.values.all { it.isDirectory }) { "Save storage unavailable" }
        }
    }

    private fun scratch(): File =
        File.createTempFile("save-backup-", ".zip", app.cacheDir)

    private fun checkedPath(root: File, relative: String): File {
        val parts = relative.split('/')
        require(parts.all {
            it.isNotEmpty() && it != "." && it != ".." &&
                '\\' !in it && ':' !in it && '\u0000' !in it
        }) { "Invalid archive path" }
        val file = File(root, relative)
        require(file.canonicalPath == File(root.canonicalFile, relative).absolutePath) {
            "Archive path outside save storage"
        }
        return file
    }

    private fun copyLimited(
        input: InputStream,
        output: OutputStream,
        limit: Long,
        crc: CRC32? = null,
    ): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            check(total <= limit) { "Backup size limit exceeded" }
            output.write(buffer, 0, count)
            crc?.update(buffer, 0, count)
        }
        return total
    }

    private fun inventory(): Map<String, Pair<Long, Long>> =
        roots().flatMap { (name, directory) ->
            directory.walkTopDown().onEnter {
                it == directory || it.canonicalPath == File(
                    directory.canonicalFile, it.relativeTo(directory).invariantSeparatorsPath,
                ).absolutePath
            }.onFail { _, error -> throw error }
                .filter { it.isFile }
                .map {
                    val relative = it.relativeTo(directory).invariantSeparatorsPath
                    checkedPath(directory, relative)
                    "$name/$relative" to (it.length() to it.lastModified())
                }.toList()
        }.toMap()

    data class Snapshot(val archive: File, val files: Int)

    // Capture only while live save access is exclusively blocked.
    fun captureSnapshot(selectedPaths: Set<String>? = null, fast: Boolean = false): Snapshot {
        val archive = scratch()
        try {
            val before = inventory().filterKeys { selectedPaths == null || it in selectedPaths }
            check(selectedPaths == null || before.keys == selectedPaths) { "Selected save changed" }
            var count = 0
            var total = 0L
            ZipOutputStream(archive.outputStream().buffered()).use { zip ->
                if (fast) zip.setLevel(java.util.zip.Deflater.BEST_SPEED)
                zip.putNextEntry(ZipEntry(MARKER))
                zip.write(VERSION.toByteArray(Charsets.UTF_8))
                zip.closeEntry()

                for ((name, directory) in roots()) {
                    for (file in directory.walkTopDown().onEnter {
                        it == directory ||
                            it.canonicalPath == File(directory.canonicalFile,
                                it.relativeTo(directory).invariantSeparatorsPath).absolutePath
                    }.onFail { _, error -> throw error }.filter { it.isFile }) {
                        val relative = file.relativeTo(directory).invariantSeparatorsPath
                        if (selectedPaths != null && "$name/$relative" !in selectedPaths) continue
                        val checked = checkedPath(directory, relative)
                        check(checked.canonicalFile == file.canonicalFile)
                        val size = file.length()
                        val modified = file.lastModified()
                        check(++count <= MAX_FILES)
                        check(size <= MAX_FILE && total <= MAX_TOTAL - size)
                        val entry = ZipEntry("$name/$relative")
                        entry.time = modified
                        zip.putNextEntry(entry)
                        val copied = file.inputStream().buffered().use {
                            copyLimited(it, zip, minOf(MAX_FILE, MAX_TOTAL - total))
                        }
                        zip.closeEntry()
                        check(copied == size && file.lastModified() == modified) {
                            "A save changed during backup. Close the game and retry."
                        }
                        total += copied
                    }
                }
            }
            check(count > 0) { "No saves or states found" }
            check(before == inventory().filterKeys { selectedPaths == null || it in selectedPaths } &&
                count == before.size) {
                "Saves changed during backup. Close the game and retry."
            }
            check(archive.length() in 1..MAX_ARCHIVE) { "Backup size limit exceeded" }
            return Snapshot(archive, count)
        } catch (e: Throwable) {
            archive.delete()
            throw e
        }
    }

    // The archive is immutable. Never read the live saves here.
    fun writeSnapshot(snapshot: Snapshot, uri: Uri, verify: Boolean = false) {
        val archive = snapshot.archive
        val stream = app.contentResolver.openOutputStream(uri, "wt")
            ?: error("Cannot open backup destination")
        stream.use { out ->
            archive.inputStream().buffered().use { input ->
                copyLimited(input, out, MAX_ARCHIVE)
            }
        }
        if (verify) {
            val stream = app.contentResolver.openInputStream(uri)
                ?: error("Cannot read back backup")
            val md = MessageDigest.getInstance("SHA-256")
            var copied = 0L
            stream.buffered().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    copied += n
                    check(copied <= archive.length()) { "Backup size mismatch" }
                    md.update(buffer, 0, n)
                }
            }
            check(copied == archive.length() && md.digest().contentEquals(digest(archive))) {
                "Backup verification failed"
            }
        }
    }

    fun export(uri: Uri, verify: Boolean = false, selectedPaths: Set<String>? = null): Int {
        val snapshot = captureSnapshot(selectedPaths)
        try {
            writeSnapshot(snapshot, uri, verify)
            return snapshot.files
        } finally {
            snapshot.archive.delete()
        }
    }

    private fun digest(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest()
    }

    private data class Pending(val source: File, val target: File, val modified: Long)

    fun restore(uri: Uri, individual: Boolean = false): RestoreResult {
        val archive = scratch()
        val stage = File(app.cacheDir, "restore-" + java.util.UUID.randomUUID())
        val created = mutableListOf<File>()
        try {
            check(stage.mkdir()) { "Cannot create restore staging directory" }
            val input = app.contentResolver.openInputStream(uri)
                ?: error("Cannot open backup")
            input.use { stream ->
                archive.outputStream().buffered().use { out ->
                    copyLimited(stream, out, MAX_ARCHIVE)
                }
            }
            val roots = roots()
            val pending = mutableListOf<Pending>()
            var identical = 0
            var conflicts = 0
            var total = 0L
            var count = 0
            val names = mutableSetOf<String>()

            ZipFile(archive).use { zip ->
                val marker = zip.getEntry(MARKER) ?: error("Not a Lemuroid backup")
                check(marker.size == VERSION.toByteArray(Charsets.UTF_8).size.toLong())
                check(zip.getInputStream(marker).use {
                    it.read() == VERSION[0].code && it.read() == -1
                }) { "Unsupported backup version" }

                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    check(names.add(entry.name)) { "Duplicate ZIP entry" }
                    if (entry.name == MARKER) continue
                    check(!entry.isDirectory) { "Unexpected directory entry" }
                    check(++count <= MAX_FILES) { "Too many files" }
                    check(entry.size in 0..MAX_FILE && total <= MAX_TOTAL - entry.size) {
                        "Backup size limit exceeded"
                    }
                    val rootName = entry.name.substringBefore('/')
                    val root = roots[rootName] ?: error("Unsupported backup folder")
                    val relative = entry.name.substringAfter('/', "")
                    val target = checkedPath(root, relative)
                    val source = checkedPath(stage, entry.name)
                    check(source.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
                    val crc = CRC32()
                    val copied = zip.getInputStream(entry).use { data ->
                        source.outputStream().buffered().use { out ->
                            copyLimited(data, out, entry.size, crc)
                        }
                    }
                    check(copied == entry.size && crc.value == entry.crc) {
                        "Damaged backup entry"
                    }
                    total += copied
                    if (target.exists()) {
                        if (target.isFile && target.length() == source.length() &&
                            digest(target).contentEquals(digest(source))
                        ) {
                            identical++
                        } else {
                            conflicts++
                        }
                    } else {
                        pending.add(Pending(source, target, entry.time))
                    }
                }
            }
            check(count > 0) { "Empty backup" }
            check(!individual || SaveInventoryManager.isIndividualBundle(names - MARKER)) {
                "Not an individual save or state ZIP"
            }
            // Abort the entire operation on a conflict, including associated metadata.
            if (conflicts > 0) return RestoreResult(0, identical, conflicts)

            for (item in pending) {
                val target = item.target
                val parent = target.parentFile ?: error("Missing parent directory")
                check(parent.isDirectory || parent.mkdirs()) { "Cannot create save folder" }
                val temp = File.createTempFile("restore-", ".tmp", parent)
                try {
                    item.source.inputStream().buffered().use { inputStream ->
                        temp.outputStream().buffered().use { out ->
                            copyLimited(inputStream, out, MAX_FILE)
                        }
                    }
                    // Reserve a new name without touching any existing file.
                    check(target.createNewFile()) { "A save appeared during restore" }
                    created.add(target)
                    check(temp.renameTo(target)) { "Cannot install restored file" }
                    if (item.modified > 0) target.setLastModified(item.modified)
                } finally {
                    temp.delete()
                }
            }
            return RestoreResult(created.size, identical, 0)
        } catch (e: Exception) {
            // Only remove files created by this restore; pre-existing saves are untouched.
            val failed = created.count { it.exists() && !it.delete() }
            if (failed > 0) throw IllegalStateException("Restore failed; $failed new files could not be rolled back", e)
            throw e
        } finally {
            stage.deleteRecursively()
            archive.delete()
        }
    }

    companion object {
        private const val MARKER = "lemuroid-backup-version.txt"
        private const val VERSION = "1"
        private const val MAX_FILES = 50000
        private const val MAX_FILE = 1024L * 1024 * 1024
        private const val MAX_TOTAL = 8L * 1024 * 1024 * 1024
        private const val MAX_ARCHIVE = MAX_TOTAL + 64L * 1024 * 1024
    }
}
