# ADR: Graph Format 5 Stability Posture, Legacy Pruning, and Ranking Pipeline Unification

- **Date:** 2026-12-01
- **Status:** Accepted
- **Scope Decision:** Skip adding automatic forward-migration hooks for Graph Format 5 (retain full-replacement clean-rebuild recovery for pre-Format-5 stores); prune legacy fallback paths and parameter knobs, unify the ranking pipeline across base/overlay/intent/LTR paths, centralize internal constants, and add leave-one-out ablation verification.

---

## Context

Across five graph format iterations (`graph-format-version 5`) and four semantic/hybrid retrieval phases, three sources of accidental complexity had accumulated:

1. **Legacy compatibility fallbacks & redundant knobs** (Format <3 symbol indexability inference, unstemmed duplicate lexical helpers, duplicate `intent/rerank` + `:intent-score` + `:intent-qualified?` aliases, canonical entity role/scope/indexability backfilling, v0/v1 ungraded corpus parsing, dead `:visibility-finalizer` config, and `:candidate-reranker :mode`/`:shadow`/`:enforce` indirection with split `query-router :minimum-margin` behavior).
2. **Duplicated scoring & planning logic** between `src/llm_context/intent.clj` and `lexical.clj`, between `hybrid/fuse-ranked-ids` and `bench/llm_context/ltr.clj`, and across `query.clj`, `global/merged_query.clj`, `global/server.clj`, and `service/server.clj`.
3. **Scattered magic constants** across `lexical.clj`, `hybrid.clj`, `graph_propagation.clj`, `prf.clj`, `intent/reranker.clj`, `query.clj`, and `global/merged_query.clj`.

---

## Decisions Implemented

### 1. Format 5 Posture & Legacy Pruning
- Enforced explicit Format-5 fields (`:symbol/scope`, `:symbol/role`, `:symbol/indexable?`) across analyzers (`janet.clj` aligned with `clojure.clj`), removing legacy inference in `semantic/document.clj` (`indexable-symbol?` 1-arity) and `analysis/canonical.clj`.
- Removed dead stem-list helpers (`lexical.clj`, `global/overlay.clj`, `global/merged_query.clj`), unused `hybrid/search` wrappers, `intent/rerank`, `:intent-qualified?`, `:intent-reasons`, and `:visibility-finalizer` config.
- Removed legacy v0/v1 retrieval corpus parsing in `semantic/evaluation.clj`; upgraded in-repo corpora (`bench/retrieval-corpus/queries.edn`, `bench/semantic-queries.example.edn`) to `:corpus/version 2`.
- Removed `:candidate-reranker :mode` (`:shadow`/`:enforce`), making calibrated z-sigmoid blending (`:blend-weight`) the single active reranker path, and unified `query-router :minimum-margin` across `--intent` and non-intent hybrid searches.

### 2. Unified Ranking Pipeline
- Centralized shared scoring primitives:
  - `intent/terms` delegates tokenization/stop-words/stemming to `lexical/words`, `lexical/stop-word?`, and `lexical/stem`.
  - `hybrid/score-stage1-features` and `hybrid/score-tier2-features` hold the single canonical Stage-1 and Tier-2 formulas shared by `hybrid/fuse-ranked-ids` and `bench/llm_context/ltr.clj`.
  - `src/llm_context/ranking/pipeline.clj` unifies lexical ranking (`rank-lexical-candidates`), query planning (`analyze-search-plan`), router strategy selection (`router-strategy-for-search`), reranker hydration/execution (`hydrate-reranker-candidates`, `should-rerank-search?`, `apply-reranker`), graph edge counting (`exact-relationship-count`), and search response finalization (`finalize-search-response`) across base, overlay, and server paths.

### 3. Centralized Constants & Ablation Verification
- Moved internal ranking constants into `src/llm_context/ranking/constants.clj` while preserving public API aliases (`lexical/bm25f-k1`, `lexical/bm25f-field-specs`, `hybrid/rrf-k`, `hybrid/default-ranking-weights`, `graph-propagation/edge-kind-weights`).
- Added `bench/llm_context/ablation.clj` and the `:ablation` alias in `deps.edn` for leave-one-out ablation over offline datasets or analyzed corpora.
- Added automated config/corpus hygiene verification to `scripts/verify-release-quality.sh`.

---

## Deprecation Ledger (Intentionally Retained Items)

| Item | Location | Why Retained | Review Trigger |
| --- | --- | --- | --- |
| `:service {:mode :local}` | `config.clj`, `default-config.edn` | Supported standalone per-project daemon mode without requiring the global multi-worktree daemon | Remove only when `--no-service` and global daemon cover 100% of CI/release workflows |
| `:cold-ingestion` scheduling | `config.clj`, `semantic/worker.clj` | Prevents background LateOn indexing from starving interactive queries on CPU hosts | Re-evaluate once background scheduler moves fully into `next-plaid-api` |
| `document/extract-range` line/col fallback | `semantic/document.clj` | Protects files with missing or truncated byte-offset metadata | Prune after all language analyzers enforce byte-offset invariants in release checks |
| `hybrid/current-candidate?` `nil? watermark-revision` | `semantic/hybrid.clj` | Preserves unit test fixtures and partially watermarked legacy indices without false eviction | Tighten when all test fixtures populate semantic watermarks |
| `lexical/intent-shape-bonus` | `lexical.clj`, `ranking/constants.clj` | Active positive signal for predicate (`?`), mutation (`!`), and conversion (`->`) queries | Revisit if ablation shows near-zero delta across public cross-repo evaluation |
| Phase 1–4 signals (`PPR`, `HITS`, `PRF`, `QPP`, contrastive) | `hybrid.clj`, `graph_propagation.clj`, `prf.clj` | Active core multi-hop and query-calibration mechanisms behind `default-ranking-weights` | Prune individual components if repeated cross-corpus ablations show `zero-impact` |

---

## Knob-Budget Rule

1. New internal retrieval parameters MUST be added as documented `def`s in `src/llm_context/ranking/constants.clj`, NOT in `resources/llm_context/default-config.edn`.
2. Promoting an internal constant to user-facing configuration in `default-config.edn` requires:
   - Offline sensitivity/ablation evidence via `clojure -M:ablation` / `clojure -M:ltr` demonstrating materially distinct optimal settings across repositories, AND
   - Either pruning a superseded external knob or explicitly updating the ledger above with rationale.

---

## Offline Ablation Baseline (`bench/retrieval-corpus`)

Command run cleanly after final edits:

```sh
clojure -M:ablation --corpus bench/retrieval-corpus/project bench/retrieval-corpus/queries.edn
```

Observed results (`:corpus-version 2`, `:query-count 24`, `:semantic-channel :offline-placeholder` with neutral `0.0` placeholder semantic scores on the 9-file / 46-symbol synthetic corpus):

- **`:fts-only-baseline`**: `nDCG@10 = 0.973155`, `MRR = 1.0`, `Hit@1 = 1.0`, `Hit@10 = 1.0`
- **`ablation` baseline** (`default-ranking-weights`): `nDCG@10 = 0.973931`, `MRR = 1.0`, `Hit@1 = 1.0`, `Hit@10 = 1.0`
- **Measurable positive drop on leave-one-out ablation**:
  - `:ppr` (`:ppr-weight 0.0`): `nDCG@10 = 0.973217` (`delta-ndcg = -7.149e-4`, `delta-mrr = 0.0`)
- **`:zero-impact-groups`** (on this small offline fixture): `[:alias-damping :bm25f :caller-centrality :container-damping :contrastive-damping :field-coverage :hub :intent-shape :prf :private-damping :semantic :set-bonus]`

Note: Because `:semantic-channel` is `:offline-placeholder` (`cal-sem = 0.0`) and base lexical RRF already saturates MRR at `1.0` on this 46-symbol fixture, larger multi-repo discrimination should use `clojure -M:ablation --dataset <edn-file>` over captured `--explain` telemetry with live LateOn scores before pruning active ranking signals.
