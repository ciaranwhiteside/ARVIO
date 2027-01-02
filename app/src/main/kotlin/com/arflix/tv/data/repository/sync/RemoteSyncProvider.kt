package com.arflix.tv.data.repository.sync

import com.arflix.tv.data.model.MediaItem
import com.arflix.tv.data.model.MediaType
import com.arflix.tv.data.repository.ContinueWatchingItem
import com.arflix.tv.data.repository.WatchedTitle

/**
 * A remote sync backend (Trakt or MDBList) that a profile can connect to.
 *
 * Supabase remains the source of truth for watched state and playback progress;
 * a provider is the *remote mirror* plus the source of truth for the watchlist
 * and remote paused-playback (Continue Watching) when connected.
 *
 * Trakt profiles are served by [TraktRemoteProvider], which delegates to the
 * existing TraktRepository so behavior is unchanged. MDBList is served by
 * MdbListRemoteProvider.
 */
interface RemoteSyncProvider {

    val provider: SyncProvider

    /** True when this profile is authenticated against this provider. */
    suspend fun isConnected(): Boolean

    // ===== Watchlist (remote is source of truth while connected) =====

    suspend fun addToWatchlist(mediaType: MediaType, tmdbId: Int, isAnime: Boolean = false): Boolean

    suspend fun removeFromWatchlist(mediaType: MediaType, tmdbId: Int, isAnime: Boolean = false): Boolean

    /** Pull the remote watchlist. Returns null when the fetch could not run. */
    suspend fun getWatchlist(): RemoteWatchlistResult?

    // ===== Scrobble =====

    suspend fun scrobbleStart(
        mediaType: MediaType,
        tmdbId: Int,
        progress: Float,
        season: Int? = null,
        episode: Int? = null,
        isAnime: Boolean = false
    )

    /** Saves where a title was left, outside playback. Returns once it arrived, throws when it did not. */
    suspend fun saveResumePoint(item: ContinueWatchingItem, progress: Float) =
        scrobblePause(item.mediaType, item.id, progress, item.season, item.episode)

    /** Periodic progress heartbeat. Providers with strict write locks may ignore it. */
    suspend fun scrobbleProgress(
        mediaType: MediaType,
        tmdbId: Int,
        progress: Float,
        season: Int? = null,
        episode: Int? = null,
        isAnime: Boolean = false
    )

    suspend fun scrobblePause(
        mediaType: MediaType,
        tmdbId: Int,
        progress: Float,
        season: Int? = null,
        episode: Int? = null,
        isAnime: Boolean = false
    )

    suspend fun scrobbleStop(
        mediaType: MediaType,
        tmdbId: Int,
        progress: Float,
        season: Int? = null,
        episode: Int? = null,
        isAnime: Boolean = false
    )

    // ===== Watched reads =====

    suspend fun getWatchedMovies(): Set<Int>

    suspend fun getWatchedEpisodes(): Set<String>

    /**
     * All that the provider has as watched, with the last date of each title (0 without one).
     * Unlike the sets above it throws when the history could not be read in full.
     * Without [withMovies] the provider may leave films out.
     */
    suspend fun getWatchDates(forceRefresh: Boolean = false, withMovies: Boolean = true): Map<WatchedTitle, Long>

    /**
     * When each title was last paused, read from the provider now. Throws when that failed.
     * [getContinueWatching] is the row for Home: shortened, and saved rows stand in for a failed read.
     */
    suspend fun getPausedAt(): Map<Pair<MediaType, Int>, Long>

    /** Adds watched titles, undated where the provider can do that. Throws when they were not taken. */
    suspend fun addWatchHistory(titles: List<WatchedTitle>)

    // ===== Continue Watching (remote paused sessions) =====

    suspend fun getContinueWatching(forceRefresh: Boolean = false): List<ContinueWatchingItem>

    /** Remove matching paused sessions without altering watch history. */
    suspend fun dismissContinueWatching(
        mediaType: MediaType,
        tmdbId: Int,
        season: Int? = null,
        episode: Int? = null
    ): Boolean
}

/**
 * Result of pulling a remote watchlist.
 * @param connected whether the provider was authenticated for the fetch
 * @param items mapped items, or null when the fetch failed
 */
data class RemoteWatchlistResult(
    val connected: Boolean,
    val items: List<MediaItem>?,
    val rawCount: Int
)
