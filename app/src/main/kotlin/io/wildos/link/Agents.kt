package io.wildos.link

import android.widget.Toast
import io.wildos.link.proto.Entry
import io.wildos.link.proto.GANGER
import io.wildos.link.proto.GangerClient
import io.wildos.link.proto.GangerFailure
import io.wildos.link.proto.Job
import io.wildos.link.proto.Lines
import io.wildos.link.proto.Note
import io.wildos.link.proto.OpenJob
import io.wildos.link.proto.Plan
import io.wildos.link.proto.SecureChannel
import io.wildos.link.proto.Snapshot
import io.wildos.link.proto.Types
import io.wildos.link.proto.child
import io.wildos.link.proto.long
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** How things stand with Ganger on the PC. */
enum class Reach {
    LIVE,
    /** On its way: nothing to worry anybody with yet. */
    JOINING,
    AWAY,
    /** The PC is there and Ganger is not running on it. */
    CLOSED,
    /** Turned off for this phone on the PC. */
    REFUSED,
}

/** The jobs on a PC, as last heard. [heard] is by this phone's clock. */
data class Jobs(val pc: String, val name: String, val reach: Reach, val snapshot: Snapshot?, val heard: Long) {
    val live get() = reach == Reach.LIVE || reach == Reach.JOINING

    /** How long ago something was, going by the PC's clock, which may not agree with this one's. */
    fun age(since: Long, now: Long): Long = if (snapshot == null || since == 0L) 0 else (snapshot.at + (now - heard) - since).coerceAtLeast(0)

    /** How long until something, by the same clock. */
    fun left(until: Long, now: Long): Long = if (snapshot == null) 0 else (until - snapshot.at - (now - heard)).coerceAtLeast(0)
}

/** The job whose chat is open. */
data class OpenChat(
    val id: String, val open: OpenJob? = null, val entries: List<Entry> = emptyList(), val failed: Boolean = false,
    /** Sent from here and not yet in the chat the PC sends back. */
    val sending: String = "",
    /** The last thing said is waiting for the agent to finish what it is doing. */
    val nextStep: Boolean = false,
)

/** Work that is being split into jobs. [plan] is null until the PC has it. */
data class Planned(val id: String, val pc: String, val text: String, val agent: String, val plan: Plan? = null, val lost: Boolean = false)

/**
 * Ganger on the PC, for the screens. One stream is open while the app is in
 * front, and nothing at all runs behind it: alerts come over the link itself.
 */
object Agents {
    val jobs = MutableStateFlow<Jobs?>(null)
    val chat = MutableStateFlow<OpenChat?>(null)
    val plans = MutableStateFlow<List<Planned>>(emptyList())

    /** Requests answered here that the PC's list still shows. */
    val answered = MutableStateFlow<Set<String>>(emptySet())

    /** Jobs being merged or sent back right now. */
    val busy = MutableStateFlow<Set<String>>(emptySet())

    // Kept here so that turning the phone or losing the PC loses neither.
    val notes = MutableStateFlow<Map<String, List<Note>>>(emptyMap())
    val drafts = MutableStateFlow<Map<String, String>>(emptyMap())

    private class Heard(val snapshot: Snapshot, val raw: JsonObject, val at: Long)
    private class Live(val pc: String, val client: GangerClient)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val lock = Object()
    private val heard = ConcurrentHashMap<String, Heard>()
    // A plan can be there before the answer that names it has been dealt with.
    private val early = ConcurrentHashMap<String, Plan>()
    private val looked = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var live: Live? = null
    @Volatile private var ready = false
    @Volatile private var visible = false
    @Volatile private var closedBy: String? = null
    @Volatile private var since = 0L
    private var stirred = false
    private var keeper: Thread? = null
    private val leave = Runnable {
        visible = false
        poke()
    }
    private val settled = Runnable { publish() }
    private val saveSoon = Runnable { scope.launch(Dispatchers.IO) { save() } }

    // Whether anybody is looking

    /** The app is on the screen, where the jobs that need someone are counted. */
    @Volatile var inFront = false
        private set

    fun shown() {
        inFront = true
        Link.main.removeCallbacks(leave)
        if (!visible) {
            visible = true
            since = System.currentTimeMillis()
            closedBy = null
        }
        synchronized(lock) {
            if (keeper == null) keeper = Thread(::keep, "agents").apply { isDaemon = true; start() }
        }
        poke()
    }

    /** A moment longer, for someone who only looks something up elsewhere. */
    fun hidden() {
        inFront = false
        Link.main.postDelayed(leave, 20_000)
    }

    /** Something about the link changed. */
    fun poke() {
        val at = live
        if (at != null && at.pc != target()) at.client.close()
        synchronized(lock) {
            stirred = true
            lock.notifyAll()
        }
        publish()
    }

    /** The PC whose jobs are shown: the one chosen in Link when it has Ganger, or else the first that does. */
    private fun shownPc(): Pc? = Link.pcs.value.filter { it.agents }.let { all -> all.firstOrNull { it.device.id == Link.chosen.value } ?: all.firstOrNull() }

    private fun target(): String? = shownPc()?.device?.id?.takeIf { visible && Link.engine?.usable(it, GANGER) == true }

    private fun keep() {
        var pause = 0L
        while (true) {
            val pc = synchronized(lock) {
                while (target() == null) lock.wait()
                stirred = false
                target()
            } ?: continue
            val greeted = talk(pc)
            closedBy = if (greeted == false) pc else null
            pause = if (greeted == true) 500 else (pause * 2).coerceIn(2_000, 30_000)
            publish()
            synchronized(lock) { if (!stirred) lock.wait(pause) }
        }
    }

    /** Until the stream ends. Whether Ganger said anything, or null when the PC could not be reached after all. */
    private fun talk(pc: String): Boolean? {
        val stream = try {
            open(pc)
        } catch (_: IOException) {
            return null
        }
        val client = GangerClient(stream.input, stream.output, stream::close, Events(pc))
        live = Live(pc, client)
        // The choice may have changed while this was opening.
        if (target() != pc) client.close()
        client.run()
        live = null
        ready = false
        since = System.currentTimeMillis()
        plans.update { all -> all.map { if (it.pc == pc && it.plan == null) it.copy(lost = true) else it } }
        save()
        return client.greeted
    }

    private fun open(pc: String): SecureChannel =
        (Link.engine ?: throw IOException("The link is not running")).openStream(pc, Types.GANGER_STREAM) { put("kind", "phone") }

    private class Events(private val pc: String) : GangerClient.Events {
        override fun snapshot(snapshot: Snapshot, raw: JsonObject) {
            heard[pc] = Heard(snapshot, raw, System.currentTimeMillis())
            looked.add(pc)
            val open = snapshot.all.flatMap { listOfNotNull(it.question?.requestId, it.network?.requestId) }.toSet()
            answered.update { it intersect open }
            val first = !ready
            ready = true
            publish()
            if (first) chat.value?.let { load(it.id) }
            Link.main.removeCallbacks(saveSoon)
            Link.main.postDelayed(saveSoon, 3_000)
        }

        override fun chat(job: String, reset: Boolean, entries: List<Entry>) = chat.update { now ->
            if (now?.id != job) return@update now
            val said = entries.any { it.kind == "user" && it.text.trim() == now.sending }
            now.copy(entries = Entry.merge(now.entries, entries, reset), sending = if (said) "" else now.sending, nextStep = now.nextStep && entries.all { it.kind == "user" })
        }

        override fun plan(plan: Plan) {
            early[plan.id] = plan
            plans.update { all -> all.map { if (it.id == plan.id) it.copy(plan = plan, lost = false) else it } }
        }
    }

    private fun publish() {
        val pc = shownPc()
        if (pc == null) {
            jobs.value = null
            return
        }
        val id = pc.device.id
        if (looked.add(id)) read(id)?.let { heard.putIfAbsent(id, it) }
        val engine = Link.engine
        val waited = System.currentTimeMillis() - since
        val reach = when {
            live?.pc == id && ready -> Reach.LIVE
            engine?.usable(id, GANGER) == true -> if (closedBy == id) Reach.CLOSED else Reach.JOINING
            waited < GRACE -> Reach.JOINING
            engine?.reachable(id) == true -> Reach.REFUSED
            else -> Reach.AWAY
        }
        if (reach == Reach.JOINING) {
            Link.main.removeCallbacks(settled)
            Link.main.postDelayed(settled, GRACE)
        }
        val last = heard[id]
        jobs.value = Jobs(id, pc.device.name, reach, last?.snapshot, last?.at ?: 0)
    }

    // The last list, for when the PC is out of reach

    private val sealer by lazy { KeystoreSealer() }
    private fun file(pc: String) = File(Link.context.filesDir, "agents-$pc")

    private fun read(pc: String): Heard? = try {
        Lines.parse(sealer.open(file(pc).readBytes()))?.let { kept -> kept.child("snapshot")?.let { Heard(Snapshot.of(it), it, kept.long("heard")) } }
    } catch (_: Exception) {
        null
    }

    @Synchronized private fun save() {
        for ((pc, last) in heard) {
            if (Link.store.get(pc)?.wants(GANGER) != true) continue
            try {
                file(pc).writeBytes(sealer.seal(buildJsonObject { put("heard", last.at); put("snapshot", last.raw) }.toString().toByteArray()))
            } catch (_: Exception) {
            }
        }
    }

    /** The switch was turned off or the PC unlinked: nothing of it stays here. */
    fun forget(pc: String) {
        live?.takeIf { it.pc == pc }?.client?.close()
        heard.remove(pc)
        file(pc).delete()
        plans.update { all -> all.filter { it.pc != pc } }
        AgentAlerts.forget(pc)
        poke()
    }

    // Asking for things

    private fun client(pc: String): GangerClient {
        // Coming back to the app, the first tap can be sooner than the connection.
        for (i in 0 until 40) {
            live?.takeIf { it.pc == pc && ready }?.let { return it.client }
            if (jobs.value?.takeIf { it.pc == pc }?.live != true) break
            Thread.sleep(100)
        }
        throw GangerFailure(GangerFailure.AWAY)
    }

    /** Asks the PC, and says on the main thread how it went. Carries on when the screen it came from is gone. */
    fun <T> ask(what: (GangerClient) -> T, then: (Result<T>) -> Unit = ::complain) {
        val pc = jobs.value?.pc
        scope.launch {
            then(withContext(Dispatchers.IO) { runCatching { what(client(pc ?: throw GangerFailure(GangerFailure.AWAY))) } })
        }
    }

    /** For an answer given outside the app: over the stream that is open, or one just for this. */
    fun <T> once(pc: String, what: (GangerClient) -> T): T {
        live?.takeIf { it.pc == pc && ready }?.let { return what(it.client) }
        Link.engine?.dialNow()
        for (i in 0 until 80) if (Link.engine?.usable(pc, GANGER) == true) break else Thread.sleep(100)
        val stream = try {
            open(pc)
        } catch (_: IOException) {
            throw GangerFailure(GangerFailure.AWAY)
        }
        val client = GangerClient(stream.input, stream.output, stream::close, object : GangerClient.Events {})
        Thread(client::run, "agents-once").apply { isDaemon = true }.start()
        try {
            return what(client)
        } finally {
            client.close()
        }
    }

    /** Something that only needs doing, and saying so. */
    fun act(done: String, then: () -> Unit = {}, what: (GangerClient) -> Unit) = ask(what) { result ->
        if (result.isSuccess) {
            then()
            say(done)
        } else complain(result)
    }

    fun act(done: Int, then: () -> Unit = {}, what: (GangerClient) -> Unit) = act(Link.context.getString(done), then, what)

    // Reviews

    /** An empty note takes away the one on that line. */
    fun note(job: String, note: Note) = notes.update { all ->
        val others = all[job].orEmpty().filter { it.path != note.path || it.side != note.side || it.line != note.line }
        val now = if (note.text.isEmpty()) others else others + note
        if (now.isEmpty()) all - job else all + (job to now)
    }

    fun merge(job: String, then: () -> Unit) {
        busy.update { it + job }
        ask({ it.merge(job) }) { result ->
            busy.update { it - job }
            result.onSuccess { base ->
                notes.update { it - job }
                then()
                say(Link.context.getString(R.string.merged, base.ifEmpty { "main" }))
            }
            complain(result)
        }
    }

    fun sendBack(job: Job, all: List<Note>, then: () -> Unit) {
        busy.update { it + job.id }
        ask({ it.sendBack(job.id, all) }) { result ->
            busy.update { it - job.id }
            if (result.isSuccess) {
                notes.update { it - job.id }
                then()
                say(Link.context.getString(R.string.sent_back, job.agentName))
            }
            complain(result)
        }
    }

    // New jobs

    fun start(pc: String, text: String, project: String, agent: String, split: Boolean) {
        draft(NEW, "")
        ask({ it.new(text, project, agent, split) }) { result ->
            result.onSuccess { id ->
                if (id.isNotEmpty()) plans.update { it + Planned(id, pc, text, agent, early[id]) }
                say(Link.context.getString(if (split) R.string.planning_now else R.string.started))
            }
            if (result.isFailure && drafts.value[NEW].isNullOrEmpty()) draft(NEW, text)
            complain(result)
        }
    }

    fun dropPlan(id: String) {
        early.remove(id)
        plans.update { all -> all.filter { it.id != id } }
    }

    fun startPlan(id: String) = settle(id, R.string.started) { it.startPlan(id) }
    fun discard(id: String) = settle(id, null) { it.discardPlan(id) }
    private fun settle(id: String, done: Int?, what: (GangerClient) -> Unit) {
        val plan = plans.value.firstOrNull { it.id == id } ?: return
        dropPlan(id)
        ask(what) { result ->
            if (result.isSuccess) done?.let { say(Link.context.getString(it)) } else {
                plans.update { it + plan }
                complain(result)
            }
        }
    }

    fun openChat(id: String) {
        if (chat.value?.id == id) return
        chat.value = OpenChat(id)
        load(id)
    }

    fun load(id: String) = ask({ it.open(id) }) { got ->
        chat.update { now -> if (now?.id != id) now else now.copy(open = got.getOrNull() ?: now.open, failed = got.isFailure) }
    }

    fun closeChat() {
        val id = chat.value?.id ?: return
        chat.value = null
        ask({ it.closeJob(id) }) {}
    }

    /** Answers a question or an address. It leaves the list at once, and comes back if that did not work. */
    fun answer(requestId: String, how: (GangerClient) -> Unit, failed: () -> Unit = {}) {
        answered.update { it + requestId }
        ask(how) { result ->
            if (result.isFailure) {
                answered.update { it - requestId }
                failed()
                complain(result)
            }
        }
    }

    fun draft(key: String, text: String) = drafts.update { if (text.isEmpty()) it - key else it + (key to text) }

    /** What was written under a job: the answer to its question, or a message. Put back when it did not arrive. */
    fun say(job: Job, text: String) {
        val question = job.question?.takeIf { it.freeText && it.requestId !in answered.value }
        draft(job.id, "")
        chat.update { if (it?.id == job.id) it.copy(sending = text) else it }
        fun undo() {
            if (drafts.value[job.id].isNullOrEmpty()) draft(job.id, text)
            chat.update { if (it?.id == job.id) it.copy(sending = "") else it }
        }
        if (question != null) return answer(question.requestId, { it.answer(job.id, question.requestId, null, text) }, ::undo)
        ask({ it.message(job.id, text) }) { result ->
            if (result.isFailure) undo() else if (job.state == Job.WORKING) chat.update { if (it?.id == job.id) it.copy(nextStep = true) else it }
            complain(result)
        }
    }

    // Words

    fun name() = jobs.value?.name ?: "PC"

    fun words(code: String, name: String = name()): String = Link.context.run {
        when (code) {
            GangerFailure.AWAY -> getString(R.string.cant_reach, name)
            GangerFailure.LOST -> getString(R.string.fail_lost, name)
            "not_found" -> getString(R.string.fail_gone)
            "conflict" -> getString(R.string.fail_changed)
            "not_supported" -> getString(R.string.fail_cannot)
            "merge_conflict" -> getString(R.string.fail_merge)
            else -> getString(R.string.fail_other)
        }
    }

    fun complain(result: Result<*>) {
        val why = result.exceptionOrNull() ?: return
        say(words((why as? GangerFailure)?.code ?: "failed"))
    }

    fun say(text: String) = Toast.makeText(Link.context, text, if (text.length > 40) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()

    /** Long enough for the phone to change networks without the screen saying so. */
    private const val GRACE = 3_000L
}
