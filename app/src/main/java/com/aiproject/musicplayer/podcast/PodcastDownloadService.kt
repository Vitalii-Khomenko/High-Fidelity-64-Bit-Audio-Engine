package com.aiproject.musicplayer.podcast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.aiproject.musicplayer.MainActivity
import com.aiproject.musicplayer.R
import com.aiproject.musicplayer.diag.ErrorLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Keeps the process running, with a progress notification, while [EpisodeDownloads] works. */
class PodcastDownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, getString(R.string.podcast_downloads_channel), NotificationManager.IMPORTANCE_LOW)
            channel.setShowBadge(false)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(0, -1),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
            )
        } catch (e: Exception) {
            // Refused (the daily limit of Android 15): the download goes on while the app is open.
            ErrorLog.warn("podcast", "download service not allowed in the foreground", e)
            stopSelf()
            return START_NOT_STICKY
        }
        scope.coroutineContext[kotlinx.coroutines.Job]?.let { job -> job.children.forEach { it.cancel() } }
        scope.launch {
            EpisodeDownloads.states
                .map { states ->
                    val running = states.values.filterIsInstance<DownloadState.Running>()
                    running.size to if (running.isEmpty()) -1 else running.sumOf { it.percent.coerceAtLeast(0) } / running.size
                }
                .distinctUntilChanged()
                .collect { (count, percent) ->
                    if (count == 0) stopSelf()
                    else getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(count, percent))
                }
        }
        return START_NOT_STICKY
    }

    /** Android 15+: the system's time limit for this kind of service is used up. */
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(count: Int, percent: Int): Notification {
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.podcast_downloading))
            .setContentText(if (count > 0) resources.getQuantityString(R.plurals.episode_count, count, count) else null)
            .setProgress(100, percent.coerceAtLeast(0), percent < 0)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "podcast_downloads"
        private const val NOTIFICATION_ID = 2

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, PodcastDownloadService::class.java))
            } catch (e: Exception) {
                ErrorLog.warn("podcast", "download service not started", e)
            }
        }
    }
}
