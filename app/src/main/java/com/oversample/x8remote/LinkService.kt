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
import com.oversample.x8remote.link.Command
import com.oversample.x8remote.link.CommandFault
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
        /* The notification's buttons. The service is running when they are pressed. */
        when (intent?.action) {
            ACTION_DISCONNECT -> return START_NOT_STICKY.also { LinkHub.core.stop() }
            ACTION_RECORD -> return START_NOT_STICKY.also { LinkHub.core.record() }
            ACTION_STOP -> return START_NOT_STICKY.also { LinkHub.core.stopRecording() }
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
        private const val ACTION_RECORD = "com.oversample.x8remote.RECORD"
        private const val ACTION_STOP = "com.oversample.x8remote.STOP"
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
            /* `unlocked`: on the lock screen Android asks for the phone to be unlocked before
               the button acts, so a press in a pocket cannot start or end a take. */
            fun button(request: Int, action: String, label: Int, unlocked: Boolean = false) = Notification.Action.Builder(
                null, context.getString(label),
                PendingIntent.getService(
                    context, request, Intent(context, LinkService::class.java).setAction(action),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            ).setAuthenticationRequired(unlocked).build()
            val (title, text) = lines(context, state)
            val builder = Notification.Builder(context, CHANNEL)
            /* Record and Stop are offered as the page offers them: Record while stopped or
               in standby, Stop while recording or in standby. Neither while one of them is
               under way, or while the X8 has not let the connection in. */
            val underWay = state.command != null && state.command.fault == null
            val idle = state.phase == Phase.READY && state.lock == Lock.OPEN && !underWay
            if (idle && (state.recorder == Recorder.STOPPED || state.recorder == Recorder.STANDBY)) builder.addAction(button(2, ACTION_RECORD, R.string.record, unlocked = true))
            if (idle && (state.recorder == Recorder.RECORDING || state.recorder == Recorder.STANDBY)) builder.addAction(button(3, ACTION_STOP, R.string.stop, unlocked = true))
            return builder
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(text)
                /* A failed command's sentence is longer than one line: pulled down, the
                   notification shows all of it. */
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .addAction(button(1, ACTION_DISCONNECT, R.string.disconnect))
                .build()
        }

        /* A Record or Stop from the notification that is under way or failed, in the page's
           words for the same (TEXT and RESULTS in x8_bt_tab.js). */
        private fun commandLine(context: Context, command: Command?): String? {
            if (command == null) return null
            val name = context.getString(if (command.start) R.string.record else R.string.stop)
            return when (command.fault) {
                null -> context.getString(R.string.command_waiting, name)
                CommandFault.NOT_OPEN -> context.getString(R.string.command_not_open, name)
                CommandFault.GUIDE_ON -> context.getString(R.string.command_guide_on)
                CommandFault.SETTINGS_OPEN -> context.getString(R.string.command_settings_open)
                CommandFault.NO_RESPONSE -> context.getString(R.string.command_no_response)
                CommandFault.NO_ANSWER -> context.getString(R.string.command_no_answer, name)
                CommandFault.UNKNOWN_COMMAND -> context.getString(R.string.command_unknown)
                CommandFault.NOT_SENT -> context.getString(R.string.command_not_sent, name)
            }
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
                    else -> text(R.string.title_connected) to (commandLine(context, state.command) ?: text(
                        when (state.recorder) {
                            Recorder.STOPPED -> R.string.recorder_stopped
                            Recorder.RECORDING -> R.string.recorder_recording
                            Recorder.STANDBY -> R.string.recorder_standby
                            Recorder.PLAYING -> R.string.recorder_playing
                            Recorder.PAUSED -> R.string.recorder_paused
                            Recorder.UNKNOWN, Recorder.OTHER -> R.string.recorder_unknown
                        }
                    ))
                }
            }
        }
    }
}
