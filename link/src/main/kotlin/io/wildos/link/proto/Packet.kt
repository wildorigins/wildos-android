package io.wildos.link.proto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The longest line accepted before a device is dropped, as in the daemon. */
const val MAX_LINE = 1024 * 1024

/** One Protocol v1 packet: a JSON object on a line of its own. */
data class Packet(
    val id: Long,
    val type: String,
    val body: JsonObject = JsonObject(emptyMap()),
    val payloadSize: Long = 0,
    val payloadPort: Int = 0,
) {
    fun line(): ByteArray {
        val json = buildJsonObject {
            put("id", id)
            put("type", type)
            put("body", body)
            if (payloadSize != 0L) {
                put("payloadSize", payloadSize)
                put("payloadTransferInfo", buildJsonObject { put("port", payloadPort) })
            }
        }
        return (json.toString() + "\n").toByteArray()
    }

    companion object {
        fun of(type: String, body: JsonObjectBuilder.() -> Unit = {}) =
            Packet(System.currentTimeMillis(), type, buildJsonObject(body))

        fun parse(line: ByteArray): Packet? = try {
            val json = Json.parseToJsonElement(String(line)) as? JsonObject
            val type = (json?.get("type") as? JsonPrimitive)?.takeIf { it.isString }?.content
            val body = json?.get("body") as? JsonObject
            if (json == null || type == null || body == null) null
            else Packet(
                json.long("id"), type, body, json.long("payloadSize"),
                ((json["payloadTransferInfo"] as? JsonObject)?.long("port") ?: 0).toInt(),
            )
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: StackOverflowError) {
            // Brackets nested thousands deep.
            null
        }
    }
}

object Types {
    const val IDENTITY = "wildos.identity"
    const val PING = "kdeconnect.ping"
    const val UNPAIR = "wildos.unpair"
    const val PAYLOAD_FETCH = "wildos.payload.fetch"
    const val PAYLOAD_START = "wildos.payload.start"
    const val APPROVE_REQUEST = "wildos.approve.request"
    const val APPROVE_RESPONSE = "wildos.approve.response"
    const val GANGER_STREAM = "wildos.ganger.stream"
    const val LIVE_STREAM = "wildos.live.stream"
}

const val GANGER = "ganger"

/** Features that stay off for a PC until someone turns them on. */
val OPT_IN = setOf(GANGER)

/** The switch a packet belongs to, or null for the link's own packets. */
fun featureOf(type: String): String? = FEATURES.firstOrNull { type.startsWith(it.first) }?.second

private val FEATURES = listOf(
    "kdeconnect.notification" to "notifications",
    "kdeconnect.sms" to "sms",
    "wildos.sms." to "sms",
    "kdeconnect.telephony" to "telephony",
    "wildos.call." to "telephony",
    "kdeconnect.connectivity_report" to "telephony",
    "kdeconnect.clipboard" to "clipboard",
    "kdeconnect.share" to "share",
    "wildos.files." to "share",
    "kdeconnect.findmyphone" to "findmyphone",
    "kdeconnect.mpris" to "mpris",
    "kdeconnect.battery" to "battery",
    "wildos.approve." to "approve",
    "wildos.screen" to "screen",
    "wildos.live." to "live",
    "wildos.ganger." to GANGER,
)
