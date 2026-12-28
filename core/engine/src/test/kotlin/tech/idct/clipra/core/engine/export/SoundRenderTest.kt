package tech.idct.clipra.core.engine.export

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import tech.idct.clipra.core.engine.media.Cutouts
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.engine.media.Stabilizer
import tech.idct.clipra.core.engine.render.PauseGate
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Cutout
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Stabilization
import tech.idct.clipra.core.model.export.ExportSettings

/**
 * What an export of a project that is only sound (#523) does before Transformer, which doesn't run
 * here. As in [ExportPreparationPauseTest], a preparation that was tried shows by what it leaves.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class SoundRenderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cache by lazy { MediaCache(folder.newFolder("cache")) }
    private val stabilizer by lazy { Stabilizer(context, cache) }

    private val gone = MediaAsset(
        id = "gone",
        uri = "file:///nowhere/gone.mp4",
        kind = MediaKind.Video,
        durationUs = 2_000_000,
        width = 1920,
        height = 1080,
        hasAudio = true,
    )

    private fun project(clip: Clip, hidden: Boolean = false) = Project(
        id = "p",
        name = "Sound",
        media = listOf(gone),
        layers = listOf(Layer("L1", hidden = hidden, clips = listOf(clip))),
    )

    private fun clip(type: ClipType) = Clip("c", type, 0, 2_000_000, MediaRef("gone", 0, 2_000_000))

    private fun failureOf(project: Project): Throwable? = runCatching {
        runBlocking {
            ExportRenderer(
                context,
                cache,
                cutouts = Cutouts(context, cache),
                stabilizer = stabilizer,
            )
                .render(project, ExportSettings(), PauseGate()) {}
        }
    }.exceptionOrNull()

    /** Exported anyway with every sound missing: there is nothing left to build a file of. */
    @Test
    fun withEverySoundMissingItFailsAsMissingMedia() {
        val failure = failureOf(project(clip(ClipType.Audio)))
        assertEquals(ExportFailure.MissingMedia, (failure as? ExportFailedException)?.failure)
    }

    /**
     * A hidden video that plays its sound is not steadied and gets no masks. The masks would
     * throw the segmenter's missing native library, the analysis would fail on the media.
     */
    @Test
    fun nothingIsMadeForAPictureNobodySees() {
        val video = clip(ClipType.Video).copy(stabilize = Stabilization(), cutout = Cutout())
        val failure = failureOf(project(video, hidden = true))
        assertEquals(ExportFailure.MissingMedia, (failure as? ExportFailedException)?.failure)
        assertTrue("${stabilizer.failed.value}", stabilizer.failed.value.isEmpty())
    }
}
