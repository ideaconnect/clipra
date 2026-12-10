package tech.idct.clipra.feature.home

import android.os.Looper
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import tech.idct.clipra.core.data.db.ProjectIndexDao
import tech.idct.clipra.core.data.db.ProjectIndexEntry
import tech.idct.clipra.core.data.project.ProjectFiles
import tech.idct.clipra.core.data.project.ProjectRepository
import tech.idct.clipra.core.designsystem.ClipraTheme
import tech.idct.clipra.core.model.Recordings
import tech.idct.clipra.core.model.SharedCopies
import java.io.File

/**
 * New project opened by another app's share (#338), through its route as the app composes it:
 * Create hands the share on to the new project, and Back, the screen's or the system's, leaves
 * the share untaken.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xhdpi")
class NewProjectShareTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val shared =
        listOf("content://com.example.sharing/b", "content://com.example.sharing/a")

    private val created = mutableListOf<String>()
    private var createdWithShared: Pair<String, List<String>>? = null
    private var backs = 0
    private var leaves = 0
    private lateinit var back: OnBackPressedDispatcher

    private fun showShare() {
        val repository = ProjectRepository(
            files = ProjectFiles(folder.newFolder("projects")),
            index = NoIndex,
            clock = { 0L },
            io = Dispatchers.IO,
            copies = SharedCopies(File(folder.root, SharedCopies.FOLDER)),
            recordings = Recordings(File(folder.root, Recordings.FOLDER)),
        )
        val actions = NewProjectActions(
            onBack = { backs++ },
            onCreated = { id, _ -> created += id },
            onCreatedWithShared = { id, links -> createdWithShared = id to links },
            onLeaveShare = { leaves++ },
        )
        val viewModel = NewProjectViewModel(repository, SavedStateHandle())
        compose.setContent {
            back = LocalOnBackPressedDispatcherOwner.current!!.onBackPressedDispatcher
            ClipraTheme {
                NewProjectRoute(
                    actions = actions,
                    captions = false,
                    shared = shared,
                    viewModel = viewModel,
                )
            }
        }
    }

    @Test
    fun createOpensTheNewProjectWithTheShareInItsOrder() {
        showShare()

        compose.onNodeWithTag("create-project").performClick()

        // The project is written off the main thread, and the editor opens on it.
        compose.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            createdWithShared != null
        }
        val (id, links) = createdWithShared!!
        assertEquals(shared, links)
        assertEquals(emptyList<String>(), created)
        assertEquals(1, File(folder.root, "projects").list()!!.count { it == id })
    }

    @Test
    fun theScreensBackLeavesTheShare() {
        showShare()

        compose.onNodeWithTag("back").performClick()

        assertEquals(1, leaves)
        assertEquals(0, backs)
        assertNull(createdWithShared)
    }

    @Test
    fun theSystemsBackLeavesTheShare() {
        showShare()

        compose.runOnIdle { back.onBackPressed() }

        compose.runOnIdle {
            assertEquals(1, leaves)
            assertEquals(0, backs)
        }
    }

    /** Home's index, which New project only writes. */
    private object NoIndex : ProjectIndexDao {
        override fun observeAll(): Flow<List<ProjectIndexEntry>> = flowOf(emptyList())

        override suspend fun get(id: String): ProjectIndexEntry? = null

        override suspend fun upsert(entry: ProjectIndexEntry) = Unit

        override suspend fun delete(id: String) = Unit
    }
}
