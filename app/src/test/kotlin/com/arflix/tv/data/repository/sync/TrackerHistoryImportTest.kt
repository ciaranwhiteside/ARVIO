package com.arflix.tv.data.repository.sync

import com.arflix.tv.data.model.MediaType
import com.arflix.tv.data.repository.ContinueWatchingItem
import com.arflix.tv.data.repository.ProfileManager
import com.arflix.tv.data.repository.TraktOutboxAction
import com.arflix.tv.data.repository.TraktOutboxItem
import com.arflix.tv.data.repository.TraktOutboxRepository
import com.arflix.tv.data.repository.TraktRepository
import com.arflix.tv.data.repository.WatchedTitle
import com.arflix.tv.data.repository.wetrakr.WeTrakrError
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

@OptIn(ExperimentalCoroutinesApi::class)
class TrackerHistoryImportTest {
    private val hour = 3_600_000L
    private val manager = mockk<RemoteSyncManager>()
    private val remote = mockk<RemoteSyncProvider>(relaxed = true)
    private val local = mockk<TraktRepository>(relaxed = true)
    private val profiles = mockk<ProfileManager>()
    private val outbox = mockk<TraktOutboxRepository>()
    private val import = TrackerHistoryImport(manager, local, profiles, outbox)

    private fun episode(id: Int, at: Long, progress: Int = 40) = ContinueWatchingItem(
        id = id, title = "Show $id", mediaType = MediaType.TV, progress = progress, season = 1, episode = 1, updatedAtMs = at)
    private fun watched(id: Int) = WatchedTitle(MediaType.TV, id, 1, 1)
    private fun movie(id: Int) = WatchedTitle(MediaType.MOVIE, id)

    private fun plan(
        progress: List<ContinueWatchingItem> = emptyList(), seen: Set<WatchedTitle> = emptySet(),
        pausedAt: Map<WatchedTitle, Long> = emptyMap(), remoteSeen: Map<WatchedTitle, Long> = emptyMap(),
        provider: SyncProvider = SyncProvider.TRAKT, sent: Set<WatchedTitle> = emptySet()
    ) = planTrackerImport(provider, "p", progress, seen, pausedAt, remoteSeen, sent)

    @Before fun setUp() {
        every { profiles.getProfileIdSync() } returns "p"
        coEvery { manager.connectedProvider(SyncProvider.TRAKT) } returns remote
        coEvery { local.filterDismissedContinueWatchingItems(any()) } answers { firstArg() }
        coEvery { local.getLocalContinueWatchingSnapshot() } returns emptyList()
        coEvery { local.getLocalWatchedTitles() } returns setOf(movie(1), movie(2), watched(7))
        coEvery { outbox.loadAll() } returns emptyList()
        coEvery { remote.getPausedAt() } returns emptyMap()
        coEvery { remote.getWatchDates(any(), any()) } returns mapOf(movie(2) to hour)
    }

    @Test fun onlyWhatTheTrackerMissesIsAdded() {
        val result = plan(
            seen = setOf(movie(1), movie(2), watched(3), watched(4)),
            // 2 has no date; 4 is a show the tracker lists as completed without its episodes.
            remoteSeen = mapOf(movie(2) to 0L, WatchedTitle(MediaType.TV, 4) to hour)
        )
        assertEquals(listOf(movie(1), watched(3)), result.watched)
        assertEquals(1, result.movieCount)
        assertEquals(1, result.episodeCount)
    }

    @Test fun aRewatchIsBroughtAlongAndMarkedAsOne() {
        val result = plan(listOf(episode(1, 5 * hour), episode(2, 6 * hour)), remoteSeen = mapOf(watched(1) to hour))
        assertEquals(listOf(2, 1), result.inProgress.map { it.id })
        assertEquals(setOf(watched(1)), result.rewatches)
    }

    @Test fun theNewerSideWins() {
        val mine = listOf(episode(1, 5 * hour), episode(2, 5 * hour), episode(3, 5 * hour))
        val result = plan(
            mine, remoteSeen = mapOf(watched(1) to 6 * hour),
            pausedAt = mapOf(watched(2).copy(episode = 5) to 6 * hour, watched(3) to hour)
        )
        assertEquals(listOf(3), result.inProgress.map { it.id })
    }

    @Test fun aShowBeingRewatchedIsNotDatedTodayOnATrackerWithoutUnknownDates() {
        val seen = setOf(watched(1), WatchedTitle(MediaType.TV, 1, 1, 2), watched(2), watched(3))
        val mine = listOf(episode(1, hour, progress = 0).copy(episode = 2, isUpNext = true), episode(2, hour, progress = 97))
        fun sent(provider: SyncProvider) = plan(mine, seen, provider = provider).watched.map { it.id }
        assertEquals(listOf(2, 3), sent(SyncProvider.MDBLIST))
        assertEquals(listOf(2, 3), sent(SyncProvider.WETRAKR))
        assertEquals(listOf(1, 1, 2, 3), sent(SyncProvider.TRAKT))
    }

    @Test fun aRewatchGoingOnInAnotherAppIsNotEnded() {
        val next = watched(1).copy(episode = 2)
        fun sent(provider: SyncProvider) =
            plan(seen = setOf(watched(1), next, movie(5)), pausedAt = mapOf(next to hour, movie(5) to hour), provider = provider).watched
        assertEquals(listOf(watched(1)), sent(SyncProvider.WETRAKR))
        assertEquals(listOf(watched(1)), sent(SyncProvider.MDBLIST))
        assertEquals(3, sent(SyncProvider.TRAKT).size)
    }

    @Test fun aLaterEpisodeWatchedElsewhereIsNewerThanAnOldPosition() {
        val later = WatchedTitle(MediaType.TV, 1, 1, 8)
        val mine = listOf(episode(1, 2 * hour))
        assertTrue(plan(mine, remoteSeen = mapOf(later to 5 * hour)).isEmpty)
        // Dated by an import that could not send the position itself.
        val retry = plan(mine, seen = setOf(later), remoteSeen = mapOf(later to 5 * hour), sent = setOf(later))
        assertEquals(listOf(1), retry.inProgress.map { it.id })
        assertTrue(retry.watched.isEmpty())
    }

    @Test fun finishedUntouchedAndNextEpisodesAreNotPositions() {
        val result = plan(listOf(
            episode(1, hour, progress = 97), episode(2, hour, progress = 0), episode(3, hour).copy(isUpNext = true)
        ))
        assertTrue(result.isEmpty)
    }

    private suspend fun assertNoPlan() {
        try {
            import.plan(SyncProvider.TRAKT)
            fail("A plan from half the data adds plays twice or sends an old position")
        } catch (_: java.io.IOException) { }
    }

    @Test fun anUnreadableHistoryOffersNothing() = runTest {
        coEvery { remote.getWatchDates(any(), any()) } throws java.io.IOException("offline")
        assertNoPlan()
    }

    @Test fun aWatchedMarkThatStillWaitsForTheTrackerIsNotSentTwice() = runTest {
        coEvery { outbox.loadAll() } returns listOf(
            TraktOutboxItem(action = TraktOutboxAction.MARK_MOVIE_WATCHED, provider = "mdblist", tmdbId = 1),
            TraktOutboxItem(action = TraktOutboxAction.MARK_EPISODE_WATCHED, tmdbId = 7, season = 1, episode = 1)
        )
        assertEquals(listOf(movie(1)), import.plan(SyncProvider.TRAKT)!!.watched)
        coEvery { manager.connectedProvider(SyncProvider.MDBLIST) } returns remote
        assertEquals(listOf(watched(7)), import.plan(SyncProvider.MDBLIST)!!.watched)
        // Nothing sends the waiting marks then.
        coEvery { manager.connectedProvider(SyncProvider.TRAKT) } returns null
        assertEquals(listOf(movie(1), watched(7)), import.plan(SyncProvider.MDBLIST)!!.watched)
    }

    @Test fun withoutArvioHistoryThereIsNothingToOffer() = runTest {
        coEvery { local.getLocalWatchedTitles() } returns emptySet()
        assertTrue(import.plan(SyncProvider.TRAKT)!!.isEmpty)
    }

    @Test fun unreadablePositionsOfferNothing() = runTest {
        coEvery { remote.getPausedAt() } throws java.io.IOException("offline")
        assertNoPlan()
    }

    @Test fun aTitleTheTrackerDoesNotKnowDoesNotHoldUpTheNewerOnes() = runTest {
        coEvery { local.getLocalContinueWatchingSnapshot() } returns listOf(episode(8, 5 * hour), episode(9, 2 * hour))
        coEvery { remote.saveResumePoint(match { it.id == 9 }, any()) } throws httpError(404)
        try {
            import.send(import.plan(SyncProvider.TRAKT)!!) { }
            fail("The screen would say that all arrived")
        } catch (_: HttpException) { }
        coVerify(exactly = 1) { remote.saveResumePoint(match { it.id == 8 }, any()) }
    }

    @Test fun historyThatMayHaveArrivedIsNotSentAgain() = runTest {
        suspend fun offeredAfter(error: Exception): Int {
            import.onConnected(SyncProvider.TRAKT)
            coEvery { remote.addWatchHistory(any()) } throws error
            runCatching { import.send(import.plan(SyncProvider.TRAKT)!!) { } }
            return import.plan(SyncProvider.TRAKT)!!.watched.size
        }
        assertEquals(0, offeredAfter(java.net.SocketTimeoutException()))
        assertEquals(0, offeredAfter(java.net.SocketException("Software caused connection abort")))
        assertEquals(0, offeredAfter(httpError(504)))
        assertEquals("Blocked before Trakt", 2, offeredAfter(httpError(503, """{"error":"trakt_upstream_blocked"}""")))
        assertEquals("Refused, so none of it is there", 2, offeredAfter(httpError(429)))
        assertEquals(2, offeredAfter(java.net.UnknownHostException()))
        assertEquals("Never got through", 2, offeredAfter(java.net.SocketTimeoutException("failed to connect to api.trakt.tv")))
    }

    private fun httpError(code: Int, body: String = "") = HttpException(Response.error<Any>(code, body.toResponseBody()))

    @Test fun historyGoesFirstThenPositionsOldestFirst() = runTest {
        coEvery { local.getLocalContinueWatchingSnapshot() } returns listOf(episode(8, 5 * hour), episode(9, 2 * hour))
        val progress = mutableListOf<Float>()
        import.send(import.plan(SyncProvider.TRAKT)!!) { progress += it }
        coVerifyOrder {
            remote.getWatchDates(any(), any())
            remote.getPausedAt()
            remote.addWatchHistory(listOf(movie(1), watched(7)))
            remote.saveResumePoint(match { it.id == 9 }, 40f)
            remote.saveResumePoint(match { it.id == 8 }, 40f)
        }
        assertEquals(1f, progress.last())
    }

    @Test fun aSecondImportDoesNotAddTheSameTitlesAgain() = runTest {
        // The tracker still answers as before the import.
        import.send(import.plan(SyncProvider.TRAKT)!!) { }
        assertTrue(import.plan(SyncProvider.TRAKT)!!.isEmpty)
        import.onConnected(SyncProvider.TRAKT)
        assertEquals(2, import.plan(SyncProvider.TRAKT)!!.watched.size)
    }

    @Test fun aFailedPositionEndsTheImportAsFailedAndKeepsWhatArrived() = runTest {
        coEvery { local.getLocalContinueWatchingSnapshot() } returns listOf(episode(8, 5 * hour))
        coEvery { remote.saveResumePoint(any(), any()) } throws java.io.IOException("offline")
        try {
            import.send(import.plan(SyncProvider.TRAKT)!!) { }
            fail("The screen would say that all arrived")
        } catch (_: java.io.IOException) { }
        val rest = import.plan(SyncProvider.TRAKT)!!
        assertTrue(rest.watched.isEmpty())
        assertEquals(listOf(8), rest.inProgress.map { it.id })
    }

    @Test fun aWriteThatFailsAfterStopReportsNothing() = runTest {
        val plan = import.plan(SyncProvider.TRAKT)!!
        val answer = CompletableDeferred<Unit>()
        coEvery { remote.addWatchHistory(any()) } coAnswers { answer.await() }
        var ended: Throwable? = null
        val job = launch { ended = runCatching { import.send(plan) { } }.exceptionOrNull() }
        runCurrent()
        job.cancel()
        answer.completeExceptionally(java.net.SocketTimeoutException())
        job.join()
        assertTrue("The closed window would open again: $ended", ended is CancellationException)
    }

    @Test fun comparingWaitsForTheWriteThatStopLeftRunning() = runTest {
        val first = import.plan(SyncProvider.TRAKT)!!
        val answer = CompletableDeferred<Unit>()
        coEvery { remote.addWatchHistory(any()) } coAnswers { answer.await() }
        val stopped = launch { import.send(first) { } }
        runCurrent()
        stopped.cancel()
        val second = async { import.plan(SyncProvider.TRAKT)!! }
        runCurrent()
        answer.complete(Unit)
        assertTrue("Sent twice is two plays on Trakt", second.await().watched.isEmpty())
    }

    @Test fun refusedHistoryDoesNotHoldUpThePositions() = runTest {
        coEvery { local.getLocalContinueWatchingSnapshot() } returns listOf(episode(8, 5 * hour))
        coEvery { remote.addWatchHistory(any()) } throws WeTrakrError(422, "item_errors")
        try {
            import.send(import.plan(SyncProvider.TRAKT)!!) { }
            fail("The screen would say that all arrived")
        } catch (_: WeTrakrError) { }
        coVerify(exactly = 1) { remote.saveResumePoint(match { it.id == 8 }, any()) }
        assertEquals("Still offered", 2, import.plan(SyncProvider.TRAKT)!!.watched.size)
    }

    @Test fun aProfileSwitchStopsTheImport() = runTest {
        val plan = import.plan(SyncProvider.TRAKT)!!
        every { profiles.getProfileIdSync() } returns "other"
        try {
            import.send(plan) { }
            fail("The write would reach the account of the other profile")
        } catch (_: IllegalStateException) { }
        coVerify(exactly = 0) { remote.addWatchHistory(any()) }
    }
}
