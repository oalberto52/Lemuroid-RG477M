package com.swordfish.lemuroid.app.mobile.feature.input

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.stringResource
import com.swordfish.lemuroid.R
import com.swordfish.lemuroid.app.mobile.shared.compose.ui.LemuroidAlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.remember
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import com.swordfish.lemuroid.app.mobile.feature.app.LemuroidApp
import com.swordfish.lemuroid.app.mobile.feature.app.LemuroidAppViewModel
import com.swordfish.lemuroid.app.shared.input.InputDeviceManager
import com.swordfish.lemuroid.app.shared.input.ShortcutBindingUpdater
import com.swordfish.lemuroid.common.preferences.SharedPreferencesProvider
import com.swordfish.lemuroid.lib.android.RetrogradeActivity
import timber.log.Timber
import javax.inject.Inject

class GamePadShortcutBindingActivity : RetrogradeActivity() {
    @Inject
    lateinit var sharedPreferences: SharedPreferencesProvider

    @Inject
    lateinit var inputDeviceManager: InputDeviceManager

    private lateinit var shortcutBindingUpdater: ShortcutBindingUpdater

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        shortcutBindingUpdater = ShortcutBindingUpdater(inputDeviceManager, intent)

        setContent {
            LemuroidApp(
                viewModel = androidx.lifecycle.viewmodel.compose.viewModel(
                    factory = LemuroidAppViewModel.Factory(applicationContext, sharedPreferences),
                ),
            ) {
                val focusRequester = remember { FocusRequester() }

                LemuroidAlertDialog(
                    modifier =
                        Modifier
                            .onPreviewKeyEvent {
                                val handled = shortcutBindingUpdater.handleKeyEvent(it.nativeKeyEvent, this@GamePadShortcutBindingActivity)
                                if (shortcutBindingUpdater.completed) finish()
                                handled
                            }
                            .focusRequester(focusRequester)
                            .focusable()
                            .onGloballyPositioned { focusRequester.requestFocus() },
                    title = { Text(text = shortcutBindingUpdater.getTitle(applicationContext)) },
                    text = {
                        Column {
                            Text(text = shortcutBindingUpdater.getMessage(applicationContext))
                            TextButton(onClick = {
                                shortcutBindingUpdater.disable()
                                finish()
                            }) { Text(stringResource(R.string.he_shortcut_disable)) }
                            TextButton(onClick = {
                                if (shortcutBindingUpdater.reset(this@GamePadShortcutBindingActivity)) finish()
                            }) { Text(stringResource(R.string.he_shortcut_reset)) }
                        }
                    },
                    onDismissRequest = { finish() },
                    confirmButton = {
                        TextButton(onClick = { finish() }) { Text(stringResource(android.R.string.cancel)) }
                    },
                )
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!::shortcutBindingUpdater.isInitialized) return super.dispatchKeyEvent(event)
        if (shortcutBindingUpdater.handleKeyEvent(event, this)) {
            if (shortcutBindingUpdater.completed) finish()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    @dagger.Module
    abstract class Module
}
