package com.swordfish.lemuroid.app.mobile.feature.settings.general

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import com.swordfish.lemuroid.R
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

    // The busy flag also covers manual export/restore and is checked by MainActivity.
    fun tryBegin(): Boolean = _busy.compareAndSet(false, true)
    fun end() { _busy.value = false }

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

    fun afterGame(context: Context) = start(context, force = false) {
        DriveAutomaticBackupManager.afterGame(context.applicationContext)
    }
    fun runNow(context: Context) = start(context, force = true)

    private fun start(context: Context, force: Boolean, after: (() -> Unit)? = null) {
        val app = context.applicationContext
        initialize(app)
        val config = state.value
        if (config.folder == null) {
            after?.invoke()
            return
        }
        val now = System.currentTimeMillis()
        val due = config.lastSuccess <= 0 || now < config.lastSuccess ||
            now - config.lastSuccess >= config.intervalHours * 60L * 60L * 1000L
        if (!force && (!config.enabled || !due)) {
            after?.invoke()
            return
        }
        if (!tryBegin()) return
        _state.value = config.copy(message = null)
        scope.launch {
            try {
                // The game activity has returned RESULT_OK; leave time for its teardown.
                if (!force) delay(1000)
                val result = withContext(Dispatchers.IO) { create(app, config) }
                val message = app.getString(
                    if (result.cleanupWarning) R.string.settings_auto_backup_cleanup_warning
                    else R.string.settings_auto_backup_done,
                    result.files,
                )
                _state.value = state.value.copy(lastSuccess = result.time, message = message)
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                fail(app, e)
            } finally {
                end()
                after?.invoke()
            }
        }
    }

    private fun fail(context: Context, e: Exception) {
        val message = context.getString(R.string.settings_backup_error, e.message ?: e.javaClass.simpleName)
        _state.value = state.value.copy(message = message)
        Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
    }

    private data class Result(val files: Int, val time: Long, val cleanupWarning: Boolean)

    private fun create(context: Context, config: State): Result {
        val directory = DocumentFile.fromTreeUri(context, Uri.parse(checkNotNull(config.folder)))
            ?: error("Backup folder not available")
        check(directory.isDirectory && directory.canWrite()) { "Backup folder is not writable" }
        val p = prefs(context)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(Date())
        val name = "Lemuroid-auto-$stamp-${UUID.randomUUID()}.zip"
        val document = directory.createFile("application/zip", name)
            ?: error("Cannot create backup file")
        val files = try {
            SaveBackupManager(context).export(document.uri, verify = true)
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
