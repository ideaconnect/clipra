package tech.idct.clipra.feature.editor

import android.content.Context
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import tech.idct.clipra.core.engine.media.Cutouts
import tech.idct.clipra.core.engine.media.DecodedSounds
import tech.idct.clipra.core.engine.media.LastingAccess
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.engine.media.MediaImporter
import tech.idct.clipra.core.engine.media.Proxies
import tech.idct.clipra.core.engine.media.ReversedSounds
import tech.idct.clipra.core.engine.media.ReversedVideos
import tech.idct.clipra.core.engine.media.SoundAnalyzer
import tech.idct.clipra.core.engine.media.Stabilizer
import tech.idct.clipra.core.engine.media.VoiceCleaner
import tech.idct.clipra.core.engine.media.VoiceRecorder
import tech.idct.clipra.core.model.CaptionSpec
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.LinkGroup
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Recordings
import tech.idct.clipra.core.model.SharedCopies
import tech.idct.clipra.core.model.TextSpec
import tech.idct.clipra.core.model.Word
import tech.idct.clipra.core.model.edit.linkedPartners
import tech.idct.clipra.core.models.ModelStore
import java.io.File

/**
 * Copy, Cut and Paste of clips (#340): Paste puts the copied clip at the playhead, selects its
 * copy and is one undo step; Cut is Copy, then Delete, and keeps the clipboard when the Delete
 * is refused.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class EditorCopyPasteTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The editor's work that outlives it, apart from the autosaver, so a test can wait for it. */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var cache: MediaCache
    private lateinit var work: TestProxyWork

    private val sec = 1_000_000L

    // L1: talk (10-20 s), then tram (20-22 s). L2: talk's captions, c1 (10-12 s), c2 (13-15 s).
    // L3, locked: a logo (0-2 s).
    private val project = Project(
        id = "clipboard",
        name = "Interview",
        media = listOf(
            MediaAsset("talk", "content://gone/talk", MediaKind.Video, durationUs = 30 * sec),
            MediaAsset("tram", "content://gone/tram", MediaKind.Video, durationUs = 3 * sec),
        ),
        layers = listOf(
            Layer(
                "L1",
                clips = listOf(
                    Clip("talk", ClipType.Video, 10 * sec, 10 * sec, MediaRef("talk", 0, 10 * sec)),
                    Clip("tram", ClipType.Video, 20 * sec, 2 * sec, MediaRef("tram", 0, 2 * sec)),
                ),
            ),
            Layer(
                "L2",
                clips = listOf(caption("c1", 10 * sec), caption("c2", 13 * sec)),
            ),
            Layer(
                "L3",
                locked = true,
                clips = listOf(
                    Clip("logo", ClipType.Text, 0, 2 * sec, text = TextSpec("Interview")),
                ),
            ),
        ),
        links = listOf(LinkGroup("heard", listOf("talk", "c1", "c2"))),
    )

    private fun caption(id: String, startUs: Long) = Clip(
        id,
        ClipType.Caption,
        startUs,
        2 * sec,
        caption = CaptionSpec(listOf(Word(id, 0, sec))),
    )

    @Before
    fun setUp() {
        work = TestProxyWork(context)
        cache = MediaCache(folder.newFolder("cache"))
    }

    @After
    fun tearDown() {
        work.close(background)
        scope.cancel()
        background.cancel()
    }

    /** 11. Copy, move the playhead, Paste: the copy is selected, and one Undo takes it back. */
    @Test
    fun pasteSelectsTheCopyAtThePlayheadAndUndoesInOneStep() {
        val editor = editor()
        val opened = editor.awaitState { true }.project
        assertFalse(editor.state.value.canPaste)
        editor.select("talk")
        editor.copyClip()
        assertTrue(editor.state.value.canPaste)
        assertEquals(opened, editor.state.value.project)
        editor.select(null)
        editor.seek(22 * sec)
        // A pending Linked pick ends with the paste.
        editor.select("tram")
        editor.toggleLinked()
        assertEquals("tram", editor.state.value.linkingFrom)
        editor.dismissMessage()

        editor.pasteClip()

        val state = editor.awaitState { it.project != opened }
        val pastedId = state.selectedClipId!!
        assertNotEquals("talk", pastedId)
        assertNull(state.linkingFrom)
        val pasted = state.project!!.findClip(pastedId)!!
        assertEquals("L1", pasted.first.id)
        assertEquals(22 * sec, pasted.second.startUs)
        assertEquals(MediaRef("talk", 0, 10 * sec), pasted.second.source)
        assertEquals(2, state.project!!.linkedPartners(pastedId).size)
        assertNull(state.message)

        editor.undo()
        editor.awaitState { it.project == opened }
        assertTrue(editor.state.value.canPaste)
    }

    /** 12. Cut of a linked video takes its captions; Paste brings all three back. */
    @Test
    fun cutThenPasteBringsTheClipAndItsPartnersBack() {
        val editor = editor()
        editor.awaitState { true }
        editor.select("talk")

        editor.cutClip()

        val cut = editor.awaitState { it.project!!.findClip("talk") == null }
        assertNull(cut.project!!.findClip("c1"))
        assertNull(cut.project!!.findClip("c2"))
        // Ripple is on, as Delete has it: tram closes the gap.
        assertEquals(10 * sec, cut.project!!.findClip("tram")!!.second.startUs)
        assertTrue(cut.canPaste)
        assertNull(cut.selectedClipId)
        editor.seek(12 * sec)

        editor.pasteClip()

        val state = editor.awaitState { it.project!!.layers[0].clips.size == 2 }
        val edited = state.project!!
        val talk = edited.findClip(state.selectedClipId!!)!!.second
        assertEquals(12 * sec, talk.startUs)
        assertEquals(MediaRef("talk", 0, 10 * sec), talk.source)
        val captions = edited.linkedPartners(talk.id).map { edited.findClip(it)!! }
        assertEquals(
            listOf("L2" to 12 * sec, "L2" to 15 * sec),
            captions.map { (layer, clip) -> layer.id to clip.startUs }.sortedBy { it.second },
        )
    }

    /**
     * 13. Cut on a locked layer changes nothing, says so, and leaves the clipboard as it was;
     * Copy works there, since it changes nothing.
     */
    @Test
    fun cutOnALockedLayerKeepsTheClipboard() {
        val editor = editor()
        val opened = editor.awaitState { true }.project!!
        editor.select("tram")
        editor.copyClip()
        editor.select("logo")

        editor.cutClip()

        val refused = editor.awaitState { it.message != null }
        assertEquals(EditorMessage.LayerLocked, refused.message)
        assertEquals(opened, refused.project)
        editor.dismissMessage()
        editor.select(null)
        editor.seek(22 * sec)
        editor.pasteClip()
        val pasted = editor.awaitState { it.project != opened }
        assertEquals(
            MediaRef("tram", 0, 2 * sec),
            pasted.project!!.findClip(pasted.selectedClipId!!)!!.second.source,
        )

        // The logo's own layer is locked, so its copy goes on a new layer on top.
        editor.select("logo")
        editor.copyClip()
        editor.select(null)
        editor.seek(0)
        editor.pasteClip()
        val logo = editor.awaitState { it.project!!.layers.size == 4 }
        val copy = logo.project!!.findClip(logo.selectedClipId!!)!!
        assertEquals(logo.project!!.layers.last().id, copy.first.id)
        assertEquals("Interview", copy.second.text?.text)
        assertNull(logo.message)
    }

    /**
     * A paste that would put a partner before 0 s says so and changes nothing: the project and
     * the selection stay as they were, and the copy is kept.
     */
    @Test
    fun aPasteBeforeZeroSaysSoAndChangesNothing() {
        // c1 starts a second before talk.
        val early = project.copy(
            layers = project.layers.map { layer ->
                if (layer.id != "L2") return@map layer
                layer.copy(clips = listOf(caption("c1", 9 * sec), caption("c2", 13 * sec)))
            },
        )
        val editor = editor(early)
        val opened = editor.awaitState { true }.project!!
        editor.select("talk")
        editor.copyClip()
        editor.seek(sec / 2)

        editor.pasteClip()

        val refused = editor.awaitState { it.message != null }
        assertEquals(EditorMessage.CantSplitHere, refused.message)
        assertEquals(opened, refused.project)
        assertEquals("talk", refused.selectedClipId)
        assertTrue(refused.canPaste)
    }

    private fun editor(opening: Project = project): EditorViewModel {
        val files = ProjectFiles(folder.newFolder("projects"))
        files.write(opening)
        val copies = SharedCopies(File(folder.root, "shared"))
        val recordings = Recordings(File(folder.root, Recordings.FOLDER))
        val repository =
            ProjectRepository(files, NoIndex, { 0L }, Dispatchers.IO, copies, recordings)
        val voices = VoiceCleaner(context, cache, ModelStore(folder.newFolder("models")))
        val proxies = Proxies(context, cache)
        return EditorViewModel(
            context = context,
            projects = OpenProjects(repository, scope),
            importer = MediaImporter(context, cache, proxies, copies, LastingAccess.of(context)),
            mediaCache = cache,
            proxies = proxies,
            voices = voices,
            analyzer = SoundAnalyzer(cache, voices),
            recorder = VoiceRecorder(context, recordings),
            cutouts = Cutouts(context, cache),
            stabilizer = Stabilizer(context, cache),
            reversedSounds = ReversedSounds(context, cache),
            reversedVideos = ReversedVideos(context, cache),
            decodedSounds = DecodedSounds(context, cache),
            appScope = background,
            savedState = SavedStateHandle(mapOf("projectId" to project.id)),
        )
    }

    /** Runs the main looper until [done], while the editor's work off the main thread ends. */
    private fun EditorViewModel.awaitState(done: (EditorUiState) -> Boolean): EditorUiState {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (state.value.loaded && done(state.value)) return state.value
            Thread.sleep(10)
        }
        error("The editor never got there: ${state.value}")
    }

    /** Home's index, which the editor doesn't read. */
    private object NoIndex : ProjectIndexDao {
        override fun observeAll(): Flow<List<ProjectIndexEntry>> = flowOf(emptyList())

        override suspend fun get(id: String): ProjectIndexEntry? = null

        override suspend fun upsert(entry: ProjectIndexEntry) = Unit

        override suspend fun delete(id: String) = Unit
    }
}
