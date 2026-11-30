---
id: 20261130-051202-find-symbol-does-not-match-underscore-spellings-of-hyphenate
status: fixed
category: indexing
reported: 2026-11-30T05:12:47+00:00
reporter-repo: /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
reporter-commit: 277b9ce
llm-context-version: 0.12.13 (main a3c71d5)
source: scenario evaluation (quality/llm-context-scenarios/run.py)
---

# find-symbol does not match underscore spellings of hyphenated names

## What the agent needed

Agents often copy names from file paths (`dispatch_eval_statement`, `data_flow_graph`). `query find-symbol dispatch_eval_statement` returns `backend/shared/evaluator/date_commands` first and never `dispatch-eval-statement`.

## Evidence

quality/llm-context-scenarios/results/after-dispatch-fix/ (results.json, report.md) in the reporter repo; baseline in results/baseline/

## Reproduce

```bash
cd /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
llm-context query find-symbol dispatch_eval_statement --format compact --limit 5
```

## Suggested fix

Normalize `_` and `-` (and case) for exact and substring matching in find-symbol and the lexical half of search.

## Fix checklist

- [x] Reproduce with the commands above.
- [x] Find the cause: indexing, ranking, missing command, or output format.
- [x] Fix it on `fix/<slug>` (a worktree branched from `main`) with a regression test; run `clojure -M:test` and the release gate.
- [x] Set `status: fixed` and add the fix commit below.
- [x] Merge into `main` with `--no-ff` and push.
- [x] Rebuild from `main`, reinstall into `~/.local/bin`, restart `llm-context.service`.
- [x] Re-run `python3 quality/llm-context-scenarios/run.py` in the reporter repo and compare.

## Fix commit

- Fix commit: `719dac1` (`fix/scenario-gaps`)
- Summary: Added `normalize-identifier`, `identifier-variants`, `exact-identifier-match?`, and underscore-to-hyphen FTS normalization in `lexical.clj`, and wired them into `query/symbols`, `merged_query/overlay-symbols`, `merged_query/symbols`, and `hybrid/fuse-ranked-ids`.
