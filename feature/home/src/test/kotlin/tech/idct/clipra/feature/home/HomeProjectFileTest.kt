package tech.idct.clipra.feature.home

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import tech.idct.clipra.core.data.project.ProjectSummary
import tech.idct.clipra.core.designsystem.ClipraTheme
import tech.idct.clipra.core.model.AspectRatio
import tech.idct.clipra.core.model.Layout
import tech.idct.clipra.core.model.Resolution

/** Home moves a project between Clipra apps as a file (#339): Save project file, Import project. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xhdpi")
class HomeProjectFileTest {
    @get:Rule
    val compose = createComposeRule()

    private val lisbon = ProjectSummary(
        id = "1",
        name = "Lisbon weekend",
        ratio = AspectRatio.Portrait9x16,
        layout = Layout.Single,
        resolution = Resolution.FHD,
        durationUs = 42_000_000,
        updatedAtMillis = 0,
    )

    private val saved = mutableListOf<ProjectSummary>()
    private var imports = 0

    private fun showHome() {
        compose.setContent {
            ClipraTheme {
                CompositionLocalProvider(LocalProjectPictures provides DesignPictures) {
                    HomeScreen(
                        recent = listOf(lisbon),
                        nowMillis = 0,
                        aiStatus = null,
                        actions = HomeActions({}, {}, {}, {}, {}, {}, {}, {}),
                        projectActions = ProjectActions(
                            onRename = {},
                            onDuplicate = {},
                            onDelete = {},
                            onSaveFile = { saved += it },
                            onImport = { imports++ },
                        ),
                    )
                }
            }
        }
    }

    @Test
    fun theProjectMenuSavesTheProjectFile() {
        showHome()

        compose.onNodeWithTag("project:1").performTouchInput { longClick() }
        compose.onNodeWithText("Save project file").performClick()

        assertEquals(listOf(lisbon), saved)
    }

    @Test
    fun importProjectSitsBesideTheProjects() {
        showHome()

        compose.onNodeWithTag("import-project").performClick()

        assertEquals(1, imports)
    }
}
