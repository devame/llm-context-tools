(ns llm-context.cli
  (:require [clojure.string :as str]
            [llm-context.version :as version])
  (:import [java.io StringWriter]
           [java.nio.file Paths]))

(def ^:dynamic *default-cwd* ".")
(def ^:dynamic *in-process-global-request* nil)

(defn- resolve-project-path [path]
  (let [p (Paths/get (or path ".") (make-array String 0))]
    (if (.isAbsolute p)
      (str (.normalize p))
      (str (.normalize (.resolve (.toAbsolutePath (Paths/get (or *default-cwd* ".")
                                                           (make-array String 0)))
                                 p))))))

(defn- resolve-fn [symbol]
  (requiring-resolve symbol))

(defn- pprint! [value]
  ((resolve-fn 'clojure.pprint/pprint) value))

(defn- load-config [context]
  ((resolve-fn 'llm-context.config/load-config) context))

(defn- default-config []
  ((resolve-fn 'llm-context.config/defaults)))

(defn- global-request! [cli-context request options]
  ((resolve-fn 'llm-context.global.client/request!) cli-context request options))

(defn- service-request
  ([context request]
   ((resolve-fn 'llm-context.service.client/request) context request))
  ([context request options]
   ((resolve-fn 'llm-context.service.client/request) context request options)))

(defn- collapse-platforms [items]
  ((resolve-fn 'llm-context.lexical/collapse-platforms) items))

(defn- with-graph [context settings f]
  (let [graph ((resolve-fn 'llm-context.store/open) context settings)]
    (try
      (f graph)
      (finally (.close ^java.io.Closeable graph)))))

(defn- with-compatible-graph [context settings f]
  (with-graph
    context settings
    (fn [graph]
      ((resolve-fn 'llm-context.store/assert-query-compatible!) graph)
      (f graph))))

(def ^:private unavailable ::unavailable)

(defn- response-value [response]
  (if response
    (if (:ok response)
      (:value response)
      (throw (ex-info (:error response) {:exit-code (:exit-code response)
                                         :type (:type response)})))
    unavailable))

(defn- remote-value
  ([context request]
   (response-value (service-request context request)))
  ([context request options]
   (response-value (service-request context request options))))

(defn effective-mode
  "Determine :global or :local mode from CLI flags, LLM_CONTEXT_MODE, and config."
  [cli-context settings]
  (let [opts (:options cli-context)
        env (some-> (System/getenv "LLM_CONTEXT_MODE") str/trim str/lower-case)]
    (cond
      (:local? opts) :local
      (:global? opts) :global
      (= "local" env) :local
      (= "global" env) :global
      :else (get-in settings [:service :mode] :global))))

(defn- autostart-enabled? [cli-context]
  (let [env (some-> (System/getenv "LLM_CONTEXT_AUTOSTART") str/trim)]
    (and (not (get-in cli-context [:options :no-autostart?]))
         (not= "0" env)
         (not= "false" (some-> env str/lower-case)))))

(defn- global-request-opts
  ([cli-context] (global-request-opts cli-context {}))
  ([cli-context extra]
   (cond-> (merge {:no-autostart? (not (autostart-enabled? cli-context))} extra)
     (get-in cli-context [:options :repo-id])
     (assoc :repo-id (get-in cli-context [:options :repo-id])))))

(defn- global-response
  ([cli-context request] (global-response cli-context request {}))
  ([cli-context request extra-opts]
   (let [opts (global-request-opts cli-context extra-opts)]
     (if-let [req-fn *in-process-global-request*]
       (req-fn cli-context request opts)
       (global-request! cli-context request opts)))))

(defn- global-value
  ([cli-context request] (response-value (global-response cli-context request)))
  ([cli-context request extra-opts]
   (response-value (global-response cli-context request extra-opts))))

(def ^:private help-data
  (delay
    (let [resource-fn (resolve-fn 'clojure.java.io/resource)
          read-str (resolve-fn 'clojure.edn/read-string)
          {:keys [usage-body topic-subcommands topic-help-template
                  outline-help query-subcommand-help command-help-specs]}
          (read-str (slurp (resource-fn "llm_context/cli-help.edn")))
          query-subs (into (assoc query-subcommand-help
                                  "outline" outline-help
                                  "file-symbols" outline-help)
                           (map (fn [sub] [sub (format topic-help-template sub)]))
                           topic-subcommands)]
      {:usage-body usage-body
       :command-help-specs
       (assoc-in command-help-specs ["query" :subcommands] query-subs)})))

(defn usage []
  (str "llm-context " version/value "\n\n" (:usage-body @help-data)))

(defn command-usage
  "Return top-level or per-command/subcommand help text."
  [args]
  (let [cmd (first (remove #(str/starts-with? % "-") args))]
    (if-not cmd
      (usage)
      (let [spec (get-in @help-data [:command-help-specs cmd])]
        (when-not spec
          (throw (ex-info (str "Unknown command: " cmd)
                          {:exit-code 2 :command cmd})))
        (let [candidate-sub (second args)
              subcmd (when (and candidate-sub (not (str/starts-with? candidate-sub "-")))
                       candidate-sub)]
          (if (and subcmd (:subcommands spec))
            (or (get (:subcommands spec) subcmd)
                (throw (ex-info (str "Unknown " cmd " subcommand: " subcmd)
                                {:exit-code 2 :command cmd :subcommand subcmd})))
            (:text spec)))))))

(defn parse-args
  "Parse global options without interpreting command-specific arguments."
  [args]
  (loop [remaining (seq args)
         parsed {:project "." :quiet? false :command nil :args []}]
    (if-let [arg (first remaining)]
      (cond
        (#{"-C" "--project"} arg)
        (if-let [value (second remaining)]
          (recur (nnext remaining) (assoc parsed :project value))
          (throw (ex-info (str arg " requires a path") {:exit-code 2})))

        (= "--local" arg)
        (recur (next remaining) (assoc parsed :local? true))

        (= "--global" arg)
        (recur (next remaining) (assoc parsed :global? true))

        (= "--no-autostart" arg)
        (recur (next remaining) (assoc parsed :no-autostart? true))

        (= "--repo-id" arg)
        (if-let [value (second remaining)]
          (recur (nnext remaining) (assoc parsed :repo-id value))
          (throw (ex-info "--repo-id requires an identifier" {:exit-code 2})))

        (#{"-q" "--quiet"} arg)
        (recur (next remaining) (assoc parsed :quiet? true))

        (#{"-h" "--help"} arg)
        (recur (next remaining) (assoc parsed :help? true))

        (nil? (:command parsed))
        (recur (next remaining) (assoc parsed :command arg))

        :else
        (recur (next remaining) (update parsed :args conj arg)))
      (if (:help? parsed)
        (let [command (:command parsed)
              help-args (if (and command (not= "help" command))
                          (into [command] (:args parsed))
                          (:args parsed))]
          (-> parsed
              (dissoc :help?)
              (assoc :command "help" :args help-args)))
        (update parsed :command #(or % "help"))))))

(defmulti execute (fn [_context command _args] command))

(defmethod execute "help" [_ _ args]
  (print (command-usage args))
  0)

(defmethod execute "version" [_ _ _]
  (println version/value)
  0)

(defn- parse-options [args defaults spec unknown-msg]
  (loop [remaining (seq args)
         acc defaults]
    (if-let [arg (first remaining)]
      (if-let [{:keys [type key missing invalid parse]} (get spec arg)]
        (case type
          :bool
          (recur (next remaining) (assoc acc key true))
          :fn
          (recur (nnext remaining) (parse acc (second remaining)))
          (let [raw (second remaining)]
            (when (and missing (nil? raw))
              (throw (ex-info missing {:exit-code 2})))
            (let [parsed-val
                  (case type
                    :string raw
                    :keyword (some-> raw keyword)
                    :pos-int (let [n (some-> raw parse-long)]
                               (when-not (pos-int? n)
                                 (throw (ex-info (or invalid missing)
                                                 {:exit-code 2})))
                               n))]
              (recur (nnext remaining) (assoc acc key parsed-val)))))
        (throw (ex-info (unknown-msg arg) {:exit-code 2})))
      acc)))

(defn- parse-model-options [args]
  (parse-options
   args
   {:source-roots {}}
   {"--manifest" {:type :string :key :manifest}
    "--manifest-sha256" {:type :string :key :manifest-sha256}
    "--cache" {:type :string :key :cache}
    "--registry" {:type :string :key :registry}
    "--roles" {:type :fn
               :parse (fn [acc value]
                        (assoc acc :selected-roles
                               (mapv keyword (str/split (or value "") #","))))}
    "--source-root" {:type :fn
                     :parse (fn [acc value]
                              (let [[role path] (str/split (or value "") #"=" 2)]
                                (when (or (str/blank? role) (str/blank? path))
                                  (throw (ex-info "--source-root requires ROLE=PATH"
                                                  {:exit-code 2})))
                                (assoc-in acc [:source-roots (keyword role)] path)))}}
   #(str "Unknown models option: " %)))

(defmethod execute "models" [_ _ args]
  (let [[subcommand & options] args]
    (case subcommand
      "install"
      (let [parsed (parse-model-options options)
            cache (or (:cache parsed) (System/getenv "LLM_CONTEXT_MODEL_CACHE"))]
        (when (str/blank? cache)
          (throw (ex-info "models install requires --cache or LLM_CONTEXT_MODEL_CACHE"
                          {:exit-code 2})))
        (let [result ((resolve-fn 'llm-context.model-packages/install!)
                      (assoc parsed :cache cache))]
          (doseq [[role package] (:roles result)]
            (println (format "%s: %s@%s -> %s"
                             (name role) (:model package) (:revision package)
                             (:path package)))))
        0)

      "status"
      (let [parsed (parse-model-options options)
            registry (or (:registry parsed)
                         (System/getenv "LLM_CONTEXT_MODEL_REGISTRY"))
            installed ((resolve-fn 'llm-context.model-packages/read-registry)
                       registry)]
        (if installed
          (pprint! installed)
          (println "No installed model registry is configured."))
        0)

      (throw (ex-info "Usage: llm-context models install|status [options]"
                      {:exit-code 2})))))

(defn- confirm-project-root? [context]
  (printf "Initialize llm-context in %s? [y/N] " (:root-str context))
  (flush)
  (let [answer (some-> (read-line) str/trim str/lower-case)]
    (case answer
      ("y" "yes") true
      ("" "n" "no") false
      nil (throw (ex-info "Confirmation input is unavailable; rerun init with --yes"
                          {:exit-code 2}))
      (throw (ex-info "Please answer yes or no" {:exit-code 2})))))

(defmethod execute "init" [context _ args]
  (when-let [unknown (first (remove #{"--yes"} args))]
    (throw (ex-info (str "Unknown init option: " unknown) {:exit-code 2})))
  (if (or (some #{"--yes"} args) (confirm-project-root? context))
    (println "Created" (str ((resolve-fn 'llm-context.config/init!) context)))
    (println "Initialization cancelled; no files were written."))
  0)

(defn- diagnostic-message
  [{:keys [level kind file path language message size row column count]}]
  (let [count (long (or count 1))]
    (str (name (or level :info)) " " (name kind) ": "
         (case kind
           :missing-include (str "configured path does not exist: " path)
           :grammar-unavailable (str file " (" (some-> language name) ")")
           :file-too-large (str file " (" size " bytes)")
           :binary-file file
           :clj-kondo (str file
                           (when (and row column)
                             (str ":" row ":" column))
                           ": " message)
           :semantic-provider-failed (or message "semantic provider failed")
           (or file path message (pr-str kind)))
         (when (> count 1)
           (format " (%d occurrences)" count)))))

(defn- diagnostic-count [diagnostics]
  (reduce + 0 (map #(long (or (:count %) 1)) diagnostics)))

(defmethod execute "doctor" [context _ args]
  (when-let [unknown (first (remove #{"--verify-checksums"} args))]
    (throw (ex-info (str "Unknown doctor option: " unknown) {:exit-code 2})))
  (let [verify-checksums? (boolean (some #{"--verify-checksums"} args))
        checks ((resolve-fn 'llm-context.runtime.doctor/check)
                context (load-config context)
                {:verify-checksums? verify-checksums?})]
    ((resolve-fn 'llm-context.runtime.doctor/print-report) checks)
    (if ((resolve-fn 'llm-context.runtime.doctor/healthy?) checks) 0 1)))

(defmethod execute "setup" [_ _ args]
  (let [unknown (first (remove #{"--install-cudnn" "--yes"} args))]
    (when unknown
      (throw (ex-info (str "Unknown setup option: " unknown) {:exit-code 2})))
    ((resolve-fn 'llm-context.runtime.setup/run!)
     {:install-cudnn? (boolean (some #{"--install-cudnn"} args))
      :yes? (boolean (some #{"--yes"} args))})))

(defn- analysis-progress-message
  [{:keys [stage files diagnostics completed total file entities
           exact-edges references external dynamic ambiguous unresolved
           upserts deletes deferred batch-size phase
           written skipped
           elapsed-seconds archive-path probe-path usable-bytes
           minimum-free-space-bytes]
    :as event}]
  (case stage
    :discover-start "Discovering source files..."
    :legacy-graph-archived
    (str "Archived the interrupted legacy graph at " archive-path
         "; rebuilding from a fresh database...")
    :storage-preflight
    (format "Storage preflight: %.1f GiB usable at %s (%.1f GiB reserve)"
            (/ (double usable-bytes) 1073741824.0) probe-path
            (/ (double minimum-free-space-bytes) 1073741824.0))
    :storage-sample
    (format "Storage growth: %.2f GiB"
            (/ (double (or (:operation-growth-bytes event) 0))
               1073741824.0))
    :discover-complete
    (format "Discovered %d supported files (%d diagnostics)" files diagnostics)
    :parse-progress (format "Parsing %d/%d: %s" completed total file)
    :parse-complete (format "Parsed %d/%d files" completed total)
    :analyzer-phase-start
    (format "Analyzer phase started: %s" (name phase))
    :analyzer-phase-complete
    (format "Analyzer phase completed: %s (%.1f ms)"
            (name phase) (double (:elapsed-ms event)))
    :semantic-start "Running configured semantic providers..."
    :semantic-complete "Semantic provider stage complete"
    :analyzer-finalize-start "Finalizing analyzer graph facts..."
    :analyzer-finalize-complete
    (format (str "Graph quality: %d exact edges, %d references "
                 "(%d external, %d dynamic, %d ambiguous, %d unresolved)")
            exact-edges references external dynamic ambiguous unresolved)
    :semantic-reconcile-start "Reconciling semantic indexing jobs..."
    :semantic-reconcile-complete
    (format "Semantic reconciliation queued %d upserts and %d deletions (%d deferred)"
            upserts deletes deferred)
    :persist-start (format "Persisting %d entities in batches of %d..."
                           entities batch-size)
    :persist-progress
    (case phase
      :upsert
      (format "Examined %d/%d entities (%d written, %d unchanged)"
              completed total (or written 0) (or skipped 0))
      :cleanup (format "Removed %d/%d stale entities" completed total)
      (format "Processed %d/%d entities" completed total))
    :complete (format "Full analysis completed in %d seconds" elapsed-seconds)
    (str "Analysis stage: " (name stage))))

(defn- print-analysis-progress! [event]
  (let [timestamp (.format (java.time.ZonedDateTime/now)
                           (java.time.format.DateTimeFormatter/ofPattern
                            "yyyy-MM-dd HH:mm:ss"))]
    (println (format "[%s] %s" timestamp (analysis-progress-message event)))
    (flush)))

(defn- run-local-analysis!
  "Run analysis outside the resident service while preserving the same
  durable progress contract used by service-owned analysis."
  [context settings full? progress-state progress-printer]
  (let [operation (if full? :full-analysis :incremental-analysis)
        record! (resolve-fn 'llm-context.service.progress/record!)
        progress-fn
        (fn [event]
          (record! progress-state event)
          (when progress-printer
            (progress-printer event)))]
    ((resolve-fn 'llm-context.service.progress/begin!) progress-state operation)
    (try
      (let [result
            (if full?
              ((resolve-fn 'llm-context.analysis.full/analyze!)
               context settings progress-fn)
              ((resolve-fn 'llm-context.analysis.incremental/analyze!)
               context settings))]
        ((resolve-fn 'llm-context.service.progress/complete!) progress-state result)
        result)
      (catch Throwable error
        ((resolve-fn 'llm-context.service.progress/fail!) progress-state error)
        (throw error)))))

(defn- maybe-start-semantic-service!
  "Start the project service after local analysis has queued semantic work.
  The analysis must finish first so the service never competes with the
  analyzer for the project's Datalevin writer lock."
  [context result local-analysis? check? no-service?]
  (when (and local-analysis?
             (not check?)
             (not no-service?)
             (true? (get-in result [:semantic :enabled?])))
    (try
      {:result ((resolve-fn 'llm-context.service.daemon/start!) context)}
      (catch Exception error
        {:error error}))))

(defn- semantic-acceleration-warning [context settings]
  (let [lateon-settings (get-in settings [:semantic :lateon-code])
        enabled? (and (true? (:enabled lateon-settings))
                      (= :background (:mode lateon-settings))
                      (contains? (set (get-in settings [:semantic :providers]))
                                 :lateon-code))
        executable (when enabled?
                     ((resolve-fn 'llm-context.semantic.runtime/find-executable)
                      (first (:next-plaid-command lateon-settings))))
        model-path (when (and enabled? executable)
                     ((resolve-fn 'llm-context.semantic.runtime/model-path)
                      context lateon-settings))]
    (when (and enabled? executable model-path)
      (try
        (let [selection ((resolve-fn 'llm-context.accelerator/resolve-runtime)
                         lateon-settings executable model-path)]
          (when-let [reasons (seq (:fallback-reasons selection))]
            (format
             "Warning: semantic inference is using %s. GPU acceleration was not selected; %s. Run 'llm-context doctor' for details."
             ((resolve-fn 'llm-context.accelerator/describe) selection)
             ((resolve-fn 'llm-context.accelerator/fallback-actions) reasons))))
        (catch clojure.lang.ExceptionInfo error
          (format
           "Warning: semantic GPU acceleration is unavailable: %s. Run 'llm-context doctor' for details."
           (.getMessage error)))))))

(defn- print-semantic-service-start! [service-result]
  (let [{:keys [status pid log-path]} service-result
        state (if (= :running status) "started" "starting")
        pid-text (if pid (format " (pid %d)" pid) "")]
    (println (format "Semantic indexing service %s%s; log: %s"
                     state pid-text log-path))))

(defn- semantic-service-warning [context]
  (try
    (let [response (service-request
                    context {:op :semantic-status}
                    {:request-timeout 1000})
          runtime (get-in response [:value :runtime])
          first-alert (first (get-in response [:value :health :alerts]))]
      (cond
        (and response (not (:ok response)))
        (str "Warning: project service health is unavailable: "
             (:error response) ". Run 'llm-context doctor' for details.")

        first-alert
        (str "Warning: " (:detail first-alert)
             (when-let [action (:action first-alert)]
               (str " Action: " action ".")))

        (:runtime-diagnostic runtime)
        (let [{:keys [detail action]} (:runtime-diagnostic runtime)]
          (str "Warning: semantic inference is degraded: " detail
               " Action: " action
               ". Run 'llm-context doctor' for details."))

        (= :failed (:status runtime))
        (str "Warning: semantic inference failed to start: "
             (or (:detail runtime) "unknown runtime error")
             ". Run 'llm-context doctor' for details.")))
    (catch Throwable error
      (str "Warning: unable to read project service health: "
           (.getMessage error) ". Run 'llm-context doctor' for details."))))

(defmethod execute "analyze" [context _ args]
  (when-let [unknown (first (remove #{"--full" "--check" "--no-service"
                                      "--promote-base" "--overlay-only"} args))]
    (throw (ex-info (str "Unknown analyze option: " unknown) {:exit-code 2})))
  (let [force-full? (boolean (some #{"--full"} args))
        check? (boolean (some #{"--check"} args))
        no-service? (boolean (some #{"--no-service"} args))
        promote-base? (boolean (some #{"--promote-base"} args))
        overlay-only? (boolean (some #{"--overlay-only"} args))]
    (when (and check? (or force-full? promote-base? overlay-only?))
      (throw (ex-info "analyze --check cannot be combined with write flags"
                      {:exit-code 2})))
    (when (and promote-base? overlay-only?)
      (throw (ex-info "analyze --promote-base and --overlay-only cannot be combined"
                      {:exit-code 2})))
    (let [settings (load-config context)
          mode (effective-mode context settings)
          global-path? (and (= :global mode) (not check?) (not no-service?))]
      (if global-path?
        (let [result (global-value context
                                   {:op :analyze
                                    :full? force-full?
                                    :promote-base? promote-base?
                                    :overlay-only? overlay-only?}
                                   {:request-timeout 86400000})]
          (when-not (get-in context [:options :quiet?])
            (println
             (case (:mode result)
               :overlay
               (format "Refreshed workspace overlay: %d files (%d changed, %d deleted)"
                       (:files result) (:changed result) (:deleted result))
               :base-ready
               (format "Global base snapshot ready (%d files)" (:files result))
               :incremental
               (format "Analyzed %d files: %d changed, %d deleted (%d diagnostics)"
                       (:files result) (:changed result) (:deleted result)
                       (diagnostic-count (:diagnostics result)))
               (format "Analyzed %d files into %d entities (%d diagnostics)"
                       (:files result) (:entities result)
                       (diagnostic-count (:diagnostics result)))))
            (when (get-in result [:semantic :enabled?])
              (println
               (format
                "Semantic indexing queued: %d upserts, %d deletions (%d deferred)"
                (get-in result [:semantic :queued-upserts] 0)
                (get-in result [:semantic :queued-deletes] 0)
                (get-in result [:semantic :deferred] 0))))
            (doseq [diagnostic (:diagnostics result)]
              (println "  " (diagnostic-message diagnostic))))
          0)
        (let [_ (when (and (not check?) (not no-service?))
                  ((resolve-fn 'llm-context.service.daemon/ensure-compatible!)
                   context))
              progress (when-not (get-in context [:options :quiet?])
                         print-analysis-progress!)
              remote (if check?
                       unavailable
                       (remote-value context
                                     {:op :analyze :full? (boolean force-full?)}
                                     {:request-timeout 86400000}))
              local-progress-state (when (and (not check?) (= unavailable remote))
                                     ((resolve-fn 'llm-context.service.progress/create)
                                      context))
              full? (if (and (not check?) (= unavailable remote))
                      (or force-full?
                          (let [graph-state (with-graph
                                              context settings
                                              #((resolve-fn 'llm-context.store/graph-state) %))]
                            (contains? #{:empty :incompatible :unavailable} graph-state)))
                      (boolean force-full?))
              result
              (cond
                check?
                ((resolve-fn 'llm-context.analysis.check/check!) context settings)

                (not= unavailable remote) remote

                (= unavailable remote)
                (run-local-analysis! context settings full? local-progress-state
                                     progress)

                :else
                remote)]
          (let [service-start
                (maybe-start-semantic-service!
                 context result (= unavailable remote) check? no-service?)]
            (when-not (get-in context [:options :quiet?])
              (println
               (case (:mode result)
                 :check
                 (format (str "Validated %d files and %d canonical entities: "
                              "%d symbols, %d exact edges, %d references "
                              "(%d diagnostics)")
                         (:files result) (:entities result) (:symbols result)
                         (:exact-edges result) (:references result)
                         (diagnostic-count (:diagnostics result)))
                 :incremental
                 (format "Analyzed %d files: %d changed, %d deleted (%d diagnostics)"
                         (:files result) (:changed result) (:deleted result)
                         (diagnostic-count (:diagnostics result)))
                 (format "Analyzed %d files into %d entities (%d diagnostics)"
                         (:files result) (:entities result)
                         (diagnostic-count (:diagnostics result)))))
              (when (get-in result [:semantic :enabled?])
                (println
                 (format
                  "Semantic indexing queued: %d upserts, %d deletions (%d deferred)"
                  (get-in result [:semantic :queued-upserts] 0)
                  (get-in result [:semantic :queued-deletes] 0)
                  (get-in result [:semantic :deferred] 0))))
              (doseq [diagnostic (:diagnostics result)]
                (println "  " (diagnostic-message diagnostic)))
              (when-not check?
                (when-let [warning (semantic-acceleration-warning context settings)]
                  (println warning)))
              (when-let [started (:result service-start)]
                (print-semantic-service-start! started))
              (when (and (not check?) (not no-service?))
                (when-let [warning (semantic-service-warning context)]
                  (println warning))))
            (if-let [error (:error service-start)]
              (do
                (binding [*out* *err*]
                  (println (str "Semantic indexing service failed to start: "
                                (or (.getMessage error) (str error)))))
                1)
              0)))))))

(defn- require-argument [subcommand args]
  (or (first args)
      (throw (ex-info (str "query " subcommand " requires an argument")
                      {:exit-code 2}))))

(defn- execute-query [graph semantic-client settings subcommand args]
  (case subcommand
    "stats" ((resolve-fn 'llm-context.query/stats) graph)
    "find-symbol" ((resolve-fn 'llm-context.query/find-symbol)
                   graph (require-argument subcommand args))
    ("outline" "file-symbols") ((resolve-fn 'llm-context.query/outline-command)
                                graph args)
    "files" ((resolve-fn 'llm-context.query/files-command) graph args)
    "search"
    (let [{:keys [term mode source-preference intent-rerank?
                  semantic-timeout-ms explain?]}
          ((resolve-fn 'llm-context.query/parse-search-args) args)]
      ((resolve-fn 'llm-context.query/search-explain)
       graph semantic-client settings term
       {:mode mode :source-preference source-preference
        :intent-rerank? intent-rerank?
        :semantic-timeout-ms semantic-timeout-ms
        :include-features? (boolean explain?)}))
    "callers" ((resolve-fn 'llm-context.query/callers)
               graph (require-argument subcommand args))
    "callees" ((resolve-fn 'llm-context.query/callees-command) graph args)
    "trace" ((resolve-fn 'llm-context.query/trace-command)
             graph settings args)
    "entry-points" ((resolve-fn 'llm-context.query/entry-points) graph)
    "effects" ((resolve-fn 'llm-context.query/effects) graph)
    "unresolved" ((resolve-fn 'llm-context.query/unresolved-command)
                  graph args)
    ("topics" "registrations" "dispatchers" "subscribers"
     "state-readers" "state-writers")
    ((resolve-fn 'llm-context.query/topics-command) graph subcommand args)
    (throw (ex-info (str "Unknown query: " subcommand) {:exit-code 2}))))

(defn- extract-query-display-options
  "Strip CLI display options (--format, --limit) from query subcommand arguments
  without changing the underlying service/local query argument contracts."
  [subcommand args]
  (loop [remaining (seq args)
         forwarded []
         format :edn
         limit nil]
    (if-let [arg (first remaining)]
      (cond
        (= "--format" arg)
        (let [value (second remaining)]
          (when-not (contains? #{"edn" "compact"} value)
            (throw (ex-info "query --format requires edn or compact"
                            {:exit-code 2 :format value})))
          (recur (nnext remaining) forwarded (keyword value) limit))

        (and (= "--limit" arg) (not= "trace" subcommand))
        (let [value (second remaining)
              parsed (some-> value parse-long)]
          (when-not (pos-int? parsed)
            (throw (ex-info "query --limit requires a positive integer"
                            {:exit-code 2 :limit value})))
          (recur (nnext remaining) forwarded format parsed))

        :else
        (recur (next remaining) (conj forwarded arg) format limit))
      (do
        (when (and limit (= "stats" subcommand))
          (throw (ex-info "query stats does not accept --limit" {:exit-code 2})))
        {:args forwarded :format format :limit limit}))))

(defn- limit-query-value
  [subcommand value limit]
  (cond
    (= "search" subcommand)
    (let [results (collapse-platforms (vec (:results value)))
          value (assoc value :results results)
          total (count results)]
      {:value (if limit (assoc value :results (vec (take limit results))) value)
       :total-count total})

    (and (= "find-symbol" subcommand) (map? value))
    (let [suggestions (vec (:suggestions value))
          total (count suggestions)]
      {:value (if limit
                (assoc value :suggestions (vec (take limit suggestions)))
                value)
       :total-count total})

    (contains? #{"outline" "file-symbols"} subcommand)
    (let [syms (vec (:symbols value))
          total (count syms)]
      {:value (if limit
                (assoc value :symbols (vec (take limit syms)))
                value)
       :total-count total})

    (= "trace" subcommand)
    {:value value :total-count (count (:results value))}

    (sequential? value)
    (let [items (cond-> (vec value)
                  (= "find-symbol" subcommand) collapse-platforms)
          total (count items)]
      {:value (if limit (vec (take limit items)) items)
       :total-count total})

    :else
    {:value value :total-count nil}))

(defn- compact-tag [kind platform]
  (str/join "/" (keep #(some-> % clojure.core/name) [kind platform])))

(defn- print-compact-symbol-lines! [items total-count {:keys [with-search-meta?]}]
  (if (empty? items)
    (println "No matches.")
    (do
      (doseq [[idx item] (map-indexed vector items)]
        (let [label (or (:qualified-name item) (:name item) (:id item))
              loc (str (:file item "?") (when (:line item) (str ":" (:line item))))
              tag (compact-tag (:kind item)
                               (if-let [ps (seq (:platforms item))]
                                 (str/join "+" (map clojure.core/name ps))
                                 (:platform item)))
              channels (when (and with-search-meta? (seq (:matched-by item)))
                         (str/join "+" (sort (map clojure.core/name (:matched-by item)))))
              role (when with-search-meta? (some-> (:source-role item) clojure.core/name))
              meta-parts (vec (keep identity [channels role]))]
          (println
           (format "%d. %s  %s  [%s]  %s%s"
                   (inc idx) label loc tag (:id item)
                   (if (seq meta-parts)
                     (str "  (" (str/join ", " meta-parts) ")")
                     "")))))
      (when (and total-count (< (count items) total-count))
        (println (format "# showing %d of %d results" (count items) total-count))))))

(defn- print-compact-query!
  [subcommand value {:keys [explain? total-count]}]
  (case subcommand
    "search"
    (let [results (:results value)
          retrieval (:retrieval value)]
      (when explain?
        (println
         (format "# search: %s status=%s latency=%dms shown=%d/%d source-pref=%s%s"
                 (name (or (:mode retrieval) :hybrid))
                 (name (or (:status retrieval) :unknown))
                 (long (or (:latency-ms retrieval) 0))
                 (count results)
                 (long (or total-count (count results)))
                 (name (or (:resolved-source-preference retrieval) :none))
                 (if-let [qp (:query-plan retrieval)]
                   (format " plan=%s/%s (%s)"
                           (name (or (:shape qp) :unknown))
                           (name (or (:seed-mode qp) :single))
                           (name (or (:reason qp) :unknown)))
                   ""))))
      (print-compact-symbol-lines! results (when-not explain? total-count)
                                   {:with-search-meta? true}))

    "find-symbol"
    (if (map? value)
      (do
        (println "No matches.")
        (when-let [suggestions (seq (:suggestions value))]
          (println "Suggestions:")
          (doseq [{:keys [id qualified-name platform edit-distance]} suggestions]
            (println (format "  %s  [%s]  %s  (distance %d)"
                             qualified-name
                             (or (some-> platform clojure.core/name) "unknown")
                             id
                             (long (or edit-distance 0)))))
          (when (and total-count (< (count suggestions) total-count))
            (println (format "# showing %d of %d suggestions"
                             (count suggestions) total-count)))))
      (print-compact-symbol-lines! value total-count {:with-search-meta? false}))

    ("outline" "file-symbols")
    (let [syms (vec (:symbols value))
          total (long (or total-count (count syms)))]
      (println (format "# outline: %s (%d symbols)" (:file value) total))
      (if (empty? syms)
        (println "No symbols.")
        (do
          (doseq [{:keys [id name qualified-name kind platform line end-line signature]} syms]
            (let [loc (if (and end-line line (> end-line line))
                        (str "L" line "-" end-line)
                        (str "L" (or line 1)))
                  tag (compact-tag kind platform)
                  label (if (contains? #{:symbol.kind/namespace :symbol.kind/module} kind)
                          (or qualified-name name id)
                          (or name qualified-name id))
                  sig (when (seq signature) (str "  " signature))]
              (println (format "%-10s [%s]  %s%s  %s"
                               loc tag label (or sig "") id))))
          (when (< (count syms) total)
            (println (format "# showing %d of %d symbols" (count syms) total))))))

    "stats"
    (do
      (println (format "files=%d symbols=%d edges=%d references=%d topics=%d effects=%d aggregates=%d"
                       (long (:files value 0))
                       (long (:symbols value 0))
                       (long (:edges value 0))
                       (long (:references value 0))
                       (long (:topics value 0))
                       (long (:effects value 0))
                       (long (:aggregates value 0))))
      (when-let [langs (seq (:languages value))]
        (println (str "languages: "
                      (str/join ", "
                                (map (fn [[k v]] (str (clojure.core/name k) "=" v))
                                     (sort-by (comp clojure.core/name key) langs)))))))

    "trace"
    (do
      (println (format "# trace: %s depth=%d limit=%d results=%d%s"
                       (:source value)
                       (long (:depth value 0))
                       (long (:limit value 0))
                       (count (:results value))
                       (if (:truncated? value) " (truncated)" "")))
      (if (empty? (:results value))
        (println "No results.")
        (doseq [{:keys [id name depth]} (:results value)]
          (println (format "  depth %d: %s  %s" (long depth) name id)))))

    (let [items (vec (or value []))]
      (if (empty? items)
        (println (if (= "files" subcommand) "No indexed files." "No results."))
        (do
          (doseq [item items]
            (case subcommand
              "files"
              (println (:file item))

              "callers"
              (println (format "%s  %s:%s  [%s]  %s  (%s)"
                               (:name item)
                               (:file item "?")
                               (or (:line item) 1)
                               (or (some-> (:platform item) clojure.core/name) "unknown")
                               (:id item)
                               (or (some-> (:evidence item) clojure.core/name) "exact")))

              "callees"
              (if (= :external (:classification item))
                (println (format "%s  line:%s  [%s/external]  (%s)"
                                 (:target item)
                                 (or (:line item) 1)
                                 (or (some-> (:kind item) clojure.core/name) "ref")
                                 (or (some-> (:evidence item) clojure.core/name) "external")))
                (println (format "%s  line:%s  [%s]  %s  (%s)"
                                 (:name item)
                                 (or (:line item) 1)
                                 (compact-tag (:kind item) (:platform item))
                                 (:id item)
                                 (or (some-> (:evidence item) clojure.core/name) "exact"))))

              "entry-points"
              (println (format "%s  %s:%s  [%s]  %s"
                               (or (:qualified-name item) (:name item) (:id item))
                               (:file item "?")
                               (or (:line item) 1)
                               (compact-tag (:kind item) (:platform item))
                               (:id item)))

              "effects"
              (println (format "[%s]  %s  %s:%s  %s  %s"
                               (or (some-> (:kind item) clojure.core/name) "effect")
                               (or (:symbol item) (:symbol-id item))
                               (:file item "?")
                               (or (:line item) 1)
                               (:symbol-id item)
                               (or (:detail item) "")))

              "unresolved"
              (println (format "[%s]  %s  %s  %s:%s  %s"
                               (compact-tag (:classification item) (:kind item))
                               (:target item)
                               (or (:from item) (:from-id item))
                               (:file item "?")
                               (or (:line item) 1)
                               (:from-id item)))

              (println (format "[%s]  %s  %s  %s:%s  %s  (%s)"
                               (or (some-> (:relationship item) clojure.core/name) "topic")
                               (:key item)
                               (or (:symbol item) (:symbol-id item))
                               (:file item "?")
                               (or (:line item) 1)
                               (:symbol-id item)
                               (:topic-id item)))))
          (when (and total-count (< (count items) total-count))
            (println (format "# showing %d of %d results" (count items) total-count))))))))

(defmethod execute "query" [context _ args]
  (let [subcommand (or (first args) "stats")
        {:keys [args format limit]} (extract-query-display-options
                                     subcommand (vec (next args)))
        settings (load-config context)
        mode (effective-mode context settings)
        [value global-meta]
        (if (= :global mode)
          (let [resp (global-response context {:op :query :subcommand subcommand
                                               :args args})]
            [(response-value resp) (:meta resp)])
          (let [remote (remote-value context {:op :query :subcommand subcommand
                                              :args args})
                v (if-not (= unavailable remote)
                    remote
                    (with-compatible-graph context settings
                      #(execute-query % nil settings subcommand args)))]
            [v nil]))
        {:keys [value total-count]} (limit-query-value subcommand value limit)]
    (if (= "search" subcommand)
      (let [explain? (boolean (some #{"--explain"} args))
            retrieval (:retrieval value)]
        (when (and (not explain?)
                   (contains? #{:timeout :unavailable :error}
                              (:status retrieval)))
          (binding [*out* *err*]
            (println
             (str "warning: semantic retrieval "
                  (name (:status retrieval))
                  "; returning Datalevin FTS results"
                  (when-let [detail (:error retrieval)]
                    (str " (" detail ")"))))))
        (if (= :compact format)
          (print-compact-query! subcommand value
                                {:explain? explain? :total-count total-count})
          (pprint! (if explain?
                     (cond-> value
                       global-meta (assoc :global global-meta))
                     (:results value)))))
      (let [out (if (and (= "stats" subcommand) (map? value) global-meta)
                  (assoc value :global global-meta)
                  value)]
        (if (= :compact format)
          (print-compact-query! subcommand out
                                {:explain? false :total-count total-count})
          (pprint! out))))
    0))

(defn- local-semantic-status [context settings]
  (let [progress ((resolve-fn 'llm-context.service.progress/read-state) context)]
    (try
      (assoc
       (with-graph
         context settings
         #((resolve-fn 'llm-context.semantic.state/semantic-summary)
           % :lateon-code (System/currentTimeMillis)))
       :graph-state :ready
       :analysis-progress progress)
      (catch Throwable error
        {:graph-state (if (= :running (:state progress)) :updating :unknown)
         :availability :unavailable
         :analysis-progress progress
         :error (.getMessage error)}))))

(defn- semantic-status [context settings]
  (let [mode (effective-mode context settings)
        remote (if (= :global mode)
                 (response-value (global-response context {:op :semantic-status}))
                 (remote-value context {:op :semantic-status}))]
    (let [status
          (if (= unavailable remote)
            (assoc (local-semantic-status context settings)
                   :service-state :not-running
                   :runtime {:status (if (get-in settings
                                                 [:semantic :lateon-code
                                                  :enabled])
                                       :not-running :disabled)
                             :worker-status
                             (if (get-in settings
                                         [:semantic :lateon-code :enabled])
                               :not-running :disabled)
                             :watcher-status
                             (if (get-in settings [:service :watch])
                               :not-running :disabled)
                             :query-router-status
                             (if (get-in settings [:context :query-router
                                                   :enabled])
                               :not-running :disabled)
                             :candidate-reranker-status
                             (if (get-in settings
                                         [:context :candidate-reranker
                                          :enabled])
                               :not-running :disabled)})
            remote)
          status (if (:health status)
                   status
                   (assoc status :health
                          ((resolve-fn 'llm-context.health/semantic-health)
                           status (System/currentTimeMillis))))
          diagnostics (get-in status [:analysis-progress :result :diagnostics])
          skipped-diagnostics
          (filter #(= :aggregate-analysis-skipped (:kind %)) diagnostics)
          skipped-paths (distinct (keep :file skipped-diagnostics))
          skipped-files (if (seq skipped-paths)
                          (count skipped-paths)
                          (count skipped-diagnostics))]
      (if (:aggregate-analysis status)
        (assoc-in status [:aggregate-analysis :skipped-files] skipped-files)
        status))))

(defn- semantic-synchronized? [status]
  (and (zero? (:pending status))
       (zero? (:leased status))
       (zero? (:failed status))
       (zero? (:dirty status))
       (= :complete (:completeness status))))

(defn- parse-semantic-sync-options [arguments]
  (parse-options
   arguments
   {:wait? false :timeout-ms nil}
   {"--wait" {:type :bool :key :wait?}
    "--timeout-ms" {:type :pos-int :key :timeout-ms
                    :missing "semantic sync --timeout-ms requires a positive integer"}}
   #(str "Unknown semantic sync option: " %)))

(defn- parse-semantic-status-options [arguments]
  (parse-options
   arguments
   {:watch? false :verbose? false :interval-ms 2000}
   {"--watch" {:type :bool :key :watch?}
    "--verbose" {:type :bool :key :verbose?}
    "--interval-ms" {:type :pos-int :key :interval-ms
                     :missing "semantic status --interval-ms requires a positive integer"}}
   #(str "Unknown semantic status option: " %)))

(defn- print-verbose-semantic-status! [status]
  (println (str "\n# semantic status observed at "
                (java.time.Instant/now)))
  (pprint! status)
  (flush))

(defn- pending-document-count [status]
  (cond
    (number? (:pending status)) (long (:pending status))
    (and (number? (:desired status)) (number? (:indexed status)))
    (max 0 (- (long (:desired status)) (long (:indexed status))))
    :else nil))

(defn- semantic-processing-speed
  "Return documents per second. Prefer the worker's bounded recent window,
  then its cumulative compatibility rate, then CLI polling deltas."
  [status previous-status elapsed-ms]
  (let [pending (pending-document-count status)
        health-state (get-in status [:health :state])
        recent-symbols-per-second
        (get-in status [:runtime :worker-progress
                        :recent-completed-symbols-per-second])
        documents-per-minute
        (get-in status [:runtime :worker-progress :documents-per-minute])]
    (cond
      (zero? (or pending 0)) 0.0
      (contains? #{:stalled :failed :recovering} health-state) 0.0
      (number? recent-symbols-per-second)
      (double recent-symbols-per-second)
      (number? documents-per-minute)
      (/ (double documents-per-minute) 60.0)
      (and previous-status (pos? (long (or elapsed-ms 0)))
           (number? (:indexed status))
           (number? (:indexed previous-status)))
      (/ (* 1000.0
            (max 0 (- (long (:indexed status))
                      (long (:indexed previous-status)))))
         (double elapsed-ms))
      :else 0.0)))

(defn- semantic-status-summary
  ([status] (semantic-status-summary status nil nil))
  ([status previous-status elapsed-ms]
   (if-let [pending (pending-document-count status)]
     (format (str "%d/%d documents indexed; %d pending, %d leased, "
                  "%d failed, %d dirty; processing speed: %.2f docs/s")
             (long (or (:indexed status) 0)) (long (or (:desired status) 0))
             pending (long (or (:leased status) 0))
             (long (or (:failed status) 0)) (long (or (:dirty status) 0))
             (semantic-processing-speed status previous-status elapsed-ms))
     (str "semantic status unavailable"
          (when-let [error (:error status)] (str ": " error))))))

(defn- aggregate-analysis-summary [status]
  (if-let [{:keys [aggregates memberships semantic-documents skipped-files]}
           (:aggregate-analysis status)]
    (format "Aggregate analysis: %d aggregates, %d memberships; semantic documents: %s; skipped files: %d"
            (long (or aggregates 0))
            (long (or memberships 0))
            (if (keyword? semantic-documents)
              (name semantic-documents)
              (str (or semantic-documents :unknown)))
            (long (or skipped-files 0)))
    "Aggregate analysis unavailable"))

(defn- print-semantic-summary!
  ([status] (print-semantic-summary! status nil nil))
  ([status previous-status elapsed-ms]
   (println (semantic-status-summary status previous-status elapsed-ms))
   (println (aggregate-analysis-summary status))
   (doseq [{:keys [id severity detail action]}
           (get-in status [:health :alerts])
           :when (not (some #(= id (:id %))
                            (get-in previous-status [:health :alerts])))]
     (println (str (str/capitalize (name severity)) ": " detail
                   (when (seq action) (str " Action: " action ".")))))
   (when-let [diagnostic (get-in status [:runtime :runtime-diagnostic])]
     (when (and (not= diagnostic
                      (get-in previous-status [:runtime :runtime-diagnostic]))
                (not-any? #(= (:kind diagnostic) (:kind %))
                          (get-in status [:health :alerts])))
       (println
        (str (if (get diagnostic :degrades-runtime? true)
               "Warning: semantic inference is degraded: "
               "Warning: ")
             (:detail diagnostic) " Action: " (:action diagnostic)
             ". Run 'llm-context doctor' for details."))))
   (when-let [inference (get-in status [:runtime :inference])]
     (when (and (seq (:fallback-reasons inference))
                (not= (:fallback-reasons inference)
                      (get-in previous-status [:runtime :inference
                                               :fallback-reasons])))
       (println
        (str "Warning: semantic inference is using "
             ((resolve-fn 'llm-context.accelerator/describe) inference)
             ". Run 'llm-context doctor' for details."))))
   (flush)))

(defmethod execute "semantic" [context _ args]
  (let [subcommand (or (first args) "status")
        options (set (next args))
        settings (load-config context)]
    (case subcommand
      "status"
      (let [{:keys [watch? verbose? interval-ms]}
            (parse-semantic-status-options (next args))]
        (if-not watch?
          (let [status (semantic-status context settings)]
            (if verbose?
              (pprint! status)
              (print-semantic-summary! status)))
          (loop [previous-status nil
                 previous-observed-at nil]
            (let [observed-at (System/nanoTime)
                  status
                  (try
                    (semantic-status context settings)
                    (catch Throwable error
                      {:graph-state :unknown
                       :availability :unavailable
                       :error (.getMessage error)}))
                  elapsed-ms
                  (when previous-observed-at
                    (long (/ (- observed-at previous-observed-at) 1000000)))]
              (if verbose?
                (print-verbose-semantic-status! status)
                (print-semantic-summary! status previous-status elapsed-ms))
              (Thread/sleep interval-ms)
              (recur status observed-at)))))

      "sync"
      (let [{:keys [wait? timeout-ms]}
            (parse-semantic-sync-options (next args))
            mode (effective-mode context settings)
            initial (if (= :global mode)
                      (global-value context {:op :semantic-sync})
                      (remote-value context {:op :semantic-sync}))]
          (when (= unavailable initial)
            (throw
             (ex-info "Semantic synchronization requires a running project service"
                      {:exit-code 2})))
          (if-not wait?
            (pprint! initial)
            (let [timeout-ms (or timeout-ms
                                 (+ (get-in settings
                                            [:semantic :lateon-code
                                             :startup-timeout-ms])
                                    (get-in settings
                                            [:semantic :lateon-code
                                             :visibility-timeout-ms])))
                  deadline (+ (System/currentTimeMillis) timeout-ms)]
              (loop [status initial]
                (let [runtime (:runtime status)
                      worker-status (:worker-status runtime)]
                  (cond
                    (= :failed worker-status)
                    (throw
                     (ex-info
                      (str "LateOn semantic worker failed"
                           (when-let [detail (:worker-detail runtime)]
                             (str ": " detail)))
                      {:exit-code 1 :status status}))

                    (pos? (:failed status))
                    (throw
                     (ex-info "Semantic synchronization has failed jobs"
                              {:exit-code 1 :status status}))

                    (contains? #{:disabled :unavailable :failed :not-running}
                               (:status runtime))
                    (throw
                     (ex-info
                      (str "LateOn semantic runtime is not ready: "
                           (name (:status runtime))
                           (when-let [reason (:reason runtime)]
                             (str " (" (name reason) ")"))
                           (when-let [detail (:detail runtime)]
                             (str " - " detail)))
                      {:exit-code 1 :status status}))

                    (not (contains? #{:starting :recovering :ready}
                                    (:status runtime)))
                    (throw
                     (ex-info
                      "LateOn semantic runtime reported an unknown state"
                      {:exit-code 1 :status status}))

                    (semantic-synchronized? status)
                    (pprint! status)

                    (>= (System/currentTimeMillis) deadline)
                    (throw
                     (ex-info "Timed out waiting for semantic synchronization"
                              {:exit-code 1 :status status}))

                    :else
                    (do
                      (Thread/sleep 250)
                      (recur (semantic-status context settings)))))))))

      "failures"
      (do
        (when (seq options)
          (throw (ex-info "semantic failures does not accept options"
                          {:exit-code 2})))
        (let [value (if (= :global (effective-mode context settings))
                      (global-value context {:op :semantic-failures})
                      (remote-value context {:op :semantic-failures}))]
          (when (= unavailable value)
            (throw (ex-info
                    "Semantic failure inspection requires a running project service"
                    {:exit-code 2})))
          (pprint! value)))

      "dirty"
      (do
        (when (seq options)
          (throw (ex-info "semantic dirty does not accept options"
                          {:exit-code 2})))
        (let [value (if (= :global (effective-mode context settings))
                      (global-value context {:op :semantic-dirty})
                      (remote-value context {:op :semantic-dirty}))]
          (when (= unavailable value)
            (throw (ex-info
                    "Semantic dirty inspection requires a running project service"
                    {:exit-code 2})))
          (pprint! value)))

      "retry"
      (do
        (when-let [unknown (first (remove #{"--failed" "--wait"} options))]
          (throw (ex-info (str "Unknown semantic retry option: " unknown)
                          {:exit-code 2})))
        (when-not (contains? options "--failed")
          (throw (ex-info "semantic retry currently requires --failed"
                          {:exit-code 2})))
        (let [value (if (= :global (effective-mode context settings))
                      (global-value context {:op :semantic-retry-failed})
                      (remote-value context {:op :semantic-retry-failed}))]
          (when (= unavailable value)
            (throw (ex-info
                    "Semantic retry requires a running project service"
                    {:exit-code 2})))
          (if (contains? options "--wait")
            (execute context "semantic" ["sync" "--wait"])
            (pprint! value))))

      (throw (ex-info (str "Unknown semantic command: " subcommand)
                      {:exit-code 2})))
    0))

(defmethod execute "stats" [context _ args]
  (execute context "query" (into ["stats"] args)))

(defmethod execute "entry-points" [context _ args]
  (execute context "query" (into ["entry-points"] args)))

(defmethod execute "side-effects" [context _ args]
  (execute context "query" (into ["effects"] args)))

(defn- parse-context-args [args defaults]
  (loop [remaining (seq args) result defaults]
    (if-let [arg (first remaining)]
      (case arg
        "--intent" (recur (next remaining) (assoc result :intent? true))
        "--source-preference"
        (if-let [value (second remaining)]
          (recur (nnext remaining)
                 (assoc result :source-preference
                        ((resolve-fn 'llm-context.source-role/normalize-preference)
                         value)))
          (throw (ex-info "--source-preference requires auto, production, test, or none"
                          {:exit-code 2})))
        "--semantic-timeout-ms"
        (if-let [value (second remaining)]
          (let [timeout (parse-long value)]
            (when-not (pos-int? timeout)
              (throw (ex-info "--semantic-timeout-ms requires a positive integer"
                              {:exit-code 2})))
            (recur (nnext remaining)
                   (assoc result :semantic-timeout-ms timeout)))
          (throw (ex-info "--semantic-timeout-ms requires a positive integer"
                          {:exit-code 2})))
        "--seed-mode"
        (if-let [value (second remaining)]
          (recur (nnext remaining)
                 (assoc result :seed-mode
                        ((resolve-fn 'llm-context.intent/normalize-seed-mode)
                         value)))
          (throw (ex-info "--seed-mode requires auto, single, or multi"
                          {:exit-code 2})))
        "--max-seeds"
        (if-let [value (second remaining)]
          (let [maximum (parse-long value)]
            (when-not (pos-int? maximum)
              (throw (ex-info "--max-seeds requires a positive integer"
                              {:exit-code 2})))
            (recur (nnext remaining) (assoc result :max-seeds maximum)))
          (throw (ex-info "--max-seeds requires a positive integer"
                          {:exit-code 2})))
        "--max-tokens" (if-let [value (second remaining)]
                         (recur (nnext remaining)
                                (assoc result :max-tokens (parse-long value)))
                         (throw (ex-info "--max-tokens requires an integer" {:exit-code 2})))
        "--depth" (if-let [value (second remaining)]
                    (recur (nnext remaining) (assoc result :depth (parse-long value)))
                    (throw (ex-info "--depth requires an integer" {:exit-code 2})))
        "--format" (if-let [value (second remaining)]
                     (recur (nnext remaining) (assoc result :format value))
                     (throw (ex-info "--format requires edn or markdown" {:exit-code 2})))
        "--direction"
        (if-let [value (second remaining)]
          (let [directions
                (case value
                  "outgoing" #{:outgoing}
                  "incoming" #{:incoming}
                  "both" #{:outgoing :incoming}
                  (throw (ex-info
                          "--direction requires outgoing, incoming, or both"
                          {:exit-code 2})))]
            (recur (nnext remaining) (assoc result :directions directions)))
          (throw (ex-info "--direction requires a value" {:exit-code 2})))
        "--edge-kind"
        (if-let [value (second remaining)]
          (recur (nnext remaining)
                 (update result :edge-kinds
                         (fnil conj #{}) (keyword "edge.kind" value)))
          (throw (ex-info "--edge-kind requires a value" {:exit-code 2})))
        (if (:focus result)
          (throw (ex-info (str "Unexpected context argument: " arg) {:exit-code 2}))
          (recur (next remaining) (assoc result :focus arg))))
      result)))

(defmethod execute "context" [cli-context _ args]
  (let [settings (load-config cli-context)
        options (parse-context-args
                 args {:max-tokens (get-in settings [:context :default-max-tokens])
                       :depth (get-in settings [:context :trace-depth])
                       :source-preference
                       (get-in settings [:context :intent-source-preference])
                       :seed-mode (get-in settings [:context :intent-seed-mode])
                       :max-seeds (get-in settings [:context :intent-max-seeds])
                       :intent-rerank?
                       (get-in settings [:context :intent-rerank])
                       :format "markdown"})]
    (when-not (:focus options)
      (throw (ex-info "context requires a symbol name, ID, or --intent query"
                      {:exit-code 2})))
    (when-not (and (pos-int? (:max-tokens options)) (nat-int? (:depth options)))
      (throw (ex-info "context budgets must be positive tokens and non-negative depth"
                      {:exit-code 2})))
    (let [format (keyword (:format options))
          _ (when-not (contains? #{:edn :markdown} format)
              (throw (ex-info (str "Unsupported context format: " (:format options))
                              {:exit-code 2})))
          remote (if (= :global (effective-mode cli-context settings))
                   (global-value cli-context
                                 {:op :context :options (assoc options :format format)})
                   (remote-value cli-context
                                 {:op :context :options (assoc options :format format)}))]
      (if-not (= unavailable remote)
        (if (= :edn format) (pprint! remote) (print remote))
        (with-compatible-graph cli-context settings
          (fn [graph]
            (let [packet
                  (if (:intent? options)
                    (let [attempt
                          ((resolve-fn
                            'llm-context.query/semantic-search-attempt)
                           nil settings (:focus options)
                           {:mode :hybrid
                            :semantic-timeout-ms
                            (:semantic-timeout-ms options)
                            :candidate-count
                            (get-in settings [:context
                                              :intent-candidate-count])})
                          search
                          ((resolve-fn
                            'llm-context.query/search-explain-with-attempt)
                           graph settings (:focus options) attempt
                           {:source-preference (:source-preference options)
                            :intent-rerank? (:intent-rerank? options)
                            :seed-mode (:seed-mode options)
                            :max-seeds (:max-seeds options)})
                          resolution
                          ((resolve-fn
                            'llm-context.context/resolve-intent-focus)
                           (:focus options) search)]
                      ((resolve-fn 'llm-context.context/build-from-seeds)
                       graph options resolution))
                    ((resolve-fn 'llm-context.context/build) graph options))]
              (case format
                :edn (pprint! packet)
                :markdown (print ((resolve-fn 'llm-context.context/markdown) packet))
                (throw (ex-info (str "Unsupported context format: " (:format options))
                                {:exit-code 2})))))))
    0)))

(defn- parse-export-args [args]
  (parse-options
   args
   {:format :edn :output nil}
   {"--format" {:type :keyword :key :format
                :missing "--format requires edn, json, jsonl, or markdown"}
    "--output" {:type :string :key :output
                :missing "--output requires a path or -"}}
   #(str "Unexpected export argument: " %)))

(defmethod execute "export" [cli-context _ args]
  (let [{:keys [format output]} (parse-export-args args)
        settings (load-config cli-context)
        remote (if (= :global (effective-mode cli-context settings))
                 (global-value cli-context {:op :export :format format})
                 (remote-value cli-context {:op :export :format format}))]
    (let [rendered (if-not (= unavailable remote)
                     remote
                     (with-compatible-graph cli-context settings
                       #((resolve-fn 'llm-context.export/render) % format)))]
        (if (or (nil? output) (= "-" output))
          (print rendered)
          (let [path (.normalize (.resolve ^java.nio.file.Path (:root cli-context) output))]
            (when-let [parent (.getParent path)]
              (java.nio.file.Files/createDirectories
               parent (make-array java.nio.file.attribute.FileAttribute 0)))
            (java.nio.file.Files/writeString path rendered
                                             (make-array java.nio.file.OpenOption 0))
            (println "Wrote" (str path)))))
    0))

(defmethod execute "summary" [cli-context _ args]
  (execute cli-context "export" (concat ["--format" "markdown"] args)))

(defmethod execute "integrate" [cli-context _ args]
  (let [target (some-> (first args) keyword)
        force? (boolean (some #{"--force"} (next args)))]
    (when-not target
      (throw (ex-info "integrate requires claude, codex, or generic"
                      {:exit-code 2})))
    (when-let [unknown (first (remove #{"--force"} (next args)))]
      (throw (ex-info (str "Unexpected integrate argument: " unknown)
                      {:exit-code 2})))
    (println "Installed"
             (str ((resolve-fn 'llm-context.integrations/install!)
                   cli-context target force?)))
    0))

(defn- compact-copy-destination [cli-context args]
  (let [{:keys [output]}
        (parse-options
         args
         {:output nil}
         {"--output" {:type :string :key :output
                      :missing "maintenance compact-copy --output requires a path"}}
         #(str "Unknown maintenance compact-copy option: " %))
        relative (or output
                     (str ".llm-context/maintenance/graph-copy-"
                          (System/currentTimeMillis)))]
    (.normalize
     (let [path (java.nio.file.Paths/get relative (make-array String 0))]
       (if (.isAbsolute path)
         path
         (.resolve ^java.nio.file.Path (:root cli-context) path))))))

(defn- parse-cleanup-options [args]
  (let [options
        (parse-options
         args
         {:apply? false}
         {"--older-than-days"
          {:type :pos-int :key :older-than-days
           :missing "maintenance cleanup --older-than-days requires a value"
           :invalid "--older-than-days requires a positive integer"}
          "--apply" {:type :bool :key :apply?}}
         #(str "Unknown maintenance cleanup option: " %))]
    (when-not (:older-than-days options)
      (throw (ex-info "maintenance cleanup requires --older-than-days DAYS"
                      {:exit-code 2})))
    options))

(defn- parse-supervisor-options [args]
  (let [options
        (parse-options
         args
         {}
         {"--format" {:type :keyword :key :format
                      :missing "service supervisor --format requires a value"}
          "--executable" {:type :string :key :executable
                          :missing "service supervisor --executable requires a path"}
          "--output" {:type :string :key :output
                      :missing "service supervisor --output requires a path"}}
         #(str "Unknown service supervisor option: " %))]
    (when-not (:format options)
      (throw (ex-info "service supervisor requires --format systemd|launchd|windows"
                      {:exit-code 2})))
    options))

(defn- parse-gc-options [args defaults]
  (parse-options
   args
   defaults
   {"--dry-run" {:type :bool :key :dry-run?}
    "--overlay-ttl-days"
    {:type :pos-int :key :overlay-ttl-days
     :missing "maintenance gc --overlay-ttl-days requires a value"
     :invalid "--overlay-ttl-days requires a positive integer"}
    "--keep-bases"
    {:type :pos-int :key :keep-bases
     :missing "maintenance gc --keep-bases requires a value"
     :invalid "--keep-bases requires a positive integer"}}
   #(str "Unknown maintenance gc option: " %)))

(defn- parse-install-systemd-options [args]
  (parse-options
   args
   {:enable? false}
   {"--enable" {:type :bool :key :enable?}
    "--executable" {:type :string :key :executable
                    :missing "service install-systemd --executable requires a path"}}
   #(str "Unknown service install-systemd option: " %)))

(defmethod execute "maintenance" [cli-context _ args]
  (case (or (first args) "status")
    "status"
    (do
      (when-let [unknown (second args)]
        (throw (ex-info (str "Unknown maintenance status option: " unknown)
                        {:exit-code 2})))
      (pprint!
       ((resolve-fn 'llm-context.storage/inventory)
        cli-context (load-config cli-context)))
      0)
    "compact-copy"
    (let [destination (compact-copy-destination cli-context (next args))
          settings (load-config cli-context)
          remote (remote-value
                  cli-context
                  {:op :maintenance-compact-copy
                   :destination (str destination)}
                  {:request-timeout 86400000})
          result
          (if-not (= unavailable remote)
            remote
            (with-compatible-graph
              cli-context settings
              #((resolve-fn 'llm-context.store/compact-copy!) % destination)))]
      (pprint! result)
      0)
    "cleanup"
    (let [{:keys [apply? older-than-days]} (parse-cleanup-options (next args))
          operation (if apply?
                      'llm-context.storage/apply-cleanup!
                      'llm-context.storage/cleanup-plan)]
      (pprint!
       ((resolve-fn operation) cli-context (load-config cli-context)
        older-than-days))
      0)
    "repos"
    (do
      (when-let [unknown (second args)]
        (throw (ex-info (str "Unknown maintenance repos option: " unknown)
                        {:exit-code 2})))
      (let [resp (global-request! nil {:op :maintenance-repos}
                                  {:ensure-running? false})
            result (if (some? resp)
                     (response-value resp)
                     ((resolve-fn 'llm-context.global.maintenance/list-repos)
                      ((resolve-fn 'llm-context.global.paths/data-dir))))]
        (pprint! result)
        0))
    "gc"
    (let [settings (load-config cli-context)
          opts (parse-gc-options
                (next args)
                {:dry-run? false
                 :overlay-ttl-days (get-in settings [:global :overlay-ttl-days] 7)
                 :keep-bases (get-in settings [:global :keep-bases] 2)})
          resp (global-request! nil {:op :maintenance-gc :options opts}
                                {:ensure-running? false})
          result (if (some? resp)
                   (response-value resp)
                   (let [data-dir ((resolve-fn 'llm-context.global.paths/data-dir))]
                     (if (:dry-run? opts)
                       ((resolve-fn 'llm-context.global.maintenance/gc-plan)
                        data-dir opts)
                       ((resolve-fn 'llm-context.global.maintenance/apply-gc!)
                        data-dir opts))))]
      (pprint! result)
      0)
    "import-local"
    (let [extra (next args)]
      (when (> (count extra) 1)
        (throw (ex-info "maintenance import-local accepts at most one workspace path"
                        {:exit-code 2})))
      (when-let [arg (first extra)]
        (when (str/starts-with? arg "-")
          (throw (ex-info (str "Unknown maintenance import-local option: " arg)
                          {:exit-code 2}))))
      (let [target-ctx (if-let [p (first extra)]
                         ((resolve-fn 'llm-context.project/context) p)
                         cli-context)
            settings (load-config target-ctx)
            resp (global-request!
                  target-ctx {:op :maintenance-import-local}
                  (global-request-opts cli-context
                                       {:ensure-running? false
                                        :request-timeout 86400000}))
            result (if (some? resp)
                     (response-value resp)
                     ((resolve-fn 'llm-context.global.maintenance/import-local!)
                      ((resolve-fn 'llm-context.global.paths/data-dir))
                      (:root-str target-ctx)
                      settings
                      (get-in cli-context [:options :repo-id])))]
        (pprint! result)
        0))
    (throw (ex-info (str "Unknown maintenance command: " (first args))
                    {:exit-code 2}))))

(defn- print-global-start! [descriptor]
  (println (format "global service running (pid %d); socket: %s"
                   (:pid descriptor)
                   (or (:socket descriptor)
                       (str (:host descriptor) ":" (:port descriptor))))))

(defmethod execute "service" [cli-context _ args]
  (let [subcommand (or (first args) "status")]
    (case subcommand
      "supervisor"
      (let [{:keys [output] :as options} (parse-supervisor-options (next args))
            rendered ((resolve-fn 'llm-context.supervisor/render)
                      cli-context options)]
        (if output
          (let [path (.normalize
                      (.resolve ^java.nio.file.Path (:root cli-context) output))]
            (when-let [parent (.getParent path)]
              (java.nio.file.Files/createDirectories
               parent (make-array java.nio.file.attribute.FileAttribute 0)))
            (java.nio.file.Files/writeString
             path rendered (make-array java.nio.file.OpenOption 0))
            (println "Wrote" (str path)))
          (print rendered))
        0)
      "install-systemd"
      (let [options (parse-install-systemd-options (next args))]
        (pprint!
         ((resolve-fn 'llm-context.global.systemd/install!) options))
        0)
      "uninstall-systemd"
      (do
        (when-let [unknown (second args)]
          (throw (ex-info (str "Unknown service uninstall-systemd option: " unknown)
                          {:exit-code 2})))
        (pprint!
         ((resolve-fn 'llm-context.global.systemd/uninstall!) {}))
        0)
      "foreground"
      (let [unknown (first (remove #{"--systemd-socket"} (next args)))
            _ (when unknown
                (throw (ex-info (str "Unknown service foreground option: " unknown)
                                {:exit-code 2})))
            systemd-socket? (boolean (some #{"--systemd-socket"} (next args)))]
        (if (or (get-in cli-context [:options :global?]) systemd-socket?)
          ((resolve-fn 'llm-context.global.server/start!)
           {:systemd-socket? systemd-socket?})
          ((resolve-fn 'llm-context.service.server/start!) cli-context)))
      "start"
      (let [mode (effective-mode cli-context (load-config cli-context))]
        (if (= :global mode)
          (do
            (print-global-start!
             ((resolve-fn 'llm-context.global.client/ensure-running!)
              (global-request-opts cli-context {:no-autostart? false})))
            0)
          (let [result ((resolve-fn 'llm-context.service.daemon/start!)
                        cli-context)]
            (println (format "service %s (pid %d); log: %s"
                             (name (:status result)) (:pid result)
                             (:log-path result)))
            0)))
      "restart"
      (let [mode (effective-mode cli-context (load-config cli-context))]
        (if (= :global mode)
          (do
            ((resolve-fn 'llm-context.global.client/stop!))
            (print-global-start!
             ((resolve-fn 'llm-context.global.client/ensure-running!)
              (global-request-opts cli-context {:no-autostart? false})))
            0)
          (do
            ((resolve-fn 'llm-context.service.daemon/stop!) cli-context)
            (let [result ((resolve-fn 'llm-context.service.daemon/start!)
                          cli-context)]
              (println (format "service %s (pid %d); log: %s"
                               (name (:status result)) (:pid result)
                               (:log-path result)))
              0))))
      "status"
      (let [mode (effective-mode cli-context (load-config cli-context))]
        (if (= :global mode)
          (let [unknown (first (remove #{"--all"} (next args)))
                _ (when unknown
                    (throw (ex-info (str "Unknown service status option: " unknown)
                                    {:exit-code 2})))
                all? (boolean (some #{"--all"} (next args)))
                response (if-let [req-fn *in-process-global-request*]
                           (req-fn nil {:op :service-status :all? all?}
                                   {:ensure-running? false})
                           (global-request!
                            nil {:op :service-status :all? all?}
                            {:ensure-running? false}))]
            (cond
              (nil? response) (do (println "not running") 0)
              (:ok response) (do (pprint! (:value response)) 0)
              :else (do
                      (binding [*out* *err*]
                        (println (str (name (or (:type response) :service/error))
                                      ": " (:error response))))
                      1)))
          (let [response (service-request cli-context
                                          {:op :semantic-status})]
            (cond
              (nil? response) (do (println "not running") 0)
              (:ok response) (do (pprint! (:value response)) 0)
              :else (do
                      (binding [*out* *err*]
                        (println (str (name (or (:type response) :service/error))
                                      ": " (:error response))))
                      1)))))
      "stop"
      (let [mode (effective-mode cli-context (load-config cli-context))
            response (if (= :global mode)
                       ((resolve-fn 'llm-context.global.client/stop!))
                       ((resolve-fn 'llm-context.service.daemon/stop!)
                        cli-context))]
        (cond
          (:ok response) (do (println "stopped") 0)
          (nil? response) (do (println "not running") 0)
          :else
          (throw
           (ex-info (or (:error response)
                        "Unable to stop the project service")
                    {:exit-code (or (:exit-code response) 1)
                     :type (:type response)}))))
      (throw (ex-info (str "Unknown service command: " (first args))
                      {:exit-code 2})))))

(defmethod execute :default [_ command _]
  (throw (ex-info (str "Unknown command: " command)
                  {:exit-code 2 :command command})))

(defn- print-error! [error]
  (let [{:keys [entity explain]} (ex-data error)]
    (println (.getMessage error))
    (when entity
      (println "Offending entity:" (pr-str entity)))
    (when-let [problem (first (:clojure.spec.alpha/problems explain))]
      (println "Validation failure:"
               (pr-str {:path (:path problem)
                        :value (:val problem)
                        :predicate (str (:pred problem))})))))

(defn- print-durable-health-banner! [context command]
  (when (and (nil? *in-process-global-request*)
             (:state-dir context)
             (not (get-in context [:options :quiet?]))
             (not (contains? #{"analyze" "doctor" "semantic" "service"}
                             command))
             (= :local (effective-mode context (try (load-config context)
                                                    (catch Throwable _ (default-config))))))
    (when-let [snapshot ((resolve-fn 'llm-context.health/read-snapshot) context)]
      (when-let [alerts (seq (:alerts snapshot))]
        (let [{:keys [detail action]} (first alerts)]
          (binding [*out* *err*]
            (println
             (str "warning: unresolved project health: " detail
                  (when (seq action) (str "; " action))))))))))

(defn run [args]
  (try
    (let [{:keys [project command args] :as options} (parse-args args)
          needs-project? (not (#{"help" "version" "models"} command))
          context (when needs-project?
                    ((resolve-fn 'llm-context.project/context)
                     (resolve-project-path project)))
          context (assoc context :options options)]
      (print-durable-health-banner! context command)
      (execute context command args))
    (catch clojure.lang.ExceptionInfo error
      (binding [*out* *err*]
        (print-error! error))
      (or (:exit-code (ex-data error)) 1))))

(defn run-captured-in-process
  "Run a CLI invocation in-process with isolated stdout/stderr, default cwd,
  and direct daemon request dispatch, returning {:exit-code :stdout :stderr}."
  [args {:keys [cwd global-request-fn]}]
  (let [out-w (StringWriter.)
        err-w (StringWriter.)
        exit-code (binding [*out* out-w
                            *err* err-w
                            *default-cwd* (or cwd ".")
                            *in-process-global-request* global-request-fn]
                    (try
                      (run (vec args))
                      (catch Throwable t
                        (binding [*out* *err*]
                          (println (or (.getMessage t) (str t))))
                        1)))]
    (.flush out-w)
    (.flush err-w)
    {:exit-code (long (or exit-code 0))
     :stdout (str out-w)
     :stderr (str err-w)}))
