package com.arflix.tv.data.repository.sync

import com.arflix.tv.data.model.MediaType
import com.arflix.tv.data.repository.ContinueWatchingItem
import com.arflix.tv.data.repository.PLAYBACK_REPORT_LAG_MS
import com.arflix.tv.data.repository.ProfileManager
import com.arflix.tv.data.repository.TraktRepository
import com.arflix.tv.data.repository.WatchedTitle
import com.arflix.tv.data.repository.isHomeServerProgress
import com.arflix.tv.data.repository.watchedAt
import com.arflix.tv.data.repository.watchedEpisodeTitle
import com.arflix.tv.data.repository.watchedTitle
import com.arflix.tv.util.Constants
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** What ARVIO has and [provider] does not. */
data class TrackerImportPlan(
    val provider: SyncProvider,
    val profileId: String,
    /** Left in the middle, newest first. */
    val inProgress: List<ContinueWatchingItem>,
    /** Those of [inProgress] that were watched before. */
    val rewatches: Set<WatchedTitle>,
    val watched: List<WatchedTitle>
) {
    val isEmpty: Boolean get() = inProgress.isEmpty() && watched.isEmpty()
    val movieCount: Int get() = watched.count { it.mediaType == MediaType.MOVIE }
    val episodeCount: Int get() = watched.size - movieCount
}

/**
 * Compares both sides; the tracker keeps all it has. Watched on both sides is left alone, since
 * Trakt would count it as a second play. A position is only brought over when it is newer than
 * everything the tracker knows of that title.
 */
internal fun planTrackerImport(
    provider: SyncProvider,
    profileId: String,
    localProgress: List<ContinueWatchingItem>,
    localWatched: Set<WatchedTitle>,
    remoteProgress: List<ContinueWatchingItem>,
    remoteWatched: Map<WatchedTitle, Long>
): TrackerImportPlan {
    val remoteNewest = remoteProgress.groupBy { it.mediaType to it.id }
        .mapValues { (_, items) -> items.maxOf { it.updatedAtMs } }
    val inProgress = localProgress.filter { item ->
        val progress = resumePercent(item)
        item.id > 0 && item.addonNativeId.isNullOrBlank() && !item.isHomeServerProgress && !item.isUpNext &&
            (item.mediaType == MediaType.MOVIE || (item.season != null && item.episode != null)) &&
            (item.progress >= Constants.MIN_PROGRESS_THRESHOLD || item.resumePositionSeconds >= 60L) &&
            progress > 0f && progress < Constants.WATCHED_THRESHOLD &&
            // Trackers report a few moments late what was played here.
            item.updatedAtMs > (remoteWatched.watchedAt(item.watchedTitle()) ?: 0L) + PLAYBACK_REPORT_LAG_MS &&
            item.updatedAtMs > (remoteNewest[item.mediaType to item.id] ?: 0L) + PLAYBACK_REPORT_LAG_MS
    }.sortedByDescending { it.updatedAtMs }
        // shortcut: Simkl takes one position every 20 seconds, and playback waits behind them in the
        // same queue; the next import offers the rest. Lift it when that queue puts playback first.
        .take(if (provider == SyncProvider.SIMKL) 5 else Int.MAX_VALUE)
    return TrackerImportPlan(
        provider = provider,
        profileId = profileId,
        inProgress = inProgress,
        rewatches = inProgress.map { it.watchedTitle() }
            .filterTo(mutableSetOf()) { it in localWatched || remoteWatched.watchedAt(it) != null },
        watched = localWatched.filter { remoteWatched.watchedAt(it) == null }
            .sortedWith(compareBy({ it.mediaType }, { it.id }, { it.season }, { it.episode }))
    )
}

internal fun resumePercent(item: ContinueWatchingItem): Float =
    if (item.durationSeconds > 0L && item.resumePositionSeconds > 0L) {
        item.resumePositionSeconds * 100f / item.durationSeconds
    } else {
        item.progress.toFloat()
    }

/**
 * Brings what was watched in ARVIO to a connected tracker. Only ever started by the user: the
 * account may belong to someone else, and the tracker may not offer to undo it.
 */
@Singleton
class TrackerHistoryImport @Inject constructor(
    private val remoteSyncManager: RemoteSyncManager,
    private val traktRepository: TraktRepository,
    private val profileManager: ProfileManager
) {
    // Trackers can take a while to list what they were just sent. Without this a second import
    // right after the first would add every title to Trakt again.
    private val sent = ConcurrentHashMap<Pair<String, SyncProvider>, Set<WatchedTitle>>()

    /** Forget what was sent before: another account may be connected now. */
    fun onConnected(provider: SyncProvider) {
        sent.remove(profileManager.getProfileIdSync() to provider)
    }

    /** Null when [provider] is not connected. Throws when its history could not be read in full. */
    suspend fun plan(provider: SyncProvider): TrackerImportPlan? {
        val profileId = profileManager.getProfileIdSync()
        val remote = remoteSyncManager.connectedProvider(provider) ?: return null
        val (movies, episodes) = traktRepository.getLocalWatchedSnapshot()
        val localWatched = buildSet {
            movies.filter { it > 0 }.forEach { add(WatchedTitle(MediaType.MOVIE, it)) }
            episodes.forEach { key -> watchedEpisodeTitle(key)?.let(::add) }
        } - sent[profileId to provider].orEmpty()
        val localProgress = traktRepository.filterDismissedContinueWatchingItems(
            traktRepository.getLocalContinueWatchingSnapshot()
        )
        if (localWatched.isEmpty() && localProgress.isEmpty()) {
            return TrackerImportPlan(provider, profileId, emptyList(), emptySet(), emptyList())
        }
        val plan = planTrackerImport(
            provider, profileId, localProgress, localWatched,
            remoteProgress = remote.getContinueWatching(forceRefresh = true),
            remoteWatched = remote.getWatchDates(forceRefresh = true)
        )
        check(profileManager.getProfileIdSync() == profileId) { "Profile changed" }
        return plan
    }

    /**
     * Sends [plan], reporting 0..1. Throws when a step failed; what was sent until then stays,
     * and a new plan holds only the rest.
     */
    suspend fun send(plan: TrackerImportPlan, onProgress: (Float) -> Unit) {
        val remote = checkNotNull(remoteSyncManager.connectedProvider(plan.provider)) { "Not connected" }
        val chunks = plan.watched.chunked(CHUNK_SIZE)
        val steps = chunks.size + plan.inProgress.size
        var done = 0
        suspend fun step(block: suspend () -> Unit) {
            if (done > 0) delay(WRITE_INTERVAL_MS)
            // The write goes to the account of the active profile.
            check(profileManager.getProfileIdSync() == plan.profileId) { "Profile changed" }
            // Stopping halfway through a write would leave open whether the tracker has it.
            withContext(NonCancellable) { block() }
            currentCoroutineContext().ensureActive()
            onProgress(++done / steps.toFloat())
        }
        try {
            chunks.forEach { chunk ->
                step {
                    remote.addWatchHistory(chunk)
                    sent.merge(plan.profileId to plan.provider, chunk.toSet()) { before, added -> before + added }
                }
            }
            // After the history, so a rewatch counts as started later. The oldest goes first: the
            // tracker takes the time it hears of each, and the newest has to end up in front.
            plan.inProgress.asReversed().forEach { item ->
                step { remote.saveResumePoint(item, resumePercent(item)) }
            }
        } finally {
            traktRepository.clearContinueWatchingCache()
            traktRepository.invalidateWatchedCache()
        }
    }

    private companion object {
        const val CHUNK_SIZE = 100
        /** Trakt and Simkl take one write per second. */
        const val WRITE_INTERVAL_MS = 1_100L
    }
}
