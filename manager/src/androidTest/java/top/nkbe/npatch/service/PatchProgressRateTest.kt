package top.nkbe.npatch.service

import android.app.Notification
import android.app.NotificationManager
import android.os.Build
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import top.nkbe.npatch.R

class PatchProgressRateTest {
    @get:Rule val activity = ActivityScenarioRule(ComponentActivity::class.java)

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val preparing = context.getString(R.string.patch_stage_preparing)
    private val merging = context.getString(R.string.patch_stage_merging)
    private val firstPhase = PatchForegroundService.Progress(0, 4, "1/4")

    @Before fun startService() {
        assertTrue("Device notification permission must be enabled", manager.areNotificationsEnabled())
        activity.scenario.onActivity { PatchForegroundService.start(it, preparing) }
        awaitProgress(preparing)
    }

    @After fun stopService() {
        PatchForegroundService.stop(context)
    }

    @Test fun downloadBurstFollowedByPreparationPostsLatestMergeProgress() {
        val downloading = context.getString(R.string.patch_stage_downloading)
        for (index in 1..60) {
            val percent = index * 100 / 60
            PatchForegroundService.updateProgress(
                "$downloading (1/1) $percent%",
                PatchForegroundService.Progress(percent, 100, "$percent%"),
            )
            if (percent < 100) SystemClock.sleep(90)
        }
        PatchForegroundService.updateProgress(preparing)
        PatchForegroundService.updateProgress("$merging base.apk (1/4)", firstPhase)
        val latest = "$merging (1/4)"
        repeat(3) { PatchForegroundService.updateProgress(latest, firstPhase) }

        val notification = requireNotNull(awaitProgress(latest))
        // Phase 1 is in progress, so zero of the four phases have completed.
        assertEquals(0, notification.extras.getInt(Notification.EXTRA_PROGRESS, -1))
        assertEquals(4, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX, -1))
        assertFalse(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, true))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            assertEquals("1/4", notification.shortCriticalText)
        }
    }

    @Test fun stoppingWithPendingUpdatesKeepsProgressDismissed() {
        PatchForegroundService.updateProgress("$merging base.apk (1/4)", firstPhase)
        PatchForegroundService.updateProgress("$merging (1/4)", firstPhase)
        PatchForegroundService.stop(context)

        awaitProgress(null)
        val deadline = SystemClock.uptimeMillis() + 2_000
        do {
            SystemClock.sleep(50)
            assertNull("Progress reappeared after stop", activeProgress())
        } while (SystemClock.uptimeMillis() < deadline)
    }

    private fun activeProgress(): Notification? =
        manager.activeNotifications.firstOrNull { it.id == 1001 }?.notification

    private fun awaitProgress(expected: String?): Notification? {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (true) {
            val notification = activeProgress()
            val text = notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            val matches = if (expected == null) notification == null else text == expected
            if (matches) return notification
            if (SystemClock.uptimeMillis() >= deadline) {
                throw AssertionError("Expected progress <$expected>, last notification <$text>")
            }
            SystemClock.sleep(50)
        }
    }
}
