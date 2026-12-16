package dev.review.diffcomments

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.util.Disposer
import com.intellij.ui.EditorTextField
import com.intellij.util.ui.JBUI
import java.awt.Dimension

/**
 * Makes a multi-line [EditorTextField] as tall as its text (wrapped lines included), between [minLines] and
 * [maxLines]; past [maxLines] it scrolls. [onResize] runs after the height changes so the parent can re-lay out.
 */
internal class AutoGrow(
    private val field: EditorTextField,
    private val width: Int,
    private val minLines: Int,
    private val maxLines: Int,
    /** Vertical padding inside the field (its border plus the inner editor's border), unscaled. */
    private val padding: Int,
    private val onResize: () -> Unit,
) {
    private var queued = false
    private var lastLines = -1
    private var disposed = false

    fun install(parent: Disposable): AutoGrow {
        field.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) = schedule()
        })
        // The inner editor is created when the field is shown; wrapping depends on its width, so measure again then.
        field.addSettingsProvider { schedule() }
        Disposer.register(parent) { disposed = true }
        apply(visualLines())
        return this
    }

    private fun schedule() {
        if (queued || disposed) return
        queued = true
        // Soft wraps are recomputed after the change, so measure on the next EDT turn.
        ApplicationManager.getApplication().invokeLater {
            queued = false
            if (!disposed) apply(visualLines())
        }
    }

    /** Lines the text takes on screen now, counting soft-wrapped lines when the editor exists. */
    internal fun visualLines(): Int {
        val ed = field.editor as? EditorEx
        val doc = field.document
        if (ed == null || ed.isDisposed) return doc.lineCount.coerceAtLeast(1)
        return ed.offsetToVisualPosition(doc.textLength).line + 1
    }

    private fun apply(lines: Int) {
        val shown = lines.coerceIn(minLines, maxLines)
        if (shown == lastLines) return
        lastLines = shown
        val lineHeight = (field.editor?.lineHeight ?: field.getFontMetrics(field.font).height).coerceAtLeast(1)
        field.preferredSize = Dimension(width, shown * lineHeight + JBUI.scale(padding))
        (field.editor as? EditorEx)?.setVerticalScrollbarVisible(lines > maxLines)
        field.revalidate()
        onResize()
    }
}
