package tech.idct.clipra.core.engine.media

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.ClipType
import tech.idct.clipra.core.model.Layer
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind
import tech.idct.clipra.core.model.MediaRef
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.Stabilization

/**
 * The analysis an export makes first (#304): [Stabilizer.prepareAll] analyses the media of every
 * stabilized video clip that has no camera motion yet, and no other media.
 *
 * Robolectric reads no video, so every analysis tried here fails and its media lands in
 * [Stabilizer.failed]: that set shows which media were tried. [aMediaThatCantBeReadIsFailed]
 * checks that this still holds; if Robolectric ever reads the file, it fails first.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class StabilizerPrepareAllTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cache by lazy { MediaCache(folder.newFolder("cache")) }
    private val stabilizer by lazy { Stabilizer(context, cache) }

    private fun video(id: String) = MediaAsset(
        id = id,
        uri = "file:///nowhere/$id.mp4",
        kind = MediaKind.Video,
        durationUs = 2_000_000,
        width = 1920,
        height = 1080,
    )

    private fun clip(id: String, type: ClipType, stabilized: Boolean) = Clip(
        id = id,
        type = type,
        startUs = 0,
        durationUs = 2_000_000,
        source = MediaRef(id, 0, 2_000_000),
        stabilize = Stabilization().takeIf { stabilized },
    )

    /**
     * A stabilized clip not analysed yet ("shaky"), one that isn't stabilized ("plain"), one
     * whose motion is known ("known") and a stabilized photo, which nothing steadies ("photo").
     */
    private fun project(): Project {
        cache.stabilize("known").apply {
            parentFile?.mkdirs()
            writeText("aspect 1.7777778\n0 0.0 0.0 0.0 1.0\n")
        }
        return Project(
            id = "p",
            name = "Stabilized",
            media = listOf(
                video("shaky"),
                video("plain"),
                video("known"),
                video("photo").copy(kind = MediaKind.Photo),
            ),
            layers = listOf(
                Layer(
                    "L1",
                    clips = listOf(
                        clip("shaky", ClipType.Video, stabilized = true),
                        clip("plain", ClipType.Video, stabilized = false),
                        clip("known", ClipType.Video, stabilized = true),
                    ),
                ),
                Layer("L2", clips = listOf(clip("photo", ClipType.Photo, stabilized = true))),
            ),
        )
    }

    @Test
    fun aMediaThatCantBeReadIsFailed() {
        assertFalse(stabilizer.prepare(video("shaky")))
        assertEquals(setOf("shaky"), stabilizer.failed.value)
    }

    @Test
    fun onlyTheStabilizedVideoClipsWithoutMotionAreAnalysed() = runBlocking {
        stabilizer.prepareAll(project())

        assertEquals(setOf("shaky"), stabilizer.failed.value)
    }

    @Test
    fun aCancelledExportAnalysesNothing() = runBlocking {
        val project = project()
        try {
            withContext(Job().apply { cancel() }) { stabilizer.prepareAll(project) }
            fail("The analysis went on after the cancel")
        } catch (_: CancellationException) {
        }

        assertEquals(emptySet<String>(), stabilizer.failed.value)
    }
}
