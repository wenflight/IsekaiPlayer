package com.fiepi.media.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.fiepi.media.app.R
import com.fiepi.media.app.activity.PlayerActivity
import com.fiepi.media.app.cast.CastSessionManager
import org.koin.android.ext.android.inject

class CastKeepAliveService : Service() {

    private val castSessionManager: CastSessionManager by inject()
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        acquireWifiLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_CAST) {
            castSessionManager.stopCast(syncPositionToPhone = true)
            stopSelf()
            return START_NOT_STICKY
        }

        val deviceName = intent?.getStringExtra(EXTRA_DEVICE_NAME).orEmpty()
            .ifBlank { getString(R.string.cast_title) }
        val mediaTitle = intent?.getStringExtra(EXTRA_MEDIA_TITLE).orEmpty()

        val notification = buildNotification(deviceName, mediaTitle)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID_CAST,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID_CAST, notification)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWifiLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireWifiLock() {
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        @Suppress("DEPRECATION")
        val lockMode = WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wifiManager?.createWifiLock(lockMode, "IsekaiPlayer:CastWifiLock")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
    }

    private fun releaseWifiLock() {
        runCatching {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        }
        wifiLock = null
    }

    private fun createChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID_CAST,
            getString(R.string.cast_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(deviceName: String, mediaTitle: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            PlayerActivity.newResumeCastIntent(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CastKeepAliveService::class.java).apply { action = ACTION_STOP_CAST },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID_CAST)
            .setSmallIcon(R.drawable.ic_notification_playback)
            .setContentTitle(getString(R.string.cast_casting_to, deviceName))
            .setContentText(mediaTitle.ifBlank { getString(R.string.app_name) })
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.cast_stop),
                stopIntent
            )
            .build()
    }

    companion object {
        private const val CHANNEL_ID_CAST = "cast_keep_alive_channel"
        private const val NOTIFICATION_ID_CAST = 4001
        private const val ACTION_STOP_CAST = "com.fiepi.media.app.cast.ACTION_STOP_CAST"
        private const val EXTRA_DEVICE_NAME = "extra_device_name"
        private const val EXTRA_MEDIA_TITLE = "extra_media_title"

        fun start(context: Context, deviceName: String, mediaTitle: String) {
            val intent = Intent(context, CastKeepAliveService::class.java).apply {
                putExtra(EXTRA_DEVICE_NAME, deviceName)
                putExtra(EXTRA_MEDIA_TITLE, mediaTitle)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CastKeepAliveService::class.java))
        }
    }
}
