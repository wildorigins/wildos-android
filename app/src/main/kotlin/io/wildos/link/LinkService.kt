package io.wildos.link

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.IBinder

/** Keeps the link up while the app is out of sight. */
class LinkService : Service() {
    override fun onCreate() {
        super.onCreate()
        running = this
        startForeground(Notices.LINK, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        Link.startEngine()
        Status.start(this)
        Calls.start(this)
        Texts.start()
        Photos.start(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int) = START_STICKY
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = null
        Photos.stop(this)
        Texts.stop()
        Calls.stop(this)
        Status.stop(this)
        Ring.stop()
        Link.stopEngine()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val pcs = Link.pcs.value
        val connected = pcs.filter { it.reachable }
        val title = when {
            connected.isNotEmpty() -> getString(R.string.connected_to, connected.joinToString { it.device.name })
            pcs.isNotEmpty() -> getString(R.string.looking_for, pcs.joinToString { it.device.name })
            else -> getString(R.string.ready_to_pair)
        }
        val builder = Notification.Builder(this, Notices.CHANNEL_LINK)
            .setSmallIcon(R.drawable.ic_mark)
            .setContentTitle(title)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        if (connected.any { "clipboard" in it.offers }) {
            val send = Intent(this, ClipboardActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_mark), getString(R.string.send_clipboard),
                    PendingIntent.getActivity(this, 1, send, PendingIntent.FLAG_IMMUTABLE),
                ).build(),
            )
        }
        return builder.build()
    }

    companion object {
        @Volatile private var running: LinkService? = null

        fun refresh() {
            Link.main.post {
                running?.let { it.getSystemService(NotificationManager::class.java).notify(Notices.LINK, it.notification()) }
            }
        }
    }
}

class StartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = Link.wake()
}
