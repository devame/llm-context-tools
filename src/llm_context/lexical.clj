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

(def ^:private meta-query-terms
  #{"production" "function" "helper" "handler" "utility" "predicate" "code"
    "entry" "point" "one" "both" "main" "pure" "rather" "merely" "whether"
    "already" "current" "against" "before" "after" "without" "through"
    "between" "within" "across" "using" "used" "given"})

(defn stop-word?
  "True for English stop words stripped during query parsing and indexing."
  [w]
  (contains? stop-words (str/lower-case (or w ""))))

(defn meta-query-term?
  "True for meta-query descriptive noise words down-weighted or stripped when
  specific domain terms are present."
  [w]
  (contains? meta-query-terms (str/lower-case (or w ""))))

(def ^:private code-stem-overrides
  {"parse" "pars" "parses" "pars" "parsed" "pars" "parsing" "pars"
   "parser" "pars" "parsers" "pars"
   "evaluate" "evaluat" "evaluates" "evaluat" "evaluated" "evaluat"
   "evaluating" "evaluat" "evaluator" "evaluat" "evaluators" "evaluat"
   "evaluation" "evaluat" "evaluations" "evaluat"
   "override" "overrid" "overrides" "overrid" "overridden" "overrid"
   "overriding" "overrid"
   "persist" "persist" "persists" "persist" "persisted" "persist"
   "persisting" "persist" "persistence" "persist" "persistent" "persist"
   "resolve" "resolv" "resolves" "resolv" "resolved" "resolv"
   "resolving" "resolv" "resolver" "resolv" "resolution" "resolv"
   "normalize" "normaliz" "normalizes" "normaliz" "normalized" "normaliz"
   "normalizing" "normaliz" "normalizer" "normaliz" "normalization" "normaliz"
   "serialize" "serializ" "serializes" "serializ" "serialized" "serializ"
   "serializing" "serializ" "serializer" "serializ" "serialization" "serializ"
   "encode" "encod" "encodes" "encod" "encoded" "encod"
   "encoding" "encod" "encoder" "encod" "encoders" "encod"
   "decode" "decod" "decodes" "decod" "decoded" "decod"
   "decoding" "decod" "decoder" "decod" "decoders" "decod"
   "ingest" "ingest" "ingests" "ingest" "ingested" "ingest"
   "ingesting" "ingest" "ingestion" "ingest"
   "queue" "queu" "queues" "queu" "queued" "queu" "queueing" "queu" "queuing" "queu"
   "dispatch" "dispatch" "dispatches" "dispatch" "dispatched" "dispatch"
   "dispatching" "dispatch" "dispatcher" "dispatch" "dispatchers" "dispatch"
   "initialize" "initializ" "initializes" "initializ" "initialized" "initializ"
   "initializing" "initializ" "initializer" "initializ" "initialization" "initializ"
   "validate" "validat" "validates" "validat" "validated" "validat"
   "validating" "validat" "validator" "validat" "validation" "validat"
   "write" "writ" "writes" "writ" "written" "writ" "writing" "writ" "writer" "writ"
   "choose" "choos" "chooses" "choos" "chosen" "choos" "choosing" "choos"})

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
    (or (get code-stem-overrides w)
        (cond
          (<= n 4) w
          (str/ends-with? w "ies") (str (subs w 0 (- n 3)) "y")
          (re-find #"(sses|xes|ches|shes|zes)$" w) (subs w 0 (- n 2))
          (and (str/ends-with? w "s") (not (str/ends-with? w "ss"))
               (not (str/ends-with? w "us")) (not (str/ends-with? w "is")))
          (subs w 0 (dec n))
          (and (str/ends-with? w "ing") (> n 5)) (undouble (subs w 0 (- n 3)))
          (and (str/ends-with? w "ed") (> n 4)) (undouble (subs w 0 (- n 2)))
          :else w))))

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

(def ^:private contrastive-connector-pattern
  #"(?i)\b(?:rather\s+than|instead\s+of|as\s+opposed\s+to|not\s+merely|not\s+just)\b")

(defn split-contrastive-query
  "Split contrastive or negation clauses (e.g. 'X rather than Y') into positive
  and negative spans when the positive prefix retains at least 2 content stems.
  Preserves 'without' clauses intact so domain qualifiers are not dropped."
  [term]
  (let [raw (str/trim (or term ""))
        matcher (re-matcher contrastive-connector-pattern raw)]
    (if-not (.find matcher)
      {:positive (or term "") :negative nil :contrastive? false :negative-terms []}
      (let [before (str/trim (subs raw 0 (.start matcher)))
            after (str/trim (subs raw (.end matcher)))
            pos-terms (query-terms before)]
        (if (< (count pos-terms) 2)
          {:positive (or term "") :negative nil :contrastive? false :negative-terms []}
          (let [pos-set (set pos-terms)
                neg-terms (->> (query-terms after)
                               (remove #(contains? pos-set %))
                               vec)]
            {:positive before
             :negative (when (seq after) after)
             :contrastive? true
             :negative-terms neg-terms}))))))

(defn fulltext-query
  "Normalize whitespace-delimited query tokens so Datalevin FTS matches
  underscore identifiers against hyphenated definitions and inflected terms in
  multi-word queries (stripping stop words, meta-query noise, and contrastive
  negated clauses when specific positive terms exist), without splitting
  standalone hyphenated identifiers."
  [term]
  (let [raw (let [{:keys [positive contrastive?]} (split-contrastive-query term)]
              (if contrastive? positive (or term "")))
        ws-tokens (->> (str/split (str/trim raw) #"\s+")
                       (remove str/blank?))
        single-id? (and (= 1 (count ws-tokens))
                        (not (re-find #"[^a-zA-Z0-9_./:?!-]" (first ws-tokens))))]
    (if single-id?
      (let [tok (first ws-tokens)
            hy (when (str/includes? tok "_")
                 (str/replace tok "_" "-"))]
        (if (and hy (not= hy tok))
          (str raw " " hy)
          raw))
      (let [clean-word (fn [tok]
                         (str/lower-case
                          (str/replace tok #"^[^a-zA-Z0-9_]+|[^a-zA-Z0-9_]+$" "")))
            non-stop (vec (remove #(stop-word? (clean-word %)) ws-tokens))
            has-non-meta? (boolean
                           (some (fn [tok]
                                   (some #(and (not (stop-word? %))
                                               (not (meta-query-term? %)))
                                         (words tok)))
                                 non-stop))
            kept-ws (vec (if has-non-meta?
                           (remove #(meta-query-term? (clean-word %)) non-stop)
                           non-stop))
            surviving (if (seq kept-ws) kept-ws ws-tokens)
            underscore-hyphens (keep (fn [tok]
                                       (when (str/includes? tok "_")
                                         (str/replace tok "_" "-")))
                                     surviving)
            surviving-words (mapcat words surviving)
            content-stems (->> surviving-words
                               (remove stop-word?)
                               (#(if has-non-meta? (remove meta-query-term? %) %))
                               (map stem)
                               (remove str/blank?)
                               distinct)
            present-lower (into #{} (map str/lower-case) surviving)
            extra (->> (concat underscore-hyphens content-stems)
                       (remove #(contains? present-lower (str/lower-case %)))
                       distinct)]
        (str/join " " (concat surviving extra))))))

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

(defn verbatim-literal-match?
  "True when any indexed body literal on `symbol` equals the trimmed query or
  any whitespace token in it case-insensitively before separator normalization."
  [term symbol]
  (let [lits (literal-tokens symbol)
        trimmed (str/trim (or term ""))]
    (when (and (seq lits) (not (str/blank? trimmed)))
      (let [tokens (into []
                         (comp (map #(str/replace % #"^[\"'`(\[]+|[\"'`),\]]+$" ""))
                               (remove str/blank?))
                         (str/split trimmed #"\s+"))
            raw-targets (into #{}
                              (map str/lower-case)
                              (if (str/includes? trimmed " ")
                                (cons trimmed tokens)
                                tokens))]
        (boolean (some #(contains? raw-targets (str/lower-case %)) lits))))))

(defn literal-specificity
  "Length-normalized literal concentration in (0, 1] rewarding focused
  consumers over large config/state bags that mention dozens of literals."
  [lit-count symbol]
  (let [total (count (literal-tokens symbol))]
    (if (and (pos? (long lit-count)) (pos? total))
      (/ (double lit-count) (+ 4.0 (double total)))
      0.0)))

(defn symbol-stems
  "Set of stemmed content words from a symbol's name, qualified name,
  signature, doc, indexed literals, and body terms."
  [symbol]
  (into #{}
        (map stem)
        (mapcat words [(:name symbol)
                       (:qualified-name symbol)
                       (:signature symbol)
                       (:doc symbol)
                       (:literals symbol)
                       (:body-terms symbol)])))

(defn- text-stems [text]
  (if (str/blank? text)
    #{}
    (into #{} (map stem) (words text))))

(def ^:private field-weights
  [[:name 1.0]
   [:qname 0.80]
   [:doc 0.75]
   [:file 0.60]
   [:sig 0.50]
   [:lits 0.45]])

(defn symbol-field-stems
  "Map field keywords (:name :qname :doc :file :sig :lits :body) to stem sets."
  [symbol]
  {:name (text-stems (:name symbol))
   :qname (text-stems (:qualified-name symbol))
   :doc (text-stems (:doc symbol))
   :file (text-stems (:file symbol))
   :sig (text-stems (:signature symbol))
   :lits (text-stems (:literals symbol))
   :body (text-stems (:body-terms symbol))})

(def bm25f-field-specs
  [[:name 4.0 0.50]
   [:qname 2.5 0.50]
   [:doc 2.0 0.75]
   [:lits 1.8 0.75]
   [:file 1.5 0.50]
   [:sig 1.2 0.50]
   [:body 1.2 0.75]])

(def bm25f-k1 1.2)

(defn- symbol-file-str [symbol]
  (let [file-v (or (:file symbol) (:symbol/file symbol))]
    (cond
      (map? file-v) (:file/path file-v)
      (and (string? file-v) (str/starts-with? file-v "file:")) (subs file-v 5)
      :else file-v)))

(defn- tokenize-field [text strip-stops?]
  (if (str/blank? text)
    []
    (->> (words text)
         (#(if strip-stops? (remove stop-word? %) %))
         (map stem)
         (remove str/blank?)
         vec)))

(defn symbol-field-tokens
  "Map field keywords (:name :qname :doc :file :sig :lits :body) to ordered
  vectors of stemmed tokens preserving multiplicity and token adjacency."
  [symbol]
  {:name (tokenize-field (or (:name symbol) (:symbol/name symbol)) false)
   :qname (tokenize-field (or (:qualified-name symbol) (:symbol/qualified-name symbol)) false)
   :doc (tokenize-field (or (:doc symbol) (:symbol/doc symbol)) true)
   :file (tokenize-field (symbol-file-str symbol) true)
   :sig (tokenize-field (or (:signature symbol) (:symbol/signature symbol)) false)
   :lits (tokenize-field (or (:literals symbol) (:symbol/literals symbol)) false)
   :body (tokenize-field (or (:body-terms symbol) (:symbol/body-terms symbol)) true)})

(defn- compute-avgdl [len-sums non-empty]
  (into {}
        (map (fn [[fk _ _]]
               (let [s (long (get len-sums fk 0))
                     c (long (get non-empty fk 0))]
                 [fk (if (pos? c) (max 1.0 (/ (double s) (double c))) 1.0)])))
        bm25f-field-specs))

(defn build-corpus-stats
  "Build exact corpus-wide document frequencies and per-field non-empty average
  token lengths in a single pass over `symbols`."
  [symbols]
  (let [syms (vec symbols)
        n (long (count syms))
        df (java.util.HashMap.)
        field-keys (mapv first bm25f-field-specs)
        nf (count field-keys)
        sums (long-array nf)
        non-empty (long-array nf)]
    (doseq [s syms
            :let [ft (or (:field-tokens s) (symbol-field-tokens s))
                  seen (java.util.HashSet.)]]
      (dotimes [i nf]
        (let [toks (get ft (nth field-keys i))
              len (count toks)]
          (when (pos? len)
            (aset sums i (+ (aget sums i) (long len)))
            (aset non-empty i (inc (aget non-empty i)))
            (doseq [t toks]
              (.add seen t)))))
      (let [it (.iterator seen)]
        (while (.hasNext it)
          (let [t (.next it)]
            (.put df t (inc (long (.getOrDefault df t 0))))))))
    (let [len-sums (into {} (map-indexed (fn [i fk] [fk (aget sums i)]) field-keys))
          non-empty-map (into {} (map-indexed (fn [i fk] [fk (aget non-empty i)]) field-keys))
          df-map (into {} df)]
      {:doc-count n
       :df df-map
       :field-len-sums len-sums
       :field-non-empty non-empty-map
       :avgdl (compute-avgdl len-sums non-empty-map)})))

(defn merge-corpus-stats
  "Combine `base-stats - removed-stats + added-stats` cleanly for incremental
  workspace overlays without scanning untouched base symbols."
  [base-stats removed-stats added-stats]
  (let [doc-count (long (max 0 (+ (long (:doc-count base-stats 0))
                                  (- (long (:doc-count removed-stats 0)))
                                  (long (:doc-count added-stats 0)))))
        df-acc (transient (or (:df base-stats) {}))
        df-sub (reduce (fn [m [t c]]
                         (let [nxt (- (long (get m t 0)) (long c))]
                           (if (pos? nxt)
                             (assoc! m t nxt)
                             (dissoc! m t))))
                       df-acc
                       (:df removed-stats))
        df-merged (persistent!
                   (reduce (fn [m [t c]]
                             (if (pos? (long c))
                               (assoc! m t (+ (long (get m t 0)) (long c)))
                               m))
                           df-sub
                           (:df added-stats)))
        combine-fields
        (fn [k]
          (into {}
                (map (fn [[fk _ _]]
                       [fk (long (max 0 (+ (long (get-in base-stats [k fk] 0))
                                           (- (long (get-in removed-stats [k fk] 0)))
                                           (long (get-in added-stats [k fk] 0)))))]))
                bm25f-field-specs))
        len-sums (combine-fields :field-len-sums)
        non-empty (combine-fields :field-non-empty)]
    {:doc-count doc-count
     :df df-merged
     :field-len-sums len-sums
     :field-non-empty non-empty
     :avgdl (compute-avgdl len-sums non-empty)}))

(defn corpus-idf
  "Smoothed corpus-wide Robertson-Sparck Jones IDF weights for `terms`, with
  0.25x downweighting for meta-query noise when specific terms exist."
  [corpus-stats terms]
  (if (empty? terms)
    {}
    (let [n (double (max 1 (long (:doc-count corpus-stats 0))))
          df-map (:df corpus-stats)
          downweight-meta? (boolean (some #(not (contains? meta-query-terms %)) terms))]
      (into {}
            (map (fn [t]
                   (let [df (double (long (get df-map t 0)))
                         num (max 0.5 (+ (- n df) 0.5))
                         den (+ df 0.5)
                         idf (Math/log (+ 1.0 (/ num den)))
                         adj (if (and downweight-meta? (contains? meta-query-terms t))
                               (* 0.25 idf)
                               idf)]
                     [t adj])))
            terms))))

(def ^:private bigram-fields
  [:name :qname :doc :file :body])

(defn- ordered-pair-present? [tokens a b]
  (let [n (count tokens)]
    (loop [i 0
           last-a -10]
      (if (>= i n)
        false
        (let [tok (nth tokens i)]
          (if (and (= tok b) (pos? (- i last-a)) (<= (- i last-a) 2))
            true
            (recur (inc i) (if (= tok a) i last-a))))))))

(defn bigram-bonus
  "Additive score bonus for adjacent query-term pairs matching in order within
  a 2-token window inside identifier, path, doc, or body fields."
  [terms idf-weights field-tokens]
  (if (< (count terms) 2)
    0.0
    (let [raw-bonus
          (reduce (fn [acc [a b]]
                    (if (some #(ordered-pair-present? (get field-tokens %) a b)
                              bigram-fields)
                      (+ acc (* 0.25 (* 0.5 (+ (double (get idf-weights a 1.0))
                                               (double (get idf-weights b 1.0))))))
                      acc))
                  0.0
                  (partition 2 1 terms))
          cap (* 0.5 (reduce + 0.0 (map #(double (get idf-weights % 1.0)) terms)))]
      (min cap raw-bonus))))

(defn bm25f-score
  "Robertson-Zaragoza BM25F score with per-field weights and length
  normalization, TF saturation (k1 = 1.2), corpus IDF, and bigram bonus."
  [terms corpus-stats idf-weights field-tokens]
  (if (empty? terms)
    0.0
    (let [avgdl (:avgdl corpus-stats)
          active-fields
          (keep (fn [[fk weight b]]
                  (let [toks (get field-tokens fk)]
                    (when (seq toks)
                      (let [len (double (count toks))
                            avg (double (max 1.0 (double (get avgdl fk 1.0))))
                            norm (+ (- 1.0 (double b)) (* (double b) (/ len avg)))]
                        {:weight (double weight)
                         :norm norm
                         :freqs (frequencies toks)
                         :toks toks}))))
                bm25f-field-specs)]
      (if-not (seq active-fields)
        0.0
        (let [term-sum
              (reduce (fn [acc t]
                        (let [long-t? (>= (count t) 5)
                              pseudo-tf
                              (reduce (fn [ptf {:keys [weight norm freqs toks]}]
                                        (let [exact-tf (long (get freqs t 0))
                                              tf (cond
                                                   (pos? exact-tf) (double exact-tf)
                                                   (and long-t? (some #(str/starts-with? % t) toks)) 0.4
                                                   :else 0.0)]
                                          (if (pos? tf)
                                            (+ ptf (/ (* weight tf) norm))
                                            ptf)))
                                      0.0
                                      active-fields)]
                          (if (pos? pseudo-tf)
                            (let [idf (double (get idf-weights t 1.0))
                                  sat (/ (* pseudo-tf (+ bm25f-k1 1.0))
                                         (+ pseudo-tf bm25f-k1))]
                              (+ acc (* idf sat)))
                            acc)))
                      0.0
                      terms)]
          (+ term-sum (bigram-bonus terms idf-weights field-tokens)))))))

(def ^:private coverage-field-weights
  [[:name 1.0]
   [:qname 0.80]
   [:doc 0.75]
   [:file 0.60]
   [:body 0.55]
   [:sig 0.50]
   [:lits 0.45]])

(defn corpus-idf-coverage
  "Corpus-IDF-weighted fraction of query `terms` matched across symbol fields
  (including :body), preferring exact stem matches over long prefix hits."
  [terms idf-weights field-tokens]
  (if (empty? terms)
    0.0
    (let [field-sets (into {}
                           (map (fn [[fk _]]
                                  [fk (set (get field-tokens fk))]))
                           coverage-field-weights)]
      (loop [remaining terms
             matched 0.0
             total 0.0]
        (if-not (seq remaining)
          (if (pos? total) (/ matched total) 0.0)
          (let [t (first remaining)
                w (double (get idf-weights t 1.0))
                long-t? (>= (count t) 5)
                best-field (reduce
                            (fn [best [fk fw]]
                              (let [fset (get field-sets fk)
                                    fw (double fw)]
                                (cond
                                  (<= fw best) best
                                  (contains? fset t) fw
                                  (and long-t? (some #(str/starts-with? % t) fset)) (* 0.8 fw)
                                  :else best)))
                            0.0
                            coverage-field-weights)]
            (recur (rest remaining)
                   (+ matched (* w best-field))
                   (+ total w))))))))

(defn corpus-flat-coverage
  "Corpus-IDF-weighted fraction of query `terms` matched in any field of
  `field-tokens` without field-weight bias (used for Tier-1 literal matches)."
  [terms idf-weights field-tokens]
  (if (empty? terms)
    0.0
    (let [all-stems (into #{} (mapcat val) field-tokens)]
      (loop [remaining terms
             matched 0.0
             total 0.0]
        (if-not (seq remaining)
          (if (pos? total) (/ matched total) 0.0)
          (let [t (first remaining)
                w (double (get idf-weights t 1.0))
                long-t? (>= (count t) 5)
                hit (cond
                      (contains? all-stems t) 1.0
                      (and long-t? (some #(str/starts-with? % t) all-stems)) 0.8
                      :else 0.0)]
            (recur (rest remaining)
                   (+ matched (* w hit))
                   (+ total w))))))))

(defn term-idf-weights
  "Smoothed IDF weights for `terms` computed across `symbols` (or precomputed
  stem sets / field-stem maps). Rare terms receive higher weight than ubiquitous
  terms; meta-query words are downweighted when more specific terms exist."
  [terms symbols]
  (let [n (count symbols)]
    (if (or (empty? terms) (zero? n))
      {}
      (let [stem-sets (mapv #(cond
                               (set? %) %
                               (and (map? %) (set? (:name %)))
                               (reduce set/union #{} (vals %))
                               :else (symbol-stems %))
                             symbols)
            downweight-meta? (boolean (some #(not (contains? meta-query-terms %)) terms))]
        (into {}
              (map (fn [t]
                     (let [df (count (filter (fn [stems]
                                               (some #(str/starts-with? % t) stems))
                                             stem-sets))
                           numerator (+ (double (max 0 (- n df))) 0.5)
                           denominator (+ (double df) 0.5)
                           idf (Math/log (+ 1.0 (/ numerator denominator)))
                           adj (if (and downweight-meta? (contains? meta-query-terms t))
                                 (* 0.25 idf)
                                 idf)]
                       [t adj])))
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

(defn field-weighted-coverage
  "IDF-weighted fraction of `terms` matched across fields with field-importance
  weights (name > qualified-name > doc > file > signature > literals)."
  [terms weights target]
  (if (empty? terms)
    0.0
    (let [fields (if (and (map? target) (set? (:name target)))
                   target
                   (symbol-field-stems target))]
      (loop [remaining terms
             matched 0.0
             total 0.0]
        (if-not (seq remaining)
          (if (pos? total) (/ matched total) 0.0)
          (let [t (first remaining)
                w (double (get weights t 1.0))
                best-field (reduce
                            (fn [best [fk fw]]
                              (let [f-stems (get fields fk)]
                                (if (and (seq f-stems)
                                         (some #(str/starts-with? % t) f-stems))
                                  (max best (double fw))
                                  best)))
                            0.0
                            field-weights)]
            (recur (rest remaining)
                   (+ matched (* w best-field))
                   (+ total w))))))))

(def ^:private predicate-intent-pattern
  #"(?i)\b(?:predicate|whether|decides?|checks?|detects?|already|claims?)\b")

(def ^:private mutation-intent-pattern
  #"(?i)\b(?:persist\w*|writ\w*|sav\w*|mutat\w*|append\w*|commit\w*|ingest\w*|recover\w*|continu\w*|activat\w*|switch\w*|restor\w*)\b")

(def ^:private conversion-intent-pattern
  #"(?i)\b(?:convert\w*|transform\w*|turn\w*|serializ\w*|encod\w*|decod\w*|into)\b")

(defn intent-shape-bonus
  "Small lexical bonus when query phrasing matches idiomatic Clojure/Janet
  naming conventions (?, !, ->)."
  [query symbol]
  (let [q (or query "")
        sym-name (str (:name symbol))]
    (if (or (str/blank? q) (str/blank? sym-name))
      0.0
      (cond-> 0.0
        (and (str/ends-with? sym-name "?")
             (boolean (re-find predicate-intent-pattern q)))
        (+ 0.06)

        (and (str/ends-with? sym-name "!")
             (boolean (re-find mutation-intent-pattern q)))
        (+ 0.04)

        (and (str/includes? sym-name "->")
             (boolean (re-find conversion-intent-pattern q)))
        (+ 0.04)))))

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
