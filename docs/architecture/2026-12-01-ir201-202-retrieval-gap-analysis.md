# Architecture Note: IR 201 / IR 202 Retrieval Gap Analysis

- Date: 2026-12-01
- Status: Research / Proposed
- Baseline: `llm-context 0.12.13` (`0440bc8`)
- Scope: Hybrid lexical/semantic retrieval, reranking, graph propagation, context packing, and evaluation

## 1. Context & Empirical Baseline (`after-ir101`, `0440bc8`)

Following the IR 101/102 lexical overhaul (`3ebc4d1`) and Tier-1 literal parity / cohesive-module recall fix (`0440bc8`), end-to-end validation against `IBM-CL-Viz` (`after-ir101`) established:

- **Adversarial suite**: `8/8` categories passing (`53/53` checks); warm latencies within SLOs (`stats 92 ms`, `find-symbol 92 ms`, `search-fts-only 291 ms`, `search-hybrid 415 ms`).
- **Scenario suite**:
  - `corpus` (48 queries): `mrr 0.607`, `ndcg@10 0.589`, `recall@10 0.708`, `hit@1 0.479`, `hit@10 0.896`, `hard_negative_first_rate 0.0`, `context_hit_rate 0.771`, `p50_ms 490`.
  - `search` (21 queries): `mrr 0.772`, `ndcg@10 0.790`, `recall@10 0.952`, `hit@1 0.667`, `hit@10 1.0`, `hard_negative_first_rate 0.0`, `context_hit_rate 0.952`, `p50_ms 438`.
  - `find_symbol` (`top1 1.0`, `top5 1.0`), `callers` (`1.0`), `callees` (`1.0`), `outline` (`1.0`).

### Live Failure-Mode Audit of Remaining Misses

Channel diagnostics (`hybrid`, `fts-only`, `lateon-only`) and 1-hop exact call-graph inspections on the remaining `IBM-CL-Viz` `corpus` misses and rank 4–10 queries show:

1. **Benchmark label drift accounts for 1 of 5 `corpus` misses:**
   - `:file-flow/claim-override-output` already returns the canonical implementation `cl-viz.export.data-flow-graph.normalization/output-flow-claims-ovrdbf-file?` at **#1**, while the ground-truth label still targets the thin re-export alias `cl-viz.export.data-flow-graph/output-flow-claims-ovrdbf-file?` (rank 41 hybrid; intentionally damped by `alias-damping`).
2. **All 4 real remaining `corpus` misses are already inside Stage-1 top-25:**
   - `:janet/parse-command-text` → `backend/shared/parsers/command/parse` is **#13 hybrid** (#14 LateOn, #25 FTS).
   - `:mmrun/process-one-step` → `cl-viz.mmrun.preprocessor/process-step` is **#12 hybrid** (#13 LateOn, #27 FTS).
   - `:mmrun/process-uploaded-reports` → `cl-viz.mmrun.preprocessor/process-mmrun-files` is **#19 hybrid** (#13 LateOn, absent from FTS top-50).
   - `:end-to-end/native-evaluation-endpoint` → `backend/wasm/api/evaluate-edn` is **#11 FTS** (#21 hybrid, absent from LateOn top-50).
3. **Several rank 5–10 targets are direct 1-hop exact callees of top-5 hits:**
   - `:mmrun/continue-after-ingest-failure`: `#1` (`make-first-program-callback`) directly calls `#10` (`continue-after-first-failure!`) twice (lines 256 and 264).
   - `transport`: `#5` (`fetch-and-evaluate`) directly calls `#10` (`evaluate-request`), which connects directly to top-5 hits `#2` (`api/select-evaluator`) and `#4` (`worker/evaluate`).
   - `:navigation/follow-program-call`: `#2` FTS (`navigate-back-program!`) directly calls `#16` FTS (`navigate-to-program!`).

Stage-1 recall is near-saturated (~100% within top-25 on non-drifted targets). Remaining gains depend on **IR 201 / IR 202**: reranking, graph propagation, score calibration, pseudo-relevance feedback, query understanding, and relevance-guided context packing.

---

## 2. Existing IR 202 Foundations in `llm-context-tools`

The codebase already includes strong IR 202 primitives:

- **Contextual Retrieval headers** in `src/llm_context/semantic/document.clj#L143-L167`: enriches LateOn documents with language, kind, qualified name, file, signature, symbol/module documentation, literals, outgoing relationships, top-8 production callers (`Called by`), effects, and aggregates.
- **Multi-vector Late Interaction (ColBERT / LateOn)** via NextPlaid and exact float32 delta MaxSim in `src/llm_context/global/overlay_semantic.clj#L43-L87`.
- **Resident 32M sidecar** (`mxbai-edge-colbert-v0-32m`) running alongside the daemon for `src/llm_context/intent/router.clj` and `src/llm_context/intent/reranker.clj`.

---

## 3. Identified IR 201 / IR 202 Gaps

### Gap 1: Starved Reranker Inputs & Uncalibrated Hard-Override Enforcement (IR 202)
- **Locations:** `src/llm_context/intent/reranker.clj#L29-L49`, `src/llm_context/intent/reranker.clj#L194-L213`, `src/llm_context/graph/read.clj#L114-L158`, `src/llm_context/query.clj#L658-L688`, `src/llm_context/global/merged_query.clj#L757-L774`.
- **Observed issues:**
  1. `candidate-document` formats `:calls`, `:called-by`, and `:effects`, but `graph/read.clj` (`symbol-pull` / `symbol-record`) does not pull them and `query.clj` / `merged_query.clj` only hydrate `:aggregates` before calling `safely-rerank`. Furthermore, `:body-terms` is omitted from `candidate-document`. The reranker therefore scores bare headers without function body terms or call-graph context.
  2. When `:mode :enforce` is enabled, `NextPlaidCandidateReranker/rerank` sorts strictly by `(comp - :learned-score)` (`reranker.clj#L194-L213`), overriding Tier-0 exact identifiers, Tier-1 exact literals, BM25F, and LateOn scores. In an A/B run (`after-p2-rerank-enforce`), enforcing that hard override raised `corpus context_hit_rate` (`0.750 → 0.792`) while dropping `search context_hit_rate` (`0.952 → 0.857`) on exact/literal lookups.
  3. Learned reranking runs only in `context --intent`, leaving `query search` unassisted.
- **Proposed fix:** Hydrate `:body-terms` and compact `:calls`/`:called-by` into `candidate-document`, keep Tier-0/Tier-1 locked ahead of Tier-2, and **blend** z-score/logistic-calibrated reranker scores with Stage-1 hybrid scores on Tier-2 prose queries instead of replacing the ranking outright.

### Gap 2: Static Scalar Centrality Instead of Query-Conditioned Graph Propagation (IR 201 / 202)
- **Locations:** `src/llm_context/semantic/hybrid.clj#L256-L262` (`caller-counts` / `centrality-mult`).
- **Observed issues:** Retrieval applies only a static query-independent `log1p(production-callers)` multiplier (`centrality-mult`). It ignores query-specific call/macro/reference/event neighborhoods among retrieved candidates, even though Datalevin and the overlay already store exact edges.
- **Why it fits code search:**
  - **1–2 hop Personalized PageRank (PPR)** seeded by top-20 hybrid candidates promotes directly connected targets (`make-first-program-callback → continue-after-first-failure!`, `navigate-back-program! → navigate-to-program!`, `fetch-and-evaluate → evaluate-request`) without external model calls (~1–3 ms in-memory over bounded candidate subgraphs).
  - **HITS Hub coupling** promotes orchestrators/routers that call multiple already-high-scoring leaves (e.g. `evaluate-request` calling both `select-evaluator` and `worker/evaluate`), offsetting leaf bias in static caller in-degree.

### Gap 3: Uncalibrated Min-Max Fusion, Static Channel Weights, and Missing QPP (IR 201 / 202)
- **Locations:** `src/llm_context/semantic/hybrid.clj#L148-L151`, `src/llm_context/semantic/hybrid.clj#L189-L272`, `src/llm_context/global/merged_query.clj#L701-L702`.
- **Observed issues:**
  1. Min-max normalization + hardcoded `semantic-weight = 1.60` treats flat, noisy score distributions identically to peaked, high-confidence ones and penalizes queries where FTS succeeds while LateOn misses (`:end-to-end/native-evaluation-endpoint`) or vice versa (`:end-to-end/browser-evaluate-api`).
  2. No post-retrieval **Query Performance Prediction (QPP)** (e.g., NQC / SMV / top-k score margin) exists to dynamically shift lexical vs. semantic fusion weights based on per-channel score separation.
  3. **Base vs. overlay MaxSim calibration:** `merged_query.clj#L701-L702` merges quantized NextPlaid base candidate scores directly with exact float32 `overlay_semantic/max-sim-score` outputs in `collapse-fn` before sorting, leaving any quantization scale/offset difference uncalibrated.

### Gap 4: Missing Pseudo-Relevance Feedback (RM3 / Bo1 & ColBERT-PRF) (IR 201 / 202)
- **Locations:** `src/llm_context/query.clj`, `src/llm_context/global/merged_query.clj`, `src/llm_context/semantic/hybrid.clj`.
- **Observed issues:** No feedback expansion step exists. Pure vocabulary mismatches between natural-language descriptions and codebase terminology — such as `:mmrun/process-uploaded-reports` (*"parsed run reports into batch programs"* vs. `mmrun`, `runf2`, `runf3`, `preprocessor`) — fail in FTS despite top Stage-1 hits already containing the target vocabulary.
- **Proposed fix:**
  - **Lightweight RM3 / Bo1:** Extract the top 3–5 highest-corpus-IDF terms from the top-3–5 Stage-1 hybrid candidates (using already-loaded `:name`, `:doc`, `:body-terms`) and compute an interpolated BM25F/FTS feedback score (`0.7 * orig + 0.3 * fb`).
  - **ColBERT-PRF (optional):** Expand query token embeddings with distinctive high-IDF document token embeddings from top-k LateOn chunks.

### Gap 5: Query-Blind Graph Traversal and Binary Seed Gating in `context` (IR 202)
- **Locations:** `src/llm_context/context.clj#L67-L144` (`traverse`), `src/llm_context/context.clj#L408-L442` (`select-fitting-packet`), `src/llm_context/intent.clj#L256-L349` (`qualify` / `select-seeds`).
- **Observed issues:**
  1. `traverse` runs query-blind Dijkstra over static `edge-costs` (`calls 1.0`, `contains 1.5`, `imports 2.0`), spending token budget on high-fanout or alphabetically early utility callees rather than query-relevant neighbors. Scaling effective traversal cost as `edge_cost / (1 + relevance(neighbor, query))` focuses budget on on-topic neighborhood paths.
  2. `intent/select-seeds` gates pools on binary `relevance-qualified?` (`>= 1` shared stemmed word), which can exclude strong pure-semantic LateOn candidates when query wording diverges from symbol identifiers.
  3. **Submodular / MMR packing** belongs inside token-budgeted `context` packet selection (unlike top-10 `query search`, where per-file decay reduced cohesive-module recall).

### Gap 6: Query Understanding — Contrastive Negation, Underutilized Router, Flat FTS Field (IR 202)
- **Locations:** `src/llm_context/lexical.clj#L144-L191`, `src/llm_context/intent/router.clj#L16-L23`, `src/llm_context/model/schema.clj`.
- **Observed issues:**
  1. **Negation / contrastive clauses:** Phrases like *"rather than merely parsing it"* or *"without modifying state"* pass the negated span (`"parsing"`/`"pars"`) as positive query terms into FTS and LateOn.
  2. **Underutilized resident router:** `intent/router.clj` pays resident memory/startup cost for `mxbai-edge-colbert-v0-32m`, yet only advises `context` seed counts (`:lookup`, `:set`, `:flow`) instead of retrieval strategy (identifier/API lookup vs. prose vs. cross-module flow).
  3. **Flat Stage-1 FTS text:** Datalevin FTS indexes a single concatenated `:symbol/search-text` field without per-field Stage-1 boost or phrase-slop preference prior to BM25F re-scoring, creating a recall ceiling when `:body-terms` dilutes short identifiers in large FTS candidate sets.

### Gap 7: Strict MaxP Chunk Collapse & Missing Callee Summaries (IR 202)
- **Locations:** `src/llm_context/semantic/hybrid.clj#L55-L69` (`collapse-chunks`), `src/llm_context/semantic/document.clj#L143-L261`.
- **Observed issues:**
  1. `collapse-chunks` keeps only the single highest-scoring chunk (`MaxP`), discarding evidence from multiple matching chunks (`MaxP + λ * AvgTop2P`), while repeating full metadata headers verbatim on short tail chunks.
  2. Thin dispatcher symbols list callee names under `Calls:` without callee summaries/intent. *(Requires bumping `current-document-version` and re-syncing, so lower priority than zero-reindex improvements.)*

### Gap 8: Hand-Tuned Fusion Constants vs. Principled LTR & Multi-Repo Significance Testing (IR 201 / 202)
- **Locations:** Ranking weights spread across `lexical.clj`, `query.clj`, `merged_query.clj`, and `hybrid.clj`.
- **Observed issues:**
  1. Approximately 18 weights and thresholds are manually tuned without a structured feature-vector export (`--explain` features: `bm25f`, `bigram`, `z-lateon`, `z-reranker`, `ppr`, `hub-score`, `caller-centrality`, `private?`, `shape-bonus`, `idf-coverage`) for k-fold cross-validated Coordinate Ascent / linear LTR over graded `nDCG@10` across multiple repositories.
  2. Evaluation reports lack paired bootstrap / randomization significance tests and periodic ground-truth label-drift checks (as surfaced by `:file-flow/claim-override-output`).

---

## 4. Recommended Implementation Roadmap

| Priority Tier | Candidate Improvement | Requires Re-Index? | Primary Target Failure Modes |
| --- | --- | --- | --- |
| **Tier A (Quickest High-ROI)** | **1. Query-conditioned 1-hop PPR & HITS Hub-Authority** over top-20 hybrid candidates | No | Orchestrator & neighbor misses (`transport`, `continue-after-ingest-failure`, `follow-program-call`, `browser-evaluate-api`) |
| **Tier A (Quickest High-ROI)** | **2. Hydrate reranker inputs (`:body-terms`, `:calls`, `:called-by`) + Tier-0/1-safe calibrated blending** | No | Unlocks resident `mxbai-edge-colbert-v0-32m` for `context` and prose `search` without breaking exact/literal lookups |
| **Tier A (Quickest High-ROI)** | **3. Query-biased Dijkstra in `context.clj`** + soften binary `relevance-qualified?` gating in `intent.clj` | No | Improves `corpus context_hit_rate` (`0.771 → 0.85+`) with zero search latency overhead |
| **Tier B (Medium Effort)** | **4. Z-score calibration + QPP dynamic channel weighting + base/overlay MaxSim calibration** | No | Channel-disagreement queries (`native-evaluation-endpoint`, `browser-evaluate-api`, `follow-program-call`) |
| **Tier B (Medium Effort)** | **5. Fast in-memory RM3/Bo1 PRF** + contrastive/negation span handling | No | Cross-vocabulary misses (`process-uploaded-reports`, `process-one-step`) and *"rather than..."* queries |
| **Tier C (Infrastructure)** | **6. `--explain` feature export + multi-repo Coordinate Ascent LTR + paired bootstrap tests**; later **MaxP+AvgP / callee-summary doc enrichment** | Only for doc enrichment | Eliminates hand-tuned weight drift and single-repo overfitting; lifts rank 2–5 ordering |
