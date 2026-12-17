package dev.review.diffcomments

import com.google.gson.JsonParser
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffContext
import com.intellij.diff.DiffExtension
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.diff.tools.fragmented.UnifiedDiffViewer
import com.intellij.diff.tools.simple.SimpleDiffViewer
import com.intellij.mcpserver.McpExpectedError
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.IndexingTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.PsiTestUtil
import com.intellij.testFramework.TestActionEvent
import dev.review.diffcomments.mcp.ReviewTools
import java.nio.file.Files
import java.nio.file.Path

/**
 * End to end inside a headless IDE: diff viewer hook → gutter "+" / action → inline box → store in the IDE config
 * folder → MCP tool logic (scoped by worktree) → redraw → tool window list and navigation.
 */
class ReviewFlowTest : HeavyPlatformTestCase() {
    private lateinit var base: Path
    private lateinit var source: Path
    private val store get() = service<ReviewCommentStore>()

    override fun setUp() {
        super.setUp()
        store.replaceAllForTests(emptyList())
        base = Worktrees.norm(Path.of(project.basePath!!))
        source = base.resolve("src/Foo.kt")
        Files.createDirectories(source.parent)
        Files.writeString(source, "line1\nline2\nline3\nline4\n")
    }

    override fun tearDown() {
        try {
            store.replaceAllForTests(emptyList())
        } finally {
            super.tearDown()
        }
    }

    fun testFullFlow() {
        withViewer(source, "line1\nold2\nline3\n") { viewer ->
            val oldEditor = viewer.editor1
            val newEditor = viewer.editor2
            // Not in git: the project folder stands in for the worktree.
            val wt = Worktree(base.toString(), null, null)
            assertEquals(ReviewTarget(wt, "src/Foo.kt", SIDE_NEW), newEditor.getUserData(REVIEW_TARGET))
            assertEquals(ReviewTarget(wt, "src/Foo.kt", SIDE_OLD), oldEditor.getUserData(REVIEW_TARGET))

            // The action is registered, shown in a diff editor and hidden elsewhere.
            val action = ActionManager.getInstance().getAction("DiffReview.AddComment")!!
            assertFalse(update(action, null))
            assertTrue(update(action, newEditor))

            // Select lines 2-3; the selection ends at column 0 of line 4, which must not count.
            val doc = newEditor.document
            newEditor.selectionModel.setSelection(doc.getLineStartOffset(1), doc.getLineStartOffset(3))
            action.actionPerformed(TestActionEvent.createTestEvent(action, dataContext(newEditor)))

            // The action opens an inline box under line 3, with Enter / Shift+Enter / Esc bound on the box.
            val box = InlineCommentEditor.active(newEditor)!!
            assertEquals(1 to 2, box.startIdx to box.endIdx)
            assertEquals(1, blockInlays(newEditor))
            val keys = ActionUtil.getActions(box.textField).flatMap { it.shortcutSet.shortcuts.toList() }.map { it.toString() }
            assertTrue(keys.toString(), keys.any { it.contains("ENTER") && !it.contains("shift") })
            assertTrue(keys.toString(), keys.any { it.contains("ESCAPE") })
            assertTrue(keys.toString(), keys.any { it.contains("shift") && it.contains("ENTER") })
            box.textField.text = "  Handle null here \n"
            box.submit()
            assertNull(InlineCommentEditor.active(newEditor))

            // Stored in the IDE config folder, not in the project.
            assertFalse(Files.exists(base.resolve(".review")))
            val file = PathManager.getConfigDir().resolve("review-comments/comments.json")
            assertEquals(file, store.filePath)
            val saved = JsonParser.parseString(Files.readString(file)).asJsonObject["comments"].asJsonArray.single().asJsonObject
            assertEquals(base.toString(), saved["worktree"].asString)
            assertEquals("src/Foo.kt", saved["file"].asString)
            assertEquals(2, saved["startLine"].asInt)
            assertEquals(3, saved["endLine"].asInt)
            assertEquals("new", saved["side"].asString)
            assertEquals("Handle null here", saved["body"].asString)
            assertEquals("line2\nline3", saved["code"].asString)
            val id = saved["id"].asString

            // Drawn on the new side only.
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals(1, blockInlays(newEditor))
            assertEquals(0, blockInlays(oldEditor))
            assertTrue(newEditor.markupModel.allHighlighters.any { it.gutterIconRenderer != null })

            // MCP tool logic, scoped by worktree; any path inside the worktree resolves to its root.
            val tools = ReviewTools(store)
            val root = tools.worktreeRoot(base.resolve("src").toString())
            assertEquals(base.toString(), root)
            assertTrue(tools.list(root, "open", null).contains("\"count\": 1"))
            assertTrue(tools.list(root, "open", "./src/Foo.kt").contains("\"count\": 1"))
            assertTrue(tools.list(root, "open", "src/Other.kt").contains("\"count\": 0"))
            assertTrue(tools.list("/somewhere/else", "all", null).contains("\"count\": 0"))
            assertThrows(McpExpectedError::class.java) { tools.reply(id, "x", STATUS_RESOLVED, "/somewhere/else") }
            assertEquals("$id: resolved", tools.reply(id, "Added a null check", STATUS_RESOLVED, root))
            assertTrue(tools.list(root, "open", null).contains("\"count\": 0"))
            assertTrue(tools.list(root, "all", null).contains("Added a null check"))
            assertThrows(McpExpectedError::class.java) { tools.reply("nope", "x", STATUS_RESOLVED, null) }
            assertThrows(McpExpectedError::class.java) { tools.reply(id, "  ", STATUS_RESOLVED, null) }
            assertThrows(McpExpectedError::class.java) { tools.list(root, "bogus", null) }
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals(STATUS_RESOLVED, store.comments.single().status)
            assertEquals(1, blockInlays(newEditor))

            // Deleting removes the drawing.
            store.delete(id)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals(0, blockInlays(newEditor))
        }
    }

    /** A file in a linked git worktree belongs to that worktree, even when the diff is shown from the main repo window. */
    fun testLinkedWorktree() {
        // Fake main repo = project dir, with a linked worktree in .claude/worktrees/wt (the layout `git worktree add` makes).
        val gitDir = base.resolve(".git")
        Files.createDirectories(gitDir.resolve("worktrees/wt"))
        Files.writeString(gitDir.resolve("HEAD"), "ref: refs/heads/main\n")
        Files.writeString(gitDir.resolve("worktrees/wt/HEAD"), "ref: refs/heads/feature/x\n")
        Files.writeString(gitDir.resolve("worktrees/wt/commondir"), "../..\n")
        val wtRoot = base.resolve(".claude/worktrees/wt")
        Files.createDirectories(wtRoot.resolve("runtime"))
        Files.writeString(wtRoot.resolve(".git"), "gitdir: ${gitDir.resolve("worktrees/wt")}\n")
        val wtFile = wtRoot.resolve("runtime/Dockerfile").also { Files.writeString(it, "FROM a\nRUN b\n") }

        assertEquals(Worktree(wtRoot.toString(), "feature/x", base.toString()), Worktrees.find(wtFile))
        assertEquals(Worktree(base.toString(), "main", base.toString()), Worktrees.find(source))
        assertEquals(wtRoot.toString(), ReviewTools(store).worktreeRoot(wtRoot.resolve("runtime").toString()))

        withViewer(wtFile, "FROM a\n") { viewer ->
            val target = viewer.editor2.getUserData(REVIEW_TARGET)!!
            assertEquals(wtRoot.toString(), target.worktree.root)
            assertEquals("runtime/Dockerfile", target.path)
            viewer.editor2.getUserData(EditorCommentPresenter.PRESENTER)!!.openCommentBox(1)
                .also { it.textField.text = "why?" }.submit()
        }
        val c = store.comments.single()
        assertEquals(wtRoot.toString(), c.worktree)
        assertEquals("feature/x", c.branch)
        assertEquals(base.toString(), c.repo)
        // The main repo's worktree doesn't see it.
        assertTrue(ReviewTools(store).list(base.toString(), "all", null).contains("\"count\": 0"))
        assertTrue(ReviewTools(store).list(wtRoot.toString(), "open", null).contains("\"count\": 1"))
    }

    /** Hover "+" icon in the gutter opens the box on that line; Esc / empty Enter add nothing. */
    fun testGutterIconAndCancel() {
        withViewer(source, "a\n") { viewer ->
            val editor = viewer.editor2
            val presenter = editor.getUserData(EditorCommentPresenter.PRESENTER)!!

            presenter.setHoverLine(2)
            val icon = presenter.hoverIcon()!!
            assertEquals(2, icon.line)
            assertTrue(editor.markupModel.allHighlighters.any { it.gutterIconRenderer === icon })
            presenter.setHoverLine(99) // past the end hides it
            assertNull(presenter.hoverIcon())

            presenter.setHoverLine(2)
            val clicked = presenter.hoverIcon()!!.clickAction
            clicked.actionPerformed(TestActionEvent.createTestEvent(clicked, dataContext(editor)))
            val box = InlineCommentEditor.active(editor)!!
            assertEquals(2 to 2, box.startIdx to box.endIdx)
            box.cancel()
            assertNull(InlineCommentEditor.active(editor))
            assertEquals(0, blockInlays(editor))

            presenter.openCommentBox(0).also { it.textField.text = "   " }.submit()
            assertEquals(0, store.comments.size)

            // Opening a second box replaces the first.
            val first = presenter.openCommentBox(0)
            val second = presenter.openCommentBox(1)
            assertSame(second, InlineCommentEditor.active(editor))
            assertNotSame(first, second)
            assertEquals(1, blockInlays(editor))
            second.cancel()
        }
    }

    /** The tool window lists this worktree's comments only, and clicking one opens the file at the code. */
    fun testToolWindowPanel() {
        val wt = Worktree(base.toString(), null, null)
        store.add(ReviewTarget(wt, "src/Foo.kt", SIDE_NEW), 2, 2, "first", "line2")
        val done = store.add(ReviewTarget(wt, "src/Foo.kt", SIDE_NEW), 1, 1, "second", "line1")
        store.setStatus(done.id, STATUS_RESOLVED)
        store.add(ReviewTarget(Worktree("/other/worktree", null, null), "a.kt", SIDE_NEW), 1, 1, "elsewhere", null)

        val panel = ReviewCommentsPanel(project, testRootDisposable)
        var openCount = -1
        panel.onCountChanged = { openCount = it }
        panel.reload()
        assertEquals(base.toString(), panel.worktree!!.root)
        assertEquals(listOf("first"), items(panel).map { it.body })
        assertEquals(1, openCount)

        panel.showResolved = true
        assertEquals(listOf("first", "second"), items(panel).map { it.body })

        // Changes from anywhere (here: an MCP reply) refresh the list.
        ReviewTools(store).reply(done.id, "ok", STATUS_OPEN, null)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(2, openCount)

        // The code moved down two lines since the comment was made: navigation follows the code.
        Files.writeString(source, "new0\nnew1\nline1\nline2\nline3\nline4\n")
        LocalFileSystem.getInstance().refreshNioFiles(listOf(source))
        panel.navigate(items(panel).first { it.body == "first" })
        val editor = FileEditorManager.getInstance(project).selectedTextEditor!!
        assertEquals(source.toString(), Worktrees.norm(Path.of(editor.virtualFile!!.path)).toString())
        assertEquals(3, editor.caretModel.logicalPosition.line)

        // An editor already open when the plugin is installed or updated without a restart: the startup
        // activity attaches to it, and running it again changes nothing.
        Disposer.dispose(editor.getUserData(EditorCommentPresenter.PRESENTER)!!)
        assertNull(editor.getUserData(EditorCommentPresenter.PRESENTER))
        fun attachOpen() = EditorFactory.getInstance().allEditors.filter { it.project === project }.forEach(FileEditorComments::attach)
        attachOpen()
        val attached = editor.getUserData(EditorCommentPresenter.PRESENTER)!!
        attachOpen()
        assertSame(attached, editor.getUserData(EditorCommentPresenter.PRESENTER))

        // The opened file shows its comments inline, at the moved code, and can take new comments too.
        val presenter = editor.getUserData(EditorCommentPresenter.PRESENTER)!!
        assertTrue(presenter.fileMode)
        assertEquals(2, presenter.drawnCount)
        val inlayLines = editor.inlayModel.getBlockElementsInRange(0, editor.document.textLength)
            .map { editor.document.getLineNumber(it.offset) }.sorted()
        assertEquals(listOf(2, 3), inlayLines) // "second" (code line1) is now line 3, "first" (line2) is line 4
        val action = ActionManager.getInstance().getAction("DiffReview.AddComment")!!
        assertTrue(update(action, editor as EditorEx))
        presenter.setHoverLine(0)
        assertNotNull(presenter.hoverIcon())
        presenter.setHoverLine(-1)

        // A new comment (here via MCP-side store change) appears in the open file without reopening it.
        store.add(ReviewTarget(wt, "src/Foo.kt", SIDE_OLD), 6, 6, "third", "line4")
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(3, presenter.drawnCount)

        // Commenting from the file editor stores a comment for this worktree and file.
        val box = presenter.openCommentBox(0)
        box.textField.text = "one\ntwo\nthree\nfour\nfive"
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(5, box.visibleLines()) // the box shows every line of a multi-line comment
        box.submit()
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        val added = store.forWorktree(wt.root).single { it.body.startsWith("one") }
        assertEquals("src/Foo.kt" to 1, added.file to added.startLine)
        assertEquals(4, presenter.drawnCount)
    }

    /** GitHub-style thread card: selectable/copyable messages, reply field, collapsed when resolved. */
    fun testThreadCard() {
        withViewer(source, "a\n") { viewer ->
            val editor = viewer.editor2
            val presenter = editor.getUserData(EditorCommentPresenter.PRESENTER)!!
            val wt = editor.getUserData(REVIEW_TARGET)!!.worktree
            val c = store.add(ReviewTarget(wt, "src/Foo.kt", SIDE_NEW), 2, 2, "Handle null here", "line2")
            store.agentReply(c.id, "Added a check at `src/Foo.kt:2`.", STATUS_OPEN)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

            val card = presenter.card(c.id)!!
            assertEquals(1, blockInlays(editor))
            assertEquals(listOf("Handle null here", "Added a check at `src/Foo.kt:2`."), card.messageAreas.map { it.text })
            assertTrue(card.messageAreas.none { it.isEditable })

            // `src/Foo.kt:2` in Claude's reply is a link; clicking it opens the file at line 2.
            val link = card.links(1).single()
            assertEquals(source, link.file)
            assertEquals(2, link.line)
            assertEquals(link, card.linkAt(card.messageAreas[1], card.messageAreas[1].text.indexOf("Foo")))
            assertNull(card.linkAt(card.messageAreas[1], 0))
            assertTrue(card.links(0).isEmpty())
            card.openLink(link)
            val opened = FileEditorManager.getInstance(project).selectedTextEditor!!
            assertEquals(source.toString(), Worktrees.norm(Path.of(opened.virtualFile!!.path)).toString())
            assertEquals(1, opened.caretModel.logicalPosition.line)

            // Copy acts on the selected message text, not on the editor underneath.
            val area = card.messageAreas[1]
            area.select(0, 13)
            val copy = ActionUtil.getActions(area).single { a ->
                a.shortcutSet.shortcuts.toList() == ActionManager.getInstance().getAction("\$Copy").shortcutSet.shortcuts.toList()
            }
            copy.actionPerformed(TestActionEvent.createTestEvent(copy, dataContext(editor)))
            assertEquals("Added a check", com.intellij.openapi.ide.CopyPasteManager.getInstance()
                .getContents<String>(java.awt.datatransfer.DataFlavor.stringFlavor))

            // A half-typed reply survives a refresh caused by someone else's change.
            card.replyField.text = "draft"
            store.agentReply(c.id, "One more thing.", STATUS_OPEN)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            val rebuilt = presenter.card(c.id)!!
            assertNotSame(card, rebuilt)
            assertEquals("draft", rebuilt.replyField.text)
            // The comment plus two replies: everything shows, no fold link.
            assertEquals(3, rebuilt.messageAreas.size)
            assertNull(rebuilt.historyToggle)

            // Replying adds a user reply and keeps the thread open; empty replies do nothing.
            presenter.card(c.id)!!.also { it.replyField.text = "  thanks  " }.submitReply()
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            val after = store.find(c.id)!!
            assertEquals(STATUS_OPEN, after.status)
            assertEquals("user" to "thanks", after.safeReplies.last().let { it.author to it.body })
            presenter.card(c.id)!!.also { it.replyField.text = "   " }.submitReply()
            assertEquals(3, store.find(c.id)!!.safeReplies.size)

            // A third reply folds the oldest reply; the original comment always stays visible.
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            val folded = presenter.card(c.id)!!
            assertEquals(listOf("Handle null here", "One more thing.", "thanks"), folded.messageAreas.map { it.text })
            assertEquals(1, folded.hiddenCount)
            assertEquals("Show 1 earlier reply", folded.historyToggle!!.text)
            folded.replyField.text = "draft"
            folded.historyToggle!!.doClick()
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            val full = presenter.card(c.id)!!
            assertTrue(full.fullHistory)
            assertEquals(4, full.messageAreas.size)
            assertEquals("draft", full.replyField.text)
            assertEquals("Hide 1 earlier reply", full.historyToggle!!.text)
            full.historyToggle!!.doClick()
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals(3, presenter.card(c.id)!!.messageAreas.size)
            presenter.card(c.id)!!.replyField.text = ""

            // Resolved threads collapse to a one-line summary with no reply box; focusing reply expands them.
            store.setStatus(c.id, STATUS_RESOLVED)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            val collapsed = presenter.card(c.id)!!
            assertFalse(collapsed.expanded)
            assertEquals(listOf("Handle null here"), collapsed.messageAreas.map { it.text })
            presenter.focusReply(c.id)
            val expanded = presenter.card(c.id)!!
            assertTrue(expanded.expanded)
            assertEquals(3, expanded.messageAreas.size) // comment + last two of three replies
            assertEquals(1, expanded.hiddenCount)

            // Unchanged threads keep their component across refreshes.
            store.add(ReviewTarget(wt, "src/Foo.kt", SIDE_NEW), 1, 1, "other", "line1")
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertSame(expanded, presenter.card(c.id))
            assertEquals(2, presenter.drawnCount)
        }
    }

    /** Threads stay on their code when the file changes: edits in the IDE, edits on disk, edits to the code itself. */
    fun testThreadsFollowCode() {
        Files.writeString(source, (1..10).joinToString("\n", postfix = "\n") { "line$it" })
        withViewer(source, "line1\n") { viewer ->
            val editor = viewer.editor2
            val presenter = editor.getUserData(EditorCommentPresenter.PRESENTER)!!
            val doc = editor.document
            // Comment on line 5 ("line5"), made through the UI so context lines are recorded.
            presenter.openCommentBox(4).also { it.textField.text = "check this" }.submit()
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            val id = store.comments.single().id
            fun cardLine() = presenter.card(id)!!.currentLine()

            assertEquals(4, cardLine())

            // 1. Two lines inserted above, in the IDE, then the comment changes (Claude resolves it).
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { doc.insertString(0, "new a\nnew b\n") }
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals(6, cardLine())
            store.agentReply(id, "done", STATUS_RESOLVED)
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals(6, cardLine())
            com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().saveAllDocuments()

            // 2. The file is rewritten on disk (as Claude does): three more lines above, reloaded into the editor.
            Files.writeString(source, "x\ny\nz\n" + Files.readString(source))
            LocalFileSystem.getInstance().refreshNioFiles(listOf(source))
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals("line5", doc.getText(com.intellij.openapi.util.TextRange(doc.getLineStartOffset(9), doc.getLineEndOffset(9))))
            assertEquals(9, cardLine())

            // 3. The commented line itself was changed, and more lines added above: context lines still find it.
            Files.writeString(source, "top\n" + Files.readString(source).replace("line5\n", "line5 // fixed null handling\n"))
            LocalFileSystem.getInstance().refreshNioFiles(listOf(source))
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            assertEquals(10, cardLine())
        }
    }

    /** Each row shows the comment first and `file:line` underneath. */
    fun testListRowLayout() {
        val wt = Worktree(base.toString(), null, null)
        val c = store.add(ReviewTarget(wt, "src/Foo.kt", SIDE_OLD), 2, 3, "Handle null here\nsecond line", "line2")
        store.agentReply(c.id, "Done", STATUS_RESOLVED)
        val renderer = ReviewCommentsPanel.Renderer()
        renderer.getListCellRendererComponent(com.intellij.ui.components.JBList<ReviewComment>(), store.find(c.id)!!, 0, false, false)
        assertEquals("Handle null here …", renderer.bodyLine.getCharSequence(false).toString())
        assertEquals("src/Foo.kt:2-3  (old side)  ·  1 reply, last from claude", renderer.locationLine.getCharSequence(false).toString())
    }

    /** File mentions become links only for files that exist inside the comment's worktree. */
    fun testFileMentions() {
        val root = base.toString()
        Files.writeString(base.resolve("Dockerfile"), "FROM x\n")
        fun found(text: String) = FileMentions.find(text, root).map { text.substring(it.start, it.end) to it.line }

        assertEquals(listOf("src/Foo.kt:42" to 42), found("Fixed in `src/Foo.kt:42`."))
        assertEquals(listOf("src/Foo.kt:3-4" to 3), found("see src/Foo.kt:3-4, then"))
        assertEquals(3 to 4, FileMentions.find("src/Foo.kt:3-4", root).single().let { it.line to it.endLine })
        assertEquals(listOf("src/Foo.kt#L7" to 7), found("src/Foo.kt#L7"))
        assertEquals(listOf("src/Foo.kt" to null), found("Look at src/Foo.kt."))
        assertEquals(listOf("$source:2" to 2), found("Absolute: $source:2"))
        assertEquals(listOf("./src/Foo.kt" to null), found("./src/Foo.kt"))
        // Missing files, directories, plain words and paths outside the worktree stay plain text.
        assertEquals(emptyList<Pair<String, Int?>>(), found("src/Missing.kt:1 e.g. src/ ../outside.kt /etc/hosts Dockerfile.bak"))
        assertEquals(emptyList<Pair<String, Int?>>(), found("src"))
        assertEquals(listOf("src/Foo.kt:1" to 1, "src/Foo.kt:2" to 2), found("src/Foo.kt:1 and src/Foo.kt:2"))

        // Paths written from a sub-project: found via the commented file's folders, or via the project's file index.
        val sub = base.resolve("runtime/controller")
        Files.createDirectories(sub.resolve("test/util"))
        Files.createDirectories(sub.resolve("lib"))
        val stack = Files.writeString(sub.resolve("test/util/shared-stack.ts"), "x\n")
        Files.writeString(sub.resolve("lib/app.ts"), "x\n")
        // A copy in a hidden folder (another worktree) must neither match nor make the lookup ambiguous.
        Files.createDirectories(base.resolve(".claude/wt/runtime/controller/test/util"))
        Files.writeString(base.resolve(".claude/wt/runtime/controller/test/util/shared-stack.ts"), "h\n")
        Files.writeString(base.resolve(".claude/wt/runtime/controller/test/util/only-hidden.ts"), "h\n")
        indexBase()

        val text = "(test/util/shared-stack.ts:89-94)"
        val viaFile = FileMentions.find(text, root, "runtime/controller/lib/app.ts").single()
        assertEquals(Triple("test/util/shared-stack.ts:89-94", 89, 94), Triple(text.substring(viaFile.start, viaFile.end), viaFile.line, viaFile.endLine))
        assertEquals(stack.toRealPath(), viaFile.file)
        // Commented file elsewhere: only the index finds it, and only when given the project.
        assertEquals(emptyList<FileMentions.Mention>(), FileMentions.find(text, root, "README.md"))
        assertEquals(stack.toRealPath(), FileMentions.find(text, root, "README.md", project).single().file)
        assertEquals(emptyList<FileMentions.Mention>(), FileMentions.find("test/util/only-hidden.ts", root, "README.md", project))
        // Two sub-projects with the same path: ambiguous, so plain text (unless the commented file decides).
        Files.createDirectories(base.resolve("other/test/util"))
        Files.writeString(base.resolve("other/test/util/shared-stack.ts"), "y\n")
        indexBase()
        assertEquals(emptyList<FileMentions.Mention>(), FileMentions.find(text, root, "README.md", project))
        assertEquals(stack.toRealPath(), FileMentions.find(text, root, "runtime/controller/lib/app.ts", project).single().file)
    }

    /** Makes [base] project content and brings the VFS (and so the file index) up to date with the disk. */
    private fun indexBase() {
        val dir = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(base)!!
        VfsUtil.markDirtyAndRefresh(false, true, true, dir)
        if (ModuleRootManager.getInstance(module).contentRoots.none { it == dir }) PsiTestUtil.addContentRoot(module, dir)
        IndexingTestUtil.waitUntilIndexesAreReady(project)
    }

    /** Plugin unload with a diff window open: nothing of the plugin may stay attached to its editors. */
    fun testUnloadReleasesDiffEditors() {
        val scope = project.service<ReviewProjectScope>()
        val before = scope.ownedCount
        withViewer(source, "line1\nold2\nline3\n") { viewer ->
            listOf(viewer.editor1, viewer.editor2).forEach {
                assertNotNull(it.getUserData(EditorCommentPresenter.PRESENTER))
                assertNotNull(it.getUserData(REVIEW_TARGET))
            }
            assertEquals(before + 2, scope.ownedCount)
            scope.releaseAll()
            listOf(viewer.editor1, viewer.editor2).forEach {
                assertNull(it.getUserData(EditorCommentPresenter.PRESENTER))
                assertNull(it.getUserData(REVIEW_TARGET))
            }
            assertEquals(0, scope.ownedCount)
        }
        // Closing a diff window normally also lets go of its presenters.
        withViewer(source, "line1\nold2\nline3\n") { assertEquals(2, scope.ownedCount) }
        assertEquals(0, scope.ownedCount)
    }

    fun testCommentLocator() {
        val c = ReviewComment(startLine = 2, code = "  b\n  c\n")
        assertEquals(1, CommentLocator.line("a\nb\nc\n", c))
        assertEquals(4, CommentLocator.line("x\nx\nx\na\nb\nc\n", c))
        // Two matches: the one nearest the original line wins.
        assertEquals(1, CommentLocator.line("a\nb\nc\nb\nc\n", c))
        // Code gone: fall back to the original line, clamped to the file.
        assertEquals(1, CommentLocator.line("q\nr\ns\n", c))
        assertEquals(0, CommentLocator.line("", c))
        // A hint (where the thread was last shown) picks between duplicates.
        assertEquals(3, CommentLocator.line("a\nb\nc\nb\nc\n", c, hint = 3))

        // The commented line was rewritten: the lines around it still place it.
        val ctx = ReviewComment(startLine = 3, endLine = 3, code = "val x = foo()", contextBefore = "fun f() {\n  // setup", contextAfter = "  return x\n}")
        assertEquals(4, CommentLocator.line("import a\n\nfun f() {\n  // setup\n  val x = foo() ?: error(\"no foo\")\n  return x\n}\n", ctx))
        // Only one side of the context survives: still placed.
        assertEquals(2, CommentLocator.line("other\nstuff\nval y = 1\n  return x\n}\n", ctx))
        // Nothing matches exactly, but one line closely resembles the commented line.
        val fuzzy = ReviewComment(startLine = 1, code = "val result = computeTotal(items)")
        assertEquals(2, CommentLocator.line("a\nb\nval result = computeTotal(items, tax)\nc\n", fuzzy))
    }

    /** Files outside the project and outside git get no hook, so the action stays hidden. */
    fun testFileOutsideProjectIsIgnored() {
        val outside = Files.createTempFile("outside", ".kt").also { Files.writeString(it, "x\n") }
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(
            testRootDisposable, outside.parent.toRealPath().toString(), outside.parent.toString(),
        )
        try {
            withViewer(outside, "y\n") { viewer -> assertNull(viewer.editor2.getUserData(REVIEW_TARGET)) }
        } finally {
            Files.deleteIfExists(outside)
        }
    }

    /** The unified viewer isn't supported: it must be left alone, not crash. */
    fun testUnifiedViewerIsLeftAlone() {
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(source)!!
        val factory = DiffContentFactory.getInstance()
        val request = SimpleDiffRequest("t", factory.create(project, "a\n"), factory.create(project, vf), "a", "b")
        val context = TestDiffContext(project)
        val viewer = UnifiedDiffViewer(context, request)
        try {
            viewer.init()
            ReviewDiffExtension().onViewerCreated(viewer, context, request)
            assertNull(viewer.editor.getUserData(REVIEW_TARGET))
        } finally {
            Disposer.dispose(viewer)
        }
    }

    private fun withViewer(file: Path, baseText: String, body: (SimpleDiffViewer) -> Unit) {
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file)!!
        val factory = DiffContentFactory.getInstance()
        val request = SimpleDiffRequest("t", factory.create(project, baseText), factory.create(project, vf), "base", "local")
        val context = TestDiffContext(project)
        val viewer = SimpleDiffViewer(context, request)
        try {
            viewer.init()
            DiffExtension.EP_NAME.extensionList.filterIsInstance<ReviewDiffExtension>().single()
                .onViewerCreated(viewer, context, request)
            body(viewer)
        } finally {
            Disposer.dispose(viewer)
        }
    }

    private fun items(panel: ReviewCommentsPanel) = (0 until panel.list.model.size).map { panel.list.model.getElementAt(it) }

    private fun update(action: AnAction, editor: EditorEx?): Boolean {
        val e = TestActionEvent.createTestEvent(action, dataContext(editor))
        action.update(e)
        return e.presentation.isEnabledAndVisible
    }

    private fun dataContext(editor: EditorEx?) = SimpleDataContext.builder()
        .add(CommonDataKeys.PROJECT, project)
        .apply { if (editor != null) add(CommonDataKeys.EDITOR, editor) }
        .build()

    private fun blockInlays(editor: EditorEx) =
        editor.inlayModel.getBlockElementsInRange(0, editor.document.textLength).size

    private class TestDiffContext(private val project: Project) : DiffContext() {
        private val data = UserDataHolderBase()
        override fun getProject() = project
        override fun isWindowFocused() = false
        override fun isFocusedInWindow() = false
        override fun requestFocusInWindow() {}
        override fun <T> getUserData(key: Key<T>): T? = data.getUserData(key)
        override fun <T> putUserData(key: Key<T>, value: T?) = data.putUserData(key, value)
    }
}
