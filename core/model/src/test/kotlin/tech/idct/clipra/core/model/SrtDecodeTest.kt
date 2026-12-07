package tech.idct.clipra.core.model

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.charset.Charset

/**
 * Decoding an .srt file's bytes (#322): UTF-8, UTF-16 and the usual legacy single-byte
 * encoding of the phone's language, with or without a byte order mark.
 */
class SrtDecodeTest {
    private val windows1250 = Charset.forName("windows-1250")
    private val windows1252 = Charset.forName("windows-1252")

    private val plCue1 = "Zażółć gęślą jaźń"
    private val plCue2 = "Łódź, środa"
    private val enCue1 = "Café, naïve"
    private val enCue2 = "déjà vu"
    private val asciiCue1 = "Hello there"
    private val asciiCue2 = "and then the train"

    /** Two cues with Windows line ends, as Save .srt and real tools write. */
    private fun srtText(cue1: String, cue2: String): String =
        "1\r\n00:00:01,000 --> 00:00:02,000\r\n$cue1\r\n\r\n" +
            "2\r\n00:00:03,000 --> 00:00:04,000\r\n$cue2\r\n\r\n"

    /** Checks [bytes] decode to the exact [text], and that its cues read back as [cue1], [cue2]. */
    private fun assertDecodes(
        bytes: ByteArray,
        text: String,
        cue1: String,
        cue2: String,
        fallback: Charset,
    ) {
        val decoded = Srt.decode(bytes, fallback)
        assertEquals(text, decoded)
        assertEquals(listOf(cue1, cue2), Srt.read(decoded).map { it.text })
    }

    @Test
    fun utf8WithoutAMarkIsNeverReadAsTheLegacyFallback() {
        val text = srtText(plCue1, plCue2)
        assertDecodes(text.toByteArray(Charsets.UTF_8), text, plCue1, plCue2, windows1250)
    }

    @Test
    fun utf8WithAMark() {
        val text = srtText(plCue1, plCue2)
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            text.toByteArray(Charsets.UTF_8)
        assertDecodes(bytes, text, plCue1, plCue2, windows1250)
    }

    @Test
    fun utf16LeWithAMark() {
        val text = srtText(plCue1, plCue2)
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        assertDecodes(bytes, text, plCue1, plCue2, windows1250)
    }

    @Test
    fun utf16BeWithAMark() {
        val text = srtText(plCue1, plCue2)
        val bytes = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + text.toByteArray(Charsets.UTF_16BE)
        assertDecodes(bytes, text, plCue1, plCue2, windows1250)
    }

    @Test
    fun utf16LeWithoutAMarkPolishText() {
        val text = srtText(plCue1, plCue2)
        assertDecodes(text.toByteArray(Charsets.UTF_16LE), text, plCue1, plCue2, windows1250)
    }

    @Test
    fun windows1250WithThePolishFallback() {
        val text = srtText(plCue1, plCue2)
        assertDecodes(text.toByteArray(windows1250), text, plCue1, plCue2, windows1250)
    }

    @Test
    fun windows1252WithTheDefaultFallback() {
        val text = srtText(enCue1, enCue2)
        assertDecodes(text.toByteArray(windows1252), text, enCue1, enCue2, windows1252)
    }

    @Test
    fun utf16LeWithoutAMarkAsciiOnly() {
        val text = srtText(asciiCue1, asciiCue2)
        assertDecodes(text.toByteArray(Charsets.UTF_16LE), text, asciiCue1, asciiCue2, windows1250)
    }

    @Test
    fun utf16BeWithoutAMark() {
        val text = srtText(plCue1, plCue2)
        assertDecodes(text.toByteArray(Charsets.UTF_16BE), text, plCue1, plCue2, windows1250)
    }

    @Test
    fun utf8WithOneNulByteInsideACaptionIsStillReadAsUtf8() {
        val withNul = "Hel\u0000lo there"
        val text = srtText(withNul, asciiCue2)
        assertDecodes(text.toByteArray(Charsets.UTF_8), text, withNul, asciiCue2, windows1250)
    }

    @Test
    fun legacyCharsetFollowsTheLanguage() {
        assertEquals(windows1250, Srt.legacyCharset("pl"))
        assertEquals(windows1250, Srt.legacyCharset("cs"))
        assertEquals(windows1252, Srt.legacyCharset("en"))
        assertEquals(windows1252, Srt.legacyCharset("de"))
    }
}
