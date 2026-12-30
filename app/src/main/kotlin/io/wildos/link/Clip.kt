package io.wildos.link

import android.app.Activity
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import io.wildos.link.proto.Codes
import io.wildos.link.proto.Packet
import io.wildos.link.proto.flag
import io.wildos.link.proto.long
import io.wildos.link.proto.text
import kotlinx.serialization.json.put

/** The shared clipboard. From the PC it is automatic; to the PC it takes a tap, by Android's rules. */
object Clip {
    private const val MAX_BYTES = 512 * 1024
    private const val SENSITIVE = "android.content.extra.IS_SENSITIVE"
    private var last = ""

    fun received(pc: String, packet: Packet) {
        val text = packet.body.text("content")
        if (text.isEmpty() || text.toByteArray().size > MAX_BYTES) return
        if (packet.type == "kdeconnect.clipboard.connect") {
            // What the PC had copied before it connected. It must not replace
            // something copied here since, so it only counts if it is newer
            // than the last time the two were in touch.
            val seen = Link.prefs.getLong("clip-$pc", 0)
            val at = packet.body.long("timestamp")
            if (at <= seen || text == last || seen == 0L) return touched(pc)
        }
        put(text, packet.body.flag("sensitive") || Codes.find(text).isNotEmpty())
        touched(pc)
    }

    private fun touched(pc: String) = Link.prefs.edit().putLong("clip-$pc", System.currentTimeMillis()).apply()

    fun put(text: String, secret: Boolean) = Link.main.post {
        val clipboard = Link.context.getSystemService(ClipboardManager::class.java)
        val clip = ClipData.newPlainText("", text)
        if (secret) clip.description.extras = PersistableBundle().apply { putBoolean(SENSITIVE, true) }
        clipboard.setPrimaryClip(clip)
        last = text
        if (secret) Link.main.postDelayed({ if (last == text) clipboard.clearPrimaryClip() }, 30_000)
    }.let { }

    /** Sends what is on the clipboard. The caller has to be the app in front. */
    fun send(from: Activity): Int {
        val clipboard = from.getSystemService(ClipboardManager::class.java)
        val clip = clipboard.primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(from)?.toString() ?: ""
        if (text.isEmpty() || text.toByteArray().size > MAX_BYTES) return R.string.clipboard_empty
        val secret = clip?.description?.extras?.getBoolean(SENSITIVE) == true || Codes.find(text).isNotEmpty()
        val pcs = Link.takers("clipboard")
        if (pcs.isEmpty()) return R.string.no_pc
        for (pc in pcs) {
            Link.engine?.send(pc, "kdeconnect.clipboard") {
                put("content", text)
                if (secret) put("sensitive", true)
            }
            touched(pc)
        }
        last = text
        return R.string.clipboard_sent
    }
}

/** In front for a moment, which is what Android wants before it gives out the clipboard. */
class ClipboardActivity : Activity() {
    private var done = false

    override fun onWindowFocusChanged(focused: Boolean) {
        super.onWindowFocusChanged(focused)
        if (!focused || done) return
        done = true
        Toast.makeText(this, Clip.send(this), Toast.LENGTH_SHORT).show()
        finish()
    }
}

class ClipboardTile : TileService() {
    override fun onStartListening() {
        qsTile?.run {
            state = if (Link.takers("clipboard").isEmpty()) Tile.STATE_UNAVAILABLE else Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        val intent = Intent(this, ClipboardActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 2, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }
}
