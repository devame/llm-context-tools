(ns llm-context.semantic.document
  "Deterministic, versioned LateOn documents derived from committed graph
  symbols and their exact source ranges."
  (:require [clojure.string :as str]
            [datalevin.core :as d]
            [llm-context.graph.read :as graph-read]
            [llm-context.model.canonical-hash :as canonical-hash]
            [llm-context.model.ids :as ids]
            [llm-context.source :as source]
            [llm-context.source-role :as source-role]
            [llm-context.store :as store])
  (:import [java.nio.charset StandardCharsets]
           [java.nio.file Files LinkOption Path]
           [java.util.concurrent ConcurrentHashMap]))

(def ^:private relationship-labels
  {:edge.kind/calls "Calls"
   :edge.kind/macro-invokes "Calls"
   :edge.kind/imports "Imports"
   :edge.kind/references "References"
   :edge.kind/contains "Contains"
   :edge.kind/extends "Extends"
   :edge.kind/implements "Implements"})

(def ^:private container-kinds
  #{:symbol.kind/namespace :symbol.kind/module})

(defn collapse-module-doc
  "Collapse whitespace and truncate a container docstring to 240 characters."
  [doc]
  (when-let [trimmed (some-> doc str/trim not-empty)]
    (let [collapsed (str/replace trimmed #"\s+" " ")]
      (if (> (count collapsed) 240)
        (str (subs collapsed 0 237) "...")
        collapsed))))

(defn production-caller-qnames
  "Keep distinct production caller qualified names from [qname file-path]
  pairs, sorted and bounded to 8 entries."
  [caller-rows]
  (->> caller-rows
       (keep (fn [[qname path]]
               (when (and (not (str/blank? qname))
                          (not (str/blank? path))
                          (= :production (source-role/classify path)))
                 qname)))
       distinct
       sort
       (take 8)
       vec))

(def current-document-version 5)

(def ^:private thin-dispatcher-max-lines 10)
(def ^:private thin-dispatcher-max-bytes 400)
(def max-callee-summaries 3)
(def ^:private callee-summary-max-chars 60)

(defn- utf8-bytes [value]
  (.getBytes ^String value StandardCharsets/UTF_8))

(defn- utf8-size [value]
  (alength (utf8-bytes value)))

(defn- line-start-offsets [^bytes bytes]
  (persistent!
   (loop [index 0
          starts (transient [0])]
     (if (< index (alength bytes))
       (recur (inc index)
              (if (= 10 (bit-and 0xff (aget bytes index)))
                (conj! starts (inc index))
                starts))
       starts))))

(defn extract-range
  "Extract a canonical source range. Format-3 byte offsets are authoritative;
  line/column conversion remains only for legacy records without byte ranges."
  [source {:source/keys [start-line start-column end-line end-column]
           :as range}]
  (let [^bytes bytes (if (bytes? source) source (utf8-bytes source))
        start-byte (:source/start-byte range)
        end-byte (:source/end-byte range)]
    (if (and (some? start-byte) (some? end-byte))
      (do
        (when-not (and (nat-int? start-byte) (nat-int? end-byte)
                       (<= start-byte end-byte (alength bytes)))
          (throw (ex-info "Semantic source range exceeds file byte length"
                          {:range range :start-byte start-byte
                           :end-byte end-byte :file-bytes (alength bytes)})))
        (String. bytes start-byte (- end-byte start-byte)
                 StandardCharsets/UTF_8))
      (do
        (when-not (every? pos-int?
                          [start-line start-column end-line end-column])
          (throw (ex-info "Semantic source range is incomplete" {:range range})))
        (let [starts (line-start-offsets bytes)
              line-count (count starts)]
          (when-not (and (<= start-line line-count) (<= end-line line-count))
            (throw (ex-info "Semantic source range exceeds file line count"
                            {:range range :line-count line-count})))
          (let [start (+ (nth starts (dec start-line)) (dec start-column))
                end (+ (nth starts (dec end-line)) (dec end-column))]
            (when-not (<= 0 start end (alength bytes))
              (throw (ex-info "Semantic source range exceeds file byte length"
                              {:range range :start-byte start :end-byte end
                               :file-bytes (alength bytes)})))
            (String. bytes start (- end start) StandardCharsets/UTF_8)))))))

(defn- label-value [label value]
  (when (and value (not (str/blank? (str value))))
    (str label ": " value)))

(defn- language-name [language]
  (some-> language name (str/replace #"^language/" "")))

(defn- relationships-by-kind [relationships]
  (->> relationships
       (keep (fn [{:keys [kind target]}]
               (when-let [label (relationship-labels kind)]
                 (when-not (str/blank? target)
                   [label target]))))
       (group-by first)
       (map (fn [[label pairs]]
              (let [targets (->> pairs (map second) distinct sort)]
                (str label ": " (str/join ", " targets)))))
       sort))

(defn- aggregate-lines [aggregates]
  (mapcat
   (fn [{:keys [kind completeness member-count member-kind members]}]
     (let [shown (take 64 members)]
       [(str "Aggregate kind: " (name kind))
        (str "Aggregate completeness: " (name completeness))
        (str "Aggregate member kind: " (name member-kind))
        (str "Aggregate member count: " member-count)
        (str "Aggregate members: "
             (str/join ", "
                       (map (fn [{:keys [key value]}]
                              (if key (str key " => " value) value))
                            shown))
             (when (> member-count (count shown))
               (str ", ... " (- member-count (count shown)) " omitted")))]))
   aggregates))

(defn thin-dispatcher?
  "True for undocumented non-container symbols whose extracted body is at most
  10 lines AND at most 400 UTF-8 bytes, eligible for compact callee docstring
  enrichment."
  [symbol body]
  (and (not (contains? container-kinds (:symbol/kind symbol)))
       (str/blank? (or (:symbol/doc symbol) ""))
       (let [text (or body "")]
         (and (<= (count (str/split-lines text)) thin-dispatcher-max-lines)
              (<= (utf8-size text) thin-dispatcher-max-bytes)))))

(defn format-callee-summary
  "Format one deterministic compact callee summary (`qualified-name: brief`) from
  the target's docstring (minimum 12 chars), returning nil when absent."
  [{:keys [qualified-name doc]}]
  (when-let [qname (some-> qualified-name str/trim not-empty)]
    (when-let [t (some-> doc str/trim not-empty)]
      (let [collapsed (str/replace t #"\s+" " ")
            first-sent (second (re-find #"^(.+?[.!?])(?:\s|$)" collapsed))
            picked (or (when (and first-sent (<= (count first-sent) (count collapsed)))
                         first-sent)
                       collapsed)]
        (when (>= (count picked) 12)
          (let [brief (if (> (count picked) callee-summary-max-chars)
                        (str (subs picked 0 (- callee-summary-max-chars 3)) "...")
                        picked)]
            (str qname ": " brief)))))))

(defn- callee-summary-lines [callee-summaries]
  (let [shown (->> callee-summaries
                   (remove str/blank?)
                   distinct
                   sort
                   (take max-callee-summaries)
                   vec)]
    (when (seq shown)
      [(str "Callee summaries:\n"
            (str/join "\n" (map #(str "  " %) shown)))])))

(defn- compact-tail-header
  "Compact metadata header repeated on tail chunks (`index > 0`), preserving
  symbol identity without duplicating verbose docstrings or call lists."
  [symbol file]
  (->> [(label-value "Language" (language-name (:file/language file)))
        (label-value "Kind" (some-> (:symbol/kind symbol) name
                                    (str/replace #"^symbol.kind/" "")))
        (label-value "Qualified name" (:symbol/qualified-name symbol))
        (label-value "File" (:file/path file))
        (label-value "Signature" (:symbol/signature symbol))]
       (remove nil?)
       (str/join "\n")))

(defn- document-header
  ([symbol file relationships aggregates]
   (document-header symbol file relationships aggregates nil))
  ([symbol file relationships aggregates {:keys [module-doc called-by effects callee-summaries]}]
   (->> (concat
         [(label-value "Language" (language-name (:file/language file)))
          (label-value "Kind" (some-> (:symbol/kind symbol) name
                                      (str/replace #"^symbol.kind/" "")))
          (label-value "Name" (:symbol/name symbol))
          (label-value "Qualified name" (:symbol/qualified-name symbol))
          (label-value "File" (:file/path file))
          (label-value "Signature" (:symbol/signature symbol))
          (label-value "Documentation" (:symbol/doc symbol))
          (label-value "Module documentation"
                       (when-not (contains? container-kinds (:symbol/kind symbol))
                         module-doc))
          (label-value "Literals" (:symbol/literals symbol))]
         (relationships-by-kind relationships)
         [(label-value "Called by"
                       (when (seq called-by) (str/join ", " called-by)))
          (label-value "Effects"
                       (when (seq effects) (str/join ", " effects)))]
         (callee-summary-lines callee-summaries)
         (aggregate-lines aggregates))
        (remove nil?)
        (str/join "\n"))))

(defn- utf8-code-point-bytes ^long [^long code-point]
  (cond
    (<= code-point 0x7f) 1
    (<= code-point 0x7ff) 2
    (<= code-point 0xffff) 3
    :else 4))

(defn- split-long-piece [^String piece limit]
  (let [len (.length piece)]
    (loop [start 0
           result []]
      (if (>= start len)
        result
        (if (<= (* 4 (- len start)) limit)
          (conj result (if (zero? start) piece (.substring piece start len)))
          (let [end (loop [offset start
                           byte-count 0
                           last-good start]
                      (if (< offset len)
                        (let [cp (.codePointAt piece offset)
                              cw (Character/charCount cp)
                              next-bytes (+ byte-count (utf8-code-point-bytes cp))]
                          (if (<= next-bytes limit)
                            (recur (+ offset cw) next-bytes (+ offset cw))
                            last-good))
                        last-good))
                ;; A positive byte limit always accommodates at least one UTF-8
                ;; code point for the configured production limits. Retain a
                ;; defensive fallback so malformed custom settings cannot loop.
                end (if (> end start)
                      end
                      (+ start (Character/charCount (.codePointAt piece start))))]
            (recur end (conj result (.substring piece start end)))))))))

(defn- source-pieces [source limit]
  (->> (re-seq #"[^\n]*\n|[^\n]+$" source)
       (mapcat #(split-long-piece % limit))
       vec))

(defn- bounded-metadata [metadata limit]
  (if (<= (utf8-size metadata) limit)
    metadata
    (let [suffix "\nMetadata: [truncated]"
          suffix-size (utf8-size suffix)]
      (if (< suffix-size limit)
        (str (first (split-long-piece metadata (- limit suffix-size)))
             suffix)
        (first (split-long-piece metadata limit))))))

(defn- chunk-pieces [pieces limit-0 limit-tail overlap]
  (loop [start 0
         chunks []]
    (if (>= start (count pieces))
      chunks
      (let [limit (if (empty? chunks) limit-0 limit-tail)
            end (loop [index start
                       size 0]
                  (if (< index (count pieces))
                    (let [piece-size (utf8-size (nth pieces index))]
                      (if (or (= index start) (<= (+ size piece-size) limit))
                        (recur (inc index) (+ size piece-size))
                        index))
                    index))
            chunk (apply str (subvec pieces start end))
            next-start (if (= end (count pieces))
                         end
                         (max (inc start) (- end overlap)))]
        (recur next-start (conj chunks chunk))))))

(defn- render-chunks [header tail-header source {:keys [max-document-bytes
                                                          chunk-overlap-lines]}]
  (let [separator "\n\nSource:\n"
        source-reserve (min 512 (max 1 (quot max-document-bytes 4)))
        existing-header-limit (- max-document-bytes (utf8-size separator) 65)
        header-limit (if (<= (utf8-size header) existing-header-limit)
                       existing-header-limit
                       (min 2048
                            (- max-document-bytes (utf8-size separator) 64
                               source-reserve)))
        _ (when-not (pos? header-limit)
            (throw (ex-info "Semantic document byte limit is too small"
                            {:max-document-bytes max-document-bytes})))
        header-0 (bounded-metadata header header-limit)
        prefix-0 (str header-0 separator)
        source-limit-0 (- max-document-bytes (utf8-size prefix-0) 64)
        tail-raw (or tail-header "")
        tail-limit (if (<= (utf8-size tail-raw) existing-header-limit)
                     existing-header-limit
                     (min 2048
                          (- max-document-bytes (utf8-size separator) 64
                             source-reserve)))
        tail-header-bounded (bounded-metadata tail-raw tail-limit)
        prefix-tail (str tail-header-bounded separator)
        source-limit-tail (- max-document-bytes (utf8-size prefix-tail) 64)
        piece-limit (max 1 (min source-limit-0 source-limit-tail))]
    (let [pieces (source-pieces source piece-limit)
          bodies (if (seq pieces)
                   (chunk-pieces pieces source-limit-0 source-limit-tail chunk-overlap-lines)
                   [""])
          total (count bodies)]
      (mapv (fn [index body]
              (let [chunk-header (if (zero? index) header-0 tail-header-bounded)
                    annotation (when (> total 1)
                                 (str "Chunk: " (inc index) "/" total "\n"))]
                (str chunk-header "\n"
                     annotation
                     "\nSource:\n"
                     body)))
            (range total)
            bodies))))

(defn document-hash [lateon chunk-texts]
  (ids/content-hash
   (str (:document-version lateon) "\u0000"
        (:model lateon) "\u0000"
        (:model-revision lateon) "\u0000"
        (str/join "\u0000" chunk-texts))))

(defn build
  "Build one versioned semantic document from canonical graph data."
  ([lateon symbol file source relationships]
   (build lateon symbol file source relationships [] {}))
  ([lateon symbol file source relationships aggregates]
   (build lateon symbol file source relationships aggregates {}))
  ([lateon symbol file source relationships aggregates enrichment]
   (when-not (= current-document-version (:document-version lateon))
     (throw
      (ex-info "Configured semantic document version is incompatible with this runtime"
               {:configured-version (:document-version lateon)
                :required-version current-document-version})))
   (let [body (extract-range source symbol)
         effective-enrichment (cond-> (or enrichment {})
                                (not (thin-dispatcher? symbol body))
                                (dissoc :callee-summaries))
         header (document-header symbol file relationships aggregates effective-enrichment)
         tail-header (compact-tail-header symbol file)
         chunks (render-chunks header tail-header body lateon)
         hash (document-hash lateon chunks)
         total (count chunks)]
    {:symbol-id (:symbol/id symbol)
     :file-id (:file/id file)
     :file-path (:file/path file)
     :file-hash (:file/content-hash file)
     :document-hash hash
     :model (:model lateon)
     :model-revision (:model-revision lateon)
     :document-version (:document-version lateon)
     :chunks
     (mapv (fn [index text]
             {:id (format "%s#chunk-%03d" (:symbol/id symbol) index)
              :symbol-id (:symbol/id symbol)
              :file-id (:file/id file)
              :document-hash hash
              :model-revision (:model-revision lateon)
              :document-version (:document-version lateon)
              :chunk-index index
              :chunk-count total
              :text text})
           (range total)
           chunks)})))

(defn indexable-symbol?
  "True only for symbols explicitly marked :symbol/indexable? true."
  [symbol]
  (true? (:symbol/indexable? symbol)))

(defn canonical-documents
  "Deterministically deduplicate exact documents and reject conflicting
  documents that claim the same canonical symbol identity."
  [documents]
  (->> documents
       (sort-by (juxt :symbol-id :file-id :document-hash))
       (reduce
        (fn [by-symbol candidate]
          (let [symbol-id (:symbol-id candidate)
                existing (get by-symbol symbol-id)]
            (cond
              (nil? existing)
              (assoc by-symbol symbol-id candidate)

              (= existing candidate)
              by-symbol

              :else
              (throw
               (ex-info
                "Conflicting semantic documents share a canonical symbol ID"
                {:type :semantic/document-conflict
                 :symbol-id symbol-id
                 :documents [existing candidate]})))))
        (sorted-map))
       vals
       vec))

(def ^:private symbol-doc-pull
  [:symbol/id :symbol/name :symbol/qualified-name :symbol/kind
   :symbol/file :symbol/platform :symbol/indexable?
   :symbol/signature :symbol/arglists :symbol/doc
   :symbol/literals :symbol/body-terms
   :source/start-line :source/start-column
   :source/end-line :source/end-column
   :source/start-byte :source/end-byte])

(def ^:private file-doc-pull
  [:db/id :file/id :file/path :file/language :file/content-hash :file/semantic-hash])

(defn- entity-by [db attribute value]
  (when-let [eid (d/entid db [attribute value])]
    (d/pull db '[*] eid)))

(defn- symbols-for-file [db file-eid]
  (let [eids (d/q '[:find [?symbol ...]
                    :in $ ?file
                    :where
                    [?symbol :symbol/file ?file]
                    [?symbol :symbol/indexable? true]]
                  db file-eid)]
    (->> (if (seq eids) (d/pull-many db symbol-doc-pull eids) [])
         (sort-by (juxt :source/start-line :source/start-column :symbol/id))
         vec)))

(defn indexable-symbol-ids
  "Return the exact desired semantic symbol identity set for this graph."
  [db]
  (set (d/q '[:find [?id ...]
              :where
              [?symbol :symbol/id ?id]
              [?symbol :symbol/indexable? true]]
            db)))

(defn- compute-graph-revision [db]
  (let [semantic-hashes
        (into {}
              (d/q '[:find ?id ?semantic
                     :where
                     [?file :file/id ?id]
                     [?file :file/semantic-hash ?semantic]]
                   db))
        rows
        (map (fn [[id content]]
               [id content (get semantic-hashes id "")])
             (d/q '[:find ?id ?content
                    :where
                    [?file :file/id ?id]
                    [?file :file/content-hash ?content]]
                  db))]
    (canonical-hash/hash-values
     (canonical-hash/order-by first rows))))

(defn graph-revision
  "Return a deterministic revision of graph inputs that affect semantic
  documents. File semantic hashes cover analyzer-derived facts while content
  hashes cover the exact source ranges embedded in documents."
  [db]
  (graph-read/cached-graph-revision db compute-graph-revision))

(defn- relationships-for-symbols [db symbol-ids]
  (if-not (seq symbol-ids)
    {}
    (->> (d/q '[:find ?symbol-id ?kind ?target ?to-qname
                :in $ [?symbol-id ...]
                :where
                [?symbol :symbol/id ?symbol-id]
                [?edge :edge/from ?symbol]
                [?edge :edge/kind ?kind]
                [?edge :edge/target-text ?target]
                [?edge :edge/to ?to]
                [(get-else $ ?to :symbol/qualified-name "") ?to-qname]]
              db (vec symbol-ids))
         (reduce (fn [result [symbol-id kind target to-qname]]
                   (update result symbol-id (fnil conj [])
                           {:kind kind
                            :target (if (seq to-qname) to-qname target)}))
                 {})
         (into {}
               (map (fn [[symbol-id relationships]]
                      [symbol-id
                       (vec (sort-by (juxt :kind :target) relationships))]))))))

(defn- module-doc-for-file [db file-eid]
  (let [rows (d/q '[:find ?sid ?doc
                    :in $ ?file
                    :where
                    [?s :symbol/file ?file]
                    [?s :symbol/kind ?k]
                    [(contains? #{:symbol.kind/namespace :symbol.kind/module} ?k)]
                    [?s :symbol/id ?sid]
                    [(get-else $ ?s :symbol/doc "") ?doc]]
                  db file-eid)]
    (some->> rows
             (sort-by first)
             (keep (comp collapse-module-doc second))
             first)))

(defn- called-by-for-symbols [db symbol-ids]
  (if-not (seq symbol-ids)
    {}
    (->> (d/q '[:find ?to-id ?from-qname ?from-path
                :in $ [?to-id ...]
                :where
                [?to :symbol/id ?to-id]
                [?edge :edge/to ?to]
                [?edge :edge/kind ?k]
                [(contains? #{:edge.kind/calls :edge.kind/macro-invokes} ?k)]
                [?edge :edge/from ?from]
                [?from :symbol/qualified-name ?from-qname]
                [?from :symbol/file ?ff]
                [?ff :file/path ?from-path]]
              db (vec symbol-ids))
         (group-by first)
         (into {}
               (map (fn [[to-id rows]]
                      [to-id
                       (production-caller-qnames
                        (map (fn [[_ q p]] [q p]) rows))]))))))

(defn- callee-summaries-for-symbols
  "Batch-load compact outgoing callee summaries for all symbols in a file in
  constant database cardinality."
  [db symbol-ids]
  (if-not (seq symbol-ids)
    {}
    (->> (d/q '[:find ?symbol-id ?to-qname ?to-doc ?to-sig
                :in $ [?symbol-id ...]
                :where
                [?from :symbol/id ?symbol-id]
                [?edge :edge/from ?from]
                [?edge :edge/kind ?k]
                [(contains? #{:edge.kind/calls :edge.kind/macro-invokes} ?k)]
                [?edge :edge/to ?to]
                [?to :symbol/id ?to-id]
                [(not= ?symbol-id ?to-id)]
                [?to :symbol/qualified-name ?to-qname]
                [(get-else $ ?to :symbol/doc "") ?to-doc]
                [(get-else $ ?to :symbol/signature "") ?to-sig]]
              db (vec symbol-ids))
         (group-by first)
         (into {}
               (map (fn [[sid rows]]
                      [sid (->> rows
                                (keep (fn [[_ qname doc sig]]
                                        (format-callee-summary
                                         {:qualified-name qname
                                          :doc doc
                                          :signature sig})))
                                distinct
                                sort
                                (take max-callee-summaries)
                                vec)]))))))

(defn- effects-for-symbols [db symbol-ids]
  (if-not (seq symbol-ids)
    {}
    (->> (graph-read/effects-for-symbols db symbol-ids)
         (group-by :symbol-id)
         (into {}
               (map (fn [[sid effs]]
                      [sid (->> effs
                                (keep #(some-> (:kind %) name))
                                distinct
                                sort
                                vec)]))))))

(defn- project-file ^Path [project relative]
  (let [root ^Path (:root project)
        path (.normalize (.resolve root relative))]
    (when-not (.startsWith path root)
      (throw (ex-info "Semantic graph file escapes the project root"
                      {:file relative :project (:root-str project)})))
    path))

(defn- decode-validated-bytes [file-id file bytes]
  (if-not bytes
    {:status :source-changed
     :file-id file-id
     :expected-hash (:file/content-hash file)
     :actual-hash nil
     :diagnostics [{:level :warning :kind :semantic-source-missing
                    :file (:file/path file)}]}
    (let [decoded (source/decode-utf8 bytes)
          source-text (:content decoded)
          actual-hash (ids/content-hash source-text)
          source-bytes (if (:malformed? decoded)
                         (.getBytes ^String source-text StandardCharsets/UTF_8)
                         bytes)]
      (if (= actual-hash (:file/content-hash file))
        {:status :ready :file-id file-id :file-hash actual-hash
         :source-text source-text :source-bytes source-bytes :diagnostics []}
        {:status :source-changed
         :file-id file-id
         :expected-hash (:file/content-hash file)
         :actual-hash actual-hash
         :diagnostics [{:level :info :kind :semantic-source-changed
                        :file (:file/path file)}]}))))

(defn- validated-source [project file-id file]
  (if-let [source-reader (:source-reader project)]
    (decode-validated-bytes file-id file (source-reader (:file/path file)))
    (let [path (project-file project (:file/path file))]
      (if-not (Files/isRegularFile path (make-array LinkOption 0))
        (decode-validated-bytes file-id file nil)
        (decode-validated-bytes file-id file (Files/readAllBytes path))))))

(defn- thin-dispatcher-candidate? [symbol]
  (let [sl (:source/start-line symbol)
        el (:source/end-line symbol)
        sb (:source/start-byte symbol)
        eb (:source/end-byte symbol)]
    (and (not (contains? container-kinds (:symbol/kind symbol)))
         (str/blank? (or (:symbol/doc symbol) ""))
         (or (nil? sl) (nil? el)
             (<= (- (long el) (long sl)) thin-dispatcher-max-lines))
         (or (nil? sb) (nil? eb)
             (<= (- (long eb) (long sb)) thin-dispatcher-max-bytes)))))

(defn- build-selected [db lateon file source-state symbols]
  (let [symbol-ids (mapv :symbol/id symbols)
        thin-candidate-ids (into []
                                 (comp (filter thin-dispatcher-candidate?)
                                       (map :symbol/id))
                                 symbols)
        relationships (relationships-for-symbols db symbol-ids)
        aggregates (graph-read/aggregates-for-symbols db symbol-ids)
        module-doc (module-doc-for-file db (:db/id file))
        called-by (called-by-for-symbols db symbol-ids)
        callee-summaries (callee-summaries-for-symbols db thin-candidate-ids)
        effects (effects-for-symbols db symbol-ids)
        source-bytes (:source-bytes source-state)
        results
        (mapv
         (fn [symbol]
           (let [sid (:symbol/id symbol)]
             (try
               {:document
                (build lateon symbol file source-bytes
                       (get relationships sid [])
                       (get aggregates sid [])
                       {:module-doc module-doc
                        :called-by (get called-by sid)
                        :callee-summaries (get callee-summaries sid)
                        :effects (get effects sid)})}
               (catch clojure.lang.ExceptionInfo error
                 {:diagnostic
                  {:level :warning
                   :kind :semantic-range-invalid
                   :file (:file/path file)
                   :symbol-id sid
                   :message (.getMessage error)}}))))
         symbols)]
    (-> source-state
        (dissoc :source-text :source-bytes)
        (assoc :documents (canonical-documents
                           (mapv :document (filter :document results)))
               :diagnostics (mapv :diagnostic
                                  (filter :diagnostic results))))))

(defn build-file
  "Build all indexable symbol documents for a committed file."
  [graph project lateon file-id]
  (let [db (store/database graph)
        file (entity-by db :file/id file-id)]
    (if-not file
      {:status :deleted :file-id file-id :documents [] :diagnostics []}
      (let [source-state (validated-source project file-id file)]
        (if-not (= :ready (:status source-state))
          (assoc source-state :documents [])
          (build-selected db lateon file source-state
                          (symbols-for-file db (:db/id file))))))))

(defn- module-docs-for-files [db file-eids]
  (if-not (seq file-eids)
    {}
    (->> (d/q '[:find ?file ?sid ?doc
                :in $ [?file ...]
                :where
                [?s :symbol/file ?file]
                [?s :symbol/kind ?k]
                [(contains? #{:symbol.kind/namespace :symbol.kind/module} ?k)]
                [?s :symbol/id ?sid]
                [(get-else $ ?s :symbol/doc "") ?doc]]
              db (vec file-eids))
         (group-by first)
         (into {}
               (keep (fn [[feid rows]]
                       (when-let [doc (->> rows
                                           (sort-by second)
                                           (keep (comp collapse-module-doc #(nth % 2)))
                                           first)]
                         [feid doc])))))))

(defn build-batch
  "Build indexable symbol documents across multiple committed `file-ids` in
  one batched DB + optional `:source-batch-reader` pass."
  [graph project lateon file-ids]
  (let [file-ids (vec (distinct file-ids))]
    (if (empty? file-ids)
      {}
      (let [db (store/database graph)
            eids-by-id (into {}
                             (keep (fn [fid]
                                     (when-let [eid (d/entid db [:file/id fid])]
                                       [fid eid])))
                             file-ids)
            file-eids (vec (vals eids-by-id))
            files-by-id (into {}
                              (map (fn [f] [(:file/id f) f]))
                              (if (seq file-eids)
                                (d/pull-many db file-doc-pull file-eids)
                                []))
            present-files (vec (vals files-by-id))
            batch-reader (:source-batch-reader project)
            batch-bytes (when (and batch-reader (seq present-files))
                          (batch-reader (mapv :file/path present-files)))
            sources-by-id
            (into {}
                  (map (fn [file]
                         (let [fid (:file/id file)]
                           (try
                             (let [ss (if batch-bytes
                                        (decode-validated-bytes
                                         fid file (get batch-bytes (:file/path file)))
                                        (validated-source project fid file))]
                               [fid ss])
                             (catch Exception e
                               [fid {:error e}])))))
                  present-files)
            ready-files (filterv #(let [ss (get sources-by-id (:file/id %))]
                                    (and (not (:error ss))
                                         (= :ready (:status ss))))
                                 present-files)
            ready-feids (mapv :db/id ready-files)
            sym-eids (if (seq ready-feids)
                       (d/q '[:find [?symbol ...]
                              :in $ [?file ...]
                              :where
                              [?symbol :symbol/file ?file]
                              [?symbol :symbol/indexable? true]]
                            db ready-feids)
                       [])
            all-syms (if (seq sym-eids)
                       (d/pull-many db symbol-doc-pull sym-eids)
                       [])
            syms-by-feid (reduce (fn [m s]
                                   (let [feid (get-in s [:symbol/file :db/id])]
                                     (update m feid (fnil conj []) s)))
                                 {}
                                 all-syms)
            sym-ids (mapv :symbol/id all-syms)
            thin-ids (into []
                           (comp (filter thin-dispatcher-candidate?)
                                 (map :symbol/id))
                           all-syms)
            relationships (relationships-for-symbols db sym-ids)
            aggregates (graph-read/aggregates-for-symbols db sym-ids)
            module-docs (module-docs-for-files db ready-feids)
            called-by (called-by-for-symbols db sym-ids)
            callee-summaries (callee-summaries-for-symbols db thin-ids)
            effects (effects-for-symbols db sym-ids)]
        (into {}
              (map (fn [fid]
                     (if-let [file (get files-by-id fid)]
                       (let [ss (get sources-by-id fid)]
                         (cond
                           (:error ss)
                           [fid ss]

                           (not= :ready (:status ss))
                           [fid (assoc ss :documents [])]

                           :else
                           (let [feid (:db/id file)
                                 syms (->> (get syms-by-feid feid [])
                                           (sort-by (juxt :source/start-line :source/start-column :symbol/id))
                                           vec)
                                 source-bytes (:source-bytes ss)
                                 module-doc (get module-docs feid)
                                 results
                                 (mapv (fn [symbol]
                                         (let [sid (:symbol/id symbol)]
                                           (try
                                             {:document
                                              (build lateon symbol file source-bytes
                                                     (get relationships sid [])
                                                     (get aggregates sid [])
                                                     {:module-doc module-doc
                                                      :called-by (get called-by sid)
                                                      :callee-summaries (get callee-summaries sid)
                                                      :effects (get effects sid)})}
                                             (catch clojure.lang.ExceptionInfo error
                                               {:diagnostic
                                                {:level :warning
                                                 :kind :semantic-range-invalid
                                                 :file (:file/path file)
                                                 :symbol-id sid
                                                 :message (.getMessage error)}}))))
                                       syms)]
                             [fid (-> ss
                                      (dissoc :source-text :source-bytes)
                                      (assoc :documents (canonical-documents
                                                         (mapv :document (filter :document results)))
                                             :diagnostics (mapv :diagnostic
                                                                (filter :diagnostic results))))])))
                       [fid {:status :deleted :file-id fid :documents [] :diagnostics []}])))
              file-ids)))))

(def ^:private max-handoff-docs 2048)
(def ^:private ^ConcurrentHashMap handoff-docs
  (ConcurrentHashMap.))

(defn- handoff-key [file-id file-hash symbol-id model-revision doc-version]
  [file-id file-hash symbol-id model-revision (long doc-version)])

(defn cache-handoff-documents!
  "Store built semantic documents in a bounded handoff cache so an immediately
  waking worker can skip Datalevin per-symbol queries while still validating
  current on-disk source."
  [file-hash documents]
  (when (and file-hash (seq documents))
    (when (> (.size handoff-docs) max-handoff-docs)
      (.clear handoff-docs))
    (doseq [doc documents
            :let [k (handoff-key (:file-id doc)
                                 file-hash
                                 (:symbol-id doc)
                                 (:model-revision doc)
                                 (:document-version doc))]]
      (.put handoff-docs k doc))))

(defn take-handoff-document
  "Consume one cached handoff document matching file, source hash, symbol, and
  model contract."
  [file-id file-hash symbol-id model-revision doc-version]
  (when file-hash
    (.remove handoff-docs
             (handoff-key file-id file-hash symbol-id model-revision doc-version))))

(defn build-symbols
  "Build selected symbol documents while reading and indexing their file once."
  [graph project lateon file-id symbol-ids]
  (let [db (store/database graph)
        file (entity-by db :file/id file-id)
        wanted (vec (distinct symbol-ids))]
    (if-not file
      {:status :deleted :file-id file-id :documents [] :diagnostics []}
      (let [source-state (validated-source project file-id file)]
        (if-not (= :ready (:status source-state))
          (assoc source-state :documents [])
          (let [file-hash (:file-hash source-state)
                rev (:model-revision lateon)
                ver (:document-version lateon)
                cached (into {}
                             (keep (fn [sid]
                                     (when-let [doc (take-handoff-document
                                                     file-id file-hash sid rev ver)]
                                       [sid doc])))
                             wanted)
                missing-set (into #{} (remove #(contains? cached %)) wanted)]
            (if (empty? missing-set)
              (-> source-state
                  (dissoc :source-text :source-bytes)
                  (assoc :documents (canonical-documents (vals cached))
                         :diagnostics []))
              (let [built (build-selected
                           db lateon file source-state
                           (filterv #(contains? missing-set (:symbol/id %))
                                    (symbols-for-file db (:db/id file))))]
                (update built :documents
                        (fn [docs]
                          (canonical-documents (concat (vals cached) docs))))))))))))
