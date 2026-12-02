package org.vander.spotifyclient.data.remote.datasource

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.vander.core.logger.test.FakeLogger
import org.vander.spotifyclient.BuildConfig.CLIENT_ID
import org.vander.spotifyclient.data.auth.PkceVerifierStore

class RemoteAuthDataSourceTest {
    private val verifierStore = PkceVerifierStore()

    // --- fetchAccessToken

    @Test
    fun `the code exchange sends the PKCE verifier and client id, and no secret`() =
        runTest {
            val engine = jsonEngine(TOKEN_WITH_REFRESH)
            verifierStore.remember(VERIFIER)

            dataSource(engine).fetchAccessToken(CODE)

            val request = engine.requestHistory.single()
            assertNull(request.headers[HttpHeaders.Authorization])
            val form = (request.body as FormDataContent).formData
            assertEquals("authorization_code", form["grant_type"])
            assertEquals(CODE, form["code"])
            assertEquals(CLIENT_ID, form["client_id"])
            assertEquals(VERIFIER, form["code_verifier"])
        }

    @Test
    fun `the verifier is used once`() =
        runTest {
            verifierStore.remember(VERIFIER)
            val source = dataSource(jsonEngine(TOKEN_WITH_REFRESH))

            source.fetchAccessToken(CODE)

            assertNull(verifierStore.take())
        }

    @Test
    fun `without a verifier the exchange fails before any request, logged`() =
        runTest {
            // The process died while the login page was open: the in-memory verifier is gone.
            val engine = jsonEngine(TOKEN_WITH_REFRESH)
            val logger = FakeLogger()

            val result = dataSource(engine, logger).fetchAccessToken(CODE)

            assertTrue(result.isFailure)
            assertTrue(engine.requestHistory.isEmpty())
            assertTrue(logger.contains(FakeLogger.Entry.Level.ERROR, TAG, "No PKCE code verifier"))
        }

    @Test
    fun `a replayed code fails with the accounts service error, logged`() =
        runTest {
            val logger = FakeLogger()
            verifierStore.remember(VERIFIER)

            val result =
                dataSource(
                    jsonEngine(INVALID_GRANT, HttpStatusCode.BadRequest),
                    logger,
                ).fetchAccessToken(CODE)

            val message = result.exceptionOrNull()?.message.orEmpty()
            assertTrue(message, message.contains("invalid_grant: Invalid authorization code"))
            assertTrue(logger.contains(FakeLogger.Entry.Level.ERROR, TAG, "Error exchanging the authorization code"))
        }

    // --- refreshAccessToken

    @Test
    fun `the refresh identifies the app by client id, without a Basic header`() =
        runTest {
            // PKCE flow: Spotify expects client_id in the body and no client authentication.
            val engine = jsonEngine(TOKEN_WITHOUT_REFRESH)

            dataSource(engine).refreshAccessToken(REFRESH_TOKEN)

            val request = engine.requestHistory.single()
            assertNull(request.headers[HttpHeaders.Authorization])
            val form = (request.body as FormDataContent).formData
            assertEquals("refresh_token", form["grant_type"])
            assertEquals(REFRESH_TOKEN, form["refresh_token"])
            assertEquals(CLIENT_ID, form["client_id"])
        }

    @Test
    fun `a revoked refresh token fails with a rejected-grant error, logged`() =
        runTest {
            val logger = FakeLogger()

            val result =
                dataSource(
                    jsonEngine(REVOKED, HttpStatusCode.BadRequest),
                    logger,
                ).refreshAccessToken(REFRESH_TOKEN)

            val error = result.exceptionOrNull()
            assertTrue(error is AccountsServiceException && error.isRejectedGrant)
            val message = error?.message.orEmpty()
            assertTrue(message, message.contains("invalid_grant: Refresh token revoked"))
            assertTrue(logger.contains(FakeLogger.Entry.Level.ERROR, TAG, "Error refreshing the access token"))
        }

    @Test
    fun `a server error is not a rejected grant`() =
        runTest {
            val result =
                dataSource(jsonEngine("oops", HttpStatusCode.InternalServerError)).refreshAccessToken(REFRESH_TOKEN)

            val error = result.exceptionOrNull()
            assertTrue(error is AccountsServiceException && !error.isRejectedGrant)
        }

    @Test
    fun `a refresh response without a refresh token decodes to a null one`() =
        runTest {
            // Spotify usually keeps the refresh token unchanged and omits it from the response.
            val result = dataSource(jsonEngine(TOKEN_WITHOUT_REFRESH)).refreshAccessToken(REFRESH_TOKEN)

            val token = result.getOrThrow()
            assertEquals("new-access", token.accessToken)
            assertNull(token.refreshToken)
        }

    private fun jsonEngine(
        body: String,
        status: HttpStatusCode = HttpStatusCode.OK,
    ) = MockEngine {
        respond(
            content = body,
            status = status,
            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
    }

    private fun dataSource(
        engine: MockEngine,
        logger: FakeLogger = FakeLogger(),
    ) = SpotifyRemoteAuthDataSource(
        httpClient = HttpClient(engine) { defaultRequest { url(BASE_URL) } },
        pkceVerifierStore = verifierStore,
        logger = logger,
    )

    private companion object {
        const val BASE_URL = "https://accounts.spotify.com/api/"

        const val CODE = "auth-code"

        const val REFRESH_TOKEN = "refresh-token"

        const val VERIFIER = "pkce-code-verifier"

        const val TAG = "SpotifyRemoteAuthDataSource"

        const val TOKEN_WITH_REFRESH =
            """{"access_token":"access","token_type":"Bearer","expires_in":3600,"refresh_token":"refresh"}"""

        const val TOKEN_WITHOUT_REFRESH =
            """{"access_token":"new-access","token_type":"Bearer","expires_in":3600}"""

        const val INVALID_GRANT =
            """{"error":"invalid_grant","error_description":"Invalid authorization code"}"""

        const val REVOKED =
            """{"error":"invalid_grant","error_description":"Refresh token revoked"}"""
    }
}
