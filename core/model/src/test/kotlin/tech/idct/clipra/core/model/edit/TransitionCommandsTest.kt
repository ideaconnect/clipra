package tech.idct.clipra.core.model.edit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.ColorGrade
import tech.idct.clipra.core.model.Easing
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Speed
import tech.idct.clipra.core.model.Transition
import tech.idct.clipra.core.model.Transitions
import tech.idct.clipra.core.model.cutAfter
import tech.idct.clipra.core.model.cuts
import tech.idct.clipra.core.model.keepTransitionsOnTheirCuts
import tech.idct.clipra.core.model.maxTransitionUs
import tech.idct.clipra.core.model.transitionOn

class TransitionCommandsTest {
    private val sec = 1_000_000L

    private fun clip(id: String, start: Long, length: Long, type: ClipType = ClipType.Video) =
        Clip(id, type, start, length, MediaRef(id, 0, length))

    // L1: a | b | (gap) c. L2: music | music2 (no picture). L3 (locked): d | e.
    private val project = Project(
        id = "p",
        name = "p",
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    clip("a", 0, 4 * sec),
                    clip("b", 4 * sec, 1 * sec, ClipType.Photo),
                    clip("c", 6 * sec, 2 * sec),
                ),
            ),
            Layer(
                "L2",
                clips = listOf(
                    clip("music", 0, 3 * sec, ClipType.Audio),
                    clip("music2", 3 * sec, 3 * sec, ClipType.Audio),
                ),
            ),
            Layer(
                "L3",
                clips = listOf(clip("d", 0, 2 * sec), clip("e", 2 * sec, 2 * sec)),
                locked = true,
            ),
        ),
    )

    private fun ids(vararg values: String): () -> String {
        val queue = ArrayDeque(values.toList())
        return { queue.removeFirst() }
    }

    @Test
    fun cutsAreAdjacentPictureClips() {
        val cuts = project.cuts()
        assertEquals(listOf("a" to "b", "d" to "e"), cuts.map { it.from.id to it.to.id })
        assertEquals(4 * sec, project.cutAfter("a")!!.timeUs)
        assertNull(project.cutAfter("b"))
        assertNull(project.cutAfter("music"))
    }

    @Test
    fun setReplaceAndRemove() {
        val dissolve = SetTransition("L1", 4 * sec, "dissolve", newId = ids("t1")).apply(project)
        val cut = dissolve.cutAfter("a")!!
        assertEquals("dissolve", dissolve.transitionOn(cut)?.type)

        val spin = SetTransition("L1", 4 * sec, "spin", 800_000, Easing.Linear).apply(dissolve)
        assertEquals(1, spin.transitions.size)
        assertEquals("t1", spin.transitions.single().id)
        assertEquals("spin", spin.transitions.single().type)
        assertEquals(Easing.Linear, spin.transitions.single().easing)

        val none = SetTransition("L1", 4 * sec, null).apply(spin)
        assertEquals(emptyList<Any>(), none.transitions)
    }

    @Test
    fun durationStaysWithinLimitsAndTheClips() {
        // b is 1 s long, so at most 2 s; the range caps at 2 s anyway.
        val long = SetTransition("L1", 4 * sec, "dissolve", 5 * sec).apply(project)
        assertEquals(Transitions.MAX_DURATION_US, long.transitions.single().durationUs)
        val short = SetTransition("L1", 4 * sec, "dissolve", 10_000).apply(project)
        assertEquals(Transitions.MIN_DURATION_US, short.transitions.single().durationUs)
        val tight = project.copy(
            layers = listOf(
                Layer("L1", clips = listOf(clip("x", 0, 300_000), clip("y", 300_000, sec))),
            ),
        )
        val fitted = SetTransition("L1", 300_000, "dissolve", 2 * sec).apply(tight)
        assertEquals(600_000, fitted.transitions.single().durationUs)
    }

    @Test
    fun applyToAllSkipsLockedLayers() {
        val edited = ApplyTransitionToAll("flash").apply(project)
        assertEquals(listOf("L1"), edited.transitions.map { it.layerId })
        val cleared = ApplyTransitionToAll(null).apply(edited)
        assertEquals(emptyList<Any>(), cleared.transitions)
    }

    @Test
    fun refusals() {
        assertThrows(EditRejected::class.java) {
            SetTransition("L1", 5 * sec, "dissolve").apply(project)
        }
        assertThrows(EditRejected::class.java) {
            SetTransition("L3", 2 * sec, "dissolve").apply(project)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SetTransition("L1", 4 * sec, "sparkle").apply(project)
        }
    }

    @Test
    fun easingShapesProgress() {
        assertEquals(0.5f, Transitions.ease(Easing.Linear, 0.5f))
        assertEquals(0.5f, Transitions.ease(Easing.EaseInOut, 0.5f), 1e-6f)
        assertEquals(0.104f, Transitions.ease(Easing.EaseInOut, 0.2f), 1e-6f)
        // A tenth of the way in already shows (a cubic curve showed 0.4%).
        assertTrue(Transitions.ease(Easing.EaseInOut, 0.1f) > 0.02f)
        assertEquals(0.75f, Transitions.ease(Easing.EaseOut, 0.5f))
        assertEquals(1f, Transitions.ease(Easing.EaseOut, 2f))
        assertEquals(24, Transitions.all.toSet().size)
    }

    // After every edit the undo history keeps transitions on their cuts (#218).

    private fun Project.transitionAfter(clipId: String): Transition? =
        cutAfter(clipId)?.let { transitionOn(it) }

    @Test
    fun movingAClipOffACutRemovesItsTransition() {
        val history = EditHistory(project)
        history.apply(SetTransition("L1", 4 * sec, "glitch", 2 * sec, newId = ids("t1")))
        history.apply(MoveClip("b", 4 * sec, LayerTarget.NewOnTop("L4")))
        assertEquals(emptyList<Any>(), history.project.transitions)
        // Undo brings back the whole project, the transition with it.
        history.undo()
        assertEquals("t1", history.project.transitionAfter("a")?.id)
    }

    @Test
    fun theReportedCaseLeavesNoTransitionOnOtherClips() {
        // A video, a photo and a video on L1: Glitch on the first cut, Film burn on the second.
        val start = project.copy(
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        clip("v1", 0, 4 * sec),
                        clip("photo", 4 * sec, 3 * sec, ClipType.Photo),
                        clip("v2", 7 * sec, 4 * sec),
                    ),
                ),
            ),
        )
        val history = EditHistory(start)
        history.apply(SetTransition("L1", 4 * sec, "glitch", newId = ids("t1")))
        history.apply(SetTransition("L1", 7 * sec, "film-burn", 1_300_000, newId = ids("t2")))
        // The photo goes up a layer: both cuts are gone, and their transitions with them.
        history.apply(MoveClip("photo", 4 * sec, LayerTarget.NewOnTop("L2")))
        assertEquals(emptyList<Any>(), history.project.transitions)
        // The next video snaps to the first cut's time, and is split at the second's.
        history.apply(MoveClip("v2", 4 * sec))
        assertNull(history.project.transitionAfter("v1"))
        history.apply(SplitClip("v2", 7 * sec, newId = ids("v3")))
        assertNull(history.project.transitionAfter("v2"))
        assertEquals(emptyList<Any>(), history.project.transitions)
    }

    @Test
    fun aClipSplitAtAnOldCutGetsNoTransition() {
        val history = EditHistory(project)
        history.apply(SetTransition("L1", 4 * sec, "glitch", 2 * sec))
        history.apply(MoveClip("b", 4 * sec, LayerTarget.NewOnTop("L4")))
        history.apply(TrimClip("a", Edge.End, 6 * sec))
        history.apply(SplitClip("a", 4 * sec, newId = ids("a2")))
        assertEquals(4 * sec, history.project.cutAfter("a")!!.timeUs)
        assertNull(history.project.transitionAfter("a"))
    }

    @Test
    fun aShortClipSnappedToAnOldCutGetsNoTransition() {
        val history = EditHistory(project)
        history.apply(SetTransition("L1", 4 * sec, "glitch", 2 * sec))
        history.apply(MoveClip("b", 4 * sec, LayerTarget.NewOnTop("L4")))
        history.apply(AddClip(clip("x", 4 * sec, 300_000), LayerTarget.Existing("L1")))
        val cut = history.project.cutAfter("a")!!
        assertEquals("x", cut.to.id)
        assertEquals(600_000, history.project.maxTransitionUs(cut))
        assertNull(history.project.transitionOn(cut))
    }

    @Test
    fun aTransitionSavedOffItsCutIsDroppedAtTheNextEdit() {
        // Saved by an older version after its cut was gone: b ends at 5 s, c starts at 6 s.
        val saved = project.copy(
            transitions = listOf(Transition("old", "L1", 5 * sec, "film-burn", 1_300_000)),
        )
        val history = EditHistory(saved)
        history.apply(MoveClip("c", 5 * sec))
        assertNull(history.project.transitionAfter("b"))
        assertEquals(emptyList<Any>(), history.project.transitions)
    }

    @Test
    fun deletingAClipTakesItsTransitionsAlong() {
        // L1: a | b | c, with a transition on both cuts. The ripple brings c to a.
        val start = project.copy(
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        clip("a", 0, 4 * sec),
                        clip("b", 4 * sec, 1 * sec),
                        clip("c", 5 * sec, 2 * sec),
                    ),
                ),
            ),
        )
        val history = EditHistory(start)
        history.apply(ApplyTransitionToAll("flash"))
        assertEquals(2, history.project.transitions.size)
        history.apply(DeleteClip("b"))
        assertEquals("c", history.project.cutAfter("a")!!.to.id)
        assertEquals(emptyList<Any>(), history.project.transitions)
    }

    @Test
    fun deletingTheSplitPartAtACutTakesItsTransitionAlong() {
        val history = EditHistory(project)
        history.apply(SplitClip("a", 2 * sec, newId = ids("a2")))
        history.apply(SetTransition("L1", 4 * sec, "dissolve"))
        // The ripple brings b to a, the other part of the same media.
        history.apply(DeleteClip("a2"))
        assertEquals("b", history.project.cutAfter("a")!!.to.id)
        assertEquals(emptyList<Any>(), history.project.transitions)
    }

    @Test
    fun aTransitionFollowsItsClipsWhenTheirCutMoves() {
        // L1: x | a | b, with a transition on a | b at 5 s.
        val start = project.copy(
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        clip("x", 0, 1 * sec),
                        clip("a", 1 * sec, 4 * sec),
                        clip("b", 5 * sec, 1 * sec),
                    ),
                ),
            ),
        )
        val history = EditHistory(start)
        history.apply(SetTransition("L1", 5 * sec, "spin", newId = ids("t1")))
        // A ripple delete before the cut moves it 1 s earlier.
        history.apply(DeleteClip("x"))
        assertEquals("t1", history.project.transitionAfter("a")?.id)
        assertEquals(4 * sec, history.project.transitions.single().cutTimeUs)
        // A faster a ends earlier, and b moves up with it.
        history.apply(SetSpeed("a", Speed(rate = 2.0)))
        val cut = history.project.cutAfter("a")!!
        assertEquals(2 * sec, cut.timeUs)
        assertEquals("t1", history.project.transitionOn(cut)?.id)
        assertEquals(1, history.project.transitions.size)
    }

    @Test
    fun splittingEitherClipKeepsTheTransition() {
        val history = EditHistory(project)
        history.apply(SetTransition("L1", 4 * sec, "dissolve", newId = ids("t1")))
        // The outgoing clip's right part now ends at the cut.
        history.apply(SplitClip("a", 2 * sec, newId = ids("a2")))
        assertEquals("t1", history.project.transitionAfter("a2")?.id)
        assertNull(history.project.transitionAfter("a"))
        history.apply(SplitClip("b", 4_500_000, newId = ids("b2")))
        assertEquals("t1", history.project.transitionAfter("a2")?.id)
        assertEquals(1, history.project.transitions.size)
        // A freeze frame in the outgoing clip pushes the cut 1 s later.
        history.apply(FreezeFrame("a2", 3 * sec, 1 * sec, newId = ids("a3", "still")))
        assertEquals("t1", history.project.transitionAfter("a3")?.id)
        assertEquals(5 * sec, history.project.transitions.single().cutTimeUs)
    }

    @Test
    fun trimmingFitsTheDurationToTheClips() {
        val history = EditHistory(project)
        history.apply(SetTransition("L1", 4 * sec, "dissolve", 2 * sec))
        assertEquals(2 * sec, history.project.transitions.single().durationUs)
        // b is 0.3 s long now: at most 0.6 s fits.
        history.apply(TrimClip("b", Edge.End, 4_300_000))
        assertEquals(600_000, history.project.transitions.single().durationUs)
    }

    @Test
    fun anEditThatChangesNothingIsStillNotRecorded() {
        val withTransition = SetTransition("L1", 4 * sec, "dissolve").apply(project)
        val history = EditHistory(withTransition)
        history.apply(SetLayerHidden("L1", false))
        assertFalse(history.canUndo)
        assertEquals(withTransition, history.project)
    }

    @Test
    fun aTransitionTheEditPutsOnANewCutStaysThere() {
        // One undo step that makes the cut b | c and puts a transition on it.
        val history = EditHistory(project)
        history.apply(
            AllOf(MoveClip("c", 5 * sec), SetTransition("L1", 5 * sec, "flash", newId = ids("t2"))),
        )
        assertEquals("t2", history.project.transitionAfter("b")?.id)
    }

    @Test
    fun theEditsOwnTransitionWinsTheCutAnotherOneFollows() {
        // L1: x | a | b, with t1 on a | b. One step deletes x and puts t2 on a | b's new time.
        val start = project.copy(
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        clip("x", 0, 1 * sec),
                        clip("a", 1 * sec, 4 * sec),
                        clip("b", 5 * sec, 1 * sec),
                    ),
                ),
            ),
        )
        val history = EditHistory(start)
        history.apply(SetTransition("L1", 5 * sec, "spin", newId = ids("t1")))
        history.apply(
            AllOf(DeleteClip("x"), SetTransition("L1", 4 * sec, "flash", newId = ids("t2"))),
        )
        assertEquals(listOf("t2"), history.project.transitions.map { it.id })
    }

    @Test
    fun aNewClipOfOtherMediaBeforeTheIncomingClipGetsNoTransition() {
        // As an insert would leave it: x, new and of other media, now meets b.
        val before = SetTransition("L1", 4 * sec, "dissolve").apply(project)
        val after = before.copy(
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        clip("a", 0, 4 * sec),
                        clip("x", 4 * sec, 1 * sec),
                        clip("b", 5 * sec, 1 * sec, ClipType.Photo),
                    ),
                ),
            ),
        )
        assertEquals(emptyList<Any>(), after.keepTransitionsOnTheirCuts(before).transitions)
    }

    // Cut left with ripple drops the transition on the cut into the clip (#302): L1: prev
    // (0-10 s) | talk (10-20 s) | tram (20-22 s).
    private val cutLeftProject = project.copy(
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    clip("prev", 0, 10 * sec),
                    clip("talk", 10 * sec, 10 * sec),
                    clip("tram", 20 * sec, 2 * sec),
                ),
            ),
        ),
    )

    @Test
    fun cutLeftWithRippleKeepsTheTransitionOnTheCutIntoTheClip() {
        val history = EditHistory(cutLeftProject)
        history.apply(SetTransition("L1", 10 * sec, "dissolve", newId = ids("t1")))
        history.apply(SetTransition("L1", 20 * sec, "dissolve", newId = ids("t2")))
        // The kept part plays 10-17.5 s and meets prev at 10 s again.
        history.apply(CutClip("talk", 12_500_000, Edge.Start))
        val cut = history.project.cutAfter("prev")!!
        assertEquals("prev", cut.from.id)
        assertEquals(10 * sec, cut.timeUs)
        assertEquals("t1", history.project.transitionOn(cut)?.id)
        // The transition on the out cut, at 17.5 s, is untouched: two transitions in all.
        assertEquals(17_500_000, history.project.cutAfter(cut.to.id)!!.timeUs)
        assertEquals("t2", history.project.transitionAfter(cut.to.id)?.id)
        assertEquals(2, history.project.transitions.size)
    }

    @Test
    fun cutLeftWithoutRippleDropsTheTransition() {
        val history = EditHistory(cutLeftProject)
        history.apply(SetTransition("L1", 10 * sec, "dissolve"))
        history.apply(CutClip("talk", 12_500_000, Edge.Start, ripple = false))
        // prev and the kept part no longer meet: a gap opens where talk's left part was.
        assertNull(history.project.cutAfter("prev"))
        assertEquals(emptyList<Any>(), history.project.transitions)
    }

    @Test
    fun cutLeftFitsTheKeptTransitionToTheShorterPart() {
        val history = EditHistory(cutLeftProject)
        history.apply(SetTransition("L1", 10 * sec, "dissolve", 2 * sec))
        // Cut left at 19.6 s keeps only the last 0.4 s of talk.
        history.apply(CutClip("talk", 19_600_000, Edge.Start))
        val cut = history.project.cutAfter("prev")!!
        assertEquals(400_000L, cut.to.durationUs)
        assertEquals(800_000L, history.project.transitionOn(cut)?.durationUs)
    }

    @Test
    fun deletingTheLeftPartOfASplitTakesTheTransitionOnThatCutAlong() {
        // Two edits: split talk, then delete its left part with ripple. The right part now
        // meets prev, but it existed before this edit, so the transition goes.
        val start = cutLeftProject.copy(
            transitions = listOf(Transition("t1", "L1", 10 * sec, "dissolve", 600_000)),
        )
        val history = EditHistory(start)
        history.apply(SplitClip("talk", 12_500_000, newId = ids("talk2")))
        history.apply(DeleteClip("talk"))
        assertEquals("talk2", history.project.cutAfter("prev")!!.to.id)
        assertEquals(emptyList<Any>(), history.project.transitions)
    }

    // An adjustment clip has no picture of its own, so it never takes a transition (#307).
    // L1: a | b (two videos). L2: v (video) | fx | fx2 (adjustments) | w (video).
    private val adjustmentProject = project.copy(
        layers = listOf(
            Layer("L1", clips = listOf(clip("a", 0, 4 * sec), clip("b", 4 * sec, 4 * sec))),
            Layer(
                "L2",
                clips = listOf(
                    clip("v", 0, 3 * sec),
                    Clip("fx", ClipType.Adjustment, 3 * sec, 2 * sec),
                    Clip("fx2", ClipType.Adjustment, 5 * sec, 1 * sec),
                    clip("w", 6 * sec, 2 * sec),
                ),
            ),
        ),
    )

    @Test
    fun anAdjustmentClipMeetsNoCut() {
        assertEquals(listOf("a" to "b"), adjustmentProject.cuts().map { it.from.id to it.to.id })
        assertNull(adjustmentProject.cutAfter("v"))
        assertNull(adjustmentProject.cutAfter("fx"))
        assertNull(adjustmentProject.cutAfter("fx2"))
        for (timeUs in listOf(3 * sec, 5 * sec, 6 * sec)) {
            assertThrows(EditRejected::class.java) {
                SetTransition("L2", timeUs, "dissolve").apply(adjustmentProject)
            }
        }
    }

    @Test
    fun applyToAllPutsNoTransitionNextToAnAdjustmentClip() {
        val edited = ApplyTransitionToAll("dissolve").apply(adjustmentProject)
        val transition = edited.transitions.single()
        assertEquals("L1", transition.layerId)
        assertEquals(4 * sec, transition.cutTimeUs)
    }

    @Test
    fun aTransitionSavedNextToAnAdjustmentClipIsDroppedAtTheNextEdit() {
        // Saved by a version that let a transition onto the cut v | fx.
        val saved = adjustmentProject.copy(
            transitions = listOf(Transition("old", "L2", 3 * sec, "dissolve")),
        )
        val history = EditHistory(saved)
        history.apply(SetColor("fx", ColorGrade(saturation = -100f)))
        assertEquals(emptyList<Any>(), history.project.transitions)
    }

    // A clip between two transitions (#516). L1: a (3 s) | b | c (3 s); the lengths below are
    // of the transition on a | b, then of the one on b | c.

    private fun around(b: Long) = project.copy(
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    clip("a", 0, 3 * sec),
                    clip("b", 3 * sec, b),
                    clip("c", 3 * sec + b, 3 * sec),
                ),
            ),
        ),
    )

    private fun saved(b: Long, first: Long, second: Long) = around(b).copy(
        transitions = listOf(
            Transition("t1", "L1", 3 * sec, "dissolve", first),
            Transition("t2", "L1", 3 * sec + b, "dissolve", second),
        ),
    )

    private fun dissolve(cutUs: Long, durationUs: Long) =
        SetTransition("L1", cutUs, "dissolve", durationUs)

    private fun Project.lengths() = listOf("a", "b").map { transitionAfter(it)?.durationUs }

    @Test
    fun applyToAllSharesAShortClipBetweenItsTwoTransitions() {
        val history = EditHistory(around(400_000))
        history.apply(ApplyTransitionToAll("dissolve", 600_000))
        assertEquals(listOf(400_000L, 400_000L), history.project.lengths())
    }

    @Test
    fun aSecondTransitionShortensTheFirstInTheSameUndoStep() {
        val first = dissolve(3 * sec, 600_000)
        val second = dissolve(3_400_000, 600_000)
        for (order in listOf(listOf(first, second), listOf(second, first))) {
            val history = EditHistory(around(400_000))
            order.forEach { history.apply(it) }
            assertEquals(listOf(400_000L, 400_000L), history.project.lengths())
            history.undo()
            assertEquals(
                listOf(order[0].cutTimeUs to 600_000L),
                history.project.transitions.map { it.cutTimeUs to it.durationUs },
            )
        }
    }

    @Test
    fun theTransitionCommandsFitWithoutTheHistoryToo() {
        val all = ApplyTransitionToAll("dissolve", 600_000).apply(around(400_000))
        assertEquals(listOf(400_000L, 400_000L), all.lengths())
        val one = dissolve(3 * sec, 600_000).apply(around(400_000))
        val both = dissolve(3_400_000, 600_000).apply(one)
        assertEquals(listOf(400_000L, 400_000L), both.lengths())
    }

    @Test
    fun aClipMadeShorterSharesItselfBetweenItsTwoTransitions() {
        // Each leaves b 0.4 s long and both its cuts in place.
        val edits = listOf(
            SetSpeed("b", Speed(rate = 2.5)),
            CutClip("b", 3_400_000, Edge.End),
        )
        for (edit in edits) {
            val history = EditHistory(around(sec))
            history.apply(ApplyTransitionToAll("dissolve", 600_000))
            history.apply(edit)
            assertEquals(3_400_000L, history.project.cutAfter("b")?.timeUs)
            assertEquals(listOf(400_000L, 400_000L), history.project.lengths())
            history.undo()
            assertEquals(listOf(600_000L, 600_000L), history.project.lengths())
        }
    }

    @Test
    fun aClipLongEnoughForBothTransitionsKeepsThem() {
        val history = EditHistory(around(800_000))
        history.apply(ApplyTransitionToAll("dissolve", 600_000))
        assertEquals(listOf(600_000L, 600_000L), history.project.lengths())
    }

    @Test
    fun aClipWithOneTransitionGivesItAllOfItself() {
        val into = EditHistory(around(300_000))
        into.apply(dissolve(3 * sec, 600_000))
        assertEquals(listOf(600_000L, null), into.project.lengths())
        val out = EditHistory(around(300_000))
        out.apply(dissolve(3_300_000, 600_000))
        assertEquals(listOf(null, 600_000L), out.project.lengths())
    }

    @Test
    fun lengthsThatFitTogetherStayAsTheyAre() {
        // 0.1 s and 0.8 s of b, which is 1 s long.
        val history = EditHistory(saved(sec, 200_000, 1_600_000))
        history.apply(SetLayerHidden("L1", true))
        assertEquals(listOf(200_000L, 1_600_000L), history.project.lengths())
    }

    @Test
    fun theTransitionJustSetGetsItsLengthAndTheOtherWhatIsLeft() {
        val history = EditHistory(around(sec))
        history.apply(dissolve(4 * sec, 1_600_000))
        history.apply(dissolve(3 * sec, 600_000))
        assertEquals(listOf(600_000L, 1_400_000L), history.project.lengths())
    }

    @Test
    fun aTransitionOnAnotherLayerTakesNoneOfAClipsRoom() {
        // L2 has a transition on a cut at the time where b ends; b's own cut there has none.
        val start = around(400_000).let {
            it.copy(
                layers = it.layers + Layer(
                    "L2",
                    clips = listOf(clip("d", 0, 3_400_000), clip("e", 3_400_000, sec)),
                ),
                transitions = listOf(Transition("t2", "L2", 3_400_000, "dissolve", 600_000)),
            )
        }
        val history = EditHistory(start)
        history.apply(dissolve(3 * sec, 2 * sec))
        assertEquals(800_000L, history.project.transitionAfter("a")?.durationUs)
    }

    @Test
    fun theFitDoesNotDependOnTheOrderTheTransitionsAreSavedIn() {
        // a (3 s) | b (1 s) | c (0.4 s) | d (3 s), with 1.6 s saved on all three cuts.
        val chain = project.copy(
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        clip("a", 0, 3 * sec),
                        clip("b", 3 * sec, sec),
                        clip("c", 4 * sec, 400_000),
                        clip("d", 4_400_000, 3 * sec),
                    ),
                ),
            ),
        )
        val saved = listOf(3 * sec, 4 * sec, 4_400_000).map {
            Transition("at$it", "L1", it, "dissolve", 1_600_000)
        }
        val (listed, reversed) = listOf(saved, saved.reversed()).map { order ->
            val history = EditHistory(chain.copy(transitions = order))
            history.apply(SetLayerHidden("L1", true))
            history.project.transitions.sortedBy { it.cutTimeUs }.map { it.durationUs }
        }
        assertEquals(listed, reversed)
    }

    @Test
    fun oddLengthsDoNotOverlapByAMicrosecond() {
        val history = EditHistory(around(500_001))
        history.apply(dissolve(3 * sec, 433_333))
        history.apply(dissolve(3_500_001, 733_333))
        // As the render places them: from half the length before the cut, for the length.
        val (first, second) = history.project.transitions.sortedBy { it.cutTimeUs }
            .map { it.cutTimeUs - it.durationUs / 2 to it.durationUs }
        assertEquals(second.first, first.first + first.second)
    }

    // A transition that its own clips hold shorter than it was asked for (#530). L1: v0 | v1 | ...

    private fun row(vararg lengths: Long) = project.copy(
        layers = listOf(
            Layer(
                "L1",
                clips = lengths.mapIndexed { i, length ->
                    clip("v$i", lengths.take(i).sum(), length)
                },
            ),
        ),
    )

    @Test
    fun aTransitionTakesNoMoreOfAClipThanItPlays() {
        // 2 s asked on every cut. Beside a short clip less is played; the next one has the rest.
        val rows = listOf(
            // 0.1 s of the second clip is taken, and 0.1 s of the fourth.
            row(3 * sec, 1_500_000, 200_000, 1_500_000, 3 * sec) to
                listOf(2 * sec, 200_000L, 200_000L, 2 * sec),
            // The last clip gives all of its 0.4 s, so 0.6 s of the 1 s are left.
            row(3 * sec, sec, 400_000) to listOf(1_200_000L, 800_000L),
        )
        for ((start, expected) in rows) {
            val history = EditHistory(start)
            history.apply(ApplyTransitionToAll("dissolve", 2 * sec))
            assertEquals(expected, history.project.transitions.map { it.durationUs })
        }
    }

    @Test
    fun aTransitionSetBesideAVeryShortClipLeavesTheNextOneAlone() {
        // 0.6 s on v0 | v1 plays 0.2 s, so 0.1 s of v1. The 1.8 s on v1 | v2 take 0.9 s of it.
        val start = row(100_000, sec, 3 * sec)
        val history = EditHistory(start)
        history.apply(dissolve(1_100_000, 1_800_000))
        history.apply(dissolve(100_000, 600_000))
        val lengths = history.project.transitions.sortedBy { it.cutTimeUs }.map { it.durationUs }
        assertEquals(listOf(200_000L, 1_800_000L), lengths)
        // The render and the slider ask a saved project, where v0 | v1 may still have its 0.6 s.
        val saved = start.copy(
            transitions = listOf(Transition("t1", "L1", 100_000, "dissolve", 600_000)),
        )
        assertEquals(1_800_000L, saved.maxTransitionUs(saved.cuts()[1]))
    }
}
