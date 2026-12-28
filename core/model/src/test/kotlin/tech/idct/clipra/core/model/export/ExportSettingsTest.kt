package tech.idct.clipra.core.model.export

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.idct.clipra.core.model.AspectRatio
import tech.idct.clipra.core.model.Format
import tech.idct.clipra.core.model.FrameRate
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.ProjectJson
import tech.idct.clipra.core.model.Resolution
import tech.idct.clipra.core.model.Size
import java.util.Locale

/** The size estimate of design/canvas/Export.dc.html. */
class ExportSettingsTest {
    @Test
    fun theDesignsDefaultIs12MbpsAnd64MbFor42Seconds() {
        val settings = ExportSettings()
        assertEquals(12.0, settings.videoMbps, 0.0001)
        assertEquals("~64.3", formatEstimate(settings.estimatedMegabytes(42_000_000), Locale.US))
    }

    @Test
    fun theDesigns4kHevcHighState() {
        // 45 × 0.6 (HEVC) × 1.6 (High) = 43.2 Mbps; 42 s gives 226.8 + 1.3 = 228 MB.
        val settings =
            ExportSettings(
                resolution = Resolution.UHD,
                codec = VideoCodec.HEVC,
                quality = ExportQuality.High,
            )
        assertEquals(43.2, settings.videoMbps, 0.0001)
        assertEquals("~228", formatEstimate(settings.estimatedMegabytes(42_000_000), Locale.US))
    }

    @Test
    fun framesAbove30AndCodecsScaleTheBitrate() {
        assertEquals(18.0, ExportSettings(frameRate = FrameRate.Fps60).videoMbps, 0.0001)
        assertEquals(12.0, ExportSettings(frameRate = FrameRate.Fps30).videoMbps, 0.0001)
        assertEquals(6.0, ExportSettings(codec = VideoCodec.AV1).videoMbps, 0.0001)
        assertEquals(
            4.5,
            ExportSettings(resolution = Resolution.HD, quality = ExportQuality.Smaller).videoMbps,
            0.0001,
        )
        assertEquals(12_000_000, ExportSettings().videoBitrate)
    }

    @Test
    fun theOutputKeepsTheProjectRatio() {
        val project =
            Project(id = "p", name = "p", format = Format(ratio = AspectRatio.Landscape16x9))
        assertEquals(
            Size(3840, 2160),
            ExportSettings(resolution = Resolution.UHD).outputSize(project),
        )
        assertEquals(
            Size(1280, 720),
            ExportSettings(resolution = Resolution.HD).outputSize(project),
        )
    }

    @Test
    fun settingsStartFromTheProject() {
        val settings = ExportSettings.forProject(
            Format(resolution = Resolution.QHD, frameRate = FrameRate.Fps24),
        )
        assertEquals(Resolution.QHD, settings.resolution)
        assertEquals(FrameRate.Fps24, settings.frameRate)
    }

    @Test
    fun aCustomBitrateTakesThePlaceOfThePresetOne() {
        // The preset under it: 45 × 1.5 (60 fps) × 1 (Recommended) × 0.5 (AV1) = 33.75 Mbps.
        val settings = ExportSettings(
            resolution = Resolution.UHD,
            frameRate = FrameRate.Fps60,
            codec = VideoCodec.AV1,
            customMbps = 30.0,
        )
        assertEquals(30.0, settings.videoMbps, 0.0)
        assertEquals(30_000_000, settings.videoBitrate)
        // 30 × 42 / 8 = 157.5, plus 1.3 MB of audio.
        assertEquals("~159", formatEstimate(settings.estimatedMegabytes(42_000_000), Locale.US))
        assertEquals(33.75, settings.presetMbps, 0.0)
        assertEquals(33.75, settings.copy(customMbps = null).videoMbps, 0.0)
    }

    @Test
    fun aCustomBitrateIsHeldWithin05And200() {
        assertEquals(0.5, ExportSettings(customMbps = 0.1).videoMbps, 0.0)
        assertEquals(200.0, ExportSettings(customMbps = 900.0).videoMbps, 0.0)
        assertEquals(0.5, ExportSettings(customMbps = Double.NEGATIVE_INFINITY).videoMbps, 0.0)
        assertEquals(200.0, ExportSettings(customMbps = Double.POSITIVE_INFINITY).videoMbps, 0.0)
        assertEquals(35.5, ExportSettings(customMbps = 35.5).videoMbps, 0.0)
    }

    @Test
    fun aNanCustomBitrateGivesTheLeastAndDoesNotThrow() {
        val settings = ExportSettings(customMbps = Double.NaN)
        assertEquals(0.5, settings.videoMbps, 0.0)
        assertEquals(500_000, settings.videoBitrate)
        assertEquals(0.5, ExportSettings.custom(Double.NaN), 0.0)
    }

    /** The desktop's export settings of a project, with its custom bitrate (#333). */
    private val desktopBlock = """
        {
          "resolution": "UHD",
          "frameRate": "Fps60",
          "codec": "AV1",
          "quality": "Recommended",
          "customMbps": 25.0,
          "captions": "BurnIn",
          "extras": [],
          "coverUs": 0
        }
    """.trimIndent()

    /** A project document whose export settings are [block]. */
    private fun documentWith(block: String): String {
        val document = Json.parseToJsonElement(ProjectJson().encode(Project(id = "p", name = "p")))
        return JsonObject(
            document.jsonObject + ("exportSettings" to Json.parseToJsonElement(block)),
        ).toString()
    }

    private fun exportSettingsOf(text: String): JsonObject =
        Json.parseToJsonElement(text).jsonObject.getValue("exportSettings").jsonObject

    @Test
    fun theDesktopsCustomBitrateReadsAndWritesBackUnchanged() {
        val json = ProjectJson()
        val project = json.decode(documentWith(desktopBlock))
        assertEquals(25.0, project.exportSettings?.customMbps)
        assertEquals(25.0, project.exportSettings!!.videoMbps, 0.0)
        val written = json.encode(project)
        // Unchanged but for the sound file's settings (#523), which that desktop didn't have yet.
        val sound = Json.parseToJsonElement("""{"soundFormat":"Wav","soundRate":48000}""")
        assertEquals(
            Json.parseToJsonElement(desktopBlock).jsonObject + sound.jsonObject,
            exportSettingsOf(written).toMap(),
        )
        // A whole number is written as the desktop writes it.
        assertTrue(written, "\"customMbps\":25.0" in written)
    }

    @Test
    fun aPresetIsWrittenWithoutACustomBitrate() {
        val written = ProjectJson().encode(
            Project(id = "p", name = "p", exportSettings = ExportSettings()),
        )
        val block = exportSettingsOf(written)
        assertEquals("Recommended", block.getValue("quality").jsonPrimitive.content)
        assertFalse(block.toString(), "customMbps" in block)
    }

    @Test
    fun aCustomBitrateOutOfRangeIsKeptAsStored() {
        val json = ProjectJson()
        val project = json.decode(documentWith(desktopBlock.replace("25.0", "1000.0")))
        assertEquals(1000.0, project.exportSettings?.customMbps)
        assertEquals(200.0, project.exportSettings!!.videoMbps, 0.0)
        val block = exportSettingsOf(json.encode(project))
        assertEquals("1000.0", block.getValue("customMbps").jsonPrimitive.content)
    }
}
