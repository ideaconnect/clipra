package tech.idct.clipra.core.model

import tech.idct.clipra.core.model.edit.captionsIn
import tech.idct.clipra.core.model.edit.shownCaptionLanguage
import tech.idct.clipra.core.model.edit.spokenCaptionLanguage
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

/** SubRip (.srt) captions (#46): what Save .srt writes and Import .srt reads. */
object Srt {
    /** One caption: when it shows on the timeline, and its text. */
    data class Cue(val startUs: Long, val endUs: Long, val text: String)

    /**
     * The captions shown as cues, in time order, with the words as typed: the language chosen
     * (#47), or the captions as heard when no caption layer shows.
     */
    fun cues(project: Project): List<Cue> = project
        .captionsIn(project.shownCaptionLanguage() ?: "")
        .filter { it.caption != null }
        .map { Cue(it.startUs, it.endUs, it.caption!!.text) }

    /**
     * The language of [cues] (ISO 639-1): the translation's, or the one the captions as heard
     * were spoken in; null when nothing says, as for captions imported from an .srt file.
     */
    fun language(project: Project): String? = project.shownCaptionLanguage()
        ?.takeIf { it.isNotEmpty() }
        ?: project.spokenCaptionLanguage()

    fun write(cues: List<Cue>): String = buildString {
        cues.forEachIndexed { i, cue ->
            append(i + 1).append('\n')
            append(time(cue.startUs)).append(" --> ").append(time(cue.endUs)).append('\n')
            append(cue.text.trim()).append("\n\n")
        }
    }

    /**
     * The cues of an .srt file's text, in time order. It reads what players accept too: a
     * leftover byte order mark character, Windows line ends, a full stop before the
     * milliseconds, missing numbers, and tags such as `<i>` or `{\an8}`, which are dropped.
     * Blocks it can't read are skipped. Import .srt decodes the file's bytes first, with
     * [decode]: UTF-8 with or without a byte order mark; UTF-16 with a mark, or recognised by
     * its NUL bytes; otherwise Windows-1250 when the phone's language is Polish or another
     * Central European language, and Windows-1252 for any other.
     */
    fun read(text: String): List<Cue> {
        val lines = text.removePrefix("﻿").replace("\r\n", "\n").replace('\r', '\n')
            .split('\n')
        val cues = mutableListOf<Cue>()
        var i = 0
        while (i < lines.size) {
            val match = TIMING.find(lines[i])
            if (match == null) {
                i++
                continue
            }
            val (from, to) = match.destructured
            val body = mutableListOf<String>()
            i++
            while (i < lines.size && lines[i].isNotBlank()) {
                // A missing blank line before the next cue's number and timing.
                if (TIMING.containsMatchIn(lines[i])) break
                if (i + 1 < lines.size && lines[i].trim().all { it.isDigit() } &&
                    TIMING.containsMatchIn(lines[i + 1])
                ) {
                    break
                }
                body += lines[i]
                i++
            }
            val start = parse(from)
            val end = parse(to)
            val words = body.joinToString(" ").replace(TAGS, "").trim()
            if (start != null && end != null && end > start && words.isNotEmpty()) {
                cues += Cue(start, end, words.replace(Regex("\\s+"), " "))
            }
        }
        return cues.sortedBy { it.startUs }
    }

    /**
     * [bytes] as text, in whichever encoding the file is written. A byte order mark picks
     * UTF-8, UTF-16LE or UTF-16BE, and is dropped from the returned text. Without one, bytes
     * that look like UTF-16 by where their NUL bytes fall are read as UTF-16LE or UTF-16BE;
     * otherwise strict UTF-8 (`CodingErrorAction.REPORT` for malformed and unmappable input),
     * and [fallback] only when that fails (see [legacyCharset]).
     */
    fun decode(bytes: ByteArray, fallback: Charset): String {
        val mark = byteOrderMark(bytes)
        if (mark != null) return String(bytes, mark.second, bytes.size - mark.second, mark.first)
        val utf16 = utf16WithoutMark(bytes)
        if (utf16 != null) return String(bytes, utf16)
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            String(bytes, fallback)
        }
    }

    /**
     * The legacy single-byte encoding Windows uses for .srt files in [language] (ISO 639-1,
     * the phone's first language): Windows-1250 for Polish and the other Central European
     * languages Windows reads with code page 1250, Windows-1252 for any other.
     */
    fun legacyCharset(language: String): Charset = if (language in CENTRAL_EUROPEAN) {
        Charset.forName("windows-1250")
    } else {
        Charset.forName("windows-1252")
    }

    /** UTF-8, UTF-16LE or UTF-16BE, with the mark's length, when [bytes] starts with one. */
    private fun byteOrderMark(bytes: ByteArray): Pair<Charset, Int>? = when {
        bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte() -> Charsets.UTF_8 to 3

        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() ->
            Charsets.UTF_16LE to 2

        bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() ->
            Charsets.UTF_16BE to 2

        else -> null
    }

    /**
     * UTF-16LE or UTF-16BE, told apart from every other encoding by where its NUL bytes fall:
     * ASCII text in UTF-16LE has a NUL at every odd byte index (the character's high byte),
     * UTF-16BE at every even one. Null when fewer than a quarter of those bytes are NUL.
     */
    private fun utf16WithoutMark(bytes: ByteArray): Charset? {
        var evenNuls = 0
        var oddNuls = 0
        for (i in bytes.indices) {
            if (bytes[i] != 0.toByte()) continue
            if (i % 2 == 0) evenNuls++ else oddNuls++
        }
        val evenCount = (bytes.size + 1) / 2
        val oddCount = bytes.size / 2
        return when {
            oddCount > 0 && oddNuls > evenNuls && oddNuls * 4 >= oddCount -> Charsets.UTF_16LE
            evenCount > 0 && evenNuls > oddNuls && evenNuls * 4 >= evenCount -> Charsets.UTF_16BE
            else -> null
        }
    }

    /** "00:00:06,000". */
    fun time(us: Long): String {
        val ms = us / 1_000
        return String.format(
            Locale.ROOT,
            "%02d:%02d:%02d,%03d",
            ms / 3_600_000,
            ms / 60_000 % 60,
            ms / 1_000 % 60,
            ms % 1_000,
        )
    }

    private fun parse(value: String): Long? {
        val parts = TIME.matchEntire(value.trim())?.destructured ?: return null
        val (h, m, s, frac) = parts
        val ms = frac.padEnd(3, '0').take(3).toLong()
        return ((h.toLong() * 3_600 + m.toLong() * 60 + s.toLong()) * 1_000 + ms) * 1_000
    }

    private const val CLOCK = """\d{1,2}:\d{2}:\d{2}[,.]\d{1,3}"""
    private val TIMING = Regex("""($CLOCK)\s*-->\s*($CLOCK)""")
    private val TIME = Regex("""(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})""")
    private val TAGS = Regex("""<[^>]*>|\{\\[^}]*\}""")

    /** Languages Windows reads and writes legacy single-byte text in code page 1250. */
    private val CENTRAL_EUROPEAN = setOf("pl", "cs", "sk", "hu", "sl", "hr", "bs", "ro", "sq")
}
