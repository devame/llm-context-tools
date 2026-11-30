---
id: 20261130-034030-needed-the-cl-statement-dispatcher-dispatch-eval-statement-i
status: fixed
category: ranking
reported: 2026-11-30T03:40:30+00:00
reporter-repo: /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
reporter-commit: a1f8d0b
llm-context-version: 0.12.13
---

# needed the CL statement dispatcher (dispatch-eval-statement-impl); query search ranked overlay date_commands symbols first and omitted it from the top 10, and context --intent returned unrelated mmrun stub-keys

## What the agent needed

needed the CL statement dispatcher (dispatch-eval-statement-impl); query search ranked overlay date_commands symbols first and omitted it from the top 10, and context --intent returned unrelated mmrun stub-keys

## Fallback the agent had to use

```bash
grep -n "defn dispatch-eval-statement" backend/shared/evaluator/statements.janet # llm-context-gap[ranking]: needed the CL statement dispatcher (dispatch-eval-statement-impl); query search ranked overlay date_commands symbols first and omitted it from the top 10, and context --intent returned unrelated mmrun stub-keys
```

## llm-context calls before the fallback

1. `llm-context query search "where are statements dispatched" --source-preference production --format compact --limit 10; llm-context context --intent "which function dispatches each CL statement type to its evaluator" --source-preference production --max-tokens 1200 | sed -n '/## Symbols/,/## Topics/p' | grep -o '`[^`]*` — [a-z]*' | head -6`

   ```text
   1. backend/shared/evaluator/date_commands/keyword-params  backend/shared/evaluator/date_commands.janet:25  [function/janet]  symbol:be76c5ff51157779a69066685a3b6bc1  (fts+lateon, production)
   2. backend/shared/evaluator/date_commands/matching-rule  backend/shared/evaluator/date_commands.janet:38  [function/janet]  symbol:311d244a9773430e2ac0c590f5a0caa2  (fts+lateon, production)
   3. backend/shared/evaluator/date_commands  backend/shared/evaluator/date_commands.janet:1  [module/janet]  symbol:83c748e3ced4d21e6a40809b4fcc4d27  (fts+lateon, production)
   4. backend/shared/evaluator/statements/any-var-indeterminate?  backend/shared/evaluator/statements.janet:47  [variable/janet]  symbol:a092e35de1304e693b846a4d7606173c  (fts+lateon, production)
   5. backend/shared/evaluator/scope_control/run-scope-impl  backend/shared/evaluator/scope_control.janet:75  [function/janet]  symbol:235ff39c9fbdc195157f1ca42c81d443  (fts+lateon, production)
   6. backend/shared/evaluator/external_commands  backend/shared/evaluator/external_commands.janet:1  [module/janet]  symbol:2a0ad18f2e305f7df25105f7a402ac6d  (fts+lateon, production)
   7. backend/shared/evaluator/date_commands/node-text  backend/shared/evaluator/date_commands.janet:19  [function/janet]  symbol:422f5b8fc96340beb6266042bb3e7bf0  (fts+lateon, production)
   8. backend/shared/evaluator/external_commands/eval-generic-command  backend/shared/evaluator/external_commands.janet:362  [function/janet]  symbol:b35bf47e461c7f3407f937b02d30e172  (fts+lateon, production)
   9. backend/shared/evaluator/scope_control  backend/shared/evaluator/scope_control.janet:1  [module/janet]  symbol:5ee8ddc88cb3906cfae8995624a7f9ea  (fts+lateon, production)
   10. backend/shared/evaluator/statements  backend/shared/evaluator/statements.janet:1  [module/janet]  symbol:40eaec42f2c2914b6503d0c5e927f2cc  (fts+lateon, production)
   # showing 10 of 125 results
   `cl-viz.app.handlers.mmrun/stub-keys` — variable
   ```
2. `cd /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz && llm-context query search "where are statements dispatched" --source-preference production --format compact --limit 10; llm-context context --intent "which function dispatches each CL statement type to its evaluator" --source-preference production --max-tokens 1200 | sed -n '/## Symbols/,/## Topics/p' | grep -o '`[^`]*` — [a-z]*' | head -6`

   ```text
   1. backend/shared/evaluator/date_commands/keyword-params  backend/shared/evaluator/date_commands.janet:25  [function/janet]  symbol:be76c5ff51157779a69066685a3b6bc1  (fts+lateon, production)
   2. backend/shared/evaluator/date_commands/matching-rule  backend/shared/evaluator/date_commands.janet:38  [function/janet]  symbol:311d244a9773430e2ac0c590f5a0caa2  (fts+lateon, production)
   3. backend/shared/evaluator/date_commands  backend/shared/evaluator/date_commands.janet:1  [module/janet]  symbol:83c748e3ced4d21e6a40809b4fcc4d27  (fts+lateon, production)
   4. backend/shared/evaluator/statements/any-var-indeterminate?  backend/shared/evaluator/statements.janet:47  [variable/janet]  symbol:a092e35de1304e693b846a4d7606173c  (fts+lateon, production)
   5. backend/shared/evaluator/scope_control/run-scope-impl  backend/shared/evaluator/scope_control.janet:75  [function/janet]  symbol:235ff39c9fbdc195157f1ca42c81d443  (fts+lateon, production)
   6. backend/shared/evaluator/external_commands  backend/shared/evaluator/external_commands.janet:1  [module/janet]  symbol:2a0ad18f2e305f7df25105f7a402ac6d  (fts+lateon, production)
   7. backend/shared/evaluator/date_commands/node-text  backend/shared/evaluator/date_commands.janet:19  [function/janet]  symbol:422f5b8fc96340beb6266042bb3e7bf0  (fts+lateon, production)
   8. backend/shared/evaluator/external_commands/eval-generic-command  backend/shared/evaluator/external_commands.janet:362  [function/janet]  symbol:b35bf47e461c7f3407f937b02d30e172  (fts+lateon, production)
   9. backend/shared/evaluator/scope_control  backend/shared/evaluator/scope_control.janet:1  [module/janet]  symbol:5ee8ddc88cb3906cfae8995624a7f9ea  (fts+lateon, production)
   10. backend/shared/evaluator/statements  backend/shared/evaluator/statements.janet:1  [module/janet]  symbol:40eaec42f2c2914b6503d0c5e927f2cc  (fts+lateon, production)
   # showing 10 of 125 results
   `cl-viz.app.handlers.mmrun/stub-keys` — variable
   ```
3. `grep -n "defn dispatch-eval-statement" backend/shared/evaluator/statements.janet # llm-context-gap[ranking]: needed the CL statement dispatcher (dispatch-eval-statement-impl); query search ranked overlay date_commands symbols first and omitted it from the top 10, and context --intent returned unrelated mmrun stub-keys`

   ```text
   389:(defn dispatch-eval-statement-impl [state stmt]
   549:(defn dispatch-eval-statement [state stmt]
   ```
4. `cd /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz && grep -n "defn dispatch-eval-statement" backend/shared/evaluator/statements.janet # llm-context-gap[ranking]: needed the CL statement dispatcher (dispatch-eval-statement-impl); query search ranked overlay date_commands symbols first and omitted it from the top 10, and context --intent returned unrelated mmrun stub-keys`

   ```text
   389:(defn dispatch-eval-statement-impl [state stmt]
   549:(defn dispatch-eval-statement [state stmt]
   ```
5. `ls -la /home/devame/intent/workspaces/flow-design/llm-context-tools/.git | head -2; cd /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz && python3 - <<'EOF'
p='scripts/hooks/guard-source-grep.py'
s=open(p).read()
def rep(old,new):
    global s
    assert s.count(old)==1,old[:60]; s=s.replace(old,new)
rep('''    if not os.path.isdir(os.path.join(repo, ".git")):
        return None, f"llm-context repo not found at {repo}; set LLM_CONTEXT_REPO"''','''    code, _ = run(["git", "rev-parse", "--git-dir"], cwd=repo)
    if code != 0:
        return None, f"llm-context repo not found at {repo}; set LLM_CONTEXT_REPO"''')
rep('''def gap_context(where, repo):
    return (
        f"llm-context gap recorded: {where}. The grep is allowed for this step. "''','''def gap_context(rel, where, repo):
    if rel is None:
        return (f"llm-context gap NOT filed: {where}. The grep is allowed for this step. "
                "Tell the user the report could not be written, and include the gap "
                "(what you needed and what llm-context returned) in your reply.")
    return (
        f"llm-context gap recorded: {where}. The grep is allowed for this step. "''')
rep('''            _, where = file_gap_report(payload, command, category, summary)
            repo = os.environ.get("LLM_CONTEXT_REPO") or DEFAULT_LLM_CONTEXT_REPO
            json.dump({"hookSpecificOutput": {
                "hookEventName": "PreToolUse",
                "additionalContext": gap_context(where, repo)}}, sys.stdout)''','''            rel, where = file_gap_report(payload, command, category, summary)
            repo = os.environ.get("LLM_CONTEXT_REPO") or DEFAULT_LLM_CONTEXT_REPO
            json.dump({"hookSpecificOutput": {
                "hookEventName": "PreToolUse",
                "additionalContext": gap_context(rel, where, repo)}}, sys.stdout)''')
open(p,'w').write(s)
EOF
echo ok`

   ```text
   -rw-r--r-- 1 devame devame 74 Nov 28 06:40 /home/devame/intent/workspaces/flow-design/llm-context-tools/.git
   ok
   ```
6. `grep -n "defn dispatch-eval-statement" backend/shared/evaluator/statements.janet # llm-context-gap[ranking]: needed the CL statement dispatcher (dispatch-eval-statement-impl); query search ranked overlay date_commands symbols first and omitted it from the top 10, and context --intent returned unrelated mmrun stub-keys`

   ```text
   (no output captured)
   ```

## Reproduce

```bash
cd /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz
llm-context query search "where are statements dispatched" --source-preference production --format compact --limit 10; llm-context context --intent "which function dispatches each CL statement type to its evaluator" --source-preference production --max-tokens 1200 | sed -n '/## Symbols/,/## Topics/p' | grep -o '`[^`]*` — [a-z]*' | head -6
cd /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz && llm-context query search "where are statements dispatched" --source-preference production --format compact --limit 10; llm-context context --intent "which function dispatches each CL statement type to its evaluator" --source-preference production --max-tokens 1200 | sed -n '/## Symbols/,/## Topics/p' | grep -o '`[^`]*` — [a-z]*' | head -6
grep -n "defn dispatch-eval-statement" backend/shared/evaluator/statements.janet # llm-context-gap[ranking]: needed the CL statement dispatcher (dispatch-eval-statement-impl); query search ranked overlay date_commands symbols first and omitted it from the top 10, and context --intent returned unrelated mmrun stub-keys
cd /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz && grep -n "defn dispatch-eval-statement" backend/shared/evaluator/statements.janet # llm-context-gap[ranking]: needed the CL statement dispatcher (dispatch-eval-statement-impl); query search ranked overlay date_commands symbols first and omitted it from the top 10, and context --intent returned unrelated mmrun stub-keys
ls -la /home/devame/intent/workspaces/flow-design/llm-context-tools/.git | head -2; cd /home/devame/intent/workspaces/cpyf-cpyfrmstmf/ibm-cl-viz && python3 - <<'EOF'
p='scripts/hooks/guard-source-grep.py'
s=open(p).read()
def rep(old,new):
    global s
    assert s.count(old)==1,old[:60]; s=s.replace(old,new)
rep('''    if not os.path.isdir(os.path.join(repo, ".git")):
        return None, f"llm-context repo not found at {repo}; set LLM_CONTEXT_REPO"''','''    code, _ = run(["git", "rev-parse", "--git-dir"], cwd=repo)
    if code != 0:
        return None, f"llm-context repo not found at {repo}; set LLM_CONTEXT_REPO"''')
rep('''def gap_context(where, repo):
    return (
        f"llm-context gap recorded: {where}. The grep is allowed for this step. "''','''def gap_context(rel, where, repo):
    if rel is None:
        return (f"llm-context gap NOT filed: {where}. The grep is allowed for this step. "
                "Tell the user the report could not be written, and include the gap "
                "(what you needed and what llm-context returned) in your reply.")
    return (
        f"llm-context gap recorded: {where}. The grep is allowed for this step. "''')
rep('''            _, where = file_gap_report(payload, command, category, summary)
            repo = os.environ.get("LLM_CONTEXT_REPO") or DEFAULT_LLM_CONTEXT_REPO
            json.dump({"hookSpecificOutput": {
                "hookEventName": "PreToolUse",
                "additionalContext": gap_context(where, repo)}}, sys.stdout)''','''            rel, where = file_gap_report(payload, command, category, summary)
            repo = os.environ.get("LLM_CONTEXT_REPO") or DEFAULT_LLM_CONTEXT_REPO
            json.dump({"hookSpecificOutput": {
                "hookEventName": "PreToolUse",
                "additionalContext": gap_context(rel, where, repo)}}, sys.stdout)''')
open(p,'w').write(s)
EOF
echo ok
grep -n "defn dispatch-eval-statement" backend/shared/evaluator/statements.janet # llm-context-gap[ranking]: needed the CL statement dispatcher (dispatch-eval-statement-impl); query search ranked overlay date_commands symbols first and omitted it from the top 10, and context --intent returned unrelated mmrun stub-keys
```

## Fix checklist

- [x] Reproduce with the commands above.
- [x] Find the cause: indexing, ranking, missing command, or output format.
- [x] Fix it and add a regression test.
- [x] Set `status: fixed` and add the fix commit below.

## Fix

- Fixed in `3425ee5` (fix/dispatch-ranking): stemmed FTS query expansion and term-coverage ranking for base and overlay lexical hits. Regression test: `natural-language-query-ranks-the-dispatcher-over-alphabetical-ties`.

## Occurrences

- 2026-11-30T03:40:30+00:00: grep -n "defn dispatch-eval-statement" backend/shared/evaluator/statements.janet # llm-context-gap[ranking]: needed the CL statement dispatcher (dispatch-eval-s
