package com.swordfish.lemuroid.app.shared.input

import android.content.Context
import android.content.Intent
import android.view.InputDevice
import android.view.KeyEvent
import android.widget.Toast
import com.swordfish.lemuroid.R
import com.swordfish.lemuroid.app.shared.settings.GameShortcutType
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.runBlocking

@OptIn(DelicateCoroutinesApi::class)
class ShortcutBindingUpdater(
    private val inputDeviceManager: InputDeviceManager,
    intent: Intent,
) {
    val extras = parseExtras(intent)

    private val pressed = linkedSetOf<Int>()
    private val captured = linkedSetOf<Int>()
    var completed = false
        private set

    fun getTitle(context: Context): String =
        context.getString(R.string.shortcut_binding_update_title, extras.shortcutType.displayName())

    fun getMessage(context: Context): String =
        context.getString(R.string.he_shortcut_capture, extras.device.name)

    fun handleKeyEvent(event: KeyEvent, context: Context): Boolean {
        if (completed) return true
        val key = event.keyCode
        val device = event.device ?: return false
        val isSystemKey = key == KeyEvent.KEYCODE_F10 || key == KeyEvent.KEYCODE_BACK
        if (device.descriptor != extras.device.descriptor && !isSystemKey) return false
        if (key == KeyEvent.KEYCODE_UNKNOWN) return false

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0 && pressed.add(key)) captured.add(key)
                if (captured.size > 2) {
                    pressed.clear()
                    captured.clear()
                    Toast.makeText(context, R.string.he_shortcut_two_max, Toast.LENGTH_SHORT).show()
                }
                return true
            }
            KeyEvent.ACTION_UP -> {
                if (!pressed.remove(key)) return true
                if (pressed.isNotEmpty()) return true
                val keys = captured.toList()
                captured.clear()
                if (keys.isEmpty()) return true
                if (event.isCanceled) return true
                completed = runBlocking {
                    inputDeviceManager.updateShortcutBinding(
                        extras.device, extras.shortcutType,
                        Pair(InputKey(keys.first()), InputKey(keys.last())),
                    )
                }
                if (!completed) showConflict(context)
                return true
            }
            else -> return false
        }
    }

    fun disable() {
        runBlocking { inputDeviceManager.disableShortcut(extras.device, extras.shortcutType) }
        completed = true
    }

    fun reset(context: Context): Boolean {
        completed = runBlocking { inputDeviceManager.resetShortcut(extras.device, extras.shortcutType) }
        if (!completed) showConflict(context)
        return completed
    }

    private fun showConflict(context: Context) {
        Toast.makeText(context, R.string.he_shortcut_conflict, Toast.LENGTH_LONG).show()
    }

    private fun parseExtras(intent: Intent): IntentExtras {
        val device =
            intent.extras?.getParcelable<InputDevice>(REQUEST_DEVICE)
                ?: throw IllegalArgumentException("REQUEST_DEVICE has not been passed")

        val shortcutType =
            intent.extras?.getString(REQUEST_SHORTCUT_TYPE)
                ?: throw IllegalArgumentException("REQUEST_SHORTCUT_TYPE has not been passed")

        return IntentExtras(device, GameShortcutType.valueOf(shortcutType))
    }

    data class IntentExtras(
        val device: InputDevice,
        val shortcutType: GameShortcutType,
    )

    companion object {
        const val REQUEST_DEVICE = "REQUEST_DEVICE"
        const val REQUEST_SHORTCUT_TYPE = "REQUEST_SHORTCUT_TYPE"
    }
}
