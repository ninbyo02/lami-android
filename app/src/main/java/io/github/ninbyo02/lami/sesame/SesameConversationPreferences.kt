package io.github.ninbyo02.lami.sesame

import android.content.Context

/** This permission is for a specific registration; it never authorizes an unlock. */
internal class SesameConversationPreferences(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        "sesame_conversation", Context.MODE_PRIVATE,
    )

    fun skipsLockConfirmation(registration: SesameRegistration): Boolean =
        registration.canOperate &&
            preferences.getBoolean("skip_lock_confirmation", false) &&
            preferences.getString("lock_registration", null) == registrationScope(registration)

    fun setSkipLockConfirmation(registration: SesameRegistration, enabled: Boolean) {
        preferences.edit()
            .putBoolean("skip_lock_confirmation", enabled && registration.canOperate)
            .putString("lock_registration", registrationScope(registration))
            .apply()
    }

    private fun registrationScope(registration: SesameRegistration): String =
        registration.deviceId + ":" + registration.revision
}
