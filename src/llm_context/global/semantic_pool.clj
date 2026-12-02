(ns llm-context.global.semantic-pool
  "Single shared GPU/CPU LateOn semantic worker and query-router pool owned
  by the global daemon across all loaded repositories."
  (:require [clojure.string :as str]
            [llm-context.config :as config]
            [llm-context.global.paths :as paths]
            [llm-context.intent.reranker :as candidate-reranker]
            [llm-context.intent.router :as intent-router]
            [llm-context.semantic.next-plaid :as next-plaid]
            [llm-context.semantic.reconcile :as semantic-reconcile]
            [llm-context.semantic.runtime :as semantic-runtime]
            [llm-context.semantic.state :as semantic-state]
            [llm-context.semantic.worker :as semantic-worker])
  (:import [java.nio.file Files Path]
           [java.util Collections LinkedHashMap Map]
           [java.util.concurrent CompletableFuture ConcurrentHashMap ExecutorService Executors ThreadFactory TimeUnit]))

(def ^:private default-embedding-cache-entries 4096)

(defn- create-embedding-cache [max-entries]
  (let [limit (int max-entries)]
    (Collections/synchronizedMap
     (proxy [LinkedHashMap] [(int 128) (float 0.75) true]
       (removeEldestEntry [_]
         (> (.size ^LinkedHashMap this) limit))))))

(defn get-cached-embedding
  "Look up a cached token embedding by [model-revision document-version document-hash chunk-index]."
  [pool cache-key]
  (when-let [^Map cache (:embedding-cache pool)]
    (.get cache cache-key)))

(defn put-cached-embedding!
  "Store a computed token embedding in the daemon-wide content-addressed LRU."
  [pool cache-key embedding]
  (when (and pool cache-key embedding)
    (when-let [^Map cache (:embedding-cache pool)]
      (.put cache cache-key embedding)
      embedding)))

(defn overlay-encode-inflight?
  "True when an asynchronous overlay delta encoding job for job-key is running or queued."
  [pool job-key]
  (when-let [inflight (:overlay-encoding-inflight pool)]
    (contains? @inflight job-key)))

(defn await-overlay-encode!
  "Wait up to timeout-ms for an in-flight overlay encoding job using its CompletableFuture.
  Returns true when completed, false on timeout, or nil when no future is tracked."
  [pool job-key timeout-ms]
  (when-let [^ConcurrentHashMap futs (:overlay-encoding-futures pool)]
    (when-let [^CompletableFuture fut (.get futs job-key)]
      (when (pos? (long timeout-ms))
        (try
          (.get fut (long timeout-ms) TimeUnit/MILLISECONDS)
          true
          (catch Throwable _ false))))))

(defn submit-overlay-encode!
  "Schedule f once per job-key on the single-threaded overlay encoder pool."
  [pool job-key f]
  (let [running (:running pool)
        inflight (:overlay-encoding-inflight pool)
        ^ConcurrentHashMap futs (:overlay-encoding-futures pool)
        ^ExecutorService exec (:overlay-encoder pool)]
    (when (and running inflight exec @running (not (.isShutdown exec)))
      (let [added? (locking inflight
                     (when-not (contains? @inflight job-key)
                       (swap! inflight conj job-key)
                       true))]
        (if added?
          (let [fut (CompletableFuture.)]
            (when futs (.put futs job-key fut))
            (try
              (.submit exec
                       ^Runnable
                       (fn []
                         (try
                           (f)
                           (catch Throwable _)
                           (finally
                             (swap! inflight disj job-key)
                             (.complete fut true)
                             (when futs (.remove futs job-key fut))))))
              true
              (catch Throwable _
                (swap! inflight disj job-key)
                (.complete fut false)
                (when futs (.remove futs job-key fut))
                false)))
          false)))))

(defn- pool-project [^Path runtime-dir ^Path data-dir]
  (paths/ensure-dir-0700! runtime-dir)
  (paths/ensure-dir-0700! data-dir)
  {:root data-dir
   :root-str (str data-dir)
   :state-dir runtime-dir
   :db-dir (.resolve data-dir "db")
   :config-file (.resolve data-dir "llm-context.edn")})

(defn- pool-config [^Path data-dir base-settings]
  (-> (or base-settings (config/defaults))
      (assoc-in [:semantic :lateon-code :index-path]
                (str (paths/shared-semantic-index-dir data-dir)))
      (assoc-in [:semantic :lateon-code :log-filename] "lateon-sidecar.log")
      (assoc-in [:context :query-router :index-path]
                (str (paths/shared-router-index-dir data-dir)))
      (assoc-in [:context :query-router :log-filename] "query-router.log")))

(defn client-for-base
  "Return a SemanticIndex client targeting base-handle's isolated index name on
  the single shared LateOn sidecar."
  [pool base-handle]
  (let [state @(:state pool)
        raw-client (:client state)]
    (when (and raw-client (= :ready (:status state)))
      (cond
        (fn? (:client-for-index state))
        ((:client-for-index state) (:index-name base-handle))

        (instance? llm_context.semantic.next_plaid.NextPlaidClient raw-client)
        (next-plaid/for-index raw-client (:index-name base-handle))

        :else
        raw-client))))

(defn encode-texts
  "Encode query or document texts via the single shared LateOn sidecar."
  [pool texts opts]
  (let [state @(:state pool)]
    (cond
      (fn? (:encode-fn pool))
      ((:encode-fn pool) texts opts)

      (fn? (:encode-fn state))
      ((:encode-fn state) texts opts)

      (and (= :ready (:status state))
           (instance? llm_context.semantic.next_plaid.NextPlaidClient (:client state)))
      (next-plaid/encode-texts (:client state) texts opts)

      :else nil)))

(defn query-router [pool]
  (:query-router @(:state pool)))

(defn candidate-reranker [pool]
  (:candidate-reranker @(:state pool)))

(defn- active-bases [registry]
  (mapcat (fn [[_ repo-entry]]
            (vals @(:bases repo-entry)))
          @(:repos registry)))

(defn- sleep-while-running! [running ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (when (and @running (< (System/currentTimeMillis) deadline))
        (Thread/sleep (min 200 (- deadline (System/currentTimeMillis))))
        (recur)))))

(defn- stop-all-workers! [workers]
  (when workers
    (let [entries (vals (first (swap-vals! workers (constantly {}))))]
      (doseq [{:keys [worker]} entries]
        (try (semantic-worker/stop! worker) (catch Throwable _))))))

(defn evict-base-worker!
  "Stop and discard any cached semantic worker for [repo-id base-sha]."
  [pool repo-id base-sha]
  (when-let [workers (:workers pool)]
    (let [base-key [repo-id base-sha]
          [prev _] (swap-vals! workers dissoc base-key)]
      (when-let [{:keys [worker]} (get prev base-key)]
        (try (semantic-worker/stop! worker) (catch Throwable _)))))
  (when-let [prepared (:prepared-bases pool)]
    (swap! prepared disj [repo-id base-sha])))

(defn- process-base-once! [pool base-handle prepared-bases]
  (let [base-key [(:repo-id base-handle) (:base-sha base-handle)]
        pool-state @(:state pool)
        raw-client (:client pool-state)
        inference (:inference pool-state)
        base-client (client-for-base pool base-handle)]
    (when base-client
      (locking (:semantic-lock base-handle)
        (when-not (some-> (:closed? base-handle) deref)
          (let [workers (:workers pool)
                cached (when workers (get @workers base-key))
                lateon (get-in (:config base-handle) [:semantic :lateon-code])
                worker-settings (cond-> lateon
                                  (:accelerator inference)
                                  (assoc :accelerator (:accelerator inference))
                                  (:update-concurrency inference)
                                  (assoc :update-concurrency (:update-concurrency inference)))
                worker (if (and cached
                                (identical? raw-client (:raw-client cached))
                                (= inference (:inference cached))
                                (identical? (:graph base-handle)
                                            (:graph (:worker cached))))
                         (:worker cached)
                         (let [fresh (semantic-worker/create
                                      (:graph base-handle)
                                      (:project base-handle)
                                      (:config base-handle)
                                      base-client
                                      {:settings worker-settings})]
                           (when-let [stale (:worker cached)]
                             (swap! prepared-bases disj base-key)
                             (try (semantic-worker/stop! stale) (catch Throwable _)))
                           (when workers
                             (swap! workers assoc base-key {:raw-client raw-client
                                                            :inference inference
                                                            :worker fresh}))
                           fresh))]
            (when-not (contains? @prepared-bases base-key)
              (semantic-worker/prepare! worker)
              (swap! prepared-bases conj base-key))
            (semantic-worker/process-once! worker)))))))

(defn- run-semantic-loop!
  [pool registry project settings runtime-factory running prepared-bases]
  (let [state (:state pool)
        lateon (get-in settings [:semantic :lateon-code])]
    (loop [attempt 0 initial? true]
      (when @running
        (swap! state merge {:status (if initial? :starting :recovering)
                            :worker-status (if initial? :starting :recovering)
                            :recovery-attempt attempt})
        (let [attempt-res (try {:runtime (runtime-factory project settings)}
                               (catch Throwable error {:error error}))]
          (if-let [error (:error attempt-res)]
            (do
              (swap! state merge {:status :recovering
                                  :worker-status :recovering
                                  :reason :startup-failed
                                  :detail (.getMessage error)})
              (sleep-while-running! running
                                    (min 60000 (* 1000 (bit-shift-left 1 (min 6 attempt)))))
              (recur (inc attempt) false))
            (let [rt (:runtime attempt-res)]
              (swap! state merge (assoc rt :worker-status
                                        (if (= :ready (:status rt)) :running :not-running)))
              (if-not (= :ready (:status rt))
                (do
                  (sleep-while-running! running 5000)
                  (recur (inc attempt) false))
                (let [worker-outcome
                      (try
                        (while (and @running (= :ready (:status @state)))
                          (let [bases (vec (active-bases registry))
                                work-done?
                                (reduce (fn [did-work? base-handle]
                                          (if-not @running
                                            (reduced did-work?)
                                            (try
                                              (let [res (process-base-once! pool base-handle prepared-bases)]
                                                (or did-work? (pos? (long (or (:leased res) 0)))))
                                              (catch Throwable _
                                                did-work?))))
                                        false
                                        bases)]
                            (when (and @running (not work-done?))
                              (sleep-while-running! running (or (:idle-poll-ms lateon) 500)))
                            (when-let [workers (:workers pool)]
                              (let [active-keys (into #{}
                                                      (map (fn [h] [(:repo-id h) (:base-sha h)]))
                                                      bases)]
                                (doseq [k (keys @workers)
                                        :when (not (contains? active-keys k))]
                                  (let [[prev _] (swap-vals! workers dissoc k)]
                                    (when-let [w (:worker (get prev k))]
                                      (try (semantic-worker/stop! w) (catch Throwable _))))
                                  (swap! prepared-bases disj k))))))
                        {:ok true}
                        (catch Throwable error {:error error}))]
                  (try (semantic-runtime/stop! rt) (catch Throwable _))
                  (stop-all-workers! (:workers pool))
                  (reset! prepared-bases #{})
                  (when (and @running (:error worker-outcome))
                    (sleep-while-running! running 2000)
                    (recur (inc attempt) false)))))))))))

(defn- run-router-loop!
  [pool project settings router-factory running]
  (let [state (:state pool)
        router-enabled? (get-in settings [:context :query-router :enabled])
        reranker-enabled? (get-in settings [:context :candidate-reranker :enabled])]
    (loop [attempt 0]
      (when @running
        (let [outcome (try {:runtime (router-factory project settings)}
                           (catch Throwable error {:error error}))
              rt (:runtime outcome)
              error (:error outcome)]
          (if (and rt (= :ready (:status rt)))
            (do
              (swap! state assoc
                     :query-router-status (if router-enabled? :ready :disabled)
                     :query-router-detail nil
                     :query-router (:client rt)
                     :candidate-reranker-status (if reranker-enabled? :ready :disabled)
                     :candidate-reranker-detail nil
                     :candidate-reranker (:reranker rt)
                     :query-router-pid (:pid rt)
                     :query-router-runtime rt)
              (while (and @running
                          (or (nil? (:process rt))
                              (.isAlive ^Process (:process rt))))
                (Thread/sleep 1000))
              (intent-router/stop! rt)
              (when @running (recur (inc attempt))))
            (do
              (swap! state assoc
                     :query-router-status (if router-enabled? :recovering :disabled)
                     :query-router-detail (or (some-> error .getMessage) (:detail rt))
                     :candidate-reranker-status (if reranker-enabled? :recovering :disabled)
                     :query-router (intent-router/unavailable :startup-failed (some-> error .getMessage))
                     :candidate-reranker (candidate-reranker/unavailable :startup-failed (some-> error .getMessage)))
              (sleep-while-running! running (min 30000 (* 1000 (bit-shift-left 1 (min 5 attempt)))))
              (when @running (recur (inc attempt))))))))))

(defn query-gpu-vram []
  (try
    (let [proc (-> (ProcessBuilder.
                    ^java.util.List
                    ["nvidia-smi" "--query-gpu=memory.used,memory.total" "--format=csv,noheader,nounits"])
                   (.redirectErrorStream true)
                   .start)
          finished? (.waitFor proc 2 TimeUnit/SECONDS)]
      (if (and finished? (zero? (.exitValue proc)))
        (let [line (some-> (String. (.readAllBytes (.getInputStream proc)) "UTF-8")
                           str/split-lines first str/trim)]
          (when (and line (re-matches #"\d+\s*,\s*\d+" line))
            (let [[used total] (map parse-long (str/split line #"\s*,\s*"))]
              {:used-mib used :total-mib total})))
        nil))
    (catch Throwable _ nil)))

(defn sidecar-status [pool]
  (let [s @(:state pool)]
    (cond-> {:status (:status s)
             :worker-status (:worker-status s)
             :pid (:pid s)
             :endpoint (:endpoint s)
             :log-path (some-> (:log-path s) str)
             :inference (:inference s)
             :query-router-status (:query-router-status s)
             :query-router-pid (:query-router-pid s)
             :candidate-reranker-status (:candidate-reranker-status s)
             :detail (:detail s)}
      (:vram s) (assoc :vram (:vram s)))))

(defn start!
  "Start the single shared LateOn semantic pool and query-router pool."
  [registry {:keys [runtime-dir data-dir settings runtime-factory router-factory encode-fn]
             :or {runtime-factory semantic-runtime/start!
                  router-factory intent-router/start!}}]
  (let [cfg (pool-config data-dir settings)
        proj (pool-project runtime-dir data-dir)
        semantic-enabled? (semantic-reconcile/enabled? cfg)
        router-enabled? (or (get-in cfg [:context :query-router :enabled])
                            (get-in cfg [:context :candidate-reranker :enabled]))
        running (atom true)
        prepared-bases (atom #{})
        state (atom {:status (if semantic-enabled? :starting :disabled)
                     :worker-status (if semantic-enabled? :starting :disabled)
                     :query-router-status (if router-enabled? :starting :disabled)
                     :candidate-reranker-status (if (get-in cfg [:context :candidate-reranker :enabled])
                                                  :starting :disabled)
                     :encode-fn encode-fn})
        _ (when semantic-enabled?
            (future
              (when-let [vram (query-gpu-vram)]
                (swap! state assoc :vram vram))))
        embedding-cache (create-embedding-cache default-embedding-cache-entries)
        overlay-inflight (atom #{})
        overlay-futures (ConcurrentHashMap.)
        overlay-factory (reify ThreadFactory
                          (newThread [_ r]
                            (doto (Thread. r "llm-context-overlay-encode")
                              (.setDaemon true))))
        overlay-encoder (Executors/newSingleThreadExecutor overlay-factory)
         pool {:state state
               :running running
               :prepared-bases prepared-bases
               :workers (atom {})
               :encode-fn encode-fn
               :embedding-cache embedding-cache
               :overlay-encoding-inflight overlay-inflight
               :overlay-encoding-futures overlay-futures
               :overlay-encoder overlay-encoder
               :config cfg
               :project proj}
        sem-future (when semantic-enabled?
                     (future (run-semantic-loop! pool registry proj cfg runtime-factory
                                                 running prepared-bases)))
        router-future (when router-enabled?
                        (future (run-router-loop! pool proj cfg router-factory running)))]
    (assoc pool
           :semantic-future sem-future
           :router-future router-future)))

(defn- signal-stop-workers! [workers]
  (when workers
    (doseq [{:keys [worker]} (vals @workers)]
      (when-let [stop-flag (:stop? worker)]
        (reset! stop-flag true)))))

(defn stop! [pool]
  (when pool
    (reset! (:running pool) false)
    (signal-stop-workers! (:workers pool))
    (when-let [^ExecutorService exec (:overlay-encoder pool)]
      (.shutdownNow exec))
    (let [s @(:state pool)]
      (when-let [rt (:query-router-runtime s)]
        (try (intent-router/stop! rt) (catch Throwable _)))
      (try (semantic-runtime/stop! s) (catch Throwable _)))
    (when-let [f (:semantic-future pool)]
      (when (= :timeout (deref f 5000 :timeout))
        (future-cancel f)))
    (when-let [f (:router-future pool)]
      (when (= :timeout (deref f 5000 :timeout))
        (future-cancel f)))
    (stop-all-workers! (:workers pool))))
