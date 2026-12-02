package tech.idct.clipra.core.engine.export

import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * A file saved into MediaStore is shown only once it is written whole (#287): a cancel or a
 * failure while it is written deletes its row, and it is never shown.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class MediaStoreFilesTest {
    private val collection = Uri.parse("content://media/external/video/media")
    private val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "lisbon-weekend.mp4")
    }

    /** A stand-in for MediaStore that writes down every call. */
    private class FakeRows(private val takes: Boolean = true) : MediaStoreFiles.Rows {
        val calls = mutableListOf<String>()
        val inserts = mutableListOf<ContentValues>()
        val written = ByteArrayOutputStream()

        override fun insert(collection: Uri, values: ContentValues): Uri? {
            calls += "insert"
            inserts += values
            return if (takes) Uri.withAppendedPath(collection, "7") else null
        }

        override fun openOutputStream(uri: Uri): OutputStream {
            calls += "open"
            return written
        }

        override fun update(uri: Uri, values: ContentValues) {
            calls += "update pending=${values.getAsInteger(MediaStore.MediaColumns.IS_PENDING)}"
        }

        override fun delete(uri: Uri) {
            calls += "delete"
        }
    }

    private fun TestScope.files(rows: FakeRows) =
        MediaStoreFiles(rows, StandardTestDispatcher(testScheduler))

    @Test
    fun aWrittenFileIsInsertedPendingAndThenShown() = runTest {
        val rows = FakeRows()
        val handed = mutableListOf<Uri>()
        val bytes = ByteArray(600_000) { it.toByte() }

        val uri = files(rows).save(collection, values, { handed += it }, {}) { out ->
            MediaStoreFiles.copy(bytes.inputStream(), out)
        }

        assertEquals(listOf("insert", "open", "update pending=0"), rows.calls)
        assertEquals(1, rows.inserts.single().getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(
            "lisbon-weekend.mp4",
            rows.inserts.single().getAsString(MediaStore.MediaColumns.DISPLAY_NAME),
        )
        assertEquals(listOf(uri), handed)
        assertArrayEquals(bytes, rows.written.toByteArray())
    }

    @Test
    fun aCancelWhileTheFileIsCopiedDeletesItAndNeverShowsIt() = runTest {
        val rows = FakeRows()
        val handed = mutableListOf<Uri>()
        lateinit var saving: Job
        // The user cancels once the first chunk has been read.
        val source = CancelAfter(bytes = 2_000_000, after = 1) { saving.cancel() }
        saving = launch {
            files(rows).save(collection, values, { handed += it }, {}) { out ->
                MediaStoreFiles.copy(source, out)
            }
        }
        advanceUntilIdle()

        assertTrue(saving.isCancelled)
        assertEquals(listOf("insert", "open", "delete"), rows.calls)
        // The copy stopped at the next chunk instead of running to the end.
        assertEquals(1, source.reads)
        assertTrue(rows.written.size() < 2_000_000)
        // The caller knew the row: it could delete it too.
        assertEquals(1, handed.size)
    }

    /** A cancel after the last chunk, before the file is shown: it is still never shown. */
    @Test
    fun aCancelRightBeforeTheFileIsShownDeletesIt() = runTest {
        val rows = FakeRows()
        lateinit var saving: Job
        saving = launch {
            files(rows).save(collection, values, {}, {}) { out ->
                out.write(ByteArray(10))
                saving.cancel()
            }
        }
        advanceUntilIdle()

        assertTrue(saving.isCancelled)
        assertEquals(listOf("insert", "open", "delete"), rows.calls)
    }

    @Test
    fun aFailedWriteDeletesTheFileAndFails() = runTest {
        val rows = FakeRows()
        try {
            files(rows).save(collection, values, {}, {}) { throw IOException("No space left") }
            fail("saved")
        } catch (e: IOException) {
            assertEquals("No space left", e.message)
        }
        assertEquals(listOf("insert", "open", "delete"), rows.calls)
    }

    @Test
    fun noRowIsAnIoFailure() = runTest {
        val rows = FakeRows(takes = false)
        val handed = mutableListOf<Uri>()
        try {
            files(rows).save(collection, values, { handed += it }, {}) {}
            fail("saved")
        } catch (_: IOException) {
        }
        assertEquals(listOf("insert"), rows.calls)
        assertTrue(handed.isEmpty())
    }

    /** [bytes] of zeros that calls [onRead] after [after] reads. */
    private class CancelAfter(
        private var bytes: Int,
        private val after: Int,
        private val onRead: () -> Unit,
    ) : InputStream() {
        var reads = 0

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (bytes == 0) return -1
            val n = minOf(len, bytes)
            b.fill(0, off, off + n)
            bytes -= n
            if (++reads == after) onRead()
            return n
        }
    }
}
