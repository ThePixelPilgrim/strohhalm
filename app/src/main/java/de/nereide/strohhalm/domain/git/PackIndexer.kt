package de.nereide.strohhalm.domain.git

import de.nereide.strohhalm.domain.MirrorProgress
import java.io.File
import java.io.InputStream

/** What a pack turned into on disk. */
data class PackResult(
    /** `pack-<checksum>`, without an extension. */
    val packName: String,
    val objectCount: Int,
    val bytes: Long,
)

/**
 * Turns a packfile datastream into a `.pack` plus its `.idx`.
 *
 * **This interface is the seam.** [KotlinPackIndexer] is the pure-JVM
 * implementation; a Rust implementation calling gitoxide's
 * `gix_pack::bundle::write::write_to_directory` would drop in here without
 * anything above this interface changing. The engine chose pure JVM so the app
 * ships no native code — see the design's distribution reasoning — and this
 * boundary is what keeps that a reversible decision.
 */
interface PackIndexer {

    /**
     * Writes the pack stream to a temporary file in the mirror's pack
     * directory and verifies its trailer. Bound by the network. On failure
     * nothing is left behind.
     */
    fun receive(
        pack: InputStream,
        hash: ObjectHash,
        objectsDir: File,
        progress: MirrorProgress?,
    ): ReceivedPack

    /**
     * Resolves a received pack into its final `.pack` and `.idx`. Bound by CPU
     * and disk, and needs no connection. However it ends, the temporary file
     * is gone afterwards.
     */
    fun index(
        received: ReceivedPack,
        hash: ObjectHash,
        objectsDir: File,
        progress: MirrorProgress?,
    ): PackResult

    /** Both stages back to back, for callers that have no reason to part them. */
    fun consume(
        pack: InputStream,
        hash: ObjectHash,
        objectsDir: File,
        progress: MirrorProgress?,
    ): PackResult = index(receive(pack, hash, objectsDir, progress), hash, objectsDir, progress)
}

/**
 * A pack that has arrived and waits to be indexed. Between the two stages this
 * file is all there is: the mirror's refs still describe the state before it.
 */
class ReceivedPack(
    val file: File,
    /** The trailer checksum, already verified against the content. */
    val checksum: ByteArray,
    val bytes: Long,
)
