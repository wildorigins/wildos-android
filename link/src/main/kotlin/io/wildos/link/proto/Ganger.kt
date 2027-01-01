package io.wildos.link.proto

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

// What Ganger on the PC says about its jobs. Read leniently: a field that is
// missing or of the wrong kind is empty, and never the end of the list it is in.

data class Named(val id: String, val name: String)
data class Choice(val id: String, val label: String, val primary: Boolean)
data class Question(val requestId: String, val text: String, val options: List<Choice>, val freeText: Boolean)
data class NetworkAsk(val requestId: String, val host: String, val holdUntil: Long)
data class Part(val index: Int, val total: Int)

data class Job(
    val id: String, val title: String, val project: String, val agent: String, val agentName: String, val state: String, val since: Long,
    val part: Part?, val line: String, val question: Question?, val network: NetworkAsk?, val error: String,
    val files: Int?, val checks: String, val waitsFor: List<Int>, val chat: Boolean,
) {
    companion object {
        const val NEEDS_YOU = "needs_you"
        const val REVIEW = "review"
        const val WORKING = "working"
        const val UP_NEXT = "up_next"
        const val STOPPED = "stopped"

        /** A chat that waits for someone to say something. */
        const val IDLE = "idle"

        fun of(o: JsonObject) = Job(
            o.text("id"), o.text("title"), o.text("project"), o.text("agent"), o.text("agentName").ifEmpty { o.text("agent") }, o.text("state"), o.time("since"),
            o.child("part")?.let { Part(it.long("index").toInt(), it.long("total").toInt()) },
            o.text("line"),
            o.child("question")?.let { Question(it.text("requestId"), it.text("text"), choices(it), it.flag("freeText")) },
            o.child("network")?.let { NetworkAsk(it.text("requestId"), it.text("host"), it.time("holdUntil")) },
            o.text("error"), o.number("files"), o.text("checks"),
            o.items("waitsFor").mapNotNull { (it as? JsonPrimitive)?.content?.toIntOrNull() }, o.flag("chat"),
        )
    }
}

data class Snapshot(
    val at: Long, val paused: Boolean, val working: Int, val needsYou: List<Job>, val review: List<Job>, val active: List<Job>, val upNext: List<Job>, val chats: List<Job>,
    val projects: List<Named>, val project: String, val agents: List<Named>, val agent: String,
) {
    val all get() = needsYou + review + active + upNext + chats
    fun job(id: String) = all.firstOrNull { it.id == id }

    companion object {
        fun of(o: JsonObject) = Snapshot(
            o.time("at"), o.flag("paused"), o.long("working").toInt(), jobs(o, "needsYou"), jobs(o, "review"), jobs(o, "active"), jobs(o, "upNext"), jobs(o, "chats"),
            named(o, "projects"), o.text("project"), named(o, "agents"), o.text("agent"),
        )

        private fun jobs(o: JsonObject, key: String) = o.children(key).map(Job::of).filter { it.id.isNotEmpty() }.distinctBy { it.id }
        private fun named(o: JsonObject, key: String) = o.children(key).map { Named(it.text("id"), it.text("name")) }.filter { it.id.isNotEmpty() }
    }
}

data class ToolUse(val icon: String, val text: String, val result: String, val failed: Boolean)
data class Entry(val key: String, val kind: String, val text: String, val at: Long, val tools: List<ToolUse>) {
    companion object {
        fun of(o: JsonObject) = Entry(
            o.text("key"), o.text("kind"), o.text("text"), o.time("at"),
            o.children("tools").map { ToolUse(it.text("icon"), it.text("text"), it.text("result"), it.flag("failed")) },
        )

        /** A chat after an event: replaced whole, or each entry in the place its key has, new ones last. */
        fun merge(old: List<Entry>, new: List<Entry>, reset: Boolean): List<Entry> {
            val byKey = LinkedHashMap<String, Entry>()
            if (!reset) old.forEach { byKey[it.key] = it }
            new.forEach { byKey[it.key] = it }
            return byKey.values.toList()
        }
    }
}

data class Preview(val port: Int, val url: String)
data class OpenJob(val job: Job, val preview: Preview?, val canMessage: Boolean) {
    companion object {
        fun of(o: JsonObject) = OpenJob(
            Job.of(o.child("job") ?: JsonObject(emptyMap())),
            o.child("preview")?.let { Preview(it.long("port").toInt(), it.text("url")) }?.takeIf { it.port in 1..65535 },
            o.flag("canMessage"),
        )
    }
}

data class ChangedFile(val path: String, val added: Int, val removed: Int, val status: String) {
    companion object {
        fun list(o: JsonObject) = o.children("files").map { ChangedFile(it.text("path"), it.long("added").toInt(), it.long("removed").toInt(), it.text("status")) }
    }
}

data class DiffLine(val kind: String, val old: Int?, val new: Int?, val text: String)
data class Diff(val lines: List<DiffLine>, val truncated: Boolean) {
    companion object {
        fun of(o: JsonObject) = Diff(o.children("lines").map { DiffLine(it.text("kind"), it.number("old"), it.number("new"), it.text("text")) }, o.flag("truncated"))
    }
}

data class Check(val label: String, val state: String, val detail: String)
data class Review(val summary: String, val checks: List<Check>, val files: List<ChangedFile>, val base: String, val canMerge: Boolean) {
    companion object {
        fun of(o: JsonObject) = Review(
            o.text("summary"), o.children("checks").map { Check(it.text("label"), it.text("state"), it.text("detail")) },
            ChangedFile.list(o), o.text("base"), o.flag("canMerge"),
        )
    }
}

data class Note(val path: String, val line: Int, val side: String, val quote: String, val text: String)
data class Checkpoint(val id: String, val at: Long, val label: String, val kind: String)
data class PastJob(val id: String, val title: String, val project: String, val agent: String, val outcome: String, val finishedAt: Long)
data class PlannedJob(val title: String, val description: String, val after: List<Int>)
data class Plan(val id: String, val error: String, val title: String, val jobs: List<PlannedJob>)
data class Limit(val agent: String, val name: String, val label: String, val percent: Int, val resetsAt: Long)

private fun choices(o: JsonObject) = o.children("options").map { Choice(it.text("id"), it.text("label"), it.flag("primary")) }.filter { it.id.isNotEmpty() }

fun JsonObject.child(key: String): JsonObject? = this[key] as? JsonObject
fun JsonObject.children(key: String): List<JsonObject> = items(key).filterIsInstance<JsonObject>()
fun JsonObject.number(key: String): Int? = if (this[key] == null || this[key] is JsonNull) null else long(key).toInt()

/** An ISO 8601 time in milliseconds, 0 without one. */
fun JsonObject.time(key: String): Long = text(key).let {
    if (it.isEmpty()) 0 else try {
        Instant.parse(it).toEpochMilli()
    } catch (_: DateTimeParseException) {
        0
    }
}

/** Why something asked of Ganger did not happen: a code of its own, or `lost` when the connection went first. */
class GangerFailure(val code: String, message: String = code) : Exception(message) {
    companion object {
        const val LOST = "lost"

        /** Never sent: there was no connection to begin with. */
        const val AWAY = "away"
    }
}

/**
 * Talks to Ganger over a stream: JSON lines, each answer matched to what was
 * asked by its number. When the stream ends, whatever is still waiting fails
 * at once, and nothing is ever asked twice.
 */
class GangerClient(private val input: LineInput, private val output: OutputStream, private val hangUp: () -> Unit, private val events: Events) {
    interface Events {
        fun hello(name: String) {}
        fun snapshot(snapshot: Snapshot, raw: JsonObject) {}
        fun chat(job: String, reset: Boolean, entries: List<Entry>) {}
        fun plan(plan: Plan) {}
    }

    private val next = AtomicLong()
    private val waiting = ConcurrentHashMap<Long, CompletableFuture<JsonObject>>()
    @Volatile private var over = false

    /** Whether Ganger said anything at all. The PC closes the stream without a byte when it is not running. */
    @Volatile var greeted = false
        private set

    /** Reads until the stream ends, on the calling thread. */
    fun run() {
        try {
            while (true) {
                val line = input.line() ?: break
                Lines.parse(line)?.let(::handle)
            }
        } catch (_: IOException) {
        } finally {
            close()
        }
    }

    private fun handle(o: JsonObject) {
        val event = o.text("event")
        if (event.isEmpty()) {
            val waiter = waiting.remove(o.long("id", -1)) ?: return
            val error = o.child("error")
            if (error != null) waiter.completeExceptionally(GangerFailure(error.text("code").ifEmpty { "failed" }, error.text("message")))
            else waiter.complete(o.child("result") ?: JsonObject(emptyMap()))
            return
        }
        val data = o.child("data") ?: return
        when (event) {
            "hello" -> { greeted = true; events.hello(data.text("name")) }
            "snapshot" -> events.snapshot(Snapshot.of(data), data)
            "chat" -> events.chat(data.text("id"), data.flag("reset"), data.children("entries").map(Entry::of).filter { it.key.isNotEmpty() })
            "plan" -> events.plan(
                Plan(
                    data.text("planId"), data.text("error"), data.text("title"),
                    data.children("jobs").map { j -> PlannedJob(j.text("title"), j.text("description"), j.items("after").mapNotNull { (it as? JsonPrimitive)?.content?.toIntOrNull() }) },
                ),
            )
        }
    }

    /** Asks and waits for the answer. Not for the UI thread. */
    @Throws(GangerFailure::class)
    fun request(method: String, seconds: Long = 20, params: JsonObjectBuilder.() -> Unit = {}): JsonObject {
        val id = next.incrementAndGet()
        val answer = CompletableFuture<JsonObject>()
        waiting[id] = answer
        val line = (buildJsonObject {
            put("id", id)
            put("method", method)
            put("params", buildJsonObject(params))
        }.toString() + "\n").toByteArray()
        if (line.size > MAX_LINE) {
            waiting.remove(id)
            throw GangerFailure("failed", "Too long to send")
        }
        try {
            synchronized(output) {
                output.write(line)
                output.flush()
            }
        } catch (_: IOException) {
            close()
        }
        // The stream may have ended before this was among those waiting.
        if (over) waiting.remove(id)?.completeExceptionally(GangerFailure(GangerFailure.LOST))
        try {
            return answer.get(seconds, TimeUnit.SECONDS)
        } catch (e: ExecutionException) {
            throw e.cause as? GangerFailure ?: GangerFailure("failed")
        } catch (_: TimeoutException) {
            waiting.remove(id)
            // A PC that says nothing for this long is gone, whatever the socket thinks.
            close()
            throw GangerFailure(GangerFailure.LOST)
        }
    }

    fun close() {
        over = true
        hangUp()
        waiting.keys.toList().forEach { waiting.remove(it)?.completeExceptionally(GangerFailure(GangerFailure.LOST)) }
    }

    // The methods, by the names the contract gives them.

    fun open(job: String) = OpenJob.of(request("job.open") { put("id", job) })
    fun closeJob(job: String) { request("job.close") { put("id", job) } }
    fun message(job: String, text: String) { request("job.message") { put("id", job); put("text", text) } }
    fun answer(job: String, requestId: String, option: String?, text: String?) {
        request("job.answer") {
            put("id", job)
            put("requestId", requestId)
            if (option != null) put("optionId", option)
            if (text != null) put("text", text)
        }
    }

    /** `always` opens an address for good, so it cannot be sent without the proof that a person was there. */
    fun network(job: String, requestId: String, once: Boolean) = network(job, requestId, if (once) "once" else "deny")
    fun networkAlways(job: String, requestId: String, @Suppress("UNUSED_PARAMETER") proof: Proof) = network(job, requestId, "always")
    private fun network(job: String, requestId: String, answer: String) {
        request("network.answer") { put("id", job); put("requestId", requestId); put("answer", answer) }
    }

    fun changes(job: String) = ChangedFile.list(request("job.changes") { put("id", job) })
    fun diff(job: String, path: String) = Diff.of(request("job.diff") { put("id", job); put("path", path) })
    fun review(job: String) = Review.of(request("job.review") { put("id", job) })
    fun sendBack(job: String, notes: List<Note>) {
        request("job.sendBack", LONG) {
            put("id", job)
            put("comments", buildJsonArray {
                notes.forEach { add(buildJsonObject { put("path", it.path); put("line", it.line); put("side", it.side); put("quote", it.quote); put("text", it.text) }) }
            })
        }
    }

    fun merge(job: String) = request("job.merge", LONG) { put("id", job) }.text("base")
    fun handOff(job: String, agent: String) { request("job.handOff", LONG) { put("id", job); put("agent", agent) } }
    fun checkpoints(job: String) = request("job.checkpoints") { put("id", job) }.children("checkpoints")
        .map { Checkpoint(it.text("id"), it.time("at"), it.text("label"), it.text("kind")) }
    fun restore(job: String, checkpoint: String) { request("job.restore", LONG) { put("id", job); put("checkpointId", checkpoint) } }
    fun stop(job: String) { request("job.stop") { put("id", job) } }
    fun remove(job: String) { request("job.remove") { put("id", job) } }
    fun stopAll() = request("jobs.stopAll", LONG).long("stopped").toInt()
    fun pause(paused: Boolean) { request("jobs.pause") { put("paused", paused) } }
    fun history(query: String, limit: Int) = request("jobs.history") { put("query", query); put("limit", limit) }.children("jobs")
        .map { PastJob(it.text("id"), it.text("title"), it.text("project"), it.text("agent"), it.text("outcome"), it.time("finishedAt")) }

    /** The plan's id when it is to be split, empty when the job has simply started. */
    fun new(text: String, project: String, agent: String, split: Boolean) =
        request("jobs.new", LONG) { put("text", text); put("project", project); put("agent", agent); put("split", split) }.text("planId")
    fun startPlan(plan: String) { request("plan.start", LONG) { put("planId", plan) } }
    fun discardPlan(plan: String) { request("plan.discard") { put("planId", plan) } }
    fun limits() = request("limits.get").children("limits")
        .map { Limit(it.text("agent"), it.text("name"), it.text("label"), it.long("percent").toInt().coerceIn(0, 100), it.time("resetsAt")) }

    private companion object {
        /** For what git or an agent has to do first. */
        const val LONG = 180L
    }
}

/** That the person holding the phone just showed it is theirs. Only the app's prompt makes one. */
interface Proof

object Lines {
    fun parse(line: ByteArray): JsonObject? = try {
        kotlinx.serialization.json.Json.parseToJsonElement(String(line)) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: StackOverflowError) {
        null
    }

    fun words(list: JsonElement?): List<String> = (list as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content } ?: emptyList()
}
