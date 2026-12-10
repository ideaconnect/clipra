package tech.idct.clipra.core.model.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import tech.idct.clipra.core.model.TextSpec
import tech.idct.clipra.core.model.Transcript
import tech.idct.clipra.core.model.Word

/**
 * Copy, Cut and Paste of clips (#340): a copy takes the clips Delete takes along, and Paste puts
 * the copied clip at the playhead, its partners at their offsets, each on its own layer or the
 * first free one above it, as one undo step.
 */
class CopyPasteTest {
    private val sec = 1_000_000L

    private fun ids(vararg values: String): () -> String {
        val queue = ArrayDeque(values.toList())
        return { queue.removeFirst() }
    }

    private fun text(id: String, start: Long, length: Long) = Clip(
        id = id,
        type = ClipType.Text,
        startUs = start,
        durationUs = length,
        text = TextSpec(id),
    )

    // L1: base (0-4 s). L2: title (1-3 s). L3: sticker (10-12 s).
    private val titled = Project(
        id = "t",
        name = "Titles",
        media = listOf(
            MediaAsset("b", "content://b", MediaKind.Video, durationUs = 10 * sec),
            MediaAsset("p", "content://p", MediaKind.Photo),
        ),
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    Clip("base", ClipType.Video, 0, 4 * sec, MediaRef("b", 0, 4 * sec)),
                ),
            ),
            Layer("L2", clips = listOf(text("title", 1 * sec, 2 * sec))),
            Layer(
                "L3",
                clips = listOf(
                    Clip("sticker", ClipType.Photo, 10 * sec, 2 * sec, MediaRef("p", 0, 0)),
                ),
            ),
        ),
    )

    private fun Project.with(layerId: String, clip: Clip) =
        AddClip(clip, LayerTarget.Existing(layerId)).apply(this)

    // L1: intro (0-2 s), then street (2-8 s, media 1-7 s), heard in the transcript. L2: music at
    // 0-1 s and 9-10 s, and street's sound detached at 2-8 s. L3: street's own captions, cap1
    // (2-5 s) and cap2 (5-8 s). Two link groups: [street, sound] and [street, cap1, cap2].
    private val detached = ExtractAudio("street", ids("sound", "g")).apply(
        Project(
            id = "d",
            name = "Street",
            media = listOf(
                MediaAsset("i", "content://i", MediaKind.Video, durationUs = 2 * sec),
                MediaAsset("s", "content://s", MediaKind.Video, durationUs = 10 * sec),
                MediaAsset("m", "content://m", MediaKind.Audio, durationUs = 10 * sec),
            ),
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        Clip("intro", ClipType.Video, 0, 2 * sec, MediaRef("i", 0, 2 * sec)),
                        Clip(
                            "street",
                            ClipType.Video,
                            2 * sec,
                            6 * sec,
                            MediaRef("s", 1 * sec, 7 * sec),
                        ),
                    ),
                ),
                Layer(
                    "L2",
                    clips = listOf(
                        Clip("song", ClipType.Audio, 0, sec, MediaRef("m", 0, sec)),
                        Clip("outro", ClipType.Audio, 9 * sec, sec, MediaRef("m", 0, sec)),
                    ),
                ),
            ),
            transcripts = listOf(
                Transcript(
                    "street",
                    "en",
                    listOf(Word("Left", 1_500_000, 2 * sec), Word("here", 5 * sec, 6 * sec)),
                ),
            ),
        ),
    ).let { project ->
        project.copy(
            layers = project.layers + Layer(
                "L3",
                clips = listOf(caption("cap1", 2 * sec, "Left"), caption("cap2", 5 * sec, "here")),
            ),
            links = project.links + LinkGroup("gc", listOf("street", "cap1", "cap2")),
        )
    }

    private fun caption(id: String, start: Long, word: String) = Clip(
        id = id,
        type = ClipType.Caption,
        startUs = start,
        durationUs = 3 * sec,
        caption = CaptionSpec(listOf(Word(word, 0, sec))),
    )

    /** Copies of street, sound, cap1 and cap2, then the two link groups. */
    private fun streetIds() = ids("street'", "sound'", "cap1'", "cap2'", "g'", "gc'")

    private fun Project.clip(id: String) = findClip(id)!!.second

    private fun Project.layerOf(id: String) = findClip(id)!!.first.id

    private fun Project.groupsOf(id: String) =
        links.filter { id in it.clipIds }.map { it.clipIds.toSet() }.toSet()

    private fun pasteTitleAt6(from: Project) = PasteClips(
        CopiedClips.of(from, "title"),
        6 * sec,
        ids("title'", "L4"),
    ).apply(from)

    /** 1. With a free layer below, a copy still stays on its own layer when that is free. */
    @Test
    fun aCopyStaysOnItsOwnLayerWhereItIsFree() {
        val pasted = pasteTitleAt6(titled)
        assertEquals("L2", pasted.layerOf("title'"))
        assertEquals(
            text("title", 1 * sec, 2 * sec).copy(id = "title'", startUs = 6 * sec),
            pasted.clip("title'"),
        )
        assertEquals(3, pasted.layers.size)
    }

    /** 2. Its own layer is taken there: the first free layer above, not the one below. */
    @Test
    fun aTakenOwnLayerSendsTheCopyAbove() {
        val pasted = pasteTitleAt6(titled.with("L2", text("logo", 6 * sec, 2 * sec)))
        assertEquals("L3", pasted.layerOf("title'"))
        assertEquals(3, pasted.layers.size)
    }

    /** 3. A locked own layer counts as taken, even where it is free. */
    @Test
    fun aLockedOwnLayerSendsTheCopyAbove() {
        val locked = SetLayerLocked("L2", true).apply(titled)
        val pasted = pasteTitleAt6(locked)
        assertEquals("L3", pasted.layerOf("title'"))
        assertEquals(locked.layer("L2"), pasted.layer("L2"))
    }

    /** 4. No room on its own layer or above: a new layer on top, even with room below. */
    @Test
    fun noRoomOnOrAboveItsLayerMakesANewLayerOnTop() {
        val full = titled.with("L2", text("logo", 6 * sec, 2 * sec))
            .with("L3", text("badge", 7 * sec, 2 * sec))
        val pasted = pasteTitleAt6(full)
        assertEquals("L4", pasted.layerOf("title'"))
        assertEquals(listOf("L1", "L2", "L3", "L4"), pasted.layers.map { it.id })
    }

    /** 5. A video goes with its detached sound and its own captions, in groups of their own. */
    @Test
    fun aCopyTakesTheClipsDeleteTakesAlong() {
        val copied = CopiedClips.of(detached, "street")
        val pasted = PasteClips(copied, 12 * sec, streetIds()).apply(detached)

        val placed = listOf("street'", "sound'", "cap1'", "cap2'").map {
            pasted.layerOf(it) to pasted.clip(it).startUs
        }
        assertEquals(
            listOf("L1" to 12 * sec, "L2" to 12 * sec, "L3" to 12 * sec, "L3" to 15 * sec),
            placed,
        )
        assertEquals(
            detached.clip("street").copy(id = "street'", startUs = 12 * sec),
            pasted.clip("street'"),
        )
        assertEquals(setOf("sound'", "cap1'", "cap2'"), pasted.linkedPartners("street'"))
        assertEquals(
            setOf(setOf("street'", "sound'"), setOf("street'", "cap1'", "cap2'")),
            pasted.groupsOf("street'"),
        )
        // The originals keep their own groups, and nothing else moved.
        assertEquals(detached.links, pasted.links.filter { "street" in it.clipIds })
        for (layer in detached.layers) {
            assertTrue(pasted.layer(layer.id).clips.containsAll(layer.clips))
        }
    }

    /** 5t. The copy can be edited by text: it has the original's words. */
    @Test
    fun theCopyHasTheOriginalsTranscript() {
        val pasted =
            PasteClips(CopiedClips.of(detached, "street"), 12 * sec, streetIds()).apply(detached)
        val original = detached.transcripts.single { it.clipId == "street" }
        assertEquals(
            original.copy(clipId = "street'"),
            pasted.transcripts.single { it.clipId == "street'" },
        )
        assertEquals(original, pasted.transcripts.single { it.clipId == "street" })
    }

    /**
     * 6. Cut is Copy, then Delete (with ripple, the editor's default): pasting at the clip's old
     * start gives the project back, ids aside.
     */
    @Test
    fun cutThenPasteInPlaceGivesTheProjectBack() {
        val copied = CopiedClips.of(detached, "street")
        val cut = DeleteClip("street").apply(detached)
        assertEquals(listOf("intro"), cut.layer("L1").clips.map { it.id })
        assertTrue(cut.layer("L3").clips.isEmpty())

        val pasted = PasteClips(copied, 2 * sec, streetIds()).apply(cut)
        val back = mapOf(
            "street'" to "street",
            "sound'" to "sound",
            "cap1'" to "cap1",
            "cap2'" to "cap2",
        )
        fun String.back() = back[this] ?: this
        assertEquals(
            detached.layers,
            pasted.layers.map { layer ->
                layer.copy(clips = layer.clips.map { it.copy(id = it.id.back()) })
            },
        )
        assertEquals(
            detached.links.map { it.clipIds.toSet() }.toSet(),
            pasted.links.map { group -> group.clipIds.map { it.back() }.toSet() }.toSet(),
        )
        assertEquals(
            detached.transcripts.toSet(),
            pasted.transcripts.map { it.copy(clipId = it.clipId.back()) }.toSet(),
        )
    }

    /** 7. The copied clip lands at the playhead, not its earliest partner. */
    @Test
    fun theCopiedClipLandsAtThePlayheadAndAPartnerBeforeZeroRefuses() {
        // L1: clip (20-26 s). L2: its title, from 19 s, a second before it.
        val project = Project(
            id = "e",
            name = "Early title",
            media = listOf(MediaAsset("v", "content://v", MediaKind.Video, durationUs = 30 * sec)),
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        Clip("clip", ClipType.Video, 20 * sec, 6 * sec, MediaRef("v", 0, 6 * sec)),
                    ),
                ),
                Layer("L2", clips = listOf(text("title", 19 * sec, 3 * sec))),
            ),
            links = listOf(LinkGroup("g", listOf("clip", "title"))),
        )
        val copied = CopiedClips.of(project, "clip")

        val pasted = PasteClips(copied, 5 * sec, ids("clip'", "title'", "g'")).apply(project)
        assertEquals(5 * sec, pasted.clip("clip'").startUs)
        assertEquals(4 * sec, pasted.clip("title'").startUs)

        val refused = assertThrows(EditRejected::class.java) {
            PasteClips(copied, 500_000, ids("clip'", "title'", "g'")).apply(project)
        }
        assertEquals(EditRejected.Reason.OutOfRange, refused.reason)
    }

    /** 8. One paste is one undo step. */
    @Test
    fun oneUndoTakesThePasteBack() {
        val history = EditHistory(detached)
        val pasted = history.apply(PasteClips(CopiedClips.of(detached, "street"), 12 * sec))
        val count = { project: Project -> project.layers.sumOf { it.clips.size } }
        assertEquals(count(detached) + 4, count(pasted))
        assertEquals(detached, history.undo())
        assertFalse(history.canUndo)
    }

    /** 9. A caption goes alone, as Delete takes it alone. */
    @Test
    fun aCaptionIsCopiedAlone() {
        val copied = CopiedClips.of(detached, "cap1")
        assertEquals(listOf("L3" to detached.clip("cap1")), copied.clips)
        assertTrue(copied.links.isEmpty())

        val pasted = PasteClips(copied, 12 * sec, ids("cap1'")).apply(detached)
        assertEquals("L3", pasted.layerOf("cap1'"))
        assertTrue(pasted.linkedPartners("cap1'").isEmpty())
        assertEquals(detached.links, pasted.links)
    }

    /** 10. Its layer was deleted: a new layer on top, which the copies from that layer share. */
    @Test
    fun aCopyWhoseLayerIsGoneGoesOnANewLayerOnTop() {
        val copied = CopiedClips.of(detached, "street")
        val gone = DeleteLayer("L3").apply(DeleteClip("street").apply(detached))

        val pasted = PasteClips(
            copied,
            2 * sec,
            ids("street'", "sound'", "cap1'", "cap2'", "L4", "g'", "gc'"),
        ).apply(gone)
        assertEquals(listOf("L1", "L2", "L4"), pasted.layers.map { it.id })
        assertEquals(listOf("cap1'", "cap2'"), pasted.layer("L4").clips.map { it.id })
        assertEquals("L1", pasted.layerOf("street'"))
    }

    /**
     * The copied clip's copy gets the first new id, so the editor can select it, even when a
     * partner on a lower layer comes first. With the chain (#352), copying the sound from a
     * project whose captions are linked to the video copies the video and its captions too, as
     * Delete would take them along.
     */
    @Test
    fun theCopiedClipsCopyGetsTheFirstId() {
        val copied = CopiedClips.of(detached, "sound")
        assertEquals(listOf("street", "sound", "cap1", "cap2"), copied.clips.map { it.second.id })

        val pasted = PasteClips(
            copied,
            12 * sec,
            ids("sound'", "street'", "cap1'", "cap2'", "g'", "gc'"),
        ).apply(detached)
        assertEquals(ClipType.Audio, pasted.clip("sound'").type)
        assertEquals("L2", pasted.layerOf("sound'"))
        assertEquals(ClipType.Video, pasted.clip("street'").type)
        assertEquals(setOf("street'"), pasted.linkedPartners("sound'"))
    }

    /** A copy stays as it was copied, and pastes again: the second paste lands above the first. */
    @Test
    fun aCopyPastesAgainAsItWasCopied() {
        val copied = CopiedClips.of(detached, "street")
        val trimmed = TrimClip("street", Edge.End, 6 * sec).apply(detached)
        val once = PasteClips(copied, 12 * sec, streetIds()).apply(trimmed)
        val twice = PasteClips(
            copied,
            12 * sec,
            ids("street''", "sound''", "cap1''", "cap2''", "L4", "L5", "L6", "g''", "gc''"),
        ).apply(once)
        assertEquals(6 * sec, twice.clip("street''").durationUs)
        assertEquals(
            listOf("L4", "L5", "L6", "L6"),
            listOf("street''", "sound''", "cap1''", "cap2''").map { twice.layerOf(it) },
        )
        assertEquals(setOf("sound''", "cap1''", "cap2''"), twice.linkedPartners("street''"))
        assertEquals(setOf("sound'", "cap1'", "cap2'"), twice.linkedPartners("street'"))
    }

    /**
     * Copy, then Undo of the import that brought the clip's media: Paste brings that media back
     * with the clip, as it was copied, and one Undo takes both back.
     */
    @Test
    fun aPasteBringsBackMediaThatLeftTheProject() {
        val drone = MediaAsset("n", "content://n", MediaKind.Video, durationUs = 5 * sec)
        val history = EditHistory(titled)
        // As the editor imports: the media and its clip, one undo step.
        val imported = history.apply(
            EditCommand { project ->
                AddClip(
                    Clip("drone", ClipType.Video, 4 * sec, 5 * sec, MediaRef("n", 0, 5 * sec)),
                    LayerTarget.Existing("L1"),
                ).apply(project.withAsset(drone))
            },
        )
        val copied = CopiedClips.of(imported, "drone")
        assertEquals(listOf(drone), copied.media)
        assertEquals(titled, history.undo())

        val pasted = history.apply(PasteClips(copied, 12 * sec, ids("drone'")))
        assertEquals("n", pasted.clip("drone'").source?.mediaId)
        assertEquals(drone, pasted.asset("n"))
        assertEquals(titled.media + drone, pasted.media)
        assertEquals(titled, history.undo())
    }

    /**
     * Copy, then a relink of the clip's media to the same content at a new link: Paste keeps
     * the project's new link, not the copy's old one.
     */
    @Test
    fun aPasteKeepsTheLinkOfMediaTheProjectStillHas() {
        val copied = CopiedClips.of(titled, "base")
        val moved = MediaAsset("b", "content://moved/b", MediaKind.Video, durationUs = 10 * sec)
        val relinked = RelinkMedia("b", moved).apply(titled)

        val pasted = PasteClips(copied, 12 * sec, ids("base'")).apply(relinked)
        assertEquals("b", pasted.clip("base'").source?.mediaId)
        assertEquals("content://moved/b", pasted.asset("b")?.uri)
        assertEquals(relinked.media, pasted.media)
    }

    /** A paste of clips whose media the project has adds no media. */
    @Test
    fun anOrdinaryPasteLeavesTheMediaAsTheyWere() {
        val pasted =
            PasteClips(CopiedClips.of(detached, "street"), 12 * sec, streetIds()).apply(detached)
        assertEquals(detached.media, pasted.media)
    }
}
