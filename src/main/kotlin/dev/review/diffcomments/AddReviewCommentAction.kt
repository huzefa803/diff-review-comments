package dev.review.diffcomments

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.project.DumbAwareAction

/** "Add Review Comment" on the selected lines (or the caret line) of a diff or file editor: opens the inline comment box. */
class AddReviewCommentAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible =
            e.project != null && e.getData(CommonDataKeys.EDITOR)?.getUserData(EditorCommentPresenter.PRESENTER) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.getData(CommonDataKeys.EDITOR)?.getUserData(EditorCommentPresenter.PRESENTER)?.openCommentBox()
    }
}
