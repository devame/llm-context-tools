(ns llm-context.analysis.literals
  "Deterministic extraction of distinctive string literals (option keys,
  environment/config keys, routes, compound identifiers) from symbol bodies."
  (:require [clojure.string :as str]))

(def ^:private upper-snake-pattern
  #"^[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+$")

(def ^:private compound-literal-pattern
  #"^[/:@]?[A-Za-z0-9][A-Za-z0-9/._:-]*[A-Za-z0-9]$")

(def ^:private max-literals-per-symbol 64)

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

(defn join-distinctive-literals
  "Filter, deduplicate, deterministically sort, and join literal strings.
  Returns nil when none qualify."
  [values]
  (let [kept (->> values
                  (filter distinctive-literal?)
                  distinct
                  sort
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
