package com.phoneuse.elder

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
import android.util.Log
import androidx.core.app.NotificationCompat
import com.phoneuse.R
import com.phoneuse.ui.MainActivity

/**
 * Un-dismissable Foreground Service that keeps the Elderly Voice Agent & Accessibility companion process
 * alive 24/7 against Samsung One UI / Android background process reclamation, and provides quick notification
 * actions ("開啟主畫面" / "緊急求救").
 */
class ElderKeepAliveService : Service() {

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        startInForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SOS_FROM_NOTIF -> {
                EmergencySosExecutor.trigger(this, "點擊常駐通知緊急求救")
            }
            ACTION_LISTEN_FROM_NOTIF -> {
                ElderVoiceController.toggleHandsFreeListening(this, fromOutsideApp = true)
            }
            else -> startInForeground()
        }
        return START_STICKY
    }

    private fun startInForeground() {
        val notification = buildOngoingNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not startForeground: ${e.message}")
        }
    }

    private fun buildOngoingNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            1001,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val listenIntent = Intent(this, ElderKeepAliveService::class.java).apply {
            action = ACTION_LISTEN_FROM_NOTIF
        }
        val listenPi = PendingIntent.getService(
            this,
            1002,
            listenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val sosIntent = Intent(this, ElderKeepAliveService::class.java).apply {
            action = ACTION_SOS_FROM_NOTIF
        }
        val sosPi = PendingIntent.getService(
            this,
            1003,
            sosIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_phoneuse)
            .setContentTitle("長輩語音與緊急守護待命中")
            .setContentText("長按音量下鍵 3 秒或展開手機即可說話；遇緊急狀況說「救命」即刻撥號")
            .setContentIntent(openPi)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "點此說話", listenPi)
            .addAction(0, "緊急求救", sosPi)

        return builder.build().apply {
            flags = flags or Notification.FLAG_NO_CLEAR or Notification.FLAG_ONGOING_EVENT
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "ElderKeepAliveService"
        const val CHANNEL_ID = "elder_keep_alive_channel"
        const val NOTIFICATION_ID = 8801
        const val ACTION_LISTEN_FROM_NOTIF = "com.phoneuse.elder.ACTION_LISTEN_FROM_NOTIF"
        const val ACTION_SOS_FROM_NOTIF = "com.phoneuse.elder.ACTION_SOS_FROM_NOTIF"

        fun ensureChannel(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "長輩語音守護常駐服務",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "確保長輩語音控制、音量鍵盲按喚醒與離線緊急求助全天候運作不被系統休眠"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }

        fun ensureRunning(context: Context) {
            val app = context.applicationContext
            if (!ElderConfigStore.current(app).elderlyModeEnabled) return
            runCatching {
                val intent = Intent(app, ElderKeepAliveService::class.java)
                app.startForegroundService(intent)
            }.onFailure {
                Log.w(TAG, "ensureRunning skipped (background restriction): ${it.message}")
            }
        }
    }
}
