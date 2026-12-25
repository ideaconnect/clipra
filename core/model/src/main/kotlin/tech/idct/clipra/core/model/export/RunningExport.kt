package tech.idct.clipra.core.model.export

/**
 * The export as whoever deletes media needs to know it (#494): a running one reads the originals
 * of its project until its last step, so none of them may be deleted before it has ended.
 */
interface RunningExport {
    /** Whether an export runs, paused or not, until it is done, failed or cancelled. */
    val isRunning: Boolean

    /** Returns once no export runs. */
    suspend fun awaitEnd()

    /** No export ever runs. */
    object None : RunningExport {
        override val isRunning = false

        override suspend fun awaitEnd() = Unit
    }
}
