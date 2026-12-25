package tech.idct.clipra.core.data.project

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import tech.idct.clipra.core.data.db.ProjectIndexDao
import tech.idct.clipra.core.data.db.ProjectIndexEntry
import tech.idct.clipra.core.data.di.IoDispatcher
import tech.idct.clipra.core.model.AspectRatio
import tech.idct.clipra.core.model.Format
import tech.idct.clipra.core.model.Layout
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.ProjectJson
import tech.idct.clipra.core.model.Recordings
import tech.idct.clipra.core.model.Resolution
import tech.idct.clipra.core.model.SharedCopies
import java.io.File
import java.net.URI
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** What Home shows for a project, from the index alone. */
data class ProjectSummary(
    val id: String,
    val name: String,
    val ratio: AspectRatio,
    val layout: Layout,
    val resolution: Resolution,
    val durationUs: Long,
    val updatedAtMillis: Long,
    /** One media id per cell of [layout], row by row, null where there is nothing to show. */
    val pictures: List<String?> = emptyList(),
)

/** The time source for "last edited"; injectable for tests. */
fun interface WallClock {
    fun nowMillis(): Long
}

/**
 * Projects: documents in [ProjectFiles], indexed in Room for Home. Every save updates the index,
 * so the recent list always matches the documents.
 */
@Singleton
class ProjectRepository @Inject constructor(
    private val files: ProjectFiles,
    private val index: ProjectIndexDao,
    private val clock: WallClock,
    @param:IoDispatcher private val io: CoroutineDispatcher,
    private val copies: SharedCopies,
    private val recordings: Recordings,
) {
    /** Projects, last edited first. */
    fun observeRecent(): Flow<List<ProjectSummary>> =
        index.observeAll().map { entries -> entries.map { it.toSummary() } }

    suspend fun create(name: String, format: Format): Project {
        val project = Project(
            id = UUID.randomUUID().toString(),
            name = name,
            format = format,
            createdAtMillis = clock.nowMillis(),
        )
        save(project)
        return project
    }

    suspend fun load(id: String): Project? = withContext(io) { files.read(id) }

    suspend fun save(project: Project): Unit = withContext(io) {
        files.write(project)
        index.upsert(project.toIndexEntry(clock.nowMillis()))
    }

    suspend fun rename(id: String, name: String) {
        val project = load(id) ?: return
        save(project.copy(name = name))
    }

    /** A copy with a new id and [name]; the original is unchanged. */
    suspend fun duplicate(id: String, name: String): Project? {
        val original = load(id) ?: return null
        val copy = original.copy(
            id = UUID.randomUUID().toString(),
            name = name,
            createdAtMillis = clock.nowMillis(),
        )
        save(copy)
        return copy
    }

    /**
     * Takes in a project file that Clipra wrote, on this phone, another one or Clipra Desktop
     * (#339), as a new project: it gets a new id, so the same file imported twice gives two
     * projects, and keeps everything else. Its media is found again on this phone in the editor
     * (Find file), where the same file, by its fingerprint, only changes the link.
     *
     * Fields only a newer or a desktop Clipra knows are not kept (ADR 0008). Throws
     * [ProjectJson.NewerVersionException] for a project from a newer Clipra, and another exception
     * for a file that isn't a project this Clipra can read.
     */
    suspend fun import(document: String): Project = withContext(io) {
        val read = json.decode(document)
        require(read.hasPlainIds()) { "A media or clip id is not a plain name" }
        val project = read.copy(
            id = UUID.randomUUID().toString(),
            // Its voiceovers belong to the project it came from, if they are on this phone at
            // all: deleting the import never deletes their files.
            media = read.media.map { it.copy(recorded = false) },
        )
        files.write(project)
        index.upsert(project.toIndexEntry(clock.nowMillis()))
        project
    }

    /**
     * Deletes the project, the voiceovers recorded for it (#41) and Clipra's copies of media
     * shared to it (#338) that no other project (a duplicate) uses. A copy is known by where its
     * link points ([SharedCopies.copyAt]), so a link anywhere else is never deleted, whatever a
     * project file says. When another project can't be read, its media may be among them: they
     * stay. With [keepFiles], as while an export runs (#494), they all stay, for
     * [deleteUnlinkedFiles] to delete later.
     */
    suspend fun delete(id: String, keepFiles: Boolean = false): Unit = withContext(io) {
        val media = runCatching { files.read(id) }.getOrNull()?.media.orEmpty()
        val recorded = media.filter { it.recorded }.map { it.uri }.toSet()
        val copied = media.mapNotNull { copies.copyAt(it.uri) }.toSet()
        files.delete(id)
        index.delete(id)
        if (keepFiles || (recorded.isEmpty() && copied.isEmpty())) return@withContext
        val used = runCatching {
            files.ids().flatMap { other -> files.read(other)?.media.orEmpty() }.map { it.uri }
        }.getOrNull() ?: return@withContext
        for (uri in recorded - used.toSet()) {
            runCatching { File(URI(uri)).delete() }
        }
        // Compared as files: another project may write the same link another way.
        for (copy in copied - used.mapNotNull(copies::copyAt).toSet()) {
            if (copy.isFile) copy.delete()
        }
    }

    /**
     * Deletes Clipra's copies of shared media (#338) and the voiceovers recorded in it (#41)
     * that no saved project links (#361), as after an Undo of the import or the recording.
     * [OpenProjects] calls it once the last open project has closed: until then an undo history
     * may bring a link back, and an import may be about to place one. While an export runs,
     * [OpenProjects] waits for its end too (#494).
     *
     * A file is known by where it points, as in [delete]: only plain files directly inside each
     * folder are looked at, never one in a folder below it or reached through a folder link, and
     * never a copy still being written ([SharedCopies.PARTIAL]). When a project can't be read,
     * its media may be among them: nothing is deleted.
     */
    suspend fun deleteUnlinkedFiles(): Unit = withContext(io) {
        val links = runCatching {
            files.ids().flatMap { id -> files.read(id)?.media.orEmpty() }.map { it.uri }
        }.getOrNull() ?: return@withContext
        deleteUnlinked(copies.folder, links, copies::copyAt)
        deleteUnlinked(recordings.folder, links, recordings::recordingAt)
    }

    /** Deletes each file of [folder] that [owned] takes for its own and none of [links] names. */
    private fun deleteUnlinked(folder: File, links: List<String>, owned: (String) -> File?) {
        // Compared as files: a project may write the same link another way.
        val used = links.mapNotNull(owned).toSet()
        for (file in folder.listFiles().orEmpty()) {
            if (!file.isFile || file.name.endsWith(SharedCopies.PARTIAL)) continue
            val own = owned(file.toURI().toString()) ?: continue
            if (own !in used) own.delete()
        }
    }

    /** Opens a project for editing, saving every change through an autosaver in [scope]. */
    suspend fun open(id: String, scope: CoroutineScope): ProjectSession? {
        val project = load(id) ?: return null
        return ProjectSession(project, scope, save = ::save)
    }

    /**
     * Media and clip ids name files in the caches (a proxy, a transcription's sound), so a
     * project from a file may only have plain names there: no path, nothing that climbs out.
     */
    private fun Project.hasPlainIds(): Boolean {
        val clips = layers.flatMap { it.clips }
        val ids = media.map { it.id } + clips.map { it.id } +
            clips.flatMap { listOfNotNull(it.source?.mediaId, it.frozenFrom?.mediaId) }
        return ids.all { PLAIN_ID.matches(it) }
    }

    private fun Project.toIndexEntry(nowMillis: Long): ProjectIndexEntry {
        val pictures = cellPictures()
        return ProjectIndexEntry(
            id = id,
            name = name,
            updatedAtMillis = nowMillis,
            ratio = format.ratio.name,
            layout = format.layout.name,
            resolution = format.resolution.name,
            durationUs = durationUs,
            thumbnailMediaId = pictures.firstNotNullOfOrNull { it },
            cellMediaIds = pictures.joinToString(",") { it.orEmpty() },
        )
    }

    private fun ProjectIndexEntry.toSummary() = ProjectSummary(
        id = id,
        name = name,
        ratio = enumOrDefault(ratio, AspectRatio.Portrait9x16),
        layout = enumOrDefault(layout, Layout.Single),
        resolution = enumOrDefault(resolution, Resolution.FHD),
        durationUs = durationUs,
        updatedAtMillis = updatedAtMillis,
        pictures = cellMediaIds?.split(',')?.map { it.ifEmpty { null } }
            ?: listOf(thumbnailMediaId),
    )

    private inline fun <reified E : Enum<E>> enumOrDefault(name: String, default: E): E =
        enumValues<E>().firstOrNull { it.name == name } ?: default

    private companion object {
        val json = ProjectJson()

        /** Letters, digits, '-', '_' and '.', not starting with a dot: a file name, no path. */
        val PLAIN_ID = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,199}")
    }
}
