# Agent gap reports

Coding agents in repositories that use llm-context file a report here when
llm-context cannot answer a discovery question and they have to fall back to
`grep`/`rg`. Each report is a lead for a fix in this repo.

## How reports are created

A `PreToolUse` hook in the consuming repo (for IBM-CL-Viz:
`scripts/hooks/guard-source-grep.py`) blocks greps of indexed source folders.
An agent that has tried llm-context and failed adds a marker to the grep:

```bash
grep -n "..." path/to/file  # llm-context-gap[<category>]: <what was needed; what llm-context returned>
```

The hook lets the grep run, writes `<timestamp>-<slug>.md` here, and commits
only that file. A repeat of the same gap adds a line under **Occurrences**.

## Report format

- Front matter: `id`, `status` (`open` | `fixed` | `wontfix`), `category`
  (`ranking`, `indexing`, `missing-command`, `output-format`, `crash`, `stale`,
  or `retrieval-gap`), report time, reporter repo and commit, llm-context
  version.
- **What the agent needed**: the marker text.
- **Fallback**: the exact grep the agent ran.
- **llm-context calls before the fallback**: the last commands from the
  agent's session with the first lines of their output.
- **Reproduce**: the same commands, runnable from the reporter repo.
- **Fix checklist**: reproduce, find the cause, fix with a regression test,
  then set `status: fixed` and record the fix commit.

## Fixing a report

Every fix starts from `main`. Reports are committed in the `main` worktree, so
they are on `main`.

1. Branch from `main` in a separate worktree:
   `git pull --ff-only && git worktree add ../llm-context-tools-fix-<slug> -b fix/<slug> main`.
2. Fix, add a regression test, run `clojure -M:test` and
   `clojure -T:build dist && bash scripts/verify-release-quality.sh`.
3. Set the report's `status: fixed` with the fix commit.
4. In the `main` worktree, `git merge --no-ff fix/<slug>`, remove the fix
   worktree, then `git push origin main`.
5. Rebuild from `main`, install `dist/llm-context.jar` and
   `dist/USER-GUIDE.md` into `~/.local/bin` (copy to a temp name, then `mv`),
   and run `systemctl --user restart llm-context.service`.
6. Confirm with `llm-context version`, `llm-context doctor` and the report's
   repro commands.
