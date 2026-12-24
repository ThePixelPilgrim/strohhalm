package de.nereide.strohhalm.domain.git

import java.io.DataInputStream
import java.io.File
import java.io.IOException

/**
 * A pack index held in two flat arrays: the ids, sorted, back to back, and the
 * offset of each. Flat on purpose — one object per entry would cost several
 * times the memory, and compaction holds the indexes of every pack of the
 * largest mirror at once.
 */
class PackIndex(
    val hash: ObjectHash,
    val count: Int,
    /** `count * hash.rawLength` bytes, in git's unsigned byte order. */
    val ids: ByteArray,
    /** The pack offset of the object at the same position in [ids]. */
    val offsets: LongArray,
) {
    fun idAt(position: Int): ByteArray =
        ids.copyOfRange(position * hash.rawLength, (position + 1) * hash.rawLength)

    /** The position of the id found at [sourcePosition] of [source], or -1. */
    fun positionOf(source: ByteArray, sourcePosition: Int): Int =
        IdTables.search(ids, count, hash.rawLength, source, sourcePosition)
}

/** Reads a version 2 pack index, the only version this engine and current git write. */
object PackIndexReader {

    private const val MAGIC = 0xff744f63.toInt()
    private const val LARGE_OFFSET_FLAG = Int.MIN_VALUE

    fun read(file: File, hash: ObjectHash): PackIndex =
        DataInputStream(file.inputStream().buffered()).use { input ->
            if (input.readInt() != MAGIC) throw IOException("not a version 2 pack index: $file")
            val version = input.readInt()
            if (version != 2) throw IOException("unsupported pack index version $version: $file")

            var count = 0
            repeat(256) { count = input.readInt() }
            if (count < 0) throw IOException("pack index declares a negative count: $file")

            val ids = ByteArray(Math.multiplyExact(count, hash.rawLength))
            input.readFully(ids)
            // The CRCs guard a pack against bit rot when it is copied entry
            // by entry; this engine re-derives every id from content instead.
            input.skipFully(count.toLong() * 4)

            val small = IntArray(count) { input.readInt() }
            val large = small.count { it and LARGE_OFFSET_FLAG != 0 }
            val table = LongArray(large) { input.readLong() }
            val offsets = LongArray(count) { i ->
                val value = small[i]
                if (value and LARGE_OFFSET_FLAG == 0) {
                    value.toLong()
                } else {
                    val at = value and LARGE_OFFSET_FLAG.inv()
                    if (at >= table.size) throw IOException("pack index points past its offset table: $file")
                    table[at]
                }
            }
            PackIndex(hash, count, ids, offsets)
        }

    private fun DataInputStream.skipFully(bytes: Long) {
        var left = bytes
        while (left > 0) {
            val skipped = skip(left)
            if (skipped <= 0) {
                if (read() < 0) throw IOException("pack index ended early")
                left--
            } else {
                left -= skipped
            }
        }
    }
}

/** Sorted, flat tables of object ids: searching and merging without boxing an id. */
internal object IdTables {

    fun compare(a: ByteArray, aPosition: Int, b: ByteArray, bPosition: Int, length: Int): Int {
        val aStart = aPosition * length
        val bStart = bPosition * length
        for (i in 0 until length) {
            val difference = (a[aStart + i].toInt() and 0xff) - (b[bStart + i].toInt() and 0xff)
            if (difference != 0) return difference
        }
        return 0
    }

    fun search(table: ByteArray, count: Int, length: Int, key: ByteArray, keyPosition: Int): Int {
        var low = 0
        var high = count - 1
        while (low <= high) {
            val middle = (low + high) ushr 1
            val order = compare(table, middle, key, keyPosition, length)
            when {
                order < 0 -> low = middle + 1
                order > 0 -> high = middle - 1
                else -> return middle
            }
        }
        return -1
    }

    /** The union of two sorted tables, each id once. Returns the table and its count. */
    fun merge(a: ByteArray, aCount: Int, b: ByteArray, bCount: Int, length: Int): Pair<ByteArray, Int> {
        val out = ByteArray(Math.multiplyExact(aCount + bCount, length))
        var i = 0
        var j = 0
        var n = 0
        fun take(from: ByteArray, position: Int) {
            System.arraycopy(from, position * length, out, n * length, length)
            n++
        }
        while (i < aCount && j < bCount) {
            val order = compare(a, i, b, j, length)
            when {
                order < 0 -> take(a, i++)
                order > 0 -> take(b, j++)
                else -> { take(a, i++); j++ }
            }
        }
        while (i < aCount) take(a, i++)
        while (j < bCount) take(b, j++)
        return out.copyOf(n * length) to n
    }
}
