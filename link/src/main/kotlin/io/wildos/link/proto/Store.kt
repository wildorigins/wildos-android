package io.wildos.link.proto

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException

/** A PC this phone is paired with. */
data class PairedDevice(
    val id: String,
    val name: String,
    val identityKey: ByteArray,
    val pairSecret: ByteArray,
    val address: String = "",
    val lastSeen: Long = 0,
    /** Switches turned off by hand; everything else is on. */
    val off: Set<String> = emptySet(),
    val formFactor: String = "",
    /** Every address it last said it has. `address` is the one that last worked. */
    val addresses: List<String> = emptyList(),
    /** Switches that start off and were turned on by hand. */
    val on: Set<String> = emptySet(),
    /** Whether Ganger was on that PC when it last said. */
    val ganger: Boolean = false,
) {
    fun wants(feature: String) = if (feature in OPT_IN) feature in on else feature !in off

    fun with(feature: String, wanted: Boolean) = when {
        feature in OPT_IN -> copy(on = if (wanted) on + feature else on - feature)
        else -> copy(off = if (wanted) off - feature else off + feature)
    }

    override fun equals(other: Any?) = other is PairedDevice && id == other.id && name == other.name && address == other.address &&
        lastSeen == other.lastSeen && off == other.off && formFactor == other.formFactor && addresses == other.addresses && on == other.on &&
        ganger == other.ganger && identityKey.contentEquals(other.identityKey)

    override fun hashCode() = id.hashCode()
}

/** Seals the keys before they reach the disk. On Android the key it uses never leaves the Keystore. */
interface Sealer {
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray

    object None : Sealer {
        override fun seal(plain: ByteArray) = plain
        override fun open(sealed: ByteArray) = sealed
    }
}

/** This phone's identity key and the PCs it is paired with. */
class Store(private val directory: File, private val sealer: Sealer) {
    private val devices = LinkedHashMap<String, PairedDevice>()
    val identity: Identity

    init {
        directory.mkdirs()
        val file = File(directory, "identity")
        val kept = if (file.exists()) {
            try {
                Identity(sealer.open(file.readBytes()))
            } catch (_: Exception) {
                // Restored onto another phone, or the Keystore was wiped:
                // these pairings are gone, and the PCs have to be paired again.
                null
            }
        } else null
        if (kept != null) {
            identity = kept
            load()
        } else {
            identity = Identity.create()
            write("identity", sealer.seal(identity.secret))
            File(directory, "devices").delete()
        }
    }

    @Synchronized fun all(): List<PairedDevice> = devices.values.toList()
    @Synchronized fun get(id: String): PairedDevice? = devices[id]
    @Synchronized fun byKey(key: ByteArray): PairedDevice? = devices.values.firstOrNull { it.identityKey.contentEquals(key) }

    @Synchronized fun put(device: PairedDevice) {
        devices[device.id] = device
        save()
    }

    @Synchronized fun update(id: String, change: (PairedDevice) -> PairedDevice) {
        val old = devices[id] ?: return
        val new = change(old)
        if (new != old) {
            devices[id] = new
            save()
        }
    }

    @Synchronized fun remove(id: String) {
        if (devices.remove(id) != null) save()
    }

    private fun load() {
        val file = File(directory, "devices")
        if (!file.exists()) return
        val list = try {
            Json.parseToJsonElement(String(sealer.open(file.readBytes()))) as JsonArray
        } catch (_: Exception) {
            return
        }
        for (item in list) {
            val o = item as? JsonObject ?: continue
            val key = Crypto.unbase64(o.text("identityKey"))
            val secret = Crypto.unbase64(o.text("pairSecret"))
            if (key.size != 32 || secret.size != 32) continue
            val id = Crypto.deviceId(key)
            devices[id] = PairedDevice(
                id, o.text("name"), key, secret, o.text("address"), o.long("lastSeen"),
                words(o, "off").toSet(), o.text("formFactor"),
                words(o, "addresses"), words(o, "on").toSet(), o.flag("ganger"),
            )
        }
    }

    private fun words(o: JsonObject, key: String) = o.text(key).split(' ').filter { it.isNotEmpty() }

    private fun save() {
        val list = buildJsonArray {
            for (d in devices.values) add(buildJsonObject {
                put("name", d.name)
                put("identityKey", Crypto.base64(d.identityKey))
                put("pairSecret", Crypto.base64(d.pairSecret))
                put("address", d.address)
                put("lastSeen", d.lastSeen)
                put("off", d.off.joinToString(" "))
                put("formFactor", d.formFactor)
                put("addresses", d.addresses.joinToString(" "))
                put("on", d.on.joinToString(" "))
                put("ganger", d.ganger)
            })
        }
        write("devices", sealer.seal(list.toString().toByteArray()))
    }

    private fun write(name: String, data: ByteArray) {
        val part = File(directory, "$name.part")
        part.writeBytes(data)
        if (!part.renameTo(File(directory, name))) throw IOException("Could not save $name")
    }
}
