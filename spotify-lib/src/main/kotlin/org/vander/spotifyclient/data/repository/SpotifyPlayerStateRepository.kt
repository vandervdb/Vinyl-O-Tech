package org.vander.spotifyclient.data.repository

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.vander.core.domain.data.PlaybackContext
import org.vander.core.domain.player.PlayerStateRepository
import org.vander.core.domain.state.PlayerStateData
import org.vander.core.domain.state.SavedRemotelyChangedState
import org.vander.core.logger.Logger
import org.vander.spotifyclient.domain.player.PlayerClient
import javax.inject.Inject

/**
 * Republishes the App Remote player state, and infers the "saved elsewhere" signal from it.
 *
 * That inference is the subtle part, and it rests on an assumption this class makes about the
 * SDK rather than on a documented guarantee: a push carrying a state equal to the previous one
 * is read as "something the SDK does not model changed", i.e. the track being saved from
 * another device. It is emitted once on [savedRemotelyChangedState], a [SharedFlow]: an event
 * must reach every collector, which a conflated StateFlow set then reset does not guarantee.
 * Any other cause of a duplicate push would produce a false positive.
 *
 * `isListening` makes [startListening] idempotent. [stopListening] closes both channels and
 * clears it: the subscriptions die with the App Remote connection, so a reconnection has to
 * stop then start again to be heard.
 */
internal class SpotifyPlayerStateRepository
    @Inject
    constructor(
        private val playerClient: PlayerClient,
        private val logger: Logger,
    ) : PlayerStateRepository {
        companion object {
            private const val TAG = "SpotifyPlayerStateRepository"
            private const val EVENT_BUFFER = 8
        }

        private val _playerStateData = MutableStateFlow(PlayerStateData.Companion.empty())
        override val playerStateData: StateFlow<PlayerStateData> = _playerStateData.asStateFlow()

        // The buffer lets the SDK callback emit without suspending; DROP_OLDEST only matters
        // if collectors fall EVENT_BUFFER events behind, and a newer event supersedes an older one.
        private val _savedRemotelyChangedState =
            MutableSharedFlow<SavedRemotelyChangedState>(
                extraBufferCapacity = EVENT_BUFFER,
                onBufferOverflow = BufferOverflow.DROP_OLDEST,
            )
        override val savedRemotelyChangedState: SharedFlow<SavedRemotelyChangedState> =
            _savedRemotelyChangedState.asSharedFlow()

        private val _playbackContext = MutableStateFlow(PlaybackContext.None)
        override val playbackContext: StateFlow<PlaybackContext> = _playbackContext.asStateFlow()

        private var isListening = false

        override suspend fun startListening() {
            if (isListening) return
            isListening = true
            // Two subscriptions, because the SDK publishes the context on its own channel.
            // Both are opened here so `isListening` brackets them together.
            playerClient.subscribeToPlayerContext { context -> _playbackContext.update { context } }
            playerClient.subscribeToPlayerState { newState ->
                if (newState == _playerStateData.value) {
                    logger.d(TAG, "Player state did not change -> saved status changed")
                    _savedRemotelyChangedState.tryEmit(SavedRemotelyChangedState(true, newState.trackId))
                }
                _playerStateData.update { newState }
            }
        }

        override suspend fun stopListening() {
            if (!isListening) return
            isListening = false
            playerClient.unsubscribeFromPlayerState()
            playerClient.unsubscribeFromPlayerContext()
        }
    }
