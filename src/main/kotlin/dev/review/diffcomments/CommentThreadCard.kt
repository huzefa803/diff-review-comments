package dev.review.diffcomments

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.ShortcutSet
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.impl.EditorEmbeddedComponentManager
import com.intellij.openapi.fileTypes.FileTypes
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.ui.EditorTextField
import com.intellij.ui.JBColor
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.text.DateFormatUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.KeyEvent
import java.time.Instant
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.JTextPane
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants
import java.awt.Cursor
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent

/**
 * A GitHub-style review thread embedded in the editor under the commented lines: header with status and actions,
 * the messages (selectable, copyable), and a reply field (Enter sends, Shift+Enter adds a line, Esc leaves it).
 * Resolved and dismissed threads start collapsed.
 */
class CommentThreadCard(
    private val project: Project,
    private val editor: EditorEx,
    val comment: ReviewComment,
    /** 0-based line the card sits under. */
    val line: Int,
    /** Whether the whole thread and reply box are shown. Toggling asks the presenter to rebuild the card. */
    val expanded: Boolean,
    draft: String,
    /** Whether all messages are shown; otherwise the comment and its last [VISIBLE_REPLIES] replies, with a link for the rest. */
    val fullHistory: Boolean = false,
    private val onFullHistoryChanged: (Boolean) -> Unit = {},
    private val onExpandedChanged: (Boolean) -> Unit,
) : Disposable {
    private val store = service<ReviewCommentStore>()
    private var inlay: Inlay<*>? = null

    /** Message bodies, in order: the comment, then each reply shown. Read-only and selectable. */
    val messageAreas = mutableListOf<JTextPane>()

    /** File mentions (`path:line`) found in each message area, which are drawn as links. */
    private val mentions = mutableMapOf<JTextPane, List<FileMentions.Mention>>()

    /** The file links in message [index] of [messageAreas]. */
    fun links(index: Int): List<FileMentions.Mention> = mentions[messageAreas[index]].orEmpty()

    /** The file link at character [offset] of [area], if any. */
    fun linkAt(area: JTextPane, offset: Int): FileMentions.Mention? =
        mentions[area]?.firstOrNull { offset >= it.start && offset < it.end }

    /** Opens a file link in this window, at its line. */
    fun openLink(mention: FileMentions.Mention) = FileMentions.open(project, mention)

    val replyField = EditorTextField(draft, project, FileTypes.PLAIN_TEXT).apply {
        setOneLineMode(false)
        setPlaceholder("Reply…")
        setShowPlaceholderWhenFocused(true)
        addSettingsProvider {
            it.settings.isUseSoftWraps = true
            it.settings.isLineNumbersShown = false
            it.settings.additionalLinesCount = 0
            it.setVerticalScrollbarVisible(false)
            it.setBorder(JBUI.Borders.empty(3, 4))
        }
    }

    private val cardWidth = (editor.scrollingModel.visibleArea.width - JBUI.scale(60)).coerceIn(JBUI.scale(380), JBUI.scale(820))
    private val textWidth = cardWidth - JBUI.scale(2 * PAD + 2)

    private var cardPanel: JPanel? = null
    private var wrapper: JPanel? = null

    /** The "Show / Hide earlier messages" link, if the thread is long enough to have one. */
    var historyToggle: javax.swing.AbstractButton? = null
        private set

    val component: JComponent = build()

    fun show(parent: Disposable) {
        Disposer.register(parent, this)
        inlay = EditorEmbeddedComponentManager.getInstance().addComponent(
            editor,
            component,
            EditorEmbeddedComponentManager.Properties(
                EditorEmbeddedComponentManager.ResizePolicy.none(), null, true, false, 0,
                editor.document.getLineEndOffset(line.coerceIn(0, (editor.document.lineCount - 1).coerceAtLeast(0))),
            ),
        )
    }

    /** The line the card is attached to now (it moves with edits), or null if it isn't shown. */
    fun currentLine(): Int? = inlay?.takeIf { it.isValid }?.let { editor.document.getLineNumber(it.offset) }

    fun hasReplyFocus(): Boolean = replyField.editor?.contentComponent?.hasFocus() == true

    fun focusReply() = IdeFocusManager.getInstance(project).requestFocus(replyField, true)

    /** Sends the reply field's text as the user's reply (which reopens the thread). Empty text does nothing. */
    fun submitReply() = WriteIntentReadAction.run {
        val text = replyField.text.trim()
        if (text.isEmpty()) return@run
        replyField.text = ""
        store.reply(comment.id, text)
    }

    private fun setExpanded(value: Boolean) = onExpandedChanged(value)

    /** Replies hidden behind the "Show earlier replies" link (the original comment is always shown). */
    val hiddenCount: Int
        get() = if (fullHistory) 0 else (comment.safeReplies.size - VISIBLE_REPLIES).coerceAtLeast(0)



    private fun build(): JComponent {
        val open = comment.status == STATUS_OPEN
        val body = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
        }
        body.add(header())
        if (!open && !expanded) {
            body.add(gap(4))
            body.add(message(comment.body.lineSequence().first(), muted = true))
        } else {
            body.add(gap(6))
            // The original comment always shows; of the replies, only the last few unless expanded.
            val replies = comment.safeReplies
            val shownReplies = if (fullHistory) replies else replies.takeLast(VISIBLE_REPLIES)
            body.add(messageBlock("You", comment.createdAt, comment.body, AllIcons.General.User))
            val older = replies.size - VISIBLE_REPLIES
            if (older > 0) {
                body.add(gap(8))
                val label = "${if (fullHistory) "Hide" else "Show"} $older earlier ${if (older == 1) "reply" else "replies"}"
                body.add(row(link(label) { onFullHistoryChanged(!fullHistory) }.apply {
                    setIcon(if (fullHistory) AllIcons.General.ArrowUp else AllIcons.General.ArrowDown, false)
                    historyToggle = this
                }, null))
            }
            for (r in shownReplies) {
                body.add(gap(8))
                body.add(separator())
                body.add(gap(8))
                val who = if (r.author == "claude") "Claude" else "You"
                body.add(messageBlock(who, r.createdAt, r.body, if (r.author == "claude") AllIcons.Actions.Lightning else AllIcons.General.User))
            }
            body.add(gap(10))
            body.add(replyBox())
        }

        val card = JPanel(BorderLayout()).apply {
            isOpaque = true
            background = CARD_BG
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(statusColor(comment.status), 1, 3, 1, 1),
                JBUI.Borders.empty(8, PAD - 2, 8, PAD),
            )
            add(body, BorderLayout.CENTER)
        }
        cardPanel = card
        // A little space above/below so the card doesn't touch the code lines.
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(4, 0, 6, 0)
            add(card, BorderLayout.CENTER)
        }.also { wrapper = it; sizeToContent() }
    }

    /** Fixes the width and takes the height the content needs now (e.g. after the reply box grew). */
    private fun sizeToContent() {
        val card = cardPanel ?: return
        val outer = wrapper ?: return
        card.preferredSize = null
        card.preferredSize = Dimension(cardWidth, card.preferredSize.height)
        outer.preferredSize = Dimension(cardWidth, card.preferredSize.height + JBUI.scale(10))
        outer.revalidate()
        inlay?.update()
    }

    private fun header(): JComponent {
        val left = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(JBLabel(statusText(comment.status)).apply {
                foreground = statusColor(comment.status)
                font = JBUI.Fonts.label().asBold()
                icon = statusIcon(comment.status)
            })
            val lines = if (comment.startLine == comment.endLine) "Line ${comment.startLine}" else "Lines ${comment.startLine}–${comment.endLine}"
            add(JBLabel("$lines${if (comment.side == SIDE_OLD) " (old side)" else ""}").apply { foreground = UIUtil.getContextHelpForeground() })
        }
        val right = JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(10), 0)).apply {
            isOpaque = false
            if (comment.status != STATUS_OPEN) {
                add(link(if (expanded) "Hide" else "Show") { setExpanded(!expanded) })
                add(link("Reopen") { store.setStatus(comment.id, STATUS_OPEN) })
            } else {
                add(link("Resolve") { store.setStatus(comment.id, STATUS_RESOLVED) })
                add(link("Dismiss") { store.setStatus(comment.id, STATUS_DISMISSED) })
            }
            add(link("Delete") {
                if (Messages.showYesNoDialog(project, "Delete this comment thread?", "Review Comments", null) == Messages.YES) {
                    store.delete(comment.id)
                }
            })
        }
        return row(left, right)
    }

    private fun messageBlock(author: String, createdAt: String, text: String, icon: javax.swing.Icon): JComponent {
        val panel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            alignmentX = JComponent.LEFT_ALIGNMENT
        }
        panel.add(row(JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(5), 0)).apply {
            isOpaque = false
            add(JBLabel(author, icon, JBLabel.LEFT).apply { font = JBUI.Fonts.label().asBold() })
            add(JBLabel(prettyTime(createdAt)).apply { foreground = UIUtil.getContextHelpForeground() })
        }, null))
        panel.add(gap(3))
        panel.add(message(text, muted = false))
        return panel
    }

    /**
     * Read-only, wrapped, selectable text. Copy and Select All act on it, not on the editor underneath.
     * File mentions inside the comment's worktree (`src/Foo.kt:42`) are links that open the file at that line.
     */
    private fun message(text: String, muted: Boolean): JComponent {
        val area = object : JTextPane() {
            // Wrap to the card's width instead of growing sideways.
            override fun getScrollableTracksViewportWidth() = true
        }.apply {
            isEditable = false
            isOpaque = false
            border = JBUI.Borders.empty()
            margin = JBUI.emptyInsets()
            font = JBUI.Fonts.label()
            foreground = if (muted) UIUtil.getContextHelpForeground() else UIUtil.getLabelForeground()
            this.text = text
            alignmentX = JComponent.LEFT_ALIGNMENT
        }
        val found = FileMentions.find(text, comment.worktree, comment.file, project)
        if (found.isNotEmpty()) {
            val linkStyle = SimpleAttributeSet().apply {
                StyleConstants.setForeground(this, JBUI.CurrentTheme.Link.Foreground.ENABLED)
                StyleConstants.setUnderline(this, true)
            }
            found.forEach { area.styledDocument.setCharacterAttributes(it.start, it.end - it.start, linkStyle, false) }
            mentions[area] = found
            val mouse = object : MouseAdapter() {
                private fun linkUnder(e: MouseEvent) = linkAt(area, area.viewToModel2D(e.point))

                override fun mouseMoved(e: MouseEvent) {
                    val link = linkUnder(e)
                    area.cursor = Cursor.getPredefinedCursor(if (link != null) Cursor.HAND_CURSOR else Cursor.TEXT_CURSOR)
                    area.toolTipText = link?.let { "Open ${Worktrees.relative(Worktree(comment.worktree, null, null), it.file)}" +
                        (it.line?.let { l -> ":$l" } ?: "") }
                }

                override fun mouseClicked(e: MouseEvent) {
                    // A click opens the link; dragging to select text doesn't.
                    if (e.button != MouseEvent.BUTTON1 || area.selectionStart != area.selectionEnd) return
                    linkUnder(e)?.let(::openLink)
                }
            }
            area.addMouseListener(mouse)
            area.addMouseMotionListener(mouse)
        }
        // Wrapped text needs a width to report its height.
        area.setSize(textWidth, Short.MAX_VALUE.toInt())
        area.preferredSize = Dimension(textWidth, area.preferredSize.height)
        local(area, keymap(IdeActions.ACTION_COPY)) {
            area.selectedText?.takeIf { it.isNotEmpty() }?.let { CopyPasteManager.getInstance().setContents(StringSelection(it)) }
        }
        local(area, keymap(IdeActions.ACTION_SELECT_ALL)) { area.selectAll() }
        messageAreas += area
        return area
    }

    private fun replyBox(): JComponent {
        local(replyField, CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0))) { submitReply() }
        local(replyField, CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, KeyEvent.SHIFT_DOWN_MASK))) { newLine() }
        local(replyField, CustomShortcutSet(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0))) {
            IdeFocusManager.getInstance(project).requestFocus(editor.contentComponent, true)
        }
        return JPanel(BorderLayout(0, JBUI.scale(3))).apply {
            isOpaque = false
            alignmentX = JComponent.LEFT_ALIGNMENT
            add(replyField.apply {
                border = JBUI.Borders.customLine(JBColor.border(), 1)
            }, BorderLayout.CENTER)
            // The reply box grows with the text so a multi-line reply is fully visible.
            AutoGrow(replyField, textWidth, 1, 25, 8) { sizeToContent() }.install(this@CommentThreadCard)
            add(JBLabel("Enter to send · Shift+Enter for a new line").apply {
                foreground = UIUtil.getContextHelpForeground()
                font = JBUI.Fonts.smallFont()
            }, BorderLayout.SOUTH)
        }
    }

    private fun newLine() {
        val ed = replyField.editor ?: return
        WriteCommandAction.runWriteCommandAction(project) {
            val caret = ed.caretModel.offset
            ed.document.insertString(caret, "\n")
            ed.caretModel.moveToOffset(caret + 1)
        }
    }

    private fun local(component: JComponent, shortcuts: ShortcutSet, run: () -> Unit) {
        object : DumbAwareAction() {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun actionPerformed(e: AnActionEvent) = run()
        }.registerCustomShortcutSet(shortcuts, component, this)
    }

    private fun keymap(actionId: String): ShortcutSet = ActionManager.getInstance().getAction(actionId).shortcutSet

    private fun link(text: String, run: () -> Unit) = ActionLink(text) { WriteIntentReadAction.run { run() } }

    private fun row(left: JComponent, right: JComponent?) = JPanel(BorderLayout()).apply {
        isOpaque = false
        alignmentX = JComponent.LEFT_ALIGNMENT
        add(left, BorderLayout.WEST)
        right?.let { add(it, BorderLayout.EAST) }
        maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    private fun separator() = JPanel().apply {
        background = JBColor.border()
        alignmentX = JComponent.LEFT_ALIGNMENT
        preferredSize = Dimension(textWidth, 1)
        maximumSize = Dimension(Int.MAX_VALUE, 1)
    }

    private fun gap(px: Int): JComponent = (javax.swing.Box.createVerticalStrut(JBUI.scale(px)) as JComponent)
        .apply { alignmentX = JComponent.LEFT_ALIGNMENT }

    override fun dispose() {
        inlay?.let { Disposer.dispose(it) }
        inlay = null
    }

    companion object {
        private const val PAD = 12
        /** Latest replies shown under the original comment; older ones fold behind a link. */
        const val VISIBLE_REPLIES = 2
        private val CARD_BG = JBColor(Color(0xF6F8FA), Color(0x2B2D30))

        fun statusColor(status: String): Color = when (status) {
            STATUS_RESOLVED -> JBColor(Color(0x1A7F37), Color(0x57AB5A))
            STATUS_DISMISSED -> JBColor.GRAY
            else -> JBColor(Color(0xBF8700), Color(0xD4A72C))
        }

        fun statusIcon(status: String) = when (status) {
            STATUS_RESOLVED -> AllIcons.Actions.Checked
            STATUS_DISMISSED -> AllIcons.Actions.Cancel
            else -> AllIcons.General.Balloon
        }

        fun statusText(status: String) = when (status) {
            STATUS_RESOLVED -> "Resolved"
            STATUS_DISMISSED -> "Dismissed"
            else -> "Open"
        }

        fun prettyTime(iso: String): String =
            runCatching { DateFormatUtil.formatPrettyDateTime(Instant.parse(iso).toEpochMilli()) }.getOrDefault("")
    }
}
