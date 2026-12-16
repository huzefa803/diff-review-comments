package dev.review.diffcomments

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Component
import java.awt.GridLayout
import javax.swing.JPanel
import javax.swing.ListCellRenderer
import javax.swing.SwingConstants
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBList
import com.intellij.ui.content.ContentFactory
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Path
import javax.swing.DefaultListModel
import javax.swing.JList
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities

class ReviewCommentsToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = ReviewCommentsPanel(project, toolWindow.disposable)
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(panel, null, false))
        toolWindow.setTitleActions(listOf(panel.showAllAction))
        toolWindow.setAdditionalGearActions(DefaultActionGroup(panel.cleanupAction))
        panel.onCountChanged = { open -> toolWindow.stripeTitle = if (open > 0) "Review Comments ($open)" else "Review Comments" }
        panel.reload()
    }
}

/** Lists the review comments of the worktree open in this project window. Clicking one opens the file at it. */
class ReviewCommentsPanel(private val project: Project, parent: Disposable) : SimpleToolWindowPanel(true, true) {
    private val store = service<ReviewCommentStore>()
    private val model = DefaultListModel<ReviewComment>()
    val list = JBList(model)
    var showResolved = false
        set(value) { field = value; reload() }
    var onCountChanged: (Int) -> Unit = {}

    /** The worktree this window shows: the git worktree of the project folder, or the folder itself. */
    val worktree: Worktree? = project.basePath?.let { Worktrees.forFile(Path.of(it), it) }

    val showAllAction: AnAction = object : ToggleAction("Show Resolved and Dismissed", null, AllIcons.Actions.Show), DumbAware {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun isSelected(e: AnActionEvent) = showResolved
        override fun setSelected(e: AnActionEvent, state: Boolean) { showResolved = state }
    }

    val cleanupAction: AnAction = DumbAwareAction.create("Remove Comments for Deleted Worktrees") {
        val removed = store.removeMissingWorktrees()
        Messages.showInfoMessage(project, "Removed $removed comment(s).", "Review Comments")
    }

    init {
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.cellRenderer = Renderer()
        list.emptyText.text = "No review comments"
        list.emptyText.appendSecondaryText("Hover a line in a diff and click +", SimpleTextAttributes.GRAYED_ATTRIBUTES, null)
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (SwingUtilities.isLeftMouseButton(e)) {
                    val idx = list.locationToIndex(e.point)
                    if (idx >= 0 && list.getCellBounds(idx, idx)?.contains(e.point) == true) navigate(model[idx])
                }
            }
        })
        list.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) list.selectedValue?.let(::navigate)
            }
        })
        PopupHandler.installPopupMenu(list, contextActions(), "ReviewCommentsPopup")
        setContent(ScrollPaneFactory.createScrollPane(list, true))
        store.addListener(parent) { reload() }
    }

    fun reload() {
        val root = worktree?.root
        val all = if (root == null) emptyList() else store.forWorktree(root)
        val shown = all.filter { showResolved || it.status == STATUS_OPEN }
            .sortedWith(compareBy<ReviewComment>({ it.status != STATUS_OPEN }, { it.file }, { it.startLine }))
        val selectedId = list.selectedValue?.id
        model.clear()
        shown.forEach(model::addElement)
        shown.indexOfFirst { it.id == selectedId }.takeIf { it >= 0 }?.let { list.selectedIndex = it }
        list.emptyText.text = when {
            root == null -> "No project folder"
            all.isNotEmpty() -> "No open review comments"
            else -> "No review comments in ${worktree.name}"
        }
        onCountChanged(all.count { it.status == STATUS_OPEN })
    }

    /** Opens the comment's file at the commented code (searched for, since lines drift), or at its line. */
    fun navigate(comment: ReviewComment) {
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(comment.worktree, comment.file))
        if (vf == null) {
            Messages.showWarningDialog(project, "${comment.file} no longer exists in ${comment.worktree}.", "Review Comments")
            return
        }
        // Called from plain Swing listeners, which hold no model lock in 2026.x: take it explicitly.
        WriteIntentReadAction.run {
            val text = FileDocumentManager.getInstance().getDocument(vf)?.text.orEmpty()
            OpenFileDescriptor(project, vf, CommentLocator.line(text, comment), 0).navigate(true)
        }
    }

    private fun contextActions(): DefaultActionGroup {
        fun act(text: String, enabled: (ReviewComment) -> Boolean, run: (ReviewComment) -> Unit) = object : DumbAwareAction(text) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabledAndVisible = list.selectedValue?.let(enabled) == true
            }
            override fun actionPerformed(e: AnActionEvent) {
                list.selectedValue?.let(run)
            }
        }
        return DefaultActionGroup(
            act("Go to Code", { true }, ::navigate),
            act("Resolve", { it.status != STATUS_RESOLVED }) { store.setStatus(it.id, STATUS_RESOLVED) },
            act("Reopen", { it.status != STATUS_OPEN }) { store.setStatus(it.id, STATUS_OPEN) },
            act("Dismiss", { it.status != STATUS_DISMISSED }) { store.setStatus(it.id, STATUS_DISMISSED) },
            act("Reply…", { true }) { c ->
                Messages.showMultilineInputDialog(project, "Reply (reopens the comment):", "Reply to ${c.id}", "", null, null)
                    ?.takeIf { it.isNotBlank() }?.let { store.reply(c.id, it.trim()) }
            },
            act("Delete", { true }) { store.delete(it.id) },
        )
    }

    /** Two lines per comment: the comment text, then `file:line` (and replies) underneath. */
    internal class Renderer : ListCellRenderer<ReviewComment> {
        val bodyLine = SimpleColoredComponent()
        val locationLine = SimpleColoredComponent()
        private val icon = JBLabel()
        private val panel = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            border = JBUI.Borders.empty(5, 6)
            add(icon.apply { verticalAlignment = SwingConstants.TOP }, BorderLayout.WEST)
            add(JPanel(GridLayout(2, 1, 0, JBUI.scale(1))).apply {
                isOpaque = false
                add(bodyLine.apply { isOpaque = false; ipad = JBUI.emptyInsets() })
                add(locationLine.apply { isOpaque = false; ipad = JBUI.emptyInsets() })
            }, BorderLayout.CENTER)
        }

        override fun getListCellRendererComponent(
            list: JList<out ReviewComment>, value: ReviewComment, index: Int, selected: Boolean, hasFocus: Boolean,
        ): Component {
            val focused = list.hasFocus()
            panel.background = UIUtil.getListBackground(selected, focused)
            bodyLine.foreground = UIUtil.getListForeground(selected, focused)
            locationLine.foreground = UIUtil.getListForeground(selected, focused)
            icon.icon = when (value.status) {
                STATUS_RESOLVED -> AllIcons.Actions.Checked
                STATUS_DISMISSED -> AllIcons.Actions.Cancel
                else -> AllIcons.General.Balloon
            }
            val muted = value.status != STATUS_OPEN
            val secondary = if (selected && focused) SimpleTextAttributes.REGULAR_ATTRIBUTES else SimpleTextAttributes.GRAYED_ATTRIBUTES

            bodyLine.clear()
            bodyLine.append(
                value.body.lineSequence().first().take(200).ifEmpty { "(empty)" },
                if (muted) secondary else SimpleTextAttributes.REGULAR_ATTRIBUTES,
            )
            if (value.body.lines().size > 1) bodyLine.append(" …", secondary)

            val lines = if (value.startLine == value.endLine) "${value.startLine}" else "${value.startLine}-${value.endLine}"
            locationLine.clear()
            locationLine.append("${value.file}:$lines", secondary)
            if (value.side == SIDE_OLD) locationLine.append("  (old side)", secondary)
            if (value.safeReplies.isNotEmpty()) {
                locationLine.append("  ·  ${value.safeReplies.size} repl${if (value.safeReplies.size == 1) "y" else "ies"}, last from ${value.safeReplies.last().author}", secondary)
            }
            panel.toolTipText = value.body
            return panel
        }
    }
}
