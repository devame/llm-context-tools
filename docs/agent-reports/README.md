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
