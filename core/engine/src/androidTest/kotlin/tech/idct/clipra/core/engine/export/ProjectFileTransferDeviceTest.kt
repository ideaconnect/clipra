package tech.idct.clipra.core.engine.export

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import tech.idct.clipra.core.engine.media.MediaInspector
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.ProjectJson
import java.io.File

/**
 * Save project file on a phone (#339): the project's document lands in Download/Clipra through
 * MediaStore, under the project's name, and the file reads back as the same project, as Import
 * project reads one.
 */
@RunWith(AndroidJUnit4::class)
class ProjectFileTransferDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val transfer = ProjectFileTransfer(context)

    private fun asset(path: String): Uri {
        val file = File(context.cacheDir, "project-file-test/${path.substringAfterLast('/')}")
            .apply { parentFile!!.mkdirs() }
        instrumentation.context.assets.open(path).use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        return Uri.fromFile(file)
    }

    /** The saved file of [name] in Download/Clipra, newest first. */
    private fun saved(name: String): List<Uri> = context.contentResolver.query(
        MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH),
        "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
        arrayOf(name),
        "${MediaStore.MediaColumns.DATE_ADDED} DESC",
    )!!.use { rows ->
        buildList {
            while (rows.moveToNext()) {
                assertEquals("Download/Clipra/", rows.getString(1))
                val collection =
                    MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                add(ContentUris.withAppendedId(collection, rows.getLong(0)))
            }
        }
    }

    @Test
    fun aSavedProjectFileReadsBackAsTheProject() = runBlocking {
        val gray = MediaInspector.inspect(context, asset("spike/gray.mp4"))
        val project = Project(
            id = "project-file-test",
            name = "Project file test ${System.nanoTime()}",
            media = listOf(gray),
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        Clip("a", ClipType.Video, 0, 1_000_000, MediaRef(gray.id, 0, 1_000_000)),
                    ),
                ),
            ),
            createdAtMillis = 1_765_100_000_000,
        )
        val first = transfer.save(project)
        val second = transfer.save(project)
        val files = saved(first) + saved(second)
        try {
            assertEquals(ProjectFileTransfer.fileName(project.name), first)
            // MediaStore numbers a name that is taken, and Home says the name it got.
            assertNotEquals(first, second)
            assertEquals(2, files.size)
            for (file in files) {
                val text = transfer.read(file)
                assertEquals(ProjectJson().encode(project), text)
                assertEquals(project, ProjectJson().decode(text))
            }
        } finally {
            files.forEach { context.contentResolver.delete(it, null, null) }
        }
    }
}
