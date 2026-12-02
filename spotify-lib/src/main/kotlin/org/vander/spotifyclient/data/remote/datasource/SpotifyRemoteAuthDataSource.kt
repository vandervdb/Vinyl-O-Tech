package org.vander.spotifyclient.data.remote.datasource

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Parameters
import io.ktor.http.isSuccess
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.vander.core.dto.TokenResponseDto
import org.vander.core.logger.Logger
import org.vander.spotifyclient.BuildConfig.CLIENT_ID
import org.vander.spotifyclient.data.auth.PkceVerifierStore
import org.vander.spotifyclient.utils.REDIRECT_URI
import org.vander.spotifyclient.utils.spotifyJson
import javax.inject.Inject
import javax.inject.Named
import kotlin.coroutines.cancellation.CancellationException

/**
 * Exchanges the authorization code for a token, and refreshes it, against the Spotify accounts
 * service, with the Authorization Code + PKCE flow.
 *
 * No client secret: a secret compiled into an APK is readable by anyone who unzips it. The app
 * proves instead that it started the login itself, by sending the `code_verifier` whose hash
 * went out with the authorization request. Both calls identify the app by `client_id` in the
 * form, as Spotify requires for PKCE, and send no Authorization header.
 *
 * It uses its own `@Named("AuthHttpClient")` Ktor client, without the bearer plugin: these
 * calls are how a bearer token is obtained in the first place.
 */
internal class SpotifyRemoteAuthDataSource
    @Inject
    constructor(
        @param:Named("AuthHttpClient") val httpClient: HttpClient,
        private val pkceVerifierStore: PkceVerifierStore,
        private val logger: Logger,
    ) : RemoteAuthDataSource {
        override suspend fun fetchAccessToken(code: String): Result<TokenResponseDto> {
            val codeVerifier =
                pkceVerifierStore.take() ?: run {
                    // The process died while the login page was open: the verifier went with it.
                    val message = "No PKCE code verifier for this authorization code; the login must be restarted"
                    logger.e(TAG, message)
                    return Result.failure(IllegalStateException(message))
                }
            return requestToken(
                action = "exchanging the authorization code",
                form =
                    Parameters.build {
                        append("grant_type", "authorization_code")
                        append("code", code)
                        append("redirect_uri", REDIRECT_URI)
                        append("client_id", CLIENT_ID)
                        append("code_verifier", codeVerifier)
                    },
            )
        }

        override suspend fun refreshAccessToken(refreshToken: String): Result<TokenResponseDto> =
            requestToken(
                action = "refreshing the access token",
                form =
                    Parameters.build {
                        append("grant_type", "refresh_token")
                        append("refresh_token", refreshToken)
                        append("client_id", CLIENT_ID)
                    },
            )

        private suspend fun requestToken(
            action: String,
            form: Parameters,
        ): Result<TokenResponseDto> =
            try {
                val response =
                    httpClient.submitForm(url = "token", formParameters = form)
                val rawBody = response.bodyAsText()
                if (response.status.isSuccess()) {
                    Result.success(spotifyJson.decodeFromString<TokenResponseDto>(rawBody))
                } else {
                    val error = AccountsServiceException.from(response.status.value, rawBody)
                    logger.e(TAG, "Error $action — ${error.message}")
                    Result.failure(error)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.e(TAG, "Error $action", e)
                Result.failure(e)
            }

        companion object {
            private const val TAG = "SpotifyRemoteAuthDataSource"
        }
    }

/**
 * A refused call to the accounts service, with its OAuth error code.
 *
 * Typed so a caller can tell a grant the service will never accept again ([isRejectedGrant]:
 * a revoked refresh token, or one issued to the former client-secret flow) from a failure that
 * is worth retrying.
 */
internal class AccountsServiceException(
    val status: Int,
    val error: String?,
    description: String,
) : IllegalStateException("Spotify accounts error $status: $description") {
    val isRejectedGrant: Boolean
        get() = status == 400 && (error == "invalid_grant" || error == "invalid_client")

    companion object {
        // The accounts service uses a flat {"error", "error_description"} envelope, unlike the
        // Web API's nested one, so parseSpotifyResult cannot read it.
        fun from(
            status: Int,
            rawBody: String,
        ): AccountsServiceException {
            val fields =
                runCatching { spotifyJson.parseToJsonElement(rawBody).jsonObject }.getOrNull()
            val error = fields?.get("error")?.jsonPrimitive?.content
            val description =
                listOfNotNull(error, fields?.get("error_description")?.jsonPrimitive?.content)
                    .joinToString(": ")
                    .ifEmpty { rawBody }
            return AccountsServiceException(status, error, description)
        }
    }
}
