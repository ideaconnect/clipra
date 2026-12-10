package tech.idct.clipra.core.engine.export

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.ProjectJson
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * A project as a file (#339): saved to Download/Clipra as the document Clipra keeps, and a picked
 * file read back in.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ProjectFileTransferTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()

    private val project = Project(
        id = "p1",
        name = "Łódź, day one",
        media = listOf(
            MediaAsset("v", "content://media/picker/0/video/42", MediaKind.Video),
        ),
        createdAtMillis = 1_761_600_000_000,
    )

    /** A stand-in for MediaStore that keeps what was inserted and written. */
    private class FakeRows : MediaStoreFiles.Rows {
        val inserted = mutableListOf<Pair<Uri, ContentValues>>()
        val written = ByteArrayOutputStream()

        override fun insert(collection: Uri, values: ContentValues): Uri {
            inserted += collection to values
            return Uri.withAppendedPath(collection, "7")
        }

        override fun openOutputStream(uri: Uri): OutputStream = written

        override fun update(uri: Uri, values: ContentValues) = Unit

        override fun delete(uri: Uri) = Unit
    }

    private fun TestScope.transfer(rows: FakeRows = FakeRows(), maxBytes: Int = 1 shl 20) =
        ProjectFileTransfer(
            context.contentResolver,
            MediaStoreFiles(rows, StandardTestDispatcher(testScheduler)),
            maxBytes,
        )

    @Test
    fun aProjectIsSavedToDownloadClipraAsItsDocument() = runTest {
        val rows = FakeRows()

        val name = transfer(rows).save(project)

        assertEquals("lodz-day-one.clipra.json", name)
        val (collection, values) = rows.inserted.single()
        assertEquals(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            collection,
        )
        assertEquals(name, values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
        assertEquals("application/json", values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals(
            "${Environment.DIRECTORY_DOWNLOADS}/Clipra",
            values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH),
        )
        val text = rows.written.toString(Charsets.UTF_8.name())
        assertEquals(ProjectJson().encode(project), text)
        assertEquals(project, ProjectJson().decode(text))
    }

    @Test
    fun aPickedFileIsReadAsText() = runTest {
        val text = ProjectJson().encode(project)
        val file = folder.newFile("lodz-day-one.clipra.json").apply { writeText(text) }

        assertEquals(text, transfer().read(Uri.fromFile(file)))
    }

    /** A file larger than any project is not read into memory whole. */
    @Test
    fun aFileLargerThanAProjectIsRefused() = runTest {
        val file = folder.newFile("video.mp4").apply { writeBytes(ByteArray(2_000)) }
        val small = transfer(maxBytes = 1_000)

        assertThrows(IOException::class.java) {
            runBlocking { small.read(Uri.fromFile(file)) }
        }
    }
}
