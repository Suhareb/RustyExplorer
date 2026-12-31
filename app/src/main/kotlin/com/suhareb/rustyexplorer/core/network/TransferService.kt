package com.suhareb.rustyexplorer.core.network

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.suhareb.rustyexplorer.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the process alive and shows a notification while transfers run. It stops itself when nothing is
 * queued or running; the transfers themselves are driven by [TransferManager].
 */
class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification("Preparing transfers…", 0, true), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        watcher?.cancel()
        watcher = scope.launch {
            TransferManager.items.collect { list ->
                val active = list.filter { it.isActive }
                if (active.isEmpty()) {
                    ServiceCompat.stopForeground(this@TransferService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    val running = active.filter { it.state == TransferState.RUNNING }
                    val done = running.sumOf { it.bytesDone }
                    val total = running.sumOf { it.bytesTotal }
                    val percent = if (total > 0) (done * 100 / total).toInt() else 0
                    val text = "${active.size} transfer${if (active.size == 1) "" else "s"}" +
                        (running.firstOrNull()?.let { " · ${it.label}" } ?: "")
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, notification(text, percent, total <= 0))
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "File transfers", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun notification(text: String, percent: Int, indeterminate: Boolean): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("Rusty Explorer")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent, indeterminate)
            .build()

    companion object {
        private const val CHANNEL_ID = "transfers"
        private const val NOTIFICATION_ID = 7001
    }
}
