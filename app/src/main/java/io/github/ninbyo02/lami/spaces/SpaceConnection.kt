package io.github.ninbyo02.lami.spaces

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import java.io.IOException

internal data class SpaceAccount(val id: String, val label: String = id)

internal enum class SpaceConnectionIssue {
    SIGN_IN_REQUIRED, PLAY_SERVICES_REQUIRED, GOOGLE_REST_BUILD_REQUIRED, SETUP_REQUIRED, UNAVAILABLE, STORAGE, RESOURCE_UNAVAILABLE,
}

internal class SpaceConnectionFailure(val issue: SpaceConnectionIssue, val status: Int? = null) : IOException()

internal sealed interface SpaceAccessGrant {
    class Token(val value: String, val account: SpaceAccount? = null) : SpaceAccessGrant
    class Consent(val intent: PendingIntent) : SpaceAccessGrant
}

internal interface SpaceAuthorization {
    suspend fun authorize(activity: Activity): SpaceAccessGrant?
    fun complete(data: Intent?): SpaceAccessGrant.Token = throw SpaceConnectionFailure(SpaceConnectionIssue.SIGN_IN_REQUIRED)
    suspend fun renew(accountId: String, rejectedToken: SpaceAccessGrant.Token? = null): SpaceAccessGrant.Token
    suspend fun forget(accountId: String) = Unit
}

internal const val SPACE_GMAIL_SCOPE = "https://www.googleapis.com/auth/gmail.metadata"
internal const val SPACE_DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.metadata.readonly"
internal const val SPACE_TASKS_SCOPE = "https://www.googleapis.com/auth/tasks.readonly"
internal const val GOOGLE_EMAIL_SCOPE = "https://www.googleapis.com/auth/userinfo.email"
