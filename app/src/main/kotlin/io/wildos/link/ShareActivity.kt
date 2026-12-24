package io.wildos.link

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast

/** Send to your PC, from any app's share sheet. */
class ShareActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val pcs = Link.takers("share")
        when (pcs.size) {
            0 -> {
                Toast.makeText(this, R.string.no_pc, Toast.LENGTH_LONG).show()
                Link.wake()
                finish()
            }
            1 -> send(pcs.first())
            else -> AlertDialog.Builder(this).setTitle(R.string.share_label)
                .setItems(pcs.map(Link::nameOf).toTypedArray()) { _, i -> send(pcs[i]) }
                .setOnCancelListener { finish() }.show()
        }
    }

    @Suppress("DEPRECATION")
    private fun send(pc: String) {
        val files = when (intent.action) {
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
            else -> listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        // Another app must not have this one read its own private files.
        }.filter { it.scheme == "content" && it.authority?.startsWith(packageName) != true }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() ?: ""
        if (files.isNotEmpty()) {
            Outgoing.files(pc, files)
            Toast.makeText(this, resources.getQuantityString(R.plurals.files_on_the_way, files.size, files.size), Toast.LENGTH_SHORT).show()
        } else if (text.isNotEmpty()) {
            Thread { Outgoing.text(pc, text) }.start()
            Toast.makeText(this, R.string.sent_to_pc, Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
