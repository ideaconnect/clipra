package tech.idct.clipra.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.idct.clipra.core.model.edit.DeleteClip
import tech.idct.clipra.core.model.edit.EditHistory
import tech.idct.clipra.core.model.edit.ExtractAudio
import tech.idct.clipra.core.model.edit.UnlinkClip

/** When a project is only sound, so that Export makes a sound file of it (#523). */
class SoundOnlyTest {
    private val sec = 1_000_000L

    private val tram = MediaAsset("tram", "content://1", MediaKind.Video, hasAudio = true)
    private val silent = MediaAsset("silent", "content://2", MediaKind.Video)
    private val stamp = MediaAsset("stamp", "content://3", MediaKind.Photo)
    private val fado = MediaAsset("fado", "content://4", MediaKind.Audio, hasAudio = true)

    private fun clip(type: ClipType, media: MediaAsset? = null) = Clip(
        id = "$type ${media?.id}",
        type = type,
        startUs = 0,
        durationUs = 4 * sec,
        source = media?.let { MediaRef(it.id, 0, 4 * sec) },
        text = TextSpec("Lisbon").takeIf { type == ClipType.Text || type == ClipType.TextCard },
        caption = CaptionSpec(listOf(Word("Lisbon", 0, sec))).takeIf { type == ClipType.Caption },
    )

    private val music = clip(ClipType.Audio, fado)

    private fun project(vararg layers: Layer) = Project(
        id = "lisbon",
        name = "Lisbon weekend",
        media = listOf(tram, silent, stamp, fado),
        layers = layers.toList(),
    )

    /** The issue's own way there: import a video, detach its sound, unlink them, remove it. */
    @Test
    fun aVideosDetachedSoundIsAloneOnceTheVideoIsRemoved() {
        val video = clip(ClipType.Video, tram)
        val history = EditHistory(project(Layer("L1", clips = listOf(video))))
        assertFalse("imported", history.project.isSoundOnly)

        history.apply(ExtractAudio(video.id))
        assertFalse("detached", history.project.isSoundOnly)
        history.apply(UnlinkClip(video.id))
        assertFalse("unlinked", history.project.isSoundOnly)
        history.apply(DeleteClip(video.id))
        assertTrue("video removed", history.project.isSoundOnly)

        history.undo()
        assertFalse("video back", history.project.isSoundOnly)
        history.redo()
        assertTrue("removed again", history.project.isSoundOnly)
    }

    @Test
    fun onlyWhatIsDrawnMakesItAVideo() {
        val rows = listOf(
            "a hidden video that plays its sound" to true to
                project(Layer("L1", hidden = true, clips = listOf(clip(ClipType.Video, tram)))),
            "a hidden photo over music" to true to project(
                Layer("L1", clips = listOf(music)),
                Layer("L2", hidden = true, clips = listOf(clip(ClipType.Photo, stamp))),
            ),
            "an adjustment over music" to true to withMusic(clip(ClipType.Adjustment)),
            "a caption over music" to false to withMusic(clip(ClipType.Caption)),
            "a text over music" to false to withMusic(clip(ClipType.Text)),
            "a text card over music" to false to withMusic(clip(ClipType.TextCard)),
            "a photo over music" to false to withMusic(clip(ClipType.Photo, stamp)),
            "a silent video over music" to false to withMusic(clip(ClipType.Video, silent)),
        )
        for ((row, project) in rows) assertEquals(row.first, row.second, project.isSoundOnly)
    }

    /** The clips `CompositionFactory.audioSequence` leaves out of the mix count as no sound. */
    @Test
    fun withNothingToHearItIsNoSound() {
        val turnedDown = music.copy(audio = AudioSettings(volume = 0f))
        val held = music.copy(speed = Speed(rate = 0.0))
        val ramped = music.copy(speed = Speed(rate = 0.0, ramp = SpeedCurve.CUSTOM))
        val gone = music.copy(source = MediaRef("gone", 0, 4 * sec))
        val rows = listOf(
            "music" to true to project(Layer("L1", clips = listOf(music))),
            "a muted layer" to false to project(Layer("L1", muted = true, clips = listOf(music))),
            "volume 0" to false to project(Layer("L1", clips = listOf(turnedDown))),
            "a held sound" to false to project(Layer("L1", clips = listOf(held))),
            "a ramp" to true to project(Layer("L1", clips = listOf(ramped))),
            "media not in the project" to false to project(Layer("L1", clips = listOf(gone))),
            "a hidden video without sound" to false to
                project(Layer("L1", hidden = true, clips = listOf(clip(ClipType.Video, silent)))),
            "nothing at all" to false to project(Layer("L1")),
            "one of two sounds heard" to true to project(
                Layer("L1", muted = true, clips = listOf(music)),
                Layer("L2", clips = listOf(music.copy(id = "again"))),
            ),
        )
        for ((row, project) in rows) assertEquals(row.first, row.second, project.isSoundOnly)
    }

    private fun withMusic(clip: Clip) =
        project(Layer("L1", clips = listOf(music)), Layer("L2", clips = listOf(clip)))
}
