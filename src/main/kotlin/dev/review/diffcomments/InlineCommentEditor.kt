package dev.review.diffcomments

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.application.WriteIntentReadAction
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.impl.EditorEmbeddedComponentManager
import com.intellij.openapi.fileTypes.FileTypes
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.ui.EditorTextField
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.event.KeyEvent
import javax.swing.JPanel
import javax.swing.KeyStroke

/**
 * A text box embedded in the diff editor under the commented lines.
 * Enter submits, Shift+Enter adds a new line, Esc cancels. Empty text on Enter also cancels.
 */
class InlineCommentEditor private constructor(
    private val project: Project,
    private val editor: EditorEx,
    private val target: ReviewTarget,
    /** 0-based, inclusive. */
    val startIdx: Int,
    val endIdx: Int,
) : Disposable {
    val textField = EditorTextField("", project, FileTypes.PLAIN_TEXT).apply {
        setOneLineMode(false)
        setPlaceholder("Comment for Claude…")
        setShowPlaceholderWhenFocused(true)
        addSettingsProvider {
            it.settings.isUseSoftWraps = true
            it.settings.isLineNumbersShown = false
            it.settings.additionalLinesCount = 0
            it.setVerticalScrollbarVisible(false)
            it.setBorder(JBUI.Borders.empty(4))
        }
    }
    private var inlay: Inlay<*>? = null

    private val panel = JPanel(BorderLayout(0, JBUI.scale(4))).apply {
        isOpaque = true
        background = UIUtil.getPanelBackground()
        border = JBUI.Borders.compound(
            JBUI.Borders.customLine(JBColor.namedColor("Component.focusedBorderColor", JBColor.BLUE), 1),
            JBUI.Borders.empty(6, 8),
        )
        add(JBLabel("${lineLabel(startIdx, endIdx)} · ${target.side} side").apply {
            foreground = UIUtil.getContextHelpForeground()
        }, BorderLayout.NORTH)
        add(textField, BorderLayout.CENTER)
        add(JBLabel("Enter to submit · Shift+Enter for a new line · Esc to cancel").apply {
            foreground = UIUtil.getContextHelpForeground()
            font = JBUI.Fonts.smallFont()
        }, BorderLayout.SOUTH)
    }

    private fun show(parent: Disposable) {
        Disposer.register(parent, this)
        // Actions registered on the component win over keymap actions (EditorEnter, EditorEscape) while it has focus.
        local(KeyEvent.VK_ENTER, 0) { submit() }
        local(KeyEvent.VK_ESCAPE, 0) { cancel() }
        local(KeyEvent.VK_ENTER, KeyEvent.SHIFT_DOWN_MASK) { newLine() }

        val width = (editor.scrollingModel.visibleArea.width - JBUI.scale(60)).coerceIn(JBUI.scale(360), JBUI.scale(900))
        // The text box grows with the comment so every line stays visible; the inlay grows with it.
        autoGrow = AutoGrow(textField, width - JBUI.scale(18), MIN_LINES, MAX_LINES, 8) { relayout(width) }.install(this)
        relayout(width)

        val offset = editor.document.getLineEndOffset(endIdx)
        inlay = EditorEmbeddedComponentManager.getInstance().addComponent(
            editor,
            panel,
            EditorEmbeddedComponentManager.Properties(
                EditorEmbeddedComponentManager.ResizePolicy.none(), null, true, false, 0, offset,
            ),
        )
        IdeFocusManager.getInstance(project).requestFocus(textField, true)
    }

    private var autoGrow: AutoGrow? = null

    /** Lines the comment text takes on screen (for tests). */
    internal fun visibleLines(): Int = autoGrow?.visualLines() ?: 1

    private fun relayout(width: Int) {
        panel.preferredSize = null
        panel.preferredSize = Dimension(width, panel.preferredSize.height)
        panel.revalidate()
        inlay?.update()
    }

    fun submit() = WriteIntentReadAction.run { submitLocked() }

    private fun submitLocked() {
        val body = textField.text.trim()
        if (body.isNotEmpty()) {
            val doc = editor.document
            fun text(from: Int, to: Int): String? = if (from > to || from < 0 || to >= doc.lineCount) null else
                doc.getText(com.intellij.openapi.util.TextRange(doc.getLineStartOffset(from), doc.getLineEndOffset(to)))
            val code = text(startIdx, endIdx)?.lines()?.take(MAX_CODE_LINES)?.joinToString("\n")
            val before = text((startIdx - CONTEXT_LINES).coerceAtLeast(0), startIdx - 1)
            val after = text(endIdx + 1, (endIdx + CONTEXT_LINES).coerceAtMost(doc.lineCount - 1))
            service<ReviewCommentStore>().add(target, startIdx + 1, endIdx + 1, body, code, before, after)
        }
        Disposer.dispose(this)
        IdeFocusManager.getInstance(project).requestFocus(editor.contentComponent, true)
    }

    fun cancel() {
        Disposer.dispose(this)
        IdeFocusManager.getInstance(project).requestFocus(editor.contentComponent, true)
    }

    private fun newLine() {
        val ed = textField.editor ?: return
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
            val caret = ed.caretModel.offset
            ed.document.insertString(caret, "\n")
            ed.caretModel.moveToOffset(caret + 1)
        }
    }

    private fun local(keyCode: Int, modifiers: Int, run: () -> Unit) {
        object : DumbAwareAction() {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun actionPerformed(e: AnActionEvent) = run()
        }.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke(keyCode, modifiers)), textField, this)
    }

    override fun dispose() {
        inlay?.let { Disposer.dispose(it) }
        inlay = null
        if (editor.getUserData(ACTIVE) === this) editor.putUserData(ACTIVE, null)
    }

    companion object {
        private const val MAX_CODE_LINES = 30
        private const val MIN_LINES = 3
        private const val MAX_LINES = 25
        private const val CONTEXT_LINES = 3
        private val ACTIVE = Key.create<InlineCommentEditor>("dev.review.diffcomments.inlineEditor")

        /** The open comment box in [editor], if any. */
        fun active(editor: EditorEx): InlineCommentEditor? = editor.getUserData(ACTIVE)

        /** Opens a comment box under [endIdx], replacing any box already open in this editor. */
        fun open(
            project: Project, editor: EditorEx, target: ReviewTarget, startIdx: Int, endIdx: Int, parent: Disposable,
        ): InlineCommentEditor {
            active(editor)?.let { Disposer.dispose(it) }
            val box = InlineCommentEditor(project, editor, target, startIdx, endIdx)
            editor.putUserData(ACTIVE, box)
            box.show(parent)
            return box
        }

        fun lineLabel(startIdx: Int, endIdx: Int) =
            if (startIdx == endIdx) "Line ${startIdx + 1}" else "Lines ${startIdx + 1}–${endIdx + 1}"
    }
}
