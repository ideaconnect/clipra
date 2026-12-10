package tech.idct.clipra.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Where Clipra keeps its voiceovers (#41), and which links are recordings (#361). */
class RecordingsTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun onlyAFileDirectlyInsideTheFolderIsARecording() {
        val files = temporary.newFolder("files")
        val recordings = Recordings(File(files, Recordings.FOLDER).apply { mkdirs() })
        val voice = File(recordings.folder, "a.m4a").apply { writeText("voice") }
        val copy = File(files, "shared/a.m4a").apply {
            parentFile!!.mkdirs()
            writeText("copy")
        }
        val outside = temporary.newFile("outside.m4a")
        val link = File(recordings.folder, "b.m4a")
        Files.createSymbolicLink(link.toPath(), outside.toPath())

        assertEquals(voice.canonicalFile, recordings.recordingAt(voice.toURI().toString()))
        assertEquals(voice.canonicalFile, recordings.recordingAt("file://${voice.absolutePath}"))
        // Another folder of app storage, a path that climbs out, deeper inside, a link that
        // leads elsewhere, other schemes.
        val inside = recordings.folder.absolutePath
        assertNull(recordings.recordingAt(copy.toURI().toString()))
        assertNull(recordings.recordingAt("file://$inside/../shared/a.m4a"))
        assertNull(recordings.recordingAt("file://$inside/deeper/a.m4a"))
        assertNull(recordings.recordingAt(link.toURI().toString()))
        assertNull(recordings.recordingAt("content://media/external/audio/media/1"))
        assertNull(recordings.recordingAt("not a link"))
    }
}
