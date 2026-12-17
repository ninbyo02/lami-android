package io.github.ninbyo02.lami.spaces

internal class SpaceGoogleSession(val account: SpaceAccount, internal var token: SpaceAccessGrant.Token)

internal class SpaceGoogleAccess(
    private val authorization: SpaceAuthorization,
    private val accountForToken: suspend (SpaceAccessGrant.Token) -> SpaceAccount,
) {
    suspend fun session(token: SpaceAccessGrant.Token) = SpaceGoogleSession(accountForToken(token), token)

    suspend fun renew(account: SpaceAccount, rejected: SpaceAccessGrant.Token? = null): SpaceGoogleSession {
        suspend fun verify(token: SpaceAccessGrant.Token): SpaceGoogleSession {
            val session = session(token)
            if (session.account.id != account.id) throw SpaceConnectionFailure(SpaceConnectionIssue.SIGN_IN_REQUIRED)
            return session
        }
        val token = authorization.renew(account.label, rejected)
        return try {
            verify(token)
        } catch (failure: SpaceConnectionFailure) {
            if (failure.status != 401 || rejected != null) throw failure
            verify(authorization.renew(account.label, token))
        }
    }

    suspend fun <T> read(session: SpaceGoogleSession, request: suspend (SpaceAccessGrant.Token) -> T): T = try {
        request(session.token)
    } catch (failure: SpaceConnectionFailure) {
        if (failure.status != 401) throw failure
        session.token = renew(session.account, session.token).token
        request(session.token)
    }
}
