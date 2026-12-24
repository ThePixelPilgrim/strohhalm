package de.nereide.strohhalm.domain

import de.nereide.strohhalm.data.SyncEventOutcome
import de.nereide.strohhalm.data.SyncStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The two lanes, driven by a mirror whose stages wait on gates the test opens.
 * Every wait has a timeout, so an ordering that never happens fails instead of
 * hanging the build.
 */
class SyncPipelineTest {

    private val dao = FakeRepoDao()
    private val repos = DefaultRepoRepository(
        dao = dao,
        storageRoot = { File("/storage/emulated/0/Strohhalm") },
        clock = { 1_000L },
    )
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val log = RecordingSyncLog()

    private class Pending(override val destination: File) : PendingIndex

    /** One gate per repository and stage, keyed by the mirror folder's name. */
    private inner class StagedMirror : GitMirror {
        val downloadStarted = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val downloadGate = ConcurrentHashMap<String, CompletableDeferred<DownloadOutcome?>>()
        val indexStarted = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val indexGate = ConcurrentHashMap<String, CompletableDeferred<MirrorOutcome>>()
        val discarded: MutableList<String> = Collections.synchronizedList(mutableListOf())

        val downloads = AtomicInteger(0)
        val indexings = AtomicInteger(0)
        val mostDownloads = AtomicInteger(0)
        val mostIndexings = AtomicInteger(0)

        private fun <T> MutableMap<String, CompletableDeferred<T>>.of(name: String) =
            getOrPut(name) { CompletableDeferred() }

        fun downloadStarted(name: String) = downloadStarted.of(name)
        fun indexStarted(name: String) = indexStarted.of(name)

        /** Null hands the repository on to the index lane. */
        fun finishDownload(name: String, outcome: DownloadOutcome? = null) {
            downloadGate.of(name).complete(outcome)
        }

        fun finishIndex(name: String, outcome: MirrorOutcome = MirrorOutcome.Success(10, 1, 100, 1)) {
            indexGate.of(name).complete(outcome)
        }

        override suspend fun download(
            remoteUrl: String,
            destination: File,
            pinnedFingerprint: String?,
            progress: MirrorProgress?,
        ): DownloadOutcome {
            val name = destination.name
            mostDownloads.accumulateAndGet(downloads.incrementAndGet(), ::maxOf)
            try {
                downloadStarted.of(name).complete(Unit)
                return downloadGate.of(name).await() ?: DownloadOutcome.Downloaded(Pending(destination))
            } finally {
                downloads.decrementAndGet()
            }
        }

        override suspend fun index(pending: PendingIndex, progress: MirrorProgress?): MirrorOutcome {
            val name = pending.destination.name
            mostIndexings.accumulateAndGet(indexings.incrementAndGet(), ::maxOf)
            try {
                indexStarted.of(name).complete(Unit)
                return indexGate.of(name).await()
            } finally {
                indexings.decrementAndGet()
            }
        }

        override suspend fun discard(pending: PendingIndex) {
            discarded += pending.destination.name
        }

        override suspend fun probeHostKey(remoteUrl: String) =
            Result.failure<String>(UnsupportedOperationException())

        override fun refNames(destination: File): List<String> = emptyList()
        override fun sizeBytes(destination: File): Long = 0
    }

    private val mirror = StagedMirror()
    private val runner = SyncRunner(repos, mirror, scope, log = log)

    private suspend fun add(name: String): Long =
        repos.add(name, "ssh://git@host/srv/$name.git", "SHA256:aaa")

    private suspend fun <T> CompletableDeferred<T>.within(): T =
        withTimeout(TimeUnit.SECONDS.toMillis(10)) { await() }

    private suspend fun awaitIdle() =
        withTimeout(TimeUnit.SECONDS.toMillis(10)) { runner.running.first { !it } }

    private suspend fun awaitPhase(repoId: Long, phase: SyncPhase) =
        withTimeout(TimeUnit.SECONDS.toMillis(10)) {
            runner.progress.first { run -> run?.of(repoId)?.phase == phase }
        }

    @Test
    fun `the next download starts while the previous repository is indexed`(): Unit = runBlocking {
        val a = add("a")
        val b = add("b")
        // FakeRepoDao orders by last sync, which is equal here; pin the order by id.
        assertTrue(a < b)

        assertEquals(SyncLaunch.STARTED, runner.launchAll())
        mirror.downloadStarted("a.git").within()
        mirror.finishDownload("a.git")
        mirror.indexStarted("a.git").within()

        // A is still being indexed, and B is already downloading.
        mirror.downloadStarted("b.git").within()
        val run = awaitPhase(b, SyncPhase.DOWNLOADING)!!
        assertEquals(SyncPhase.INDEXING, run.of(a)!!.phase)
        assertEquals(2, run.total)
        assertEquals(0, run.finished)

        mirror.finishDownload("b.git")
        awaitPhase(b, SyncPhase.QUEUED)
        assertFalse("B must wait for the index lane", mirror.indexStarted.containsKey("b.git"))

        mirror.finishIndex("a.git")
        mirror.indexStarted("b.git").within()
        mirror.finishIndex("b.git")
        awaitIdle()

        assertEquals(1, mirror.mostDownloads.get())
        assertEquals(1, mirror.mostIndexings.get())
        assertEquals(SyncStatus.OK, dao.byId(a)!!.lastStatus)
        assertEquals(SyncStatus.OK, dao.byId(b)!!.lastStatus)
        assertNull(runner.progress.value)
        assertEquals(2, log.events.size)
    }

    @Test
    fun `a repository with nothing to index never reaches the index lane`(): Unit = runBlocking {
        val a = add("a")

        runner.launchAll()
        mirror.downloadStarted("a.git").within()
        mirror.finishDownload("a.git", DownloadOutcome.Finished(MirrorOutcome.Success(5, 2)))
        awaitIdle()

        assertTrue(mirror.indexStarted.isEmpty())
        assertEquals(SyncStatus.OK, dao.byId(a)!!.lastStatus)
        assertEquals(SyncEventOutcome.UP_TO_DATE, log.events.single().outcome)
    }

    @Test
    fun `a failed download does not stop the next repository`(): Unit = runBlocking {
        val a = add("a")
        val b = add("b")

        runner.launchAll()
        mirror.downloadStarted("a.git").within()
        mirror.finishDownload(
            "a.git",
            DownloadOutcome.Finished(MirrorOutcome.Failure(SyncError(SyncErrorCode.HOST_UNREACHABLE))),
        )
        mirror.downloadStarted("b.git").within()
        mirror.finishDownload("b.git")
        mirror.indexStarted("b.git").within()
        mirror.finishIndex("b.git")
        awaitIdle()

        assertEquals(SyncStatus.FAILED, dao.byId(a)!!.lastStatus)
        assertEquals(SyncStatus.OK, dao.byId(b)!!.lastStatus)
    }

    @Test
    fun `a failed indexing does not stop the next repository`(): Unit = runBlocking {
        val a = add("a")
        val b = add("b")

        runner.launchAll()
        mirror.downloadStarted("a.git").within()
        mirror.finishDownload("a.git")
        mirror.indexStarted("a.git").within()
        mirror.downloadStarted("b.git").within()
        mirror.finishDownload("b.git")
        mirror.finishIndex("a.git", MirrorOutcome.Failure(SyncError(SyncErrorCode.LOCAL_CORRUPT)))
        mirror.indexStarted("b.git").within()
        mirror.finishIndex("b.git")
        awaitIdle()

        assertEquals(SyncErrorCode.LOCAL_CORRUPT.name, dao.byId(a)!!.lastErrorCode)
        assertEquals(SyncStatus.OK, dao.byId(b)!!.lastStatus)
    }

    @Test
    fun `stop cancels both lanes and the queue, and leaves the rest untouched`(): Unit = runBlocking {
        val a = add("a")
        val b = add("b")
        val c = add("c")
        val d = add("d")

        runner.launchAll()
        mirror.downloadStarted("a.git").within()
        mirror.finishDownload("a.git")
        mirror.indexStarted("a.git").within()
        mirror.downloadStarted("b.git").within()
        mirror.finishDownload("b.git")
        awaitPhase(b, SyncPhase.QUEUED)
        mirror.downloadStarted("c.git").within()
        // A is indexing, B is queued, C is downloading, D has not been reached.

        runner.cancel()
        awaitIdle()

        for (id in listOf(a, b, c)) {
            assertEquals(SyncErrorCode.CANCELLED.name, dao.byId(id)!!.lastErrorCode)
        }
        assertEquals(SyncStatus.NEVER, dao.byId(d)!!.lastStatus)
        assertTrue("the queued pack is handed back", "b.git" in mirror.discarded)
        assertEquals(3, log.events.count { it.outcome == SyncEventOutcome.CANCELLED })
        assertNull(runner.progress.value)
    }

    @Test
    fun `a second request during a run is told the runner is busy`(): Unit = runBlocking {
        add("a")

        assertEquals(SyncLaunch.STARTED, runner.launchAll())
        mirror.downloadStarted("a.git").within()
        assertEquals(SyncLaunch.BUSY, runner.launchAll())

        mirror.finishDownload("a.git", DownloadOutcome.Finished(MirrorOutcome.Success(0, 0)))
        awaitIdle()
    }

    @Test
    fun `a request with nothing verified says so`(): Unit = runBlocking {
        repos.add("pending", "ssh://git@host/srv/pending.git", hostKeyFingerprint = null)

        assertEquals(SyncLaunch.NOTHING_TO_SYNC, runner.launchAll())
    }
}
