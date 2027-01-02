package com.arflix.tv.data.repository.simkl

import com.arflix.tv.data.api.SimklApi
import com.arflix.tv.data.api.SimklEpisodeRef
import com.arflix.tv.data.api.SimklIds
import com.arflix.tv.data.api.SimklMovieRef
import com.arflix.tv.data.api.SimklScrobbleBody
import com.arflix.tv.data.api.SimklShowRef
import com.arflix.tv.data.model.MediaType
import com.arflix.tv.util.AppLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import retrofit2.HttpException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SimklScrobbler @Inject constructor(
    private val simklApi: SimklApi,
    private val authManager: SimklAuthManager
) {
    private enum class Action { START, PAUSE, STOP }

    private data class Command(
        val action: Action,
        val accountIdentity: String,
        val body: SimklScrobbleBody,
        val mediaType: MediaType,
        val tmdbId: Int,
        val season: Int? = null,
        val episode: Int? = null,
        /** Told how the write ended, for a sender that waits for it. */
        val result: CompletableDeferred<Unit>? = null
    )

    private companion object {
        const val WRITE_LOCK_MS = 20_500L
    }

    private val clientId: String get() = authManager.effectiveClientId
    internal var queueScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queueMutex = Mutex()
    private var hasWritten = false
    private var lastWriteAt = 0L
    private val commandQueue = ArrayDeque<Command>()
    private var workerJob: Job? = null
    internal var elapsedRealtimeMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }

    private fun normalizeProgress(progress: Float): Float {
        // Enforce consistent 0.0 - 100.0 scale without multiplier heuristic
        return progress.coerceIn(0f, 100f)
    }

    suspend fun scrobbleStart(
        mediaType: MediaType,
        tmdbId: Int,
        progress: Float,
        season: Int? = null,
        episode: Int? = null,
        isAnime: Boolean = false
    ) {
        val token = authManager.getAccessToken() ?: return
        val body = buildScrobbleBody(mediaType, tmdbId, progress, season, episode, isAnime)

        submit(Command(Action.START, authManager.cacheIdentity(token), body, mediaType, tmdbId, season, episode))
    }

    suspend fun scrobblePause(
        mediaType: MediaType,
        tmdbId: Int,
        progress: Float,
        season: Int? = null,
        episode: Int? = null,
        isAnime: Boolean = false
    ) {
        val token = authManager.getAccessToken() ?: return
        val body = buildScrobbleBody(mediaType, tmdbId, progress, season, episode, isAnime)

        submit(Command(Action.PAUSE, authManager.cacheIdentity(token), body, mediaType, tmdbId, season, episode))
    }

    /** A pause that returns once Simkl has it, which takes up to 20 seconds per write, and throws when Simkl refused it. */
    suspend fun saveResumePoint(mediaType: MediaType, tmdbId: Int, progress: Float, season: Int?, episode: Int?) {
        val token = checkNotNull(authManager.getAccessToken()) { "SIMKL is not connected" }
        val body = buildScrobbleBody(mediaType, tmdbId, progress, season, episode, isAnime = false)
        val result = CompletableDeferred<Unit>()
        submit(Command(Action.PAUSE, authManager.cacheIdentity(token), body, mediaType, tmdbId, season, episode, result))
        result.await()
    }

    suspend fun scrobbleStop(
        mediaType: MediaType,
        tmdbId: Int,
        progress: Float,
        season: Int? = null,
        episode: Int? = null,
        isAnime: Boolean = false
    ) {
        val token = authManager.getAccessToken() ?: return
        val body = buildScrobbleBody(mediaType, tmdbId, progress, season, episode, isAnime)

        submit(Command(Action.STOP, authManager.cacheIdentity(token), body, mediaType, tmdbId, season, episode))
    }

    private fun isSameMedia(a: Command, b: Command): Boolean {
        if (a.accountIdentity != b.accountIdentity || a.mediaType != b.mediaType || a.tmdbId != b.tmdbId) return false
        return if (a.mediaType == MediaType.TV) {
            a.season == b.season && a.episode == b.episode
        } else {
            true
        }
    }

    private suspend fun submit(command: Command) {
        var immediate: Command? = null
        queueMutex.withLock {
            val now = elapsedRealtimeMs()
            val remaining = if (hasWritten) {
                WRITE_LOCK_MS - (now - lastWriteAt)
            } else {
                0L
            }
            if (remaining <= 0L && commandQueue.isEmpty() && workerJob == null) {
                hasWritten = true
                lastWriteAt = now
                immediate = command
            } else {
                val tail = commandQueue.lastOrNull()
                if (tail != null && isSameMedia(tail, command) && tail.action != Action.STOP && command.action != Action.STOP) {
                    // The newer position of the same title takes its place.
                    commandQueue.removeLast().result?.complete(Unit)
                    commandQueue.addLast(command)
                } else {
                    commandQueue.addLast(command)
                }
                ensureWorkerLocked()
            }
        }
        immediate?.let { execute(it) }
    }

    private fun ensureWorkerLocked() {
        if (workerJob?.isActive == true) return
        workerJob = queueScope.launch {
            while (true) {
                var waitTime = 0L
                val nextCommand: Command? = queueMutex.withLock {
                    if (commandQueue.isEmpty()) {
                        workerJob = null
                        return@launch
                    }
                    val now = elapsedRealtimeMs()
                    val remaining = if (hasWritten) {
                        WRITE_LOCK_MS - (now - lastWriteAt)
                    } else {
                        0L
                    }
                    if (remaining > 0L) {
                        waitTime = remaining
                        null
                    } else {
                        hasWritten = true
                        lastWriteAt = now
                        commandQueue.removeFirst()
                    }
                }

                if (nextCommand != null) {
                    execute(nextCommand)
                } else if (waitTime > 0L) {
                    delay(waitTime)
                }
            }
        }
    }

    private suspend fun execute(command: Command) {
        val failure = write(command)
        if (failure == null) command.result?.complete(Unit) else command.result?.completeExceptionally(failure)
    }

    /** Null when Simkl took it. */
    private suspend fun write(command: Command): Exception? {
        try {
            val activeToken = authManager.getAccessToken() ?: return IllegalStateException("SIMKL is not connected")
            // V2 access tokens rotate. Keep queued events for the same connection,
            // but never send them after an account/profile connection has changed.
            if (command.accountIdentity != authManager.cacheIdentity(activeToken)) return IllegalStateException("SIMKL account changed")
            val authHeader = "Bearer $activeToken"
            val response = when (command.action) {
                Action.START -> simklApi.scrobbleStart(authHeader, clientId, command.body)
                Action.PAUSE -> simklApi.scrobblePause(authHeader, clientId, command.body)
                Action.STOP -> simklApi.scrobbleStop(authHeader, clientId, command.body)
            }
            if (!response.isSuccessful) {
                AppLogger.e(
                    "SimklScrobbler",
                    "${command.action} rejected for tmdbId=${command.tmdbId}: HTTP ${response.code()}"
                )
                return HttpException(response)
            }
            return null
        } catch (e: Exception) {
            AppLogger.e(
                "SimklScrobbler",
                "Error scrobbling ${command.action} for tmdbId=${command.tmdbId}: ${e.message}"
            )
            return e
        }
    }

    private fun buildScrobbleBody(
        mediaType: MediaType,
        tmdbId: Int,
        progress: Float,
        season: Int?,
        episode: Int?,
        isAnime: Boolean
    ): SimklScrobbleBody {
        val normProgress = normalizeProgress(progress)
        return if (mediaType == MediaType.MOVIE) {
            SimklScrobbleBody(
                movie = SimklMovieRef(ids = SimklIds(tmdb = tmdbId)),
                progress = normProgress
            )
        } else {
            val series = SimklShowRef(
                ids = SimklIds(tmdb = tmdbId),
                useTvdbAnimeSeasons = if (isAnime) true else null
            )
            SimklScrobbleBody(
                show = series,
                episode = if (season != null && episode != null) {
                    SimklEpisodeRef(season = season, number = episode)
                } else null,
                progress = normProgress
            )
        }
    }
}
