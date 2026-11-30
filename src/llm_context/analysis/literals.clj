(ns llm-context.analysis.literals
  "Deterministic extraction of distinctive string literals (option keys,
  environment/config keys, routes, compound identifiers) from symbol bodies."
  (:require [clojure.string :as str]))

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

(defn extract-literals
  "Scan `source-text` for double-quoted string literals and distinctive keywords
  (ignoring comments, char literals, and regex literals), optionally skipping the
  first occurrence of `exclude-doc`, and return qualifying literals joined by spaces."
  ([source-text] (extract-literals source-text nil))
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

               ;; Keyword token starting at delimiter boundary
               (and (= ch \:) (keyword-boundary? source-text i))
               (let [[kw next-i] (read-keyword-token source-text i)]
                 (recur next-i skipped-doc? (cond-> found (distinctive-keyword? kw) (conj kw))))

               :else
               (recur (inc i) skipped-doc? found)))))))))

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
