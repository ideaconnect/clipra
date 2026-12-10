package tech.idct.clipra.feature.text

import android.os.Looper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import org.junit.After
import org.junit.Assert.assertEquals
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
import tech.idct.clipra.core.data.settings.TextTemplateRepository
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.model.Background
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Format
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Recordings
import tech.idct.clipra.core.model.SharedCopies
import tech.idct.clipra.core.model.TextColors
import tech.idct.clipra.core.model.TextTemplate
import tech.idct.clipra.core.model.TextTemplates
import java.io.File

/**
 * The Text board's template list follows the project's background (#335): the built-in Text
 * card takes the project's colours, the other built-ins stay as they are, and a tap on it adds a
 * card in the same colours.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class TextViewModelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun theTextCardFollowsTheBackgroundAndTheOtherBuiltInsDoNot() {
        val board = open(Background.White)
        // The templates list is WhileSubscribed: without a collector it never leaves builtIn.
        board.templates.launchIn(scope)

        val templates = awaitTemplates(board) { list ->
            list.first { it.id == TextTemplates.CARD }.spec.background == TextColors.WHITE
        }
        val card = templates.first { it.id == TextTemplates.CARD }
        assertEquals(TextColors.BLACK, card.spec.color)
        assertEquals(
            TextTemplates.builtIn.filterNot { it.id == TextTemplates.CARD },
            templates.filterNot { it.id == TextTemplates.CARD },
        )

        val addedId = board.addText("Day one", card, 0L)
        val state = board.awaitState { it.clip?.id == addedId }
        assertEquals(ClipType.TextCard, state.clip?.type)
        assertEquals(TextColors.WHITE, state.clip?.text?.background)
        assertEquals(TextColors.BLACK, state.clip?.text?.color)
    }

    /** A [TextViewModel] over a new project with [background], as the Text board gets it. */
    private fun open(background: Background): TextViewModel {
        val project = Project(id = "p", name = "p", format = Format(background = background))
        val files = ProjectFiles(folder.newFolder("projects")).apply { write(project) }
        val copies = SharedCopies(File(folder.root, "shared"))
        val recordings = Recordings(File(folder.root, Recordings.FOLDER))
        val repository =
            ProjectRepository(files, NoIndex, { 0L }, Dispatchers.IO, copies, recordings)
        return TextViewModel(
            projects = OpenProjects(repository, scope),
            templateStore = TextTemplateRepository(store("templates")),
            mediaCache = MediaCache(folder.newFolder("cache")),
            appScope = scope,
            savedState = SavedStateHandle(mapOf("projectId" to project.id)),
        )
    }

    private fun store(name: String) = PreferenceDataStoreFactory.create(scope = scope) {
        File(folder.root, "$name.preferences_pb")
    }

    /** Runs the main looper until [done], and fails after about 3 s. */
    private fun awaitTemplates(
        board: TextViewModel,
        done: (List<TextTemplate>) -> Boolean,
    ): List<TextTemplate> {
        repeat(300) {
            shadowOf(Looper.getMainLooper()).idle()
            if (done(board.templates.value)) return board.templates.value
            Thread.sleep(10)
        }
        error("The board's templates never got there: ${board.templates.value}")
    }

    /** Runs the main looper until [done], while the board's own work off it ends. */
    private fun TextViewModel.awaitState(done: (TextUiState) -> Boolean): TextUiState {
        repeat(300) {
            shadowOf(Looper.getMainLooper()).idle()
            if (state.value.loaded && done(state.value)) return state.value
            Thread.sleep(10)
        }
        error("The board never got there: ${state.value}")
    }

    /** Home's index, which the Text board doesn't read. */
    private object NoIndex : ProjectIndexDao {
        override fun observeAll(): Flow<List<ProjectIndexEntry>> = flowOf(emptyList())

        override suspend fun get(id: String): ProjectIndexEntry? = null

        override suspend fun upsert(entry: ProjectIndexEntry) = Unit

        override suspend fun delete(id: String) = Unit
    }
}
