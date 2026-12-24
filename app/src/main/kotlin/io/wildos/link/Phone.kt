package io.wildos.link

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.ContactsContract
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.SignalStrength
import android.telephony.SmsManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import io.wildos.link.proto.Engine
import io.wildos.link.proto.Packet
import io.wildos.link.proto.items
import io.wildos.link.proto.text
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The name in Contacts for a number, if the person lets the app look. */
private fun contactName(number: String): String {
    if (number.isEmpty() || !Link.granted(android.Manifest.permission.READ_CONTACTS)) return ""
    val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
    return Link.context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: ""
}

/** Battery and signal, for the PC's Phone widget. */
object Status {
    private var level = -1
    private var charging = false
    private var bars = -1
    private var signal: Any? = null

    private val battery = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val now = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / scale
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            if (now == level && plugged == charging) return
            val crossedLow = !plugged && now <= 15 && level > 15
            level = now
            charging = plugged
            Link.engine?.sendToAll("kdeconnect.battery") { battery(crossedLow) }
        }
    }

    private fun JsonObjectBuilder.battery(crossedLow: Boolean) {
        put("currentCharge", level)
        put("isCharging", charging)
        put("thresholdEvent", if (crossedLow) 1 else 0)
    }

    fun start(context: Context) {
        level = -1
        context.registerReceiver(battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (Build.VERSION.SDK_INT >= 31) {
            val callback = object : TelephonyCallback(), TelephonyCallback.SignalStrengthsListener {
                override fun onSignalStrengthsChanged(strength: SignalStrength) {
                    if (strength.level == bars) return
                    bars = strength.level
                    Link.engine?.let { engine -> Link.store.all().forEach { sendSignal(engine, it.id) } }
                }
            }
            signal = callback
            context.getSystemService(TelephonyManager::class.java)?.registerTelephonyCallback(context.mainExecutor, callback)
        }
    }

    fun stop(context: Context) {
        context.unregisterReceiver(battery)
        if (Build.VERSION.SDK_INT >= 31) {
            (signal as? TelephonyCallback)?.let { context.getSystemService(TelephonyManager::class.java)?.unregisterTelephonyCallback(it) }
        }
        signal = null
    }

    fun connected(engine: Engine, pc: String) {
        if (level >= 0) engine.send(pc, "kdeconnect.battery") { battery(false) }
        sendSignal(engine, pc)
    }

    @SuppressLint("MissingPermission")
    private fun sendSignal(engine: Engine, pc: String) {
        val phone = Link.context.getSystemService(TelephonyManager::class.java) ?: return
        val now = phone.signalStrength?.level ?: return
        if (phone.simState != TelephonyManager.SIM_STATE_READY || !Link.ready("telephony")) return
        val network = when (phone.dataNetworkType) {
            TelephonyManager.NETWORK_TYPE_NR -> "5G"
            TelephonyManager.NETWORK_TYPE_LTE, TelephonyManager.NETWORK_TYPE_IWLAN -> "LTE"
            TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA -> "HSPA"
            TelephonyManager.NETWORK_TYPE_UMTS -> "UMTS"
            TelephonyManager.NETWORK_TYPE_EDGE -> "EDGE"
            TelephonyManager.NETWORK_TYPE_GPRS -> "GPRS"
            TelephonyManager.NETWORK_TYPE_GSM -> "GSM"
            else -> "Unknown"
        }
        engine.send(pc, "kdeconnect.connectivity_report") {
            put("signalStrengths", buildJsonObject {
                put("0", buildJsonObject {
                    put("networkType", network)
                    put("signalStrength", now)
                })
            })
        }
    }
}

/** Texts as they arrive, and replies written on the PC. */
object Texts {
    private val recent = ArrayDeque<Pair<Long, String>>()

    fun arrived(address: String, body: String, date: Long) {
        synchronized(recent) {
            recent.addLast(System.currentTimeMillis() to body.trim())
            while (recent.size > 20) recent.removeFirst()
        }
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
                    if (looksLikeCode(body)) put("sensitive", true)
                })
            })
        }
    }

    /** Whether a text with these words came in the last few seconds. */
    fun justArrived(shown: String): Boolean = synchronized(recent) {
        val since = System.currentTimeMillis() - 15_000
        shown.isNotBlank() && recent.any { (at, body) -> at > since && (shown.contains(body) || body.contains(shown.trim())) }
    }

    fun send(packet: Packet) {
        val text = packet.body.text("messageBody")
        val numbers = packet.body.items("addresses").mapNotNull { (it as? JsonObject)?.text("address") }.filter { it.isNotBlank() }
        if (text.isBlank() || !Link.granted(android.Manifest.permission.SEND_SMS)) return
        @Suppress("DEPRECATION")
        val sms = if (Build.VERSION.SDK_INT >= 31) Link.context.getSystemService(SmsManager::class.java) else SmsManager.getDefault()
        for (number in numbers) sms.sendMultipartTextMessage(number, null, sms.divideMessage(text), null, null)
    }
}

class TextReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent)?.filterNotNull() ?: return
        val from = parts.firstOrNull()?.displayOriginatingAddress ?: return
        val body = parts.joinToString("") { it.displayMessageBody ?: "" }
        val pending = goAsync()
        Thread {
            try {
                Texts.arrived(from, body, parts.first().timestampMillis)
            } finally {
                pending.finish()
            }
        }.start()
    }
}

/** Who is calling, and answering or declining from the PC. */
object Calls {
    private var state = TelephonyManager.EXTRA_STATE_IDLE
    private var number = ""
    private var name = ""
    private var callId = ""

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION")
            val from = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            val now = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
            // Android says it twice, first without the number.
            if (now == TelephonyManager.EXTRA_STATE_RINGING && from == null) return
            onState(now, from ?: "")
        }
    }

    fun start(context: Context) {
        context.registerReceiver(receiver, IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED))
    }

    fun stop(context: Context) = context.unregisterReceiver(receiver)

    private fun onState(now: String, from: String) {
        val was = state
        if (now == was) return
        state = now
        val engine = Link.engine ?: return
        when {
            now == TelephonyManager.EXTRA_STATE_RINGING && was == TelephonyManager.EXTRA_STATE_IDLE -> {
                number = from
                name = contactName(from)
                callId = System.currentTimeMillis().toString()
                engine.sendToAll("kdeconnect.telephony") { event("ringing") }
            }
            now == TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                if (callId.isEmpty()) callId = System.currentTimeMillis().toString()
                engine.sendToAll("kdeconnect.telephony") { event("talking") }
            }
            now == TelephonyManager.EXTRA_STATE_IDLE -> {
                if (was == TelephonyManager.EXTRA_STATE_RINGING) {
                    engine.sendToAll("kdeconnect.telephony") { event("ringing"); put("isCancel", true) }
                    engine.sendToAll("kdeconnect.telephony") { event("missedCall") }
                } else {
                    engine.sendToAll("kdeconnect.telephony") { event("talking"); put("isCancel", true) }
                }
                number = ""
                name = ""
                callId = ""
            }
        }
    }

    private fun JsonObjectBuilder.event(what: String) {
        put("event", what)
        put("callId", callId)
        put("phoneNumber", number)
        if (name.isNotEmpty()) put("contactName", name)
    }

    fun connected(engine: Engine, pc: String) {
        if (state == TelephonyManager.EXTRA_STATE_RINGING) engine.send(pc, "kdeconnect.telephony") { event("ringing") }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun control(packet: Packet) {
        if (!Link.ready("telephony") || callId.isEmpty() || packet.body.text("callId") != callId) return
        val telecom = Link.context.getSystemService(TelecomManager::class.java)
        when (packet.body.text("action")) {
            "answer" -> telecom.acceptRingingCall()
            "decline", "hangup" -> telecom.endCall()
        }
    }
}
