# Semantic graph model

Graph format 5 defines the canonical, provenance-bearing schema shared by base
Datalevin stores, workspace overlays, Datalog queries, and exports.

## Canonical entities

- Files identify project-relative supported sources with SHA-256 content hashes
  and semantic fingerprints.
- Symbols use stable platform/file/qualified-name/kind identities. Moving a
  definition within a file preserves its ID.
- Persistent symbols declare scope, source role (`:production` or `:test`), and
  `:symbol/indexable?` for semantic document selection.
- Edges require an exact in-project symbol or topic target, resolution
  `:resolution/exact`, confidence `1.0`, analyzer evidence, and source ranges.
- References record external, dynamic, ambiguous, or unresolved observations
  and cannot participate in graph traversal.
- Topics identify literal re-frame events, subscriptions, effects, coeffects, and
  application-state keys without inventing fake direct calls.
- Effects derive strictly from resolved qualified APIs with evidence.
- Aggregates and Memberships capture safe top-level literal collections without
  evaluating project code, distinguishing `:complete` vs `:partial` extraction.
- Structural adapters pair 1-based line/column coordinates with 0-based UTF-8
  byte ranges.

CLJ and CLJS realms of a `.cljc` definition maintain distinct platform-aware
identities internally while CLI displays support platform collapsing.

## Storage, format 5, and compatibility

Graph format 5 uses Datalevin `1.2.11` `:db/noindex true` on wide non-lookup
text attributes (docs, snippets, search blobs) and uses the native `symbol-names`
full-text index instead of per-character trigram datoms. Semantic documents use
contract v5 (`llm-context-v5`), enriching each indexable symbol with owning
aggregates, module docs, production callers, and callee summaries.

Normal queries fail closed against incompatible graph formats until
`llm-context analyze` (or `analyze --full`) rebuilds the derived database cleanly
into format 5. Source files and `llm-context.edn` are never modified.
