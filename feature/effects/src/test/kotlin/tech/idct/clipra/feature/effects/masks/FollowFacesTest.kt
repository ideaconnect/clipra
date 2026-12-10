package tech.idct.clipra.feature.effects.masks

import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tech.idct.clipra.core.data.db.ProjectIndexDao
import tech.idct.clipra.core.data.db.ProjectIndexEntry
import tech.idct.clipra.core.data.project.OpenProjects
import tech.idct.clipra.core.data.project.ProjectFiles
import tech.idct.clipra.core.data.project.ProjectRepository
import tech.idct.clipra.core.data.project.ProjectSession
import tech.idct.clipra.core.engine.media.FaceFinder
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Effect
import tech.idct.clipra.core.model.FaceBox
import tech.idct.clipra.core.model.FaceSample
import tech.idct.clipra.core.model.FaceTracking
import tech.idct.clipra.core.model.Keyframe
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.Mask
import tech.idct.clipra.core.model.MaskShape
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Recordings
import tech.idct.clipra.core.model.SharedCopies
import tech.idct.clipra.core.model.Speed
import tech.idct.clipra.core.model.Stabilization
import tech.idct.clipra.core.model.edit.DeleteClip
import tech.idct.clipra.core.model.edit.Edge
import tech.idct.clipra.core.model.edit.EditCommand
import tech.idct.clipra.core.model.edit.MoveClip
import tech.idct.clipra.core.model.edit.ReplaceMedia
import tech.idct.clipra.core.model.edit.SetLayerLocked
import tech.idct.clipra.core.model.edit.SetSpeed
import tech.idct.clipra.core.model.edit.SetStabilize
import tech.idct.clipra.core.model.edit.SplitClip
import tech.idct.clipra.core.model.edit.TrimClip
import tech.idct.clipra.core.model.maskAt
import java.io.File
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Follow face in the background (#336): a clip's search goes on when the Masks screen closes,
 * each clip with its own progress and note, clips of one media taking turns, and the path lands
 * as one undo step only while it still fits the clip. Closing the project stops it all. The
 * face finder is a fake that reports progress, looks at `stopped()` in a loop as `FaceTracks`
 * does per batch, and answers when the test lets it.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class FollowFacesTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** What escaped a coroutine of an open project: the app would have crashed. */
    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> uncaught += e },
    )
    private val finder = FakeFinder()
    private val followFaces = FollowFaces(finder)

    /** Each Masks screen's view model, held by its own store as a back stack entry holds it. */
    private val boards = IdentityHashMap<MasksViewModel, ViewModelStore>()
    private lateinit var files: ProjectFiles
    private lateinit var projects: OpenProjects
    private lateinit var cache: MediaCache

    private val talk = video("talk")
    private val walk = video("walk")
    private val run = video("run")

    @Before
    fun setUp() {
        files = ProjectFiles(folder.newFolder("projects"))
        val copies = SharedCopies(File(folder.root, "shared"))
        val recordings = Recordings(File(folder.root, Recordings.FOLDER))
        val repository =
            ProjectRepository(files, NoIndex, { 0L }, Dispatchers.IO, copies, recordings)
        projects = OpenProjects(repository, scope)
        cache = MediaCache(folder.newFolder("cache"))
    }

    @After
    fun tearDown() {
        // A search that doesn't look at stopped() ends once it is answered.
        finder.calls.forEach { it.answer.complete { null } }
        boards.values.forEach { it.clear() }
        scope.cancel()
        assertTrue("escaped: $uncaught", uncaught.isEmpty())
    }

    // Leaving the screen and coming back.

    @Test
    fun leavingTheScreenKeepsTrackingAndThePathIsOneUndoStep() {
        val session = open(project("lisbon", take("take")))
        val board = board("lisbon", "take")
        board.awaitState { it.clip != null }
        board.followFace(true)
        val call = finder.awaitCall(0)
        call.progress = 0.4f
        awaitThat { status("lisbon", "take")?.progress == 0.4f }

        board.leave()
        // Time for a search bound to the screen to see its stop.
        Thread.sleep(STOP_SEEN_MS)
        call.answer.complete { faceAlong(take("take")) }

        awaitThat { session.clip("take")?.mask?.followFace == true }
        assertFalse(call.sawStopped)
        assertTrue(session.clip("take")!!.maskKeyframes.isNotEmpty())
        assertNull(status("lisbon", "take"))
        session.undo()
        assertEquals(take("take"), session.clip("take"))
    }

    @Test
    fun comingBackShowsTheProgressWithTheSwitchOn() {
        open(project("lisbon", take("take")))
        val first = board("lisbon", "take")
        first.awaitState { it.clip != null }
        first.followFace(true)
        val call = finder.awaitCall(0)
        call.progress = 0.4f
        first.leave()

        val again = board("lisbon", "take")
        val state = again.awaitState { it.tracking == 0.4f }
        assertNull(state.note)
        // Turned on again, the clip keeps its one search.
        again.followFace(true)
        Thread.sleep(STOP_SEEN_MS)
        assertEquals(1, finder.calls.size)
        assertFalse(call.sawStopped)
    }

    /** Turned on again while it searches, a clip keeps its search, its progress and its path. */
    @Test
    fun turnedOnAgainAClipKeepsItsSearchAndItsPath() {
        val session = open(project("lisbon", take("take")))
        track(session, "take")
        val call = finder.awaitCall(0)
        call.progress = 0.4f
        awaitThat { status("lisbon", "take")?.progress == 0.4f }

        track(session, "take")
        Thread.sleep(STOP_SEEN_MS)
        assertEquals(0.4f, status("lisbon", "take")?.progress)
        call.answer.complete { faceAlong(take("take")) }
        awaitThat { session.clip("take")?.mask?.followFace == true }
        assertEquals(1, finder.calls.size)
    }

    // Each clip on its own.

    @Test
    fun clipsOfOtherMediaTrackAtOnceEachWithItsOwnProgressAndNote() {
        val session = open(
            project(
                "lisbon",
                take("face", media = talk),
                take("empty", media = walk),
                take("broken", media = run),
                assets = listOf(talk, walk, run),
            ),
        )
        track(session, "face")
        track(session, "empty")
        track(session, "broken")
        val calls = listOf("face", "empty", "broken").associateWith { finder.awaitCallFor(it) }
        calls.getValue("face").progress = 0.2f
        calls.getValue("empty").progress = 0.5f
        calls.getValue("broken").progress = 0.7f
        awaitThat {
            status("lisbon", "face")?.progress == 0.2f &&
                status("lisbon", "empty")?.progress == 0.5f &&
                status("lisbon", "broken")?.progress == 0.7f
        }

        calls.getValue("broken").answer.complete { error("The file is gone") }
        awaitThat { status("lisbon", "broken")?.note == FollowFaces.Note.Failed }
        calls.getValue("empty").answer.complete { noFaceAlong(take("empty")) }
        awaitThat { status("lisbon", "empty")?.note == FollowFaces.Note.NoFace }
        assertEquals(0.2f, status("lisbon", "face")?.progress)
        calls.getValue("face").answer.complete { faceAlong(take("face")) }
        awaitThat { session.clip("face")?.mask?.followFace == true }

        assertNull(status("lisbon", "face"))
        assertEquals(FollowFaces.Note.NoFace, status("lisbon", "empty")?.note)
        assertEquals(FollowFaces.Note.Failed, status("lisbon", "broken")?.note)
        assertFalse(session.clip("empty")!!.mask!!.followFace)
        assertFalse(session.clip("broken")!!.mask!!.followFace)
        // The app goes on: nothing escaped, and the project still takes work.
        assertTrue(uncaught.isEmpty())
        track(session, "broken")
        assertEquals(0f, awaitStatus("lisbon", "broken") { it.note == null }.progress)
    }

    /** The media can't be read (a null while not stopped): a failure, not "no face". */
    @Test
    fun aSearchThatCannotReadTheMediaFails() {
        val session = open(project("lisbon", take("take")))
        track(session, "take")
        finder.awaitCall(0).answer.complete { null }
        assertEquals(
            FollowFaces.Note.Failed,
            awaitStatus("lisbon", "take") { it.note != null }.note,
        )
    }

    @Test
    fun clipsOfOneMediaTakeTurns() {
        val session = open(project("lisbon", take("first"), take("second")))
        track(session, "first")
        val first = finder.awaitCall(0)
        track(session, "second")
        assertEquals(0f, status("lisbon", "second")?.progress)
        Thread.sleep(STOP_SEEN_MS)
        assertEquals(listOf("first"), finder.calls.map { it.clipId })

        first.answer.complete { faceAlong(take("first")) }
        assertEquals("second", finder.awaitCall(1).clipId)
    }

    @Test
    fun turnedOffWhileItWaitsAClipLeavesTheQueue() {
        val session = open(project("lisbon", take("first"), take("second")))
        track(session, "first")
        val first = finder.awaitCall(0)
        track(session, "second")
        followFaces.stop("lisbon", "second")
        assertNull(status("lisbon", "second"))

        first.answer.complete { faceAlong(take("first")) }
        awaitThat { session.clip("first")?.mask?.followFace == true }
        Thread.sleep(STOP_SEEN_MS)
        assertEquals(listOf("first"), finder.calls.map { it.clipId })
        assertNull(status("lisbon", "second"))
    }

    // Off, and the project closed.

    @Test
    fun offStopsTheSearchAndLeavesTheMaskWhereItIs() {
        val session = open(project("lisbon", take("take")))
        val board = board("lisbon", "take")
        board.awaitState { it.clip != null }
        board.followFace(true)
        val call = finder.awaitCall(0)
        board.awaitState { it.tracking == 0f }

        board.followFace(false)
        awaitThat { call.sawStopped }
        val state = board.awaitState { it.tracking == null }
        assertNull(state.note)
        assertEquals(take("take"), session.clip("take"))
        assertFalse(session.state.value.canUndo)
    }

    /** The desktop's `an_answer_after_off_leaves_follow_face_off`. */
    @Test
    fun anAnswerAfterOffIsNotApplied() {
        finder.deaf = true
        val session = open(project("lisbon", take("take")))
        val board = board("lisbon", "take")
        board.awaitState { it.clip != null }
        board.followFace(true)
        val call = finder.awaitCall(0)

        board.followFace(false)
        call.answer.complete { faceAlong(take("take")) }
        awaitThat { call.answered }
        Thread.sleep(STOP_SEEN_MS)

        assertEquals(take("take"), session.clip("take"))
        assertFalse(session.state.value.canUndo)
        assertNull(status("lisbon", "take"))
    }

    /**
     * Off right after the path landed, before the screen saw it: Off reads the clip from the
     * session, so the path is turned off too.
     */
    @Test
    fun offRightAfterThePathLandsTurnsItOff() {
        val session = open(project("lisbon", take("take")))
        val board = board("lisbon", "take")
        board.awaitState { it.clip != null }
        board.followFace(true)
        val call = finder.awaitCall(0)
        call.answer.complete { faceAlong(take("take")) }
        // The main looper is not run here, so the screen's collector has not seen the path.
        val until = System.currentTimeMillis() + 5_000
        while (session.clip("take")?.mask?.followFace != true &&
            System.currentTimeMillis() < until
        ) {
            Thread.sleep(5)
        }
        assertTrue(session.clip("take")!!.mask!!.followFace)
        assertFalse(board.state.value.clip!!.mask!!.followFace)

        board.followFace(false)
        assertFalse(session.clip("take")!!.mask!!.followFace)
        assertTrue(session.clip("take")!!.maskKeyframes.isEmpty())
    }

    /**
     * A search reports its progress after each batch and looks for a stop only before the next
     * one, so one more report can follow an off: it shows nothing.
     */
    @Test
    fun aReportAfterOffShowsNothing() {
        finder.deaf = true
        open(project("lisbon", take("take")))
        val board = board("lisbon", "take")
        board.awaitState { it.clip != null }
        board.followFace(true)
        val call = finder.awaitCall(0)

        board.followFace(false)
        call.progress = 0.5f
        Thread.sleep(STOP_SEEN_MS)
        assertNull(status("lisbon", "take"))
        assertNull(board.awaitState { true }.tracking)
    }

    @Test
    fun closingTheProjectStopsTrackingAndForgetsItsNotes() {
        open(project("lisbon", take("take", media = talk), take("empty", media = walk)))
        val board = board("lisbon", "take")
        board.awaitState { it.clip != null }
        board.followFace(true)
        val call = finder.awaitCall(0)
        call.progress = 0.3f
        // Another clip has a note.
        val other = board("lisbon", "empty")
        other.awaitState { it.clip != null }
        other.followFace(true)
        finder.awaitCallFor("empty").answer.complete { noFaceAlong(take("empty")) }
        other.awaitState { it.note == FollowFaces.Note.NoFace }
        board.awaitState { it.tracking == 0.3f }

        // The screens and then the editor let go: the last release closes the project.
        board.leave()
        other.leave()
        runBlocking { projects.release("lisbon") }

        awaitThat { call.sawStopped }
        awaitThat { followFaces.statuses.value.isEmpty() }
        // Opening it again waits for the close, its last save included.
        open("lisbon")
        val saved = files.read("lisbon")!!.layers.flatMap { it.clips }
        assertTrue(saved.none { it.mask?.followFace == true || it.maskKeyframes.isNotEmpty() })

        // Opened again: the switch is off and no note shows.
        val reopened = board("lisbon", "take").awaitState { it.clip != null }
        assertNull(reopened.tracking)
        assertNull(reopened.note)
        assertFalse(reopened.clip!!.mask!!.followFace)
        assertNull(board("lisbon", "empty").awaitState { it.clip != null }.note)
    }

    // The clip rule: the path lands only while it still fits the clip.

    @Test
    fun aMovedClipKeepsItsPath() {
        assertApplied(MoveClip("take", 4_000_000))
    }

    @Test
    fun aClipTrimmedAtItsStartChanged() = assertChanged(TrimClip("take", Edge.Start, 2_000_000))

    @Test
    fun aClipTrimmedAtItsEndKeepsItsPath() {
        assertApplied(TrimClip("take", Edge.End, 3_000_000))
    }

    @Test
    fun theLeftPartOfASplitClipKeepsItsPath() {
        val session = assertApplied(SplitClip("take", 2_500_000) { "right" })
        assertFalse(session.clip("right")!!.mask!!.followFace)
        assertTrue(session.clip("right")!!.maskKeyframes.isEmpty())
    }

    @Test
    fun aSpedUpClipChanged() = assertChanged(SetSpeed("take", Speed(rate = 2.0)))

    @Test
    fun aReversedClipChanged() = assertChanged(SetSpeed("take", Speed(reverse = true)))

    /** The boxes are moved by the stabilization, so a path found before it doesn't fit (b). */
    @Test
    fun aSteadiedClipChanged() = assertChanged(SetStabilize("take", Stabilization()))

    /** Other media at the same media times is other frames (a). */
    @Test
    fun aClipOnOtherMediaChanged() {
        // Played from 0 s, so the replaced media plays the same media times (c holds).
        val fromZero = take("take").copy(source = MediaRef(talk.id, 0, 3_000_000))
        val session = open(project("lisbon", fromZero))
        track(session, "take")
        val call = finder.awaitCall(0)
        assertNull(session.edit(ReplaceMedia("take", walk.id)))
        assertEquals(MediaRef(walk.id, 0, 3_000_000), session.clip("take")!!.source)
        call.answer.complete { faceAlong(fromZero) }
        assertEquals(
            FollowFaces.Note.Changed,
            awaitStatus("lisbon", "take") { it.note != null }.note,
        )
        assertFalse(session.clip("take")!!.mask!!.followFace)
        assertTrue(session.clip("take")!!.maskKeyframes.isEmpty())
    }

    /** A moved clip's mask keeps its look from the clip's moment where Follow face began (R1). */
    @Test
    fun aMovedClipKeepsTheLookOfItsMoment() {
        val keyed = take("take").copy(
            maskKeyframes = listOf(
                Keyframe(0, Mask(MaskShape.Oval, feather = 0.01f, effect = "mosaic")),
                Keyframe(3_000_000, Mask(MaskShape.Oval, feather = 0.3f, effect = "mosaic")),
            ),
        )
        val look = keyed.maskAt(1_000_000)!!.feather
        val session = open(project("lisbon", keyed))
        track(session, "take")
        val call = finder.awaitCall(0)
        assertNull(session.edit(MoveClip("take", 4_000_000)))
        call.answer.complete { faceAlong(keyed) }
        awaitThat { session.clip("take")?.mask?.followFace == true }
        assertEquals(look, session.clip("take")!!.maskKeyframes.first().value.feather, 1e-6f)
    }

    @Test
    fun aDeletedClipIsForgotten() {
        val session = searchedWhile(DeleteClip("take"))
        awaitThat { followFaces.statuses.value.isEmpty() }
        assertNull(session.clip("take"))
        assertFalse(followFaces.isTracking("lisbon", "take"))
    }

    @Test
    fun aLockedLayerFails() {
        val session = searchedWhile(SetLayerLocked("L1", true))
        assertEquals(
            FollowFaces.Note.Failed,
            awaitStatus("lisbon", "take") { it.note != null }.note,
        )
        assertFalse(session.clip("take")!!.mask!!.followFace)
    }

    /** A duplicated project keeps its clip ids: each project's clip has its own search. */
    @Test
    fun theSameClipIdInTwoProjectsKeepsItsOwnNote() {
        val lisbon = open(project("lisbon", take("take")))
        val copy = open(project("lisbon-copy", take("take")))
        track(lisbon, "take")
        val first = finder.awaitCall(0)
        track(copy, "take")
        val second = finder.awaitCall(1)

        first.answer.complete { noFaceAlong(take("take")) }
        awaitThat { status("lisbon", "take")?.note == FollowFaces.Note.NoFace }
        assertEquals(0f, status("lisbon-copy", "take")?.progress)
        second.answer.complete { faceAlong(take("take")) }
        awaitThat { copy.clip("take")?.mask?.followFace == true }

        assertNull(status("lisbon-copy", "take"))
        assertEquals(FollowFaces.Note.NoFace, status("lisbon", "take")?.note)
        assertFalse(lisbon.clip("take")!!.mask!!.followFace)
    }

    /** The search of the probe's clip, with [meanwhile] edited before its answer. */
    private fun searchedWhile(meanwhile: EditCommand): ProjectSession {
        val session = open(project("lisbon", take("take")))
        track(session, "take")
        val call = finder.awaitCall(0)
        assertNull(session.edit(meanwhile))
        call.answer.complete { faceAlong(take("take")) }
        return session
    }

    private fun assertApplied(meanwhile: EditCommand): ProjectSession {
        val session = searchedWhile(meanwhile)
        awaitThat { session.clip("take")?.mask?.followFace == true }
        assertTrue(session.clip("take")!!.maskKeyframes.isNotEmpty())
        assertNull(status("lisbon", "take"))
        return session
    }

    private fun assertChanged(meanwhile: EditCommand) {
        val session = searchedWhile(meanwhile)
        assertEquals(
            FollowFaces.Note.Changed,
            awaitStatus("lisbon", "take") { it.note != null }.note,
        )
        assertFalse(session.clip("take")!!.mask!!.followFace)
        assertTrue(session.clip("take")!!.maskKeyframes.isEmpty())
    }

    private fun video(id: String) = MediaAsset(
        id = id,
        uri = "content://media/$id",
        kind = MediaKind.Video,
        displayName = "$id.mp4",
        durationUs = 10_000_000,
        width = 1920,
        height = 1080,
    )

    /** The probe's clip: 3 s at 1 s on the timeline, playing 2 to 5 s of its media. */
    private fun take(id: String, media: MediaAsset = talk) = Clip(
        id = id,
        type = ClipType.Video,
        startUs = 1_000_000,
        durationUs = 3_000_000,
        source = MediaRef(media.id, 2_000_000, 5_000_000),
        effects = listOf(Effect("mosaic", 1f)),
        mask = Mask(MaskShape.Oval, feather = 0.04f, effect = "mosaic"),
    )

    /** A project with each of [clips] on a layer of its own, L1 for the first. */
    private fun project(
        id: String,
        vararg clips: Clip,
        assets: List<MediaAsset> = listOf(talk, walk),
    ) = Project(
        id = id,
        name = id,
        media = assets,
        layers = clips.mapIndexed { i, clip -> Layer("L${i + 1}", clips = listOf(clip)) },
    )

    /** Writes [project] and holds its session, as the editor does. */
    private fun open(project: Project): ProjectSession {
        files.write(project)
        return open(project.id)
    }

    private fun open(id: String): ProjectSession = runBlocking { projects.acquire(id) }!!

    /** Follow face turned on for [clipId] with the mask's face, as the Masks screen does. */
    private fun track(session: ProjectSession, clipId: String) =
        followFaces.start(session, clipId, atUs = 1_000_000, near = null, effect = "mosaic")

    /** The Masks screen on [clipId], open until it [leave]s or the test ends. */
    private fun board(projectId: String, clipId: String): MasksViewModel {
        val board = MasksViewModel(
            projects = projects,
            followFaces = followFaces,
            mediaCache = cache,
            appScope = scope,
            savedState = SavedStateHandle(
                mapOf("projectId" to projectId, "clipId" to clipId, "playheadUs" to 2_000_000L),
            ),
        )
        val store = ViewModelStore()
        val factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = board as T
        }
        ViewModelProvider(store, factory)[MasksViewModel::class.java]
        boards[board] = store
        return board
    }

    /** The screen closes: its store is cleared, which runs onCleared and ends viewModelScope. */
    private fun MasksViewModel.leave() {
        boards.remove(this)!!.clear()
    }

    private fun status(projectId: String, clipId: String): FollowFaces.Status? =
        followFaces.statuses.value[FollowFaces.Key(projectId, clipId)]

    private fun awaitStatus(
        projectId: String,
        clipId: String,
        done: (FollowFaces.Status) -> Boolean,
    ): FollowFaces.Status {
        awaitThat { status(projectId, clipId)?.let(done) == true }
        return status(projectId, clipId)!!
    }

    private fun ProjectSession.clip(id: String): Clip? = project.findClip(id)?.second

    /** Runs the main looper until [done], while the work off the main thread goes on. */
    private fun awaitThat(done: () -> Boolean) {
        repeat(AWAIT_TRIES) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            Thread.sleep(10)
        }
        error("Never got there: ${followFaces.statuses.value}, calls ${finder.calls}")
    }

    private fun MasksViewModel.awaitState(done: (MasksUiState) -> Boolean): MasksUiState {
        awaitThat { state.value.loaded && done(state.value) }
        return state.value
    }

    private fun FakeFinder.awaitCall(index: Int): FakeFinder.Call {
        awaitThat { calls.size > index }
        return calls[index]
    }

    private fun FakeFinder.awaitCallFor(clipId: String): FakeFinder.Call {
        awaitThat { calls.any { it.clipId == clipId } }
        return calls.first { it.clipId == clipId }
    }

    /** A face moving right along [clip], at every sample. */
    private fun faceAlong(clip: Clip): List<FaceSample> =
        (0 until clip.durationUs step FaceTracking.SAMPLE_US).map {
            FaceSample(it, FaceBox(0.3f + it / 30_000_000f, 0.4f, 0.1f, 0.12f))
        }

    private fun noFaceAlong(clip: Clip): List<FaceSample> =
        (0 until clip.durationUs step FaceTracking.SAMPLE_US).map { FaceSample(it, null) }

    /** The face finder, answering when a test lets it. */
    private class FakeFinder : FaceFinder {
        /** One search: the test sets its progress and lets it answer. */
        class Call(val clipId: String) {
            @Volatile
            var progress: Float? = null
            val answer = CompletableFuture<() -> List<FaceSample>?>()

            @Volatile
            var sawStopped = false

            @Volatile
            var answered = false

            override fun toString() = "$clipId(stopped=$sawStopped, answered=$answered)"
        }

        val calls = CopyOnWriteArrayList<Call>()

        /** Searches that never look at stopped(), so they answer only when let. */
        @Volatile
        var deaf = false

        override fun find(
            asset: MediaAsset,
            clip: Clip,
            atUs: Long,
            near: FaceBox?,
            onProgress: (Float) -> Unit,
            stopped: () -> Boolean,
        ): List<FaceSample>? {
            val call = Call(clip.id).also { calls += it }
            try {
                var reported: Float? = null
                while (!call.answer.isDone) {
                    if (!deaf && stopped()) {
                        call.sawStopped = true
                        return null
                    }
                    call.progress?.takeIf { it != reported }?.let {
                        onProgress(it)
                        reported = it
                    }
                    Thread.sleep(5)
                }
                return call.answer.get().invoke()
            } finally {
                call.answered = true
            }
        }
    }

    /** Home's index, which nothing here reads. */
    private object NoIndex : ProjectIndexDao {
        override fun observeAll(): Flow<List<ProjectIndexEntry>> = flowOf(emptyList())

        override suspend fun get(id: String): ProjectIndexEntry? = null

        override suspend fun upsert(entry: ProjectIndexEntry) = Unit

        override suspend fun delete(id: String) = Unit
    }

    private companion object {
        const val AWAIT_TRIES = 500

        /** Long enough for a search to see stopped() many times over (it looks every 5 ms). */
        const val STOP_SEEN_MS = 150L
    }
}
