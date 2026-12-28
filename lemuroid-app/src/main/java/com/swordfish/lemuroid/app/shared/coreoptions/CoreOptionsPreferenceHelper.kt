package com.swordfish.lemuroid.app.shared.coreoptions

import android.content.Context
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreference
import com.swordfish.lemuroid.R
import com.swordfish.lemuroid.app.shared.settings.ControllerConfigsManager
import com.swordfish.lemuroid.lib.controller.ControllerConfig
import com.swordfish.lemuroid.lib.core.CoreVariablesManager
import com.swordfish.lemuroid.lib.library.CoreID
import com.swordfish.lemuroid.lib.library.SystemCoreConfig
import com.swordfish.lemuroid.lib.library.db.entity.Game
import com.swordfish.lemuroid.lib.preferences.SharedPreferencesHelper

object CoreOptionsPreferenceHelper {
    val BOOLEAN_SET = setOf("enabled", "disabled")

    fun rememberDefaults(
        context: Context,
        game: Game,
        config: SystemCoreConfig,
        options: List<LemuroidCoreOption>,
    ) {
        val preferences = SharedPreferencesHelper.getSharedPreferences(context)
        val all = preferences.all
        val editor = preferences.edit()
        for (option in options) {
            val key = gameKey(option, game, config)
            val global = CoreVariablesManager.computeSharedPreferenceKey(option.getKey(), game.systemId)
            val local = CoreVariablesManager.readOption(all[key])
            val baselineKey = CoreVariablesManager.computeBaselineKey(key)
            if (global !in all && baselineKey !in all &&
                (local == null || local == CoreVariablesManager.INHERIT_GLOBAL)
            ) {
                editor.putString(baselineKey, option.getCurrentValue())
            }
        }
        editor.apply()
    }

    fun gameKey(option: LemuroidCoreOption, game: Game, config: SystemCoreConfig): String =
        CoreVariablesManager.computeGamePreferenceKey(option.getKey(), game.systemId, config.coreID, game.fileUri)

    fun globalValue(
        context: Context,
        option: LemuroidCoreOption,
        game: Game,
        config: SystemCoreConfig,
    ): String {
        val all = SharedPreferencesHelper.getSharedPreferences(context).all
        val key = CoreVariablesManager.computeSharedPreferenceKey(option.getKey(), game.systemId)
        val baseline = CoreVariablesManager.computeBaselineKey(gameKey(option, game, config))
        val value = CoreVariablesManager.readOption(all[key])
            ?: config.defaultSettings.firstOrNull { it.key == option.getKey() }?.value
            ?: CoreVariablesManager.readOption(all[baseline])
            ?: option.getCurrentValue()
        return value.takeIf { it in option.getEntriesValues() } ?: option.getEntriesValues().first()
    }

    fun resetGameOptions(
        context: Context,
        game: Game,
        config: SystemCoreConfig,
        options: List<LemuroidCoreOption>,
    ) {
        val editor = SharedPreferencesHelper.getSharedPreferences(context).edit()
        for (option in options) {
            editor.putString(gameKey(option, game, config), CoreVariablesManager.INHERIT_GLOBAL)
        }
        editor.apply()
    }

    fun addPreferences(
        preferenceScreen: PreferenceScreen,
        game: Game,
        config: SystemCoreConfig,
        baseOptions: List<LemuroidCoreOption>,
        advancedOptions: List<LemuroidCoreOption>,
    ) {
        val options = (baseOptions + advancedOptions).filter { it.getEntriesValues().isNotEmpty() }
        if (options.isEmpty()) return
        val context = preferenceScreen.context
        rememberDefaults(context, game, config, options)

        val localCategory = createCategory(context, preferenceScreen, context.getString(R.string.core_profile_game))
        val gamePreferences = options.map { option ->
            ListPreference(context).apply {
                key = gameKey(option, game, config)
                title = option.getDisplayName(context)
                entries = (listOf(context.getString(R.string.core_profile_inherit)) + option.getEntries(context)).toTypedArray()
                entryValues = (listOf(CoreVariablesManager.INHERIT_GLOBAL) + option.getEntriesValues()).toTypedArray()
                setDefaultValue(CoreVariablesManager.INHERIT_GLOBAL)
                summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                isIconSpaceReserved = false
            }.also { localCategory.addPreference(it) }
        }
        localCategory.addPreference(Preference(context).apply {
            title = context.getString(R.string.core_profile_reset)
            isIconSpaceReserved = false
            setOnPreferenceClickListener {
                resetGameOptions(context, game, config, options)
                gamePreferences.forEach { it.value = CoreVariablesManager.INHERIT_GLOBAL }
                true
            }
        })

        val globalCategory = createCategory(context, preferenceScreen, context.getString(R.string.core_profile_global))
        options.forEach { option ->
            globalCategory.addPreference(convertToPreference(context, option, game, config))
        }
    }

    fun addControllers(
        preferenceScreen: PreferenceScreen,
        systemID: String,
        coreID: CoreID,
        connectedGamePads: Int,
        controllers: Map<Int, List<ControllerConfig>>,
    ) {
        val visibleControllers =
            (0 until connectedGamePads)
                .map { it to controllers[it] }
                .filter { (_, controllers) -> controllers != null && controllers.size >= 2 }

        if (visibleControllers.isEmpty()) {
            return
        }

        val context = preferenceScreen.context
        val title = context.getString(R.string.core_settings_category_controllers)
        val category = createCategory(context, preferenceScreen, title)

        visibleControllers
            .forEach { (port, controllers) ->
                val preference = buildControllerPreference(context, systemID, coreID, port, controllers!!)
                category.addPreference(preference)
            }
    }

    private fun convertToPreference(
        context: Context,
        option: LemuroidCoreOption,
        game: Game,
        config: SystemCoreConfig,
    ): Preference =
        if (option.getEntriesValues().toSet() == BOOLEAN_SET) {
            SwitchPreference(context).apply {
                key = CoreVariablesManager.computeSharedPreferenceKey(option.getKey(), game.systemId)
                title = option.getDisplayName(context)
                setDefaultValue(globalValue(context, option, game, config) == "enabled")
                isIconSpaceReserved = false
            }
        } else {
            ListPreference(context).apply {
                key = CoreVariablesManager.computeSharedPreferenceKey(option.getKey(), game.systemId)
                title = option.getDisplayName(context)
                entries = option.getEntries(context).toTypedArray()
                entryValues = option.getEntriesValues().toTypedArray()
                setDefaultValue(globalValue(context, option, game, config))
                summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
                isIconSpaceReserved = false
            }
        }

    private fun buildControllerPreference(
        context: Context,
        systemID: String,
        coreID: CoreID,
        port: Int,
        controllerConfigs: List<ControllerConfig>,
    ): Preference {
        val preference = ListPreference(context)
        preference.key = ControllerConfigsManager.getSharedPreferencesId(systemID, coreID, port)
        preference.title = context.getString(R.string.core_settings_controller, (port + 1).toString())
        preference.entries = controllerConfigs.map { context.getString(it.displayName) }.toTypedArray()
        preference.entryValues = controllerConfigs.map { it.name }.toTypedArray()
        preference.summaryProvider = ListPreference.SimpleSummaryProvider.getInstance()
        preference.isIconSpaceReserved = false
        preference.setDefaultValue(controllerConfigs.map { it.name }.first())
        return preference
    }

    private fun createCategory(
        context: Context,
        preferenceScreen: PreferenceScreen,
        title: String,
    ): PreferenceCategory {
        val category = PreferenceCategory(context)
        preferenceScreen.addPreference(category)
        category.title = title
        category.isIconSpaceReserved = false
        return category
    }
}
