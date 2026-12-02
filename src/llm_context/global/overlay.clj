(ns llm-context.global.overlay
  "Per-workspace structural and lexical delta overlay builder, fingerprint cache,
  and in-memory graph index."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [datalevin.core :as d]
            [llm-context.analysis.canonical :as canonical]
            [llm-context.analysis.clj-kondo :as clj-kondo]
            [llm-context.analysis.project-analyzer :as project-analyzer]
            [llm-context.global.paths :as paths]
            [llm-context.global.repo :as repo]
            [llm-context.lexical :as lexical]
            [llm-context.model.ids :as ids]
            [llm-context.model.schema :as schema]
            [llm-context.parser.provider :as parser]
            [llm-context.source :as source]
            [llm-context.store :as store])
  (:import [java.nio.file Files LinkOption Path]
           [java.util ArrayList TreeMap]))

(def overlay-version 3)

(defn- read-workspace-input [^Path root relative-path]
  (let [full (.normalize (.resolve root ^String relative-path))
        language (parser/language-for-path relative-path)
        size (Files/size full)
        bytes (Files/readAllBytes full)
        {:keys [content]} (source/decode-utf8 bytes)]
    {:path full
     :relative-path relative-path
     :language language
     :content content
     :size size
     :modified-at (.toMillis (Files/getLastModifiedTime full (make-array LinkOption 0)))}))

(defn- surviving-base-symbols [base-db tombstone-file-ids]
  (let [rows (d/q '[:find ?id ?name ?qualified ?kind ?file-id ?platform ?proto ?priv
                    :where
                    [?s :symbol/id ?id]
                    [?s :symbol/name ?name]
                    [?s :symbol/qualified-name ?qualified]
                    [?s :symbol/kind ?kind]
                    [?s :symbol/file ?f]
                    [?f :file/id ?file-id]
                    [?s :symbol/platform ?platform]
                    [(get-else $ ?s :symbol/protocol-name "") ?proto]
                    [(get-else $ ?s :symbol/private? false) ?priv]]
                  base-db)]
    (->> rows
         (remove (fn [[_ _ _ _ file-id]] (contains? tombstone-file-ids file-id)))
         (mapv (fn [[id name qualified kind file-id platform proto priv]]
                 (cond-> {:entity/type :entity.type/symbol
                          :symbol/id id
                          :symbol/name name
                          :symbol/qualified-name qualified
                          :symbol/kind kind
                          :symbol/file file-id
                          :symbol/platform platform}
                   (seq proto) (assoc :symbol/protocol-name proto)
                   (true? priv) (assoc :symbol/private? true)))))))

(defn- janet-external-context
  "Build `{:external-modules :external-exports}` from surviving Janet symbols in
  the base database so overlay analysis avoids reading/re-parsing unchanged files."
  [surviving-syms]
  (let [janet-syms (filterv #(= :janet (:symbol/platform %)) surviving-syms)
        modules (into {}
                      (keep (fn [s]
                              (when (= :symbol.kind/module (:symbol/kind s))
                                [(:symbol/qualified-name s) s])))
                      janet-syms)
        mod-by-file (into {} (map (fn [[mname sym]] [(:symbol/file sym) mname])) modules)
        exports (reduce (fn [acc s]
                          (if (or (= :symbol.kind/module (:symbol/kind s))
                                  (:symbol/private? s))
                            acc
                            (let [qn (:symbol/qualified-name s)
                                  mname (or (get mod-by-file (:symbol/file s))
                                            (let [idx (.lastIndexOf ^String qn "/")]
                                              (when (pos? idx) (subs qn 0 idx))))]
                              (if mname
                                (assoc-in acc [mname (:symbol/name s)] s)
                                acc))))
                        {}
                        janet-syms)]
    {:external-modules modules :external-exports exports}))

(defn- cross-boundary-inbound-edges
  "Synthesize exact edges from surviving base references whose qualified target
  resolves uniquely to a newly added symbol in the overlay."
  [base-db tombstone-symbol-ids overlay-symbols]
  (let [new-by-qname (group-by (juxt :symbol/platform :symbol/qualified-name) overlay-symbols)
        new-keys (set (keys new-by-qname))]
    (if (empty? new-keys)
      {:edges [] :suppressed-ref-ids #{}}
      (let [qnames (vec (distinct (map second new-keys)))
            base-targets (->> (d/q '[:find ?id ?platform ?qt
                                     :in $ [?qt ...]
                                     :where
                                     [?s :symbol/qualified-name ?qt]
                                     [?s :symbol/id ?id]
                                     [?s :symbol/platform ?platform]]
                                   base-db qnames)
                              (keep (fn [[id platform qt]]
                                      (when-not (contains? tombstone-symbol-ids id)
                                        {:symbol/id id
                                         :symbol/platform platform
                                         :symbol/qualified-name qt}))))
            all-by-qname (group-by (juxt :symbol/platform :symbol/qualified-name)
                                   (concat base-targets overlay-symbols))
            ref-rows
            (d/q '[:find ?ref-id ?sym-id ?sym-file ?platform ?kind ?qt ?evidence ?line ?col
                   :in $ [?qt ...]
                   :where
                   [?r :reference/classification ?cls]
                   [(contains? #{:external :unresolved} ?cls)]
                   [?r :reference/qualified-target ?qt]
                   [?r :reference/id ?ref-id]
                   [?r :reference/kind ?kind]
                   [?r :reference/evidence ?evidence]
                   [?r :reference/symbol ?s]
                   [?s :symbol/id ?sym-id]
                   [?s :symbol/platform ?platform]
                   [?s :symbol/file ?f]
                   [?f :file/id ?sym-file]
                   [(get-else $ ?r :source/start-line 1) ?line]
                   [(get-else $ ?r :source/start-column 1) ?col]]
                 base-db qnames)]
        (reduce
         (fn [acc [ref-id sym-id _ platform kind qt evidence line col]]
           (if (contains? tombstone-symbol-ids sym-id)
             acc
             (let [candidates (get all-by-qname [platform qt])]
               (if (= 1 (count candidates))
                 (let [target (first candidates)
                       edge (canonical/normalize-entity
                             {:entity/type :entity.type/edge
                              :edge/id (ids/edge-id {:kind kind
                                                     :from-id sym-id
                                                     :to-id (:symbol/id target)
                                                     :target-text qt
                                                     :start-line line
                                                     :start-column col})
                              :edge/kind kind
                              :edge/from sym-id
                              :edge/to (:symbol/id target)
                              :edge/target-text qt
                              :edge/resolution :resolution/exact
                              :edge/confidence 1.0
                              :edge/evidence evidence
                              :source/start-line line
                              :source/start-column col})]
                   (-> acc
                       (update :edges conj edge)
                       (update :suppressed-ref-ids conj ref-id)))
                 acc))))
         {:edges [] :suppressed-ref-ids #{}}
         ref-rows)))))

(defn- tombstoned-symbol-rows [base-db tombstone-file-ids]
  (let [file-eids (if (seq tombstone-file-ids)
                    (d/q '[:find [?f ...]
                           :in $ [?fid ...]
                           :where [?f :file/id ?fid]]
                         base-db (vec tombstone-file-ids))
                    [])
        sym-rows (if (seq file-eids)
                   (d/q '[:find ?s ?sid ?kind
                          :in $ [?f ...]
                          :where
                          [?s :symbol/file ?f]
                          [?s :symbol/id ?sid]
                          [?s :symbol/kind ?kind]]
                        base-db file-eids)
                   [])]
    {:file-eids file-eids :sym-rows sym-rows}))

(defn- tombstoned-base-info
  "Compute exact tombstoned symbol IDs, edge EIDs, and entity counts from base-db."
  ([base-db tombstone-file-ids overlay-symbol-ids suppressed-ref-ids]
   (tombstoned-base-info base-db tombstone-file-ids overlay-symbol-ids suppressed-ref-ids nil))
  ([base-db tombstone-file-ids overlay-symbol-ids suppressed-ref-ids precomputed]
   (let [sym-rows (or precomputed
                      (tombstoned-symbol-rows base-db tombstone-file-ids))
         file-eids (:file-eids sym-rows)
         sym-rows (:sym-rows sym-rows)
        file-langs (frequencies
                    (map second
                         (when (seq file-eids)
                           (d/q '[:find ?f ?lang
                                  :in $ [?f ...]
                                  :where [?f :file/language ?lang]]
                                base-db file-eids))))
        tombstone-sym-eids (mapv first sym-rows)
        tombstone-sym-ids (set (map second sym-rows))
        removed-symbol-ids (set/difference tombstone-sym-ids overlay-symbol-ids)
        removed-sym-eids (if (seq removed-symbol-ids)
                           (into []
                                 (keep (fn [[s sid _]]
                                         (when (contains? removed-symbol-ids sid)
                                           s)))
                                 sym-rows)
                           [])
        sym-kinds (frequencies (map #(nth % 2) sym-rows))
        edges-from (if (seq tombstone-sym-eids)
                     (d/q '[:find ?e ?res
                            :in $ [?s ...]
                            :where
                            [?e :edge/from ?s]
                            [?e :edge/resolution ?res]]
                          base-db tombstone-sym-eids)
                     [])
        edges-to (if (seq removed-sym-eids)
                   (d/q '[:find ?e ?res
                          :in $ [?s ...]
                          :where
                          [?e :edge/to ?s]
                          [?e :edge/resolution ?res]]
                        base-db removed-sym-eids)
                   [])
        tombstoned-edges (into {} (concat edges-from edges-to))
        edge-resolutions (frequencies (vals tombstoned-edges))
        refs-owned (if (seq tombstone-sym-eids)
                     (d/q '[:find ?r ?cls
                            :in $ [?s ...]
                            :where
                            [?r :reference/symbol ?s]
                            [?r :reference/classification ?cls]]
                          base-db tombstone-sym-eids)
                     [])
        refs-suppressed (if (seq suppressed-ref-ids)
                          (d/q '[:find ?r ?cls
                                 :in $ [?rid ...]
                                 :where
                                 [?r :reference/id ?rid]
                                 [?r :reference/classification ?cls]]
                               base-db (vec suppressed-ref-ids))
                          [])
        tombstoned-refs (into {} (concat refs-owned refs-suppressed))
        ref-classes (frequencies (vals tombstoned-refs))
        eff-count (if (seq tombstone-sym-eids)
                    (or (d/q '[:find (count ?eff) .
                               :in $ [?s ...]
                               :where [?eff :effect/symbol ?s]]
                             base-db tombstone-sym-eids)
                        0)
                    0)
        agg-eids (if (seq file-eids)
                   (d/q '[:find [?a ...]
                          :in $ [?f ...]
                          :where [?a :aggregate/file ?f]]
                        base-db file-eids)
                   [])
        mem-count (if (seq agg-eids)
                    (or (d/q '[:find (count ?m) .
                               :in $ [?a ...]
                               :where [?m :membership/aggregate ?a]]
                             base-db agg-eids)
                        0)
                    0)]
    {:tombstone-symbol-ids tombstone-sym-ids
     :removed-symbol-ids removed-symbol-ids
     :tombstoned-edge-eids (set (keys tombstoned-edges))
     :counts {:entity-counts
              {:entity.type/file (count file-eids)
               :entity.type/symbol (count sym-rows)
               :entity.type/edge (count tombstoned-edges)
               :entity.type/reference (count tombstoned-refs)
               :entity.type/effect eff-count
               :entity.type/aggregate (count agg-eids)
               :entity.type/membership mem-count}
              :languages file-langs
              :symbol-kinds sym-kinds
              :edge-resolution edge-resolutions
              :reference-classification ref-classes}})))

(defn- symbol->record [entity files-by-id]
  (let [file (get files-by-id (:symbol/file entity))]
    (cond-> {:id (:symbol/id entity)
             :name (:symbol/name entity)
             :qualified-name (:symbol/qualified-name entity)
             :kind (:symbol/kind entity)
             :platform (:symbol/platform entity)
             :analyzer (:symbol/analyzer entity)
             :scope (:symbol/scope entity)
             :role (:symbol/role entity)
             :file (:file/path file)
             :file-id (:file/id file)
             :line (:source/start-line entity)}
      (:symbol/signature entity) (assoc :signature (:symbol/signature entity))
      (:symbol/doc entity) (assoc :doc (:symbol/doc entity))
      (:symbol/literals entity) (assoc :literals (:symbol/literals entity))
      (:symbol/body-terms entity) (assoc :body-terms (:symbol/body-terms entity))
      (true? (:symbol/private? entity)) (assoc :private? true))))

(defn- topic->record [entity]
  {:id (:topic/id entity)
   :kind (:topic/kind entity)
   :key (:topic/key entity)
   :platform (:topic/platform entity)})

(defn- index-overlay
  "Build fast in-memory lookup maps for a persisted overlay snapshot."
  [base-db {:keys [files entities tombstone-paths tombstone-file-ids
                   removed-symbol-ids suppressed-reference-ids
                   tombstoned-base-counts] :as data}
   workspace-root]
  (let [files-by-id (into {} (map (juxt :file/id identity)) (vals files))
        by-type (group-by :entity/type entities)
        raw-symbols (vec (get by-type :entity.type/symbol))
        raw-edges (vec (get by-type :entity.type/edge))
        raw-refs (vec (get by-type :entity.type/reference))
        raw-topics (vec (get by-type :entity.type/topic))
        raw-effects (vec (get by-type :entity.type/effect))
        raw-aggregates (vec (get by-type :entity.type/aggregate))
        raw-memberships (vec (get by-type :entity.type/membership))
        sym-records (mapv #(symbol->record % files-by-id) raw-symbols)
        symbols-by-id (into {} (map (juxt :id identity)) sym-records)
        raw-symbols-by-id (into {} (map (juxt :symbol/id identity)) raw-symbols)
        topic-records (mapv topic->record raw-topics)
        topics-by-id (into {} (map (juxt :id identity)) topic-records)
        members-by-agg (->> raw-memberships
                            (group-by :membership/aggregate)
                            (into {}
                                  (map (fn [[agg-id ms]]
                                         [agg-id (->> ms
                                                      (map (fn [m]
                                                             {:ordinal (:membership/ordinal m)
                                                              :key (:membership/key m)
                                                              :value (:membership/value m)
                                                              :value-kind (:membership/value-kind m)
                                                              :evidence (:membership/evidence m)}))
                                                      (sort-by (juxt :ordinal :value))
                                                      vec)]))))
        aggregates-by-owner
        (->> raw-aggregates
             (map (fn [a]
                    (let [f (get files-by-id (:aggregate/file a))]
                      [(:aggregate/owner a)
                       {:id (:aggregate/id a)
                        :name (:aggregate/name a)
                        :kind (:aggregate/kind a)
                        :completeness (:aggregate/completeness a)
                        :member-count (:aggregate/member-count a)
                        :member-kind (:aggregate/member-kind a)
                        :file (:file/path f)
                        :line (or (:source/start-line a) 1)
                        :members (get members-by-agg (:aggregate/id a) [])}])))
             (group-by first)
             (into {} (map (fn [[k vs]] [k (->> vs (map second) (sort-by :id) vec)]))))
        new-topic-count (if (seq raw-topics)
                          (count (remove #(d/entid base-db [:topic/id (:topic/id %)]) raw-topics))
                          0)
        overlay-counts {:entity-counts
                        {:entity.type/file (count files)
                         :entity.type/symbol (count raw-symbols)
                         :entity.type/edge (count raw-edges)
                         :entity.type/reference (count raw-refs)
                         :entity.type/topic new-topic-count
                         :entity.type/effect (count raw-effects)
                         :entity.type/aggregate (count raw-aggregates)
                         :entity.type/membership (count raw-memberships)}
                        :languages (frequencies (map :file/language (vals files)))
                        :symbol-kinds (frequencies (map :symbol/kind raw-symbols))
                        :edge-resolution (frequencies (map :edge/resolution raw-edges))
                        :reference-classification (frequencies (map :reference/classification raw-refs))}
        lex-entries
        (delay
          (into []
                (keep (fn [sym]
                        (when-let [rec (get symbols-by-id (:symbol/id sym))]
                          (let [search-text (:symbol/search-text sym)]
                            {:rec rec
                             :search-text search-text
                             :norm-name (lexical/normalize-identifier (:name rec))
                             :norm-qname (lexical/normalize-identifier (:qualified-name rec))
                             :norm-search-text (lexical/normalize-identifier search-text)
                             :search-stems (into #{} (map lexical/stem) (lexical/words search-text))
                             :field-tokens (lexical/symbol-field-tokens rec)}))))
                raw-symbols))]
    (assoc data
           :workspace-root (str (paths/canonical-path workspace-root))
           :files-by-path files
           :files-by-id files-by-id
           :raw-symbols raw-symbols
           :raw-symbols-by-id raw-symbols-by-id
           :symbols-by-id symbols-by-id
           :symbols-by-name (group-by :name sym-records)
           :symbols-by-qname (group-by :qualified-name sym-records)
           :edges raw-edges
           :edges-by-from (group-by :edge/from raw-edges)
           :edges-by-to (group-by :edge/to raw-edges)
           :references raw-refs
           :references-by-symbol (group-by :reference/symbol raw-refs)
           :topics raw-topics
           :topics-by-id topics-by-id
           :topics-by-key (group-by :key topic-records)
           :effects raw-effects
           :effects-by-symbol (group-by :effect/symbol raw-effects)
           :raw-aggregates raw-aggregates
           :raw-memberships raw-memberships
           :aggregates-by-owner aggregates-by-owner
           :overlay-counts overlay-counts
           :lexical-entries lex-entries
           :lexical-stem-index
           (delay
             (let [entries (force lex-entries)
                   tm (TreeMap.)]
               (dotimes [idx (count entries)]
                 (doseq [st (:search-stems (nth entries idx))]
                   (let [^ArrayList bucket (or (.get tm st)
                                               (let [a (ArrayList. 4)]
                                                 (.put tm st a)
                                                 a))]
                     (.add bucket idx))))
               tm))
           :lexical-entries-by-id
           (delay
             (into {}
                   (map (fn [e] [(:id (:rec e)) (:field-tokens e)]))
                   (force lex-entries)))
           :overlay-lexical-stats
           (delay (lexical/build-corpus-stats sym-records))
           :tombstoned-lexical-stats
           (delay
             (if (and base-db (seq tombstone-file-ids))
               (lexical/build-corpus-stats
                (mapv (fn [[id name qname path sig doc lits body]]
                        (cond-> {:id id :name name :qualified-name qname :file path}
                          (seq sig) (assoc :signature sig)
                          (seq doc) (assoc :doc doc)
                          (seq lits) (assoc :literals lits)
                          (seq body) (assoc :body-terms body)))
                      (d/q '[:find ?id ?name ?qname ?path ?sig ?doc ?lits ?body
                             :in $ [?fid ...]
                             :where
                             [?f :file/id ?fid]
                             [?s :symbol/file ?f]
                             [?s :symbol/id ?id]
                             [?s :symbol/name ?name]
                             [?s :symbol/qualified-name ?qname]
                             [?f :file/path ?path]
                             [(get-else $ ?s :symbol/signature "") ?sig]
                             [(get-else $ ?s :symbol/doc "") ?doc]
                             [(get-else $ ?s :symbol/literals "") ?lits]
                             [(get-else $ ?s :symbol/body-terms "") ?body]]
                           base-db (vec tombstone-file-ids))))
               (lexical/build-corpus-stats [])))
           :merged-corpus-stats-cache (atom nil)
           :embeddings-cache (atom nil)
           :semantic-delta-cache (atom nil)
           :semantic-warmed-key (atom nil)
           :encode-lock (Object.))))

(defn- build-overlay-data [registry repo-entry base-handle workspace-root settings delta]
  (let [data-dir (:data-dir registry)
        repo-id (:repo-id repo-entry)
        base-db (store/database (:graph base-handle))
        ws-root (paths/canonical-path workspace-root)
        tombstone-paths (:tombstone-paths delta)
        tombstone-file-ids (set (map ids/file-id tombstone-paths))
        parse-paths (:parse-paths delta)]
    (if (empty? parse-paths)
      (let [tombstone-info (tombstoned-base-info base-db tombstone-file-ids #{} #{})]
        {:version overlay-version
         :base-sha (:base-sha delta)
         :head-sha (:head-sha delta)
         :fingerprint (:fingerprint delta)
         :tombstone-paths tombstone-paths
         :tombstone-file-ids tombstone-file-ids
         :tombstone-symbol-ids (:tombstone-symbol-ids tombstone-info)
         :removed-symbol-ids (:removed-symbol-ids tombstone-info)
         :suppressed-reference-ids #{}
         :tombstoned-base-counts (:counts tombstone-info)
         :files {}
         :entities []
         :diagnostics []})
      (let [changed-inputs (mapv #(read-workspace-input ws-root %) parse-paths)
            has-janet? (some #(= :language/janet (:language %)) changed-inputs)
            has-clojure? (some #(contains? clj-kondo/clojure-languages (:language %)) changed-inputs)
            surviving-syms (when (or has-clojure? has-janet?)
                             (surviving-base-symbols base-db tombstone-file-ids))
            clojure-external-syms (if (and has-clojure? surviving-syms)
                                    (filterv #(contains? #{:clj :cljs} (:symbol/platform %))
                                             surviving-syms)
                                    [])
            {:keys [external-modules external-exports]}
            (if (and has-janet? surviving-syms)
              (janet-external-context surviving-syms)
              {})
            overlay-proj {:root ws-root
                          :root-str (str ws-root)
                          :state-dir (paths/overlay-state-dir data-dir repo-id ws-root)}
            _ (paths/ensure-dir-0700! (:state-dir overlay-proj))
            snapshot (project-analyzer/analyze
                      overlay-proj changed-inputs nil
                      {:external-symbols clojure-external-syms
                       :external-modules external-modules
                       :external-exports external-exports
                       :defer-finalization? true})
            parse-set (set parse-paths)
            outputs (filterv #(contains? parse-set (get-in % [:file :file/path]))
                             (:outputs snapshot))
            files-map (into {}
                            (map (fn [{:keys [file]}]
                                   [(:file/path file)
                                    (canonical/normalize-entity file)]))
                            outputs)
            raw-entities (mapcat (fn [{:keys [preserve? entities]}]
                                   (when-not preserve? entities))
                                 outputs)
            canonical-entities (->> (canonical/canonicalize-entities raw-entities)
                                    (mapv schema/with-derived-attributes))
            overlay-syms (filterv #(= :entity.type/symbol (:entity/type %))
                                  canonical-entities)
            overlay-sym-ids (set (map :symbol/id overlay-syms))
            tombstoned-rows (tombstoned-symbol-rows base-db tombstone-file-ids)
            pre-tombstone-syms (into #{} (map second) (:sym-rows tombstoned-rows))
            {:keys [edges suppressed-ref-ids]}
            (cross-boundary-inbound-edges base-db pre-tombstone-syms overlay-syms)
            all-entities (into canonical-entities edges)
            tombstone-info (tombstoned-base-info base-db tombstone-file-ids
                                                 overlay-sym-ids suppressed-ref-ids
                                                 tombstoned-rows)]
        {:version overlay-version
         :base-sha (:base-sha delta)
         :head-sha (:head-sha delta)
         :fingerprint (:fingerprint delta)
         :tombstone-paths tombstone-paths
         :tombstone-file-ids tombstone-file-ids
         :tombstone-symbol-ids (:tombstone-symbol-ids tombstone-info)
         :removed-symbol-ids (:removed-symbol-ids tombstone-info)
         :suppressed-reference-ids suppressed-ref-ids
         :tombstoned-base-counts (:counts tombstone-info)
         :files files-map
         :entities all-entities
         :diagnostics (vec (concat (:diagnostics snapshot)
                                   (mapcat :diagnostics outputs)))}))))

(defn- get-or-create-overlay-slot! [repo-entry workspace-root]
  (let [key (str (paths/canonical-path workspace-root))
        overlays (:overlays repo-entry)]
    (or (get @overlays key)
        (locking overlays
          (or (get @overlays key)
              (let [slot {:lock (Object.) :state (atom nil)}]
                (swap! overlays assoc key slot)
                slot))))))

(defn- clear-overlay-slot! [registry repo-entry workspace-root]
  (let [data-dir (:data-dir registry)
        repo-id (:repo-id repo-entry)
        slot (get-or-create-overlay-slot! repo-entry workspace-root)]
    (locking (:lock slot)
      (reset! (:state slot) nil)
      (Files/deleteIfExists (paths/overlay-meta-path data-dir repo-id workspace-root))
      (Files/deleteIfExists (paths/overlay-data-path data-dir repo-id workspace-root))
      (Files/deleteIfExists (paths/overlay-embeddings-path data-dir repo-id workspace-root)))
    nil))

(defn ensure-overlay!
  "Return the indexed delta overlay for workspace-root, or nil when clean."
  ([registry repo-entry base-handle workspace-root settings delta]
   (ensure-overlay! registry repo-entry base-handle workspace-root settings delta {}))
  ([registry repo-entry base-handle workspace-root settings delta {:keys [force-refresh?]}]
   (if (zero? (:changed-count delta 0))
     (let [data-dir (:data-dir registry)
           repo-id (:repo-id repo-entry)
           ws-root (paths/canonical-path workspace-root)
           slot (get @(:overlays repo-entry) (str ws-root))]
       (when (or (some-> slot :state deref)
                 (Files/exists (paths/overlay-meta-path data-dir repo-id ws-root)
                               (make-array LinkOption 0))
                 (Files/exists (paths/overlay-data-path data-dir repo-id ws-root)
                               (make-array LinkOption 0)))
         (clear-overlay-slot! registry repo-entry ws-root))
       nil)
     (let [data-dir (:data-dir registry)
           repo-id (:repo-id repo-entry)
           ws-root (paths/canonical-path workspace-root)
           slot (get-or-create-overlay-slot! repo-entry ws-root)
           base-db (store/database (:graph base-handle))
           base-sha (:base-sha delta)
           fp (:fingerprint delta)
           now (System/currentTimeMillis)]
       (locking (:lock slot)
         (let [cached @(:state slot)]
           (if (and (not force-refresh?)
                    cached
                    (= base-sha (:base-sha cached))
                    (= fp (:fingerprint cached)))
             (do
               (swap! (:state slot) assoc :last-used now)
               (:overlay cached))
             (let [meta-path (paths/overlay-meta-path data-dir repo-id ws-root)
                   data-path (paths/overlay-data-path data-dir repo-id ws-root)
                   disk-meta (when-not force-refresh? (repo/read-edn-safe meta-path))
                   disk-data (when (and disk-meta
                                        (= overlay-version (:version disk-meta))
                                        (= base-sha (:base-sha disk-meta))
                                        (= fp (:fingerprint disk-meta)))
                               (repo/read-edn-safe data-path))]
               (if (and disk-data (= overlay-version (:version disk-data)))
                 (let [indexed (assoc (index-overlay base-db disk-data ws-root)
                                      :embeddings-path (str (paths/overlay-embeddings-path data-dir repo-id ws-root)))]
                   (repo/write-edn-atomic! meta-path (assoc disk-meta :last-used now))
                   (reset! (:state slot) {:base-sha base-sha
                                          :fingerprint fp
                                          :overlay-files (:changed-count delta)
                                          :last-used now
                                          :overlay indexed})
                   indexed)
                 (let [data (build-overlay-data registry repo-entry base-handle ws-root settings delta)
                       indexed (assoc (index-overlay base-db data ws-root)
                                      :embeddings-path (str (paths/overlay-embeddings-path data-dir repo-id ws-root)))
                       meta {:version overlay-version
                             :workspace-root (str ws-root)
                             :base-sha base-sha
                             :head-sha (:head-sha delta)
                             :fingerprint fp
                             :overlay-files (:changed-count delta)
                             :last-used now}]
                   (paths/ensure-dir-0700! (paths/overlay-dir data-dir repo-id ws-root))
                   (repo/write-edn-atomic! data-path data)
                   (repo/write-edn-atomic! meta-path meta)
                   (reset! (:state slot) {:base-sha base-sha
                                          :fingerprint fp
                                          :overlay-files (:changed-count delta)
                                          :last-used now
                                          :overlay indexed})
                   indexed))))))))))
