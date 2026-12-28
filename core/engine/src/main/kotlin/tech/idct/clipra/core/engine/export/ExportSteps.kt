package tech.idct.clipra.core.engine.export

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tech.idct.clipra.core.engine.media.Cutouts
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.engine.media.Stabilizer
import tech.idct.clipra.core.engine.media.VoiceCleaner
import tech.idct.clipra.core.engine.render.PauseGate
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.export.ExportSettings
import tech.idct.clipra.core.model.export.SoundFormat
import java.io.File

/**
 * The steps of an export, as [ExportManager] runs them one after another; a test stands in for
 * them (#287). Each step that puts a file into MediaStore hands its URI to `inserted` before the
 * file is shown, so that a cancelled export can [delete] it again. `deleted` gets a URI once the
 * step has deleted that row itself, so the caller does not delete it again.
 */
internal interface ExportSteps {
    /** See [ExportRenderer.render]. */
    suspend fun render(
        project: Project,
        settings: ExportSettings,
        gate: PauseGate,
        onProgress: (Float) -> Unit,
    ): ExportRenderer.Rendered

    /** See [ExportRenderer.publish]. */
    suspend fun publish(
        file: File,
        displayName: String,
        sound: SoundFormat?,
        inserted: (Uri) -> Unit,
        deleted: (Uri) -> Unit,
    ): Uri

    /** The name MediaStore gave [uri]. */
    suspend fun displayName(uri: Uri): String?

    /** See [ExportExtras.save]. */
    suspend fun saveExtras(
        project: Project,
        settings: ExportSettings,
        video: File,
        baseName: String,
        inserted: (Uri) -> Unit,
        deleted: (Uri) -> Unit,
    ): List<SavedExtra>

    /** Deletes a file [publish] or [saveExtras] put into MediaStore. */
    suspend fun delete(uri: Uri)
}

/** The export's steps on the device: Transformer, then MediaStore. */
internal class DefaultExportSteps(
    private val context: Context,
    cache: MediaCache,
    voices: VoiceCleaner,
    cutouts: Cutouts,
    stabilizer: Stabilizer,
) : ExportSteps {
    private val renderer = ExportRenderer(context, cache, voices, cutouts, stabilizer)
    private val extras = ExportExtras(context)

    override suspend fun render(
        project: Project,
        settings: ExportSettings,
        gate: PauseGate,
        onProgress: (Float) -> Unit,
    ): ExportRenderer.Rendered = renderer.render(project, settings, gate, onProgress)

    override suspend fun publish(
        file: File,
        displayName: String,
        sound: SoundFormat?,
        inserted: (Uri) -> Unit,
        deleted: (Uri) -> Unit,
    ): Uri = renderer.publish(file, displayName, sound, inserted, deleted)

    override suspend fun displayName(uri: Uri): String? = extras.displayName(uri)

    override suspend fun saveExtras(
        project: Project,
        settings: ExportSettings,
        video: File,
        baseName: String,
        inserted: (Uri) -> Unit,
        deleted: (Uri) -> Unit,
    ): List<SavedExtra> = extras.save(project, settings, video, baseName, inserted, deleted) {
        renderer.cover(project, settings)
    }

    override suspend fun delete(uri: Uri) {
        withContext(Dispatchers.IO) { context.contentResolver.delete(uri, null, null) }
    }
}
