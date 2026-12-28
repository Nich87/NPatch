package top.nkbe.npatch.ui.page

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import top.nkbe.npatch.repo.KnotRelease

class HomeKnotReleasesTest {
    private val cached = listOf(KnotRelease(tagName = "v2.0.0"))
    private val fresh = listOf(KnotRelease(tagName = "v3.0.0"))

    @Test fun notificationHidesPreviousReleaseUntilForcedRefreshSucceeds() = runBlocking {
        val state = HomeKnotReleases()
        state.load(false, false, cached) { Result.success(cached) }
        val success = state.load(true, false, cached) { force ->
            assertTrue(force)
            assertTrue(state.loading)
            assertTrue(state.releases.isEmpty())
            Result.success(fresh)
        }
        assertTrue(success)
        assertFalse(state.loading)
        assertEquals(fresh, state.releases)
    }

    @Test fun failedNotificationRefreshDoesNotOfferCachedDownload() = runBlocking {
        val state = HomeKnotReleases()
        val success = state.load(true, false, cached) { Result.failure(IOException()) }
        assertFalse(success)
        assertFalse(state.loading)
        assertTrue(state.releases.isEmpty())
    }

    @Test fun ordinaryHomeLoadStillShowsCacheWhenOffline() = runBlocking {
        val state = HomeKnotReleases()
        state.load(false, false, cached) { force ->
            assertFalse(force)
            assertEquals(cached, state.releases)
            Result.failure(IOException())
        }
        assertEquals(cached, state.releases)
    }
}
