---
name: intellij-worktree
description: Discover, create and safely remove Git worktrees; open/reuse IntelliJ Platform projects, merge windows, close exact projects, or run project-scoped IDE actions.
compatibility: macOS; Worktree Lifecycle MCP plugin and connected JetBrains MCP server.
---

# IntelliJ worktrees

Use mounted MCP tools and their current schemas. Paths must be existing canonical absolute directories. Projects stay independent; never substitute Attach Project or a dummy project. Installation, configuration changes and restarts require separate authorization.

## Operations

- `worktree_discover(repository)` — local Git worktree inventory, including unopened and prunable worktrees; does not fetch or select a project.
- `worktree_create_preview` → `worktree_create` — supply an explicit repository, destination, branch and starting ref. Show the resolved preview and obtain approval before applying its confirmation token with identical options. Creation does not install dependencies or open the project.
- `worktree_remove_preview` → `worktree_remove` — preview exact directories and options, show affected files/branches and obtain explicit approval before applying the returned confirmation tokens. Cleanup requires fresh remote/merge evidence; closed-unmerged cleanup, local branch deletion and discarding local changes require explicit opt-in. Never infer deletion permission from a cleanup candidate or bypass main, locked or open-project blockers. Changed state requires a fresh preview and approval.
- `worktree_status()` — open-project inventory. Track pre-existing/shared versus task-opened projects in task context.
- `worktree_open(directory, merge=false, targetDirectory?)` — open or reuse; no duplicate to activate a tab. For open+merge use `merge=true`, not two separate calls.
- `worktree_merge(targetDirectory?)` — explicitly authorized **Merge All eligible windows**, not a selected pair. Target defaults to the last-active IDE project captured before opening; explicit target must already be open. Reuse still honors merge. Open+merge without a prior target only opens; standalone merge with nothing to combine is a no-op. A disappearing target leaves the new project open without choosing a replacement.
- `worktree_close(directory)` — close only the exact authorized project, preserving save/process/veto safeguards. At task end ask before closing task-opened projects; disclose pre-existing/shared/unknown ownership and leave them open without informed consent. Never quit the IDE as cleanup.
- `worktree_search_actions(query, directory, limit=50, filePath?)` — find exact IDs by case-insensitive name/ID substring. Returns name, enabled status and an unavailable `reason` in the same context as execution. Includes disabled actions, excludes groups; narrow the query if `truncated`. `disabled` / `hidden` do not establish a missing editor, selection or indexing requirement. Update/dispatch failures and rejections are reported separately; never infer more detail than the IDE supplies. A `modal_dialog` reason requires interactive dismissal, not a forced retry. Availability is a snapshot, not authorization to execute.
- `worktree_action(actionId, directory, filePath?)` — exact registered action in that project's context. Optional absolute or project-relative `filePath` selects the context of an already-open text editor in that project, including its existing caret and selection, without selecting its tab. Files outside the canonical project directory, binary files and escaping symlinks return `invalid_file`; unopened text files return `file_not_open`. Neither tool falls back to the focused file, and omitting `filePath` supplies only project/window context. Action-specific authorization applies; disabled/indexing/modal/context failures are not grounds to redirect. `dispatched` does not mean async completion; actions may change focus or show prompts.

Host `projectPath` must name an **already-open** project, not merely an existing checkout. For `worktree_open`, route through a known open project and pass the new checkout as `directory`; routing does not select a merge target. If routing fails before execution, use an open project returned by the error without asking the user; change only `projectPath`, never the requested operation's target. Never redirect project-scoped work to another project or invent a projectless route.

## Bootstrap only when needed

Use the plugin when reachable. Otherwise inspect the running IDE: with open projects, diagnose connectivity; if stopped or projectless, launch the real requested directory **once** via `computer.apps.open(directory, {app: "/Users/<USER>/Applications/WebStorm.app"})` (discover the app path on other machines).

Retry only read-only mounted status/project discovery: maximum 60 seconds, 2-second cadence, each call bounded by remaining time. If calls cannot be bounded, stop. A process, responding transport or tool list alone is insufficient: the intended project must be routable; missing tools indicate installation/discovery trouble. Indexing/modality can still disable actions. On timeout, report the failed stage and continue feasible work outside the IDE. No guessed endpoints, duplicate launches, UI-scripted lifecycle fallback, forced restarts, lock deletion or security bypasses.

Bootstrap loses the pre-launch default merge target: preserve a known explicit target, otherwise open only and obtain a target before separately merging.

## Outcomes and limitations

Trust tool outcomes; do not add routine verification calls. After a mutation timeout, reconcile state read-only before any retry; if unknowable, report unknown and ask. Transport loss is not successful closure; pending/veto is not success. Verify an asynchronous action's relevant effect before claiming completion.

Fullscreen/Spaces merge is best-effort: later restoration may change selection/geometry even after immediate success. Respect unavailable results; no forced merge, arbitrary sleeps or blind retries. Merge only when requested.
