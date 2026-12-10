package tech.idct.clipra.core.engine.export

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.ProjectJson
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import javax.inject.Inject

/**
 * A project as a file, to move it between Clipra apps (#339, ADR 0008): its `project.json` saved
 * to Download/Clipra, where the person takes it to Clipra Desktop or another phone, and a file
 * the person picked read back in. The file stays on the phone until the person moves it, as an
 * export does; Clipra sends it nowhere.
 */
class ProjectFileTransfer internal constructor(
    private val resolver: ContentResolver,
    private val files: MediaStoreFiles,
    private val maxBytes: Int = MAX_BYTES,
) {
    @Inject
    constructor(@ApplicationContext context: Context) :
        this(context.contentResolver, MediaStoreFiles(context.contentResolver))

    /**
     * Saves [project] as "lisbon-weekend.clipra.json" in Download/Clipra, the document Clipra
     * keeps for it, and returns the file's name (MediaStore adds a number when it is taken).
     * Throws when it can't be saved.
     */
    suspend fun save(project: Project): String {
        val name = fileName(project.name)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Clipra")
        }
        val text = json.encode(project).toByteArray(Charsets.UTF_8)
        val uri = files.save(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            values,
            inserted = {},
            deleted = {},
        ) { it.write(text) }
        return displayName(uri) ?: name
    }

    /**
     * The text of the file at [uri], picked to be imported. Throws when it can't be read or is
     * larger than any project ([MAX_BYTES]).
     */
    suspend fun read(uri: Uri): String = withContext(Dispatchers.IO) {
        val input = resolver.openInputStream(uri) ?: throw FileNotFoundException(uri.toString())
        val bytes = input.use {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(CHUNK)
            while (true) {
                val read = it.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > maxBytes) throw IOException("Larger than a project")
            }
            out.toByteArray()
        }
        bytes.toString(Charsets.UTF_8)
    }

    private suspend fun displayName(uri: Uri): String? = withContext(Dispatchers.IO) {
        runCatching {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
    }

    companion object {
        /** Desktop's Import project lists `.json` files. */
        const val MIME_TYPE = "application/json"

        /**
         * A project with hours of transcribed speech is a few megabytes; a larger file is not one,
         * and reading it would only use up the memory.
         */
        const val MAX_BYTES = 32 * 1024 * 1024

        private const val CHUNK = 64 * 1024

        private val json = ProjectJson()

        /** "lisbon-weekend.clipra.json": the project's name, as an export names its video. */
        fun fileName(projectName: String): String =
            ExportManager.baseName(projectName) + ".clipra.json"
    }
}
