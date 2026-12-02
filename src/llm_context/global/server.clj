(ns llm-context.global.server
  "User-level global multi-worktree llm-context daemon."
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [llm-context.config :as config]
            [llm-context.context :as context]
            [llm-context.daemon.common :as daemon-common]
            [llm-context.global.client :as global-client]
            [llm-context.global.git :as git]
            [llm-context.global.lifecycle :as lifecycle]
            [llm-context.global.merged-query :as merged-query]
            [llm-context.global.overlay :as overlay]
            [llm-context.global.overlay-semantic :as overlay-semantic]
            [llm-context.global.paths :as paths]
            [llm-context.global.repo :as repo]
            [llm-context.global.semantic-pool :as semantic-pool]
            [llm-context.global.transport :as transport]
            [llm-context.intent.reranker :as learned-reranker]
            [llm-context.intent.router :as intent-router]
            [llm-context.lexical :as lexical]
            [llm-context.project :as project]
            [llm-context.query :as query]
            [llm-context.ranking.pipeline :as pipeline]
            [llm-context.semantic.reconcile :as semantic-reconcile]
            [llm-context.semantic.state :as semantic-state]
            [llm-context.service.contract :as contract]
            [llm-context.store :as store])
  (:import [java.io InputStreamReader PrintWriter PushbackReader]
           [java.net SocketException]
           [java.nio.file Paths]
           [java.util UUID]
           [java.util.concurrent RejectedExecutionException TimeUnit]))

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

(defn- resolve-workspace-state
  [registry pool workspace-root settings {:keys [repo-id force-full? promote-base? overlay-only?
                                                include-freshness?]}]
  (let [{:keys [repo-entry repo-info base-handle analysis-result]}
        (repo/resolve-base! registry workspace-root settings
                            {:repo-id-override (or repo-id (get-in settings [:service :repo-id]))
                             :force-full? force-full?
                             :promote-base? promote-base?})
        delta (git/workspace-delta workspace-root (:base-sha base-handle) settings)
        ov (overlay/ensure-overlay! registry repo-entry base-handle workspace-root settings delta
                                    {:force-refresh? overlay-only?})]
    (when-not (or force-full? promote-base? overlay-only?)
      (repo/maybe-schedule-promotion! registry repo-entry workspace-root settings
                                      (:base-sha base-handle) delta))
    (when (and ov
               (or (= :ready (:status (semantic-pool/sidecar-status pool)))
                   (fn? (:encode-fn pool))))
      (try
        (overlay-semantic/maybe-warm-async! pool (:graph base-handle) ov settings)
        (catch Throwable _)))
    {:repo-entry repo-entry
     :repo-info repo-info
     :base-handle base-handle
     :delta delta
     :overlay ov
     :analysis-result analysis-result
     :meta (cond-> {:repo-id (:repo-id repo-info)
                    :base-sha (:base-sha base-handle)
                    :overlay-files (:changed-count delta 0)
                    :source (if ov :base+overlay :base)
                    :workspace-root (str (paths/canonical-path workspace-root))}
             include-freshness?
             (assoc :semantic-freshness (repo/semantic-freshness base-handle settings)))}))

(defn- attach-workspace-files [workspace-root value]
  (let [ws-path (paths/canonical-path workspace-root)
        add-path (fn [m]
                   (if (and (map? m) (string? (:file m)))
                     (assoc m :workspace-file (str (.normalize (.resolve ws-path ^String (:file m)))))
                     m))]
    (cond
      (vector? value) (mapv add-path value)
      (and (map? value) (vector? (:results value)))
      (update value :results #(mapv add-path %))
      (and (map? value) (vector? (:matches value)))
      (update value :matches #(mapv add-path %))
      (and (map? value) (vector? (:symbols value)))
      (-> (add-path value)
          (update :symbols #(mapv add-path %)))
      :else value)))

(defn- advisory-attempt [router term]
  (if router
    (try
      (intent-router/classify router term)
      (catch Throwable error
        {:provider :mixedbread-32m :status :failed :detail (.getMessage error)}))
    {:provider :mixedbread-32m :status :unavailable :reason :router-not-ready}))

(defn- merged-query-search
  [base-handle overlay semantic-client pool settings args]
  (let [{:keys [term mode source-preference intent-rerank? semantic-timeout-ms explain?]}
        (query/parse-search-args args)
        plan (pipeline/analyze-search-plan
              settings term {:intent-rerank? intent-rerank?})
        sem-future (future
                     (merged-query/retrieve-base-semantic-with-overfetch!
                      (:graph base-handle) overlay semantic-client settings term
                      {:mode mode
                       :semantic-timeout-ms semantic-timeout-ms
                       :candidate-count (:candidate-count plan)}))
        ov-sem-future (when (and overlay (not= :fts-only mode))
                        (let [{:keys [positive contrastive?]} (lexical/split-contrastive-query term)
                              ov-term (if contrastive? positive term)]
                          (future
                            (try
                              (overlay-semantic/search-overlay-semantic
                               pool (:graph base-handle) overlay settings ov-term
                               {:top-k (:candidate-count plan)
                                :timeout-ms semantic-timeout-ms})
                              (catch Throwable _
                                {:candidates [] :overlay-semantic-freshness :unavailable})))))
        router (semantic-pool/query-router pool)
        adv-future (when (or intent-rerank?
                             (and (= :hybrid mode) (pipeline/prose-search-query? term)))
                     (future (advisory-attempt router term)))
        reranker (semantic-pool/candidate-reranker pool)
        need-rerank-q? (and (= :hybrid mode)
                            (learned-reranker/available? reranker)
                            (get-in settings [:context :candidate-reranker :enabled])
                            (or intent-rerank?
                                (and (get-in settings [:context :candidate-reranker :search-enabled] true)
                                     (pipeline/prose-search-query? term))))
        rerank-timeout-ms (if intent-rerank?
                            (get-in settings [:context :candidate-reranker :query-timeout-ms] 5000)
                            (get-in settings [:context :candidate-reranker :search-timeout-ms] 250))
        rerank-q-future (when (and need-rerank-q?
                                   (not (and adv-future (intent-router/available? router))))
                          (future
                            (learned-reranker/encode-query
                             reranker term rerank-timeout-ms)))
        lex-attempt (when (not= :lateon-only mode)
                      (let [gen @(:generation base-handle)]
                        {:gen gen
                         :results (read-consistently
                                   base-handle true
                                   #(merged-query/intent-lexical-results
                                     % overlay term (:candidate-count plan)
                                     intent-rerank?))}))
        semantic-attempt @sem-future
        overlay-candidates (if ov-sem-future @ov-sem-future [])
        advisory (when adv-future @adv-future)
        rerank-q-emb (or (:query-embedding advisory)
                         (when rerank-q-future @rerank-q-future)
                         (when (and need-rerank-q? (not rerank-q-future))
                           (learned-reranker/encode-query
                            reranker term rerank-timeout-ms)))
        advisory (when advisory (dissoc advisory :query-embedding))]
    (read-consistently
     base-handle true
     (fn [g]
       (merged-query/search-explain-with-attempt
        g overlay settings term semantic-attempt overlay-candidates
        {:mode mode
         :source-preference source-preference
         :intent-rerank? intent-rerank?
         :intent-advisory advisory
         :candidate-reranker reranker
         :precomputed-rerank-query rerank-q-emb
         :seed-mode (when intent-rerank? (get-in settings [:context :intent-seed-mode]))
         :precomputed-lexical-results
         (when (and lex-attempt (= (:gen lex-attempt) @(:generation base-handle)))
           (:results lex-attempt))
         :include-features? (boolean explain?)})))))

(defn- merged-query-value
  [base-graph overlay _semantic-client _pool settings subcommand args]
  (let [argument (fn []
                   (or (first args)
                       (throw (ex-info (str "query " subcommand " requires an argument")
                                       {:exit-code 2}))))]
    (case subcommand
      "stats" (merged-query/stats base-graph overlay)
      "find-symbol" (merged-query/find-symbol base-graph overlay (argument))
      ("outline" "file-symbols") (merged-query/outline-command base-graph overlay args)
      "files" (merged-query/files-command base-graph overlay args)
      "callers" (merged-query/callers base-graph overlay (argument))
      "callees"
      (let [source (first args)
            opts (set (next args))]
        (when-not source
          (throw (ex-info "query callees requires an argument" {:exit-code 2})))
        (when-let [unknown (first (remove #{"--include-external"} opts))]
          (throw (ex-info (str "Unknown query callees option: " unknown) {:exit-code 2})))
        (merged-query/callees base-graph overlay source
                              {:include-external? (contains? opts "--include-external")}))
      "trace"
      (let [source (first args)
            _ (when-not source
                (throw (ex-info "query trace requires an argument" {:exit-code 2})))
            opts (loop [rem (next args) res {}]
                   (if-let [o (first rem)]
                     (if-let [v (second rem)]
                       (recur (nnext rem) (assoc res o v))
                       (throw (ex-info (str o " requires a value") {:exit-code 2})))
                     res))
            depth (if-let [d (get opts "--depth")] (parse-long d) (get-in settings [:context :trace-depth] 4))
            limit (if-let [l (get opts "--limit")] (parse-long l) (get-in settings [:context :trace-limit] 200))]
        (merged-query/transitive-callees base-graph overlay source {:depth depth :limit limit}))
      "entry-points" (merged-query/entry-points base-graph overlay)
      "effects" (merged-query/effects base-graph overlay)
      "unresolved"
      (let [opts (loop [rem (seq args) res {}]
                   (if-let [o (first rem)]
                     (if-let [v (second rem)]
                       (recur (nnext rem) (assoc res o v))
                       (throw (ex-info (str o " requires a value") {:exit-code 2})))
                     res))]
        (merged-query/unresolved
         base-graph overlay
         (cond-> {}
           (opts "--file") (assoc :file (opts "--file"))
           (opts "--platform") (assoc :platform (keyword (opts "--platform")))
           (opts "--kind") (assoc :kind (keyword "edge.kind" (opts "--kind")))
           (opts "--classification") (assoc :classification (keyword (opts "--classification"))))))
      ("topics" "registrations" "dispatchers" "subscribers"
       "state-readers" "state-writers")
      (let [topic (first args)
            _ (when-not topic
                (throw (ex-info (str "query " subcommand " requires a topic ID or key") {:exit-code 2})))
            kind (get query/topic-command-kinds subcommand)]
        (merged-query/topic-relationships
         base-graph overlay topic (cond-> {} kind (assoc :edge-kind kind))))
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
                                                 [ws (select-keys @(:state ov)
                                                                  [:base-sha :fingerprint :overlay-files :last-used])]))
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

(defn- gc-callbacks [registry pool]
  {:on-evict-base
   (fn [repo-id base-sha]
     (semantic-pool/evict-base-worker! pool repo-id base-sha)
     (when-let [repo-entry (get @(:repos registry) repo-id)]
       (when-let [handle (get @(:bases repo-entry) base-sha)]
         (when-let [client (semantic-pool/client-for-base pool handle)]
           (try
             ((requiring-resolve 'llm-context.semantic.next-plaid/delete-index!) client)
             (catch Throwable _)))
         (repo/close-base-handle! repo-entry base-sha))))
   :on-evict-overlay
   (fn [repo-id ws-root]
     (when-let [repo-entry (get @(:repos registry) repo-id)]
       (swap! (:overlays repo-entry) dissoc ws-root)))})

(defn- handle-maintenance [registry pool request]
  (let [data-dir (:data-dir registry)]
    (case (:op request)
      :maintenance-repos
      (let [list-fn (requiring-resolve 'llm-context.global.maintenance/list-repos)]
        {:value (list-fn data-dir)})

      :maintenance-gc
      (let [apply-fn (requiring-resolve 'llm-context.global.maintenance/apply-gc!)
            plan-fn (requiring-resolve 'llm-context.global.maintenance/gc-plan)
            opts (:options request)]
        (if (:dry-run? opts)
          {:value (plan-fn data-dir opts)}
          {:value (apply-fn data-dir opts (gc-callbacks registry pool))}))

      :maintenance-import-local
      (let [import-fn (requiring-resolve 'llm-context.global.maintenance/import-local!)
            ws-root (:workspace-root request)
            settings (load-workspace-config ws-root)
            res (import-fn data-dir ws-root settings (:repo-id request))
            sidecar-running? (= :ready (:status (semantic-pool/sidecar-status pool)))]
        {:value (cond-> res
                  (and (:semantic-imported? res) sidecar-running?)
                  (assoc :restart-recommended? true))}))))

(defn- dispatch [registry pool descriptor started-at request]
  (case (:op request)
    :ping {:value :pong}
    :service-info {:value (merge (contract/global-runtime-identity)
                                 {:pid (lifecycle/current-pid)
                                  :runtime-dir (:runtime-dir descriptor)
                                  :data-dir (:data-dir descriptor)})}
    :service-status {:value (handle-status registry pool descriptor started-at request)}
    :stop {:value :stopping}

    (:maintenance-gc :maintenance-repos :maintenance-import-local)
    (handle-maintenance registry pool request)

    (:query :context :analyze :export :semantic-status :semantic-sync
     :semantic-failures :semantic-dirty :semantic-retry-failed)
    (let [workspace-root (:workspace-root request)
          _ (when-not workspace-root
              (throw (ex-info "Global request requires :workspace-root" {:exit-code 2})))
          settings (load-workspace-config workspace-root)
          op (:op request)
          force-full? (and (= :analyze op) (true? (:full? request)))
          promote-base? (and (= :analyze op) (true? (:promote-base? request)))
          overlay-only? (and (= :analyze op) (true? (:overlay-only? request)))
          ws-state (resolve-workspace-state
                    registry pool workspace-root settings
                    {:repo-id (:repo-id request)
                     :force-full? force-full?
                     :promote-base? promote-base?
                     :overlay-only? overlay-only?
                     :include-freshness?
                     (or (contains? #{:analyze :context :semantic-status :semantic-sync
                                      :semantic-failures :semantic-dirty
                                      :semantic-retry-failed}
                                    op)
                         (and (= :query op) (= "search" (:subcommand request))))})
          base-handle (:base-handle ws-state)
          ov (:overlay ws-state)
          sem-client (semantic-pool/client-for-base pool base-handle)
          value
          (case op
            :analyze
            (cond
              overlay-only?
              (let [counts (read-consistently base-handle false #(merged-query/stats % ov))]
                {:mode :overlay
                 :files (:files counts 0)
                 :changed (get-in ws-state [:delta :changed-count] 0)
                 :deleted (count (get-in ws-state [:delta :deleted] []))
                 :entities (count (:entities ov []))
                 :diagnostics (vec (:diagnostics ov []))
                 :semantic {:enabled? (semantic-reconcile/enabled? settings)}})

              (:analysis-result ws-state)
              (:analysis-result ws-state)

              :else
              (let [counts (read-consistently base-handle false #(merged-query/stats % ov))]
                {:mode :base-ready
                 :files (:files counts 0)
                 :entities (:entities counts 0)
                 :diagnostics (vec (:diagnostics ov []))
                 :semantic {:enabled? (semantic-reconcile/enabled? settings)}}))

            :query
            (let [res (if (= "search" (:subcommand request))
                        (merged-query-search base-handle ov sem-client pool settings (:args request))
                        (read-consistently
                         base-handle true
                         #(merged-query-value % ov sem-client pool settings
                                              (:subcommand request) (:args request))))]
              (attach-workspace-files workspace-root res))

            :context
            (let [options (:options request)
                  packet
                  (if (:intent? options)
                    (let [term (:focus options)
                          plan (pipeline/analyze-search-plan
                                settings term {:intent? true
                                               :seed-mode (:seed-mode options)
                                               :max-seeds (:max-seeds options)})
                          sem-future (future
                                       (merged-query/retrieve-base-semantic-with-overfetch!
                                        (:graph base-handle) ov sem-client settings term
                                        {:mode :hybrid
                                         :semantic-timeout-ms (:semantic-timeout-ms options)
                                         :candidate-count (:candidate-count plan)}))
                          ov-sem-future (when ov
                                          (let [{:keys [positive contrastive?]} (lexical/split-contrastive-query term)
                                                ov-term (if contrastive? positive term)]
                                            (future
                                              (try
                                                (overlay-semantic/search-overlay-semantic
                                                 pool (:graph base-handle) ov settings ov-term
                                                 {:top-k (:candidate-count plan)
                                                  :timeout-ms (:semantic-timeout-ms options)})
                                                (catch Throwable _
                                                  {:candidates [] :overlay-semantic-freshness :unavailable})))))
                          router (semantic-pool/query-router pool)
                          adv-future (when (:intent-rerank? options)
                                       (future (advisory-attempt router term)))
                          reranker (semantic-pool/candidate-reranker pool)
                          need-rerank-q? (and (:intent-rerank? options)
                                              (learned-reranker/available? reranker)
                                              (get-in settings [:context :candidate-reranker :enabled]))
                          rerank-timeout-ms (get-in settings [:context :candidate-reranker :query-timeout-ms] 5000)
                          rerank-q-future (when (and need-rerank-q?
                                                     (not (and adv-future (intent-router/available? router))))
                                            (future
                                              (learned-reranker/encode-query
                                               reranker term rerank-timeout-ms)))
                          lexical-future (future
                                           (let [gen @(:generation base-handle)]
                                             {:gen gen
                                              :results (read-consistently
                                                        base-handle true
                                                        #(merged-query/intent-lexical-results
                                                          % ov term (:candidate-count plan)
                                                          (:intent-rerank? options)))}))
                          semantic-attempt @sem-future
                          ov-candidates (if ov-sem-future @ov-sem-future [])
                          advisory (when adv-future @adv-future)
                          rerank-q-emb (or (:query-embedding advisory)
                                           (when rerank-q-future @rerank-q-future)
                                           (when (and need-rerank-q? (not rerank-q-future))
                                             (learned-reranker/encode-query
                                              reranker term rerank-timeout-ms)))
                          advisory (when advisory (dissoc advisory :query-embedding))
                          lex-attempt @lexical-future]
                      (read-consistently
                       base-handle true
                       (fn [g]
                         (let [search (merged-query/search-explain-with-attempt
                                       g ov settings term semantic-attempt ov-candidates
                                       {:source-preference (:source-preference options)
                                        :intent-rerank? (:intent-rerank? options)
                                        :intent-advisory advisory
                                        :candidate-reranker reranker
                                        :precomputed-rerank-query rerank-q-emb
                                        :seed-mode (:seed-mode options)
                                        :max-seeds (:max-seeds options)
                                        :precomputed-lexical-results
                                        (when (= (:gen lex-attempt) @(:generation base-handle))
                                          (:results lex-attempt))})]
                           (merged-query/build-context
                            g ov options
                            (fn [_] (context/resolve-intent-focus term search)))))))
                    (read-consistently
                     base-handle true
                     (fn [g]
                       (merged-query/build-context
                        g ov options
                        (fn [_] (merged-query/resolve-symbol-focus
                                  g ov (:focus options)
                                  (min 32 (max 1 (quot (:max-tokens options 8000) 8)))))))))]
              (if (= :markdown (:format options))
                (context/markdown packet)
                packet))

            :export
            (read-consistently base-handle true
                               #(merged-query/export-render % ov (:format request)))

            :semantic-status
            (read-consistently
             base-handle false
             #(assoc (semantic-state/semantic-summary
                      % semantic-reconcile/provider (System/currentTimeMillis))
                     :graph-state :ready
                     :service-state :running
                     :overlay-files (get-in ws-state [:delta :changed-count] 0)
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

(defn- resolve-cli-project-path [cwd project-opt]
  (let [p (Paths/get (or project-opt ".") (make-array String 0))]
    (if (.isAbsolute p)
      (str (.normalize p))
      (str (.normalize (.resolve (.toAbsolutePath (Paths/get (or cwd ".")
                                                           (make-array String 0)))
                                 p))))))

(defn- fast-path-spec [args]
  (loop [remaining (seq args)
         project nil
         local? false
         global? false
         help? false
         command nil
         cmd-args []]
    (if-let [arg (first remaining)]
      (cond
        (#{"-C" "--project"} arg)
        (if-let [value (second remaining)]
          (recur (nnext remaining) value local? global? help? command cmd-args)
          {:allowed? false})

        (= "--local" arg)
        (recur (next remaining) project true global? help? command cmd-args)

        (= "--global" arg)
        (recur (next remaining) project local? true help? command cmd-args)

        (#{"--no-autostart" "-q" "--quiet"} arg)
        (recur (next remaining) project local? global? help? command cmd-args)

        (= "--repo-id" arg)
        (if (second remaining)
          (recur (nnext remaining) project local? global? help? command cmd-args)
          {:allowed? false})

        (#{"-h" "--help"} arg)
        (recur (next remaining) project local? global? true command cmd-args)

        (nil? command)
        (recur (next remaining) project local? global? help? arg cmd-args)

        :else
        (recur (next remaining) project local? global? help? command (conj cmd-args arg)))
      (let [effective-cmd (cond help? "help"
                                (nil? command) "help"
                                :else command)
            subcmd (first cmd-args)
            allowed?
            (and (not local?)
                 (case effective-cmd
                   ("help" "version" "query" "context" "stats"
                    "entry-points" "side-effects") true
                   ("export" "summary")
                   (not-any? #(or (= "--output" %) (= "-o" %)
                                  (str/starts-with? (str %) "--output="))
                             cmd-args)
                   "semantic" (and (contains? #{nil "status" "failures" "dirty"} subcmd)
                                   (not-any? #(= "--watch" %) cmd-args))
                   "service" (contains? #{nil "status"} subcmd)
                   false))]
        {:allowed? allowed?
         :command effective-cmd
         :project project
         :global? global?
         :needs-project? (not (contains? #{"help" "version" "models"}
                                         effective-cmd))}))))

(defn- handle-cli-fast [registry pool descriptor started-at request]
  (let [args (vec (or (:args request) []))
        cwd (or (:cwd request) ".")
        {:keys [allowed? project global? needs-project?]} (fast-path-spec args)]
    (if-not allowed?
      {:fallback true}
      (let [local-mode?
            (when (and needs-project? (not global?))
              (try
                (let [ws-root (resolve-cli-project-path cwd project)
                      settings (load-workspace-config ws-root)]
                  (= :local (get-in settings [:service :mode] :global)))
                (catch Throwable _
                  false)))]
        (if local-mode?
          {:fallback true}
          (let [global-request-fn
                (fn [cli-context payload req-opts]
                  (let [full-payload (cond-> (assoc payload :protocol-version 2)
                                       cli-context
                                       (assoc :workspace-root (:root-str cli-context))
                                       (:repo-id req-opts)
                                       (assoc :repo-id (:repo-id req-opts)))]
                    (try
                      (let [res (dispatch registry pool descriptor started-at full-payload)]
                        (cond-> {:ok true :value (:value res)}
                          (:meta res) (assoc :meta (:meta res))))
                      (catch Throwable error
                        (cond-> {:ok false
                                 :error (.getMessage error)
                                 :exit-code (or (:exit-code (ex-data error)) 1)}
                          (:type (ex-data error))
                          (assoc :type (:type (ex-data error))))))))
                run-fast (requiring-resolve 'llm-context.cli/run-captured-in-process)]
            (run-fast args {:cwd cwd
                            :global-request-fn global-request-fn})))))))

(defn- handle! [connection token registry pool descriptor started-at]
  (with-open [conn connection
              reader (PushbackReader. (InputStreamReader. (transport/input-stream conn)))
              writer (PrintWriter. (transport/output-stream conn) true)]
    (let [request (edn/read {:eof nil} reader)]
      (if (= :cli-fast (:op request))
        (let [response
              (try
                (when-not (= token (:token request))
                  (throw (ex-info "Invalid global service token" {:exit-code 2})))
                (handle-cli-fast registry pool descriptor started-at request)
                (catch Throwable error
                  (if (= 2 (:exit-code (ex-data error)))
                    {:ok false :error (.getMessage error) :exit-code 2}
                    {:fallback true})))]
          (.println writer (json/write-str response))
          false)
        (let [response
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
          (and (:ok response) (= :stop (:op request))))))))

(defn- reject-busy! [connection]
  (with-open [conn connection]
    (daemon-common/reject-busy!
     (transport/output-stream conn)
     "Global daemon is busy; retry shortly")))

(defn- request-executor [settings]
  (daemon-common/bounded-executor
   "llm-context-global-req-"
   (get-in settings [:service :request-threads] 4)
   (get-in settings [:service :request-queue-capacity] 32)))

(defn start!
  "Start the resident user-level global multi-worktree daemon."
  ([] (start! {}))
  ([{:keys [systemd-socket? runtime-factory router-factory encode-fn settings
            disable-sidecars?] :as opts}]
   (let [runtime-dir (paths/runtime-dir opts)
         data-dir (paths/data-dir opts)
         sidecars-disabled? (or disable-sidecars?
                                (= "1" (System/getenv "LLM_CONTEXT_DISABLE_SIDECARS")))
         settings (cond-> (or settings (config/defaults))
                    sidecars-disabled?
                    (-> (assoc-in [:semantic :providers] [])
                        (assoc-in [:semantic :lateon-code :enabled] false)
                        (assoc-in [:context :query-router :enabled] false)
                        (assoc-in [:context :candidate-reranker :enabled] false)))
         _ (paths/ensure-dir-0700! runtime-dir)
         _ (paths/ensure-dir-0700! data-dir)
         probe (global-client/probe (assoc opts :runtime-dir (str runtime-dir)))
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
             requests (request-executor settings)
             gc-interval-ms (long (get-in settings [:global :gc-interval-ms] 3600000))
             gc-future (future
                         (loop [next-gc-at (+ (System/currentTimeMillis) gc-interval-ms)]
                           (when @running
                             (let [outcome
                                   (try
                                     (let [remaining (- next-gc-at (System/currentTimeMillis))]
                                       (if (pos? remaining)
                                         (do
                                           (Thread/sleep (min 1000 remaining))
                                           next-gc-at)
                                         (do
                                           (when-let [apply-fn (requiring-resolve 'llm-context.global.maintenance/apply-gc!)]
                                             (apply-fn data-dir {:overlay-ttl-days (get-in settings [:global :overlay-ttl-days] 7)
                                                                 :keep-bases (get-in settings [:global :keep-bases] 2)}
                                                       (gc-callbacks registry pool)))
                                           (+ (System/currentTimeMillis) gc-interval-ms))))
                                     (catch InterruptedException _ ::stop)
                                     (catch Throwable _
                                       (+ (System/currentTimeMillis) gc-interval-ms)))]
                               (when (and @running (not= ::stop outcome))
                                 (recur outcome))))))]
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
             (reset! running false)
             (future-cancel gc-future)
             (.shutdown requests)
             (when-not (.awaitTermination requests 10 TimeUnit/SECONDS)
               (.shutdownNow requests))
             (when @shutdown-hook-registered?
               (try (.removeShutdownHook (Runtime/getRuntime) shutdown-hook)
                    (catch IllegalStateException _)))
             (lifecycle/delete-owned! runtime-dir instance-id)
             (try (.close listener) (catch Throwable _))
             (git/close-workspace-watchers!)
             (semantic-pool/stop! pool)
             (repo/shutdown-registry! registry))))))))
