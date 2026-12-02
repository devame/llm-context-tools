(ns llm-context.ranking.pipeline
  "Shared ranking and orchestration helpers unifying lexical scoring, query
  planning, router advisory filtering, candidate reranking hydration, and
  response finalization across base and overlay query paths."
  (:require [clojure.string :as str]
            [llm-context.graph.read :as graph-read]
            [llm-context.intent :as intent]
            [llm-context.intent.reranker :as learned-reranker]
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

(defn router-strategy-for-search
  "Select a confident router advisory shape (:lookup, :flow, :set) when
  automatic multi-seed planning or hybrid prose retrieval is active."
  [config term plan mode intent-advisory]
  (let [minimum-margin (get-in config [:context :query-router :minimum-margin])]
    (when (or (= :auto (:requested-seed-mode plan))
              (and (= :hybrid mode) (prose-search-query? term)))
      (intent/confident-advisory-shape intent-advisory minimum-margin))))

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

(defn hydrate-reranker-candidates
  "Hydrate {:calls :called-by :effects} onto the bounded prefix of `candidates`
  passed to the learned reranker, preserving any pre-populated fields."
  [db candidates limit]
  (let [candidates (vec candidates)
        n (min (count candidates) (max 0 (long (or limit 0))))]
    (if (zero? n)
      candidates
      (let [prefix-ids (mapv :id (subvec candidates 0 n))
            ctx-by-id (graph-read/reranker-context-for-symbols db prefix-ids)]
        (into (mapv (fn [c]
                      (if-let [ctx (get ctx-by-id (:id c))]
                        (cond-> c
                          (and (empty? (:calls c)) (seq (:calls ctx)))
                          (assoc :calls (:calls ctx))
                          (and (empty? (:called-by c)) (seq (:called-by ctx)))
                          (assoc :called-by (:called-by ctx))
                          (and (empty? (:effects c)) (seq (:effects ctx)))
                          (assoc :effects (:effects ctx)))
                        c))
                    (subvec candidates 0 n))
              (subvec candidates n))))))

(defn should-rerank-search?
  "True when normal `query search` should run calibrated learned reranking:
  multi-word prose :hybrid queries when reranking is available and enabled, and
  neither a Tier-0 exact identifier nor a Tier-1 literal match holds rank 1."
  [config candidate-reranker mode term candidates]
  (let [reranker-cfg (get-in config [:context :candidate-reranker])]
    (and (= :hybrid mode)
         (true? (:enabled reranker-cfg))
         (true? (:search-enabled reranker-cfg true))
         (learned-reranker/available? candidate-reranker)
         (prose-search-query? term)
         (let [top (first candidates)]
           (not (and top
                     (or (lexical/exact-identifier-match? term top)
                         (lexical/exact-literal-match? term top))))))))

(defn apply-reranker
  "Apply learned candidate reranking for `--intent` flows or eligible prose
  hybrid searches, hydrating graph context only for the scored prefix."
  [db config candidate-reranker term candidates
   {:keys [mode intent-rerank? resolved-source-preference precomputed-query-embedding]}]
  (let [reranker-cfg (get-in config [:context :candidate-reranker])
        search-rerank? (and (not intent-rerank?)
                            (should-rerank-search? config candidate-reranker mode term candidates))]
    (if-not (or intent-rerank? search-rerank?)
      {:results (vec candidates)
       :provider :none :status :not-requested
       :candidate-count 0 :cache-hits 0 :cache-misses 0
       :latency-ms 0 :reordered? false}
      (let [cand-limit (if intent-rerank?
                         (or (:candidate-count reranker-cfg) 50)
                         (or (:search-candidate-count reranker-cfg) 25))
            timeout-ms (if intent-rerank?
                         (or (:query-timeout-ms reranker-cfg) 5000)
                         (or (:search-timeout-ms reranker-cfg) 250))
            preferred-role (when (contains? #{:production :test} resolved-source-preference)
                             resolved-source-preference)
            hydrated (if (and (:enabled reranker-cfg true)
                              (learned-reranker/available? candidate-reranker))
                       (hydrate-reranker-candidates db candidates cand-limit)
                       (vec candidates))]
        (learned-reranker/safely-rerank
         candidate-reranker term hydrated
         (cond-> (assoc reranker-cfg
                        :candidate-count cand-limit
                        :query-timeout-ms timeout-ms)
           preferred-role (assoc :preferred-role preferred-role)
           precomputed-query-embedding
           (assoc :precomputed-query-embedding precomputed-query-embedding)))))))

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
  "Attach aggregate memberships, apply source-role preferences and candidate
  reranking, run structural qualification when requested, and assemble final
  `:retrieval` telemetry."
  [db config term plan response
   {:keys [mode source-preference intent-rerank? intent-advisory
           candidate-reranker precomputed-rerank-query include-features? agg-cache]}]
  (let [result-ids (mapv :id (:results response))
        aggregate-evidence (if (and agg-cache
                                    (every? #(contains? (:all-id-set agg-cache) %) result-ids))
                             (select-keys (:by-id agg-cache) result-ids)
                             (graph-read/aggregates-for-symbols db result-ids))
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
        reranked (apply-reranker
                  db config candidate-reranker term (:results preferred)
                  {:mode mode
                   :intent-rerank? intent-rerank?
                   :resolved-source-preference resolved
                   :precomputed-query-embedding precomputed-rerank-query})
        minimum-margin (get-in config [:context :query-router :minimum-margin])
        advisory-shape (when (= :auto (:requested-seed-mode plan))
                         (intent/confident-advisory-shape
                          intent-advisory minimum-margin))
        qualification-plan (cond-> plan
                             advisory-shape (assoc :advisory-shape advisory-shape))
        qualified (if intent-rerank?
                    (intent/qualify term (:results reranked)
                                    qualification-plan)
                    {:results (:results reranked)
                     :provider :none :status :not-requested
                     :reordered? false})
        resolved-plan (if intent-rerank?
                        (intent/resolve-plan
                         plan (:results qualified)
                         {:advisory (or intent-advisory
                                        {:provider :none :status :not-requested})
                          :minimum-advisory-margin minimum-margin
                          :exact-relationship-count
                          (exact-relationship-count db (:results qualified))})
                        plan)]
    (assoc response
           :results (cond-> (:results qualified)
                      include-features?
                      (->> (mapv (fn [c]
                                   (if (map? (:features c))
                                     (assoc-in c [:features :z-reranker]
                                               (double (or (:rerank-z-score c) 0.0)))
                                     c)))))
           :retrieval
           (assoc (:retrieval response)
                  :requested-source-preference requested
                  :resolved-source-preference resolved
                  :source-preference-reason reason
                  :source-role-counts (:role-counts preferred)
                  :source-preference-reordered? (:reordered? preferred)
                  :query-plan (dissoc resolved-plan :query-terms)
                  :reranker (select-keys
                             reranked
                             [:provider :status :reason :detail :model
                              :model-revision :candidate-count
                              :cache-hits :cache-misses :latency-ms
                              :reordered?])
                  :structural-qualification
                  {:provider (:provider qualified)
                   :status (:status qualified)
                   :reordered? false}))))
