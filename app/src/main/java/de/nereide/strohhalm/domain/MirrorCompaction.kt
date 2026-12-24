package de.nereide.strohhalm.domain

import de.nereide.strohhalm.domain.git.CompactionOutcome
import de.nereide.strohhalm.domain.git.MirrorRepository
import de.nereide.strohhalm.domain.git.PackCompactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File

/** Where the one compaction the app runs at a time has got to. */
sealed interface CompactionState {
    val repoId: Long

    data class Running(
        override val repoId: Long,
        val task: String,
        val completed: Int,
        val total: Int,
    ) : CompactionState

    /** Stays until dismissed, so the user sees what it saved or why it failed. */
    data class Finished(override val repoId: Long, val outcome: CompactionOutcome) : CompactionState
}

/**
 * Runs a compaction the user asked for, and never one they did not.
 *
 * On the process-wide scope for the reason syncs are: a large mirror takes
 * minutes, and leaving the screen must not throw that work away. It holds the
 * app-wide mirror lock from start to end, so it never overlaps a sync or an
 * archive, both of which read or write the very packs it replaces.
 *
 * It does not raise the foreground service. A compaction that the system
 * freezes or kills in the background loses nothing — the mirror is untouched
 * until the copy is complete and verified — but it does not finish either.
 */
class MirrorCompaction(
    private val repos: RepoRepository,
    private val access: MirrorAccess,
    private val scope: CoroutineScope,
    /** The mirror's size on disk afterwards, for the row. */
    private val sizeOf: (File) -> Long,
    private val compactor: PackCompactor = PackCompactor(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {

    private val _state = MutableStateFlow<CompactionState?>(null)
    val state: StateFlow<CompactionState?> = _state.asStateFlow()

    private var job: Job? = null

    /**
     * @return whether a compaction started. False while a sync, an archive or
     *   another compaction holds the mirrors: the caller waits or says so, it
     *   is not a fault.
     */
    suspend fun launch(id: Long): Boolean {
        val repo = repos.all().firstOrNull { it.id == id } ?: return false
        if (!access.tryAcquire(MirrorAccess.Owner.COMPACT)) return false

        _state.value = CompactionState.Running(id, PackCompactor.READING, 0, 0)
        job = scope.launch {
            try {
                val directory = File(repo.localPath)
                val outcome = runInterruptible(io) {
                    compactor.compact(MirrorRepository(directory)) { task, completed, total ->
                        // Only ever replaces a running state. The copying
                        // thread reports once more after a stop has cleared
                        // the state, and that straggler must not bring back
                        // a "running" nothing stands behind.
                        _state.update { current ->
                            if (current is CompactionState.Running) {
                                CompactionState.Running(id, task, completed, total)
                            } else {
                                current
                            }
                        }
                    }
                }
                if (outcome is CompactionOutcome.Compacted) {
                    withContext(NonCancellable) { repos.updateSize(id, sizeOf(directory)) }
                }
                _state.value = CompactionState.Finished(id, outcome)
            } catch (cancelled: CancellationException) {
                // Stopped: the mirror is as it was, and there is nothing to report.
                _state.value = null
                throw cancelled
            } catch (t: Throwable) {
                _state.value = CompactionState.Finished(
                    id, CompactionOutcome.Failure(SyncErrors.fromException(t)),
                )
            } finally {
                access.release(MirrorAccess.Owner.COMPACT)
            }
        }
        return true
    }

    fun cancel() {
        job?.cancel()
    }

    /** Clears a finished compaction's result once the user has seen it. */
    fun dismiss() {
        _state.update { if (it is CompactionState.Finished) null else it }
    }
}
