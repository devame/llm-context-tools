(ns llm-context.ranking.constants
  "Centralized internal tuning constants for lexical scoring, hybrid RRF fusion,
  query-conditioned graph propagation, pseudo-relevance feedback, and learned
  candidate reranking. Kept internal rather than in user-facing config until an
  off-line ablation proves external configuration is warranted.")

;; ---------------------------------------------------------------------------
;; Lexical BM25F, field coverage, and idiomatic shape heuristics
;; ---------------------------------------------------------------------------

(def bm25f-k1
  "Robertson-Zaragoza BM25F term-frequency saturation parameter."
  1.2)

(def bm25f-field-specs
  "Per-field BM25F specification entries `[field weight length-norm-b]`."
  [[:name 4.0 0.50]
   [:qname 2.5 0.50]
   [:doc 2.0 0.75]
   [:lits 1.8 0.75]
   [:file 1.5 0.50]
   [:sig 1.2 0.50]
   [:body 1.2 0.75]])

(def coverage-field-weights
  "Per-field weights for computing corpus-IDF term coverage across symbol fields."
  [[:name 1.0]
   [:qname 0.80]
   [:doc 0.75]
   [:file 0.60]
   [:body 0.55]
   [:sig 0.50]
   [:lits 0.45]])

(def meta-term-idf-multiplier
  "Down-weighting factor applied to meta-query noise words when domain terms exist."
  0.25)

(def prefix-bm25f-tf
  "Pseudo-TF credit given to long-term prefix matches inside BM25F."
  0.4)

(def prefix-coverage-multiplier
  "Discount factor applied to long-term prefix matches during coverage scoring."
  0.8)

(def bigram-weight
  "Per-ordered-pair bigram bonus scale factor relative to mean term IDF."
  0.25)

(def bigram-cap-fraction
  "Maximum bigram bonus expressed as a fraction of total query-term IDF mass."
  0.5)

(def bigram-window
  "Maximum token index distance between two ordered query terms for a bigram hit."
  2)

(def shape-bonus-predicate
  "Lexical bonus for predicate `?` symbols on predicate-phrased queries."
  0.06)

(def shape-bonus-mutation
  "Lexical bonus for mutating `!` symbols on mutation-phrased queries."
  0.04)

(def shape-bonus-conversion
  "Lexical bonus for `->` conversion symbols on transformation queries."
  0.04)

;; ---------------------------------------------------------------------------
;; Lexical candidate pipeline blend
;; ---------------------------------------------------------------------------

(def lexical-bm25f-weight
  "Weight on normalized BM25F in pure lexical candidate ranking."
  0.85)

(def lexical-aux-weight
  "Weight on normalized auxiliary channel scores in non-literal lexical ranking."
  0.15)

(def lexical-lit-coverage-weight
  "Weight on flat IDF coverage for Tier-1 literal matches in base lexical ranking."
  0.90)

(def lexical-lit-aux-weight
  "Weight on auxiliary score for Tier-1 literal matches in base lexical ranking."
  0.10)

(def lexical-merged-lit-aux-weight
  "Weight on merge-rank auxiliary score for Tier-1 literal matches in overlay merging."
  0.15)

(def lexical-lit-repeat-step
  "Per-additional-occurrence literal match bonus in pure lexical search."
  0.05)

(def lexical-lit-repeat-cap
  "Maximum additional literal match count credited in lexical search."
  3)

(def lexical-verbatim-lit-bonus
  "Bonus when the literal query matches symbol literals verbatim in lexical search."
  0.08)

(def fts-rescue-score-discount
  "Multiplier applied to high-IDF 3-term FTS rescue hits vs primary FTS hits."
  0.75)

;; ---------------------------------------------------------------------------
;; Hybrid fusion, QPP calibration, router strategy adjustments, and Tier-2 LTR
;; ---------------------------------------------------------------------------

(def rrf-k
  "Reciprocal Rank Fusion constant. Smaller k keeps top-ranked single-channel
  hits ahead of noisy tail hits appearing near rank 30+ in both channels."
  8.0)

(def chunk-secondary-boost
  "Gentle corroboration scale when a second chunk for the same symbol also hits."
  0.04)

(def default-ranking-weights
  "Centralized Tier-2 linear, propagation, and damping weights exposed for
  coordinate-ascent LTR tuning, ablation, and `--explain` diagnostics."
  {:sem-scale-prose 0.040
   :sem-scale-short 0.025
   :bm25f-weight 0.035
   :field-cov-weight 0.020
   :shape-weight 0.15
   :ppr-weight 0.030
   :hub-weight 0.025
   :prf-weight 0.018
   :set-bonus-weight 0.015
   :centrality-scale 0.03
   :private-mult 0.98
   :container-damp-prose 0.70
   :container-damp-short 0.85
   :alias-damp 0.72
   :contrastive-damp 0.85})

(def qpp-top-k
  "Number of top scores examined per channel to estimate QPP confidence."
  20)

(def qpp-conf-floor
  "Lower bound on lexical QPP confidence in the sem/lex QPP ratio."
  0.20)

(def qpp-ratio-min
  "Lower clamp on sem/lex QPP confidence ratio."
  0.80)

(def qpp-ratio-max
  "Upper clamp on sem/lex QPP confidence ratio."
  1.25)

(def prose-sem-weight-base
  "Baseline semantic RRF channel weight for multi-term prose queries."
  1.60)

(def prose-sem-weight-min
  "Lower clamp on QPP-adjusted semantic RRF weight for prose queries."
  1.40)

(def prose-sem-weight-max
  "Upper clamp on QPP-adjusted semantic RRF weight for prose queries."
  1.85)

(def prose-lex-weight-min
  "Lower clamp on QPP-adjusted lexical RRF weight for prose queries."
  0.85)

(def prose-lex-weight-max
  "Upper clamp on QPP-adjusted lexical RRF weight for prose queries."
  1.15)

(def lookup-sem-weight-multiplier
  "Semantic RRF dampening when the query router detects a `:lookup` shape."
  0.94)

(def lookup-lexical-boost
  "BM25F/field-coverage boost factor when the query router detects `:lookup`."
  1.08)

(def flow-propagation-multiplier
  "Graph-propagation multiplier when the query router detects a `:flow` shape."
  1.20)

(def lit-lex-priority-weight
  "Lexical RRF weight applied to single-token literal hits present in both pools."
  1.8)

(def lit-sem-priority-weight
  "Semantic RRF weight applied to single-token literal hits present in both pools."
  0.25)

(def hybrid-lit-repeat-step
  "Per-additional-occurrence literal match bonus during hybrid fusion."
  0.03)

(def hybrid-lit-repeat-cap
  "Maximum additional literal match count credited during hybrid fusion."
  3)

(def hybrid-verbatim-lit-bonus
  "Verbatim literal match bonus during hybrid fusion."
  0.04)

(def hybrid-lit-specificity-weight
  "Scaling factor on IDF-like literal specificity bonus during hybrid fusion."
  0.25)

(def prose-lex-factor-base
  "Baseline lexical-RRF multiplier on prose queries before field coverage boost."
  0.25)

(def prose-lex-factor-slope
  "Slope multiplying `field-cov` inside prose lexical-RRF gating."
  1.5)

(def caller-centrality-cap
  "Cap on `log1p(prod-callers)` used in Tier-1/Tier-2 centrality scaling."
  2.5)

(def prf-max-top3-coverage
  "Skip PRF expansion when a top-3 Tier-2 hit already reaches this field coverage."
  0.55)

(def set-hub-threshold
  "Minimum HITS hub score for a shaped symbol to receive the `:set` strategy bonus."
  0.4)

(def overlay-semantic-quantization-scale
  "Multiplicative calibration factor aligning exact float32 overlay MaxSim scores
  with 4-bit quantized NextPlaid base MaxSim scores."
  0.99)

;; ---------------------------------------------------------------------------
;; Graph propagation (PPR + HITS)
;; ---------------------------------------------------------------------------

(def edge-kind-weights
  "Edge kind transition weights for query-conditioned candidate graph propagation."
  {:edge.kind/calls 1.0
   :edge.kind/macro-invokes 0.9
   :edge.kind/references 0.5
   :edge.kind/topic-bridge 0.7})

(def ppr-alpha
  "Teleportation probability back to Stage-1 seed distribution in 2-step PPR."
  0.55)

(def ppr-reverse-edge-weight
  "Relative reverse-edge weight added for damped backward reachability in PPR."
  0.65)

(def ppr-degree-smoothing
  "Additive degree-normalization smoothing constant in PPR transition steps."
  2.0)

(def max-topic-bridge-fanout
  "Maximum topic fanout allowed when synthesizing co-membership topic bridges."
  24)

(def max-ppr-seeds
  "Maximum number of top Stage-1 entries included in the PPR teleport vector."
  20)

;; ---------------------------------------------------------------------------
;; In-memory RM3/Bo1 pseudo-relevance feedback (PRF)
;; ---------------------------------------------------------------------------

(def prf-default-top-docs
  "Default number of top Stage-1 Tier-2 documents sampled for PRF feedback."
  3)

(def prf-default-expansion-terms
  "Maximum expansion terms selected per query in PRF feedback."
  4)

(def prf-softmax-temp-floor
  "Minimum temperature floor in Stage-1 PRF document softmax weighting."
  0.02)

(def prf-max-df-fraction
  "Maximum corpus document-frequency fraction permitted for PRF expansion terms."
  0.25)

(def prf-min-term-length
  "Minimum character length for candidate PRF expansion stems."
  3)

;; ---------------------------------------------------------------------------
;; Learned candidate reranker calibration
;; ---------------------------------------------------------------------------

(def reranker-learned-sigma-floor
  "Minimum spread floor applied when standardizing learned MaxSim scores to
  prevent flat score ties from dominating Stage-1 signals."
  0.012)

(def reranker-default-blend-weight
  "Default blend weight mixing learned reranker probability with Stage-1 prob."
  0.22)

(def reranker-z-clip
  "Symmetric z-score clip bound before logistic probability mapping."
  3.0)

(def reranker-sigma-epsilon
  "Numerical floor below which score spread is treated as degenerate."
  1.0e-4)
