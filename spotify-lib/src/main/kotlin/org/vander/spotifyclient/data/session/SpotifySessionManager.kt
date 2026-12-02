package org.vander.spotifyclient.data.session

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.vander.core.domain.error.SessionError
import org.vander.core.domain.session.SessionManager
import org.vander.core.domain.state.SessionState
import org.vander.core.logger.Logger
import org.vander.spotifyclient.di.ApplicationScope
import org.vander.spotifyclient.domain.appremote.AppRemoteProvider
import org.vander.spotifyclient.domain.auth.AuthRepository
import javax.inject.Inject

/**
 * Runs the session as a state machine over [SessionState]: `Idle` -> `Authorizing` ->
 * `ConnectingRemote` -> `Ready`, with `Failed` reachable from any step.
 *
 * The flow is split across three calls because the authorization leaves the app: the UI
 * registers its launcher through [requestAuthorization], fires it with
 * [launchAuthorizationFlow], and feeds the Activity result back through [handleAuthResult],
 * which then exchanges the code for a token and connects the App Remote.
 *
 * The work that must outlive a screen (the token exchange, the App Remote connection) runs in
 * the injected `@ApplicationScope`, a `SupervisorJob` scope: a failure in one launch cannot
 * cancel the scope and silently disable every later one. The App Remote calls are made on the
 * main thread, where the SDK expects them.
 */
internal class SpotifySessionManager
    @Inject
    constructor(
        private val remoteProvider: AppRemoteProvider,
        private val authRepository: AuthRepository,
        @param:ApplicationContext private val context: Context,
        @param:ApplicationScope private val scope: CoroutineScope,
        private val logger: Logger,
    ) : SessionManager {
        companion object {
            private const val TAG = "SpotifySessionManager"
        }

        private val _sessionState = MutableStateFlow<SessionState>(SessionState.Idle)
        override val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

        private val dispatcher: CoroutineDispatcher = Dispatchers.Main

        override suspend fun resumeSession() {
            val tokens = authRepository.getTokens().getOrNull()
            if (tokens == null) {
                logger.d(TAG, "No access token stored")
                _sessionState.update { SessionState.AuthorizationRequired }
                return
            } else {
                _sessionState.update { SessionState.ConnectingRemote }
                connectRemote(context, scope, dispatcher)
            }
        }

        override suspend fun completeAuthorization(authorizationCode: String) {
            scope.launch {
                logger.d(TAG, "Launching auth token request...")
                fetchAndStoreAuthToken(authorizationCode)
                    .onFailure { error ->
                        logger.e(TAG, "Error storing access token", error)
                        _sessionState.update {
                            SessionState.Failed(
                                SessionError.AuthFailed(error),
                            )
                        }
                    }.onSuccess {
                        logger.d(TAG, "Access token stored, Connecting to remote...")
                        connectRemote(context, scope, dispatcher)
                    }
            }
        }

        override suspend fun shutDown() {
            remoteProvider.disconnect()
            _sessionState.update { SessionState.Idle }
        }

        override suspend fun signOut() {
            authRepository.clearSessionTokens()
        }

        private fun connectRemote(
            context: Context,
            coroutineScope: CoroutineScope,
            dispatcher: CoroutineDispatcher,
        ) {
            _sessionState.update { SessionState.ConnectingRemote }
            coroutineScope.launch(dispatcher) {
                val result = remoteProvider.connect(context)
                if (result.isSuccess) {
                    logger.d(TAG, "SessionState.Ready")
                    _sessionState.update { SessionState.Ready }
                } else {
                    logger.e(TAG, "Failed to connect to remote", result.exceptionOrNull())
                    _sessionState.update {
                        SessionState.Failed(
                            SessionError.RemoteConnectionFailed(
                                result.exceptionOrNull(),
                            ),
                        )
                    }
                }
            }
        }

        private suspend fun fetchAndStoreAuthToken(authCode: String): Result<Unit> {
            val tokenResponse =
                authRepository.fetchTokenResponse(authCode).getOrElse { error ->
                    return Result.failure(error)
                }

            logger.d(TAG, "Access token fetched successfully. Storing...")
            return authRepository
                .storeTokenResponse(tokenResponse)
                .onSuccess { logger.d(TAG, "Access token successfully stored.") }
        }
    }
