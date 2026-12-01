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
           [java.nio.file Files LinkOption Path]))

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

(def ^:private thin-dispatcher-max-lines 25)
(def ^:private thin-dispatcher-max-bytes 900)
(def ^:private max-callee-summaries 6)
(def ^:private callee-summary-max-chars 80)

(def ^:private legacy-excluded-symbol-kinds
  #{:symbol.kind/module :symbol.kind/namespace})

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
  (let [bytes (utf8-bytes source)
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
  "True for non-container symbols whose extracted body is at most 25 lines or
  at most 900 UTF-8 bytes, eligible for compact callee docstring enrichment."
  [symbol body]
  (and (not (contains? container-kinds (:symbol/kind symbol)))
       (let [text (or body "")]
         (or (<= (count (str/split-lines text)) thin-dispatcher-max-lines)
             (<= (utf8-size text) thin-dispatcher-max-bytes)))))

(defn format-callee-summary
  "Format one deterministic compact callee summary (`qualified-name: brief`) from
  the target's docstring or signature, or nil when neither adds detail."
  [{:keys [qualified-name doc signature]}]
  (when-let [qname (some-> qualified-name str/trim not-empty)]
    (let [clean (fn [s max-len]
                  (when-let [t (some-> s str/trim not-empty)]
                    (let [collapsed (str/replace t #"\s+" " ")
                          first-sent (second (re-find #"^(.+?[.!?])(?:\s|$)" collapsed))
                          picked (or (when (and first-sent (<= (count first-sent) (count collapsed)))
                                       first-sent)
                                     collapsed)]
                      (if (> (count picked) max-len)
                        (str (subs picked 0 (- max-len 3)) "...")
                        picked))))
          brief (or (clean doc callee-summary-max-chars)
                    (clean signature callee-summary-max-chars))]
      (when brief
        (str qname ": " brief)))))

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

(defn- split-long-piece [piece limit]
  (loop [remaining piece
         result []]
    (if (<= (utf8-size remaining) limit)
      (cond-> result (seq remaining) (conj remaining))
      (let [end
            (loop [offset 0
                   last-good 0]
              (if (< offset (count remaining))
                (let [code-point (.codePointAt ^String remaining offset)
                      next-offset (+ offset (Character/charCount code-point))
                      candidate (subs remaining 0 next-offset)]
                  (if (<= (utf8-size candidate) limit)
                    (recur next-offset next-offset)
                    last-good))
                last-good))
            ;; A positive byte limit always accommodates at least one UTF-8
            ;; code point for the configured production limits. Retain a
            ;; defensive fallback so malformed custom settings cannot loop.
            end (if (pos? end) end (Character/charCount
                                    (.codePointAt ^String remaining 0)))]
        (recur (subs remaining end)
               (conj result (subs remaining 0 end)))))))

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

(defn- graph-format [db]
  (d/q '[:find ?format .
         :where
         [_ :llm-context/graph-format ?format]]
       db))

(defn indexable-symbol?
  "True only for symbols admitted by the canonical indexability contract.

  Graph formats 3+ make :symbol/indexable? authoritative. The kind fallback is
  retained only for legacy graphs and focused fixtures without graph metadata."
  [format symbol]
  (if (contains? symbol :symbol/indexable?)
    (true? (:symbol/indexable? symbol))
    (and (or (nil? format) (< (long format) 3))
         (not (contains? legacy-excluded-symbol-kinds
                         (:symbol/kind symbol))))))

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

(defn- entity-by [db attribute value]
  (when-let [eid (d/q '[:find ?entity .
                        :in $ ?attribute ?value
                        :where [?entity ?attribute ?value]]
                      db attribute value)]
    (d/pull db '[*] eid)))

(defn- symbols-for-file [db file-eid]
  (let [format (graph-format db)
        eids (if (and format (>= (long format) 3))
               (d/q '[:find [?symbol ...]
                      :in $ ?file
                      :where
                      [?symbol :symbol/file ?file]
                      [?symbol :symbol/indexable? true]]
                    db file-eid)
               (d/q '[:find [?symbol ...]
                      :in $ ?file
                      :where [?symbol :symbol/file ?file]]
                    db file-eid))]
    (->> eids
         (d/pull-many db '[*])
         (filter #(indexable-symbol? format %))
         (sort-by (juxt :source/start-line :source/start-column :symbol/id))
         vec)))

(defn indexable-symbol-ids
  "Return the exact desired semantic symbol identity set for this graph."
  [db]
  (let [format (graph-format db)]
    (if (and format (>= (long format) 3))
      (set (d/q '[:find [?id ...]
                  :where
                  [?symbol :symbol/id ?id]
                  [?symbol :symbol/indexable? true]]
                db))
      (let [eids (d/q '[:find [?symbol ...]
                        :where [?symbol :symbol/id _]]
                      db)]
        (->> (if (seq eids) (d/pull-many db '[*] eids) [])
             (filter #(indexable-symbol? format %))
             (map :symbol/id)
             set)))))

(defn graph-revision
  "Return a deterministic revision of graph inputs that affect semantic
  documents. File semantic hashes cover analyzer-derived facts while content
  hashes cover the exact source ranges embedded in documents."
  [db]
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
                    [?s :symbol/doc ?doc]]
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
    (let [source-text (:content (source/decode-utf8 bytes))
          actual-hash (ids/content-hash source-text)]
      (if (= actual-hash (:file/content-hash file))
        {:status :ready :file-id file-id :file-hash actual-hash
         :source-text source-text :diagnostics []}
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

(defn- build-selected [db lateon file source-state symbols]
  (let [symbol-ids (mapv :symbol/id symbols)
        relationships (relationships-for-symbols db symbol-ids)
        aggregates (graph-read/aggregates-for-symbols db symbol-ids)
        module-doc (module-doc-for-file db (:db/id file))
        called-by (called-by-for-symbols db symbol-ids)
        callee-summaries (callee-summaries-for-symbols db symbol-ids)
        effects (effects-for-symbols db symbol-ids)
        results
        (mapv
         (fn [symbol]
           (let [sid (:symbol/id symbol)]
             (try
               {:document
                (build lateon symbol file (:source-text source-state)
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
        (dissoc :source-text)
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

(defn build-symbols
  "Build selected symbol documents while reading and indexing their file once."
  [graph project lateon file-id symbol-ids]
  (let [db (store/database graph)
        file (entity-by db :file/id file-id)
        wanted (set symbol-ids)]
    (if-not file
      {:status :deleted :file-id file-id :documents [] :diagnostics []}
      (let [source-state (validated-source project file-id file)]
        (if-not (= :ready (:status source-state))
          (assoc source-state :documents [])
          (build-selected
           db lateon file source-state
           (filterv #(contains? wanted (:symbol/id %))
                    (symbols-for-file db (:db/id file)))))))))

(defn build-symbol
  "Build one exact symbol document without materializing its sibling symbols."
  [graph project lateon file-id symbol-id]
  (let [db (store/database graph)
        file (entity-by db :file/id file-id)
        symbol (entity-by db :symbol/id symbol-id)
        symbol-file (some-> symbol :symbol/file)
        symbol-file-eid (if (map? symbol-file)
                          (:db/id symbol-file)
                          symbol-file)]
    (cond
      (nil? file)
      {:status :deleted :file-id file-id :documents [] :diagnostics []}

      (or (nil? symbol) (not= (:db/id file) symbol-file-eid))
      {:status :symbol-missing :file-id file-id :symbol-id symbol-id
       :documents [] :diagnostics []}

      (not (indexable-symbol? (graph-format db) symbol))
      {:status :not-indexable :file-id file-id :symbol-id symbol-id
       :documents [] :diagnostics []}

      :else
      (let [source-state (validated-source project file-id file)]
        (if-not (= :ready (:status source-state))
          (assoc source-state :documents [])
          (build-selected db lateon file source-state [symbol]))))))
