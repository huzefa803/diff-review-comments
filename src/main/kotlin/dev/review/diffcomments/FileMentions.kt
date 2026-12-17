package dev.review.diffcomments

import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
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

    fun find(text: String, worktreeRoot: String): List<Mention> {
        val root = try {
            Worktrees.norm(Path.of(worktreeRoot))
        } catch (_: InvalidPathException) {
            return emptyList()
        }
        return PATTERN.findAll(text).mapNotNull { m ->
            val file = resolve(root, m.groupValues[1]) ?: return@mapNotNull null
            val line = (m.groups[2] ?: m.groups[4])?.value?.toIntOrNull()?.takeIf { it > 0 }
            val endLine = (m.groups[3] ?: m.groups[5])?.value?.toIntOrNull()?.takeIf { line != null && it >= line }
            Mention(m.range.first, m.range.last + 1, file, line, endLine)
        }.toList()
    }

    /** The existing regular file [path] names inside [root], or null (missing, a directory, or outside the worktree). */
    private fun resolve(root: Path, path: String): Path? = try {
        val p = Path.of(path)
        val candidate = (if (p.isAbsolute) p else root.resolve(p)).normalize()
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
