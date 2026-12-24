package io.wildos.link

import android.app.PendingIntent
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import io.wildos.link.proto.Engine
import io.wildos.link.proto.Packet
import io.wildos.link.proto.Payload
import io.wildos.link.proto.text
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

private fun mimeOf(name: String) =
    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

/** Files, links and text the PC sends. */
object Incoming {
    fun received(engine: Engine, pc: String, packet: Packet) {
        val from = Link.nameOf(pc)
        val url = packet.body.text("url")
        val text = packet.body.text("text").take(100_000)
        val id = Notices.newId()
        when {
            // Off the session's own thread, which has to keep reading.
            packet.payloadSize > 0 -> Thread { Link.awake { file(engine, pc, packet, id) } }.start()
            // Offered, never opened by itself.
            url.startsWith("https://") || url.startsWith("http://") -> Notices.show(
                id,
                Notices.builder(Notices.CHANNEL_FILES, Link.context.getString(R.string.link_from, from), url)
                    .setContentIntent(open(id, Intent(Intent.ACTION_VIEW, Uri.parse(url)))).build(),
            )
            text.isNotEmpty() -> Notices.show(
                id,
                Notices.builder(Notices.CHANNEL_FILES, Link.context.getString(R.string.text_from, from), text)
                    .setStyle(android.app.Notification.BigTextStyle().bigText(text.take(2000)))
                    .addAction(Notices.button(R.string.copy, ActionReceiver.COPY, id, text)).build(),
            )
        }
    }

    private fun open(id: Int, intent: Intent) =
        PendingIntent.getActivity(Link.context, id, intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)

    private fun file(engine: Engine, pc: String, packet: Packet, id: Int) {
        val context = Link.context
        val from = Link.nameOf(pc)
        val name = packet.body.text("filename").substringAfterLast('/').substringAfterLast('\\').trimStart('.').take(200).ifBlank { "file" }
        val mime = mimeOf(name)
        val progress = Progress(id, context.getString(R.string.receiving, name), packet.payloadSize)
        val files = context.contentResolver
        val target = files.insert(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                // Out of sight until it is whole.
                put(MediaStore.Downloads.IS_PENDING, 1)
            },
        )
        try {
            (target?.let(files::openOutputStream) ?: throw IOException("Downloads cannot be written")).use {
                engine.fetch(pc, packet, it, progress::at)
            }
            files.update(target, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(target, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            Notices.show(id, Notices.builder(Notices.CHANNEL_FILES, name, context.getString(R.string.saved_in_downloads))
                .setSubText(context.getString(R.string.from_pc, from)).setContentIntent(open(id, view)).build())
        } catch (e: IOException) {
            Log.w(Link.TAG, "A file did not arrive", e)
            target?.let { files.delete(it, null, null) }
            Notices.show(id, Notices.builder(Notices.CHANNEL_FILES, context.getString(R.string.not_arrived, from), name).build())
        }
    }
}

/** A progress notification, moved on at most twice a second. */
class Progress(private val id: Int, private val title: String, private val size: Long) {
    private var shown = 0L

    fun at(done: Long) {
        val now = System.currentTimeMillis()
        if (now - shown < 500) return
        // A small file is there before a bar would be of use.
        if (shown == 0L && size < 2_000_000) return
        shown = now
        Notices.show(id, Notices.builder(Notices.CHANNEL_LINK, title).setOngoing(true).setOnlyAlertOnce(true)
            .setProgress(1000, (done * 1000 / size).toInt(), false).build())
    }

    fun end(failed: String?) {
        if (failed == null) Notices.manager().cancel(id)
        else Notices.show(id, Notices.builder(Notices.CHANNEL_FILES, failed).build())
    }
}

/** Files, links and text picked here for the PC. */
object Outgoing {
    /** Sends each file, reading it only when the PC comes for it. The grants on the uris last as long as `Link` holds them. */
    fun files(pc: String, uris: List<Uri>) {
        Thread { uris.forEach { file(pc, it) } }.start()
    }

    private fun file(pc: String, uri: Uri) {
        val files = Link.context.contentResolver
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
        var size = -1L
        try {
            files.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) {
                    it.getString(0)?.let { found -> name = found }
                    if (!it.isNull(1)) size = it.getLong(1)
                }
            }
        } catch (_: Exception) {
            // A provider that answers nothing still gives the file itself.
        }
        val id = Notices.newId()
        val failed = Link.context.getString(R.string.not_sent, name)
        try {
            // Copied first: the sharing app's permission ends with the screen
            // it came from, and some give no size, which the link needs.
            val copy = File.createTempFile("send", null, Link.context.cacheDir)
            files.openInputStream(uri)?.use { from -> copy.outputStream().use(from::copyTo) } ?: throw IOException("Unreadable")
            size = copy.length()
            val progress = Progress(id, Link.context.getString(R.string.sending, name), size)
            val payload = Payload(size, copy::inputStream, progress::at) { ok ->
                copy.delete()
                progress.end(if (ok) null else failed)
            }
            if (Link.engine?.sendWithPayload(pc, "kdeconnect.share.request", payload) { put("filename", name) } != true) {
                copy.delete()
                progress.end(failed)
            }
        } catch (e: Exception) {
            Log.w(Link.TAG, "$name was not sent", e)
            Progress(id, "", 1).end(failed)
        }
    }

    fun text(pc: String, text: String) {
        val link = text.trim().takeIf { (it.startsWith("https://") || it.startsWith("http://")) && !it.contains(Regex("\\s")) }
        Link.engine?.send(pc, "kdeconnect.share.request") { if (link != null) put("url", link) else put("text", text.take(100_000)) }
    }
}

/** The phone's storage for phone:/ in the PC's Files: read only, nothing hidden, no app data. */
object Browse {
    private val root: File get() = Environment.getExternalStorageDirectory().canonicalFile

    fun received(engine: Engine, pc: String, packet: Packet) {
        val asked = packet.body.text("path").ifEmpty { "/" }
        val fetch = packet.type == "wildos.files.fetch"
        val answer = if (fetch) "wildos.files.file" else "wildos.files.listing"
        if (!fetch && packet.type != "wildos.files.browse") return
        fun refuse(why: String) = engine.send(pc, answer) { put("path", asked); put("error", why) }

        val file = if (Link.local(Link.BROWSE)) confined(asked) else null
        if (file == null) {
            refuse("denied")
        } else if (!file.exists() || fetch != file.isFile) {
            refuse("missing")
        } else if (fetch) {
            engine.sendWithPayload(pc, answer, Payload(file.length(), file::inputStream)) { put("path", asked); put("size", file.length()) }
        } else {
            val inside = (file.listFiles() ?: emptyArray()).filter { confined(it) != null }
                .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
            engine.send(pc, answer) {
                put("path", asked)
                put("entries", buildJsonArray {
                    inside.forEach {
                        add(buildJsonObject {
                            put("name", it.name)
                            put("dir", it.isDirectory)
                            put("size", if (it.isDirectory) 0 else it.length())
                            put("mtime", it.lastModified())
                        })
                    }
                })
            }
        }
    }

    private fun confined(path: String) = confined(File(root, path))

    private fun confined(file: File): File? {
        val top = root
        val real = try {
            file.canonicalFile
        } catch (_: IOException) {
            return null
        }
        if (real == top) return real
        if (!real.startsWith(top)) return null
        val parts = real.relativeTo(top).path.split('/')
        return real.takeIf { parts.none { it.startsWith(".") } && parts.first() != "Android" }
    }
}

/** New photos and screenshots, copied to each PC in the order they were taken. */
object Photos {
    private val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val queue = Executors.newSingleThreadExecutor()
    private val look = Runnable { sendNew() }

    private val watcher = object : ContentObserver(Link.main) {
        override fun onChange(self: Boolean) {
            // A photo is written in steps.
            Link.main.removeCallbacks(look)
            Link.main.postDelayed(look, 3000)
        }
    }

    fun start(context: Context) = context.contentResolver.registerContentObserver(images, true, watcher)
    fun stop(context: Context) = context.contentResolver.unregisterContentObserver(watcher)

    private fun marker(pc: String) = "photos-$pc"
    private fun generation() = MediaStore.getGeneration(Link.context, MediaStore.VOLUME_EXTERNAL_PRIMARY)

    /** Linking never sends the whole camera roll. */
    fun startFromNow() {
        val now = generation()
        Link.prefs.edit().apply { Link.store.all().forEach { putLong(marker(it.id), now) } }.apply()
    }

    fun forget(pc: String) = Link.prefs.edit().remove(marker(pc)).apply()

    fun sendNew() {
        if (Link.local(Link.PHOTOS)) queue.execute { Link.takers("share").forEach(::sendTo) }
    }

    private class Photo(val uri: Uri, val name: String, val size: Long, val generation: Long)

    private fun sendTo(pc: String) {
        val since = Link.prefs.getLong(marker(pc), -1)
        if (since < 0) {
            Link.prefs.edit().putLong(marker(pc), generation()).apply()
            return
        }
        val fresh = mutableListOf<Photo>()
        val m = MediaStore.Images.Media._ID
        Link.context.contentResolver.query(
            images,
            arrayOf(m, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.SIZE, MediaStore.Images.Media.GENERATION_ADDED),
            "${MediaStore.Images.Media.GENERATION_ADDED} > ? AND ${MediaStore.Images.Media.IS_PENDING} = 0 AND " +
                "(${MediaStore.Images.Media.RELATIVE_PATH} LIKE 'DCIM/%' OR ${MediaStore.Images.Media.RELATIVE_PATH} LIKE '%Screenshots%')",
            arrayOf(since.toString()), "${MediaStore.Images.Media.GENERATION_ADDED} ASC",
        )?.use {
            while (it.moveToNext()) fresh += Photo(ContentUris.withAppendedId(images, it.getLong(0)), it.getString(1), it.getLong(2), it.getLong(3))
        }
        for (photo in fresh) {
            val arrived = CompletableFuture<Boolean>()
            val payload = Payload(photo.size, { Link.context.contentResolver.openInputStream(photo.uri) ?: throw IOException("Gone") }, done = arrived::complete)
            val sent = Link.awake {
                Link.engine?.sendWithPayload(pc, "kdeconnect.share.request", payload) { put("filename", photo.name); put("kind", "photo") } == true &&
                    try {
                        arrived.get(3, TimeUnit.MINUTES)
                    } catch (_: TimeoutException) {
                        false
                    }
            }
            // The rest wait for the next time the PC is here.
            if (!sent) return
            Link.prefs.edit().putLong(marker(pc), photo.generation).apply()
        }
    }
}
