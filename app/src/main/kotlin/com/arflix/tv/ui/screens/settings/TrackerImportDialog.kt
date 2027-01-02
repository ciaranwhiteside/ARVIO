package com.arflix.tv.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import com.arflix.tv.R
import com.arflix.tv.data.model.MediaType
import com.arflix.tv.data.repository.ContinueWatchingItem
import com.arflix.tv.data.repository.sync.SyncProvider
import com.arflix.tv.data.repository.sync.TrackerImportPlan
import com.arflix.tv.data.repository.watchedTitle
import com.arflix.tv.ui.skin.resolveAccentColor
import com.arflix.tv.ui.theme.ArflixTypography
import com.arflix.tv.ui.theme.BackgroundElevated
import com.arflix.tv.ui.theme.MotionDialog
import com.arflix.tv.ui.theme.Pink
import com.arflix.tv.ui.theme.SuccessGreen
import com.arflix.tv.ui.theme.TextPrimary
import com.arflix.tv.ui.theme.TextSecondary
import com.arflix.tv.ui.theme.contrastingContentColor
import com.arflix.tv.util.LocalDeviceType

enum class TrackerImportPhase { READY, SENDING, DONE, FAILED }

data class TrackerImportState(
    val plan: TrackerImportPlan,
    val phase: TrackerImportPhase = TrackerImportPhase.READY,
    val progress: Float = 0f,
    /** Other connected trackers still to compare after this one. */
    val next: List<SyncProvider> = emptyList()
)

internal val SyncProvider.displayName: String
    get() = when (this) {
        SyncProvider.TRAKT -> "Trakt"
        SyncProvider.MDBLIST -> "MDBList"
        SyncProvider.SIMKL -> "Simkl"
        SyncProvider.WETRAKR -> "WeTrakr"
        SyncProvider.NONE -> ""
    }

private const val SHOWN_IN_PROGRESS = 2
/** The dialog comes up by itself and its button changes meaning: an OK meant for what was there before does nothing. */
private const val ACCIDENTAL_SELECT_MS = 1_000L

@Composable
internal fun TrackerImportDialog(
    state: TrackerImportState,
    username: String?,
    onSend: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit
) {
    val plan = state.plan
    val tracker = plan.provider.displayName
    val isMobile = LocalDeviceType.current.isTouchDevice()
    val accentColor = resolveAccentColor(fallback = Pink)
    val firstButton = remember { FocusRequester() }
    val shownAt = remember(state.phase) { android.os.SystemClock.elapsedRealtime() }

    @Composable
    fun Buttons(primary: String, onPrimary: () -> Unit, secondary: String? = null) {
        @Composable
        fun Button(label: String, isPrimary: Boolean, onClick: () -> Unit) = ActivationDialogButton(
            label = label,
            isPrimary = isPrimary,
            accentColor = accentColor,
            accentContentColor = contrastingContentColor(accentColor),
            fillWidth = isMobile,
            focusRequester = firstButton.takeIf { isPrimary },
            onClick = onClick
        )
        val content = @Composable {
            Button(primary, true) {
                if (android.os.SystemClock.elapsedRealtime() - shownAt > ACCIDENTAL_SELECT_MS) onPrimary()
            }
            secondary?.let { Button(it, false, onDismiss) }
        }
        if (isMobile) Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
        else Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { content() }
    }

    MotionDialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        LaunchedEffect(state.phase) { firstButton.requestFocus() }
        // A tap beside the dialog must not stop a running import.
        ModalScrim(onDismiss = { if (state.phase != TrackerImportPhase.SENDING) onDismiss() }) {
            Column(
                modifier = Modifier
                    .then(
                        if (isMobile) Modifier.fillMaxWidth(0.92f).widthIn(max = 520.dp) else Modifier.width(560.dp)
                    )
                    .padding(vertical = 16.dp)
                    .background(BackgroundElevated, RoundedCornerShape(16.dp))
                    .border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(16.dp))
                    .verticalScroll(rememberScrollState())
                    .padding(if (isMobile) 20.dp else 28.dp)
            ) {
                when (state.phase) {
                    TrackerImportPhase.READY -> {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Default.CheckCircle, null, tint = SuccessGreen, modifier = Modifier.size(18.dp))
                            Text(
                                text = if (username.isNullOrBlank()) stringResource(R.string.tracker_import_connected, tracker)
                                    else stringResource(R.string.tracker_import_connected_as, tracker, username),
                                style = ArflixTypography.caption,
                                color = TextSecondary
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        Heading(
                            stringResource(R.string.tracker_import_title),
                            stringResource(R.string.tracker_import_subtitle, tracker)
                        )
                        Spacer(Modifier.height(20.dp))
                        InProgress(plan)
                        Watched(plan, tracker)
                        Spacer(Modifier.height(8.dp))
                        Buttons(
                            primary = stringResource(R.string.tracker_import_send, tracker),
                            onPrimary = onSend,
                            secondary = stringResource(R.string.tracker_import_not_now)
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = stringResource(R.string.tracker_import_footer, tracker),
                            style = ArflixTypography.caption,
                            color = TextSecondary
                        )
                    }
                    TrackerImportPhase.SENDING -> {
                        Heading(
                            stringResource(R.string.tracker_import_sending, tracker),
                            stringResource(R.string.tracker_import_sending_desc)
                        )
                        Spacer(Modifier.height(20.dp))
                        LinearProgressIndicator(
                            progress = state.progress,
                            modifier = Modifier.fillMaxWidth(),
                            color = accentColor,
                            trackColor = Color.White.copy(alpha = 0.08f)
                        )
                        Spacer(Modifier.height(24.dp))
                        Buttons(stringResource(R.string.tracker_import_stop), onDismiss)
                    }
                    TrackerImportPhase.DONE -> {
                        Icon(Icons.Default.CheckCircle, null, tint = SuccessGreen, modifier = Modifier.size(40.dp))
                        Spacer(Modifier.height(12.dp))
                        Heading(
                            stringResource(R.string.tracker_import_done),
                            stringResource(R.string.tracker_import_done_desc, tracker)
                        )
                        Spacer(Modifier.height(24.dp))
                        Buttons(stringResource(R.string.close), onDismiss)
                    }
                    TrackerImportPhase.FAILED -> {
                        Heading(
                            stringResource(R.string.tracker_import_failed),
                            stringResource(R.string.tracker_import_failed_desc, tracker)
                        )
                        Spacer(Modifier.height(24.dp))
                        Buttons(stringResource(R.string.setup_try_again), onRetry, stringResource(R.string.tracker_import_not_now))
                    }
                }
            }
        }
    }
}

@Composable
private fun Heading(title: String, text: String) {
    Text(title, style = ArflixTypography.sectionTitle, color = TextPrimary)
    Spacer(Modifier.height(6.dp))
    Text(text, style = ArflixTypography.body, color = TextSecondary)
}

@Composable
private fun InProgress(plan: TrackerImportPlan) {
    if (plan.inProgress.isEmpty()) return
    Text(
        text = stringResource(R.string.tracker_import_in_progress, plan.inProgress.size),
        style = ArflixTypography.cardTitle,
        color = TextPrimary
    )
    Spacer(Modifier.height(10.dp))
    // Rewatches first: those are the ones that seem lost without this.
    val shown = plan.inProgress.sortedByDescending { it.watchedTitle() in plan.rewatches }.take(SHOWN_IN_PROGRESS)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        shown.forEach { item ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier.size(width = 80.dp, height = 45.dp).clip(RoundedCornerShape(6.dp))
                        .background(Color.White.copy(alpha = 0.08f))
                ) {
                    AsyncImage(
                        model = item.episodeStillPath ?: item.backdropPath ?: item.posterPath,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.matchParentSize()
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(item.title, style = ArflixTypography.body, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(positionLabel(item), style = ArflixTypography.caption, color = TextSecondary, maxLines = 1)
                }
                if (item.watchedTitle() in plan.rewatches) {
                    Text(
                        text = stringResource(R.string.tracker_import_rewatch),
                        style = ArflixTypography.caption,
                        color = SuccessGreen,
                        modifier = Modifier.background(SuccessGreen.copy(alpha = 0.14f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
        }
    }
    val more = plan.inProgress.size - shown.size
    if (more > 0) {
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.tracker_import_more, more), style = ArflixTypography.caption, color = TextSecondary)
    }
    Spacer(Modifier.height(18.dp))
}

@Composable
private fun Watched(plan: TrackerImportPlan, tracker: String) {
    if (plan.watched.isEmpty()) return
    val counts = listOfNotNull(
        plan.movieCount.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.tracker_import_movies, it, it) },
        plan.episodeCount.takeIf { it > 0 }?.let { pluralStringResource(R.plurals.tracker_import_episodes, it, it) }
    )
    Text(
        text = stringResource(R.string.tracker_import_watched, counts.joinToString(", ")),
        style = ArflixTypography.cardTitle,
        color = TextPrimary
    )
    Spacer(Modifier.height(4.dp))
    Text(
        text = when (plan.provider) {
            SyncProvider.TRAKT, SyncProvider.SIMKL -> stringResource(R.string.tracker_import_undated)
            else -> stringResource(R.string.tracker_import_dated_today, tracker)
        },
        style = ArflixTypography.caption,
        color = TextSecondary
    )
    Spacer(Modifier.height(18.dp))
}

@Composable
private fun positionLabel(item: ContinueWatchingItem): String {
    val minutesLeft = ((item.durationSeconds - item.resumePositionSeconds) / 60L).toInt()
    val left = if (item.durationSeconds > 0L && item.resumePositionSeconds > 0L && minutesLeft > 0) {
        stringResource(R.string.live_player_minutes_left, minutesLeft)
    } else {
        stringResource(R.string.tracker_import_percent, item.progress)
    }
    return if (item.mediaType == MediaType.TV) "S${item.season} E${item.episode} · $left" else left
}
