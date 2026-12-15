package io.github.ninbyo02.lami.sesame

import android.content.Context
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class SesameConversationPreferencesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val registration = SesameRegistration(
        "玄関", "12345678-1234-1234-1234-123456789ABC", "revision-one", true,
    )

    @Before fun reset() {
        context.getSharedPreferences("sesame_conversation", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun confirmationIsRequiredUntilTheUserOptsInForThisRegistration() {
        val preferences = SesameConversationPreferences(context)
        assertFalse(preferences.skipsLockConfirmation(registration))
        preferences.setSkipLockConfirmation(registration, true)
        assertTrue(SesameConversationPreferences(context).skipsLockConfirmation(registration))
    }

    @Test fun permissionDoesNotFollowAReplacedDeviceOrRegistration() {
        val preferences = SesameConversationPreferences(context)
        preferences.setSkipLockConfirmation(registration, true)
        assertFalse(preferences.skipsLockConfirmation(registration.copy(deviceId = "87654321-1234-1234-1234-123456789ABC")))
        assertFalse(preferences.skipsLockConfirmation(registration.copy(revision = "revision-two")))
        assertTrue(preferences.skipsLockConfirmation(registration))
    }

    @Test fun readOnlyRegistrationCannotEnableOrUseThePermission() {
        val preferences = SesameConversationPreferences(context)
        preferences.setSkipLockConfirmation(registration, true)
        assertFalse(preferences.skipsLockConfirmation(registration.copy(canOperate = false)))
        preferences.setSkipLockConfirmation(registration.copy(canOperate = false), true)
        assertFalse(preferences.skipsLockConfirmation(registration))
    }

    @Test fun userCanRestoreTheConfirmationRequirement() {
        val preferences = SesameConversationPreferences(context)
        preferences.setSkipLockConfirmation(registration, true)
        preferences.setSkipLockConfirmation(registration, false)
        assertFalse(SesameConversationPreferences(context).skipsLockConfirmation(registration))
    }
}
