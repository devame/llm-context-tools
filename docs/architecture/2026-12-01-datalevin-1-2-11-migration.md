# Architecture Decision: Datalevin `1.2.11` Upgrade & Storage/Query Rearchitecture

- Date: 2026-12-01
- Status: Implemented
- Scope: `deps.edn`, `dependencies.edn`, schema format `5`, `store.clj`, `graph/read.clj`, `query.clj`, `global/merged_{view,query}.clj`

## Context

Upgrading `org.datalevin/datalevin-embedded` from `1.0.2` to `1.2.11` brought `dtlvnative 1.2.2` (DLMDB format v2, prepared-copy, projected EAV bindings), `DUPFIXED` AVE indexes, native KV cursor leak fixes, idle `> 1 MiB` direct-buffer release, concurrent scan sort-race fixes, compiled tx paths, and `1.2.x` query/FTS features (`prepare-q`, `prepare-pull`, `:db/noindex true`, native `:prefix` / `:fuzzy` `fulltext` queries).

However, benchmarking the drop-in `1.2.11` bump against the `1.0.2` baseline on `IBM-CL-Viz` (`4,333` semantic docs, `5,248` symbols, `67,298` entities) showed warm adversarial search latencies regressing past SLOs (`search-fts-only` `290 ms -> 321 ms` vs `300 ms` cap; `search-hybrid` `489 ms -> 577 ms` vs `500 ms` cap) because existing code executed chatty read patterns across Datalog:

1. Hundreds of thousands of cardinality-many `:symbol/search-grams` trigram datoms and unqueried wide text blobs (`:symbol/body-terms`, `:symbol/doc`, `:symbol/search-text`, etc.) inflated AVE indexes.
2. Each hybrid search performed repeated `d/q` parsing/planning, N+1 `d/entity` traversals (`adjacent-exact`), full `d/pull-many` reads (pulling `:symbol/body-terms` for 94+ reranker neighbor symbols), duplicate `symbols-by-ids` / `aggregates-for-symbols` round-trips across `merged_query.clj`, and repeated BM25F re-tokenization.

Notice why full-text search remains necessary even though all source is parsed as AST first (`clj-kondo` / Tree-sitter Janet): Datalevin AVE indexes store whole attribute values as single B-tree keys (fast for exact identifier lookup), whereas Datalevin `fulltext` builds an **inverted token-to-symbol BM25 index over AST-extracted fields**—turning multi-word lexical queries and rare exact identifier lookups (and `--mode fts-only` fallback) into fast inverted-index lookups.

## Decision

Rearchitect storage and read paths for Datalevin `1.2.11` on **graph format `5`** (`search-schema-version 4`) as feature branch `feat/datalevin-1-2-11-rearchitecture`:

1. **Lean Schema (`model/schema.clj`):**
   - Mark wide non-lookup text fields `:db/noindex true` (`:symbol/arglists`, `:symbol/signature`, `:symbol/doc`, `:symbol/literals`, `:symbol/body-terms`, `:symbol/search-text`, `:symbol/name-search-text`, `:aggregate/search-text`, `:source/snippet`, and semantic error fields) while keeping `:db/fulltext true` domains (`symbols`, `symbol-names`, `aggregates`).
   - Replace `:symbol/search-grams` with `:symbol/name-search-text` (`symbol-names` FTS domain) plus native Datalevin `1.2.8` `:prefix` and `:fuzzy` `fulltext` search in `query/lexical-candidates` (with a normalized substring fallback only when native prefix/fuzzy returns empty).
2. **Compatibility & Format Upgrade (`store.clj`):**
   - Preserve existing schemas when reopening pre-format-5 databases (`open-compatible-conn` avoids adding `:db/noindex` to non-empty legacy attributes, while adding `:symbol/name-search-text` and backfilling via batched `d/pull-many`).
   - Update `recover-legacy-full-replacement!` to archive pre-format-5 databases on `analyze --full` so rebuilt databases start cleanly with `:db/noindex true`.
3. **Prepared Reads & Per-Snapshot Caching (`graph/read.clj`, `global/merged_view.clj`):**
   - Maintain a 4-entry LRU per-`[store, max-tx, max-eid]` snapshot cache for `d/prepare-q`, `d/prepare-pull`, `:symbol-records`, `:field-tokens`, and realized `:aggregates-by-owner`.
   - Replace N+1 `d/entity` loops in `adjacent-exact` / `merged-adjacent-exact` with batched `prepared-q` queries.
   - Add slim `symbol-summaries-by-ids` for overlay `reranker-context-for-symbols`, and reuse lexical/base records and aggregate maps inside `merged_query/fuse-merged-search`.
