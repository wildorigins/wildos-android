package io.wildos.link.proto

import kotlinx.serialization.json.JsonObject

/** Something an agent on the PC wants the person to know. */
data class Alert(
    val id: String, val kind: String, val job: String, val title: String, val project: String, val agentName: String, val text: String,
    val options: List<Choice>, val freeText: Boolean, val requestId: String, val host: String, val at: Long,
    /** As it came, to put it up again later. */
    val raw: String = "",
) {
    companion object {
        const val QUESTION = "question"
        const val NETWORK = "network"
        const val REVIEW = "review"
        const val ERROR = "error"

        fun of(o: JsonObject) = Alert(
            o.text("id"), o.text("kind"), o.text("job"), o.text("title").take(200), o.text("project").take(200), o.text("agentName").take(100), o.text("text").take(2000),
            o.children("options").map { Choice(it.text("id"), it.text("label").take(200), it.flag("primary")) }.filter { it.id.isNotEmpty() },
            o.flag("freeText"), o.text("requestId"), o.text("host").take(300), o.time("at"), o.toString(),
        ).takeIf { it.id.isNotEmpty() && it.id.length <= 200 }
    }
}

/** Which alerts become a notification. */
enum class Tell {
    NEEDS, DONE, NONE;

    fun wants(kind: String) = when (this) {
        NEEDS -> kind != Alert.REVIEW
        DONE -> true
        NONE -> false
    }
}

/**
 * Which alerts of one PC are up. The PC sends everything open each time the
 * phone connects, so what was shown already is remembered, even when it was
 * swiped away or the app was restarted since.
 */
class AlertBook(seen: Set<String> = emptySet(), private val keep: (Set<String>) -> Unit = {}) {
    class Change(val show: List<Alert>, val clear: List<String>)

    private val seen = LinkedHashSet(seen)

    @Synchronized fun arrived(alert: Alert, tell: Tell): Change {
        if (!tell.wants(alert.kind) || !seen.add(alert.id)) return Change(emptyList(), emptyList())
        save()
        return Change(listOf(alert), emptyList())
    }

    @Synchronized fun cleared(id: String): Change {
        if (seen.remove(id)) save()
        return Change(emptyList(), listOf(id))
    }

    /** The whole list: what is new is shown, what is no longer in it goes. */
    @Synchronized fun all(alerts: List<Alert>, tell: Tell): Change {
        val open = alerts.map { it.id }.toSet()
        val gone = seen.filter { it !in open }
        val new = alerts.filter { tell.wants(it.kind) && it.id !in seen }.distinctBy { it.id }
        if (gone.isNotEmpty() || new.isNotEmpty()) {
            seen.removeAll(gone.toSet())
            new.forEach { seen.add(it.id) }
            save()
        }
        return Change(new, gone)
    }

    /** Whether it is still open, as far as the PC has said. */
    @Synchronized fun knows(id: String) = id in seen

    /** Everything goes: the switch was turned off, or the PC unlinked. */
    @Synchronized fun empty(): Change {
        val gone = seen.toList()
        seen.clear()
        save()
        return Change(emptyList(), gone)
    }

    private fun save() = keep(seen.toSet())
}
