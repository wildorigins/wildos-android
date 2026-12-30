package io.wildos.link

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Base64
import android.util.Log
import androidx.core.content.FileProvider
import io.wildos.link.proto.Codes
import io.wildos.link.proto.Engine
import io.wildos.link.proto.Packet
import io.wildos.link.proto.Payload
import io.wildos.link.proto.PictureMessage
import io.wildos.link.proto.items
import io.wildos.link.proto.long
import io.wildos.link.proto.text
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * The phone's texts, for Messages on the PC: its conversations with their
 * pictures, what comes in, and sending from this number. The phone's own list
 * is only read. Android writes what is sent here into it by itself.
 */
object Texts {
    private val work = Executors.newSingleThreadExecutor { Thread(it, "texts").apply { isDaemon = true } }
    private val resolver get() = Link.context.contentResolver
    private val readable get() = Link.ready("sms") && Link.granted(Link.READ_TEXTS)

    private fun run(what: () -> Unit) = try {
        work.execute {
            try {
                what()
            } catch (e: RuntimeException) {
                // A maker's own message store may refuse a column or a row.
                Log.w(Link.TAG, "The texts could not be read", e)
            }
        }
    } catch (_: RejectedExecutionException) {
    }

    fun received(engine: Engine, pc: String, packet: Packet) {
        when (packet.type) {
            "kdeconnect.sms.request" -> run { send(engine, pc, packet.body) }
            "kdeconnect.sms.request_conversations" -> run { conversations(engine, pc) }
            "kdeconnect.sms.request_conversation" -> run { conversation(engine, pc, packet.body) }
            "kdeconnect.sms.request_attachment" -> run { attachment(engine, pc, packet.body) }
            "wildos.sms.contacts.request" -> run { contacts(engine, pc) }
            // The PC keeps its side open for as long as it takes, so this need not wait its turn.
            "wildos.sms.file" -> Thread { take(engine, pc, packet) }.start()
            "wildos.sms.read" -> read(packet.body)
        }
    }

    // What the PC can expect

    private val told = ConcurrentHashMap<String, Boolean>()

    private fun status(engine: Engine, pc: String) {
        val history = readable
        val sent = engine.send(pc, "wildos.sms.status") {
            put("history", history)
            put("results", true)
            put("pictures", true)
        }
        if (sent) told[pc] = history
    }

    fun connected(engine: Engine, pc: String) {
        told.remove(pc)
        run {
            status(engine, pc)
            for ((id, entry) in Outbox.unsaid(pc)) say(engine, pc, id, entry)
        }
    }

    fun forget(pc: String) {
        told.remove(pc)
        Outbox.forget(pc)
    }

    /** A permission may have been given or taken since. */
    fun recheck() {
        watch()
        val engine = Link.engine ?: return
        for (pc in Link.takers("sms")) if (told[pc] != readable) run {
            status(engine, pc)
            contacts(engine, pc)
        }
    }

    // Reading

    private val SMS = arrayOf("_id", "thread_id", "address", "body", "date", "type", "read")
    private val MMS = arrayOf("_id", "thread_id", "date", "msg_box", "read", "sub", "sub_cs")
    // Without the notes that a picture message is still to be downloaded.
    private const val WHOLE = "m_type IN (128, 132) AND msg_box != 3"
    private const val WRITTEN = "type != 3"

    private fun <T> query(uri: Uri, columns: Array<String>?, where: String? = null, order: String? = null, row: (Cursor) -> T): List<T> =
        resolver.query(uri, columns, where, null, order)?.use { c -> buildList { while (c.moveToNext()) add(row(c)) } } ?: emptyList()

    private fun Cursor.text(column: String) = getColumnIndex(column).let { if (it < 0) null else getString(it) } ?: ""
    private fun Cursor.long(column: String) = getColumnIndex(column).let { if (it < 0) 0 else getLong(it) }

    private class Found(val mms: Boolean, val id: Long, val thread: Long, val date: Long)

    private fun sms(where: String) = query(Telephony.Sms.CONTENT_URI, arrayOf("_id", "thread_id", "date"), "$WRITTEN AND $where", "date DESC") {
        Found(false, it.getLong(0), it.getLong(1), it.getLong(2))
    }

    private fun mms(where: String) = query(Telephony.Mms.CONTENT_URI, arrayOf("_id", "thread_id", "date"), "$WHOLE AND $where", "date DESC") {
        Found(true, it.getLong(0), it.getLong(1), it.getLong(2) * 1000)
    }

    private fun conversations(engine: Engine, pc: String) {
        if (told[pc] == null) status(engine, pc)
        if (!readable) return
        // The newest of every conversation: a look at ids and dates alone, then only those are read.
        val newest = (sms("1") + mms("1")).sortedByDescending { it.date }.distinctBy { it.thread }.take(1000)
        reply(engine, pc, messages(newest))
    }

    private fun conversation(engine: Engine, pc: String, asked: JsonObject) {
        if (!readable) return
        val thread = asked.long("threadID", -1)
        val most = asked.long("numberToRequest", 50).toInt().coerceIn(1, 500)
        val before = asked.long("rangeStartTimestamp").takeIf { it > 0 } ?: Long.MAX_VALUE
        if (thread < 0) return
        val all = (sms("thread_id = $thread AND date < $before") + mms("thread_id = $thread").filter { it.date < before }).sortedByDescending { it.date }
        reply(engine, pc, messages(all.take(most)), buildJsonObject { put("threadID", thread); put("end", all.size <= most) })
    }

    /** In packets well under the longest line the link takes, as pictures come with a small copy of themselves. */
    private fun reply(engine: Engine, pc: String, messages: Sequence<JsonObject>, range: JsonObject? = null) {
        var batch = ArrayList<JsonObject>()
        var size = 0
        fun flush(last: Boolean) {
            if (batch.isEmpty() && !(last && range != null)) return
            val part = batch
            batch = ArrayList()
            size = 0
            engine.send(pc, "kdeconnect.sms.messages") {
                put("version", 2)
                put("messages", JsonArray(part))
                if (last && range != null) put("range", range)
            }
        }
        for (message in messages) {
            val length = message.toString().toByteArray().size
            if (size + length > 400_000) flush(false)
            batch.add(message)
            size += length
        }
        flush(true)
    }

    private fun messages(found: List<Found>): Sequence<JsonObject> {
        val people = People()
        return found.asSequence().chunked(200).flatMap { some ->
            val texts = some.filter { !it.mms }.map { it.id }
            val pictures = some.filter { it.mms }.map { it.id }
            val rows = HashMap<Pair<Boolean, Long>, JsonObject>()
            if (texts.isNotEmpty()) query(Telephony.Sms.CONTENT_URI, SMS, "_id IN (${texts.joinToString()})") { rows[false to it.long("_id")] = sms(it, people) }
            if (pictures.isNotEmpty()) query(Telephony.Mms.CONTENT_URI, MMS, "_id IN (${pictures.joinToString()})") { rows[true to it.long("_id")] = mms(it, people) }
            some.mapNotNull { rows[it.mms to it.id] }
        }.filter { it.items("addresses").isNotEmpty() }
    }

    private fun sms(row: Cursor, people: People) = buildJsonObject {
        val body = row.text("body")
        val type = row.long("type")
        put("_id", row.long("_id"))
        put("uid", "sms-${row.long("_id")}")
        put("thread_id", row.long("thread_id"))
        put("addresses", people.of(row.long("thread_id"), row.text("address"), type == 1L))
        put("body", body)
        put("date", row.long("date"))
        put("type", type)
        put("read", row.long("read") != 0L)
        if (type == 1L && Codes.find(body).isNotEmpty()) put("sensitive", true)
    }

    private fun mms(row: Cursor, people: People): JsonObject {
        val id = row.long("_id")
        val type = row.long("msg_box")
        val parts = query(PARTS, null, "mid = $id") {
            Part(it.long("_id"), it.text("ct"), it.text("name").ifEmpty { it.text("cl") }.ifEmpty { it.text("fn") }, it.text("text"), it.text("_data").isNotEmpty())
        }
        val words = parts.filter { it.mime == "text/plain" }.joinToString("\n") { if (it.stored) String(bytes(it.id) ?: ByteArray(0)) else it.text }
        val subject = row.text("sub").takeIf { it.isNotEmpty() && it !in WORDLESS }?.let {
            // Stored one character to a byte, whatever it was written in.
            if (row.long("sub_cs") == 106L) String(it.toByteArray(Charsets.ISO_8859_1)) else it
        }
        val from = if (type == 1L) query(Uri.parse("content://mms/$id/addr"), arrayOf("address", "type"), "type = 137") { it.text("address") }.firstOrNull() ?: "" else ""
        return buildJsonObject {
            put("_id", id)
            put("uid", "mms-$id")
            put("thread_id", row.long("thread_id"))
            put("addresses", people.of(row.long("thread_id"), from, type == 1L))
            put("body", listOfNotNull(subject, words.takeIf { it.isNotEmpty() }).joinToString("\n"))
            put("date", row.long("date") * 1000)
            put("type", type)
            put("read", row.long("read") != 0L)
            val files = parts.filter { it.mime.isNotEmpty() && it.mime != "text/plain" && it.mime != "application/smil" }
            if (files.isNotEmpty()) put("attachments", buildJsonArray {
                for (part in files) add(buildJsonObject {
                    put("part_id", part.id)
                    put("unique_identifier", "part-${part.id}")
                    put("mime_type", part.mime)
                    put("name", part.name)
                    preview(part)?.let { put("encoded_thumbnail", it) }
                })
            })
        }
    }

    private class Part(val id: Long, val mime: String, val name: String, val text: String, val stored: Boolean)

    private val PARTS: Uri = Uri.parse("content://mms/part")
    private val WORDLESS = setOf("NoSubject", "no subject", "(no subject)")

    private fun bytes(part: Long): ByteArray? = try {
        resolver.openInputStream(Uri.withAppendedPath(PARTS, part.toString()))?.use { it.readBytes() }
    } catch (_: IOException) {
        null
    }

    private fun preview(part: Part): String? {
        val picture = when {
            part.mime.startsWith("image/") -> bytes(part.id)?.let { smaller(it, 360) }
            part.mime.startsWith("video/") -> try {
                MediaMetadataRetriever().use { it.setDataSource(Link.context, Uri.withAppendedPath(PARTS, part.id.toString())); it.getScaledFrameAtTime(0, 0, 360, 360) }
            } catch (_: RuntimeException) {
                null
            }
            else -> null
        } ?: return null
        return Base64.encodeToString(jpeg(picture, 65), Base64.NO_WRAP)
    }

    /** The picture the right way up, no side longer than this; null when it is not one Android knows. */
    private fun smaller(data: ByteArray, side: Int): Bitmap? = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(data))) { decoder, info, _ ->
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > side) decoder.setTargetSize((info.size.width * side / longest).coerceAtLeast(1), (info.size.height * side / longest).coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } catch (_: IOException) {
        null
    }

    private fun jpeg(picture: Bitmap, quality: Int): ByteArray {
        val flat = if (!picture.hasAlpha()) picture else Bitmap.createBitmap(picture.width, picture.height, Bitmap.Config.ARGB_8888).also {
            // JPEG has no see-through, and would make it black.
            it.eraseColor(android.graphics.Color.WHITE)
            android.graphics.Canvas(it).drawBitmap(picture, 0f, 0f, null)
        }
        return ByteArrayOutputStream().also { flat.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
    }

    /** Who is in which conversation, looked up once for a list of messages. */
    private class People {
        private val names = HashMap<String, String>()
        private val threads: Map<Long, List<String>> by lazy {
            try {
                val numbers = query(Uri.parse("content://mms-sms/canonical-addresses"), null) { it.long("_id") to it.text("address") }.toMap()
                query(Uri.parse("content://mms-sms/conversations?simple=true"), arrayOf("_id", "recipient_ids")) {
                    it.getLong(0) to (it.getString(1) ?: "").split(' ').mapNotNull { id -> id.toLongOrNull()?.let(numbers::get) }.filter(String::isNotBlank)
                }.toMap()
            } catch (e: RuntimeException) {
                // Not every maker kept these; a message's own number does for all but groups.
                Log.w(Link.TAG, "No list of who is in each conversation", e)
                emptyMap()
            }
        }

        /** Whoever wrote it comes first, as the PC expects of a group. */
        fun of(thread: Long, address: String, incoming: Boolean): JsonArray = buildJsonArray {
            val known = threads[thread].orEmpty()
            val all = when {
                address.isBlank() || address == ME -> known
                known.isEmpty() -> listOf(address)
                incoming && known.size > 1 -> listOf(address) + known.filterNot { same(it, address) }
                else -> known
            }
            for (number in all) add(buildJsonObject {
                put("address", number)
                names.getOrPut(number) { contactName(number) }.takeIf { it.isNotEmpty() }?.let { put("name", it) }
            })
        }
    }

    private const val ME = "insert-address-token"

    private fun same(a: String, b: String) = a == b || @Suppress("DEPRECATION") android.telephony.PhoneNumberUtils.compare(a, b)

    private fun attachment(engine: Engine, pc: String, asked: JsonObject) {
        val data = if (readable) bytes(asked.long("part_id", -1)) else null
        if (data == null || data.isEmpty()) return
        engine.sendWithPayload(pc, "kdeconnect.sms.attachment_file", Payload(data.size.toLong(), data::inputStream)) { put("filename", asked.text("unique_identifier")) }
    }

    private fun contacts(engine: Engine, pc: String) {
        if (!Link.ready("sms") || !Link.granted(android.Manifest.permission.READ_CONTACTS)) return
        val people = LinkedHashMap<Long, Pair<String, LinkedHashSet<String>>>()
        query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf("contact_id", ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            order = ContactsContract.CommonDataKinds.Phone.SORT_KEY_PRIMARY,
        ) {
            val number = it.getString(2) ?: ""
            if (number.isNotBlank()) people.getOrPut(it.getLong(0)) { (it.getString(1) ?: "") to LinkedHashSet() }.second.add(number)
        }
        people.values.chunked(1000).ifEmpty { listOf(emptyList()) }.forEachIndexed { i, some ->
            engine.send(pc, "wildos.sms.contacts") {
                put("first", i == 0)
                put("contacts", buildJsonArray {
                    for ((name, numbers) in some) add(buildJsonObject {
                        put("name", name)
                        put("numbers", JsonArray(numbers.map(::JsonPrimitive)))
                    })
                })
            }
        }
    }

    private fun read(body: JsonObject) {
        val names = hashSetOf(body.text("name"))
        val people = body.items("addresses").mapNotNull { it as? JsonObject }
        if (people.size == 1) {
            val number = people[0].text("address")
            names += listOf(number, contactName(number), android.telephony.PhoneNumberUtils.formatNumber(number, java.util.Locale.getDefault().country) ?: "")
        }
        PhoneNotifications.textRead(names - "")
    }

    // What changes on the phone

    private var watching = false
    private var lastSms = 0L
    private var lastMms = 0L
    // Not read yet, or not sent yet: what may still change.
    private var open = emptySet<Pair<Boolean, Long>>()

    private val observer = object : ContentObserver(Link.main) {
        override fun onChange(self: Boolean) {
            // Android says so several times for one text.
            Link.main.removeCallbacks(look)
            Link.main.postDelayed(look, 400)
        }
    }
    private val look = Runnable { run(::changes) }

    fun start() = watch()

    fun stop() {
        synchronized(this) {
            if (watching) resolver.unregisterContentObserver(observer)
            watching = false
        }
    }

    private fun watch() = synchronized(this) {
        if (watching || Link.engine == null || !readable) return
        resolver.registerContentObserver(Uri.parse("content://mms-sms/"), true, observer)
        watching = true
        run {
            lastSms = newest(Telephony.Sms.CONTENT_URI)
            lastMms = newest(Telephony.Mms.CONTENT_URI)
            open = unfinished()
        }
    }

    // Picture messages to look at once more.
    private var again = emptySet<Long>()

    private fun complete(mms: Long) = query(PARTS, arrayOf("ct"), "mid = $mms") { it.text("ct") }.any { it != "application/smil" } &&
        query(Uri.parse("content://mms/$mms/addr"), arrayOf("address")) { it.text("address") }.any { it.isNotEmpty() }

    private fun newest(uri: Uri) = resolver.query(uri, arrayOf("_id"), null, null, "_id DESC LIMIT 1")?.use { if (it.moveToFirst()) it.getLong(0) else 0 } ?: 0

    private fun unfinished(): Set<Pair<Boolean, Long>> =
        sms("(read = 0 OR type IN (4, 6))").take(500).map { false to it.id }.toSet() + mms("(read = 0 OR msg_box = 4)").take(500).map { true to it.id }

    private fun changes() {
        val pcs = Link.takers("sms")
        if (!readable) return
        val now = unfinished()
        val newSms = sms("_id > $lastSms")
        // The phone writes a picture message in several steps, so one without
        // its content yet is left for the next look, and all are looked at twice.
        val (newMms, early) = (mms("_id > $lastMms") + again.mapNotNull { id -> mms("_id = $id").firstOrNull() }).distinctBy { it.id }
            .partition { complete(it.id) || System.currentTimeMillis() - it.date > 60_000 }
        val first = newMms.filter { it.id !in again }
        again = (first + early).map { it.id }.toSet()
        if (again.isNotEmpty()) Link.main.postDelayed(look, if (early.isEmpty()) 3000 else 1000)
        val finished = open - now
        open = now
        // Ids a PC missed while away come with the conversations it asks for when it is back.
        newSms.maxOfOrNull { it.id }?.let { lastSms = it }
        (newMms + early).maxOfOrNull { it.id }?.let { lastMms = maxOf(lastMms, it) }
        for (one in first) arrivedPicture(one)
        if (pcs.isEmpty()) return
        val settled = finished.filter { (mms, id) -> !mms }.map { it.second }.takeIf { it.isNotEmpty() }?.let { sms("_id IN (${it.joinToString()})") }.orEmpty() +
            finished.filter { (mms, _) -> mms }.map { it.second }.takeIf { it.isNotEmpty() }?.let { mms("_id IN (${it.joinToString()})") }.orEmpty()
        val all = messages((newSms + newMms + settled).distinctBy { it.mms to it.id }.sortedBy { it.date }.takeLast(300)).toList()
        val engine = Link.engine ?: return
        if (all.isNotEmpty()) for (pc in pcs) reply(engine, pc, all.asSequence())
    }

    // Coming in

    private class Recent(val at: Long, val words: String, val from: String)
    private val recent = ArrayDeque<Recent>()

    private fun remember(words: String, from: String) = synchronized(recent) {
        recent.addLast(Recent(System.currentTimeMillis(), words, from))
        while (recent.size > 20) recent.removeFirst()
    }

    /** At once, from the network's own broadcast; the phone's list has it a moment later. */
    fun arrived(address: String, body: String, date: Long) {
        remember(body.trim(), "")
        val name = contactName(address)
        Link.engine?.sendToAll("kdeconnect.sms.messages") {
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("addresses", buildJsonArray {
                        add(buildJsonObject {
                            put("address", address)
                            if (name.isNotEmpty()) put("name", name)
                        })
                    })
                    put("body", body)
                    put("date", date)
                    put("type", 1)
                    put("read", false)
                    if (Codes.find(body).isNotEmpty()) put("sensitive", true)
                })
            })
        }
    }

    private fun arrivedPicture(found: Found) {
        val number = query(Uri.parse("content://mms/${found.id}/addr"), arrayOf("address", "type"), "type = 137") { it.text("address") }.firstOrNull() ?: return
        if (number != ME) remember("", contactName(number).ifEmpty { number })
    }

    /** Whether what the messages app shows is a text or picture message the PC got from here seconds ago. */
    fun justArrived(title: String, shown: String): Boolean = synchronized(recent) {
        val since = System.currentTimeMillis() - 15_000
        recent.any {
            it.at > since && if (it.words.isNotEmpty()) shown.isNotBlank() && (shown.contains(it.words) || it.words.contains(shown.trim()))
            else title.isNotEmpty() && (title.contains(it.from) || same(title, it.from))
        }
    }

    /** Android hides a code's words from this app, but not that a text with one just came. */
    fun codeArrived(): Boolean = synchronized(recent) {
        val since = System.currentTimeMillis() - 15_000
        recent.any { it.at > since && Codes.find(it.words).isNotEmpty() }
    }

    // Sending

    private val files = File(Link.context.cacheDir, "mms")

    // Waited for by the message they belong to, which comes right behind them.
    private val coming = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<PictureMessage.Part?>>()
    private fun comingFor(pc: String, id: String) = coming.getOrPut("$pc:$id") { java.util.concurrent.CompletableFuture() }

    private fun take(engine: Engine, pc: String, packet: Packet) {
        val key = packet.body.text("id")
        if (key.isEmpty() || packet.payloadSize !in 1..MOST) return
        val part = try {
            val data = ByteArrayOutputStream()
            Link.awake { engine.fetch(pc, packet, data) }
            PictureMessage.Part(packet.body.text("mime"), packet.body.text("name"), data.toByteArray())
        } catch (e: IOException) {
            Log.w(Link.TAG, "A picture for a text did not arrive", e)
            null
        }
        comingFor(pc, key).complete(part)
        Link.main.postDelayed({ coming.remove("$pc:$key") }, 5 * 60 * 1000L)
    }

    private fun send(engine: Engine, pc: String, body: JsonObject) {
        val text = body.text("messageBody")
        val numbers = body.items("addresses").mapNotNull { (it as? JsonObject)?.text("address") }.filter { it.isNotBlank() }
        val parts = body.items("files").mapNotNull { (it as? JsonObject)?.text("id") }.filter { it.isNotEmpty() }
        val id = body.text("id")
        if (numbers.isEmpty() || (text.isBlank() && parts.isEmpty())) return
        // A PC that lost the link before hearing back asks again with the same id.
        if (id.isNotEmpty()) {
            val known = Outbox.get(id)
            if (known?.state == "sent") {
                say(engine, pc, id, known)
                return
            }
            if (known?.state == "sending" && System.currentTimeMillis() - known.at < (if (parts.isEmpty() && numbers.size == 1) 2 else 9) * 60 * 1000L) return
            Outbox.put(id, Outbox.Entry(pc, "sending", 1))
        }
        try {
            // One message to several people has to be a picture message, or each would get one of their own.
            if (parts.isEmpty() && numbers.size == 1) sendText(id, numbers[0], text)
            else if (parts.isEmpty()) sendPicture(id, numbers, text, emptyList())
            // The files are fetched meanwhile, and nothing else has to wait for them.
            else Thread {
                try {
                    sendPicture(id, numbers, text, parts.map { comingFor(pc, it).get(90, java.util.concurrent.TimeUnit.SECONDS) ?: throw Refused("file") })
                } catch (e: Exception) {
                    failed(id, e)
                }
            }.start()
        } catch (e: Exception) {
            failed(id, e)
        }
    }

    private class Refused(val reason: String) : Exception(reason)

    private fun failed(id: String, e: Exception) {
        Log.w(Link.TAG, "A text was not sent", e)
        finished(id, false, if (e is java.util.concurrent.TimeoutException) "file" else (e as? Refused)?.reason ?: "")
    }

    /** The card this person was last written to with, where there are two and neither is the default. */
    private fun manager(number: String): SmsManager {
        var card = SmsManager.getDefaultSmsSubscriptionId()
        if (!SubscriptionManager.isValidSubscriptionId(card) && readable) {
            card = resolver.query(Telephony.Sms.CONTENT_URI, arrayOf("sub_id"), "address = ?", arrayOf(number), "date DESC LIMIT 1")
                ?.use { if (it.moveToFirst()) it.getInt(0) else null } ?: card
        }
        @Suppress("DEPRECATION")
        val sms = if (Build.VERSION.SDK_INT >= 31) Link.context.getSystemService(SmsManager::class.java) else SmsManager.getDefault()
        if (!SubscriptionManager.isValidSubscriptionId(card)) return sms
        @Suppress("DEPRECATION")
        return if (Build.VERSION.SDK_INT >= 31) sms.createForSubscriptionId(card) else SmsManager.getSmsManagerForSubscriptionId(card)
    }

    @SuppressLint("MutableImplicitPendingIntent")
    private fun whenSent(id: String, part: Int, file: String = ""): PendingIntent = PendingIntent.getBroadcast(
        Link.context, 0,
        Intent(Link.context, SentReceiver::class.java).setAction("sent").setData(Uri.fromParts("text", "$id/$part", null)).putExtra("id", id).putExtra("file", file),
        // Android adds to it what went wrong.
        PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun sendText(id: String, number: String, text: String) {
        val sms = manager(number)
        val parts = sms.divideMessage(text)
        if (id.isNotEmpty()) Outbox.update(id) { it.copy(left = parts.size) }
        val sent = if (id.isEmpty()) null else ArrayList(parts.indices.map { whenSent(id, it) })
        sms.sendMultipartTextMessage(number, null, parts, sent, null)
    }

    private fun sendPicture(id: String, numbers: List<String>, text: String, parts: List<PictureMessage.Part>) {
        val sms = manager(numbers[0])
        val most = sms.carrierConfigValues.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE).takeIf { it > 0 } ?: (300 * 1024)
        val room = most - 2048 - text.toByteArray().size
        val fitted = fit(parts, room)
        val name = "${System.currentTimeMillis()}-${id.filter(Char::isLetterOrDigit).takeLast(12)}"
        files.mkdirs()
        val file = File(files, "$name.pdu")
        file.writeBytes(PictureMessage.encode(numbers, text, fitted, name))
        val uri = FileProvider.getUriForFile(Link.context, "${Link.context.packageName}.outgoing", file)
        sms.sendMultimediaMessage(Link.context, uri, null, null, whenSent(id, 0, file.name))
    }

    /** The network's limit is small, so pictures are made to fit it, as the phone's own app does. */
    private fun fit(parts: List<PictureMessage.Part>, room: Int): List<PictureMessage.Part> {
        if (parts.sumOf { it.data.size } <= room && parts.all { it.mime in PLAIN || !it.mime.startsWith("image/") }) return parts
        val pictures = parts.count { it.mime.startsWith("image/") }
        val each = if (pictures == 0) 0 else (room - parts.filter { !it.mime.startsWith("image/") }.sumOf { it.data.size }) / pictures
        if (each < 8 * 1024) throw Refused("too-big")
        return parts.map { part ->
            if (!part.mime.startsWith("image/") || (part.data.size <= each && part.mime in PLAIN)) part
            else PictureMessage.Part("image/jpeg", part.name.substringBeforeLast('.') + ".jpg", shrink(part.data, each))
        }
    }

    // What every phone can show. A photo in HEIC or WebP is sent as a JPEG.
    private val PLAIN = setOf("image/jpeg", "image/png", "image/gif")

    private fun shrink(data: ByteArray, most: Int): ByteArray {
        for (side in intArrayOf(2048, 1600, 1280, 960, 720, 480, 320)) {
            val picture = smaller(data, side) ?: throw Refused("file")
            for (quality in intArrayOf(88, 75, 60)) jpeg(picture, quality).let { if (it.size <= most) return it }
        }
        throw Refused("too-big")
    }

    fun finished(id: String, ok: Boolean, reason: String) {
        if (id.isEmpty()) return
        val now = Outbox.update(id) {
            when {
                it.state != "sending" -> it
                !ok -> it.copy(state = "failed", reason = reason)
                it.left > 1 -> it.copy(left = it.left - 1)
                else -> it.copy(state = "sent")
            }
        } ?: return
        val engine = Link.engine ?: return
        if (now.state != "sending") run { say(engine, now.pc, id, now) }
    }

    private fun say(engine: Engine, pc: String, id: String, entry: Outbox.Entry) {
        val said = engine.send(pc, "wildos.sms.result") {
            put("id", id)
            put("state", entry.state)
            if (entry.reason.isNotEmpty()) put("reason", entry.reason)
        }
        if (said) Outbox.update(id) { it.copy(said = true) }
    }

    fun sweep(file: String) {
        if (file.isNotEmpty()) File(files, File(file).name).delete()
    }

    private const val MOST = 30L * 1024 * 1024
}

/** What became of each text a PC sent, kept so that none goes out twice and no answer is lost. */
private object Outbox {
    data class Entry(val pc: String, val state: String, val left: Int, val reason: String = "", val at: Long = System.currentTimeMillis(), val said: Boolean = false)

    private const val KEY = "outbox"
    private val all: LinkedHashMap<String, Entry> by lazy {
        val kept = try {
            Json.parseToJsonElement(Link.prefs.getString(KEY, "[]")!!) as? JsonArray
        } catch (_: IllegalArgumentException) {
            null
        }
        LinkedHashMap<String, Entry>().apply {
            kept?.mapNotNull { it as? JsonObject }?.forEach {
                put(it.text("id"), Entry(it.text("pc"), it.text("state"), it.long("left").toInt(), it.text("reason"), it.long("at"), it.long("said") == 1L))
            }
        }
    }

    @Synchronized fun get(id: String) = all[id]

    @Synchronized fun put(id: String, entry: Entry) {
        all.remove(id)
        all[id] = entry
        while (all.size > 300) all.remove(all.keys.first())
        save()
    }

    @Synchronized fun update(id: String, change: (Entry) -> Entry): Entry? {
        val now = change(all[id] ?: return null)
        all[id] = now
        save()
        return now
    }

    @Synchronized fun unsaid(pc: String) = all.filter { it.value.pc == pc && !it.value.said && it.value.state != "sending" }

    @Synchronized fun forget(pc: String) {
        if (all.values.removeAll { it.pc == pc }) save()
    }

    // Written before the text leaves, so a crash cannot make it go twice.
    @SuppressLint("ApplySharedPref")
    private fun save() {
        Link.prefs.edit().putString(KEY, buildJsonArray {
            for ((id, e) in all) add(buildJsonObject {
                put("id", id); put("pc", e.pc); put("state", e.state); put("left", e.left); put("reason", e.reason); put("at", e.at); put("said", if (e.said) 1 else 0)
            })
        }.toString()).commit()
    }
}

/** Android's word on a text sent for the PC. */
class SentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val picture = !intent.getStringExtra("file").isNullOrEmpty()
        // The same numbers mean different things for the two kinds.
        val away = if (picture) setOf(SmsManager.MMS_ERROR_NO_DATA_NETWORK, SmsManager.MMS_ERROR_UNABLE_CONNECT_MMS)
        else setOf(SmsManager.RESULT_ERROR_NO_SERVICE, SmsManager.RESULT_ERROR_RADIO_OFF)
        val reason = if (resultCode in away) "no-signal" else ""
        if (resultCode != Activity.RESULT_OK) Log.w(Link.TAG, "Android could not send a text: $resultCode ${intent.getIntExtra("errorCode", 0)}")
        Texts.sweep(intent.getStringExtra("file") ?: "")
        Texts.finished(intent.getStringExtra("id") ?: "", resultCode == Activity.RESULT_OK, reason)
    }
}
