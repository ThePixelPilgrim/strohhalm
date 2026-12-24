package de.nereide.strohhalm.domain

import java.io.File

/** The result of one repository sync. */
sealed interface MirrorOutcome {
    /**
     * [bytesReceived] is the pack the server sent, and [refsChanged] the refs
     * whose target differs from before. Both are zero when nothing moved
     * upstream and the fetch was skipped.
     */
    data class Success(
        val sizeBytes: Long,
        val refCount: Int,
        val bytesReceived: Long = 0,
        val refsChanged: Int = 0,
    ) : MirrorOutcome
    data class Failure(val error: SyncError) : MirrorOutcome
}

/**
 * Progress from the underlying engine: the current task ("Receiving objects"),
 * how much of it is done, and how much there is. [total] is 0 when unknown.
 *
 * Mirroring a large repository legitimately runs for many minutes. Without this,
 * a slow sync and a deadlocked one are indistinguishable to the user, which is
 * worse than either.
 */
fun interface MirrorProgress {
    fun update(task: String, completed: Int, total: Int)
}

/**
 * A repository whose new objects have arrived and wait to be indexed. What it
 * holds beyond [destination] is the engine's own business.
 */
interface PendingIndex {
    val destination: File
}

/** How the first stage of a sync ended. */
sealed interface DownloadOutcome {
    /** Nothing to index: the mirror was up to date, the remote is empty, or the attempt failed. */
    data class Finished(val outcome: MirrorOutcome) : DownloadOutcome

    /** A pack is on disk. Until it is indexed the mirror's refs are unchanged. */
    data class Downloaded(val pending: PendingIndex) : DownloadOutcome
}

/**
 * Maintains bare mirror clones. Implementations are the only place in the app
 * that import JGit, so replacing the engine touches exactly one file.
 *
 * Every method is read-only with respect to the remote: nothing here pushes,
 * commits or otherwise writes upstream.
 */
interface GitMirror {

    /**
     * Mirrors [remoteUrl] into [destination] — a `clone --mirror` when the
     * directory does not yet exist, otherwise a pruning fetch of every ref.
     *
     * [pinnedFingerprint] is the previously accepted host key. Null means nothing
     * is pinned, and the connection is refused rather than trusted blindly.
     * Failures are returned as [MirrorOutcome.Failure], not thrown.
     */
    suspend fun sync(
        remoteUrl: String,
        destination: File,
        pinnedFingerprint: String?,
        progress: MirrorProgress? = null,
    ): MirrorOutcome =
        when (val downloaded = download(remoteUrl, destination, pinnedFingerprint, progress)) {
            is DownloadOutcome.Finished -> downloaded.outcome
            is DownloadOutcome.Downloaded -> index(downloaded.pending, progress)
        }

    /**
     * The network half of a sync: everything that needs the server. The
     * connection is closed when this returns, so a repository that is being
     * indexed holds none and the next one can download meanwhile.
     *
     * Refs are **not** written for a [DownloadOutcome.Downloaded] result; they
     * are written by [index], after the objects they point at are usable.
     */
    suspend fun download(
        remoteUrl: String,
        destination: File,
        pinnedFingerprint: String?,
        progress: MirrorProgress? = null,
    ): DownloadOutcome

    /**
     * The local half: resolves the received pack, then writes the refs.
     * Failures are returned, not thrown; a failed or cancelled indexing leaves
     * no temporary pack behind.
     */
    suspend fun index(pending: PendingIndex, progress: MirrorProgress? = null): MirrorOutcome

    /**
     * Gives up a downloaded pack that will not be indexed — a run stopped
     * while it was waiting. The engine is the only place that removes packs.
     */
    suspend fun discard(pending: PendingIndex)

    /**
     * Connects far enough to read the server's host key and returns its OpenSSH
     * `SHA256:` fingerprint, running no git operation. Used when adding a repo so
     * the user can confirm the fingerprint before anything is trusted.
     */
    suspend fun probeHostKey(remoteUrl: String): Result<String>

    /** Names of every ref in a local mirror, for showing what was captured. */
    fun refNames(destination: File): List<String>

    /** On-disk size of a mirror, or 0 when it does not exist. */
    fun sizeBytes(destination: File): Long
}

/**
 * An engine that cannot part downloading from indexing. Its whole sync counts
 * as the download stage and nothing reaches the index stage.
 */
abstract class WholeSyncMirror : GitMirror {

    abstract override suspend fun sync(
        remoteUrl: String,
        destination: File,
        pinnedFingerprint: String?,
        progress: MirrorProgress?,
    ): MirrorOutcome

    final override suspend fun download(
        remoteUrl: String,
        destination: File,
        pinnedFingerprint: String?,
        progress: MirrorProgress?,
    ): DownloadOutcome =
        DownloadOutcome.Finished(sync(remoteUrl, destination, pinnedFingerprint, progress))

    final override suspend fun index(pending: PendingIndex, progress: MirrorProgress?): MirrorOutcome =
        error("a whole-sync engine hands nothing to the index stage")

    final override suspend fun discard(pending: PendingIndex) = Unit
}
