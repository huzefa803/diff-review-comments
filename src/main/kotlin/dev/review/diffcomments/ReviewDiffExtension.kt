package dev.review.diffcomments

import com.intellij.diff.DiffContext
import com.intellij.diff.DiffExtension
import com.intellij.diff.FrameDiffTool
import com.intellij.diff.contents.DocumentContent
import com.intellij.diff.requests.ContentDiffRequest
import com.intellij.diff.requests.DiffRequest
import com.intellij.diff.tools.util.side.OnesideTextDiffViewer
import com.intellij.diff.tools.util.side.TwosideTextDiffViewer
import com.intellij.diff.util.Side
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.project.Project
import java.nio.file.Path

/**
 * Hooks every diff viewer: tags its editors with the file/side they show (read by [AddReviewCommentAction])
 * and attaches an [EditorCommentPresenter] to draw existing comments.
 *
 * Supported: side-by-side and one-sided text diffs. The unified viewer is not supported, since its lines
 * mix both sides.
 */
class ReviewDiffExtension : DiffExtension() {
    override fun onViewerCreated(viewer: FrameDiffTool.DiffViewer, context: DiffContext, request: DiffRequest) {
        val project = context.project ?: return
        if (request !is ContentDiffRequest) return
        val (worktree, path) = resolveLocation(project, request) ?: return

        when (viewer) {
            is TwosideTextDiffViewer -> {
                attach(project, viewer, viewer.editor1, ReviewTarget(worktree, path, SIDE_OLD))
                attach(project, viewer, viewer.editor2, ReviewTarget(worktree, path, SIDE_NEW))
            }
            is OnesideTextDiffViewer -> {
                val side = if (viewer.side == Side.LEFT) SIDE_OLD else SIDE_NEW
                attach(project, viewer, viewer.editor, ReviewTarget(worktree, path, side))
            }
        }
    }

    private fun attach(project: Project, viewer: FrameDiffTool.DiffViewer, editor: EditorEx, target: ReviewTarget) {
        editor.putUserData(REVIEW_TARGET, target)
        EditorCommentPresenter(project, editor, target, viewer)
    }

    /**
     * Base revisions from VCS are in-memory files with no real path, so prefer the working-copy (right) side and
     * fall back to the left one. The comment belongs to the git worktree that contains the file, whichever IDE
     * window shows the diff. Files in neither git nor the project are ignored.
     */
    private fun resolveLocation(project: Project, request: ContentDiffRequest): Pair<Worktree, String>? =
        request.contents.asReversed()
            .filterIsInstance<DocumentContent>()
            .firstNotNullOfOrNull { content ->
                val vf = content.highlightFile?.takeIf { it.isInLocalFileSystem } ?: return@firstNotNullOfOrNull null
                val file = Path.of(vf.path)
                Worktrees.forFile(file, project.basePath)?.let { it to Worktrees.relative(it, file) }
            }
}
