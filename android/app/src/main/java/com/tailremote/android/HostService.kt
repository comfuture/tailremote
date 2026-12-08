package com.tailremote.android

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.tailremote.android.host.Host

/**
 * Foreground service that owns the screen-capture grant and the [Host] for as long as the user
 * is sharing. Android requires a `mediaProjection` foreground service to be running before the
 * MediaProjection token is redeemed, and keeps capture alive only while it runs.
 */
class HostService : Service(), Host.Listener {

    private val main = Handler(Looper.getMainLooper())
    private var host: Host? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent)
            else -> shutdown()
        }
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
        val notification = buildNotification(0)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        if (host != null) return
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        try {
            requireNotNull(data) { getString(R.string.error_capture_denied) }
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = requireNotNull(manager.getMediaProjection(resultCode, data)) { getString(R.string.error_capture_denied) }
            val created = Host(this, this)
            created.start(projection)
            host = created
            publish(State(running = true, connections = 0, error = ""))
        } catch (e: Exception) {
            Log.e(TAG, "Could not start hosting", e)
            publish(State(running = false, connections = 0, error = e.message ?: e.javaClass.simpleName))
            shutdown()
        }
    }

    private fun shutdown() {
        val running = host
        host = null
        // Stopping joins encoder and network threads; keep that off the main thread.
        if (running != null) Thread({ running.stop() }, "host-stop").start()
        if (state.running) publish(state.copy(running = false, connections = 0))
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        val running = host
        host = null
        if (running != null) Thread({ running.stop() }, "host-stop").start()
        if (state.running) publish(state.copy(running = false, connections = 0))
        super.onDestroy()
    }

    // ---- Host.Listener ----

    override fun onStateChanged() {
        main.post {
            val current = host ?: return@post
            val connections = current.connections
            publish(state.copy(connections = connections))
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, buildNotification(connections))
        }
    }

    override fun onProjectionStopped() {
        main.post(::shutdown)
    }

    private fun buildNotification(connections: Int): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, HostService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(resources.getQuantityString(R.plurals.status_viewers, connections, connections))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.action_stop), stop).build())
            .build()
    }

    data class State(val running: Boolean, val connections: Int, val error: String)

    companion object {
        private const val TAG = "TailRemote"
        private const val CHANNEL = "host"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_START = "com.tailremote.android.START"
        private const val ACTION_STOP = "com.tailremote.android.STOP"
        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_RESULT_DATA = "resultData"

        /** Latest service state; read and observed on the main thread. */
        var state = State(running = false, connections = 0, error = "")
            private set
        var onStateChanged: (() -> Unit)? = null

        private fun publish(next: State) {
            state = next
            onStateChanged?.invoke()
        }

        fun start(context: Context, resultCode: Int, data: Intent) {
            context.startForegroundService(
                Intent(context, HostService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_RESULT_CODE, resultCode)
                    .putExtra(EXTRA_RESULT_DATA, data),
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, HostService::class.java).setAction(ACTION_STOP))
        }
    }
}
