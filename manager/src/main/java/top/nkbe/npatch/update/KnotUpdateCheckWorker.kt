package top.nkbe.npatch.update

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import top.nkbe.npatch.repo.KnotRelease
import top.nkbe.npatch.repo.KnotReleaseLoader
import java.util.concurrent.TimeUnit

/** NPatch 本体の [UpdateCheckWorker] と同じく、Knot の新しいリリースを定期的に確認して通知する。 */
class KnotUpdateCheckWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        return try {
            checkKnotUpdate(
                backgroundChecks = { KnotUpdateChecker.backgroundChecks },
                includePrereleases = { KnotUpdateChecker.includePrereleases },
                installedVersion = { KnotUpdateChecker.installedVersion(applicationContext) },
                fetchReleases = { KnotReleaseLoader.fetchAllReleases(forceRefresh = true).getOrThrow() },
                notify = { release, installed -> KnotUpdateNotifications.notify(applicationContext, release, installed) },
                dismiss = { KnotUpdateNotifications.dismiss(applicationContext) },
            )
            Result.success()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // A temporary connection or API failure must not permanently stop periodic checks.
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val WORK_NAME = "knot-release-check"

        fun schedule(context: Context) {
            KnotUpdateNotifications.dismissIfResolved(context)
            val manager = WorkManager.getInstance(context)
            if (!KnotUpdateChecker.backgroundChecks) {
                manager.cancelUniqueWork(WORK_NAME)
                KnotUpdateNotifications.dismiss(context)
                return
            }
            val request = PeriodicWorkRequestBuilder<KnotUpdateCheckWorker>(6, TimeUnit.HOURS)
                .setInitialDelay(6, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            manager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}

internal suspend fun checkKnotUpdate(
    backgroundChecks: () -> Boolean,
    includePrereleases: () -> Boolean,
    installedVersion: () -> String?,
    fetchReleases: suspend () -> List<KnotRelease>,
    notify: (KnotRelease, String) -> Unit,
    dismiss: () -> Unit,
) {
    if (!backgroundChecks()) return
    fun installed() = installedVersion()?.let(KnotUpdatePolicy::normalizeVersion)
    if (installed() == null) return dismiss()

    val prereleases = includePrereleases()
    val releases = fetchReleases()
    // 通信中の設定変更や Knot の更新・削除を反映し、再確認から通知までを取り消し処理と直列化する。
    synchronized(KnotUpdateChecker) {
        if (!backgroundChecks() || prereleases != includePrereleases()) return
        val current = installed() ?: return dismiss()
        val update = KnotUpdatePolicy.findUpdate(releases, current, prereleases)
        if (update != null) notify(update, current) else dismiss()
    }
}
