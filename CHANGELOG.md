# Changelog

## [0.7.1]
### Fixed
- File links written relative to a sub-project (such as `test/util/shared-stack.ts:89-94` for a file under `runtime/controller/`) now work: they are looked up from the commented file's folders, then in IntelliJ's file index, where exactly one file in the worktree must match.
- Comment views in open diff windows are now released when the plugin unloads, and diff editors no longer keep the plugin's tag. Either could keep the old version in memory and force a restart after an update.
- After an install or update without a restart, editors that were already open now show their comments too (before, only editors opened afterwards did).

## [0.7.0]
### Added
- File mentions in comments and replies (`src/Foo.kt:42`, `src/Foo.kt:42-50`, `src/Foo.kt#L42`, `src/Foo.kt`) are links that open the file at that line, in the comment's worktree.

### Changed
- Long threads show the original comment and the last two replies; *Show N earlier replies* expands the rest and *Hide* folds them again.

## [0.6.0]
### Added
- Comment from normal file editors too: hover a line and click the gutter **+**, or use *Add Review Comment…*.
- The new-comment box and the reply box grow to show every line of a multi-line comment.

## [0.5.1]
### Fixed
- Comment threads stay on the right code after the file changes (matched by the saved code and its context).

## [0.5.0]
### Added
- GitHub-style thread cards with a reply box; message text can be selected and copied.

## [0.4.0]
### Added
- Review Comments tool window listing the open worktree's comments; click to open the file at the comment.
- Comments are shown inline in file editors.

## [0.3.0]
### Changed
- Comments are stored in the IDE's config folder, tagged with their git worktree. Agents use them only through MCP.

## [0.2.0]
### Added
- Gutter **+** icon and an inline comment box (Enter submits, Shift+Enter adds a line).

## [0.1.0]
### Added
- Review comments in the diff viewer and MCP tools to list, reply to, resolve and dismiss them.
