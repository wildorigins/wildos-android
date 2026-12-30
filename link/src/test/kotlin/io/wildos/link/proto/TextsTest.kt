package io.wildos.link.proto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TextsTest {
    @Test fun `codes are found in every language, and only codes`() {
        for ((text, code) in mapOf(
            "Your login code is 482913" to "482913",
            "482 913 is your verification code" to "482913",
            "Ihr Bestätigungscode lautet 5512" to "5512",
            "Votre code de vérification : 904412" to "904412",
            "Ваш код подтверждения 7741" to "7741",
            "您的验证码是123456，请勿泄露" to "123456",
            "認証コード：445566" to "445566",
            "รหัส OTP ของคุณคือ 90871" to "90871",
            "Twój kod to 1234, ważny do 2027" to "1234",
            "KOD: 8890" to "8890",
            "See you in 2027" to "",
            "The decoder costs 4500" to "",
            "Call +447700900123 about the code" to "",
            "Kodak 1234" to "",
        )) assertEquals(text, code, Codes.find(text))
    }

    @Test fun `a picture message is written as the standard has it`() {
        val picture = ByteArray(300) { it.toByte() }
        val made = PictureMessage.encode(listOf("+44 7700 900123"), "Hé", listOf(PictureMessage.Part("image/jpeg", "a.JPG", picture)), "T1")
        val start = byteArrayOf(0x8C.toByte(), 0x80.toByte(), 0x98.toByte(), 'T'.code.toByte(), '1'.code.toByte(), 0, 0x8D.toByte(), 0x92.toByte(), 0x89.toByte(), 1, 0x81.toByte(), 0x97.toByte())
        assertArrayEquals(start, made.copyOf(start.size))
        assertTrue(String(made, Charsets.ISO_8859_1).contains("+447700900123/TYPE=PLMN\u0000"))
        // The picture is last, after its length: 300 is 0x82 0x2C.
        assertArrayEquals(picture, made.copyOfRange(made.size - 300, made.size))
        assertTrue(String(made, Charsets.ISO_8859_1).contains("\u0082\u002Cimage/jpeg\u0000\u00C0\"<part0.JPG>\u0000"))
    }
}
