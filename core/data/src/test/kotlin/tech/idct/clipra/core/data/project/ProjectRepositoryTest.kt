package tech.idct.clipra.core.data.project

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import tech.idct.clipra.core.data.db.ClipraDatabase
import tech.idct.clipra.core.model.AspectRatio
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Effect
import tech.idct.clipra.core.model.Format
import tech.idct.clipra.core.model.FrameRate
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.Layout
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.ProjectJson
import tech.idct.clipra.core.model.Resolution
import tech.idct.clipra.core.model.SharedCopies
import tech.idct.clipra.core.model.edit.AddClip
import tech.idct.clipra.core.model.edit.EditRejected
import tech.idct.clipra.core.model.edit.LayerTarget
import tech.idct.clipra.core.model.edit.RelinkMedia
import tech.idct.clipra.core.model.edit.SetLayerLocked
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ProjectRepositoryTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var database: ClipraDatabase
    private lateinit var repository: ProjectRepository
    private lateinit var directory: File
    private lateinit var copies: SharedCopies
    private var now = 1_000L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, ClipraDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        directory = folder.newFolder("projects")
        copies = SharedCopies(folder.newFolder(SharedCopies.FOLDER))
        repository = ProjectRepository(
            files = ProjectFiles(directory),
            index = database.projectIndexDao(),
            clock = { now },
            io = UnconfinedTestDispatcher(),
            copies = copies,
        )
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun createdProjectsAppearOnHomeWithTheirFormat() = runTest {
        val format =
            Format(
                ratio = AspectRatio.Landscape16x9,
                layout = Layout.Grid2x2,
                resolution = Resolution.UHD,
            )
        val project = repository.create("Unboxing split-screen", format)

        val recent = repository.observeRecent().first()

        assertEquals(1, recent.size)
        with(recent.single()) {
            assertEquals(project.id, id)
            assertEquals("Unboxing split-screen", name)
            assertEquals(AspectRatio.Landscape16x9, ratio)
            assertEquals(Layout.Grid2x2, layout)
            assertEquals(Resolution.UHD, resolution)
            assertEquals(1_000L, updatedAtMillis)
        }
        assertEquals(project, repository.load(project.id))
    }

    @Test
    fun savingUpdatesDurationAndOrdersByLastEdited() = runTest {
        val first = repository.create("First", Format())
        now = 2_000
        val second = repository.create("Second", Format())
        now = 3_000
        val clip = Clip("c", ClipType.Photo, startUs = 0, durationUs = 42_000_000)
        repository.save(first.copy(layers = listOf(Layer("L1", clips = listOf(clip)))))

        val recent = repository.observeRecent().first()

        assertEquals(listOf(first.id, second.id), recent.map { it.id })
        assertEquals(42_000_000L, recent.first().durationUs)
    }

    /** Home's frames show each cell's first picture (Main board). */
    @Test
    fun theIndexKeepsEachCellsPicture() = runTest {
        val project = repository.create("Unboxing split-screen", Format(layout = Layout.Split2))
        val sky = Clip("a", ClipType.Video, 0, 5_000_000, MediaRef("sky", 0, 5_000_000), cell = 1)
        repository.save(project.copy(layers = listOf(Layer("L1", clips = listOf(sky)))))

        assertEquals(listOf(null, "sky"), repository.observeRecent().first().single().pictures)
    }

    @Test
    fun renameDuplicateAndDelete() = runTest {
        val project = repository.create("Morning run", Format())

        repository.rename(project.id, "Evening run")
        assertEquals("Evening run", repository.load(project.id)!!.name)

        val copy = repository.duplicate(project.id, "Evening run copy")!!
        assertNotEquals(project.id, copy.id)
        assertEquals(2, repository.observeRecent().first().size)

        repository.delete(project.id)
        assertNull(repository.load(project.id))
        assertFalse(File(directory, project.id).exists())
        assertEquals(listOf(copy.id), repository.observeRecent().first().map { it.id })
    }

    @Test
    fun aSessionAutosavesEditsUndoAndRedo() = runTest {
        val project = repository.create("Lisbon weekend", Format())
        val session = repository.open(project.id, backgroundScope)!!
        assertFalse(session.state.value.canUndo)

        assertNull(session.edit { it.copy(name = "Lisbon, day one") })
        assertTrue(session.state.value.canUndo)
        assertFalse(session.state.value.canRedo)
        session.flush()
        assertEquals("Lisbon, day one", repository.load(project.id)!!.name)
        assertTrue(repository.observeRecent().first().any { it.name == "Lisbon, day one" })

        session.undo()
        assertTrue(session.state.value.canRedo)
        session.flush()
        assertEquals("Lisbon weekend", repository.load(project.id)!!.name)
    }

    @Test
    fun aRefusedEditIsReported() = runTest {
        val project = repository.create("Locked", Format())
        val session = repository.open(project.id, backgroundScope)!!
        session.edit(SetLayerLocked("L1", true))
        val refused = session.edit(
            AddClip(Clip("c", ClipType.Photo, 0, 1_000_000), LayerTarget.Existing("L1")),
        )
        assertEquals(EditRejected.Reason.LayerLocked, refused?.reason)
    }

    @Test
    fun openProjectsShareOneSessionUntilTheLastRelease() = runTest {
        val project = repository.create("Shared", Format())
        val open = OpenProjects(repository, backgroundScope)
        val editor = open.acquire(project.id)!!
        val filters = open.acquire(project.id)!!
        assertSame(editor, filters)
        filters.edit { it.copy(name = "Renamed") }
        assertTrue(editor.state.value.canUndo)

        open.release(project.id)
        assertSame(editor, open.acquire(project.id))
        open.release(project.id)
        open.release(project.id)
        // Closed and saved; opening again starts a new session.
        assertEquals("Renamed", repository.load(project.id)!!.name)
        assertNotSame(editor, open.acquire(project.id))
        assertNull(open.acquire("missing"))
    }

    /** A voiceover (#41) goes with the last project that uses it. */
    @Test
    fun recordingsGoWithTheLastProjectUsingThem() = runTest {
        val recordings = folder.newFolder("recordings")
        val voice = File(recordings, "a.m4a").apply { writeText("voice") }
        val picked = File(recordings, "picked.m4a").apply { writeText("not recorded") }
        val project = repository.create("Voiceover", Format())
        repository.save(
            project.copy(
                media = listOf(
                    MediaAsset("a", voice.toURI().toString(), MediaKind.Audio, recorded = true),
                    MediaAsset("p", picked.toURI().toString(), MediaKind.Audio),
                ),
            ),
        )
        val copy = repository.duplicate(project.id, "Voiceover copy")!!

        repository.delete(project.id)
        // The copy still plays it.
        assertTrue(voice.exists())

        repository.delete(copy.id)
        assertFalse(voice.exists())
        // Media picked from the phone is never deleted.
        assertTrue(picked.exists())
    }

    /**
     * Clipra's copy of a shared item (#338) goes with the last project that uses it, however its
     * link is written, and media picked from the phone stays.
     */
    @Test
    fun sharedCopiesGoWithTheLastProjectUsingThem() = runTest {
        val copy = File(copies.folder, "abc.mp4").apply { writeText("copy") }
        val picked = folder.newFile("picked.mp4").apply { writeText("picked") }
        val project = repository.create("Shared", Format())
        repository.save(
            project.copy(
                media = listOf(
                    MediaAsset("abc", "file://${copy.absolutePath}", MediaKind.Video),
                    MediaAsset("p", picked.toURI().toString(), MediaKind.Video),
                ),
            ),
        )
        val duplicate = repository.duplicate(project.id, "Shared copy")!!
        // A third project links the same copy, written as File.toURI writes it.
        val other = repository.create("Same copy", Format())
        repository.save(
            other.copy(media = listOf(MediaAsset("abc", copy.toURI().toString(), MediaKind.Video))),
        )

        repository.delete(project.id)
        assertTrue(copy.exists())
        repository.delete(duplicate.id)
        assertTrue(copy.exists())

        repository.delete(other.id)
        assertFalse(copy.exists())
        assertTrue(picked.exists())
    }

    /**
     * Only a file directly inside the copies' folder is a copy: a project, here one imported from
     * a file, whose links point anywhere else (another project's document, a path that climbs out
     * of the folder, a folder inside it, a picked file) deletes none of them.
     */
    @Test
    fun aLinkOutsideTheCopiesFolderIsNeverDeleted() = runTest {
        val target = repository.create("Target", Format())
        val document = File(directory, "${target.id}/project.json")
        val deeper = File(copies.folder, "deeper/abc.mp4").apply {
            parentFile!!.mkdirs()
            writeText("deeper")
        }
        val picked = folder.newFile("picked.mp4").apply { writeText("picked") }
        val links = listOf(
            "file://${document.absolutePath}",
            "file://${copies.folder.absolutePath}/../projects/${target.id}/project.json",
            "file://${deeper.absolutePath}",
            picked.toURI().toString(),
        )
        val project = Project(
            id = "links",
            name = "Links",
            media = links.mapIndexed { i, link -> MediaAsset("m$i", link, MediaKind.Video) },
        )
        val imported = repository.import(ProjectJson().encode(project))

        repository.delete(imported.id)

        assertTrue(document.exists())
        assertEquals(target, repository.load(target.id))
        assertTrue(deeper.exists())
        assertTrue(picked.exists())
    }

    /**
     * A project made on Clipra Desktop opens here (#339). The file is the desktop's own: written
     * by its `ProjectJson` (`clipra-model`), with its media linked by a `file://` URI and named
     * by the desktop's fingerprint of the file, which `MediaInspector` computes the same
     * (`MediaInspectorTest.theFingerprintIsTheDesktops`).
     */
    @Test
    fun aProjectFileFromTheDesktopOpensWithItsMediaFoundByFingerprint() = runTest {
        val document = javaClass.getResource("/desktop-night-tram.json")!!.readText()

        val imported = repository.import(document)

        assertNotEquals("6f1c2a9e-0d4b-4c1e-9a7f-3b2d1e0c5a48", imported.id)
        assertEquals(imported, repository.load(imported.id))
        assertEquals(listOf("Night tram"), repository.observeRecent().first().map { it.name })
        assertEquals(AspectRatio.Landscape16x9, imported.format.ratio)
        assertEquals(FrameRate.Fps25, imported.format.frameRate)
        assertEquals(1_765_000_000_000, imported.createdAtMillis)
        val tram = imported.media.single()
        assertEquals(DESKTOP_TRAM_ID, tram.id)
        assertEquals("file:///home/ola/Wideo/tramwaj%20noc%C4%85.mp4", tram.uri)
        assertEquals("tramwaj nocą.mp4", tram.displayName)
        assertEquals(3_145_851, tram.sizeBytes)
        val video = imported.layers[0].clips.single()
        assertEquals(MediaRef(DESKTOP_TRAM_ID, 1_000_000, 7_000_000), video.source)
        assertEquals(listOf(Effect("warm", 0.6f)), video.effects)
        // The desktop's length of In (#332) is kept.
        assertEquals(300_000L, imported.layers[1].clips.single().animation?.enterUs)

        // Found on this phone: the same file has the same fingerprint, so only the link changes
        // and every clip comes back as the desktop left it.
        val found = tram.copy(uri = "content://media/picker/0/video/77")
        val session = repository.open(imported.id, backgroundScope)!!
        assertNull(session.edit(RelinkMedia(DESKTOP_TRAM_ID, found)))
        session.flush()
        val relinked = repository.load(imported.id)!!
        assertEquals(listOf(found), relinked.media)
        assertEquals(imported.layers, relinked.layers)
    }

    @Test
    fun theSameFileImportedTwiceGivesTwoProjects() = runTest {
        val document = javaClass.getResource("/desktop-night-tram.json")!!.readText()

        val first = repository.import(document)
        val second = repository.import(document)

        assertNotEquals(first.id, second.id)
        assertEquals(2, repository.observeRecent().first().size)
    }

    /** A project's own file, saved on this phone and taken back in, is the same project. */
    @Test
    fun aProjectSavedHereImportsAsItWas() = runTest {
        val project = repository.create("Lisbon weekend", Format(ratio = AspectRatio.Square1x1))
        val video = MediaAsset("v", "content://media/picker/0/video/42", MediaKind.Video)
        repository.save(project.copy(media = listOf(video)))
        val saved = repository.load(project.id)!!

        val imported = repository.import(ProjectJson().encode(saved))

        assertEquals(saved.copy(id = imported.id), imported)
    }

    /** Deleting an import never deletes a voiceover: it belongs to the project it came from. */
    @Test
    fun anImportedProjectOwnsNoRecordings() = runTest {
        val voice = File(folder.newFolder("recordings"), "a.m4a").apply { writeText("voice") }
        val project = repository.create("Voiceover", Format())
        val recording = MediaAsset("a", voice.toURI().toString(), MediaKind.Audio, recorded = true)
        val document = ProjectJson().encode(project.copy(media = listOf(recording)))

        val imported = repository.import(document)
        assertFalse(imported.media.single().recorded)
        repository.delete(imported.id)

        assertTrue(voice.exists())
    }

    @Test
    fun aFileFromANewerClipraIsRefused() = runTest {
        val document = javaClass.getResource("/desktop-night-tram.json")!!.readText()
            .replace("\"version\":1", "\"version\":99")

        assertThrows(ProjectJson.NewerVersionException::class.java) {
            runBlocking { repository.import(document) }
        }
        assertEquals(emptyList<ProjectSummary>(), repository.observeRecent().first())
    }

    @Test
    fun aFileThatIsNotAProjectIsRefused() = runTest {
        for (document in listOf("", "not json", "[]", "{}", "{\"name\":\"No id\"}")) {
            assertThrows(document, Exception::class.java) {
                runBlocking { repository.import(document) }
            }
        }
        assertEquals(emptyList<ProjectSummary>(), repository.observeRecent().first())
    }

    /** Ids name files in the caches, so one that is a path would write outside them. */
    @Test
    fun idsThatAreNotPlainNamesAreRefused() = runTest {
        val project = repository.create("Paths", Format())
        val clip = Clip(id = "c1", type = ClipType.Video, startUs = 0, durationUs = 1_000_000)
        val unsafe = listOf(
            project.copy(media = listOf(MediaAsset("../../files/x", "file:///x", MediaKind.Video))),
            project.copy(layers = listOf(Layer("L1", clips = listOf(clip.copy(id = "a/b"))))),
            project.copy(
                layers = listOf(
                    Layer("L1", clips = listOf(clip.copy(source = MediaRef("..", 0, 1)))),
                ),
            ),
        )
        for (document in unsafe.map { ProjectJson().encode(it) }) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { repository.import(document) }
            }
        }
        assertEquals(listOf(project.id), repository.observeRecent().first().map { it.id })
    }

    private companion object {
        /** The desktop's fingerprint of the tram video in `desktop-night-tram.json`. */
        const val DESKTOP_TRAM_ID =
            "5da8c3c3b345dea82b32236150c8894d2036912181cbae24241dc88f0e28d985"
    }
}
