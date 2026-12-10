package tech.idct.clipra.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Where Clipra keeps its copies of shared media (#338), and which links are copies. */
class SharedCopiesTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun aCopyIsNamedByItsFingerprintWithAPlainExtension() {
        val copies = SharedCopies(temporary.newFolder("shared"))

        assertEquals(File(copies.folder, "ab12.mp4"), copies.file("ab12", "MP4"))
        assertEquals(File(copies.folder, "ab12"), copies.file("ab12", null))
        // An extension that is not a plain one is left out rather than put into the name.
        assertEquals(File(copies.folder, "ab12"), copies.file("ab12", "mp4/../x"))
        assertEquals(File(copies.folder, "ab12"), copies.file("ab12", "toolongextension"))
        assertThrows(IllegalArgumentException::class.java) { copies.file("../ab12", "mp4") }
    }

    @Test
    fun onlyAFileDirectlyInsideTheFolderIsACopy() {
        val files = temporary.newFolder("files")
        val copies = SharedCopies(File(files, SharedCopies.FOLDER).apply { mkdirs() })
        val copy = File(copies.folder, "ab12.mp4").apply { writeText("copy") }
        val project = File(files, "projects/p/project.json").apply {
            parentFile!!.mkdirs()
            writeText("{}")
        }

        assertEquals(copy.canonicalFile, copies.copyAt(copy.toURI().toString()))
        assertEquals(copy.canonicalFile, copies.copyAt("file://${copy.absolutePath}"))
        // Anywhere else in app storage, a path that climbs out, deeper inside, other schemes.
        assertNull(copies.copyAt(project.toURI().toString()))
        assertNull(copies.copyAt("file://${copies.folder.absolutePath}/../projects/p/project.json"))
        assertNull(copies.copyAt("file://${copies.folder.absolutePath}/deeper/ab12.mp4"))
        assertNull(copies.copyAt("file://${copies.folder.absolutePath}"))
        assertNull(copies.copyAt("content://com.android.providers.media.documents/document/1"))
        assertNull(copies.copyAt("not a link"))
    }

    @Test
    fun aLinkInTheFolderThatLeadsElsewhereIsNotACopy() {
        val copies = SharedCopies(temporary.newFolder("shared"))
        val outside = temporary.newFile("outside.mp4")
        val link = File(copies.folder, "ab12.mp4")
        Files.createSymbolicLink(link.toPath(), outside.toPath())

        assertNull(copies.copyAt(link.toURI().toString()))
    }
}
