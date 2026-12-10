package tech.idct.clipra

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * A share from another app (#338): Clipra is offered for videos, photos and sounds, and reads
 * the shared items in the order the app put them. Which of them it then reads is the
 * importer's rule (`MediaImporterTest`).
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class)
class SharedItemsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private val a = Uri.parse("content://com.android.providers.media.documents/document/video%3A1")
    private val b = Uri.parse("content://com.android.providers.media.documents/document/image%3A2")
    private val c = Uri.parse("content://com.google.android.apps.photos.contentprovider/0/3")

    @Test
    fun oneSharedItem() {
        val intent = Intent(
            Intent.ACTION_SEND,
        ).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, a)

        assertEquals(listOf(a.toString()), SharedItems.links(intent))
    }

    /** In the order the items were selected, as the share sheet hands them over. */
    @Test
    fun severalSharedItemsKeepTheirOrder() {
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(b, c, a))

        assertEquals(listOf(b, c, a).map(Uri::toString), SharedItems.links(intent))
    }

    @Test
    fun emptyEntriesAreDropped() {
        val several = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(b, null, a))
        val none = Intent(Intent.ACTION_SEND).setType("video/mp4")

        assertEquals(listOf(b, a).map(Uri::toString), SharedItems.links(several))
        assertEquals(emptyList<String>(), SharedItems.links(none))
    }

    @Test
    fun anythingButAShareBringsNothing() {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val view = Intent(Intent.ACTION_VIEW, a).putExtra(Intent.EXTRA_STREAM, a)

        assertEquals(emptyList<String>(), SharedItems.links(launcher))
        assertEquals(emptyList<String>(), SharedItems.links(view))
    }

    /** Another app's extras may hold anything: what isn't a link is no item, not a crash. */
    @Test
    fun extrasThatAreNotLinksBringNothing() {
        val text = Intent(Intent.ACTION_SEND).setType("video/mp4")
            .putExtra(Intent.EXTRA_STREAM, a.toString())
        val texts = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
            .putStringArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(a.toString()))

        assertEquals(emptyList<String>(), SharedItems.links(text))
        assertEquals(emptyList<String>(), SharedItems.links(texts))
    }

    /** As the share sheet asks: one type per kind, `*` for a share of several kinds. */
    @Test
    fun theShareSheetOffersClipraForVideosPhotosAndSounds() {
        val offered = listOf(
            Intent.ACTION_SEND to "video/mp4",
            Intent.ACTION_SEND to "image/jpeg",
            Intent.ACTION_SEND to "audio/mpeg",
            Intent.ACTION_SEND_MULTIPLE to "video/*",
            Intent.ACTION_SEND_MULTIPLE to "*/*",
        )
        for ((action, type) in offered) {
            assertEquals("$action $type", listOf(MAIN_ACTIVITY), handlers(action, type))
        }
        assertEquals(emptyList<String>(), handlers(Intent.ACTION_SEND, "text/plain"))
        assertEquals(emptyList<String>(), handlers(Intent.ACTION_SEND, "application/pdf"))
    }

    private fun handlers(action: String, type: String): List<String> {
        val intent = Intent(action).setType(type).setPackage(context.packageName)
        return context.packageManager
            .queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo.name }
    }

    private companion object {
        const val MAIN_ACTIVITY = "tech.idct.clipra.MainActivity"
    }
}
