(ns llm-context.graph.read
  "Focused, snapshot-consistent projections of the Datalevin graph.

  Functions in this namespace accept an immutable Datalevin database value.
  Selection, joins, aggregation, and graph-neighborhood discovery stay in
  Datalevin; callers receive only bounded domain records."
  (:require [clojure.string :as str]
            [datalevin.core :as d]
            [datalevin.db]
            [llm-context.lexical :as lexical]
            [llm-context.model.schema :as schema]
            [llm-context.source-role :as source-role]
            [llm-context.store :as store])
  (:import [java.util Collections HashSet Map WeakHashMap]
           [java.util.concurrent ConcurrentHashMap]
           [java.util.function Function]))

(defprotocol OverlayReadable
  "Optional read backend implemented by merged base+overlay database views."
  (-entity-counts [db])
  (-grouped-counts [db attribute])
  (-any-file? [db])
  (-any-entity? [db])
  (-files-by-path [db])
  (-file-hashes [db])
  (-file-path [db file-id])
  (-symbol-by-id [db id])
  (-exact-symbols [db term] [db term limit])
  (-exact-symbols-batch [db terms limit])
  (-symbols-by-ids [db ids])
  (-symbol-summaries-by-ids [db ids])
  (-file-symbols [db file-path])
  (-aggregates-for-symbols [db symbol-ids])
  (-containers-for-symbols [db symbol-ids])
  (-adjacent-exact [db frontier-ids opts])
  (-outgoing-call-targets [db source-ids visited limit])
  (-topics-by-ids [db ids])
  (-reference-summary [db symbol-ids])
  (-reference-summaries-by-symbol [db symbol-ids])
  (-effects-for-symbols [db symbol-ids])
  (-production-caller-counts [db symbol-ids])
  (-entry-points [db])
  (-summary-entry-points [db])
  (-summary-effects [db])
  (-unresolved-reference-count [db])
  (-semantic-candidate-state [db provider symbol-ids]))

(def ^Map prepared-kinds
  "Weak map recording :query or :pull for PreparedRead instances so test
  instrumentation counts prepared executions accurately."
  (Collections/synchronizedMap (WeakHashMap.)))

(def ^:private max-snapshot-caches 4)
(def ^:private ^ConcurrentHashMap snapshot-caches (ConcurrentHashMap.))
(def ^:private ^ConcurrentHashMap canonical-caches (ConcurrentHashMap.))

(defonce ^:private close-hook-registered
  (do
    (store/register-close-hook!
     ::graph-read-caches
     (fn [store-obj]
       (.remove snapshot-caches store-obj)
       (.remove canonical-caches store-obj)))
    true))

(defn- store-cache-entries ^clojure.lang.Atom [^ConcurrentHashMap store-map store-obj]
  (when (> (.size store-map) 256)
    (.clear store-map))
  (.computeIfAbsent
   store-map
   store-obj
   (reify Function
     (apply [_ _] (atom [])))))

(declare prepared-q)

(defn- fetch-aggregates-by-owner [db owner-ids]
  (if-not (seq owner-ids)
    {}
    (let [ids (vec (distinct owner-ids))
          aggregate-rows
          (prepared-q
           db
           '[:find ?owner-id ?aggregate ?aggregate-id ?name ?kind ?completeness
                   ?member-count ?member-kind ?path ?line
             :in $ [?owner-id ...]
             :where
             [?owner :symbol/id ?owner-id]
             [?aggregate :aggregate/owner ?owner]
             [?aggregate :aggregate/id ?aggregate-id]
             [?aggregate :aggregate/name ?name]
             [?aggregate :aggregate/kind ?kind]
             [?aggregate :aggregate/completeness ?completeness]
             [?aggregate :aggregate/member-count ?member-count]
             [?aggregate :aggregate/member-kind ?member-kind]
             [?aggregate :aggregate/file ?file]
             [?file :file/path ?path]
             [(get-else $ ?aggregate :source/start-line 1) ?line]]
           ids)]
      (if-not (seq aggregate-rows)
        {}
        (let [agg-eids (vec (distinct (map second aggregate-rows)))
              member-rows
              (prepared-q
               db
               '[:find ?aggregate-id ?ordinal ?key ?value ?value-kind ?evidence
                 :in $ [?aggregate ...]
                 :where
                 [?member :membership/aggregate ?aggregate]
                 [?aggregate :aggregate/id ?aggregate-id]
                 [?member :membership/ordinal ?ordinal]
                 [(get-else $ ?member :membership/key "") ?key]
                 [?member :membership/value ?value]
                 [?member :membership/value-kind ?value-kind]
                 [?member :membership/evidence ?evidence]]
               agg-eids)
              members-by-aggregate
              (->> member-rows
                   (map (fn [[aggregate-id ordinal key value value-kind evidence]]
                          [aggregate-id
                           {:ordinal ordinal :key (when (seq key) key)
                            :value value :value-kind value-kind
                            :evidence evidence}]))
                   (group-by first)
                   (into {}
                         (map (fn [[aggregate-id rows]]
                                [aggregate-id
                                 (->> rows (map second)
                                      (sort-by (juxt :ordinal :value)) vec)]))))]
          (->> aggregate-rows
               (map (fn [[owner-id _ aggregate-id name kind completeness
                          member-count member-kind path line]]
                      [owner-id
                       {:id aggregate-id :name name :kind kind
                        :completeness completeness :member-count member-count
                        :member-kind member-kind :file path :line line
                        :members (get members-by-aggregate aggregate-id [])}]))
               (group-by first)
               (into {}
                     (map (fn [[owner-id rows]]
                            [owner-id
                             (->> rows (map second) (sort-by :id) vec)])))))))))

(defn- find-cache-entry [entries rev]
  (some (fn [entry]
          (when (= rev (:rev entry))
            entry))
        entries))

(defn- put-cache-entry! [^ConcurrentHashMap store-map store-obj rev make-entry]
  (let [entries-atom (store-cache-entries store-map store-obj)]
    (or (find-cache-entry @entries-atom rev)
        (locking entries-atom
          (or (find-cache-entry @entries-atom rev)
              (let [fresh (make-entry)]
                (swap! entries-atom
                       (fn [entries]
                         (let [kept (filterv #(not= rev (:rev %)) entries)
                               updated (conj kept fresh)]
                           (if (> (count updated) max-snapshot-caches)
                             (subvec updated (- (count updated) max-snapshot-caches))
                             updated))))
                fresh))))))

(defn- db-snapshot-cache [db]
  (when (instance? datalevin.db.DB db)
    (let [store-obj (.-store ^datalevin.db.DB db)
          rev [(:max-tx db) (:max-eid db)]]
      (when store-obj
        (put-cache-entry!
         snapshot-caches store-obj rev
         #(hash-map :store store-obj
                    :rev rev
                    :queries (ConcurrentHashMap.)
                    :pulls (ConcurrentHashMap.)))))))

(defn- canonical-snapshot-cache [db]
  (when (instance? datalevin.db.DB db)
    (let [store-obj (.-store ^datalevin.db.DB db)
          rev (store/canonical-version db)]
      (when store-obj
        (put-cache-entry!
         canonical-caches store-obj rev
         #(hash-map :store store-obj
                    :rev rev
                    :symbol-records (ConcurrentHashMap.)
                    :field-tokens (ConcurrentHashMap.)
                    :aggregates-by-owner (ConcurrentHashMap.)
                    :caller-counts (ConcurrentHashMap.)
                    :aggregate-count (atom nil)
                    :graph-revision-lock (Object.)
                    :graph-revision (atom nil)
                    :corpus-stats-lock (Object.)
                    :corpus-stats (atom nil)))))))

(defn cached-graph-revision
  "Memoize `compute-fn` on the canonical-graph version of `db`."
  [db compute-fn]
  (if-let [cache (canonical-snapshot-cache db)]
    (let [rev-atom (:graph-revision cache)]
      (or @rev-atom
          (locking (:graph-revision-lock cache)
            (or @rev-atom
                (let [v (compute-fn db)]
                  (reset! rev-atom v)
                  v)))))
    (compute-fn db)))

(defn prepared-q
  "Execute `query-form` with per-snapshot `d/prepare-q` caching when `db` is a
  concrete Datalevin DB; falls back to `d/q` otherwise."
  [db query-form & inputs]
  (if-let [cache (db-snapshot-cache db)]
    (let [^ConcurrentHashMap m (:queries cache)
          pq (or (.get m query-form)
                 (let [created (d/prepare-q db query-form)]
                   (.put prepared-kinds created :query)
                   (or (.putIfAbsent m query-form created) created)))]
      (d/execute-prepared pq (vec inputs)))
    (apply d/q query-form db inputs)))

(defn prepared-pull
  "Execute `pull` with per-snapshot `d/prepare-pull` caching when `db` is a
  concrete Datalevin DB; falls back to `d/pull` otherwise."
  [db pattern eid]
  (if-let [cache (db-snapshot-cache db)]
    (let [^ConcurrentHashMap m (:pulls cache)
          pp (or (.get m pattern)
                 (let [created (d/prepare-pull db pattern)]
                   (.put prepared-kinds created :pull)
                   (or (.putIfAbsent m pattern created) created)))]
      (d/execute-prepared pp eid))
    (d/pull db pattern eid)))

(defn- eav-val [db eid attr]
  (when-let [datom (first (d/datoms db :eav eid attr))]
    (:v datom)))

(defn field-tokens-lookup
  "Return a lookup function `(fn [symbol-rec])` memoized on `db`'s canonical cache."
  [db]
  (if-let [cache (canonical-snapshot-cache db)]
    (let [^ConcurrentHashMap m (:field-tokens cache)]
      (fn [symbol-rec]
        (if-let [sid (:id symbol-rec)]
          (or (.get m sid)
              (let [ft (lexical/symbol-field-tokens symbol-rec)]
                (or (.putIfAbsent m sid ft) ft)))
          (lexical/symbol-field-tokens symbol-rec))))
    lexical/symbol-field-tokens))

(defn symbol-field-tokens-cached
  "Return tokenized symbol fields, memoized per canonical graph version and symbol ID."
  [db symbol-rec]
  (let [sid (:id symbol-rec)]
    (if-let [cache (and sid (canonical-snapshot-cache db))]
      (let [^ConcurrentHashMap m (:field-tokens cache)]
        (or (.get m sid)
            (let [ft (lexical/symbol-field-tokens symbol-rec)]
              (or (.putIfAbsent m sid ft) ft))))
      (lexical/symbol-field-tokens symbol-rec))))

(def ^:private closed-count-domains
  {:entity/type schema/entity-types
   :symbol/kind schema/symbol-kinds
   :edge/kind schema/edge-kinds
   :edge/resolution schema/resolution-states
   :effect/kind schema/effect-kinds
   :symbol/platform schema/platforms
   :topic/platform schema/platforms
   :symbol/scope schema/symbol-scopes
   :symbol/role schema/symbol-roles
   :reference/classification schema/reference-classifications
   :topic/kind schema/topic-kinds
   :aggregate/kind schema/aggregate-kinds
   :aggregate/completeness schema/aggregate-completeness
   :membership/value-kind schema/membership-value-kinds})

(defn entity-counts [db]
  (if (satisfies? OverlayReadable db)
    (-entity-counts db)
    (reduce (fn [acc type]
              (let [c (long (d/count-datoms db nil :entity/type type))]
                (if (pos? c)
                  (assoc acc type c)
                  acc)))
            {}
            schema/entity-types)))

(defn grouped-counts [db attribute]
  (if (satisfies? OverlayReadable db)
    (-grouped-counts db attribute)
    (cond
      (= :file/language attribute)
      (into (sorted-map) (frequencies (map :v (d/datoms db :ave :file/language))))

      (contains? closed-count-domains attribute)
      (if (get-in schema/datalevin-schema [attribute :db/noindex])
        (into (sorted-map)
              (map (fn [[value count]] [value count]))
              (prepared-q db '[:find ?value (count ?entity)
                               :in $ ?attribute
                               :where [?entity ?attribute ?value]]
                          attribute))
        (reduce (fn [acc value]
                  (let [c (long (d/count-datoms db nil attribute value))]
                    (if (pos? c)
                      (assoc acc value c)
                      acc)))
                (sorted-map)
                (get closed-count-domains attribute)))

      :else
      (into (sorted-map)
            (map (fn [[value count]] [value count]))
            (prepared-q db '[:find ?value (count ?entity)
                             :in $ ?attribute
                             :where [?entity ?attribute ?value]]
                        attribute)))))

(defn any-file? [db]
  (if (satisfies? OverlayReadable db)
    (-any-file? db)
    (pos? (long (d/count-datoms db nil :file/id nil)))))

(defn any-entity? [db]
  (if (satisfies? OverlayReadable db)
    (-any-entity? db)
    (pos? (long (d/count-datoms db nil :entity/type nil)))))

(defn exact-file-path? [db file-path]
  (if (satisfies? OverlayReadable db)
    (contains? (-files-by-path db) file-path)
    (pos? (long (d/count-datoms db nil :file/path file-path)))))

(defn file-paths
  "Return sorted canonical file paths indexed in `db`."
  [db]
  (if (satisfies? OverlayReadable db)
    (vec (sort (keys (-files-by-path db))))
    (vec (sort (map :v (d/datoms db :ave :file/path))))))

(defn files-by-path [db]
  (if (satisfies? OverlayReadable db)
    (-files-by-path db)
    (persistent!
     (reduce (fn [acc d]
               (let [eid (:e d)
                     id (:v d)]
                 (loop [s (seq (d/datoms db :eav eid))
                        path nil
                        h nil
                        sem ""]
                   (if-not s
                     (if (and path h)
                       (assoc! acc path {:id id :hash h :semantic-hash sem})
                       acc)
                     (let [datom (first s)]
                       (case (:a datom)
                         :file/path (recur (next s) (:v datom) h sem)
                         :file/content-hash (recur (next s) path (:v datom) sem)
                         :file/semantic-hash (recur (next s) path h (:v datom))
                         (recur (next s) path h sem)))))))
             (transient {})
             (d/datoms db :ave :file/id)))))

(defn file-hashes [db]
  (if (satisfies? OverlayReadable db)
    (-file-hashes db)
    (reduce (fn [acc d]
              (if-let [h (eav-val db (:e d) :file/content-hash)]
                (assoc acc (:v d) h)
                acc))
            (sorted-map)
            (d/datoms db :ave :file/id))))

(defn file-path [db file-id]
  (if (satisfies? OverlayReadable db)
    (-file-path db file-id)
    (when-let [eid (d/entid db [:file/id file-id])]
      (eav-val db eid :file/path))))

(def symbol-pull
  '[:symbol/id
    :symbol/name
    :symbol/qualified-name
    :symbol/kind
    :symbol/platform
    :symbol/analyzer
    :symbol/scope
    :symbol/role
    :symbol/private?
    :symbol/signature
    :symbol/doc
    :symbol/literals
    :symbol/body-terms
    :source/start-line
    {:symbol/file [:file/id :file/path]}])

(defn- symbol-record [entity]
  (when entity
    (let [file (:symbol/file entity)]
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
        (:symbol/signature entity)
        (assoc :signature (:symbol/signature entity))

        (:symbol/doc entity)
        (assoc :doc (:symbol/doc entity))

        (:symbol/literals entity)
        (assoc :literals (:symbol/literals entity))

        (:symbol/body-terms entity)
        (assoc :body-terms (:symbol/body-terms entity))

        (true? (:symbol/private? entity))
        (assoc :private? true)))))

(defn symbol-by-id [db id]
  (if (satisfies? OverlayReadable db)
    (-symbol-by-id db id)
    (when id
      (if-let [^ConcurrentHashMap rec-cache (:symbol-records (canonical-snapshot-cache db))]
        (let [cached (.get rec-cache id)]
          (if (some? cached)
            (when-not (identical? cached ::missing) cached)
            (let [rec (symbol-record (prepared-pull db symbol-pull [:symbol/id id]))]
              (.putIfAbsent rec-cache id (or rec ::missing))
              rec)))
        (symbol-record (d/pull db symbol-pull [:symbol/id id]))))))

(defn exact-symbols-batch
  "Resolve exact :symbol/id, :symbol/name, or :symbol/qualified-name matches
  across `terms` using three batched prepared queries."
  [db terms limit]
  (if (satisfies? OverlayReadable db)
    (-exact-symbols-batch db terms limit)
    (let [terms (vec (distinct (remove str/blank? terms)))]
      (if (empty? terms)
        []
        (let [eids (->> (concat
                         (prepared-q db '[:find [?symbol ...]
                                          :in $ [?term ...]
                                          :where [?symbol :symbol/id ?term]]
                                     terms)
                         (prepared-q db '[:find [?symbol ...]
                                          :in $ [?term ...]
                                          :where [?symbol :symbol/name ?term]]
                                     terms)
                         (prepared-q db '[:find [?symbol ...]
                                          :in $ [?term ...]
                                          :where [?symbol :symbol/qualified-name ?term]]
                                     terms))
                        distinct
                        vec)
              rec-cache (some-> (canonical-snapshot-cache db) :symbol-records)
              sorted (->> (if (seq eids) (d/pull-many db symbol-pull eids) [])
                          (keep symbol-record)
                          (map (fn [rec]
                                 (when rec-cache
                                   (.putIfAbsent ^ConcurrentHashMap rec-cache (:id rec) rec))
                                 rec))
                          (sort-by (juxt :qualified-name :id)))]
          (vec (if limit (take limit sorted) sorted)))))))

(defn exact-symbols
  ([db term]
   (if (satisfies? OverlayReadable db)
     (-exact-symbols db term)
     (exact-symbols db term nil)))
  ([db term limit]
   (if (satisfies? OverlayReadable db)
     (-exact-symbols db term limit)
     (exact-symbols-batch db [term] limit))))

(defn symbols-by-ids [db ids]
  (if (satisfies? OverlayReadable db)
    (-symbols-by-ids db ids)
    (let [ids (->> ids (remove nil?) distinct vec)]
      (if-not (seq ids)
        {}
        (if-let [^ConcurrentHashMap rec-cache (:symbol-records (canonical-snapshot-cache db))]
          (let [resolved (reduce (fn [acc id]
                                   (let [hit (.get rec-cache id)]
                                     (cond
                                       (nil? hit) (update acc :missing conj id)
                                       (identical? hit ::missing) acc
                                       :else (assoc-in acc [:found id] hit))))
                                 {:found {} :missing []}
                                 ids)
                found (:found resolved)
                missing (:missing resolved)]
            (if-not (seq missing)
              found
              (let [eids (prepared-q db
                                     '[:find [?symbol ...]
                                       :in $ [?id ...]
                                       :where [?symbol :symbol/id ?id]]
                                     missing)
                    fetched (reduce (fn [m rec]
                                      (let [sid (:id rec)]
                                        (.putIfAbsent rec-cache sid rec)
                                        (assoc m sid rec)))
                                    {}
                                    (if (seq eids)
                                      (keep symbol-record (d/pull-many db symbol-pull eids))
                                      []))]
                (doseq [id missing]
                  (when-not (contains? fetched id)
                    (.putIfAbsent rec-cache id ::missing)))
                (merge found fetched))))
          (let [eids (d/q '[:find [?symbol ...]
                            :in $ [?id ...]
                            :where [?symbol :symbol/id ?id]]
                          db ids)]
            (->> (if (seq eids) (d/pull-many db symbol-pull eids) [])
                 (keep symbol-record)
                 (map (juxt :id identity))
                 (into {}))))))))

(defn symbol-summaries-by-ids
  "Fetch lightweight symbol metadata without pulling wide attributes such as
  `:symbol/body-terms` or `:symbol/doc`."
  [db ids]
  (if (satisfies? OverlayReadable db)
    (-symbol-summaries-by-ids db ids)
    (let [ids (->> ids (remove nil?) distinct vec)]
      (if-not (seq ids)
        {}
        (let [^ConcurrentHashMap rec-cache (:symbol-records (canonical-snapshot-cache db))
              resolved (reduce (fn [acc id]
                                 (let [hit (when rec-cache (.get rec-cache id))]
                                   (cond
                                     (nil? hit) (update acc :missing conj id)
                                     (identical? hit ::missing) acc
                                     :else (assoc-in acc [:found id] hit))))
                               {:found {} :missing []}
                               ids)
              found (:found resolved)
              missing (:missing resolved)]
          (if-not (seq missing)
            found
            (let [rows (prepared-q db
                                   '[:find ?id ?name ?qname ?path ?fid ?kind ?platform
                                     :in $ [?id ...]
                                     :where
                                     [?s :symbol/id ?id]
                                     [?s :symbol/name ?name]
                                     [?s :symbol/qualified-name ?qname]
                                     [?s :symbol/kind ?kind]
                                     [?s :symbol/platform ?platform]
                                     [?s :symbol/file ?f]
                                     [?f :file/path ?path]
                                     [?f :file/id ?fid]]
                                   missing)
                  fetched (into {}
                                (map (fn [[id name qname path fid kind platform]]
                                       [id {:id id :name name :qualified-name qname
                                            :file path :file-id fid
                                            :kind kind :platform platform}]))
                                rows)]
              (merge found fetched))))))))

(def ^:private outline-symbol-pull
  (conj symbol-pull :source/end-line))

(defn- outline-symbol-record [entity]
  (when-let [rec (symbol-record entity)]
    (cond-> rec
      (:source/end-line entity) (assoc :end-line (:source/end-line entity)))))

(defn file-symbols
  "Return all indexed symbols belonging to `file-path`, ordered by source range."
  [db file-path]
  (if (satisfies? OverlayReadable db)
    (-file-symbols db file-path)
    (let [eids (d/q '[:find [?symbol ...]
                      :in $ ?path
                      :where
                      [?file :file/path ?path]
                      [?symbol :symbol/file ?file]]
                    db file-path)]
      (->> (if (seq eids) (d/pull-many db outline-symbol-pull eids) [])
           (map outline-symbol-record)
           (sort-by (juxt #(or (:line %) 0)
                          #(or (:end-line %) (:line %) 0)
                          :name
                          :id))
           vec))))

(defn cljc-sibling-symbol-ids
  "Return symbol IDs sharing [qualified-name kind] in `file-path` without
  materializing wide symbol text attributes."
  [db file-path qualified-name kind]
  (prepared-q
   db
   '[:find [?id ...]
     :in $ ?path ?qname ?kind
     :where
     [?file :file/path ?path]
     [?symbol :symbol/file ?file]
     [?symbol :symbol/qualified-name ?qname]
     [?symbol :symbol/kind ?kind]
     [?symbol :symbol/id ?id]]
   file-path qualified-name kind))

(defn aggregates-for-symbols
  "Return deterministic aggregate evidence keyed by canonical owner symbol ID.
  Memberships are source facts; completeness is analyzer-owned and must be
  checked before treating the members as an exhaustive inventory."
  [db symbol-ids]
  (if (satisfies? OverlayReadable db)
    (-aggregates-for-symbols db symbol-ids)
    (let [ids (->> symbol-ids (remove nil?) distinct vec)]
      (if-not (seq ids)
        {}
        (if-let [^ConcurrentHashMap agg-cache (:aggregates-by-owner (canonical-snapshot-cache db))]
          (let [resolved (reduce (fn [acc sid]
                                   (let [hit (.get agg-cache sid)]
                                     (cond
                                       (nil? hit) (update acc :missing conj sid)
                                       (seq hit) (assoc-in acc [:found sid] hit)
                                       :else acc)))
                                 {:found {} :missing []}
                                 ids)
                found (:found resolved)
                missing (:missing resolved)]
            (if-not (seq missing)
              found
              (let [fetched (fetch-aggregates-by-owner db missing)]
                (doseq [sid missing]
                  (.putIfAbsent agg-cache sid (or (get fetched sid) [])))
                (merge found fetched))))
          (fetch-aggregates-by-owner db ids))))))

(defn containers-for-symbols
  "Return exact namespace/module membership for selected container symbols.
  The result is a deterministic coarse summary backed only by canonical
  `contains` edges."
  [db symbol-ids]
  (if (satisfies? OverlayReadable db)
    (-containers-for-symbols db symbol-ids)
    (if-not (seq symbol-ids)
      []
      (let [rows
            (prepared-q
             db
             '[:find ?container-id ?container-name ?container-kind
                     ?member-id ?member-name ?qualified ?member-kind
                     ?path ?line
               :in $ [?container-id ...]
               :where
               [?container :symbol/id ?container-id]
               [?container :symbol/qualified-name ?container-name]
               [?container :symbol/kind ?container-kind]
               [(contains? #{:symbol.kind/namespace :symbol.kind/module}
                           ?container-kind)]
               [?edge :edge/from ?container]
               [?edge :edge/kind :edge.kind/contains]
               [?edge :edge/to ?member]
               [?member :symbol/id ?member-id]
               [?member :symbol/name ?member-name]
               [?member :symbol/qualified-name ?qualified]
               [?member :symbol/kind ?member-kind]
               [?member :symbol/file ?file]
               [?file :file/path ?path]
               [(get-else $ ?member :source/start-line 1) ?line]]
             (vec symbol-ids))]
        (->> rows
             (group-by first)
             (map (fn [[container-id entries]]
                    (let [[_ container-name container-kind] (first entries)]
                      {:id container-id :name container-name
                       :kind container-kind :completeness :complete-static
                       :members
                       (->> entries
                            (map (fn [[_ _ _ member-id member-name qualified
                                       member-kind path line]]
                                   {:id member-id :name member-name
                                    :qualified-name qualified :kind member-kind
                                    :file path :line line}))
                            (sort-by (juxt :qualified-name :id)) vec)})))
             (sort-by :name)
             vec)))))

(defn- direct-edge-entry [db edge-eid direction kinds]
  (when (= :resolution/exact (eav-val db edge-eid :edge/resolution))
    (let [kind (eav-val db edge-eid :edge/kind)]
      (when (contains? kinds kind)
        (let [from-eid (eav-val db edge-eid :edge/from)
              to-eid (eav-val db edge-eid :edge/to)
              from-id (when from-eid (eav-val db from-eid :symbol/id))
              to-sym (when to-eid (eav-val db to-eid :symbol/id))
              to-top (when (and to-eid (nil? to-sym))
                       (eav-val db to-eid :topic/id))
              to-id (or to-sym to-top)]
          (when (and from-id to-id)
            {:edge-id (eav-val db edge-eid :edge/id)
             :kind kind
             :from from-id
             :to to-id
             :direction direction
             :from-type :symbol
             :to-type (if to-top :topic :symbol)
             :evidence (eav-val db edge-eid :edge/evidence)
             :line (or (eav-val db edge-eid :source/start-line) 1)}))))))

(defn adjacent-exact
  "Return a bounded exact-edge frontier over symbol and topic IDs using
  direct Datalevin index lookups instead of Datalog joins."
  [db frontier-ids {:keys [directions edge-kinds limit]
                    :or {directions #{:outgoing :incoming}
                         limit 200}
                    :as opts}]
  (if (satisfies? OverlayReadable db)
    (-adjacent-exact db frontier-ids opts)
    (let [ids (->> frontier-ids (remove nil?) distinct vec)]
      (if-not (and (seq ids) (pos? limit))
        []
        (let [kinds (set edge-kinds)]
          (if (empty? kinds)
            []
            (let [out? (boolean (directions :outgoing))
                  in? (boolean (directions :incoming))
                  rows (transient [])]
              (doseq [id ids]
                (let [topic? (str/starts-with? (str id) "topic:")
                      eid (d/entid db [(if topic? :topic/id :symbol/id) id])]
                  (when eid
                    (when (and out? (not topic?))
                      (doseq [d (d/datoms db :vae :edge/from eid)]
                        (when-let [row (direct-edge-entry db (:e d) :outgoing kinds)]
                          (conj! rows row))))
                    (when in?
                      (doseq [d (d/datoms db :vae :edge/to eid)]
                        (when-let [row (direct-edge-entry db (:e d) :incoming kinds)]
                          (conj! rows row)))))))
              (->> (persistent! rows)
                   (sort-by (juxt :kind :from :to :edge-id :direction))
                   (take limit)
                   vec))))))))

(defn outgoing-call-targets
  "Return at most limit distinct exact call targets from a frontier, excluding
  already visited symbol IDs. Results are stable by qualified name and ID."
  [db source-ids visited limit]
  (if (satisfies? OverlayReadable db)
    (-outgoing-call-targets db source-ids visited limit)
    (if-not (and (seq source-ids) (pos? limit))
      []
      (mapv
       (fn [[id qualified]] {:id id :qualified-name qualified})
       (prepared-q
        db
        '[:find ?target-id ?qualified
          :in $ [?source-id ...] ?visited ?limit
          :where
          [?source :symbol/id ?source-id]
          [?edge :edge/from ?source]
          [?edge :edge/kind :edge.kind/calls]
          [?edge :edge/resolution :resolution/exact]
          [?edge :edge/to ?target]
          [?target :symbol/id ?target-id]
          [?target :symbol/qualified-name ?qualified]
          [(not (contains? ?visited ?target-id))]
          :order-by [?qualified :asc ?target-id :asc]
          :limit ?limit]
        (vec source-ids) visited (long limit))))))

(defn topics-by-ids [db ids]
  (if (satisfies? OverlayReadable db)
    (-topics-by-ids db ids)
    (if-not (seq ids)
      {}
      (->> (prepared-q
            db
            '[:find ?id ?kind ?key ?platform
              :in $ [?id ...]
              :where
              [?topic :topic/id ?id]
              [?topic :topic/kind ?kind]
              [?topic :topic/key ?key]
              [?topic :topic/platform ?platform]]
            (vec ids))
           (map (fn [[id kind key platform]]
                  [id {:id id :kind kind :key key :platform platform}]))
           (into {})))))

(defn reference-summary [db symbol-ids]
  (if (satisfies? OverlayReadable db)
    (-reference-summary db symbol-ids)
    (if-not (seq symbol-ids)
      {}
      (into
       (sorted-map)
       (prepared-q
        db
        '[:find ?classification (count ?reference)
          :in $ [?symbol-id ...]
          :where
          [?symbol :symbol/id ?symbol-id]
          [?reference :reference/symbol ?symbol]
          [?reference :reference/classification ?classification]]
        (vec symbol-ids))))))

(defn reference-summaries-by-symbol
  "Return `{symbol-id {classification count}}` for `symbol-ids` using one
  prepared query so context packing can reuse per-symbol counts across slices."
  [db symbol-ids]
  (if (satisfies? OverlayReadable db)
    (-reference-summaries-by-symbol db symbol-ids)
    (let [ids (vec (distinct (remove nil? symbol-ids)))]
      (if (empty? ids)
        {}
        (reduce (fn [acc [sid cls cnt]]
                  (assoc-in acc [sid cls] (long cnt)))
                {}
                (prepared-q
                 db
                 '[:find ?symbol-id ?classification (count ?reference)
                   :in $ [?symbol-id ...]
                   :where
                   [?symbol :symbol/id ?symbol-id]
                   [?reference :reference/symbol ?symbol]
                   [?reference :reference/classification ?classification]]
                 ids))))))

(defn effects-for-symbols [db symbol-ids]
  (if (satisfies? OverlayReadable db)
    (-effects-for-symbols db symbol-ids)
    (let [ids (vec (distinct (remove nil? symbol-ids)))]
      (if (empty? ids)
        []
        (->> (prepared-q
              db
              '[:find ?kind ?symbol-id ?detail ?confidence ?path ?line
                :in $ [?symbol-id ...]
                :where
                [?symbol :symbol/id ?symbol-id]
                [?effect :effect/symbol ?symbol]
                [?effect :effect/kind ?kind]
                [(get-else $ ?effect :effect/detail "") ?detail]
                [(get-else $ ?effect :effect/confidence 1.0) ?confidence]
                [?symbol :symbol/file ?file]
                [?file :file/path ?path]
                [(get-else $ ?effect :source/start-line 1) ?line]]
              ids)
             (map (fn [[kind symbol-id detail confidence file line]]
                    {:kind kind :symbol-id symbol-id :detail detail
                     :confidence confidence :file file :line line}))
             (sort-by (juxt :symbol-id :line :kind))
             vec)))))

(defn- compute-production-caller-count [db to-id]
  (if-let [to-eid (d/entid db [:symbol/id to-id])]
    (let [callers (HashSet.)]
      (doseq [d (d/datoms db :vae :edge/to to-eid)]
        (let [edge-eid (:e d)]
          (when (contains? #{:edge.kind/calls :edge.kind/macro-invokes}
                           (eav-val db edge-eid :edge/kind))
            (when-let [from-eid (eav-val db edge-eid :edge/from)]
              (when-let [from-file-eid (eav-val db from-eid :symbol/file)]
                (when (= :production
                         (source-role/classify (eav-val db from-file-eid :file/path)))
                  (when-let [from-id (eav-val db from-eid :symbol/id)]
                    (.add callers from-id))))))))
      (.size callers))
    0))

(defn production-caller-counts
  "Return {symbol-id distinct-production-caller-count} for exact calls and
  macro invocations originating from production source files."
  [db symbol-ids]
  (if (satisfies? OverlayReadable db)
    (-production-caller-counts db symbol-ids)
    (let [ids (->> symbol-ids (remove nil?) distinct vec)]
      (if-not (seq ids)
        {}
        (let [^ConcurrentHashMap cc (some-> (canonical-snapshot-cache db) :caller-counts)]
          (reduce (fn [acc sid]
                    (let [c (if cc
                              (or (.get cc sid)
                                  (let [v (compute-production-caller-count db sid)]
                                    (or (.putIfAbsent cc sid v) v)))
                              (compute-production-caller-count db sid))]
                      (if (pos? (long c))
                        (assoc acc sid c)
                        acc)))
                  {}
                  ids))))))

(defn entry-points [db]
  (if (satisfies? OverlayReadable db)
    (-entry-points db)
    (->> (d/q '[:find ?id ?name ?qualified ?kind ?path ?line
                :in $ ?kinds
                :where
                [?symbol :symbol/id ?id]
                [?symbol :symbol/name ?name]
                [?symbol :symbol/qualified-name ?qualified]
                [?symbol :symbol/kind ?kind]
                [(contains? ?kinds ?kind)]
                [?symbol :symbol/file ?file]
                [?file :file/path ?path]
                [(get-else $ ?symbol :source/start-line 1) ?line]
                (not-join [?symbol]
                          [?edge :edge/to ?symbol]
                          [?edge :edge/kind :edge.kind/calls])]
              db #{:symbol.kind/function :symbol.kind/method})
         (map (fn [[id name qualified kind file line]]
                {:id id :name name :qualified-name qualified :kind kind
                 :file file :line line}))
         (sort-by (juxt :qualified-name :id))
         vec)))

(defn summary-entry-points
  "Return a stable, database-bounded entry-point sample for human summaries."
  [db]
  (if (satisfies? OverlayReadable db)
    (-summary-entry-points db)
    (let [kinds #{:symbol.kind/function :symbol.kind/method}
          datoms (d/datoms db :ave :symbol/qualified-name)]
      (loop [s (seq datoms)
             acc (transient [])
             cutoff-q nil]
        (if-not s
          (->> (persistent! acc)
               (sort-by (juxt :qualified-name :id))
               (take 20)
               vec)
          (let [d (first s)
                qualified (:v d)]
            (if (and cutoff-q (pos? (compare qualified cutoff-q)))
              (->> (persistent! acc)
                   (sort-by (juxt :qualified-name :id))
                   (take 20)
                   vec)
              (let [sym-eid (:e d)
                    kind (eav-val db sym-eid :symbol/kind)]
                (if (and (contains? kinds kind)
                         (not (some #(= :edge.kind/calls
                                        (eav-val db (:e %) :edge/kind))
                                    (d/datoms db :vae :edge/to sym-eid))))
                  (let [id (eav-val db sym-eid :symbol/id)
                        file-eid (eav-val db sym-eid :symbol/file)
                        path (when file-eid (eav-val db file-eid :file/path))
                        line (or (eav-val db sym-eid :source/start-line) 1)
                        acc' (if (and id path)
                               (conj! acc {:id id :qualified-name qualified
                                           :file path :line line})
                               acc)
                        next-cutoff (or cutoff-q
                                        (when (>= (count acc') 20)
                                          qualified))]
                    (recur (next s) acc' next-cutoff))
                  (recur (next s) acc cutoff-q))))))))))

(defn summary-effects
  "Return a stable, database-bounded effect sample for human summaries."
  [db]
  (if (satisfies? OverlayReadable db)
    (-summary-effects db)
    (->> (d/q '[:find ?kind ?symbol-name ?path ?line
                :where
                [?effect :effect/kind ?kind]
                [?effect :effect/symbol ?symbol]
                [?symbol :symbol/qualified-name ?symbol-name]
                [?symbol :symbol/file ?file]
                [?file :file/path ?path]
                [(get-else $ ?effect :source/start-line 1) ?line]
                :order-by [?symbol-name :asc ?line :asc ?kind :asc]
                :limit 20]
              db)
         (mapv (fn [[kind symbol file line]]
                 {:kind kind :symbol symbol :file file :line line})))))

(defn unresolved-reference-count [db]
  (if (satisfies? OverlayReadable db)
    (-unresolved-reference-count db)
    (+ (long (d/count-datoms db nil :reference/classification :unresolved))
       (long (d/count-datoms db nil :reference/classification :ambiguous)))))

(defn semantic-candidate-state
  "Return freshness state only for bounded semantic candidate symbol IDs."
  [db provider symbol-ids]
  (if (satisfies? OverlayReadable db)
    (-semantic-candidate-state db provider symbol-ids)
    (let [ids (->> symbol-ids (remove nil?) distinct vec)]
      (if-not (seq ids)
        {:indexed {} :jobs #{} :dirty-files #{}}
        (let [prefix (str (name provider) "|")
              indexed-eids (keep #(d/entid db [:semantic.indexed/id (str prefix %)]) ids)
              indexed-entities
              (if (seq indexed-eids)
                (d/pull-many db
                             [:semantic.indexed/symbol-id
                              :semantic.indexed/file-id
                              :semantic.indexed/document-hash
                              :semantic.indexed/model-revision
                              :semantic.indexed/document-version]
                             (vec indexed-eids))
                [])
              indexed
              (into {}
                    (keep (fn [e]
                            (when-let [sid (:semantic.indexed/symbol-id e)]
                              [sid (dissoc e :db/id)])))
                    indexed-entities)
              jobs
              (into #{}
                    (keep (fn [sid]
                            (when (d/entid db [:semantic.job/id (str prefix sid)])
                              sid)))
                    ids)
              files (into #{"project:*"} (keep :semantic.indexed/file-id) indexed-entities)
              dirty-files
              (into #{}
                    (keep (fn [fid]
                            (when (d/entid db [:semantic.dirty/id (str prefix fid)])
                              fid)))
                    files)]
          {:indexed indexed :jobs jobs :dirty-files dirty-files})))))

(defn semantic-counts
  ([db provider]
   (semantic-counts db db provider))
  ([canonical-db semantic-db provider]
   (let [agg-count (long (d/count-datoms canonical-db nil :entity/type :entity.type/aggregate))
         mem-count (long (d/count-datoms canonical-db nil :entity/type :entity.type/membership))
         desired (long (d/count-datoms canonical-db nil :symbol/indexable? true))
         indexed-current
         (if (identical? canonical-db semantic-db)
           (or (d/q '[:find (count ?record) .
                      :in $ ?provider
                      :where
                      [?record :semantic.indexed/provider ?provider]
                      [?record :semantic.indexed/symbol-id ?symbol-id]
                      [?symbol :symbol/id ?symbol-id]
                      [?symbol :symbol/indexable? true]]
                    canonical-db provider)
               0)
           (let [sids (d/q '[:find [?sid ...]
                             :in $ ?provider
                             :where
                             [?record :semantic.indexed/provider ?provider]
                             [?record :semantic.indexed/symbol-id ?sid]]
                           semantic-db provider)]
             (reduce (fn [^long acc sid]
                       (if-let [eid (d/entid canonical-db [:symbol/id sid])]
                         (if (true? (eav-val canonical-db eid :symbol/indexable?))
                           (unchecked-inc acc)
                           acc)
                         acc))
                     0
                     sids)))
         indexed (long (d/count-datoms semantic-db nil :semantic.indexed/provider provider))
         status-rows
         (d/q '[:find ?status (count ?job) (min ?updated)
                :in $ ?provider
                :where
                [?job :semantic.job/provider ?provider]
                [?job :semantic.job/status ?status]
                [?job :semantic.job/updated-at ?updated]]
              semantic-db provider)
         by-status (into {} (map (fn [[status count _]] [status count]))
                         status-rows)
         oldest (some (fn [[status _ updated]]
                        (when (= :pending status) updated))
                      status-rows)
         accepted
         (or (d/q '[:find (count ?job) .
                    :in $ ?provider
                    :where
                    [?job :semantic.job/provider ?provider]
                    [?job :semantic.job/status :leased]
                    [?job :semantic.job/accepted-at _]]
                  semantic-db provider)
             0)
         dirty (long (d/count-datoms semantic-db nil :semantic.dirty/provider provider))]
     {:desired desired
      :indexed indexed
      :indexed-current indexed-current
      :pending (get by-status :pending 0)
      :leased (get by-status :leased 0)
      :accepted accepted
      :failed (get by-status :failed 0)
      :oldest-pending-at oldest
      :dirty dirty
      :aggregate-analysis
      {:aggregates agg-count
       :memberships mem-count}})))

(defn semantic-pending-operation-counts
  "Return pending semantic jobs grouped by operation without materializing
  individual job records. Missing operation kinds are reported as zero."
  [db provider]
  (let [counts
        (into {}
              (d/q '[:find ?operation (count ?job)
                     :in $ ?provider
                     :where
                     [?job :semantic.job/provider ?provider]
                     [?job :semantic.job/status :pending]
                     [?job :semantic.job/operation ?operation]]
                   db provider))]
    {:upserts (long (get counts :upsert 0))
     :deletes (long (get counts :delete 0))}))

(defn semantic-indexed-for-file [db provider file-id]
  (let [eids (d/q '[:find [?record ...]
                    :in $ ?provider ?file-id
                    :where
                    [?record :semantic.indexed/provider ?provider]
                    [?record :semantic.indexed/file-id ?file-id]]
                  db provider file-id)]
    (->> (if (seq eids) (d/pull-many db '[*] eids) [])
         (map (juxt :semantic.indexed/symbol-id identity))
         (into {}))))

(defn semantic-jobs-for-file [db provider file-id]
  (let [eids (d/q '[:find [?job ...]
                    :in $ ?provider ?file-id
                    :where
                    [?job :semantic.job/provider ?provider]
                    [?job :semantic.job/file-id ?file-id]]
                  db provider file-id)]
    (->> (if (seq eids) (d/pull-many db '[*] eids) [])
         (map (juxt :semantic.job/symbol-id identity))
         (into {}))))

(defn semantic-indexed-file-ids [db provider]
  (set
   (d/q '[:find [?file-id ...]
          :in $ ?provider
          :where
          [?record :semantic.indexed/provider ?provider]
          [?record :semantic.indexed/file-id ?file-id]]
        db provider)))

(defn all-lexical-symbols
  "Fetch lightweight lexical records for every indexed symbol in `db` via one
  bulk Datalog scan for corpus-wide IDF and field-length statistics."
  [db]
  (->> (d/q '[:find ?id ?name ?qname ?path ?sig ?doc ?lits ?body
              :where
              [?s :symbol/id ?id]
              [?s :symbol/name ?name]
              [?s :symbol/qualified-name ?qname]
              [?s :symbol/file ?f]
              [?f :file/path ?path]
              [(get-else $ ?s :symbol/signature "") ?sig]
              [(get-else $ ?s :symbol/doc "") ?doc]
              [(get-else $ ?s :symbol/literals "") ?lits]
              [(get-else $ ?s :symbol/body-terms "") ?body]]
            db)
       (mapv (fn [[id name qname path sig doc lits body]]
               (cond-> {:id id
                        :name name
                        :qualified-name qname
                        :file path}
                 (seq sig) (assoc :signature sig)
                 (seq doc) (assoc :doc doc)
                 (seq lits) (assoc :literals lits)
                 (seq body) (assoc :body-terms body))))))

(defn- load-base-corpus-stats [db]
  (or (store/read-persisted-corpus-stats db)
      (lexical/build-corpus-stats (all-lexical-symbols db))))

(defn base-corpus-stats
  "Return cached corpus-wide IDF and per-field average lengths for `graph`,
  keyed by canonical-graph version so background semantic writes never evict it."
  [graph]
  (when graph
    (let [db (store/database graph)]
      (when-not (satisfies? OverlayReadable db)
        (if-let [cache (canonical-snapshot-cache db)]
          (let [stats-atom (:corpus-stats cache)]
            (or @stats-atom
                (locking (:corpus-stats-lock cache)
                  (or @stats-atom
                      (let [stats (load-base-corpus-stats db)]
                        (reset! stats-atom stats)
                        (when-let [gcache (:corpus-stats-cache graph)]
                          (reset! gcache {:rev (:rev cache) :stats stats}))
                        stats)))))
          (let [cache (:corpus-stats-cache graph)
                rev (or (store/canonical-version db) [(:max-tx db) (:max-eid db)])
                cached (when cache @cache)]
            (if (and cached (= rev (:rev cached)))
              (:stats cached)
              (let [stats (load-base-corpus-stats db)]
                (when cache
                  (reset! cache {:rev rev :stats stats}))
                stats))))))))

(def candidate-subgraph-edge-kinds
  #{:edge.kind/calls
    :edge.kind/macro-invokes
    :edge.kind/references
    :edge.kind/event-dispatches
    :edge.kind/subscribes
    :edge.kind/topic-registers})

(defn candidate-subgraph-edges
  "Return bounded exact outgoing edges among candidate symbols (and topic bridge
  half-edges) via adjacent-exact so base and overlay graphs behave identically."
  [db symbol-ids]
  (let [ids (->> symbol-ids (remove nil?) distinct (take 50) vec)]
    (if (empty? ids)
      []
      (adjacent-exact db ids
                      {:directions #{:outgoing}
                       :edge-kinds candidate-subgraph-edge-kinds
                       :limit 1200}))))

(defn reranker-context-for-symbols
  "Hydrate bounded {:calls :called-by :effects} metadata for candidate reranking
  using indexed queries on concrete Datalevin DBs and bounded adjacency on overlays."
  [db symbol-ids]
  (let [ids (->> symbol-ids (remove nil?) distinct vec)]
    (if (empty? ids)
      {}
      (let [[outgoing-by-id incoming-by-id]
            (if (not (satisfies? OverlayReadable db))
              (let [out-rows
                    (prepared-q
                     db
                     '[:find ?from-id ?to-qname
                       :in $ [?from-id ...]
                       :where
                       [?from :symbol/id ?from-id]
                       [?edge :edge/from ?from]
                       [?edge :edge/kind ?k]
                       [(contains? #{:edge.kind/calls :edge.kind/macro-invokes} ?k)]
                       [?edge :edge/resolution :resolution/exact]
                       [?edge :edge/to ?to]
                       [?to :symbol/qualified-name ?to-qname]]
                     ids)
                    in-rows
                    (prepared-q
                     db
                     '[:find ?to-id ?from-qname ?from-path
                       :in $ [?to-id ...]
                       :where
                       [?to :symbol/id ?to-id]
                       [?edge :edge/to ?to]
                       [?edge :edge/kind ?k]
                       [(contains? #{:edge.kind/calls :edge.kind/macro-invokes} ?k)]
                       [?edge :edge/resolution :resolution/exact]
                       [?edge :edge/from ?from]
                       [?from :symbol/qualified-name ?from-qname]
                       [?from :symbol/file ?ff]
                       [?ff :file/path ?from-path]]
                     ids)
                    out-m (reduce (fn [m [from-id to-qname]]
                                    (if (seq to-qname)
                                      (update m from-id (fnil conj []) to-qname)
                                      m))
                                  {}
                                  out-rows)
                    in-m (reduce (fn [m [to-id from-qname from-path]]
                                   (if (and (seq from-qname)
                                            (= :production (source-role/classify from-path)))
                                     (update m to-id (fnil conj []) from-qname)
                                     m))
                                 {}
                                 in-rows)]
                [out-m in-m])
              (let [adj (adjacent-exact db ids
                                        {:directions #{:outgoing :incoming}
                                         :edge-kinds #{:edge.kind/calls :edge.kind/macro-invokes}
                                         :limit 500})
                    id-set (set ids)
                    neighbor-ids (->> adj
                                      (keep (fn [{:keys [direction from to]}]
                                              (let [nid (if (= :outgoing direction) to from)]
                                                (when (and (string? nid)
                                                           (not (str/starts-with? nid "topic:"))
                                                           (not (contains? id-set nid)))
                                                  nid))))
                                      distinct
                                      (take 64)
                                      vec)
                    all-sym-ids (->> (concat ids neighbor-ids) distinct vec)
                    sym-map (symbol-summaries-by-ids db all-sym-ids)
                    out-m (reduce (fn [m {:keys [direction from to]}]
                                    (if (and (= :outgoing direction)
                                             (contains? id-set from)
                                             (not= from to))
                                      (if-let [qn (get-in sym-map [to :qualified-name])]
                                        (update m from (fnil conj []) qn)
                                        m)
                                      m))
                                  {}
                                  adj)
                    in-m (reduce (fn [m {:keys [direction from to]}]
                                   (if (and (= :incoming direction)
                                            (contains? id-set to)
                                            (not= from to))
                                     (if-let [caller (get sym-map from)]
                                       (if (and (:qualified-name caller)
                                                (= :production (source-role/classify (:file caller))))
                                         (update m to (fnil conj []) (:qualified-name caller))
                                         m)
                                       m)
                                     m))
                                 {}
                                 adj)]
                [out-m in-m]))
            effects-by-id (reduce (fn [m {:keys [symbol-id kind]}]
                                    (if kind
                                      (update m symbol-id (fnil conj []) kind)
                                      m))
                                  {}
                                  (effects-for-symbols db ids))]
        (into {}
              (map (fn [sid]
                     (let [calls (->> (get outgoing-by-id sid) distinct sort (take 8) vec)
                           called-by (->> (get incoming-by-id sid) distinct sort (take 8) vec)
                           effs (->> (get effects-by-id sid) distinct (sort-by str) vec)]
                       [sid (cond-> {}
                              (seq calls) (assoc :calls calls)
                              (seq called-by) (assoc :called-by called-by)
                              (seq effs) (assoc :effects effs))])))
              ids)))))
