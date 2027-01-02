package com.arflix.tv.ui.screens.settings

import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.arflix.tv.R
import com.arflix.tv.data.model.MediaType
import com.arflix.tv.data.repository.ContinueWatchingItem
import com.arflix.tv.data.repository.WatchedTitle
import com.arflix.tv.data.repository.sync.SyncProvider
import com.arflix.tv.data.repository.sync.TrackerImportPlan
import com.arflix.tv.util.DeviceType
import com.arflix.tv.util.LocalDeviceType
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Shows the screen with made-up titles; touches no account. */
@OptIn(ExperimentalTestApi::class)
class TrackerImportDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun plan(): TrackerImportPlan {
        val item = ContinueWatchingItem(id = 1, title = "Example series", mediaType = MediaType.TV, progress = 60,
            season = 1, episode = 4, durationSeconds = 2_700, resumePositionSeconds = 1_620, updatedAtMs = 3)
        return TrackerImportPlan(
            SyncProvider.TRAKT, "fixture",
            inProgress = listOf(
                item,
                item.copy(id = 2, title = "Example film", mediaType = MediaType.MOVIE, season = null, episode = null,
                    durationSeconds = 6_000, resumePositionSeconds = 2_880),
                item.copy(id = 3, title = "Another series")
            ),
            rewatches = setOf(WatchedTitle(MediaType.TV, 1, 1, 4)),
            watched = (1..12).map { WatchedTitle(MediaType.MOVIE, 100 + it) } + (1..86).map { WatchedTitle(MediaType.TV, 200, 1, it) }
        )
    }

    private fun screenshot(name: String) {
        compose.waitForIdle()
        Thread.sleep(1_100)
        File(context.getExternalFilesDir(null), "tracker-import-$name.png").outputStream().use {
            InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private fun walkThrough(device: DeviceType) {
        var state by mutableStateOf(TrackerImportState(plan()))
        var sent = 0
        var dismissed = 0
        compose.setContent {
            CompositionLocalProvider(LocalDeviceType provides device) {
                TrackerImportDialog(state, "example", onSend = { sent++; state = state.copy(phase = TrackerImportPhase.SENDING, progress = 0.4f) }, onRetry = {}, onDismiss = { dismissed++ })
            }
        }
        val send = compose.onNodeWithText(context.getString(R.string.tracker_import_send, "Trakt"))
        val dialog = compose.onNode(isDialog())
        if (device == DeviceType.TV) {
            send.assertIsFocused()
            dialog.performKeyInput { pressKey(Key.Enter) }
            compose.runOnIdle { assertEquals("An OK meant for the screen before must not send", 0, sent) }
        }
        screenshot("${device.name.lowercase()}-ready")
        if (device == DeviceType.TV) dialog.performKeyInput { pressKey(Key.Enter) } else send.performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, sent) }
        if (device == DeviceType.TV) {
            dialog.performKeyInput { pressKey(Key.Enter) }
            compose.runOnIdle { assertEquals("A double press must not stop what it started", 0, dismissed) }
        }
        screenshot("${device.name.lowercase()}-sending")
        state = state.copy(phase = TrackerImportPhase.FAILED)
        compose.onNodeWithText(context.getString(R.string.tracker_import_failed)).assertIsDisplayed()
        state = state.copy(phase = TrackerImportPhase.DONE)
        screenshot("${device.name.lowercase()}-done")
        val close = compose.onNodeWithText(context.getString(R.string.close))
        if (device == DeviceType.TV) {
            close.assertIsFocused()
            dialog.performKeyInput { pressKey(Key.Enter) }
        } else {
            close.performClick()
        }
        compose.runOnIdle { assertEquals(1, dismissed) }
    }

    @Test fun tvRemoteWalksThroughTheImport() = walkThrough(DeviceType.TV)
    @Test fun phoneTapsWalkThroughTheImport() = walkThrough(DeviceType.PHONE)
}
