# Architecture Decision: Datalevin `1.2.11` Upgrade & Storage/Query Rearchitecture

- Date: 2026-12-01
- Status: Implemented
- Scope: `deps.edn`, `dependencies.edn`, schema format `5`, `store.clj`, `graph/read.clj`, `query.clj`, `semantic/document.clj`, `global/merged_{view,query}.clj`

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
2. **Compatibility & Format Upgrade (`store.clj`, `semantic/document.clj`):**
   - Preserve existing schemas when reopening pre-format-5 databases (`open-compatible-conn` avoids adding `:db/noindex` to non-empty legacy attributes, reopens the connection when registering a new `:db/fulltext` domain so `init-store-domains` instantiates its `ISearchEngine`, and backfills `:symbol/name-search-text` via batched `d/pull-many`).
   - Avoid triple-clause reads on `:db/noindex true` attributes inside Datalog `:where` bodies (`module-doc-for-file` uses `(get-else $ ?s :symbol/doc "")` because Datalevin `1.2.11`'s optimizer calls `DB._count` even on entity-bound noindex triple clauses).
   - Update `recover-legacy-full-replacement!` to archive pre-format-5 databases on `analyze --full` so rebuilt databases start cleanly with `:db/noindex true`.
3. **Prepared Reads & Per-Snapshot Caching (`graph/read.clj`, `global/merged_view.clj`):**
   - Maintain a 4-entry LRU per-`[store, max-tx, max-eid]` snapshot cache for `d/prepare-q`, `d/prepare-pull`, `:symbol-records`, `:field-tokens`, and realized `:aggregates-by-owner`.
   - Replace N+1 `d/entity` loops in `adjacent-exact` / `merged-adjacent-exact` with batched `prepared-q` queries.
   - Add slim `symbol-summaries-by-ids` for overlay `reranker-context-for-symbols`, and reuse lexical/base records and aggregate maps inside `merged_query/fuse-merged-search`.

## Verification & Results

- **Dependency, Unit & Release Checks (commit `54df878`):**
  - `clojure -M script/verify-dependencies.clj`: passed.
  - `clojure -M:test`: `508` tests, `2,505` assertions, `0` failures, `0` errors.
  - `scripts/verify-release-quality.sh`: `Release quality gate passed for llm-context 0.12.13, graph format 5`.
- **Database Migration & On-Disk Size:**
  - `IBM-CL-Viz` base `data.mdb` (`remote-a5426e7ffc1d35de`, base `434985f593037fa0b0057f02c09d20fcf33bf93b`, `VERSION = 1.2.11`):
    - Datalevin `1.0.2` (graph format `4`): `137,265,152` bytes
    - Datalevin `1.2.11` drop-in (graph format `4`): `126,963,712` bytes
    - Datalevin `1.2.11` rearchitected (graph format `5`): `97,320,960` bytes (`-23.3%` vs drop-in `1.2.11`, `-29.1%` vs `1.0.2`)
  - Rebuilt format-5 `IBM-CL-Viz` database preserved all `4,333` `:semantic.indexed/*` records (`4,327` unchanged on reconcile + `6` processed) -> `4333/4333 documents indexed; 0 pending, 0 leased, 0 failed, 0 dirty; semantic documents: complete`.
  - `llm-context-tools/.llm-context/db` full format-5 rebuild (`182` files, `52,977` entities, `VERSION = 1.2.11`): `75,128,832` bytes (recovered cleanly via archive-before-rebuild).
- **Live Warm Benchmarks (`IBM-CL-Viz`, Format 5):**
  - `run_adversarial.py`: **8/8 suites (`53/53` assertions) PASS**:
    - `stats`: `94 ms` (cap `<= 250 ms`; `99 ms` on `1.0.2`, `92 ms` on drop-in `1.2.11`)
    - `find-symbol`: `90 ms` (cap `<= 250 ms`; `96 ms` on `1.0.2`, `89 ms` on drop-in `1.2.11`)
    - `search-fts-only`: `206 ms` (cap `<= 300 ms`; `290 ms` on `1.0.2`, `321 ms FAIL` on drop-in `1.2.11`)
    - `search-hybrid`: `395 ms` (cap `<= 500 ms`; `489 ms` on `1.0.2`, `577 ms FAIL` on drop-in `1.2.11`)
  - `run.py`:
    - `corpus` (`48` queries): `mrr 0.718, ndcg@10 0.688, recall@10 0.802, hit@1 0.583, hit@10 0.958, hard_negative_first_rate 0.0, context_hit_rate 0.896, p50_ms 732`
    - `search` (`21` queries): `mrr 0.837, ndcg@10 0.845, recall@10 0.976, hit@1 0.714, hit@10 1.0, hard_negative_first_rate 0.0, context_hit_rate 1.0, p50_ms 632`
    - `find_symbol` (`9`): `top1 1.0, top5 1.0`; `callers` (`5`): `recall 1.0`; `callees` (`2`): `recall 1.0`; `outline` (`5`): `recall 1.0`.
