package org.vander.spotifyclient.data.repository

import app.cash.turbine.test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.vander.core.domain.data.PlaybackContext
import org.vander.core.domain.data.SpotifyUri
import org.vander.core.domain.state.PlayerStateData
import org.vander.core.domain.state.SavedRemotelyChangedState
import org.vander.core.logger.test.FakeLogger
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultPlayerStateRepositoryTest {
    val fakeClient = FakeSpotifyPlayerClient()
    val logger = FakeLogger()

    @Test
    fun `startListening propage les etats du player`() =
        runTest {
            val repo = SpotifyPlayerStateRepository(fakeClient, logger)

            val expected =
                PlayerStateData(
                    trackName = "Song",
                    artistName = "Artist",
                    albumName = "Album",
                    coverId = "cover",
                    trackId = "t1",
                    isPaused = false,
                    playing = true,
                    paused = false,
                    stopped = false,
                    shuffling = false,
                    repeating = false,
                    seeking = false,
                    skippingNext = false,
                    skippingPrevious = false,
                    positionMs = 123,
                    durationMs = 456,
                )

            repo.playerStateData.test {
                assertEquals(PlayerStateData.empty(), awaitItem())

                // WHEN
                repo.startListening()
                runCurrent()
                fakeClient.emit(expected)

                // THEN
                assertEquals(expected, awaitItem())

                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `receiving the same state twice emits one saved-elsewhere event`() =
        runTest {
            val repo = SpotifyPlayerStateRepository(fakeClient, logger)
            val state = PlayerStateData.empty().copy(trackId = "t1", playing = true, positionMs = 10)

            repo.savedRemotelyChangedState.test {
                repo.startListening()
                runCurrent()
                fakeClient.emit(state)
                fakeClient.emit(state)

                assertEquals(SavedRemotelyChangedState(isSaved = true, trackId = "t1"), awaitItem())
                expectNoEvents()
            }
        }

    @Test
    fun `a collector on another dispatcher still receives the saved-elsewhere event`() =
        runTest {
            // Regression test. Turbine collects unconfined, so it saw every value of the old
            // StateFlow, set to true then reset to false. A real collector runs on its own
            // dispatcher, and StateFlow is conflated: by the time it resumed, only the reset was
            // left and the event was lost. Here the collector is queued on the test scheduler and
            // only runs after both pushes, as it would on Dispatchers.Default.
            val repo = SpotifyPlayerStateRepository(fakeClient, logger)
            val state = PlayerStateData.empty().copy(trackId = "t1")
            val received = mutableListOf<SavedRemotelyChangedState>()
            backgroundScope.launch { repo.savedRemotelyChangedState.collect { received += it } }
            repo.startListening()
            runCurrent()

            fakeClient.emit(state)
            fakeClient.emit(state)
            runCurrent()

            assertEquals(listOf(SavedRemotelyChangedState(isSaved = true, trackId = "t1")), received)
        }

    @Test
    fun `stopListening unsubscribes, so a later startListening subscribes again`() =
        runTest {
            val repo = SpotifyPlayerStateRepository(fakeClient, logger)
            val first = PlayerStateData.empty().copy(trackId = "t1")
            val ignored = PlayerStateData.empty().copy(trackId = "t2")
            val second = PlayerStateData.empty().copy(trackId = "t3")

            repo.startListening()
            fakeClient.emit(first)
            repo.stopListening()
            fakeClient.emit(ignored)

            assertEquals("t1", repo.playerStateData.value.trackId)

            repo.startListening()
            fakeClient.emit(second)

            assertEquals("t3", repo.playerStateData.value.trackId)
        }

    @Test
    fun `playbackContext starts at None`() =
        runTest {
            assertEquals(PlaybackContext.None, SpotifyPlayerStateRepository(fakeClient, logger).playbackContext.value)
        }

    @Test
    fun `startListening republishes the player context`() =
        runTest {
            val repo = SpotifyPlayerStateRepository(fakeClient, logger)
            val context = PlaybackContext(uri = SpotifyUri.playlist("37i9dQZF1DXcBWIGoYBM5M"), title = "Sillons")

            repo.playbackContext.test {
                assertEquals(PlaybackContext.None, awaitItem())

                repo.startListening()
                runCurrent()
                fakeClient.emitContext(context)

                assertEquals(context, awaitItem())
                cancelAndIgnoreRemainingEvents()
            }
        }

    @Test
    fun `the context channel is independent of the state channel`() =
        runTest {
            // The point of keeping them apart: a context push moves playbackContext and
            // leaves playerStateData alone, which is how the SDK behaves.
            val repo = SpotifyPlayerStateRepository(fakeClient, logger)
            repo.startListening()
            runCurrent()

            fakeClient.emitContext(PlaybackContext(uri = SpotifyUri.playlist("p1")))

            assertEquals("p1", repo.playbackContext.value.playlistId)
            assertEquals(PlayerStateData.empty(), repo.playerStateData.value)
        }

    @Test
    fun `no context arrives before startListening`() =
        runTest {
            // emitContext goes to whoever subscribed; nobody has yet.
            fakeClient.emitContext(PlaybackContext(uri = SpotifyUri.playlist("p1")))

            assertEquals(PlaybackContext.None, SpotifyPlayerStateRepository(fakeClient, logger).playbackContext.value)
        }
}
