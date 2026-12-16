package io.github.itzaeksia.tartarus.browser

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
import io.github.itzaeksia.tartarus.R

/**
 * Keeps media playing when Tartarus Browser is in the background or the
 * screen is off, with play/pause controls in the notification.
 */
class MediaPlaybackService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val tab = Browser.tabs.firstOrNull { it.media != null && (it.mediaPlaying || it.id == lastTabId) }
        when (intent?.action) {
            ACTION_TOGGLE -> tab?.media?.let { if (tab?.mediaPlaying == true) it.pause() else it.play() }
            ACTION_STOP -> {
                tab?.media?.pause()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        if (tab == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        lastTabId = tab.id
        val n = notification(tab)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
        return START_NOT_STICKY
    }

    private fun notification(tab: Tab): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Media playback", NotificationManager.IMPORTANCE_LOW),
        )
        fun action(a: String, req: Int) = PendingIntent.getService(
            this, req, Intent(this, MediaPlaybackService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE,
        )
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, BrowserActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val title = tab.mediaTitle.ifBlank { tab.title.ifBlank { tab.host } }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(title)
            .setContentText(tab.mediaArtist.ifBlank { tab.host })
            .setContentIntent(open)
            .setOngoing(tab.mediaPlaying)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(
                Notification.Action.Builder(null, if (tab.mediaPlaying) "Pause" else "Play", action(ACTION_TOGGLE, 1)).build(),
            )
            .addAction(Notification.Action.Builder(null, "Stop", action(ACTION_STOP, 2)).build())
            .setStyle(Notification.MediaStyle().setShowActionsInCompactView(0, 1))
            .build()
    }

    companion object {
        private const val CHANNEL = "media"
        private const val NOTIFICATION_ID = 40
        const val ACTION_TOGGLE = "io.github.itzaeksia.tartarus.media.TOGGLE"
        const val ACTION_STOP = "io.github.itzaeksia.tartarus.media.STOP"
        private var lastTabId = -1L
        private var running = false

        /** Starts, refreshes or stops the service to match what's playing. */
        fun update(context: Context) {
            val playing = Browser.tabs.any { it.mediaPlaying } && Browser.prefs.backgroundPlay
            val intent = Intent(context, MediaPlaybackService::class.java)
            if (playing) {
                running = true
                try {
                    context.startForegroundService(intent)
                } catch (_: Exception) {
                    // Not allowed from the background on some versions; the
                    // next play event while visible starts it.
                }
            } else if (running) {
                // Keep the paused notification so playback can be resumed.
                if (Browser.tabs.none { it.media != null }) {
                    running = false
                    context.stopService(intent)
                } else {
                    try {
                        context.startService(intent)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }
}
