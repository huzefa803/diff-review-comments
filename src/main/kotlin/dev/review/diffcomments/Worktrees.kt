package dev.review.diffcomments

import java.nio.file.Files
import java.nio.file.Path

/** A git worktree (or, for files outside git, the IDE project directory). */
data class Worktree(
    /** Absolute, symlink-resolved root. */
    val root: String,
    val branch: String?,
    /** Root of the main repository this worktree belongs to. */
    val repo: String?,
) {
    val name: String get() = Path.of(root).fileName?.toString() ?: root
}

/** Finds worktrees by reading `.git` on disk, so it needs no Git plugin and works for linked worktrees. */
object Worktrees {
    /** The git worktree containing [start], or null if it isn't inside one. */
    fun find(start: Path): Worktree? {
        var dir: Path? = norm(start).let { if (Files.isDirectory(it)) it else it.parent }
        while (dir != null) {
            val dotGit = dir.resolve(".git")
            if (Files.isDirectory(dotGit)) {
                return Worktree(dir.toString(), branch(dotGit), dir.toString())
            }
            if (Files.isRegularFile(dotGit)) {
                // Linked worktree: ".git" is a file with "gitdir: <main>/.git/worktrees/<name>".
                val gitDir = runCatching { Files.readString(dotGit) }.getOrNull()
                    ?.lineSequence()?.firstOrNull { it.startsWith("gitdir:") }
                    ?.removePrefix("gitdir:")?.trim()
                    ?.let { dir.resolve(it).normalize() }
                val commonDir = gitDir?.resolve("commondir")?.takeIf { Files.isRegularFile(it) }
                    ?.let { gitDir.resolve(Files.readString(it).trim()).normalize() }
                val repo = commonDir?.takeIf { it.fileName?.toString() == ".git" }?.parent?.let(::norm)
                return Worktree(dir.toString(), gitDir?.let(::branch), repo?.toString())
            }
            dir = dir.parent
        }
        return null
    }

    /** The worktree for [file]; falls back to [projectBase] when the file is in the project but not in git. */
    fun forFile(file: Path, projectBase: String?): Worktree? {
        find(file)?.let { return it }
        val base = projectBase?.let { norm(Path.of(it)) } ?: return null
        return if (norm(file).startsWith(base)) Worktree(base.toString(), null, null) else null
    }

    /** [file] relative to [worktree], with forward slashes. */
    fun relative(worktree: Worktree, file: Path): String =
        Path.of(worktree.root).relativize(norm(file)).toString().replace('\\', '/')

    fun norm(p: Path): Path = runCatching { p.toRealPath() }.getOrElse { p.toAbsolutePath().normalize() }

    private fun branch(gitDir: Path): String? {
        val head = runCatching { Files.readString(gitDir.resolve("HEAD")).trim() }.getOrNull() ?: return null
        return if (head.startsWith("ref: refs/heads/")) head.removePrefix("ref: refs/heads/") else head.take(10)
    }
}
