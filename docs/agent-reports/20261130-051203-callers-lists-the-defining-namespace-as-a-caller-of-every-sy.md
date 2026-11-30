---
id: 20261130-051203-callers-lists-the-defining-namespace-as-a-caller-of-every-sy
status: fixed
category: output-format
reported: 2026-11-30T05:12:47+00:00
reporter-repo: /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
reporter-commit: 277b9ce
llm-context-version: 0.12.13 (main a3c71d5)
source: scenario evaluation (quality/llm-context-scenarios/run.py)
---

# callers lists the defining namespace as a caller of every symbol

## What the agent needed

Every `query callers` result includes the symbol's own namespace/module with evidence `clj-kondo-definition` (e.g. `cl-viz.app.eval-log` for `capture-and-append!`). It is a containment edge, not a call, and adds noise to every callers list (5 of 5 scenario targets).

## Evidence

quality/llm-context-scenarios/results/after-dispatch-fix/ (results.json, report.md) in the reporter repo; baseline in results/baseline/

## Reproduce

```bash
cd /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
llm-context query find-symbol capture-and-append! --format compact --limit 1
llm-context query callers <symbol-id-from-above> --format compact --limit 20
```

## Suggested fix

Exclude `:edge.kind/contains` / definition evidence from callers (or show it separately as `defined-in`).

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
- Summary: Excluded `:edge.kind/contains` edges from `query/callers` (`query.clj`) and overlay caller edges (`global/merged_query.clj`).
