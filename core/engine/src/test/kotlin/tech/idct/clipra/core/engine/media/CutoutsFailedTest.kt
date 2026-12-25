package tech.idct.clipra.core.engine.media

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.MediaKind

/**
 * Which searches for people count as failed (#500).
 *
 * Robolectric has no LiteRT, so every search tried here ends in an [UnsatisfiedLinkError].
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class CutoutsFailedTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val cutouts by lazy { Cutouts(context, MediaCache(folder.newFolder("cache"))) }

    private val video = MediaAsset(
        id = "gone",
        uri = "file:///nowhere/gone.mp4",
        kind = MediaKind.Video,
        durationUs = 2_000_000,
        width = 1920,
        height = 1080,
    )

    @Test
    fun aVideoThatCantBeReadIsFailed() {
        runCatching { cutouts.prepare(video) }

        assertEquals(setOf("gone"), cutouts.failed.value)
    }

    @Test
    fun aStoppedSearchIsNotAFailure() {
        runCatching { cutouts.prepare(video) { true } }

        assertEquals(emptySet<String>(), cutouts.failed.value)
    }
}
