package de.nereide.strohhalm.domain

import de.nereide.strohhalm.data.Repo
import de.nereide.strohhalm.data.SyncEvent
import de.nereide.strohhalm.data.SyncEventOutcome
import de.nereide.strohhalm.data.SyncTrigger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Which stage a repository of the run in flight is in. */
enum class SyncPhase {
    /** From contacting the server until its pack has arrived. */
    DOWNLOADING,

    /** Its pack is on disk and waits for the index lane. */
    QUEUED,

    /** Its pack is being resolved. */
    INDEXING,
}

/** Live progress for one repository of the run in flight. */
data class SyncProgress(
    val repoId: Long,
    val repoName: String,
    val task: String,
    val completed: Int,
    val total: Int,
    /** When this repository's sync began, for an elapsed-time display. */
    val startedAt: Long = 0L,
    val phase: SyncPhase = SyncPhase.DOWNLOADING,
) {
    /** Null when the engine does not know the total for this phase. */
    val fraction: Float?
        get() = if (total > 0) (completed.toFloat() / total).coerceIn(0f, 1f) else null
}

/**
 * The run in flight as a whole. Two repositories can be at work at once — one
 * downloading, one being indexed — and more can wait between the two, so a
 * single "current repository" no longer describes it.
 */
data class SyncRunProgress(
    /** How many repositories this run covers. */
    val total: Int,
    /** How many have ended, in any outcome. */
    val finished: Int,
    /** Every repository currently in a phase, in the order they started. */
    val active: List<SyncProgress>,
) {
    val downloading: SyncProgress? get() = active.firstOrNull { it.phase == SyncPhase.DOWNLOADING }
    val indexing: SyncProgress? get() = active.firstOrNull { it.phase == SyncPhase.INDEXING }
    val queued: Int get() = active.count { it.phase == SyncPhase.QUEUED }

    fun of(repoId: Long): SyncProgress? = active.firstOrNull { it.repoId == repoId }
}

/** What became of a request to sync. */
enum class SyncLaunch {
    STARTED,

    /** A run is in flight, or an archive holds the mirrors. Nothing was started. */
    BUSY,

    /** No repository with a confirmed host key was asked for. */
    NOTHING_TO_SYNC,
}

/**
 * Runs mirror syncs and writes outcomes back to the repository rows.
 *
 * Work runs on a **process-wide scope**, never a `viewModelScope`. Mirroring a
 * large repository can take many minutes; if it were tied to a screen, simply
 * navigating back would cancel the clone mid-transfer and leave the row stuck at
 * SYNCING with no error recorded — because the code that would have recorded one
 * was cancelled too.
 *
 * A failure in one repository never aborts the others: partial backups beat none.
 *
 * Only one run exists at a time, and a run attempts each repository once.
 * That is what makes it safe for a download to read a mirror's refs while
 * another repository's indexing is about to write its own.
 */
class SyncRunner(
    private val repos: RepoRepository,
    private val mirror: GitMirror,
    private val scope: CoroutineScope,
    private val foreground: ForegroundHold = NoForegroundHold,
    private val access: MirrorAccess = MirrorAccess(),
    private val log: SyncLog = NoSyncLog,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private companion object {
        /**
         * Shown until JGit's monitor first fires. Deliberately names what is
         * happening rather than saying "preparing", which reads as stalled.
         */
        const val CONTACTING = "Contacting the server"
        const val QUEUED_TASK = "Waiting to be indexed"
        const val INDEXING_TASK = "Indexing objects"
    }

    private val _progress = MutableStateFlow<SyncRunProgress?>(null)
    val progress: StateFlow<SyncRunProgress?> = _progress.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private var job: Job? = null

    /**
     * Whether a request starts a run is decided here and nowhere else. A
     * caller that reads [running] first and then asks has decided twice, and
     * the two answers can disagree; [SyncLaunch] tells it what happened
     * instead.
     *
     * A repository with no pinned host key is refused *here*, before anything
     * is acquired: skipping is not starting, and a skip must neither flash the
     * running state nor take the mirror lock from a concurrent share.
     */
    suspend fun launchOne(id: Long, trigger: SyncTrigger = SyncTrigger.MANUAL): SyncLaunch {
        val repo = repos.all().firstOrNull { it.id == id }
            ?.takeIf { it.hostKeyFingerprint != null }
            ?: return SyncLaunch.NOTHING_TO_SYNC
        return launch(listOf(repo), trigger)
    }

    suspend fun launchAll(trigger: SyncTrigger = SyncTrigger.MANUAL): SyncLaunch {
        // Unverified repositories are skipped silently: contacting them would
        // only manufacture the refusal the UI already explains, once per cycle.
        val verified = repos.all().filter { it.hostKeyFingerprint != null }
        if (verified.isEmpty()) return SyncLaunch.NOTHING_TO_SYNC
        return launch(verified, trigger)
    }

    /**
     * @return whether a sync actually started. A caller that changes its own
     *   state on the strength of the launch has to know: `false` means nothing
     *   is coming, and waiting for it would wait for ever.
     */
    suspend fun launchSyncOne(id: Long, trigger: SyncTrigger = SyncTrigger.MANUAL): Boolean =
        launchOne(id, trigger) == SyncLaunch.STARTED

    /** @return whether a sync actually started; see [launchSyncOne]. */
    suspend fun launchSyncAll(trigger: SyncTrigger = SyncTrigger.MANUAL): Boolean =
        launchAll(trigger) == SyncLaunch.STARTED

    private fun launch(targets: List<Repo>, trigger: SyncTrigger): SyncLaunch {
        if (_running.value) return SyncLaunch.BUSY
        // `_running` only knows about other syncs. An archive is reading the
        // same directories and is invisible here, so the mirror lock is the
        // only thing that can hold a fetch back — and it must, because a fetch
        // mid-archive writes a temporary pack into the mirror and rewrites its
        // refs, producing an archive that verifies and does not restore.
        if (!access.tryAcquire(MirrorAccess.Owner.SYNC)) return SyncLaunch.BUSY
        _running.value = true
        // Acquired before the work starts and released only when it ends:
        // Android freezes cached processes, and a mirror of a large repository
        // runs far longer than the user will keep the app on screen.
        foreground.acquire()
        job = scope.launch {
            try {
                runPipeline(targets, trigger)
            } finally {
                _progress.value = null
                foreground.release()
                access.release(MirrorAccess.Owner.SYNC)
                // Last, and the order is the point: `running` going false is the
                // signal every caller waits on, so the mirror must already be
                // free when they see it. Clearing the flag first leaves a window
                // in which a share or a queued sync asks for a lock this sync
                // has not let go of yet, and is silently refused.
                _running.value = false
            }
        }
        return SyncLaunch.STARTED
    }

    /**
     * Stops the sync in flight.
     *
     * Cancelling the job is only half of it: the mirror spends its time inside
     * a blocking JGit call, which coroutine cancellation alone cannot unwind —
     * the flag would flip, the UI would clear, and the transfer would carry on
     * unseen. [JGitMirror] runs that call interruptibly so this actually stops
     * the work rather than just stopping the bookkeeping.
     */
    fun cancel() {
        job?.cancel()
    }

    /**
     * Clears rows left at SYNCING by a process that died mid-sync — a crash, or
     * the system reclaiming the app. Without this they stay SYNCING forever and
     * the UI implies work is happening when nothing is.
     */
    suspend fun resetStale() {
        repos.resetStaleSyncing(SyncError(SyncErrorCode.INTERRUPTED))
    }

    /** One repository's try within a run, from its download to its result. */
    private class Attempt(val repo: Repo, val startedAt: Long) {
        @Volatile
        var pending: PendingIndex? = null
    }

    /**
     * The run: a download lane and an index lane, joined by a queue.
     *
     * Downloading waits on the server and the link; indexing burns CPU and
     * reads flash. Run one after the other, each leaves the other's resource
     * idle. Here the next repository downloads while the previous one is
     * indexed — and never more than one of each, because a second download
     * gains little against the same forge and a second indexing doubles the
     * memory the largest repository already strains.
     *
     * The queue is unbounded: a waiting pack already sits in its mirror's pack
     * directory and costs nothing beyond what the sync needs anyway.
     */
    private suspend fun runPipeline(targets: List<Repo>, trigger: SyncTrigger) {
        _progress.value = SyncRunProgress(total = targets.size, finished = 0, active = emptyList())
        val open = CopyOnWriteArrayList<Attempt>()
        val queue = Channel<Attempt>(Channel.UNLIMITED)

        try {
            coroutineScope {
                launch {
                    try {
                        for (repo in targets) {
                            val attempt = Attempt(repo, clock())
                            open += attempt
                            begin(attempt)
                            when (val downloaded = download(attempt)) {
                                is DownloadOutcome.Finished ->
                                    conclude(attempt, downloaded.outcome, trigger, open)

                                is DownloadOutcome.Downloaded -> {
                                    attempt.pending = downloaded.pending
                                    show(attempt, SyncPhase.QUEUED, QUEUED_TASK, 0, 0)
                                    queue.send(attempt)
                                }
                            }
                        }
                    } finally {
                        queue.close()
                    }
                }
                launch {
                    for (attempt in queue) {
                        show(attempt, SyncPhase.INDEXING, INDEXING_TASK, 0, 0)
                        conclude(attempt, index(attempt), trigger, open)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            // No row may be left claiming to sync, and the writes have to
            // outlive the cancellation that triggered them — hence
            // NonCancellable. Rethrown so the scope still unwinds as cancelled.
            withContext(NonCancellable) {
                for (attempt in open) {
                    // A pack that will now never be indexed goes back to the
                    // engine, the only place that removes one.
                    attempt.pending?.let { pending -> runCatching { mirror.discard(pending) } }
                    repos.markFailure(attempt.repo.id, SyncError(SyncErrorCode.CANCELLED))
                    record(attempt.repo, trigger, attempt.startedAt, SyncEventOutcome.CANCELLED)
                }
            }
            throw cancelled
        }
    }

    private suspend fun begin(attempt: Attempt) {
        repos.markSyncing(attempt.repo.id)
        // Published immediately so the UI shows the repository and a running
        // clock straight away. The engine reports nothing until data flows,
        // and for a large repository the server spends minutes enumerating and
        // compressing objects first — during which silence must not look like
        // a freeze.
        show(attempt, SyncPhase.DOWNLOADING, CONTACTING, 0, 0)
    }

    private suspend fun download(attempt: Attempt): DownloadOutcome =
        try {
            mirror.download(
                remoteUrl = attempt.repo.remoteUrl,
                destination = File(attempt.repo.localPath),
                pinnedFingerprint = attempt.repo.hostKeyFingerprint,
                progress = { task, completed, total ->
                    show(attempt, SyncPhase.DOWNLOADING, task.ifBlank { CONTACTING }, completed, total)
                },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            DownloadOutcome.Finished(MirrorOutcome.Failure(SyncErrors.fromException(t)))
        }

    private suspend fun index(attempt: Attempt): MirrorOutcome =
        try {
            mirror.index(attempt.pending!!) { task, completed, total ->
                show(attempt, SyncPhase.INDEXING, task.ifBlank { INDEXING_TASK }, completed, total)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            MirrorOutcome.Failure(SyncErrors.fromException(t))
        }

    /**
     * The one place an attempt's result is turned into the row's status and
     * the log entry, whichever lane it ended in. The attempt stays in [open]
     * until both are written, so a stop that lands in between still finds it.
     */
    private suspend fun conclude(
        attempt: Attempt,
        outcome: MirrorOutcome,
        trigger: SyncTrigger,
        open: MutableList<Attempt>,
    ) {
        val repo = attempt.repo
        when (outcome) {
            is MirrorOutcome.Success -> {
                repos.markSuccess(repo.id, outcome.sizeBytes, outcome.refCount)
                record(
                    repo, trigger, attempt.startedAt,
                    if (outcome.bytesReceived > 0) SyncEventOutcome.RECEIVED else SyncEventOutcome.UP_TO_DATE,
                    bytesReceived = outcome.bytesReceived,
                    refsChanged = outcome.refsChanged,
                )
            }
            is MirrorOutcome.Failure -> {
                repos.markFailure(repo.id, outcome.error)
                record(
                    repo, trigger, attempt.startedAt, SyncEventOutcome.FAILED,
                    errorCode = outcome.error.code.name,
                )
            }
        }
        open -= attempt
        _progress.update { run ->
            run?.copy(
                finished = run.finished + 1,
                active = run.active.filterNot { it.repoId == repo.id },
            )
        }
    }

    /** Replaces the repository's line, or adds it; called from engine threads too. */
    private fun show(attempt: Attempt, phase: SyncPhase, task: String, completed: Int, total: Int) {
        val line = SyncProgress(
            repoId = attempt.repo.id,
            repoName = attempt.repo.displayName,
            task = task,
            completed = completed,
            total = total,
            startedAt = attempt.startedAt,
            phase = phase,
        )
        _progress.update { run ->
            run ?: return@update null
            val at = run.active.indexOfFirst { it.repoId == line.repoId }
            run.copy(
                active = if (at < 0) run.active + line else run.active.toMutableList().also { it[at] = line },
            )
        }
    }

    /**
     * Bookkeeping, never a reason to fail: the row already says what
     * happened, and a log entry lost to a full disk is the lesser fault.
     */
    private suspend fun record(
        repo: Repo,
        trigger: SyncTrigger,
        startedAt: Long,
        outcome: SyncEventOutcome,
        bytesReceived: Long = 0,
        refsChanged: Int = 0,
        errorCode: String? = null,
    ) {
        runCatching {
            log.record(
                SyncEvent(
                    repoId = repo.id,
                    repoName = repo.displayName,
                    startedAt = startedAt,
                    finishedAt = clock(),
                    outcome = outcome,
                    bytesReceived = bytesReceived,
                    refsChanged = refsChanged,
                    errorCode = errorCode,
                    trigger = trigger,
                )
            )
        }
    }
}
