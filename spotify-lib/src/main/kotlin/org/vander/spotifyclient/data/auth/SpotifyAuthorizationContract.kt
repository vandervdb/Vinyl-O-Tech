package org.vander.spotifyclient.data.auth

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContract
import com.spotify.sdk.android.auth.AuthorizationClient
import com.spotify.sdk.android.auth.AuthorizationRequest
import com.spotify.sdk.android.auth.AuthorizationResponse
import com.spotify.sdk.android.auth.PKCEInformationFactory
import org.vander.core.domain.auth.AuthorizationOptions
import org.vander.core.domain.auth.AuthorizationOutcome
import org.vander.spotifyclient.domain.auth.SpotifyAuthConfig
import javax.inject.Inject

internal class SpotifyAuthorizationContract
    @Inject
    constructor(
        private val config: SpotifyAuthConfig,
        private val pkceVerifierStore: PkceVerifierStore,
    ) : ActivityResultContract<AuthorizationOptions, AuthorizationOutcome>() {
        override fun createIntent(
            context: Context,
            input: AuthorizationOptions,
        ): Intent {
            val activity =
                context as? Activity ?: error("SpotifyAuthorizationContract must be launched from an Activity")
            // Authorization code + PKCE: the app proves it started the login with a one-time
            // secret (the verifier) instead of a client secret shipped in every APK.
            val pkce = PKCEInformationFactory.create()
            pkceVerifierStore.remember(pkce.verifier)
            val request =
                AuthorizationRequest
                    .Builder(config.clientId, AuthorizationResponse.Type.CODE, config.redirectUri)
                    .setPkceInformation(pkce)
                    .setScopes(SpotifyScope.required)
                    .setShowDialog(input.forceApprovalDialog)
                    .build()
            return AuthorizationClient.createLoginActivityIntent(activity, request)
        }

        override fun parseResult(
            resultCode: Int,
            intent: Intent?,
        ): AuthorizationOutcome {
            if (resultCode == Activity.RESULT_CANCELED) return AuthorizationOutcome.Cancelled
            val response = AuthorizationClient.getResponse(resultCode, intent)
            return toOutcome(response.type, response.code, response.error)
        }

        fun toOutcome(
            type: AuthorizationResponse.Type,
            code: String?,
            error: String?,
        ): AuthorizationOutcome =
            when (type) {
                AuthorizationResponse.Type.CODE -> AuthorizationOutcome.Code(code ?: "")
                AuthorizationResponse.Type.ERROR -> AuthorizationOutcome.Failed(error ?: "")
                else -> AuthorizationOutcome.Failed("Unknown error")
            }
    }
