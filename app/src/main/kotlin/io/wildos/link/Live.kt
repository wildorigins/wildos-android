package io.wildos.link

import android.app.Activity
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.Service
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import io.wildos.link.proto.LiveFrames
import io.wildos.link.proto.Packet
import io.wildos.link.proto.SecureChannel
import io.wildos.link.proto.Types
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.IOException

/** A linked PC asking to show this phone's screen. Only the person holding the phone can say yes. */
object Live {
    const val FEATURE = "live"
    private const val NOTICE = 3
    private const val PAIR_NOTICE = 7
    private const val ASK_MS = 60_000L
    private const val PAIR_MS = 150_000L
    private val giveUp = Runnable { refuse("unanswered") }

    /** Who is waiting for an answer, until there is one. */
    private var asking: String? = null

    fun received(pc: String, packet: Packet) {
        when (packet.type) {
            "wildos.live.ask" -> Link.main.post { ask(pc) }
            "wildos.live.stop" -> Link.main.post {
                if (asking == pc) settle() else LiveService.stopFor(pc)
            }
            "wildos.live.pair" -> Link.main.post {
                if ((packet.body["on"] as? JsonPrimitive)?.booleanOrNull == true) askToPair(pc) else Notices.manager().cancel(PAIR_NOTICE)
            }
        }
    }

    /** The PC waits to be paired over Bluetooth, which only Android's own settings can do. */
    private fun askToPair(pc: String) {
        val name = Link.nameOf(pc)
        val open = PendingIntent.getActivity(
            Link.context, PAIR_NOTICE,
            Intent(Link.context, LiveActivity::class.java).setAction(LiveActivity.PAIR).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        Notices.show(
            PAIR_NOTICE,
            Notices.builder(Notices.CHANNEL_APPROVE, Link.context.getString(R.string.live_pair, name), Link.context.getString(R.string.live_pair_text, name))
                .setContentIntent(open).setAutoCancel(true).setTimeoutAfter(PAIR_MS).build(),
        )
    }

    private fun ask(pc: String) {
        if (LiveService.showing() || asking != null && asking != pc) return say(pc, "busy")
        if (!Notices.manager().areNotificationsEnabled()) return say(pc, "no-notifications")
        asking = pc
        val show = PendingIntent.getActivity(
            Link.context, NOTICE,
            Intent(Link.context, LiveActivity::class.java).putExtra("pc", pc).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val no = Notices.button(R.string.live_not_now, ActionReceiver.NO_LIVE, NOTICE, pc)
        val yes = android.app.Notification.Action.Builder(null, Link.context.getString(R.string.live_show), show).build()
        Notices.show(
            NOTICE,
            Notices.builder(Notices.CHANNEL_APPROVE, Link.context.getString(R.string.live_ask, Link.nameOf(pc)), Link.context.getString(R.string.live_ask_text))
                .setContentIntent(show).setDeleteIntent(no.actionIntent).addAction(no).addAction(yes).setTimeoutAfter(ASK_MS).build(),
        )
        Link.main.removeCallbacks(giveUp)
        Link.main.postDelayed(giveUp, ASK_MS)
        say(pc, "asking")
    }

    fun waiting(pc: String) = asking == pc

    /** The question is answered or gone; returns who asked. */
    fun settle(): String? {
        Link.main.removeCallbacks(giveUp)
        Notices.manager().cancel(NOTICE)
        return asking.also { asking = null }
    }

    fun refuse(why: String) {
        settle()?.let { say(it, why) }
    }

    fun say(pc: String, state: String) {
        Thread { Link.engine?.send(pc, "wildos.live.state") { put("state", state) } }.start()
    }
}

/** Android's own question, which has to come from an activity. */
class LiveActivity : Activity() {
    private var pc = ""

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        if (intent.action == PAIR) {
            openPairing()
            return finish()
        }
        pc = intent.getStringExtra("pc").orEmpty()
        if (!Live.waiting(pc)) return finish()
        if (saved != null) return
        val manager = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(
            if (Build.VERSION.SDK_INT >= 34) manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else manager.createScreenCaptureIntent(),
            1,
        )
    }

    /** The list of devices to pair with, or the page it is on where a maker has left that out. */
    private fun openPairing() {
        for (page in listOf("android.settings.BLUETOOTH_PAIRING_SETTINGS", Settings.ACTION_BLUETOOTH_SETTINGS)) {
            try {
                return startActivity(Intent(page))
            } catch (e: ActivityNotFoundException) {
                Log.i(Link.TAG, "no $page here")
            } catch (e: SecurityException) {
                Log.i(Link.TAG, "$page is not open to apps here")
            }
        }
    }

    companion object {
        const val PAIR = "pair"
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (Live.waiting(pc)) {
            if (result == RESULT_OK && data != null) {
                Live.settle()
                startForegroundService(Intent(this, LiveService::class.java).putExtra("pc", pc).putExtra("result", result).putExtra("data", data))
            } else Live.refuse("declined")
        }
        finish()
    }
}

/**
 * One showing of this phone's screen on a PC, from Android's yes until either
 * end stops it. Nothing is encoded while nobody looks at it.
 */
class LiveService : Service() {
    private var pc = ""
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var encoder: Encoder? = null
    @Volatile private var channel: SecureChannel? = null
    private val frames = FrameQueue { encoder?.askForKey() }
    private val thread = HandlerThread("live").apply { start() }
    private val work = Handler(thread.looper)
    private var watched = true
    private var ended = false
    private var shape = Shape(0, 0, 0)
    private var touched = SystemClock.elapsedRealtime()
    private val unwatched = Runnable { end("closed") }
    private val idle = object : Runnable {
        override fun run() {
            val left = touched + IDLE_MS - SystemClock.elapsedRealtime()
            if (left <= 0) end("idle") else work.postDelayed(this, left)
        }
    }

    // An ordinary app keeps the screen on with a window, and this has none.
    @Suppress("DEPRECATION")
    private val bright by lazy {
        getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE, "wildos-link:live").apply { setReferenceCounted(false) }
    }

    private data class Shape(val width: Int, val height: Int, val rotation: Int)

    private val turned = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(id: Int) {
            if (id == Display.DEFAULT_DISPLAY) reshape()
        }
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
    }

    // Newer Android ends the capture itself when the phone locks. Older ones
    // would go on with the lock screen.
    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            work.post { end("locked") }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        if (intent == null || data == null || running != null) {
            if (running == null) stopSelf()
            return START_NOT_STICKY
        }
        running = this
        pc = intent.getStringExtra("pc").orEmpty()
        val stop = Notices.button(R.string.stop, ActionReceiver.STOP_LIVE, NOTICE)
        startForeground(
            NOTICE,
            Notices.builder(Notices.CHANNEL_LINK, getString(R.string.live_on, Link.nameOf(pc))).setOngoing(true).setAutoCancel(false).addAction(stop).build(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
        )
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF))
        val result = intent.getIntExtra("result", 0)
        work.post { begin(result, data) }
        return START_NOT_STICKY
    }

    private fun begin(result: Int, data: Intent) {
        try {
            val granted = getSystemService(MediaProjectionManager::class.java).getMediaProjection(result, data) ?: return end("failed")
            projection = granted
            granted.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() = end(if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) "locked" else "stopped")
            }, work)
            shape = measure()
            val open = (Link.engine ?: throw IOException("The link is not running")).openStream(pc, Types.LIVE_STREAM) {
                put("version", 1)
                put("device", Build.MODEL)
            }
            channel = open
            open.onClose = { work.post { end("closed") } }
            Thread({ write(open) }, "live-out").start()
            Thread({ read(open) }, "live-in").start()
            encode()
            getSystemService(DisplayManager::class.java).registerDisplayListener(turned, work)
            bright.acquire(LONGEST_MS)
            work.postDelayed(idle, IDLE_MS)
        } catch (e: Exception) {
            Log.w(Link.TAG, "The screen could not be shown", e)
            end("failed")
        }
    }

    private fun measure(): Shape {
        val screen = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val size = DisplayMetrics()
        @Suppress("DEPRECATION")
        screen.getRealMetrics(size)
        return Shape(size.widthPixels, size.heightPixels, screen.rotation)
    }

    private fun reshape() {
        val now = measure()
        if (now == shape || ended) return
        val sized = now.width != shape.width || now.height != shape.height
        shape = now
        // Upside down is the same picture size, and still changes where touches go.
        if (sized && watched) encode() else tellShape()
    }

    private fun tellShape() = frames.control(LiveFrames.json(LiveFrames.SHAPE, buildJsonObject {
        put("width", shape.width)
        put("height", shape.height)
        put("rotation", shape.rotation)
        put("codec", "h264")
    }))

    /** A new encoder at the screen's present shape. A projection gets one display for life, so that is kept. */
    private fun encode() {
        val old = encoder
        tellShape()
        val next = Encoder(shape.width, shape.height, work, frames) { end("failed") }
        encoder = next
        val density = resources.configuration.densityDpi
        val existing = display
        if (existing == null) {
            display = projection?.createVirtualDisplay("Wild OS", next.width, next.height, density, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, next.surface, null, work)
        } else {
            existing.surface = null
            existing.resize(next.width, next.height, density)
            existing.surface = next.surface
        }
        old?.release()
    }

    private fun watch(on: Boolean) {
        if (on == watched || ended) return
        watched = on
        work.removeCallbacks(unwatched)
        if (on) {
            touched = SystemClock.elapsedRealtime()
            bright.acquire(LONGEST_MS)
            encode()
        } else {
            display?.surface = null
            encoder?.release()
            encoder = null
            bright.release()
            work.postDelayed(unwatched, UNWATCHED_MS)
        }
    }

    private fun write(to: SecureChannel) {
        try {
            while (true) {
                val next = frames.take() ?: return
                to.output.write(next)
                to.output.flush()
            }
        } catch (_: IOException) {
            to.close()
        } catch (_: InterruptedException) {
        }
    }

    private fun read(from: SecureChannel) {
        try {
            while (true) {
                val line = from.input.line(MAX_ASK) ?: break
                val said = Packet.parse(line) ?: continue
                when (said.type) {
                    "watch" -> (said.body["on"] as? JsonPrimitive)?.booleanOrNull?.let { on -> work.post { watch(on) } }
                    "key" -> work.post { encoder?.askForKey() }
                    "active" -> work.post { touched = SystemClock.elapsedRealtime() }
                    "clip" -> (said.body["text"] as? JsonPrimitive)?.contentOrNull?.let { Clip.put(it, true) }
                    "stop" -> work.post { end("stopped") }
                }
            }
        } catch (_: IOException) {
        }
        from.close()
        work.post { end("closed") }
    }

    private fun end(why: String) {
        if (ended) return
        ended = true
        work.removeCallbacksAndMessages(null)
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(turned)
        frames.close()
        display?.release()
        encoder?.release()
        encoder = null
        projection?.stop()
        if (bright.isHeld) bright.release()
        // Why comes first, or the PC only sees a stream that ended.
        val open = channel
        Thread {
            Link.engine?.send(pc, "wildos.live.state") { put("state", why) }
            open?.close()
        }.start()
        Link.main.post(::stopSelf)
    }

    override fun onDestroy() {
        running = null
        try {
            unregisterReceiver(locked)
        } catch (_: IllegalArgumentException) {
            // It never got as far as listening.
        }
        work.post {
            end("closed")
            thread.quitSafely()
        }
        super.onDestroy()
    }

    companion object {
        private const val NOTICE = 4
        private const val IDLE_MS = 5 * 60_000L
        private const val UNWATCHED_MS = 2 * 60_000L
        // A lock left behind by a crash must not hold the screen on for good.
        private const val LONGEST_MS = 4 * 60 * 60_000L
        private const val MAX_ASK = 256 * 1024
        @Volatile private var running: LiveService? = null

        fun showing() = running != null
        fun stop() {
            running?.let { it.work.post { it.end("stopped") } }
        }
        fun stopFor(pc: String) {
            running?.takeIf { it.pc == pc }?.let { it.work.post { it.end("stopped") } }
        }
    }
}

/** H.264 from a surface, as fast as the phone can turn it round. */
private class Encoder(screenWidth: Int, screenHeight: Int, handler: Handler, private val frames: FrameQueue, private val failed: () -> Unit) {
    private val scale = minOf(1.0, LONGEST / maxOf(screenWidth, screenHeight).toDouble())
    val width = even(screenWidth * scale)
    val height = even(screenHeight * scale)
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private var released = false
    val surface: android.view.Surface

    init {
        codec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (released) return
                val from = codec.getOutputBuffer(index)
                if (from != null && info.size > 0) {
                    from.position(info.offset).limit(info.offset + info.size)
                    val setup = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    val frame = LiveFrames.video(if (setup) LiveFrames.SETUP else LiveFrames.FRAME, key, info.presentationTimeUs, from)
                    if (setup) frames.control(frame) else frames.picture(frame, key)
                }
                codec.releaseOutputBuffer(index, false)
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                if (released) return
                Log.w(Link.TAG, "The screen's encoder failed", e)
                failed()
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {}
        }, handler)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, BITS)
            setInteger(MediaFormat.KEY_FRAME_RATE, 60)
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, 60f)
            // Asked for when one is needed.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3600)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_LATENCY, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            // A still screen gives no new frames, and the last one before it
            // went still would stay blurred.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
        }
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    fun askForKey() {
        if (!released) codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
    }

    fun release() {
        if (released) return
        released = true
        try {
            codec.stop()
        } catch (_: IllegalStateException) {
        }
        codec.release()
        surface.release()
    }

    private companion object {
        const val LONGEST = 1920
        const val BITS = 12_000_000
        fun even(size: Double) = (size / 2).toInt() * 2
    }
}

/**
 * What waits for the network. When it falls behind, the pictures in it go and
 * a whole new one is asked for: late frames are worth nothing.
 */
private class FrameQueue(private val needKey: () -> Unit) {
    private class Item(val bytes: ByteArray, val picture: Boolean)
    private val items = ArrayDeque<Item>()
    private val lock = Object()
    private var closed = false
    private var skipping = false

    fun control(bytes: ByteArray) = synchronized(lock) {
        items.addLast(Item(bytes, false))
        lock.notifyAll()
    }

    /** Called on the encoder's thread, which is where needKey has to run. */
    fun picture(bytes: ByteArray, key: Boolean) {
        val behind = synchronized(lock) {
            if (key) skipping = false
            if (skipping) return
            if (!key && items.count { it.picture } >= MOST) {
                items.removeAll { it.picture }
                skipping = true
                true
            } else {
                items.addLast(Item(bytes, true))
                lock.notifyAll()
                false
            }
        }
        if (behind) needKey()
    }

    fun take(): ByteArray? = synchronized(lock) {
        while (items.isEmpty() && !closed) lock.wait()
        if (closed) null else items.removeFirst().bytes
    }

    fun close() = synchronized(lock) {
        closed = true
        lock.notifyAll()
    }

    private companion object {
        const val MOST = 4
    }
}
