(ns llm-context.semantic.prf
  "In-memory RM3/Bo1 pseudo-relevance feedback expansion over Stage-1 candidates."
  (:require [clojure.string :as str]
            [llm-context.lexical :as lexical]
            [llm-context.ranking.constants :as constants]
            [llm-context.source-role :as source-role]))

(def ^:private container-kinds
  #{:symbol.kind/namespace :symbol.kind/module})

(def ^:private code-boilerplate-terms
  #{"nil" "true" "false" "let" "def" "defn" "fn" "if" "when" "cond" "case"
    "do" "loop" "recur" "str" "vec" "map" "mapv" "seq" "set" "get" "assoc"
    "dissoc" "update" "into" "conj" "filter" "filterv" "keep" "remove"
    "reduce" "first" "second" "rest" "next" "last" "count" "empty" "some"
    "every" "apply" "comp" "partial" "constantly" "identity" "or" "and" "not"
    "var" "const" "return" "function" "null" "undefined" "this" "self"
    "arg" "args" "opt" "opts" "res" "ret" "val" "vals" "key" "keys" "err"
    "error" "result" "data" "state" "item" "items" "list" "name" "id" "type"})

(defn- doc-tokens [entry field-token-map]
  (let [k (:k entry)
        ft (or (get field-token-map k)
               (lexical/symbol-field-tokens (or (:enriched entry) entry)))]
    (concat (:name ft) (:doc ft) (:body ft))))

(defn- candidate-term? [query-term-set t]
  (and (string? t)
       (>= (count t) constants/prf-min-term-length)
       (not (re-matches #"\d+" t))
       (not (contains? query-term-set t))
       (not (contains? code-boilerplate-terms t))
       (not (lexical/stop-word? t))
       (not (lexical/meta-query-term? t))))

(defn- softmax-weights [entries]
  (let [scores (mapv #(double (or (:stage1-score %) 0.0)) entries)
        n (count scores)]
    (if (zero? n)
      []
      (let [mean (/ (reduce + 0.0 scores) (double n))
            var (/ (reduce + 0.0 (map #(let [d (- (double %) mean)] (* d d)) scores))
                   (double n))
            temp (max constants/prf-softmax-temp-floor (Math/sqrt var))
            max-s (reduce max Double/NEGATIVE_INFINITY scores)
            exps (mapv #(Math/exp (max -20.0 (min 0.0 (/ (- (double %) max-s) temp)))) scores)
            total (double (reduce + 0.0 exps))]
        (if (pos? total)
          (mapv #(/ (double %) total) exps)
          (vec (repeat n (/ 1.0 (double n)))))))))

(defn- eligible-feedback-pool [entries production-only? overrides]
  (let [tier2 (filterv #(= 2 (long (or (:tier %) 2))) entries)]
    (if (< (count tier2) 3)
      []
      (let [prod-pool (if production-only?
                        (let [filtered (filterv (fn [e]
                                                  (let [f (:file (or (:enriched e) e))]
                                                    (or (not (string? f))
                                                        (str/blank? f)
                                                        (= :production (source-role/classify f overrides)))))
                                                tier2)]
                          (if (>= (count filtered) 2) filtered tier2))
                        tier2)
            non-containers (filterv #(not (contains? container-kinds (get-in % [:enriched :kind]))) prod-pool)]
        (if (>= (count non-containers) 3)
          non-containers
          prod-pool)))))

(defn extract-feedback-terms
  "Select the top RM3/Bo1 expansion terms from top Stage-1 Tier-2 entries.
  Returns a map of {stemmed-term normalized-weight} or empty map when skipped."
  ([entries query-terms corpus-stats field-token-map]
   (extract-feedback-terms entries query-terms corpus-stats field-token-map {}))
  ([entries query-terms corpus-stats field-token-map
    {:keys [production-only? source-role-overrides top-docs expansion-terms]}]
   (let [top-docs (or top-docs constants/prf-default-top-docs)
         expansion-terms (or expansion-terms constants/prf-default-expansion-terms)
         qset (set query-terms)
         pool (eligible-feedback-pool entries production-only? source-role-overrides)]
     (if (or (< (count pool) 3) (empty? qset))
       {}
       (let [top-k (->> pool
                        (sort-by (juxt (comp - #(double (or (:stage1-score %) 0.0)))
                                       #(str (:k %))))
                        (take top-docs)
                        vec)
             doc-probs (softmax-weights top-k)
             rm1-raw
             (reduce
              (fn [acc [entry prob]]
                (let [all-toks (doc-tokens entry field-token-map)
                      filtered (filterv #(candidate-term? qset %) all-toks)
                      len-d (double (max 1 (count all-toks)))
                      freqs (frequencies filtered)]
                  (reduce-kv (fn [m t cnt]
                               (update m t (fnil + 0.0) (* (double prob) (/ (double cnt) len-d))))
                             acc
                             freqs)))
              {}
              (map vector top-k doc-probs))
             doc-count (long (:doc-count corpus-stats 0))
             df-map (:df corpus-stats)
             filtered-terms
             (keep (fn [[t _]]
                     (if (pos? doc-count)
                       (let [df (long (get df-map t 0))]
                         (when (and (or (< doc-count 10) (>= df 2))
                                    (or (< doc-count 4)
                                        (<= df (* constants/prf-max-df-fraction (double doc-count)))))
                           t))
                       t))
                   rm1-raw)
             cand-terms (vec filtered-terms)]
         (if (empty? cand-terms)
           {}
           (let [idf-map (lexical/corpus-idf (or corpus-stats {:doc-count (count entries) :df {}})
                                             cand-terms)
                 scored (->> cand-terms
                             (map (fn [t]
                                    [t (* (double (get idf-map t 1.0))
                                          (double (get rm1-raw t 0.0)))]))
                             (filter #(pos? (second %)))
                             (sort-by (juxt (comp - second) first))
                             (take expansion-terms)
                             vec)
                 total (double (reduce + 0.0 (map second scored)))]
             (if (pos? total)
               (into {} (map (fn [[t w]] [t (/ (double w) total)])) scored)
               {}))))))))

(defn feedback-scores
  "Compute normalized in-memory RM3/Bo1 pseudo-relevance feedback scores in
  [0, 1] for Stage-1 candidates plus compact telemetry."
  ([entries query-terms corpus-stats field-token-map]
   (feedback-scores entries query-terms corpus-stats field-token-map {}))
  ([entries query-terms corpus-stats field-token-map {:keys [top-docs] :as opts}]
   (let [top-docs (or top-docs constants/prf-default-top-docs)
         term-weights (extract-feedback-terms
                       entries query-terms corpus-stats field-token-map opts)]
     (if (empty? term-weights)
       {:scores {}
        :telemetry {:applied? false
                    :expansion-terms []}}
       (let [exp-terms (->> term-weights
                            (sort-by (juxt (comp - val) key))
                            (mapv key))
             stats (or corpus-stats (lexical/build-corpus-stats (map :enriched entries)))
             base-idf (lexical/corpus-idf stats exp-terms)
             weighted-idf (into {}
                                (map (fn [[t w]]
                                       [t (* (double w) (double (get base-idf t 1.0)))]))
                                term-weights)
             raw-scores (into {}
                              (keep (fn [{:keys [k enriched]}]
                                      (let [ft (or (get field-token-map k)
                                                   (lexical/symbol-field-tokens enriched))
                                            s (double (lexical/bm25f-score exp-terms stats weighted-idf ft))]
                                        (when (pos? s)
                                          [k s]))))
                              entries)
             max-score (double (reduce max 0.0 (vals raw-scores)))
             norm-scores (if (pos? max-score)
                           (into {} (map (fn [[k s]] [k (/ (double s) max-score)])) raw-scores)
                           {})]
         {:scores norm-scores
          :telemetry {:applied? true
                      :feedback-docs (min top-docs (count entries))
                      :expansion-terms (mapv (fn [t] {:term t :weight (get term-weights t)})
                                             exp-terms)}})))))
