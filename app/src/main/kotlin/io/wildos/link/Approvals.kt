package io.wildos.link

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.wildos.link.proto.ApprovalRequest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay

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
                .setContentIntent(PendingIntent.getActivity(context, id, Intent(intent).putExtra("opened", true), PendingIntent.FLAG_IMMUTABLE))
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
    private var asking: CancellationSignal? = null
    private var askNow = false
    private val late = Runnable { tooLate() }

    private val fingerprint by lazy {
        packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT) &&
            getSystemService(BiometricManager::class.java).canAuthenticate(BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        enableEdgeToEdge()
        // Nothing may be drawn over this to dress the request up as another.
        if (Build.VERSION.SDK_INT >= 31) window.setHideOverlayWindows(true)
        show(intent, again = state != null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        show(intent, again = false)
    }

    override fun onDestroy() {
        Link.main.removeCallbacks(late)
        asking?.cancel()
        super.onDestroy()
    }

    // Android turns the prompt away until this is the window in front.
    override fun onWindowFocusChanged(focused: Boolean) {
        super.onWindowFocusChanged(focused)
        if (focused) promptIfOpened()
    }

    private fun promptIfOpened() {
        val asked = request ?: return
        if (!askNow || !hasWindowFocus()) return
        askNow = false
        prove(asked)
    }

    private fun tooLate() {
        Toast.makeText(this, R.string.approve_late, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun show(intent: Intent, again: Boolean) {
        // A prompt still up belongs to the request before this one.
        asking?.cancel()
        asking = null
        val asked = Approvals.get(intent.getStringExtra("request") ?: "") ?: return tooLate()
        request = asked
        // Only for a request the person opened. One that came up by itself
        // could meet a thumb already resting on the sensor in a power button.
        askNow = !again && intent.getBooleanExtra("opened", false)
        Link.main.removeCallbacks(late)
        Link.main.postDelayed(late, asked.expiresAt - System.currentTimeMillis())
        setContent { WildTheme { Request(asked) } }
        promptIfOpened()
    }

    @Composable
    private fun Request(asked: ApprovalRequest) = Page(
        middle = {
            Badge(Icons.shield, 64)
            Words(stringResource(R.string.approve_for, Link.nameOf(asked.deviceId)), 15, color = Wild.muted, align = TextAlign.Center)
            Words(asked.title, 26, 550, align = TextAlign.Center)
        },
    ) {
        val left by produceState(secondsLeft(asked), asked.id) {
            while (true) {
                value = secondsLeft(asked)
                delay(250)
            }
        }
        Rows {
            if (asked.source.isNotEmpty()) Detail(R.string.approve_source, asked.source)
            if (asked.changes.isNotEmpty()) Detail(R.string.approve_changes, asked.changes)
            Detail(R.string.approve_ends, "%d:%02d".format(left / 60, left % 60))
        }
        Spacer(Modifier.height(8.dp))
        WideButton(stringResource(R.string.approve_yes), Modifier.fillMaxWidth(), primary = true, icon = if (fingerprint) Icons.fingerprint else Icons.shield) { prove(asked) }
        WideButton(stringResource(R.string.approve_no), Modifier.fillMaxWidth()) {
            Approvals.answer(asked.id, false)
            finish()
        }
        Words(
            stringResource(if (fingerprint) R.string.approve_with_finger else R.string.approve_with_lock), 13,
            modifier = Modifier.fillMaxWidth(), color = Wild.muted, align = TextAlign.Center,
        )
    }

    private fun secondsLeft(asked: ApprovalRequest) = ((asked.expiresAt - System.currentTimeMillis() + 999) / 1000).coerceAtLeast(0)

    // The fingerprint, face or PIN every time: an unlocked phone on a table
    // approves nothing. Android draws this, as only it knows where the sensor is.
    private fun prove(asked: ApprovalRequest) {
        asking?.cancel()
        val signal = CancellationSignal().also { asking = it }
        BiometricPrompt.Builder(this)
            .setTitle(getString(R.string.approve_prompt, Link.nameOf(asked.deviceId)))
            .setSubtitle(asked.title)
            .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
            .build()
            .authenticate(signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (signal.isCanceled) return
                    Approvals.answer(asked.id, true)
                    finish()
                }
            })
    }
}
