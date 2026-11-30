---
id: 20261130-051204-string-literals-such-as-option-keys-are-not-searchable
status: open
category: indexing
reported: 2026-11-30T05:12:47+00:00
reporter-repo: /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
reporter-commit: 277b9ce
llm-context-version: 0.12.13 (main a3c71d5)
source: scenario evaluation (quality/llm-context-scenarios/run.py)
---

# string literals such as option keys are not searchable

## What the agent needed

Searching for an option key that appears only as a string literal returns nothing useful: `DATE_COMMAND_RULES` and `LOOP_LIMITS` are parsed in `backend/shared/evaluator/state/normalize-cl-options` and sent from `cl-viz.app.handlers.evaluation/build-eval-initial-vars`, but neither is in the top 10. Agents need this to trace a setting end to end, and today must fall back to grep.

## Evidence

quality/llm-context-scenarios/results/after-dispatch-fix/ (results.json, report.md) in the reporter repo; baseline in results/baseline/

## Reproduce

```bash
cd /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
llm-context query search "DATE_COMMAND_RULES" --format compact --limit 10
llm-context query search "LOOP_LIMITS" --format compact --limit 10
```

## Suggested fix

Index distinctive string literals and keywords that appear in a symbol body (e.g. ALL_CAPS keys, keywords) into the symbol's search text, or add a `query literals <text>` command.

## Fix checklist

- [ ] Reproduce with the commands above.
- [ ] Find the cause: indexing, ranking, missing command, or output format.
- [ ] Fix it on `fix/<slug>` (a worktree branched from `main`) with a regression test; run `clojure -M:test` and the release gate.
- [ ] Set `status: fixed` and add the fix commit below.
- [ ] Merge into `main` with `--no-ff` and push.
- [ ] Rebuild from `main`, reinstall into `~/.local/bin`, restart `llm-context.service`.
- [ ] Re-run `python3 quality/llm-context-scenarios/run.py` in the reporter repo and compare.
