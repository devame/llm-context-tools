---
id: 20261130-051200-coverage-first-lexical-ranking-demotes-precise-fts-hits-on-s
status: fixed
category: ranking
reported: 2026-11-30T05:12:47+00:00
reporter-repo: /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
reporter-commit: 277b9ce
llm-context-version: 0.12.13 (main a3c71d5)
source: scenario evaluation (quality/llm-context-scenarios/run.py)
---

# coverage-first lexical ranking demotes precise FTS hits on some natural-language queries

## What the agent needed

After `3425ee5` (term-coverage ranking) overall MRR rose 0.12 -> 0.42, but four graded queries got worse:

| query id | before | after |
| --- | --- | --- |
| :janet/parse-invocation | 2 | miss |
| :file-flow/query-override-parameters | 3 | miss |
| :janet/evaluate-language-result | 1 | 5 |
| :janet/resolve-command-parameters | 4 | 10 |

Coverage is used as a strict sort key ahead of the Datalevin score, and every term counts equally. Symbols whose *names* contain several generic query words (`filter-invocation-for-runid`, `update-program-invocation!`) now beat the symbol whose docstring answers the question.

## Evidence

quality/llm-context-scenarios/results/after-dispatch-fix/ (results.json, report.md) in the reporter repo; baseline in results/baseline/

## Reproduce

```bash
cd /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
llm-context query search "Where is a program invocation string decoded into argument mappings?" --format compact --limit 10
llm-context query search "Which browser database query finds file-override parameter references?" --format compact --limit 10
```

## Suggested fix

Blend coverage with the FTS score instead of sorting lexicographically; weight terms by IDF so generic words (program, command, parameter) count less; consider weighting doc matches against name matches. Keep the dispatcher regression test passing.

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
- Summary: Replaced strict coverage-first sort with IDF-weighted term coverage (`llm-context.lexical/term-idf-weights`, `weighted-coverage`) blended (`0.65 wcov + 0.35 norm-fts`) with Datalevin FTS score, extracted Janet docstrings/signatures/arglists and literals into searchable fields and semantic document headers (`analysis/janet.clj`, `semantic/document.clj`), damped coarse `:symbol.kind/namespace`/`:symbol.kind/module` containers (`0.85x`) on multi-word non-exact queries, and lowered `rrf-k` from `60.0` to `12.0` (`semantic/hybrid.clj`, `query.clj`, `global/merged_query.clj`).
