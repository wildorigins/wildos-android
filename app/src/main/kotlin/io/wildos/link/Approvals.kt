package io.wildos.link

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.wildos.link.proto.ApprovalRequest
import java.util.concurrent.ConcurrentHashMap

/** Admin prompts and sudo on the PC, answered here. The engine signs the answer with this phone's key. */
object Approvals {
    private val open = ConcurrentHashMap<String, Pair<ApprovalRequest, Int>>()
    @Volatile var screen: Activity? = null

    fun ask(request: ApprovalRequest) {
        val id = Notices.newId()
        open.values.removeIf { it.first.expiresAt < System.currentTimeMillis() }
        open[request.id] = request to id
        val context = Link.context
        val intent = Intent(context, ApproveActivity::class.java).putExtra("request", request.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val left = request.expiresAt - System.currentTimeMillis()
        Notices.show(
            id,
            Notices.builder(Notices.CHANNEL_APPROVE, context.getString(R.string.approve_for, Link.nameOf(request.deviceId)), request.title)
                .setCategory(android.app.Notification.CATEGORY_STATUS)
                .setContentIntent(PendingIntent.getActivity(context, id, intent, PendingIntent.FLAG_IMMUTABLE))
                .addAction(Notices.button(R.string.approve_no, ActionReceiver.DENY, id, request.id))
                // On its own: Android would fold it in with files that arrived,
                // and the first tap would only open the group.
                .setGroup(request.id)
                .setTimeoutAfter(left).build(),
        )
        // With the app in front there is no need to go through the notification.
        screen?.let { Link.main.post { it.startActivity(intent) } }
    }

    fun get(id: String) = open[id]?.first?.takeIf { it.expiresAt > System.currentTimeMillis() }

    fun answer(id: String, approve: Boolean) {
        val (_, notice) = open.remove(id) ?: return
        Notices.manager().cancel(notice)
        Thread { Link.engine?.answer(id, approve) }.start()
    }
}

class ApproveActivity : ComponentActivity() {
    private var request: ApprovalRequest? = null
    private val late = Runnable { tooLate() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        enableEdgeToEdge()
        // Nothing may be drawn over this to dress the request up as another.
        if (Build.VERSION.SDK_INT >= 31) window.setHideOverlayWindows(true)
        show(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        show(intent)
    }

    override fun onDestroy() {
        Link.main.removeCallbacks(late)
        super.onDestroy()
    }

    private fun tooLate() {
        Toast.makeText(this, R.string.approve_late, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun show(intent: Intent) {
        val asked = Approvals.get(intent.getStringExtra("request") ?: "") ?: return tooLate()
        request = asked
        Link.main.removeCallbacks(late)
        Link.main.postDelayed(late, asked.expiresAt - System.currentTimeMillis())
        setContent {
            WildTheme {
                Column(
                    Modifier.fillMaxSize().background(Wild.ground).safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                    Arrangement.spacedBy(12.dp),
                ) {
                    Spacer(Modifier.height(48.dp))
                    Words(stringResource(R.string.approve_for, Link.nameOf(asked.deviceId)), 15, color = Wild.muted)
                    Words(asked.title, 24, 550)
                    if (asked.changes.isNotEmpty()) Words(asked.changes, 16, color = Wild.muted)
                    if (asked.source.isNotEmpty()) Words(asked.source, 14, color = Wild.muted)
                    Words(stringResource(R.string.approve_only_if), 14, color = Wild.muted)
                    Spacer(Modifier.height(24.dp))
                    WideButton(stringResource(R.string.approve_yes), Modifier.fillMaxWidth(), primary = true) { prove(asked) }
                    WideButton(stringResource(R.string.approve_no), Modifier.fillMaxWidth()) {
                        Approvals.answer(asked.id, false)
                        finish()
                    }
                }
            }
        }
    }

    // The fingerprint, face or PIN every time: an unlocked phone on a table approves nothing.
    private fun prove(asked: ApprovalRequest) {
        BiometricPrompt.Builder(this)
            .setTitle(getString(R.string.approve_prompt, Link.nameOf(asked.deviceId)))
            .setSubtitle(asked.title)
            .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
            .build()
            .authenticate(CancellationSignal(), mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    Approvals.answer(asked.id, true)
                    finish()
                }
            })
    }
}
