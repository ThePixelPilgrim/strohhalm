package de.nereide.strohhalm.domain.git

import java.io.File
import java.io.IOException

/**
 * A bare mirror on disk.
 *
 * The layout is deliberately the plainest git accepts — loose `packed-refs`, a
 * `HEAD` file, packs under `objects/pack` — because the whole recovery promise is
 * that a user's own `git` can read the folder with no Strohhalm-specific tooling.
 *
 * Fetches append packs and never repack: nothing already written is rewritten
 * by a sync. Only a compaction the user asks for replaces packs, and only by a
 * verified copy — see [adoptCompacted]. This class is the one place the
 * mirror's refs and its set of packs are changed.
 */
class MirrorRepository(val gitDir: File) {

    fun exists(): Boolean = File(gitDir, "HEAD").isFile

    fun objectsDir(): File = File(gitDir, "objects")

    fun initialise(hash: ObjectHash) {
        createDirectory(File(gitDir, "objects/pack"))
        createDirectory(File(gitDir, "refs/heads"))
        createDirectory(File(gitDir, "refs/tags"))
        File(gitDir, "HEAD").writeText("ref: refs/heads/main\n")

        // Format version 1 plus an extension is how git marks a non-SHA-1
        // repository; a SHA-1 one stays at version 0 so older git can read it.
        val config = buildString {
            appendLine("[core]")
            appendLine("\trepositoryformatversion = ${if (hash == ObjectHash.SHA1) 0 else 1}")
            appendLine("\tfilemode = false")
            appendLine("\tbare = true")
            if (hash != ObjectHash.SHA1) {
                appendLine("[extensions]")
                appendLine("\tobjectFormat = ${hash.configName}")
            }
        }
        File(gitDir, "config").writeText(config)
    }

    /**
     * `mkdirs` reports failure by returning `false`, and discarding that return
     * is how a storage problem gets misreported as a missing file.
     *
     * On device this produced `.../yamiro.git/HEAD: open failed: ENOENT` — an
     * error naming HEAD, which was never the thing that failed. The directory
     * could not be created; HEAD was merely the first write to notice. Same
     * shape as the `remote hung up unexpectedly` and `Short read of block` traps
     * already recorded for this project: the message describes the symptom at
     * the bottom layer and hides the cause above it.
     *
     * The `isDirectory` re-check after a false return is not redundant: a
     * concurrent creator makes `mkdirs` fail on a directory that now exists.
     */
    private fun createDirectory(dir: File) {
        if (dir.isDirectory) return
        if (!dir.mkdirs() && !dir.isDirectory) {
            throw IOException(
                "could not create $dir — the backup folder is missing, full or not writable"
            )
        }
    }

    fun objectHash(): ObjectHash {
        val config = File(gitDir, "config")
        if (!config.isFile) throw IOException("not a repository: $gitDir")
        val declared = config.readLines()
            .firstOrNull { it.trim().startsWith("objectFormat") }
            ?.substringAfter('=')
            ?.trim()
        return declared?.let(ObjectHash::fromConfigName) ?: ObjectHash.SHA1
    }

    /** Every ref this mirror already holds, packed or loose. */
    fun localRefs(): Map<String, String> {
        val refs = linkedMapOf<String, String>()

        File(gitDir, "packed-refs").takeIf { it.isFile }?.forEachLine { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("^")) return@forEachLine
            val id = trimmed.substringBefore(' ')
            val name = trimmed.substringAfter(' ', "")
            if (name.isNotEmpty()) refs[name] = id
        }

        // A mirror created by the JGit engine may hold refs loose. Both must be
        // read, or an incremental fetch would offer no haves and re-download.
        // Loose wins over packed — git's own precedence, and the packed entry
        // is the stale one after a JGit fetch updated a ref loose.
        val refsRoot = File(gitDir, "refs")
        if (refsRoot.isDirectory) {
            refsRoot.walkTopDown().filter { it.isFile }.forEach { file ->
                val name = file.relativeTo(gitDir).path.replace(File.separatorChar, '/')
                refs[name] = file.readText().trim()
            }
        }
        return refs
    }

    fun refNames(): List<String> = localRefs().keys.sorted()

    /**
     * Replaces the ref set wholesale, which is what makes this a mirror: a ref
     * deleted upstream disappears here too. A merging write would let a deleted
     * branch linger forever and quietly diverge from the remote.
     */
    fun writeRefs(refs: List<RemoteRef>) {
        val head = refs.firstOrNull { it.name == "HEAD" }
        val entries = refs.filter { it.name != "HEAD" }.sortedBy { it.name }

        val packed = buildString {
            appendLine("# pack-refs with: peeled fully-peeled sorted ")
            entries.forEach { ref ->
                appendLine("${ref.objectId} ${ref.name}")
                ref.peeled?.let { appendLine("^$it") }
            }
        }
        File(gitDir, "packed-refs").writeText(packed)

        // Loose refs would shadow packed-refs, so a previous engine's leftovers
        // are cleared rather than left to win.
        File(gitDir, "refs").walkBottomUp().forEach { file ->
            if (file.isFile) file.delete()
        }
        File(gitDir, "refs/heads").mkdirs()
        File(gitDir, "refs/tags").mkdirs()

        head?.symrefTarget?.let(::setHead)
    }

    fun setHead(target: String) {
        File(gitDir, "HEAD").writeText("ref: $target\n")
    }

    /** A pack with its index. A pack file without an index is not part of the mirror. */
    class PackFiles(val pack: File, val idx: File) {
        val bytes: Long get() = pack.length() + idx.length()
    }

    /**
     * The packs the mirror reads its objects from, largest first. The order
     * matters to compaction: the pack read first keeps its objects exactly as
     * they are stored, deltas included.
     */
    fun packs(): List<PackFiles> =
        File(objectsDir(), "pack")
            .listFiles { file -> file.name.startsWith("pack-") && file.name.endsWith(".pack") }
            .orEmpty()
            .mapNotNull { pack ->
                File(pack.parentFile, pack.nameWithoutExtension + ".idx")
                    .takeIf { it.isFile }
                    ?.let { PackFiles(pack, it) }
            }
            .sortedWith(compareByDescending<PackFiles> { it.pack.length() }.thenBy { it.pack.name })

    /**
     * Where a compacted copy is built. Inside `objects` so it is on the same
     * filesystem as the packs and can be moved in by a rename; git ignores a
     * directory of this name.
     */
    fun stagingDir(): File = File(objectsDir(), "compact")

    /**
     * Removes what an interrupted compaction left: the staging area, and a
     * pack that was moved in without its index. Only safe while nothing else
     * writes the mirror — a sync, too, has a pack without an index for a
     * moment.
     */
    fun clearCompactionLeftovers() {
        stagingDir().deleteRecursively()
        File(objectsDir(), "pack")
            .listFiles { file -> file.name.startsWith("pack-") && file.name.endsWith(".pack") }
            .orEmpty()
            .filterNot { File(it.parentFile, it.nameWithoutExtension + ".idx").isFile }
            .forEach { it.delete() }
    }

    /**
     * Puts a verified compacted pack in the place of the packs it was built
     * from.
     *
     * The order is the whole safety argument. The new pack is moved in first
     * and its index second, because git reads a pack only once its index
     * exists. From that moment every object is held twice, which is harmless.
     * Only then are the old packs removed, each index before its pack, so no
     * index ever names a pack that is gone. Wherever this stops — a full
     * disk, a dead process — the mirror holds every object it held before.
     *
     * Refs are not touched: the objects they name are the same objects.
     */
    fun adoptCompacted(staged: PackFiles, replaced: List<PackFiles>) {
        val packDir = File(objectsDir(), "pack")
        val pack = File(packDir, staged.pack.name)
        val idx = File(packDir, staged.idx.name)

        // The copy can come out byte-identical to a pack already there, when
        // every other pack only repeated it. That pack then stays as it is.
        val alreadyThere = pack.isFile && idx.isFile
        if (!alreadyThere) {
            if (!staged.pack.renameTo(pack)) {
                throw IOException("could not move the compacted pack into place: $pack")
            }
            if (!staged.idx.renameTo(idx)) {
                pack.delete()
                throw IOException("could not move the compacted index into place: $idx")
            }
        }

        replaced.filterNot { it.pack.name == pack.name }.forEach { old ->
            old.idx.delete()
            // Whatever else a previous engine kept beside the pack — a
            // bitmap, a reverse index — describes a pack that is going away.
            packDir.listFiles { file -> file.name.startsWith(old.pack.nameWithoutExtension + ".") }
                .orEmpty()
                .forEach { it.delete() }
        }
        stagingDir().deleteRecursively()
    }
}
