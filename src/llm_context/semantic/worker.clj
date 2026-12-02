(ns llm-context.semantic.worker
  "Single-writer background consumer for durable LateOn jobs."
  (:refer-clojure :exclude [run!])
  (:require [datalevin.core :as d]
            [llm-context.graph.read :as graph-read]
            [llm-context.semantic.document :as document]
            [llm-context.semantic.ingestion-plan :as ingestion-plan]
            [llm-context.semantic.index :as index]
            [llm-context.semantic.progress :as semantic-progress]
            [llm-context.semantic.reconcile :as reconcile]
            [llm-context.semantic.state :as state]
            [llm-context.storage :as storage]
            [llm-context.store :as store])
  (:import [java.nio.charset StandardCharsets]
           [java.util UUID]
           [java.util.concurrent Callable ExecutionException
            ExecutorCompletionService ExecutorService LinkedBlockingQueue
            ThreadFactory ThreadPoolExecutor TimeUnit]))

(defn- now [worker]
  ((:now-fn worker)))

(defn- sleep! [worker milliseconds]
  ((:sleep-fn worker) milliseconds))

(def ^:private inventory-batch-size 128)

(defn- generation-symbol-id [generation]
  (str "semantic-generation:" generation))

(defn- generation-document [settings generation]
  (let [symbol-id (generation-symbol-id generation)]
    {:id (str symbol-id "#chunk-000")
     :symbol-id symbol-id
     :file-id "semantic-generation"
     :document-hash (str "generation:" generation)
     :model-revision (:model-revision settings)
     :document-version (:document-version settings)
     :chunk-index 0
     :chunk-count 1
     :text "llm-context semantic index generation marker"}))

(defn- with-graph-lock [worker f]
  (locking (:graph worker)
    (f)))

(defn- matching-indexed-record?
  [visible-by-symbol indexed]
  (let [chunks (get visible-by-symbol (:semantic.indexed/symbol-id indexed))
        expected-count (:semantic.indexed/chunk-count indexed)
        matching-count
        (count
         (filter #(and (= (:semantic.indexed/document-hash indexed)
                          (:document-hash %))
                       (= (:semantic.indexed/model-revision indexed)
                          (:model-revision %))
                       (= (:semantic.indexed/document-version indexed)
                          (:document-version %)))
                 chunks))]
    (and (= expected-count matching-count)
         (= expected-count (count chunks)))))

(defn- indexed-inventory-valid?
  [worker indexed-records]
  (every?
   true?
   (for [batch (partition-all inventory-batch-size indexed-records)
         :let [visible-by-symbol
               (group-by :symbol-id
                         (index/indexed-documents
                          (:client worker)
                          (mapv :semantic.indexed/symbol-id batch)))]]
     (every? #(matching-indexed-record? visible-by-symbol %) batch))))

(defn- generation-visible?
  [worker generation]
  (let [expected (generation-document (:settings worker) generation)
        attributes [:id :symbol-id :file-id :document-hash :model-revision
                    :document-version :chunk-index :chunk-count]
        visible (index/indexed-documents
                 (:client worker) [(:symbol-id expected)])]
    (and (= 1 (count visible))
         (= (select-keys expected attributes)
            (select-keys (first visible) attributes)))))

(defn- await-until!
  "Poll `fetch-fn` until `done?` holds or `deadline` expires, sleeping with
  bounded exponential backoff starting at 25ms (capped by `max-poll-ms`)."
  [worker deadline fetch-fn done? on-tick on-timeout]
  (let [max-poll (max 1 (long (or (get-in worker [:settings :visibility-poll-ms]) 250)))
        initial-poll (min max-poll 25)]
    (loop [wait-ms initial-poll]
      (when on-tick
        (on-tick))
      (let [value (fetch-fn)]
        (cond
          (done? value) value
          (>= (now worker) deadline) (throw (on-timeout value))
          :else
          (do
            (sleep! worker wait-ms)
            (recur (min max-poll (* 2 wait-ms)))))))))

(defn- await-generation! [worker generation]
  (let [deadline (+ (now worker)
                    (get-in worker [:settings :visibility-timeout-ms]))]
    (await-until!
     worker deadline
     #(generation-visible? worker generation)
     true?
     nil
     (fn [_]
       (ex-info "Timed out waiting for NextPlaid generation marker"
                {:type :semantic/visibility-timeout
                 :retriable? true
                 :index-generation generation})))))

(defn- create-generation! [worker]
  (let [generation (str (UUID/randomUUID))]
    (index/add-documents!
     (:client worker) [(generation-document (:settings worker) generation)])
    (await-generation! worker generation)
    generation))

(defn- invalidate-semantic-state! [worker]
  (with-graph-lock
    worker
    #(do
       (store/reset-semantic-state! (:graph worker))
       (reconcile/mark-full! (:graph worker)))))

(defn- ensure-index-generation!
  [worker index-state]
  (let [watermark (state/watermark (:graph worker) reconcile/provider)
        generation (:semantic.watermark/index-generation watermark)
        indexed-records (state/indexed-records (:graph worker)
                                               reconcile/provider)
        generation-valid? (and generation
                               (generation-visible? worker generation))
        inventory-valid? (and (not (:created? index-state))
                              (or generation-valid?
                                  (indexed-inventory-valid?
                                   worker indexed-records)))
        invalidated? (or (:created? index-state)
                         (and generation (not generation-valid?))
                         (and (seq indexed-records) (not inventory-valid?)))]
    (when invalidated?
      (invalidate-semantic-state! worker))
    (when-let [fresh-atom (:fresh-index? worker)]
      (reset! fresh-atom (boolean (:created? index-state))))
    (let [active-generation (if generation-valid?
                              generation
                              (create-generation! worker))]
      (with-graph-lock
        worker
        #(state/record-watermark!
          (:graph worker)
          {:provider reconcile/provider
           :state :idle
           :index-generation active-generation}))
      {:generation active-generation
       :created? (:created? index-state)
       :inventory-verified? inventory-valid?
       :invalidated? invalidated?})))

(defn- retry-delay [settings attempts]
  (let [shift (min 20 (max 0 attempts))
        calculated (* (:retry-base-ms settings)
                      (bit-shift-left 1 shift))]
    (min (:retry-max-ms settings) calculated)))

(defn provider-failure?
  "True when an error describes provider/runtime availability rather than one
  poison document. These failures open the supervisor circuit and must not
  exhaust per-document retry budgets."
  [error]
  (let [{:keys [type status]} (ex-data error)]
    (or (contains? #{:next-plaid/transport-error
                     :semantic/not-ready
                     :semantic/visibility-timeout
                     :semantic/runtime-exited
                     :semantic/runtime-timeout
                     :accelerator/runtime-unavailable}
                   type)
        (and (= :next-plaid/api-error type)
             (or (= 429 status) (<= 500 (long (or status 0)) 599))))))

(defn provider-backpressure?
  "True for provider responses classified as bounded queue saturation."
  [error]
  (let [{:keys [type status]} (ex-data error)]
    (and (= :next-plaid/api-error type)
         (contains? #{429 503} status))))

(defn- record-provider-backpressure! [worker error]
  (let [time (now worker)
        cooldown (long (get-in worker [:settings :backpressure-cooldown-ms]))]
    (swap! (:backpressure worker)
           (fn [current]
             (-> current
                 (assoc :limited? true
                        :cooldown-until (+ time cooldown)
                        :successful-groups 0
                        :last-reduction-at time
                        :last-reduction-reason
                        (or (:code (ex-data error))
                            (:status (ex-data error))
                            :provider-backpressure))
                 (update :count (fnil inc 0)))))))

(defn- record-provider-success! [worker]
  (let [time (now worker)
        required
        (long (get-in worker [:settings :backpressure-recovery-successes]))]
    (swap! (:backpressure worker)
           (fn [{:keys [limited? cooldown-until successful-groups] :as current}]
             (if (and limited? (>= time (long cooldown-until)))
               (let [successes (inc (long successful-groups))]
                 (if (>= successes required)
                   (assoc current :limited? false :successful-groups successes)
                   (assoc current :successful-groups successes)))
               current)))))

(defn- effective-request-concurrency [worker configured]
  (if (:limited? @(:backpressure worker))
    1
    configured))

(defn- pending-operation-mix [worker]
  (with-graph-lock
    worker
    #(graph-read/semantic-pending-operation-counts
      (store/semantic-database (:graph worker)) reconcile/provider)))

(defn- ingestion-plan [worker]
  (let [settings (:settings worker)
        operation-mix (pending-operation-mix worker)
        pending (reduce + 0 (vals operation-mix))
        selected
        (ingestion-plan/plan
         {:pending-symbol-jobs pending
          ;; Until documents are rendered, one document per symbol is the
          ;; deterministic lower-bound estimate. Runtime submission still
          ;; enforces the exact rendered document bound.
          :pending-provider-documents-estimate pending
          :operation-mix operation-mix
          :accelerator (:accelerator settings)
          :provider-version (:next-plaid-version settings)
          :configured-request-batch (:update-batch-size settings)
          :configured-request-concurrency (:update-concurrency settings)
          :configured-max-inflight-documents
          (* (:update-batch-size settings) (:update-concurrency settings))
          :profile (:ingestion-profile settings)
          :previous-profile @(:active-profile worker)
          :cold-ingestion (:cold-ingestion settings)})
        effective
        (effective-request-concurrency
         worker (:request-concurrency-limit selected))
        selected (assoc selected
                        :request-concurrency-effective effective
                        :backpressure @(:backpressure worker))]
    (reset! (:active-profile worker) (:profile selected))
    selected))

(defn- renew-leases! [worker jobs]
  (when (seq jobs)
    (let [settings (:settings worker)
          time (now worker)
          interval (max 1000 (quot (long (:lease-ms settings)) 3))
          prev @(:last-renewed worker)
          job-ids (mapv :semantic.job/id jobs)]
      (when-not (and (:at prev)
                     (every? (:job-ids prev) job-ids)
                     (< (- (long time) (long (:at prev))) interval))
        (let [renewed
              (with-graph-lock
                worker
                #(state/renew-job-leases!
                  (:graph worker) job-ids (:owner worker) time
                  (:lease-ms settings)))]
          (doseq [job jobs]
            (when-not (contains? renewed (:semantic.job/id job))
              (throw
               (ex-info "Semantic job lease was superseded"
                        {:type :semantic/lease-lost
                         :retriable? false
                         :job-id (:semantic.job/id job)}))))
          (reset! (:last-renewed worker)
                  {:at time :job-ids (set job-ids)}))))))

(defn- documents-for-jobs [worker jobs]
  (let [settings (:settings worker)
        rev (:model-revision settings)
        ver (:document-version settings)
        cached (into {}
                     (keep (fn [job]
                             (let [sid (:semantic.job/symbol-id job)]
                               (when-let [doc (reconcile/take-handoff-document
                                               reconcile/provider sid
                                               (:semantic.job/document-hash job)
                                               rev ver)]
                                 [sid doc]))))
                     jobs)
        missing-ids (into []
                          (comp (map :semantic.job/symbol-id)
                                (remove #(contains? cached %)))
                          jobs)]
    (if (empty? missing-ids)
      cached
      (let [built (document/build-symbols
                   (:graph worker) (:project worker) settings
                   (:semantic.job/file-id (first jobs))
                   missing-ids)]
        (when-not (= :ready (:status built))
          (throw
           (ex-info "Source changed before semantic ingestion"
                    {:type :semantic/source-not-ready
                     :retriable? true
                     :file-id (:semantic.job/file-id (first jobs))
                     :status (:status built)})))
        (into cached (map (juxt :symbol-id identity)) (:documents built))))))

(defn- validate-desired! [job desired]
  (when-not desired
    (throw
     (ex-info "Semantic symbol no longer exists in its committed file"
              {:type :semantic/symbol-missing
               :retriable? true
               :symbol-id (:semantic.job/symbol-id job)})))
  (let [expected (:semantic.job/document-hash job)]
    (when-not (= expected (:document-hash desired))
      (throw
       (ex-info "Semantic job was superseded by current graph content"
                {:type :semantic/job-superseded
                 :retriable? true
                 :symbol-id (:semantic.job/symbol-id job)
                 :expected expected
                 :actual (:document-hash desired)}))))
  desired)

(defn- indexed-record [worker desired]
  {:provider reconcile/provider
   :symbol-id (:symbol-id desired)
   :file-id (:file-id desired)
   :document-hash (:document-hash desired)
   :model-revision (:model-revision desired)
   :document-version (:document-version desired)
   :chunk-count (count (:chunks desired))
   :updated-at (now worker)})

(defn- complete-prepared! [worker prepared]
  (let [completed-at (now worker)
        completions
        (mapv (fn [{:keys [job desired]}]
                {:job-id (:semantic.job/id job)
                 :lease-owner (:owner worker)
                 :indexed (indexed-record worker desired)
                 :completed-at completed-at})
              prepared)
        completed
        (with-graph-lock
          worker
          #(state/complete-jobs! (:graph worker) completions))]
    (mapv (fn [{:keys [job]}]
            {:status (if (contains? completed (:semantic.job/id job))
                       :completed :superseded)
             :operation (:semantic.job/operation job)})
          prepared)))

(defn- retry-job! [worker job error]
  (let [settings (:settings worker)
        attempts (:semantic.job/attempts job)
        failed-at (now worker)
        retriable? (not= false (:retriable? (ex-data error)))
        provider-failure? (provider-failure? error)
        backpressure? (provider-backpressure? error)
        max-attempts (cond
                       provider-failure? Long/MAX_VALUE
                       retriable? (:max-attempts settings)
                       :else 1)
        available-at (+ failed-at (retry-delay settings attempts))
        result
        (with-graph-lock
          worker
          #(state/retry-job!
            (:graph worker)
            {:job-id (:semantic.job/id job)
             :lease-owner (:owner worker)
             :failed-at failed-at
             :available-at available-at
             :error (.getMessage ^Throwable error)
             :max-attempts max-attempts
             :consume-attempt? (not provider-failure?)}))]
    (when (= :failed (:status result))
      (binding [*out* *err*]
        (println
         (pr-str
          {:event :semantic-terminal-failure
           :symbol-id (:semantic.job/symbol-id job)
           :file-id (:semantic.job/file-id job)
           :attempts (:attempts result)
           :timestamp failed-at
           :error (.getMessage ^Throwable error)}))))
    {:status (or (:status result) :superseded)
     :operation (:semantic.job/operation job)
     :provider-failure? provider-failure?
     :provider-backpressure? backpressure?
     :error error}))

(defn- retry-jobs! [worker jobs error]
  (let [jobs (vec jobs)]
    (if (empty? jobs)
      []
      (let [settings (:settings worker)
            failed-at (now worker)
            retriable? (not= false (:retriable? (ex-data error)))
            provider-failure? (provider-failure? error)
            backpressure? (provider-backpressure? error)
            max-attempts (cond
                           provider-failure? Long/MAX_VALUE
                           retriable? (:max-attempts settings)
                           :else 1)
            err-msg (.getMessage ^Throwable error)
            specs (mapv (fn [job]
                          {:job-id (:semantic.job/id job)
                           :lease-owner (:owner worker)
                           :failed-at failed-at
                           :available-at (+ failed-at (retry-delay settings (:semantic.job/attempts job)))
                           :error err-msg
                           :max-attempts max-attempts
                           :consume-attempt? (not provider-failure?)})
                        jobs)
            results-by-id (with-graph-lock
                            worker
                            #(state/retry-jobs! (:graph worker) specs))]
        (mapv (fn [job]
                (let [r (get results-by-id (:semantic.job/id job))]
                  (when (= :failed (:status r))
                    (binding [*out* *err*]
                      (println
                       (pr-str
                        {:event :semantic-terminal-failure
                         :symbol-id (:semantic.job/symbol-id job)
                         :file-id (:semantic.job/file-id job)
                         :attempts (:attempts r)
                         :timestamp failed-at
                         :error err-msg}))))
                  {:status (or (:status r) :superseded)
                   :operation (:semantic.job/operation job)
                   :provider-failure? provider-failure?
                   :provider-backpressure? backpressure?
                   :error error}))
              jobs)))))

(defn- safely [worker job f]
  (try
    (f)
    (catch Throwable error
      (retry-job! worker job error))))

(defn- prepare-upsert-group [worker jobs]
  (try
    (let [documents (documents-for-jobs worker jobs)]
      (mapv
       (fn [job]
         (safely
          worker job
          #(let [desired (validate-desired!
                          job (get documents (:semantic.job/symbol-id job)))]
             {:job job :desired desired})))
       jobs))
    (catch Throwable error
      (retry-jobs! worker jobs error))))

(def ^:private visible-attributes
  [:id :symbol-id :file-id :document-hash :model-revision
   :document-version :chunk-index :chunk-count])

(defn- desired-visible?
  [visible-by-symbol desired]
  (let [expected (mapv #(select-keys % visible-attributes)
                       (:chunks desired))
        actual (mapv #(select-keys % visible-attributes)
                     (get visible-by-symbol (:symbol-id desired)))]
    (and (= (count expected) (count actual))
         (= (set expected) (set actual)))))

(defn- visible-symbol-chunks
  [worker symbol-ids]
  (vec
   (mapcat
    #(index/indexed-documents (:client worker) %)
    (partition-all inventory-batch-size symbol-ids))))

(defn- visible-documents
  [worker prepared]
  (visible-symbol-chunks worker (mapv (comp :symbol-id :desired) prepared)))

(defn- visible-provider-documents
  [worker documents]
  (visible-symbol-chunks worker (distinct (map :symbol-id documents))))

(defn- provider-documents-visible?
  [visible documents]
  (let [expected (set (map #(select-keys % visible-attributes) documents))
        actual (set (map #(select-keys % visible-attributes) visible))]
    (every? actual expected)))

(defn- await-documents!
  [worker prepared predicate description]
  (let [jobs (mapv :job prepared)
        deadline (+ (now worker) (:visibility-timeout-ms (:settings worker)))]
    (await-until!
     worker deadline
     #(visible-documents worker prepared)
     predicate
     #(renew-leases! worker jobs)
     (fn [visible]
       (ex-info (str "Timed out waiting for NextPlaid " description)
                {:type :semantic/visibility-timeout
                 :retriable? true
                 :symbol-count (count prepared)
                 :visible-chunks (count visible)})))))

(defn- await-provider-documents!
  [worker jobs documents description]
  (let [deadline (+ (now worker) (:visibility-timeout-ms (:settings worker)))]
    (await-until!
     worker deadline
     #(visible-provider-documents worker documents)
     #(provider-documents-visible? % documents)
     #(renew-leases! worker jobs)
     (fn [visible]
       (ex-info (str "Timed out waiting for NextPlaid " description)
                {:type :semantic/visibility-timeout
                 :retriable? true
                 :provider-document-count (count documents)
                 :visible-chunks (count visible)})))))

(defn- ^ExecutorService upload-executor [worker threads]
  (when (> (long threads) 1)
    (let [exec-atom (:executor worker)]
      (or (when-let [^ThreadPoolExecutor existing @exec-atom]
            (when (and (not (.isShutdown existing))
                       (>= (.getMaximumPoolSize existing) (int threads)))
              existing))
          (locking exec-atom
            (let [^ThreadPoolExecutor existing @exec-atom]
              (if (and existing
                       (not (.isShutdown existing))
                       (>= (.getMaximumPoolSize existing) (int threads)))
                existing
                (let [pool-size
                      (int (max (long threads)
                                (long (or (get-in worker [:settings :update-concurrency]) 1))
                                (long (or (get-in worker [:settings :cold-ingestion :update-concurrency]) 1))))
                      factory (reify ThreadFactory
                                (newThread [_ r]
                                  (doto (Thread. r "llm-context-semantic-upload")
                                    (.setDaemon true))))
                      executor (doto (ThreadPoolExecutor.
                                      pool-size pool-size
                                      30 TimeUnit/SECONDS
                                      (LinkedBlockingQueue.)
                                      factory)
                                 (.allowCoreThreadTimeOut true))]
                  (when existing
                    (.shutdown existing))
                  (reset! exec-atom executor)
                  executor))))))))

(defn- close-executor! [worker]
  (when-let [exec-atom (:executor worker)]
    (when-let [^ExecutorService executor (first (swap-vals! exec-atom (constantly nil)))]
      (.shutdown executor)
      (.awaitTermination executor 5 TimeUnit/SECONDS))))

(defn- submit-update-wave!
  [worker ^ExecutorService executor batches]
  (if (or (nil? executor) (<= (count batches) 1))
    (doseq [batch batches]
      (index/add-documents! (:client worker) batch))
    (let [completions (ExecutorCompletionService. executor)]
      (doseq [batch batches]
        (.submit completions
                 ^Callable
                 (fn []
                   (index/add-documents! (:client worker) batch))))
      (dotimes [_ (count batches)]
        (let [future (.take completions)]
          (try
            (.get future)
            (catch ExecutionException error
              (throw (.getCause error)))))))))

(defn- submit-update-batches!
  [worker jobs batches concurrency max-inflight]
  (let [threads (min (count batches) concurrency)
        executor (upload-executor worker threads)
        ;; A 202 response means queued, not physically indexed. Submit bounded
        ;; concurrent waves and wait for exact provider visibility before
        ;; releasing the next wave. This makes max-inflight cover accepted work,
        ;; preventing NextPlaid from coalescing successive CUDA requests into a
        ;; physical batch larger than the configured memory bound.
        {:keys [submit-nanos visibility-nanos]}
        (reduce
         (fn [timings wave]
           (let [wave (vec wave)
                 documents (vec (mapcat identity wave))
                 document-count (count documents)]
             (when (> document-count max-inflight)
               (throw
                (ex-info
                 "Semantic provider requests exceed their in-flight bound"
                 {:type :semantic/inflight-bound-exceeded
                  :request-concurrency (count wave)
                  :inflight-provider-documents document-count
                  :max-inflight-provider-documents max-inflight})))
             (renew-leases! worker jobs)
             (let [submit-start (System/nanoTime)]
               (submit-update-wave! worker executor wave)
               (let [after-submit (System/nanoTime)]
                 (await-provider-documents!
                  worker jobs documents "bounded upsert wave visibility")
                 (-> timings
                     (update :submit-nanos + (- after-submit submit-start))
                     (update :visibility-nanos +
                             (- (System/nanoTime) after-submit)))))))
         {:submit-nanos 0 :visibility-nanos 0}
         (partition-all threads batches))
        accepted-documents (count jobs)]
    {:accepted-documents accepted-documents
     :submit-nanos submit-nanos
     :visibility-nanos visibility-nanos}))

(defn- utf8-size [value]
  (alength (.getBytes ^String value StandardCharsets/UTF_8)))

(defn- skip-initial-visibility? [worker prepared]
  (when-let [fresh-atom (:fresh-index? worker)]
    (when @fresh-atom
      (let [sem-db (store/semantic-database (:graph worker))]
        (every? (fn [{:keys [job]}]
                  (and (zero? (long (:semantic.job/attempts job 0)))
                       (nil? (d/entid sem-db
                                      [:semantic.indexed/id
                                       (state/indexed-id reconcile/provider
                                                         (:semantic.job/symbol-id job))]))))
                prepared)))))

(defn- process-upsert-batch! [worker jobs plan]
  (let [prepare-start (System/nanoTime)
        prepared-results
        (mapcat #(prepare-upsert-group worker %)
                (partition-by
                 :semantic.job/file-id
                 (sort-by (juxt :semantic.job/file-id :semantic.job/id) jobs)))
        prepared (filterv :desired prepared-results)
        immediate (filterv :status prepared-results)
        prepared-chunks (vec (mapcat (comp :chunks :desired) prepared))
        prepared-bytes (reduce + 0 (map (comp utf8-size :text)
                                         prepared-chunks))
        prepare-ms (long (/ (- (System/nanoTime) prepare-start) 1000000))
        base-metrics
        {:prepared-symbol-jobs (count prepared)
         :prepared-provider-documents (count prepared-chunks)
         :prepared-text-bytes prepared-bytes
         :request-concurrency-effective
         (:request-concurrency-effective plan)}]
    (if (empty? prepared)
      {:results immediate
       :metrics (merge base-metrics
                       {:submitted-documents 0 :submitted-chunks 0
                        :accepted-documents 0 :reused-documents 0
                        :upload-batches 0 :delete-ms 0 :upload-ms 0
                        :prepare-ms prepare-ms :submit-ms 0
                        :visibility-ms 0 :completion-ms 0
                        :request-count 0 :request-provider-documents 0
                        :request-text-bytes 0 :accepted-symbol-jobs 0
                        :visible-symbol-jobs 0 :reused-symbol-jobs 0
                        :provider-backpressure-count 0
                        :provider-retry-count 0})}
      (try
        (let [jobs (mapv :job prepared)
              _ (renew-leases! worker jobs)
              skip-vis? (skip-initial-visibility? worker prepared)
              visible (if skip-vis?
                        []
                        (visible-documents worker prepared))
              visible-by-symbol (if (seq visible)
                                  (group-by :symbol-id visible)
                                  {})
              {:keys [reusable replacements]}
              (if skip-vis?
                {:reusable [] :replacements prepared}
                (reduce
                 (fn [acc entry]
                   (if (desired-visible? visible-by-symbol (:desired entry))
                     (update acc :reusable conj entry)
                     (update acc :replacements conj entry)))
                 {:reusable [] :replacements []}
                 prepared))
              replacement-jobs (mapv :job replacements)
              symbols (mapv (comp :symbol-id :desired) replacements)
              delete-start (System/nanoTime)
              delete-targets (if (empty? visible-by-symbol)
                               []
                               (filterv #(contains? visible-by-symbol %) symbols))
              _ (when (seq delete-targets)
                  (index/delete-symbols! (:client worker) delete-targets)
                  (await-documents! worker replacements empty?
                                    "batched replacement deletion"))
              delete-ms (long (/ (- (System/nanoTime) delete-start) 1000000))
              chunks (vec (mapcat (comp :chunks :desired) replacements))
              request-bytes (reduce + 0 (map (comp utf8-size :text) chunks))
              batches (mapv vec
                            (partition-all
                             (:request-provider-document-limit plan) chunks))
              submission (if (seq batches)
                           (submit-update-batches!
                            worker replacement-jobs batches
                            (:request-concurrency-effective plan)
                            (:max-inflight-provider-documents plan))
                           {:accepted-documents 0
                            :submit-nanos 0
                            :visibility-nanos 0})
              accepted-documents (:accepted-documents submission)
              upload-ms (long (/ (:submit-nanos submission) 1000000))
              visibility-ms (long (/ (:visibility-nanos submission) 1000000))
              completion-start (System/nanoTime)
              results (into immediate (complete-prepared! worker prepared))
              completion-ms
              (long (/ (- (System/nanoTime) completion-start) 1000000))]
          {:results results
           :metrics
           (merge base-metrics
                  {:submitted-documents (count replacements)
                   :accepted-documents accepted-documents
                   :reused-documents (count reusable)
                   :submitted-chunks (count chunks)
                   :upload-batches (count batches)
                   :delete-ms delete-ms
                   :upload-ms upload-ms
                   :prepare-ms prepare-ms
                   :submit-ms upload-ms
                   :visibility-ms visibility-ms
                   :completion-ms completion-ms
                   :request-count (count batches)
                   :request-provider-documents (count chunks)
                   :request-text-bytes request-bytes
                   :accepted-symbol-jobs accepted-documents
                   :visible-symbol-jobs (count prepared)
                   :reused-symbol-jobs (count reusable)
                   :provider-backpressure-count 0
                   :provider-retry-count 0})})
        (catch Throwable error
          (let [provider-failure? (provider-failure? error)
                backpressure? (provider-backpressure? error)]
            {:results
             (into immediate
                   (retry-jobs! worker (mapv :job prepared) error))
             :metrics
             (merge base-metrics
                    {:submitted-documents 0 :submitted-chunks 0
                     :accepted-documents 0 :reused-documents 0
                     :upload-batches 0 :delete-ms 0 :upload-ms 0
                     :prepare-ms prepare-ms :submit-ms 0
                     :visibility-ms 0 :completion-ms 0
                     :request-count 0 :request-provider-documents 0
                     :request-text-bytes 0 :accepted-symbol-jobs 0
                     :visible-symbol-jobs 0 :reused-symbol-jobs 0
                     :provider-backpressure-count (if backpressure? 1 0)
                     :provider-retry-count
                     (if provider-failure? (count prepared) 0)})}))))))

(defn prepare!
  "Recover state, reconcile graph changes, verify the exact model, and declare
  the project index before consuming jobs."
  [worker]
  (let [time (now worker)
        recovered (with-graph-lock
                    worker
                    #(state/recover-expired-leases!
                      (:graph worker) reconcile/provider time))
        health (index/index-health (:client worker))]
    (when-not (:ready? health)
      (with-graph-lock
        worker
        #(state/record-watermark!
          (:graph worker)
          {:provider reconcile/provider
           :state :degraded
           :last-error-at time
           :last-error "NextPlaid or its pinned model is not ready"}))
      (throw
       (ex-info "NextPlaid or its pinned LateOn model is not ready"
                {:type :semantic/not-ready
                 :retriable? true
                 :health (dissoc health :raw)})))
    (let [index-state (index/ensure-index! (:client worker))
          generation (ensure-index-generation! worker index-state)
          planned (reconcile/reconcile! (:graph worker)
                                        (:project worker)
                                        (:config worker)
                                        time)]
    (with-graph-lock
      worker
      #(state/record-watermark!
        (:graph worker)
        {:provider reconcile/provider :state :idle
         :graph-revision (:graph-revision planned)}))
      {:recovered recovered :planned planned :health health
       :generation generation})))

(defn- process-delete-batch! [worker deletes]
  (if (empty? deletes)
    []
    (try
      (renew-leases! worker deletes)
      (let [symbol-ids (mapv :semantic.job/symbol-id deletes)
            visible (visible-symbol-chunks worker symbol-ids)
            present-ids (vec (distinct (keep :symbol-id visible)))]
        (when (seq present-ids)
          (index/delete-symbols! (:client worker) present-ids)
          (let [deadline (+ (now worker) (:visibility-timeout-ms (:settings worker)))]
            (await-until!
             worker deadline
             #(visible-symbol-chunks worker present-ids)
             empty?
             #(renew-leases! worker deletes)
             (fn [remaining]
               (ex-info "Timed out waiting for NextPlaid batched deletion"
                        {:type :semantic/visibility-timeout
                         :retriable? true
                         :symbol-count (count present-ids)
                         :visible-chunks (count remaining)}))))))
      (let [completed-at (now worker)
            completions
            (mapv (fn [job]
                    {:job-id (:semantic.job/id job)
                     :lease-owner (:owner worker)
                     :indexed nil
                     :completed-at completed-at})
                  deletes)
            completed
            (with-graph-lock
              worker
              #(state/complete-jobs! (:graph worker) completions))]
        (mapv (fn [job]
                {:status (if (contains? completed (:semantic.job/id job))
                           :completed :superseded)
                 :operation (:semantic.job/operation job)})
              deletes))
      (catch Throwable error
        (retry-jobs! worker deletes error)))))

(defn process-once!
  "Lease and synchronously process one bounded job batch."
  [worker]
  (let [storage-snapshot
        (if-let [guard (:storage-guard worker)]
          (storage/assert-operation-safe! guard)
          (storage/assert-headroom! (:project worker) (:config worker)
                                    :semantic-index-batch
                                    (get-in worker
                                            [:settings :index-path])))
        time (now worker)
        settings (:settings worker)
        dirty? (seq (with-graph-lock
                      worker
                      #(state/dirty-records
                        (:graph worker) reconcile/provider)))
        _ (when dirty?
            (reconcile/reconcile! (:graph worker) (:project worker)
                                  (:config worker) time))
        _ (with-graph-lock
            worker
            #(state/recover-expired-leases!
              (:graph worker) reconcile/provider time))
        plan (ingestion-plan worker)
        jobs (with-graph-lock
               worker
               #(state/lease-jobs!
                 (:graph worker) reconcile/provider (:owner worker)
                 time (:lease-ms settings)
                 (:lease-symbol-limit plan)))]
    (if (empty? jobs)
      {:leased 0 :completed 0 :retried 0 :failed 0 :superseded 0
       :leased-symbol-jobs 0
       :request-concurrency-effective
       (:request-concurrency-effective plan)
       :ingestion-plan plan}
      (do
        (reset! (:last-renewed worker) {:at nil :job-ids #{}})
        (with-graph-lock
          worker
          #(state/record-watermark!
            (:graph worker)
            {:provider reconcile/provider :state :indexing}))
        (let [upserts (filterv #(= :upsert (:semantic.job/operation %)) jobs)
              deletes (filterv #(= :delete (:semantic.job/operation %)) jobs)
              invalid (remove #(#{:upsert :delete}
                                 (:semantic.job/operation %)) jobs)
              upsert-result (process-upsert-batch! worker upserts plan)
              results
              (into (:results upsert-result)
                    (concat
                     (process-delete-batch! worker deletes)
                     (retry-jobs!
                      worker invalid
                      (ex-info "Unknown semantic job operation"
                               {:type :semantic/invalid-job
                                :retriable? false}))))
              backpressure-error
              (some #(when (:provider-backpressure? %) (:error %)) results)
              _ (when backpressure-error
                  (record-provider-backpressure! worker backpressure-error))
              _ (when (and (nil? backpressure-error)
                           (pos? (get-in upsert-result
                                         [:metrics :request-count] 0)))
                  (record-provider-success! worker))
              provider-failure
              (some #(when (and (:provider-failure? %)
                                (not (:provider-backpressure? %)))
                       (:error %))
                    results)
              _ (when provider-failure
                  (throw
                   (ex-info "Semantic provider became unavailable; jobs were returned to pending"
                            {:type :semantic/provider-unavailable
                             :retriable? true}
                            provider-failure)))
              frequencies (frequencies (map :status results))
              effective-plan
              (cond-> (assoc plan :backpressure @(:backpressure worker))
                backpressure-error
                (assoc :request-concurrency-effective 1))
              summary (-> (merge
                           {:leased (count jobs)
                            :leased-symbol-jobs (count jobs)
                            :completed (get frequencies :completed 0)
                            :retried (get frequencies :pending 0)
                            :failed (get frequencies :failed 0)
                            :superseded (get frequencies :superseded 0)}
                           (:metrics upsert-result))
                          (assoc
                           :ingestion-plan effective-plan
                           :request-concurrency-effective
                           (:request-concurrency-effective effective-plan)))]
          (with-graph-lock
            worker
            #(state/record-watermark!
              (:graph worker)
              (cond
                backpressure-error
                {:provider reconcile/provider
                 :state :degraded
                 :last-error-at (now worker)
                 :last-error "NextPlaid ingestion queue is applying backpressure"
                 :graph-revision
                 (document/graph-revision
                  (store/database (:graph worker)))}

                (pos? (:failed summary))
                {:provider reconcile/provider
                 :state :degraded
                 :last-error-at (now worker)
                 :last-error "One or more semantic jobs exhausted retries"
                 :graph-revision
                 (document/graph-revision
                  (store/database (:graph worker)))}
                :else
                {:provider reconcile/provider
                 :state :ready
                 :last-success-at (now worker)
                 :graph-revision
                 (document/graph-revision
                  (store/database (:graph worker)))})))
          (cond-> summary
            (:sampled? storage-snapshot)
            (assoc :storage storage-snapshot)))))))

(defn- report-progress! [worker result]
  (let [time (now worker)
        before @(:progress worker)
        snapshot (swap! (:progress worker)
                        semantic-progress/record result time)
        event (cond-> (assoc snapshot :phase :semantic-indexing)
                (:storage result) (assoc :storage (:storage result)))
        rate-changed?
        (not= (:recent-completed-symbols-per-second before)
              (:recent-completed-symbols-per-second snapshot))]
    (when (and (:progress-fn worker)
               (or (pos? (:leased result)) rate-changed?))
      ((:progress-fn worker) event))))

(defn- assert-provider-health! [worker]
  (let [time (now worker)
        interval (max 1000 (long (or (get-in worker [:settings :health-timeout-ms])
                                     2000)))]
    (when (>= (- time @(:last-health-at worker)) interval)
      (let [health (index/index-health (:client worker))]
        (reset! (:last-health-at worker) time)
        (when-not (:ready? health)
          (throw
           (ex-info "NextPlaid became unhealthy"
                    {:type :semantic/provider-unavailable
                     :retriable? true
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
    (finally
      (close-executor! worker))))

(defn stop! [worker]
  (reset! (:stop? worker) true)
  (close-executor! worker)
  nil)

(defn create
  ([graph project config client]
   (create graph project config client {}))
  ([graph project config client
    {:keys [owner now-fn sleep-fn progress-fn settings]}]
   (let [now-fn (or now-fn #(System/currentTimeMillis))]
    {:graph graph
    :project project
    :config config
    :settings (or settings (get-in config [:semantic :lateon-code]))
    :client client
    :owner (or owner (str (UUID/randomUUID)))
    :now-fn now-fn
    :sleep-fn (or sleep-fn #(Thread/sleep %))
    :progress-fn progress-fn
    :last-health-at (atom 0)
    :last-renewed (atom {:at nil :job-ids #{}})
    :executor (atom nil)
    :fresh-index? (atom false)
    :storage-guard
    (when (and project config)
      (storage/operation-guard project config :semantic-indexing
                               #{:semantic-index}))
    :active-profile (atom :steady)
    :backpressure
    (atom {:limited? false
           :cooldown-until 0
           :successful-groups 0
           :count 0
           :last-reduction-at nil
           :last-reduction-reason nil})
    :progress (atom (semantic-progress/initial (now-fn)))
    :stop? (atom false)})))
