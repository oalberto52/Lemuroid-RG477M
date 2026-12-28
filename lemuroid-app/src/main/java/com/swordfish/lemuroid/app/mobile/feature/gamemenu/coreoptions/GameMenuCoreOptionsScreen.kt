package com.swordfish.lemuroid.app.mobile.feature.gamemenu.coreoptions

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.swordfish.lemuroid.R
import com.swordfish.lemuroid.app.mobile.feature.gamemenu.GameMenuActivity
import com.swordfish.lemuroid.app.shared.coreoptions.CoreOptionsPreferenceHelper
import com.swordfish.lemuroid.app.shared.coreoptions.LemuroidCoreOption
import com.swordfish.lemuroid.app.shared.settings.ControllerConfigsManager
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsGroup
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsList
import com.swordfish.lemuroid.app.utils.android.settings.LemuroidSettingsSwitch
import com.swordfish.lemuroid.app.utils.android.settings.booleanPreferenceState
import com.swordfish.lemuroid.app.utils.android.settings.indexPreferenceState
import com.swordfish.lemuroid.lib.core.CoreVariablesManager
import com.swordfish.lemuroid.lib.library.db.entity.Game
import com.swordfish.lemuroid.lib.library.SystemCoreConfig

@Composable
fun GameMenuCoreOptionsScreen(
    viewModel: GameMenuCoreOptionsViewModel,
    gameMenuRequest: GameMenuActivity.GameMenuRequest,
) {
    val context = LocalContext.current

    val connectedGamePads by viewModel.connectedGamePads.collectAsState(0)

    val allOptions =
        remember(gameMenuRequest) {
            gameMenuRequest.coreOptions + gameMenuRequest.advancedCoreOptions
        }

    val game = gameMenuRequest.game
    val config = gameMenuRequest.coreConfig
    val options = remember(allOptions) { allOptions.filter { it.getEntriesValues().isNotEmpty() } }
    var perGame by remember(game.fileUri) { mutableStateOf(true) }
    var ready by remember(gameMenuRequest) { mutableStateOf(false) }
    var revision by remember(gameMenuRequest) { mutableStateOf(0) }

    LaunchedEffect(gameMenuRequest) {
        CoreOptionsPreferenceHelper.rememberDefaults(context, game, config, options)
        ready = true
    }

    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
        if (ready && options.isNotEmpty()) {
            Row {
                TextButton(onClick = { perGame = true }, enabled = !perGame) {
                    Text(stringResource(R.string.core_profile_game))
                }
                TextButton(onClick = { perGame = false }, enabled = perGame) {
                    Text(stringResource(R.string.core_profile_global))
                }
            }
            LemuroidSettingsGroup(
                title = { Text(stringResource(if (perGame) R.string.core_profile_game else R.string.core_profile_global)) },
            ) {
                if (perGame) {
                    TextButton(onClick = {
                        CoreOptionsPreferenceHelper.resetGameOptions(context, game, config, options)
                        revision++
                    }) { Text(stringResource(R.string.core_profile_reset)) }
                }
                key(perGame, revision) {
                    CoreOptions(game, config, options, context, perGame)
                }
            }
        }
        ControllersOptions(gameMenuRequest, maxOf(1, connectedGamePads), context)
    }
}

@Composable
private fun CoreOptions(
    game: Game,
    config: SystemCoreConfig,
    coreOptions: List<LemuroidCoreOption>,
    context: Context,
    perGame: Boolean,
) {
    for (coreOption in coreOptions) {
        val values = coreOption.getEntriesValues()
        val globalValue = CoreOptionsPreferenceHelper.globalValue(context, coreOption, game, config)
        val globalKey = CoreVariablesManager.computeSharedPreferenceKey(coreOption.getKey(), game.systemId)
        if (perGame) {
            LemuroidSettingsList(
                title = { Text(text = coreOption.getDisplayName(context)) },
                items = listOf(stringResource(R.string.core_profile_inherit)) + coreOption.getEntries(context),
                state = indexPreferenceState(
                    CoreOptionsPreferenceHelper.gameKey(coreOption, game, config),
                    CoreVariablesManager.INHERIT_GLOBAL,
                    listOf(CoreVariablesManager.INHERIT_GLOBAL) + values,
                ),
            )
        } else if (values.toSet() == CoreOptionsPreferenceHelper.BOOLEAN_SET) {
            LemuroidSettingsSwitch(
                state = booleanPreferenceState(globalKey, globalValue == "enabled"),
                title = { Text(text = coreOption.getDisplayName(context)) },
            )
        } else {
            LemuroidSettingsList(
                title = { Text(text = coreOption.getDisplayName(context)) },
                items = coreOption.getEntries(context),
                state = indexPreferenceState(globalKey, globalValue, values),
            )
        }
    }
}

@Composable
private fun ControllersOptions(
    gameMenuRequest: GameMenuActivity.GameMenuRequest,
    connectedGamePads: Int,
    context: Context,
) {
    val controllers = gameMenuRequest.coreConfig.controllerConfigs

    val visibleControllers =
        (0 until connectedGamePads)
            .map { it to controllers[it] }
            .filter { (_, controllers) -> controllers != null && controllers.size >= 2 }

    if (visibleControllers.isEmpty()) {
        return
    }

    LemuroidSettingsGroup(
        title = { Text(text = stringResource(R.string.core_settings_category_controllers)) },
    ) {
        visibleControllers.forEach { (port, controllerConfigs) ->
            LemuroidSettingsList(
                title = { Text(text = context.getString(R.string.core_settings_controller, (port + 1).toString())) },
                items = controllerConfigs!!.map { stringResource(id = it.displayName) },
                state =
                    indexPreferenceState(
                        ControllerConfigsManager.getSharedPreferencesId(
                            gameMenuRequest.game.systemId,
                            gameMenuRequest.coreConfig.coreID,
                            port,
                        ),
                        controllerConfigs.map { it.name }.first(),
                        controllerConfigs.map { it.name },
                    ),
            )
        }
    }
}
