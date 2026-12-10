package tech.idct.clipra.core.model.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.idct.clipra.core.model.CaptionSpec
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.LinkGroup
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Speed
import tech.idct.clipra.core.model.Word
import tech.idct.clipra.core.model.mediaTimeAt

/** Detached sound (#41): the sound taken off a video stays in sync with it through edits. */
class DetachedSoundTest {
    private val sec = 1_000_000L

    private fun ids(vararg values: String): () -> String {
        val queue = ArrayDeque(values.toList())
        return { queue.removeFirst() }
    }

    // L1: "intro" (0-2 s) then "street" (2-8 s, media 1-7 s). L2: music at 0-1 s and 9-10 s.
    private val project = Project(
        id = "p",
        name = "Detach",
        media = listOf(
            MediaAsset("i", "content://i", MediaKind.Video, durationUs = 2 * sec, hasAudio = true),
            MediaAsset("s", "content://s", MediaKind.Video, durationUs = 10 * sec, hasAudio = true),
            MediaAsset("m", "content://m", MediaKind.Audio, durationUs = 10 * sec),
        ),
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    video("intro", 0, MediaRef("i", 0, 2 * sec)),
                    video("street", 2 * sec, MediaRef("s", 1 * sec, 7 * sec)),
                ),
            ),
            Layer("L2", clips = listOf(music("song", 0), music("outro", 9 * sec))),
        ),
    )

    /** "street" with its sound detached onto L2 as "sound". */
    private val detached = ExtractAudio("street", ids("sound", "g")).apply(project)

    /** [text] from [fromUs] to [toUs] after its caption's start. */
    private fun word(text: String, fromUs: Long, toUs: Long) = Word(text, fromUs, toUs)

    private fun caption(id: String, startUs: Long, endUs: Long, vararg words: Word) = Clip(
        id = id,
        type = ClipType.Caption,
        startUs = startUs,
        durationUs = endUs - startUs,
        caption = CaptionSpec(words.toList()),
    )

    // Auto captions from "sound" (Listen to: Voiceover, #331), linked to it, not to "street": L3
    // holds cap1 (2-4 s), cap2 (4-6 s) and cap3 (6-8 s), each with one word per half.
    private val withCaptions = detached.copy(
        layers = detached.layers + Layer(
            "L3",
            clips = listOf(
                caption(
                    "cap1",
                    2 * sec,
                    4 * sec,
                    word("a", 0, 1 * sec),
                    word("b", 1 * sec, 2 * sec),
                ),
                caption(
                    "cap2",
                    4 * sec,
                    6 * sec,
                    word("c", 0, 1 * sec),
                    word("d", 1 * sec, 2 * sec),
                ),
                caption(
                    "cap3",
                    6 * sec,
                    8 * sec,
                    word("e", 0, 1 * sec),
                    word("f", 1 * sec, 2 * sec),
                ),
            ),
        ),
        links = detached.links + LinkGroup("gc", listOf("sound", "cap1", "cap2", "cap3")),
    )

    private fun video(id: String, start: Long, media: MediaRef) = Clip(
        id = id,
        type = ClipType.Video,
        startUs = start,
        durationUs = media.outPointUs - media.inPointUs,
        source = media,
    )

    private fun music(id: String, start: Long) = Clip(
        id = id,
        type = ClipType.Audio,
        startUs = start,
        durationUs = 1 * sec,
        source = MediaRef("m", 0, 1 * sec),
    )

    private fun Project.clip(id: String) = findClip(id)!!.second

    private fun Project.layerOf(id: String) = findClip(id)!!.first.id

    private fun Project.without(id: String) = copy(
        layers = layers.map { layer -> layer.copy(clips = layer.clips.filter { it.id != id }) },
    )

    private fun applyAndCheckInverse(command: EditCommand, from: Project = detached): Project {
        val history = EditHistory(from)
        val edited = history.apply(command)
        assertEquals(from, history.undo())
        assertEquals(edited, history.redo())
        return edited
    }

    // The mirror of withCaptions: the captions are linked to "street" directly (as Auto captions
    // from the video would be), and the sound is detached afterwards, so "street" reaches them
    // both directly and through "sound" (#352).
    private val mirrorCaptions = ExtractAudio("street", ids("sound", "g")).apply(
        project.copy(
            layers = project.layers + Layer(
                "L3",
                clips = listOf(
                    caption(
                        "cap1",
                        2 * sec,
                        4 * sec,
                        word("a", 0, 1 * sec),
                        word(
                            "b",
                            1 * sec,
                            2 * sec,
                        ),
                    ),
                    caption(
                        "cap2",
                        4 * sec,
                        6 * sec,
                        word("c", 0, 1 * sec),
                        word(
                            "d",
                            1 * sec,
                            2 * sec,
                        ),
                    ),
                    caption(
                        "cap3",
                        6 * sec,
                        8 * sec,
                        word("e", 0, 1 * sec),
                        word(
                            "f",
                            1 * sec,
                            2 * sec,
                        ),
                    ),
                ),
            ),
            links = project.links + LinkGroup("gc", listOf("street", "cap1", "cap2", "cap3")),
        ),
    )

    /** Every caption word's absolute start on the timeline, by its text. */
    private fun Project.wordStarts(): Map<String, Long> = layers.flatMap { it.clips }
        .flatMap { clip ->
            clip.caption?.words.orEmpty().map { it.text to clip.startUs + it.startUs }
        }
        .toMap()

    /** At [atUs] on the timeline, the picture and the sound play the same moment of the media. */
    private fun Project.assertInSync(videoId: String, soundId: String, atUs: Long) {
        val video = clip(videoId)
        val sound = clip(soundId)
        assertTrue("$videoId plays at $atUs", video.contains(atUs))
        assertTrue("$soundId plays at $atUs", sound.contains(atUs))
        assertEquals(
            video.mediaTimeAt(atUs - video.startUs),
            sound.mediaTimeAt(atUs - sound.startUs),
        )
    }

    @Test
    fun theSoundLandsOnAFreeLayerLinked() {
        assertEquals("L2", detached.layerOf("sound"))
        assertEquals(setOf("sound"), detached.linkedPartners("street"))
        assertEquals(0f, detached.clip("street").audio.volume)
        for (at in listOf(2 * sec, 5 * sec, 8 * sec - 1)) {
            detached.assertInSync("street", "sound", at)
        }
    }

    @Test
    fun movesSplitsAndRippleDeletesTakeTheSoundAlong() {
        val moved = applyAndCheckInverse(MoveClip("street", 2_500_000))
        assertEquals(2_500_000L, moved.clip("sound").startUs)
        moved.assertInSync("street", "sound", 4 * sec)

        val split =
            applyAndCheckInverse(SplitClip("street", 5 * sec, ids("street-2", "sound-2", "g2")))
        assertEquals(setOf("sound-2"), split.linkedPartners("street-2"))
        split.assertInSync("street", "sound", 4 * sec)
        split.assertInSync("street-2", "sound-2", 6 * sec)

        // With the music at 0-1 s out of the way, as the sound moves there.
        assertThrows(EditRejected::class.java) { DeleteClip("intro").apply(split) }
        val closed = applyAndCheckInverse(DeleteClip("intro"), split.without("song"))
        assertEquals(0L, closed.clip("street").startUs)
        assertEquals(0L, closed.clip("sound").startUs)
        closed.assertInSync("street-2", "sound-2", 4 * sec)
    }

    /**
     * A caption made from the sound, not from the video, reaches "street" only through "sound":
     * the cut must look past the split clip's own partners to find it (#331).
     */
    @Test
    fun aCaptionReachedOnlyThroughTheSoundJoinsTheRightPartsOnAPlainSplit() {
        val edited = applyAndCheckInverse(
            SplitClip("street", 5 * sec, ids("street-2", "sound-2", "g2")),
            withCaptions,
        )
        assertEquals(setOf("cap3", "sound-2"), edited.linkedPartners("street-2"))
        assertEquals(setOf("cap1", "cap2", "street"), edited.linkedPartners("sound"))
    }

    @Test
    fun trimsKeepTheSoundInSync() {
        val trimmed = applyAndCheckInverse(TrimClip("street", Edge.Start, 3 * sec))
        // The sound keeps playing from 2 s: an L cut, still in sync where both play.
        assertEquals(2 * sec, trimmed.clip("sound").startUs)
        trimmed.assertInSync("street", "sound", 4 * sec)

        val longer = applyAndCheckInverse(TrimClip("sound", Edge.Start, 1_500_000))
        assertEquals(2 * sec, longer.clip("street").startUs)
        longer.assertInSync("street", "sound", 3 * sec)
    }

    @Test
    fun aSpeedChangeKeepsTheSoundInStep() {
        val fast = applyAndCheckInverse(SetSpeed("street", Speed(rate = 2.0)))
        assertEquals(Speed(rate = 2.0), fast.clip("sound").speed)
        assertEquals(3 * sec, fast.clip("sound").durationUs)
        for (at in listOf(2 * sec, 3 * sec, 5 * sec - 1)) fast.assertInSync("street", "sound", at)
        // The music after the sound closes up with it.
        assertEquals(6 * sec, fast.clip("outro").startUs)

        // Slower from the sound's side: the picture follows, and the music makes room.
        val slow = applyAndCheckInverse(SetSpeed("sound", Speed(rate = 0.5)))
        assertEquals(12 * sec, slow.clip("street").durationUs)
        assertEquals(15 * sec, slow.clip("outro").startUs)
        for (at in listOf(3 * sec, 9 * sec, 13 * sec)) slow.assertInSync("street", "sound", at)

        val ramp = applyAndCheckInverse(SetSpeed("street", Speed(ramp = "hero")))
        assertEquals(ramp.clip("street").durationUs, ramp.clip("sound").durationUs)
        for (at in listOf(3 * sec, 4 * sec, 6 * sec)) ramp.assertInSync("street", "sound", at)
    }

    @Test
    fun aSoundTrimmedApartKeepsItsOwnSpeed() {
        val lCut = TrimClip("sound", Edge.End, 9 * sec).apply(detached.without("outro"))
        val fast = SetSpeed("street", Speed(rate = 2.0)).apply(lCut)
        assertEquals(Speed(), fast.clip("sound").speed)
        assertEquals(7 * sec, fast.clip("sound").durationUs)
    }

    @Test
    fun aFreezeFrameHoldsTheSoundToo() {
        val frozen = applyAndCheckInverse(
            FreezeFrame("street", 4 * sec, 1 * sec, ids("street-2", "sound-2", "g2", "still")),
        )
        // Silent while the frame holds, then the rest of the sound with the rest of the picture.
        assertEquals(2 * sec, frozen.clip("sound").durationUs)
        assertEquals(5 * sec, frozen.clip("sound-2").startUs)
        assertEquals(setOf("sound-2"), frozen.linkedPartners("street-2"))
        frozen.assertInSync("street", "sound", 3 * sec)
        frozen.assertInSync("street-2", "sound-2", 7 * sec)
        assertEquals(10 * sec, frozen.clip("outro").startUs)
    }

    /**
     * A freeze frame cuts the sound's own captions too, not only "street" and "sound" (#331):
     * the caption across the cut splits, the one after it waits with the moved parts, and the
     * one before it stays where it was.
     */
    @Test
    fun aFreezeFrameCutsTheSoundsOwnCaptionsToo() {
        val frozen = applyAndCheckInverse(
            FreezeFrame(
                "street",
                5 * sec,
                1 * sec,
                ids("street-2", "sound-2", "cap2-2", "g2", "still"),
            ),
            withCaptions,
        )
        assertEquals(2 * sec, frozen.clip("cap1").startUs)
        assertEquals(5 * sec, frozen.clip("cap2").endUs)
        assertEquals(6 * sec, frozen.clip("cap2-2").startUs)
        assertEquals(7 * sec, frozen.clip("cap3").startUs)
        assertEquals(setOf("cap2-2", "cap3", "sound-2"), frozen.linkedPartners("street-2"))
        frozen.assertInSync("street-2", "sound-2", 7 * sec)
    }

    @Test
    fun aFreezeFrameHoldsASoundTrimmedApartToo() {
        // Trimmed apart: the sound comes in at 3 s, a second after the picture, out of step.
        val apart = TrimClip("sound", Edge.Start, 3 * sec).apply(detached)
        val frozen = applyAndCheckInverse(
            FreezeFrame("street", 4 * sec, 1 * sec, ids("street-2", "sound-2", "g2", "still")),
            apart,
        )
        // It waits while the frame holds, and plays on in sync (#306).
        assertEquals(1 * sec, frozen.clip("sound").durationUs)
        assertEquals(5 * sec, frozen.clip("sound-2").startUs)
        assertEquals(setOf("sound-2"), frozen.linkedPartners("street-2"))
        frozen.assertInSync("street-2", "sound-2", 7 * sec)
        // The rest of its layer stays: only a sound in step takes its layer along.
        assertEquals(9 * sec, frozen.clip("outro").startUs)
    }

    @Test
    fun aSoundTakesTheFirstFreeLayerAtItsTime() {
        val voice = music("voice", 500_000).copy(durationUs = 2 * sec)
        // L2 has music at 0-1 s, so the voiceover goes on a new layer on top.
        val added = applyAndCheckInverse(AddSound(voice, ids("L3")), project)
        assertEquals("L3", added.layerOf("voice"))

        // At 1-3 s, L2 is free.
        val later = AddSound(voice.copy(id = "later", startUs = 1 * sec), ids("L4")).apply(added)
        assertEquals("L2", later.layerOf("later"))

        // A locked layer is passed over.
        val locked = SetLayerLocked("L2", true).apply(added)
        val skipped = AddSound(voice.copy(id = "later", startUs = 9 * sec), ids("L4")).apply(locked)
        assertEquals("L3", skipped.layerOf("later"))
    }

    // Captions made from a detached sound are linked to the sound, not to the video, so a
    // command that only carried a clip's direct partners along left them behind (#352). These
    // check that every command reaches the whole chain: the video, through the sound, to its
    // captions.

    @Test
    fun movingTheVideoTakesTheSoundsCaptionsAlong() {
        val moved = applyAndCheckInverse(MoveClip("street", 3 * sec), withCaptions)
        assertEquals(
            mapOf(
                "a" to 3 * sec,
                "b" to 4 * sec,
                "c" to 5 * sec,
                "d" to 6 * sec,
                "e" to 7 * sec,
                "f" to 8 * sec,
            ),
            moved.wordStarts(),
        )
    }

    @Test
    fun rippleDeletingAnEarlierClipTakesTheSoundsCaptionsAlong() {
        val edited = applyAndCheckInverse(DeleteClip("intro"), withCaptions.without("song"))
        assertEquals(
            mapOf(
                "a" to 0L,
                "b" to 1 * sec,
                "c" to 2 * sec,
                "d" to 3 * sec,
                "e" to 4 * sec,
                "f" to 5 * sec,
            ),
            edited.wordStarts(),
        )
    }

    @Test
    fun deletingTheVideoDeletesTheSoundsCaptionsToo() {
        val edited = applyAndCheckInverse(DeleteClip("street"), withCaptions)
        assertTrue(edited.layers.flatMap { it.clips }.none { it.type == ClipType.Caption })
        assertTrue(edited.links.isEmpty())
    }

    @Test
    fun cutLeftSplitsTheSoundsCaptionsAtTheCutToo() {
        val cutLeft = applyAndCheckInverse(
            CutClip(
                "street",
                5 * sec,
                Edge.Start,
                newId = ids("street-2", "sound-2", "cap2-2", "g2"),
            ),
            withCaptions,
        )
        assertEquals(mapOf("d" to 2 * sec, "e" to 3 * sec, "f" to 4 * sec), cutLeft.wordStarts())
    }

    @Test
    fun cutRightSplitsTheSoundsCaptionsAtTheCutToo() {
        val cutRight = applyAndCheckInverse(
            CutClip(
                "street",
                5 * sec,
                Edge.End,
                newId = ids("street-2", "sound-2", "cap2-2", "g2"),
            ),
            withCaptions,
        )
        assertEquals(mapOf("a" to 2 * sec, "b" to 3 * sec, "c" to 4 * sec), cutRight.wordStarts())
    }

    @Test
    fun aSpeedChangeRipplesTheSoundsCaptionsToo() {
        val fast = applyAndCheckInverse(
            SetSpeed("intro", Speed(rate = 2.0)),
            withCaptions.without("song"),
        )
        assertEquals(
            mapOf(
                "a" to 1 * sec,
                "b" to 2 * sec,
                "c" to 3 * sec,
                "d" to 4 * sec,
                "e" to 5 * sec,
                "f" to 6 * sec,
            ),
            fast.wordStarts(),
        )
    }

    @Test
    fun aFreezeFrameMovesTheSoundsCaptionsWithWhatWaits() {
        val frozen = applyAndCheckInverse(
            FreezeFrame("intro", 1 * sec, 1 * sec, ids("intro-2", "still")),
            withCaptions.without("song"),
        )
        assertEquals(
            mapOf(
                "a" to 3 * sec,
                "b" to 4 * sec,
                "c" to 5 * sec,
                "d" to 6 * sec,
                "e" to 7 * sec,
                "f" to 8 * sec,
            ),
            frozen.wordStarts(),
        )
    }

    @Test
    fun aMirrorChainMovesAndDeletesTogetherThroughTheVideo() {
        val moved = applyAndCheckInverse(MoveClip("sound", 3 * sec), mirrorCaptions)
        assertEquals(
            mapOf(
                "a" to 3 * sec,
                "b" to 4 * sec,
                "c" to 5 * sec,
                "d" to 6 * sec,
                "e" to 7 * sec,
                "f" to 8 * sec,
            ),
            moved.wordStarts(),
        )

        val deleted = applyAndCheckInverse(DeleteClip("sound"), mirrorCaptions)
        assertTrue(deleted.layers.flatMap { it.clips }.none { it.type == ClipType.Caption })
        assertTrue(deleted.findClip("street") == null)
    }

    @Test
    fun snapTargetsLeaveOutTheSoundsCaptionsToo() {
        val targets = Snapping.targets(withCaptions, 0, "street")
        assertTrue(listOf(4 * sec, 6 * sec, 8 * sec).none { it in targets })
    }

    @Test
    fun copyCutAndPasteBringsTheSoundsCaptionsBackTogether() {
        val copied = CopiedClips.of(withCaptions, "street")
        val history = EditHistory(withCaptions)
        val cut = history.apply(DeleteClip("street"))
        val pasted = history.apply(
            PasteClips(
                copied,
                2 * sec,
                ids("street'", "sound'", "cap1'", "cap2'", "cap3'", "g'", "gc'"),
            ),
        )
        assertEquals(
            mapOf(
                "a" to 2 * sec,
                "b" to 3 * sec,
                "c" to 4 * sec,
                "d" to 5 * sec,
                "e" to 6 * sec,
                "f" to 7 * sec,
            ),
            pasted.wordStarts(),
        )
        assertEquals(setOf("sound'", "cap1'", "cap2'", "cap3'"), pasted.linkedChain("street'"))
        assertEquals(cut, history.undo())
        assertEquals(withCaptions, history.undo())
    }
}
