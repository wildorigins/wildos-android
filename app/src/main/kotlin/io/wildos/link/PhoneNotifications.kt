package io.wildos.link

import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import io.wildos.link.proto.Packet
import io.wildos.link.proto.text
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/** Mirrors this phone's notifications to the PC, and does what is chosen on them there. */
class PhoneNotifications : NotificationListenerService() {
    override fun onListenerConnected() {
        listener = this
        Link.wake()
        Link.recheck()
    }

    override fun onListenerDisconnected() {
        listener = null
    }

    override fun onNotificationPosted(posted: StatusBarNotification) {
        if (!mirrored(posted)) return
        if (posted.packageName == Telephony.Sms.getDefaultSmsPackage(this) && Link.takers("sms").isNotEmpty()) {
            // The text itself goes to the PC as a text. Anything else this app
            // says (a picture message, an RCS chat) only comes this way, so
            // wait to see whether a text with these words arrived.
            Link.main.postDelayed({ if (!Texts.justArrived(body(posted).text("text"))) sendToAll(posted) }, 1500)
        } else {
            sendToAll(posted)
        }
    }

    override fun onNotificationRemoved(removed: StatusBarNotification) {
        if (!mirrored(removed)) return
        for (pc in Link.takers("notifications")) {
            if (sent[pc]?.remove(removed.key) != null) {
                Link.engine?.send(pc, "kdeconnect.notification") {
                    put("id", removed.key)
                    put("isCancel", true)
                }
            }
        }
    }

    private fun sendToAll(posted: StatusBarNotification) = Link.takers("notifications").forEach { send(it, posted) }

    private fun send(pc: String, posted: StatusBarNotification) {
        val body = body(posted)
        // Apps post the same thing again and again, for a progress bar or a timer.
        val known = sent.getOrPut(pc) { ConcurrentHashMap() }
        if (known.put(posted.key, body.toString()) == body.toString()) return
        if (body.text("title").isEmpty() && body.text("text").isEmpty()) return
        Link.engine?.send(pc, Packet(System.currentTimeMillis(), "kdeconnect.notification", body))
    }

    private fun mirrored(posted: StatusBarNotification) = posted.packageName != packageName &&
        posted.notification.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_LOCAL_ONLY) == 0

    private fun body(posted: StatusBarNotification): JsonObject {
        val n = posted.notification
        val extras = n.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.take(200) ?: ""
        val text = (lastMessage(extras) ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString()?.take(2000) ?: ""
        val ranking = Ranking().takeIf { currentRanking?.getRanking(posted.key, it) == true }
        return buildJsonObject {
            put("id", posted.key)
            put("appName", appName(posted.packageName))
            put("title", title)
            put("text", text)
            put("ticker", if (text.isEmpty()) title else "$title: $text")
            put("time", posted.postTime.toString())
            put("isClearable", posted.isClearable)
            put("silent", posted.isOngoing || (ranking != null && ranking.importance < NotificationManager.IMPORTANCE_DEFAULT))
            val buttons = n.actions?.filter { it.remoteInputs.isNullOrEmpty() && !it.title.isNullOrBlank() } ?: emptyList()
            if (buttons.isNotEmpty()) put("actions", buildJsonArray { buttons.forEach { add(JsonPrimitive(it.title.toString())) } })
            if (replyAction(n) != null) put("requestReplyId", posted.key)
            if (looksLikeCode("$title $text")) put("sensitive", true)
        }
    }

    // A chat's notification holds the whole conversation; the PC wants what was just said.
    private fun lastMessage(extras: Bundle): CharSequence? {
        val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return null
        return Notification.MessagingStyle.Message.getMessagesFromBundleArray(messages).lastOrNull()?.text
    }

    private fun appName(name: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(name, 0)).toString()
    } catch (_: Exception) {
        name
    }

    private fun replyAction(n: Notification) =
        n.actions?.firstOrNull { action -> action.remoteInputs?.any { it.allowFreeFormInput } == true }

    private fun find(key: String) = activeNotifications?.firstOrNull { it.key == key }

    private fun reply(key: String, message: String) {
        val action = find(key)?.let { replyAction(it.notification) } ?: return
        val results = Bundle().apply { action.remoteInputs.forEach { putCharSequence(it.resultKey, message) } }
        val intent = Intent()
        RemoteInput.addResultsToIntent(action.remoteInputs, intent, results)
        action.actionIntent.send(this, 0, intent)
    }

    private fun press(key: String, label: String) {
        find(key)?.notification?.actions?.firstOrNull { it.title?.toString() == label }?.actionIntent?.send()
    }

    companion object {
        @Volatile private var listener: PhoneNotifications? = null

        // What each PC was told of, so reconnecting does not show it all again.
        private val sent = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

        fun component(context: Context) = ComponentName(context, PhoneNotifications::class.java)
        fun allowed(context: Context) = Notices.manager(context).isNotificationListenerAccessGranted(component(context))

        fun connected(pc: String) {
            val service = listener ?: return
            val current = try {
                service.activeNotifications ?: return
            } catch (_: SecurityException) {
                return
            }
            if (sent.containsKey(pc)) {
                current.filter(service::mirrored).forEach { service.send(pc, it) }
            } else {
                // The first time, only what comes from now on.
                sent[pc] = ConcurrentHashMap(current.associate { it.key to service.body(it).toString() })
            }
        }

        fun forget(pc: String) {
            sent.remove(pc)
        }

        fun received(packet: Packet) {
            val service = listener ?: return
            try {
                when (packet.type) {
                    "kdeconnect.notification.request" -> packet.body.text("cancel").takeIf { it.isNotEmpty() }?.let(service::cancelNotification)
                    "kdeconnect.notification.reply" -> service.reply(packet.body.text("requestReplyId"), packet.body.text("message"))
                    "kdeconnect.notification.action" -> service.press(packet.body.text("key"), packet.body.text("action"))
                }
            } catch (_: android.app.PendingIntent.CanceledException) {
                // The app took its notification away in the meantime.
            } catch (_: SecurityException) {
            }
        }
    }
}

private val DIGITS = Regex("(?<![\\d+])\\d{4,8}(?!\\d)")
private val CODE_WORDS = Regex("\\b(code|passcode|otp|pin|verification|verify|one[- ]time|2fa|login|sign[- ]in|security)\\b", RegexOption.IGNORE_CASE)

/** The same test Wild OS Mobile uses for a one-time code. */
fun looksLikeCode(text: String) = DIGITS.containsMatchIn(text) && CODE_WORDS.containsMatchIn(text)
