package tech.idct.clipra.core.data.project

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.edit.EditCommand

/**
 * The work of an open project (#336): [ProjectSession.close] cancels it and waits for it before
 * its last save, so an edit the work makes lands before that save or not at all.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProjectSessionTest {
    private val saved = mutableListOf<String>()

    private fun TestScope.session() = ProjectSession(
        initial = Project(id = "p", name = "opened"),
        scope = backgroundScope,
        save = { saved += it.name },
        nowMs = { testScheduler.currentTime },
    )

    private fun rename(name: String) = EditCommand { it.copy(name = name) }

    @Test
    fun anEditAfterTheCancelNeverLandsAndOneBeforeIsSaved() = runTest {
        val session = session()
        val answer = CompletableDeferred<Unit>()
        val work = session.work.launch {
            answer.await()
            session.edit(rename("after the cancel"))
        }
        runCurrent()
        session.edit(rename("before"))

        session.close()
        answer.complete(Unit)
        runCurrent()

        assertTrue(work.isCancelled)
        assertEquals("before", session.project.name)
        assertEquals(listOf("before"), saved)
    }

    /** Work past its last check when the project closes, as a search applying its path. */
    @Test
    fun workThatCannotStopAtOnceLandsBeforeTheLastSave() = runTest {
        val session = session()
        val answer = CompletableDeferred<Unit>()
        session.work.launch {
            withContext(NonCancellable) {
                answer.await()
                session.edit(rename("landed"))
            }
        }
        runCurrent()

        val closing = launch { session.close() }
        runCurrent()
        // close() waits for the work and has saved nothing yet.
        assertFalse(closing.isCompleted)
        assertTrue(saved.isEmpty())

        answer.complete(Unit)
        closing.join()

        assertEquals("landed", session.project.name)
        assertEquals(listOf("landed"), saved)
    }

    @Test
    fun noWorkStartsOnceTheSessionIsClosed() = runTest {
        val session = session()
        session.close()
        var ran = false
        session.work.launch { ran = true }
        runCurrent()
        assertFalse(ran)
    }
}
