package io.wildos.link.proto

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * JSON byte for byte as the daemon's Qt writes it: keys sorted, nothing
 * between tokens, only the escapes JSON requires. Signatures and the pairing
 * code are over these bytes, so any difference breaks both.
 */
object Canonical {
    fun bytes(value: JsonElement): ByteArray = StringBuilder().also { write(value, it) }.toString().toByteArray()

    private fun write(value: JsonElement, out: StringBuilder) {
        when (value) {
            is JsonNull -> out.append("null")
            is JsonObject -> {
                out.append('{')
                value.keys.sorted().forEachIndexed { i, key ->
                    if (i > 0) out.append(',')
                    string(key, out)
                    out.append(':')
                    write(value.getValue(key), out)
                }
                out.append('}')
            }
            is JsonArray -> {
                out.append('[')
                value.forEachIndexed { i, item ->
                    if (i > 0) out.append(',')
                    write(item, out)
                }
                out.append(']')
            }
            is JsonPrimitive -> if (value.isString) string(value.content, out) else out.append(number(value.content))
        }
    }

    private fun number(text: String): String {
        if (text == "true" || text == "false" || text.toLongOrNull() != null) return text
        val d = text.toDouble()
        return if (d == Math.rint(d) && Math.abs(d) < 9e15) d.toLong().toString() else d.toString()
    }

    private fun string(text: String, out: StringBuilder) {
        out.append('"')
        for (c in text) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\b' -> out.append("\\b")
                c == '\u000c' -> out.append("\\f")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c < ' ' -> out.append("\\u").append("%04x".format(c.code))
                else -> out.append(c)
            }
        }
        out.append('"')
    }
}

// Reading bodies another device wrote: a field of the wrong type is a missing one.
fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: ""
fun JsonObject.long(key: String, default: Long = 0): Long =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.let { it.toLongOrNull() ?: it.toDoubleOrNull()?.toLong() } ?: default
fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.content == "true"
fun JsonObject.items(key: String): List<JsonElement> = (this[key] as? JsonArray) ?: emptyList()
