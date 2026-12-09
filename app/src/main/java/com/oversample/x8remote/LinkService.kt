package com.oversample.x8remote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.oversample.x8remote.link.LinkState
import com.oversample.x8remote.link.Lock
import com.oversample.x8remote.link.Phase
import com.oversample.x8remote.link.Recorder

/** Keeps the app running while it holds, or is trying to get, a connection to an X8, and
    shows the connection's state as a notification. The connection itself is LinkHub's.
    The service runs from a press of Connect until the state is IDLE again. */
class LinkService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        LinkHub.init(this)
        if (intent?.action == ACTION_DISCONNECT) {
            LinkHub.core.stop()
            return START_NOT_STICKY
        }
        /* Android ends an app whose service was started with startForegroundService and
           stops before it calls startForeground, so that call comes first, also when the
           connection has ended meanwhile. */
        try {
            startForeground(NOTIFICATION, notification(this, LinkHub.state), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            running = true
            starting = false
            if (LinkHub.state.phase == Phase.IDLE) stopSelf()
        } catch (error: RuntimeException) {
            starting = false
            /* Android refuses a start from the background, or without the Bluetooth
               permission. The connection goes on for as long as the app is on screen. */
            LinkHub.log("The notification could not be shown: ${error.message}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "x8-connection"
        private const val NOTIFICATION = 1
        private const val ACTION_DISCONNECT = "com.oversample.x8remote.DISCONNECT"
        private var running = false
        private var starting = false

        /** Starts, updates or ends the notification for `state`. */
        fun show(context: Context, state: LinkState) {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (state.phase == Phase.IDLE) {
                /* A service that is still starting stops itself in onStartCommand. */
                if (running) context.stopService(Intent(context, LinkService::class.java))
                return
            }
            if (starting) return
            if (!running) {
                starting = true
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, context.getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW).apply {
                        description = context.getString(R.string.channel_description)
                        setShowBadge(false)
                    }
                )
                try {
                    context.startForegroundService(Intent(context, LinkService::class.java))
                } catch (error: RuntimeException) {
                    starting = false
                    LinkHub.log("The notification could not be started: ${error.message}")
                }
            } else {
                manager.notify(NOTIFICATION, notification(context, state))
            }
        }

        private fun notification(context: Context, state: LinkState): Notification {
            val open = PendingIntent.getActivity(
                context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val disconnect = PendingIntent.getService(
                context, 1, Intent(context, LinkService::class.java).setAction(ACTION_DISCONNECT),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val (title, text) = lines(context, state)
            return Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(Notification.Action.Builder(null, context.getString(R.string.disconnect), disconnect).build())
                .build()
        }

        /** The notification's title and the line under it. */
        fun lines(context: Context, state: LinkState): Pair<String, String> {
            fun text(id: Int) = context.getString(id)
            return when (state.phase) {
                Phase.IDLE -> text(R.string.title_idle) to ""
                Phase.CONNECTING -> text(R.string.title_connecting) to ""
                Phase.RECONNECTING -> text(R.string.title_reconnecting) to text(R.string.text_reconnecting)
                Phase.BLUETOOTH_OFF -> text(R.string.title_bluetooth_off) to text(R.string.text_bluetooth_off)
                Phase.READY -> when (state.lock) {
                    Lock.NEEDS_CODE -> text(R.string.title_needs_code) to text(R.string.text_needs_code)
                    Lock.WRONG_CODE -> text(R.string.title_wrong_code) to text(R.string.text_wrong_code)
                    else -> text(R.string.title_connected) to text(
                        when (state.recorder) {
                            Recorder.STOPPED -> R.string.recorder_stopped
                            Recorder.RECORDING -> R.string.recorder_recording
                            Recorder.STANDBY -> R.string.recorder_standby
                            Recorder.PLAYING -> R.string.recorder_playing
                            Recorder.PAUSED -> R.string.recorder_paused
                            Recorder.UNKNOWN, Recorder.OTHER -> R.string.recorder_unknown
                        }
                    )
                }
            }
        }
    }
}
