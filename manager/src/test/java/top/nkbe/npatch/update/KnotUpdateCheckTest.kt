package top.nkbe.npatch.update

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import top.nkbe.npatch.repo.KnotRelease
import top.nkbe.npatch.repo.KnotReleaseLoader

class KnotUpdateCheckTest {
    private var enabled = true
    private var prereleases = false
    private var installed: String? = "v1.0.0"
    private val latest = KnotRelease(tagName = "v2.0.0")
    private val firstPage = List(30) { KnotRelease(tagName = "v3.0.0-beta$it", isPrerelease = true) }
    private val events = mutableListOf<String>()

    private fun check(fetch: () -> List<KnotRelease>) = runBlocking {
        checkKnotUpdate(
            backgroundChecks = { enabled },
            includePrereleases = { prereleases },
            installedVersion = { installed },
            fetchReleases = {
                assertFalse(Thread.holdsLock(KnotUpdateChecker))
                fetch()
            },
            notify = { release, current ->
                assertTrue(Thread.holdsLock(KnotUpdateChecker))
                events += "$current -> ${release.version}"
            },
            dismiss = { events += "dismiss" },
        )
    }

    @Test fun findsStableReleaseBeyondFirstPage() {
        check {
            KnotReleaseLoader.fetchPages { page ->
                when (page) {
                    1 -> firstPage
                    2 -> listOf(latest)
                    else -> error("Unexpected page $page")
                }
            }
        }
        assertEquals(listOf("1.0.0 -> 2.0.0"), events)
    }

    @Test fun failedSecondPageKeepsNotificationAndPropagatesErrorForRetry() {
        val result = runCatching {
            check { KnotReleaseLoader.fetchPages { if (it == 1) firstPage else throw IOException() } }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertTrue(events.isEmpty())
    }

    @Test fun ignoresFetchIfChecksWereDisabledOrChannelChanged() {
        check {
            enabled = false
            listOf(latest)
        }
        enabled = true
        prereleases = true
        check {
            prereleases = false
            firstPage
        }
        assertTrue(events.isEmpty())
    }

    @Test fun usesVersionInstalledDuringFetchAndDismissesResolvedUpdates() {
        for (version in listOf("1.5.0 (42)", "2.0.0", null)) {
            check {
                installed = version
                listOf(latest)
            }
        }
        assertEquals(listOf("1.5.0 -> 2.0.0", "dismiss", "dismiss"), events)
    }

    @Test fun openingDetailsOnlySignalsHomeWithoutAccessingNotificationService() {
        val before = KnotUpdateChecker.openRequests.value
        KnotUpdateChecker.requestOpen(before + 1)
        assertEquals(before + 1, KnotUpdateChecker.openRequests.value)
    }
}
