package io.wildos.link

import io.wildos.link.proto.Engine
import io.wildos.link.proto.Packet
import io.wildos.link.proto.flag
import io.wildos.link.proto.items
import io.wildos.link.proto.text
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

data class Player(val pc: String, val name: String, val title: String, val artist: String, val playing: Boolean, val canNext: Boolean, val canPrevious: Boolean)

/** What is playing on the PC, and its buttons. */
object PcMedia {
    val players = MutableStateFlow<Map<String, List<Player>>>(emptyMap())

    fun connected(engine: Engine, pc: String) {
        forget(pc)
        engine.send(pc, "kdeconnect.mpris.request") { put("requestPlayerList", true) }
    }

    fun forget(pc: String) = players.update { it - pc }

    fun received(engine: Engine, pc: String, packet: Packet) {
        val body = packet.body
        if (body.containsKey("playerList")) {
            val names = body.items("playerList").mapNotNull { (it as? JsonPrimitive)?.content }.take(16)
            players.update { all -> all + (pc to all[pc].orEmpty().filter { it.name in names }) }
            names.forEach { engine.send(pc, "kdeconnect.mpris.request") { put("player", it); put("requestNowPlaying", true) } }
            return
        }
        val name = body.text("player").ifEmpty { return }
        val player = Player(
            pc, name, body.text("title").take(200), body.text("artist").take(200), body.flag("isPlaying"),
            body.flag("canGoNext"), body.flag("canGoPrevious"),
        )
        players.update { all ->
            val list = all[pc].orEmpty()
            all + (pc to if (list.any { it.name == name }) list.map { if (it.name == name) player else it } else list + player)
        }
    }

    fun press(player: Player, action: String) = Thread {
        Link.engine?.send(player.pc, "kdeconnect.mpris.request") { put("player", player.name); put("action", action) }
    }.start()
}
