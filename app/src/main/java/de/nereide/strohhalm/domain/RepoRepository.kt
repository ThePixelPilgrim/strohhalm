package de.nereide.strohhalm.domain

import de.nereide.strohhalm.data.Repo
import kotlinx.coroutines.flow.Flow
import java.io.File

/** Repository CRUD plus the bookkeeping each sync attempt writes back. */
interface RepoRepository {

    fun observeAll(): Flow<List<Repo>>

    fun observe(id: Long): Flow<Repo?>

    /** Oldest-synced first. */
    suspend fun all(): List<Repo>

    /**
     * Creates a repository with a directory name derived from [remoteUrl] and
     * made unique against those already taken. Returns the new row id.
     *
     * A null [hostKeyFingerprint] is a repository added before its server was
     * verified; syncs skip it until a key is pinned.
     */
    suspend fun add(displayName: String, remoteUrl: String, hostKeyFingerprint: String?): Long

    suspend fun markSyncing(id: Long)

    suspend fun markSuccess(id: Long, sizeBytes: Long, refCount: Int)

    suspend fun markFailure(id: Long, error: SyncError)

    /** Re-pins the host key after the user has confirmed a new one. */
    suspend fun updateHostKey(id: Long, fingerprint: String)

    /**
     * Points the repository at [newUrl] after the user has migrated providers.
     *
     * Clears the pinned host key so the new server is trusted afresh through
     * TOFU rather than reported as a mismatch. The local mirror and every
     * sync-status field survive: the content is the same repository.
     */
    suspend fun updateRemoteUrl(id: Long, newUrl: String)

    /**
     * Points the repositories in [ids] at [newRoot], keeping each folder name.
     * Nothing on disk is moved or deleted: the next sync mirrors afresh into
     * the new folder, or continues from a mirror the user copied there. Meant
     * for the rows [StrandedRepos] finds, whose old folder no longer exists.
     *
     * A row that changes folder loses its recorded failure, which described a
     * folder it no longer uses. Rows already under [newRoot] are untouched.
     */
    suspend fun relocate(newRoot: File, ids: Set<Long>)

    /**
     * Records a mirror's new size after a compaction. Nothing else changes:
     * a compaction is not a sync, and the row's last sync stays what it was.
     */
    suspend fun updateSize(id: Long, sizeBytes: Long)

    /** Rewrites any row still marked SYNCING, after a process died mid-sync. */
    suspend fun resetStaleSyncing(error: SyncError)

    suspend fun delete(id: Long)
}
