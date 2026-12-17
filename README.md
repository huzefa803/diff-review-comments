# Diff Review Comments (IntelliJ → Claude Code)

Leave review comments in IntelliJ's diff viewer. A Claude Code session reads them, fixes the code
and replies, and the replies appear under each comment in the IDE.

## Pieces

- **Comment threads** show under the commented lines in diffs and in the file editor, GitHub style:
  status and Resolve / Dismiss / Reopen / Delete links, the conversation (selectable, Cmd+C copies),
  and a reply box (Enter sends, Shift+Enter adds a line). Resolved threads collapse; click *Show*. Long threads show the comment and its last two
  replies, with *Show N earlier replies* to expand the rest.
  File mentions such as `src/Foo.kt:42` are links: click to open that file and line from the
  comment's worktree.
- **IntelliJ plugin** (`src/`): hover a line in a diff or a normal file editor and click the **+** in the gutter (or
  right-click → *Add Review Comment…*, `Ctrl+Alt+Shift+C`). An inline box opens under the line:
  Enter submits, Shift+Enter adds a new line, Esc cancels. The box (and the reply box) grows to show
  every line of a multi-line comment. Comments are drawn as boxes under the lines, with a gutter icon
  for Resolve / Reopen / Dismiss / Reply / Edit / Delete.
- **MCP tools** on IntelliJ's built-in MCP server: `list_review_comments`,
  `resolve_review_comment`, `reply_to_review_comment`, `dismiss_review_comment`. Each takes a
  `worktree` path (Claude's working directory) and only sees that worktree's comments. IntelliJ
  must be running.
- **Storage**: one file in IntelliJ's config folder,
  `~/Library/Application Support/JetBrains/IntelliJIdea2026.3/review-comments/comments.json`.
  Each comment records its git worktree (root, branch, main repo) and a path relative to that
  worktree, so it doesn't matter which IDE window you comment from. Nothing is written to the repo.
  Agents read and change comments only through the MCP tools.
- **Review Comments tool window** (left side): lists the open comments of the worktree open in that
  window, each as the comment text with `file:line` underneath. Click one to open the file at the
  commented code; the file editor shows the comments inline too (positioned by the saved
  code, so they follow edits). Right-click to Resolve / Reopen / Dismiss
  / Reply / Delete. The eye icon shows resolved and dismissed ones; the gear menu removes comments
  for worktrees that no longer exist.
- **Claude Code skills** (`claude/skills/`):
  - `diff-review-comments`: `/diff-review-comments [worktree_name]` watches one worktree and answers
    new comments as they arrive (fix + resolve, reply, or ask). It keeps watching (the monitor
    restarts itself) until `/diff-review-comments stop`.
  - `review-resolve`: a one-off pass over the open comments.

## Install

```bash
./gradlew buildPlugin          # → build/distributions/diff-review-comments-0.7.0.zip
```

- In IntelliJ: *Settings → Plugins → ⚙ → Install Plugin from Disk…*, pick the zip, restart.
- To try it in a sandbox IDE instead: `./gradlew runIde`.
- Enable the MCP server: *Settings → Tools → MCP Server → Enable MCP Server*, then in the
  same page use *Auto-Configure* for Claude Code (or copy the `claude mcp add …` command it
  shows). Restart Claude Code and check `/mcp` lists the `*_review_comment*` tools. The IDE
  must be running with the project open.
- Install the skills for all projects:
  `cp -R claude/skills/diff-review-comments claude/skills/review-resolve ~/.claude/skills/`

The build uses the IDE installed at `/Applications/IntelliJ IDEA CE.app` (`localIdePath` in
`gradle.properties`). Remove that line to download IntelliJ IDEA 2026.3 instead.

## Use

1. Open a diff (Commit tool window → double-click a changed file, or *Git → Show Diff*), or just
   open the file.
2. Hover a line and click the **+** in the gutter. To comment on several lines, select them first,
   then click **+** on one of them. Type, then press Enter.
3. In Claude Code, run `/review-resolve` (or ask it to "address my review comments").
4. Claude's replies appear in the diff. Resolved comments turn green. Reply from the gutter icon
   to reopen one.

## Limits

- Side-by-side and one-sided diffs only. The unified diff view isn't supported yet.
- Threads are placed by the saved code and the lines around it, so they follow edits. If the code
  is rewritten beyond recognition, a thread falls back to its original line.
- Comments on the left side are matched by the working-copy path, so a renamed file's comments
  follow its new name.
- Clicking an `old`-side comment in the tool window opens the current file; if the commented code
  is gone, it opens at the original line number.

## Publishing to JetBrains Marketplace

- **Checks before every release:** `./gradlew test buildPlugin verifyPlugin`. `verifyPlugin`
  runs JetBrains' Plugin Verifier against the recommended IDE versions. CI runs the same checks on
  every push (`.github/workflows/build.yml`).
- **Release notes** come from the newest section of `CHANGELOG.md`. Add a section and bump
  `version` in `build.gradle.kts` for each release; Marketplace rejects a version it already has.
- **First upload is manual:** sign in at plugins.jetbrains.com → profile → *Add new plugin*, upload
  the zip from `build/distributions`, choose the MIT license and link this repository as the source.
- **Later releases:** create a Marketplace token (*My Tokens*) and a signing certificate
  (see "Plugin Signing" in the IntelliJ Platform docs), then add them as GitHub secrets
  `PUBLISH_TOKEN`, `CERTIFICATE_CHAIN`, `PRIVATE_KEY`, `PRIVATE_KEY_PASSWORD`. Publishing a GitHub
  release runs `publishPlugin` (`.github/workflows/release.yml`). Locally:
  `PUBLISH_TOKEN=… CERTIFICATE_CHAIN=… PRIVATE_KEY=… PRIVATE_KEY_PASSWORD=… ./gradlew publishPlugin`.
- A version with a suffix such as `0.7.0-beta.1` goes to the `beta` channel.

## License

MIT, see [LICENSE](LICENSE).
