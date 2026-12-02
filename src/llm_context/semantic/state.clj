(ns llm-context.semantic.state
  "Durable operational state for asynchronous semantic indexing.

  All identities are stable strings rather than refs to graph entities. A
  delete job must remain meaningful after its symbol has been retracted from
  the authoritative graph."
  (:require [clojure.string :as str]
            [datalevin.core :as d]
            [llm-context.graph.read :as graph-read]
            [llm-context.store :as store]))

(def job-statuses #{:pending :leased :failed})
(def job-operations #{:upsert :delete})
(def dirty-operations #{:upsert :delete :reconcile-all})
(def watermark-states #{:idle :indexing :ready :degraded :failed})
(def max-error-length 2000)

(defn dirty-id [provider file-id] (str (name provider) "|" file-id))
(defn job-id [provider symbol-id] (str (name provider) "|" symbol-id))
(defn indexed-id [provider symbol-id] (str (name provider) "|" symbol-id))
(defn watermark-id [provider] (name provider))

(defn- connection [graph]
  (or (when (satisfies? store/GraphStore graph) (store/semantic-connection graph))
      (:semantic-connection graph)
      (:connection graph)
      (throw (ex-info "Semantic state requires a Datalevin store" {:store (type graph)}))))

(defn- semantic-db [graph]
  (if (satisfies? store/GraphStore graph) (store/semantic-database graph) (store/database graph)))

(defn- pull-many [db eids] (if (seq eids) (d/pull-many db '[*] eids) []))
(defn- eid-by [db attribute value] (when (some? value) (d/entid db [attribute value])))
(defn- cas-conflict? [err] (= :transact/cas (:error (ex-data err))))
(defn- truncate-error [s] (let [st (str s)] (subs st 0 (min max-error-length (count st)))))

(defn- retract-present [entity attributes]
  (keep #(when-let [v (get entity %)] [:db/retract (:db/id entity) % v]) attributes))

(defn- require-key! [record key predicate message]
  (when-not (predicate (get record key))
    (throw (ex-info message {:record record :key key}))))

(defn- non-empty-str? [s] (and (string? s) (seq s)))

(defn- validate-dirty! [{:keys [operation file-hash] :as marker}]
  (require-key! marker :provider keyword? "Semantic dirty provider must be a keyword")
  (require-key! marker :file-id non-empty-str? "Semantic dirty file ID must be a non-empty string")
  (require-key! marker :operation dirty-operations "Unknown semantic dirty operation")
  (require-key! marker :created-at nat-int? "Semantic dirty creation time must be a non-negative integer")
  (when (and (= :upsert operation)
             (not (and (string? file-hash) (str/starts-with? file-hash "sha256:"))))
    (throw (ex-info "Semantic upsert dirty marker requires a content hash" {:marker marker})))
  marker)

(defn dirty-entity
  "Validate and convert a public dirty marker into its Datalevin entity."
  [marker]
  (let [{:keys [provider file-id file-hash operation created-at]} (validate-dirty! marker)]
    (cond-> {:semantic.dirty/id (dirty-id provider file-id)
             :semantic.dirty/provider provider :semantic.dirty/file-id file-id
             :semantic.dirty/operation operation :semantic.dirty/created-at created-at}
      file-hash (assoc :semantic.dirty/file-hash file-hash))))

(defn- validate-job! [{:keys [operation document-hash] :as job}]
  (require-key! job :provider keyword? "Semantic job provider must be a keyword")
  (require-key! job :symbol-id non-empty-str? "Semantic job symbol ID must be a non-empty string")
  (require-key! job :file-id non-empty-str? "Semantic job file ID must be a non-empty string")
  (require-key! job :operation job-operations "Unknown semantic job operation")
  (require-key! job :available-at nat-int? "Semantic job availability must be a non-negative integer")
  (require-key! job :updated-at nat-int? "Semantic job update time must be a non-negative integer")
  (when (and (= :upsert operation)
             (not (and (string? document-hash) (str/starts-with? document-hash "sha256:"))))
    (throw (ex-info "Semantic upsert job requires a document hash" {:job job})))
  job)

(defn- validate-indexed! [indexed]
  (require-key! indexed :provider keyword? "Semantic indexed provider must be a keyword")
  (doseq [[k msg] [[:symbol-id "symbol ID"] [:file-id "file ID"]
                   [:document-hash "document hash"] [:model-revision "model revision"]]]
    (require-key! indexed k non-empty-str? (str "Semantic indexed " msg " must be a non-empty string")))
  (require-key! indexed :document-version pos-int? "Semantic indexed document version must be positive")
  (require-key! indexed :chunk-count pos-int? "Semantic indexed chunk count must be positive")
  (require-key! indexed :updated-at nat-int? "Semantic indexed update time must be non-negative")
  indexed)

(defn- indexed-entity [indexed]
  {:semantic.indexed/id (indexed-id (:provider indexed) (:symbol-id indexed))
   :semantic.indexed/provider (:provider indexed)
   :semantic.indexed/symbol-id (:symbol-id indexed)
   :semantic.indexed/file-id (:file-id indexed)
   :semantic.indexed/document-hash (:document-hash indexed)
   :semantic.indexed/model-revision (:model-revision indexed)
   :semantic.indexed/document-version (:document-version indexed)
   :semantic.indexed/chunk-count (:chunk-count indexed)
   :semantic.indexed/updated-at (:updated-at indexed)})

(def ^:private obsolete-job-attrs
  [:semantic.job/document-hash :semantic.job/lease-owner
   :semantic.job/lease-until :semantic.job/accepted-at :semantic.job/last-error])

(defn- job-enqueue-tx [job existing]
  (let [{:keys [provider symbol-id file-id operation document-hash available-at updated-at]} (validate-job! job)
        same? (and existing
                   (= operation (:semantic.job/operation existing))
                   (= document-hash (:semantic.job/document-hash existing))
                   (contains? #{:pending :leased} (:semantic.job/status existing)))]
    (when-not same?
      (vec (concat (when existing (retract-present existing obsolete-job-attrs))
                   [(cond-> {:semantic.job/id (job-id provider symbol-id)
                             :semantic.job/provider provider :semantic.job/symbol-id symbol-id
                             :semantic.job/file-id file-id :semantic.job/operation operation
                             :semantic.job/status :pending :semantic.job/attempts 0
                             :semantic.job/available-at available-at :semantic.job/updated-at updated-at}
                      document-hash (assoc :semantic.job/document-hash document-hash))])))))

(defn- provider-records [db attr provider sort-key]
  (->> (d/q {:find '[[?e ...]] :in '[$ ?p] :where [['?e attr '?p]]} db provider)
       (pull-many db)
       (sort-by sort-key)
       vec))

(defn- completion-tx [eid indexed old-indexed-eid lease-owner token]
  (cond-> [[:db.fn/cas eid :semantic.job/lease-owner lease-owner token]]
    (and old-indexed-eid (nil? indexed)) (conj [:db/retractEntity old-indexed-eid])
    indexed (conj (indexed-entity indexed))
    true (conj [:db/retractEntity eid])))

(defn- prepare-retry [job {:keys [lease-owner failed-at available-at error max-attempts consume-attempt?]
                           :or {consume-attempt? true}}]
  (when-not (and (nat-int? failed-at) (nat-int? available-at) (pos-int? max-attempts))
    (throw (ex-info "Semantic retry times and attempt limit must be valid"
                    {:failed-at failed-at :available-at available-at :max-attempts max-attempts})))
  (when (and job (= lease-owner (:semantic.job/lease-owner job)))
    (let [eid (:db/id job)
          attempts (+ (long (:semantic.job/attempts job)) (if consume-attempt? 1 0))
          terminal? (>= attempts max-attempts)
          token (str lease-owner "|release|" failed-at)
          status (if terminal? :failed :pending)]
      {:result {:status status :attempts attempts}
       :tx (vec (concat [[:db.fn/cas eid :semantic.job/lease-owner lease-owner token]
                         {:db/id eid :semantic.job/status status :semantic.job/attempts attempts
                          :semantic.job/available-at available-at
                          :semantic.job/last-error (truncate-error error)
                          :semantic.job/updated-at failed-at}
                         [:db/retract eid :semantic.job/lease-owner token]]
                        (retract-present job [:semantic.job/lease-until :semantic.job/accepted-at])))})))

(defn- update-leased-jobs! [graph job-ids owner valid? err-msg patch-fn on-cas]
  (let [ids (vec (distinct job-ids))]
    (when-not (and (non-empty-str? owner) valid?)
      (throw (ex-info err-msg {:owner owner})))
    (if (empty? ids)
      #{}
      (let [conn (connection graph)
            db (d/db conn)
            current (into {} (map (fn [[id e lo s]] [id [e lo s]]))
                          (d/q '[:find ?id ?entity ?lease-owner ?status :in $ [?id ...]
                                 :where [?entity :semantic.job/id ?id]
                                 [?entity :semantic.job/lease-owner ?lease-owner]
                                 [?entity :semantic.job/status ?status]]
                               db ids))
            eligible (filterv (fn [jid] (let [[_ lo s] (get current jid)]
                                          (and (= owner lo) (= :leased s))))
                              ids)
            tx (vec (mapcat (fn [jid]
                              (let [[eid] (get current jid)]
                                [[:db.fn/cas eid :semantic.job/lease-owner owner owner]
                                 (assoc (patch-fn) :db/id eid)]))
                            eligible))]
        (if-not (seq tx)
          #{}
          (try
            (d/transact! conn tx)
            (set eligible)
            (catch clojure.lang.ExceptionInfo error
              (if (cas-conflict? error) (on-cas eligible) (throw error)))))))))

(defn- complete-one! [graph {:keys [job-id lease-owner indexed completed-at]}]
  (when-not (nat-int? completed-at)
    (throw (ex-info "Semantic completion time must be non-negative" {:completed-at completed-at})))
  (let [conn (connection graph) db (d/db conn)
        eid (eid-by db :semantic.job/id job-id)
        job (when eid (d/pull db '[*] eid))]
    (when (and job (= lease-owner (:semantic.job/lease-owner job)))
      (let [indexed (when indexed (validate-indexed! indexed))
            old-eid (eid-by db :semantic.indexed/id (indexed-id (:semantic.job/provider job) (:semantic.job/symbol-id job)))]
        (try
          (d/transact! conn (completion-tx eid indexed old-eid lease-owner (str lease-owner "|complete|" completed-at)))
          true
          (catch clojure.lang.ExceptionInfo error
            (if (cas-conflict? error) false (throw error))))))))

(defn- retry-one! [graph {:keys [job-id] :as spec}]
  (let [conn (connection graph) db (d/db conn)
        eid (eid-by db :semantic.job/id job-id)
        job (when eid (d/pull db '[*] eid))]
    (when-let [{:keys [result tx]} (prepare-retry job spec)]
      (try
        (d/transact! conn tx)
        result
        (catch clojure.lang.ExceptionInfo error
          (if (cas-conflict? error) nil (throw error)))))))

(defprotocol SemanticState
  (mark-dirty! [graph marker] "Create or replace one coalesced dirty-file marker.")
  (dirty-records [graph provider] "Return dirty markers for a provider in deterministic order.")
  (clear-dirty! [graph provider file-id] "Remove a dirty marker after it has been reconciled.")
  (record-dirty-diagnostic! [graph provider file-id timestamp message] "Persist the latest deferred reconciliation diagnostic.")
  (enqueue-job! [graph job] "Create or supersede one coalesced symbol job.")
  (cancel-job! [graph provider symbol-id] "Remove queued or leased work that is no longer desired.")
  (apply-reconciliation! [graph plan] "Apply one file's precomputed job changes and dirty-marker clear atomically.")
  (lease-jobs! [graph provider owner now lease-ms limit] "Atomically lease up to limit currently available jobs.")
  (renew-job-lease! [graph job-id owner now lease-ms] "Extend a worker-owned lease during a long model or visibility operation.")
  (renew-job-leases! [graph job-ids owner now lease-ms] "Extend current worker-owned leases in one conditional transaction.")
  (mark-jobs-accepted! [graph job-ids owner accepted-at] "Record which currently leased jobs were accepted by the semantic provider.")
  (recover-expired-leases! [graph provider now] "Return expired leases to pending and report how many were recovered.")
  (complete-job! [graph completion] "Conditionally complete a worker-owned job and update indexed state.")
  (complete-jobs! [graph completions] "Conditionally complete worker-owned jobs in one transaction. Returns completed job IDs.")
  (retry-job! [graph failure] "Conditionally release a worker-owned job for retry or mark it failed.")
  (retry-jobs! [graph failures] "Conditionally release or mark multiple worker-owned jobs failed in one batch.")
  (job-records [graph provider] "Return all jobs for a provider in deterministic order.")
  (indexed-records [graph provider] "Return current derived-index records for a provider.")
  (put-indexed! [graph indexed] "Record an indexed symbol directly, primarily for reconciliation.")
  (semantic-summary [graph provider now] "Return queue, indexed, failure, and lag statistics.")
  (record-watermark! [graph watermark] "Update provider-level health and progress metadata.")
  (watermark [graph provider] "Return provider-level health and progress metadata, if present."))

(extend-type llm_context.store.DatalevinStore
  SemanticState

  (mark-dirty! [graph marker]
    (let [{:semantic.dirty/keys [provider file-id file-hash] :as entity} (dirty-entity marker)
          conn (connection graph) db (d/db conn)
          existing-eid (eid-by db :semantic.dirty/id (dirty-id provider file-id))
          existing (when existing-eid (d/pull db '[*] existing-eid))]
      (d/transact! conn (vec (concat (when (and existing (:semantic.dirty/file-hash existing) (nil? file-hash))
                                       [[:db/retract existing-eid :semantic.dirty/file-hash (:semantic.dirty/file-hash existing)]])
                                     [entity])))
      marker))

  (dirty-records [graph provider]
    (provider-records (semantic-db graph) :semantic.dirty/provider provider
                      (juxt :semantic.dirty/created-at :semantic.dirty/id)))

  (clear-dirty! [graph provider file-id]
    (let [conn (connection graph)]
      (when-let [eid (eid-by (d/db conn) :semantic.dirty/id (dirty-id provider file-id))]
        (d/transact! conn [[:db/retractEntity eid]])
        true)))

  (record-dirty-diagnostic! [graph provider file-id timestamp message]
    (let [conn (connection graph)]
      (when-let [eid (eid-by (d/db conn) :semantic.dirty/id (dirty-id provider file-id))]
        (d/transact! conn [{:db/id eid :semantic.dirty/last-error-at timestamp
                            :semantic.dirty/last-error (truncate-error message)}])
        true)))

  (enqueue-job! [graph job]
    (let [conn (connection graph) db (d/db conn)
          id (job-id (:provider job) (:symbol-id job))
          existing (when-let [eid (eid-by db :semantic.job/id id)] (d/pull db '[*] eid))]
      (if-let [tx (job-enqueue-tx job existing)]
        (do (d/transact! conn tx)
            (let [ndb (d/db conn)] (d/pull ndb '[*] (eid-by ndb :semantic.job/id id))))
        existing)))

  (cancel-job! [graph provider symbol-id]
    (let [conn (connection graph)]
      (when-let [eid (eid-by (d/db conn) :semantic.job/id (job-id provider symbol-id))]
        (d/transact! conn [[:db/retractEntity eid]])
        true)))

  (apply-reconciliation! [graph {:keys [provider file-id file-hash marker pending indexed actions]}]
    (let [conn (connection graph) db (d/db conn)
          current-file-hash (d/q '[:find ?hash . :in $ ?fid :where [?f :file/id ?fid] [?f :file/content-hash ?hash]]
                                 (store/database graph) file-id)
          marker-eid (:db/id marker)
          mkeys [:semantic.dirty/id :semantic.dirty/provider :semantic.dirty/file-id
                 :semantic.dirty/file-hash :semantic.dirty/operation :semantic.dirty/created-at]
          ok? (and (if marker-eid (= (select-keys marker mkeys) (select-keys (d/pull db '[*] marker-eid) mkeys)) true)
                   (= file-hash current-file-hash)
                   (= pending (graph-read/semantic-jobs-for-file db provider file-id))
                   (= indexed (graph-read/semantic-indexed-for-file db provider file-id)))]
      (if-not ok?
        {:applied? false :reason :stale-plan}
        (let [job-tx (mapcat (fn [{:keys [action job existing]}]
                               (case action
                                 :cancel (when existing [[:db/retractEntity (:db/id existing)]])
                                 :enqueue (job-enqueue-tx job existing)
                                 (throw (ex-info "Unknown semantic reconciliation action" {:action action :file-id file-id}))))
                             actions)
              tx (vec (concat job-tx (when marker-eid [[:db/retractEntity marker-eid]])))]
          (when (seq tx) (d/transact! conn tx))
          {:applied? true :actions (count actions)}))))

  (lease-jobs! [graph provider owner now lease-ms limit]
    (when-not (non-empty-str? owner)
      (throw (ex-info "Semantic lease owner must be a non-empty string" {:owner owner})))
    (when-not (and (nat-int? now) (pos-int? lease-ms) (pos-int? limit))
      (throw (ex-info "Semantic lease times and limit must be valid" {:now now :lease-ms lease-ms :limit limit})))
    (let [conn (connection graph)
          eids (mapv first (d/q (conj '[:find ?entity ?available ?file-id ?id :in $ ?provider ?now
                                        :where [?entity :semantic.job/provider ?provider]
                                        [?entity :semantic.job/status :pending]
                                        [?entity :semantic.job/available-at ?available]
                                        [(<= ?available ?now)]
                                        [?entity :semantic.job/file-id ?file-id]
                                        [?entity :semantic.job/id ?id]
                                        :order-by [?available :asc ?file-id :asc ?id :asc] :limit]
                                      (long limit))
                                (d/db conn) provider now))
          lease-tx (fn [eid] [[:db.fn/cas eid :semantic.job/status :pending :leased]
                              {:db/id eid :semantic.job/lease-owner owner
                               :semantic.job/lease-until (+ now lease-ms) :semantic.job/updated-at now}])]
      (if (empty? eids)
        []
        (try
          (d/transact! conn (vec (mapcat lease-tx eids)))
          (pull-many (d/db conn) eids)
          (catch clojure.lang.ExceptionInfo error
            (if-not (cas-conflict? error)
              (throw error)
              (reduce (fn [acc eid]
                        (try (d/transact! conn (lease-tx eid))
                             (conj acc (d/pull (d/db conn) '[*] eid))
                             (catch clojure.lang.ExceptionInfo e (if (cas-conflict? e) acc (throw e)))))
                      [] eids)))))))

  (renew-job-lease! [graph job-id owner now lease-ms]
    (let [conn (connection graph) db (d/db conn)
          eid (eid-by db :semantic.job/id job-id)
          job (when eid (d/pull db '[*] eid))]
      (when (and job (= :leased (:semantic.job/status job)) (= owner (:semantic.job/lease-owner job)))
        (try
          (d/transact! conn [[:db.fn/cas eid :semantic.job/lease-owner owner owner]
                             {:db/id eid :semantic.job/lease-until (+ now lease-ms) :semantic.job/updated-at now}])
          true
          (catch clojure.lang.ExceptionInfo error (if (cas-conflict? error) false (throw error)))))))

  (renew-job-leases! [graph job-ids owner now lease-ms]
    (update-leased-jobs!
     graph job-ids owner (and (nat-int? now) (pos-int? lease-ms))
     "Semantic lease owner and times must be valid"
     #(-> {:semantic.job/lease-until (+ now lease-ms) :semantic.job/updated-at now})
     (fn [eligible] (into #{} (filter #(renew-job-lease! graph % owner now lease-ms)) eligible))))

  (mark-jobs-accepted! [graph job-ids owner accepted-at]
    (update-leased-jobs!
     graph job-ids owner (nat-int? accepted-at)
     "Semantic acceptance owner and time must be valid"
     #(-> {:semantic.job/accepted-at accepted-at :semantic.job/updated-at accepted-at})
     (fn [_] #{})))

  (recover-expired-leases! [graph provider now]
    (when-not (nat-int? now) (throw (ex-info "Semantic recovery time must be non-negative" {:now now})))
    (let [conn (connection graph) db (d/db conn)
          expired (d/q '[:find [?e ...] :in $ ?p ?now
                         :where [?e :semantic.job/provider ?p] [?e :semantic.job/status :leased]
                         [?e :semantic.job/lease-until ?u] [(<= ?u ?now)]]
                       db provider now)]
      (if (empty? expired)
        0
        (let [currents (d/pull-many db '[*] (vec expired))
              tx-for (fn [c] (vec (concat [[:db.fn/cas (:db/id c) :semantic.job/status :leased :pending]
                                           {:db/id (:db/id c) :semantic.job/available-at now :semantic.job/updated-at now}]
                                          (retract-present c [:semantic.job/lease-owner :semantic.job/lease-until
                                                              :semantic.job/accepted-at]))))]
          (try
            (d/transact! conn (vec (mapcat tx-for currents)))
            (count currents)
            (catch clojure.lang.ExceptionInfo error
              (if-not (cas-conflict? error)
                (throw error)
                (reduce (fn [cnt c]
                          (try (d/transact! conn (tx-for c)) (inc cnt)
                               (catch clojure.lang.ExceptionInfo e (if (cas-conflict? e) cnt (throw e)))))
                        0 currents))))))))

  (complete-job! [graph completion] (complete-one! graph completion))

  (complete-jobs! [graph completions]
    (let [completions (vec completions)]
      (doseq [{:keys [completed-at]} completions]
        (when-not (nat-int? completed-at)
          (throw (ex-info "Semantic completion time must be non-negative" {:completed-at completed-at}))))
      (if (empty? completions)
        #{}
        (let [conn (connection graph) db (d/db conn)
              by-id (into {} (map (juxt :job-id identity)) completions)
              jobs (into {} (map (juxt :semantic.job/id identity))
                         (pull-many db (d/q '[:find [?e ...] :in $ [?id ...] :where [?e :semantic.job/id ?id]]
                                            db (vec (keys by-id)))))
              eligible (keep (fn [[jid {:keys [lease-owner indexed] :as c}]]
                               (let [job (get jobs jid)]
                                 (when (and job (= lease-owner (:semantic.job/lease-owner job)))
                                   (assoc c :job job :indexed (when indexed (validate-indexed! indexed))))))
                             by-id)
              old-indexed (into {} (d/q '[:find ?id ?e :in $ [?id ...] :where [?e :semantic.indexed/id ?id]]
                                        db (mapv (fn [{:keys [job]}]
                                                   (indexed-id (:semantic.job/provider job) (:semantic.job/symbol-id job)))
                                                 eligible)))
              tx (vec (mapcat (fn [{:keys [job-id lease-owner indexed completed-at job]}]
                                (completion-tx (:db/id job) indexed
                                               (get old-indexed (indexed-id (:semantic.job/provider job)
                                                                            (:semantic.job/symbol-id job)))
                                               lease-owner (str lease-owner "|complete|" completed-at "|" job-id)))
                              eligible))]
          (try
            (when (seq tx) (d/transact! conn tx))
            (set (map :job-id eligible))
            (catch clojure.lang.ExceptionInfo error
              (if (cas-conflict? error)
                (into #{} (keep #(when (complete-one! graph %) (:job-id %))) eligible)
                (throw error))))))))

  (retry-job! [graph failure] (retry-one! graph failure))

  (retry-jobs! [graph failures]
    (let [failures (vec failures)]
      (if (empty? failures)
        {}
        (let [conn (connection graph) db (d/db conn)
              eid-by-id (into {} (keep (fn [{:keys [job-id]}] (when-let [e (eid-by db :semantic.job/id job-id)] [job-id e])))
                              failures)
              jobs-by-eid (if (seq eid-by-id) (into {} (map (juxt :db/id identity)) (pull-many db (vec (vals eid-by-id)))) {})
              prepared (keep (fn [{:keys [job-id] :as spec}]
                               (when-let [{:keys [result tx]} (prepare-retry (get jobs-by-eid (get eid-by-id job-id)) spec)]
                                 {:job-id job-id :spec spec :result result :tx tx}))
                             failures)]
          (if (empty? prepared)
            {}
            (try
              (d/transact! conn (vec (mapcat :tx prepared)))
              (into {} (map (juxt :job-id :result)) prepared)
              (catch clojure.lang.ExceptionInfo err
                (if (cas-conflict? err)
                  (into {} (keep (fn [{:keys [job-id spec]}] (when-let [r (retry-one! graph spec)] [job-id r]))) prepared)
                  (throw err)))))))))

  (job-records [graph provider] (provider-records (semantic-db graph) :semantic.job/provider provider :semantic.job/id))
  (indexed-records [graph provider] (provider-records (semantic-db graph) :semantic.indexed/provider provider :semantic.indexed/id))

  (put-indexed! [graph indexed]
    (d/transact! (connection graph) [(indexed-entity (validate-indexed! indexed))])
    indexed)

  (semantic-summary [graph provider now]
    (let [{:keys [desired indexed-current pending leased accepted failed oldest-pending-at dirty] :as counts}
          (graph-read/semantic-counts (store/database graph) (semantic-db graph) provider)
          complete? (and (= desired indexed-current) (zero? pending) (zero? leased) (zero? failed) (zero? dirty))]
      {:provider provider :desired desired :indexed indexed-current :indexed-records (:indexed counts)
       :coverage-percent (if (zero? desired) 100.0 (double (/ (Math/round (* 10000.0 (/ indexed-current desired))) 100.0)))
       :completeness (if complete? :complete :partial)
       :pending pending :leased leased :accepted accepted :failed failed
       :oldest-pending-ms (when oldest-pending-at (max 0 (- now oldest-pending-at)))
       :dirty dirty
       :aggregate-analysis (assoc (:aggregate-analysis counts) :semantic-documents (if complete? :complete :partial))
       :watermark (watermark graph provider)}))

  (record-watermark! [graph {:keys [provider state last-success-at last-error-at last-error
                                    graph-revision index-generation] :as value}]
    (require-key! value :provider keyword? "Semantic watermark provider must be a keyword")
    (require-key! value :state watermark-states "Unknown semantic watermark state")
    (let [conn (connection graph) db (d/db conn)
          existing (when-let [eid (eid-by db :semantic.watermark/id (watermark-id provider))] (d/pull db '[*] eid))
          entity (cond-> {:semantic.watermark/id (watermark-id provider)
                          :semantic.watermark/provider provider :semantic.watermark/state state}
                   last-success-at (assoc :semantic.watermark/last-success-at last-success-at)
                   last-error-at (assoc :semantic.watermark/last-error-at last-error-at)
                   last-error (assoc :semantic.watermark/last-error (truncate-error last-error))
                   graph-revision (assoc :semantic.watermark/graph-revision graph-revision)
                   index-generation (assoc :semantic.watermark/index-generation index-generation))
          clear-errors (when (and existing (nil? last-error))
                         (retract-present existing [:semantic.watermark/last-error :semantic.watermark/last-error-at]))]
      (d/transact! conn (vec (concat clear-errors [entity])))
      value))

  (watermark [graph provider]
    (let [db (semantic-db graph)]
      (when-let [eid (eid-by db :semantic.watermark/id (watermark-id provider))]
        (d/pull db '[*] eid)))))

(defn- symbol-ids-for [graph attr provider]
  (set (d/q {:find '[[?sid ...]] :in '[$ ?p]
             :where [['?e attr '?p] ['?e (keyword (namespace attr) "symbol-id") '?sid]]}
            (semantic-db graph) provider)))

(defn indexed-symbol-ids
  "Return the set of indexed symbol IDs recorded for provider without pulling full entities."
  [graph provider] (symbol-ids-for graph :semantic.indexed/provider provider))

(defn job-symbol-ids
  "Return the set of queued/leased/failed job symbol IDs for provider without pulling full entities."
  [graph provider] (symbol-ids-for graph :semantic.job/provider provider))

(defn failure-records
  "Return operator-facing terminal failures with graph file paths."
  [graph provider]
  (let [sem-db (semantic-db graph)
        jobs (pull-many sem-db (d/q '[:find [?e ...] :in $ ?p
                                      :where [?e :semantic.job/provider ?p] [?e :semantic.job/status :failed]]
                                    sem-db provider))
        fids (vec (distinct (keep :semantic.job/file-id jobs)))
        paths (if (seq fids)
                (into {} (d/q '[:find ?fid ?path :in $ [?fid ...] :where [?f :file/id ?fid] [?f :file/path ?path]]
                              (store/database graph) fids))
                {})]
    (->> jobs
         (sort-by (juxt :semantic.job/updated-at :semantic.job/id))
         (mapv (fn [j] {:symbol-id (:semantic.job/symbol-id j) :file-id (:semantic.job/file-id j)
                        :file (get paths (:semantic.job/file-id j)) :operation (:semantic.job/operation j)
                        :attempts (:semantic.job/attempts j) :timestamp (:semantic.job/updated-at j)
                        :last-error (:semantic.job/last-error j)})))))

(defn dirty-details
  "Return deferred file markers and their last durable reconciliation state."
  [graph provider]
  (let [db (store/database graph)]
    (mapv (fn [m] {:file-id (:semantic.dirty/file-id m) :file (graph-read/file-path db (:semantic.dirty/file-id m))
                   :operation (:semantic.dirty/operation m) :created-at (:semantic.dirty/created-at m)
                   :file-hash (:semantic.dirty/file-hash m) :last-error-at (:semantic.dirty/last-error-at m)
                   :last-error (:semantic.dirty/last-error m)})
          (dirty-records graph provider))))
