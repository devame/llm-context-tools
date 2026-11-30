---
id: 20261130-051206-each-cli-query-takes-about-4-s
status: fixed
category: performance
reported: 2026-11-30T05:12:47+00:00
reporter-repo: /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
reporter-commit: 277b9ce
llm-context-version: 0.12.13 (main a3c71d5)
source: scenario evaluation (quality/llm-context-scenarios/run.py)
---

# each CLI query takes about 4 s

## What the agent needed

Median latency per `llm-context query search` or `context` call is ~4.0 s (p50 over 69 queries), while the daemon reports retrieval latency of 100-300 ms. Most of the time is JVM start-up of the CLI client. Agents make many calls per task, so this pushes them back to grep.

## Evidence

quality/llm-context-scenarios/results/after-dispatch-fix/ (results.json, report.md) in the reporter repo; baseline in results/baseline/

## Reproduce

```bash
cd /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
llm-context query search "where are statements dispatched" --format compact --limit 3
```

## Suggested fix

Ship a thin client (native-image, or a small shell/Python client speaking the socket protocol) so the CLI does not start a JVM per call.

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
- Summary: Added `:op :cli-fast` in-process CLI dispatch over the Unix daemon socket (`global/server.clj`, `cli.clj/run-captured-in-process`) and a Python 3 Unix-socket fast-path launcher in `bin/llm-context` and `install.sh` (validating protocol v2, pid liveness, jar mtime vs daemon `started-at`, read-only allowlist, and falling back to JVM seamlessly).
