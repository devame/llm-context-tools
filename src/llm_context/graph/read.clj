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
  (:import [java.util Collections Map WeakHashMap]
           [java.util.concurrent ConcurrentHashMap]))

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
(def ^:private snapshot-caches (atom []))
(def ^:private canonical-caches (atom []))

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

(defn- find-cache-entry [cache-atom store-obj rev]
  (some (fn [entry]
          (when (and (identical? store-obj (:store entry))
                     (= rev (:rev entry)))
            entry))
        @cache-atom))

(defn- db-snapshot-cache [db]
  (when (instance? datalevin.db.DB db)
    (let [store-obj (.-store ^datalevin.db.DB db)
          rev [(:max-tx db) (:max-eid db)]]
      (when store-obj
        (or (find-cache-entry snapshot-caches store-obj rev)
            (locking snapshot-caches
              (or (find-cache-entry snapshot-caches store-obj rev)
                  (let [fresh {:store store-obj
                               :rev rev
                               :queries (ConcurrentHashMap.)
                               :pulls (ConcurrentHashMap.)}]
                    (swap! snapshot-caches
                           (fn [entries]
                             (let [kept (filterv #(not (and (identical? store-obj (:store %))
                                                            (= rev (:rev %))))
                                                 entries)
                                   updated (conj kept fresh)]
                               (if (> (count updated) max-snapshot-caches)
                                 (subvec updated (- (count updated) max-snapshot-caches))
                                 updated))))
                    fresh))))))))

(defn- canonical-snapshot-cache [db]
  (when (instance? datalevin.db.DB db)
    (let [store-obj (.-store ^datalevin.db.DB db)
          rev (store/canonical-version db)]
      (when store-obj
        (or (find-cache-entry canonical-caches store-obj rev)
            (locking canonical-caches
              (or (find-cache-entry canonical-caches store-obj rev)
                  (let [fresh {:store store-obj
                               :rev rev
                               :symbol-records (ConcurrentHashMap.)
                               :field-tokens (ConcurrentHashMap.)
                               :aggregates-by-owner (ConcurrentHashMap.)
                               :graph-revision-lock (Object.)
                               :graph-revision (atom nil)
                               :corpus-stats-lock (Object.)
                               :corpus-stats (atom nil)}]
                    (swap! canonical-caches
                           (fn [entries]
                             (let [kept (filterv #(not (and (identical? store-obj (:store %))
                                                            (= rev (:rev %))))
                                                 entries)
                                   updated (conj kept fresh)]
                               (if (> (count updated) max-snapshot-caches)
                                 (subvec updated (- (count updated) max-snapshot-caches))
                                 updated))))
                    fresh))))))))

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
    (into (sorted-map)
          (map (fn [[value count]] [value count]))
          (prepared-q db '[:find ?value (count ?entity)
                           :in $ ?attribute
                           :where [?entity ?attribute ?value]]
                      attribute))))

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

(defn files-by-path [db]
  (if (satisfies? OverlayReadable db)
    (-files-by-path db)
    (let [semantic (into {}
                         (d/q '[:find ?id ?semantic
                                :where
                                [?file :file/id ?id]
                                [?file :file/semantic-hash ?semantic]]
                              db))]
      (into {}
            (map (fn [[path id hash]]
                   [path {:id id :hash hash
                          :semantic-hash (get semantic id "")}]))
            (d/q '[:find ?path ?id ?hash
                   :where
                   [?file :file/path ?path]
                   [?file :file/id ?id]
                   [?file :file/content-hash ?hash]]
                 db)))))

(defn file-hashes [db]
  (if (satisfies? OverlayReadable db)
    (-file-hashes db)
    (into (sorted-map)
          (d/q '[:find ?id ?hash
                 :where
                 [?file :file/id ?id]
                 [?file :file/content-hash ?hash]]
               db))))

(defn file-path [db file-id]
  (if (satisfies? OverlayReadable db)
    (-file-path db file-id)
    (prepared-q db '[:find ?path .
                     :in $ ?id
                     :where
                     [?file :file/id ?id]
                     [?file :file/path ?path]]
                file-id)))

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

(defn adjacent-exact
  "Return a bounded exact-edge frontier over symbol and topic IDs using
  batched prepared Datalog queries instead of per-entity navigation."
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
            (let [topic-frontiers (filterv #(str/starts-with? (str %) "topic:") ids)
                  sym-frontiers (filterv #(not (str/starts-with? (str %) "topic:")) ids)
                  out-rows
                  (when (and (directions :outgoing) (seq sym-frontiers))
                    (map (fn [[eid kind from-id to-sym to-top evidence line]]
                           (let [topic? (seq to-top)]
                             {:edge-id eid
                              :kind kind
                              :from from-id
                              :to (if topic? to-top to-sym)
                              :direction :outgoing
                              :from-type :symbol
                              :to-type (if topic? :topic :symbol)
                              :evidence evidence
                              :line line}))
                         (prepared-q
                          db
                          '[:find ?edge-id ?k ?from-id ?to-sym ?to-top ?evidence ?line
                            :in $ [?from-id ...] ?kinds
                            :where
                            [?from :symbol/id ?from-id]
                            [?edge :edge/from ?from]
                            [?edge :edge/resolution :resolution/exact]
                            [?edge :edge/kind ?k]
                            [(contains? ?kinds ?k)]
                            [?edge :edge/to ?to]
                            [(get-else $ ?to :symbol/id "") ?to-sym]
                            [(get-else $ ?to :topic/id "") ?to-top]
                            [?edge :edge/id ?edge-id]
                            [?edge :edge/evidence ?evidence]
                            [(get-else $ ?edge :source/start-line 1) ?line]]
                          sym-frontiers kinds)))
                  in-sym-rows
                  (when (and (directions :incoming) (seq sym-frontiers))
                    (map (fn [[eid kind from-id to-id evidence line]]
                           {:edge-id eid
                            :kind kind
                            :from from-id
                            :to to-id
                            :direction :incoming
                            :from-type :symbol
                            :to-type :symbol
                            :evidence evidence
                            :line line})
                         (prepared-q
                          db
                          '[:find ?edge-id ?k ?from-id ?to-id ?evidence ?line
                            :in $ [?to-id ...] ?kinds
                            :where
                            [?to :symbol/id ?to-id]
                            [?edge :edge/to ?to]
                            [?edge :edge/resolution :resolution/exact]
                            [?edge :edge/kind ?k]
                            [(contains? ?kinds ?k)]
                            [?edge :edge/from ?from]
                            [?from :symbol/id ?from-id]
                            [?edge :edge/id ?edge-id]
                            [?edge :edge/evidence ?evidence]
                            [(get-else $ ?edge :source/start-line 1) ?line]]
                          sym-frontiers kinds)))
                  in-topic-rows
                  (when (and (directions :incoming) (seq topic-frontiers))
                    (map (fn [[eid kind from-id to-id evidence line]]
                           {:edge-id eid
                            :kind kind
                            :from from-id
                            :to to-id
                            :direction :incoming
                            :from-type :symbol
                            :to-type :topic
                            :evidence evidence
                            :line line})
                         (prepared-q
                          db
                          '[:find ?edge-id ?k ?from-id ?to-id ?evidence ?line
                            :in $ [?to-id ...] ?kinds
                            :where
                            [?to :topic/id ?to-id]
                            [?edge :edge/to ?to]
                            [?edge :edge/resolution :resolution/exact]
                            [?edge :edge/kind ?k]
                            [(contains? ?kinds ?k)]
                            [?edge :edge/from ?from]
                            [?from :symbol/id ?from-id]
                            [?edge :edge/id ?edge-id]
                            [?edge :edge/evidence ?evidence]
                            [(get-else $ ?edge :source/start-line 1) ?line]]
                          topic-frontiers kinds)))]
              (->> (concat out-rows in-sym-rows in-topic-rows)
                   (filter #(seq (:to %)))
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
                [?effect :effect/detail ?detail]
                [?effect :effect/confidence ?confidence]
                [?symbol :symbol/file ?file]
                [?file :file/path ?path]
                [?effect :source/start-line ?line]]
              ids)
             (map (fn [[kind symbol-id detail confidence file line]]
                    {:kind kind :symbol-id symbol-id :detail detail
                     :confidence confidence :file file :line line}))
             (sort-by (juxt :symbol-id :line :kind))
             vec)))))

(defn production-caller-counts
  "Return {symbol-id distinct-production-caller-count} for exact calls and
  macro invocations originating from production source files."
  [db symbol-ids]
  (if (satisfies? OverlayReadable db)
    (-production-caller-counts db symbol-ids)
    (if-not (seq symbol-ids)
      {}
      (->> (prepared-q
            db
            '[:find ?to-id ?from-id ?from-path
              :in $ [?to-id ...]
              :where
              [?to :symbol/id ?to-id]
              [?edge :edge/to ?to]
              [?edge :edge/kind ?k]
              [(contains? #{:edge.kind/calls :edge.kind/macro-invokes} ?k)]
              [?edge :edge/from ?from]
              [?from :symbol/id ?from-id]
              [?from :symbol/file ?ff]
              [?ff :file/path ?from-path]]
            (vec (distinct symbol-ids)))
           (keep (fn [[to-id from-id from-path]]
                   (when (= :production (source-role/classify from-path))
                     [to-id from-id])))
           (group-by first)
           (into {}
                 (map (fn [[to-id pairs]]
                        [to-id (count (distinct (map second pairs)))])))))))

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
                [?symbol :source/start-line ?line]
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
    (->> (d/q '[:find ?id ?qualified ?path ?line
                :in $ ?kinds
                :where
                [?symbol :symbol/id ?id]
                [?symbol :symbol/qualified-name ?qualified]
                [?symbol :symbol/kind ?kind]
                [(contains? ?kinds ?kind)]
                [?symbol :symbol/file ?file]
                [?file :file/path ?path]
                [?symbol :source/start-line ?line]
                (not-join [?symbol]
                          [?edge :edge/to ?symbol]
                          [?edge :edge/kind :edge.kind/calls])
                :order-by [?qualified :asc]
                :limit 20]
              db #{:symbol.kind/function :symbol.kind/method})
         (mapv (fn [[id qualified file line]]
                 {:id id :qualified-name qualified :file file :line line})))))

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
                [?effect :source/start-line ?line]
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

(defn semantic-counts [db provider]
  (let [agg-count (long (d/count-datoms db nil :entity/type :entity.type/aggregate))
        mem-count (long (d/count-datoms db nil :entity/type :entity.type/membership))
        desired (long (d/count-datoms db nil :symbol/indexable? true))
        indexed-current
        (or (d/q '[:find (count ?record) .
                   :in $ ?provider
                   :where
                   [?record :semantic.indexed/provider ?provider]
                   [?record :semantic.indexed/symbol-id ?symbol-id]
                   [?symbol :symbol/id ?symbol-id]
                   [?symbol :symbol/indexable? true]]
                 db provider)
            0)
        indexed (long (d/count-datoms db nil :semantic.indexed/provider provider))
        status-rows
        (d/q '[:find ?status (count ?job) (min ?updated)
               :in $ ?provider
               :where
               [?job :semantic.job/provider ?provider]
               [?job :semantic.job/status ?status]
               [?job :semantic.job/updated-at ?updated]]
             db provider)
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
                 db provider)
            0)
        dirty (long (d/count-datoms db nil :semantic.dirty/provider provider))]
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
      :memberships mem-count}}))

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

(defn symbol-at-point [db file-path line column]
  (->> (d/q '[:find ?id ?name ?qualified ?sl ?sc ?el ?ec
              :in $ ?path ?line ?column
              :where
              [?file :file/path ?path]
              [?symbol :symbol/file ?file]
              [?symbol :symbol/id ?id]
              [?symbol :symbol/name ?name]
              [?symbol :symbol/qualified-name ?qualified]
              [?symbol :source/start-line ?sl]
              [?symbol :source/start-column ?sc]
              [?symbol :source/end-line ?el]
              [?symbol :source/end-column ?ec]
              [(<= ?sl ?line)]
              [(>= ?el ?line)]]
            db file-path line column)
       (filter (fn [[_ _ _ sl sc el ec]]
                 (and (not (neg? (compare [line column] [sl sc])))
                      (not (pos? (compare [line column] [el ec]))))))
       (sort-by (fn [[_ _ _ sl _ el _]]
                  (- (* 1000000 el) sl)))
       first
       ((fn [row]
          (when row
            (let [[id name qualified] row]
              {:symbol-id id :name name :qualified-name qualified}))))))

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
                      (let [stats (lexical/build-corpus-stats (all-lexical-symbols db))]
                        (reset! stats-atom stats)
                        (when-let [gcache (:corpus-stats-cache graph)]
                          (reset! gcache {:rev (:rev cache) :stats stats}))
                        stats)))))
          (let [cache (:corpus-stats-cache graph)
                rev (or (store/canonical-version db) [(:max-tx db) (:max-eid db)])
                cached (when cache @cache)]
            (if (and cached (= rev (:rev cached)))
              (:stats cached)
              (let [stats (lexical/build-corpus-stats (all-lexical-symbols db))]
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
