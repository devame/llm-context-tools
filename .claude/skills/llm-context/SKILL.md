---
name: llm-context
description: Use the Datalevin semantic graph to build focused code context.
---

# Using llm-context

Run `llm-context query search "<intent>"` or `llm-context context --intent "<intent>"` directly from any checkout or worktree. The user-level global daemon auto-starts transparently, shares the base-commit Datalevin + LateOn index across clones of the repository, and isolates branch and uncommitted edits in a per-workspace delta overlay. Use `llm-context query find-symbol|callers|callees|trace|effects|unresolved` for exact graph facts, and inspect referenced source locations when implementation detail is needed.
