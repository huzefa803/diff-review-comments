package dev.review.diffcomments

import com.intellij.openapi.util.Key

/** Shape of the comment store file. Every field has a default so Gson tolerates missing fields. */
data class ReviewFile(
    val version: Int = 2,
    val comments: List<ReviewComment>? = emptyList(),
)

data class ReviewComment(
    val id: String = "",
    /** Absolute path of the git worktree root (or of the IDE project, for files not in git). */
    val worktree: String = "",
    /** Branch checked out in [worktree] when the comment was made. */
    val branch: String? = null,
    /** Main repository root that [worktree] belongs to. */
    val repo: String? = null,
    /** Path relative to [worktree], forward slashes. */
    val file: String = "",
    /** 1-based, inclusive, in the numbering of [side]. */
    val startLine: Int = 0,
    val endLine: Int = 0,
    /** "old" (base revision) or "new" (working copy). */
    val side: String = SIDE_NEW,
    val body: String = "",
    /** "open", "resolved" or "dismissed". */
    val status: String = STATUS_OPEN,
    /** The commented lines as they were when the comment was made, so the spot can be found after edits. */
    val code: String? = null,
    /** Up to 3 lines just above / below the commented lines, to find them again if the code itself is edited. */
    val contextBefore: String? = null,
    val contextAfter: String? = null,
    val createdAt: String = "",
    val replies: List<ReviewReply>? = emptyList(),
) {
    val safeReplies: List<ReviewReply> get() = replies.orEmpty()
}

data class ReviewReply(
    /** "user" or "claude". */
    val author: String = "",
    val body: String = "",
    val createdAt: String = "",
)

const val SIDE_OLD = "old"
const val SIDE_NEW = "new"
const val STATUS_OPEN = "open"
const val STATUS_RESOLVED = "resolved"
const val STATUS_DISMISSED = "dismissed"

/** Attached to each diff editor we manage: which worktree, file and side its lines belong to. */
data class ReviewTarget(val worktree: Worktree, val path: String, val side: String)

val REVIEW_TARGET: Key<ReviewTarget> = Key.create("dev.review.diffcomments.target")
