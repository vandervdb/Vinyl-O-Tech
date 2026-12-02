package org.vander.spotifyclient.data.appremote

import android.content.Context
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.vander.core.domain.state.RemoteClientState
import org.vander.core.logger.Logger
import org.vander.spotifyclient.BuildConfig
import org.vander.spotifyclient.domain.appremote.AppRemoteProvider
import org.vander.spotifyclient.domain.appremote.RemoteConnector
import org.vander.spotifyclient.utils.REDIRECT_URI
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Provides a connection to the Spotify App Remote.
 *
 * This class is responsible for establishing and managing the connection
 * to the Spotify app on the user's device. It exposes the connection state
 * and the [SpotifyAppRemote] instance for interacting with the Spotify app.
 *
 * This class is a Singleton, meaning there will only be one instance of it
 * throughout the application's lifecycle.
 */
@Singleton
class SpotifyAppRemoteProvider
    @Inject
    constructor(
        private val connector: RemoteConnector,
        private val logger: Logger,
    ) : AppRemoteProvider {
        companion object {
            private const val TAG = "SpotifyAppRemoteProvider"
        }

        private val _remoteState =
            MutableStateFlow<RemoteClientState>(RemoteClientState.NotConnected)
        override val remoteState: StateFlow<RemoteClientState> = _remoteState.asStateFlow()

        @Volatile
        private var remoteHandle: Any? = null

        /** Two callers (resume and authorization) can race to connect: the second waits and reuses. */
        private val connectMutex = Mutex()

        /**
         * The SDK listener outlives the call: `onFailure` fires again when an established
         * connection drops (the Spotify app is killed, for instance). The continuation is
         * resumed at most once, guarded by `settled`; a later failure is routed to the state
         * instead, where resuming again would throw `IllegalStateException: Already resumed`.
         * The SDK calls back on the main thread, so the flag needs no further synchronisation.
         */
        @OptIn(ExperimentalCoroutinesApi::class) // resume(value, onCancellation)
        override suspend fun connect(context: Context): Result<Unit> =
            connectMutex.withLock {
                if (remoteHandle != null && _remoteState.value == RemoteClientState.Connected) {
                    return@withLock Result.success(Unit)
                }
                _remoteState.value = RemoteClientState.Connecting

                suspendCancellableCoroutine { continuation ->
                    var settled = false
                    continuation.invokeOnCancellation { abandonConnecting() }

                    connector.connect(
                        context,
                        BuildConfig.CLIENT_ID,
                        REDIRECT_URI,
                        false,
                        object : RemoteConnector.RemoteListener {
                            override fun onConnected(remote: Any) {
                                if (settled) {
                                    logger.w(TAG, "Unexpected second onConnected, ignored")
                                    return
                                }
                                settled = true
                                logger.d(TAG, "Connected to remote")
                                // Store the raw handle without forcing the SpotifyAppRemote type.
                                // This keeps tests (which use a plain Any) safe and still allows
                                // production code to retrieve the typed handle via get().
                                remoteHandle = remote
                                _remoteState.value = RemoteClientState.Connected
                                // If the caller was cancelled meanwhile, nobody owns this connection.
                                continuation.resume(Result.success(Unit)) { _ -> release(remote) }
                            }

                            override fun onFailure(error: Throwable) {
                                if (settled) {
                                    onConnectionLost(error)
                                    return
                                }
                                settled = true
                                logger.e(TAG, "SpotifyAppRemote connection failed", error)
                                remoteHandle = null
                                _remoteState.value = RemoteClientState.Failed(error.asException())
                                continuation.resume(Result.failure(error))
                            }
                        },
                    )
                }
            }

        /** The caller stopped waiting: a pending "Connecting" must not stay on screen. */
        private fun abandonConnecting() {
            _remoteState.compareAndSet(RemoteClientState.Connecting, RemoteClientState.NotConnected)
        }

        private fun onConnectionLost(error: Throwable) {
            logger.e(TAG, "SpotifyAppRemote connection lost", error)
            remoteHandle = null
            _remoteState.value = RemoteClientState.Failed(error.asException())
        }

        private fun release(remote: Any) {
            if (remoteHandle === remote) remoteHandle = null
            runCatching { connector.disconnect(remote) }
                .onFailure { logger.e(TAG, "Connector disconnect failed", it) }
            _remoteState.value = RemoteClientState.NotConnected
        }

        override fun get(): com.spotify.android.appremote.api.SpotifyAppRemote? =
            (remoteHandle as? com.spotify.android.appremote.api.SpotifyAppRemote)

        override fun getRemoteHandle(): Any? = remoteHandle

        override fun disconnect() {
            remoteHandle?.let { handle ->
                try {
                    connector.disconnect(handle)
                } catch (e: Exception) {
                    logger.e(TAG, "Connector disconnect failed", e)
                }
            }

            remoteHandle = null
            _remoteState.value = RemoteClientState.NotConnected
        }
    }

/** [RemoteClientState.Failed] carries an [Exception]; an [Error] is wrapped rather than cast. */
private fun Throwable.asException(): Exception = this as? Exception ?: Exception(this)
