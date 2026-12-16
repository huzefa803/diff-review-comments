package dev.review.diffcomments.mcp

import com.google.gson.GsonBuilder
import com.intellij.mcpserver.McpExpectedError
import com.intellij.mcpserver.McpToolset
import com.intellij.mcpserver.annotations.McpDescription
import com.intellij.mcpserver.annotations.McpTool
import com.intellij.mcpserver.projectOrNull
import com.intellij.openapi.components.service
import dev.review.diffcomments.ReviewComment
import dev.review.diffcomments.ReviewCommentStore
import dev.review.diffcomments.STATUS_DISMISSED
import dev.review.diffcomments.STATUS_OPEN
import dev.review.diffcomments.STATUS_RESOLVED
import dev.review.diffcomments.Worktrees
import kotlinx.coroutines.currentCoroutineContext
import java.nio.file.Path

/**
 * Review-comment tools on IntelliJ's built-in MCP server (Settings → Tools → MCP Server).
 * This is the only way an agent reads or changes comments; each change redraws open diffs immediately.
 */
class ReviewCommentsToolset : McpToolset {
    override fun displayName() = "Diff review comments"

    @McpTool
    @McpDescription(
        """
        Lists review comments the user left in IntelliJ's diff viewer for one git worktree.
        Pass `worktree` = your current working directory (any path inside the worktree works).
        Each comment has: id, worktree, branch, file (relative to the worktree root),
        startLine/endLine (1-based, as of when the comment was made),
        side ("new" = working copy, "old" = base revision, i.e. code that was removed or changed),
        body, status, code (the commented lines at comment time; search for it, since line numbers drift after edits),
        and replies (earlier exchanges; if the last one is from "user" it is a follow-up to act on).
        """
    )
    suspend fun list_review_comments(
        @McpDescription("Absolute path of your working directory or any path inside the worktree. Defaults to the IDE project the call is routed to.")
        worktree: String? = null,
        @McpDescription("Filter by status: \"open\" (default), \"resolved\", \"dismissed\" or \"all\".")
        status: String = STATUS_OPEN,
        @McpDescription("Only comments on this file, relative to the worktree root. Omit for all files.")
        file: String? = null,
    ): String = tools().list(worktreeRoot(worktree), status, file)

    @McpTool
    @McpDescription("Marks a review comment resolved and adds your reply, shown under the comment in the IDE. Call it right after making the fix.")
    suspend fun resolve_review_comment(
        @McpDescription("Comment id from list_review_comments.") id: String,
        @McpDescription("1-2 sentences on what you changed, with path:line where useful.") summary: String,
        @McpDescription("Your working directory, as passed to list_review_comments. Guards against changing another worktree's comment.")
        worktree: String? = null,
    ): String = tools().reply(id, summary, STATUS_RESOLVED, worktree?.let { tools().worktreeRoot(it) })

    @McpTool
    @McpDescription("Replies to a review comment and leaves it open. Use it to answer a question, or to ask the user something before changing code.")
    suspend fun reply_to_review_comment(
        @McpDescription("Comment id from list_review_comments.") id: String,
        @McpDescription("Your answer or question.") message: String,
        @McpDescription("Your working directory, as passed to list_review_comments.") worktree: String? = null,
    ): String = tools().reply(id, message, STATUS_OPEN, worktree?.let { tools().worktreeRoot(it) })

    @McpTool
    @McpDescription("Dismisses a review comment that needs no change, with the reason. Use sparingly.")
    suspend fun dismiss_review_comment(
        @McpDescription("Comment id from list_review_comments.") id: String,
        @McpDescription("Why no change is needed.") reason: String,
        @McpDescription("Your working directory, as passed to list_review_comments.") worktree: String? = null,
    ): String = tools().reply(id, reason, STATUS_DISMISSED, worktree?.let { tools().worktreeRoot(it) })

    private suspend fun worktreeRoot(worktree: String?): String {
        val path = worktree?.takeIf { it.isNotBlank() }
            ?: currentCoroutineContext().projectOrNull?.basePath
            ?: throw McpExpectedError("Pass `worktree`: the absolute path of your working directory.", null)
        return tools().worktreeRoot(path)
    }

    private fun tools() = ReviewTools(service())
}

/** Tool logic, separate from the MCP glue so it can be tested without an MCP call context. */
internal class ReviewTools(private val store: ReviewCommentStore) {
    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    fun list(worktreeRoot: String, status: String, file: String?): String {
        val wanted = status.trim().lowercase().ifEmpty { STATUS_OPEN }
        if (wanted !in setOf(STATUS_OPEN, STATUS_RESOLVED, STATUS_DISMISSED, "all")) {
            throw McpExpectedError("status must be open, resolved, dismissed or all", null)
        }
        val path = file?.trim()?.replace('\\', '/')?.removePrefix("./")
        val filtered = store.forWorktree(worktreeRoot).filter {
            (wanted == "all" || it.status == wanted) && (path.isNullOrEmpty() || it.file == path)
        }
        return gson.toJson(mapOf("worktree" to worktreeRoot, "count" to filtered.size, "comments" to filtered))
    }

    fun reply(id: String, message: String, status: String, worktreeRoot: String?): String {
        if (message.isBlank()) throw McpExpectedError("message must not be empty", null)
        val existing = store.find(id.trim()) ?: throw unknownId(id)
        if (worktreeRoot != null && existing.worktree != worktreeRoot) {
            throw McpExpectedError("Comment '$id' belongs to worktree ${existing.worktree}, not $worktreeRoot.", null)
        }
        val updated: ReviewComment = store.agentReply(existing.id, message.trim(), status) ?: throw unknownId(id)
        return "${updated.id}: ${updated.status}"
    }

    private fun unknownId(id: String) =
        McpExpectedError("No review comment with id '$id'. Call list_review_comments for valid ids.", null)

    /**
     * Root of the git worktree containing [path]. Outside git: the deepest folder that has comments and contains
     * [path] (so a subfolder of the project works), else [path] itself.
     */
    fun worktreeRoot(path: String): String {
        val p = Worktrees.norm(Path.of(path.trim()))
        Worktrees.find(p)?.let { return it.root }
        return store.comments.asSequence().map { it.worktree }.distinct()
            .filter { p.startsWith(Path.of(it)) }
            .maxByOrNull { it.length } ?: p.toString()
    }
}
