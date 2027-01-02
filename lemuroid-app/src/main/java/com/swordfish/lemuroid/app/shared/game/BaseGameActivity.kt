package com.swordfish.lemuroid.app.shared.game

import android.app.Activity
import android.app.ActivityOptions
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.swordfish.lemuroid.app.mobile.feature.game.GameActivity
import com.swordfish.lemuroid.app.mobile.feature.game.GameService
import com.swordfish.lemuroid.app.mobile.feature.settings.SettingsManager
import com.swordfish.lemuroid.app.mobile.feature.app.LemuroidApp
import com.swordfish.lemuroid.app.mobile.feature.app.LemuroidAppViewModel
import com.swordfish.lemuroid.app.shared.GameMenuContract
import com.swordfish.lemuroid.app.shared.ImmersiveActivity
import com.swordfish.lemuroid.app.shared.coreoptions.CoreOption
import com.swordfish.lemuroid.app.shared.coreoptions.LemuroidCoreOption
import com.swordfish.lemuroid.app.shared.game.viewmodel.GameViewModelSideEffects
import com.swordfish.lemuroid.app.shared.input.InputDeviceManager
import com.swordfish.lemuroid.app.shared.rumble.RumbleManager
import com.swordfish.lemuroid.app.shared.settings.ControllerConfigsManager
import com.swordfish.lemuroid.app.shared.settings.GameShortcut
import com.swordfish.lemuroid.app.shared.settings.GameShortcutType
import com.swordfish.lemuroid.app.tv.game.TVGameActivity
import com.swordfish.lemuroid.common.coroutines.launchOnState
import com.swordfish.lemuroid.common.displayToast
import com.swordfish.lemuroid.common.dump
import com.swordfish.lemuroid.common.kotlin.serializable
import com.swordfish.lemuroid.common.preferences.SharedPreferencesProvider
import com.swordfish.lemuroid.lib.core.CoreVariablesManager
import com.swordfish.lemuroid.lib.game.GameLoader
import com.swordfish.lemuroid.lib.library.ExposedSetting
import com.swordfish.lemuroid.lib.library.GameSystem
import com.swordfish.lemuroid.lib.library.SystemCoreConfig
import com.swordfish.lemuroid.lib.library.db.entity.Game
import com.swordfish.lemuroid.lib.saves.SavesManager
import com.swordfish.lemuroid.lib.saves.StatesManager
import com.swordfish.lemuroid.lib.saves.StatesPreviewManager
import com.swordfish.libretrodroid.session.LibretroDroidSession
import com.swordfish.libretrodroid.session.SessionState
import com.swordfish.touchinput.radial.sensors.TiltConfiguration
import javax.inject.Inject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber

abstract class BaseGameActivity : ImmersiveActivity() {
    protected lateinit var game: Game
    private lateinit var system: GameSystem
    protected lateinit var systemCoreConfig: SystemCoreConfig

    @Inject
    lateinit var settingsManager: SettingsManager

    @Inject
    lateinit var statesManager: StatesManager

    @Inject
    lateinit var savesManager: SavesManager

    @Inject
    lateinit var statesPreviewManager: StatesPreviewManager

    @Inject
    lateinit var coreVariablesManager: CoreVariablesManager

    @Inject
    lateinit var inputDeviceManager: InputDeviceManager

    @Inject
    lateinit var gameLoader: GameLoader

    @Inject
    lateinit var controllerConfigsManager: ControllerConfigsManager

    @Inject
    lateinit var rumbleManager: RumbleManager

    @Inject
    lateinit var sharedPreferences: SharedPreferencesProvider

    private lateinit var baseGameScreenViewModel: BaseGameScreenViewModel

    private val startGameTime = System.currentTimeMillis()
    private var finishTriggered = false
    private var primaryInputId: Int? = null
    private var activeShortcuts: List<GameShortcut> = emptyList()
    private val downShortcutKeys = linkedMapOf<Pair<Int, Int>, KeyEvent>()
    private val forwardedShortcutKeys = mutableSetOf<Pair<Int, Int>>()
    private val consumedShortcutKeys = mutableSetOf<Pair<Int, Int>>()
    private val reservedBackKeys = mutableSetOf<Pair<Int, Int>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setUpExceptionsHandler()
        GameService.startService(applicationContext, intent)
        game = intent.getSerializableExtra(EXTRA_GAME) as Game
        systemCoreConfig = intent.getSerializableExtra(EXTRA_SYSTEM_CORE_CONFIG) as SystemCoreConfig
        system = GameSystem.findById(game.systemId)

        val loadSave = intent.getBooleanExtra(EXTRA_LOAD_SAVE, false)

        val viewModel by viewModels<BaseGameScreenViewModel> {
            viewModelFactory {
                initializer {
                    BaseGameScreenViewModel(
                        applicationContext,
                        game,
                        settingsManager,
                        inputDeviceManager,
                        controllerConfigsManager,
                        system,
                        systemCoreConfig,
                        sharedPreferences,
                        savesManager,
                        statesManager,
                        statesPreviewManager,
                        coreVariablesManager,
                        rumbleManager,
                        gameLoader,
                        loadSave,
                    )
                }
            }
        }

        baseGameScreenViewModel = viewModel

        lifecycleScope.launch {
            inputDeviceManager.getGameShortcutsObservable().collect { shortcuts ->
                val primary = shortcuts.entries.firstOrNull()
                primaryInputId = primary?.key?.id
                activeShortcuts = primary?.value.orEmpty()
            }
        }

        setContent {
            LemuroidApp(
                viewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                    factory = LemuroidAppViewModel.Factory(applicationContext, sharedPreferences),
                ),
            ) {
                BaseGameScreen(viewModel = baseGameScreenViewModel) {
                    GameScreen(viewModel)
                }
            }
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    baseGameScreenViewModel.requestFinish()
                }
            },
        )

        registerLifecycleObservers()
        initialiseFlows()
    }

    private fun registerLifecycleObservers() {
        lifecycle.addObserver(baseGameScreenViewModel.tilt)
        lifecycle.addObserver(baseGameScreenViewModel.touchControls)
        lifecycle.addObserver(baseGameScreenViewModel.inputs)
        lifecycleScope.launch {
            baseGameScreenViewModel.state.first { it.session == SessionState.Initializing || it.session == SessionState.Ready }
            lifecycle.addObserver(
                object : DefaultLifecycleObserver {
                    override fun onResume(owner: LifecycleOwner) = LibretroDroidSession.start()

                    override fun onPause(owner: LifecycleOwner) = LibretroDroidSession.stop()
                },
            )
            launchOnState(Lifecycle.State.RESUMED) {
                baseGameScreenViewModel.updateCoreVariables()
                baseGameScreenViewModel.processRumbleEvents()
            }
        }
    }

    @Composable
    abstract fun GameScreen(viewModel: BaseGameScreenViewModel)

    private fun initialiseFlows() {
        launchOnState(Lifecycle.State.CREATED) {
            initializeViewModelsEffectsFlow()
        }
    }

    private fun setUpExceptionsHandler() {
        val appContext = applicationContext
        Thread.setDefaultUncaughtExceptionHandler { _, exception ->
            Timber.e(exception, "Handling java exception in BaseGameActivity")
            GameService.stopServiceAndExitProcess(appContext, exitCode = 1)
        }
    }

    private fun transformExposedSetting(
        exposedSetting: ExposedSetting,
        coreOptions: List<CoreOption>,
    ): LemuroidCoreOption? =
        coreOptions
            .firstOrNull { it.variable.key == exposedSetting.key }
            ?.let { LemuroidCoreOption(exposedSetting, it) }

    private suspend fun displayOptionsDialog(
        currentTiltConfiguration: TiltConfiguration,
        tiltConfigurations: List<TiltConfiguration>,
    ) {
        val currentState = baseGameScreenViewModel.state.value
        if (currentState.session != SessionState.Ready || currentState.busy) {
            return
        }

        val coreOptions = getCoreOptions()

        val options =
            systemCoreConfig.exposedSettings
                .mapNotNull { transformExposedSetting(it, coreOptions) }

        val advancedOptions =
            systemCoreConfig.exposedAdvancedSettings
                .mapNotNull { transformExposedSetting(it, coreOptions) }

        val intent =
            Intent(this, getDialogClass()).apply {
                this.putExtra(GameMenuContract.EXTRA_CORE_OPTIONS, options.toTypedArray())
                this.putExtra(GameMenuContract.EXTRA_ADVANCED_CORE_OPTIONS, advancedOptions.toTypedArray())
                this.putExtra(
                    GameMenuContract.EXTRA_CURRENT_DISK,
                    LibretroDroidSession.getCurrentDisk(),
                )
                this.putExtra(
                    GameMenuContract.EXTRA_DISKS,
                    LibretroDroidSession.getAvailableDisks(),
                )
                this.putExtra(GameMenuContract.EXTRA_GAME, game)
                this.putExtra(GameMenuContract.EXTRA_SYSTEM_CORE_CONFIG, systemCoreConfig)
                this.putExtra(
                    GameMenuContract.EXTRA_AUDIO_ENABLED,
                    LibretroDroidSession.audioEnabled,
                )
                this.putExtra(GameMenuContract.EXTRA_FAST_FORWARD_SUPPORTED, system.fastForwardSupport)
                this.putExtra(
                    GameMenuContract.EXTRA_FAST_FORWARD,
                    LibretroDroidSession.frameSpeed > 1,
                )
                this.putExtra(GameMenuContract.EXTRA_CURRENT_TILT_CONFIG, currentTiltConfiguration)
                // TODO PADS... Make sure to avoid passing this if a physical pad is connected.
                this.putExtra(GameMenuContract.EXTRA_TILT_ALL_CONFIGS, tiltConfigurations.toTypedArray())
            }
        startActivityForResult(intent, DIALOG_REQUEST)
        overrideMenuOpenTransition()
    }

    protected open fun overrideMenuOpenTransition() {
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    protected abstract fun getDialogClass(): Class<out Activity>

    private suspend fun getCoreOptions(): List<CoreOption> =
        LibretroDroidSession
            .getVariables()
            .mapNotNull {
                val coreOptionResult =
                    runCatching {
                        CoreOption.fromLibretroDroidVariable(it)
                    }
                coreOptionResult.getOrNull()
            }

    private suspend fun initializeViewModelsEffectsFlow() {
        baseGameScreenViewModel
            .getSideEffects()
            .collect {
                when (it) {
                    is GameViewModelSideEffects.UiEffect.ShowMenu ->
                        displayOptionsDialog(
                            it.currentTiltConfiguration,
                            it.tiltConfigurations,
                        )
                    is GameViewModelSideEffects.UiEffect.ShowToast -> displayToast(it.message)
                    is GameViewModelSideEffects.UiEffect.SuccessfulFinish -> performSuccessfulActivityFinish()
                    is GameViewModelSideEffects.UiEffect.FailureFinish -> performErrorFinish(it.message)
                    is GameViewModelSideEffects.UiEffect.SaveQuickSave -> performSaveQuickSave()
                    is GameViewModelSideEffects.UiEffect.LoadQuickSave -> performLoadQuickSave()
                    is GameViewModelSideEffects.UiEffect.ToggleFastForward -> performToggleFastForward()
                }
            }
    }

    private fun performSaveQuickSave() {
        baseGameScreenViewModel.saveQuickSave()
    }

    private fun performLoadQuickSave() {
        baseGameScreenViewModel.loadQuickSave()
    }

    private fun performToggleFastForward() {
        baseGameScreenViewModel.toggleFastForward()
    }

    private fun legacyDirectFastForward(): Boolean {
        val safeControllers = setOf(
            "GB", "NES", "SNES", "GBA", "GENESIS_3", "GENESIS_6",
            "ATARI2600", "ATARI7800", "SMS", "GG", "LYNX", "NGP",
            "PSP", "DESMUME", "MELONDS",
        )
        val controllers = systemCoreConfig.controllerConfigs.values.flatten()
        return controllers.isNotEmpty() && controllers.all { it.touchControllerID.name in safeControllers }
    }

    private fun runShortcut(type: GameShortcutType) {
        val state = baseGameScreenViewModel.state.value
        if (state.session != SessionState.Ready || state.busy) return
        when (type) {
            GameShortcutType.MENU -> baseGameScreenViewModel.inputs.requestShortcutMenu()
            GameShortcutType.QUICK_SAVE -> performSaveQuickSave()
            GameShortcutType.QUICK_LOAD -> performLoadQuickSave()
            GameShortcutType.TOGGLE_FAST_FORWARD ->
                if (system.fastForwardSupport) performToggleFastForward()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!::baseGameScreenViewModel.isInitialized) return super.dispatchKeyEvent(event)
        val key = event.keyCode
        val physical = event.deviceId to key

        if (event.action == KeyEvent.ACTION_UP) {
            downShortcutKeys.remove(physical)
            forwardedShortcutKeys.remove(physical)
            val reservedBack = reservedBackKeys.remove(physical)
            if (consumedShortcutKeys.remove(physical)) {
                if (reservedBack && !event.isCanceled) runShortcut(GameShortcutType.MENU)
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        if (physical in consumedShortcutKeys) return true
        if (event.repeatCount != 0) return super.dispatchKeyEvent(event)

        val specialKey = key == KeyEvent.KEYCODE_F10 || key == KeyEvent.KEYCODE_BACK
        val shortcuts = activeShortcuts.filter {
            it.type != GameShortcutType.TOGGLE_FAST_FORWARD || system.fastForwardSupport
        }
        val relevant = shortcuts.any { key in it.keys }
        if (event.deviceId != primaryInputId && !(specialKey && relevant)) {
            return super.dispatchKeyEvent(event)
        }
        if (!relevant) return super.dispatchKeyEvent(event)

        downShortcutKeys[physical] = KeyEvent(event)
        val available = downShortcutKeys.filterKeys { it !in consumedShortcutKeys || it in reservedBackKeys || it.second == KeyEvent.KEYCODE_F10 }
        val held = available.keys.map { it.second }.toSet()
        val matched = shortcuts
            .filter { key in it.keys && held.containsAll(it.keys) }
            .maxByOrNull { it.keys.size }
            ?: shortcuts.firstOrNull {
                it.legacyDirectFastForward && key == KeyEvent.KEYCODE_BUTTON_R2 &&
                    legacyDirectFastForward() &&
                    shortcuts.none { other -> other.type != it.type && key in other.keys }
            }

        if (matched != null) {
            val members = available.filterKeys { it.second in matched.keys }
            members.forEach { (member, original) ->
                // A normal modifier may already have reached the emulator. Release it once.
                if (forwardedShortcutKeys.remove(member)) {
                    baseGameScreenViewModel.sendKeyEvent(
                        original.keyCode, KeyEvent.changeAction(original, KeyEvent.ACTION_UP),
                    )
                }
                consumedShortcutKeys.add(member)
                reservedBackKeys.remove(member)
            }
            consumedShortcutKeys.add(physical)
            runShortcut(matched.type)
            return true
        }

        // F10 is a dedicated modifier. BACK can act as a modifier and still open the menu
        // when released alone, so the original escape route remains available.
        if (key == KeyEvent.KEYCODE_F10 || key == KeyEvent.KEYCODE_BACK) {
            consumedShortcutKeys.add(physical)
            if (key == KeyEvent.KEYCODE_BACK) reservedBackKeys.add(physical)
            return true
        }
        val handled = super.dispatchKeyEvent(event)
        if (handled) forwardedShortcutKeys.add(physical)
        return handled
    }

    override fun onPause() {
        downShortcutKeys.forEach { (physical, event) ->
            if (physical in forwardedShortcutKeys) {
                baseGameScreenViewModel.sendKeyEvent(
                    event.keyCode, KeyEvent.changeAction(event, KeyEvent.ACTION_UP),
                )
            }
        }
        downShortcutKeys.clear()
        forwardedShortcutKeys.clear()
        consumedShortcutKeys.clear()
        reservedBackKeys.clear()
        super.onPause()
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val handled = baseGameScreenViewModel.sendMotionEvent(event)
        if (handled) {
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onKeyDown(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean {
        val handled = baseGameScreenViewModel.sendKeyEvent(keyCode, event)
        if (handled) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean {
        val handled = baseGameScreenViewModel.sendKeyEvent(keyCode, event)
        if (handled) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun performSuccessfulActivityFinish() {
        val resultIntent =
            Intent().apply {
                putExtra(PLAY_GAME_RESULT_SESSION_DURATION, System.currentTimeMillis() - startGameTime)
                putExtra(PLAY_GAME_RESULT_GAME, intent.getSerializableExtra(EXTRA_GAME))
                putExtra(PLAY_GAME_RESULT_LEANBACK, intent.getBooleanExtra(EXTRA_LEANBACK, false))
            }

        setResult(RESULT_OK, resultIntent)
        finishAndExitProcess()
    }

    private fun performErrorFinish(message: String) {
        val resultIntent =
            Intent().apply {
                putExtra(PLAY_GAME_RESULT_ERROR, message)
            }

        setResult(RESULT_ERROR, resultIntent)
        finishAndExitProcess()
    }

    private fun finishAndExitProcess() {
        onFinishTriggered()
        finish()
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    open fun onFinishTriggered() {
        finishTriggered = true
    }

    override fun onStop() {
        if (!finishTriggered && !isFinishing && !isChangingConfigurations) {
            baseGameScreenViewModel.requestBackgroundSave()
        }
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!isChangingConfigurations) {
            GameService.requestTermination()
        }
    }

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == DIALOG_REQUEST) {
            Timber.i("Game menu dialog response: ${data?.extras.dump()}")
            if (data?.getBooleanExtra(GameMenuContract.RESULT_RESET, false) == true) {
                baseGameScreenViewModel.reset()
            }
            if (data?.hasExtra(GameMenuContract.RESULT_SAVE) == true) {
                baseGameScreenViewModel.saveSlot(data.getIntExtra(GameMenuContract.RESULT_SAVE, 0))
            }
            if (data?.hasExtra(GameMenuContract.RESULT_LOAD) == true) {
                baseGameScreenViewModel.loadSlot(data.getIntExtra(GameMenuContract.RESULT_LOAD, 0))
            }
            if (data?.getBooleanExtra(GameMenuContract.RESULT_QUIT, false) == true) {
                baseGameScreenViewModel.requestFinish()
            }
            if (data?.hasExtra(GameMenuContract.RESULT_CHANGE_DISK) == true) {
                val index = data.getIntExtra(GameMenuContract.RESULT_CHANGE_DISK, 0)
                lifecycleScope.launch { LibretroDroidSession.changeDisk(index) }
            }
            if (data?.hasExtra(GameMenuContract.RESULT_ENABLE_AUDIO) == true) {
                LibretroDroidSession.audioEnabled =
                    data.getBooleanExtra(
                        GameMenuContract.RESULT_ENABLE_AUDIO,
                        true,
                    )
            }
            if (data?.hasExtra(GameMenuContract.RESULT_ENABLE_FAST_FORWARD) == true) {
                val fastForwardEnabled =
                    data.getBooleanExtra(
                        GameMenuContract.RESULT_ENABLE_FAST_FORWARD,
                        false,
                    )
                LibretroDroidSession.frameSpeed = if (fastForwardEnabled) 2 else 1
            }
            if (data?.getBooleanExtra(GameMenuContract.RESULT_EDIT_TOUCH_CONTROLS, false) == true) {
                baseGameScreenViewModel.showEditControls(true)
            }
            if (data?.hasExtra(GameMenuContract.RESULT_CHANGE_TILT_CONFIG) == true) {
                val tiltConfig = data.serializable<TiltConfiguration>(GameMenuContract.RESULT_CHANGE_TILT_CONFIG)
                baseGameScreenViewModel.changeTiltConfiguration(tiltConfig!!)
            }
        }
    }

    companion object {
        const val DIALOG_REQUEST = 100

        private const val EXTRA_GAME = "GAME"
        private const val EXTRA_LOAD_SAVE = "LOAD_SAVE"
        private const val EXTRA_LEANBACK = "LEANBACK"
        private const val EXTRA_SYSTEM_CORE_CONFIG = "EXTRA_SYSTEM_CORE_CONFIG"

        const val REQUEST_PLAY_GAME = 1001
        const val PLAY_GAME_RESULT_SESSION_DURATION = "PLAY_GAME_RESULT_SESSION_DURATION"
        const val PLAY_GAME_RESULT_GAME = "PLAY_GAME_RESULT_GAME"
        const val PLAY_GAME_RESULT_LEANBACK = "PLAY_GAME_RESULT_LEANBACK"
        const val PLAY_GAME_RESULT_ERROR = "PLAY_GAME_RESULT_ERROR"

        const val RESULT_ERROR = Activity.RESULT_FIRST_USER + 2
        const val RESULT_UNEXPECTED_ERROR = Activity.RESULT_FIRST_USER + 3

        fun launchGame(
            activity: Activity,
            systemCoreConfig: SystemCoreConfig,
            game: Game,
            loadSave: Boolean,
            useLeanback: Boolean,
        ) {
            val gameActivity =
                if (useLeanback) {
                    TVGameActivity::class.java
                } else {
                    GameActivity::class.java
                }
            activity.startActivityForResult(
                Intent(activity, gameActivity).apply {
                    putExtra(EXTRA_GAME, game)
                    putExtra(EXTRA_LOAD_SAVE, loadSave)
                    putExtra(EXTRA_LEANBACK, useLeanback)
                    putExtra(EXTRA_SYSTEM_CORE_CONFIG, systemCoreConfig)
                },
                REQUEST_PLAY_GAME,
                ActivityOptions
                    .makeCustomAnimation(
                        activity,
                        android.R.anim.fade_in,
                        android.R.anim.fade_out,
                    ).toBundle(),
            )
        }
    }
}
