package dev.review.diffcomments

import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.Disposer
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * All review comments, for every worktree, in one file in IntelliJ's config folder
 * (e.g. `~/Library/Application Support/JetBrains/IntelliJIdea2026.3/review-comments/comments.json`).
 * The IDE is the only writer: Claude Code reaches the comments through the MCP tools.
 */
@Service(Service.Level.APP)
class ReviewCommentStore : Disposable {
    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val lock = Any()

    val filePath: Path = PathManager.getConfigDir().resolve("review-comments").resolve("comments.json")

    @Volatile
    var comments: List<ReviewComment> = load()
        private set

    fun forTarget(target: ReviewTarget): List<ReviewComment> =
        comments.filter { it.worktree == target.worktree.root && it.file == target.path && it.side == target.side }

    fun forFile(worktreeRoot: String, path: String): List<ReviewComment> =
        comments.filter { it.worktree == worktreeRoot && it.file == path }

    fun forWorktree(root: String): List<ReviewComment> = comments.filter { it.worktree == root }

    fun find(id: String): ReviewComment? = comments.firstOrNull { it.id == id }

    fun add(
        target: ReviewTarget, startLine: Int, endLine: Int, body: String, code: String?,
        contextBefore: String? = null, contextAfter: String? = null,
    ): ReviewComment {
        val comment = ReviewComment(
            id = "c" + UUID.randomUUID().toString().replace("-", "").take(8),
            worktree = target.worktree.root,
            branch = target.worktree.branch,
            repo = target.worktree.repo,
            file = target.path,
            startLine = startLine,
            endLine = endLine,
            side = target.side,
            body = body,
            status = STATUS_OPEN,
            code = code,
            contextBefore = contextBefore,
            contextAfter = contextAfter,
            createdAt = Instant.now().toString(),
        )
        mutate { it + comment }
        return comment
    }

    fun setStatus(id: String, status: String) = mutateOne(id) { it.copy(status = status) }

    fun editBody(id: String, body: String) = mutateOne(id) { it.copy(body = body) }

    fun reply(id: String, body: String) = mutateOne(id) {
        it.copy(replies = it.safeReplies + ReviewReply("user", body, Instant.now().toString()), status = STATUS_OPEN)
    }

    /** Agent reply that also sets the status. Returns the updated comment, or null if [id] doesn't exist. */
    fun agentReply(id: String, body: String, status: String): ReviewComment? {
        var updated: ReviewComment? = null
        mutateOne(id) {
            it.copy(
                replies = it.safeReplies + ReviewReply("claude", body, Instant.now().toString()),
                status = status,
            ).also { c -> updated = c }
        }
        return updated
    }

    fun delete(id: String) = mutate { list -> list.filterNot { it.id == id } }

    /** Removes comments whose worktree folder no longer exists. Returns how many were removed. */
    fun removeMissingWorktrees(): Int {
        val before = comments.size
        mutate { list -> list.filter { Files.isDirectory(Path.of(it.worktree)) } }
        return before - comments.size
    }

    internal fun replaceAllForTests(list: List<ReviewComment>) = mutate { list }

    fun addListener(parent: Disposable, listener: () -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    private fun mutateOne(id: String, f: (ReviewComment) -> ReviewComment) =
        mutate { list -> list.map { if (it.id == id) f(it) else it } }

    private fun mutate(transform: (List<ReviewComment>) -> List<ReviewComment>) {
        synchronized(lock) {
            val next = transform(comments)
            if (next == comments) return
            save(next)
            comments = next
        }
        ApplicationManager.getApplication().invokeLater { listeners.forEach { it() } }
    }

    private fun save(list: List<ReviewComment>) {
        Files.createDirectories(filePath.parent)
        val tmp = Files.createTempFile(filePath.parent, "comments", ".tmp")
        Files.writeString(tmp, gson.toJson(ReviewFile(comments = list)) + "\n")
        Files.move(tmp, filePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun load(): List<ReviewComment> {
        if (!Files.exists(filePath)) return emptyList()
        return try {
            gson.fromJson(Files.readString(filePath), ReviewFile::class.java)?.comments.orEmpty()
        } catch (e: JsonParseException) {
            LOG.warn("Cannot parse $filePath, starting empty: ${e.message}")
            backupBroken()
            emptyList()
        } catch (e: IOException) {
            LOG.warn("Cannot read $filePath: ${e.message}")
            emptyList()
        }
    }

    /** Keeps a copy of an unreadable file so the next save doesn't silently destroy it. */
    private fun backupBroken() {
        runCatching { Files.copy(filePath, filePath.resolveSibling("comments.broken-${System.currentTimeMillis()}.json")) }
    }

    override fun dispose() = listeners.clear()

    companion object {
        private val LOG = logger<ReviewCommentStore>()
    }
}
