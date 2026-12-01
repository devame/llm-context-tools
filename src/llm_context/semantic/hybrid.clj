(ns llm-context.semantic.hybrid
  "Freshness-safe rank fusion between Datalevin FTS and LateOn candidates."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [llm-context.graph.read :as graph-read]
            [llm-context.lexical :as lexical]
            [llm-context.semantic.document :as document]
            [llm-context.semantic.graph-propagation :as graph-propagation]
            [llm-context.semantic.index :as index]
            [llm-context.semantic.mode :as retrieval-mode]
            [llm-context.semantic.prf :as prf]
            [llm-context.semantic.reconcile :as reconcile]
            [llm-context.semantic.state :as state]
            [llm-context.source-role :as source-role]
            [llm-context.store :as store]))

;; Smaller k keeps top-ranked single-channel hits ahead of noisy tail hits
;; that appear near rank 30+ in both FTS and LateOn.
(def rrf-k 8.0)

(def collapse-platforms lexical/collapse-platforms)

(defn- candidate-metadata [candidate]
  (let [metadata (:metadata candidate)]
    {:symbol-id (:llm_symbol_id metadata)
     :file-id (:llm_file_id metadata)
     :document-hash (:llm_document_hash metadata)
     :model-revision (:llm_model_revision metadata)
     :document-version (:llm_document_version metadata)
     :chunk-index (:llm_chunk_index metadata)}))

(defn- current-candidate?
  [lateon symbols {:keys [indexed jobs dirty-files graph-revision
                          watermark-revision]} candidate]
  (let [{:keys [symbol-id file-id document-hash model-revision
                document-version]} (candidate-metadata candidate)
        symbol (get symbols symbol-id)
        recorded (get indexed symbol-id)]
    (and symbol
         recorded
         (integer? document-version)
         (= file-id (:file-id symbol))
         (= file-id (:semantic.indexed/file-id recorded))
         (= document-hash (:semantic.indexed/document-hash recorded))
         (= model-revision (:semantic.indexed/model-revision recorded))
         (= (long document-version)
            (:semantic.indexed/document-version recorded))
         (= model-revision (:model-revision lateon))
         (= (long document-version) (:document-version lateon))
         ;; Older state may not have a watermark revision. Once present, it
         ;; must describe this exact committed graph snapshot.
         (or (nil? watermark-revision)
             (= graph-revision watermark-revision))
         (not (contains? jobs symbol-id))
         (not (contains? dirty-files file-id))
         (not (contains? dirty-files reconcile/project-marker)))))

(defn- collapse-chunks [candidates]
  (->> candidates
       (reduce
        (fn [by-symbol candidate]
          (let [symbol-id (:symbol-id (candidate-metadata candidate))
                existing (get by-symbol symbol-id)]
            (if (or (nil? existing)
                    (> (:score candidate) (:score existing)))
              (assoc by-symbol symbol-id candidate)
              by-symbol)))
        {})
       vals
       (sort-by (juxt (comp - :score)
                      (comp :symbol-id candidate-metadata)))
       vec))

(defn- ranked-scores [ids]
  (into {}
        (map-indexed
         (fn [index id]
           [id (/ 1.0 (+ rrf-k (inc index)))])
         ids)))

(defn- matched-sources [id lexical-ids semantic-ids]
  (cond-> #{}
    (contains? lexical-ids id) (conj :fts)
    (contains? semantic-ids id) (conj :lateon)))

(def ^:private container-kinds
  #{:symbol.kind/module :symbol.kind/namespace})

(defn container-damping
  "Multiply scores of coarse namespace/module containers by 0.85 on 2-term
  lookups and 0.70 on multi-term prose queries so leaf definitions rank first."
  [term exact? symbol score]
  (let [term-count (count (lexical/query-terms term))]
    (if (and (not exact?)
             (> term-count 1)
             (contains? container-kinds (:kind symbol)))
      (* (if (> term-count 2) 0.70 0.85) (double score))
      (double score))))

(defn reexport-alias?
  "True for a thin var re-export alias enriched with sibling alias metadata."
  [symbol]
  (and (= :symbol.kind/variable (:kind symbol))
       (string? (:doc symbol))
       (str/starts-with? (:doc symbol) "Alias for ")))

(defn alias-damping
  "Softly damp 1-line re-export variable aliases on non-exact lookups so the
  canonical target definition ranks ahead of its re-export alias."
  [exact? symbol score]
  (if (and (not exact?) (reexport-alias? symbol))
    (* 0.72 (double score))
    (double score)))

(defn canonical-platform-groups
  "Group ordered symbol IDs by [qualified-name file] (falling back to :id),
  preserving first-seen rank order for per-channel RRF scoring."
  [symbols ids]
  (reduce
   (fn [{:keys [seen ordered-keys key->ids] :as acc} id]
     (if-let [symbol (get symbols id)]
       (let [k (lexical/canonical-key symbol)
             seen? (contains? seen k)]
         {:seen (conj seen k)
          :ordered-keys (cond-> ordered-keys (not seen?) (conj k))
          :key->ids (update key->ids k (fnil conj []) id)})
       acc))
   {:seen #{} :ordered-keys [] :key->ids {}}
   ids))

(defn- clamp [x lo hi]
  (max (double lo) (min (double hi) (double x))))

(defn- sigmoid [z]
  (/ 1.0 (+ 1.0 (Math/exp (- (double z))))))

(defn- mean-and-sigma [xs]
  (let [n (count xs)]
    (if (< n 2)
      {:mean (double (or (first xs) 0.0)) :sigma 0.0}
      (let [mean (/ (reduce + 0.0 xs) (double n))
            var (/ (reduce + 0.0 (map #(let [d (- (double %) mean)] (* d d)) xs))
                   (double n))]
        {:mean mean :sigma (Math/sqrt var)}))))

(defn- calibrate-sem-score [sem-raw sem-mean sem-sigma sem-min sem-max sem-count]
  (cond
    (nil? sem-raw) 0.0
    (and (>= sem-count 3) (> sem-sigma 1.0e-4))
    (let [z (clamp (/ (- (double sem-raw) sem-mean) sem-sigma) -2.0 3.0)
          lo (sigmoid -2.0)
          hi (sigmoid 3.0)]
      (clamp (/ (- (sigmoid z) lo) (- hi lo)) 0.0 1.0))
    (> sem-max sem-min) (/ (- (double sem-raw) sem-min) (- sem-max sem-min))
    (pos? sem-max) (/ (double sem-raw) sem-max)
    :else 0.0))

(defn channel-qpp
  "Estimate post-retrieval channel confidence from shift-invariant top-k margin
  and top-1 standardized peakedness over positive scores."
  [scores]
  (let [top20 (->> scores
                   (keep (fn [x]
                           (when (number? x)
                             (let [d (double x)]
                               (when (pos? d) d)))))
                   (sort >)
                   (take 20)
                   vec)
        n (count top20)]
    (when (>= n 2)
      (let [{:keys [mean sigma]} (mean-and-sigma top20)
            s1 (double (first top20))
            sk (double (nth top20 (dec (min 5 n))))
            denom (max 1.0e-6 sigma)
            top1-z (/ (- s1 mean) denom)
            margin (/ (- s1 sk) denom)
            conf (clamp (+ (* 0.60 (sigmoid (- margin 1.0)))
                           (* 0.40 (sigmoid (- top1-z 1.5))))
                        0.20
                        0.95)]
        {:top1-z top1-z :margin margin :conf conf :sample-size n}))))

(defn- matches-negative-term? [neg-terms field-tokens]
  (let [pool-toks (concat (:name field-tokens) (:doc field-tokens) (:body field-tokens))]
    (boolean
     (some (fn [nt]
             (some #(or (= % nt)
                        (and (>= (count nt) 5) (str/starts-with? % nt)))
                   pool-toks))
           neg-terms))))

(defn- matches-positive-name? [pos-terms field-tokens]
  (let [name-toks (concat (:name field-tokens) (:qname field-tokens))]
    (boolean
     (some (fn [pt]
             (some #(or (= % pt)
                        (and (>= (count pt) 5) (str/starts-with? % pt)))
                   name-toks))
           pos-terms))))

(defn fuse-ranked-ids
  "Collapse per-channel platform duplicates before RRF fusion, compute RRF
  scores with calibrated lexical/semantic signals, QPP dynamic weights,
  in-memory PRF, contrastive filtering, router strategy adjustments, and
  container damping, and sort by exact/literal tier then score."
  ([symbols term lexical-ids semantic-ids]
   (fuse-ranked-ids symbols term lexical-ids semantic-ids nil))
  ([symbols term lexical-ids semantic-ids opts]
   (let [lex-group (canonical-platform-groups symbols lexical-ids)
         sem-group (canonical-platform-groups symbols semantic-ids)
         lex-keys (:ordered-keys lex-group)
         sem-keys (:ordered-keys sem-group)
         lex-scores (ranked-scores lex-keys)
         sem-scores (ranked-scores sem-keys)
         lex-set (set lex-keys)
         sem-set (set sem-keys)
         split (lexical/split-contrastive-query term)
         pos-term (:positive split)
         trimmed (str/trim (or term ""))
         pos-trimmed (str/trim (or pos-term ""))
         single-token-query? (and (not (str/blank? trimmed))
                                  (not (str/includes? trimmed " ")))
         terms (lexical/query-terms pos-term)
         term-count (count terms)
         prose-query? (and (str/includes? pos-trimmed " ") (> term-count 2))
          sem-score-by-id (:semantic-score-by-id opts)
          caller-counts (:caller-counts opts)
          router-strategy (:router-strategy opts)
          aggregate-symbol-ids (set (:aggregate-symbol-ids opts))
          score-aware? (boolean (and opts (seq lex-keys) (seq sem-keys) (seq sem-score-by-id)))
          all-keys (distinct (concat lex-keys sem-keys))
          entries (vec
                   (keep
                    (fn [k]
                      (let [ids-for-k (->> (concat (get-in lex-group [:key->ids k])
                                                   (get-in sem-group [:key->ids k]))
                                           distinct
                                           vec)
                            syms-for-k (keep #(get symbols %) ids-for-k)
                            rep-id (or (first (filter #(= trimmed %) ids-for-k))
                                       (first ids-for-k))
                            symbol (get symbols rep-id)]
                        (when symbol
                          (let [platforms (->> syms-for-k
                                               (keep :platform)
                                               distinct
                                               vec)
                                enriched (lexical/merge-platform-metadata symbol syms-for-k)
                                sem-raw (when score-aware?
                                          (reduce (fn [acc id]
                                                    (if-let [s (get sem-score-by-id id)]
                                                      (if (or (nil? acc) (> (double s) (double acc)))
                                                        (double s)
                                                        acc)
                                                      acc))
                                                  nil
                                                  (get-in sem-group [:key->ids k])))]
                            {:k k
                             :ids-for-k ids-for-k
                             :syms-for-k syms-for-k
                             :enriched enriched
                             :platforms platforms
                             :sem-raw sem-raw}))))
                    all-keys))
          sem-values (vec (keep :sem-raw entries))
          {:keys [mean sigma]} (mean-and-sigma sem-values)
          sem-mean mean
          sem-sigma sigma
          sem-min (if (seq sem-values) (reduce min sem-values) 0.0)
          sem-max (if (seq sem-values) (reduce max sem-values) 0.0)
          field-token-map (when score-aware?
                            (into {}
                                  (map (fn [{:keys [k enriched]}]
                                         [k (lexical/symbol-field-tokens enriched)]))
                                  entries))
          corpus-stats (when score-aware?
                         (or (:corpus-stats opts)
                             (lexical/build-corpus-stats (map :enriched entries))))
          weights (when score-aware?
                    (lexical/corpus-idf corpus-stats terms))
          bm25f-map (when score-aware?
                      (into {}
                            (map (fn [{:keys [k]}]
                                   [k (lexical/bm25f-score
                                       terms corpus-stats weights (get field-token-map k))]))
                            entries))
          max-bm25f (if (seq bm25f-map)
                      (double (reduce max 0.0 (vals bm25f-map)))
                      0.0)
          lex-qpp (when (and score-aware? prose-query?)
                    (channel-qpp (vals bm25f-map)))
          sem-qpp (when (and score-aware? prose-query?)
                    (channel-qpp sem-values))
          qpp-ratio (when (and lex-qpp sem-qpp)
                      (clamp (/ (:conf sem-qpp) (max 0.20 (:conf lex-qpp))) 0.80 1.25))
          base-sem-weight (if (and (seq lex-keys) (seq sem-keys) prose-query?)
                            (if qpp-ratio
                              (clamp (* 1.60 (Math/sqrt qpp-ratio)) 1.40 1.85)
                              1.60)
                            1.0)
          base-lex-weight (if (and (seq lex-keys) (seq sem-keys) prose-query? qpp-ratio)
                            (clamp (/ 1.0 (Math/sqrt qpp-ratio)) 0.85 1.15)
                            1.0)
          lookup-strategy? (and score-aware? prose-query? (= :lookup router-strategy))
          flow-strategy? (and score-aware? prose-query? (= :flow router-strategy))
          set-strategy? (and score-aware? prose-query? (= :set router-strategy))
          semantic-weight (if lookup-strategy? (* 0.94 base-sem-weight) base-sem-weight)
          bm25f-w (if lookup-strategy? (* 1.08 0.035) 0.035)
          cov-w (if lookup-strategy? (* 1.08 0.020) 0.020)
          stage1-entries
          (mapv
           (fn [{:keys [k ids-for-k syms-for-k enriched platforms sem-raw]}]
             (let [exact? (boolean (some #(lexical/exact-identifier-match? term %)
                                         syms-for-k))
                   lit-count (long (reduce max 0
                                           (map #(lexical/exact-literal-match-count term %)
                                                syms-for-k)))
                   lit? (pos? lit-count)
                   tier (cond exact? 0 lit? 1 :else 2)
                   verbatim-lit? (and lit?
                                      (boolean (some #(lexical/verbatim-literal-match? term %)
                                                     syms-for-k)))
                   verbatim-lit-bonus (if verbatim-lit? 0.04 0.0)
                   lit-spec-bonus (if lit?
                                    (* 0.25 (lexical/literal-specificity lit-count enriched))
                                    0.0)
                   lit-bonus (+ (* 0.03 (min 3 (max 0 (dec lit-count))))
                                verbatim-lit-bonus
                                lit-spec-bonus)
                   lit-lex-priority? (and lit? single-token-query?
                                          (seq lex-keys) (seq sem-keys))
                   lex-weight (if lit-lex-priority? 1.8 base-lex-weight)
                   sem-weight (if lit-lex-priority? 0.25 semantic-weight)
                   lex-rrf (* lex-weight (get lex-scores k 0.0))
                   sem-rrf (* sem-weight (get sem-scores k 0.0))
                   base-rrf (+ lex-rrf sem-rrf lit-bonus)
                   prod-callers (if (and score-aware? (not exact?) (not lit?) caller-counts)
                                  (long (reduce max 0 (map #(long (get caller-counts % 0)) ids-for-k)))
                                  0)
                   priv-mult (if (and score-aware? (not exact?) (not lit?) caller-counts (:private? enriched)) 0.98 1.0)
                   centrality-mult (if (and score-aware? (not exact?) (not lit?) caller-counts)
                                     (+ 1.0 (* 0.03 (min 2.5 (Math/log1p (double prod-callers)))))
                                     1.0)
                   shape-bonus (if (and score-aware? (not exact?) (not lit?))
                                 (lexical/intent-shape-bonus term enriched)
                                 0.0)
                   field-cov (if (and score-aware? (not exact?) (not lit?))
                               (double (lexical/corpus-idf-coverage terms weights (get field-token-map k)))
                               0.0)
                   raw-score (if (and score-aware? (not exact?) (not lit?))
                               (let [bm25f (double (get bm25f-map k 0.0))
                                     norm-bm25f (if (pos? max-bm25f)
                                                  (/ bm25f max-bm25f)
                                                  0.0)
                                     lex-factor (if prose-query?
                                                  (min 1.0 (+ 0.25 (* 1.5 field-cov)))
                                                  1.0)
                                     cal-sem (calibrate-sem-score
                                              sem-raw sem-mean sem-sigma
                                              sem-min sem-max (count sem-values))
                                     sem-scale (if prose-query? 0.040 0.025)]
                                 (* priv-mult
                                    centrality-mult
                                    (+ (* lex-factor lex-rrf)
                                       sem-rrf
                                       lit-bonus
                                       (* sem-scale cal-sem)
                                       (* bm25f-w norm-bm25f)
                                       (* cov-w field-cov)
                                       (* 0.15 shape-bonus))))
                               base-rrf)]
               {:k k
                :ids-for-k ids-for-k
                :enriched enriched
                :platforms platforms
                :tier tier
                :exact? exact?
                :lit? lit?
                :priv-mult priv-mult
                :centrality-mult centrality-mult
                :shape-bonus shape-bonus
                :field-cov field-cov
                :stage1-score raw-score}))
           entries)
          prop (when (and score-aware? (seq (:candidate-edges opts)))
                 (graph-propagation/propagate
                  stage1-entries
                  (:candidate-edges opts)
                  {:production-only? (get opts :production-only? true)
                   :source-role-overrides (:source-role-overrides opts)}))
          tier2-entries (filterv #(= 2 (:tier %)) stage1-entries)
          max-top3-cov (if (seq tier2-entries)
                         (->> tier2-entries
                              (sort-by (comp - :stage1-score))
                              (take 3)
                              (map #(double (or (:field-cov %) 0.0)))
                              (reduce max 0.0))
                         0.0)
          prf-res (if (and score-aware? prose-query? (>= (count tier2-entries) 3)
                           (< max-top3-cov 0.55))
                    (prf/feedback-scores
                     stage1-entries terms corpus-stats field-token-map
                     {:production-only? (get opts :production-only? true)
                      :source-role-overrides (:source-role-overrides opts)})
                    {:scores {} :telemetry {:applied? false :expansion-terms []}})
          prop-mult (if flow-strategy? 1.20 1.0)
          neg-terms (:negative-terms split)
          apply-contrastive? (boolean (and score-aware? (:contrastive? split) (seq neg-terms)))
          scored
          (->> stage1-entries
               (mapv
                (fn [{:keys [k ids-for-k enriched platforms tier exact? lit?
                             priv-mult centrality-mult shape-bonus stage1-score]}]
                  (let [ppr-score (double (get-in prop [:ppr k] 0.0))
                        hub-score (double (get-in prop [:hub k] 0.0))
                        prf-score (double (get-in prf-res [:scores k] 0.0))
                        prop-bonus (if (and score-aware? (not exact?) (not lit?))
                                     (* priv-mult centrality-mult prop-mult
                                        (+ (* 0.030 ppr-score)
                                           (* 0.025 hub-score)))
                                     0.0)
                        prf-bonus (if (and score-aware? (not exact?) (not lit?))
                                    (* priv-mult centrality-mult 0.018 prf-score)
                                    0.0)
                        set-bonus (if (and set-strategy? (not exact?) (not lit?)
                                           (or (some #(contains? aggregate-symbol-ids %) ids-for-k)
                                               (and (>= hub-score 0.4) (pos? (double shape-bonus)))))
                                    (* priv-mult centrality-mult 0.015)
                                    0.0)
                        contrastive-mult (if (and apply-contrastive? (= 2 tier)
                                                  (let [ft (get field-token-map k)]
                                                    (and (matches-negative-term? neg-terms ft)
                                                         (not (matches-positive-name? terms ft)))))
                                           0.85
                                           1.0)
                        augmented (* contrastive-mult (+ (double stage1-score) prop-bonus prf-bonus set-bonus))
                        score (if (or exact? lit?)
                                (double stage1-score)
                                (->> augmented
                                     (container-damping term false enriched)
                                     (alias-damping false enriched)))]
                    (cond-> (assoc enriched
                                   :matched-by (matched-sources k lex-set sem-set)
                                   :score score
                                   ::tier tier)
                      (> (count platforms) 1) (assoc :platforms platforms)))))
               (sort-by (juxt ::tier
                              (comp - :score)
                              :qualified-name)))
          out (mapv #(dissoc % ::tier) scored)]
      (with-meta
        out
        {::telemetry
         (cond-> {:contrastive (boolean (:contrastive? split))}
           router-strategy (assoc :router-strategy router-strategy)
           (or lex-qpp sem-qpp)
           (assoc :qpp {:lex lex-qpp
                        :sem sem-qpp
                        :ratio qpp-ratio
                        :semantic-weight semantic-weight
                        :lexical-weight base-lex-weight})
           (:telemetry prf-res) (assoc :prf (:telemetry prf-res)))}))))

(defn fts-results
  "Annotate bounded Datalevin results for the FTS-only ablation."
  [lexical-results]
  (mapv (fn [[rank result]]
          (assoc result
                 :matched-by #{:fts}
                 ;; A mode-local rank score keeps result metadata comparable
                 ;; without pretending Datalevin and LateOn scores are on the
                 ;; same scale.
                 :score (/ 1.0 (inc rank))))
        (map-indexed vector lexical-results)))

(defn fts-explain [lexical-results]
  {:results (fts-results lexical-results)
   :retrieval {:mode :fts-only
               :status :not-requested
               :latency-ms 0
               :raw-candidate-count 0
               :accepted-fresh-candidate-count 0
               :rejected-stale-candidate-count 0}})

(defn- failure-status [error]
  (if (or (= :semantic/timeout (:type (ex-data error)))
          (instance? java.util.concurrent.TimeoutException error)
          (re-find #"(?i)timed? out|timeout" (or (.getMessage error) "")))
    :timeout
    :error))

(defn retrieve
  "Perform only the external semantic retrieval phase. The returned attempt is
  intentionally graph-independent so callers can keep model and HTTP latency
  outside graph coordination locks."
  ([client config term]
   (retrieve client config term :hybrid))
  ([client config term retrieval-mode-value]
   (retrieve client config term retrieval-mode-value {}))
  ([client config term retrieval-mode-value
    {:keys [candidate-count timeout-ms]}]
   (let [retrieval-mode-value (retrieval-mode/normalize retrieval-mode-value)
         lateon (get-in config [:semantic :lateon-code])
        started (System/nanoTime)
        attempt
        (if (and client (reconcile/enabled? config))
          (try
            {:status :ok
             :candidates
             (vec (index/search-text
                   client term
                   (cond-> {:top-k (or candidate-count
                                       (:candidate-count lateon))}
                     timeout-ms (assoc :timeout-ms timeout-ms))))}
            (catch Throwable error
              {:status (failure-status error)
               :error (or (.getMessage error) (str (class error)))
               :candidates []}))
          {:status :unavailable :candidates []})]
     (assoc attempt
            :mode retrieval-mode-value
            :requested-timeout-ms timeout-ms
            :effective-timeout-ms (or timeout-ms (:query-timeout-ms lateon))
            :latency-ms
            (long (/ (- (System/nanoTime) started) 1000000))))))

(defn fuse-with-metadata
  "Fuse lexical results with a completed LateOn retrieval attempt after
  validating every semantic candidate against current graph state."
  ([graph config term lexical-results semantic-attempt]
   (fuse-with-metadata graph config term lexical-results semantic-attempt
                       (or (:mode semantic-attempt) :hybrid) {}))
  ([graph config term lexical-results semantic-attempt retrieval-mode-value]
   (fuse-with-metadata graph config term lexical-results semantic-attempt
                       retrieval-mode-value {}))
  ([graph config term lexical-results semantic-attempt retrieval-mode-value opts]
   (let [retrieval-mode-value (retrieval-mode/normalize retrieval-mode-value)
         lateon (get-in config [:semantic :lateon-code])
         lexical-ids (if (= :lateon-only retrieval-mode-value)
                       []
                       (vec (keep :id lexical-results)))
         latency-ms (:latency-ms semantic-attempt 0)
         raw-semantic-candidates (:candidates semantic-attempt)
         raw-semantic-ids
         (mapv #(get-in % [:metadata :llm_symbol_id])
               raw-semantic-candidates)
         candidate-ids (distinct (concat lexical-ids raw-semantic-ids))
         db (store/database graph)
         symbols (graph-read/symbols-by-ids db candidate-ids)
         operational
         (assoc
          (graph-read/semantic-candidate-state
           db reconcile/provider raw-semantic-ids)
          :graph-revision (document/graph-revision db)
          :watermark-revision
          (:semantic.watermark/graph-revision
           (state/watermark graph reconcile/provider)))
         semantic-candidates
         (->> raw-semantic-candidates
              (filter #(current-candidate?
                        lateon symbols operational %))
              collapse-chunks)
         semantic-ids
         (mapv #(get-in % [:metadata :llm_symbol_id])
               semantic-candidates)
         sem-score-by-id (into {}
                               (keep (fn [c]
                                       (when-let [sid (get-in c [:metadata :llm_symbol_id])]
                                         [sid (:score c)])))
                               semantic-candidates)
         caller-counts (when (= :hybrid retrieval-mode-value)
                         (graph-read/production-caller-counts db candidate-ids))
         corpus-stats (when (= :hybrid retrieval-mode-value)
                        (graph-read/base-corpus-stats graph))
         candidate-edges (when (= :hybrid retrieval-mode-value)
                           (graph-read/candidate-subgraph-edges
                            db (vec (distinct (concat (take 25 lexical-ids)
                                                      (take 25 semantic-ids))))))
         pref-resolved (:resolved (source-role/resolve-preference
                                   (or (:source-preference opts) :auto) term))
         router-strategy (:router-strategy opts)
         aggregate-symbol-ids (when (and (= :hybrid retrieval-mode-value)
                                         (= :set router-strategy))
                                (set (keys (graph-read/aggregates-for-symbols db candidate-ids))))
         results (fuse-ranked-ids symbols term lexical-ids semantic-ids
                                  (when (= :hybrid retrieval-mode-value)
                                    {:semantic-score-by-id sem-score-by-id
                                     :caller-counts caller-counts
                                     :corpus-stats corpus-stats
                                     :candidate-edges candidate-edges
                                     :router-strategy router-strategy
                                     :aggregate-symbol-ids aggregate-symbol-ids
                                     :production-only? (= :production pref-resolved)
                                     :source-role-overrides (get-in config [:context :source-role-overrides])}))
         telemetry (::telemetry (meta results))
         raw-count (count raw-semantic-candidates)
         accepted-count (count semantic-candidates)
         status (if (and (= :ok (:status semantic-attempt))
                         (zero? raw-count))
                  :no-matches
                  (:status semantic-attempt))]
     {:results results
      :retrieval
      (cond-> {:mode retrieval-mode-value
               :status status
               :latency-ms latency-ms
               :requested-timeout-ms (:requested-timeout-ms semantic-attempt)
               :effective-timeout-ms (:effective-timeout-ms semantic-attempt)
               :fallback? (and (= :hybrid retrieval-mode-value)
                               (not= :ok status))
               :raw-candidate-count raw-count
               :accepted-fresh-candidate-count accepted-count
               :rejected-stale-candidate-count (- raw-count accepted-count)}
        (:qpp telemetry) (assoc :qpp (:qpp telemetry))
        (:prf telemetry) (assoc :prf (:prf telemetry))
        (:router-strategy telemetry) (assoc :router-strategy (:router-strategy telemetry))
        (:contrastive telemetry) (assoc :contrastive? true)
        (:error semantic-attempt)
        (assoc :error (:error semantic-attempt)))})))

(defn search-with-metadata
  "Compatibility composition of external retrieval and freshness-safe fusion."
  [graph client config term lexical-results]
  (fuse-with-metadata graph config term lexical-results
                      (retrieve client config term)))

(defn search
  "Compatibility result-vector surface for hybrid search."
  [graph client config term lexical-results]
  (:results (search-with-metadata graph client config term lexical-results)))
