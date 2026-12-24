package de.nereide.strohhalm.domain.git

import de.nereide.strohhalm.domain.DownloadOutcome
import de.nereide.strohhalm.domain.GitMirror
import de.nereide.strohhalm.domain.MirrorOutcome
import de.nereide.strohhalm.domain.MirrorProgress
import de.nereide.strohhalm.domain.PendingIndex
import de.nereide.strohhalm.domain.ProbeRejectedException
import de.nereide.strohhalm.domain.SyncError
import de.nereide.strohhalm.domain.SyncErrorCode
import de.nereide.strohhalm.domain.SyncErrors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.security.KeyPair
import java.time.Duration

/**
 * The mirror engine: protocol v2 over SSH, hash-agnostic.
 *
 * Replaces the JGit implementation. The `GitMirror` contract is unchanged, so
 * the scheduler, the foreground service, the notification policy and the UI are
 * untouched by the swap.
 *
 * This package is the only place in `src/main` allowed to import MINA SSHD, and
 * library exceptions are mapped to `SyncError` before they leave it.
 */
class ProtocolMirror(
    private val keyPairProvider: suspend () -> KeyPair,
    private val indexer: PackIndexer = KotlinPackIndexer(),
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : GitMirror {

    /**
     * What [download] hands to [index]. The refs as they were before are not
     * carried: [index] reads them when it writes, which is when they count.
     */
    private class Pending(
        override val destination: File,
        val received: ReceivedPack,
        val hash: ObjectHash,
        val refs: List<RemoteRef>,
    ) : PendingIndex

    override suspend fun download(
        remoteUrl: String,
        destination: File,
        pinnedFingerprint: String?,
        progress: MirrorProgress?,
    ): DownloadOutcome = withContext(io) {
        // Storage first, before the network and before the keystore. A backup
        // folder on a removable card that is not mounted is the user's problem
        // to fix, and it is cheap to detect — unlike everything downstream of it.
        unusableDestination(destination)?.let {
            return@withContext DownloadOutcome.Finished(MirrorOutcome.Failure(it))
        }

        val keyPair = keyPairProvider()
        runCatching {
            // runInterruptible, not a plain call: the transfer blocks in socket
            // reads that no coroutine can unwind. Without the thread interrupt,
            // cancelling would clear the UI while bytes kept flowing.
            runInterruptible { mirror(remoteUrl, destination, pinnedFingerprint, keyPair, progress) }
        }.getOrElse { t ->
            // runCatching catches everything, including the CancellationException
            // that stopping the sync depends on.
            if (t is CancellationException) throw t
            DownloadOutcome.Finished(MirrorOutcome.Failure(SyncErrors.fromException(t)))
        }
    }

    override suspend fun index(pending: PendingIndex, progress: MirrorProgress?): MirrorOutcome =
        withContext(io) {
            pending as Pending
            runCatching {
                // Interruptible for the same reason as the download: the work
                // is blocking file reads, and it polls the interrupt flag.
                runInterruptible { indexAndPublish(pending, progress) }
            }.getOrElse { t ->
                if (t is CancellationException) throw t
                MirrorOutcome.Failure(SyncErrors.fromException(t))
            }
        }

    /**
     * Index first, refs second, and never the other way round: refs that name
     * objects no index knows are a mirror that verifies nothing and restores
     * nothing. Everything before the last line can fail and leave the old
     * mirror exactly as it was.
     */
    private fun indexAndPublish(pending: Pending, progress: MirrorProgress?): MirrorOutcome {
        val mirror = MirrorRepository(pending.destination)
        val result = indexer.index(pending.received, pending.hash, mirror.objectsDir(), progress)

        val before = mirror.localRefs()
        mirror.writeRefs(pending.refs)
        // HEAD is excluded: writeRefs does not store it as a ref, so counting
        // it would make refsChanged exceed refCount on a first sync.
        val changed = pending.refs.count { it.name != "HEAD" && before[it.name] != it.objectId }
        return MirrorOutcome.Success(
            sizeBytes = sizeBytes(pending.destination),
            refCount = mirror.refNames().size,
            bytesReceived = result.bytes,
            refsChanged = changed,
        )
    }

    override suspend fun discard(pending: PendingIndex) {
        withContext(io) { (pending as Pending).received.file.delete() }
    }

    /**
     * Removes packs an earlier attempt downloaded and never indexed — the
     * process died, or the run was stopped before this engine was asked to
     * discard them. Safe only because one run exists at a time and a
     * repository is attempted once per run: nothing else can own such a file.
     */
    private fun removeLeftovers(mirror: MirrorRepository) {
        File(mirror.objectsDir(), "pack")
            .listFiles { file ->
                file.name.startsWith(KotlinPackIndexer.INCOMING_PREFIX) && file.name.endsWith(".pack")
            }
            ?.forEach { it.delete() }
    }

    /**
     * Why [destination] cannot be mirrored into, or null when it can.
     *
     * This exists because of a real device failure: a mirror onto an SD card
     * that was not mounted reported `code=UNKNOWN` with a raw
     * `.../yamiro.git/HEAD: open failed: ENOENT`, *after* unlocking the key and
     * opening an SSH session to Codeberg. Every part of that was misleading —
     * HEAD was not the problem, the remote was not the problem, and the one
     * thing the user could have acted on ("your card is not in the phone") was
     * the one thing the message did not say.
     *
     * Creation is attempted rather than merely tested: a first sync into a
     * folder that does not exist yet is legitimate, and must keep working.
     *
     * When creation does fail, the nearest surviving ancestor is reported. On
     * Android an unmounted volume takes its whole subtree with it, so an answer
     * of `/storage` means the card is gone, whereas the backup root still
     * existing means only the folder was removed. That distinction is the
     * difference between "insert your card" and "re-pick your backup folder",
     * and it costs one loop to provide.
     */
    private fun unusableDestination(destination: File): SyncError? {
        val parent = destination.parentFile ?: return null
        if (parent.isDirectory || parent.mkdirs()) return null

        var nearest: File? = parent.parentFile
        while (nearest != null && !nearest.isDirectory) nearest = nearest.parentFile

        return SyncError(
            SyncErrorCode.STORAGE_UNREACHABLE,
            "the backup folder $parent is not reachable. The nearest folder that " +
                "does exist is ${nearest?.path ?: "none"}. If the backup is on a " +
                "removable card, check that the card is inserted and mounted.",
        )
    }

    private fun mirror(
        remoteUrl: String,
        destination: File,
        pinnedFingerprint: String?,
        keyPair: KeyPair,
        progress: MirrorProgress?,
    ): DownloadOutcome {
        val mirror = MirrorRepository(destination)

        // A clone that failed part-way leaves a directory with no HEAD. Removing
        // it is safe — without HEAD it was never a usable repository — and
        // without this a single failed attempt wedges the mirror permanently.
        if (destination.exists() && !mirror.exists()) destination.deleteRecursively()
        destination.parentFile?.mkdirs()
        removeLeftovers(mirror)

        UploadPackChannel(
            remote = GitRemote.parse(remoteUrl),
            keyPair = keyPair,
            pinnedFingerprint = pinnedFingerprint,
            capture = false,
            timeout = TIMEOUT,
        ).use { channel ->
            try {
                channel.open { stage -> progress?.update(stage, 0, 0) }
            } catch (t: Throwable) {
                // A refused host key surfaces as a bare transport failure —
                // SSHD closes the session without propagating the cause — so
                // the recorded reason must be preferred over whatever the
                // library threw, exactly as the JGit engine did.
                channel.rejection?.let {
                    return DownloadOutcome.Finished(MirrorOutcome.Failure(it))
                }
                throw t
            }

            try {
                return runProtocol(channel, mirror, destination, progress)
            } catch (t: Throwable) {
                // Cancellation arrives as a thread interrupt; harvesting stderr
                // for it would misreport a user action as a server fault.
                if (t is InterruptedException || Thread.currentThread().isInterrupted) throw t
                // The transport exception at this point is usually a bare end
                // of stream — the server's actual explanation is sitting on
                // stderr. Reading it is non-blocking (only what has already
                // arrived), so this cannot recreate the unbounded-read hang
                // the JGit engine's diagnostic probe suffered.
                val said = channel.stderrText()
                if (said.isBlank()) throw t
                return DownloadOutcome.Finished(
                    MirrorOutcome.Failure(SyncErrors.fromServerMessage(said, t))
                )
            }
        }
    }

    private fun runProtocol(
        channel: UploadPackChannel,
        mirror: MirrorRepository,
        destination: File,
        progress: MirrorProgress?,
    ): DownloadOutcome {
        // Covers the advertisement and ls-refs round trips together: the
        // user-visible unit is "the server is telling us what it has".
        progress?.update("Reading the ref list", 0, 0)
        val protocol = UploadPackV2(channel.input, channel.output)
        val caps = protocol.readAdvertisement()
        if (!mirror.exists()) mirror.initialise(caps.objectHash)

        val refs = protocol.lsRefs(caps)
        if (refs.isEmpty()) {
            // An empty remote is a valid mirror with nothing in it. The
            // layout above was still written, so the folder exists and a
            // later first commit upstream syncs into it as a plain fetch.
            return DownloadOutcome.Finished(MirrorOutcome.Success(sizeBytes(destination), 0))
        }

        val haves = mirror.localRefs().values.distinct()
        val wants = refs.map { it.objectId }.distinct()

        // Steady state: nothing moved upstream since the last sync. Skip
        // the fetch entirely — with `done` negotiation a server always
        // sends a pack section, and at the 15-minute floor an unconditional
        // fetch would accumulate tens of thousands of empty packs a year,
        // each one another file for git to open.
        val known = haves.toHashSet()
        if (wants.all { it in known }) {
            // The one case in which the download stage writes refs: every
            // object they name is already held, so there is nothing to wait for.
            mirror.writeRefs(refs)
            return DownloadOutcome.Finished(
                MirrorOutcome.Success(sizeBytes(destination), mirror.refNames().size)
            )
        }

        // Shown until the server's own progress replaces it. For a large
        // repository the server legitimately spends minutes enumerating and
        // compressing before its first sideband line arrives, and that
        // silence must carry a name of its own.
        progress?.update("Waiting for the server to gather objects", 0, 0)
        val pack = protocol.fetch(caps, wants, haves) { line ->
            progress?.update(line, 0, 0)
        }
        val received = indexer.receive(pack, caps.objectHash, mirror.objectsDir(), progress)
        return DownloadOutcome.Downloaded(Pending(destination, received, caps.objectHash, refs))
    }

    /**
     * Completes a handshake and returns the host key fingerprint, running no git
     * operation beyond reading the advertisement.
     *
     * The key is read before authentication, so a fingerprint can be captured
     * even when the repository is unreachable. Reporting success on that basis
     * alone is what once let a broken remote be added as if it worked, so a
     * failure is still surfaced — enriched with whatever the server wrote to
     * stderr, which this engine can read on the same connection.
     */
    override suspend fun probeHostKey(remoteUrl: String): Result<String> = withContext(io) {
        val keyPair = keyPairProvider()
        runCatching {
            UploadPackChannel(
                remote = GitRemote.parse(remoteUrl),
                keyPair = keyPair,
                pinnedFingerprint = null,
                capture = true,
                timeout = TIMEOUT,
            ).use { channel ->
                runCatching {
                    channel.open()
                    UploadPackV2(channel.input, channel.output).readAdvertisement()
                }.onFailure { failure ->
                    // Past key exchange the server's identity is known even
                    // when authentication or the git command failed. Carrying
                    // it out lets the UI offer to pin now and sync later —
                    // the missing-public-key case.
                    val fingerprint = channel.observedHostKey ?: throw failure
                    throw ProbeRejectedException(fingerprint, channel.stderrText(), failure)
                }
                channel.observedHostKey ?: error("the server presented no host key")
            }
        }
    }

    override fun refNames(destination: File): List<String> =
        runCatching { MirrorRepository(destination).refNames() }.getOrDefault(emptyList())

    override fun sizeBytes(destination: File): Long {
        if (!destination.isDirectory) return 0L
        return destination.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private companion object {
        /**
         * Bounds connect, auth and channel open. The read path re-arms per read,
         * so a slow transfer is fine as long as bytes keep flowing — the failure
         * this guards is a silently dropped connection, which would otherwise
         * block a read forever.
         */
        val TIMEOUT: Duration = Duration.ofSeconds(300)
    }
}
