package io.wildos.link

import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import io.wildos.link.proto.Alert
import io.wildos.link.proto.AlertBook
import io.wildos.link.proto.GANGER
import io.wildos.link.proto.GangerFailure
import io.wildos.link.proto.Lines
import io.wildos.link.proto.Packet
import io.wildos.link.proto.Tell
import io.wildos.link.proto.children
import io.wildos.link.proto.text
import java.util.concurrent.ConcurrentHashMap

/** What the agents need, as notifications. They come over the link's own session, with the app closed. */
object AgentAlerts {
    private const val TELL = "ganger-tell"
    private const val SEEN = "ganger-seen-"
    private const val ID = 3
    private val books = ConcurrentHashMap<String, AlertBook>()

    var tell: Tell
        get() = Tell.entries.firstOrNull { it.name == Link.prefs.getString(TELL, null) } ?: Tell.NEEDS
        set(value) {
            Link.prefs.edit().putString(TELL, value.name).apply()
            if (value == Tell.NONE) Notices.manager().activeNotifications.filter { it.id == ID }.forEach { Notices.manager().cancel(it.tag, ID) }
        }

    private fun book(pc: String) = books.getOrPut(pc) {
        AlertBook(Link.prefs.getStringSet(SEEN + pc, null).orEmpty()) { Link.prefs.edit().putStringSet(SEEN + pc, it).apply() }
    }

    fun received(pc: String, packet: Packet) {
        val change = when (packet.type) {
            "wildos.ganger.alert" -> book(pc).arrived(Alert.of(packet.body) ?: return, tell)
            "wildos.ganger.alert.clear" -> book(pc).cleared(packet.body.text("id"))
            "wildos.ganger.alerts" -> book(pc).all(packet.body.children("alerts").mapNotNull(Alert::of), tell)
            else -> return
        }
        change.clear.forEach { Notices.manager().cancel(tag(pc, it), ID) }
        change.show.forEach { show(pc, it) }
    }

    fun forget(pc: String) {
        book(pc).empty().clear.forEach { Notices.manager().cancel(tag(pc, it), ID) }
        books.remove(pc)
        Link.prefs.edit().remove(SEEN + pc).apply()
    }

    private fun tag(pc: String, alert: String) = "$pc/$alert"

    /** [trouble] is why the last answer to it did not get through. */
    private fun show(pc: String, alert: Alert, trouble: String? = null) {
        val context = Link.context
        val title = when (alert.kind) {
            Alert.NETWORK -> context.getString(R.string.alert_network)
            Alert.REVIEW -> context.getString(R.string.alert_review, alert.title)
            Alert.ERROR -> context.getString(R.string.alert_error, alert.title)
            else -> context.getString(R.string.alert_question, alert.title)
        }
        val said = if (alert.kind == Alert.NETWORK) alert.host.ifEmpty { alert.text } else alert.text.ifEmpty { alert.project }
        val text = if (trouble == null) said else "$trouble\n$said"
        fun builder(title: String) = Notification.Builder(context, Notices.CHANNEL_AGENTS)
            .setSmallIcon(R.drawable.ic_ganger_mono).setColor(0xff7c3aed.toInt())
            .setSubText(context.getString(R.string.ganger)).setContentTitle(title)
            .setWhen(alert.at.takeIf { it > 0 } ?: System.currentTimeMillis()).setShowWhen(true)
        val notification = builder(title)
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_STATUS)
            // What the lock screen shows of it when it is told to keep things private.
            .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(builder(context.getString(R.string.alert_private)).build())
            .setContentIntent(opens(pc, alert, reply = false))
            .setAutoCancel(alert.kind == Alert.REVIEW || alert.kind == Alert.ERROR)
            // On its own, as an approval is. In a group without a summary it also makes no sound,
            // which is right with the app in front or when it has been heard before.
            .setGroup(tag(pc, alert.id))
            .setGroupAlertBehavior(if (trouble != null || Agents.inFront) Notification.GROUP_ALERT_SUMMARY else Notification.GROUP_ALERT_ALL)
        actions(pc, alert).forEach(notification::addAction)
        Notices.manager().notify(tag(pc, alert.id), ID, notification.build())
    }

    // Three buttons are all Android shows. When the options do not fit beside
    // Reply none are shown, since some of them would look like all of them.
    private fun actions(pc: String, alert: Alert): List<Notification.Action> {
        val context = Link.context
        if (alert.requestId.isEmpty()) return emptyList()
        if (alert.kind == Alert.NETWORK) return listOf(
            action(pc, alert, NO, context.getString(R.string.net_no)), action(pc, alert, ONCE, context.getString(R.string.net_once)),
        )
        if (alert.kind != Alert.QUESTION) return emptyList()
        val options = alert.options.sortedBy { it.primary }.takeIf { it.size + (if (alert.freeText) 1 else 0) <= 3 }.orEmpty()
        val reply = if (alert.freeText) listOf(action(pc, alert, REPLY, context.getString(R.string.reply))) else emptyList()
        return reply + options.map { action(pc, alert, OPTION + it.id, it.label) }
    }

    private fun action(pc: String, alert: Alert, answer: String, label: String): Notification.Action {
        val context = Link.context
        val new = Build.VERSION.SDK_INT >= 31
        val intent = Intent(context, if (new) AnswerReceiver::class.java else AnswerActivity::class.java)
            .setData(Uri.Builder().scheme("wildos-answer").authority(pc).appendPath(alert.id).appendPath(answer).build())
            .putExtra("pc", pc).putExtra("alert", alert.raw).putExtra("answer", answer)
        // Only the reply is written into by Android; nobody can touch the others.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (answer != REPLY) PendingIntent.FLAG_IMMUTABLE else if (new) PendingIntent.FLAG_MUTABLE else 0
        val pending = if (new) PendingIntent.getBroadcast(context, 0, intent, flags) else PendingIntent.getActivity(context, 0, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags)
        return Notification.Action.Builder(null, label, pending).apply {
            if (answer == REPLY) addRemoteInput(RemoteInput.Builder(REPLY).setLabel(context.getString(R.string.reply_hint, alert.agentName)).build())
            // A phone lying on a table must not answer for its owner.
            if (new) setAuthenticationRequired(true)
        }.build()
    }

    private fun opens(pc: String, alert: Alert, reply: Boolean): PendingIntent {
        val intent = MainActivity.toJob(Link.context, pc, alert.job, alert.kind == Alert.REVIEW, reply)
        return PendingIntent.getActivity(Link.context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /** Sends the answer a button stands for. Only for an unlocked phone. */
    fun answer(intent: Intent) {
        val context = Link.context
        if (context.getSystemService(KeyguardManager::class.java).isDeviceLocked) return
        val pc = intent.getStringExtra("pc") ?: return
        val alert = Lines.parse((intent.getStringExtra("alert") ?: "").toByteArray())?.let(Alert::of) ?: return
        val answer = intent.getStringExtra("answer") ?: return
        val written = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(REPLY)?.toString()?.trim()
        if (answer == REPLY && written.isNullOrEmpty()) return
        if (Link.store.get(pc)?.wants(GANGER) != true) return
        Link.wake()
        Thread {
            Link.awake {
                try {
                    Agents.once(pc) {
                        when (answer) {
                            NO -> it.network(alert.job, alert.requestId, once = false)
                            ONCE -> it.network(alert.job, alert.requestId, once = true)
                            REPLY -> it.answer(alert.job, alert.requestId, null, written)
                            else -> it.answer(alert.job, alert.requestId, answer.removePrefix(OPTION), null)
                        }
                    }
                    Notices.manager().cancel(tag(pc, alert.id), ID)
                } catch (e: GangerFailure) {
                    Log.i(Link.TAG, "An answer did not arrive: ${e.code}")
                    // Answered elsewhere or gone, there is nothing left to answer.
                    if (e.code == "conflict" || e.code == "not_found" || !book(pc).knows(alert.id)) Notices.manager().cancel(tag(pc, alert.id), ID)
                    else show(pc, alert, Agents.words(e.code, Link.nameOf(pc)))
                }
            }
        }.start()
    }

    private const val NO = "no"
    private const val ONCE = "once"
    private const val REPLY = "reply"
    private const val OPTION = "option:"
}

class AnswerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = AgentAlerts.answer(intent)
}

/** The same on Android 11, where a button cannot ask for the unlock by itself. */
class AnswerActivity : ComponentActivity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (!keyguard.isKeyguardLocked) return done()
        keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = done()
            override fun onDismissCancelled() = finish()
            override fun onDismissError() = finish()
        })
    }

    private fun done() {
        AgentAlerts.answer(intent)
        finish()
    }
}
