package org.vander.spotifyclient.data.remote.datasource

import org.vander.core.dto.TokenResponseDto

/**
 * Exchanges an authorization code for a token pair against the Spotify accounts service.
 *
 * The only calls in the app made without a bearer token (they are how one is obtained), which
 * is why they sit apart from the other data sources. Authorization Code + PKCE: no client secret.
 */
internal interface RemoteAuthDataSource {
    /**
     * @param code the authorization code from the login flow, usable once.
     * @return failure carrying the API's message on a non-200, including an expired or replayed
     *   code.
     */
    suspend fun fetchAccessToken(code: String): Result<TokenResponseDto>

    suspend fun refreshAccessToken(refreshToken: String): Result<TokenResponseDto>
}
