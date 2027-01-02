package com.arflix.tv.data.repository.sync

import com.arflix.tv.data.model.MediaType
import com.arflix.tv.data.repository.ContinueWatchingItem
import com.arflix.tv.data.repository.PLAYBACK_REPORT_LAG_MS
import com.arflix.tv.data.repository.ProfileManager
import com.arflix.tv.data.repository.TraktOutboxAction
import com.arflix.tv.data.repository.TraktOutboxRepository
import com.arflix.tv.data.repository.TraktRepository
import com.arflix.tv.data.repository.WatchedTitle
import com.arflix.tv.data.repository.isHomeServerProgress
import com.arflix.tv.data.repository.watchedAt
import com.arflix.tv.data.repository.watchedTitle
import com.arflix.tv.data.repository.wetrakr.WeTrakrError
import com.arflix.tv.network.TRAKT_BLOCKED
import com.arflix.tv.util.Constants
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import java.io.IOException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.SSLHandshakeException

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
 * everything the tracker knows of that title, any episode of a show included: the tracker takes
 * it as played now. [sent] came from ARVIO just before, so the tracker's date for it says nothing.
 */
internal fun planTrackerImport(
    provider: SyncProvider,
    profileId: String,
    localProgress: List<ContinueWatchingItem>,
    localWatched: Set<WatchedTitle>,
    remotePausedAt: Map<WatchedTitle, Long>,
    remoteWatched: Map<WatchedTitle, Long>,
    sent: Set<WatchedTitle> = emptySet()
): TrackerImportPlan {
    fun newestPerTitle(dates: Map<WatchedTitle, Long>) = dates.entries.groupingBy { it.key.mediaType to it.key.id }
        .fold(0L) { newest, entry -> maxOf(newest, entry.value) }
    val playedAt = newestPerTitle(remoteWatched - sent)
    val pausedAt = newestPerTitle(remotePausedAt)
    val inProgress = localProgress.filter { item ->
        val progress = resumePercent(item)
        item.id > 0 && item.addonNativeId.isNullOrBlank() && !item.isHomeServerProgress && !item.isUpNext &&
            (item.mediaType == MediaType.MOVIE || (item.season != null && item.episode != null)) &&
            (item.progress >= Constants.MIN_PROGRESS_THRESHOLD || item.resumePositionSeconds >= 60L) &&
            progress >= 1f && progress < Constants.WATCHED_THRESHOLD &&
            // Trackers report a few moments late what was played here.
            item.updatedAtMs > (playedAt[item.mediaType to item.id] ?: 0L) + PLAYBACK_REPORT_LAG_MS &&
            item.updatedAtMs > (pausedAt[item.mediaType to item.id] ?: 0L) + PLAYBACK_REPORT_LAG_MS
    }.sortedByDescending { it.updatedAtMs }
        // shortcut: Simkl takes one position every 20 seconds, so this is over a minute of waiting; the
        // next import offers the rest. Lift it when an import can go on in the background.
        .take(if (provider == SyncProvider.SIMKL) 5 else Int.MAX_VALUE)
    // These two may take today as the date, which is later than a rewatch that is going on: the
    // tracker would call it finished. Such a title waits for an import after the rewatch.
    val mayDateToday = provider == SyncProvider.MDBLIST || provider == SyncProvider.WETRAKR
    val heldBack = if (mayDateToday) {
        localProgress.filter { it.progress < Constants.WATCHED_THRESHOLD && it.watchedTitle() in localWatched }
            .mapTo(hashSetOf()) { it.mediaType to it.id }
    } else {
        emptySet()
    }
    return TrackerImportPlan(
        provider = provider,
        profileId = profileId,
        inProgress = inProgress,
        rewatches = inProgress.map { it.watchedTitle() }
            .filterTo(mutableSetOf()) { it in localWatched || remoteWatched.watchedAt(it) != null },
        watched = (localWatched - sent).filter {
            (it.mediaType to it.id) !in heldBack && remoteWatched.watchedAt(it) == null &&
                // Paused there and not here: the rewatch goes on in another app.
                !(mayDateToday && remotePausedAt.watchedAt(it) != null)
        }.sortedWith(compareBy({ it.mediaType }, { it.id }, { it.season }, { it.episode }))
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
    private val profileManager: ProfileManager,
    private val outbox: TraktOutboxRepository
) {
    // Trackers can take a while to list what they were just sent. Without this a second import
    // right after the first would add every title to Trakt again.
    private val sent = ConcurrentHashMap<Pair<String, SyncProvider>, Set<WatchedTitle>>()

    /** Held during a write, which goes on after Stop: only then is it known whether it belongs in [sent]. */
    private val writing = Mutex()

    /** Forget what was sent before: another account may be connected now. */
    fun onConnected(provider: SyncProvider) {
        sent.remove(profileManager.getProfileIdSync() to provider)
    }

    /** Null when [provider] is not connected. Throws when its history could not be read in full. */
    suspend fun plan(provider: SyncProvider): TrackerImportPlan? {
        writing.withLock { }
        val profileId = profileManager.getProfileIdSync()
        val remote = remoteSyncManager.connectedProvider(provider) ?: return null
        val localWatched = traktRepository.getLocalWatchedTitles()
        val localProgress = traktRepository.filterDismissedContinueWatchingItems(
            traktRepository.getLocalContinueWatchingSnapshot()
        )
        if (localWatched.isEmpty() && localProgress.isEmpty()) {
            return TrackerImportPlan(provider, profileId, emptyList(), emptySet(), emptyList())
        }
        // Before the tracker is read: a sync at this moment would otherwise slip in between.
        val waiting = waitingFor(provider)
        val plan = planTrackerImport(
            provider, profileId, localProgress, localWatched,
            // First: for Simkl this also finds the TMDB ids of the paused titles.
            remoteWatched = remote.getWatchDates(forceRefresh = true),
            remotePausedAt = remote.getPausedAt(),
            sent = sent[profileId to provider].orEmpty()
        ).let { it.copy(watched = it.watched - waiting) }
        check(profileManager.getProfileIdSync() == profileId) { "Profile changed" }
        return plan
    }

    /** Watched marks the next sync sends by itself; from here too they would count as two plays. */
    private suspend fun waitingFor(provider: SyncProvider): Set<WatchedTitle> {
        // Only the Trakt sync sends them, those for MDBList too.
        if (remoteSyncManager.connectedProvider(SyncProvider.TRAKT) == null) return emptySet()
        return outbox.loadAll().filter { it.provider.equals(provider.name, ignoreCase = true) }.mapNotNullTo(mutableSetOf()) {
            val id = it.tmdbId ?: return@mapNotNullTo null
            when (it.action) {
                TraktOutboxAction.MARK_MOVIE_WATCHED -> WatchedTitle(MediaType.MOVIE, id)
                TraktOutboxAction.MARK_EPISODE_WATCHED -> WatchedTitle(MediaType.TV, id, it.season, it.episode)
                TraktOutboxAction.REMOVE_PLAYBACK_ITEM -> null
            }
        }
    }

    /**
     * Sends [plan], reporting 0..1. Throws when something did not arrive; what was sent stays,
     * and a new plan holds only the rest.
     */
    suspend fun send(plan: TrackerImportPlan, onProgress: (Float) -> Unit) {
        val remote = checkNotNull(remoteSyncManager.connectedProvider(plan.provider)) { "Not connected" }
        val chunks = plan.watched.chunked(CHUNK_SIZE)
        val steps = chunks.size + plan.inProgress.size
        var done = 0
        var refused: Exception? = null
        suspend fun step(block: suspend () -> Unit) {
            if (done > 0) delay(WRITE_INTERVAL_MS)
            // The write goes to the account of the active profile.
            check(profileManager.getProfileIdSync() == plan.profileId) { "Profile changed" }
            // Stopping halfway through a write would leave open whether the tracker has it.
            try {
                withContext(NonCancellable) { writing.withLock { block() } }
            } catch (e: Exception) {
                // A title the tracker does not know must not hold up the rest.
                if (!isAboutTheTitle(e)) throw e
                refused = e
            } finally {
                // Also when the last write failed: after Stop, nobody is waiting for that error.
                currentCoroutineContext().ensureActive()
            }
            onProgress(++done / steps.toFloat())
        }
        try {
            chunks.forEach { chunk ->
                step {
                    fun remember() =
                        sent.merge(plan.profileId to plan.provider, chunk.toSet()) { before, added -> before + added }
                    try {
                        remote.addWatchHistory(chunk)
                    } catch (e: Exception) {
                        // No answer does not mean no effect. Sending it again could count every play twice.
                        if (mayHaveArrived(e)) remember()
                        throw e
                    }
                    remember()
                }
            }
            // After the history, so a rewatch counts as started later. The oldest goes first: the
            // tracker takes the time it hears of each, and the newest has to end up in front.
            plan.inProgress.asReversed().forEach { item ->
                step { remote.saveResumePoint(item, resumePercent(item)) }
            }
            refused?.let { throw it }
        } finally {
            traktRepository.clearContinueWatchingCache()
            traktRepository.invalidateWatchedCache()
        }
    }

    private fun isAboutTheTitle(e: Exception): Boolean = httpStatus(e) in setOf(404, 422)

    /** Any lost connection, except before the request went out. Android words a timeout while connecting like this. */
    private fun mayHaveArrived(e: Exception): Boolean =
        (e is IOException && e !is UnknownHostException && e !is SSLHandshakeException &&
            e.message?.startsWith("failed to connect", ignoreCase = true) != true) ||
            ((httpStatus(e) ?: 0) >= 500 &&
                (e as? HttpException)?.response()?.errorBody()?.string()?.contains(TRAKT_BLOCKED) != true)

    private fun httpStatus(e: Exception): Int? = (e as? HttpException)?.code() ?: (e as? WeTrakrError)?.status

    private companion object {
        const val CHUNK_SIZE = 100
        /** Trakt and Simkl take one write per second. */
        const val WRITE_INTERVAL_MS = 1_100L
    }
}
