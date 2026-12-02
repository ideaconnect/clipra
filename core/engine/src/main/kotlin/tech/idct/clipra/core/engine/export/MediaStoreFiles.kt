package tech.idct.clipra.core.engine.export

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.CoroutineContext

/**
 * Saves a file into MediaStore as the export saves its video and its extras (#59): inserted
 * pending, so the gallery doesn't show it half written, then written, then shown. A file whose
 * writing fails or is cancelled is deleted again and never shown (#287): [copy] checks for a
 * cancel between its chunks, and [save] checks once more right before the file is shown.
 */
internal class MediaStoreFiles(
    private val rows: Rows,
    private val io: CoroutineContext = Dispatchers.IO,
) {
    constructor(resolver: ContentResolver) : this(ResolverRows(resolver))

    /** The MediaStore calls that saving makes, so that a test can stand in for MediaStore. */
    interface Rows {
        fun insert(collection: Uri, values: ContentValues): Uri?

        fun openOutputStream(uri: Uri): OutputStream?

        fun update(uri: Uri, values: ContentValues)

        fun delete(uri: Uri)
    }

    /**
     * Inserts a pending row with [values] into [collection], has [write] write the file and shows
     * it; returns its URI. [inserted] gets the URI as soon as the row is there, before the file
     * is shown, so that the caller can delete it again whatever happens after. [deleted] gets the
     * URI once [save] has deleted that row itself, so the caller does not delete it again. Throws
     * an [IOException] when MediaStore takes no row or gives no stream to write.
     */
    suspend fun save(
        collection: Uri,
        values: ContentValues,
        inserted: (Uri) -> Unit,
        deleted: (Uri) -> Unit,
        write: suspend (OutputStream) -> Unit,
    ): Uri = withContext(io) {
        val pending = ContentValues(values).apply { put(MediaStore.MediaColumns.IS_PENDING, 1) }
        val uri = rows.insert(collection, pending) ?: throw IOException("Not saved")
        try {
            inserted(uri)
            val out = rows.openOutputStream(uri) ?: throw FileNotFoundException(uri.toString())
            out.use { write(it) }
            // Cancelled while it was written: the file goes, unseen.
            ensureActive()
            rows.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) })
        } catch (e: Throwable) {
            rows.delete(uri)
            deleted(uri)
            throw e
        }
        uri
    }

    private class ResolverRows(private val resolver: ContentResolver) : Rows {
        override fun insert(collection: Uri, values: ContentValues): Uri? =
            resolver.insert(collection, values)

        override fun openOutputStream(uri: Uri): OutputStream? = resolver.openOutputStream(uri)

        override fun update(uri: Uri, values: ContentValues) {
            resolver.update(uri, values, null, null)
        }

        override fun delete(uri: Uri) {
            resolver.delete(uri, null, null)
        }
    }

    companion object {
        private const val CHUNK = 256 * 1024

        /** Copies [input] into [out] a chunk at a time; a cancel stops it between two chunks. */
        suspend fun copy(input: InputStream, out: OutputStream) {
            val context = currentCoroutineContext()
            val buffer = ByteArray(CHUNK)
            while (true) {
                context.ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
            }
        }
    }
}
