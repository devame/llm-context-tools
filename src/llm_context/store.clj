(ns llm-context.store
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [datalevin.core :as d]
            [datalevin.db]
            [datalevin.interface :as dl-iface]
            [datalevin.storage]
            [llm-context.lexical :as lexical]
            [llm-context.model.schema :as schema])
  (:import [java.io Closeable]
           [java.nio.file AtomicMoveNotSupportedException Files LinkOption Path
            StandardCopyOption]
           [java.util.concurrent ConcurrentHashMap]
           [java.util.function Function]))

(defprotocol GraphStore
  (database [store] "Return an immutable database value for querying.")
  (semantic-connection [store]
    "Return the Datalevin connection storing operational semantic state.")
  (semantic-database [store]
    "Return an immutable operational semantic database value for querying.")
  (transact! [store entities] "Validate and transact canonical graph entities.")
  (replace-all! [store entities] [store entities options]
    "Replace the complete graph in bounded, dependency-ordered transactions.")
  (replace-file! [store file entities]
    "Atomically replace one file and every graph fact owned by it.")
  (replace-file-and-mark! [store file entities dirty-markers]
    "Atomically replace one file and assert semantic dirty markers.")
  (delete-file! [store file-id]
    "Atomically retract a file and every graph fact connected to its symbols.")
  (delete-file-and-mark! [store file-id dirty-markers]
    "Atomically retract one file and assert semantic dirty markers.")
  (prune-orphan-topics! [store]
    "Retract project-global topics that no exact edge references.")
  (query [store query-form inputs] "Run a Datalog query against the store."))

(defn- entity-identity [entity]
  (cond
    (:file/id entity) [:file/id (:file/id entity)]
    (:symbol/id entity) [:symbol/id (:symbol/id entity)]
    (:topic/id entity) [:topic/id (:topic/id entity)]
    (:edge/id entity) [:edge/id (:edge/id entity)]
    (:reference/id entity) [:reference/id (:reference/id entity)]
    (:effect/id entity) [:effect/id (:effect/id entity)]
    (:aggregate/id entity) [:aggregate/id (:aggregate/id entity)]
    (:membership/id entity) [:membership/id (:membership/id entity)]))

(def ^:private canonical-identity-attributes
  [:file/id :symbol/id :topic/id :edge/id :reference/id :effect/id
   :aggregate/id :membership/id])

(def ^:private identity-pull
  (into [:db/id] canonical-identity-attributes))

(def ^:private reference-attributes
  (->> schema/datalevin-schema
       (keep (fn [[attribute definition]]
               (when (= :db.type/ref (:db/valueType definition))
                 attribute)))
       set))

(def ^:private max-canonical-tx-history 64)

(def ^:private ^ConcurrentHashMap canonical-versions
  (ConcurrentHashMap.))

(def ^:private ^ConcurrentHashMap close-hooks
  (ConcurrentHashMap.))

(defn register-close-hook!
  "Register a callback `(f store-obj)` invoked when a DatalevinStore closes."
  [k f]
  (.put close-hooks k f))

(defn- db-store-obj [target]
  (cond
    (nil? target) nil
    (instance? datalevin.db.DB target) (.-store ^datalevin.db.DB target)
    (satisfies? GraphStore target) (db-store-obj (database target))
    (d/conn? target) (db-store-obj (d/db target))
    (instance? clojure.lang.IDeref target) (db-store-obj @target)
    :else target))

(defn- current-db [target]
  (cond
    (nil? target) nil
    (instance? datalevin.db.DB target) target
    (satisfies? GraphStore target) (database target)
    (d/conn? target) (d/db target)
    (instance? clojure.lang.IDeref target) (current-db @target)
    :else nil))

(defn register-store-version!
  "Ensure an MVCC-safe canonical-graph version tracker exists for `connection`."
  [connection]
  (let [db (d/db connection)]
    (when-let [store-obj (db-store-obj db)]
      (let [init-tx (long (or (:max-tx db) 0))]
        (.computeIfAbsent
         canonical-versions
         store-obj
         (reify Function
           (apply [_ _]
             (atom {:txs [init-tx] :in-flight 0}))))))))

(defn- push-canonical-tx [txs tx]
  (let [tx (long tx)]
    (if (= tx (long (peek txs)))
      txs
      (let [v (conj txs tx)]
        (if (> (count v) max-canonical-tx-history)
          (subvec v (- (count v) max-canonical-tx-history))
          v)))))

(defn with-canonical-write!
  "Bracket a canonical write on `target` so concurrent readers never share a
  canonical cache key while a canonical mutation is in flight, and record the
  committed canonical `max-tx` upon completion."
  [target f]
  (let [db0 (current-db target)
        store-obj (db-store-obj db0)
        tracker (when store-obj
                  (.get canonical-versions store-obj))]
    (when tracker
      (swap! tracker update :in-flight (fnil inc 0)))
    (try
      (f)
      (finally
        (when tracker
          (let [tx (long (or (:max-tx (current-db target))
                             (:max-tx db0)
                             0))]
            (swap! tracker
                   (fn [state]
                     {:txs (push-canonical-tx (:txs state) tx)
                      :in-flight (max 0 (dec (long (:in-flight state 0))))}))))))))

(defn canonical-version
  "Return the latest canonical `max-tx` at or before `db`'s `max-tx`, falling
  back to `[max-tx max-eid]` while a canonical write is in flight or when `db`
  is unregistered or older than retained canonical history."
  [db]
  (when (instance? datalevin.db.DB db)
    (let [store-obj (.-store ^datalevin.db.DB db)
          tracker (when store-obj
                    (.get canonical-versions store-obj))]
      (if-not tracker
        [(:max-tx db) (:max-eid db)]
        (let [{:keys [txs in-flight]} @tracker
              db-tx (long (or (:max-tx db) 0))]
          (if (pos? (long in-flight))
            [(:max-tx db) (:max-eid db)]
            (or (loop [i (dec (count txs))]
                  (when (>= i 0)
                    (let [c-tx (long (nth txs i))]
                      (if (<= c-tx db-tx)
                        c-tx
                        (recur (dec i))))))
                [(:max-tx db) (:max-eid db)])))))))

(defn- existing-identity-eids
  "Resolve a set of canonical identities via O(1) lookup-ref point lookups."
  [db identities]
  (reduce
   (fn [result [attribute value :as ident]]
     (if-let [eid (d/entid db [attribute value])]
       (assoc result ident eid)
       result))
   {}
   identities))

(defn- canonical-identity-index
  "Scan Datalevin's AVE indexes once and detach canonical identities from the
  immutable database value. Full replacement can reuse this ordinary map
  across batches without pinning LMDB reader pages or repeating Datalog query
  setup for every batch."
  [db]
  (reduce
   (fn [result attribute]
     (reduce (fn [index datom]
               (assoc index [attribute (:v datom)] (:e datom)))
             result
             (d/datoms db :ave attribute)))
   {}
   canonical-identity-attributes))

(defn- dependency-order
  "Put every referenced entity before entities that point at it. Datalevin can
  resolve forward temp IDs, but doing that repeatedly in a large transaction
  is pathologically expensive. Stable sorting preserves source order within a
  dependency layer."
  [entities]
  (sort-by (fn [entity]
             (case (:entity/type entity)
               :entity.type/file 0
               :entity.type/symbol 1
               :entity.type/topic 2
               :entity.type/aggregate 2
               :entity.type/membership 3
               :entity.type/edge 3
               :entity.type/reference 3
               :entity.type/effect 4
               4))
           entities))

(defn- validate-identities! [entities]
  (let [identities (map entity-identity entities)
        duplicates (->> identities frequencies
                        (keep (fn [[identity count]]
                                (when (> count 1) identity)))
                        vec)]
    (when (seq duplicates)
      (throw (ex-info "Duplicate canonical entity identities in transaction"
                      {:duplicates duplicates})))))

(defn- existing-identities [db attribute ids]
  (if-not (seq ids)
    #{}
    (into #{} (filter #(some? (d/entid db [attribute %]))) ids)))

(defn- relationship-requirements [entities]
  {:files (set (keep (fn [entity]
                       (case (:entity/type entity)
                         :entity.type/symbol (:symbol/file entity)
                         :entity.type/aggregate (:aggregate/file entity)
                         nil))
                     entities))
   :symbols
   (set
    (keep
     identity
     (mapcat
      (fn [entity]
        (case (:entity/type entity)
          :entity.type/edge [(:edge/from entity)
                             (when (str/starts-with? (:edge/to entity) "symbol:")
                               (:edge/to entity))]
          :entity.type/reference [(:reference/symbol entity)]
          :entity.type/effect [(:effect/symbol entity)]
          :entity.type/aggregate [(:aggregate/owner entity)]
          []))
      entities)))
   :topics
   (set (keep (fn [entity]
                (when (and (= :entity.type/edge (:entity/type entity))
                           (str/starts-with? (:edge/to entity) "topic:"))
                  (:edge/to entity)))
              entities))
   :aggregates
   (set
    (keep identity
          (mapcat
           (fn [entity]
             (case (:entity/type entity)
               :entity.type/aggregate [(:aggregate/id entity)]
               :entity.type/membership [(:membership/aggregate entity)]
               []))
           entities)))})

(defn- asserted-identities [entities attribute]
  (set (keep attribute entities)))

(defn- validate-relationships!
  ([db entities replace-all?]
   (validate-relationships! db entities replace-all? #{}))
  ([db entities replace-all? unavailable-symbols]
   (let [{:keys [files symbols topics aggregates]}
         (relationship-requirements entities)
         asserted-files (asserted-identities entities :file/id)
         asserted-symbols (asserted-identities entities :symbol/id)
         asserted-topics (asserted-identities entities :topic/id)
         asserted-aggregates (asserted-identities entities :aggregate/id)
         available-files
         (if replace-all?
           asserted-files
           (into asserted-files (existing-identities db :file/id files)))
         available-symbols
         (if replace-all?
           asserted-symbols
           (into asserted-symbols
                 (remove unavailable-symbols
                         (existing-identities db :symbol/id symbols))))
         available-topics
         (if replace-all?
           asserted-topics
           (into asserted-topics (existing-identities db :topic/id topics)))
         available-aggregates
         (if replace-all?
           asserted-aggregates
           (into asserted-aggregates
                 (existing-identities db :aggregate/id aggregates)))
         missing {:symbol-files (vec (sort (remove available-files files)))
                  :edge-or-fact-symbols
                  (vec (sort (remove available-symbols symbols)))
                  :edge-topics (vec (sort (remove available-topics topics)))
                  :membership-aggregates
                  (vec (sort (remove available-aggregates aggregates)))}
         missing (into {} (filter (comp seq val)) missing)]
     (when (seq missing)
       (throw
        (ex-info "Canonical graph relationships refer to missing owners or targets"
                 {:missing-relationships missing}))))))

(defn- validate-file-ownership!
  "A file-scoped replacement may point to project-global targets, but every
  asserted symbol and every source-owned fact must belong to the file being
  replaced. Otherwise later file deletion could not retract facts reliably."
  [file entities]
  (let [file-id (:file/id file)
        symbol-ids (set (keep :symbol/id entities))
        aggregate-ids (set (keep :aggregate/id entities))
        foreign-symbols
        (->> entities
             (keep (fn [entity]
                     (when (and (= :entity.type/symbol (:entity/type entity))
                                (not= file-id (:symbol/file entity)))
                       (:symbol/id entity))))
             sort vec)
        foreign-facts
        (->> entities
             (keep
              (fn [entity]
                (let [owner
                      (case (:entity/type entity)
                        :entity.type/edge (:edge/from entity)
                        :entity.type/reference (:reference/symbol entity)
                        :entity.type/effect (:effect/symbol entity)
                        :entity.type/aggregate (:aggregate/owner entity)
                        nil)]
                  (cond
                    (and owner (not (contains? symbol-ids owner)))
                    (entity-identity entity)

                    (and (= :entity.type/membership (:entity/type entity))
                         (not (contains? aggregate-ids
                                         (:membership/aggregate entity))))
                    (entity-identity entity)))))
             (sort-by pr-str)
             vec)]
    (when (or (seq foreign-symbols) (seq foreign-facts))
      (throw
       (ex-info "File replacement contains facts owned by another file"
                {:file-id file-id
                 :foreign-symbols foreign-symbols
                 :foreign-facts foreign-facts})))))

(defn validate-replacement!
  "Preflight a complete canonical snapshot without changing Datalevin. Full
  analysis calls this before clearing versioned semantic operational state."
  [store entities]
  (doseq [entity entities]
    (schema/validate-entity! entity))
  (validate-identities! entities)
  (validate-relationships! (database store) entities true)
  entities)

(defn- entities->tx*
  "Internal transaction builder. When `prederived?` is true, entities have
  already been validated, enriched with derived attributes, and dependency
  ordered."
  ([db entities force-new prederived?]
   (let [identities (remove force-new (map entity-identity entities))]
     (entities->tx* db entities force-new
                    (existing-identity-eids db identities) prederived?)))
  ([db entities force-new existing-eids prederived?]
   (let [entities (if prederived?
                    (vec entities)
                    (let [derived (->> entities
                                       (map schema/with-derived-attributes)
                                       dependency-order
                                       vec)]
                      (validate-identities! derived)
                      derived))
         identities (mapv entity-identity entities)
         db-ids (into {}
                      (map-indexed
                       (fn [index ident]
                         [ident (or (when-not (contains? force-new ident)
                                      (get existing-eids ident))
                                    (- (inc index)))])
                       identities))
         ref (fn [attribute value]
               (or (get db-ids [attribute value]) [attribute value]))]
     (mapv
      (fn [entity]
        (cond-> (assoc entity :db/id (get db-ids (entity-identity entity)))
          (:symbol/file entity) (update :symbol/file #(ref :file/id %))
          (:edge/from entity) (update :edge/from #(ref :symbol/id %))
          (:edge/to entity)
          (update :edge/to
                  #(ref (if (str/starts-with? % "topic:")
                          :topic/id :symbol/id) %))
          (:reference/symbol entity)
          (update :reference/symbol #(ref :symbol/id %))
          (:effect/symbol entity) (update :effect/symbol #(ref :symbol/id %))
          (:aggregate/owner entity)
          (update :aggregate/owner #(ref :symbol/id %))
          (:aggregate/file entity)
          (update :aggregate/file #(ref :file/id %))
          (:membership/aggregate entity)
          (update :membership/aggregate #(ref :aggregate/id %))))
      entities))))

(defn- entities->tx
  "Assign explicit entity/temp IDs so references within one transaction never
  create partial lookup-ref placeholders. Identities in force-new are recreated
  after retractEntity rather than reused in the same transaction."
  ([db entities force-new]
   (entities->tx* db entities force-new false))
  ([db entities force-new existing-eids]
   (entities->tx* db entities force-new existing-eids false)))

(defn- backfill-symbol-search-index!
  "Populate derived full-text (including index-time stems, file paths, and
  identifier search text) for older databases. Batching over pulled entities
  works cleanly even when wide text attributes use `:db/noindex true`."
  [connection]
  (let [db (d/db connection)
        current-version
        (when-let [eid (d/entid db [:llm-context/meta-key "search-index"])]
          (:llm-context/search-schema-version
           (d/pull db [:llm-context/search-schema-version] eid)))
        target-version schema/search-schema-version]
    (when (or (nil? current-version) (< (long current-version) target-version))
      (let [eids (vec (d/q '[:find [?symbol ...]
                             :where [?symbol :symbol/id _]]
                           db))
            upgrade-text? (or (nil? current-version) (< (long current-version) 3))
            upgrade-name-text? (or (nil? current-version) (< (long current-version) 4))
            pull-pattern [:db/id
                          :symbol/name
                          :symbol/qualified-name
                          :symbol/signature
                          :symbol/doc
                          :symbol/literals
                          :symbol/body-terms
                          :symbol/search-text
                          :symbol/name-search-text
                          {:symbol/file [:file/path]}]]
        (doseq [eid-batch (partition-all 100 eids)]
          (let [pulled (d/pull-many db pull-pattern (vec eid-batch))
                tx (keep
                    (fn [m]
                      (let [source {:symbol/name (:symbol/name m)
                                    :symbol/qualified-name (:symbol/qualified-name m)
                                    :symbol/file (get-in m [:symbol/file :file/path])
                                    :symbol/signature (:symbol/signature m)
                                    :symbol/doc (:symbol/doc m)
                                    :symbol/literals (:symbol/literals m)
                                    :symbol/body-terms (:symbol/body-terms m)}
                            entity (cond-> {:db/id (:db/id m)}
                                     (or upgrade-text? (not (:symbol/search-text m)))
                                     (assoc :symbol/search-text
                                            (schema/symbol-search-text source))
                                     (or upgrade-name-text? (not (:symbol/name-search-text m)))
                                     (assoc :symbol/name-search-text
                                            (schema/symbol-name-search-text source)))]
                        (when (< 1 (count entity)) entity)))
                    pulled)]
            (when (seq tx)
              (d/transact! connection (vec tx)))))
        (d/transact! connection
                     [{:llm-context/meta-key "search-index"
                       :llm-context/search-schema-version target-version}])))))

(def graph-metadata-key "analysis-format")
(def ^:private graph-update-analyzer-name "update-in-progress")
(def replacement-strategy "identity-convergence-v1")

(defn graph-metadata
  "Return the persisted analyzer/graph compatibility contract, or nil before
  the first format-aware full analysis."
  [store]
  (let [db (database store)]
    (when-let [eid (d/entid db [:llm-context/meta-key graph-metadata-key])]
      (d/pull db '[*] eid))))

(defn graph-state
  "Classify generated graph state without preventing a full rebuild from
  opening an older database."
  [store]
  (let [db (database store)
        files? (pos? (long (d/count-datoms db nil :file/id nil)))
        metadata (when-let [eid (d/entid db [:llm-context/meta-key graph-metadata-key])]
                   (d/pull db '[*] eid))]
    (cond
      (= graph-update-analyzer-name
         (:llm-context/analyzer-name metadata)) :unavailable
      (not files?) :empty
      (= schema/graph-format-version
         (:llm-context/graph-format metadata)) :ready
      :else :incompatible)))

(defn assert-query-compatible!
  "Refuse graph reads when derived state predates the current evidence
  contract. Full analysis intentionally does not call this function."
  [store]
  (case (graph-state store)
    :incompatible
    (throw
     (ex-info
      (str "This project graph uses an incompatible format. "
           "Run `llm-context analyze --full` from the project root to rebuild it.")
      {:exit-code 2
       :type :graph/rebuild-required
       :required-format schema/graph-format-version
       :metadata (graph-metadata store)}))
    :unavailable
    (throw
     (ex-info
      (str "The previous full analysis did not finish activating its graph. "
           "Run `llm-context analyze --full` from the project root to recover.")
      {:exit-code 2
       :type :graph/update-incomplete
       :required-format schema/graph-format-version
       :metadata (graph-metadata store)}))
    nil)
  store)

(defn begin-full-replacement!
  "Persist an unavailable marker before the first mutation of a multi-
  transaction full replacement. A process interruption therefore leaves an
  explicit recovery state instead of advertising whatever batches happened
  to commit as a queryable graph."
  [store]
  (with-canonical-write!
   (:connection store)
   #(d/transact!
     (:connection store)
     [{:llm-context/meta-key graph-metadata-key
       :llm-context/graph-format schema/graph-format-version
       :llm-context/analyzer-name graph-update-analyzer-name
       :llm-context/replacement-strategy replacement-strategy}])))

(defn write-graph-metadata!
  [store {:keys [analyzer-name analyzer-version janet-catalog-version
                 analyzer-configuration-fingerprint
                 semantic-fingerprint-version semantic-document-version
                 semantic-index-name]}]
  (with-canonical-write!
   (:connection store)
   #(d/transact!
     (:connection store)
     [(cond-> {:llm-context/meta-key graph-metadata-key
               :llm-context/graph-format schema/graph-format-version
               :llm-context/analyzer-name analyzer-name
               :llm-context/replacement-strategy replacement-strategy
               :llm-context/analyzer-version analyzer-version
               :llm-context/janet-catalog-version janet-catalog-version
               :llm-context/semantic-document-version semantic-document-version
               :llm-context/semantic-index-name semantic-index-name}
        semantic-fingerprint-version
        (assoc :llm-context/semantic-fingerprint-version
               semantic-fingerprint-version)
        analyzer-configuration-fingerprint
        (assoc :llm-context/analyzer-configuration-fingerprint
               analyzer-configuration-fingerprint))])))

(defn update-semantic-index-name!
  "Update only :llm-context/semantic-index-name on the analysis-format metadata
  entity without modifying any other compatibility attributes."
  [store index-name]
  (when (and (string? index-name) (seq index-name) (graph-metadata store))
    (with-canonical-write!
     (:connection store)
     #(d/transact!
       (:connection store)
       [{:llm-context/meta-key graph-metadata-key
         :llm-context/semantic-index-name index-name}]))
    index-name))

(defn reset-semantic-state!
  "Remove queue, indexed-record, dirty-marker, and watermark entities before
  rebuilding a versioned semantic index. Canonical graph facts are untouched."
  [store]
  (let [sem-conn (semantic-connection store)
        sem-db (d/db sem-conn)]
    (reduce
     (fn [removed identity-attribute]
       ;; Identity attributes are unique and indexed. Traverse the AVE index
       ;; directly so reset cost is proportional to semantic operational state,
       ;; independent of Datalog planning and canonical graph cardinality.
       (let [eids (mapv :e (d/datoms sem-db :ave identity-attribute))]
         (doseq [batch (partition-all 1000 eids)]
           (d/transact! sem-conn
                        (mapv (fn [eid] [:db/retractEntity eid]) batch)))
         (+ removed (count eids))))
     0
     [:semantic.dirty/id :semantic.job/id
      :semantic.indexed/id :semantic.watermark/id])))

(defn- file-retraction-plan [db file-id]
  (let [symbols (d/q '[:find [?symbol ...]
                       :in $ ?file-id
                       :where
                       [?file :file/id ?file-id]
                       [?symbol :symbol/file ?file]]
                     db file-id)
        from-edges (if (seq symbols)
                     (d/q '[:find [?edge ...]
                            :in $ [?symbol ...]
                            :where [?edge :edge/from ?symbol]]
                          db symbols)
                     [])
        inbound (if (seq symbols)
                  (d/q '[:find ?edge ?symbol
                         :in $ [?symbol ...]
                         :where [?edge :edge/to ?symbol]]
                       db symbols)
                  #{})
        effects (if (seq symbols)
                  (d/q '[:find [?effect ...]
                         :in $ [?symbol ...]
                         :where [?effect :effect/symbol ?symbol]]
                       db symbols)
                  [])
        references (if (seq symbols)
                     (d/q '[:find [?reference ...]
                            :in $ [?symbol ...]
                            :where
                            [?reference :reference/symbol ?symbol]]
                          db symbols)
                     [])
        aggregates (d/q '[:find [?aggregate ...]
                          :in $ ?file-id
                          :where
                          [?file :file/id ?file-id]
                          [?aggregate :aggregate/file ?file]]
                        db file-id)
        memberships (if (seq aggregates)
                      (d/q '[:find [?membership ...]
                             :in $ [?aggregate ...]
                             :where
                             [?membership :membership/aggregate ?aggregate]]
                           db aggregates)
                      [])
        owned (set (concat from-edges references effects memberships
                           aggregates symbols))]
    {:owned owned
     :inbound (remove #(contains? owned (first %)) inbound)
     :symbols symbols}))

(defn- file-eid [db file-id]
  (d/entid db [:file/id file-id]))

(defn- dirty-marker-tx [db markers]
  (let [ids (vec (keep :semantic.dirty/id markers))
        existing
        (if (seq ids)
          (let [eids (keep #(d/entid db [:semantic.dirty/id %]) ids)]
            (into {}
                  (map (fn [entity]
                         [(:semantic.dirty/id entity) entity]))
                  (if (seq eids) (d/pull-many db '[*] (vec eids)) [])))
          {})]
    (mapcat
     (fn [marker]
       (let [current (get existing (:semantic.dirty/id marker))
             old-hash (:semantic.dirty/file-hash current)]
         (cond-> []
           (and old-hash (nil? (:semantic.dirty/file-hash marker)))
           (conj [:db/retract (:db/id current)
                  :semantic.dirty/file-hash old-hash])

           true
           (conj marker))))
     markers)))

(defn- pulled-reference-eid [value]
  (if (and (map? value) (contains? value :db/id))
    (:db/id value)
    value))

(defn- pulled-value-datoms [attribute value]
  [[attribute (if (contains? reference-attributes attribute)
                (pulled-reference-eid value)
                value)]])

(defn- attributes-by-eid
  "Read complete entities through Datalevin's native pull path. This avoids a
  generic three-variable Datalog query for every replacement batch while
  preserving the flat datom representation used by comparison and cleanup."
  [db eids]
  (if-not (seq eids)
    {}
    (into {}
          (map (fn [entity]
                 [(:db/id entity)
                  (into []
                        (mapcat (fn [[attribute value]]
                                  (when-not (= :db/id attribute)
                                    (pulled-value-datoms attribute value))))
                        entity)]))
          (d/pull-many db '[*] (vec eids)))))

(defn- referenced-identities-by-eid
  "Resolve Datalevin reference values back to stable canonical identities.
  Comparison code can then remain independent of provider-local entity IDs."
  [db attributes]
  (let [referenced-eids
        (->> attributes
             vals
             (mapcat identity)
             (keep (fn [[attribute value]]
                     (when (contains? reference-attributes attribute)
                       value)))
             distinct
             vec)]
    (if-not (seq referenced-eids)
      {}
      (into {}
            (keep (fn [entity]
                    (when-let [[_ value :as identity]
                               (entity-identity entity)]
                      [(:db/id entity) value])))
            (d/pull-many db identity-pull referenced-eids)))))

(defn- desired-attribute-datoms
  "Represent one canonical entity as provider-independent attribute/value
  datoms."
  ([entity] (desired-attribute-datoms entity false))
  ([entity prederived?]
   (let [derived (if prederived? entity (schema/with-derived-attributes entity))]
     (into #{}
           (map (fn [[attribute value]] [attribute value]))
           derived))))

(defn- stored-attribute-datoms
  [attributes referenced-identities eid]
  (into #{}
        (map (fn [[attribute value]]
               [attribute
                (if (contains? reference-attributes attribute)
                  (get referenced-identities value ::unresolved-reference)
                  value)]))
        (get attributes eid)))

(defn- unchanged-identities
  "Return identities whose complete derived canonical datom set already
  matches storage. A missing reference identity deliberately makes comparison
  fail closed, causing a normal idempotent upsert."
  ([db entities existing-eids attributes]
   (unchanged-identities db entities existing-eids attributes false))
  ([db entities existing-eids attributes prederived?]
   (let [referenced-identities
         (referenced-identities-by-eid db attributes)]
     (into #{}
           (keep
            (fn [entity]
              (let [identity (entity-identity entity)]
                (when-let [eid (get existing-eids identity)]
                  (when (= (desired-attribute-datoms entity prederived?)
                           (stored-attribute-datoms attributes
                                                    referenced-identities eid))
                    identity)))))
           entities))))

(defn- stale-attribute-tx
  "Map upserts do not retract attributes omitted by a newer canonical entity.
  Explicitly remove those old values while retaining the entity's stable eid."
  ([entities existing-eids attributes]
   (stale-attribute-tx entities existing-eids attributes false))
  ([entities existing-eids attributes prederived?]
   (mapcat
    (fn [entity]
      (when-let [eid (get existing-eids (entity-identity entity))]
        (let [desired (if prederived? entity (schema/with-derived-attributes entity))
              desired-attributes (set (keys desired))]
          (keep (fn [[attribute value]]
                  (when-not (contains? desired-attributes attribute)
                    [:db/retract eid attribute value]))
                (get attributes eid)))))
    entities)))

(defn- transaction-value-weight [attribute value]
  (cond
    (coll? value) (max 1 (count value))
    ;; Full-text indexing expands long documents internally. Approximate that
    ;; work so a few documented symbols cannot dominate one native write.
    (and (contains? #{:symbol/search-text :symbol/name-search-text :aggregate/search-text} attribute)
         (string? value))
    (max 1 (long (Math/ceil (/ (count value) 128.0))))
    :else 1))

(defn- entity-transaction-weight
  ([entity] (entity-transaction-weight entity false))
  ([entity prederived?]
   (reduce-kv
    (fn [weight attribute value]
      (+ weight (transaction-value-weight attribute value)))
    0
    (if prederived? entity (schema/with-derived-attributes entity)))))

(defn- take-weighted-batch
  ([entities max-count max-weight]
   (take-weighted-batch entities max-count max-weight false))
  ([entities max-count max-weight prederived?]
   (loop [remaining entities
          batch []
          weight 0]
     (if-let [entity (first remaining)]
       (let [entity-weight (entity-transaction-weight entity prederived?)
             exceeds? (or (>= (count batch) max-count)
                          (and (seq batch)
                               (> (+ weight entity-weight) max-weight)))]
         (if exceeds?
           [batch remaining weight]
           (recur (next remaining) (conj batch entity)
                  (+ weight entity-weight))))
       [batch nil weight]))))

(defn- build-batch-tx
  "Build upsert datoms for `batch` using mutable `ident->eid` and `eid->ident-val`
  HashMaps so unchanged skips and cross-batch refs avoid repeated Datalog and
  pull-many roundtrips."
  [^java.util.HashMap ident->eid ^java.util.HashMap eid->ident-val
   db batch prederived?]
  (let [existing-eids
        (if (.isEmpty ident->eid)
          {}
          (persistent!
           (reduce (fn [acc entity]
                     (let [ident (entity-identity entity)]
                       (if-let [eid (.get ident->eid ident)]
                         (assoc! acc ident eid)
                         acc)))
                   (transient {})
                   batch)))
        [entities-to-write stale-attributes]
        (if (empty? existing-eids)
          [batch nil]
          (let [attributes (attributes-by-eid db (vals existing-eids))
                missing-ref-eids
                (let [missing (java.util.HashSet.)]
                  (doseq [pairs (vals attributes)
                          [attribute value] pairs
                          :when (and (contains? reference-attributes attribute)
                                     (not (.containsKey eid->ident-val value)))]
                    (.add missing value))
                  (vec missing))
                _ (when (seq missing-ref-eids)
                    (doseq [entity (d/pull-many db identity-pull missing-ref-eids)]
                      (when-let [[_ val] (entity-identity entity)]
                        (.put eid->ident-val (:db/id entity) val))))
                unchanged
                (into #{}
                      (keep
                       (fn [entity]
                         (let [identity (entity-identity entity)]
                           (when-let [eid (get existing-eids identity)]
                             (let [desired (desired-attribute-datoms entity prederived?)
                                   stored (into #{}
                                                (map (fn [[attribute value]]
                                                       [attribute
                                                        (if (contains? reference-attributes attribute)
                                                          (or (.get eid->ident-val value)
                                                              ::unresolved-reference)
                                                          value)]))
                                                (get attributes eid))]
                               (when (= desired stored)
                                 identity))))))
                      batch)
                changed (remove #(contains? unchanged (entity-identity %)) batch)]
            [changed (stale-attribute-tx changed existing-eids attributes prederived?)]))
        tempid->ident (java.util.ArrayList.)
        batch-ids (java.util.HashMap.)
        _ (loop [s (seq entities-to-write)
                 idx (int 1)]
            (when s
              (let [entity (first s)
                    ident (entity-identity entity)]
                (if-let [eid (or (get existing-eids ident)
                                 (.get ident->eid ident))]
                  (.put batch-ids ident eid)
                  (let [tid (long (- idx))]
                    (.put batch-ids ident tid)
                    (.add tempid->ident [tid ident])))
                (recur (next s) (unchecked-inc-int idx)))))
        ref (fn [attribute value]
              (let [k [attribute value]]
                (or (.get batch-ids k)
                    (.get ident->eid k)
                    k)))
        assertions
        (mapv
         (fn [entity]
           (cond-> (assoc entity :db/id (.get batch-ids (entity-identity entity)))
             (:symbol/file entity) (update :symbol/file #(ref :file/id %))
             (:edge/from entity) (update :edge/from #(ref :symbol/id %))
             (:edge/to entity)
             (update :edge/to
                     #(ref (if (str/starts-with? % "topic:")
                             :topic/id :symbol/id) %))
             (:reference/symbol entity)
             (update :reference/symbol #(ref :symbol/id %))
             (:effect/symbol entity) (update :effect/symbol #(ref :symbol/id %))
             (:aggregate/owner entity)
             (update :aggregate/owner #(ref :symbol/id %))
             (:aggregate/file entity)
             (update :aggregate/file #(ref :file/id %))
             (:membership/aggregate entity)
             (update :membership/aggregate #(ref :aggregate/id %))))
         entities-to-write)
        tx (vec (concat stale-attributes assertions))
        unchanged-count (- (count batch) (count entities-to-write))]
    [tx entities-to-write unchanged-count (vec tempid->ident)]))

(defn- transact-upsert-batches!
  ([connection entities existing-identity-index batch-size
    max-transaction-weight before-transaction on-progress]
   (transact-upsert-batches! connection entities existing-identity-index batch-size
                             max-transaction-weight before-transaction on-progress false))
  ([connection entities existing-identity-index batch-size
    max-transaction-weight before-transaction on-progress prederived?]
   (let [total (count entities)
         ident->eid (java.util.HashMap.)
         eid->ident-val (java.util.HashMap.)]
     (doseq [[ident eid] existing-identity-index]
       (.put ident->eid ident eid)
       (.put eid->ident-val eid (second ident)))
     (loop [remaining (seq entities)
            completed 0
            written 0
            skipped 0]
       (when (seq remaining)
         (let [[batch next-remaining transaction-weight]
               (take-weighted-batch remaining batch-size
                                    max-transaction-weight prederived?)
               db (d/db connection)
               [tx changed-batch batch-skipped tempid->ident]
               (build-batch-tx ident->eid eid->ident-val db batch prederived?)
               batch-written (count changed-batch)
               submitted-transaction-weight
               (when on-progress
                 (reduce + 0 (map #(entity-transaction-weight % prederived?) changed-batch)))
               next-completed (+ completed (count batch))
               next-written (+ written batch-written)
               next-skipped (+ skipped batch-skipped)]
           (when (seq tx)
             (when before-transaction
               (before-transaction {:phase :upsert
                                    :completed completed :total total
                                    :written written :skipped skipped}))
             (let [report (d/transact! connection tx)
                   tempids (:tempids report)]
               (when (seq tempids)
                 (doseq [[tid ident] tempid->ident]
                   (when-let [real-eid (get tempids tid)]
                     (.put ident->eid ident real-eid)
                     (.put eid->ident-val real-eid (second ident)))))))
           (when on-progress
             (on-progress {:phase :upsert
                           :completed next-completed :total total
                           :written next-written :skipped next-skipped
                           :transaction-submitted? (boolean (seq tx))
                           :transaction-weight submitted-transaction-weight
                           :examined-transaction-weight transaction-weight
                           :max-transaction-weight
                           max-transaction-weight}))
           (recur next-remaining next-completed next-written next-skipped)))))))

(defn- transact-stale-cleanup-batches!
  "Remove stale canonical entities as explicit datoms. Datalevin expands
  retractEntity inside one native transaction; bounding only the number of
  entities therefore does not bound LMDB dirty pages. Explicit datoms make the
  cleanup transaction size observable and avoid that native expansion path."
  [connection eids batch-size before-transaction on-progress]
  (let [total (count eids)
        ;; An entity can own many derived search grams. Keep cleanup batches
        ;; deliberately smaller than assertion batches even when callers tune
        ;; the latter for throughput.
        cleanup-batch-size (min batch-size 100)]
    (loop [remaining (seq (partition-all cleanup-batch-size eids))
           completed 0]
      (when-let [batch (first remaining)]
        (let [attributes (attributes-by-eid (d/db connection) batch)
              tx (mapcat
                  (fn [eid]
                    (map (fn [[attribute value]]
                           [:db/retract eid attribute value])
                         (get attributes eid)))
                  batch)]
          (when (seq tx)
            (when before-transaction
              (before-transaction {:phase :cleanup
                                   :completed completed :total total}))
            (d/transact! connection (vec tx))))
        (let [next-completed (+ completed (count batch))]
          (when on-progress
            (on-progress {:phase :cleanup
                          :completed next-completed :total total}))
          (recur (next remaining) next-completed))))))

(defn- replacement-snapshot [db file-id entities]
  (let [{:keys [owned inbound]} (file-retraction-plan db file-id)
        identities (mapv entity-identity entities)
        existing-eids (existing-identity-eids db identities)
        relevant-eids (set (concat owned (vals existing-eids)))
        identity-by-eid
        (if-not (seq owned)
          {}
          (into {}
                (keep (fn [entity]
                        (when-let [identity (entity-identity entity)]
                          [(:db/id entity) identity])))
                (d/pull-many db identity-pull (vec owned))))]
    {:owned owned
     :inbound inbound
     :existing-eids existing-eids
     :attributes (attributes-by-eid db relevant-eids)
     :identity-by-eid identity-by-eid}))

(defn- replacement-retraction-tx
  "Retract only file-owned identities absent from the proposed replacement.
  Retained identities are updated in place so Datalevin never sees
  retractEntity and an upsert of the same unique identity in one transaction."
  [{:keys [inbound identity-by-eid]} asserted-identities]
  (let [removed-symbol-eids
        (set
         (keep (fn [[eid identity]]
                 (when (and (= :symbol/id (first identity))
                            (not (contains? asserted-identities identity)))
                   eid))
               identity-by-eid))
        removed-owned
        (keep (fn [[eid identity]]
                (when-not (contains? asserted-identities identity)
                  eid))
              identity-by-eid)
        removed-inbound
        (keep (fn [[edge target]]
                (when (contains? removed-symbol-eids target)
                  edge))
              inbound)]
    (mapv (fn [eid] [:db/retractEntity eid])
          (distinct (concat removed-owned removed-inbound)))))

(def ^:private corpus-stats-meta-key "corpus-stats")
(def ^:private empty-corpus-stats (lexical/build-corpus-stats []))

(defn- lexical-symbol-record [path s]
  (cond-> {:id (:symbol/id s)
           :name (:symbol/name s)
           :qualified-name (:symbol/qualified-name s)
           :file (or path "")}
    (:symbol/signature s) (assoc :signature (:symbol/signature s))
    (:symbol/doc s) (assoc :doc (:symbol/doc s))
    (:symbol/literals s) (assoc :literals (:symbol/literals s))
    (:symbol/body-terms s) (assoc :body-terms (:symbol/body-terms s))))

(defn- entities->lexical-records [entities]
  (let [file-paths (into {}
                         (keep (fn [e]
                                 (when (:file/id e)
                                   [(:file/id e) (:file/path e)])))
                         entities)]
    (into []
          (keep (fn [e]
                  (when (:symbol/id e)
                    (lexical-symbol-record (get file-paths (:symbol/file e)) e))))
          entities)))

(defn- raw-persisted-corpus-stats [db]
  (when-let [eid (d/entid db [:llm-context/meta-key corpus-stats-meta-key])]
    (when-let [datom (first (d/datoms db :eav eid :llm-context/corpus-stats))]
      (:v datom))))

(defn read-persisted-corpus-stats
  "Return persisted corpus-wide lexical statistics from `db`, or nil."
  [db]
  (when-let [raw (raw-persisted-corpus-stats db)]
    (edn/read-string raw)))

(defn- attributes->lexical-record [path pairs]
  (when (seq pairs)
    (let [m (into {} pairs)]
      (when (:symbol/id m)
        (cond-> {:id (:symbol/id m)
                 :name (:symbol/name m)
                 :qualified-name (:symbol/qualified-name m)
                 :file (or path "")}
          (:symbol/signature m) (assoc :signature (:symbol/signature m))
          (:symbol/doc m) (assoc :doc (:symbol/doc m))
          (:symbol/literals m) (assoc :literals (:symbol/literals m))
          (:symbol/body-terms m) (assoc :body-terms (:symbol/body-terms m)))))))

(defn- eav-lexical-record [db path eid]
  (let [datoms (d/datoms db :eav eid)
        m (persistent!
           (reduce (fn [acc d]
                     (let [a (:a d)]
                       (case a
                         (:symbol/id :symbol/name :symbol/qualified-name
                          :symbol/signature :symbol/doc :symbol/literals
                          :symbol/body-terms)
                         (assoc! acc a (:v d))
                         acc)))
                   (transient {})
                   datoms))]
    (when (:symbol/id m)
      (lexical-symbol-record path m))))

(defn- incremental-corpus-stats-tx
  [db snapshot file entities]
  (let [persisted (read-persisted-corpus-stats db)
        empty-before? (and (nil? persisted)
                           (zero? (long (d/count-datoms db nil :file/id nil))))]
    (when (or persisted empty-before?)
      (let [base-stats (or persisted empty-corpus-stats)
            attrs-by-eid (:attributes snapshot)
            old-file-eid (get (:existing-eids snapshot) [:file/id (:file/id file)])
            old-path (or (some (fn [[a v]] (when (= :file/path a) v))
                               (get attrs-by-eid old-file-eid))
                         (:file/path file))
            old-recs (into []
                           (keep (fn [[eid ident]]
                                   (when (= :symbol/id (first ident))
                                     (attributes->lexical-record
                                      old-path (get attrs-by-eid eid)))))
                           (:identity-by-eid snapshot))
            old-stats (if (seq old-recs)
                        (lexical/build-corpus-stats old-recs)
                        empty-corpus-stats)
            new-recs (into []
                           (keep (fn [e]
                                   (when (:symbol/id e)
                                     (lexical-symbol-record (:file/path file) e))))
                           entities)
            new-stats (if (seq new-recs)
                        (lexical/build-corpus-stats new-recs)
                        empty-corpus-stats)
            merged (lexical/merge-corpus-stats base-stats old-stats new-stats)]
        [{:llm-context/meta-key corpus-stats-meta-key
          :llm-context/corpus-stats (pr-str merged)}]))))

(defn- delete-corpus-stats-tx [db file-id plan]
  (when-let [persisted (read-persisted-corpus-stats db)]
    (let [f-eid (file-eid db file-id)
          old-path (or (when f-eid
                         (some-> (first (d/datoms db :eav f-eid :file/path)) :v))
                       "")
          old-recs (into []
                         (keep #(eav-lexical-record db old-path %))
                         (:symbols plan))
          old-stats (if (seq old-recs)
                      (lexical/build-corpus-stats old-recs)
                      empty-corpus-stats)
          merged (lexical/merge-corpus-stats persisted old-stats empty-corpus-stats)]
      [{:llm-context/meta-key corpus-stats-meta-key
        :llm-context/corpus-stats (pr-str merged)}])))

(defn- file-replacement-tx
  [db file entities]
  (let [all-entities (vec (cons file entities))
        asserted-identities (set (map entity-identity all-entities))
        snapshot (replacement-snapshot db (:file/id file) all-entities)
        retractions
        (replacement-retraction-tx snapshot asserted-identities)
        stale-attributes
        (stale-attribute-tx all-entities (:existing-eids snapshot)
                            (:attributes snapshot))
        assertions (entities->tx db all-entities #{}
                                 (:existing-eids snapshot))
        stats-tx (incremental-corpus-stats-tx db snapshot file entities)]
    (vec (concat retractions stale-attributes assertions stats-tx))))

(defn with-batched-sync!
  "Temporarily enable `:nosync` on the canonical LMDB env during multi-write
  batches and flush a single `sync` at the end."
  [store f]
  (let [db (database store)
        nosync-lmdb
        (try
          (let [store-obj (db-store-obj db)]
            (when (instance? datalevin.storage.Store store-obj)
              (when-let [lmdb (.-lmdb ^datalevin.storage.Store store-obj)]
                (when-not (contains? (set (dl-iface/get-env-flags lmdb)) :nosync)
                  (dl-iface/set-env-flags lmdb [:nosync] true)
                  lmdb))))
          (catch Throwable _ nil))]
    (try
      (f)
      (finally
        (when nosync-lmdb
          (try
            (dl-iface/set-env-flags nosync-lmdb [:nosync] false)
            (dl-iface/sync nosync-lmdb 1)
            (catch Throwable _)))))))

(defrecord DatalevinStore [connection semantic-connection path]
  GraphStore
  (database [_] (d/db connection))
  (semantic-connection [_] semantic-connection)
  (semantic-database [_] (d/db semantic-connection))

  (transact! [this entities]
    (doseq [entity entities]
      (schema/validate-entity! entity))
    (validate-identities! entities)
    (validate-relationships! (d/db connection) entities false)
    (when (seq entities)
      (with-canonical-write!
       connection
       #(let [db (d/db connection)
              invalidate-stats? (some (fn [e] (or (:symbol/id e) (:file/id e))) entities)
              cs-eid (when invalidate-stats?
                       (d/entid db [:llm-context/meta-key corpus-stats-meta-key]))
              tx (cond-> (entities->tx db entities #{})
                   cs-eid (conj [:db/retractEntity cs-eid]))]
          (d/transact! connection tx)))
      (when-let [c (:corpus-stats-cache this)] (reset! c nil))))

  (replace-all! [this entities]
    (replace-all! this entities {}))

  (replace-all! [this entities {:keys [batch-size max-transaction-weight
                                       before-transaction on-progress validated?]
                                :or {batch-size 100
                                     max-transaction-weight 4000}}]
    (when-not (pos-int? batch-size)
      (throw (ex-info "Full replacement batch size must be positive"
                      {:batch-size batch-size})))
    (when-not (pos-int? max-transaction-weight)
      (throw (ex-info "Full replacement transaction weight must be positive"
                      {:max-transaction-weight max-transaction-weight})))
    (when-not validated?
      (doseq [entity entities]
        (schema/validate-entity! entity))
      (validate-identities! entities)
      (validate-relationships! (d/db connection) entities true))
    (let [derived (if (> (count entities) 256)
                    (into []
                          cat
                          (pmap #(mapv schema/with-derived-attributes %)
                                (partition-all 128 entities)))
                    (mapv schema/with-derived-attributes entities))
          ordered (vec (dependency-order derived))
          asserted-identities (set (map entity-identity ordered))
          existing-identity-index
          (canonical-identity-index (d/db connection))]
      (with-canonical-write!
       connection
       (fn []
         (with-batched-sync!
          this
          (fn []
            ;; Upsert first. This restores any identities lost by an interrupted
            ;; earlier replacement and is safe to repeat after every committed batch.
            (transact-upsert-batches! connection ordered existing-identity-index
                                      batch-size
                                      max-transaction-weight before-transaction
                                      on-progress true)
            ;; Compute removals only after the desired snapshot has landed. A retry
            ;; can therefore never mistake an as-yet-unrestored desired identity for
            ;; stale data.
            (let [stale (keep (fn [[identity eid]]
                                (when-not (contains? asserted-identities identity)
                                  eid))
                              existing-identity-index)]
              (transact-stale-cleanup-batches! connection stale batch-size
                                               before-transaction on-progress))
            (let [stats (lexical/build-corpus-stats (entities->lexical-records ordered))
                  stats-str (pr-str stats)
                  cur-db (d/db connection)
                  cs-eid (d/entid cur-db [:llm-context/meta-key corpus-stats-meta-key])
                  cur-stats (when cs-eid
                              (some-> (first (d/datoms cur-db :eav cs-eid
                                                       :llm-context/corpus-stats))
                                      :v))]
              (when (not= cur-stats stats-str)
                (d/transact! connection
                             [{:llm-context/meta-key corpus-stats-meta-key
                               :llm-context/corpus-stats stats-str}])))))))
      (when-let [c (:corpus-stats-cache this)] (reset! c nil))))

  (replace-file! [this file entities]
    (schema/validate-entity! file)
    (doseq [entity entities]
      (schema/validate-entity! entity))
    (validate-file-ownership! file entities)
    (let [db (d/db connection)
          all-entities (vec (cons file entities))
          old-symbol-ids
          (set
           (d/q '[:find [?id ...]
                  :in $ ?file-id
                  :where
                  [?file :file/id ?file-id]
                  [?symbol :symbol/file ?file]
                  [?symbol :symbol/id ?id]]
                db (:file/id file)))
          _ (validate-identities! all-entities)
          _ (validate-relationships! db all-entities false old-symbol-ids)
          tx (file-replacement-tx db file entities)]
      (with-canonical-write! connection #(d/transact! connection tx))
      (when-let [c (:corpus-stats-cache this)] (reset! c nil))))

  (replace-file-and-mark! [this file entities dirty-markers]
    (schema/validate-entity! file)
    (doseq [entity entities]
      (schema/validate-entity! entity))
    (validate-file-ownership! file entities)
    (let [db (d/db connection)
          all-entities (vec (cons file entities))
          old-symbol-ids
          (set
           (d/q '[:find [?id ...]
                  :in $ ?file-id
                  :where
                  [?file :file/id ?file-id]
                  [?symbol :symbol/file ?file]
                  [?symbol :symbol/id ?id]]
                db (:file/id file)))
          _ (validate-identities! all-entities)
          _ (validate-relationships! db all-entities false old-symbol-ids)
          graph-tx (file-replacement-tx db file entities)
          markers (dirty-marker-tx (d/db semantic-connection) dirty-markers)]
      (with-canonical-write!
       connection
       #(d/transact! connection graph-tx))
      (when (seq markers)
        (d/transact! semantic-connection (vec markers)))
      (when-let [c (:corpus-stats-cache this)] (reset! c nil))))

  (delete-file! [this file-id]
    (let [db (d/db connection)
          plan (file-retraction-plan db file-id)
          owned (into (mapv (fn [eid] [:db/retractEntity eid]) (:owned plan))
                      (map (fn [[edge _target]] [:db/retractEntity edge]) (:inbound plan)))
          file (file-eid db file-id)
          stats-tx (delete-corpus-stats-tx db file-id plan)
          tx (cond-> owned
               file (conj [:db/retractEntity file])
               (and (seq stats-tx) (or file (seq owned))) (into stats-tx))]
      (when (seq tx)
        (with-canonical-write! connection #(d/transact! connection tx))
        (when-let [c (:corpus-stats-cache this)] (reset! c nil)))))

  (delete-file-and-mark! [this file-id dirty-markers]
    (let [db (d/db connection)
          plan (file-retraction-plan db file-id)
          owned (into (mapv (fn [eid] [:db/retractEntity eid]) (:owned plan))
                      (map (fn [[edge _target]] [:db/retractEntity edge]) (:inbound plan)))
          file (file-eid db file-id)
          stats-tx (delete-corpus-stats-tx db file-id plan)
          graph-tx (cond-> owned
                     file (conj [:db/retractEntity file])
                     (and (seq stats-tx) (or file (seq owned))) (into stats-tx))
          marker-tx (dirty-marker-tx (d/db semantic-connection) dirty-markers)]
      (when (seq graph-tx)
        (with-canonical-write! connection #(d/transact! connection graph-tx))
        (when-let [c (:corpus-stats-cache this)] (reset! c nil)))
      (when (seq marker-tx)
        (d/transact! semantic-connection (vec marker-tx)))))

  (prune-orphan-topics! [_]
    (let [db (d/db connection)
          topic-eids (mapv :e (d/datoms db :ave :topic/id))
          orphans (filterv (fn [eid]
                             (empty? (d/datoms db :ave :edge/to eid)))
                           topic-eids)]
      (when (seq orphans)
        (with-canonical-write!
         connection
         #(d/transact! connection
                       (mapv (fn [eid] [:db/retractEntity eid]) orphans))))
      (count orphans)))

  (query [_ query-form inputs]
    (apply d/q query-form (d/db connection) inputs))

  Closeable
  (close [_]
    (when-let [store-obj (try (db-store-obj (d/db connection)) (catch Throwable _ nil))]
      (.remove canonical-versions store-obj)
      (doseq [f (.values close-hooks)]
        (try (f store-obj) (catch Throwable _ nil))))
    (try
      (d/close connection)
      (finally
        (when semantic-connection
          (d/close semantic-connection))))))

(defn database-path ^Path
  [{:keys [^Path root]} config]
  (.normalize (.resolve root ^String (get-in config [:store :path]))))

(defn semantic-database-path ^Path
  [^Path path]
  (.normalize (.resolveSibling path (str (.getFileName path) "-semantic"))))

(def ^:private canonical-verification-attributes
  (conj canonical-identity-attributes :llm-context/meta-key))

(def ^:private semantic-verification-attributes
  [:semantic.dirty/id :semantic.job/id
   :semantic.indexed/id :semantic.watermark/id])

(defn- identity-counts [db attributes]
  (into (sorted-map)
        (map (fn [attribute]
               [attribute (long (d/count-datoms db nil attribute nil))]))
        attributes))

(defn- write-artifact-marker! [^Path artifact suffix payload]
  (let [marker (.resolveSibling artifact
                                (str (.getFileName artifact) suffix))]
    (try
      (Files/writeString marker (pr-str payload)
                         (make-array java.nio.file.OpenOption 0))
      true
      (catch Throwable _ false))))

(defn- open-compatible-conn
  "Open a Datalevin connection, preserving prior indexed attributes on
  pre-existing databases while registering any newly added schema attributes."
  ([^Path path]
   (open-compatible-conn path schema/canonical-datalevin-schema))
  ([^Path path schema-map]
   (if-not (Files/exists (.resolve path "data.mdb") (make-array LinkOption 0))
     (d/get-conn (str path) schema-map)
     (let [connection (d/get-conn (str path))
           reopen?
           (try
             (let [existing (d/schema connection)
                   patch (reduce-kv
                          (fn [acc attr props]
                            (if-let [cur (get existing attr)]
                              (let [compat (cond-> props
                                             (not (:db/noindex cur))
                                             (dissoc :db/noindex))]
                                (if (not= (select-keys cur (keys compat)) compat)
                                  (assoc acc attr compat)
                                  acc))
                              (assoc acc attr props)))
                          {}
                          schema-map)]
               (when (seq patch)
                 (d/update-schema connection patch))
               (boolean (some (comp :db/fulltext val) patch)))
             (catch Throwable error
               (d/close connection)
               (throw error)))]
       (if reopen?
         (do
           (d/close connection)
           (d/get-conn (str path)))
         connection)))))

(defn compact-copy!
  "Create a provider-native compact Datalevin copy and verify its graph
  metadata and canonical/operational identity counts. The destination must not
  exist and is never activated or deleted by this operation."
  [{:keys [connection semantic-connection path]} destination]
  (let [source (.normalize (.toAbsolutePath ^Path path))
        sem-source (semantic-database-path source)
        destination (.normalize (.toAbsolutePath ^Path destination))
        sem-destination (semantic-database-path destination)]
    (when (or (= source destination)
              (.startsWith destination source)
              (.startsWith source destination)
              (= sem-source sem-destination)
              (.startsWith sem-destination sem-source)
              (.startsWith sem-source sem-destination))
      (throw (ex-info "Compact-copy destination must be separate from the live database"
                      {:exit-code 2 :type :store/unsafe-copy-destination
                       :source-path (str source)
                       :copy-path (str destination)})))
    (when (or (Files/exists destination (make-array LinkOption 0))
              (Files/exists sem-destination (make-array LinkOption 0)))
      (throw (ex-info "Compact-copy destination already exists"
                      {:exit-code 2 :type :store/copy-destination-exists
                       :copy-path (str destination)})))
    (when-let [parent (.getParent destination)]
      (Files/createDirectories
       parent (make-array java.nio.file.attribute.FileAttribute 0)))
    (let [source-db (d/db connection)
          source-sem-db (d/db semantic-connection)
          source-metadata
          (some-> (d/q '[:find (pull ?meta [*]) .
                         :where [?meta :llm-context/meta-key "analysis-format"]]
                       source-db)
                  (dissoc :db/id))
          source-counts (merge (identity-counts source-db canonical-verification-attributes)
                               (identity-counts source-sem-db semantic-verification-attributes))]
      (try
        (d/copy source-db (str destination) true)
        (d/copy source-sem-db (str sem-destination) true)
        (catch Throwable error
          (throw (ex-info "Datalevin compact copy failed; partial destination was retained"
                          {:exit-code 1 :type :store/compact-copy-failed
                           :source-path (str source)
                           :copy-path (str destination)}
                          error))))
      (let [copied-connection (open-compatible-conn destination schema/canonical-datalevin-schema)
            copied-sem-connection
            (try
              (open-compatible-conn sem-destination schema/semantic-datalevin-schema)
              (catch Throwable error
                (d/close copied-connection)
                (throw error)))]
        (try
          (let [copied-db (d/db copied-connection)
                copied-sem-db (d/db copied-sem-connection)
                copied-metadata
                (some-> (d/q '[:find (pull ?meta [*]) .
                               :where
                               [?meta :llm-context/meta-key "analysis-format"]]
                             copied-db)
                        (dissoc :db/id))
                copied-counts (merge (identity-counts copied-db canonical-verification-attributes)
                                     (identity-counts copied-sem-db semantic-verification-attributes))
                verified? (and (= source-metadata copied-metadata)
                               (= source-counts copied-counts))
                result {:source-path (str source)
                        :copy-path (str destination)
                        :compact? true
                        :verified? verified?
                        :graph-metadata copied-metadata
                        :identity-counts copied-counts}]
            (when-not verified?
              (throw
               (ex-info "Datalevin compact copy did not match the source graph"
                        (assoc result
                               :exit-code 1
                               :type :store/compact-copy-mismatch
                               :source-graph-metadata source-metadata
                               :source-identity-counts source-counts))))
            (assoc result
                   :retention-marker-written?
                   (write-artifact-marker!
                    destination ".verified.edn"
                    {:artifact/type :verified-compact-copy
                     :artifact/format 1
                     :artifact/path (str destination)
                     :artifact/created-at (System/currentTimeMillis)})))
          (finally
            (try
              (d/close copied-connection)
              (finally
                (d/close copied-sem-connection)))))))))

(defn- move-directory! [^Path source ^Path target]
  (try
    (Files/move source target
                (into-array java.nio.file.CopyOption
                            [StandardCopyOption/ATOMIC_MOVE]))
    (catch AtomicMoveNotSupportedException _
      (Files/move source target
                  (make-array java.nio.file.CopyOption 0)))))

(defn recover-legacy-full-replacement!
  "Archive a fail-closed database produced by an older graph format or the
  former erase-first full replacement so full analysis builds a clean schema
  (such as `:db/noindex true` attributes in format 5). Current-format
  interruptions are idempotent and resume in place."
  [project config]
  (let [path (database-path project config)]
    (if-not (Files/exists path (make-array LinkOption 0))
      {:status :absent}
      (let [connection (open-compatible-conn path schema/canonical-datalevin-schema)
            metadata
            (try
              (d/q '[:find (pull ?meta [*]) .
                     :in $ ?key
                     :where [?meta :llm-context/meta-key ?key]]
                   (d/db connection) graph-metadata-key)
              (finally
                (d/close connection)))
            format-upgrade?
            (and (map? metadata)
                 (some? (:llm-context/graph-format metadata))
                 (< (long (:llm-context/graph-format metadata))
                    schema/graph-format-version))
            legacy?
            (or format-upgrade?
                (and (= graph-update-analyzer-name
                        (:llm-context/analyzer-name metadata))
                     (not= replacement-strategy
                           (:llm-context/replacement-strategy metadata))))]
        (if-not legacy?
          {:status :resumable}
          (let [recovery-dir (.resolve (.getParent path) "recovery")
                archive
                (.resolve
                 recovery-dir
                 (str (.getFileName path) "-legacy-interrupted-"
                      (System/currentTimeMillis)))]
            (Files/createDirectories
             recovery-dir
             (make-array java.nio.file.attribute.FileAttribute 0))
            (move-directory! path archive)
            {:status :archived
             :path archive
             :retention-marker-written?
             (write-artifact-marker!
              archive ".recovery.edn"
              {:artifact/type :interrupted-graph-recovery
               :artifact/format 1
               :artifact/path (str archive)
               :artifact/created-at (System/currentTimeMillis)})}))))))

(defn- migrate-legacy-semantic-state!
  "One-time migration copying pre-split `:semantic.*` operational entities from
  an older canonical DB into the separate semantic DB, then retracting them."
  [connection semantic-connection]
  (when (contains? (d/schema connection) :semantic.dirty/id)
    (let [db (d/db connection)
          eids (vec (mapcat (fn [attr] (map :e (d/datoms db :ave attr)))
                            semantic-verification-attributes))]
      (when (seq eids)
        (doseq [batch (partition-all 500 eids)]
          (let [entities (mapv #(dissoc % :db/id)
                               (d/pull-many db '[*] (vec batch)))]
            (when (seq entities)
              (d/transact! semantic-connection entities))))
        (doseq [batch (partition-all 1000 eids)]
          (d/transact! connection
                       (mapv (fn [eid] [:db/retractEntity eid]) batch)))))))

(defn open
  "Open the embedded Datalevin database configured for a project."
  [project config]
  (let [path (database-path project config)
        sem-path (semantic-database-path path)
        fresh-sem? (not (Files/exists (.resolve sem-path "data.mdb") (make-array LinkOption 0)))]
    (Files/createDirectories path (make-array java.nio.file.attribute.FileAttribute 0))
    (Files/createDirectories sem-path (make-array java.nio.file.attribute.FileAttribute 0))
    (let [connection (open-compatible-conn path schema/canonical-datalevin-schema)
          semantic-connection
          (try
            (open-compatible-conn sem-path schema/semantic-datalevin-schema)
            (catch Throwable error
              (d/close connection)
              (throw error)))]
      (try
        (when fresh-sem?
          (migrate-legacy-semantic-state! connection semantic-connection))
        (backfill-symbol-search-index! connection)
        (register-store-version! connection)
        (assoc (->DatalevinStore connection semantic-connection path)
               :corpus-stats-cache (atom nil))
        (catch Throwable error
          (try
            (d/close connection)
            (finally
              (d/close semantic-connection)))
          (throw error))))))

(defmacro with-store [[binding project config] & body]
  `(with-open [~binding (open ~project ~config)]
     ~@body))
