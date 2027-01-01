package io.wildos.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.atomic.AtomicInteger

/** This app's own notifications. */
object Notices {
    const val LINK = 1
    const val RING = 2
    const val CHANNEL_LINK = "link"
    const val CHANNEL_FILES = "files"
    const val CHANNEL_APPROVE = "approve"
    const val CHANNEL_RING = "ring"
    const val CHANNEL_AGENTS = "agents"
    private val next = AtomicInteger(100)

    fun createChannels(context: Context) {
        fun channel(id: String, name: Int, importance: Int) = NotificationChannel(id, context.getString(name), importance)
        manager(context).createNotificationChannels(
            listOf(
                channel(CHANNEL_LINK, R.string.channel_link, NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
                channel(CHANNEL_FILES, R.string.channel_files, NotificationManager.IMPORTANCE_DEFAULT),
                channel(CHANNEL_APPROVE, R.string.channel_approve, NotificationManager.IMPORTANCE_HIGH),
                channel(CHANNEL_AGENTS, R.string.channel_agents, NotificationManager.IMPORTANCE_HIGH),
                // The ringing makes its own sound, at alarm volume.
                channel(CHANNEL_RING, R.string.channel_ring, NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) },
            ),
        )
    }

    fun manager(context: Context = Link.context): NotificationManager = context.getSystemService(NotificationManager::class.java)
    fun newId() = next.incrementAndGet()

    fun builder(channel: String, title: String, text: String = ""): Notification.Builder =
        Notification.Builder(Link.context, channel).setSmallIcon(R.drawable.ic_mark).setContentTitle(title).setContentText(text)
            .setAutoCancel(true)

    /** A button that does its work in ActionReceiver. */
    fun button(label: Int, action: String, id: Int, extra: String = ""): Notification.Action {
        val intent = Intent(Link.context, ActionReceiver::class.java).setAction(action).putExtra("id", id).putExtra("extra", extra)
        val pending = PendingIntent.getBroadcast(Link.context, id, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Action.Builder(null, Link.context.getString(label), pending).build()
    }

    fun show(id: Int, notification: Notification) = manager().notify(id, notification)
}

class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val extra = intent.getStringExtra("extra") ?: ""
        when (intent.action) {
            COPY -> Clip.put(extra, false)
            STOP_RING -> Ring.stop()
            DENY -> Approvals.answer(extra, false)
            NO_LIVE -> Live.refuse("declined")
            STOP_LIVE -> LiveService.stop()
        }
        Notices.manager(context).cancel(intent.getIntExtra("id", 0))
    }

    companion object {
        const val COPY = "copy"
        const val STOP_RING = "stop-ring"
        const val DENY = "deny"
        const val NO_LIVE = "no-live"
        const val STOP_LIVE = "stop-live"
    }
}
