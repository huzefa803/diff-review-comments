package dev.review.diffcomments

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.IndexNotReadyException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * File mentions in comment text, such as `src/Foo.kt:42`, `src/Foo.kt:42-50`, `src/Foo.kt#L42` or `src/Foo.kt`.
 * Only mentions of files that exist inside the comment's worktree count; everything else stays plain text.
 */
object FileMentions {
    /** A mention at [start]..[end) (end exclusive) in the text. [line] is 1-based, null for "the whole file". */
    data class Mention(val start: Int, val end: Int, val file: Path, val line: Int?, val endLine: Int?)

    // A path (with a directory part, or a name with an extension), then an optional :line[-line] or #Lline[-Lline].
    private val PATTERN = Regex(
        """(?<![\w/.\-])((?:/|\.{1,2}/)?(?:[\w.\-]+/)+[\w.\-]*\w|[\w\-][\w.\-]*\.\w+)(?::(\d+)(?:-(\d+))?|#L(\d+)(?:-L?(\d+))?)?(?![\w/])""",
    )

    /**
     * Mentions in [text] of files inside [worktreeRoot]. A relative path is tried against the worktree root, then
     * against each folder above [commentedFile] (paths written from a sub-project such as `runtime/controller`).
     * Failing that, a path with a folder part is looked up by file name in [project]'s file index, and counts if
     * exactly one indexed file in the worktree ends with it.
     */
    fun find(text: String, worktreeRoot: String, commentedFile: String? = null, project: Project? = null): List<Mention> {
        val root = try {
            Worktrees.norm(Path.of(worktreeRoot))
        } catch (_: InvalidPathException) {
            return emptyList()
        }
        val bases = bases(root, commentedFile)
        return PATTERN.findAll(text).mapNotNull { m ->
            val path = m.groupValues[1]
            val file = bases.firstNotNullOfOrNull { resolve(root, it, path) }
                ?: project?.takeIf { path.contains('/') && !isRooted(path) }?.let { indexed(it, root, path) }
                ?: return@mapNotNull null
            val line = (m.groups[2] ?: m.groups[4])?.value?.toIntOrNull()?.takeIf { it > 0 }
            val endLine = (m.groups[3] ?: m.groups[5])?.value?.toIntOrNull()?.takeIf { line != null && it >= line }
            Mention(m.range.first, m.range.last + 1, file, line, endLine)
        }.toList()
    }

    private fun isRooted(path: String) = path.startsWith("/") || path.startsWith("./") || path.startsWith("../")

    /** The worktree root, then the folders above [commentedFile], nearest first, stopping before the root. */
    private fun bases(root: Path, commentedFile: String?): List<Path> {
        val start = commentedFile?.takeIf { it.isNotBlank() }
            ?.let { runCatching { root.resolve(it).normalize().parent }.getOrNull() }
        val above = generateSequence(start) { it.parent }.takeWhile { it.startsWith(root) && it != root }
        return listOf(root) + above
    }

    /**
     * The one file in [project]'s index whose path ends with [rel] and lies in [root], outside hidden folders
     * (other worktrees under `.claude/worktrees`, `.git`). Null when there are none or several, or while indexing.
     */
    private fun indexed(project: Project, root: Path, rel: String): Path? {
        if (project.isDisposed || DumbService.isDumb(project)) return null
        val suffix = "/$rel"
        val hits = try {
            ReadAction.compute<List<Path>, RuntimeException> {
                FilenameIndex.getVirtualFilesByName(rel.substringAfterLast('/'), GlobalSearchScope.projectScope(project))
                    .filter { !it.isDirectory && it.path.endsWith(suffix) }
                    .mapNotNull { runCatching { it.toNioPath() }.getOrNull() }
            }
        } catch (_: IndexNotReadyException) {
            return null
        }
        return hits.map { Worktrees.norm(it) }
            .filter { it.startsWith(root) && root.relativize(it).none { part -> part.toString().startsWith(".") } }
            .distinct().singleOrNull()
    }

    /** The existing regular file [path] names (relative to [base]) inside [root], or null (missing, a directory, or outside). */
    private fun resolve(root: Path, base: Path, path: String): Path? = try {
        val p = Path.of(path)
        val candidate = (if (p.isAbsolute) p else base.resolve(p)).normalize()
        if (!Files.isRegularFile(candidate)) null
        else Worktrees.norm(candidate).takeIf { it.startsWith(root) }
    } catch (_: InvalidPathException) {
        null
    } catch (_: java.io.IOException) {
        null
    }

    /** Opens [mention]'s file in this IDE window, with the caret at its line (or the top of the file). */
    fun open(project: Project, mention: Mention) {
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(mention.file) ?: return
        // Called from Swing mouse listeners, which hold no model lock in 2026.x.
        WriteIntentReadAction.run {
            OpenFileDescriptor(project, vf, ((mention.line ?: 1) - 1).coerceAtLeast(0), 0).navigate(true)
        }
    }
}
