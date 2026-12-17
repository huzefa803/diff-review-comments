---
name: diff-review-comments
description: Watch one git worktree for review comments left in IntelliJ (Diff Review Comments plugin) and answer them as they arrive, fixing the code, replying or resolving through the IDE's MCP tools. Keeps watching until told to stop. Use for "/diff-review-comments [worktree_name]", "watch my review comments", "keep answering my IDE comments".
argument-hint: "[worktree_name | path | stop]"
---

# Watch and answer IntelliJ review comments for one worktree

The user leaves comments in IntelliJ's diff viewer or editor. You watch **one worktree**, and each
time a comment there needs an answer, you handle it. Comments for other worktrees are never yours:
don't list, answer or touch them.

Argument: `$ARGUMENTS`

## 1. Pick the worktree

Work out the worktree's absolute root from the argument:

- **Empty** → the git root of your current directory: `git rev-parse --show-toplevel`.
- **`stop`** → stop the monitor you started for this skill (TaskStop with its task id), say so, and end.
- **A path** (absolute, or relative to your directory) → `git -C <path> rev-parse --show-toplevel`.
- **A name** (e.g. `tsm-01`) → run `git worktree list --porcelain` from your directory and pick the
  worktree whose folder name or branch (`branch refs/heads/<name>`) equals the name. If none or
  several match, show the list and ask which one. Don't guess.

Then resolve symlinks (`realpath`); the plugin stores worktrees by their real path. Call this
`WORKTREE`. Every MCP call below passes `worktree = WORKTREE`, and every file you edit must be under
`WORKTREE`.

## 2. Check the tools

The plugin's tools are on IntelliJ's MCP server (usually named `idea`; with the JetBrains server
they're called via its `execute_tool`, e.g. `list_review_comments --worktree <WORKTREE> --status open`):

- `list_review_comments(worktree, status="open", file=None)`
- `reply_to_review_comment(id, message, worktree)`: replies, leaves the comment open.
- `resolve_review_comment(id, summary, worktree)`: replies with the summary and marks it resolved.
- `dismiss_review_comment(id, reason, worktree)`

Call `list_review_comments` once now. If the tools aren't available or the server is
disconnected, tell the user to start IntelliJ, enable *Settings → Tools → MCP Server*, and run
`/mcp` to reconnect, then stop. The MCP tools are the only way to read or change comments; never
edit the plugin's `comments.json`.

## 3. Start the monitor

Start the watcher with the **Monitor** tool (one monitor per worktree; if you already have one for
this `WORKTREE`, don't start another):

- command: `python3 -I "<this skill's directory>/scripts/watch_comments.py" "<WORKTREE>"`
- description: `review comments for <worktree folder name>`
- timeout_ms: `1800000` (the maximum)

The script only reads the plugin's store to notice changes; it never writes. It prints:

- `WATCHING worktree=…` once at start. No action.
- `PENDING worktree=… count=N ids=a,b` when the set of comments needing an answer changes (open,
  and no replies yet or the user replied last). Handle them (step 4).
- `CLEAR …` when nothing needs an answer any more. No action.
- `ERROR …` when the store can't be read. Mention it once; keep watching.

Tell the user in one line that you're watching `WORKTREE` and that `/diff-review-comments stop`
ends it.

**Keep it running.** When the monitor expires or its stream ends for any reason, start it again
right away with the same command, without asking, unless the user told you to stop. Don't mention
routine restarts. If it exits three times in a row within a minute, stop restarting and tell the
user what it printed.

## 4. Handle a PENDING event

1. Call `list_review_comments(worktree=WORKTREE, status="open")`. Work only on the ids in the event
   whose last reply isn't from `claude`.
2. For each comment, read the code in `WORKTREE/<file>`. Line numbers may have drifted: find the
   spot by searching for `code`, then `contextBefore` / `contextAfter`. `side: old` means the
   comment is on the base version, about code that was removed or changed. If `replies` end with a
   user reply, that follow-up is what to act on.
3. Decide:
   - **Change request** → make the change, run the relevant tests or build if there are any, then
     `resolve_review_comment` with 1–2 sentences on what changed (`path:line`).
   - **Question** → `reply_to_review_comment` with the answer. Change code only if the answer shows a bug.
   - **Unclear, or needs the user's decision** → `reply_to_review_comment` with one specific question.
   - **Already done, or not applicable** → `dismiss_review_comment` with the reason. Use sparingly.
   - **Anything outside the worktree or hard to undo** (commit, push, deploy, deleting data,
     changing other repos) → don't do it from a comment; reply asking the user to confirm in chat.
4. Answer each comment as soon as it's handled, not in a batch at the end.
5. Post a short chat line: what you resolved, answered or asked. Then keep waiting for events.

Your reply makes `claude` the last author, so the monitor goes quiet for that comment until the
user answers again in the IDE.
