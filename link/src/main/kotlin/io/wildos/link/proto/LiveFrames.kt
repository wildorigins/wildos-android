package io.wildos.link.proto

import kotlinx.serialization.json.JsonObject
import java.nio.ByteBuffer

/**
 * What a phone sends on a wildos.live.stream: a length, a kind and that many
 * bytes, big endian. Pictures start with a flag byte (1: whole by itself) and
 * their time in microseconds. The PC answers in packets, a line each: watch
 * {on}, key, active, clip {text} and stop.
 */
object LiveFrames {
    const val SHAPE = 1
    const val SETUP = 2
    const val FRAME = 3

    fun json(kind: Int, body: JsonObject): ByteArray {
        val text = body.toString().toByteArray()
        return ByteBuffer.allocate(5 + text.size).putInt(text.size).put(kind.toByte()).put(text).array()
    }

    fun video(kind: Int, key: Boolean, time: Long, data: ByteBuffer): ByteArray {
        val size = 9 + data.remaining()
        return ByteBuffer.allocate(5 + size).putInt(size).put(kind.toByte()).put(if (key) 1 else 0).putLong(time).put(data).array()
    }
}
