package io.wildos.link.proto

import java.io.ByteArrayOutputStream

/**
 * A picture message as the phone network takes it (OMA MMS 1.2, M-Send.req).
 * Android sends one for any app, but leaves writing it to the app.
 */
object PictureMessage {
    class Part(val mime: String, val name: String, val data: ByteArray)

    fun encode(to: List<String>, text: String, parts: List<Part>, transaction: String): ByteArray = ByteArrayOutputStream().apply {
        write(0x8C, 0x80) // a message to send
        write(0x98); text(transaction)
        write(0x8D, 0x92) // version 1.2
        write(0x89, 0x01, 0x81) // from: the network fills it in
        for (number in to) { write(0x97); text("${number.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }}/TYPE=PLMN") }
        write(0x8A, 0x80) // personal
        write(0x8F, 0x81) // normal priority
        write(0x86, 0x81, 0x90, 0x81) // no delivery or read reports
        write(0x84)
        sized { write(0xB3); write(0x8A); text("<smil>"); write(0x89); text("application/smil") }

        val names = parts.mapIndexed { i, part -> "part$i." + (part.name.substringAfterLast('.', "bin").filter(Char::isLetterOrDigit).take(5).ifEmpty { "bin" }) }
        val all = buildList {
            add(Triple(ascii("application/smil"), "smil", smil(parts, names, text.isNotEmpty()).toByteArray()))
            // text/plain in UTF-8
            if (text.isNotEmpty()) add(Triple(byteArrayOf(0x03, 0x83.toByte(), 0x81.toByte(), 0xEA.toByte()), "text.txt", text.toByteArray()))
            parts.forEachIndexed { i, part -> add(Triple(ascii(part.mime), names[i], part.data)) }
        }
        number(all.size)
        for ((type, name, data) in all) {
            val headers = ByteArrayOutputStream().apply {
                write(type)
                write(0xC0); write('"'.code); text("<$name>")
                write(0x8E); text(name)
            }.toByteArray()
            number(headers.size)
            number(data.size)
            write(headers)
            write(data)
        }
    }.toByteArray()

    private fun smil(parts: List<Part>, names: List<String>, hasText: Boolean): String {
        val slides = parts.mapIndexed { i, part ->
            val tag = when (part.mime.substringBefore('/')) { "image" -> "img"; "video" -> "video"; "audio" -> "audio"; else -> "ref" }
            """<par dur="5000ms"><$tag src="${names[i]}" region="Image"/>${if (i == 0 && hasText) TEXT else ""}</par>"""
        }.ifEmpty { listOf("""<par dur="5000ms">$TEXT</par>""") }
        return """<smil><head><layout><root-layout/><region id="Image" top="0" left="0" height="80%" width="100%"/>""" +
            """<region id="Text" top="80%" left="0" height="20%" width="100%"/></layout></head><body>${slides.joinToString("")}</body></smil>"""
    }

    private const val TEXT = """<text src="text.txt" region="Text"/>"""

    private fun ascii(value: String) = value.filter { it in ' '..'~' }.toByteArray(Charsets.US_ASCII) + 0
    private fun ByteArrayOutputStream.write(vararg bytes: Int) = bytes.forEach { write(it) }
    private fun ByteArrayOutputStream.text(value: String) = write(ascii(value))

    /** Seven bits to a byte, the largest first. */
    private fun ByteArrayOutputStream.number(value: Int) {
        for (shift in intArrayOf(28, 21, 14, 7)) if (value shr shift > 0) write((value shr shift and 0x7F) or 0x80)
        write(value and 0x7F)
    }

    private fun ByteArrayOutputStream.sized(what: ByteArrayOutputStream.() -> Unit) {
        val inner = ByteArrayOutputStream().apply(what).toByteArray()
        if (inner.size > 30) { write(0x1F); number(inner.size) } else write(inner.size)
        write(inner)
    }
}
