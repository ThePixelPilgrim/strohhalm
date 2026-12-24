package de.nereide.strohhalm.domain

import de.nereide.strohhalm.data.Repo
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class StrandedReposTest {

    private val card = File("/storage/57EC-7BD6/GitBackup")
    private val internal = File("/storage/emulated/0/Documents/GitBackup")

    private fun repo(id: Long, folder: File, name: String) = Repo(
        id = id,
        displayName = name,
        remoteUrl = "ssh://git@host/$name.git",
        localPath = File(folder, "$name.git").path,
        hostKeyFingerprint = null,
        createdAt = 0L,
    )

    @Test
    fun `a repository in a folder that is gone is stranded`() {
        val repos = listOf(repo(1, card, "yamiro"))

        val stranded = StrandedRepos.of(repos, internal, isDirectory = { false })

        assertEquals(listOf(1L), stranded.map { it.id })
    }

    @Test
    fun `a repository whose old folder still exists is left where it is`() {
        val repos = listOf(repo(1, card, "yamiro"))

        val stranded = StrandedRepos.of(repos, internal, isDirectory = { it == card })

        assertEquals(emptyList<Long>(), stranded.map { it.id })
    }

    @Test
    fun `a repository already in the new folder is never stranded`() {
        val repos = listOf(repo(1, internal, "yamiro"), repo(2, card, "notes"))

        // Even if the new folder cannot be seen right now.
        val stranded = StrandedRepos.of(repos, internal, isDirectory = { false })

        assertEquals(listOf(2L), stranded.map { it.id })
    }
}
