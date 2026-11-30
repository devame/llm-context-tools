---
id: 20261130-051201-context-intent-misses-symbols-that-query-search-ranks-in-the
status: fixed
category: ranking
reported: 2026-11-30T05:12:47+00:00
reporter-repo: /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
reporter-commit: 277b9ce
llm-context-version: 0.12.13 (main a3c71d5)
source: scenario evaluation (quality/llm-context-scenarios/run.py)
---

# context --intent misses symbols that query search ranks in the top 10

## What the agent needed

On the 48 graded queries, `query search` puts a relevant symbol in the top 10 for 75% of queries, but the `context --intent ... --max-tokens 1200` packet contains one for only 44%. For 16 queries search finds it and the packet does not. Seed selection or packing drops good search hits (often in favour of a container or a test).

## Evidence

quality/llm-context-scenarios/results/after-dispatch-fix/ (results.json, report.md) in the reporter repo; baseline in results/baseline/

## Reproduce

```bash
cd /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
llm-context context --intent "Which dispatcher returns the full evaluation result for a selected source language?" --max-tokens 1200
llm-context query search "Which dispatcher returns the full evaluation result for a selected source language?" --format compact --limit 10
```

## Suggested fix

Seed the packet from the same fused ranking as `query search` (top-k), and make sure a top-3 search hit is always included before neighbours or containers.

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
- Summary: Guarded `:complete-aggregate` qualification under `:advisory-shape :set` (`rank <= 10` and direct query-term overlap) with fallback to `:canonical-definition` when no aggregate qualifies, preferred relevant+structural candidates and rank-filled `select-seeds` up to `:max-seeds` (`intent.clj`), added `:seed-index` tie-breaking in `context/queue-comparator` & `traverse`, collapsed `.cljc` platforms before seed selection, and retained compact `:alternatives` (`## Other matches`) at compaction level 1 (`context.clj`).
