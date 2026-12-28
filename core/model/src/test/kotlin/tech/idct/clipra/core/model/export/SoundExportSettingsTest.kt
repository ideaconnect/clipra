package tech.idct.clipra.core.model.export

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import tech.idct.clipra.core.model.CaptionSpec
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.ProjectJson
import tech.idct.clipra.core.model.Word
import java.util.Locale

/** The sound file's settings (#523): the desktop stores them under the same names. */
class SoundExportSettingsTest {
    @Test
    fun aSoundIsWavAt48KilohertzUnlessChosenOtherwise() {
        assertEquals(SoundFormat.Wav, ExportSettings().soundFormat)
        assertEquals(48_000, ExportSettings().soundRate)
    }

    /** Sample rate × 4 bytes × duration: 42 s are 8.1 MB at 48 kHz and 7.4 MB at 44.1 kHz. */
    @Test
    fun theEstimateIsTheSizeOfTheSamples() {
        fun megabytes(rate: Int) = ExportSettings(soundRate = rate)
            .estimatedSoundMegabytes(42_000_000)
        assertEquals(8.064, megabytes(48_000), 1e-9)
        assertEquals("~8.1", formatEstimate(megabytes(48_000), Locale.US))
        assertEquals(7.4088, megabytes(44_100), 1e-9)
        assertEquals(1.536, ExportSettings().soundMbps, 1e-9)
    }

    @Test
    fun aProjectFromBeforeReadsWithTheDefaults() {
        val old = """{"resolution":"UHD","codec":"HEVC","captions":"Off"}"""
        val settings = read(old)
        assertEquals(SoundFormat.Wav, settings.soundFormat)
        assertEquals(48_000, settings.soundRate)
        assertEquals(VideoCodec.HEVC, settings.codec)
    }

    /**
     * A project that asks for MP3, or for a rate this version doesn't offer, opens and keeps what
     * it says. Only the export falls back.
     */
    @Test
    fun whatCantBeWrittenYetIsKeptAndExportsAsWav() {
        val mp3 = read("""{"soundFormat":"Mp3","soundRate":96000}""")
        assertEquals(SoundFormat.Mp3, mp3.soundFormat)
        assertEquals(96_000, mp3.soundRate)
        val written = write(mp3)
        assertEquals("Mp3", written.getValue("soundFormat").jsonPrimitive.content)
        assertEquals("96000", written.getValue("soundRate").jsonPrimitive.content)

        val exported = mp3.withWritableSound()
        assertEquals(SoundFormat.Wav, exported.soundFormat)
        assertEquals(48_000, exported.soundRate)
        // What can be written stays as chosen, and so does everything else.
        val chosen = ExportSettings(quality = ExportQuality.High, soundRate = 44_100)
        assertEquals(chosen, chosen.withWritableSound())
    }

    /** Next to a sound file only the project is saved, whatever a video export had chosen. */
    @Test
    fun onlyTheProjectIsSavedNextToASound() {
        val music = MediaAsset("music", "content://1", MediaKind.Audio, hasAudio = true)
        val clip = Clip("a", ClipType.Audio, 0, 1_000_000, MediaRef("music", 0, 1_000_000))
        val words = CaptionSpec(listOf(Word("Lisbon", 0, 1_000_000)))
        val caption = Clip("c", ClipType.Caption, 0, 1_000_000, caption = words)
        val sound = Project(
            id = "p",
            name = "p",
            media = listOf(music),
            layers = listOf(
                Layer("L1", clips = listOf(clip)),
                Layer("L2", hidden = true, clips = listOf(caption)),
            ),
        )
        val everything = ExportSettings(
            captions = CaptionMode.Srt,
            extras = ExportExtra.entries.toSet(),
        )
        assertEquals(setOf(ExportExtra.Project), everything.savedExtras(sound))
        assertEquals(
            emptySet<ExportExtra>(),
            ExportSettings(captions = CaptionMode.Srt).savedExtras(sound),
        )
    }

    private fun read(block: String): ExportSettings {
        val document = Json.parseToJsonElement(ProjectJson().encode(Project(id = "p", name = "p")))
        val withBlock = document.jsonObject + ("exportSettings" to Json.parseToJsonElement(block))
        return ProjectJson().decode(JsonObject(withBlock).toString()).exportSettings!!
    }

    private fun write(settings: ExportSettings): JsonObject {
        val text = ProjectJson().encode(Project(id = "p", name = "p", exportSettings = settings))
        return Json.parseToJsonElement(text).jsonObject.getValue("exportSettings").jsonObject
    }
}
