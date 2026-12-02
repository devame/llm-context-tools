(ns llm-context.semantic.worker
  "Single-writer background consumer for durable LateOn jobs."
  (:refer-clojure :exclude [run!])
  (:require [datalevin.core :as d]
            [llm-context.semantic.document :as document]
            [llm-context.semantic.index :as index]
            [llm-context.semantic.progress :as semantic-progress]
            [llm-context.semantic.reconcile :as reconcile]
            [llm-context.semantic.state :as state]
            [llm-context.store :as store])
  (:import [java.nio.charset StandardCharsets]
           [java.util UUID]
           [java.util.concurrent Callable ExecutionException ExecutorCompletionService
            ExecutorService LinkedBlockingQueue ThreadFactory ThreadPoolExecutor TimeUnit]))

(defn- now [worker] ((:now-fn worker)))
(defn- sleep! [worker ms] ((:sleep-fn worker) ms))
(defn- with-graph-lock [worker f] (locking (:graph worker) (f)))

(def ^:private inventory-batch-size 128)
(def ^:private visible-attributes
  [:id :symbol-id :file-id :document-hash :model-revision :document-version :chunk-index :chunk-count])

(def ^:private zero-batch-metrics
  {:submitted-documents 0 :submitted-chunks 0 :accepted-documents 0 :reused-documents 0
   :upload-batches 0 :delete-ms 0 :upload-ms 0 :prepare-ms 0 :submit-ms 0
   :visibility-ms 0 :completion-ms 0 :request-count 0 :request-provider-documents 0
   :request-text-bytes 0 :accepted-symbol-jobs 0 :visible-symbol-jobs 0
   :reused-symbol-jobs 0 :provider-backpressure-count 0 :provider-retry-count 0})

(defn- visible-projection [doc] (select-keys doc visible-attributes))

(defn- set-watermark! [worker fields]
  (with-graph-lock worker
    #(state/record-watermark! (:graph worker) (assoc fields :provider reconcile/provider))))

(defn- generation-document [settings generation]
  (let [sid (str "semantic-generation:" generation)]
    {:id (str sid "#chunk-000") :symbol-id sid :file-id "semantic-generation"
     :document-hash (str "generation:" generation)
     :model-revision (:model-revision settings)
     :document-version (:document-version settings)
     :chunk-index 0 :chunk-count 1
     :text "llm-context semantic index generation marker"}))

(defn- visible-symbol-chunks [worker symbol-ids]
  (vec (mapcat #(index/indexed-documents (:client worker) %)
               (partition-all inventory-batch-size symbol-ids))))

(defn- matching-indexed-record? [visible-by-symbol indexed]
  (let [chunks (get visible-by-symbol (:semantic.indexed/symbol-id indexed))
        expected (:semantic.indexed/chunk-count indexed)
        matching (count (filter #(and (= (:semantic.indexed/document-hash indexed) (:document-hash %))
                                      (= (:semantic.indexed/model-revision indexed) (:model-revision %))
                                      (= (:semantic.indexed/document-version indexed) (:document-version %)))
                                chunks))]
    (= expected matching (count chunks))))

(defn- indexed-inventory-valid? [worker indexed-records]
  (every? (fn [batch]
            (let [by-sym (group-by :symbol-id (index/indexed-documents (:client worker) (mapv :semantic.indexed/symbol-id batch)))]
              (every? #(matching-indexed-record? by-sym %) batch)))
          (partition-all inventory-batch-size indexed-records)))

(defn- generation-visible? [worker generation]
  (let [expected (generation-document (:settings worker) generation)
        visible (index/indexed-documents (:client worker) [(:symbol-id expected)])]
    (and (= 1 (count visible))
         (= (visible-projection expected) (visible-projection (first visible))))))

(defn- await-until!
  "Poll `fetch-fn` until `done?` holds or `deadline` expires, sleeping with bounded backoff."
  [worker deadline fetch-fn done? on-tick on-timeout]
  (let [max-poll (max 1 (long (or (get-in worker [:settings :visibility-poll-ms]) 250)))]
    (loop [wait-ms (min max-poll 25)]
      (when on-tick (on-tick))
      (let [v (fetch-fn)]
        (cond
          (done? v) v
          (>= (now worker) deadline) (throw (on-timeout v))
          :else (do (sleep! worker wait-ms) (recur (min max-poll (* 2 wait-ms)))))))))

(defn- create-generation! [worker]
  (let [gen (str (UUID/randomUUID))]
    (index/add-documents! (:client worker) [(generation-document (:settings worker) gen)])
    (await-until! worker (+ (now worker) (get-in worker [:settings :visibility-timeout-ms]))
                  #(generation-visible? worker gen) true? nil
                  (fn [_]
                    (ex-info "Timed out waiting for NextPlaid generation marker"
                             {:type :semantic/visibility-timeout :retriable? true :index-generation gen})))
    gen))

(defn- ensure-index-generation! [worker index-state]
  (let [watermark (state/watermark (:graph worker) reconcile/provider)
        gen (:semantic.watermark/index-generation watermark)
        indexed-records (state/indexed-records (:graph worker) reconcile/provider)
        gen-valid? (and gen (generation-visible? worker gen))
        inv-valid? (and (not (:created? index-state))
                        (or gen-valid? (indexed-inventory-valid? worker indexed-records)))
        invalidated? (or (:created? index-state)
                         (and gen (not gen-valid?))
                         (and (seq indexed-records) (not inv-valid?)))]
    (when invalidated?
      (with-graph-lock worker
        #(do (store/reset-semantic-state! (:graph worker))
             (reconcile/mark-full! (:graph worker)))))
    (when-let [fa (:fresh-index? worker)] (reset! fa (boolean (:created? index-state))))
    (let [active-gen (if gen-valid? gen (create-generation! worker))]
      (set-watermark! worker {:state :idle :index-generation active-gen})
      {:generation active-gen :created? (:created? index-state)
       :inventory-verified? inv-valid? :invalidated? invalidated?})))

(defn provider-failure?
  "True when an error describes provider/runtime availability rather than one poison document."
  [error]
  (let [{:keys [type status]} (ex-data error)]
    (or (contains? #{:next-plaid/transport-error :semantic/not-ready :semantic/visibility-timeout
                     :semantic/runtime-exited :semantic/runtime-timeout :accelerator/runtime-unavailable}
                   type)
        (and (= :next-plaid/api-error type)
             (or (= 429 status) (<= 500 (long (or status 0)) 599))))))

(defn provider-backpressure?
  "True for provider responses classified as bounded queue saturation."
  [error]
  (let [{:keys [type status]} (ex-data error)]
    (and (= :next-plaid/api-error type) (contains? #{429 503} status))))

(defn- record-provider-backpressure! [worker error]
  (let [t (now worker)
        cooldown (long (get-in worker [:settings :backpressure-cooldown-ms]))]
    (swap! (:backpressure worker)
           #(-> %
                (assoc :limited? true :cooldown-until (+ t cooldown) :successful-groups 0
                       :last-reduction-at t
                       :last-reduction-reason (or (:code (ex-data error)) (:status (ex-data error)) :provider-backpressure))
                (update :count (fnil inc 0))))))

(defn- record-provider-success! [worker]
  (let [t (now worker)
        required (long (get-in worker [:settings :backpressure-recovery-successes]))]
    (swap! (:backpressure worker)
           (fn [{:keys [limited? cooldown-until successful-groups] :as cur}]
             (if (and limited? (>= t (long cooldown-until)))
               (let [n (inc (long successful-groups))]
                 (assoc cur :successful-groups n :limited? (< n required)))
               cur)))))

(defn- ingestion-plan [worker]
  (let [{:keys [update-batch-size update-concurrency]} (:settings worker)
        batch (long (or update-batch-size 32))
        conc (long (or update-concurrency 4))
        bp @(:backpressure worker)]
    {:profile :steady
     :lease-symbol-limit (* batch conc)
     :request-provider-document-limit batch
     :request-concurrency-limit conc
     :request-concurrency-effective (if (:limited? bp) 1 conc)
     :max-inflight-provider-documents (* batch conc)
     :backpressure bp}))

(defn- renew-leases! [worker jobs]
  (when (seq jobs)
    (let [settings (:settings worker)
          t (now worker)
          interval (max 1000 (quot (long (:lease-ms settings)) 3))
          prev @(:last-renewed worker)
          job-ids (mapv :semantic.job/id jobs)]
      (when-not (and (:at prev) (every? (:job-ids prev) job-ids) (< (- (long t) (long (:at prev))) interval))
        (let [renewed (with-graph-lock worker #(state/renew-job-leases! (:graph worker) job-ids (:owner worker) t (:lease-ms settings)))]
          (doseq [job jobs :when (not (contains? renewed (:semantic.job/id job)))]
            (throw (ex-info "Semantic job lease was superseded"
                            {:type :semantic/lease-lost :retriable? false :job-id (:semantic.job/id job)})))
          (reset! (:last-renewed worker) {:at t :job-ids (set job-ids)}))))))

(defn- documents-for-jobs [worker jobs]
  (let [built (document/build-symbols (:graph worker) (:project worker) (:settings worker)
                                      (:semantic.job/file-id (first jobs))
                                      (mapv :semantic.job/symbol-id jobs))]
    (when-not (= :ready (:status built))
      (throw (ex-info "Source changed before semantic ingestion"
                      {:type :semantic/source-not-ready :retriable? true
                       :file-id (:semantic.job/file-id (first jobs)) :status (:status built)})))
    (into {} (map (juxt :symbol-id identity)) (:documents built))))

(defn- validate-desired! [job desired]
  (when-not desired
    (throw (ex-info "Semantic symbol no longer exists in its committed file"
                    {:type :semantic/symbol-missing :retriable? true :symbol-id (:semantic.job/symbol-id job)})))
  (let [expected (:semantic.job/document-hash job)]
    (when-not (= expected (:document-hash desired))
      (throw (ex-info "Semantic job was superseded by current graph content"
                      {:type :semantic/job-superseded :retriable? true
                       :symbol-id (:semantic.job/symbol-id job)
                       :expected expected :actual (:document-hash desired)}))))
  desired)

(defn- complete-prepared! [worker prepared]
  (let [completed-at (now worker)
        completions (mapv (fn [{:keys [job desired]}]
                            {:job-id (:semantic.job/id job) :lease-owner (:owner worker)
                             :completed-at completed-at
                             :indexed {:provider reconcile/provider :symbol-id (:symbol-id desired)
                                       :file-id (:file-id desired) :document-hash (:document-hash desired)
                                       :model-revision (:model-revision desired)
                                       :document-version (:document-version desired)
                                       :chunk-count (count (:chunks desired)) :updated-at completed-at}})
                          prepared)
        completed (with-graph-lock worker #(state/complete-jobs! (:graph worker) completions))]
    (mapv (fn [{:keys [job]}]
            {:status (if (contains? completed (:semantic.job/id job)) :completed :superseded)
             :operation (:semantic.job/operation job)})
          prepared)))

(defn- retry-jobs! [worker jobs error]
  (let [jobs (vec jobs)]
    (if (empty? jobs)
      []
      (let [settings (:settings worker)
            failed-at (now worker)
            retriable? (not= false (:retriable? (ex-data error)))
            pf? (provider-failure? error)
            bp? (provider-backpressure? error)
            max-attempts (cond pf? Long/MAX_VALUE retriable? (:max-attempts settings) :else 1)
            err-msg (.getMessage ^Throwable error)
            specs (mapv (fn [job]
                          (let [delay (min (:retry-max-ms settings)
                                           (* (:retry-base-ms settings)
                                              (bit-shift-left 1 (min 20 (max 0 (:semantic.job/attempts job))))))]
                            {:job-id (:semantic.job/id job) :lease-owner (:owner worker)
                             :failed-at failed-at :available-at (+ failed-at delay)
                             :error err-msg :max-attempts max-attempts :consume-attempt? (not pf?)}))
                        jobs)
            results-by-id (with-graph-lock worker #(state/retry-jobs! (:graph worker) specs))]
        (mapv (fn [job]
                (let [r (get results-by-id (:semantic.job/id job))]
                  (when (= :failed (:status r))
                    (binding [*out* *err*]
                      (println (pr-str {:event :semantic-terminal-failure
                                        :symbol-id (:semantic.job/symbol-id job)
                                        :file-id (:semantic.job/file-id job)
                                        :attempts (:attempts r)
                                        :timestamp failed-at :error err-msg}))))
                  {:status (or (:status r) :superseded) :operation (:semantic.job/operation job)
                   :provider-failure? pf? :provider-backpressure? bp? :error error}))
              jobs)))))

(defn- prepare-upsert-group [worker jobs]
  (try
    (let [documents (documents-for-jobs worker jobs)]
      (mapv (fn [job]
              (try
                {:job job :desired (validate-desired! job (get documents (:semantic.job/symbol-id job)))}
                (catch Throwable e
                  (first (retry-jobs! worker [job] e)))))
            jobs))
    (catch Throwable error
      (retry-jobs! worker jobs error))))

(defn- desired-visible? [visible-by-symbol desired]
  (let [expected (mapv visible-projection (:chunks desired))
        actual (mapv visible-projection (get visible-by-symbol (:symbol-id desired)))]
    (and (= (count expected) (count actual)) (= (set expected) (set actual)))))

(defn- visible-documents [worker prepared]
  (visible-symbol-chunks worker (mapv (comp :symbol-id :desired) prepared)))

(defn- await-visibility! [worker jobs fetch-fn pred extra-timeout-data desc]
  (let [deadline (+ (now worker) (:visibility-timeout-ms (:settings worker)))]
    (await-until! worker deadline fetch-fn pred #(renew-leases! worker jobs)
                  (fn [visible]
                    (ex-info (str "Timed out waiting for NextPlaid " desc)
                             (assoc extra-timeout-data
                                    :type :semantic/visibility-timeout :retriable? true
                                    :visible-chunks (count visible)))))))

(defn- ^ExecutorService upload-executor [worker threads]
  (when (> (long threads) 1)
    (let [exec-atom (:executor worker)]
      (or (when-let [^ThreadPoolExecutor ex @exec-atom]
            (when (and (not (.isShutdown ex)) (>= (.getMaximumPoolSize ex) (int threads))) ex))
          (locking exec-atom
            (let [^ThreadPoolExecutor ex @exec-atom]
              (if (and ex (not (.isShutdown ex)) (>= (.getMaximumPoolSize ex) (int threads)))
                ex
                (let [sz (int (max (long threads) (long (or (get-in worker [:settings :update-concurrency]) 1))))
                      factory (reify ThreadFactory
                                (newThread [_ r] (doto (Thread. r "llm-context-semantic-upload") (.setDaemon true))))
                      created (doto (ThreadPoolExecutor. sz sz 30 TimeUnit/SECONDS (LinkedBlockingQueue.) factory)
                                (.allowCoreThreadTimeOut true))]
                  (when ex (.shutdown ex))
                  (reset! exec-atom created)
                  created))))))))

(defn- close-executor! [worker]
  (when-let [exec-atom (:executor worker)]
    (when-let [^ExecutorService ex (first (swap-vals! exec-atom (constantly nil)))]
      (.shutdown ex)
      (.awaitTermination ex 5 TimeUnit/SECONDS))))

(defn- submit-update-wave! [worker ^ExecutorService executor batches]
  (if (or (nil? executor) (<= (count batches) 1))
    (doseq [batch batches] (index/add-documents! (:client worker) batch))
    (let [cs (ExecutorCompletionService. executor)]
      (doseq [batch batches]
        (.submit cs ^Callable (fn [] (index/add-documents! (:client worker) batch))))
      (dotimes [_ (count batches)]
        (try (.get (.take cs))
             (catch ExecutionException e (throw (.getCause e))))))))

(defn- submit-update-batches! [worker jobs batches concurrency max-inflight]
  (let [threads (min (count batches) concurrency)
        executor (upload-executor worker threads)
        ;; Wait for exact provider visibility after each bounded wave so NextPlaid
        ;; never coalesces successive CUDA requests beyond max-inflight.
        {:keys [submit-nanos visibility-nanos]}
        (reduce
         (fn [timings wave]
           (let [wave (vec wave)
                 docs (vec (mapcat identity wave))
                 doc-count (count docs)]
             (when (> doc-count max-inflight)
               (throw (ex-info "Semantic provider requests exceed their in-flight bound"
                               {:type :semantic/inflight-bound-exceeded
                                :request-concurrency (count wave)
                                :inflight-provider-documents doc-count
                                :max-inflight-provider-documents max-inflight})))
             (renew-leases! worker jobs)
             (let [t0 (System/nanoTime)
                   _ (submit-update-wave! worker executor wave)
                   t1 (System/nanoTime)
                   expected (set (map visible-projection docs))
                   sids (distinct (map :symbol-id docs))]
               (await-visibility! worker jobs #(visible-symbol-chunks worker sids)
                                  #(let [actual (set (map visible-projection %))] (every? actual expected))
                                  {:provider-document-count doc-count}
                                  "bounded upsert wave visibility")
               (-> timings
                   (update :submit-nanos + (- t1 t0))
                   (update :visibility-nanos + (- (System/nanoTime) t1))))))
         {:submit-nanos 0 :visibility-nanos 0}
         (partition-all threads batches))]
    {:accepted-documents (count jobs) :submit-nanos submit-nanos :visibility-nanos visibility-nanos}))

(defn- utf8-size [s] (alength (.getBytes ^String s StandardCharsets/UTF_8)))

(defn- skip-initial-visibility? [worker prepared]
  (when-let [fa (:fresh-index? worker)]
    (when @fa
      (let [sem-db (store/semantic-database (:graph worker))]
        (every? (fn [{:keys [job]}]
                  (and (zero? (long (:semantic.job/attempts job 0)))
                       (nil? (d/entid sem-db [:semantic.indexed/id (state/indexed-id reconcile/provider (:semantic.job/symbol-id job))]))))
                prepared)))))

(defn- process-upsert-batch! [worker jobs plan]
  (let [t0 (System/nanoTime)
        prepared-results (mapcat #(prepare-upsert-group worker %)
                                 (partition-by :semantic.job/file-id
                                               (sort-by (juxt :semantic.job/file-id :semantic.job/id) jobs)))
        prepared (filterv :desired prepared-results)
        immediate (filterv :status prepared-results)
        prepared-chunks (vec (mapcat (comp :chunks :desired) prepared))
        prepare-ms (long (/ (- (System/nanoTime) t0) 1000000))
        base-metrics (assoc zero-batch-metrics
                            :prepared-symbol-jobs (count prepared)
                            :prepared-provider-documents (count prepared-chunks)
                            :prepared-text-bytes (reduce + 0 (map (comp utf8-size :text) prepared-chunks))
                            :request-concurrency-effective (:request-concurrency-effective plan)
                            :prepare-ms prepare-ms)]
    (if (empty? prepared)
      {:results immediate :metrics base-metrics}
      (try
        (let [jobs (mapv :job prepared)
              _ (renew-leases! worker jobs)
              skip-vis? (skip-initial-visibility? worker prepared)
              visible (if skip-vis? [] (visible-documents worker prepared))
              vis-by-sym (if (seq visible) (group-by :symbol-id visible) {})
              reusable (if skip-vis? [] (filterv #(desired-visible? vis-by-sym (:desired %)) prepared))
              replacements (if skip-vis? prepared (filterv #(not (desired-visible? vis-by-sym (:desired %))) prepared))
              del-t0 (System/nanoTime)
              del-targets (if (empty? vis-by-sym) [] (filterv #(contains? vis-by-sym %) (map (comp :symbol-id :desired) replacements)))
              _ (when (seq del-targets)
                  (index/delete-symbols! (:client worker) del-targets)
                  (await-visibility! worker (mapv :job replacements)
                                     #(visible-documents worker replacements) empty?
                                     {:symbol-count (count replacements)} "batched replacement deletion"))
              delete-ms (long (/ (- (System/nanoTime) del-t0) 1000000))
              chunks (vec (mapcat (comp :chunks :desired) replacements))
              batches (mapv vec (partition-all (:request-provider-document-limit plan) chunks))
              sub (if (seq batches)
                    (submit-update-batches! worker (mapv :job replacements) batches
                                            (:request-concurrency-effective plan)
                                            (:max-inflight-provider-documents plan))
                    {:accepted-documents 0 :submit-nanos 0 :visibility-nanos 0})
              accepted (:accepted-documents sub)
              upload-ms (long (/ (:submit-nanos sub) 1000000))
              comp-t0 (System/nanoTime)
              results (into immediate (complete-prepared! worker prepared))]
          {:results results
           :metrics (assoc base-metrics
                           :submitted-documents (count replacements)
                           :accepted-documents accepted
                           :reused-documents (count reusable)
                           :submitted-chunks (count chunks)
                           :upload-batches (count batches)
                           :delete-ms delete-ms :upload-ms upload-ms :submit-ms upload-ms
                           :visibility-ms (long (/ (:visibility-nanos sub) 1000000))
                           :completion-ms (long (/ (- (System/nanoTime) comp-t0) 1000000))
                           :request-count (count batches)
                           :request-provider-documents (count chunks)
                           :request-text-bytes (reduce + 0 (map (comp utf8-size :text) chunks))
                           :accepted-symbol-jobs accepted
                           :visible-symbol-jobs (count prepared)
                           :reused-symbol-jobs (count reusable))})
        (catch Throwable error
          {:results (into immediate (retry-jobs! worker (mapv :job prepared) error))
           :metrics (assoc base-metrics
                           :provider-backpressure-count (if (provider-backpressure? error) 1 0)
                           :provider-retry-count (if (provider-failure? error) (count prepared) 0))})))))

(defn prepare!
  "Recover state, reconcile graph changes, verify the exact model, and declare
  the project index before consuming jobs."
  [worker]
  (let [t (now worker)
        recovered (with-graph-lock worker #(state/recover-expired-leases! (:graph worker) reconcile/provider t))
        health (index/index-health (:client worker))]
    (when-not (:ready? health)
      (set-watermark! worker {:state :degraded :last-error-at t :last-error "NextPlaid or its pinned model is not ready"})
      (throw (ex-info "NextPlaid or its pinned LateOn model is not ready"
                      {:type :semantic/not-ready :retriable? true :health (dissoc health :raw)})))
    (let [index-state (index/ensure-index! (:client worker))
          generation (ensure-index-generation! worker index-state)
          planned (reconcile/reconcile! (:graph worker) (:project worker) (:config worker) t)]
      (set-watermark! worker {:state :idle :graph-revision (:graph-revision planned)})
      {:recovered recovered :planned planned :health health :generation generation})))

(defn- process-delete-batch! [worker deletes]
  (if (empty? deletes)
    []
    (try
      (renew-leases! worker deletes)
      (let [present (vec (distinct (keep :symbol-id (visible-symbol-chunks worker (mapv :semantic.job/symbol-id deletes)))))]
        (when (seq present)
          (index/delete-symbols! (:client worker) present)
          (await-visibility! worker deletes #(visible-symbol-chunks worker present) empty?
                             {:symbol-count (count present)} "batched deletion")))
      (let [completed-at (now worker)
            completed (with-graph-lock worker
                        #(state/complete-jobs! (:graph worker)
                                               (mapv (fn [j] {:job-id (:semantic.job/id j) :lease-owner (:owner worker)
                                                              :indexed nil :completed-at completed-at})
                                                     deletes)))]
        (mapv (fn [j] {:status (if (contains? completed (:semantic.job/id j)) :completed :superseded)
                       :operation (:semantic.job/operation j)})
              deletes))
      (catch Throwable error
        (retry-jobs! worker deletes error)))))

(defn process-once!
  "Lease and synchronously process one bounded job batch."
  [worker]
  (let [t (now worker)
        settings (:settings worker)]
    (when (seq (with-graph-lock worker #(state/dirty-records (:graph worker) reconcile/provider)))
      (reconcile/reconcile! (:graph worker) (:project worker) (:config worker) t))
    (with-graph-lock worker #(state/recover-expired-leases! (:graph worker) reconcile/provider t))
    (let [plan (ingestion-plan worker)
          jobs (with-graph-lock worker #(state/lease-jobs! (:graph worker) reconcile/provider (:owner worker)
                                                           t (:lease-ms settings) (:lease-symbol-limit plan)))]
      (if (empty? jobs)
        {:leased 0 :completed 0 :retried 0 :failed 0 :superseded 0
         :leased-symbol-jobs 0 :request-concurrency-effective (:request-concurrency-effective plan)
         :ingestion-plan plan}
        (do
          (reset! (:last-renewed worker) {:at nil :job-ids #{}})
          (set-watermark! worker {:state :indexing})
          (let [upserts (filterv #(= :upsert (:semantic.job/operation %)) jobs)
                deletes (filterv #(= :delete (:semantic.job/operation %)) jobs)
                invalid (remove #(#{:upsert :delete} (:semantic.job/operation %)) jobs)
                upsert-res (process-upsert-batch! worker upserts plan)
                results (into (:results upsert-res)
                              (concat (process-delete-batch! worker deletes)
                                      (retry-jobs! worker invalid
                                                   (ex-info "Unknown semantic job operation"
                                                            {:type :semantic/invalid-job :retriable? false}))))
                bp-err (some #(when (:provider-backpressure? %) (:error %)) results)
                _ (when bp-err (record-provider-backpressure! worker bp-err))
                _ (when (and (nil? bp-err) (pos? (get-in upsert-res [:metrics :request-count] 0)))
                    (record-provider-success! worker))
                pf-err (some #(when (and (:provider-failure? %) (not (:provider-backpressure? %))) (:error %)) results)
                _ (when pf-err
                    (throw (ex-info "Semantic provider became unavailable; jobs were returned to pending"
                                    {:type :semantic/provider-unavailable :retriable? true}
                                    pf-err)))
                freqs (frequencies (map :status results))
                eff-plan (cond-> (assoc plan :backpressure @(:backpressure worker))
                           bp-err (assoc :request-concurrency-effective 1))
                summary (merge {:leased (count jobs) :leased-symbol-jobs (count jobs)
                                :completed (get freqs :completed 0) :retried (get freqs :pending 0)
                                :failed (get freqs :failed 0) :superseded (get freqs :superseded 0)}
                               (:metrics upsert-res)
                               {:ingestion-plan eff-plan
                                :request-concurrency-effective (:request-concurrency-effective eff-plan)})
                wm-rev (with-graph-lock worker #(document/graph-revision (store/database (:graph worker))))]
            (set-watermark! worker
                            (merge {:graph-revision wm-rev}
                                   (cond
                                     bp-err {:state :degraded :last-error-at (now worker)
                                             :last-error "NextPlaid ingestion queue is applying backpressure"}
                                     (pos? (:failed summary)) {:state :degraded :last-error-at (now worker)
                                                               :last-error "One or more semantic jobs exhausted retries"}
                                     :else {:state :ready :last-success-at (now worker)})))
            summary))))))

(defn- report-progress! [worker result]
  (let [t (now worker)
        before @(:progress worker)
        snapshot (swap! (:progress worker) semantic-progress/record result t)]
    (when (and (:progress-fn worker)
               (or (pos? (:leased result))
                   (not= (:recent-completed-symbols-per-second before)
                         (:recent-completed-symbols-per-second snapshot))))
      ((:progress-fn worker) (assoc snapshot :phase :semantic-indexing)))))

(defn- assert-provider-health! [worker]
  (let [t (now worker)
        interval (max 1000 (long (or (get-in worker [:settings :health-timeout-ms]) 2000)))]
    (when (>= (- t @(:last-health-at worker)) interval)
      (let [health (index/index-health (:client worker))]
        (reset! (:last-health-at worker) t)
        (when-not (:ready? health)
          (throw (ex-info "NextPlaid became unhealthy"
                          {:type :semantic/provider-unavailable :retriable? true
                           :health (dissoc health :raw)})))))))

(defn run!
  "Prepare and consume jobs until stop! is requested."
  [worker]
  (try
    (prepare! worker)
    (while (not @(:stop? worker))
      (assert-provider-health! worker)
      (let [result (process-once! worker)]
        (report-progress! worker result)
        (when (zero? (:leased result))
          (sleep! worker (:idle-poll-ms (:settings worker))))))
    :stopped
    (finally (close-executor! worker))))

(defn stop! [worker]
  (reset! (:stop? worker) true)
  (close-executor! worker)
  nil)

(defn create
  ([graph project config client] (create graph project config client {}))
  ([graph project config client {:keys [owner now-fn sleep-fn progress-fn settings]}]
   (let [now-fn (or now-fn #(System/currentTimeMillis))]
     {:graph graph :project project :config config
      :settings (or settings (get-in config [:semantic :lateon-code]))
      :client client :owner (or owner (str (UUID/randomUUID)))
      :now-fn now-fn :sleep-fn (or sleep-fn #(Thread/sleep %)) :progress-fn progress-fn
      :last-health-at (atom 0) :last-renewed (atom {:at nil :job-ids #{}})
      :executor (atom nil) :fresh-index? (atom false)
      :backpressure (atom {:limited? false :cooldown-until 0 :successful-groups 0
                           :count 0 :last-reduction-at nil :last-reduction-reason nil})
      :progress (atom (semantic-progress/initial (now-fn)))
      :stop? (atom false)})))
