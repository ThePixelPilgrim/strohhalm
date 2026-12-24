package de.nereide.strohhalm.domain

import de.nereide.strohhalm.domain.git.CompactionOutcome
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class MirrorCompactionTest {

    @get:Rule val temp = TemporaryFolder()

    private val dao = FakeRepoDao()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val access = MirrorAccess()

    private fun repos() = DefaultRepoRepository(dao, storageRoot = { temp.root }, clock = { 1_000L })

    private suspend fun MirrorCompaction.awaitFinished() =
        withTimeout(TimeUnit.SECONDS.toMillis(10)) { state.first { it is CompactionState.Finished } }

    @Test
    fun `a compaction is refused while something else holds the mirrors`(): Unit = runBlocking {
        val repos = repos()
        val id = repos.add("a", "ssh://git@host/srv/a.git", "SHA256:aaa")
        val compaction = MirrorCompaction(repos, access, scope, sizeOf = { 0L })

        assertTrue(access.tryAcquire(MirrorAccess.Owner.SYNC))
        assertFalse("a sync holds the mirrors", compaction.launch(id))
        assertNull(compaction.state.value)
        access.release(MirrorAccess.Owner.SYNC)
    }

    @Test
    fun `a mirror that is not there ends as a failure and frees the mirrors`(): Unit = runBlocking {
        val repos = repos()
        val id = repos.add("a", "ssh://git@host/srv/a.git", "SHA256:aaa")
        val compaction = MirrorCompaction(repos, access, scope, sizeOf = { 0L })

        assertTrue(compaction.launch(id))
        val finished = compaction.awaitFinished() as CompactionState.Finished

        val failure = finished.outcome as CompactionOutcome.Failure
        assertEquals(SyncErrorCode.STORAGE_UNREACHABLE, failure.error.code)
        assertTrue("the lock is free again", access.tryAcquire(MirrorAccess.Owner.SYNC))
        access.release(MirrorAccess.Owner.SYNC)

        compaction.dismiss()
        assertNull(compaction.state.value)
    }

    @Test
    fun `an unknown repository starts nothing`(): Unit = runBlocking {
        val compaction = MirrorCompaction(repos(), access, scope, sizeOf = { 0L })

        assertFalse(compaction.launch(42))
        assertTrue("nothing was acquired", access.tryAcquire(MirrorAccess.Owner.SYNC))
    }

    @Test
    fun `the row's size can be updated without touching its sync status`(): Unit = runBlocking {
        val repos = repos()
        val id = repos.add("a", "ssh://git@host/srv/a.git", "SHA256:aaa")
        repos.markSuccess(id, sizeBytes = 1_000, refCount = 7)
        val before = dao.byId(id)!!

        repos.updateSize(id, 600)

        assertEquals(before.copy(sizeBytes = 600), dao.byId(id)!!)
    }
}
