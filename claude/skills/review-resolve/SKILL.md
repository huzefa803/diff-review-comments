---
name: review-resolve
description: Address the review comments left in IntelliJ's diff viewer (Diff Review Comments plugin), using the IDE's MCP tools list_review_comments / resolve_review_comment / reply_to_review_comment / dismiss_review_comment. Use when the user says "address my review comments", "resolve the IDE comments", "/review-resolve", or similar.
---

# Resolve IntelliJ diff review comments

The user reviews your changes in IntelliJ's diff viewer and leaves comments. The plugin adds
these tools to IntelliJ's MCP server. Their full names start with the server's prefix, such as
`mcp__idea__…`:

- `list_review_comments(worktree, status="open", file=None)`
- `resolve_review_comment(id, summary, worktree)`: marks the comment resolved, with your summary as a reply.
- `reply_to_review_comment(id, message, worktree)`: replies and leaves the comment open.
- `dismiss_review_comment(id, reason, worktree)`

Always pass `worktree` = your current working directory (absolute path). Comments are stored per git
worktree, so this returns only the comments for the worktree you are working in.

The MCP tools are the only way to read or change comments: they live in IntelliJ's config folder,
not in the repo. Each call updates the IDE straight away. If the tools aren't available, tell the
user that IntelliJ must be running, with *Settings → Tools → MCP Server* enabled and connected to
Claude Code.

## Comment fields

- `worktree` / `branch`: the git worktree the comment belongs to, and its branch at comment time.
- `file`: path relative to the worktree root.
- `startLine` / `endLine`: 1-based, as of when the comment was made.
- `side`: `new` means the working copy. `old` means the base revision, so the comment is about
  code that was removed or changed. Find where that code went in the current file.
- `code`: the commented lines as they were. Line numbers drift once you edit, so find the spot
  by searching for this text.
- `replies`: earlier exchanges. If the last reply is from `user`, act on that follow-up.

## Steps

1. Call `list_review_comments`. If there are none, say so and stop.
2. For each comment, read the code around it in `file`, then:
   - Change request → make the change. Run the relevant tests or build if the project has them.
   - Question → answer with `reply_to_review_comment`. Change code only if the answer shows a bug.
   - Unclear, or needs the user's decision → `reply_to_review_comment` with a specific question.
   - Already fine, or wrong → `dismiss_review_comment` with the reason. Use this sparingly.
3. Right after fixing a comment, call `resolve_review_comment` with 1–2 sentences on what
   changed (`path:line` where useful). Record each one as you go, not in a batch at the end.
4. Finish with a short summary: resolved, waiting on the user, dismissed, and test results.
