package com.swordfish.lemuroid.lib.core

import com.swordfish.lemuroid.common.preferences.SharedPreferencesProvider
import com.swordfish.lemuroid.lib.library.CoreID
import java.security.MessageDigest
import com.swordfish.lemuroid.lib.library.SystemCoreConfig
import com.swordfish.lemuroid.lib.library.SystemID

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class CoreVariablesManager(
    private val sharedPreferences: SharedPreferencesProvider,
) {
    suspend fun getOptionsForCore(
        systemID: SystemID,
        systemCoreConfig: SystemCoreConfig,
        gameUri: String? = null,
        restoreInherited: Boolean = false,
    ): List<CoreVariable> = withContext(Dispatchers.IO) {
        val values = sharedPreferences.get().all
        val result = systemCoreConfig.defaultSettings.associate { it.key to it.value }.toMutableMap()
        val keys = (systemCoreConfig.exposedSettings + systemCoreConfig.exposedAdvancedSettings)
            .map { it.key }.distinct()
        for (key in keys) {
            readOption(values[computeSharedPreferenceKey(key, systemID.dbname)])?.let {
                result[key] = it
            }
            if (gameUri != null) {
                val gameKey = computeGamePreferenceKey(key, systemID.dbname, systemCoreConfig.coreID, gameUri)
                val localValue = readOption(values[gameKey])
                if (localValue != null && localValue != INHERIT_GLOBAL) {
                    result[key] = localValue
                } else if (restoreInherited && localValue == INHERIT_GLOBAL && key !in result) {
                    // A core default may not be listed in Lemuroid's defaultSettings.
                    // Use the native value captured before the first override in this game.
                    readOption(values[computeBaselineKey(gameKey)])?.let { result[key] = it }
                }
            }
        }
        result.map { CoreVariable(it.key, it.value) }
    }

    companion object {
        private const val RETRO_OPTION_PREFIX = "cv"
        const val INHERIT_GLOBAL = "__lemuroid_inherit_global__"

        fun computeGamePreferenceKey(
            variable: String,
            systemID: String,
            coreID: CoreID,
            gameUri: String,
        ): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(gameUri.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            return "cv_game_${systemID}_${coreID.libretroFileName}_${digest}_$variable"
        }

        fun computeBaselineKey(gamePreferenceKey: String): String = "baseline_$gamePreferenceKey"

        fun readOption(value: Any?): String? = when (value) {
            is Boolean -> if (value) "enabled" else "disabled"
            is String -> value
            else -> null
        }

        fun computeSharedPreferenceKey(
            retroVariableName: String,
            systemID: String,
        ): String = "${computeSharedPreferencesPrefix(systemID)}$retroVariableName"

        fun computeOriginalKey(
            sharedPreferencesKey: String,
            systemID: String,
        ): String = sharedPreferencesKey.replace(computeSharedPreferencesPrefix(systemID), "")

        private fun computeSharedPreferencesPrefix(systemID: String): String = "${RETRO_OPTION_PREFIX}_${systemID}_"
    }
}
