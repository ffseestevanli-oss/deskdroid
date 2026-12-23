package io.deskdroid.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * Keeps the native desktop (compositor, KWin, Plasma, apps) running while its
 * window is in the background: a foreground service with a notification.
 *
 * App Mode: the notification brings the desktop back or stops it.
 *
 * Home app (launcher mode): the service still runs, because without it
 * Android ranks the home app's process as background (oom_adj 600 instead of
 * 200 for a foreground service) once an Android app is in front or the screen
 * is off, and the low-memory killer takes the whole desktop, music included.
 * Android won't run a foreground service without a notification, so this one
 * is made as small as Android allows: a minimal channel (no status bar icon,
 * no badge, hidden on the lock screen), one quiet line, no buttons, and on
 * Android 14+ it can be swiped away while the service keeps running. It is
 * posted once per desktop start, so a swiped one stays gone until then.
 */
class NativeDeskService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            NativeDesk.stop(this, "Stop desktop in the notification")
            stopSelf()
            return START_NOT_STICKY
        }
        val home = NativeDesk.isHomeApp(this)
        startForeground(ID, if (home) launcherNotification() else appModeNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        AppLog.i("Desktop service started (" + (if (home) "home app: quiet notification" else "App Mode") + ")")
        return START_NOT_STICKY
    }

    /** App Mode: the desktop is a window you leave, so the notification brings it back or stops it. */
    private fun appModeNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Plasma desktop", NotificationManager.IMPORTANCE_LOW))
        val show = PendingIntent.getActivity(
            this, 10, Intent(this, NativeDeskActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 11, Intent(this, NativeDeskService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("DeskDroid")
            .setContentText("Plasma desktop running · tap to open")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(show)
            .addAction(Notification.Action.Builder(null, "Stop desktop", stop).build())
            .setOngoing(true)
            .build()
    }

    /** Home app: Home already opens the desktop, so nothing to tap and nothing to stop here. */
    private fun launcherNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        // The older home channel had a badge and showed on the lock screen; a
        // channel's settings can't change once made, so it's replaced.
        runCatching { nm.deleteNotificationChannel(OLD_CHANNEL_HOME) }
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_HOME, "Plasma desktop (home app)", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Android needs this to keep the desktop running. Swipe it away to hide it."
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
            }
        )
        return Notification.Builder(this, CHANNEL_HOME)
            .setContentTitle("Desktop running")
            .apply { if (Build.VERSION.SDK_INT >= 34) setContentText("Swipe away to hide") }
            .setSmallIcon(R.drawable.ic_notification)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setShowWhen(false)
            .setLocalOnly(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        const val ACTION_STOP = "io.deskdroid.app.NATIVE_STOP"
        private const val CHANNEL = "nativedesk"
        private const val OLD_CHANNEL_HOME = "nativedesk-home"
        private const val CHANNEL_HOME = "nativedesk-launcher"
        private const val ID = 4
    }
}
