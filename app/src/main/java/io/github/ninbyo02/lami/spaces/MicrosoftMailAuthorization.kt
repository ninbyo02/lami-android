package io.github.ninbyo02.lami.spaces

import android.app.Activity
import android.content.Context
import android.net.Uri
import com.microsoft.identity.client.AcquireTokenParameters
import com.microsoft.identity.client.AcquireTokenSilentParameters
import com.microsoft.identity.client.AuthenticationCallback
import com.microsoft.identity.client.IAuthenticationResult
import com.microsoft.identity.client.IMultipleAccountPublicClientApplication
import com.microsoft.identity.client.Prompt
import com.microsoft.identity.client.PublicClientApplication
import com.microsoft.identity.client.SilentAuthenticationCallback
import com.microsoft.identity.client.exception.MsalClientException
import com.microsoft.identity.client.exception.MsalException
import com.microsoft.identity.client.exception.MsalUiRequiredException
import io.github.ninbyo02.lami.BuildConfig
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal class MicrosoftMailAuthorization(context: Context) : SpaceAuthorization {
    private val app = context.applicationContext
    private val initialization = Mutex()
    private var client: IMultipleAccountPublicClientApplication? = null

    override suspend fun authorize(activity: Activity): SpaceAccessGrant.Token? = try {
        val application = application()
        suspendCancellableCoroutine<IAuthenticationResult?> { continuation ->
            val parameters = AcquireTokenParameters.Builder()
                .startAuthorizationFromActivity(activity)
                .withScopes(scopes)
                .withPrompt(Prompt.SELECT_ACCOUNT)
                .withCallback(object : AuthenticationCallback {
                    override fun onSuccess(result: IAuthenticationResult) = continuation.resume(result)
                    override fun onError(error: MsalException) = continuation.resumeWithException(error)
                    override fun onCancel() = continuation.resume(null)
                })
                .build()
            application.acquireToken(parameters)
        }?.toMailToken()
    } catch (failure: MsalException) {
        throw failure.asMailFailure()
    }

    override suspend fun renew(accountId: String, rejectedToken: SpaceAccessGrant.Token?): SpaceAccessGrant.Token = try {
        val application = application()
        val account = withContext(Dispatchers.IO) { application.getAccount(accountId) }
            ?.takeIf { it.id == accountId } ?: throw SpaceConnectionFailure(SpaceConnectionIssue.SIGN_IN_REQUIRED)
        val result = withTimeoutOrNull(25_000) {
            suspendCancellableCoroutine<IAuthenticationResult> { continuation ->
                val parameters = AcquireTokenSilentParameters.Builder()
                    .forAccount(account)
                    .fromAuthority(AUTHORITY)
                    .withScopes(scopes)
                    .forceRefresh(rejectedToken != null)
                    .withCallback(object : SilentAuthenticationCallback {
                        override fun onSuccess(result: IAuthenticationResult) = continuation.resume(result)
                        override fun onError(error: MsalException) = continuation.resumeWithException(error)
                    })
                    .build()
                application.acquireTokenSilentAsync(parameters)
            }
        } ?: throw SpaceConnectionFailure(SpaceConnectionIssue.UNAVAILABLE)
        result.toMailToken()
    } catch (failure: MsalException) {
        throw failure.asMailFailure()
    }

    override suspend fun forget(accountId: String) {
        try {
            val application = application()
            withContext(Dispatchers.IO) {
                application.getAccount(accountId)?.takeIf { it.id == accountId }?.let(application::removeAccount)
            }
        } catch (_: MsalException) {
            // The inbox is already disconnected when the Microsoft session cannot be cleared.
        } catch (_: SpaceConnectionFailure) {
            // There is no usable Microsoft client when the OAuth registration is missing.
        }
    }

    private suspend fun application(): IMultipleAccountPublicClientApplication = initialization.withLock {
        client ?: withContext(Dispatchers.IO) {
            val clientId = BuildConfig.HOTMAIL_CLIENT_ID
            val signatureHash = BuildConfig.HOTMAIL_SIGNATURE_HASH
            if (clientId.isBlank() || signatureHash.isBlank()) throw SpaceConnectionFailure(SpaceConnectionIssue.SETUP_REQUIRED)
            val redirect = Uri.Builder().scheme("msauth").authority(app.packageName).appendPath(signatureHash).build()
            val authority = JSONObject().put("type", "AAD").put("default", true)
                .put("audience", JSONObject().put("type", "PersonalMicrosoftAccount"))
            val config = JSONObject().put("client_id", clientId)
                .put("redirect_uri", redirect.toString())
                .put("authorization_user_agent", "BROWSER")
                .put("account_mode", "MULTIPLE")
                .put("broker_redirect_uri_registered", false)
                .put("authorities", JSONArray().put(authority))
                .put("http", JSONObject().put("connect_timeout", 10_000).put("read_timeout", 12_000))
            val file = File.createTempFile("hotmail-auth-", ".json", app.cacheDir)
            try {
                file.writeText(config.toString())
                PublicClientApplication.createMultipleAccountPublicClientApplication(app, file)
            } finally {
                file.delete()
            }
        }.also { client = it }
    }

    private fun IAuthenticationResult.toMailToken(): SpaceAccessGrant.Token {
        val identity = account
        val id = identity?.id?.takeIf(String::isNotBlank)
        val token = accessToken?.takeIf(String::isNotBlank)
        val allowed = scope.orEmpty().any { it.substringAfterLast('/').equals(PERMISSION, ignoreCase = true) }
        if (id == null || token == null || !allowed) throw SpaceConnectionFailure(SpaceConnectionIssue.SIGN_IN_REQUIRED)
        val label = identity.username?.takeIf(String::isNotBlank) ?: id
        return SpaceAccessGrant.Token(token, SpaceAccount(id, label))
    }

    private fun MsalException.asMailFailure() = SpaceConnectionFailure(when {
        this is MsalUiRequiredException || errorCode == "invalid_grant" -> SpaceConnectionIssue.SIGN_IN_REQUIRED
        errorCode in setOf("invalid_client", "invalid_scope", "unauthorized_client",
            MsalClientException.REDIRECT_URI_VALIDATION_ERROR, MsalClientException.APP_MANIFEST_VALIDATION_ERROR,
        ) -> SpaceConnectionIssue.SETUP_REQUIRED
        else -> SpaceConnectionIssue.UNAVAILABLE
    })

    private companion object {
        const val AUTHORITY = "https://login.microsoftonline.com/consumers"
        const val PERMISSION = "Mail.ReadBasic"
        val scopes = listOf("https://graph.microsoft.com/$PERMISSION")
    }
}
