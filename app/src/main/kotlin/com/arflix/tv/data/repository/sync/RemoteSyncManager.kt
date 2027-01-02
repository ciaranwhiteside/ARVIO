package com.arflix.tv.data.repository.sync

import com.arflix.tv.data.model.MediaType
import com.arflix.tv.data.repository.ContinueWatchingItem
import com.arflix.tv.data.repository.PLAYBACK_REPORT_LAG_MS
import com.arflix.tv.data.repository.isHomeServerProgress
import com.arflix.tv.data.repository.WatchedTitle
import com.arflix.tv.data.repository.watchedAt
import com.arflix.tv.data.repository.watchedTitle
import com.arflix.tv.util.EpisodeAvailability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single entry point the app uses to talk to whichever remote sync provider the
 * current profile is connected to. ViewModels and the sync service call this
 * instead of reaching for TraktRepository directly.
 *
 * Resolution is per-profile and preserves legacy behavior: profiles that
 * connected to Trakt before this feature existed have no `sync_provider` pref
 * (NONE) but do have a Trakt token, so NONE resolves to Trakt-when-connected.
 * MDBList is only active when explicitly selected AND a key is present.
 */
@Singleton
class RemoteSyncManager @Inject constructor(
    private val store: SyncProviderStore,
    private val traktProvider: TraktRemoteProvider,
    private val mdbListProvider: MdbListRemoteProvider,
    private val simklProvider: SimklRemoteProvider,
    private val wetrakrProvider: com.arflix.tv.data.repository.wetrakr.WeTrakrRemoteProvider? = null
) {
    private fun providerFor(provider: SyncProvider): RemoteSyncProvider? = when (provider) {
        SyncProvider.TRAKT -> traktProvider
        SyncProvider.MDBLIST -> mdbListProvider
        SyncProvider.SIMKL -> simklProvider
        SyncProvider.WETRAKR -> wetrakrProvider
        SyncProvider.NONE -> null
    }

    private suspend fun connected(providers: Set<SyncProvider>): List<RemoteSyncProvider> =
        providers.mapNotNull(::providerFor).filter { it.isConnected() }

    /** The connected providers Continue Watching is read from. */
    suspend fun continueWatchingProviders(): Set<SyncProvider> =
        connected(store.readProviders(TrackingFeature.CONTINUE_WATCHING)).mapTo(mutableSetOf()) { it.provider }

    /** [provider] itself, for a read or write the user asked for on exactly that account; null when not connected. */
    suspend fun connectedProvider(provider: SyncProvider): RemoteSyncProvider? = connected(setOf(provider)).firstOrNull()

    /**
     * The titles whose newest entry in [localItems] was played here after the tracker had it as
     * watched: a rewatch, in the middle of an episode or about to go on with the next one. The
     * tracker leaves these out because they are watched, so Home keeps the entry of this device.
     * Titles that [remoteItems] already has at the same place need no looking up.
     * [watchedHere] tells a rewatch the tracker was never told of from a first watch.
     */
    suspend fun titlesRewatchedHere(
        localItems: List<ContinueWatchingItem>,
        remoteItems: List<ContinueWatchingItem>,
        watchedHere: Set<WatchedTitle>
    ): Set<Pair<MediaType, Int>> {
        val listed = remoteItems.mapTo(hashSetOf()) { it.watchedTitle() }
        val newest = localItems
            .filter { it.id > 0 && it.addonNativeId.isNullOrBlank() }
            .groupBy { it.mediaType to it.id }
            .mapNotNull { (_, entries) -> entries.maxByOrNull { it.updatedAtMs } }
            .filterNot { it.isHomeServerProgress || it.watchedTitle() in listed }
            // A show key also stands for episodes that are still to come.
            .filterNot { it.isUpNext && it.releaseDate.isNotBlank() && !EpisodeAvailability.hasAired(it.releaseDate) }
        if (newest.isEmpty()) return emptySet()
        val histories = connected(store.readProviders(TrackingFeature.CONTINUE_WATCHING)).map { provider ->
            try {
                provider.getWatchDates(withMovies = newest.any { it.mediaType == MediaType.MOVIE })
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        val allRead = histories.isNotEmpty() && null !in histories
        return newest.filter { item ->
            val watchedAt = histories.mapNotNull { it?.watchedAt(item.watchedTitle()) }.maxOrNull()
            if (watchedAt == null) allRead && item.watchedTitle() in watchedHere
            // A show key has the date of its last play, which is the one that made this episode up next.
            else item.updatedAtMs > watchedAt + if (item.isUpNext) -PLAYBACK_REPORT_LAG_MS else PLAYBACK_REPORT_LAG_MS
        }.mapTo(mutableSetOf()) { it.mediaType to it.id }
    }

    /** The provider explicitly selected for this profile (may be NONE). */
    suspend fun selectedProvider(): SyncProvider = store.getProvider()

    /**
     * The active, connected provider for the current profile, or null when the
     * profile has no connected remote (local/Supabase-only).
     */
    suspend fun active(): RemoteSyncProvider? {
        val selected = store.readProviders(TrackingFeature.WATCHLIST)
        return connected(selected).firstOrNull()
            ?: traktProvider.takeIf { it.isConnected() }
    }

    suspend fun isRemoteConnected(
        feature: TrackingFeature = TrackingFeature.WATCHLIST
    ): Boolean {
        val readers = store.readProviders(feature)
        val candidates = if (feature == TrackingFeature.WATCHLIST) {
            readers + store.writeProviders()
        } else {
            readers
        }
        // SIMKL's connection check may refresh its token. A failure there must not
        // hide another healthy tracker (or stop its watchlist write).
        return candidates.mapNotNull(::providerFor).any { provider ->
            try {
                provider.isConnected()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
    }

    // ===== Watchlist =====

    suspend fun addToWatchlist(mediaType: MediaType, tmdbId: Int, isAnime: Boolean = false): Boolean =
        writeResults(allowLocalOnly = true) { it.addToWatchlist(mediaType, tmdbId, isAnime) }

    suspend fun removeFromWatchlist(mediaType: MediaType, tmdbId: Int, isAnime: Boolean = false): Boolean =
        writeResults(allowLocalOnly = true) { it.removeFromWatchlist(mediaType, tmdbId, isAnime) }

    suspend fun getWatchlist(): RemoteWatchlistResult? = coroutineScope {
        val providers = connected(store.readProviders(TrackingFeature.WATCHLIST))
        if (providers.isEmpty()) return@coroutineScope null
        val results = providers.map { provider ->
            async {
                try {
                    provider.getWatchlist()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
        }.awaitAll().filterNotNull()
        if (results.isEmpty()) return@coroutineScope RemoteWatchlistResult(true, null, 0)
        val items = results.flatMap { it.items.orEmpty() }
            .distinctBy { it.mediaType to it.id }
        RemoteWatchlistResult(
            connected = results.any { it.connected },
            items = items,
            rawCount = results.sumOf { it.rawCount }
        )
    }

    private suspend fun writeResults(
        allowLocalOnly: Boolean = false,
        block: suspend (RemoteSyncProvider) -> Boolean
    ): Boolean = coroutineScope {
        val selected = store.writeProviders()
        // Reading a connected tracker does not require writing to it. When all
        // writes are intentionally disabled, let the caller persist to ARVIO.
        if (selected.isEmpty()) return@coroutineScope allowLocalOnly
        val providers = selected.mapNotNull(::providerFor)
        providers.map { provider ->
            async {
                try {
                    // Include token refresh/connection checks in each provider's
                    // failure boundary so one broken account cannot block another.
                    provider.isConnected() && block(provider)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
            }
        }.awaitAll().any { it }
    }

    private suspend fun writeAll(block: suspend (RemoteSyncProvider) -> Unit) = coroutineScope {
        connected(store.writeProviders()).map { provider ->
            async {
                try {
                    block(provider)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Unit
                }
            }
        }.awaitAll()
        Unit
    }

    // ===== Scrobble (no-op when no remote is connected) =====
    //
    // Remotes identify titles by TMDB id; a native addon item's stand-in id is negative and
    // means nothing to them, so those plays are never sent.

    suspend fun scrobbleStart(
        mediaType: MediaType,
        tmdbId: Int,
        progress: Float,
        season: Int? = null,
        episode: Int? = null,
        isAnime: Boolean = false
    ) {
        if (tmdbId <= 0) return
        writeAll { it.scrobbleStart(mediaType, tmdbId, progress, season, episode, isAnime) }
    }

    suspend fun scrobblePause(
        mediaType: MediaType,
        tmdbId: Int,
        progress: Float,
        season: Int? = null,
        episode: Int? = null,
        isAnime: Boolean = false
    ) {
        if (tmdbId <= 0) return
        writeAll { it.scrobblePause(mediaType, tmdbId, progress, season, episode, isAnime) }
    }

    suspend fun scrobbleProgress(
        mediaType: MediaType,
        tmdbId: Int,
        progress: Float,
        season: Int? = null,
        episode: Int? = null,
        isAnime: Boolean = false
    ) {
        if (tmdbId <= 0) return
        writeAll { it.scrobbleProgress(mediaType, tmdbId, progress, season, episode, isAnime) }
    }

    suspend fun scrobbleStop(
        mediaType: MediaType,
        tmdbId: Int,
        progress: Float,
        season: Int? = null,
        episode: Int? = null,
        isAnime: Boolean = false
    ) {
        if (tmdbId <= 0) return
        writeAll { it.scrobbleStop(mediaType, tmdbId, progress, season, episode, isAnime) }
    }

    // ===== Watched reads =====

    suspend fun getWatchedMovies(): Set<Int> = readSets { it.getWatchedMovies() }

    suspend fun getWatchedEpisodes(): Set<String> = readSets { it.getWatchedEpisodes() }

    private suspend fun <T> readSets(block: suspend (RemoteSyncProvider) -> Set<T>): Set<T> = coroutineScope {
        connected(store.readProviders(TrackingFeature.WATCHED)).map { provider ->
            async {
                try {
                    block(provider)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptySet()
                }
            }
        }.awaitAll().flatten().toSet()
    }

    // ===== Continue Watching =====

    suspend fun getContinueWatching(forceRefresh: Boolean = false): List<ContinueWatchingItem> = coroutineScope {
        connected(store.readProviders(TrackingFeature.CONTINUE_WATCHING)).map { provider ->
            async {
                try {
                    Result.success(provider.getContinueWatching(forceRefresh))
                } catch (e: CancellationException) {
                    throw e
                } catch (error: Exception) {
                    Result.failure<List<ContinueWatchingItem>>(error)
                }
            }
        }.awaitAll().let { results ->
            val items = results.flatMap { it.getOrDefault(emptyList()) }
            if (items.isEmpty() && results.any { it.isFailure }) {
                // An empty response from another provider cannot prove the failed one is empty.
                throw results.first { it.isFailure }.exceptionOrNull()!!
            }
            items
        }
            .groupBy { it.mediaType to it.id }
            .map { (_, matches) ->
                matches.maxWithOrNull(
                    compareBy<ContinueWatchingItem> { it.updatedAtMs }
                        .thenBy { it.resumePositionSeconds }
                        .thenBy { it.progress }
                ) ?: matches.first()
            }
            .sortedByDescending { it.updatedAtMs }
    }

    suspend fun dismissContinueWatching(
        mediaType: MediaType,
        tmdbId: Int,
        season: Int? = null,
        episode: Int? = null
    ): Boolean = writeResults {
        it.dismissContinueWatching(mediaType, tmdbId, season, episode)
    }
}
