package dev.review.diffcomments

import kotlin.math.abs

/**
 * Finds where a comment's code is now. Line numbers are only right until the file changes, so the comment's
 * saved code (and the lines around it) are searched for, nearest to a hint line, in this order:
 * 1. the commented lines, exactly (ignoring indentation);
 * 2. the lines just above and below it (for code that was itself edited), both agreeing if possible;
 * 3. the window that most resembles the commented lines;
 * 4. the hint line.
 */
object CommentLocator {
    /** 0-based first line of [comment] in [text]. [hint] is where it was last seen (default: its recorded line). */
    fun line(text: String, comment: ReviewComment, hint: Int = comment.startLine - 1): Int {
        val lines = text.lines().map { it.trim() }
        val last = (lines.size - 1).coerceAtLeast(0)
        val h = hint.coerceIn(0, last)
        fun nearest(candidates: Collection<Int>) = candidates.filter { it in 0..last }.minByOrNull { abs(it - h) }

        val snippet = block(comment.code)
        val span = (comment.endLine - comment.startLine + 1).coerceAtLeast(1)
        if (snippet.isNotEmpty()) nearest(find(lines, snippet))?.let { return it }

        val before = block(comment.contextBefore)
        val after = block(comment.contextAfter)
        val fromBefore = if (before.isEmpty()) emptyList() else find(lines, before).map { it + before.size }
        val fromAfter = if (after.isEmpty()) emptyList() else find(lines, after).map { it - span }
        nearest(fromBefore.intersect(fromAfter.toSet()))?.let { return it }
        nearest(fromBefore + fromAfter)?.let { return it }

        if (snippet.isNotEmpty()) {
            val scored = (0..(lines.size - snippet.size).coerceAtLeast(0)).map { start ->
                start to snippet.indices.sumOf { i -> similarity(lines.getOrElse(start + i) { "" }, snippet[i]) } / snippet.size
            }
            val best = scored.maxOfOrNull { it.second } ?: 0.0
            if (best >= 0.5) nearest(scored.filter { it.second == best }.map { it.first })?.let { return it }
        }
        return h
    }

    /** Trimmed lines with blank lines at either end removed. */
    private fun block(text: String?): List<String> =
        text?.lines()?.map { it.trim() }?.dropWhile { it.isEmpty() }?.dropLastWhile { it.isEmpty() }.orEmpty()

    private fun find(lines: List<String>, block: List<String>): List<Int> =
        (0..lines.size - block.size).filter { start -> block.indices.all { lines[start + it] == block[it] } }

    private fun similarity(a: String, b: String): Double = when {
        a == b -> 1.0
        a.length >= 6 && b.length >= 6 && (a.contains(b) || b.contains(a)) -> 0.7
        a.isNotEmpty() && b.isNotEmpty() && a.commonPrefixWith(b).length >= 0.6 * maxOf(a.length, b.length) -> 0.6
        else -> 0.0
    }
}
