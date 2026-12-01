(ns llm-context.query
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [llm-context.graph.read :as graph-read]
            [llm-context.lexical :as lexical]
            [llm-context.ranking.constants :as constants]
            [llm-context.ranking.pipeline :as pipeline]
            [llm-context.semantic.hybrid :as hybrid]
            [llm-context.semantic.mode :as retrieval-mode]
            [llm-context.source-role :as source-role]
            [llm-context.store :as store]))

(defn stats [graph]
  (let [db (store/database graph)
        counts (graph-read/entity-counts db)]
    {:entities (reduce + 0 (vals counts))
     :files (get counts :entity.type/file 0)
     :symbols (get counts :entity.type/symbol 0)
     :edges (get counts :entity.type/edge 0)
     :references (get counts :entity.type/reference 0)
     :topics (get counts :entity.type/topic 0)
     :effects (get counts :entity.type/effect 0)
     :aggregates (get counts :entity.type/aggregate 0)
     :memberships (get counts :entity.type/membership 0)
     :languages (graph-read/grouped-counts db :file/language)
     :symbol-kinds (graph-read/grouped-counts db :symbol/kind)
     :edge-resolution (graph-read/grouped-counts db :edge/resolution)
     :reference-classification
     (graph-read/grouped-counts db :reference/classification)}))

(defn graph-quality
  "Return the persisted evidence-quality breakdown. Every traversable edge is
  exact by schema; weaker observations are counted by reference class."
  [graph]
  (let [db (store/database graph)
        counts (graph-read/entity-counts db)
        references (graph-read/grouped-counts db :reference/classification)]
    {:exact-edges (get counts :entity.type/edge 0)
     :references (get counts :entity.type/reference 0)
     :external (get references :external 0)
     :dynamic (get references :dynamic 0)
     :ambiguous (get references :ambiguous 0)
     :unresolved (get references :unresolved 0)}))

(defn- invalid-fulltext-expression? [error]
  (boolean
   (re-find
    #"(?i)(full.?text.*(parse|syntax)|parse.*(full.?text|query)|query.*syntax|lexical error|encountered .* at line)"
    (or (.getMessage ^Throwable error) ""))))

(defn- fulltext-or-literal [operation]
  (try
    (operation)
    (catch Exception error
      (if (invalid-fulltext-expression? error)
        []
        (throw error)))))

(defn- symbol-name-fts-expr [term]
  (let [tokens (->> (lexical/words term)
                    (remove str/blank?)
                    distinct
                    vec)
        clauses (mapv (fn [t]
                        (if (>= (count t) 3)
                          [:or
                           {:prefix t}
                           {:fuzzy t
                            :max-edits (if (>= (count t) 5) 2 1)
                            :transpositions? true
                            :max-expansions 50}]
                          {:prefix t}))
                      tokens)]
    (when (seq clauses)
      (if (= 1 (count clauses))
        (first clauses)
        (into [:or] clauses)))))

(defn lexical-candidates
  "Select a bounded identifier candidate pool using Datalevin native prefix
  and fuzzy full-text search on `symbol-names`, falling back to a normalized
  substring scan only for single-token mid-word fragments with zero FTS hits."
  [graph term limit]
  (let [db (store/database graph)
        limit (long (or limit 128))
        trimmed (str/trim (or term ""))
        norm-needle (lexical/normalize-identifier trimmed)
        single-token? (and (not (str/blank? trimmed))
                           (not (re-find #"\s" trimmed)))
        fts-expr (symbol-name-fts-expr trimmed)
        primary-rows
        (when (and fts-expr (pos? limit))
          (fulltext-or-literal
           #(graph-read/prepared-q
             db
             '[:find ?id ?name ?qualified ?platform ?score
               :in $ ?query ?limit
               :where
               [(fulltext $ ?query {:domains ["symbol-names"]
                                    :display :refs+scores
                                    :top 128})
                [[?symbol _ _ ?score]]]
               [?symbol :symbol/id ?id]
               [?symbol :symbol/name ?name]
               [?symbol :symbol/qualified-name ?qualified]
               [?symbol :symbol/platform ?platform]
               :order-by [?score :desc ?qualified :asc ?id :asc]
               :limit ?limit]
             fts-expr limit)))
        seen-rows
        (->> primary-rows
             (reduce (fn [{:keys [seen rows]} [id name qualified platform]]
                       (if (contains? seen id)
                         {:seen seen :rows rows}
                         {:seen (conj seen id)
                          :rows (conj rows {:id id :name name
                                            :qualified-name qualified
                                            :platform platform})}))
                     {:seen #{} :rows []})
             :rows)]
    (if (seq seen-rows)
      (vec (take limit seen-rows))
      (if (and single-token? (pos? limit) (>= (count norm-needle) 2))
        (->> (graph-read/prepared-q
              db
              '[:find ?id ?name ?qualified ?platform
                :where
                [?symbol :symbol/id ?id]
                [?symbol :symbol/name ?name]
                [?symbol :symbol/qualified-name ?qualified]
                [?symbol :symbol/platform ?platform]])
             (keep (fn [[id name qualified platform]]
                     (when (or (str/includes? (lexical/normalize-identifier name) norm-needle)
                               (str/includes? (lexical/normalize-identifier qualified) norm-needle))
                       {:id id :name name :qualified-name qualified :platform platform})))
             (sort-by (juxt :qualified-name :id))
             (take limit)
             vec)
        []))))

(defn symbols
  "Find symbols by exact name, separator-normalized identifier, distinctive
  body literal, substring, or IDF-weighted Datalevin full-text relevance."
  ([graph term]
   (symbols graph term 128))
  ([graph term limit]
   (let [db (store/database graph)
         candidate-limit (long (or limit 128))
         fetch-limit (min 320 (* 3 candidate-limit))
         {:keys [positive contrastive?]} (lexical/split-contrastive-query term)
         pos-term (if contrastive? positive term)
         variants (lexical/identifier-variants term)
         exact (graph-read/exact-symbols-batch db variants fetch-limit)
         primary-fts-q (lexical/fulltext-query pos-term)
         fulltext-query
         '[:find ?id ?score
           :in $ ?query ?limit
           :where
           [(fulltext $ ?query
                      {:domains ["symbols"]
                       :display :refs+scores
                       :top 320})
            [[?symbol ?attribute ?value ?score]]]
           [?symbol :symbol/id ?id]
           :order-by [?score :desc ?id :asc]
           :limit ?limit]
         fulltext-rows
         (fulltext-or-literal
          #(graph-read/prepared-q db fulltext-query primary-fts-q (long fetch-limit)))
         terms (lexical/query-terms pos-term)
         corpus-stats (graph-read/base-corpus-stats graph)
         idf-weights (lexical/corpus-idf corpus-stats terms)
         rescue-rows
         (when (and (> (count terms) 3) (>= (count fulltext-rows) fetch-limit))
           (let [top-idf-terms (->> terms
                                    (sort-by #(- (double (get idf-weights % 0.0))))
                                    (take 3))
                 rescue-q (str/join " " top-idf-terms)]
             (when (and (not (str/blank? rescue-q))
                        (not= rescue-q primary-fts-q))
               (fulltext-or-literal
                #(graph-read/prepared-q
                  db
                  '[:find ?id ?score
                    :in $ ?query
                    :where
                    [(fulltext $ ?query
                               {:domains ["symbols"]
                                :display :refs+scores
                                :top 48})
                     [[?symbol ?attribute ?value ?score]]]
                    [?symbol :symbol/id ?id]
                    :order-by [?score :desc ?id :asc]
                    :limit 48]
                  rescue-q)))))
         fulltext-scores
         (as-> (reduce (fn [scores [id score]]
                         (update scores id (fnil max Double/NEGATIVE_INFINITY)
                                 (double score)))
                       {} fulltext-rows)
               m
           (reduce (fn [scores [id score]]
                     (update scores id (fnil max Double/NEGATIVE_INFINITY)
                             (* constants/fts-rescue-score-discount (double score))))
                   m (or rescue-rows [])))
         fulltext-ids (->> fulltext-scores
                           (sort-by (fn [[id score]] [(- score) id]))
                           (map first))
         primary-ids (distinct (concat (map :id exact) fulltext-ids))
         norm-needle (lexical/normalize-identifier term)
         deduped-variants (:out
                           (reduce (fn [{:keys [seen out] :as acc} v]
                                     (let [nv (lexical/normalize-identifier v)]
                                       (if (or (str/blank? nv) (contains? seen nv))
                                         acc
                                         {:seen (conj seen nv) :out (conj out v)})))
                                   {:seen #{} :out []}
                                   variants))
         substring-ids
         (when-not (seq primary-ids)
           (->> deduped-variants
                (mapcat #(lexical-candidates graph % candidate-limit))
                (keep (fn [{:keys [id name qualified-name]}]
                        (when (or (str/includes?
                                   (lexical/normalize-identifier name)
                                   norm-needle)
                                  (str/includes?
                                   (lexical/normalize-identifier qualified-name)
                                   norm-needle))
                          id)))
                distinct))
         exact-ids (set (map :id exact))
         candidate-ids (take fetch-limit
                             (concat primary-ids substring-ids))
         candidates (graph-read/symbols-by-ids db candidate-ids)
         candidate-recs (keep #(get candidates %) candidate-ids)
         max-fts (reduce max 0.0
                         (filter #(Double/isFinite (double %))
                                 (vals fulltext-scores)))]
     (pipeline/rank-lexical-candidates
      term candidate-recs
      {:corpus-stats corpus-stats
       :query-terms terms
       :field-tokens-fn #(graph-read/symbol-field-tokens-cached db %)
       :aux-score-fn (fn [symbol]
                       (let [raw (double (get fulltext-scores (:id symbol) 0.0))]
                         (if (and (pos? max-fts) (Double/isFinite raw))
                           (/ raw max-fts)
                           0.0)))
       :exact-ids exact-ids
       :limit candidate-limit}))))

(defn aggregate-symbols
  "Find canonical owner symbols through the independent aggregate full-text
  domain. This increases recall for registry and inventory questions without
  inventing symbol relationships or replacing ordinary symbol retrieval."
  ([graph term] (aggregate-symbols graph term 32))
  ([graph term limit]
   (let [query-form
         [':find '?symbol-id '?score
          ':in '$ '?query
          ':where
          [(list 'fulltext '$ '?query
                 {:domains ["aggregates"]
                  :display :refs+scores
                  :top (long limit)})
           '[[?aggregate ?attribute ?value ?score]]]
          '[?aggregate :aggregate/owner ?symbol]
          '[?symbol :symbol/id ?symbol-id]
          ':order-by '[?score :desc ?symbol-id :asc]
          ':limit (long limit)]
         rows (fulltext-or-literal
               #(store/query graph query-form [term]))
         ids (->> rows (map first) distinct vec)
         symbols (graph-read/symbols-by-ids (store/database graph) ids)
         aggregates (graph-read/aggregates-for-symbols
                     (store/database graph) ids)]
     (mapv (fn [id]
             (assoc (get symbols id)
                    :retrieval-classes #{:aggregate}
                    :aggregates (get aggregates id [])))
           (filter #(contains? symbols %) ids)))))

(defn edit-distance
  "Small allocation-bounded Levenshtein distance used only after indexed
  candidate selection for missing-symbol suggestions."
  [left right]
  (let [left (str/lower-case (str left))
        right (str/lower-case (str right))]
    (loop [index 0 previous (vec (range (inc (count right))))]
      (if (= index (count left))
        (peek previous)
        (let [character (.charAt left index)
              current
              (reduce
               (fn [row column]
                 (conj row
                       (min (inc (peek row))
                            (inc (nth previous (inc column)))
                            (+ (nth previous column)
                               (if (= character (.charAt right column))
                                 0 1)))))
               [(inc index)] (range (count right)))]
          (recur (inc index) current))))))

(defn symbol-suggestions [graph term]
  (let [maximum (max 2 (min 5 (quot (inc (count term)) 3)))]
    (->> (lexical-candidates graph term 128)
         (keep (fn [{:keys [id name qualified-name platform]}]
                 (let [distance (edit-distance term name)]
                   (when (<= distance maximum)
                     {:id id :qualified-name qualified-name
                      :platform platform :edit-distance distance}))))
         (sort-by (juxt :edit-distance :qualified-name :id))
         (take 8)
         vec)))

(defn exact-symbol-matches
  "Resolve exact identifier matches (including _ <-> - variants), prioritizing
  verbatim matches and collapsing dual-platform .cljc siblings."
  [db term limit]
  (let [variants (lexical/identifier-variants term)
        raw (vec (distinct (mapcat #(graph-read/exact-symbols db % limit) variants)))]
    (when (seq raw)
      (->> raw
           (sort-by (juxt (fn [s]
                            (if (or (= term (:id s))
                                    (= term (:qualified-name s))
                                    (= term (:name s)))
                              0 1))
                          :qualified-name
                          :id))
           hybrid/collapse-platforms
           (take limit)
           vec))))

(defn find-symbol [graph term]
  (let [db (store/database graph)]
    (if-let [exact (seq (exact-symbol-matches db term 128))]
      (vec exact)
      (let [matches (symbols graph term)
            case-exact (filterv #(lexical/exact-identifier-match? term %) matches)]
        (cond
          (seq case-exact) case-exact
          (seq matches) matches
          :else {:matches [] :suggestions (symbol-suggestions graph term)})))))

(defn- normalize-file-arg [path]
  (-> (str path)
      (str/replace "\\" "/")
      (str/replace #"^(?:\./)+" "")))

(defn- resolve-file-path [db target]
  (let [norm (normalize-file-arg target)]
    (when (str/blank? norm)
      (throw (ex-info "query outline requires a file path" {:exit-code 2})))
    (if (graph-read/exact-file-path? db norm)
      norm
      (let [paths (->> (graph-read/files-by-path db) keys sort vec)
            path-set (set paths)]
        (cond
          (contains? path-set norm)
          norm

      (str/starts-with? norm "/")
      (let [abs-matches (filterv #(str/ends-with? norm (str "/" %)) paths)]
        (cond
          (= 1 (count abs-matches)) (first abs-matches)
          (> (count abs-matches) 1)
          (throw (ex-info (str "Ambiguous file path '" target "'; matches: "
                               (str/join ", " (take 10 abs-matches))
                               (when (> (count abs-matches) 10)
                                 (str " (+" (- (count abs-matches) 10) " more)")))
                          {:exit-code 2 :file target :matches (vec (take 20 abs-matches))}))
          :else
          (let [lower-norm (str/lower-case norm)
                sugs (vec (take 5 (filter #(str/includes? lower-norm (str/lower-case %)) paths)))]
            (throw (ex-info (str "No indexed file matches: " target
                                 (when (seq sugs)
                                   (str " (did you mean: " (str/join ", " sugs) "?)")))
                            {:exit-code 2 :file target :suggestions sugs})))))

      :else
      (let [suffix (str "/" norm)
            exact-suffix (filterv #(or (= % norm) (str/ends-with? % suffix)) paths)
            matches (if (seq exact-suffix)
                      exact-suffix
                      (let [lower-norm (str/lower-case norm)
                            lower-suffix (str "/" lower-norm)]
                        (filterv #(let [lp (str/lower-case %)]
                                    (or (= lp lower-norm)
                                        (str/ends-with? lp lower-suffix)))
                                 paths)))]
        (cond
          (= 1 (count matches)) (first matches)
          (> (count matches) 1)
          (throw (ex-info (str "Ambiguous file path '" target "'; matches: "
                               (str/join ", " (take 10 matches))
                               (when (> (count matches) 10)
                                 (str " (+" (- (count matches) 10) " more)")))
                          {:exit-code 2 :file target :matches (vec (take 20 matches))}))
          :else
          (let [lower-norm (str/lower-case norm)
                sugs (vec (take 5 (filter #(str/includes? (str/lower-case %) lower-norm) paths)))]
            (throw (ex-info (str "No indexed file matches: " target
                                 (when (seq sugs)
                                   (str " (did you mean: " (str/join ", " sugs) "?)")))
                            {:exit-code 2 :file target :suggestions sugs}))))))))

(defn- normalize-symbol-kind [kind]
  (when kind
    (if (keyword? kind)
      (if (namespace kind) kind (keyword "symbol.kind" (name kind)))
      (let [raw (str/lower-case (str kind))]
        (if (str/includes? raw "/")
          (keyword raw)
          (keyword "symbol.kind" raw))))))

(defn outline
  "Return the indexed symbols in a single file ordered by source location."
  ([graph target] (outline graph target {}))
  ([graph target {:keys [kind]}]
   (let [db (store/database graph)
         resolved (resolve-file-path db target)
         syms (graph-read/file-symbols db resolved)
         kind-kw (normalize-symbol-kind kind)
         filtered (if kind-kw
                    (filterv #(= kind-kw (:kind %)) syms)
                    syms)]
     {:file resolved :symbols filtered})))

(defn outline-command [graph args]
  (loop [remaining (seq args)
         target nil
         kind nil]
    (if-let [arg (first remaining)]
      (cond
        (= "--kind" arg)
        (if-let [value (second remaining)]
          (recur (nnext remaining) target value)
          (throw (ex-info "query outline --kind requires a value" {:exit-code 2})))

        (str/starts-with? arg "-")
        (throw (ex-info (str "Unknown query outline option: " arg) {:exit-code 2}))

        (nil? target)
        (recur (next remaining) arg kind)

        :else
        (throw (ex-info (str "Unexpected query outline argument: " arg) {:exit-code 2})))
      (do
        (when (str/blank? target)
          (throw (ex-info "query outline requires a file path" {:exit-code 2})))
        (outline graph target (cond-> {} kind (assoc :kind kind)))))))

(defn files
  "List indexed repository files, optionally filtered by case-insensitive substring."
  ([graph] (files graph nil))
  ([graph pattern]
   (let [paths (->> (graph-read/files-by-path (store/database graph)) keys sort)
         needle (some-> pattern str/trim not-empty str/lower-case)]
     (->> (if needle
            (filter #(str/includes? (str/lower-case %) needle) paths)
            paths)
          (mapv (fn [path] {:file path}))))))

(defn files-command [graph args]
  (loop [remaining (seq args)
         pattern nil]
    (if-let [arg (first remaining)]
      (cond
        (str/starts-with? arg "-")
        (throw (ex-info (str "Unknown query files option: " arg) {:exit-code 2}))

        (nil? pattern)
        (recur (next remaining) arg)

        :else
        (throw (ex-info "query files accepts at most one pattern argument" {:exit-code 2})))
      (files graph pattern))))

(defn parse-search-args
  "Parse query-search arguments shared by the CLI and resident service."
  [args]
  (let [term (or (first args)
                 (throw (ex-info "query search requires an argument"
                                 {:exit-code 2})))]
    (loop [remaining (next args)
           result {:term term
                   :mode retrieval-mode/default
                   :source-preference :auto
                   :intent-rerank? false
                   :semantic-timeout-ms nil
                   :explain? false}]
      (if-let [argument (first remaining)]
        (case argument
          "--explain" (recur (next remaining) (assoc result :explain? true))
          ("--mode" "--retrieval-mode")
          (if-let [value (second remaining)]
            (recur (nnext remaining)
                   (assoc result :mode (retrieval-mode/normalize value)))
            (throw (ex-info (str argument " requires fts-only, lateon-only, or hybrid")
                            {:exit-code 2})))
          "--source-preference"
          (if-let [value (second remaining)]
            (recur (nnext remaining)
                   (assoc result :source-preference
                          (source-role/normalize-preference value)))
            (throw (ex-info "--source-preference requires auto, production, test, or none"
                            {:exit-code 2})))
          "--intent-rerank"
          (recur (next remaining) (assoc result :intent-rerank? true))
          "--semantic-timeout-ms"
          (if-let [value (second remaining)]
            (let [timeout (parse-long value)]
              (when-not (pos-int? timeout)
                (throw (ex-info "--semantic-timeout-ms requires a positive integer"
                                {:exit-code 2})))
              (recur (nnext remaining)
                     (assoc result :semantic-timeout-ms timeout)))
            (throw (ex-info "--semantic-timeout-ms requires a positive integer"
                            {:exit-code 2})))
          (throw (ex-info (str "Unknown query search option: " argument)
                          {:exit-code 2})))
        result))))

(declare search-explain)

(defn search
  "Search using FTS-only, LateOn-only, or hybrid retrieval.

  The four-argument form remains the hybrid default. Pass {:mode ...} as the
  optional fifth argument for an explicit ablation."
  ([graph semantic-client config term]
   (search graph semantic-client config term {}))
  ([graph semantic-client config term {:keys [mode source-preference]
                                       :or {mode retrieval-mode/default
                                            source-preference :none}}]
   (let [mode (retrieval-mode/normalize mode)
         candidate-limit (or (get-in config
                                     [:semantic :lateon-code :candidate-count])
                             100)]
     (case mode
       :fts-only
       (:results (hybrid/fts-explain (symbols graph term candidate-limit)))

       (:lateon-only :hybrid)
       (:results
        (search-explain graph semantic-client config term
                        {:mode mode :source-preference source-preference}))))))

(defn semantic-search-attempt
  "Run only the external semantic phase of search.

  FTS-only deliberately does not contact the semantic sidecar."
  ([semantic-client config term]
   (semantic-search-attempt semantic-client config term retrieval-mode/default))
  ([semantic-client config term mode-or-options]
   (let [{:keys [mode] :as options}
         (if (map? mode-or-options) mode-or-options {:mode mode-or-options})
         mode (retrieval-mode/normalize (or mode retrieval-mode/default))]
     (if (= :fts-only mode)
       {:mode mode :status :not-requested :candidates [] :latency-ms 0
        :requested-timeout-ms (:semantic-timeout-ms options)
        :effective-timeout-ms (or (:semantic-timeout-ms options)
                                  (get-in config [:semantic :lateon-code
                                                  :query-timeout-ms]))}
       (let [{:keys [positive contrastive?]} (lexical/split-contrastive-query term)
             sem-term (if contrastive? positive term)]
         (hybrid/retrieve semantic-client config sem-term mode
                          {:candidate-count (:candidate-count options)
                           :timeout-ms (:semantic-timeout-ms options)}))))))

(defn merge-intent-candidates
  "Deduplicate and merge symbol + aggregate candidate channels in O(N) using an
  ID->index lookup table."
  [candidates limit]
  (->> candidates
       (reduce (fn [{:keys [seen results]} candidate]
                 (let [id (:id candidate)]
                   (if-let [idx (get seen id)]
                     {:seen seen
                      :results (update results idx
                                       #(merge-with
                                         (fn [left right]
                                           (if (and (set? left) (set? right))
                                             (set/union left right)
                                             (or right left)))
                                         % candidate))}
                     {:seen (assoc seen id (count results))
                      :results (conj results candidate)})))
               {:seen {} :results []})
       :results
       (take limit)
       vec))

(defn intent-lexical-results
  "Retrieve bounded lexical and (when intent-rerank? is set) aggregate candidates."
  [graph term limit enabled?]
  (let [channels (if enabled?
                   (concat (symbols graph term limit)
                           (aggregate-symbols graph term limit))
                   (symbols graph term limit))]
    (merge-intent-candidates channels limit)))

(defn prose-search-query?
  "True when `term` is a multi-word query with more than 2 content stems."
  [term]
  (pipeline/prose-search-query? term))

(defn hydrate-reranker-candidates
  "Hydrate {:calls :called-by :effects} onto the bounded prefix of `candidates`
  passed to the learned reranker, preserving any pre-populated fields."
  [db candidates limit]
  (pipeline/hydrate-reranker-candidates db candidates limit))

(defn should-rerank-search?
  "True when normal `query search` should run calibrated learned reranking:
  multi-word prose :hybrid queries when reranking is available and enabled, and
  neither a Tier-0 exact identifier nor a Tier-1 literal match holds rank 1."
  [config candidate-reranker mode term candidates]
  (pipeline/should-rerank-search? config candidate-reranker mode term candidates))

(defn apply-reranker
  "Apply learned candidate reranking for `--intent` flows or eligible prose
  hybrid searches, hydrating graph context only for the scored prefix."
  [db config candidate-reranker term candidates opts]
  (pipeline/apply-reranker db config candidate-reranker term candidates opts))

(defn search-explain-with-attempt
  "Fuse a completed semantic attempt with current lexical and graph state."
  ([graph config term semantic-attempt]
   (search-explain-with-attempt
    graph config term semantic-attempt {}))
  ([graph config term semantic-attempt options-or-mode]
   (let [{:keys [mode source-preference intent-rerank? seed-mode max-seeds
                 intent-advisory candidate-reranker precomputed-lexical-results
                 precomputed-rerank-query ranking-weights include-features?]}
         (if (map? options-or-mode)
           options-or-mode
           {:mode options-or-mode})
         mode (retrieval-mode/normalize
               (or mode (:mode semantic-attempt) retrieval-mode/default))
         source-preference (source-role/normalize-preference
                            (or source-preference :none))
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
                                  graph term candidate-limit intent-rerank?))
         db (store/database graph)
         router-strategy (pipeline/router-strategy-for-search
                          config term plan mode intent-advisory)
         response
         (case mode
           :fts-only (hybrid/fts-explain lexical-results)
           :lateon-only (hybrid/fuse-with-metadata
                         graph config term [] semantic-attempt mode)
           :hybrid (hybrid/fuse-with-metadata
                    graph config term lexical-results semantic-attempt mode
                    (cond-> {:source-preference source-preference
                             :router-strategy router-strategy
                             :include-features? (boolean include-features?)}
                      ranking-weights (assoc :ranking-weights ranking-weights))))]
     (pipeline/finalize-search-response
      db config term plan response
      {:mode mode
       :source-preference source-preference
       :intent-rerank? intent-rerank?
       :intent-advisory intent-advisory
       :candidate-reranker candidate-reranker
       :precomputed-rerank-query precomputed-rerank-query
       :include-features? (boolean include-features?)}))))

(defn search-explain
  "Run semantic retrieval (when enabled) and fuse with lexical and graph state."
  ([graph semantic-client config term]
   (search-explain graph semantic-client config term {}))
  ([graph semantic-client config term {:keys [mode source-preference
                                              intent-rerank?
                                              semantic-timeout-ms seed-mode
                                              max-seeds intent-advisory
                                              candidate-reranker
                                              ranking-weights
                                              include-features?]
                                       :or {mode retrieval-mode/default
                                            source-preference :none}}]
   (let [mode (retrieval-mode/normalize mode)
         plan (pipeline/analyze-search-plan
               config term {:intent-rerank? intent-rerank?
                            :seed-mode seed-mode
                            :max-seeds max-seeds})]
     (search-explain-with-attempt
      graph config term
      (semantic-search-attempt
       semantic-client config term
       {:mode mode :semantic-timeout-ms semantic-timeout-ms
        :candidate-count (:semantic-candidate-count plan)})
      (cond-> {:mode mode :source-preference source-preference
               :intent-rerank? intent-rerank? :seed-mode seed-mode
               :max-seeds max-seeds :intent-advisory intent-advisory
               :candidate-reranker candidate-reranker
               :include-features? (boolean include-features?)}
        ranking-weights (assoc :ranking-weights ranking-weights))))))

(defn cljc-sibling-ids
  "Return distinct IDs sharing [qualified-name kind] in the same .cljc file,
  plus target's platform, so callers queries include cross-platform call sites."
  [db target]
  (let [sym (graph-read/symbol-by-id db target)]
    (if (and sym (str/ends-with? (str (:file sym)) ".cljc"))
      (let [siblings (if (satisfies? graph-read/OverlayReadable db)
                       (->> (graph-read/file-symbols db (:file sym))
                            (filter #(and (= (:qualified-name %) (:qualified-name sym))
                                          (= (:kind %) (:kind sym))))
                            (map :id))
                       (graph-read/cljc-sibling-symbol-ids
                        db (:file sym) (:qualified-name sym) (:kind sym)))
            ids (->> (cons target siblings) distinct vec)]
        {:ids ids :platform (:platform sym)})
      {:ids [target] :platform (:platform sym)})))

(defn deduplicate-callers
  "Collapse duplicate [caller file line evidence] rows emitted across .cljc
  platforms, preferring the target's platform, then sort and bound."
  [preferred-platform limit rows]
  (->> rows
       (group-by (juxt :name :file :line :evidence))
       vals
       (map (fn [group]
              (first (sort-by (juxt #(if (= (:platform %) preferred-platform) 0 1)
                                    :id)
                              group))))
       (sort-by (juxt :name :line :id))
       (take limit)
       vec))

(defn callers [graph target]
  (let [db (store/database graph)
        {:keys [ids platform]} (cljc-sibling-ids db target)]
    (->> (store/query
          graph
          '[:find ?caller-id ?caller-name ?path ?line ?platform ?evidence
            :in $ [?target ...]
            :where [?callee :symbol/id ?target]
                   [?edge :edge/to ?callee]
                   [?edge :edge/from ?caller]
                   [?edge :edge/resolution :resolution/exact]
                   ;; A namespace containing the symbol is not a caller.
                   [?edge :edge/kind ?kind]
                   [(not= ?kind :edge.kind/contains)]
                   [?edge :edge/evidence ?evidence]
                   [?caller :symbol/id ?caller-id]
                   [?caller :symbol/qualified-name ?caller-name]
                   [?caller :symbol/platform ?platform]
                   [?caller :symbol/file ?file]
                   [?file :file/path ?path]
                   [(get-else $ ?edge :source/start-line 1) ?line]
                   :order-by [?caller-name :asc ?line :asc]
                   :limit 200]
          [ids])
         (map (fn [[id name path line plat evidence]]
                {:id id :name name :file path :line line
                 :platform plat :evidence evidence}))
         (deduplicate-callers platform 100))))

(defn callees
  ([graph source] (callees graph source {}))
  ([graph source {:keys [include-external? include-ref-id?]}]
   (let [exact
         (store/query
          graph
          '[:find ?target-id ?target-name ?line ?platform ?kind ?evidence
            :in $ ?source
            :where
            [?caller :symbol/id ?source]
            [?edge :edge/from ?caller]
            [?edge :edge/to ?target]
            [?target :symbol/id ?target-id]
            [?target :symbol/qualified-name ?target-name]
            [?target :symbol/platform ?platform]
            [?edge :edge/kind ?kind]
            [?edge :edge/resolution :resolution/exact]
            [?edge :edge/evidence ?evidence]
            [(get-else $ ?edge :source/start-line 1) ?line]
            :order-by [?target-name :asc ?line :asc]
            :limit 100]
          [source])
         external
         (when include-external?
           (store/query
            graph
            (if include-ref-id?
              '[:find ?target ?line ?kind ?evidence ?ref-id
                :in $ ?source
                :where
                [?caller :symbol/id ?source]
                [?reference :reference/symbol ?caller]
                [?reference :reference/classification :external]
                [?reference :reference/id ?ref-id]
                [?reference :reference/target-text ?target]
                [?reference :reference/kind ?kind]
                [?reference :reference/evidence ?evidence]
                [(get-else $ ?reference :source/start-line 1) ?line]
                :order-by [?target :asc ?line :asc]
                :limit 100]
              '[:find ?target ?line ?kind ?evidence
                :in $ ?source
                :where
                [?caller :symbol/id ?source]
                [?reference :reference/symbol ?caller]
                [?reference :reference/classification :external]
                [?reference :reference/target-text ?target]
                [?reference :reference/kind ?kind]
                [?reference :reference/evidence ?evidence]
                [(get-else $ ?reference :source/start-line 1) ?line]
                :order-by [?target :asc ?line :asc]
                :limit 100])
            [source]))]
     (vec
      (concat
       (map (fn [[id name line platform kind evidence]]
              {:id id :name name :line line :platform platform
               :kind kind :evidence evidence})
            exact)
       (map (fn [[target line kind evidence ref-id]]
              (cond-> {:target target :line line :kind kind :evidence evidence
                       :classification :external}
                include-ref-id? (assoc :reference-id ref-id)))
            external))))))

(defn callees-command [graph args]
  (let [source (first args)
        options (set (next args))]
    (when-not source
      (throw (ex-info "query callees requires an argument" {:exit-code 2})))
    (when-let [unknown (first (remove #{"--include-external"} options))]
      (throw (ex-info (str "Unknown query callees option: " unknown)
                      {:exit-code 2})))
    (callees graph source
             {:include-external? (contains? options "--include-external")})))

(defn effects [graph]
  (->> (store/query
        graph
        '[:find ?kind ?symbol-id ?symbol-name ?path ?line ?detail ?confidence
          :where [?effect :effect/kind ?kind]
                 [?effect :effect/symbol ?symbol]
                 [?symbol :symbol/id ?symbol-id]
                 [?symbol :symbol/qualified-name ?symbol-name]
                 [?symbol :symbol/file ?file]
                 [?file :file/path ?path]
                 [(get-else $ ?effect :source/start-line 1) ?line]
                 [(get-else $ ?effect :effect/detail "") ?detail]
                 [(get-else $ ?effect :effect/confidence 1.0) ?confidence]]
        [])
       (mapv (fn [[kind id name path line detail confidence]]
               {:kind kind :symbol-id id :symbol name :file path :line line
                :detail detail :confidence confidence}))))

(defn unresolved
  ([graph] (unresolved graph {}))
  ([graph {:keys [file platform kind classification include-ref-id?]
           :or {classification #{:unresolved :ambiguous}}}]
   (let [classifications (if (set? classification)
                           classification #{classification})
         in-syms (cond-> ['$ '?classifications]
                   file (conj '?file-filter)
                   platform (conj '?platform-filter)
                   kind (conj '?kind-filter))
         in-vals (cond-> [classifications]
                   file (conj file)
                   platform (conj platform)
                   kind (conj kind))
         where-clauses
         (vec
          (concat
           (cond
             file
             ['[?file :file/path ?file-filter]
              '[?from :symbol/file ?file]
              '[?reference :reference/symbol ?from]
              '[?reference :reference/classification ?classification]
              '[(contains? ?classifications ?classification)]
              '[?from :symbol/platform ?platform]]

             platform
             ['[?from :symbol/platform ?platform-filter]
              '[?reference :reference/symbol ?from]
              '[?reference :reference/classification ?classification]
              '[(contains? ?classifications ?classification)]
              '[?from :symbol/file ?file]
              '[?file :file/path ?path]]

             :else
             ['[?reference :reference/classification ?classification]
              '[(contains? ?classifications ?classification)]
              '[?reference :reference/symbol ?from]
              '[?from :symbol/file ?file]
              '[?file :file/path ?path]
              '[?from :symbol/platform ?platform]])
           (when (and file platform)
             ['[(= ?platform ?platform-filter)]])
           (if kind
             ['[?reference :reference/kind ?kind-filter]]
             ['[?reference :reference/kind ?kind]])
           (when include-ref-id?
             ['[?reference :reference/id ?ref-id]])
           ['[?reference :reference/target-text ?target]
            '[?reference :reference/evidence ?evidence]
            '[?from :symbol/id ?from-id]
            '[?from :symbol/qualified-name ?from-name]
            '[(get-else $ ?reference :source/start-line 1) ?line]]))
         query-form
         (vec
          (concat
           (cond-> [:find (if kind '?kind-filter '?kind)
                    '?target '?from-id '?from-name
                    (if file '?file-filter '?path)
                    '?line
                    (if (and platform (not file)) '?platform-filter '?platform)
                    '?classification '?evidence]
             include-ref-id? (conj '?ref-id)
             true (conj :in))
           in-syms
           [:where]
           where-clauses
           [:order-by (if file
                        ['?line :asc '?target :asc]
                        ['?path :asc '?line :asc '?target :asc])
            :limit 500]))
         rows (store/query graph query-form in-vals)]
     (mapv (fn [[k target id name path line plat cls evidence ref-id]]
             (cond-> {:kind k :target target :from-id id :from name
                      :file path :line line :platform plat
                      :classification cls :evidence evidence}
               include-ref-id? (assoc :reference-id ref-id)))
           rows))))

(defn- option-pairs [args]
  (loop [remaining (seq args) result {}]
    (if-let [option (first remaining)]
      (if-let [value (second remaining)]
        (recur (nnext remaining) (assoc result option value))
        (throw (ex-info (str option " requires a value") {:exit-code 2})))
      result)))

(defn unresolved-command [graph args]
  (let [options (option-pairs args)
        allowed #{"--file" "--platform" "--kind" "--classification"}]
    (when-let [unknown (first (remove allowed (keys options)))]
      (throw (ex-info (str "Unknown query unresolved option: " unknown)
                      {:exit-code 2})))
    (unresolved
     graph
     (cond-> {}
       (options "--file") (assoc :file (options "--file"))
       (options "--platform") (assoc :platform (keyword (options "--platform")))
       (options "--kind")
       (assoc :kind (keyword "edge.kind" (options "--kind")))
       (options "--classification")
       (assoc :classification (keyword (options "--classification")))))))

(defn topic-relationships
  "Return bounded exact relationships for a topic ID or literal key."
  ([graph topic] (topic-relationships graph topic {}))
  ([graph topic {:keys [edge-kind]}]
   (->> (store/query
         graph
         '[:find ?topic-id ?topic-kind ?key ?edge-kind ?symbol-id
                 ?qualified ?platform ?path ?line ?evidence
           :in $ ?topic ?edge-kind-filter
           :where
           (or [?target :topic/id ?topic]
               [?target :topic/key ?topic])
           [?target :topic/id ?topic-id]
           [?target :topic/kind ?topic-kind]
           [?target :topic/key ?key]
           [?edge :edge/to ?target]
           [?edge :edge/kind ?edge-kind]
           [(or (nil? ?edge-kind-filter)
                (= ?edge-kind-filter ?edge-kind))]
           [?edge :edge/from ?symbol]
           [?edge :edge/evidence ?evidence]
           [?symbol :symbol/id ?symbol-id]
           [?symbol :symbol/qualified-name ?qualified]
           [?symbol :symbol/platform ?platform]
           [?symbol :symbol/file ?file]
           [?file :file/path ?path]
           [(get-else $ ?edge :source/start-line 1) ?line]
           :order-by [?edge-kind :asc ?qualified :asc ?line :asc]
           :limit 200]
         [topic edge-kind])
        (mapv (fn [[topic-id topic-kind key edge-kind symbol-id qualified
                    platform path line evidence]]
                {:topic-id topic-id :topic-kind topic-kind :key key
                 :relationship edge-kind :symbol-id symbol-id
                 :symbol qualified :platform platform :file path :line line
                 :evidence evidence})))))

(def topic-command-kinds
  {"registrations" :edge.kind/topic-registers
   "dispatchers" :edge.kind/event-dispatches
   "subscribers" :edge.kind/subscribes
   "state-readers" :edge.kind/state-reads
   "state-writers" :edge.kind/state-writes})

(defn topics-command [graph subcommand args]
  (let [topic (first args)]
    (when-not topic
      (throw (ex-info (str "query " subcommand " requires a topic ID or key")
                      {:exit-code 2})))
    (topic-relationships
     graph topic
     (cond-> {}
       (get topic-command-kinds subcommand)
       (assoc :edge-kind (get topic-command-kinds subcommand))))))

(defn transitive-callees
  "Return a bounded, cycle-safe breadth-first trace over exact call edges."
  ([graph source]
   (transitive-callees graph source {:depth 4 :limit 200}))
  ([graph source {:keys [depth limit] :or {depth 4 limit 200}}]
   (when-not (pos-int? depth)
     (throw (ex-info "Trace depth must be a positive integer"
                     {:exit-code 2 :depth depth})))
   (when-not (pos-int? limit)
     (throw (ex-info "Trace limit must be a positive integer"
                     {:exit-code 2 :limit limit})))
   (let [db (store/database graph)]
     (when-not (graph-read/symbol-by-id db source)
       (throw (ex-info (str "Unknown trace source: " source)
                       {:exit-code 2 :source source})))
     (let [finish
           (fn [results depth-truncated? limit-truncated?]
             {:source source
              :depth depth
              :limit limit
              :results (vec (sort-by (juxt :depth :name :id) results))
              :truncated? (or depth-truncated? limit-truncated?)
              :truncation {:depth? depth-truncated?
                           :limit? limit-truncated?}})]
       (loop [frontier [source]
              visited #{source}
              level 0
              results []]
         (cond
           (empty? frontier)
           (finish results false false)

           (>= level depth)
           (finish results
                   (boolean (seq (graph-read/outgoing-call-targets
                                  db frontier visited 1)))
                   false)

           :else
           (let [remaining (- limit (count results))
                 candidates (graph-read/outgoing-call-targets
                             db frontier visited (inc remaining))
                 overflow? (> (count candidates) remaining)
                 selected (vec (take remaining candidates))
                 next-depth (inc level)
                 layer (mapv (fn [{:keys [id qualified-name]}]
                               {:id id :name qualified-name
                                :depth next-depth})
                             selected)
                 next-frontier (mapv :id selected)
                 visited (into visited next-frontier)
                 results (into results layer)]
             (cond
               overflow?
               (finish results false true)

               (= (count results) limit)
               (let [deeper? (boolean
                              (seq (graph-read/outgoing-call-targets
                                    db next-frontier visited 1)))]
                 (finish results
                         (and (= next-depth depth) deeper?)
                         deeper?))

               :else
               (recur next-frontier visited next-depth results)))))))))

(defn trace-command [graph settings args]
  (let [source (first args)]
    (when-not source
      (throw (ex-info "query trace requires an argument" {:exit-code 2})))
    (let [options (option-pairs (next args))
          allowed #{"--depth" "--limit"}]
      (when-let [unknown (first (remove allowed (keys options)))]
        (throw (ex-info (str "Unknown query trace option: " unknown)
                        {:exit-code 2})))
      (let [parse-positive
            (fn [option default]
              (if-let [value (get options option)]
                (let [parsed (parse-long value)]
                  (when-not (pos-int? parsed)
                    (throw (ex-info (str option " must be a positive integer")
                                    {:exit-code 2 :option option
                                     :value value})))
                  parsed)
                default))]
        (transitive-callees
         graph source
         {:depth (parse-positive "--depth"
                                 (get-in settings [:context :trace-depth] 4))
          :limit (parse-positive "--limit"
                                 (get-in settings [:context :trace-limit]
                                         200))})))))

(defn entry-points [graph]
  (graph-read/entry-points (store/database graph)))
