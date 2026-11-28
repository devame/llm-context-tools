(ns llm-context.global.server
  "User-level global multi-worktree llm-context daemon."
  (:require [clojure.edn :as edn]
            [llm-context.config :as config]
            [llm-context.context :as context]
            [llm-context.export :as export]
            [llm-context.global.client :as global-client]
            [llm-context.global.git :as git]
            [llm-context.global.lifecycle :as lifecycle]
            [llm-context.global.paths :as paths]
            [llm-context.global.repo :as repo]
            [llm-context.global.semantic-pool :as semantic-pool]
            [llm-context.global.transport :as transport]
            [llm-context.project :as project]
            [llm-context.query :as query]
            [llm-context.semantic.reconcile :as semantic-reconcile]
            [llm-context.semantic.state :as semantic-state]
            [llm-context.service.contract :as contract]
            [llm-context.store :as store])
  (:import [java.io InputStreamReader PrintWriter PushbackReader]
           [java.net SocketException]
           [java.nio.file Files]
           [java.util UUID]
           [java.util.concurrent ArrayBlockingQueue RejectedExecutionException
            ThreadFactory ThreadPoolExecutor ThreadPoolExecutor$AbortPolicy TimeUnit]))

(defn- read-consistently [base-handle validate? f]
  (let [graph (:graph base-handle)
        generation (:generation base-handle)]
    (loop [attempt 0]
      (let [before @generation]
        (when (odd? before)
          (throw (ex-info "The project base graph is being updated; retry shortly"
                          {:exit-code 1 :type :graph/update-in-progress})))
        (let [outcome (try
                          (when validate?
                            (store/assert-query-compatible! graph))
                          {:value (f graph)}
                          (catch Throwable error {:error error}))
              after @generation]
          (if (= before after)
            (if-let [error (:error outcome)]
              (throw error)
              (:value outcome))
            (if (< attempt 2)
              (recur (inc attempt))
              (throw (ex-info "The project base graph changed repeatedly during the read"
                              {:exit-code 1 :type :graph/read-retry-exhausted})))))))))

(defn- load-workspace-config [workspace-root]
  (if workspace-root
    (let [proj (project/context (str workspace-root))]
      (config/load-config proj))
    (config/defaults)))

(defn- resolve-workspace-state [registry pool workspace-root settings {:keys [repo-id force-full? promote-base?]}]
  (let [{:keys [repo-entry repo-info base-handle analysis-result]}
        (repo/resolve-base! registry workspace-root settings
                            {:repo-id-override (or repo-id (get-in settings [:service :repo-id]))
                             :force-full? force-full?
                             :promote-base? promote-base?})
        delta (git/workspace-delta workspace-root (:base-sha base-handle) settings)]
    (when-not (or force-full? promote-base?)
      (repo/maybe-schedule-promotion! registry repo-entry workspace-root settings
                                      (:base-sha base-handle) delta))
    {:repo-entry repo-entry
     :repo-info repo-info
     :base-handle base-handle
     :delta delta
     :analysis-result analysis-result
     :meta {:repo-id (:repo-id repo-info)
            :base-sha (:base-sha base-handle)
            :overlay-files (:changed-count delta 0)
            :source (if (pos? (:changed-count delta 0)) :base+overlay :base)
            :semantic-freshness (repo/semantic-freshness base-handle settings)
            :workspace-root (str (paths/canonical-path workspace-root))}}))

(defn- base-query-value [graph semantic-client settings subcommand args]
  (let [argument (fn []
                   (or (first args)
                       (throw (ex-info (str "query " subcommand " requires an argument")
                                       {:exit-code 2}))))]
    (case subcommand
      "stats" (query/stats graph)
      "find-symbol" (query/find-symbol graph (argument))
      "search"
      (let [{:keys [term mode source-preference intent-rerank? semantic-timeout-ms]}
            (query/parse-search-args args)]
        (query/search-explain graph semantic-client settings term
                              {:mode mode
                               :source-preference source-preference
                               :intent-rerank? intent-rerank?
                               :semantic-timeout-ms semantic-timeout-ms}))
      "callers" (query/callers graph (argument))
      "callees" (query/callees-command graph args)
      "trace" (query/trace-command graph settings args)
      "entry-points" (query/entry-points graph)
      "effects" (query/effects graph)
      "unresolved" (query/unresolved-command graph args)
      ("topics" "registrations" "dispatchers" "subscribers"
       "state-readers" "state-writers")
      (query/topics-command graph subcommand args)
      (throw (ex-info (str "Unknown query: " subcommand) {:exit-code 2})))))

(defn- handle-status [registry pool descriptor started-at request]
  (let [all? (:all? request)
        repos
        (into {}
              (map (fn [[repo-id repo-entry]]
                     (let [bases (into {}
                                       (map (fn [[sha handle]]
                                              [sha {:last-used @(:last-used handle)
                                                    :index-name (:index-name handle)}]))
                                       @(:bases repo-entry))
                           overlays (into {}
                                          (map (fn [[ws ov]]
                                                 [ws (select-keys @(:state ov) [:base-sha :fingerprint :overlay-files :last-used])]))
                                          @(:overlays repo-entry))]
                       [repo-id {:repo-info @(:repo-info repo-entry)
                                 :bases (keys bases)
                                 :base-details bases
                                 :overlays overlays}])))
              @(:repos registry))]
    (cond-> {:pid (lifecycle/current-pid)
             :version (:version descriptor)
             :protocol-version (:protocol-version descriptor)
             :started-at started-at
             :socket (or (:socket descriptor) (:socket-path descriptor))
             :transport (:transport descriptor)
             :runtime-dir (:runtime-dir descriptor)
             :data-dir (:data-dir descriptor)
             :sidecar (semantic-pool/sidecar-status pool)
             :loaded-repos (vec (sort (keys repos)))}
      all? (assoc :repos repos))))

(defn- dispatch [registry pool descriptor started-at request]
  (case (:op request)
    :ping {:value :pong}
    :service-info {:value (merge (contract/global-runtime-identity)
                                 {:pid (lifecycle/current-pid)
                                  :runtime-dir (:runtime-dir descriptor)
                                  :data-dir (:data-dir descriptor)})}
    :service-status {:value (handle-status registry pool descriptor started-at request)}
    :stop {:value :stopping}

    (:query :context :analyze :export :semantic-status :semantic-sync
     :semantic-failures :semantic-dirty :semantic-retry-failed)
    (let [workspace-root (:workspace-root request)
          _ (when-not workspace-root
              (throw (ex-info "Global request requires :workspace-root" {:exit-code 2})))
          settings (load-workspace-config workspace-root)
          op (:op request)
          force-full? (and (= :analyze op) (true? (:full? request)))
          promote-base? (and (= :analyze op) (true? (:promote-base? request)))
          ws-state (resolve-workspace-state
                    registry pool workspace-root settings
                    {:repo-id (:repo-id request)
                     :force-full? force-full?
                     :promote-base? promote-base?})
          base-handle (:base-handle ws-state)
          sem-client (semantic-pool/client-for-base pool base-handle)
          value
          (case op
            :analyze
            (or (:analysis-result ws-state)
                (let [counts (read-consistently base-handle false query/stats)]
                  {:mode :base-ready
                   :files (:files counts 0)
                   :entities (:entities counts 0)
                   :diagnostics []
                   :semantic {:enabled? (semantic-reconcile/enabled? settings)}}))

            :query
            (read-consistently
             base-handle true
             #(base-query-value % sem-client settings (:subcommand request) (:args request)))

            :context
            (let [options (:options request)
                  packet
                  (if (:intent? options)
                    (let [term (:focus options)
                          attempt (query/semantic-search-attempt
                                   sem-client settings term
                                   {:mode :hybrid
                                    :semantic-timeout-ms (:semantic-timeout-ms options)
                                    :candidate-count (get-in settings [:context :intent-candidate-count])})]
                      (read-consistently
                       base-handle true
                       (fn [g]
                         (let [search (query/search-explain-with-attempt
                                       g settings term attempt
                                       {:source-preference (:source-preference options)
                                        :intent-rerank? (:intent-rerank? options)
                                        :candidate-reranker (semantic-pool/candidate-reranker pool)
                                        :seed-mode (:seed-mode options)
                                        :max-seeds (:max-seeds options)})
                               resolution (context/resolve-intent-focus term search)]
                           (context/build-from-seeds g options resolution)))))
                    (read-consistently base-handle true #(context/build % options)))]
              (if (= :markdown (:format options))
                (context/markdown packet)
                packet))

            :export
            (read-consistently base-handle true #(export/render % (:format request)))

            :semantic-status
            (read-consistently
             base-handle false
             #(assoc (semantic-state/semantic-summary
                      % semantic-reconcile/provider (System/currentTimeMillis))
                     :graph-state :ready
                     :service-state :running
                     :runtime (semantic-pool/sidecar-status pool)))

            :semantic-sync
            (do
              (locking (:semantic-lock base-handle)
                (semantic-reconcile/mark-full! (:graph base-handle)))
              (read-consistently
               base-handle false
               #(assoc (semantic-state/semantic-summary
                        % semantic-reconcile/provider (System/currentTimeMillis))
                       :graph-state :ready
                       :service-state :running
                       :runtime (semantic-pool/sidecar-status pool))))

            :semantic-failures
            (read-consistently base-handle false
                               #(semantic-state/failure-records % semantic-reconcile/provider))

            :semantic-dirty
            (read-consistently base-handle false
                               #(semantic-state/dirty-details % semantic-reconcile/provider))

            :semantic-retry-failed
            (do
              (locking (:semantic-lock base-handle)
                (semantic-reconcile/retry-failed!
                 (:graph base-handle) (:project base-handle) (:config base-handle)))
              (read-consistently
               base-handle false
               #(assoc (semantic-state/semantic-summary
                        % semantic-reconcile/provider (System/currentTimeMillis))
                       :runtime (semantic-pool/sidecar-status pool)))))]
      {:value value :meta (:meta ws-state)})

    (throw (ex-info (str "Unknown global service operation: " (:op request))
                    {:exit-code 2}))))

(defn- handle! [connection token registry pool descriptor started-at]
  (with-open [conn connection
              reader (PushbackReader. (InputStreamReader. (transport/input-stream conn)))
              writer (PrintWriter. (transport/output-stream conn) true)]
    (let [request (edn/read {:eof nil} reader)
          response
          (try
            (when-not (= token (:token request))
              (throw (ex-info "Invalid global service token" {:exit-code 2})))
            (let [res (dispatch registry pool descriptor started-at request)]
              (cond-> {:ok true :value (:value res)}
                (:meta res) (assoc :meta (:meta res))))
            (catch Throwable error
              (cond-> {:ok false
                       :error (.getMessage error)
                       :exit-code (or (:exit-code (ex-data error)) 1)}
                (:type (ex-data error))
                (assoc :type (:type (ex-data error))))))]
      (.println writer (pr-str response))
      (and (:ok response) (= :stop (:op request))))))

(defn- reject-busy! [connection]
  (with-open [conn connection
              writer (PrintWriter. (transport/output-stream conn) true)]
    (.println writer
              (pr-str {:ok false
                       :error "Global daemon is busy; retry shortly"
                       :exit-code 1
                       :type :service/busy}))))

(defn- request-executor [settings]
  (let [n (atom 0)
        threads (int (get-in settings [:service :request-threads] 4))
        capacity (int (get-in settings [:service :request-queue-capacity] 32))
        factory (reify ThreadFactory
                  (newThread [_ r]
                    (doto (Thread. r (str "llm-context-global-req-" (swap! n inc)))
                      (.setDaemon true))))]
    (ThreadPoolExecutor. threads threads 0 TimeUnit/MILLISECONDS
                         (ArrayBlockingQueue. capacity)
                         factory
                         (ThreadPoolExecutor$AbortPolicy.))))

(defn start!
  "Start the resident user-level global multi-worktree daemon."
  ([] (start! {}))
  ([{:keys [systemd-socket? runtime-factory router-factory encode-fn settings] :as opts}]
   (let [runtime-dir (paths/runtime-dir opts)
         data-dir (paths/data-dir opts)
         settings (or settings (config/defaults))
         _ (paths/ensure-dir-0700! runtime-dir)
         _ (paths/ensure-dir-0700! data-dir)
         probe (global-client/probe (assoc opts :runtime-dir runtime-dir))
         _ (when (= :ready (:status probe))
             (throw (ex-info "Global llm-context daemon is already running"
                             {:exit-code 2 :type :global-service/already-owned})))
         lease (lifecycle/acquire-daemon-lock! runtime-dir)
         token (str (UUID/randomUUID))
         instance-id (str (UUID/randomUUID))
         started-at (System/currentTimeMillis)
         running (atom true)
         shutdown-hook-registered? (atom false)
         shutdown-hook (Thread. ^Runnable #(try (lifecycle/delete-owned! runtime-dir instance-id)
                                                (catch Throwable _))
                                "llm-context-global-cleanup")]
     (with-open [_lease lease]
       (let [registry (repo/create-registry data-dir runtime-dir)
             pool (semantic-pool/start!
                   registry
                   (cond-> {:runtime-dir runtime-dir
                            :data-dir data-dir
                            :settings settings}
                     runtime-factory (assoc :runtime-factory runtime-factory)
                     router-factory (assoc :router-factory router-factory)
                     encode-fn (assoc :encode-fn encode-fn)))
             listener (transport/open-listener runtime-dir {:systemd-socket? systemd-socket?})
             descriptor (merge (transport/endpoint-descriptor listener)
                               (contract/global-runtime-identity)
                               {:started-at started-at
                                :token token
                                :instance-id instance-id
                                :pid (lifecycle/current-pid)
                                :runtime-dir (str runtime-dir)
                                :data-dir (str data-dir)})
             requests (request-executor settings)]
         (try
           (lifecycle/write-descriptor! runtime-dir descriptor)
           (.addShutdownHook (Runtime/getRuntime) shutdown-hook)
           (reset! shutdown-hook-registered? true)
           (println "llm-context global daemon listening on"
                    (pr-str (transport/endpoint-descriptor listener)))
           (flush)
           (while @running
             (try
               (let [conn (transport/accept listener)]
                 (try
                   (.execute requests
                             ^Runnable
                             (fn []
                               (when (handle! conn token registry pool descriptor started-at)
                                 (reset! running false)
                                 (try (.close listener) (catch Throwable _)))))
                   (catch RejectedExecutionException _
                     (reject-busy! conn))))
               (catch java.nio.channels.AsynchronousCloseException error
                 (when @running (throw error)))
               (catch SocketException error
                 (when @running (throw error)))))
           0
           (finally
             (.shutdown requests)
             (when-not (.awaitTermination requests 10 TimeUnit/SECONDS)
               (.shutdownNow requests))
             (when @shutdown-hook-registered?
               (try (.removeShutdownHook (Runtime/getRuntime) shutdown-hook)
                    (catch IllegalStateException _)))
             (lifecycle/delete-owned! runtime-dir instance-id)
             (try (.close listener) (catch Throwable _))
             (semantic-pool/stop! pool)
             (repo/shutdown-registry! registry))))))))
