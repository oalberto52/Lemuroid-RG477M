package com.swordfish.lemuroid.app.mobile.feature.settings.general

import android.accounts.Account
import android.content.Context
import android.widget.Toast
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.UserRecoverableAuthException
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.common.api.Scope
import com.swordfish.lemuroid.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.security.MessageDigest

internal object DriveAutomaticBackupManager {
    private const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.file"
    private val intervals = listOf(0, 6, 12, 24, 72)
    private val limits = listOf(3, 5, 10, 20)

    data class State(
        val enabled: Boolean = false,
        val intervalHours: Int = 0,
        val limit: Int = 5,
        val lastSuccess: Long = 0,
        val message: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()
    private var initialized = false
    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("lemuroid_drive_auto_v1", Context.MODE_PRIVATE)

    private fun account(context: Context): Account? = try {
        val last = GoogleSignIn.getLastSignedInAccount(context)
        if (last != null && GoogleSignIn.hasPermissions(last, Scope(DRIVE_SCOPE))) last.account else null
    } catch (e: Exception) {
        null
    }

    private fun key(account: Account): String = MessageDigest.getInstance("SHA-256")
        .digest(account.name.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    fun initialize(context: Context) {
        if (initialized) return
        val p = prefs(context)
        val bound = p.getString("account", null)
        _state.value = State(
            enabled = p.getBoolean("enabled", false) && bound != null,
            intervalHours = p.getInt("interval", 0).takeIf { it in intervals } ?: 0,
            limit = p.getInt("limit", 5).takeIf { it in limits } ?: 5,
            lastSuccess = bound?.let { p.getLong("success_$it", 0L) } ?: 0L,
        )
        initialized = true
    }

    fun disconnect(context: Context) {
        initialize(context)
        prefs(context).edit().putBoolean("enabled", false).remove("account").apply()
        _state.value = state.value.copy(enabled = false, lastSuccess = 0, message = null)
    }

    fun toggle(context: Context) {
        initialize(context)
        if (AutomaticBackupManager.busy.value) return
        val p = prefs(context)
        if (state.value.enabled) {
            p.edit().putBoolean("enabled", false).apply()
            _state.value = state.value.copy(enabled = false, message = null)
            return
        }
        val current = account(context)
        if (current == null) {
            report(context, context.getString(R.string.settings_drive_auto_connect))
            return
        }
        val bound = key(current)
        p.edit().putString("account", bound).putBoolean("enabled", true)
            .remove("check_$bound").apply()
        _state.value = state.value.copy(
            enabled = true, lastSuccess = p.getLong("success_$bound", 0L), message = null,
        )
    }

    fun nextInterval(context: Context) {
        initialize(context)
        if (AutomaticBackupManager.busy.value) return
        val next = intervals[(intervals.indexOf(state.value.intervalHours) + 1) % intervals.size]
        prefs(context).edit().putInt("interval", next).apply()
        _state.value = state.value.copy(intervalHours = next)
    }

    fun nextLimit(context: Context) {
        initialize(context)
        if (AutomaticBackupManager.busy.value) return
        val next = limits[(limits.indexOf(state.value.limit) + 1) % limits.size]
        prefs(context).edit().putInt("limit", next).apply()
        _state.value = state.value.copy(limit = next)
    }

    fun afterGame(context: Context) = AutomaticBackupManager.enqueueDrive(context, force = false)
    fun runNow(context: Context) = AutomaticBackupManager.enqueueDrive(context, force = true)

    private fun report(context: Context, message: String, toast: Boolean = true) {
        _state.value = state.value.copy(message = message)
        if (toast) Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
    }

    data class Plan(val account: Account, val bound: String, val force: Boolean)

    // Called only on the main thread; account identity is pinned to the captured snapshot.
    fun prepare(context: Context, force: Boolean): Plan? {
        val app = context.applicationContext
        initialize(app)
        val config = state.value
        if (!config.enabled) return null
        val p = prefs(app)
        val current = account(app)
        val bound = current?.let(::key)
        if (current == null || bound == null || bound != p.getString("account", null)) {
            disconnect(app)
            report(app, app.getString(R.string.settings_drive_auto_connect))
            return null
        }
        val lastCheck = p.getLong("check_$bound", 0L)
        val now = System.currentTimeMillis()
        if (!force && config.intervalHours > 0 && lastCheck > 0 && now >= lastCheck &&
            now - lastCheck < config.intervalHours * 3600000L) return null
        return Plan(current, bound, force)
    }

    fun captureFailed(context: Context, e: Exception) {
        report(context, context.getString(R.string.settings_backup_error, e.javaClass.simpleName))
    }

    suspend fun process(context: Context, snapshot: SaveBackupManager.Snapshot, captured: Plan) {
        val app = context.applicationContext
        val plan = prepare(app, captured.force) ?: return
        // A delayed archive must never be uploaded into a different Google account.
        if (plan.bound != captured.bound || plan.account != captured.account) return
        val config = state.value
        val p = prefs(app)
        val bound = plan.bound
        _state.value = config.copy(message = app.getString(R.string.settings_drive_auto_checking))
        try {
            val result = withContext(Dispatchers.IO) {
                val token = GoogleAuthUtil.getToken(app, plan.account, "oauth2:$DRIVE_SCOPE")
                check(token.isNotBlank()) { "No Drive access token" }
                DriveBackupManager(app).uploadAutomatic(
                    token, snapshot.archive, p.getString("fingerprint_$bound", null), config.limit,
                )
            }
            when {
                result.limitReached -> {
                    p.edit().putLong("check_$bound", System.currentTimeMillis()).apply()
                    report(app, app.getString(R.string.settings_drive_auto_full, config.limit))
                }
                result.uploaded != null -> {
                    val time = System.currentTimeMillis()
                    p.edit().putString("fingerprint_$bound", result.fingerprint)
                        .putLong("success_$bound", time).putLong("check_$bound", time).apply()
                    _state.value = state.value.copy(lastSuccess = time)
                    report(app, app.getString(R.string.settings_drive_auto_done))
                }
                else -> {
                    p.edit().putLong("check_$bound", System.currentTimeMillis()).apply()
                    report(app, app.getString(R.string.settings_drive_auto_unchanged), captured.force)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UserRecoverableAuthException) {
            disconnect(app)
            report(app, app.getString(R.string.settings_drive_auto_connect))
        } catch (e: Exception) {
            val detail = e.message?.takeIf { it.matches(Regex("Google Drive HTTP [0-9]{3}")) }
                ?: e.javaClass.simpleName
            report(app, app.getString(R.string.settings_backup_error, detail))
        }
    }
}
