package org.vander.core.domain.player

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import org.vander.core.domain.data.PlaybackContext
import org.vander.core.domain.state.PlayerStateData
import org.vander.core.domain.state.SavedRemotelyChangedState

/**
 * Subscribes to the Spotify App Remote player and republishes its state as hot flows.
 *
 * [startListening] and [stopListening] bracket the subscription and must be paired —
 * the underlying remote subscription outlives a single screen, so ownership sits in the
 * repository rather than in a ViewModel.
 */
interface PlayerStateRepository {
    /** Latest player snapshot; starts at [PlayerStateData.empty]. */
    val playerStateData: StateFlow<PlayerStateData>

    /**
     * One event per "track saved" change observed from another device.
     *
     * A [SharedFlow], not a [StateFlow]: this is an event, not a level. A StateFlow is
     * conflated, so a value followed by a reset can reach a collector as the reset alone,
     * and the event is lost. Nothing is replayed to a late collector.
     */
    val savedRemotelyChangedState: SharedFlow<SavedRemotelyChangedState>

    /**
     * What playback is running from, on the App Remote's own channel — it does not change
     * at the same moments as [playerStateData]. Starts at [PlaybackContext.None].
     */
    val playbackContext: StateFlow<PlaybackContext>

    suspend fun startListening()

    suspend fun stopListening()
}
