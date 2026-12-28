package top.nkbe.npatch.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.launch
import top.nkbe.npatch.R
import top.nkbe.npatch.lspApp
import top.nkbe.npatch.ui.activity.MainActivity

class PatchForegroundService : Service() {

    private var progressJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel(this)
        val initial = status.value
        val notification = buildNotification(this, initial)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        progressJob?.cancel()
        running = true
        if (stopRequested) {
            running = false
            stopSelf()
        } else {
            progressJob = lspApp.globalScope.launch(Dispatchers.Main.immediate) {
                publishProgress(initial)
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun publishProgress(initial: Status) {
        // 通知の頻度制限を避け、待機中に届いた進捗は最新の1件だけ送る。
        delay(UPDATE_INTERVAL_MS)
        status.dropWhile { it == initial }.collect { update ->
            if (stopRequested || !canPostNotifications(this)) return@collect
            runCatching {
                NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(this, update))
            }
            delay(UPDATE_INTERVAL_MS)
        }
    }

    override fun onDestroy() {
        progressJob?.cancel()
        running = false
        super.onDestroy()
    }

    data class Progress(val value: Int, val max: Int, val shortText: String)

    private data class Status(val text: String, val progress: Progress? = null)

    companion object {
        private const val CHANNEL_ID = "patch_progress"
        private const val NOTIFICATION_ID = 1001
        private const val UPDATE_INTERVAL_MS = 300L
        private const val COMPLETION_CHANNEL_ID = "patch_completion"
        private const val COMPLETION_NOTIFICATION_ID = 1002

        @Volatile
        private var managerVisible = false

        @Volatile
        private var running = false

        @Volatile
        private var stopRequested = false

        private val status = MutableStateFlow(Status(""))

        fun start(context: Context, text: String) {
            status.value = Status(text)
            stopRequested = false
            runCatching {
                NotificationManagerCompat.from(context).cancel(COMPLETION_NOTIFICATION_ID)
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, PatchForegroundService::class.java),
                )
            }
        }

        fun updateProgress(text: String, progress: Progress? = null) {
            if (!stopRequested) status.value = Status(text, progress)
        }

        fun stop(context: Context) {
            stopRequested = true
            status.value = Status("")
            runCatching {
                if (running) {
                    running = false
                    context.stopService(Intent(context, PatchForegroundService::class.java))
                }
                NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
            }
        }

        fun setManagerVisible(context: Context, visible: Boolean) {
            managerVisible = visible
            if (visible) NotificationManagerCompat.from(context).cancel(COMPLETION_NOTIFICATION_ID)
        }

        fun complete(
            context: Context,
            succeeded: Boolean,
            appLabel: String,
            exportFailed: Boolean = false,
        ) {
            stop(context)
            if (managerVisible || !canPostNotifications(context)) return
            val manager = context.getSystemService<NotificationManager>() ?: return
            manager.createNotificationChannel(
                NotificationChannel(
                    COMPLETION_CHANNEL_ID,
                    context.getString(R.string.patch_result_notification_channel),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
            val title = if (succeeded) {
                R.string.patch_result_notification_success
            } else {
                R.string.patch_result_notification_failure
            }
            val text = when {
                !succeeded -> R.string.patch_result_notification_failure_text
                exportFailed -> R.string.patch_result_notification_export_failed_text
                else -> R.string.patch_result_notification_success_text
            }
            val intent = Intent(context, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
            val notification = NotificationCompat.Builder(context, COMPLETION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(context.getString(title))
                .setContentText(context.getString(text, appLabel))
                .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(text, appLabel)))
                .setContentIntent(
                    PendingIntent.getActivity(
                        context,
                        COMPLETION_NOTIFICATION_ID,
                        intent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
                .setAutoCancel(true)
                .build()
            try {
                NotificationManagerCompat.from(context).notify(COMPLETION_NOTIFICATION_ID, notification)
            } catch (_: SecurityException) {
                // Notification permission can be revoked after the check.
            }
        }

        private fun canPostNotifications(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

        private fun createNotificationChannel(context: Context) {
            val manager = context.getSystemService<NotificationManager>() ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.patch_notification_channel),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { setShowBadge(false) },
            )
        }

        private fun buildNotification(context: Context, status: Status): Notification {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)
                ?: Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val contentIntent = PendingIntent.getActivity(
                context,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val progress = status.progress
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(context.getString(R.string.patch_notification_title))
                .setContentText(
                    status.text.ifEmpty { context.getString(R.string.patch_notification_text) },
                )
                .setContentIntent(contentIntent)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .setOngoing(true)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setProgress(progress?.max ?: 0, progress?.value ?: 0, progress == null)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
                val style = NotificationCompat.ProgressStyle()
                    .setProgressIndeterminate(progress == null)
                if (progress != null) {
                    style.addProgressSegment(NotificationCompat.ProgressStyle.Segment(progress.max))
                        .setProgress(progress.value)
                    builder.setShortCriticalText(progress.shortText)
                }
                builder.setStyle(style).setRequestPromotedOngoing(true)
            }
            return builder.build()
        }
    }
}
