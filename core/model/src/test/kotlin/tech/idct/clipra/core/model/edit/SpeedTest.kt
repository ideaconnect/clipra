package tech.idct.clipra.core.model.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
import tech.idct.clipra.core.model.SpeedCurve
import tech.idct.clipra.core.model.TextCuts
import tech.idct.clipra.core.model.TextSpec
import tech.idct.clipra.core.model.TokenKind
import tech.idct.clipra.core.model.Transcript
import tech.idct.clipra.core.model.Word
import tech.idct.clipra.core.model.mediaTimeAt
import tech.idct.clipra.core.model.timelineAt
import kotlin.math.abs
import kotlin.math.roundToLong

/** Speed (#22): constant speeds, ramps, reverse, and edits on clips that play at a speed. */
class SpeedTest {
    private val sec = 1_000_000L

    // L1: "a" (0-4 s, media 1-5 s) then "b" (4-6 s). L2: music linked to "b" at 5-7 s.
    // L3: a title at 0-3 s.
    private val project = Project(
        id = "p",
        name = "Speed",
        media = listOf(
            MediaAsset("v", "content://v", MediaKind.Video, durationUs = 10 * sec),
            MediaAsset("m", "content://m", MediaKind.Audio, durationUs = 10 * sec),
        ),
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    video("a", 0, MediaRef("v", 1 * sec, 5 * sec)),
                    video("b", 4 * sec, MediaRef("v", 0, 2 * sec)),
                ),
            ),
            Layer(
                "L2",
                clips = listOf(
                    Clip(
                        "song",
                        ClipType.Audio,
                        startUs = 5 * sec,
                        durationUs = 2 * sec,
                        source = MediaRef("m", 0, 2 * sec),
                    ),
                ),
            ),
            Layer(
                "L3",
                clips = listOf(
                    Clip("title", ClipType.Text, 0, 3 * sec, text = TextSpec("Lisbon")),
                ),
            ),
        ),
        links = listOf(LinkGroup("g", listOf("b", "song"))),
    )

    private fun video(id: String, start: Long, media: MediaRef) = Clip(
        id = id,
        type = ClipType.Video,
        startUs = start,
        durationUs = media.outPointUs - media.inPointUs,
        source = media,
    )

    private fun Project.clip(id: String) = findClip(id)!!.second

    private fun applyAndCheckInverse(command: EditCommand, from: Project = project): Project {
        val history = EditHistory(from)
        val edited = history.apply(command)
        assertEquals(from, history.undo())
        assertEquals(edited, history.redo())
        return edited
    }

    @Test
    fun aConstantSpeedChangesTheLengthAndRipplesLaterClips() {
        val fast = applyAndCheckInverse(SetSpeed("a", Speed(rate = 2.0)))
        assertEquals(2 * sec, fast.clip("a").durationUs)
        // The clip after it and its linked music move up; the title on another layer stays.
        assertEquals(2 * sec, fast.clip("b").startUs)
        assertEquals(3 * sec, fast.clip("song").startUs)
        assertEquals(0L, fast.clip("title").startUs)

        val slow = applyAndCheckInverse(SetSpeed("a", Speed(rate = 0.5)))
        assertEquals(8 * sec, slow.clip("a").durationUs)
        assertEquals(8 * sec, slow.clip("b").startUs)
        assertEquals(9 * sec, slow.clip("song").startUs)

        // Back to 1x gives the clip its length back.
        val back = SetSpeed("a", Speed()).apply(fast)
        assertEquals(project.clip("a"), back.clip("a"))
        assertEquals(4 * sec, back.clip("b").startUs)
    }

    @Test
    fun theMediaPlaysAtTheSpeedForwardsOrReversed() {
        val fast = SetSpeed("a", Speed(rate = 2.0)).apply(project).clip("a")
        assertEquals(3 * sec, fast.mediaTimeAt(1 * sec))
        assertEquals(5 * sec, fast.mediaTimeAt(2 * sec))

        val reversed = SetSpeed("a", Speed(reverse = true)).apply(project).clip("a")
        assertEquals(4 * sec, reversed.durationUs)
        assertEquals(5 * sec, reversed.mediaTimeAt(0))
        assertEquals(4 * sec, reversed.mediaTimeAt(1 * sec))
        assertEquals(1 * sec, reversed.mediaTimeAt(4 * sec))
        // And back: the moment a frame plays.
        assertEquals(1 * sec, reversed.timelineAt(4 * sec))
    }

    @Test
    fun rampsChangeTheSpeedAlongTheClip() {
        val span = 4 * sec
        val hero = Speed(ramp = "hero")
        // Slow in the middle: longer than the media; Flash in starts fast: shorter.
        assertTrue(SpeedCurve.timelineDuration(hero, span) > span)
        assertTrue(SpeedCurve.timelineDuration(Speed(ramp = "flash_in"), span) < span)
        assertEquals(1.0, SpeedCurve.mediaSpeedAt(hero, span, 0), 0.05)
        assertEquals(0.25, SpeedCurve.mediaSpeedAt(hero, span, span / 2), 0.05)
        assertEquals(0.1, SpeedCurve.mediaSpeedAt(Speed(ramp = "bullet"), span, span / 2), 0.01)

        // A Custom ramp plays its own speeds.
        val custom = Speed(ramp = SpeedCurve.CUSTOM, custom = listOf(2f, 2f, 2f))
        assertEquals(span / 2, SpeedCurve.timelineDuration(custom, span))

        val ramped = applyAndCheckInverse(SetSpeed("a", hero))
        // In steps of a tenth of a second of media.
        assertEquals(40, ramped.clip("a").speed.rampSteps)
        val duration = SpeedCurve.timelineDuration(ramped.clip("a").speed, span)
        assertEquals(duration, ramped.clip("a").durationUs)
        assertEquals(duration, ramped.clip("b").startUs)
        // The clip plays all of its media, start to end.
        assertEquals(1 * sec, ramped.clip("a").mediaTimeAt(0))
        assertEquals(5 * sec, ramped.clip("a").mediaTimeAt(duration))
    }

    @Test
    fun soundAndPictureAgreeOnARamp() {
        // The steps Media3 plays the sound in add up to the clip's length on the timeline.
        val span = 4 * sec
        for (ramp in SpeedCurve.ramps.keys) {
            val speed = Speed(ramp = ramp)
            var at = 0L
            var played = 0.0
            while (true) {
                val next = SpeedCurve.nextSpeedChangeUs(speed, span, at) ?: span
                assertTrue(next > at)
                played += (next - at) / SpeedCurve.mediaSpeedAt(speed, span, at)
                if (next >= span) break
                at = next
            }
            assertEquals(ramp, SpeedCurve.timelineDuration(speed, span).toDouble(), played, 1000.0)
        }
        assertNull(SpeedCurve.nextSpeedChangeUs(Speed(rate = 2.0), span, 0))
    }

    @Test
    fun timelineAtUndoesMediaTimeAt() {
        listOf(Speed(ramp = "montage"), Speed(ramp = "bullet", reverse = true)).forEach { speed ->
            val clip = SetSpeed("a", speed).apply(project).clip("a")
            for (t in 0..clip.durationUs step 250_000) {
                val media = clip.mediaTimeAt(t)!!
                assertNear("$speed at $t", t, clip.timelineAt(media)!!)
            }
        }
    }

    @Test
    fun splittingOrTrimmingARampKeepsEveryMoment() {
        listOf(
            Speed(ramp = "montage"),
            Speed(ramp = "flash_out", reverse = true),
            Speed(rate = 1.5, reverse = true),
        ).forEach { speed ->
            val whole = SetSpeed("a", speed).apply(project)
            val clip = whole.clip("a")
            val cut = clip.durationUs * 2 / 5
            val split = SplitClip("a", cut) { "a2" }.apply(whole)
            val left = split.clip("a")
            val right = split.clip("a2")
            assertEquals(clip.durationUs, left.durationUs + right.durationUs)
            for (t in 0 until clip.durationUs step 200_000) {
                val part = if (t < cut) left else right
                assertNear(
                    "$speed split at $t",
                    clip.mediaTimeAt(t)!!,
                    part.mediaTimeAt(t - part.startUs)!!,
                )
            }
            // Trimming the start keeps what is left playing as before.
            val trimmed = TrimClip("a", Edge.Start, cut).apply(whole).clip("a")
            for (t in cut until clip.durationUs step 200_000) {
                assertNear(
                    "$speed trim at $t",
                    clip.mediaTimeAt(t)!!,
                    trimmed.mediaTimeAt(t - cut)!!,
                )
            }
        }
    }

    @Test
    fun aFreezeFrameHoldsTheFrameOnScreenAtAnySpeed() {
        val fast = SetSpeed("a", Speed(rate = 2.0)).apply(project)
        val edited = FreezeFrame("a", 1 * sec, 1 * sec, ids("a2", "still")).apply(fast)
        assertEquals(3 * sec, edited.clip("still").source!!.inPointUs)
        assertEquals(3 * sec, edited.clip("a2").mediaTimeAt(0))

        val reversed = SetSpeed("a", Speed(reverse = true)).apply(project)
        val held = FreezeFrame("a", 1 * sec, 1 * sec, ids("a2", "still")).apply(reversed)
        assertEquals(4 * sec, held.clip("still").source!!.inPointUs)
        // The rest goes on backwards from there.
        assertEquals(4 * sec, held.clip("a2").mediaTimeAt(0))
        assertEquals(1 * sec, held.clip("a2").mediaTimeAt(held.clip("a2").durationUs))
    }

    @Test
    fun onlyMovingPicturesAndSoundHaveASpeed() {
        assertThrows(EditRejected::class.java) {
            SetSpeed("title", Speed(rate = 2.0)).apply(project)
        }
        val locked = project.updateLayer("L1") { it.copy(locked = true) }
        assertThrows(EditRejected::class.java) {
            SetSpeed("a", Speed(rate = 2.0)).apply(locked)
        }
        // Sound plays at a speed too.
        assertEquals(
            1 * sec,
            SetSpeed("song", Speed(rate = 2.0)).apply(project).clip("song").durationUs,
        )
    }

    // L1: talk (10-20 s, media 0-10 s), then tram (20-22 s). L2: talk's Auto captions, one link
    // group: c0 (10-11.5 s), c1 (11.5-13 s; "it" at 12.7 s, shown until 13 s), c2 (13-15 s).
    // talk's transcript (#309) carries the same six words, in media time.
    private val captioned = Project(
        id = "c",
        name = "Interview",
        media = listOf(
            MediaAsset("talk", "content://4", MediaKind.Video, durationUs = 30 * sec),
            MediaAsset("tram", "content://2", MediaKind.Video, durationUs = 3 * sec),
        ),
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    video("talk", 10 * sec, 10 * sec).copy(source = MediaRef("talk", 0, 10 * sec)),
                    video("tram", 20 * sec, 2 * sec).copy(source = MediaRef("tram", 0, 2 * sec)),
                ),
            ),
            Layer(
                "L2",
                clips = listOf(
                    caption("c0", 10.0, 11.5, word("Hi", 0.0, 0.5)),
                    caption(
                        "c1",
                        11.5,
                        13.0,
                        word("We", 0.0, 0.4),
                        word("made", 0.4, 0.8),
                        word("it", 1.2, 1.4),
                    ),
                    caption("c2", 13.0, 15.0, word("Finally", 0.0, 0.9), word("here", 0.9, 1.6)),
                ),
            ),
        ),
        links = listOf(LinkGroup("g1", listOf("talk", "c0", "c1", "c2"))),
        transcripts = listOf(
            Transcript(
                "talk",
                "en",
                listOf(
                    word("Hi", 0.0, 0.5),
                    word("We", 1.5, 1.9),
                    word("made", 1.9, 2.3),
                    word("it", 2.7, 2.9),
                    word("Finally", 3.0, 3.9),
                    word("here", 3.9, 4.6),
                ),
            ),
        ),
    )

    /** [text] said from [fromS] to [toS] seconds, after a caption's start or in media time. */
    private fun word(text: String, fromS: Double, toS: Double) =
        Word(text, (fromS * sec).roundToLong(), (toS * sec).roundToLong())

    private fun caption(id: String, startS: Double, endS: Double, vararg words: Word) = Clip(
        id = id,
        type = ClipType.Caption,
        startUs = (startS * sec).roundToLong(),
        durationUs = ((endS - startS) * sec).roundToLong(),
        caption = CaptionSpec(words.toList()),
    )

    private fun video(id: String, start: Long, duration: Long, inPoint: Long = 0) = Clip(
        id = id,
        type = ClipType.Video,
        startUs = start,
        durationUs = duration,
        source = MediaRef("talk", inPointUs = inPoint, outPointUs = inPoint + duration),
    )

    /** Each caption word's text to its start and end on the timeline, in every layer. */
    private fun shownWords(project: Project): Map<String, Pair<Long, Long>> = project.layers
        .flatMap { it.clips }
        .flatMap { clip ->
            clip.caption?.words.orEmpty()
                .map { it.text to (clip.startUs + it.startUs to clip.startUs + it.endUs) }
        }.toMap()

    /** The same map, built from what [TextCuts.sources] says the transcripts are heard at. */
    private fun heardWords(project: Project): Map<String, Pair<Long, Long>> =
        TextCuts.sources(project).flatMap { it.tokens }
            .filter { it.kind != TokenKind.Pause }
            .associate { it.text to (it.startUs to it.endUs) }

    private fun assertShownEqualsHeard(project: Project) {
        assertEquals(heardWords(project), shownWords(project))
    }

    /** talk's captions (hand-checked, not derived) after it plays at 2x; see T1. */
    private val fastCaptions = listOf(
        caption("c0", 10.0, 10.75, word("Hi", 0.0, 0.25)),
        caption(
            "c1",
            10.75,
            11.5,
            word("We", 0.0, 0.2),
            word("made", 0.2, 0.4),
            word("it", 0.6, 0.7),
        ),
        caption("c2", 11.5, 12.5, word("Finally", 0.0, 0.45), word("here", 0.45, 0.8)),
    )

    /** Within a millisecond of each other (`assertNear`'s tolerance): a ramp's steps round. */
    private fun assertShownNearHeard(project: Project) {
        val heard = heardWords(project)
        val shown = shownWords(project)
        assertEquals(heard.keys, shown.keys)
        for ((text, atHeard) in heard) {
            val atShown = shown.getValue(text)
            assertNear("$text start", atHeard.first, atShown.first)
            assertNear("$text end", atHeard.second, atShown.second)
        }
    }

    @Test
    fun constantSpeedsRetimeCaptionsThroughTheMapping() {
        val slow = applyAndCheckInverse(SetSpeed("talk", Speed(rate = 0.5)), captioned)
        assertEquals(
            listOf(
                caption("c0", 10.0, 13.0, word("Hi", 0.0, 1.0)),
                caption(
                    "c1",
                    13.0,
                    16.0,
                    word("We", 0.0, 0.8),
                    word("made", 0.8, 1.6),
                    word("it", 2.4, 2.8),
                ),
                caption("c2", 16.0, 20.0, word("Finally", 0.0, 1.8), word("here", 1.8, 3.2)),
            ),
            slow.layer("L2").clips,
        )
        assertEquals(30 * sec, slow.clip("tram").startUs)
        assertShownEqualsHeard(slow)

        val fast = applyAndCheckInverse(SetSpeed("talk", Speed(rate = 2.0)), captioned)
        assertEquals(fastCaptions, fast.layer("L2").clips)
        assertEquals(15 * sec, fast.clip("tram").startUs)
        assertEquals(captioned.links, fast.links)
        assertShownEqualsHeard(fast)

        assertEquals(captioned.layer("L2"), SetSpeed("talk", Speed()).apply(fast).layer("L2"))
    }

    @Test
    fun aRampMovesCaptionsWithinARoundingTolerance() {
        val ramped = applyAndCheckInverse(SetSpeed("talk", Speed(ramp = "hero")), captioned)
        assertShownNearHeard(ramped)
    }

    @Test
    fun reverseListsCaptionWordsInPlayOrder() {
        val reversed = applyAndCheckInverse(SetSpeed("talk", Speed(reverse = true)), captioned)
        assertEquals(
            listOf(
                caption("c2", 15.0, 17.0, word("here", 0.4, 1.1), word("Finally", 1.1, 2.0)),
                caption(
                    "c1",
                    17.0,
                    18.5,
                    word("it", 0.1, 0.3),
                    word("made", 0.7, 1.1),
                    word("We", 1.1, 1.5),
                ),
                caption("c0", 18.5, 20.0, word("Hi", 1.0, 1.5)),
            ),
            reversed.layer("L2").clips,
        )
        for (clip in reversed.layer("L2").clips) {
            val words = clip.caption!!.words
            assertEquals(words.sortedBy { it.startUs }, words)
        }
        assertShownEqualsHeard(reversed)

        val forward = SetSpeed("talk", Speed()).apply(reversed)
        assertEquals(captioned.layer("L2"), forward.layer("L2"))
    }

    @Test
    fun aDetachedSoundOfTheSameMediaKeepsCaptionsWithTheSoundAfterAJOrLCut() {
        val extracted = ExtractAudio("talk", ids("S", "L3", "gS")).apply(captioned)
        assertEquals(
            fastCaptions,
            SetSpeed("S", Speed(rate = 2.0)).apply(extracted).layer("L2").clips,
        )
        assertEquals(
            fastCaptions,
            SetSpeed("talk", Speed(rate = 2.0)).apply(extracted).layer("L2").clips,
        )

        val trimmed = TrimClip("S", Edge.Start, 11 * sec).apply(extracted)
        val before = captioned.layer("L2")
        assertEquals(before, SetSpeed("S", Speed(rate = 2.0)).apply(trimmed).layer("L2"))
        assertEquals(before, SetSpeed("talk", Speed(rate = 2.0)).apply(trimmed).layer("L2"))
    }

    @Test
    fun theLinkedToolShiftsAnotherClipsCaptionsInstead() {
        val d0 = caption("d0", 20.0, 21.5, word("Tram", 0.0, 0.5))
        val withD0 = captioned.updateLayer("L2") { it.withClip(d0) }
            .addLink("gd", listOf("tram", "d0"))
        val linked = LinkClips("talk", "tram").apply(withD0)

        val fast = SetSpeed("talk", Speed(rate = 2.0)).apply(linked)
        assertEquals(fastCaptions, fast.layer("L2").clips.filter { it.id != "d0" })
        assertEquals(caption("d0", 15.0, 16.5, word("Tram", 0.0, 0.5)), fast.clip("d0"))
        assertEquals(15 * sec, fast.clip("tram").startUs)

        val slow = SetSpeed("talk", Speed(rate = 0.5)).apply(linked)
        assertEquals(30 * sec, slow.clip("d0").startUs)
    }

    @Test
    fun aLockedCaptionsLayerRefusesTheSpeedChange() {
        val locked = captioned.updateLayer("L2") { it.copy(locked = true) }
        val rejected = assertThrows(EditRejected::class.java) {
            SetSpeed("talk", Speed(rate = 2.0)).apply(locked)
        }
        assertEquals(EditRejected.Reason.LayerLocked, rejected.reason)
    }

    @Test
    fun aClipInTheWayRefusesAnOverlapAtPlacement() {
        val x = caption("x", 15.0, 15.5)
        val withX = captioned.updateLayer("L2") { it.withClip(x) }

        val rejected = assertThrows(EditRejected::class.java) {
            SetSpeed("talk", Speed(rate = 0.5)).apply(withX)
        }
        assertEquals(EditRejected.Reason.Overlap, rejected.reason)

        val fast = SetSpeed("talk", Speed(rate = 2.0)).apply(withX)
        assertEquals(x, fast.clip("x"))
    }

    // Parts such as Edit by text leaves (#497): 0-3, 3-6 and 6-9 s in one link group.
    private val first = video("first", 0, MediaRef("v", 0, 3 * sec))
    private val middle = video("middle", 3 * sec, MediaRef("v", 3 * sec, 6 * sec))
    private val last = video("last", 6 * sec, MediaRef("v", 6 * sec, 9 * sec))
    private val parts = project.copy(
        layers = listOf(Layer("L1", clips = listOf(first, middle, last))),
        links = listOf(LinkGroup("g", listOf("first", "middle", "last"))),
    )

    @Test
    fun aSlowDownThatWouldPutALinkedPartInsideTheClipIsRefused() {
        // At 0.25x "middle" would play at 3-15 s and "first" would move from 0 to 9 s.
        val history = EditHistory(parts)
        val rejected = assertThrows(EditRejected::class.java) {
            history.apply(SetSpeed("middle", Speed(rate = 0.25)))
        }
        assertEquals(EditRejected.Reason.Overlap, rejected.reason)
        assertEquals(parts, history.project)
    }

    @Test
    fun anOverlapOnlyOnTheDetachedSoundsLayerRefusesTheSlowDown() {
        // The jingle goes with "b": at 0.25x it would move to 12-13 s, inside the sound's
        // 2-18 s. The video's own layer has room.
        val a = video("a", 2 * sec, MediaRef("v", 0, 4 * sec))
        val b = video("b", 6 * sec, MediaRef("v", 4 * sec, 6 * sec))
        val jingle = Clip("jingle", ClipType.Audio, 0, sec, source = MediaRef("m", 0, sec))
        val detached = project.copy(
            layers = listOf(
                Layer("L1", clips = listOf(a, b)),
                Layer("L2", clips = listOf(jingle, a.copy(id = "sound", type = ClipType.Audio))),
            ),
            links = listOf(
                LinkGroup("g1", listOf("a", "sound")),
                LinkGroup("g2", listOf("b", "jingle")),
            ),
        )

        for (picked in listOf("a", "sound")) {
            val rejected = assertThrows(picked, EditRejected::class.java) {
                SetSpeed(picked, Speed(rate = 0.25)).apply(detached)
            }
            assertEquals(EditRejected.Reason.Overlap, rejected.reason)
        }
    }

    @Test
    fun aProjectSavedWithAPartInsideTheClipCanStillBePutRight() {
        // The layer as it could be saved before #497: "first" inside the slowed "middle".
        val slow = middle.copy(durationUs = 12 * sec, speed = Speed(rate = 0.25))
        val saved = parts.updateLayer("L1") {
            it.copy(
                clips = listOf(slow, first.copy(startUs = 9 * sec), last.copy(startUs = 15 * sec)),
            )
        }

        assertEquals(parts, SetSpeed("middle", Speed()).apply(saved))
        // A change that keeps the length isn't refused either.
        val backwards = Speed(rate = 0.25, reverse = true)
        assertEquals(
            saved.replaceClip(slow.copy(speed = backwards)),
            SetSpeed("middle", backwards).apply(saved),
        )
    }

    @Test
    fun aSlowDownThatWouldStartACaptionBeforeZeroIsRefused() {
        // talk trimmed to 1-10 s keeps its caption c0 at 0-1.5 s: c0 reaches 1 s back (#324).
        val trimmed = TrimClip("talk", Edge.Start, 1 * sec).apply(
            captioned.copy(
                layers = listOf(
                    Layer("L1", clips = listOf(video("talk", 0, 10 * sec))),
                    Layer("L2", clips = listOf(caption("c0", 0.0, 1.5, word("Hi", 0.0, 0.5)))),
                ),
                links = listOf(LinkGroup("g1", listOf("talk", "c0"))),
                transcripts = emptyList(),
            ),
        )
        fun refusal(from: Project, speed: Speed) = assertThrows(EditRejected::class.java) {
            SetSpeed("talk", speed).apply(from)
        }.reason

        // At 0.5x c0 would start at -1 s.
        assertEquals(EditRejected.Reason.OutOfRange, refusal(trimmed, Speed(rate = 0.5)))
        // A ramp that starts slower than the clip played, and 0.5x after 2x.
        val slowStart = Speed(ramp = SpeedCurve.CUSTOM, custom = listOf(0.5f, 1f, 1f))
        assertEquals(EditRejected.Reason.OutOfRange, refusal(trimmed, slowStart))
        val fast2 = applyAndCheckInverse(SetSpeed("talk", Speed(rate = 2.0)), trimmed)
        assertEquals(EditRejected.Reason.OutOfRange, refusal(fast2, Speed(rate = 0.5)))
        // A locked captions layer still answers first, as in shiftClips.
        val locked = trimmed.updateLayer("L2") { it.copy(locked = true) }
        assertEquals(EditRejected.Reason.LayerLocked, refusal(locked, Speed(rate = 0.5)))
        // A caption over the clip's edge is not refused as such: 2x keeps c0 after 0.
        assertEquals(caption("c0", 0.5, 1.25, word("Hi", 0.0, 0.25)), fast2.clip("c0"))
    }

    @Test
    fun autoCaptionsOnAReversedClipListsWordsInPlayOrder() {
        val reversed = SetSpeed("talk", Speed(reverse = true)).apply(captioned)
        val recaptioned = CreateCaptions(listOf("talk")).apply(reversed)

        val captionClips =
            recaptioned.layers.flatMap { it.clips }.filter { it.type == ClipType.Caption }
        assertTrue(captionClips.isNotEmpty())
        for (clip in captionClips) {
            val words = clip.caption!!.words
            assertEquals(words.sortedBy { it.startUs }, words)
            words.forEach {
                assertTrue(it.startUs >= 0)
                assertTrue(it.endUs <= clip.durationUs)
            }
        }
        assertShownEqualsHeard(recaptioned)
    }

    private fun ids(vararg values: String): () -> String {
        val queue = ArrayDeque(values.toList())
        return { queue.removeFirst() }
    }

    /** Within a millisecond: the ramp's steps round, a frame is 33 ms. */
    private fun assertNear(message: String, expected: Long, actual: Long) {
        assertTrue("$message: $expected vs $actual", abs(expected - actual) <= 1_000)
    }
}
