package de.nereide.strohhalm.domain.git

import de.nereide.strohhalm.domain.SyncErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile

/**
 * Compaction against real git: the mirrors are assembled from packs git itself
 * wrote, and git judges the result. A mirror here holds two self-contained
 * packs, the second repeating every object of the first — the shape a mirror
 * takes after fetches without thin packs.
 */
class PackCompactorTest {

    @get:Rule val temp = TemporaryFolder()

    private fun git(vararg args: String, cwd: File): String {
        val process = ProcessBuilder("git", *args).directory(cwd).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals("git ${args.joinToString(" ")} failed:\n$output", 0, process.waitFor())
        return output
    }

    private fun gitSupports(format: String): Boolean = runCatching {
        git("init", "--object-format=$format", "--bare", "probe-$format.git", cwd = temp.newFolder())
        true
    }.getOrDefault(false)

    private fun commit(work: File, round: Int) {
        repeat(6) { i ->
            // Long, mostly shared lines, so git stores later versions as deltas.
            File(work, "file$i.txt").writeText(
                (0 until 400).joinToString("\n") { line -> "file $i line $line round ${if (line % 50 == 0) round else 0}" }
            )
        }
        git("add", ".", cwd = work)
        git("commit", "-q", "-m", "round $round", cwd = work)
    }

    /** A bare mirror holding [packs] packs, each a full repack of a longer history. */
    private fun mirrorWithPacks(format: String, packs: Int): MirrorRepository {
        assumeTrue("this git cannot create $format repositories", gitSupports(format))
        val work = temp.newFolder()
        git("init", "-q", "--object-format=$format", cwd = work)
        git("config", "user.email", "test@example.invalid", cwd = work)
        git("config", "user.name", "Test", cwd = work)

        val hash = ObjectHash.fromConfigName(format)
        val mirror = MirrorRepository(File(temp.newFolder(), "mirror.git"))
        mirror.initialise(hash)
        val packDir = File(mirror.objectsDir(), "pack")

        repeat(packs) { round ->
            repeat(3) { commit(work, round * 3 + it) }
            git("repack", "-adq", cwd = work)
            File(work, ".git/objects/pack").listFiles()!!
                .filter { it.extension == "pack" || it.extension == "idx" }
                .forEach { it.copyTo(File(packDir, it.name), overwrite = true) }
        }
        git("tag", "v1", cwd = work)

        File(mirror.gitDir, "packed-refs").writeText(
            git("for-each-ref", "--format=%(objectname) %(refname)", cwd = work)
        )
        mirror.setHead(git("symbolic-ref", "HEAD", cwd = work).trim())
        return mirror
    }

    private fun MirrorRepository.objects(): String =
        git("rev-list", "--all", "--objects", cwd = gitDir).lines().sorted().joinToString("\n")

    private fun MirrorRepository.packNames(): List<String> =
        File(objectsDir(), "pack").list()!!.sorted()

    private fun compactsToOnePack(format: String) {
        val mirror = mirrorWithPacks(format, packs = 3)
        assertTrue(git("fsck", "--strict", cwd = mirror.gitDir).isBlank())
        val before = mirror.objects()
        val bytesBefore = mirror.packs().sumOf { it.bytes }
        assertEquals(3, mirror.packs().size)

        val outcome = PackCompactor().compact(mirror, null)

        assertTrue("outcome: $outcome", outcome is CompactionOutcome.Compacted)
        outcome as CompactionOutcome.Compacted
        assertEquals(3, outcome.packsBefore)
        assertEquals(bytesBefore, outcome.bytesBefore)
        assertTrue("smaller: ${outcome.bytesAfter} < $bytesBefore", outcome.bytesAfter < bytesBefore)

        val names = mirror.packNames()
        assertEquals("one pack and its index remain: $names", 2, names.size)
        assertFalse("no staging area is left", mirror.stagingDir().exists())
        assertTrue(git("fsck", "--strict", cwd = mirror.gitDir).isBlank())
        assertEquals("every object is still reachable", before, mirror.objects())
        git("verify-pack", "-v", File(mirror.objectsDir(), "pack/${names.first { it.endsWith(".idx") }}").path, cwd = mirror.gitDir)
        // And a person can still restore from it with nothing but git.
        git("clone", "-q", mirror.gitDir.path, File(temp.newFolder(), "restored").path, cwd = temp.root)
    }

    @Test
    fun `a sha1 mirror of several packs becomes one pack that git accepts`() = compactsToOnePack("sha1")

    @Test
    fun `a sha256 mirror of several packs becomes one pack that git accepts`() = compactsToOnePack("sha256")

    @Test
    fun `a mirror with one pack is already compact and is not touched`() {
        val mirror = mirrorWithPacks("sha1", packs = 1)
        val names = mirror.packNames()
        val stamp = File(mirror.objectsDir(), "pack/${names.first()}").lastModified()

        assertEquals(CompactionOutcome.AlreadyCompact, PackCompactor().compact(mirror, null))

        assertEquals(names, mirror.packNames())
        assertEquals(stamp, File(mirror.objectsDir(), "pack/${names.first()}").lastModified())
    }

    @Test
    fun `too little space refuses before anything is written`() {
        val mirror = mirrorWithPacks("sha1", packs = 2)
        val names = mirror.packNames()

        val outcome = PackCompactor(usableSpace = { 1024L }).compact(mirror, null)

        assertEquals(SyncErrorCode.LOW_STORAGE, (outcome as CompactionOutcome.Failure).error.code)
        assertEquals(names, mirror.packNames())
        assertFalse(mirror.stagingDir().exists())
    }

    @Test
    fun `a damaged pack fails the compaction and leaves the mirror as it was`() {
        val mirror = mirrorWithPacks("sha1", packs = 2)
        val names = mirror.packNames()
        // The largest pack is read first and gives most objects; damage its body.
        val victim = mirror.packs().first().pack
        RandomAccessFile(victim, "rw").use { file ->
            file.seek(victim.length() / 2)
            file.write(ByteArray(64) { 0x55 })
        }
        val damaged = victim.readBytes()

        val outcome = PackCompactor().compact(mirror, null)

        assertTrue("outcome: $outcome", outcome is CompactionOutcome.Failure)
        assertEquals(names, mirror.packNames())
        assertTrue("the old pack is untouched", damaged.contentEquals(victim.readBytes()))
        assertFalse(mirror.stagingDir().exists())
    }

    @Test
    fun `a ref that names no object of the mirror stops the compaction`() {
        val mirror = mirrorWithPacks("sha1", packs = 2)
        val names = mirror.packNames()
        File(mirror.gitDir, "packed-refs").appendText("${"ab".repeat(20)} refs/heads/dangling\n")

        val outcome = PackCompactor().compact(mirror, null)

        val failure = outcome as CompactionOutcome.Failure
        assertTrue(failure.error.detail.orEmpty(), failure.error.detail.orEmpty().contains("refs/heads/dangling"))
        assertEquals(names, mirror.packNames())
        assertFalse(mirror.stagingDir().exists())
    }

    @Test
    fun `what an interrupted compaction left behind is cleared by the next one`() {
        val mirror = mirrorWithPacks("sha1", packs = 2)
        val stale = File(mirror.stagingDir(), "pack").apply { mkdirs() }
        File(stale, "incoming-123.pack").writeText("half a pack")
        // A pack moved in without its index: the step died between the two renames.
        File(mirror.objectsDir(), "pack/pack-deadbeef.pack").writeText("no index")
        val before = mirror.objects()

        val outcome = PackCompactor().compact(mirror, null)

        assertTrue("outcome: $outcome", outcome is CompactionOutcome.Compacted)
        assertEquals(2, mirror.packNames().size)
        assertFalse(mirror.stagingDir().exists())
        assertEquals(before, mirror.objects())
        assertTrue(git("fsck", "--strict", cwd = mirror.gitDir).isBlank())
    }

    @Test
    fun `the index reader returns what the index writer wrote`() {
        val mirror = mirrorWithPacks("sha256", packs = 1)
        val files = mirror.packs().single()

        val index = PackIndexReader.read(files.idx, ObjectHash.SHA256)

        val listed = git("show-index", "--object-format=sha256", cwd = mirror.gitDir, stdin = files.idx)
            .lines().filter { it.isNotBlank() }
            .map { it.split(" ").let { parts -> parts[1] to parts[0].toLong() } }
            .sortedBy { it.first }
        assertEquals(listed.size, index.count)
        listed.forEachIndexed { i, (id, offset) ->
            assertEquals(id, ObjectHash.SHA256.toHex(index.idAt(i)))
            assertEquals(offset, index.offsets[i])
        }
    }

    private fun git(vararg args: String, cwd: File, stdin: File): String {
        val process = ProcessBuilder("git", *args).directory(cwd)
            .redirectInput(stdin).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals("git ${args.joinToString(" ")} failed:\n$output", 0, process.waitFor())
        return output
    }
}
