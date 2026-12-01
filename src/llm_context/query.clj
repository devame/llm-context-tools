(ns llm-context.query
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [llm-context.graph.read :as graph-read]
            [llm-context.intent :as intent]
            [llm-context.intent.reranker :as learned-reranker]
            [llm-context.lexical :as lexical]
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
         exact (->> variants
                    (mapcat #(graph-read/exact-symbols db % candidate-limit))
                    distinct
                    (take fetch-limit)
                    vec)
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
                             (* 0.75 (double score))))
                   m (or rescue-rows [])))
         fulltext-ids (->> fulltext-scores
                           (sort-by (fn [[id score]] [(- score) id]))
                           (map first))
         primary-ids (distinct (concat (map :id exact) fulltext-ids))
         norm-needle (lexical/normalize-identifier term)
         trimmed (str/trim (or term ""))
         single-token? (and (not (str/blank? trimmed))
                            (not (re-find #"\s" trimmed)))
         substring-ids
         (when-not (seq primary-ids)
           (->> variants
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
         scored-prelim
         (mapv (fn [symbol]
                 (let [ft (graph-read/symbol-field-tokens-cached db symbol)
                       bm25f (lexical/bm25f-score terms corpus-stats idf-weights ft)]
                   {:symbol symbol :ft ft :bm25f bm25f}))
               candidate-recs)
         max-bm25f (reduce max 0.0 (map :bm25f scored-prelim))
         max-fts (reduce max 0.0
                         (filter #(Double/isFinite (double %))
                                 (vals fulltext-scores)))]
     (->> scored-prelim
          (map (fn [{:keys [symbol ft bm25f]}]
                 (let [id (:id symbol)
                       exact? (or (contains? exact-ids id)
                                  (lexical/exact-identifier-match? term symbol))
                       lit-count (lexical/exact-literal-match-count term symbol)
                       lit? (pos? lit-count)
                       norm-sub? (and single-token?
                                      (not exact?)
                                      (or (str/includes?
                                           (lexical/normalize-identifier (:name symbol))
                                           norm-needle)
                                          (str/includes?
                                           (lexical/normalize-identifier (:qualified-name symbol))
                                           norm-needle)))
                       tier (cond exact? 0 lit? 1 norm-sub? 2 :else 3)
                       norm-bm25f (if (pos? max-bm25f)
                                    (/ (double bm25f) (double max-bm25f))
                                    0.0)
                       shape-bonus (lexical/intent-shape-bonus term symbol)
                       raw-fts (get fulltext-scores id 0.0)
                       norm-fts (if (and (pos? max-fts)
                                         (Double/isFinite (double raw-fts)))
                                  (/ (double raw-fts) max-fts)
                                  0.0)
                       lit-bonus (+ (* 0.05 (min 3 (max 0 (dec lit-count))))
                                    (if (and lit? (lexical/verbatim-literal-match? term symbol))
                                      0.08
                                      0.0))
                       blended (if lit?
                                 (+ (* 0.90 (lexical/corpus-flat-coverage terms idf-weights ft))
                                    (* 0.10 norm-fts)
                                    lit-bonus
                                    shape-bonus)
                                 (+ (* 0.85 norm-bm25f)
                                    (* 0.15 norm-fts)
                                    shape-bonus))
                       score (if (or exact? lit?)
                               blended
                               (->> blended
                                    (hybrid/container-damping term false symbol)
                                    (hybrid/alias-damping false symbol)))]
                   (assoc symbol
                          ::tier tier
                          ::score score))))
          (sort-by (juxt ::tier
                         (comp - ::score)
                         :qualified-name))
          (mapv #(dissoc % ::tier ::score))
          hybrid/collapse-platforms
          (take candidate-limit)
          vec))))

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
  (let [paths (->> (graph-read/files-by-path db) keys sort vec)
        path-set (set paths)
        norm (normalize-file-arg target)]
    (when (str/blank? norm)
      (throw (ex-info "query outline requires a file path" {:exit-code 2})))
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
                             100)
         lexical-results (symbols graph term candidate-limit)]
     (case mode
       :fts-only
       (:results (hybrid/fts-explain lexical-results))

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

(defn intent-lexical-results
  "Retrieve bounded lexical and (when intent-rerank? is set) aggregate candidates."
  [graph term limit enabled?]
  (let [channels (if enabled?
                   [(symbols graph term limit)
                    (aggregate-symbols graph term limit)]
                   [(symbols graph term limit)])]
    (->> channels
         (apply concat)
         (reduce (fn [{:keys [seen results]} candidate]
                   (if (contains? seen (:id candidate))
                     (update {:seen seen :results results} :results
                             (fn [values]
                               (mapv (fn [existing]
                                       (if (= (:id existing) (:id candidate))
                                         (merge-with
                                          (fn [left right]
                                            (if (and (set? left) (set? right))
                                              (set/union left right)
                                              (or right left)))
                                          existing candidate)
                                         existing))
                                     values)))
                     {:seen (conj seen (:id candidate))
                      :results (conj results candidate)}))
                 {:seen #{} :results []})
         :results
         (take limit)
         vec)))

(def ^:private flow-edge-kinds
  #{:edge.kind/calls :edge.kind/macro-invokes})

(defn- exact-relationship-count
  "Count exact execution edges among structurally qualified candidates.
  Generic containment, imports, implementation, and reference edges do not
  establish an ordered flow."
  [graph candidates]
  (let [ids (->> candidates
                 (filter #(and (:structurally-qualified? %)
                               (pos? (double (:intent-score % 0.0)))))
                 (take 12) (map :id) distinct vec)]
    (if (< (count ids) 2)
      0
      (or (some-> (store/query
                   graph
                   '[:find (count ?edge)
                     :in $ [?from-id ...] [?to-id ...] [?kind ...]
                     :where
                     [?from :symbol/id ?from-id]
                     [?to :symbol/id ?to-id]
                     [?edge :edge/from ?from]
                     [?edge :edge/to ?to]
                     [?edge :edge/kind ?kind]
                     [?edge :edge/resolution :resolution/exact]]
                   [ids ids (vec flow-edge-kinds)])
                  ffirst long)
          0))))

(defn prose-search-query?
  "True when `term` is a multi-word query with more than 2 content stems."
  [term]
  (let [trimmed (str/trim (or term ""))]
    (and (str/includes? trimmed " ")
         (> (count (lexical/query-terms trimmed)) 2))))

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
         plan (intent/analyze
               term {:seed-mode (if intent-rerank?
                                  (or seed-mode
                                      (get-in config [:context
                                                      :intent-seed-mode]))
                                  :single)
                     :max-seeds (or max-seeds
                                    (get-in config [:context :intent-max-seeds]))
                     :default-max-seeds
                     (get-in config [:context :intent-max-seeds])
                     :default-candidate-count
                     (get-in config [:semantic :lateon-code :candidate-count])
                     :semantic-candidate-count
                     (get-in config [:semantic :lateon-code :candidate-count])
                     :multi-candidate-count
                     (get-in config [:context :intent-candidate-count])})
         candidate-limit (or (:candidate-count plan)
                             (get-in config [:semantic :lateon-code :candidate-count])
                             100)
         lexical-results (cond
                           (= :lateon-only mode) []
                           (some? precomputed-lexical-results) precomputed-lexical-results
                           :else (intent-lexical-results
                                  graph term candidate-limit intent-rerank?))
         db (store/database graph)
         minimum-margin (get-in config [:context :query-router :minimum-margin])
         confident-advisory (intent/confident-advisory-shape
                             intent-advisory minimum-margin)
         router-margin (if intent-rerank?
                         minimum-margin
                         (max 0.05 (double (or minimum-margin 0.02))))
         router-strategy (when (or (= :auto (:requested-seed-mode plan))
                                   (and (= :hybrid mode) (prose-search-query? term)))
                           (intent/confident-advisory-shape intent-advisory router-margin))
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
                      ranking-weights (assoc :ranking-weights ranking-weights))))
         aggregate-evidence
         (graph-read/aggregates-for-symbols
          db (mapv :id (:results response)))
         response
         (update response :results
                 (fn [results]
                   (mapv (fn [candidate]
                           (if-let [aggregates
                                    (seq (get aggregate-evidence
                                              (:id candidate)))]
                             (assoc candidate
                                    :aggregates (vec aggregates)
                                    :retrieval-classes
                                    (conj (set (:retrieval-classes candidate))
                                          :aggregate))
                             candidate))
                         results)))
         preferred
         (source-role/prefer
          (:results response) term source-preference
          (get-in config [:context :source-role-overrides]))
         {:keys [requested resolved reason]} (:resolution preferred)
         reranked (apply-reranker
                   db config candidate-reranker term (:results preferred)
                   {:mode mode
                    :intent-rerank? intent-rerank?
                    :resolved-source-preference resolved
                    :precomputed-query-embedding precomputed-rerank-query})
         advisory-shape (when (= :auto (:requested-seed-mode plan))
                          confident-advisory)
         qualification-plan
         (cond-> plan
           advisory-shape (assoc :advisory-shape advisory-shape))
         qualified (if intent-rerank?
                     (intent/qualify term (:results reranked)
                                     qualification-plan)
                     {:results (:results reranked)
                      :provider :none :status :not-requested
                      :reordered? false})
         resolved-plan
         (if intent-rerank?
           (intent/resolve-plan
            plan (:results qualified)
            {:advisory (or intent-advisory
                           {:provider :none :status :not-requested})
             :minimum-advisory-margin minimum-margin
             :exact-relationship-count
             (exact-relationship-count graph (:results qualified))})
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
                               :model-revision :mode :candidate-count
                               :cache-hits :cache-misses :latency-ms
                               :would-reorder? :reordered?])
                   :structural-qualification
                   {:provider (:provider qualified)
                    :status (:status qualified)
                    :reordered? false})))))

(defn search-explain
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
         plan (intent/analyze
               term {:seed-mode (if intent-rerank?
                                  (or seed-mode
                                      (get-in config [:context
                                                      :intent-seed-mode]))
                                  :single)
                     :max-seeds (or max-seeds
                                    (get-in config [:context :intent-max-seeds]))
                     :default-max-seeds
                     (get-in config [:context :intent-max-seeds])
                     :default-candidate-count
                     (get-in config [:semantic :lateon-code :candidate-count])
                     :semantic-candidate-count
                     (get-in config [:semantic :lateon-code :candidate-count])
                     :multi-candidate-count
                     (get-in config [:context :intent-candidate-count])})]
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
      (let [siblings (->> (graph-read/file-symbols db (:file sym))
                          (filter #(and (= (:qualified-name %) (:qualified-name sym))
                                        (= (:kind %) (:kind sym))))
                          (map :id))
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
  ([graph source {:keys [include-external?]}]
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
              :limit 100]
            [source]))]
     (vec
      (concat
       (map (fn [[id name line platform kind evidence]]
              {:id id :name name :line line :platform platform
               :kind kind :evidence evidence})
            exact)
       (map (fn [[target line kind evidence]]
              {:target target :line line :kind kind :evidence evidence
               :classification :external})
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
                 [?effect :source/start-line ?line]
                 [?effect :effect/detail ?detail]
                 [?effect :effect/confidence ?confidence]]
        [])
       (mapv (fn [[kind id name path line detail confidence]]
               {:kind kind :symbol-id id :symbol name :file path :line line
                :detail detail :confidence confidence}))))

(defn unresolved
  ([graph] (unresolved graph {}))
  ([graph {:keys [file platform kind classification]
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
           ['[?reference :reference/target-text ?target]
            '[?reference :reference/evidence ?evidence]
            '[?from :symbol/id ?from-id]
            '[?from :symbol/qualified-name ?from-name]
            '[(get-else $ ?reference :source/start-line 1) ?line]]))
         query-form
         (vec
          (concat
           [:find (if kind '?kind-filter '?kind)
            '?target '?from-id '?from-name
            (if file '?file-filter '?path)
            '?line
            (if (and platform (not file)) '?platform-filter '?platform)
            '?classification '?evidence
            :in]
           in-syms
           [:where]
           where-clauses
           [:order-by (if file
                        ['?line :asc '?target :asc]
                        ['?path :asc '?line :asc '?target :asc])
            :limit 500]))
         rows (store/query graph query-form in-vals)]
     (mapv (fn [[k target id name path line plat cls evidence]]
             {:kind k :target target :from-id id :from name
              :file path :line line :platform plat
              :classification cls :evidence evidence})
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
