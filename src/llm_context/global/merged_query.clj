(ns llm-context.global.merged-query
  "Overlay-aware queries, hybrid/semantic fusion, context building, and exports.
  Clean workspaces (overlay nil) take the sub-50ms base fast path directly."
  (:require [clojure.data.json :as json]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [datalevin.core :as d]
            [llm-context.context :as context]
            [llm-context.export :as export]
            [llm-context.global.merged-view :as merged-view]
            [llm-context.global.overlay-semantic :as overlay-semantic]
            [llm-context.graph.read :as graph-read]
            [llm-context.lexical :as lexical]
            [llm-context.query :as query]
            [llm-context.ranking.constants :as constants]
            [llm-context.ranking.pipeline :as pipeline]
            [llm-context.semantic.document :as document]
            [llm-context.semantic.hybrid :as hybrid]
            [llm-context.semantic.mode :as retrieval-mode]
            [llm-context.semantic.reconcile :as reconcile]
            [llm-context.semantic.state :as state]
            [llm-context.source-role :as source-role]
            [llm-context.store :as store]))

(defn- overlay-lexical-score [text tokens norm-needle]
  (let [lower (lexical/normalize-identifier text)]
    (when (seq lower)
      (let [covered (lexical/coverage tokens [text])
            sub? (and (seq norm-needle) (str/includes? lower norm-needle))]
        (when (or (pos? covered) sub?)
          (+ (if sub? 2.0 0.0) covered))))))

(defn merged-corpus-stats
  "Return corpus-wide IDF and field avgdl statistics combining `base-graph` and
  `overlay` (`base - tombstoned + overlay`), cached per base-stats identity."
  [base-graph overlay]
  (let [base-stats (graph-read/base-corpus-stats base-graph)]
    (if-not overlay
      base-stats
      (let [cache (:merged-corpus-stats-cache overlay)
            cached (when cache @cache)]
        (if (and cached (identical? base-stats (:base cached)))
          (:stats cached)
          (let [merged (lexical/merge-corpus-stats
                        base-stats
                        (force (:tombstoned-lexical-stats overlay))
                        (force (:overlay-lexical-stats overlay)))]
            (when cache (reset! cache {:base base-stats :stats merged}))
            merged))))))

(defn- overlay-symbols
  ([overlay term limit] (overlay-symbols overlay term limit nil))
  ([overlay term limit corpus-stats]
   (let [norm-needle (lexical/normalize-identifier term)
         tokens (lexical/query-terms term)
         entries-vec (vec
                      (if-let [cached (:lexical-entries overlay)]
                        (force cached)
                        (keep (fn [sym]
                                (when-let [rec (get (:symbols-by-id overlay) (:symbol/id sym))]
                                  (let [st (:symbol/search-text sym)]
                                    {:rec rec
                                     :search-text st
                                     :norm-name (lexical/normalize-identifier (:name rec))
                                     :norm-qname (lexical/normalize-identifier (:qualified-name rec))
                                     :norm-search-text (lexical/normalize-identifier st)
                                     :search-stems (into #{} (map lexical/stem) (lexical/words st))
                                     :field-tokens (lexical/symbol-field-tokens rec)})))
                              (:raw-symbols overlay))))
         effective-stats (or corpus-stats
                             (force (:overlay-lexical-stats overlay))
                             (lexical/build-corpus-stats (map :rec entries-vec)))
         matcher (lexical/prepare-query-matcher term)
         ^java.util.TreeMap stem-index (some-> (:lexical-stem-index overlay) force)
         ^java.util.BitSet stem-hits
         (when (and stem-index (seq tokens))
           (let [bs (java.util.BitSet. (count entries-vec))]
             (doseq [t tokens :when (seq t)
                     bucket (.values (.subMap stem-index t true (str t "\uffff") true))]
               (let [^java.util.List xs bucket m (.size xs)]
                 (dotimes [i m] (.set bs (int (.get xs i))))))
             bs))
         matched
         (->> entries-vec
              (keep-indexed
               (fn [idx {:keys [rec norm-name norm-qname norm-search-text search-stems field-tokens]}]
                 (let [exact? (or (= term (:id rec)) (= term (:name rec))
                                  (= term (:qualified-name rec))
                                  (lexical/exact-identifier-match?* matcher rec))
                       lit? (pos? (lexical/exact-literal-match-count* matcher rec))
                       sub? (and (seq norm-needle)
                                 (or (str/includes? norm-name norm-needle)
                                     (str/includes? norm-qname norm-needle)))
                       text-sub? (and (seq norm-needle) (str/includes? norm-search-text norm-needle))
                       token-hit? (or text-sub?
                                      (if stem-hits
                                        (.get stem-hits idx)
                                        (boolean (some (fn [t]
                                                         (or (contains? search-stems t)
                                                             (some #(str/starts-with? % t) search-stems)))
                                                       tokens))))]
                   (when (or exact? lit? token-hit? sub?)
                     (assoc rec
                            ::field-tokens (or field-tokens (lexical/symbol-field-tokens rec))
                            ::text-sub? text-sub?
                            ::sub? sub?)))))
              vec)]
     (pipeline/rank-lexical-candidates
      term matched
      {:corpus-stats effective-stats
       :query-terms tokens
       :field-tokens-fn ::field-tokens
       :strip-keys [::field-tokens ::text-sub? ::sub?]
       :limit limit
       :blend-fn (fn [{:keys [cand bm25f norm-bm25f flat-cov lit? lit-bonus shape-bonus]}]
                   (let [text-sub? (boolean (::text-sub? cand))
                         sub? (boolean (::sub? cand))]
                     (+ (cond
                          lit? (+ (if text-sub? 2.0 0.0) flat-cov)
                          (pos? bm25f) (+ (if text-sub? 0.25 0.0) norm-bm25f)
                          text-sub? 1.0
                          sub? 0.5
                          :else 0.1)
                        lit-bonus shape-bonus)))}))))

(defn- overlay-aggregate-symbols [overlay term limit]
  (let [needle (str/lower-case term)
        tokens (lexical/query-terms term)]
    (->> (:raw-aggregates overlay)
         (keep (fn [agg]
                 (when-let [score (overlay-lexical-score (:aggregate/search-text agg) tokens needle)]
                   (when-let [sym (get-in overlay [:symbols-by-id (:aggregate/owner agg)])]
                     (assoc sym
                            :retrieval-classes #{:aggregate}
                            :aggregates (get-in overlay [:aggregates-by-owner (:id sym)] [])
                            ::score score)))))
         (sort-by (juxt #(- (double (::score %))) :qualified-name))
         (take limit)
         (mapv #(dissoc % ::score)))))

(defn- merged-field-tokens-fn [base-db overlay]
  (let [ov-by-id (some-> (:lexical-entries-by-id overlay) force)
        ov-entries (when-not ov-by-id (some-> (:lexical-entries overlay) force))
        ov-syms (:symbols-by-id overlay)
        base-ft-fn (graph-read/field-tokens-lookup base-db)]
    (fn [h]
      (let [id (:id h)]
        (or (when ov-by-id (get ov-by-id id))
            (when ov-entries (some #(when (= id (:id (:rec %))) (:field-tokens %)) ov-entries))
            (if (contains? ov-syms id)
              (lexical/symbol-field-tokens h)
              (base-ft-fn h)))))))

(defn symbols
  ([base-graph overlay term] (symbols base-graph overlay term 128))
  ([base-graph overlay term limit]
   (if-not overlay
     (query/symbols base-graph term limit)
     (let [limit (long (or limit 128))
           tombstone-files (:tombstone-file-ids overlay)
           ov-ids (set (keys (:symbols-by-id overlay)))
           corpus-stats (merged-corpus-stats base-graph overlay)
           base-hits (->> (query/symbols base-graph term (min 240 (* 2 limit)))
                          (remove #(or (contains? tombstone-files (:file-id %))
                                       (contains? ov-ids (:id %)))))
           ov-hits (overlay-symbols overlay term (* 2 limit) corpus-stats)
           indexed (fn [xs] (map-indexed (fn [i h] (assoc h ::rank i)) xs))]
       (pipeline/rank-lexical-candidates
        term (vec (concat (indexed ov-hits) (indexed base-hits)))
        {:corpus-stats corpus-stats
         :field-tokens-fn (merged-field-tokens-fn (store/database base-graph) overlay)
         :aux-score-fn #(/ 1.0 (inc (double (::rank %))))
         :strip-keys [::rank]
         :lit-cov-weight 1.0
         :lit-aux-weight constants/lexical-merged-lit-aux-weight
         :limit limit})))))

(defn symbol-suggestions [base-graph overlay term]
  (if-not overlay
    (query/symbol-suggestions base-graph term)
    (let [maximum (max 2 (min 5 (quot (inc (count term)) 3)))
          tombstone-files (:tombstone-file-ids overlay)
          ov-ids (set (keys (:symbols-by-id overlay)))
          cand-sugs (remove #(contains? ov-ids (:id %)) (query/symbol-suggestions base-graph term))
          cand-by-id (if (seq cand-sugs)
                       (graph-read/symbols-by-ids (store/database base-graph) (mapv :id cand-sugs))
                       {})
          base-sugs (filter #(when-let [rec (get cand-by-id (:id %))]
                               (not (contains? tombstone-files (:file-id rec))))
                            cand-sugs)
          ov-sugs (keep (fn [{:keys [id name qualified-name platform]}]
                          (let [d (query/edit-distance term name)]
                            (when (<= d maximum)
                              {:id id :qualified-name qualified-name :platform platform :edit-distance d})))
                        (vals (:symbols-by-id overlay)))]
      (->> (concat ov-sugs base-sugs)
           (sort-by (juxt :edit-distance :qualified-name :id))
           (take 8)
           vec))))

(defn find-symbol [base-graph overlay term]
  (if-not overlay
    (query/find-symbol base-graph term)
    (let [merged-db (store/database (merged-view/wrap-graph base-graph overlay))]
      (if-let [exact (seq (query/exact-symbol-matches merged-db term 128))]
        (vec exact)
        (let [matches (symbols base-graph overlay term 128)
              case-exact (filterv #(lexical/exact-identifier-match? term %) matches)]
          (cond
            (seq case-exact) case-exact
            (seq matches) matches
            :else {:matches [] :suggestions (symbol-suggestions base-graph overlay term)}))))))

(defn outline
  ([base-graph overlay target] (query/outline (merged-view/wrap-graph base-graph overlay) target))
  ([base-graph overlay target opts] (query/outline (merged-view/wrap-graph base-graph overlay) target opts)))

(defn outline-command [base-graph overlay args]
  (query/outline-command (merged-view/wrap-graph base-graph overlay) args))

(defn files
  ([base-graph overlay] (query/files (merged-view/wrap-graph base-graph overlay)))
  ([base-graph overlay pattern] (query/files (merged-view/wrap-graph base-graph overlay) pattern)))

(defn files-command [base-graph overlay args]
  (query/files-command (merged-view/wrap-graph base-graph overlay) args))

(defn- resolve-overlay-symbols [base-db overlay ids]
  (let [ov-syms (:symbols-by-id overlay)
        tombstone-syms (:tombstone-symbol-ids overlay)
        missing (into [] (comp (remove #(or (contains? ov-syms %) (contains? tombstone-syms %)))
                               (distinct))
                      ids)
        base-syms (if (seq missing) (graph-read/symbols-by-ids base-db missing) {})]
    (fn [id] (or (get ov-syms id) (get base-syms id)))))

(defn callers [base-graph overlay target]
  (if-not overlay
    (query/callers base-graph target)
    (let [merged-db (store/database (merged-view/wrap-graph base-graph overlay))
          {:keys [ids platform]} (query/cljc-sibling-ids merged-db target)
          removed-syms (:removed-symbol-ids overlay)
          active-ids (remove #(contains? removed-syms %) ids)
          tombstone-syms (:tombstone-symbol-ids overlay)
          base-db (store/database base-graph)]
      (if (empty? active-ids)
        []
        (let [base-rows (remove #(contains? tombstone-syms (:id %)) (query/callers base-graph target))
              ov-edges (mapcat #(filter (fn [e] (and (= :resolution/exact (:edge/resolution e))
                                                     (not= :edge.kind/contains (:edge/kind e))))
                                        (get-in overlay [:edges-by-to %]))
                               active-ids)
              lookup-sym (resolve-overlay-symbols base-db overlay (map :edge/from ov-edges))
              ov-rows (keep (fn [e]
                              (when-let [c (lookup-sym (:edge/from e))]
                                {:id (:id c) :name (:qualified-name c) :file (:file c)
                                 :line (or (:source/start-line e) 1)
                                 :platform (:platform c) :evidence (:edge/evidence e)}))
                            ov-edges)
              other-ids (vec (filter #(and (not= % target) (d/entid base-db [:symbol/id %])) active-ids))
              sibling-rows
              (when (seq other-ids)
                (->> (store/query
                      base-graph
                      '[:find ?caller-id ?caller-name ?path ?line ?platform ?evidence
                        :in $ [?target ...]
                        :where [?callee :symbol/id ?target] [?edge :edge/to ?callee]
                        [?edge :edge/from ?caller] [?edge :edge/resolution :resolution/exact]
                        [?edge :edge/kind ?kind] [(not= ?kind :edge.kind/contains)]
                        [?edge :edge/evidence ?evidence] [?caller :symbol/id ?caller-id]
                        [?caller :symbol/qualified-name ?caller-name] [?caller :symbol/platform ?platform]
                        [?caller :symbol/file ?file] [?file :file/path ?path]
                        [(get-else $ ?edge :source/start-line 1) ?line] :limit 200]
                      [other-ids])
                     (map (fn [[id name path line plat ev]]
                            {:id id :name name :file path :line line :platform plat :evidence ev}))
                     (remove #(contains? tombstone-syms (:id %)))))]
          (query/deduplicate-callers platform 100 (concat base-rows sibling-rows ov-rows)))))))

(defn callees
  ([base-graph overlay source] (callees base-graph overlay source {}))
  ([base-graph overlay source {:keys [include-external?] :as opts}]
   (if-not overlay
     (query/callees base-graph source opts)
     (let [base-db (store/database base-graph)
           removed-syms (:removed-symbol-ids overlay)
           suppressed-refs (:suppressed-reference-ids overlay)
           base-rows (when-not (contains? (:tombstone-symbol-ids overlay) source)
                       (->> (query/callees base-graph source
                                           (cond-> opts (and include-external? (seq suppressed-refs)) (assoc :include-ref-id? true)))
                            (remove #(if (:id %)
                                       (contains? removed-syms (:id %))
                                       (and (= :external (:classification %))
                                            (contains? suppressed-refs (:reference-id %)))))
                            (map #(dissoc % :reference-id))))
           exact-edges (filter #(= :resolution/exact (:edge/resolution %))
                               (get-in overlay [:edges-by-from source]))
           lookup-sym (resolve-overlay-symbols
                       base-db overlay (remove #(str/starts-with? (str %) "topic:") (map :edge/to exact-edges)))
           ov-edges (keep (fn [e]
                            (when-let [t (lookup-sym (:edge/to e))]
                              {:id (:id t) :name (:qualified-name t) :line (or (:source/start-line e) 1)
                               :platform (:platform t) :kind (:edge/kind e) :evidence (:edge/evidence e)}))
                          exact-edges)
           ov-ext (when include-external?
                    (keep (fn [r]
                            (when (= :external (:reference/classification r))
                              {:target (:reference/target-text r) :line (or (:source/start-line r) 1)
                               :kind (:reference/kind r) :evidence (:reference/evidence r)
                               :classification :external}))
                          (get-in overlay [:references-by-symbol source])))]
       (vec (concat (->> (concat (filter :id base-rows) ov-edges) (sort-by (juxt :name :line :id)) (take 100))
                    (->> (concat (remove :id base-rows) ov-ext) (sort-by (juxt :target :line)) (take 100))))))))

(defn effects [base-graph overlay]
  (if-not overlay
    (query/effects base-graph)
    (let [tombstone-syms (:tombstone-symbol-ids overlay)
          base-rows (remove #(contains? tombstone-syms (:symbol-id %)) (query/effects base-graph))
          ov-rows (map (fn [eff]
                         (let [sym (get-in overlay [:symbols-by-id (:effect/symbol eff)])]
                           {:kind (:effect/kind eff) :symbol-id (:effect/symbol eff)
                            :symbol (:qualified-name sym) :file (:file sym)
                            :line (or (:source/start-line eff) 1)
                            :detail (:effect/detail eff) :confidence (:effect/confidence eff)}))
                       (:effects overlay))]
      (->> (concat base-rows ov-rows) (sort-by (juxt :file :line :symbol-id)) vec))))

(defn unresolved
  ([base-graph overlay] (unresolved base-graph overlay {}))
  ([base-graph overlay {:keys [file platform kind classification]
                        :or {classification #{:unresolved :ambiguous}} :as opts}]
   (if-not overlay
     (query/unresolved base-graph opts)
     (let [classes (if (set? classification) classification #{classification})
           tombstone-syms (:tombstone-symbol-ids overlay)
           suppressed (:suppressed-reference-ids overlay)
           base-rows (when-not (and file (contains? (:tombstone-paths overlay) file))
                       (->> (query/unresolved base-graph (cond-> opts (seq suppressed) (assoc :include-ref-id? true)))
                            (remove #(or (contains? tombstone-syms (:from-id %))
                                         (and (seq suppressed) (contains? suppressed (:reference-id %)))))
                            (map #(dissoc % :reference-id))))
           ov-rows (keep (fn [r]
                           (let [sym (get-in overlay [:symbols-by-id (:reference/symbol r)])
                                 cls (:reference/classification r) rk (:reference/kind r)
                                 rp (:platform sym) rpath (:file sym)]
                             (when (and (contains? classes cls)
                                        (or (nil? file) (= file rpath))
                                        (or (nil? platform) (= platform rp))
                                        (or (nil? kind) (= kind rk)))
                               {:kind rk :target (:reference/target-text r) :from-id (:reference/symbol r)
                                :from (:qualified-name sym) :file rpath :line (or (:source/start-line r) 1)
                                :platform rp :classification cls :evidence (:reference/evidence r)})))
                         (:references overlay))]
       (->> (concat base-rows ov-rows) (sort-by (juxt :file :line :target)) (take 500) vec)))))

(defn topic-relationships
  ([base-graph overlay topic] (topic-relationships base-graph overlay topic {}))
  ([base-graph overlay topic {:keys [edge-kind] :as opts}]
   (if-not overlay
     (query/topic-relationships base-graph topic opts)
     (let [base-db (store/database base-graph)
           tombstone-syms (:tombstone-symbol-ids overlay)
           base-rows (remove #(contains? tombstone-syms (:symbol-id %))
                             (query/topic-relationships base-graph topic opts))
           ov-topics (or (some-> (get-in overlay [:topics-by-id topic]) vector)
                         (get-in overlay [:topics-by-key topic])
                         (some-> (get (graph-read/topics-by-ids base-db [topic]) topic) vector)
                         (map (fn [[id kind k plat]] {:id id :kind kind :key k :platform plat})
                              (d/q '[:find ?id ?kind ?key ?platform :in $ ?key
                                     :where [?t :topic/key ?key] [?t :topic/id ?id]
                                     [?t :topic/kind ?kind] [?t :topic/platform ?platform]]
                                   base-db topic)))
           ov-edges (mapcat (fn [t]
                              (keep #(when (or (nil? edge-kind) (= edge-kind (:edge/kind %))) [t %])
                                    (get-in overlay [:edges-by-to (:id t)])))
                            ov-topics)
           lookup-sym (resolve-overlay-symbols base-db overlay (map (comp :edge/from second) ov-edges))
           ov-rows (keep (fn [[t e]]
                           (when-let [sym (lookup-sym (:edge/from e))]
                             {:topic-id (:id t) :topic-kind (:kind t) :key (:key t)
                              :relationship (:edge/kind e) :symbol-id (:id sym) :symbol (:qualified-name sym)
                              :platform (:platform sym) :file (:file sym)
                              :line (or (:source/start-line e) 1) :evidence (:edge/evidence e)}))
                         ov-edges)]
       (->> (concat base-rows ov-rows) (sort-by (juxt :relationship :symbol :line)) (take 200) vec)))))

(defn surviving-base-candidate?
  "Return true when a base LateOn candidate remains valid under the overlay:
  deleted/modified-doc symbols are rejected, while untouched symbols in
  modified files stay fresh when their document-hash matches."
  [tombstone-file-ids reusable-hashes stale-syms candidate]
  (let [{:keys [llm_symbol_id llm_file_id llm_document_hash]} (:metadata candidate)]
    (cond
      (contains? stale-syms llm_symbol_id) false
      (contains? reusable-hashes llm_symbol_id) (= llm_document_hash (get reusable-hashes llm_symbol_id))
      (contains? tombstone-file-ids llm_file_id) false
      :else true)))

(defn retrieve-base-semantic-with-overfetch!
  "Query the base NextPlaid index and execute one bounded over-fetch when
  overlay staleness rejects many candidates and starves target-k."
  [base-graph overlay semantic-client config term
   {:keys [mode semantic-timeout-ms candidate-count delta]}]
  (let [lateon (get-in config [:semantic :lateon-code])
        target-k (long (or candidate-count (:candidate-count lateon) 100))
        tombstone-file-count (count (:tombstone-file-ids overlay))
        initial-k (if (and overlay (not= :fts-only (retrieval-mode/normalize mode))
                           (>= tombstone-file-count 8) (<= target-k 100))
                    (min 200 (+ target-k (min 60 (* 4 tombstone-file-count))))
                    target-k)
        effective-timeout (long (or semantic-timeout-ms (:query-timeout-ms lateon) 1500))
        started (System/currentTimeMillis)
        first-attempt (query/semantic-search-attempt
                       semantic-client config term
                       {:mode mode :semantic-timeout-ms effective-timeout :candidate-count initial-k})]
    (if (or (nil? overlay) (= :fts-only (retrieval-mode/normalize mode))
            (not= :ok (:status first-attempt)) (empty? (:candidates first-attempt)))
      first-attempt
      (let [raw (:candidates first-attempt)
            delta (or delta (overlay-semantic/semantic-delta base-graph overlay config))
            surviving (count (filter #(surviving-base-candidate?
                                       (:tombstone-file-ids overlay)
                                       (:reusable-base-hashes delta)
                                       (:stale-base-symbol-ids delta) %)
                                     raw))
            rejected (- (count raw) surviving)
            remaining-ms (- effective-timeout (- (System/currentTimeMillis) started))]
        (if (and (pos? rejected)
                 (or (< surviving (min target-k 40)) (>= rejected 10))
                 (>= (count raw) target-k)
                 (>= remaining-ms 150))
          (let [overfetch-k (min 200 (+ target-k (* 2 rejected)))
                second-attempt (query/semantic-search-attempt
                                semantic-client config term
                                {:mode mode :semantic-timeout-ms remaining-ms :candidate-count overfetch-k})]
            (if (and (= :ok (:status second-attempt)) (seq (:candidates second-attempt)))
              (assoc second-attempt
                     :latency-ms (+ (long (:latency-ms first-attempt 0)) (long (:latency-ms second-attempt 0)))
                     :overfetched? true :overfetch-candidate-count overfetch-k)
              first-attempt))
          first-attempt)))))

(defn intent-lexical-results
  "Retrieve bounded lexical and (when intent-rerank? is true) aggregate candidates
  across the base graph and overlay."
  [base-graph overlay term candidate-limit intent-rerank?]
  (if-not overlay
    (query/intent-lexical-results base-graph term candidate-limit intent-rerank?)
    (let [lexical-sym (symbols base-graph overlay term candidate-limit)
          lexical-agg (when intent-rerank?
                        (let [tombstones (:tombstone-file-ids overlay)
                              ov-ids (set (keys (:symbols-by-id overlay)))]
                          (concat (overlay-aggregate-symbols overlay term candidate-limit)
                                  (remove #(or (contains? tombstones (:file-id %))
                                               (contains? ov-ids (:id %)))
                                          (query/aggregate-symbols base-graph term candidate-limit)))))]
      (query/merge-intent-candidates (concat lexical-sym lexical-agg) candidate-limit))))

(defn calibrate-overlay-semantic-scores
  "Calibrate exact float32 overlay MaxSim scores onto quantized NextPlaid base scores."
  ([fresh-base ov-cands] (calibrate-overlay-semantic-scores fresh-base ov-cands {}))
  ([fresh-base ov-cands {:keys [quantization-scale]}]
   (if (or (empty? fresh-base) (empty? ov-cands))
     (vec ov-cands)
     (let [scale (double (or quantization-scale constants/overlay-semantic-quantization-scale))]
       (mapv #(update % :score (fn [s] (* (double s) scale))) ov-cands)))))

(defn- fuse-merged-search
  [base-graph overlay config term semantic-attempt overlay-candidates
   {:keys [mode source-preference intent-rerank? seed-mode max-seeds
           precomputed-lexical-results ranking-weights include-features?]}]
  (let [merged-graph (merged-view/wrap-graph base-graph overlay)
        db (store/database merged-graph)
        mode (retrieval-mode/normalize (or mode (:mode semantic-attempt) retrieval-mode/default))
        source-preference (source-role/normalize-preference (or source-preference :none))
        plan (pipeline/analyze-search-plan config term
                                           {:intent-rerank? intent-rerank? :seed-mode seed-mode :max-seeds max-seeds})
        candidate-limit (or (:candidate-count plan) (get-in config [:semantic :lateon-code :candidate-count]) 100)
        lexical-results (cond
                          (= :lateon-only mode) []
                          (some? precomputed-lexical-results) precomputed-lexical-results
                          :else (intent-lexical-results base-graph overlay term candidate-limit intent-rerank?))
        lex-by-id (into {} (map (juxt :id identity)) lexical-results)
        ov-syms-map (:symbols-by-id overlay)
        response
        (if (= :fts-only mode)
          (hybrid/fts-explain lexical-results)
          (let [lateon (get-in config [:semantic :lateon-code])
                delta (overlay-semantic/semantic-delta base-graph overlay config)
                ov-map? (map? overlay-candidates)
                ov-cands (vec (if ov-map? (:candidates overlay-candidates) overlay-candidates))
                raw-base (:candidates semantic-attempt)
                surviving-base (filter #(surviving-base-candidate?
                                         (:tombstone-file-ids overlay)
                                         (:reusable-base-hashes delta)
                                         (:stale-base-symbol-ids delta) %)
                                       raw-base)
                base-ids (mapv #(get-in % [:metadata :llm_symbol_id]) surviving-base)
                base-db (store/database base-graph)
                base-from-lex (into {} (keep (fn [id]
                                               (when-not (contains? ov-syms-map id)
                                                 (when-let [r (get lex-by-id id)] [id r]))))
                                    base-ids)
                missing-base (vec (remove #(contains? base-from-lex %) base-ids))
                base-syms (cond-> base-from-lex (seq missing-base) (merge (graph-read/symbols-by-ids base-db missing-base)))
                op-state (assoc (graph-read/semantic-candidate-state (store/semantic-database base-graph) reconcile/provider base-ids)
                                :graph-revision (document/graph-revision base-db)
                                :watermark-revision (:semantic.watermark/graph-revision (state/watermark base-graph reconcile/provider)))
                fresh-base (vec (filter #(hybrid/current-candidate? lateon base-syms op-state %) surviving-base))
                all-semantic (hybrid/collapse-chunks (concat fresh-base (calibrate-overlay-semantic-scores fresh-base ov-cands)))
                semantic-ids (mapv #(get-in % [:metadata :llm_symbol_id]) all-semantic)
                sem-score-by-id (into {} (keep (fn [c] (when-let [sid (get-in c [:metadata :llm_symbol_id])] [sid (:score c)])))
                                      all-semantic)
                lexical-ids (if (= :lateon-only mode) [] (vec (keep :id lexical-results)))
                all-ids (distinct (concat lexical-ids semantic-ids))
                known-syms (merge base-syms (select-keys lex-by-id all-ids) (select-keys ov-syms-map all-ids))
                missing-all (vec (remove #(contains? known-syms %) all-ids))
                all-syms (cond-> known-syms (seq missing-all) (merge (graph-read/symbols-by-ids db missing-all)))
                hybrid? (= :hybrid mode)
                pref-resolved (:resolved (source-role/resolve-preference source-preference term))
                results (hybrid/fuse-ranked-ids
                         all-syms term lexical-ids semantic-ids
                         (when hybrid?
                           (cond-> {:semantic-score-by-id sem-score-by-id
                                    :caller-counts (graph-read/production-caller-counts db all-ids)
                                    :corpus-stats (merged-corpus-stats base-graph overlay)
                                    :field-tokens-fn (merged-field-tokens-fn base-db overlay)
                                    :candidate-edges (graph-read/candidate-subgraph-edges
                                                      db (vec (distinct (concat (take 25 lexical-ids) (take 25 semantic-ids)))))
                                    :production-only? (= :production pref-resolved)
                                    :source-role-overrides (get-in config [:context :source-role-overrides])
                                    :include-features? (boolean include-features?)}
                             ranking-weights (assoc :ranking-weights ranking-weights))))
                telemetry (::hybrid/telemetry (meta results))
                raw-count (+ (count raw-base) (count ov-cands))
                sem-status (cond
                             (and (seq ov-cands) (#{:unavailable :no-matches} (:status semantic-attempt))) :ok
                             (and (= :ok (:status semantic-attempt)) (zero? raw-count)) :no-matches
                             :else (:status semantic-attempt))]
            {:results results
             :retrieval (cond-> {:mode mode :status sem-status :latency-ms (:latency-ms semantic-attempt 0)
                                 :requested-timeout-ms (:requested-timeout-ms semantic-attempt)
                                 :effective-timeout-ms (:effective-timeout-ms semantic-attempt)
                                 :fallback? (and hybrid? (not= :ok sem-status))
                                 :raw-candidate-count raw-count
                                 :accepted-fresh-candidate-count (count all-semantic)
                                 :rejected-stale-candidate-count (max 0 (- (count raw-base) (count fresh-base)))
                                 :overlay-semantic-freshness (if ov-map? (or (:overlay-semantic-freshness overlay-candidates) :complete) :complete)
                                 :overlay-reused-base-symbols (:reused-count delta)
                                 :overlay-delta-chunks (:delta-chunk-count delta)
                                 :overlay-encoded-chunks (if ov-map? (or (:delta-chunks-encoded overlay-candidates) (count ov-cands)) (count ov-cands))}
                          (:qpp telemetry) (assoc :qpp (:qpp telemetry))
                          (:contrastive telemetry) (assoc :contrastive? true)
                          (:overfetched? semantic-attempt)
                          (assoc :base-overfetched? true :base-overfetch-candidate-count (:overfetch-candidate-count semantic-attempt))
                          (:error semantic-attempt) (assoc :error (:error semantic-attempt)))}))]
    (pipeline/finalize-search-response
     db config term plan response {:source-preference source-preference :intent-rerank? intent-rerank?})))

(defn search-explain
  ([base-graph overlay semantic-client config term opts]
   (search-explain base-graph overlay semantic-client config term opts nil))
  ([base-graph overlay semantic-client config term opts overlay-semantic-candidates]
   (if-not overlay
     (query/search-explain base-graph semantic-client config term opts)
     (let [mode (retrieval-mode/normalize (or (:mode opts) retrieval-mode/default))
           attempt (query/semantic-search-attempt
                    semantic-client config term
                    {:mode mode :semantic-timeout-ms (:semantic-timeout-ms opts)
                     :candidate-count (:candidate-count opts)})]
       (fuse-merged-search base-graph overlay config term attempt
                           (or overlay-semantic-candidates []) opts)))))

(defn search-explain-with-attempt
  [base-graph overlay config term semantic-attempt overlay-candidates opts]
  (if-not overlay
    (query/search-explain-with-attempt base-graph config term semantic-attempt opts)
    (fuse-merged-search base-graph overlay config term semantic-attempt
                        (or overlay-candidates []) opts)))

(defn stats [base-graph overlay] (query/stats (merged-view/wrap-graph base-graph overlay)))
(defn entry-points [base-graph overlay] (query/entry-points (merged-view/wrap-graph base-graph overlay)))
(defn transitive-callees [base-graph overlay source opts]
  (query/transitive-callees (merged-view/wrap-graph base-graph overlay) source opts))

(defn resolve-symbol-focus [base-graph overlay focus limit]
  (let [db (store/database (merged-view/wrap-graph base-graph overlay))
        exact (seq (graph-read/exact-symbols db focus limit))
        matches (or exact (seq (symbols base-graph overlay focus limit)))
        selected (mapv (fn [idx sym]
                         {:id (:id sym) :name (:name sym) :qualified-name (:qualified-name sym)
                          :rank (inc idx) :matched-by (if exact #{:exact} #{:fts})})
                       (range) matches)]
    (when-not (seq selected)
      (throw (ex-info (str "No symbol matches context focus: " focus)
                      {:exit-code 2 :focus focus :suggestions (symbol-suggestions base-graph overlay focus)})))
    {:mode :symbol :strategy (if exact :exact :lexical) :selected selected :alternatives []}))

(defn build-context [base-graph overlay options resolution-fn]
  (let [merged-graph (merged-view/wrap-graph base-graph overlay)]
    (context/build-from-seeds merged-graph options (resolution-fn merged-graph))))

(def ^:private export-keys
  [:entity/type :file/id :file/path :file/language :file/content-hash :file/size :file/modified-at
   :symbol/id :symbol/name :symbol/qualified-name :symbol/kind :symbol/signature :symbol/doc :symbol/file
   :edge/id :edge/kind :edge/target-text :edge/resolution :edge/confidence :edge/from :edge/to
   :effect/id :effect/kind :effect/detail :effect/confidence :effect/symbol
   :source/start-line :source/start-column :source/end-line :source/end-column :source/snippet])

(defn- export-entities-merged [base-graph overlay]
  (let [tombstone-files (:tombstone-file-ids overlay)
        tombstone-syms (:tombstone-symbol-ids overlay)
        removed-syms (:removed-symbol-ids overlay)
        suppressed (:suppressed-reference-ids overlay)
        surviving (remove (fn [e]
                            (case (:entity/type e)
                              :entity.type/file (contains? tombstone-files (:file/id e))
                              :entity.type/symbol (contains? tombstone-syms (:symbol/id e))
                              :entity.type/edge (or (contains? tombstone-syms (:edge/from e))
                                                    (contains? removed-syms (:edge/to e)))
                              :entity.type/effect (contains? tombstone-syms (:effect/symbol e))
                              :entity.type/reference (or (contains? tombstone-syms (:reference/symbol e))
                                                         (contains? suppressed (:reference/id e)))
                              false))
                          (export/entities base-graph))
        ov-exportable (->> (concat (vals (:files-by-path overlay)) (:entities overlay))
                           (filter #(#{:entity.type/file :entity.type/symbol
                                       :entity.type/edge :entity.type/effect}
                                     (:entity/type %)))
                           (map #(select-keys % export-keys)))]
    (->> (concat surviving ov-exportable)
         (sort-by (juxt :entity/type #(or (:file/id %) (:symbol/id %) (:edge/id %) (:effect/id %))))
         vec)))

(defn export-render [base-graph overlay format]
  (cond
    (not overlay) (export/render base-graph format)
    (= :markdown format) (export/summary-markdown (merged-view/wrap-graph base-graph overlay))
    :else
    (let [entities (export-entities-merged base-graph overlay)
          payload {:schema/version export/schema-version :entities entities}]
      (case format
        :edn (with-out-str (pprint/pprint payload))
        :json (json/write-str (export/json-ready payload))
        :jsonl (str (str/join "\n" (map #(json/write-str (export/json-ready %)) entities)) "\n")
        (throw (ex-info (str "Unsupported export format: " (name format))
                        {:exit-code 2 :format format}))))))
