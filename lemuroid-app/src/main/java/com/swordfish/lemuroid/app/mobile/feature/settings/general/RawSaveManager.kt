package com.swordfish.lemuroid.app.mobile.feature.settings.general

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.swordfish.lemuroid.lib.library.SystemID
import com.swordfish.lemuroid.lib.library.db.entity.Game
import com.swordfish.lemuroid.lib.storage.DirectoriesManager
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale

/** Raw battery-backed saves only. No state, memory-card, RTC or native-format conversion. */
internal class RawSaveManager(context: Context) {
    private val app = context.applicationContext

    data class Target(
        val id: Int,
        val title: String,
        val system: String,
        val romName: String,
        val targetName: String,
        val exists: Boolean,
        val sharedCount: Int,
    )

    private fun savesRoot(): File {
        check(app.getExternalFilesDir(null) != null) { "App storage unavailable" }
        return DirectoriesManager(app).getSavesDirectory().also {
            check(it.isDirectory) { "Save storage unavailable" }
        }
    }

    private fun safeLeaf(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." &&
            '/' !in name && '\\' !in name && ':' !in name && '\u0000' !in name &&
            name.toByteArray(Charsets.UTF_8).size <= 240

    private fun checked(root: File, name: String): File {
        require(safeLeaf(name)) { "Invalid SRAM filename" }
        val f = File(root, name)
        require(f.canonicalPath == File(root.canonicalFile, name).absolutePath) { "Invalid save location" }
        return f
    }

    private fun stem(game: Game) = game.fileName.substringBeforeLast(".")
    private fun normalize(value: String) = value.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    // Map known cartridge systems to the database IDs actually used by this build.
    private val supported = setOf(
        "gb", "gbc", "gba", "nes", "snes", "sms", "gg", "genesis", "megadrive",
        "gameboy", "gameboycolor", "gameboyadvance", "supernintendo", "supernes",
        "mastersystem", "gamegear", "nintendogameboy", "nintendogameboycolor",
        "nintendogameboyadvance", "nintendosnes", "nintendones",
        "nintendoentertainmentsystem", "supernintendoentertainmentsystem",
        "nintendosupernintendoentertainmentsystem", "segagenesis", "segamegadrive",
        "segamastersystem", "segagamegear", "segamegadrivegenesis",
    )
    private val allowedDbNames = SystemID.entries.filter {
        normalize(it.name) in supported || normalize(it.dbname) in supported
    }.map { it.dbname }.toSet()

    fun targets(games: List<Game>): List<Target> {
        val root = savesRoot()
        val existing = (root.listFiles() ?: error("Cannot list SRAM files"))
            .map { it.name.lowercase(Locale.ROOT) }.toSet()
        // Lemuroid names SRAM by ROM basename, not by URI or database ID.
        // Multiple entries of the exact same ROM filename/system/title already share
        // one save path. Present them once, but reject real cross-game collisions.
        val groups = games.groupBy { stem(it).lowercase(Locale.ROOT) }
        return groups.values.mapNotNull { group ->
            val game = group.minByOrNull { it.id } ?: return@mapNotNull null
            val base = stem(game)
            val name = "$base.srm"
            val collision = group.any {
                it.systemId != game.systemId || it.fileName != game.fileName || it.title != game.title
            }
            if ((game.systemId !in allowedDbNames && normalize(game.systemId) !in supported) ||
                base.isBlank() || !safeLeaf(name) || collision) {
                null
            } else {
                Target(game.id, game.title, game.systemId, game.fileName, name,
                    name.lowercase(Locale.ROOT) in existing, group.size)
            }
        }.sortedWith(compareBy<Target> { it.title.lowercase(Locale.ROOT) }.thenBy { it.romName })
    }

    private fun copy(input: InputStream, output: OutputStream): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            check(total <= MAX_RAW) { "SRAM exceeds 32 MiB" }
            output.write(buffer, 0, n)
        }
        return total
    }

    private fun digest(input: InputStream): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            check(total <= MAX_RAW) { "SRAM exceeds 32 MiB" }
            md.update(buffer, 0, n)
        }
        return md.digest()
    }

    private fun hash(file: File): ByteArray = file.inputStream().buffered().use { digest(it) }

    private fun sourceName(uri: Uri): String {
        val name = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME),
            null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        return name ?: error("Cannot identify selected filename")
    }

    private fun verifyRaw(file: File) {
        check(file.length() in 1..MAX_RAW) { "Empty or oversized SRAM" }
        val first = ByteArray(8)
        val count = file.inputStream().use { it.read(first) }
        val magic = first.take(maxOf(0, count)).map { it.toInt() and 255 }
        val archive = listOf(
            listOf(0x50, 0x4b, 0x03, 0x04), // ZIP
            listOf(0x50, 0x4b, 0x05, 0x06),
            listOf(0x1f, 0x8b),             // gzip
            listOf(0x37, 0x7a, 0xbc, 0xaf, 0x27, 0x1c), // 7z
            listOf(0x52, 0x61, 0x72, 0x21), // RAR
        ).any { magic.take(it.size) == it }
        check(!archive) { "Compressed save is not raw SRAM" }
    }

    fun export(item: SaveInventoryManager.Item, uri: Uri) {
        val name = item.id.removePrefix("saves/")
        check(item.isSram && item.id == "saves/$name" &&
            item.files == setOf(item.id) && name.endsWith(".srm")) { "Not raw SRAM" }
        val source = checked(savesRoot(), name)
        check(source.isFile && source.length() == item.size &&
            source.lastModified() == item.modified && item.size in 1..MAX_RAW) { "Save changed or invalid" }
        val staged = File.createTempFile("raw-export-", ".tmp", app.cacheDir)
        try {
            val n = source.inputStream().buffered().use { input ->
                staged.outputStream().buffered().use { out -> copy(input, out) }
            }
            val expected = hash(staged)
            check(n == item.size && source.length() == item.size &&
                source.lastModified() == item.modified && hash(source).contentEquals(expected)) {
                "Save changed during export"
            }
            val destination = app.contentResolver.openOutputStream(uri, "wt") ?: error("Cannot open export destination")
            destination.use { out ->
                staged.inputStream().buffered().use { input -> check(copy(input, out) == n) }
            }
            val readBack = app.contentResolver.openInputStream(uri) ?: error("Cannot verify exported SRAM")
            check(readBack.buffered().use { digest(it) }.contentEquals(expected)) { "SRAM export verification failed" }
        } finally {
            staged.delete()
        }
    }

    fun importSave(target: Target, uri: Uri, games: List<Game>): SaveBackupManager.RestoreResult {
        val fresh = targets(games).firstOrNull { it.id == target.id }
            ?: error("Game missing, unsupported, or has a shared save name")
        check(fresh.romName == target.romName && fresh.system == target.system &&
            fresh.targetName == target.targetName && fresh.sharedCount == target.sharedCount) {
            "Game changed; select it again"
        }
        val name = sourceName(uri).lowercase(Locale.ROOT)
        check(name.endsWith(".srm") || name.endsWith(".sav")) { "Choose a raw .srm or .sav file" }
        val root = savesRoot()
        val dest = checked(root, fresh.targetName)
        val staged = File.createTempFile(".raw-import-", ".tmp", root)
        var reserved = false
        var installed = false
        try {
            val input = app.contentResolver.openInputStream(uri) ?: error("Cannot open SRAM")
            val n = input.buffered().use { data ->
                staged.outputStream().buffered().use { out -> copy(data, out) }
            }
            check(n == staged.length())
            verifyRaw(staged)
            val expected = hash(staged)
            val sameName = (root.listFiles() ?: error("Cannot list SRAM files"))
                .filter { it.name.equals(dest.name, ignoreCase = true) }
            if (sameName.isNotEmpty()) {
                val existing = sameName.singleOrNull()
                if (existing != null && existing.name == dest.name && dest.isFile &&
                    dest.length() == n && hash(dest).contentEquals(expected)) {
                    return SaveBackupManager.RestoreResult(0, 1, 0)
                }
                return SaveBackupManager.RestoreResult(0, 0, 1)
            }
            // Reserve a new filename before atomic same-directory installation.
            check(dest.createNewFile()) { "A save appeared during import" }
            reserved = true
            check(staged.renameTo(dest)) { "Cannot install SRAM" }
            installed = true
            check(dest.length() == n && hash(dest).contentEquals(expected)) { "SRAM verification failed" }
            return SaveBackupManager.RestoreResult(1, 0, 0)
        } catch (e: Exception) {
            if (reserved && !installed && dest.length() == 0L) dest.delete()
            // Only the file created by this import may be rolled back.
            if (installed && dest.exists() && !dest.delete()) {
                throw IllegalStateException("New SRAM failed verification and could not be rolled back", e)
            }
            throw e
        } finally {
            staged.delete()
        }
    }

    companion object {
        private const val MAX_RAW = 32L * 1024 * 1024
    }
}
