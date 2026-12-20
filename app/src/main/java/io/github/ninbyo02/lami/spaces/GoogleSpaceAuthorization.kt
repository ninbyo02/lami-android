package io.github.ninbyo02.lami.spaces

import android.accounts.Account
import android.app.Activity
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import io.github.ninbyo02.lami.BuildConfig
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal class GoogleSpaceAuthorization(context: Context, vararg requestedScopes: String) : SpaceAuthorization {
    private val app = context.applicationContext
    private val client get() = Identity.getAuthorizationClient(app)
    private val scopes = requestedScopes.map(::Scope)

    override suspend fun authorize(activity: Activity): SpaceAccessGrant = request(account = null)

    override suspend fun renew(accountId: String, rejectedToken: SpaceAccessGrant.Token?): SpaceAccessGrant.Token {
        requireRestClient()
        if (rejectedToken != null) clear(rejectedToken)
        return request(accountId) as? SpaceAccessGrant.Token ?: throw SpaceConnectionFailure(SpaceConnectionIssue.SIGN_IN_REQUIRED)
    }

    private suspend fun request(account: String?): SpaceAccessGrant {
        requireRestClient()
        if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(app) != ConnectionResult.SUCCESS) {
            throw SpaceConnectionFailure(SpaceConnectionIssue.PLAY_SERVICES_REQUIRED)
        }
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(scopes)
            .setOptOutIncludingGrantedScopes(true)
            .apply {
                if (account == null) setPrompt(AuthorizationRequest.Prompt.SELECT_ACCOUNT)
                else setAccount(Account(account, "com.google"))
            }
            .build()
        val result = try {
            withTimeoutOrNull(15_000) { client.authorize(request).awaitResult() }
                ?: throw SpaceConnectionFailure(SpaceConnectionIssue.UNAVAILABLE)
        } catch (failure: ApiException) {
            throw failure.asConnectionFailure()
        }
        return result.pendingIntent?.let { SpaceAccessGrant.Consent(it) } ?: result.requireToken()
    }

    override fun complete(data: Intent?): SpaceAccessGrant.Token = try {
        requireRestClient()
        client.getAuthorizationResultFromIntent(data).requireToken()
    } catch (failure: ApiException) {
        throw failure.asConnectionFailure()
    }

    private fun requireRestClient() {
        if (BuildConfig.WORKSPACE_MCP_OAUTH) {
            throw SpaceConnectionFailure(SpaceConnectionIssue.GOOGLE_REST_BUILD_REQUIRED)
        }
    }

    private suspend fun clear(token: SpaceAccessGrant.Token) {
        try {
            withTimeoutOrNull(5_000) { client.clearToken(ClearTokenRequest.builder().setToken(token.value).build()).awaitResult() }
        } catch (_: ApiException) {
            // The next request will report if Google still rejects the account's token.
        }
    }

    private fun AuthorizationResult.requireToken(): SpaceAccessGrant.Token {
        val token = accessToken?.takeIf(String::isNotBlank)
        val granted = grantedScopes.orEmpty().map { if (it == "email") GOOGLE_EMAIL_SCOPE else it }.toSet()
        if (token == null || scopes.any { it.scopeUri !in granted }) throw SpaceConnectionFailure(SpaceConnectionIssue.SIGN_IN_REQUIRED)
        return SpaceAccessGrant.Token(token)
    }

    private fun ApiException.asConnectionFailure() = SpaceConnectionFailure(when (statusCode) {
        CommonStatusCodes.DEVELOPER_ERROR -> SpaceConnectionIssue.SETUP_REQUIRED
        CommonStatusCodes.SIGN_IN_REQUIRED, CommonStatusCodes.INVALID_ACCOUNT, CommonStatusCodes.CANCELED -> SpaceConnectionIssue.SIGN_IN_REQUIRED
        else -> SpaceConnectionIssue.UNAVAILABLE
    })

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { continuation ->
        addOnSuccessListener { continuation.resume(it) }
        addOnFailureListener { continuation.resumeWithException(it) }
        addOnCanceledListener { continuation.cancel() }
    }
}
