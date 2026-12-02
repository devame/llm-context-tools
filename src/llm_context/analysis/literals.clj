(ns llm-context.analysis.literals
  "Deterministic extraction of distinctive string literals (option keys,
  environment/config keys, routes, compound identifiers) and bounded body terms
  from symbol bodies."
  (:require [clojure.string :as str]
            [llm-context.lexical :as lexical]))

(def ^:private upper-snake-pattern
  #"^[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+$")

(def ^:private compound-literal-pattern
  #"^[/:@]?[A-Za-z0-9][A-Za-z0-9/._:-]*[A-Za-z0-9]$")

(def ^:private max-literals-per-symbol 64)

(def ^:private ignored-keywords
  #{":as-alias" ":refer-macros" ":include-macros"
    ":require-macros" ":use-macros" ":only-in" ":req-un" ":opt-un"})

(def ^:private distinctive-keyword-pattern
  #"^::?[A-Za-z][A-Za-z0-9/._:?!-]*[A-Za-z0-9?!]$")

(defn distinctive-literal?
  "True for identifier-like string literals worth indexing on their owning
  symbol: UPPER_SNAKE_CASE keys (length 3..64) or compound keys/routes/paths
  containing '_', '-', '/', or '.' (length 4..64)."
  [s]
  (when (string? s)
    (let [n (count s)]
      (and (<= 3 n 64)
           (not (re-find #"\s" s))
           (boolean (re-find #"[A-Za-z]" s))
           (not (str/starts-with? s "http://"))
           (not (str/starts-with? s "https://"))
           (boolean
            (or (re-matches upper-snake-pattern s)
                (and (>= n 4)
                     (re-find #"[_./-]" s)
                     (re-matches compound-literal-pattern s))))))))

(defn distinctive-keyword?
  "True for namespaced keywords (:ns/attr) or compound multi-segment keywords
  (:kebab-key, :snake_key) worth indexing without matching generic single words."
  [s]
  (when (string? s)
    (let [n (count s)]
      (and (<= 4 n 64)
           (str/starts-with? s ":")
           (not (re-find #"\s" s))
           (not (contains? ignored-keywords s))
           (boolean (re-matches distinctive-keyword-pattern s))
           (boolean (or (str/includes? s "/")
                        (re-find #"[-_]" s)))))))

(defn- literal-sort-key [s]
  (let [high-priority? (or (boolean (re-matches upper-snake-pattern s))
                           (and (str/starts-with? s ":")
                                (str/includes? s "/")))]
    [(if high-priority? 0 1) s]))

(defn join-distinctive-literals
  "Filter, deduplicate, deterministically prioritize/sort, and join literals.
  Returns nil when none qualify."
  [values]
  (let [kept (->> values
                  (filter #(or (distinctive-literal? %)
                               (distinctive-keyword? %)))
                  distinct
                  (sort-by literal-sort-key)
                  (take max-literals-per-symbol)
                  vec)]
    (when (seq kept)
      (str/join " " kept))))

(defn- read-quoted-string
  "Read a double-quoted string starting just after the opening quote at `start`.
  Returns [decoded-string next-index]."
  [^String text ^long start]
  (let [n (.length text)
        sb (StringBuilder.)]
    (loop [i start]
      (if (>= i n)
        [nil n]
        (let [ch (.charAt text i)]
          (cond
            (= ch \\)
            (if (< (inc i) n)
              (let [esc (.charAt text (inc i))]
                (.append sb (case esc
                              \n \newline
                              \r \return
                              \t \tab
                              esc))
                (recur (+ i 2)))
              [nil n])

            (= ch \")
            [(str sb) (inc i)]

            :else
            (do
              (.append sb ch)
              (recur (inc i)))))))))

(defn- skip-regex-literal
  "Skip past a #\"...\" regex literal starting just after #\"."
  [^String text ^long start]
  (let [n (.length text)]
    (loop [i start]
      (if (>= i n)
        n
        (let [ch (.charAt text i)]
          (cond
            (= ch \\) (recur (min n (+ i 2)))
            (= ch \") (inc i)
            :else (recur (inc i))))))))

(defn- keyword-char? [^long code]
  (or (<= (int \A) code (int \Z))
      (<= (int \a) code (int \z))
      (<= (int \0) code (int \9))
      (contains? #{(int \/) (int \.) (int \_) (int \:) (int \?) (int \!) (int \-)} code)))

(defn- keyword-boundary? [^String text ^long idx]
  (or (zero? idx)
      (let [ch (.charAt text (dec idx))]
        (or (Character/isWhitespace ch)
            (contains? #{\( \[ \{ \# \' \` \~ \@ \, \^} ch)))))

(defn- read-keyword-token
  "Read a Clojure keyword token starting at `:` at `start`, returning [token next-index]."
  [^String text ^long start]
  (let [n (.length text)]
    (loop [i (inc start)]
      (if (and (< i n) (keyword-char? (int (.charAt text i))))
        (recur (inc i))
        [(subs text start i) i]))))

(defn- join-literals-set [str-vals kw-vals]
  (let [kept (->> (concat (filter distinctive-literal? str-vals) kw-vals)
                  distinct
                  (sort-by literal-sort-key)
                  (take max-literals-per-symbol)
                  vec)]
    (when (seq kept)
      (str/join " " kept))))

(declare clean-body-for-terms extract-body-terms*)

(defn extract-literals-and-body-terms
  "Single-pass extraction of both distinctive literals and bounded domain body
  terms from `source-text`, avoiding double string scanning and duplicate
  keyword pattern matching."
  ([source-text] (extract-literals-and-body-terms source-text nil))
  ([source-text exclude-doc]
   (when (string? source-text)
     (let [n (.length ^String source-text)
           sb (StringBuilder. n)
           lits
           (loop [i 0
                  skipped-doc? (if (nil? exclude-doc) true false)
                  lit-strs []
                  lit-kws []]
             (if (>= i n)
               (join-literals-set lit-strs lit-kws)
               (let [ch (.charAt ^String source-text i)]
                 (cond
                   (= ch \;)
                   (let [nl (.indexOf ^String source-text (int \newline) i)
                         end (if (neg? nl) n (inc nl))]
                     (.append sb ^String source-text i end)
                     (recur end skipped-doc? lit-strs lit-kws))

                   (= ch \\)
                   (let [end (min n (+ i 2))]
                     (.append sb \space)
                     (recur end skipped-doc? lit-strs lit-kws))

                   (and (= ch \#) (< (inc i) n) (= \" (.charAt ^String source-text (inc i))))
                   (do
                     (.append sb \space)
                     (recur (skip-regex-literal source-text (+ i 2)) skipped-doc? lit-strs lit-kws))

                   (= ch \")
                   (let [[s next-i] (read-quoted-string source-text (inc i))]
                     (.append sb \space)
                     (if (and (not skipped-doc?) (= s exclude-doc))
                       (recur next-i true lit-strs lit-kws)
                       (do
                         (when (and (string? s)
                                    (not (str/starts-with? s "http://"))
                                    (not (str/starts-with? s "https://")))
                           (.append sb s)
                           (.append sb \space))
                         (recur next-i skipped-doc?
                                (cond-> lit-strs s (conj s))
                                lit-kws))))

                   :else
                   (do
                     (.append sb ch)
                     (if (and (= ch \:) (keyword-boundary? source-text i))
                       (let [[kw next-i] (read-keyword-token source-text i)]
                         (.append sb ^String source-text (inc i) next-i)
                         (recur next-i skipped-doc? lit-strs
                                (cond-> lit-kws (distinctive-keyword? kw) (conj kw))))
                       (recur (inc i) skipped-doc? lit-strs lit-kws)))))))]
       {:literals lits
        :body-terms (extract-body-terms* (str sb))}))))

(defn extract-literals
  "Scan `source-text` for double-quoted string literals and distinctive keywords
  (ignoring comments, char literals, and regex literals), optionally skipping the
  first occurrence of `exclude-doc`, and return qualifying literals joined by spaces."
  ([source-text] (extract-literals source-text nil))
  ([source-text exclude-doc]
   (when (string? source-text)
     (let [n (.length ^String source-text)]
       (loop [i 0
              skipped-doc? (if (nil? exclude-doc) true false)
              lit-strs []
              lit-kws []]
         (if (>= i n)
           (join-literals-set lit-strs lit-kws)
           (let [ch (.charAt ^String source-text i)]
             (cond
               ;; Line comment
               (= ch \;)
               (let [nl (.indexOf ^String source-text (int \newline) i)]
                 (recur (if (neg? nl) n (inc nl)) skipped-doc? lit-strs lit-kws))

               ;; Character literal (e.g. \" or \; or \\)
               (= ch \\)
               (recur (min n (+ i 2)) skipped-doc? lit-strs lit-kws)

               ;; Regex literal #"..."
               (and (= ch \#) (< (inc i) n) (= \" (.charAt ^String source-text (inc i))))
               (recur (skip-regex-literal source-text (+ i 2)) skipped-doc? lit-strs lit-kws)

               ;; Double-quoted string literal
               (= ch \")
               (let [[s next-i] (read-quoted-string source-text (inc i))]
                 (if (and (not skipped-doc?) (= s exclude-doc))
                   (recur next-i true lit-strs lit-kws)
                   (recur next-i skipped-doc?
                          (cond-> lit-strs s (conj s))
                          lit-kws)))

               ;; Keyword token starting at delimiter boundary
               (and (= ch \:) (keyword-boundary? source-text i))
               (let [[kw next-i] (read-keyword-token source-text i)]
                 (recur next-i skipped-doc? lit-strs
                        (cond-> lit-kws (distinctive-keyword? kw) (conj kw))))

               :else
               (recur (inc i) skipped-doc? lit-strs lit-kws)))))))))

(defn extract-string-literals
  "Scan `source-text` for double-quoted string literals (ignoring comments,
  char literals, and regex literals), optionally skipping the first occurrence
  of `exclude-doc`, and return distinctive literals joined by spaces or nil."
  ([source-text] (extract-string-literals source-text nil))
  ([source-text exclude-doc]
   (when (string? source-text)
     (let [n (.length ^String source-text)]
       (loop [i 0
              skipped-doc? (if (nil? exclude-doc) Boolean/TRUE Boolean/FALSE)
              found []]
         (if (>= i n)
           (join-distinctive-literals found)
           (let [ch (.charAt ^String source-text i)]
             (cond
               ;; Line comment
               (= ch \;)
               (let [nl (.indexOf ^String source-text (int \newline) i)]
                 (recur (if (neg? nl) n (inc nl)) skipped-doc? found))

               ;; Character literal (e.g. \" or \; or \\)
               (= ch \\)
               (recur (min n (+ i 2)) skipped-doc? found)

               ;; Regex literal #"..."
               (and (= ch \#) (< (inc i) n) (= \" (.charAt ^String source-text (inc i))))
               (recur (skip-regex-literal source-text (+ i 2)) skipped-doc? found)

               ;; Double-quoted string literal
               (= ch \")
               (let [[s next-i] (read-quoted-string source-text (inc i))]
                 (if (and (not skipped-doc?) (= s exclude-doc))
                   (recur next-i Boolean/TRUE found)
                   (recur next-i skipped-doc? (cond-> found s (conj s)))))

               :else
               (recur (inc i) skipped-doc? found)))))))))

(def ^:private max-body-terms 64)
(def ^:private max-term-freq 3)

(def ^:private code-noise-words
  #{"defn" "def" "defmacro" "defonce" "defprotocol" "defrecord" "deftype"
    "defmethod" "defmulti" "declare" "let" "fn" "when" "cond" "case" "loop"
    "recur" "try" "catch" "finally" "throw" "var" "set" "put" "assoc" "dissoc"
    "conj" "cons" "into" "map" "mapv" "keep" "filter" "remove" "reduce" "apply"
    "comp" "partial" "str" "vec" "seq" "first" "second" "last" "rest" "next"
    "nth" "count" "empty" "nil" "true" "false" "not" "some" "every" "any"
    "atom" "deref" "swap" "reset" "merge" "update" "keys" "vals" "inc" "dec"
    "pos" "neg" "zero" "max" "min" "sort" "each" "while" "break" "return"
    "array" "table" "buffer" "string" "number" "boolean" "keyword" "symbol"
    "struct" "tuple" "len" "length" "push" "pop" "slice" "join" "split" "trim"
    "lower" "upper" "format" "printf" "print" "println" "prn" "require"
    "import" "use" "refer" "clojure" "core" "math" "object" "err" "res" "val"
    "key" "item" "items" "acc" "ret" "tmp" "idx" "arg" "args" "opt" "opts"
    "ctx" "env" "obj" "src" "dst" "out" "inp"})

(defn- clean-body-for-terms
  ([^String source-text exclude-doc]
   (clean-body-for-terms source-text exclude-doc :clojure))
  ([^String source-text exclude-doc syntax]
   (let [n (.length source-text)
         sb (StringBuilder. n)
         janet? (= :janet syntax)]
     (loop [i 0
            skipped-doc? (if (nil? exclude-doc) true false)]
       (if (>= i n)
         (str sb)
         (let [ch (.charAt source-text i)]
           (cond
             (or (and janet? (= ch \#))
                 (and (not janet?) (= ch \;)))
             (let [nl (.indexOf source-text (int \newline) i)
                   end (if (neg? nl) n (inc nl))]
               (.append sb source-text i end)
               (recur end skipped-doc?))

             (and (not janet?) (= ch \\))
             (do (.append sb \space)
                 (recur (min n (+ i 2)) skipped-doc?))

             (and (not janet?) (= ch \#) (< (inc i) n) (= \" (.charAt source-text (inc i))))
             (do (.append sb \space)
                 (recur (skip-regex-literal source-text (+ i 2)) skipped-doc?))

             (= ch \")
             (let [[s next-i] (read-quoted-string source-text (inc i))]
               (.append sb \space)
               (if (and (not skipped-doc?) (= s exclude-doc))
                 (recur next-i true)
                 (do
                   (when (and (string? s)
                              (not (str/starts-with? s "http://"))
                              (not (str/starts-with? s "https://")))
                     (.append sb s)
                     (.append sb \space))
                   (recur next-i skipped-doc?))))

             :else
             (do (.append sb ch)
                 (recur (inc i) skipped-doc?)))))))))

(defn- extract-body-terms*
  [cleaned]
  (let [candidates (lexical/words cleaned)
        kept
        (loop [rem candidates
               counts (transient {})
               prev nil
               acc (transient [])
               total 0]
          (if (or (not (seq rem)) (>= total max-body-terms))
            (persistent! acc)
            (let [tok (first rem)]
              (if (and (>= (count tok) 3)
                       (re-find #"[a-z]" tok)
                       (not= tok prev)
                       (not (lexical/stop-word? tok))
                       (not (contains? code-noise-words tok))
                       (< (long (get counts tok 0)) max-term-freq))
                (recur (next rem)
                       (assoc! counts tok (inc (long (get counts tok 0))))
                       tok
                       (conj! acc tok)
                       (inc total))
                (recur (next rem) counts prev acc total)))))]
    (when (seq kept)
      (str/join " " kept))))

(defn extract-body-terms
  "Extract an ordered, bounded sequence of domain body terms (callees, keys,
  identifiers, inline comments) from `source-text`, excluding `exclude-doc`,
  stop-words, and boilerplate. Preserves source order and caps per-term TF at
  3 and total emitted tokens at 64."
  ([source-text] (extract-body-terms source-text nil nil))
  ([source-text exclude-doc] (extract-body-terms source-text exclude-doc nil))
  ([source-text exclude-doc opts]
   (when (string? source-text)
     (extract-body-terms* (clean-body-for-terms source-text exclude-doc (:syntax opts :clojure))))))
