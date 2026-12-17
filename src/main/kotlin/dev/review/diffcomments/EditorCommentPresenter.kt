package dev.review.diffcomments

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.EditorMouseMotionListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.ui.JBColor
import java.awt.Color
import javax.swing.Icon

/** Draws the comments for one diff editor and redraws when the store changes. */
class EditorCommentPresenter(
    private val project: Project,
    private val editor: EditorEx,
    private val target: ReviewTarget,
    parent: Disposable,
    /**
     * true: a normal file editor. Shows every comment on the file (both sides) where its code is now, and has no
     * "+" icon. false: a diff editor side, showing that side's comments at their recorded lines.
     */
    val fileMode: Boolean = false,
) : Disposable {
    private val store = service<ReviewCommentStore>()
    private val cards = linkedMapOf<String, CommentThreadCard>()
    private val expandedIds = mutableSetOf<String>()
    /** Threads showing all their messages, not just the last few. */
    private val fullHistoryIds = mutableSetOf<String>()
    private val highlighters = mutableListOf<RangeHighlighter>()
    private var hover: RangeHighlighter? = null
    private var hoverLine = -1
    private var relayoutQueued = false

    init {
        // Owned by the plugin's project scope too, so a diff window left open can't keep the plugin loaded.
        project.service<ReviewProjectScope>().own(parent, this)
        editor.putUserData(PRESENTER, this)
        store.addListener(this) { refresh() }
        // Re-place threads after the text changes (typing, undo, or a reload after the file changed on disk).
        // Coalesced: many changes in one event cause one refresh, after the change is complete.
        editor.document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                if (relayoutQueued || cards.isEmpty()) return
                relayoutQueued = true
                ApplicationManager.getApplication().invokeLater({
                    relayoutQueued = false
                    refresh()
                }, { editor.isDisposed })
            }
        }, this)
        editor.addEditorMouseMotionListener(object : EditorMouseMotionListener {
            override fun mouseMoved(e: EditorMouseEvent) = setHoverLine(e.logicalPosition.line)
        }, this)
        editor.addEditorMouseListener(object : EditorMouseListener {
            override fun mouseExited(e: EditorMouseEvent) = setHoverLine(-1)
        }, this)
        refresh()
    }

    /**
     * Opens the inline comment box. With a selection that covers [line] (or no [line]), comments on the selected
     * lines; otherwise on [line] or the caret line.
     */
    fun openCommentBox(line: Int? = null): InlineCommentEditor =
        WriteIntentReadAction.compute<InlineCommentEditor> { openCommentBoxLocked(line) }

    private fun openCommentBoxLocked(line: Int?): InlineCommentEditor {
        val doc = editor.document
        val sel = editor.selectionModel
        var (start, end) = if (sel.hasSelection()) {
            // A selection ending at column 0 of the next line doesn't include that line.
            doc.getLineNumber(sel.selectionStart) to doc.getLineNumber(maxOf(sel.selectionStart, sel.selectionEnd - 1))
        } else {
            val l = line ?: editor.caretModel.logicalPosition.line
            l to l
        }
        if (line != null && line !in start..end) {
            start = line; end = line
        }
        val last = (doc.lineCount - 1).coerceAtLeast(0)
        return InlineCommentEditor.open(project, editor, target, start.coerceIn(0, last), end.coerceIn(0, last), this)
    }

    /** Shows the "+" gutter icon on [line], or hides it for -1. */
    internal fun setHoverLine(line: Int) = WriteIntentReadAction.run { setHoverLineLocked(line) }

    private fun setHoverLineLocked(line: Int) {
        val valid = if (line in 0 until editor.document.lineCount) line else -1
        if (valid == hoverLine || editor.isDisposed) return
        hoverLine = valid
        hover?.let { editor.markupModel.removeHighlighter(it) }
        hover = null
        if (valid < 0) return
        hover = editor.markupModel.addLineHighlighter(valid, HighlighterLayer.LAST, null).apply {
            gutterIconRenderer = AddCommentGutterIcon(valid)
        }
    }

    internal fun hoverIcon(): AddCommentGutterIcon? = hover?.gutterIconRenderer as? AddCommentGutterIcon

    inner class AddCommentGutterIcon(val line: Int) : GutterIconRenderer() {
        override fun getIcon(): Icon = AllIcons.General.Add
        override fun getTooltipText() = "Add review comment"
        override fun isNavigateAction() = true
        override fun getAlignment() = Alignment.LEFT
        override fun getClickAction(): AnAction = DumbAwareAction.create { openCommentBox(line) }
        override fun equals(other: Any?) = other is AddCommentGutterIcon && other.line == line
        override fun hashCode() = line
    }

    /** Number of comment threads drawn (for tests). */
    internal val drawnCount: Int get() = cards.size

    /** The thread card for comment [id], if drawn here. */
    fun card(id: String): CommentThreadCard? = cards[id]

    /** Expands the thread (if collapsed) and puts the cursor in its reply field. */
    fun focusReply(id: String) = WriteIntentReadAction.run {
        if (cards[id]?.expanded == false) {
            expandedIds += id
            refreshLocked()
        }
        cards[id]?.focusReply()
    }

    private fun refresh() = WriteIntentReadAction.run { refreshLocked() }

    private fun refreshLocked() {
        if (editor.isDisposed) return
        highlighters.forEach { editor.markupModel.removeHighlighter(it) }
        highlighters.clear()
        val doc = editor.document
        if (doc.lineCount == 0) {
            disposeCards()
            return
        }
        val comments = if (fileMode) store.forFile(target.worktree.root, target.path) else store.forTarget(target)
        val keep = mutableSetOf<String>()
        val text = doc.text
        val span: (ReviewComment) -> Int = { (it.endLine - it.startLine).coerceAtLeast(0) }
        for (c in comments) {
            // The base side of a diff never changes, so its recorded lines stay right. Anything showing the working
            // copy can drift: find the code again, starting from where the thread was last shown.
            val start = if (fileMode || target.side == SIDE_NEW) {
                val hint = cards[c.id]?.currentLine()?.let { it - span(c) } ?: (c.startLine - 1)
                CommentLocator.line(text, c, hint)
            } else {
                (c.startLine - 1).coerceIn(0, doc.lineCount - 1)
            }
            val end = (start + span(c)).coerceIn(start, doc.lineCount - 1)

            highlighters += editor.markupModel.addRangeHighlighter(
                doc.getLineStartOffset(start),
                doc.getLineEndOffset(end),
                HighlighterLayer.SELECTION - 1,
                if (c.status == STATUS_OPEN) TextAttributes().apply { backgroundColor = OPEN_LINE_BG } else null,
                HighlighterTargetArea.LINES_IN_RANGE,
            ).apply { gutterIconRenderer = CommentGutterIcon(project, c) { focusReply(c.id) } }

            keep += c.id
            val expanded = c.status == STATUS_OPEN || c.id in expandedIds
            val old = cards[c.id]
            // Unchanged threads keep their component, so selection, focus and a half-typed reply survive.
            val fullHistory = c.id in fullHistoryIds
            if (old != null && old.comment == c && old.currentLine() == end && old.expanded == expanded &&
                old.fullHistory == fullHistory
            ) continue
            val draft = old?.replyField?.text.orEmpty()
            val hadFocus = old?.hasReplyFocus() == true
            old?.let { Disposer.dispose(it) }
            // Rebuild after the click handler returns: it belongs to the card being replaced.
            fun rebuildLater() = ApplicationManager.getApplication().invokeLater({ refresh() }, { editor.isDisposed })
            val card = CommentThreadCard(
                project, editor, c, end, expanded, draft, fullHistory,
                onFullHistoryChanged = { value ->
                    if (value) fullHistoryIds += c.id else fullHistoryIds -= c.id
                    rebuildLater()
                },
            ) { value ->
                if (value) expandedIds += c.id else expandedIds -= c.id
                rebuildLater()
            }
            card.show(this)
            cards[c.id] = card
            if (hadFocus) card.focusReply()
        }
        (cards.keys - keep).toList().forEach { id -> cards.remove(id)?.let { Disposer.dispose(it) } }
    }

    private fun disposeCards() {
        cards.values.forEach { Disposer.dispose(it) }
        cards.clear()
    }

    override fun dispose() {
        if (editor.getUserData(PRESENTER) === this) editor.putUserData(PRESENTER, null)
        if (editor.getUserData(REVIEW_TARGET) === target) editor.putUserData(REVIEW_TARGET, null)
        disposeCards()
        if (!editor.isDisposed) {
            highlighters.forEach { editor.markupModel.removeHighlighter(it) }
            highlighters.clear()
            hover?.let { editor.markupModel.removeHighlighter(it) }
        }
    }

    companion object {
        val PRESENTER: Key<EditorCommentPresenter> = Key.create("dev.review.diffcomments.presenter")

        private val OPEN_LINE_BG = JBColor(Color(255, 244, 204), Color(74, 64, 32))
    }
}

/** Gutter icon on the first commented line; clicking it opens the comment's actions. */
private class CommentGutterIcon(
    private val project: Project,
    private val comment: ReviewComment,
    private val reply: () -> Unit,
) : GutterIconRenderer() {
    override fun getIcon(): Icon = when (comment.status) {
        STATUS_RESOLVED -> AllIcons.Actions.Checked
        STATUS_DISMISSED -> AllIcons.Actions.Cancel
        else -> AllIcons.General.Balloon
    }

    override fun getTooltipText() = "${comment.status}: ${comment.body.take(200)}"

    override fun isNavigateAction() = true

    override fun getAlignment() = Alignment.RIGHT

    override fun getPopupMenuActions(): ActionGroup = actions()

    override fun getClickAction(): AnAction = DumbAwareAction.create { e ->
        com.intellij.openapi.ui.popup.JBPopupFactory.getInstance()
            .createActionGroupPopup("Review comment ${comment.id}", actions(), e.dataContext, null, true)
            .showInBestPositionFor(e.dataContext)
    }

    private fun actions(): ActionGroup {
        val store = service<ReviewCommentStore>()
        val id = comment.id
        return DefaultActionGroup().apply {
            if (comment.status != STATUS_RESOLVED) add(act("Resolve") { store.setStatus(id, STATUS_RESOLVED) })
            if (comment.status != STATUS_OPEN) add(act("Reopen") { store.setStatus(id, STATUS_OPEN) })
            if (comment.status != STATUS_DISMISSED) add(act("Dismiss") { store.setStatus(id, STATUS_DISMISSED) })
            add(act("Reply") { reply() })
            add(act("Edit…") {
                Messages.showMultilineInputDialog(project, "Comment:", "Edit ${comment.id}", comment.body, null, null)
                    ?.takeIf { it.isNotBlank() }?.let { store.editBody(id, it.trim()) }
            })
            add(act("Delete") { store.delete(id) })
        }
    }

    private fun act(text: String, run: () -> Unit): AnAction = object : DumbAwareAction(text) {
        override fun actionPerformed(e: AnActionEvent) = run()
    }

    override fun equals(other: Any?) = other is CommentGutterIcon && other.comment == comment
    override fun hashCode() = comment.hashCode()
}
