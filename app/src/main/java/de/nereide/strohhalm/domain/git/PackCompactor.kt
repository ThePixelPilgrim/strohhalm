package de.nereide.strohhalm.domain.git

import de.nereide.strohhalm.domain.MirrorProgress
import de.nereide.strohhalm.domain.SyncError
import de.nereide.strohhalm.domain.SyncErrorCode
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.DigestOutputStream

/** How a compaction ended. */
sealed interface CompactionOutcome {
    data class Compacted(
        val packsBefore: Int,
        val bytesBefore: Long,
        val bytesAfter: Long,
        val objects: Int,
    ) : CompactionOutcome

    /** One pack or none: there is nothing to bring together. */
    data object AlreadyCompact : CompactionOutcome

    /** The mirror is as it was. */
    data class Failure(val error: SyncError) : CompactionOutcome
}

/**
 * Brings a mirror's packs together into one, on the device, without a
 * connection.
 *
 * Why a mirror grows: this engine declines thin packs and offers only ref tips
 * as haves, so every fetch brings a pack that is complete by itself and
 * repeats objects the mirror already holds. Keeping each object once is
 * therefore most of what a fresh mirror would save, and it needs no walk
 * through history — the engine still never interprets an object.
 *
 * How: every pack's index says which objects it holds and where. Each object
 * is copied once, compressed bytes untouched, into a new pack built in a
 * staging area beside the mirror. Only a delta's reference to its base is
 * rewritten, because it names a position in the old pack. The new pack is
 * then indexed by the same indexer that indexes a download, which re-derives
 * every id from content — so an object that was damaged, or copied wrongly,
 * does not come out under its old id. The copy takes the mirror's place only
 * if every id the old packs held is found in it and every ref names one of them.
 *
 * Unreachable objects are kept. Dropping them would mean parsing commits and
 * trees to learn what is reachable; a backup that keeps too much is the
 * cheaper mistake.
 *
 * Blocking, and it polls the thread's interrupt flag: run it interruptibly.
 */
class PackCompactor(
    private val indexer: PackIndexer = KotlinPackIndexer(),
    /** Free bytes at a directory; injectable because a test cannot fill a disk. */
    private val usableSpace: (File) -> Long = { it.usableSpace },
) {

    fun compact(mirror: MirrorRepository, progress: MirrorProgress?): CompactionOutcome {
        if (!mirror.exists()) {
            return CompactionOutcome.Failure(
                SyncError(SyncErrorCode.STORAGE_UNREACHABLE, "no mirror at ${mirror.gitDir.path}")
            )
        }
        mirror.clearCompactionLeftovers()
        val packs = mirror.packs()
        if (packs.size < 2) return CompactionOutcome.AlreadyCompact

        val bytesBefore = packs.sumOf { it.bytes }
        // The copy cannot be larger than what it is built from; the margin
        // covers the index, written while both still exist.
        val need = bytesBefore + bytesBefore / 20 + SPACE_FLOOR
        val free = usableSpace(mirror.objectsDir())
        if (free < need) {
            return CompactionOutcome.Failure(
                SyncError(
                    SyncErrorCode.LOW_STORAGE,
                    "compacting needs $need bytes free beside the mirror; only $free are",
                )
            )
        }

        return try {
            build(mirror, packs, bytesBefore, progress)
        } catch (interrupted: InterruptedException) {
            mirror.stagingDir().deleteRecursively()
            throw interrupted
        } catch (t: Throwable) {
            mirror.stagingDir().deleteRecursively()
            if (Thread.currentThread().isInterrupted) throw InterruptedException("compaction cancelled")
            CompactionOutcome.Failure(
                SyncError(
                    SyncErrorCode.LOCAL_CORRUPT,
                    "the mirror could not be compacted and was left as it was: " +
                        (t.message ?: t::class.java.simpleName),
                )
            )
        }
    }

    private fun build(
        mirror: MirrorRepository,
        packs: List<MirrorRepository.PackFiles>,
        bytesBefore: Long,
        progress: MirrorProgress?,
    ): CompactionOutcome {
        val hash = mirror.objectHash()
        val length = hash.rawLength

        progress?.update(READING, 0, packs.size)
        val indexes = packs.mapIndexed { i, files ->
            PackIndexReader.read(files.idx, hash).also { progress?.update(READING, i + 1, packs.size) }
        }

        // Every id any pack holds, once, sorted — and beside it where that
        // object went in the new pack, or NOT_WRITTEN.
        var all = ByteArray(0)
        var total = 0
        for (index in indexes) {
            val merged = IdTables.merge(all, total, index.ids, index.count, length)
            all = merged.first
            total = merged.second
        }
        val placed = LongArray(total) { NOT_WRITTEN }

        val staging = File(mirror.stagingDir(), "pack").apply {
            if (!mkdirs() && !isDirectory) throw IOException("could not create $this")
        }
        val copy = File.createTempFile(KotlinPackIndexer.INCOMING_PREFIX, ".pack", staging)
        val digest = hash.newDigest()
        var written = 0

        DigestOutputStream(copy.outputStream().buffered(BUFFER), digest).use { out ->
            val counting = CountingOutput(out)
            counting.write("PACK".toByteArray(Charsets.US_ASCII))
            counting.writeInt(2)
            counting.writeInt(total)

            for ((packNumber, files) in packs.withIndex()) {
                val index = indexes[packNumber]
                RandomAccessFile(files.pack, "r").use { source ->
                    checkHeader(source, files.pack)
                    val end = source.length() - length
                    // Entries in the order they lie in the pack: an entry
                    // ends where the next begins, which is the only record of
                    // its compressed length there is.
                    val order = byOffset(index, source.length(), files.pack)

                    for (k in order.indices) {
                        val position = (order[k] and POSITION_MASK).toInt()
                        val offset = order[k] ushr POSITION_BITS
                        val next = if (k + 1 < order.size) order[k + 1] ushr POSITION_BITS else end
                        if (next <= offset || next > end) {
                            throw IOException("${files.pack.name}: the index names an entry outside the pack")
                        }

                        val slot = IdTables.search(all, total, length, index.ids, position)
                        if (placed[slot] != NOT_WRITTEN) continue

                        placed[slot] = counting.position
                        copyEntry(
                            source, offset, next, counting, hash,
                            baseOf = { baseOffset ->
                                val at = order.binarySearchOffset(baseOffset)
                                if (at < 0) throw IOException("${files.pack.name}: a delta names a base that is no entry")
                                val basePosition = (order[at] and POSITION_MASK).toInt()
                                placed[IdTables.search(all, total, length, index.ids, basePosition)]
                            },
                            baseById = { id -> IdTables.search(all, total, length, id, 0).let { if (it < 0) NOT_WRITTEN else placed[it] } },
                        )

                        written++
                        if (written % PROGRESS_EVERY == 0) {
                            if (Thread.currentThread().isInterrupted) {
                                throw InterruptedException("compaction cancelled")
                            }
                            progress?.update(COPYING, written, total)
                        }
                    }
                }
            }
            out.flush()
            // The trailer is the digest of everything before it, so it goes
            // to the file without passing through the digest.
            out.on(false)
            out.write(digest.digest())
        }
        progress?.update(COPYING, total, total)
        if (written != total) throw IOException("copied $written objects, expected $total")

        val checksum = copy.inputStream().use { input ->
            input.skip(copy.length() - length)
            input.readBytes()
        }
        val result = indexer.index(
            ReceivedPack(copy, checksum, copy.length()), hash, mirror.stagingDir(), progress,
        )
        val staged = MirrorRepository.PackFiles(
            File(staging, "${result.packName}.pack"),
            File(staging, "${result.packName}.idx"),
        )

        // The indexer derived these ids from content. If every id the old
        // packs listed is among them, every object arrived intact.
        progress?.update(VERIFYING, 0, total)
        val fresh = PackIndexReader.read(staged.idx, hash)
        if (fresh.count != total) {
            throw IOException("the compacted pack holds ${fresh.count} objects, the mirror held $total")
        }
        for (slot in 0 until total) {
            if (fresh.positionOf(all, slot) < 0) {
                throw IOException("an object of the mirror is missing from the compacted pack")
            }
            if (slot % PROGRESS_EVERY == 0 && Thread.currentThread().isInterrupted) {
                throw InterruptedException("compaction cancelled")
            }
        }
        // Refs are not rewritten, so each must name an object of the copy.
        // One that does not was dangling before; a compaction is no place to
        // paper over that, and the mirror stays as it is.
        for ((name, id) in mirror.localRefs()) {
            val raw = runCatching { hash.fromHex(id) }.getOrNull()
            if (raw == null || fresh.positionOf(raw, 0) < 0) {
                throw IOException("the ref $name names an object the mirror's packs do not hold")
            }
        }
        progress?.update(VERIFYING, total, total)

        val bytesAfter = staged.bytes
        // The point of no return is inside this call, and it is ordered so
        // that there is none: see adoptCompacted.
        mirror.adoptCompacted(staged, packs)
        return CompactionOutcome.Compacted(packs.size, bytesBefore, bytesAfter, total)
    }

    /**
     * Copies one entry, rewriting only how a delta names its base.
     *
     * An offset delta counts backwards to its base *within its own pack*; in
     * the new pack the base lies somewhere else. Wherever the base has already
     * been written the delta is stored as an offset delta to that place, which
     * is the compact form. A base not yet written can only be named by id.
     */
    private fun copyEntry(
        source: RandomAccessFile,
        offset: Long,
        next: Long,
        out: CountingOutput,
        hash: ObjectHash,
        baseOf: (Long) -> Long,
        baseById: (ByteArray) -> Long,
    ) {
        source.seek(offset)
        val header = ByteArray(MAX_SIZE_HEADER)
        var headerLength = 0
        var b: Int
        do {
            if (headerLength == header.size) throw IOException("an entry header is longer than any size allows")
            b = source.readUnsignedByte()
            header[headerLength++] = b.toByte()
        } while (b and 0x80 != 0)
        val type = (header[0].toInt() shr 4) and 7

        var base = NOT_WRITTEN
        var baseId: ByteArray? = null
        when (type) {
            KotlinPackIndexer.OBJ_OFS_DELTA -> {
                b = source.readUnsignedByte()
                var distance = (b and 0x7f).toLong()
                while (b and 0x80 != 0) {
                    b = source.readUnsignedByte()
                    distance = ((distance + 1) shl 7) or (b and 0x7f).toLong()
                }
                base = baseOf(offset - distance)
                if (base == NOT_WRITTEN) throw IOException("a delta's base was not copied before it")
            }

            KotlinPackIndexer.OBJ_REF_DELTA -> {
                baseId = ByteArray(hash.rawLength).also(source::readFully)
                base = baseById(baseId)
            }

            KotlinPackIndexer.OBJ_COMMIT, KotlinPackIndexer.OBJ_TREE,
            KotlinPackIndexer.OBJ_BLOB, KotlinPackIndexer.OBJ_TAG -> Unit

            else -> throw IOException("unknown object type $type in a pack")
        }

        val entryStart = out.position
        when {
            type != KotlinPackIndexer.OBJ_OFS_DELTA && type != KotlinPackIndexer.OBJ_REF_DELTA ->
                out.write(header, 0, headerLength)

            base != NOT_WRITTEN -> {
                header[0] = retyped(header[0], KotlinPackIndexer.OBJ_OFS_DELTA)
                out.write(header, 0, headerLength)
                out.write(offsetVarint(entryStart - base))
            }

            else -> {
                header[0] = retyped(header[0], KotlinPackIndexer.OBJ_REF_DELTA)
                out.write(header, 0, headerLength)
                out.write(baseId!!)
            }
        }

        var left = next - source.filePointer
        if (left <= 0) throw IOException("an entry has no data")
        val buffer = ByteArray(BUFFER)
        while (left > 0) {
            val read = source.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (read < 0) throw IOException("a pack ended inside an entry")
            out.write(buffer, 0, read)
            left -= read
        }
    }

    private fun retyped(first: Byte, type: Int): Byte =
        ((first.toInt() and 0x8f) or (type shl 4)).toByte()

    /** Git's encoding of an offset delta's distance: big-endian groups of seven bits, each but the last biased by one. */
    private fun offsetVarint(distance: Long): ByteArray {
        require(distance > 0) { "a delta must follow its base" }
        val bytes = ByteArray(10)
        var at = bytes.size - 1
        var rest = distance
        bytes[at] = (rest and 0x7f).toByte()
        rest = rest ushr 7
        while (rest != 0L) {
            rest -= 1
            bytes[--at] = (0x80 or (rest and 0x7f).toInt()).toByte()
            rest = rest ushr 7
        }
        return bytes.copyOfRange(at, bytes.size)
    }

    private fun checkHeader(source: RandomAccessFile, file: File) {
        val magic = ByteArray(4).also(source::readFully)
        if (!magic.contentEquals("PACK".toByteArray(Charsets.US_ASCII))) throw IOException("not a packfile: ${file.name}")
        val version = source.readInt()
        if (version != 2 && version != 3) throw IOException("unsupported pack version $version: ${file.name}")
    }

    /**
     * Each entry as one long — offset in the high bits, its position in the
     * index in the low ones — sorted, so the entries can be walked in pack
     * order without an object per entry.
     */
    private fun byOffset(index: PackIndex, packLength: Long, file: File): LongArray {
        if (index.count > POSITION_MASK || packLength >= (1L shl (63 - POSITION_BITS))) {
            throw IOException("${file.name} is larger than compaction can address")
        }
        return LongArray(index.count) { i -> (index.offsets[i] shl POSITION_BITS) or i.toLong() }.also { it.sort() }
    }

    private fun LongArray.binarySearchOffset(offset: Long): Int {
        var low = 0
        var high = size - 1
        while (low <= high) {
            val middle = (low + high) ushr 1
            val here = this[middle] ushr POSITION_BITS
            when {
                here < offset -> low = middle + 1
                here > offset -> high = middle - 1
                else -> return middle
            }
        }
        return -1
    }

    private class CountingOutput(private val out: OutputStream) {
        var position = 0L
            private set

        fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
            out.write(bytes, offset, length)
            position += length
        }

        fun writeInt(value: Int) {
            write(byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte()))
        }
    }

    companion object {
        const val READING = "Reading the pack indexes"
        const val COPYING = "Copying objects"
        const val VERIFYING = "Verifying the copy"

        private const val NOT_WRITTEN = -1L
        private const val BUFFER = 64 * 1024
        private const val PROGRESS_EVERY = 256
        private const val SPACE_FLOOR = 10L * 1024 * 1024

        /** A size header of ten bytes already describes more than a pack can hold. */
        private const val MAX_SIZE_HEADER = 10

        /** Low bits for the index position, the rest for the offset: 16 million objects, 512 GiB. */
        private const val POSITION_BITS = 24
        private const val POSITION_MASK = (1L shl POSITION_BITS) - 1
    }
}
