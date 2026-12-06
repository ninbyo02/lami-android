package io.github.ninbyo02.denkenkeyboard

import android.content.Context
import android.content.SharedPreferences

enum class Notation { SYMBOLS, ASCII }

class KeyboardPreferences(context: Context) {
    private val values = context.getSharedPreferences("keyboard_options", Context.MODE_PRIVATE)

    var notation: Notation
        get() = if (values.getBoolean("ascii", false)) Notation.ASCII else Notation.SYMBOLS
        set(value) { values.edit().putBoolean("ascii", value == Notation.ASCII).apply() }

    var haptics: Boolean
        get() = values.getBoolean("haptics", true)
        set(value) { values.edit().putBoolean("haptics", value).apply() }

    fun register(listener: SharedPreferences.OnSharedPreferenceChangeListener) = values.registerOnSharedPreferenceChangeListener(listener)
    fun unregister(listener: SharedPreferences.OnSharedPreferenceChangeListener) = values.unregisterOnSharedPreferenceChangeListener(listener)
}
