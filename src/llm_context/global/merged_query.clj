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
            [llm-context.intent :as intent]
            [llm-context.intent.reranker :as learned-reranker]
            [llm-context.query :as query]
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
  "IDF-weighted (or unweighted fallback) term coverage of `text`, plus a bonus
  when the normalized query appears verbatim. Nil when nothing matches."
  ([text tokens norm-needle]
   (overlay-lexical-score text tokens norm-needle nil nil))
  ([text tokens norm-needle weights stems]
   (let [lower (lexical/normalize-identifier text)]
     (when (seq lower)
       (let [covered (if (and (seq weights) stems)
                       (lexical/weighted-coverage tokens weights stems)
                       (lexical/coverage tokens [text]))
             sub? (and (seq norm-needle) (str/includes? lower norm-needle))]
         (when (or (pos? covered) sub?)
           (+ (if sub? 2.0 0.0) covered)))))))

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
         trimmed (str/trim (or term ""))
         single-token? (and (not (str/blank? trimmed))
                            (not (re-find #"\s" trimmed)))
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
                                :stems (lexical/symbol-stems rec)
                                :field-stems (lexical/symbol-field-stems rec)
                                :field-tokens (lexical/symbol-field-tokens rec)})))
                         (:raw-symbols overlay)))
         effective-stats (or corpus-stats
                             (force (:overlay-lexical-stats overlay))
                             (lexical/build-corpus-stats (map :rec entries)))
         weights (lexical/corpus-idf effective-stats tokens)
         matched
         (->> entries
              (keep (fn [{:keys [rec norm-name norm-qname norm-search-text search-stems field-tokens]}]
                      (let [exact? (or (= term (:id rec))
                                       (= term (:name rec))
                                       (= term (:qualified-name rec))
                                       (lexical/exact-identifier-match? term rec))
                            lit-count (lexical/exact-literal-match-count term rec)
                            lit? (pos? lit-count)
                            sub? (and (seq norm-needle)
                                      (or (str/includes? norm-name norm-needle)
                                          (str/includes? norm-qname norm-needle)))
                            text-sub? (and (seq norm-needle)
                                           (str/includes? norm-search-text norm-needle))
                            stem-hit? (boolean
                                       (some (fn [t]
                                               (some #(str/starts-with? % t) search-stems))
                                             tokens))
                            token-hit? (or text-sub? stem-hit?)]
                        (when (or exact? lit? token-hit? sub?)
                          (let [ft (or field-tokens (lexical/symbol-field-tokens rec))
                                bm25f (lexical/bm25f-score tokens effective-stats weights ft)]
                            {:rec rec
                             :ft ft
                             :bm25f bm25f
                             :text-sub? text-sub?
                             :exact? exact?
                             :lit? lit?
                             :lit-count lit-count
                             :sub? sub?})))))
              vec)
         max-bm25f (reduce max 0.0 (map :bm25f matched))]
     (->> matched
          (map (fn [{:keys [rec ft bm25f text-sub? exact? lit? lit-count sub?]}]
                 (let [norm-bm25f (if (pos? max-bm25f)
                                    (/ (double bm25f) (double max-bm25f))
                                    0.0)
                       shape-bonus (lexical/intent-shape-bonus term rec)
                       lit-bonus (+ (* 0.05 (min 3 (max 0 (dec (or lit-count 0)))))
                                    (if (and lit? (lexical/verbatim-literal-match? term rec))
                                      0.08
                                      0.0))
                       base-score (+ (cond
                                       lit? (+ (if text-sub? 2.0 0.0)
                                               (lexical/corpus-flat-coverage tokens weights ft))
                                       (pos? bm25f) (+ (if text-sub? 0.25 0.0) norm-bm25f)
                                       text-sub? 1.0
                                       sub? 0.5
                                       :else 0.1)
                                     lit-bonus
                                     shape-bonus)
                       tier (cond exact? 0
                                  lit? 1
                                  (and single-token? sub?) 2
                                  :else 3)
                       score (if (or exact? lit?)
                               base-score
                               (->> base-score
                                    (hybrid/container-damping term false rec)
                                    (hybrid/alias-damping false rec)))]
                   (assoc rec ::tier tier ::score score))))
          (sort-by (juxt ::tier (comp - ::score) :qualified-name))
          (mapv #(dissoc % ::tier ::score))
          hybrid/collapse-platforms
          (take limit)
          vec))))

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
           norm-needle (lexical/normalize-identifier term)
           trimmed (str/trim (or term ""))
           single-token? (and (not (str/blank? trimmed))
                              (not (re-find #"\s" trimmed)))
           {:keys [positive contrastive?]} (lexical/split-contrastive-query term)
           pos-term (if contrastive? positive term)
           terms (lexical/query-terms pos-term)
           ranked (fn [hits] (map-indexed (fn [i h] (assoc h ::rank i)) hits))
           combined (vec (concat (ranked ov-hits) (ranked base-hits)))
           weights (lexical/corpus-idf corpus-stats terms)
           base-db (store/database base-graph)
           scored-prelim
           (mapv (fn [h]
                   (let [ft (if (contains? ov-ids (:id h))
                              (lexical/symbol-field-tokens h)
                              (graph-read/symbol-field-tokens-cached base-db h))
                         bm25f (lexical/bm25f-score terms corpus-stats weights ft)]
                     {:h h :ft ft :bm25f bm25f}))
                 combined)
           max-bm25f (reduce max 0.0 (map :bm25f scored-prelim))]
       (->> scored-prelim
            (map (fn [{:keys [h ft bm25f]}]
                   (let [exact? (lexical/exact-identifier-match? term h)
                         lit-count (lexical/exact-literal-match-count term h)
                         lit? (pos? lit-count)
                         sub? (or (str/includes?
                                   (lexical/normalize-identifier (:name h))
                                   norm-needle)
                                  (str/includes?
                                   (lexical/normalize-identifier (:qualified-name h))
                                   norm-needle))
                         tier (cond exact? 0
                                    lit? 1
                                    (and single-token? sub?) 2
                                    :else 3)
                         norm-bm25f (if (pos? max-bm25f)
                                      (/ (double bm25f) (double max-bm25f))
                                      0.0)
                         shape-bonus (lexical/intent-shape-bonus term h)
                         lit-bonus (+ (* 0.05 (min 3 (max 0 (dec lit-count))))
                                      (if (and lit? (lexical/verbatim-literal-match? term h))
                                        0.08
                                        0.0))
                         blended (if lit?
                                   (+ (lexical/corpus-flat-coverage terms weights ft)
                                      (* 0.15 (/ 1.0 (inc (double (::rank h)))))
                                      lit-bonus
                                      shape-bonus)
                                   (+ (* 0.85 norm-bm25f)
                                      (* 0.15 (/ 1.0 (inc (double (::rank h)))))
                                      shape-bonus))
                         score (if (or exact? lit?)
                                 blended
                                 (->> blended
                                      (hybrid/container-damping term false h)
                                      (hybrid/alias-damping false h)))]
                     (assoc h ::tier tier ::score score))))
            (sort-by (juxt ::tier (comp - ::score) :qualified-name))
            (mapv #(dissoc % ::rank ::tier ::score))
            hybrid/collapse-platforms
            (take limit)
            vec)))))

(defn symbol-suggestions [base-graph overlay term]
  (if-not overlay
    (query/symbol-suggestions base-graph term)
    (let [maximum (max 2 (min 5 (quot (inc (count term)) 3)))
          tombstone-files (:tombstone-file-ids overlay)
          ov-ids (set (keys (:symbols-by-id overlay)))
          base-sugs (->> (query/symbol-suggestions base-graph term)
                         (remove #(contains? ov-ids (:id %)))
                         (filter (fn [{:keys [id]}]
                                   (when-let [rec (graph-read/symbol-by-id (store/database base-graph) id)]
                                     (not (contains? tombstone-files (:file-id rec)))))))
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
              ov-rows (mapcat
                       (fn [tid]
                         (->> (get-in overlay [:edges-by-to tid])
                              (filter #(and (= :resolution/exact (:edge/resolution %))
                                            (not= :edge.kind/contains (:edge/kind %))))
                              (keep (fn [edge]
                                      (let [fid (:edge/from edge)
                                            caller (or (get-in overlay [:symbols-by-id fid])
                                                       (when-not (contains? tombstone-syms fid)
                                                         (graph-read/symbol-by-id base-db fid)))]
                                        (when caller
                                          {:id (:id caller)
                                           :name (:qualified-name caller)
                                           :file (:file caller)
                                           :line (or (:source/start-line edge) 1)
                                           :platform (:platform caller)
                                           :evidence (:edge/evidence edge)}))))))
                       active-ids)
              sibling-base-rows (let [other-ids (remove #(= % target) active-ids)]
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
                                          [(vec other-ids)])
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
                       (->> (query/callees base-graph source opts)
                            (remove (fn [row]
                                      (if (:id row)
                                        (contains? removed-syms (:id row))
                                        false)))))
           ;; Also remove suppressed external refs from base if include-external?
           base-rows (if (and base-rows include-external? (seq suppressed-refs))
                       (let [sup-targets
                             (set (d/q '[:find [?t ...]
                                         :in $ [?rid ...]
                                         :where
                                         [?r :reference/id ?rid]
                                         [?r :reference/target-text ?t]]
                                       base-db (vec suppressed-refs)))]
                         (remove #(and (= :external (:classification %))
                                       (contains? sup-targets (:target %)))
                                 base-rows))
                       base-rows)
           ov-edges (->> (get-in overlay [:edges-by-from source])
                         (filter #(= :resolution/exact (:edge/resolution %)))
                         (keep (fn [edge]
                                 (let [tid (:edge/to edge)
                                       target (or (get-in overlay [:symbols-by-id tid])
                                                  (when-not (or (contains? tombstone-syms tid)
                                                                (str/starts-with? (str tid) "topic:"))
                                                    (graph-read/symbol-by-id base-db tid)))]
                                   (when target
                                     {:id (:id target)
                                      :name (:qualified-name target)
                                      :line (or (:source/start-line edge) 1)
                                      :platform (:platform target)
                                      :kind (:edge/kind edge)
                                      :evidence (:edge/evidence edge)})))))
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
          base-db (store/database base-graph)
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
           base-db (store/database base-graph)
           sup-ids-filter (when (seq suppressed)
                            (set (d/q '[:find [?t ...]
                                        :in $ [?rid ...]
                                        :where
                                        [?r :reference/id ?rid]
                                        [?r :reference/target-text ?t]]
                                      base-db (vec suppressed))))
           base-rows (when-not (and file (contains? (:tombstone-paths overlay) file))
                       (->> (query/unresolved base-graph opts)
                            (remove (fn [row]
                                      (or (contains? tombstone-syms (:from-id row))
                                          (and sup-ids-filter
                                               (contains? sup-ids-filter (:target row))))))))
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
           ov-rows (mapcat
                    (fn [t]
                      (->> (get-in overlay [:edges-by-to (:id t)])
                           (filter #(or (nil? edge-kind) (= edge-kind (:edge/kind %))))
                           (keep (fn [e]
                                   (when-let [sym (or (get-in overlay [:symbols-by-id (:edge/from e)])
                                                      (when-not (contains? tombstone-syms (:edge/from e))
                                                        (graph-read/symbol-by-id base-db (:edge/from e))))]
                                     {:topic-id (:id t)
                                      :topic-kind (:kind t)
                                      :key (:key t)
                                      :relationship (:edge/kind e)
                                      :symbol-id (:id sym)
                                      :symbol (:qualified-name sym)
                                      :platform (:platform sym)
                                      :file (:file sym)
                                      :line (or (:source/start-line e) 1)
                                      :evidence (:edge/evidence e)})))))
                    ov-topics)]
       (->> (concat base-rows ov-rows)
            (sort-by (juxt :relationship :symbol :line))
            (take 200)
            vec)))))

(defn- exact-relationship-count-merged [merged-graph candidates]
  (let [db (store/database merged-graph)
        ids (->> candidates
                 (filter #(and (:structurally-qualified? %)
                               (pos? (double (:intent-score % 0.0)))))
                 (take 12) (map :id) distinct vec)]
    (if (< (count ids) 2)
      0
      (let [id-set (set ids)
            edges (graph-read/adjacent-exact
                   db ids {:directions #{:outgoing}
                           :edge-kinds #{:edge.kind/calls :edge.kind/macro-invokes}
                           :limit 2000})]
        (count (filter #(contains? id-set (:to %)) edges))))))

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
   {:keys [mode semantic-timeout-ms candidate-count]}]
  (let [lateon (get-in config [:semantic :lateon-code])
        target-k (long (or candidate-count (:candidate-count lateon) 100))
        effective-timeout (long (or semantic-timeout-ms
                                    (:query-timeout-ms lateon)
                                    1500))
        started (System/currentTimeMillis)
        first-attempt (query/semantic-search-attempt
                       semantic-client config term
                       {:mode mode
                        :semantic-timeout-ms effective-timeout
                        :candidate-count target-k})]
    (if (or (nil? overlay)
            (= :fts-only (retrieval-mode/normalize mode))
            (not= :ok (:status first-attempt))
            (empty? (:candidates first-attempt)))
      first-attempt
      (let [raw (:candidates first-attempt)
            delta (overlay-semantic/semantic-delta base-graph overlay config)
            tombstone-file-ids (:tombstone-file-ids overlay)
            reusable (:reusable-base-hashes delta)
            stale (:stale-base-symbol-ids delta)
            surviving-count (count (filter #(surviving-base-candidate?
                                             tombstone-file-ids reusable stale %)
                                           raw))
            rejected-count (- (count raw) surviving-count)
            remaining-ms (- effective-timeout (- (System/currentTimeMillis) started))]
        (if (and (pos? rejected-count)
                 (< surviving-count target-k)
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
      (->> (concat lexical-sym lexical-agg)
           (reduce (fn [{:keys [seen results]} c]
                     (if (contains? seen (:id c))
                       {:seen seen :results results}
                       {:seen (conj seen (:id c)) :results (conj results c)}))
                   {:seen #{} :results []})
           :results
           (take candidate-limit)
           vec))))

(defn calibrate-overlay-semantic-scores
  "Calibrate exact float32 overlay MaxSim scores onto quantized NextPlaid base
  scores using the empirically measured ~0.99 multiplicative quantization ratio
  (measured with trained 4-bit PLAID residuals) when both pools are non-empty,
  preserving relative ordering cleanly."
  ([fresh-base ov-cands]
   (calibrate-overlay-semantic-scores fresh-base ov-cands {}))
  ([fresh-base ov-cands {:keys [quantization-scale] :or {quantization-scale 0.99}}]
   (if (or (empty? fresh-base) (empty? ov-cands))
     (vec ov-cands)
     (let [scale (double quantization-scale)]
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
        plan (intent/analyze
              term {:seed-mode (if intent-rerank?
                                 (or seed-mode (get-in config [:context :intent-seed-mode]))
                                 :single)
                    :max-seeds (or max-seeds (get-in config [:context :intent-max-seeds]))
                    :default-max-seeds (get-in config [:context :intent-max-seeds])
                    :default-candidate-count (get-in config [:semantic :lateon-code :candidate-count])
                    :semantic-candidate-count (get-in config [:semantic :lateon-code :candidate-count])
                    :multi-candidate-count (get-in config [:context :intent-candidate-count])})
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
        response
        (if (= :fts-only mode)
          (hybrid/fts-explain lexical-results)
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
                minimum-margin (get-in config [:context :query-router :minimum-margin])
                router-margin (if intent-rerank?
                                minimum-margin
                                (max 0.05 (double (or minimum-margin 0.02))))
                router-strategy (when (or (= :auto (:requested-seed-mode plan))
                                          (and (= :hybrid mode) (query/prose-search-query? term)))
                                  (intent/confident-advisory-shape intent-advisory router-margin))
                agg-for-all (when (and (= :hybrid mode) (= :set router-strategy))
                              (graph-read/aggregates-for-symbols db all-ids))
                aggregate-symbol-ids (when agg-for-all (set (keys agg-for-all)))
                results (hybrid/fuse-ranked-ids all-syms term lexical-ids semantic-ids
                                                (when (= :hybrid mode)
                                                  (cond-> {:semantic-score-by-id sem-score-by-id
                                                           :caller-counts caller-counts
                                                           :corpus-stats corpus-stats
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
            (cond->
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
              agg-for-all (assoc ::agg-cache {:all-id-set (set all-ids) :by-id agg-for-all}))))
        result-ids (mapv :id (:results response))
        agg-cache (::agg-cache response)
        agg-ev (if (and agg-cache (every? #(contains? (:all-id-set agg-cache) %) result-ids))
                 (select-keys (:by-id agg-cache) result-ids)
                 (graph-read/aggregates-for-symbols db result-ids))
        response (-> response
                     (dissoc ::agg-cache)
                     (update :results
                             (fn [rs]
                               (mapv (fn [c]
                                       (if-let [aggs (seq (get agg-ev (:id c)))]
                                         (assoc c :aggregates (vec aggs)
                                                :retrieval-classes (conj (set (:retrieval-classes c)) :aggregate))
                                         c))
                                     rs))))
        preferred (source-role/prefer (:results response) term source-preference
                                      (get-in config [:context :source-role-overrides]))
        {:keys [requested resolved reason]} (:resolution preferred)
        reranked (query/apply-reranker
                  db config candidate-reranker term (:results preferred)
                  {:mode mode
                   :intent-rerank? intent-rerank?
                   :resolved-source-preference resolved
                   :precomputed-query-embedding precomputed-rerank-query})
        minimum-margin (get-in config [:context :query-router :minimum-margin])
        advisory-shape (when (= :auto (:requested-seed-mode plan))
                         (intent/confident-advisory-shape
                          intent-advisory minimum-margin))
        qplan (cond-> plan
                advisory-shape (assoc :advisory-shape advisory-shape))
        qualified (if intent-rerank?
                    (intent/qualify term (:results reranked) qplan)
                    {:results (:results reranked) :provider :none :status :not-requested :reordered? false})
        resolved-plan (if intent-rerank?
                        (intent/resolve-plan
                         plan (:results qualified)
                         {:advisory (or intent-advisory {:provider :none :status :not-requested})
                          :minimum-advisory-margin minimum-margin
                          :exact-relationship-count (exact-relationship-count-merged merged-graph (:results qualified))})
                        plan)]
    (assoc response
           :results (cond-> (:results qualified)
                      include-features?
                      (->> (mapv (fn [c]
                                   (if (map? (:features c))
                                     (assoc-in c [:features :z-reranker]
                                               (double (or (:rerank-z-score c) 0.0)))
                                     c)))))
           :retrieval (assoc (:retrieval response)
                             :requested-source-preference requested
                             :resolved-source-preference resolved
                             :source-preference-reason reason
                             :source-role-counts (:role-counts preferred)
                             :source-preference-reordered? (:reordered? preferred)
                             :query-plan (dissoc resolved-plan :query-terms)
                             :reranker (select-keys reranked [:provider :status :reason :detail :model
                                                              :model-revision :mode :candidate-count
                                                              :cache-hits :cache-misses :latency-ms
                                                              :would-reorder? :reordered?])
                             :structural-qualification {:provider (:provider qualified)
                                                        :status (:status qualified)
                                                        :reordered? false}))))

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
