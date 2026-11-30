(ns llm-context.lexical
  "Query-term normalization shared by lexical symbol search: stop words,
  light suffix stemming, full-text query expansion, and a term-coverage score
  that is comparable across the base index and workspace overlays."
  (:require [clojure.string :as str]))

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
  "The original query plus stemmed terms it does not already contain, so
  Datalevin's unstemmed index also matches inflected forms."
  [term]
  (let [present (set (words term))
        extra (remove present (query-terms term))]
    (str/join " " (cons (or term "") extra))))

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
  "Term coverage over a symbol record's name, qualified name, signature and doc."
  [terms symbol]
  (coverage terms [(:name symbol) (:qualified-name symbol)
                   (:signature symbol) (:doc symbol)]))
