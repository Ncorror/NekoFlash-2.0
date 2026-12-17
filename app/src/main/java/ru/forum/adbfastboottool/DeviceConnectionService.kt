package ru.forum.adbfastboottool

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
import androidx.lifecycle.Observer

/** Keeps the process hosting the selected ADB or Fastboot connection out of the cached state. */
class DeviceConnectionService : Service() {
    private lateinit var session: DeviceViewModel
    private var observing = false
    private var startId = 0
    private val observer = Observer<DeviceViewModel.ConnectionState> { state ->
        if (!keepsConnection(state)) stopSelfResult(startId)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, id: Int): Int {
        startId = id
        session = DeviceSessionStore.get(application)
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(
            CHANNEL_ID, withAppLanguage().getString(R.string.connection_session_title), NotificationManager.IMPORTANCE_LOW
        ))
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(withAppLanguage().getString(R.string.connection_session_title))
            .setContentText(withAppLanguage().getString(R.string.connection_session_notification))
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .build()
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        } catch (_: RuntimeException) {
            session.log(withAppLanguage().getString(R.string.connection_session_failed))
            stopSelfResult(id)
            return START_NOT_STICKY
        }
        if (!observing) {
            observing = true
            session.connectionState.observeForever(observer)
        } else if (!keepsConnection(session.connectionState.value)) {
            stopSelfResult(id)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (observing) session.connectionState.removeObserver(observer)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "device_connection"
        private const val NOTIFICATION_ID = 1402

        internal fun keepsConnection(state: DeviceViewModel.ConnectionState?): Boolean =
            state == DeviceViewModel.ConnectionState.CONNECTING ||
                state == DeviceViewModel.ConnectionState.ADB || state == DeviceViewModel.ConnectionState.FASTBOOT

        /** Called by the visible screen on a connection transition or when returning to a live session. */
        internal fun start(context: Context, session: DeviceViewModel) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, DeviceConnectionService::class.java))
            } catch (_: RuntimeException) {
                session.log(context.withAppLanguage().getString(R.string.connection_session_failed))
            }
        }
    }
}
