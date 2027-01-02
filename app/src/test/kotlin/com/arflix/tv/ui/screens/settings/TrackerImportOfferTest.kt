package com.arflix.tv.ui.screens.settings

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.arflix.tv.data.model.MediaType
import com.arflix.tv.data.repository.WatchedTitle
import com.arflix.tv.data.repository.sync.SyncProvider
import com.arflix.tv.data.repository.sync.TrackerHistoryImport
import com.arflix.tv.data.repository.sync.TrackerImportPlan
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class TrackerImportOfferTest {
    private val scheduler = TestCoroutineScheduler()
    private val import = mockk<TrackerHistoryImport>(relaxed = true)
    private lateinit var model: SettingsViewModel

    @Before fun setup() {
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
        model = SettingsViewModel(
            RuntimeEnvironment.getApplication(),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            import
        )
        // Drops the queued start-up work, which needs a real app, before it ever runs.
        model.viewModelScope.coroutineContext.cancelChildren()
        scheduler.advanceUntilIdle()
        // As on a device, where the view model's work starts at once instead of being queued.
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
    }

    @After fun cleanup() {
        model.viewModelScope.cancel()
        scheduler.advanceUntilIdle()
        Dispatchers.resetMain()
    }

    /** The comparison itself runs on another thread. */
    private fun waitFor(provider: SyncProvider, phase: TrackerImportPhase) {
        val end = System.nanoTime() + 5_000_000_000L
        fun shown() = model.uiState.value.trackerImport?.let { it.plan.provider to it.phase }
        while (shown() != provider to phase && System.nanoTime() < end) {
            scheduler.advanceUntilIdle()
            Thread.sleep(5)
        }
        assertEquals(provider to phase, shown())
    }

    private fun plan(provider: SyncProvider) =
        TrackerImportPlan(provider, "p", emptyList(), emptySet(), listOf(WatchedTitle(MediaType.MOVIE, 1)))

    @Test fun aSecondTrackerStillWaitsWhileTheFirstTriesAgain() {
        val comparedAgain = CompletableDeferred<Unit>()
        coEvery { import.plan(any()) } coAnswers { plan(firstArg()) }
        coEvery { import.send(any(), any()) } throws java.io.IOException("offline")
        model.offerTrackerImport(SyncProvider.TRAKT)
        waitFor(SyncProvider.TRAKT, TrackerImportPhase.READY)
        model.offerTrackerImport(SyncProvider.MDBLIST)
        model.sendTrackerImport()
        waitFor(SyncProvider.TRAKT, TrackerImportPhase.FAILED)

        coEvery { import.plan(SyncProvider.TRAKT) } coAnswers { comparedAgain.await(); plan(SyncProvider.TRAKT) }
        model.retryTrackerImport()
        Thread.sleep(200)
        coVerify(exactly = 0) { import.plan(SyncProvider.MDBLIST) }
        comparedAgain.complete(Unit)
        waitFor(SyncProvider.TRAKT, TrackerImportPhase.READY)
        model.dismissTrackerImport()
        waitFor(SyncProvider.MDBLIST, TrackerImportPhase.READY)
    }

    @Test fun aNewTrackerIsNotForgottenWhenCompareGoesOnToTheNextOne() {
        coEvery { import.plan(any()) } coAnswers { plan(firstArg()) }
        @Suppress("UNCHECKED_CAST")
        val state = SettingsViewModel::class.java.getDeclaredField("_uiState").apply { isAccessible = true }
            .get(model) as MutableStateFlow<SettingsUiState>
        state.value = state.value.copy(isTraktAuthenticated = true, isSimklConnected = true)
        model.openTrackerImport()
        waitFor(SyncProvider.TRAKT, TrackerImportPhase.READY)
        model.offerTrackerImport(SyncProvider.MDBLIST)
        model.dismissTrackerImport()
        waitFor(SyncProvider.SIMKL, TrackerImportPhase.READY)
        model.dismissTrackerImport()
        waitFor(SyncProvider.MDBLIST, TrackerImportPhase.READY)
    }

    @Test fun aSecondTrackerWaitsForTheFirst() {
        val compared = CompletableDeferred<Unit>()
        val sent = CompletableDeferred<Unit>()
        coEvery { import.plan(any()) } coAnswers {
            if (firstArg<SyncProvider>() == SyncProvider.TRAKT) compared.await()
            plan(firstArg())
        }
        coEvery { import.send(any(), any()) } coAnswers { sent.await() }

        model.offerTrackerImport(SyncProvider.TRAKT)
        scheduler.advanceUntilIdle()
        model.offerTrackerImport(SyncProvider.MDBLIST)
        scheduler.advanceUntilIdle()
        compared.complete(Unit)
        waitFor(SyncProvider.TRAKT, TrackerImportPhase.READY)

        model.sendTrackerImport()
        scheduler.advanceUntilIdle()
        assertEquals(TrackerImportPhase.SENDING, model.uiState.value.trackerImport?.phase)
        sent.complete(Unit)
        waitFor(SyncProvider.TRAKT, TrackerImportPhase.DONE)

        model.dismissTrackerImport()
        waitFor(SyncProvider.MDBLIST, TrackerImportPhase.READY)
    }
}
