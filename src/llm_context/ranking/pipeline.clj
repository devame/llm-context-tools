(ns llm-context.ranking.pipeline
  "Shared ranking and orchestration helpers unifying lexical scoring, query
  planning, and response finalization across base and overlay query paths."
  (:require [clojure.string :as str]
            [llm-context.graph.read :as graph-read]
            [llm-context.intent :as intent]
            [llm-context.lexical :as lexical]
            [llm-context.ranking.constants :as constants]
            [llm-context.semantic.hybrid :as hybrid]
            [llm-context.source-role :as source-role]))

(def flow-edge-kinds
  #{:edge.kind/calls :edge.kind/macro-invokes})

(defn prose-search-query?
  "True when `term` is a multi-word query with more than 2 content stems."
  [term]
  (let [trimmed (str/trim (or term ""))]
    (and (str/includes? trimmed " ")
         (> (count (lexical/query-terms trimmed)) 2))))

(defn analyze-search-plan
  "Construct an intent retrieval plan from config defaults and search or
  context request options."
  [config term {:keys [intent-rerank? intent? seed-mode max-seeds]}]
  (let [default-max-seeds (get-in config [:context :intent-max-seeds])
        default-candidate-count (get-in config [:semantic :lateon-code :candidate-count])
        effective-seed-mode
        (cond
          intent-rerank? (or seed-mode (get-in config [:context :intent-seed-mode]))
          intent? seed-mode
          :else :single)]
    (intent/analyze
     term {:seed-mode effective-seed-mode
           :max-seeds (or max-seeds default-max-seeds)
           :default-max-seeds default-max-seeds
           :default-candidate-count default-candidate-count
           :semantic-candidate-count default-candidate-count
           :multi-candidate-count (get-in config [:context :intent-candidate-count])})))

(defn rank-lexical-candidates
  "Score lexical candidates with corpus-IDF BM25F and caller-supplied auxiliary
  channel scores, enforce exact/literal/substring tiers, apply container and
  alias damping on non-exact hits, collapse dual platforms, and bound to `limit`."
  [term candidates {:keys [corpus-stats query-terms field-tokens-fn aux-score-fn
                           blend-fn exact-ids limit strip-keys
                           lit-cov-weight lit-aux-weight bm25f-weight aux-weight]}]
  (let [candidates (vec candidates)]
    (if (empty? candidates)
      []
      (let [lit-cov-weight (or lit-cov-weight constants/lexical-lit-coverage-weight)
            lit-aux-weight (or lit-aux-weight constants/lexical-lit-aux-weight)
            bm25f-weight (or bm25f-weight constants/lexical-bm25f-weight)
            aux-weight (or aux-weight constants/lexical-aux-weight)
            {:keys [positive contrastive?]} (lexical/split-contrastive-query term)
            pos-term (if contrastive? positive term)
            terms (vec (or query-terms (lexical/query-terms pos-term)))
            idf-weights (lexical/corpus-idf corpus-stats terms)
            matcher (lexical/prepare-query-matcher term)
            container-term-count (count (lexical/query-terms term))
            norm-needle (:norm matcher)
            single-token? (:single-token? matcher)
            ft-fn (or field-tokens-fn lexical/symbol-field-tokens)
            aux-fn (or aux-score-fn (constantly 0.0))
            exact-set (set exact-ids)
            prelim (mapv (fn [cand]
                           (let [ft (ft-fn cand)
                                 bm25f (lexical/bm25f-score terms corpus-stats idf-weights ft)]
                             {:cand cand :ft ft :bm25f bm25f}))
                         candidates)
            max-bm25f (double (reduce max 0.0 (map :bm25f prelim)))
            strip-all (into [::tier ::score] strip-keys)]
        (->> prelim
             (map (fn [{:keys [cand ft bm25f]}]
                    (let [exact? (or (contains? exact-set (:id cand))
                                     (lexical/exact-identifier-match?* matcher cand))
                          lit-count (lexical/exact-literal-match-count* matcher cand)
                          lit? (pos? lit-count)
                          norm-sub? (and single-token?
                                         (not exact?)
                                         (or (str/includes?
                                              (lexical/normalize-identifier (:name cand))
                                              norm-needle)
                                             (str/includes?
                                              (lexical/normalize-identifier (:qualified-name cand))
                                              norm-needle)))
                          tier (cond exact? 0 lit? 1 norm-sub? 2 :else 3)
                          norm-bm25f (if (pos? max-bm25f)
                                       (/ (double bm25f) max-bm25f)
                                       0.0)
                          shape-bonus (lexical/intent-shape-bonus* matcher cand)
                          lit-bonus (+ (* constants/lexical-lit-repeat-step
                                          (min constants/lexical-lit-repeat-cap
                                               (max 0 (dec lit-count))))
                                       (if (and lit? (lexical/verbatim-literal-match?* matcher cand))
                                         constants/lexical-verbatim-lit-bonus
                                         0.0))
                          flat-cov (if lit?
                                     (lexical/corpus-flat-coverage terms idf-weights ft)
                                     0.0)
                          aux (double (or (aux-fn cand) 0.0))
                          blended (if blend-fn
                                    (double (blend-fn {:cand cand
                                                       :ft ft
                                                       :bm25f bm25f
                                                       :norm-bm25f norm-bm25f
                                                       :flat-cov flat-cov
                                                       :aux aux
                                                       :exact? exact?
                                                       :lit? lit?
                                                       :lit-count lit-count
                                                       :lit-bonus lit-bonus
                                                       :shape-bonus shape-bonus}))
                                    (if lit?
                                      (+ (* (double lit-cov-weight) flat-cov)
                                         (* (double lit-aux-weight) aux)
                                         lit-bonus
                                         shape-bonus)
                                      (+ (* (double bm25f-weight) norm-bm25f)
                                         (* (double aux-weight) aux)
                                         shape-bonus)))
                          score (if (or exact? lit?)
                                  blended
                                  (->> blended
                                       (hybrid/container-damping-for-count container-term-count false cand)
                                       (hybrid/alias-damping false cand)))]
                      (assoc cand ::tier tier ::score score))))
             (sort-by (juxt ::tier (comp - ::score) :qualified-name))
             (mapv #(apply dissoc % strip-all))
             hybrid/collapse-platforms
             (#(if limit (take limit %) %))
             vec)))))

(defn exact-relationship-count
  "Count exact execution edges among structurally qualified candidates across
  either a base Datalevin DB or an overlay-wrapped DB."
  [db candidates]
  (let [ids (->> candidates
                 (filter #(and (:structurally-qualified? %)
                               (pos? (double (:intent-score % 0.0)))))
                 (take 12) (map :id) distinct vec)]
    (if (< (count ids) 2)
      0
      (let [id-set (set ids)
            edges (graph-read/adjacent-exact
                   db ids {:directions #{:outgoing}
                           :edge-kinds flow-edge-kinds
                           :limit 2000})]
        (count (filter #(contains? id-set (:to %)) edges))))))

(defn finalize-search-response
  "Attach aggregate memberships, apply source-role preferences, run structural
  qualification when requested, and assemble final `:retrieval` telemetry."
  [db config term plan response
   {:keys [source-preference intent-rerank?]}]
  (let [result-ids (mapv :id (:results response))
        aggregate-evidence (graph-read/aggregates-for-symbols db result-ids)
        response (if (seq aggregate-evidence)
                   (update response :results
                           (fn [results]
                             (mapv (fn [candidate]
                                     (if-let [aggregates
                                              (seq (get aggregate-evidence (:id candidate)))]
                                       (assoc candidate
                                              :aggregates (vec aggregates)
                                              :retrieval-classes
                                              (conj (set (:retrieval-classes candidate))
                                                    :aggregate))
                                       candidate))
                                   results)))
                   response)
        preferred (source-role/prefer
                   (:results response) term source-preference
                   (get-in config [:context :source-role-overrides]))
        {:keys [requested resolved reason]} (:resolution preferred)
        qualified (if intent-rerank?
                    (intent/qualify term (:results preferred) plan)
                    {:results (:results preferred)
                     :provider :none :status :not-requested
                     :reordered? false})
        resolved-plan (if intent-rerank?
                        (intent/resolve-plan
                         plan (:results qualified)
                         {:exact-relationship-count
                          (exact-relationship-count db (:results qualified))})
                        plan)]
    (assoc response
           :results (:results qualified)
           :retrieval
           (assoc (:retrieval response)
                  :requested-source-preference requested
                  :resolved-source-preference resolved
                  :source-preference-reason reason
                  :source-role-counts (:role-counts preferred)
                  :source-preference-reordered? (:reordered? preferred)
                  :query-plan (dissoc resolved-plan :query-terms)
                  :structural-qualification
                  {:provider (:provider qualified)
                   :status (:status qualified)
                   :reordered? false}))))
