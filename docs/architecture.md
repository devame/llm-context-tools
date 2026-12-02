# Architecture and tradeoffs

## Runtime shape

```text
Clojure files ─> embedded clj-kondo ─┐
Janet files  ─> parser + resolver ───┼─> exact facts/references ─> Datalevin (Format 5)
selected EDN ─> data facts ──────────┘                              │
                         ┌───────────────────────────────────────────┤
                         ├─> Datalog queries & bounded traversal
                         ├─> base snapshot + per-worktree overlays
                         ├─> durable LateOn indexing + overlay MaxSim delta
                         └─> deterministic exports (EDN / JSON / JSONL / MD)
```

Clj-kondo runs once over the explicit Clojure-family source set using its own
cache, with no build classpath or macro execution. Janet uses a two-pass
Tree-sitter analyzer aligned with the pinned Janet 1.41.2 catalog.

Analyzer adapters emit final exact edges (`:resolution/exact`, confidence `1.0`)
and classified diagnostic `reference` records. External, dynamic, ambiguous, and
unresolved references never become traversable graph edges.

## Global daemon and Datalevin execution

A single user-level global daemon owns repository stores under the user data
directory (`llm-context.global`):

- Shared base snapshots are keyed by canonical repository ID and target base SHA.
- Per-workspace overlays track only dirty/added/deleted files relative to the base
  snapshot and merge transparently through `OverlayReadable` views.
- Delta semantic search reuses base LateOn hashes for untouched symbols and
  scores changed overlay chunks on demand via ColBERT MaxSim.
- Clients connect over owner-only Unix domain sockets on Linux/macOS or
  authenticated loopback TCP on Windows.
- `--no-service` runs directly in-process against project-local `.llm-context/db`
  for CI or standalone invocations.

Datalevin acts as the query and state engine:
- Filters, joins, ordering, limits, and full-text search stay in Datalog.
- Incremental file updates, deletions, dirty markers, and semantic worker leases
  are transactional CAS operations.
- Malformed or conflicting snapshots fail closed before transaction commit.

## Gains

- One Clojure data vocabulary spans analyzer snapshots, Datalevin schema,
  merged base/overlay views, Datalog queries, context packets, and exports.
- Exact-edge invariants make reverse traversal and context paths deterministic
  across multi-worktree edits.
- Embedded FTS remains fast and dependency-free whenever semantic sidecars are
  stopped or absent.

## Costs

- Intentionally focused on Clojure, ClojureScript, CLJC, Janet, and selected
  project EDN files.
- Requires JDK 23+ and platform native Janet Tree-sitter libraries.
- Source-first clj-kondo analysis cannot see dynamically macro-generated vars;
  dynamic calls stay diagnostic rather than speculative edges.
- Local LateOn semantic indexing requires `next-plaid-api` and model artifacts
  when hybrid retrieval is enabled.
