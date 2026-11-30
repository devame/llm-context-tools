---
id: 20261130-051205-cljc-symbols-appear-twice-in-results-clj-and-cljs-platforms
status: open
category: output-format
reported: 2026-11-30T05:12:47+00:00
reporter-repo: /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
reporter-commit: 277b9ce
llm-context-version: 0.12.13 (main a3c71d5)
source: scenario evaluation (quality/llm-context-scenarios/run.py)
---

# cljc symbols appear twice in results (clj and cljs platforms)

## What the agent needed

Shared `.cljc` symbols are returned once per platform with the same qualified name, e.g. `cl-viz.export.graph-data/default-hidden-types` and `cl-viz.model.file-flow/ovr-file-ref` each take two of the top 10 slots. This halves effective precision for cljc-heavy code.

## Evidence

quality/llm-context-scenarios/results/after-dispatch-fix/ (results.json, report.md) in the reporter repo; baseline in results/baseline/

## Reproduce

```bash
cd /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
llm-context query search "which commands are hidden from the execution flow diagram" --format compact --limit 10
```

## Suggested fix

Collapse results with the same qualified name and file into one entry listing both platforms.

## Fix checklist

- [ ] Reproduce with the commands above.
- [ ] Find the cause: indexing, ranking, missing command, or output format.
- [ ] Fix it on `fix/<slug>` (a worktree branched from `main`) with a regression test; run `clojure -M:test` and the release gate.
- [ ] Set `status: fixed` and add the fix commit below.
- [ ] Merge into `main` with `--no-ff` and push.
- [ ] Rebuild from `main`, reinstall into `~/.local/bin`, restart `llm-context.service`.
- [ ] Re-run `python3 quality/llm-context-scenarios/run.py` in the reporter repo and compare.
