package de.nereide.strohhalm.work

import de.nereide.strohhalm.domain.SyncRunProgress

/**
 * The lifecycle rules of the sync notification, kept free of framework types so
 * they can be pinned on the JVM.
 *
 * The one invariant that matters: once the session has finished, nothing is
 * ever posted again. A notification posted after the service has begun to stop
 * outlives it as an orphan the user cannot dismiss — the end of a sync clears
 * progress and stops the service back to back, and a placeholder posted for
 * the cleared progress used to race the system's own removal and, when it
 * landed last, stayed on screen for good.
 */
class ForegroundSession(private val display: Display) {

    interface Display {
        fun show(progress: SyncRunProgress)

        /** Remove the notification and stop; called at most once. */
        fun finish()
    }

    private var finished = false

    fun onProgress(progress: SyncRunProgress?) {
        if (finished) return
        if (progress == null) finish() else display.show(progress)
    }

    /**
     * The notification's Stop action. With a sync in flight the runner ends
     * it and the cleared progress finishes the session; without one the
     * action has merely revived the service, which must not stay up.
     */
    fun onStopRequested(running: Boolean) {
        if (!running) finish()
    }

    private fun finish() {
        if (finished) return
        finished = true
        display.finish()
    }
}

/**
 * What the notification says about a run, before any string resource is
 * involved — so the choice of what to show is pinned on the JVM.
 */
data class RunSummary(
    val finished: Int,
    val total: Int,
    /** The repository in the download lane, if one is. */
    val downloading: String?,
    /** The repository in the index lane, if one is. */
    val indexing: String?,
    /** How far the bar stands, or null when no lane knows a total. */
    val fraction: Float?,
) {
    companion object {
        /**
         * The bar follows the index lane when it knows its total, because that
         * is the stage with a real count; the download mostly reports none
         * and is the fallback.
         */
        fun of(run: SyncRunProgress): RunSummary = RunSummary(
            finished = run.finished,
            total = run.total,
            downloading = run.downloading?.repoName,
            indexing = run.indexing?.repoName,
            fraction = run.indexing?.fraction ?: run.downloading?.fraction,
        )
    }
}
