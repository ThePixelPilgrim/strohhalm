package de.nereide.strohhalm.domain

import de.nereide.strohhalm.data.Repo
import java.io.File

/**
 * The repositories a new backup folder leaves behind in a folder that is gone.
 *
 * Each row stores an absolute mirror path, so choosing a new backup folder
 * applies only to repositories added afterwards. That is deliberate — the
 * stored path is what a later "move the mirrors" feature will move from — but
 * it means a repository whose old folder has vanished (a removed card) keeps
 * failing there forever. Those rows, and only those, can be pointed at the new
 * folder without losing anything, because there is nothing left to move.
 *
 * A repository whose old folder still exists is not stranded: its mirror is
 * intact where it is, and relocating the row would orphan real data.
 */
object StrandedRepos {

    fun of(
        repos: List<Repo>,
        newRoot: File,
        isDirectory: (File) -> Boolean = File::isDirectory,
    ): List<Repo> = repos.filter { repo ->
        val folder = File(repo.localPath).parentFile ?: return@filter false
        folder.path != newRoot.path && !isDirectory(folder)
    }
}
