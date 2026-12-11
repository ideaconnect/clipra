package tech.idct.clipra.core.engine.preview

/**
 * When the preview may build a new player after a player error (#348): at most [max] rebuilds
 * within [windowMs], so a media file that fails every time gives up instead of rebuilding
 * forever. Times are the device's uptime in milliseconds, which a change of the wall clock
 * doesn't move.
 */
internal class PreviewRetries(
    private val max: Int = MAX_REBUILDS,
    private val windowMs: Long = WINDOW_MS,
) {
    /** The times of the rebuilds still inside the window, oldest first. */
    private val rebuilds = ArrayDeque<Long>()

    /** Whether an error at [nowMs] may rebuild the player; a rebuild it allows is counted. */
    fun allow(nowMs: Long): Boolean {
        while (rebuilds.isNotEmpty() && nowMs - rebuilds.first() >= windowMs) {
            rebuilds.removeFirst()
        }
        if (rebuilds.size >= max) return false
        rebuilds.addLast(nowMs)
        return true
    }

    companion object {
        const val MAX_REBUILDS = 3
        const val WINDOW_MS = 10_000L
    }
}
