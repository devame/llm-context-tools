(ns llm-context.lexical
  "Query-term normalization shared by lexical symbol search: stop words,
  light suffix stemming, full-text query expansion, and a term-coverage score
  that is comparable across the base index and workspace overlays."
  (:require [clojure.set :as set]
            [clojure.string :as str]))

(def ^:private stop-words
  #{"a" "an" "and" "are" "as" "at" "be" "by" "can" "do" "does" "for" "from"
    "get" "has" "have" "how" "i" "if" "in" "into" "is" "it" "its" "of" "on"
    "or" "that" "the" "then" "there" "these" "this" "to" "was" "were" "what"
    "when" "where" "which" "who" "why" "will" "with"})

(defn stem
  "Conservative English suffix stripping: dispatched -> dispatch,
  statements -> statement, copies -> copy, running -> run. Words of four
  characters or fewer are left alone."
  [word]
  (let [w (str/lower-case (or word ""))
        n (count w)
        undouble (fn [s]
                   (if (and (> (count s) 3)
                            (= (nth s (dec (count s))) (nth s (- (count s) 2)))
                            (not (#{\l \s \z} (last s))))
                     (subs s 0 (dec (count s)))
                     s))]
    (cond
      (<= n 4) w
      (str/ends-with? w "ies") (str (subs w 0 (- n 3)) "y")
      (re-find #"(sses|xes|ches|shes|zes)$" w) (subs w 0 (- n 2))
      (and (str/ends-with? w "s") (not (str/ends-with? w "ss"))
           (not (str/ends-with? w "us")) (not (str/ends-with? w "is")))
      (subs w 0 (dec n))
      (and (str/ends-with? w "ing") (> n 5)) (undouble (subs w 0 (- n 3)))
      (and (str/ends-with? w "ed") (> n 4)) (undouble (subs w 0 (- n 2)))
      :else w)))

(defn words
  "Lower-case alphanumeric words. Identifier separators such as -, _, /, .
  and camelCase boundaries split words."
  [text]
  (->> (str/split (-> (or text "")
                      (str/replace #"([a-z0-9])([A-Z])" "$1 $2")
                      str/lower-case)
                  #"[^\p{L}\p{N}]+")
       (remove str/blank?)))

(defn normalize-identifier
  "Normalize an identifier or query token for underscore/hyphen-insensitive
  and case-insensitive comparison."
  [text]
  (-> (or text "")
      str/trim
      str/lower-case
      (str/replace "_" "-")))

(defn identifier-variants
  "Candidate identifier spellings covering _ <-> - across full identifiers
  and the final /-delimited symbol segment."
  [term]
  (let [s (str/trim (or term ""))]
    (cond
      (str/blank? s) []
      (re-find #"\s" s) [s]
      :else
      (let [idx (str/last-index-of s "/")
            head (when idx (subs s 0 (inc idx)))
            tail (when idx (subs s (inc idx)))]
        (->> (concat
              [s
               (str/replace s "_" "-")
               (str/replace s "-" "_")]
              (when idx
                [(str head (str/replace tail "_" "-"))
                 (str head (str/replace tail "-" "_"))
                 (str (str/replace head "_" "-") tail)
                 (str (str/replace head "-" "_") tail)]))
             (remove str/blank?)
             distinct
             vec)))))

(defn query-terms
  "Distinct stemmed content terms of a query, in order. Falls back to all
  words when every word is a stop word."
  [term]
  (let [ws (words term)
        content (remove stop-words ws)]
    (->> (if (seq content) content ws)
         (map stem)
         (remove str/blank?)
         distinct
         vec)))

(defn fulltext-query
  "Normalize whitespace-delimited query tokens so Datalevin FTS matches
  underscore identifiers against hyphenated definitions and inflected terms in
  multi-word queries, without splitting standalone hyphenated identifiers into
  loose OR tokens."
  [term]
  (let [raw (or term "")
        ws-tokens (->> (str/split (str/trim raw) #"\s+")
                       (remove str/blank?))
        single-id? (and (= 1 (count ws-tokens))
                        (not (re-find #"[^a-zA-Z0-9_./:-]" (first ws-tokens))))
        underscore-hyphens (keep (fn [tok]
                                   (when (str/includes? tok "_")
                                     (str/replace tok "_" "-")))
                                 ws-tokens)
        extra (if single-id?
                underscore-hyphens
                (let [present (set (words raw))]
                  (concat underscore-hyphens
                          (remove present (query-terms raw)))))
        present-raw (set ws-tokens)
        extra (->> extra (remove present-raw) distinct)]
    (if (seq extra)
      (str raw " " (str/join " " extra))
      raw)))

(defn literal-tokens
  "Distinct indexed body string literals recorded on `symbol`."
  [symbol]
  (let [raw (:literals symbol)]
    (if (str/blank? raw)
      []
      (->> (str/split (str/trim raw) #"\s+")
           (remove str/blank?)
           distinct
           vec))))

(defn exact-identifier-match?
  "True when `term` matches `symbol`'s id, name, or qualified-name verbatim
  or after case/underscore-to-hyphen normalization."
  [term symbol]
  (let [raw (str/trim (or term ""))
        norm (normalize-identifier raw)]
    (and (not (str/blank? raw))
         (or (= raw (:id symbol))
             (= raw (:name symbol))
             (= raw (:qualified-name symbol))
             (= norm (normalize-identifier (:name symbol)))
             (= norm (normalize-identifier (:qualified-name symbol)))))))

(defn- literal-spellings [s]
  (let [lower (str/lower-case (str/trim (or s "")))]
    (when-not (str/blank? lower)
      (let [bare (str/replace lower #"^:+" "")
            norm (str/replace bare "_" "-")]
        (into #{} (remove str/blank?) [lower bare norm])))))

(defn exact-literal-match-count
  "Count distinct indexed body literals on `symbol` matching the query or any
  whitespace token in it (case- and :/_/-/normalized)."
  [term symbol]
  (let [lits (literal-tokens symbol)
        trimmed (str/trim (or term ""))]
    (if (or (empty? lits) (str/blank? trimmed))
      0
      (let [tokens (into []
                         (comp (map #(str/replace % #"^[\"'`(\[]+|[\"'`),\]]+$" ""))
                               (remove str/blank?))
                         (str/split trimmed #"\s+"))
            query-spellings (into #{}
                                  (mapcat literal-spellings)
                                  (if (str/includes? trimmed " ")
                                    (cons trimmed tokens)
                                    tokens))]
        (if (empty? query-spellings)
          0
          (long
           (count
            (filter (fn [l]
                      (some query-spellings (literal-spellings l)))
                    lits))))))))

(defn exact-literal-match?
  "True when the query or any whitespace token in it matches one of the
  symbol's indexed body literals (case-insensitively)."
  [term symbol]
  (pos? (exact-literal-match-count term symbol)))

(defn symbol-stems
  "Set of stemmed content words from a symbol's name, qualified name,
  signature, doc, and indexed literals."
  [symbol]
  (into #{}
        (map stem)
        (mapcat words [(:name symbol)
                       (:qualified-name symbol)
                       (:signature symbol)
                       (:doc symbol)
                       (:literals symbol)])))

(defn term-idf-weights
  "Smoothed IDF weights for `terms` computed across `symbols` (or precomputed
  stem sets). Rare terms receive higher weight than ubiquitous terms."
  [terms symbols]
  (let [n (count symbols)]
    (if (or (empty? terms) (zero? n))
      {}
      (let [stem-sets (mapv #(if (set? %) % (symbol-stems %)) symbols)]
        (into {}
              (map (fn [t]
                     (let [df (count (filter (fn [stems]
                                               (some #(str/starts-with? % t) stems))
                                             stem-sets))
                           numerator (+ (double (max 0 (- n df))) 0.5)
                           denominator (+ (double df) 0.5)]
                       [t (Math/log (+ 1.0 (/ numerator denominator)))])))
              terms)))))

(defn weighted-coverage
  "IDF-weighted fraction of `terms` occurring as a word prefix on `target`
  (a symbol map or a precomputed stem set). Returns 0.0 when no terms exist."
  [terms weights target]
  (if (empty? terms)
    0.0
    (let [stems (if (set? target) target (symbol-stems target))
          hit? (fn [t] (some #(str/starts-with? % t) stems))]
      (loop [remaining terms
             matched 0.0
             total 0.0]
        (if-not (seq remaining)
          (if (pos? total) (/ matched total) 0.0)
          (let [t (first remaining)
                w (double (get weights t 1.0))]
            (recur (rest remaining)
                   (if (hit? t) (+ matched w) matched)
                   (+ total w))))))))

(defn coverage
  "Fraction of `terms` (from `query-terms`) that occur as a word prefix in the
  given texts. 0.0 when there are no terms."
  [terms texts]
  (if (empty? terms)
    0.0
    (let [stems (set (map stem (mapcat words texts)))
          hit? (fn [t] (some #(str/starts-with? % t) stems))]
      (double (/ (count (filter hit? terms)) (count terms))))))

(defn symbol-coverage
  "Term coverage over a symbol record's name, qualified name, signature, doc,
  and indexed literals."
  [terms symbol]
  (coverage terms [(:name symbol) (:qualified-name symbol)
                   (:signature symbol) (:doc symbol)
                   (:literals symbol)]))

(defn canonical-key
  "Canonical deduplication key [qualified-name file] for merging dual-platform
  .cljc symbols, falling back to [:id id] for unnamed symbols."
  [symbol]
  (if-let [qname (:qualified-name symbol)]
    [qname (:file symbol)]
    [:id (:id symbol)]))

(defn merge-platform-metadata
  "Merge complementary :literals, :doc, and :signature across sibling
  platform records of a collapsed .cljc symbol without adding empty keys."
  [primary siblings]
  (let [merged-lits (->> (keep :literals siblings)
                         (mapcat #(str/split (str/trim %) #"\s+"))
                         (remove str/blank?)
                         distinct
                         vec)
        merged-doc (or (:doc primary) (some :doc siblings))
        merged-sig (or (:signature primary) (some :signature siblings))]
    (cond-> primary
      (seq merged-lits) (assoc :literals (str/join " " merged-lits))
      (and merged-doc (nil? (:doc primary))) (assoc :doc merged-doc)
      (and merged-sig (nil? (:signature primary))) (assoc :signature merged-sig))))

(defn collapse-platforms
  "Merge results sharing [qualified-name file] (.cljc multi-platform symbols)
  into the first occurrence, listing all distinct platforms in :platforms when
  more than one exists and preserving unioned :matched-by sets."
  [items]
  (let [grouped (group-by canonical-key items)
        platforms (reduce (fn [m item]
                            (if-let [p (:platform item)]
                              (update m (canonical-key item) (fnil conj []) p)
                              m))
                          {} items)
        matched-by (reduce (fn [m item]
                             (if-let [mb (:matched-by item)]
                               (update m (canonical-key item) (fnil set/union #{}) mb)
                               m))
                           {} items)]
    (->> items
         (reduce (fn [{:keys [seen out]} item]
                   (let [k (canonical-key item)]
                     (if (contains? seen k)
                       {:seen seen :out out}
                       {:seen (conj seen k)
                        :out (conj out
                                   (let [ps (vec (distinct (get platforms k)))
                                         mb (get matched-by k)
                                         enriched (merge-platform-metadata item (get grouped k))]
                                     (cond-> enriched
                                       (> (count ps) 1) (assoc :platforms ps)
                                       mb (assoc :matched-by mb))))})))
                 {:seen #{} :out []})
         :out)))
