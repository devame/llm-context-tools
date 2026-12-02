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
            [llm-context.query :as query]
            [llm-context.ranking.constants :as constants]
            [llm-context.ranking.pipeline :as pipeline]
            [llm-context.semantic.document :as document]
            [llm-context.semantic.hybrid :as hybrid]
            [llm-context.lexical :as lexical]
            [llm-context.semantic.mode :as retrieval-mode]
            [llm-context.semantic.reconcile :as reconcile]
            [llm-context.semantic.state :as state]
            [llm-context.source-role :as source-role]
            [llm-context.store :as store]))

(defn- tokenize-terms [query-str]
  (lexical/query-terms query-str))

(defn- overlay-lexical-score
  "Term coverage of `text`, plus a bonus when the normalized query appears
  verbatim. Nil when nothing matches."
  [text tokens norm-needle]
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
            (when cache
              (reset! cache {:base base-stats :stats merged}))
            merged))))))

(defn- overlay-symbols
  "Lexical symbol search over overlay symbols (exact, literals, normalized
  substring, and corpus-IDF BM25F scoring)."
  ([overlay term limit]
   (overlay-symbols overlay term limit nil))
  ([overlay term limit corpus-stats]
   (let [norm-needle (lexical/normalize-identifier term)
         tokens (tokenize-terms term)
         entries (if-let [cached (:lexical-entries overlay)]
                   (force cached)
                   (keep (fn [sym]
                           (when-let [rec (get (:symbols-by-id overlay) (:symbol/id sym))]
                             (let [search-text (:symbol/search-text sym)]
                               {:rec rec
                                :search-text search-text
                                :norm-name (lexical/normalize-identifier (:name rec))
                                :norm-qname (lexical/normalize-identifier (:qualified-name rec))
                                :norm-search-text (lexical/normalize-identifier search-text)
                                :search-stems (into #{} (map lexical/stem) (lexical/words search-text))
                                :field-tokens (lexical/symbol-field-tokens rec)})))
                         (:raw-symbols overlay)))
         effective-stats (or corpus-stats
                             (force (:overlay-lexical-stats overlay))
                             (lexical/build-corpus-stats (map :rec entries)))
         matcher (lexical/prepare-query-matcher term)
         ^java.util.TreeMap stem-index (some-> (:lexical-stem-index overlay) force)
         entries-vec (vec entries)
         ^java.util.BitSet stem-hits
         (when (and stem-index (seq tokens))
           (let [bs (java.util.BitSet. (count entries-vec))]
             (doseq [t tokens]
               (when (seq t)
                 (doseq [bucket (.values (.subMap stem-index t true (str t "\uffff") true))]
                   (let [^java.util.List xs bucket
                         m (.size xs)]
                     (dotimes [i m]
                       (.set bs (int (.get xs i))))))))
             bs))
         matched
         (->> entries-vec
              (keep-indexed
               (fn [idx {:keys [rec norm-name norm-qname norm-search-text search-stems field-tokens]}]
                 (let [exact? (or (= term (:id rec))
                                  (= term (:name rec))
                                  (= term (:qualified-name rec))
                                  (lexical/exact-identifier-match?* matcher rec))
                       lit-count (lexical/exact-literal-match-count* matcher rec)
                       lit? (pos? lit-count)
                       sub? (and (seq norm-needle)
                                 (or (str/includes? norm-name norm-needle)
                                     (str/includes? norm-qname norm-needle)))
                       text-sub? (and (seq norm-needle)
                                      (str/includes? norm-search-text norm-needle))
                       token-hit? (or text-sub?
                                      (if stem-hits
                                        (.get stem-hits idx)
                                        (boolean
                                         (some (fn [t]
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
                        lit-bonus
                        shape-bonus)))}))))

(defn- overlay-aggregate-symbols [overlay term limit]
  (let [needle (str/lower-case term)
        tokens (tokenize-terms term)
        aggs (:raw-aggregates overlay)]
    (->> aggs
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
  (let [ov-by-id (:lexical-entries-by-id overlay)
        ov-entries (:lexical-entries overlay)
        base-ft-fn (graph-read/field-tokens-lookup base-db)]
    (fn [h]
      (let [id (:id h)]
        (if ov-by-id
          (or (get (force ov-by-id) id)
              (if (contains? (:symbols-by-id overlay) id)
                (lexical/symbol-field-tokens h)
                (base-ft-fn h)))
          (or (when ov-entries
                (some (fn [e] (when (= id (:id (:rec e))) (:field-tokens e)))
                      (force ov-entries)))
              (if (contains? (:symbols-by-id overlay) id)
                (lexical/symbol-field-tokens h)
                (base-ft-fn h))))))))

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
           ranked (fn [hits] (map-indexed (fn [i h] (assoc h ::rank i)) hits))
           combined (vec (concat (ranked ov-hits) (ranked base-hits)))
           base-db (store/database base-graph)]
       (pipeline/rank-lexical-candidates
        term combined
        {:corpus-stats corpus-stats
         :field-tokens-fn (merged-field-tokens-fn base-db overlay)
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
          base-db (store/database base-graph)
          cand-sugs (remove #(contains? ov-ids (:id %))
                            (query/symbol-suggestions base-graph term))
          cand-by-id (if (seq cand-sugs)
                       (graph-read/symbols-by-ids base-db (mapv :id cand-sugs))
                       {})
          base-sugs (filter (fn [{:keys [id]}]
                              (when-let [rec (get cand-by-id id)]
                                (not (contains? tombstone-files (:file-id rec)))))
                            cand-sugs)
          ov-sugs (->> (vals (:symbols-by-id overlay))
                       (keep (fn [{:keys [id name qualified-name platform]}]
                               (let [d (query/edit-distance term name)]
                                 (when (<= d maximum)
                                   {:id id :qualified-name qualified-name
                                    :platform platform :edit-distance d})))))]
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
  ([base-graph overlay target]
   (query/outline (merged-view/wrap-graph base-graph overlay) target))
  ([base-graph overlay target opts]
   (query/outline (merged-view/wrap-graph base-graph overlay) target opts)))

(defn outline-command [base-graph overlay args]
  (query/outline-command (merged-view/wrap-graph base-graph overlay) args))

(defn files
  ([base-graph overlay]
   (query/files (merged-view/wrap-graph base-graph overlay)))
  ([base-graph overlay pattern]
   (query/files (merged-view/wrap-graph base-graph overlay) pattern)))

(defn files-command [base-graph overlay args]
  (query/files-command (merged-view/wrap-graph base-graph overlay) args))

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
        (let [base-rows (->> (query/callers base-graph target)
                             (remove #(contains? tombstone-syms (:id %))))
              ov-edges (mapcat
                        (fn [tid]
                          (->> (get-in overlay [:edges-by-to tid])
                               (filter #(and (= :resolution/exact (:edge/resolution %))
                                             (not= :edge.kind/contains (:edge/kind %))))))
                        active-ids)
              ov-syms (:symbols-by-id overlay)
              missing-fids (into []
                                 (comp (map :edge/from)
                                       (remove #(or (contains? ov-syms %)
                                                    (contains? tombstone-syms %)))
                                       (distinct))
                                 ov-edges)
              base-callers (if (seq missing-fids)
                             (graph-read/symbols-by-ids base-db missing-fids)
                             {})
              ov-rows (keep (fn [edge]
                              (let [fid (:edge/from edge)
                                    caller (or (get ov-syms fid)
                                               (get base-callers fid))]
                                (when caller
                                  {:id (:id caller)
                                   :name (:qualified-name caller)
                                   :file (:file caller)
                                   :line (or (:source/start-line edge) 1)
                                   :platform (:platform caller)
                                   :evidence (:edge/evidence edge)})))
                            ov-edges)
              sibling-base-rows (let [other-ids (->> active-ids
                                                     (remove #(= % target))
                                                     (filter #(d/entid base-db [:symbol/id %]))
                                                     vec)]
                                  (when (seq other-ids)
                                    (->> (store/query
                                          base-graph
                                          '[:find ?caller-id ?caller-name ?path ?line ?platform ?evidence
                                            :in $ [?target ...]
                                            :where [?callee :symbol/id ?target]
                                                   [?edge :edge/to ?callee]
                                                   [?edge :edge/from ?caller]
                                                   [?edge :edge/resolution :resolution/exact]
                                                   [?edge :edge/kind ?kind]
                                                   [(not= ?kind :edge.kind/contains)]
                                                   [?edge :edge/evidence ?evidence]
                                                   [?caller :symbol/id ?caller-id]
                                                   [?caller :symbol/qualified-name ?caller-name]
                                                   [?caller :symbol/platform ?platform]
                                                   [?caller :symbol/file ?file]
                                                   [?file :file/path ?path]
                                                   [(get-else $ ?edge :source/start-line 1) ?line]
                                                   :limit 200]
                                          [other-ids])
                                         (map (fn [[id name path line plat evidence]]
                                                {:id id :name name :file path :line line
                                                 :platform plat :evidence evidence}))
                                         (remove #(contains? tombstone-syms (:id %))))))]
          (query/deduplicate-callers platform 100
                                     (concat base-rows sibling-base-rows ov-rows)))))))

(defn callees
  ([base-graph overlay source] (callees base-graph overlay source {}))
  ([base-graph overlay source {:keys [include-external?] :as opts}]
   (if-not overlay
     (query/callees base-graph source opts)
     (let [base-db (store/database base-graph)
           tombstone-syms (:tombstone-symbol-ids overlay)
           removed-syms (:removed-symbol-ids overlay)
           suppressed-refs (:suppressed-reference-ids overlay)
           source-tombstoned? (contains? tombstone-syms source)
           base-rows (when-not source-tombstoned?
                       (->> (query/callees base-graph source
                                           (cond-> opts
                                             (and include-external? (seq suppressed-refs))
                                             (assoc :include-ref-id? true)))
                            (remove (fn [row]
                                      (if (:id row)
                                        (contains? removed-syms (:id row))
                                        (and (= :external (:classification row))
                                             (contains? suppressed-refs (:reference-id row))))))
                            (map #(dissoc % :reference-id))))
           exact-edges (filter #(= :resolution/exact (:edge/resolution %))
                               (get-in overlay [:edges-by-from source]))
           ov-syms (:symbols-by-id overlay)
           missing-tids (into []
                              (comp (map :edge/to)
                                    (remove #(or (contains? ov-syms %)
                                                 (contains? tombstone-syms %)
                                                 (str/starts-with? (str %) "topic:")))
                                    (distinct))
                              exact-edges)
           base-targets (if (seq missing-tids)
                          (graph-read/symbols-by-ids base-db missing-tids)
                          {})
           ov-edges (keep (fn [edge]
                            (let [tid (:edge/to edge)
                                  target (or (get ov-syms tid)
                                             (get base-targets tid))]
                              (when target
                                {:id (:id target)
                                 :name (:qualified-name target)
                                 :line (or (:source/start-line edge) 1)
                                 :platform (:platform target)
                                 :kind (:edge/kind edge)
                                 :evidence (:edge/evidence edge)})))
                          exact-edges)
           ov-ext (when include-external?
                    (->> (get-in overlay [:references-by-symbol source])
                         (filter #(= :external (:reference/classification %)))
                         (map (fn [r]
                                {:target (:reference/target-text r)
                                 :line (or (:source/start-line r) 1)
                                 :kind (:reference/kind r)
                                 :evidence (:reference/evidence r)
                                 :classification :external}))))
           exact (->> (concat (filter :id base-rows) ov-edges)
                      (sort-by (juxt :name :line :id))
                      (take 100))
           external (->> (concat (remove :id base-rows) ov-ext)
                         (sort-by (juxt :target :line))
                         (take 100))]
       (vec (concat exact external))))))

(defn effects [base-graph overlay]
  (if-not overlay
    (query/effects base-graph)
    (let [tombstone-syms (:tombstone-symbol-ids overlay)
          base-rows (->> (query/effects base-graph)
                         (remove #(contains? tombstone-syms (:symbol-id %))))
          ov-rows (map (fn [eff]
                         (let [sym (get-in overlay [:symbols-by-id (:effect/symbol eff)])]
                           {:kind (:effect/kind eff)
                            :symbol-id (:effect/symbol eff)
                            :symbol (:qualified-name sym)
                            :file (:file sym)
                            :line (or (:source/start-line eff) 1)
                            :detail (:effect/detail eff)
                            :confidence (:effect/confidence eff)}))
                       (:effects overlay))]
      (->> (concat base-rows ov-rows)
           (sort-by (juxt :file :line :symbol-id))
           vec))))

(defn unresolved
  ([base-graph overlay] (unresolved base-graph overlay {}))
  ([base-graph overlay {:keys [file platform kind classification]
                        :or {classification #{:unresolved :ambiguous}} :as opts}]
   (if-not overlay
     (query/unresolved base-graph opts)
     (let [classifications (if (set? classification) classification #{classification})
           tombstone-syms (:tombstone-symbol-ids overlay)
           suppressed (:suppressed-reference-ids overlay)
           base-rows (when-not (and file (contains? (:tombstone-paths overlay) file))
                       (->> (query/unresolved base-graph
                                              (cond-> opts
                                                (seq suppressed) (assoc :include-ref-id? true)))
                            (remove (fn [row]
                                      (or (contains? tombstone-syms (:from-id row))
                                          (and (seq suppressed)
                                               (contains? suppressed (:reference-id row))))))
                            (map #(dissoc % :reference-id))))
           ov-rows (->> (:references overlay)
                        (keep (fn [r]
                                (let [sym (get-in overlay [:symbols-by-id (:reference/symbol r)])
                                      cls (:reference/classification r)
                                      rkind (:reference/kind r)
                                      rplat (:platform sym)
                                      rpath (:file sym)]
                                  (when (and (contains? classifications cls)
                                             (or (nil? file) (= file rpath))
                                             (or (nil? platform) (= platform rplat))
                                             (or (nil? kind) (= kind rkind)))
                                    {:kind rkind
                                     :target (:reference/target-text r)
                                     :from-id (:reference/symbol r)
                                     :from (:qualified-name sym)
                                     :file rpath
                                     :line (or (:source/start-line r) 1)
                                     :platform rplat
                                     :classification cls
                                     :evidence (:reference/evidence r)})))))]
       (->> (concat base-rows ov-rows)
            (sort-by (juxt :file :line :target))
            (take 500)
            vec)))))

(defn topic-relationships
  ([base-graph overlay topic] (topic-relationships base-graph overlay topic {}))
  ([base-graph overlay topic {:keys [edge-kind] :as opts}]
   (if-not overlay
     (query/topic-relationships base-graph topic opts)
     (let [base-db (store/database base-graph)
           tombstone-syms (:tombstone-symbol-ids overlay)
           base-rows (->> (query/topic-relationships base-graph topic opts)
                          (remove #(contains? tombstone-syms (:symbol-id %))))
           ov-topics (or (when-let [t (get-in overlay [:topics-by-id topic])] [t])
                         (get-in overlay [:topics-by-key topic])
                         (let [bt (graph-read/topics-by-ids base-db [topic])]
                           (when-let [t (get bt topic)] [t]))
                         (let [rows (d/q '[:find ?id ?kind ?key ?platform
                                           :in $ ?key
                                           :where
                                           [?t :topic/key ?key]
                                           [?t :topic/id ?id]
                                           [?t :topic/kind ?kind]
                                           [?t :topic/platform ?platform]]
                                         base-db topic)]
                           (map (fn [[id kind k plat]] {:id id :kind kind :key k :platform plat}) rows)))
           ov-syms (:symbols-by-id overlay)
           ov-topic-edges (mapcat
                           (fn [t]
                             (->> (get-in overlay [:edges-by-to (:id t)])
                                  (filter #(or (nil? edge-kind) (= edge-kind (:edge/kind %))))
                                  (map (fn [e] [t e]))))
                           ov-topics)
           missing-sym-ids (into []
                                 (comp (map (fn [[_ e]] (:edge/from e)))
                                       (remove #(or (contains? ov-syms %)
                                                    (contains? tombstone-syms %)))
                                       (distinct))
                                 ov-topic-edges)
           base-syms (if (seq missing-sym-ids)
                       (graph-read/symbols-by-ids base-db missing-sym-ids)
                       {})
           ov-rows (keep (fn [[t e]]
                           (let [fid (:edge/from e)]
                             (when-let [sym (or (get ov-syms fid)
                                                (get base-syms fid))]
                               {:topic-id (:id t)
                                :topic-kind (:kind t)
                                :key (:key t)
                                :relationship (:edge/kind e)
                                :symbol-id (:id sym)
                                :symbol (:qualified-name sym)
                                :platform (:platform sym)
                                :file (:file sym)
                                :line (or (:source/start-line e) 1)
                                :evidence (:edge/evidence e)})))
                         ov-topic-edges)]
       (->> (concat base-rows ov-rows)
            (sort-by (juxt :relationship :symbol :line))
            (take 200)
            vec)))))

(defn surviving-base-candidate?
  "Return true when a base LateOn candidate remains valid under the overlay:
  deleted/modified-doc symbols are rejected, while untouched symbols in
  modified files stay fresh when their document-hash matches."
  [tombstone-file-ids reusable-hashes stale-syms candidate]
  (let [meta (:metadata candidate)
        sid (:llm_symbol_id meta)
        fid (:llm_file_id meta)
        dhash (:llm_document_hash meta)]
    (cond
      (contains? stale-syms sid) false
      (contains? reusable-hashes sid) (= dhash (get reusable-hashes sid))
      (contains? tombstone-file-ids fid) false
      :else true)))

(defn retrieve-base-semantic-with-overfetch!
  "Query the base NextPlaid index and execute one bounded over-fetch when
  overlay staleness rejects many candidates and starves target-k."
  [base-graph overlay semantic-client config term
   {:keys [mode semantic-timeout-ms candidate-count delta]}]
  (let [lateon (get-in config [:semantic :lateon-code])
        target-k (long (or candidate-count (:candidate-count lateon) 100))
        tombstone-file-count (count (:tombstone-file-ids overlay))
        initial-k (if (and overlay
                           (not= :fts-only (retrieval-mode/normalize mode))
                           (>= tombstone-file-count 8)
                           (<= target-k 100))
                    (min 200 (+ target-k (min 60 (* 4 tombstone-file-count))))
                    target-k)
        effective-timeout (long (or semantic-timeout-ms
                                    (:query-timeout-ms lateon)
                                    1500))
        started (System/currentTimeMillis)
        first-attempt (query/semantic-search-attempt
                       semantic-client config term
                       {:mode mode
                        :semantic-timeout-ms effective-timeout
                        :candidate-count initial-k})]
    (if (or (nil? overlay)
            (= :fts-only (retrieval-mode/normalize mode))
            (not= :ok (:status first-attempt))
            (empty? (:candidates first-attempt)))
      first-attempt
      (let [raw (:candidates first-attempt)
            delta (or delta (overlay-semantic/semantic-delta base-graph overlay config))
            tombstone-file-ids (:tombstone-file-ids overlay)
            reusable (:reusable-base-hashes delta)
            stale (:stale-base-symbol-ids delta)
            surviving-count (count (filter #(surviving-base-candidate?
                                             tombstone-file-ids reusable stale %)
                                           raw))
            rejected-count (- (count raw) surviving-count)
            remaining-ms (- effective-timeout (- (System/currentTimeMillis) started))]
        (if (and (pos? rejected-count)
                 (or (< surviving-count (min target-k 40))
                     (>= rejected-count 10))
                 (>= (count raw) target-k)
                 (>= remaining-ms 150))
          (let [overfetch-k (min 200 (+ target-k (* 2 rejected-count)))
                second-attempt (query/semantic-search-attempt
                                semantic-client config term
                                {:mode mode
                                 :semantic-timeout-ms remaining-ms
                                 :candidate-count overfetch-k})]
            (if (and (= :ok (:status second-attempt))
                     (seq (:candidates second-attempt)))
              (assoc second-attempt
                     :latency-ms (+ (long (:latency-ms first-attempt 0))
                                    (long (:latency-ms second-attempt 0)))
                     :overfetched? true
                     :overfetch-candidate-count overfetch-k)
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
                        (let [ov-agg (overlay-aggregate-symbols overlay term candidate-limit)
                              tombstones (:tombstone-file-ids overlay)
                              ov-ids (set (keys (:symbols-by-id overlay)))
                              base-agg (->> (query/aggregate-symbols base-graph term candidate-limit)
                                            (remove #(or (contains? tombstones (:file-id %))
                                                         (contains? ov-ids (:id %)))))]
                          (concat ov-agg base-agg)))]
      (query/merge-intent-candidates
       (concat lexical-sym lexical-agg)
       candidate-limit))))

(defn calibrate-overlay-semantic-scores
  "Calibrate exact float32 overlay MaxSim scores onto quantized NextPlaid base
  scores using the empirically measured ~0.99 multiplicative quantization ratio
  (measured with trained 4-bit PLAID residuals) when both pools are non-empty,
  preserving relative ordering cleanly."
  ([fresh-base ov-cands]
   (calibrate-overlay-semantic-scores fresh-base ov-cands {}))
  ([fresh-base ov-cands {:keys [quantization-scale]}]
   (if (or (empty? fresh-base) (empty? ov-cands))
     (vec ov-cands)
     (let [scale (double (or quantization-scale constants/overlay-semantic-quantization-scale))]
       (mapv (fn [c] (assoc c :score (* (double (:score c)) scale)))
             ov-cands)))))

(defn- fuse-merged-search
  [base-graph overlay config term semantic-attempt overlay-candidates
   {:keys [mode source-preference intent-rerank? seed-mode max-seeds
           intent-advisory candidate-reranker precomputed-lexical-results
           precomputed-rerank-query ranking-weights include-features?]}]
  (let [merged-graph (merged-view/wrap-graph base-graph overlay)
        db (store/database merged-graph)
        mode (retrieval-mode/normalize (or mode (:mode semantic-attempt) retrieval-mode/default))
        source-preference (source-role/normalize-preference (or source-preference :none))
        plan (pipeline/analyze-search-plan
              config term {:intent-rerank? intent-rerank?
                           :seed-mode seed-mode
                           :max-seeds max-seeds})
        candidate-limit (or (:candidate-count plan)
                            (get-in config [:semantic :lateon-code :candidate-count])
                            100)
        lexical-results (cond
                          (= :lateon-only mode) []
                          (some? precomputed-lexical-results) precomputed-lexical-results
                          :else (intent-lexical-results
                                 base-graph overlay term candidate-limit intent-rerank?))
        lex-by-id (into {} (map (juxt :id identity)) lexical-results)
        ov-syms-map (:symbols-by-id overlay)
        {:keys [response agg-cache]}
        (if (= :fts-only mode)
          {:response (hybrid/fts-explain lexical-results)}
          (let [lateon (get-in config [:semantic :lateon-code])
                delta (overlay-semantic/semantic-delta base-graph overlay config)
                ov-map? (map? overlay-candidates)
                ov-cands (vec (if ov-map? (:candidates overlay-candidates) overlay-candidates))
                tombstone-file-ids (:tombstone-file-ids overlay)
                reusable (:reusable-base-hashes delta)
                stale-syms (:stale-base-symbol-ids delta)
                raw-base (:candidates semantic-attempt)
                surviving-base (filter #(surviving-base-candidate?
                                         tombstone-file-ids reusable stale-syms %)
                                       raw-base)
                ;; Keep fresh base candidates validated against base DB and merge with overlay candidates
                base-ids (mapv #(get-in % [:metadata :llm_symbol_id]) surviving-base)
                base-db (store/database base-graph)
                base-from-lex (reduce (fn [m id]
                                        (if-let [r (and (not (contains? ov-syms-map id))
                                                        (get lex-by-id id))]
                                          (assoc m id r)
                                          m))
                                      {}
                                      base-ids)
                missing-base-ids (vec (remove #(contains? base-from-lex %) base-ids))
                base-syms (cond-> base-from-lex
                            (seq missing-base-ids)
                            (merge (graph-read/symbols-by-ids base-db missing-base-ids)))
                op-state (assoc (graph-read/semantic-candidate-state
                                 base-db reconcile/provider base-ids)
                                :graph-revision (document/graph-revision base-db)
                                :watermark-revision (:semantic.watermark/graph-revision
                                                     (state/watermark base-graph reconcile/provider)))
                fresh-base (vec (filter #(hybrid/current-candidate? lateon base-syms op-state %) surviving-base))
                calibrated-ov (calibrate-overlay-semantic-scores fresh-base ov-cands)
                all-semantic (->> (concat fresh-base calibrated-ov)
                                  hybrid/collapse-chunks)
                semantic-ids (mapv #(get-in % [:metadata :llm_symbol_id]) all-semantic)
                sem-score-by-id (into {}
                                      (keep (fn [c]
                                              (when-let [sid (get-in c [:metadata :llm_symbol_id])]
                                                [sid (:score c)])))
                                      all-semantic)
                lexical-ids (if (= :lateon-only mode) [] (vec (keep :id lexical-results)))
                all-ids (distinct (concat lexical-ids semantic-ids))
                known-syms (merge base-syms
                                  (select-keys lex-by-id all-ids)
                                  (select-keys ov-syms-map all-ids))
                missing-all-ids (vec (remove #(contains? known-syms %) all-ids))
                all-syms (cond-> known-syms
                           (seq missing-all-ids)
                           (merge (graph-read/symbols-by-ids db missing-all-ids)))
                caller-counts (when (= :hybrid mode)
                                (graph-read/production-caller-counts db all-ids))
                corpus-stats (when (= :hybrid mode)
                               (merged-corpus-stats base-graph overlay))
                candidate-edges (when (= :hybrid mode)
                                  (graph-read/candidate-subgraph-edges
                                   db (vec (distinct (concat (take 25 lexical-ids)
                                                             (take 25 semantic-ids))))))
                pref-resolved (:resolved (source-role/resolve-preference source-preference term))
                router-strategy (pipeline/router-strategy-for-search
                                 config term plan mode intent-advisory)
                agg-for-all (when (and (= :hybrid mode) (= :set router-strategy))
                              (graph-read/aggregates-for-symbols db all-ids))
                aggregate-symbol-ids (when agg-for-all (set (keys agg-for-all)))
                results (hybrid/fuse-ranked-ids all-syms term lexical-ids semantic-ids
                                                (when (= :hybrid mode)
                                                  (cond-> {:semantic-score-by-id sem-score-by-id
                                                           :caller-counts caller-counts
                                                           :corpus-stats corpus-stats
                                                           :field-tokens-fn (merged-field-tokens-fn base-db overlay)
                                                           :candidate-edges candidate-edges
                                                           :router-strategy router-strategy
                                                           :aggregate-symbol-ids aggregate-symbol-ids
                                                           :production-only? (= :production pref-resolved)
                                                           :source-role-overrides (get-in config [:context :source-role-overrides])
                                                           :include-features? (boolean include-features?)}
                                                    ranking-weights (assoc :ranking-weights ranking-weights))))
                telemetry (::hybrid/telemetry (meta results))
                raw-count (+ (count raw-base) (count ov-cands))
                accepted-count (count all-semantic)
                rejected-count (max 0 (- (count raw-base) (count fresh-base)))
                sem-status (cond
                             (and (seq ov-cands)
                                  (contains? #{:unavailable :no-matches} (:status semantic-attempt)))
                             :ok

                             (and (= :ok (:status semantic-attempt)) (zero? raw-count))
                             :no-matches

                             :else
                             (:status semantic-attempt))]
            {:response
             {:results results
              :retrieval (cond-> {:mode mode
                                  :status sem-status
                                  :latency-ms (:latency-ms semantic-attempt 0)
                                  :requested-timeout-ms (:requested-timeout-ms semantic-attempt)
                                  :effective-timeout-ms (:effective-timeout-ms semantic-attempt)
                                  :fallback? (and (= :hybrid mode) (not= :ok sem-status))
                                  :raw-candidate-count raw-count
                                  :accepted-fresh-candidate-count accepted-count
                                  :rejected-stale-candidate-count rejected-count
                                  :overlay-semantic-freshness (if ov-map?
                                                                (or (:overlay-semantic-freshness overlay-candidates) :complete)
                                                                :complete)
                                  :overlay-reused-base-symbols (:reused-count delta)
                                  :overlay-delta-chunks (:delta-chunk-count delta)
                                  :overlay-encoded-chunks (if ov-map?
                                                            (or (:delta-chunks-encoded overlay-candidates) (count ov-cands))
                                                            (count ov-cands))}
                           (:qpp telemetry) (assoc :qpp (:qpp telemetry))
                           (:prf telemetry) (assoc :prf (:prf telemetry))
                           (:router-strategy telemetry) (assoc :router-strategy (:router-strategy telemetry))
                           (:contrastive telemetry) (assoc :contrastive? true)
                           (:overfetched? semantic-attempt)
                           (assoc :base-overfetched? true
                                  :base-overfetch-candidate-count (:overfetch-candidate-count semantic-attempt))
                           (:error semantic-attempt)
                           (assoc :error (:error semantic-attempt)))}
             :agg-cache (when agg-for-all
                          {:all-id-set (set all-ids) :by-id agg-for-all})}))]
    (pipeline/finalize-search-response
     db config term plan response
     {:mode mode
      :source-preference source-preference
      :intent-rerank? intent-rerank?
      :intent-advisory intent-advisory
      :candidate-reranker candidate-reranker
      :precomputed-rerank-query precomputed-rerank-query
      :include-features? (boolean include-features?)
      :agg-cache agg-cache})))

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
                           (or overlay-semantic-candidates [])
                           opts)))))

(defn search-explain-with-attempt
  [base-graph overlay config term semantic-attempt overlay-candidates opts]
  (if-not overlay
    (query/search-explain-with-attempt base-graph config term semantic-attempt opts)
    (fuse-merged-search base-graph overlay config term semantic-attempt
                        (or overlay-candidates []) opts)))

(defn stats [base-graph overlay]
  (query/stats (merged-view/wrap-graph base-graph overlay)))

(defn entry-points [base-graph overlay]
  (query/entry-points (merged-view/wrap-graph base-graph overlay)))

(defn transitive-callees [base-graph overlay source opts]
  (query/transitive-callees (merged-view/wrap-graph base-graph overlay) source opts))

(defn resolve-symbol-focus [base-graph overlay focus limit]
  (let [merged-graph (merged-view/wrap-graph base-graph overlay)
        db (store/database merged-graph)
        exact (graph-read/exact-symbols db focus limit)
        matches (or (seq exact)
                    (seq (symbols base-graph overlay focus limit)))
        selected (mapv (fn [idx sym]
                         {:id (:id sym)
                          :name (:name sym)
                          :qualified-name (:qualified-name sym)
                          :rank (inc idx)
                          :matched-by (if (seq exact) #{:exact} #{:fts})})
                       (range)
                       (or (seq exact) (seq matches)))]
    (when-not (seq selected)
      (throw (ex-info (str "No symbol matches context focus: " focus)
                      {:exit-code 2 :focus focus
                       :suggestions (symbol-suggestions base-graph overlay focus)})))
    {:mode :symbol
     :strategy (if (seq exact) :exact :lexical)
     :selected selected
     :alternatives []}))

(defn build-context
  [base-graph overlay options resolution-fn]
  (let [merged-graph (merged-view/wrap-graph base-graph overlay)
        resolution (resolution-fn merged-graph)]
    (context/build-from-seeds merged-graph options resolution)))

(defn- export-entities-merged [base-graph overlay]
  (if-not overlay
    (export/entities base-graph)
    (let [tombstone-file-ids (:tombstone-file-ids overlay)
          tombstone-sym-ids (:tombstone-symbol-ids overlay)
          removed-sym-ids (:removed-symbol-ids overlay)
          suppressed-refs (:suppressed-reference-ids overlay)
          base-entities (export/entities base-graph)
          surviving-base
          (remove (fn [e]
                    (case (:entity/type e)
                      :entity.type/file (contains? tombstone-file-ids (:file/id e))
                      :entity.type/symbol (contains? tombstone-sym-ids (:symbol/id e))
                      :entity.type/edge (or (contains? tombstone-sym-ids (:edge/from e))
                                            (contains? removed-sym-ids (:edge/to e)))
                      :entity.type/effect (contains? tombstone-sym-ids (:effect/symbol e))
                      :entity.type/reference (or (contains? tombstone-sym-ids (:reference/symbol e))
                                                 (contains? suppressed-refs (:reference/id e)))
                      false))
                  base-entities)
          ov-exportable
          (->> (concat (vals (:files-by-path overlay)) (:entities overlay))
               (filter #(contains? #{:entity.type/file :entity.type/symbol
                                     :entity.type/edge :entity.type/effect}
                                   (:entity/type %)))
               (map #(select-keys % [:entity/type :file/id :file/path :file/language
                                     :file/content-hash :file/size :file/modified-at
                                     :symbol/id :symbol/name :symbol/qualified-name
                                     :symbol/kind :symbol/signature :symbol/doc :symbol/file
                                     :edge/id :edge/kind :edge/target-text :edge/resolution
                                     :edge/confidence :edge/from :edge/to
                                     :effect/id :effect/kind :effect/detail :effect/confidence
                                     :effect/symbol
                                     :source/start-line :source/start-column
                                     :source/end-line :source/end-column :source/snippet])))]
      (->> (concat surviving-base ov-exportable)
           (sort-by (juxt :entity/type #(or (:file/id %) (:symbol/id %)
                                           (:edge/id %) (:effect/id %))))
           vec))))

(defn export-render [base-graph overlay format]
  (if-not overlay
    (export/render base-graph format)
    (case format
      :edn (with-out-str (pprint/pprint {:schema/version export/schema-version
                                         :entities (export-entities-merged base-graph overlay)}))
      :json (json/write-str (export/json-ready {:schema/version export/schema-version
                                                :entities (export-entities-merged base-graph overlay)}))
      :jsonl (str (str/join "\n" (map #(json/write-str (export/json-ready %))
                                      (export-entities-merged base-graph overlay))) "\n")
      :markdown (export/summary-markdown (merged-view/wrap-graph base-graph overlay))
      (throw (ex-info (str "Unsupported export format: " (name format))
                      {:exit-code 2 :format format})))))
