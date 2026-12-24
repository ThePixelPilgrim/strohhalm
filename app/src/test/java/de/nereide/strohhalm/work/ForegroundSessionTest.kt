package de.nereide.strohhalm.work

import de.nereide.strohhalm.domain.SyncPhase
import de.nereide.strohhalm.domain.SyncProgress
import de.nereide.strohhalm.domain.SyncRunProgress
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Test

class ForegroundSessionTest {

    private val calls = mutableListOf<String>()
    private val session = ForegroundSession(object : ForegroundSession.Display {
        override fun show(progress: SyncRunProgress) {
            calls += "show:${progress.active.single().task}"
        }

        override fun finish() {
            calls += "finish"
        }
    })

    private fun progress(task: String) = SyncRunProgress(
        total = 1,
        finished = 0,
        active = listOf(
            SyncProgress(repoId = 1, repoName = "repo", task = task, completed = 0, total = 0)
        ),
    )

    private fun line(name: String, phase: SyncPhase, completed: Int = 0, total: Int = 0) =
        SyncProgress(
            repoId = name.hashCode().toLong(), repoName = name, task = "task",
            completed = completed, total = total, phase = phase,
        )

    @Test
    fun `the summary names both lanes and follows the index lane's count`() {
        val summary = RunSummary.of(
            SyncRunProgress(
                total = 8,
                finished = 3,
                active = listOf(
                    line("yamiro", SyncPhase.INDEXING, completed = 1, total = 4),
                    line("kabelsalat", SyncPhase.QUEUED),
                    line("bauaufsicht", SyncPhase.DOWNLOADING, completed = 9, total = 10),
                ),
            )
        )

        assertEquals(RunSummary(3, 8, downloading = "bauaufsicht", indexing = "yamiro", fraction = 0.25f), summary)
    }

    @Test
    fun `with only a download in flight the summary names it and falls back to its count`() {
        val summary = RunSummary.of(
            SyncRunProgress(1, 0, listOf(line("yamiro", SyncPhase.DOWNLOADING, completed = 1, total = 2)))
        )

        assertEquals("yamiro", summary.downloading)
        assertNull(summary.indexing)
        assertEquals(0.5f, summary.fraction)
    }

    @Test
    fun `a lane without a total gives no bar rather than a guess`() {
        val summary = RunSummary.of(
            SyncRunProgress(1, 0, listOf(line("yamiro", SyncPhase.DOWNLOADING)))
        )

        assertNull(summary.fraction)
    }

    @Test
    fun `shows the stage of the repository in flight`() {
        session.onProgress(progress("Receiving"))
        assertEquals(listOf("show:Receiving"), calls)
    }

    @Test
    fun `finishes when progress clears instead of showing a placeholder`() {
        session.onProgress(progress("Receiving"))
        session.onProgress(null)
        assertEquals(listOf("show:Receiving", "finish"), calls)
    }

    @Test
    fun `finishes at once when the sync already ended before the service came up`() {
        session.onProgress(null)
        assertEquals(listOf("finish"), calls)
    }

    @Test
    fun `never posts again after finishing`() {
        session.onProgress(null)
        session.onProgress(progress("Receiving"))
        session.onProgress(null)
        assertEquals(listOf("finish"), calls)
    }

    @Test
    fun `a stop request with nothing running finishes rather than lingering`() {
        session.onStopRequested(running = false)
        assertEquals(listOf("finish"), calls)
    }

    @Test
    fun `a stop request during a sync leaves the notification to the sync's own end`() {
        session.onProgress(progress("Receiving"))
        session.onStopRequested(running = true)
        assertEquals(listOf("show:Receiving"), calls)
    }
}
