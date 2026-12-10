package tech.idct.clipra.core.engine.media

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.channels.FileChannel
import java.time.ZoneId

/** The dates that describe a missing file (#216), as phones write them into media. */
class MediaInspectorTest {
    @Test
    fun aVideosContainerDateIsInUtc() {
        // 2026-11-05 14:30:00 UTC.
        assertEquals(1_793_889_000_000, MediaInspector.containerDate("20261105T143000.000Z"))
        assertEquals(1_793_889_000_000, MediaInspector.containerDate("20261105T143000Z"))
    }

    @Test
    fun aDateThatWasNeverSetIsUnknown() {
        assertEquals(0L, MediaInspector.containerDate(null))
        assertEquals(0L, MediaInspector.containerDate(""))
        // The MP4 zero, and Unix's.
        assertEquals(0L, MediaInspector.containerDate("19040101T000000.000Z"))
        assertEquals(0L, MediaInspector.containerDate("19700101T000000.000Z"))
        assertEquals(0L, MediaInspector.containerDate("not a date"))
        assertEquals(0L, MediaInspector.exifDate("0000:00:00 00:00:00", null))
        assertEquals(0L, MediaInspector.exifDate(null, null))
    }

    @Test
    fun aPhotosExifDateIsLocalTimeUnlessItHasAnOffset() {
        val warsaw = ZoneId.of("Europe/Warsaw")
        // 14:30 in Warsaw in November is 13:30 UTC.
        assertEquals(
            1_793_885_400_000,
            MediaInspector.exifDate("2026:11:05 14:30:00", null, warsaw),
        )
        // With the offset the camera wrote, the zone doesn't matter.
        assertEquals(
            1_793_889_000_000,
            MediaInspector.exifDate("2026:11:05 15:30:00", "+01:00", ZoneId.of("Asia/Tokyo")),
        )
        // A broken offset falls back to the zone.
        assertEquals(
            1_793_885_400_000,
            MediaInspector.exifDate("2026:11:05 14:30:00", "local", warsaw),
        )
    }

    /**
     * The media id is the same on Clipra Desktop (#339): these are the fingerprints its
     * `clipra-media` `fingerprint_reader` gives the same bytes, so a project relinks its media by
     * fingerprint on either side. The large file is the tram video of `desktop-night-tram.json`
     * (`core:data`): three megabytes and 123 bytes, byte i being (i * 31 + 7) % 251.
     */
    @Test
    fun theFingerprintIsTheDesktops() {
        assertEquals(
            "536c6b3f89e47523b5a0212c9d83d80642920ebf863f8a6d8737de18aeda0b96",
            fingerprint("hello".toByteArray()),
        )
        val tram = ByteArray((3 shl 20) + 123) { ((it * 31 + 7) % 251).toByte() }
        assertEquals(
            "5da8c3c3b345dea82b32236150c8894d2036912181cbae24241dc88f0e28d985",
            fingerprint(tram),
        )
    }

    private fun fingerprint(bytes: ByteArray): String {
        val file = File.createTempFile("media", ".bin").apply {
            deleteOnExit()
            writeBytes(bytes)
        }
        return try {
            FileChannel.open(file.toPath()).use { MediaInspector.fingerprint(it, file.length()) }
        } finally {
            file.delete()
        }
    }
}
