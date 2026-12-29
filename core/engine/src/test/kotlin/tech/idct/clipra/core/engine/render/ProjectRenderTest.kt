package tech.idct.clipra.core.engine.render

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.idct.clipra.core.model.BlendMode
import tech.idct.clipra.core.model.CaptionSpec
import tech.idct.clipra.core.model.CaptionStyle
import tech.idct.clipra.core.model.CellRect
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Easing
import tech.idct.clipra.core.model.Format
import tech.idct.clipra.core.model.FrameRate
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.Layout
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Resolution
import tech.idct.clipra.core.model.Speed
import tech.idct.clipra.core.model.TextSpec
import tech.idct.clipra.core.model.Transition
import tech.idct.clipra.core.model.Word
import tech.idct.clipra.core.model.edit.LayerTarget
import tech.idct.clipra.core.model.edit.MoveClip

class ProjectRenderTest {
    private val video =
        MediaAsset("v", "content://media/1", MediaKind.Video, durationUs = 10_000_000)
    private val music =
        MediaAsset("m", "content://media/2", MediaKind.Audio, durationUs = 60_000_000)
    private val missing = MediaAsset("gone", "content://media/3", MediaKind.Video)

    private val resolver = object : MediaResolver {
        override fun source(asset: MediaAsset): String? = if (asset.id ==
            "gone"
        ) {
            null
        } else {
            "/proxies/${asset.id}.mp4"
        }

        override fun image(asset: MediaAsset): Bitmap? = null

        override fun text(spec: TextSpec, card: Boolean, width: Int, height: Int): Bitmap? = null
    }

    private fun videoClip(id: String, start: Long, mediaId: String = "v") = Clip(
        id = id,
        type = ClipType.Video,
        startUs = start,
        durationUs = 2_000_000,
        source = MediaRef(mediaId, inPointUs = 500_000, outPointUs = 2_500_000),
    )

    private val project = Project(
        id = "p",
        name = "Render",
        format = Format(resolution = Resolution.HD, frameRate = FrameRate.Fps25),
        media = listOf(video, music, missing),
        layers = listOf(
            Layer("L1", clips = listOf(videoClip("a", 0), videoClip("lost", 3_000_000, "gone"))),
            Layer(
                "L2",
                hidden = true,
                clips = listOf(videoClip("b", 1_000_000).copy(blend = BlendMode.Screen)),
            ),
            Layer(
                "L3",
                muted = true,
                clips = listOf(
                    Clip(
                        "music",
                        ClipType.Audio,
                        startUs = 0,
                        durationUs = 8_000_000,
                        source = MediaRef("m", outPointUs = 8_000_000),
                    ),
                    Clip(
                        "title",
                        ClipType.Text,
                        startUs = 0,
                        durationUs = 1_000_000,
                        text = TextSpec("Hi"),
                    ),
                ),
            ),
        ),
    )

    private val timeline = ProjectRender.timeline(project, resolver)

    @Test
    fun formatAndOrder() {
        assertEquals(720, timeline.width)
        assertEquals(1280, timeline.height)
        assertEquals(25, timeline.frameRate)
        assertEquals(8_000_000L, timeline.durationUs)
        assertEquals(3, timeline.layers.size)
    }

    @Test
    fun hiddenAndMutedLayersAreMarked() {
        assertEquals(listOf(false, true, false), timeline.layers.map { it.hidden })
        assertEquals(listOf(false, false, true), timeline.layers.map { it.muted })
    }

    @Test
    fun clipsCarryTheirSourceTimingAndBlend() {
        val a = timeline.layers[0].clips.single()
        assertEquals("a", a.id)
        assertEquals(
            RenderSource.Video("/proxies/v.mp4", 500_000, 10_000_000, hasAudio = false),
            a.source,
        )
        assertEquals(BlendMode.Screen, timeline.layers[1].clips.single().blend)
        assertEquals(
            RenderSource.Audio("/proxies/m.mp4", 0),
            timeline.layers[2].clips.single { it.id == "music" }.source,
        )
    }

    @Test
    fun missingMediaIsLeftOutAndATextWithoutAPictureDrawsNothing() {
        assertTrue(timeline.layers[0].clips.none { it.id == "lost" })
        val title = timeline.layers[2].clips.single { it.id == "title" }
        assertNull((title.source as RenderSource.Drawn).use { it.width })
    }

    @Test
    fun aClipMovedToAHigherLayerIsDrawnAboveTheLowerOnes() {
        val moved = MoveClip(
            "a",
            startUs = 9_000_000,
            target = LayerTarget.Existing("L3"),
        ).apply(project)
        val layers = ProjectRender.timeline(moved, resolver).layers
        assertTrue(layers[0].clips.none { it.id == "a" })
        assertTrue(layers[2].clips.any { it.id == "a" })
    }

    @Test
    fun transitionsSitOnTheirCuts() {
        val withCut = project.copy(
            layers = listOf(
                Layer("L1", clips = listOf(videoClip("a", 0), videoClip("b", 2_000_000))),
            ),
            transitions = listOf(
                Transition("t", "L1", 2_000_000, "spin", 600_000, Easing.Linear),
                // The cut moved away: left out.
                Transition("old", "L1", 5_000_000, "dissolve"),
            ),
        )
        val transition = ProjectRender.timeline(withCut, resolver).layers[0].transitions.single()
        assertEquals("a", transition.fromClipId)
        assertEquals("b", transition.toClipId)
        assertEquals(1_700_000L, transition.startUs)
        assertEquals(600_000L, transition.durationUs)
        assertEquals("spin", transition.type)
        assertEquals(Easing.Linear, transition.easing)
    }

    @Test
    fun aTransitionNextToAnAdjustmentClipIsNotPlayed() {
        // Saved by a version that let a transition onto the cut a | fx (#307).
        val adjustment =
            Clip("fx", ClipType.Adjustment, startUs = 2_000_000, durationUs = 2_000_000)
        val withCut = project.copy(
            layers = listOf(Layer("L1", clips = listOf(videoClip("a", 0), adjustment))),
            transitions = listOf(Transition("t", "L1", 2_000_000, "dissolve")),
        )
        val layer = ProjectRender.timeline(withCut, resolver).layers[0]
        assertEquals(emptyList<Any>(), layer.transitions)
        // The adjustment still renders, so its look still draws.
        assertEquals(listOf("a", "fx"), layer.clips.map { it.id })
        assertEquals(RenderSource.Adjustment, layer.clips[1].source)
    }

    @Test
    fun aTransitionLongerThanItsClipsPlaysOnlyWhatFits() {
        // b is 0.3 s long, so at most 0.6 s fits; one saved by an older version may be longer.
        val withCut = project.copy(
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        videoClip("a", 0),
                        videoClip("b", 2_000_000).copy(durationUs = 300_000),
                    ),
                ),
            ),
            transitions = listOf(Transition("t", "L1", 2_000_000, "glitch", 2_000_000)),
        )
        val transition = ProjectRender.timeline(withCut, resolver).layers[0].transitions.single()
        assertEquals(600_000L, transition.durationUs)
        assertEquals(1_700_000L, transition.startUs)
    }

    @Test
    fun twoTransitionsAroundAShortClipPlayOneAfterTheOther() {
        // a (3 s) | b | c (3 s), saved by a version that fitted each to its own cut alone (#516).
        fun played(b: Long, first: Long, second: Long): List<Pair<Long, Long>> {
            val saved = project.copy(
                layers = listOf(
                    Layer(
                        "L1",
                        clips = listOf(
                            videoClip("a", 0).copy(durationUs = 3_000_000),
                            videoClip("b", 3_000_000).copy(durationUs = b),
                            videoClip("c", 3_000_000 + b).copy(durationUs = 3_000_000),
                        ),
                    ),
                ),
                transitions = listOf(
                    Transition("t1", "L1", 3_000_000, "dissolve", first),
                    Transition("t2", "L1", 3_000_000 + b, "dissolve", second),
                ),
            )
            return ProjectRender.timeline(saved, resolver).layers[0].transitions
                .map { it.startUs to it.startUs + it.durationUs }
        }
        assertEquals(
            listOf(2_800_000L to 3_200_000L, 3_200_000L to 3_600_000L),
            played(400_000, 600_000, 600_000),
        )
        // These two fit together, so they play as saved.
        assertEquals(
            listOf(2_900_000L to 3_100_000L, 3_200_000L to 4_800_000L),
            played(1_000_000, 200_000, 1_600_000),
        )
    }

    @Test
    fun aCaptionBecomesOneRenderClipPerSpokenWord() {
        val words = listOf(
            Word("We", 200_000, 400_000),
            Word("made", 400_000, 700_000),
            Word("it", 900_000, 1_000_000),
        )
        val caption = Clip(
            id = "cap",
            type = ClipType.Caption,
            startUs = 5_000_000,
            durationUs = 1_200_000,
            caption = CaptionSpec(words),
        )
        val project =
            Project(id = "p", name = "p", layers = listOf(Layer("L1", clips = listOf(caption))))
        val clips = ProjectRender.timeline(project, resolver).layers[0].clips
        // Before the first word, then from each word to the next.
        assertEquals(listOf("cap#-1", "cap#0", "cap#1", "cap#2"), clips.map { it.id })
        assertEquals(
            listOf(5_000_000L, 5_200_000L, 5_400_000L, 5_900_000L),
            clips.map {
                it.startUs
            },
        )
        assertEquals(6_200_000L, clips.last().endUs)
        assertTrue(clips.all { it.source is RenderSource.Drawn })

        val still = project.copy(
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        caption.copy(caption = CaptionSpec(words, CaptionStyle.Minimal)),
                    ),
                ),
            ),
        )
        assertEquals(1, ProjectRender.timeline(still, resolver).layers[0].clips.size)
    }

    @Test
    fun clipsInMosaicCellsCarryTheirCells() {
        val mosaic = project.copy(
            format = project.format.copy(layout = Layout.Grid2x2),
            layers = listOf(
                Layer("L1", clips = listOf(videoClip("a", 0).copy(cell = 3))),
                Layer("L2", clips = listOf(videoClip("b", 0))),
            ),
        )
        val clips = ProjectRender.timeline(mosaic, resolver).layers.flatMap { it.clips }
        assertEquals(CellRect(0.5f, 0.5f, 0.5f, 0.5f), clips.first { it.id == "a" }.cell)
        // No cell: the whole frame.
        assertEquals(null, clips.first { it.id == "b" }.cell)
        // A Single layout ignores the cell.
        val single = ProjectRender.timeline(mosaic.copy(format = project.format), resolver)
        assertEquals(null, single.layers.first().clips.single().cell)
    }

    @Test
    fun aReversedVideoPlaysItsCopyLaidOutBackToFrontOnceThereIsOne() {
        val asked = ArrayList<Triple<String, Long, Long>>()
        val copies = object : MediaResolver by resolver {
            override fun reversedVideo(asset: MediaAsset, fromUs: Long, toUs: Long): String {
                asked += Triple(asset.id, fromUs, toUs)
                return "/reversed/${asset.id}-$fromUs-$toUs.mp4"
            }
        }
        val reversed = project.copy(
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        videoClip("back", 0).copy(speed = Speed(reverse = true)),
                        videoClip("forth", 2_000_000),
                    ),
                ),
            ),
        )
        val clips = ProjectRender.timeline(reversed, copies).layers.single().clips
        val back = clips.first { it.id == "back" }
        assertEquals("/reversed/v-500000-2500000.mp4", back.reversedVideoPath)
        assertEquals(null, clips.first { it.id == "forth" }.reversedVideoPath)
        // Only the reversed clip asks, for the stretch it plays.
        assertEquals(listOf(Triple("v", 500_000L, 2_500_000L)), asked)
        // Until the copy is made the media is read back to front.
        val waiting = ProjectRender.timeline(reversed, resolver).layers.single().clips
        assertEquals(null, waiting.first { it.id == "back" }.reversedVideoPath)
    }

    @Test
    fun clipsPlayTheirMediasSoundDecodedToPcmOnceItIsMade() {
        val decoded = object : MediaResolver by resolver {
            override fun decodedSound(asset: MediaAsset): String = "/sounds/${asset.id}.wav"
        }
        val sounds = project.copy(
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        videoClip("forth", 0),
                        videoClip("back", 2_000_000).copy(speed = Speed(reverse = true)),
                    ),
                ),
                project.layers.last(),
            ),
        )
        val layers = ProjectRender.timeline(sounds, decoded).layers
        val clips = layers.flatMap { it.clips }
        assertEquals("/sounds/v.wav", clips.first { it.id == "forth" }.decodedSoundPath)
        assertEquals("/sounds/m.wav", clips.first { it.id == "music" }.decodedSoundPath)
        // A reversed clip plays its own sound, made back to front (#22).
        assertEquals(null, clips.first { it.id == "back" }.decodedSoundPath)
        // Until it is made (and from Android 12 on), the media's own sound plays.
        val waiting = ProjectRender.timeline(sounds, resolver).layers.flatMap { it.clips }
        assertTrue(waiting.all { it.decodedSoundPath == null })
    }
}
