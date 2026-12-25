package com.example.gnssguard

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

/**
 * Foreground service (type "location") that keeps GNSS monitoring, sensor logging and CSV
 * recording running while the screen is off or the app is in the background.
 * It runs exactly while monitoring is on.
 */
class MonitoringService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val controller = MonitoringController.get(this)
        when (intent?.action) {
            ACTION_STOP -> {
                controller.stopMonitoring()
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    buildNotification(),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                    } else 0
                )
                controller.startMonitoring()
                if (intent?.getBooleanExtra(EXTRA_START_RECORDING, false) == true) {
                    controller.startRecording()
                }
            }
        }
        // Not sticky: if the system kills the process we do not silently restart monitoring.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        MonitoringController.get(this).stopMonitoring()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "GNSS monitoring", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openApp = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, MonitoringService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("GNSS Resilience is monitoring")
            .setContentText("GNSS, sensors and recording continue with the screen off")
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(0, "Stop", stop)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "monitoring"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "com.example.gnssguard.STOP"
        private const val EXTRA_START_RECORDING = "startRecording"

        fun start(context: Context, startRecording: Boolean = false) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, MonitoringService::class.java).putExtra(EXTRA_START_RECORDING, startRecording)
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, MonitoringService::class.java).setAction(ACTION_STOP))
        }
    }
}
