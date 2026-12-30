package io.wildos.link.proto

/** Finds the one-time code in a text, with the same words the PC looks for (onetimecode.cpp in wildos-link). */
object Codes {
    private const val L = "[\\p{L}\\p{N}_]"

    // Whole words and their endings first; then the scripts written without
    // spaces, or with endings joined on. \b and \w differ between Java and
    // Android, so the edges are spelt out.
    private val words = Regex(
        "(?<!$L)(?:code|codes|passcode|otp|m?tan|pin|verification|verify|one[- ]time|2fa|login|sign[- ]in|security" +
            "|c[oó]digo|codice|codi|cod(?:ul)?|k[oó]d(?:u|em|y|unuz|unu|ja|ot|om|it|i)?|koodi$L{0,2}|kode$L{0,2}|koden|kodas|kods|mật khẩu|mã|kodea" +
            "|best[aä]tigungscode|sicherheitscode|verifi$L+|v[eé]rifi$L+|contrase[nñ]a|senha|parol$L{0,3}|wachtwoord|hasł$L{1,3}" +
            "|κωδικ$L+|код$L{0,3}|парол$L{1,3})(?!$L)" +
            "|验证码|驗證碼|校验码|动态码|認証コード|確認コード|コード|パスワード|인증\\s?번호|인증\\s?코드|확인\\s?코드|รหัส|رمز|كود|کد|קוד|कोड|ओटीपी|কোড|குறியீடு",
        RegexOption.IGNORE_CASE,
    )
    private val numbers = Regex("(?<![0-9+.,:/£$€])(?:[0-9]{3}[ -][0-9]{3}|[0-9]{4,8})(?![0-9/:]|[.,][0-9]|[ -][0-9])")

    /** The number nearest to such a word, which is not the year or the price beside it; empty without one. */
    fun find(text: String): String {
        val marks = words.findAll(text).map { it.range }.toList()
        return numbers.findAll(text).minByOrNull { number ->
            marks.minOfOrNull { if (it.first < number.range.first) number.range.first - it.last else it.first - number.range.last } ?: Int.MAX_VALUE
        }?.takeIf { marks.isNotEmpty() }?.value?.filter(Char::isDigit) ?: ""
    }
}
