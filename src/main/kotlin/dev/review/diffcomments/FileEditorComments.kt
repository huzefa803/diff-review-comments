package dev.review.diffcomments

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.util.Disposer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** Shows review comments in normal file editors too (e.g. after clicking a comment in the tool window). */
class FileEditorComments : EditorFactoryListener {
    override fun editorCreated(event: EditorFactoryEvent) = attach(event.editor)

    override fun editorReleased(event: EditorFactoryEvent) {
        event.editor.getUserData(EditorCommentPresenter.PRESENTER)?.takeIf { it.fileMode }?.let(Disposer::dispose)
    }

    companion object {
        /** Shows comments in [editor] if it is a file editor of a file in a worktree (or the project). */
        fun attach(editor: Editor) {
            if (editor !is EditorEx || editor.isDisposed) return
            val project = editor.project ?: return
            // Diff editors are handled by ReviewDiffExtension; UNTYPED covers file editors some hosts create untyped.
            if (editor.editorKind !in setOf(EditorKind.MAIN_EDITOR, EditorKind.UNTYPED)) return
            if (editor.getUserData(EditorCommentPresenter.PRESENTER) != null) return
            val vf = FileDocumentManager.getInstance().getFile(editor.document)?.takeIf { it.isInLocalFileSystem } ?: return
            val file = Path.of(vf.path)
            val worktree = Worktrees.forFile(file, project.basePath) ?: return
            val target = ReviewTarget(worktree, Worktrees.relative(worktree, file), SIDE_NEW)
            EditorCommentPresenter(project, editor, target, project.service<ReviewProjectScope>(), fileMode = true)
        }
    }
}

/**
 * [FileEditorComments] only hears about editors created after the plugin loads. When the plugin is installed or
 * updated without a restart, this attaches to the editors that were already open. It also runs on project open,
 * where it finds those editors already handled and does nothing.
 */
class AttachOpenEditors : ProjectActivity {
    override suspend fun execute(project: Project) = withContext(Dispatchers.EDT) {
        WriteIntentReadAction.run {
            EditorFactory.getInstance().allEditors.filter { it.project === project }.forEach(FileEditorComments::attach)
        }
    }
}

/**
 * Parent for per-project plugin objects, so they go away with the project or the plugin. IntelliJ disposes this
 * service when the plugin is unloaded; anything still attached to an editor or diff window after that would keep
 * the plugin's classes in memory and force a restart.
 */
@Service(Service.Level.PROJECT)
class ReviewProjectScope : Disposable {
    private val owned: MutableSet<Disposable> = ConcurrentHashMap.newKeySet()

    /**
     * Disposes [child] when [parent] is disposed or when this scope is (plugin unload, project close), whichever
     * comes first. Disposing [child] detaches it from [parent], so nothing of the plugin stays behind there.
     */
    fun own(parent: Disposable, child: Disposable) {
        if (parent === this) return Disposer.register(this, child)
        owned += child
        Disposer.register(parent, child)
        Disposer.register(child) { owned -= child }
    }

    internal val ownedCount get() = owned.size

    /** Disposes everything [own] attached to other parents. */
    internal fun releaseAll() = owned.toList().forEach(Disposer::dispose)

    override fun dispose() = releaseAll()
}
