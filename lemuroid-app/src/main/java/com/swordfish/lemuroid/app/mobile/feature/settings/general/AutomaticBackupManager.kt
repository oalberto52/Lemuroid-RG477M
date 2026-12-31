package com.swordfish.lemuroid.app.mobile.feature.settings.general

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import com.swordfish.lemuroid.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** App-process coordinator. All entry points are called from the main thread. */
internal object AutomaticBackupManager {
    data class State(
        val enabled: Boolean = false,
        val folder: String? = null,
        val folderName: String = "",
        val intervalHours: Int = 24,
        val keep: Int = 5,
        val lastSuccess: Long = 0,
        val message: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var initialized = false

    // busy reserves backup settings and manual mutations. Launching a game only needs
    // to wait until we finish reading the live save files, not until the network finishes.
    private val _gameLaunchBlocked = MutableStateFlow(false)
    val gameLaunchBlocked = _gameLaunchBlocked.asStateFlow()

    private var automaticActive = false
    private var capturing = false
    private var workerActive = false
    private var pending: Pending? = null

    fun tryBegin(): Boolean {
        if (!_busy.compareAndSet(false, true)) return false
        _gameLaunchBlocked.value = true
        return true
    }

    fun end() {
        if (automaticActive) return
        _gameLaunchBlocked.value = false
        _busy.value = false
    }

    private data class LocalPlan(val folder: String, val force: Boolean)
    private data class Pending(
        val snapshot: SaveBackupManager.Snapshot,
        val local: LocalPlan?,
        val drive: DriveAutomaticBackupManager.Plan?,
    )

    private fun finishIfIdle() {
        if (capturing || workerActive || pending != null) return
        automaticActive = false
        _gameLaunchBlocked.value = false
        _busy.value = false
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences("lemuroid_automatic_backups", Context.MODE_PRIVATE)

    fun initialize(context: Context) {
        if (initialized) return
        val p = prefs(context)
        _state.value = State(
            enabled = p.getBoolean("enabled", false),
            folder = p.getString("folder", null),
            folderName = p.getString("folderName", "") ?: "",
            intervalHours = p.getInt("interval", 24).takeIf { it in intervals } ?: 24,
            keep = p.getInt("keep", 5).takeIf { it in retention } ?: 5,
            lastSuccess = p.getLong("lastSuccess", 0),
        )
        initialized = true
    }

    private val intervals = listOf(6, 12, 24, 72, 168)
    private val retention = listOf(3, 5, 10)

    fun chooseFolder(context: Context, uri: Uri) {
        initialize(context)
        if (busy.value) return
        try {
            val app = context.applicationContext
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            app.contentResolver.takePersistableUriPermission(uri, flags)
            val doc = DocumentFile.fromTreeUri(app, uri) ?: error("Cannot open directory")
            check(doc.isDirectory && doc.canWrite()) { "Directory is not writable" }
            val name = doc.name ?: uri.toString()
            val current = state.value
            val changed = current.folder != uri.toString()
            val last = if (changed) 0L else current.lastSuccess
            val enabled = if (changed) false else current.enabled
            prefs(app).edit()
                .putString("folder", uri.toString())
                .putString("folderName", name)
                .putLong("lastSuccess", last)
                .putBoolean("enabled", enabled)
                .apply()
            _state.value = current.copy(folder = uri.toString(), folderName = name,
                enabled = enabled, lastSuccess = last, message = null)
        } catch (e: Exception) {
            fail(context, e)
        }
    }

    fun toggle(context: Context) {
        initialize(context)
        if (busy.value || state.value.folder == null) return
        val enabled = !state.value.enabled
        prefs(context).edit().putBoolean("enabled", enabled).apply()
        _state.value = state.value.copy(enabled = enabled, message = null)
    }

    fun nextInterval(context: Context) {
        initialize(context)
        if (busy.value) return
        val next = intervals[(intervals.indexOf(state.value.intervalHours) + 1) % intervals.size]
        prefs(context).edit().putInt("interval", next).apply()
        _state.value = state.value.copy(intervalHours = next)
    }

    fun nextRetention(context: Context) {
        initialize(context)
        if (busy.value) return
        val next = retention[(retention.indexOf(state.value.keep) + 1) % retention.size]
        prefs(context).edit().putInt("keep", next).apply()
        _state.value = state.value.copy(keep = next)
    }

    fun afterGame(context: Context) = enqueue(context, local = true, drive = true, force = false)
    fun runNow(context: Context) = enqueue(context, local = true, drive = false, force = true)
    fun enqueueDrive(context: Context, force: Boolean) =
        enqueue(context, local = false, drive = true, force = force)

    private fun localPlan(context: Context, force: Boolean): LocalPlan? {
        initialize(context)
        val config = state.value
        val folder = config.folder ?: return null
        val now = System.currentTimeMillis()
        val due = config.lastSuccess <= 0 || now < config.lastSuccess ||
            now - config.lastSuccess >= config.intervalHours * 60L * 60L * 1000L
        if (!force && (!config.enabled || !due)) return null
        return LocalPlan(folder, force)
    }

    private fun enqueue(context: Context, local: Boolean, drive: Boolean, force: Boolean) {
        val app = context.applicationContext
        // Manual restoration or another active capture must never overlap a live snapshot.
        // A game that closes during a background upload may create a new snapshot.
        if (capturing || (busy.value && (!automaticActive || force))) return
        val localRequest = if (local) localPlan(app, force) else null
        val driveRequest = if (drive) DriveAutomaticBackupManager.prepare(app, force) else null
        if (localRequest == null && driveRequest == null) return

        automaticActive = true
        capturing = true
        _busy.value = true
        _gameLaunchBlocked.value = true
        scope.launch {
            try {
                // Match the old teardown allowance before reading save data.
                if (!force) delay(1000)
                val snapshot = withContext(Dispatchers.IO) {
                    SaveBackupManager(app).captureSnapshot(fast = true)
                }
                val previous = pending
                // At most one pending snapshot. The newest includes all current save files.
                // Merge destination requests before replacing the older pending archive.
                pending = Pending(snapshot, localRequest ?: previous?.local, driveRequest ?: previous?.drive)
                previous?.snapshot?.archive?.delete()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (localRequest != null) fail(app, e)
                if (driveRequest != null) DriveAutomaticBackupManager.captureFailed(app, e)
            } finally {
                capturing = false
                // All later work reads immutable cache archives, never live save directories.
                _gameLaunchBlocked.value = false
                startWorker(app)
                finishIfIdle()
            }
        }
    }

    private fun startWorker(app: Context) {
        if (workerActive || pending == null) return
        workerActive = true
        scope.launch {
            try {
                while (true) {
                    val next = pending ?: break
                    pending = null
                    try {
                        try {
                            next.local?.let { processLocal(app, next.snapshot, it) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            fail(app, e)
                        }
                        try {
                            next.drive?.let { DriveAutomaticBackupManager.process(app, next.snapshot, it) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            DriveAutomaticBackupManager.captureFailed(app, e)
                        }
                    } finally {
                        next.snapshot.archive.delete()
                    }
                }
            } finally {
                workerActive = false
                finishIfIdle()
            }
        }
    }

    private suspend fun processLocal(app: Context, snapshot: SaveBackupManager.Snapshot, captured: LocalPlan) {
        // Re-check because a previous queued copy may already have satisfied the interval.
        val plan = localPlan(app, captured.force) ?: return
        if (plan.folder != captured.folder) return
        val config = state.value
        _state.value = config.copy(message = null)
        try {
            val result = withContext(Dispatchers.IO) { create(app, config, snapshot) }
            val message = app.getString(
                if (result.cleanupWarning) R.string.settings_auto_backup_cleanup_warning
                else R.string.settings_auto_backup_done,
                result.files,
            )
            _state.value = state.value.copy(lastSuccess = result.time, message = message)
            Toast.makeText(app, message, Toast.LENGTH_LONG).show()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fail(app, e)
        }
    }

    private fun fail(context: Context, e: Exception) {
        val message = context.getString(R.string.settings_backup_error, e.message ?: e.javaClass.simpleName)
        _state.value = state.value.copy(message = message)
        Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
    }

    private data class Result(val files: Int, val time: Long, val cleanupWarning: Boolean)

    private fun create(context: Context, config: State, snapshot: SaveBackupManager.Snapshot): Result {
        val directory = DocumentFile.fromTreeUri(context, Uri.parse(checkNotNull(config.folder)))
            ?: error("Backup folder not available")
        check(directory.isDirectory && directory.canWrite()) { "Backup folder is not writable" }
        val p = prefs(context)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(Date())
        val name = "Lemuroid-auto-$stamp-${UUID.randomUUID()}.zip"
        val document = directory.createFile("application/zip", name)
            ?: error("Cannot create backup file")
        val files = try {
            SaveBackupManager(context).writeSnapshot(snapshot, document.uri, verify = true)
            snapshot.files
        } catch (e: Exception) {
            // Never delete a previous backup if this one failed.
            runCatching { document.delete() }
            throw e
        }
        val time = System.currentTimeMillis()
        // Record only fully verified copies. The identity includes URI and name.
        // A backup from another installation or a manual export is never pruned.
        val actualName = document.name ?: name
        val identity = "${document.uri}|$actualName"
        val owned = p.getStringSet("verified", emptySet()).orEmpty().toMutableSet()
        owned.add(identity)
        val registered = p.edit().putStringSet("verified", owned.toSet())
            .putLong("lastSuccess", time).commit()
        if (!registered) return Result(files, time, true)

        val warning = try {
            val others = directory.listFiles().filter { file ->
                val n = file.name
                file.isFile && n != null && n.startsWith("Lemuroid-auto-") &&
                    n.endsWith(".zip") && "${file.uri}|$n" in owned &&
                    file.uri != document.uri
            }.sortedByDescending { it.name }
            var failed = false
            for (old in others.drop(config.keep - 1)) {
                val key = "${old.uri}|${old.name}"
                if (old.delete()) owned.remove(key) else failed = true
            }
            if (!p.edit().putStringSet("verified", owned.toSet()).commit()) failed = true
            failed
        } catch (_: Exception) {
            true
        }
        return Result(files, time, warning)
    }
}
