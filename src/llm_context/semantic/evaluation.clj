(ns llm-context.semantic.evaluation
  "Validation and ranked-retrieval metrics for semantic evaluation corpora."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]))

(def corpus-version 2)
(def supported-corpus-versions #{1 2})

(def ^:private selector-fields
  [:id :qualified-name :name :platform :file :kind])

(defn- non-blank-string? [value]
  (and (string? value) (not (str/blank? value))))

(defn- legacy-query? [query]
  (and (map? query) (nil? (:relevance query))
       (contains? query :expected)))

(defn- v1-relevance [query]
  (if (legacy-query? query)
    (zipmap (:expected query) (repeat 1))
    (:relevance query)))

(defn- normalize-selector [selector]
  (cond
    (string? selector) {:identity selector}
    (map? selector) selector
    :else selector))

(defn- normalize-relevance [version query]
  (if (= 2 version)
    (mapv normalize-selector (:relevance query))
    (mapv (fn [[identity grade]] {:identity identity :grade grade})
          (v1-relevance query))))

(defn- normalize-hard-negatives [version query]
  (mapv normalize-selector (or (:hard-negatives query) [])))

(defn normalize-query
  "Normalize one query into structured relevance and hard-negative selectors.
  The one-argument arity retains legacy/vector compatibility."
  ([query]
   (normalize-query (if (legacy-query? query) 0 1) query))
  ([version query]
   (assoc query
          :evaluation/corpus-version version
          :relevance (normalize-relevance version query)
          :hard-negatives (normalize-hard-negatives version query))))

(defn- selector-identity? [selector]
  (or (non-blank-string? (:id selector))
      (non-blank-string? (:qualified-name selector))))

(defn- v2-selector-errors [label selector relevance?]
  (cond-> []
    (not (map? selector))
    (conj (str label " must be a selector map"))

    (and (map? selector) (not (selector-identity? selector)))
    (conj (str label " must have a non-blank :id or :qualified-name"))

    (and (map? selector)
         (some #(and (contains? selector %)
                     (nil? (get selector %)))
               selector-fields))
    (conj (str label " selector fields cannot be nil"))

    (and relevance? (not (pos-int? (:grade selector))))
    (conj (str label " must have a positive integer :grade"))

    (and (not relevance?) (contains? selector :grade))
    (conj (str label " hard negative must not have :grade"))))

(defn- v1-query-errors [label query]
  (let [relevance (v1-relevance query)
        hard-negatives (or (:hard-negatives query) [])]
    (cond-> []
      (not (and (map? relevance)
                (seq relevance)
                (every? non-blank-string? (keys relevance))
                (every? pos-int? (vals relevance))))
      (conj (str "query " label
                 " must have non-empty string-to-positive-integer :relevance"))

      (not (and (vector? hard-negatives)
                (every? non-blank-string? hard-negatives)))
      (conj (str "query " label " :hard-negatives must be a vector of strings"))

      (seq (set/intersection (set (keys relevance)) (set hard-negatives)))
      (conj (str "query " label
                 " cannot mark the same identity relevant and a hard negative")))))

(defn- v2-query-errors [label query]
  (let [relevance (:relevance query)
        hard-negatives (or (:hard-negatives query) [])
        relevance-errors
        (when (vector? relevance)
          (mapcat (fn [[index selector]]
                    (v2-selector-errors
                     (str "query " label " relevance " index)
                     selector true))
                  (map-indexed vector relevance)))
        hard-negative-errors
        (when (vector? hard-negatives)
          (mapcat (fn [[index selector]]
                    (v2-selector-errors
                     (str "query " label " hard negative " index)
                     selector false))
                  (map-indexed vector hard-negatives)))
        relevant-selectors
        (if (vector? relevance)
          (set (keep #(when (map? %) (dissoc % :grade)) relevance))
          #{})
        negative-selectors
        (if (vector? hard-negatives)
          (set (filter map? hard-negatives))
          #{})]
    (cond-> (vec (concat relevance-errors hard-negative-errors))
      (not (and (vector? relevance) (seq relevance)))
      (conj (str "query " label " :relevance must be a non-empty vector"))

      (not (vector? hard-negatives))
      (conj (str "query " label " :hard-negatives must be a vector"))

      (seq (set/intersection relevant-selectors negative-selectors))
      (conj (str "query " label
                 " cannot mark the same selector relevant and a hard negative")))))

(defn- query-errors [version index query]
  (let [query-map? (map? query)
        legacy? (and query-map? (legacy-query? query))
        label (if query-map? (or (:id query) index) index)]
    (cond-> []
      (not query-map?)
      (conj (str "query " label " must be a map"))

      (and query-map? (not (non-blank-string? (:query query))))
      (conj (str "query " label " must have a non-blank :query"))

      (and query-map? (not legacy?) (not (keyword? (:id query))))
      (conj (str "query " label " must have a keyword :id"))

      (and query-map? (not legacy?) (not (keyword? (:language query))))
      (conj (str "query " label " must have a keyword :language"))

      (and query-map? (not legacy?) (not (keyword? (:query-type query))))
      (conj (str "query " label " must have a keyword :query-type"))

      (and query-map? (contains? #{0 1} version))
      (into (v1-query-errors label query))

      (and query-map? (= 2 version))
      (into (v2-query-errors label query)))))

(defn validate-corpus-data!
  "Validate a corpus and return its version plus normalized queries. Legacy
  query vectors are reported as version 0."
  [corpus]
  (let [legacy? (vector? corpus)
        version (if legacy? 0 (:corpus/version corpus))
        queries (if legacy? corpus (:queries corpus))
        errors
        (cond-> []
          (and (not legacy?)
               (not (contains? supported-corpus-versions version)))
          (conj (str ":corpus/version must be one of "
                     (sort supported-corpus-versions)))

          (not (and (vector? queries) (seq queries)))
          (conj ":queries must be a non-empty vector")

          (and (vector? queries)
               (not= (count (keep :id queries))
                     (count (distinct (keep :id queries)))))
          (conj "query :id values must be unique"))
        errors
        (if (contains? (conj supported-corpus-versions 0) version)
          (into errors
                (mapcat (fn [[index query]]
                          (query-errors version index query))
                        (map-indexed vector (or queries []))))
          errors)]
    (when (seq errors)
      (throw (ex-info (str "Invalid semantic evaluation corpus: "
                           (str/join "; " errors))
                      {:exit-code 2 :errors errors})))
    {:corpus/version version
     :queries (mapv #(normalize-query version %) queries)}))

(defn validate-corpus! [corpus]
  (:queries (validate-corpus-data! corpus)))

(defn read-corpus-data [path]
  (with-open [reader (java.io.PushbackReader. (io/reader path))]
    (validate-corpus-data! (edn/read {:eof nil} reader))))

(defn read-corpus [path]
  (:queries (read-corpus-data path)))

(defn identities [result]
  (set (remove nil? ((juxt :id :name :qualified-name) result))))

(defn selector-match?
  "True when a search result satisfies every identity and qualifier supplied
  by a normalized selector."
  [result selector]
  (and
   (if-let [identity (:identity selector)]
     (contains? (identities result) identity)
     true)
   (every? (fn [field]
             (or (not (contains? selector field))
                 (if (and (= :platform field) (seq (:platforms result)))
                   (contains? (set (:platforms result)) (get selector field))
                   (= (get selector field) (get result field)))))
           selector-fields)))

(defn- normalized-relevance [relevance]
  (if (map? relevance)
    (mapv (fn [[identity grade]] {:identity identity :grade grade}) relevance)
    (vec relevance)))

(defn grade
  "Return the highest relevance grade assigned to a result. This compatibility
  helper does not perform cross-result judgment deduplication."
  [result relevance]
  (reduce max 0
          (keep #(when (selector-match? result %) (:grade %))
                (normalized-relevance relevance))))

(defn relevant? [result relevance]
  (boolean (some #(selector-match? result %)
                 (normalized-relevance relevance))))

(defn recall-at-k?
  "Return whether any judged relevant result appears in the first k rows."
  [results relevance k]
  (boolean (some #(relevant? % relevance) (take k results))))

(defn hard-negative? [result hard-negatives]
  (boolean
   (some #(selector-match? result (normalize-selector %)) hard-negatives)))

(defn- dcg [grades]
  (reduce + 0.0
          (map-indexed
           (fn [index relevance]
             (/ (- (Math/pow 2.0 relevance) 1.0)
                (/ (Math/log (+ index 2.0)) (Math/log 2.0))))
           grades)))

(defn- ranked-grades [results relevance]
  (:grades
   (reduce
    (fn [{:keys [matched] :as state} result]
      (let [candidate
            (->> relevance
                 (map-indexed vector)
                 (remove (comp matched first))
                 (filter #(selector-match? result (second %)))
                 (sort-by (juxt (comp - :grade second) first))
                 first)]
        (if candidate
          (-> state
              (update :matched conj (first candidate))
              (update :grades conj (:grade (second candidate))))
          (update state :grades conj 0))))
    {:matched #{} :grades []}
    results)))

(defn ranked-metrics
  "Evaluate ordered results while allowing each relevance judgment to
  contribute gain at most once."
  [results {:keys [relevance hard-negatives]}]
  (let [relevance (normalized-relevance relevance)
        grades (ranked-grades results relevance)
        first-rank (some (fn [[index value]]
                           (when (pos? value) (inc index)))
                         (map-indexed vector grades))
        ideal (->> relevance (map :grade) (sort >) (take (count results)))
        ideal-dcg (dcg ideal)
        first-hard-negative-rank
        (some (fn [[index result]]
                (when (hard-negative? result hard-negatives) (inc index)))
              (map-indexed vector results))
        ndcg (if (pos? ideal-dcg) (/ (dcg grades) ideal-dcg) 0.0)]
    {:hit? (boolean first-rank)
     :first-relevant-rank first-rank
     :reciprocal-rank (if first-rank (/ 1.0 first-rank) 0.0)
     :ndcg (min 1.0 ndcg)
     :hard-negative-before-relevant?
     (boolean (and first-hard-negative-rank
                   (or (nil? first-rank)
                       (< first-hard-negative-rank first-rank))))}))

(defn paired-bootstrap-test
  "Two-sided paired bootstrap significance test comparing candidate per-query
  scores against baseline per-query scores with deterministic resampling."
  ([baseline-scores candidate-scores]
   (paired-bootstrap-test baseline-scores candidate-scores {}))
  ([baseline-scores candidate-scores {:keys [samples seed] :or {samples 10000 seed 42}}]
   (let [b (mapv double baseline-scores)
         c (mapv double candidate-scores)
         n (count b)]
     (when (or (zero? n) (not= n (count c)))
       (throw (ex-info "Paired bootstrap test requires equal non-empty score vectors"
                       {:baseline-count n :candidate-count (count c)})))
     (when-not (pos-int? samples)
       (throw (ex-info ":samples must be a positive integer" {:samples samples})))
     (let [diffs (double-array n)
           all-zero? (loop [i 0 z? true]
                       (if (< i n)
                         (let [d (- (nth c i) (nth b i))]
                           (aset diffs i d)
                           (recur (inc i) (and z? (zero? d))))
                         z?))
           b-mean (/ (reduce + 0.0 b) (double n))
           c-mean (/ (reduce + 0.0 c) (double n))
           delta (- c-mean b-mean)
           rng (java.util.Random. (long seed))
           boot (double-array samples)
           inv-n (/ 1.0 (double n))]
       (loop [s 0
              le-zero 0
              ge-zero 0]
         (if (< s samples)
           (let [sum (loop [i 0 acc 0.0]
                       (if (< i n)
                         (recur (inc i) (+ acc (aget diffs (.nextInt rng n))))
                         acc))
                 d (* sum inv-n)]
             (aset boot s d)
             (recur (inc s)
                    (if (<= d 0.0) (inc le-zero) le-zero)
                    (if (>= d 0.0) (inc ge-zero) ge-zero)))
           (do
             (java.util.Arrays/sort boot)
             (let [lo-idx (max 0 (int (Math/floor (* 0.025 (dec samples)))))
                   hi-idx (min (dec samples) (int (Math/ceil (* 0.975 (dec samples)))))
                   p-val (if all-zero?
                           1.0
                           (min 1.0 (* 2.0 (min (/ (double (inc le-zero)) (inc samples))
                                                (/ (double (inc ge-zero)) (inc samples))))))]
               {:n n
                :baseline-mean b-mean
                :candidate-mean c-mean
                :delta delta
                :ci-95 [(aget boot lo-idx) (aget boot hi-idx)]
                :p-value p-val
                :samples samples
                :seed seed}))))))))

(defn paired-randomization-test
  "Two-sided paired Fisher sign-flip permutation test comparing candidate vs
  baseline per-query scores. Uses exact 2^n enumeration when n <= 12 and
  deterministic Monte Carlo sampling otherwise."
  ([baseline-scores candidate-scores]
   (paired-randomization-test baseline-scores candidate-scores {}))
  ([baseline-scores candidate-scores {:keys [samples seed] :or {samples 10000 seed 42}}]
   (let [b (mapv double baseline-scores)
         c (mapv double candidate-scores)
         n (count b)]
     (when (or (zero? n) (not= n (count c)))
       (throw (ex-info "Paired randomization test requires equal non-empty score vectors"
                       {:baseline-count n :candidate-count (count c)})))
     (let [diffs (double-array n)
           _ (dotimes [i n]
               (aset diffs i (- (nth c i) (nth b i))))
           b-mean (/ (reduce + 0.0 b) (double n))
           c-mean (/ (reduce + 0.0 c) (double n))
           delta (- c-mean b-mean)
           thresh (- (Math/abs delta) 1.0e-12)
           inv-n (/ 1.0 (double n))]
       (if (<= n 12)
         (let [trials (bit-shift-left 1 n)
               extreme (loop [mask 0
                              cnt 0]
                         (if (< mask trials)
                           (let [sum (loop [i 0 acc 0.0]
                                       (if (< i n)
                                         (let [sign (if (zero? (bit-and mask (bit-shift-left 1 i)))
                                                      1.0
                                                      -1.0)]
                                           (recur (inc i) (+ acc (* sign (aget diffs i)))))
                                         acc))
                                 perm-abs (Math/abs (* sum inv-n))]
                             (recur (inc mask)
                                    (if (>= perm-abs thresh) (inc cnt) cnt)))
                           cnt))]
           {:n n
            :baseline-mean b-mean
            :candidate-mean c-mean
            :delta delta
            :p-value (/ (double extreme) (double trials))
            :exact? true
            :trials trials})
         (do
           (when-not (pos-int? samples)
             (throw (ex-info ":samples must be a positive integer" {:samples samples})))
           (let [rng (java.util.Random. (long seed))
                 extreme (loop [s 0
                                cnt 0]
                           (if (< s samples)
                             (let [sum (loop [i 0 acc 0.0]
                                         (if (< i n)
                                           (let [sign (if (.nextBoolean rng) 1.0 -1.0)]
                                             (recur (inc i) (+ acc (* sign (aget diffs i)))))
                                           acc))
                                   perm-abs (Math/abs (* sum inv-n))]
                               (recur (inc s)
                                      (if (>= perm-abs thresh) (inc cnt) cnt)))
                             cnt))]
             {:n n
              :baseline-mean b-mean
              :candidate-mean c-mean
              :delta delta
              :p-value (/ (double (inc extreme)) (double (inc samples)))
              :exact? false
              :trials samples})))))))

(defn- sym-field [sym kw ns-kw]
  (or (get sym kw) (get sym ns-kw)))

(def ^:private canonical-non-var-kinds
  #{:symbol.kind/function
    :symbol.kind/macro
    :symbol.kind/method
    :symbol.kind/class
    :symbol.kind/interface
    :symbol.kind/record
    :symbol.kind/protocol
    :symbol.kind/multi
    :symbol.kind/struct})

(defn detect-label-drift
  "Audit corpus relevance selectors against current graph symbols for missing
  symbols, thin re-export variable aliases, and canonical-definition shadows."
  [corpus symbols-by-qname]
  (let [queries (if (map? corpus) (:queries corpus) (vec corpus))
        normalized-by-qname (reduce-kv
                             (fn [m k v]
                               (let [entries (if (sequential? v) v [v])]
                                 (assoc m k (first entries))))
                             {}
                             symbols-by-qname)
        all-syms (mapcat (fn [[_ v]] (if (sequential? v) v [v])) symbols-by-qname)
        canonical-by-name (reduce
                           (fn [m s]
                             (let [k (sym-field s :kind :symbol/kind)
                                   n (sym-field s :name :symbol/name)
                                   qn (sym-field s :qualified-name :symbol/qualified-name)]
                               (if (and n qn (contains? canonical-non-var-kinds k))
                                 (update m n (fnil conj []) qn)
                                 m)))
                           {}
                           all-syms)
        findings
        (vec
         (mapcat
          (fn [q]
            (let [qid (:id q)
                  rel (normalized-relevance (:relevance q))]
              (mapcat
               (fn [sel]
                 (let [qname (or (:qualified-name sel) (:identity sel))
                       sym (when qname (get normalized-by-qname qname))
                       grade (:grade sel)]
                   (if-not sym
                     [{:query-id qid
                       :qualified-name qname
                       :grade grade
                       :issue :missing-symbol
                       :detail "Qualified name not found in graph symbol index"}]
                     (let [kind (sym-field sym :kind :symbol/kind)
                           doc (sym-field sym :doc :symbol/doc)
                           sname (sym-field sym :name :symbol/name)
                           alias? (and (= :symbol.kind/variable kind)
                                       (string? doc)
                                       (str/starts-with? doc "Alias for "))
                           alias-target (when alias?
                                          (second (re-find #"^Alias for ([^\s.]+)" doc)))
                           target-sym (when alias-target
                                        (get normalized-by-qname alias-target))
                           canonical-siblings (->> (get canonical-by-name sname)
                                                   (remove #{qname})
                                                   sort
                                                   vec)
                           alias-finding (when alias?
                                           {:query-id qid
                                            :qualified-name qname
                                            :grade grade
                                            :issue :reexport-alias
                                            :detail (str "Variable re-export alias: " doc)})
                           shadow-finding (cond
                                            (and alias? target-sym)
                                            {:query-id qid
                                             :qualified-name qname
                                             :grade grade
                                             :issue :canonical-shadow
                                             :detail (str "Shadows canonical symbol " alias-target)}

                                            (and (= :symbol.kind/variable kind)
                                                 (seq canonical-siblings))
                                            {:query-id qid
                                             :qualified-name qname
                                             :grade grade
                                             :issue :canonical-shadow
                                             :detail (str "Variable shadows canonical symbol(s): "
                                                          (str/join ", " canonical-siblings))})]
                       (keep identity [alias-finding shadow-finding])))))
               rel)))
          queries))]
    {:checked-queries (count queries)
     :checked-selectors (long (reduce + 0 (map #(count (normalized-relevance (:relevance %))) queries)))
     :drift-count (count findings)
     :findings findings}))
