package com.arflix.tv.data.repository.sync

import com.arflix.tv.data.model.MediaItem
import com.arflix.tv.data.model.MediaType
import com.arflix.tv.data.repository.ContinueWatchingItem
import com.arflix.tv.data.repository.WatchedTitle
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RemoteSyncManagerTest {
    private val store = mockk<SyncProviderStore>()
    private val trakt = mockk<TraktRemoteProvider>()
    private val mdbList = mockk<MdbListRemoteProvider>()
    private val simkl = mockk<SimklRemoteProvider>()
    private lateinit var manager: RemoteSyncManager

    @Test fun aTitlePlayedHereAfterTheTrackerHadItAsWatchedIsARewatch() = runBlocking {
        coEvery { store.readProviders(TrackingFeature.CONTINUE_WATCHING) } returns setOf(SyncProvider.TRAKT, SyncProvider.SIMKL)
        fun played(id: Int, at: Long) = ContinueWatchingItem(id = id, title = "Show $id", mediaType = MediaType.TV,
            progress = 40, season = 1, episode = 1, updatedAtMs = at)
        fun watched(id: Int) = WatchedTitle(MediaType.TV, id, 1, 1)
        coEvery { trakt.getWatchDates(any(), any()) } returns mapOf(watched(1) to 1_000_000L, watched(2) to 9_000_000L, watched(3) to 0L)
        coEvery { simkl.getWatchDates(any(), any()) } throws java.io.IOException("offline")
        val local = listOf(played(1, 5_000_000L), played(2, 5_000_000L), played(3, 5_000_000L), played(4, 5_000_000L))
        assertEquals(setOf(MediaType.TV to 1, MediaType.TV to 3), manager.titlesRewatchedHere(local, emptyList(), setOf(watched(4))))
        // Listed by the tracker already: nothing to look up.
        assertEquals(emptySet<Any>(), manager.titlesRewatchedHere(local, local, emptySet()))
        // Only shows to look up, so Trakt's whole film list is not read.
        coVerify(exactly = 1) { trakt.getWatchDates(any(), withMovies = false) }
    }

    @Test fun theNextEpisodeOfARewatchCountsWhenTheShowWasDatedByTheSamePlay() = runBlocking {
        coEvery { store.readProviders(TrackingFeature.CONTINUE_WATCHING) } returns setOf(SyncProvider.TRAKT)
        val next = ContinueWatchingItem(id = 1, title = "Show", mediaType = MediaType.TV,
            progress = 0, season = 1, episode = 5, isUpNext = true, updatedAtMs = 5_000_000L)
        suspend fun rewatched(showWatchedAt: Long): Boolean {
            coEvery { trakt.getWatchDates(any(), any()) } returns mapOf(WatchedTitle(MediaType.TV, 1) to showWatchedAt)
            return manager.titlesRewatchedHere(listOf(next), emptyList(), emptySet()).isNotEmpty()
        }
        assertTrue(rewatched(showWatchedAt = 5_005_000L))
        assertEquals("Finished elsewhere since", false, rewatched(showWatchedAt = 9_000_000L))
        assertEquals("Not out yet", emptySet<Any>(),
            manager.titlesRewatchedHere(listOf(next.copy(releaseDate = "2999-01-01")), emptyList(), emptySet()))
    }

    @Test fun aRewatchTheTrackerWasNeverToldOfIsKept() = runBlocking {
        coEvery { store.readProviders(TrackingFeature.CONTINUE_WATCHING) } returns setOf(SyncProvider.TRAKT)
        coEvery { trakt.getWatchDates(any(), any()) } returns emptyMap()
        fun next(id: Int) = ContinueWatchingItem(id = id, title = "Show $id", mediaType = MediaType.TV,
            progress = 0, season = 1, episode = 5, isUpNext = true, updatedAtMs = 5_000_000L)
        val seen = setOf(WatchedTitle(MediaType.TV, 1, 1, 5))
        assertEquals(setOf(MediaType.TV to 1), manager.titlesRewatchedHere(listOf(next(1), next(2)), emptyList(), seen))
        coEvery { trakt.getWatchDates(any(), any()) } throws java.io.IOException("offline")
        assertEquals("It may have been finished elsewhere", emptySet<Any>(),
            manager.titlesRewatchedHere(listOf(next(1)), emptyList(), seen))
    }

    @Test fun disabledTrackerWritesAllowLocalWatchlistChanges() = runBlocking {
        coEvery { store.readProviders(TrackingFeature.WATCHLIST) } returns setOf(SyncProvider.TRAKT, SyncProvider.SIMKL)
        coEvery { store.writeProviders() } returns emptySet()
        assertTrue(manager.isRemoteConnected())
        assertTrue(manager.addToWatchlist(MediaType.MOVIE, 603))
        assertTrue(manager.removeFromWatchlist(MediaType.TV, 1399))
        coVerify(exactly = 0) { trakt.addToWatchlist(any(), any(), any()) }
        coVerify(exactly = 0) { simkl.removeFromWatchlist(any(), any(), any()) }
    }

    @Test fun failingSimklTokenRefreshCannotBlockTraktWatchlistWrite() = runBlocking {
        coEvery { store.readProviders(TrackingFeature.WATCHLIST) } returns setOf(SyncProvider.SIMKL, SyncProvider.TRAKT)
        coEvery { store.writeProviders() } returns setOf(SyncProvider.SIMKL, SyncProvider.TRAKT)
        coEvery { simkl.isConnected() } throws java.io.IOException("Token refresh unavailable")
        coEvery { trakt.addToWatchlist(any(), any(), any()) } returns true
        coEvery { trakt.removeFromWatchlist(any(), any(), any()) } returns true
        assertTrue(manager.isRemoteConnected())
        assertTrue(manager.addToWatchlist(MediaType.TV, 1399))
        assertTrue(manager.removeFromWatchlist(MediaType.MOVIE, 603))
        coVerify(exactly = 1) { trakt.addToWatchlist(MediaType.TV, 1399, false) }
        coVerify(exactly = 1) { trakt.removeFromWatchlist(MediaType.MOVIE, 603, false) }
    }

    @Test fun disconnectedWriteTargetDoesNotPretendTheRemoteSaveSucceeded() = runBlocking {
        coEvery { store.writeProviders() } returns setOf(SyncProvider.SIMKL)
        coEvery { simkl.isConnected() } returns false
        org.junit.Assert.assertFalse(manager.addToWatchlist(MediaType.MOVIE, 603))
        coVerify(exactly = 0) { simkl.addToWatchlist(any(), any(), any()) }
    }

    @Test fun allConfiguredWritesFailingIsStillAnError() = runBlocking {
        coEvery { store.writeProviders() } returns setOf(SyncProvider.TRAKT, SyncProvider.SIMKL)
        coEvery { trakt.addToWatchlist(any(), any(), any()) } returns false
        coEvery { simkl.isConnected() } throws java.io.IOException("Offline")
        org.junit.Assert.assertFalse(manager.addToWatchlist(MediaType.MOVIE, 603))
    }

    @Test(expected = kotlinx.coroutines.CancellationException::class)
    fun cancellationDuringConnectionCheckIsNotSwallowed(): Unit = runBlocking {
        coEvery { store.writeProviders() } returns setOf(SyncProvider.SIMKL)
        coEvery { simkl.isConnected() } throws kotlinx.coroutines.CancellationException("Profile changed")
        manager.addToWatchlist(MediaType.MOVIE, 603)
        Unit
    }

    @Before
    fun setUp() {
        manager = RemoteSyncManager(store, trakt, mdbList, simkl)
        coEvery { trakt.isConnected() } returns true
        coEvery { simkl.isConnected() } returns true
        coEvery { mdbList.isConnected() } returns false
    }

    @Test
    fun bothWatchlistsAreMergedAndDeduplicated() = runBlocking {
        coEvery { store.readProviders(TrackingFeature.WATCHLIST) } returns
            setOf(SyncProvider.TRAKT, SyncProvider.SIMKL)
        coEvery { trakt.getWatchlist() } returns RemoteWatchlistResult(
            connected = true,
            items = listOf(MediaItem(id = 1, title = "One", mediaType = MediaType.MOVIE)),
            rawCount = 1
        )
        coEvery { simkl.getWatchlist() } returns RemoteWatchlistResult(
            connected = true,
            items = listOf(
                MediaItem(id = 1, title = "One", mediaType = MediaType.MOVIE),
                MediaItem(id = 2, title = "Two", mediaType = MediaType.TV)
            ),
            rawCount = 2
        )

        val result = manager.getWatchlist()

        assertEquals(listOf(1, 2), result?.items?.map { it.id })
        assertEquals(3, result?.rawCount)
    }

    @Test
    fun writesReachBothProvidersAndOneFailureDoesNotBlockTheOther() = runBlocking {
        coEvery { store.writeProviders() } returns setOf(SyncProvider.TRAKT, SyncProvider.SIMKL)
        coEvery { trakt.addToWatchlist(any(), any(), any()) } throws IllegalStateException("offline")
        coEvery { simkl.addToWatchlist(any(), any(), any()) } returns true

        assertTrue(manager.addToWatchlist(MediaType.TV, 99, isAnime = true))
        coVerify(exactly = 1) { trakt.addToWatchlist(MediaType.TV, 99, true) }
        coVerify(exactly = 1) { simkl.addToWatchlist(MediaType.TV, 99, true) }
    }

    @Test
    fun newestContinueWatchingEntryWinsAcrossProviders() = runBlocking {
        coEvery { store.readProviders(TrackingFeature.CONTINUE_WATCHING) } returns
            setOf(SyncProvider.TRAKT, SyncProvider.SIMKL)
        coEvery { trakt.getContinueWatching(false) } returns listOf(
            ContinueWatchingItem(7, "Show", MediaType.TV, 20, season = 1, episode = 1, updatedAtMs = 10)
        )
        coEvery { simkl.getContinueWatching(false) } returns listOf(
            ContinueWatchingItem(7, "Show", MediaType.TV, 55, season = 1, episode = 1, updatedAtMs = 20)
        )

        val result = manager.getContinueWatching()

        assertEquals(1, result.size)
        assertEquals(55, result.single().progress)
    }

    @Test(expected = IllegalStateException::class)
    fun failedContinueWatchingReadIsNotAnAuthoritativeEmptyResult(): Unit = runBlocking {
        coEvery { store.readProviders(TrackingFeature.CONTINUE_WATCHING) } returns setOf(SyncProvider.SIMKL)
        coEvery { simkl.getContinueWatching(false) } throws IllegalStateException("offline")
        manager.getContinueWatching()
    }

    @Test fun successfulEmptyContinueWatchingIsAuthoritative() = runBlocking {
        coEvery { store.readProviders(TrackingFeature.CONTINUE_WATCHING) } returns setOf(SyncProvider.SIMKL)
        coEvery { simkl.getContinueWatching(false) } returns emptyList()
        assertTrue(manager.getContinueWatching().isEmpty())
    }

    @Test(expected = IllegalStateException::class)
    fun emptyPartialSnapshotCannotClearProgressFromAFailedProvider(): Unit = runBlocking {
        coEvery { store.readProviders(TrackingFeature.CONTINUE_WATCHING) } returns setOf(SyncProvider.SIMKL, SyncProvider.TRAKT)
        coEvery { simkl.getContinueWatching(false) } throws IllegalStateException("offline")
        coEvery { trakt.getContinueWatching(false) } returns emptyList()
        manager.getContinueWatching()
    }

    @Test fun healthyProviderStillReturnsResultsWhenAnotherFails() = runBlocking {
        coEvery { store.readProviders(TrackingFeature.CONTINUE_WATCHING) } returns setOf(SyncProvider.SIMKL, SyncProvider.TRAKT)
        coEvery { simkl.getContinueWatching(false) } throws IllegalStateException("offline")
        coEvery { trakt.getContinueWatching(false) } returns listOf(ContinueWatchingItem(7, "Show", MediaType.TV, 0, season = 1, episode = 3, isUpNext = true))
        assertEquals(3, manager.getContinueWatching().single().episode)
    }

    @Test
    fun traktUpNextKeepsItsActivityOrderingWhenSimklHasNoTimestamp() = runBlocking {
        coEvery { store.readProviders(TrackingFeature.CONTINUE_WATCHING) } returns
            setOf(SyncProvider.TRAKT, SyncProvider.SIMKL)
        coEvery { trakt.getContinueWatching(false) } returns listOf(
            ContinueWatchingItem(
                7, "Show", MediaType.TV, 20,
                season = 1, episode = 10, updatedAtMs = 1_000
            )
        )
        coEvery { simkl.getContinueWatching(false) } returns listOf(
            ContinueWatchingItem(
                7, "Show", MediaType.TV, 55,
                season = 1, episode = 9, updatedAtMs = 0
            )
        )

        val result = manager.getContinueWatching()

        assertEquals(1, result.size)
        assertEquals(10, result.single().episode)
        assertEquals(20, result.single().progress)
    }

    @Test
    fun traktPlaybackKeepsItsActivityOrderingWhenSimklHasAnotherEpisode() = runBlocking {
        coEvery { store.readProviders(TrackingFeature.CONTINUE_WATCHING) } returns
            setOf(SyncProvider.TRAKT, SyncProvider.SIMKL)
        coEvery { trakt.getContinueWatching(false) } returns listOf(
            ContinueWatchingItem(
                8, "Movie", MediaType.MOVIE, 30, updatedAtMs = 2_000
            )
        )
        coEvery { simkl.getContinueWatching(false) } returns listOf(
            ContinueWatchingItem(
                8, "Movie", MediaType.MOVIE, 70, updatedAtMs = 0
            )
        )

        val result = manager.getContinueWatching()

        assertEquals(1, result.size)
        assertEquals(30, result.single().progress)
    }

    @Test
    fun continueWatchingConnectivityUsesItsOwnProviderSelection() = runBlocking {
        coEvery { store.readProviders(TrackingFeature.CONTINUE_WATCHING) } returns setOf(SyncProvider.TRAKT)

        assertTrue(manager.isRemoteConnected(TrackingFeature.CONTINUE_WATCHING))
        coVerify(exactly = 1) { trakt.isConnected() }
        coVerify(exactly = 0) { simkl.isConnected() }
    }

    @Test
    fun dismissContinueWatchingReachesEveryWriteProvider() = runBlocking {
        coEvery { store.writeProviders() } returns setOf(SyncProvider.TRAKT, SyncProvider.SIMKL)
        coEvery { trakt.dismissContinueWatching(any(), any(), any(), any()) } throws IllegalStateException("offline")
        coEvery { simkl.dismissContinueWatching(any(), any(), any(), any()) } returns true

        assertTrue(manager.dismissContinueWatching(MediaType.TV, 99, 2, 4))
        coVerify(exactly = 1) { trakt.dismissContinueWatching(MediaType.TV, 99, 2, 4) }
        coVerify(exactly = 1) { simkl.dismissContinueWatching(MediaType.TV, 99, 2, 4) }
    }
}
