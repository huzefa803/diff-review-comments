package dev.review.diffcomments

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import java.nio.file.Path

/** Shows review comments in normal file editors too (e.g. after clicking a comment in the tool window). */
class FileEditorComments : EditorFactoryListener {
    override fun editorCreated(event: EditorFactoryEvent) {
        val editor = event.editor as? EditorEx ?: return
        val project = editor.project ?: return
        // Diff editors are handled by ReviewDiffExtension; UNTYPED covers file editors some hosts create untyped.
        if (editor.editorKind !in setOf(EditorKind.MAIN_EDITOR, EditorKind.UNTYPED) || editor.getUserData(EditorCommentPresenter.PRESENTER) != null) return
        val vf = FileDocumentManager.getInstance().getFile(editor.document)?.takeIf { it.isInLocalFileSystem } ?: return
        val file = Path.of(vf.path)
        val worktree = Worktrees.forFile(file, project.basePath) ?: return
        val target = ReviewTarget(worktree, Worktrees.relative(worktree, file), SIDE_NEW)
        EditorCommentPresenter(project, editor, target, project.service<ReviewProjectScope>(), fileMode = true)
    }

    override fun editorReleased(event: EditorFactoryEvent) {
        event.editor.getUserData(EditorCommentPresenter.PRESENTER)?.takeIf { it.fileMode }?.let(Disposer::dispose)
    }
}

/** Parent disposable for per-project plugin objects, so they go away with the project or the plugin. */
@Service(Service.Level.PROJECT)
class ReviewProjectScope : Disposable {
    override fun dispose() {}
}
