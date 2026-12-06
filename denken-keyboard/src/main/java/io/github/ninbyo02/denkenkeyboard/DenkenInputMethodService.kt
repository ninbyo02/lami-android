package io.github.ninbyo02.denkenkeyboard

import android.content.Intent
import android.inputmethodservice.InputMethodService
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager

class DenkenInputMethodService : InputMethodService() {
    private lateinit var preferences: KeyboardPreferences
    private var keyboard: DenkenKeyboardView? = null

    override fun onCreate() {
        super.onCreate()
        preferences = KeyboardPreferences(this)
    }

    override fun onEvaluateFullscreenMode() = false

    override fun onCreateInputView(): View = DenkenKeyboardView(
        this, preferences,
        onKey = { key ->
            currentInputConnection?.let { connection ->
                val editor = MathInputEditor(connection)
                when (key.action) {
                    KeyAction.INSERT -> editor.insert(key.insertion(preferences.notation))
                    KeyAction.BACKSPACE -> editor.backspace()
                    KeyAction.LEFT -> editor.moveCursor(-1)
                    KeyAction.RIGHT -> editor.moveCursor(1)
                    KeyAction.SHIFT -> Unit
                }
            }
        },
        onPicker = { getSystemService(InputMethodManager::class.java).showInputMethodPicker() },
        onSettings = {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        },
        onHide = { requestHideSelf(0) },
        onSwitchKeyboard = { switchKeyboard() },
    ).also { keyboard = it }

    private fun switchKeyboard() {
        val manager = getSystemService(InputMethodManager::class.java)
        val switched = if (android.os.Build.VERSION.SDK_INT >= 28) {
            switchToPreviousInputMethod() || switchToNextInputMethod(false)
        } else {
            val token = window.window?.attributes?.token
            @Suppress("DEPRECATION")
            token != null && (manager.switchToLastInputMethod(token) || manager.switchToNextInputMethod(token, false))
        }
        if (!switched) manager.showInputMethodPicker()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        if (restarting) keyboard?.refresh() else keyboard?.reset()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        keyboard?.stopRepeating()
        super.onFinishInputView(finishingInput)
    }
}
