(ns llm-context.cli
  (:require [clojure.string :as str]
            [llm-context.version :as version])
  (:import [java.io StringWriter]
           [java.nio.file Files OpenOption Paths]
           [java.nio.file.attribute FileAttribute]))

(def ^:dynamic *default-cwd* ".")
(def ^:dynamic *in-process-global-request* nil)

(defn- resolve-project-path [path]
  (let [p (Paths/get (or path ".") (make-array String 0))]
    (if (.isAbsolute p)
      (str (.normalize p))
      (str (.normalize (.resolve (.toAbsolutePath (Paths/get (or *default-cwd* ".")
                                                           (make-array String 0)))
                                 p))))))

(defn- resolve-fn [symbol] (requiring-resolve symbol))
(defn- pprint! [value] ((resolve-fn 'clojure.pprint/pprint) value))
(defn- load-config [context] ((resolve-fn 'llm-context.config/load-config) context))
(defn- global-request! [cli-context request options]
  ((resolve-fn 'llm-context.global.client/request!) cli-context request options))
(defn- collapse-platforms [items] ((resolve-fn 'llm-context.lexical/collapse-platforms) items))

(defn- with-graph [context settings f]
  (let [graph ((resolve-fn 'llm-context.store/open) context settings)]
    (try (f graph) (finally (.close ^java.io.Closeable graph)))))

(defn- with-compatible-graph [context settings f]
  (with-graph context settings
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

(defn- no-service? [cli-context]
  (boolean (get-in cli-context [:options :no-service?])))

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

(defn- require-global-value [cli-context request unavailable-msg]
  (let [v (global-value cli-context request)]
    (when (= unavailable v)
      (throw (ex-info unavailable-msg {:exit-code 2})))
    v))

(defn- assert-known-flags! [args allowed err-prefix]
  (when-let [unknown (first (remove allowed args))]
    (throw (ex-info (str err-prefix unknown) {:exit-code 2}))))

(defn- parse-options [args defaults spec on-unknown]
  (loop [remaining (seq args) acc defaults]
    (if-let [arg (first remaining)]
      (if-let [{:keys [type key missing invalid parse]} (get spec arg)]
        (if (= :bool type)
          (recur (next remaining) (assoc acc key true))
          (let [raw (second remaining)]
            (when (and missing (nil? raw))
              (throw (ex-info missing {:exit-code 2})))
            (if (= :fn type)
              (recur (nnext remaining) (parse acc raw))
              (let [v (case type
                        :string raw
                        :keyword (some-> raw keyword)
                        :long (parse-long raw)
                        :pos-int (let [n (some-> raw parse-long)]
                                   (when-not (pos-int? n)
                                     (throw (ex-info (or invalid missing) {:exit-code 2})))
                                   n))]
                (recur (nnext remaining) (assoc acc key v))))))
        (recur (next remaining) (on-unknown acc arg)))
      acc)))

(defn- unknown-opt! [prefix]
  (fn [_ arg] (throw (ex-info (str prefix arg) {:exit-code 2}))))

(def ^:private help-data
  (delay
    (let [{:keys [usage-body topic-subcommands topic-help-template
                  outline-help query-subcommand-help command-help-specs]}
          ((resolve-fn 'clojure.edn/read-string)
           (slurp ((resolve-fn 'clojure.java.io/resource) "llm_context/cli-help.edn")))
          query-subs (into (assoc query-subcommand-help
                                  "outline" outline-help
                                  "file-symbols" outline-help)
                           (map (fn [sub] [sub (format topic-help-template sub)]))
                           topic-subcommands)]
      {:usage-body usage-body
       :command-help-specs (assoc-in command-help-specs ["query" :subcommands] query-subs)})))

(defn usage []
  (str "llm-context " version/value "\n\n" (:usage-body @help-data)))

(defn command-usage
  "Return top-level or per-command/subcommand help text."
  [args]
  (if-let [cmd (first (remove #(str/starts-with? % "-") args))]
    (let [spec (or (get-in @help-data [:command-help-specs cmd])
                   (throw (ex-info (str "Unknown command: " cmd)
                                   {:exit-code 2 :command cmd})))
          cand (second args)
          subcmd (when (and cand (not (str/starts-with? cand "-"))) cand)]
      (if (and subcmd (:subcommands spec))
        (or (get (:subcommands spec) subcmd)
            (throw (ex-info (str "Unknown " cmd " subcommand: " subcmd)
                            {:exit-code 2 :command cmd :subcommand subcmd})))
        (:text spec)))
    (usage)))

(defn parse-args
  "Parse global options without interpreting command-specific arguments."
  [args]
  (let [parsed (parse-options
                args
                {:project "." :quiet? false :command nil :args []}
                {"-C" {:type :string :key :project :missing "-C requires a path"}
                 "--project" {:type :string :key :project :missing "--project requires a path"}
                 "--no-service" {:type :bool :key :no-service?}
                 "--global" {:type :bool :key :global?}
                 "--no-autostart" {:type :bool :key :no-autostart?}
                 "--repo-id" {:type :string :key :repo-id :missing "--repo-id requires an identifier"}
                 "-q" {:type :bool :key :quiet?}
                 "--quiet" {:type :bool :key :quiet?}
                 "-h" {:type :bool :key :help?}
                 "--help" {:type :bool :key :help?}}
                (fn [acc arg]
                  (if (nil? (:command acc))
                    (assoc acc :command arg)
                    (update acc :args conj arg))))]
    (if (:help? parsed)
      (let [cmd (:command parsed)
            help-args (cond->> (:args parsed)
                        (and cmd (not= "help" cmd)) (into [cmd]))]
        (-> parsed (dissoc :help?) (assoc :command "help" :args help-args)))
      (update parsed :command #(or % "help")))))

(defmulti execute (fn [_context command _args] command))

(defmethod execute "help" [_ _ args] (print (command-usage args)) 0)
(defmethod execute "version" [_ _ _] (println version/value) 0)

(defn- confirm-project-root? [context]
  (printf "Initialize llm-context in %s? [y/N] " (:root-str context))
  (flush)
  (case (some-> (read-line) str/trim str/lower-case)
    ("y" "yes") true
    ("" "n" "no") false
    nil (throw (ex-info "Confirmation input is unavailable; rerun init with --yes" {:exit-code 2}))
    (throw (ex-info "Please answer yes or no" {:exit-code 2}))))

(defmethod execute "init" [context _ args]
  (assert-known-flags! args #{"--yes"} "Unknown init option: ")
  (if (or (some #{"--yes"} args) (confirm-project-root? context))
    (println "Created" (str ((resolve-fn 'llm-context.config/init!) context)))
    (println "Initialization cancelled; no files were written."))
  0)

(defn- diagnostic-message
  [{:keys [level kind file path language message size row column count]}]
  (let [n (long (or count 1))]
    (str (name (or level :info)) " " (name kind) ": "
         (case kind
           :missing-include (str "configured path does not exist: " path)
           :grammar-unavailable (str file " (" (some-> language name) ")")
           :file-too-large (str file " (" size " bytes)")
           :binary-file file
           :clj-kondo (str file (when (and row column) (str ":" row ":" column)) ": " message)
           :semantic-provider-failed (or message "semantic provider failed")
           (or file path message (pr-str kind)))
         (when (> n 1) (format " (%d occurrences)" n)))))

(defn- diagnostic-count [diagnostics]
  (reduce + 0 (map #(long (or (:count %) 1)) diagnostics)))

(defmethod execute "doctor" [context _ args]
  (when-let [unknown (first args)]
    (throw (ex-info (str "Unknown doctor option: " unknown) {:exit-code 2})))
  (let [checks ((resolve-fn 'llm-context.runtime.doctor/check)
                context (load-config context) {})]
    ((resolve-fn 'llm-context.runtime.doctor/print-report) checks)
    (if ((resolve-fn 'llm-context.runtime.doctor/healthy?) checks) 0 1)))

(defn- analysis-progress-message
  [{:keys [stage files diagnostics completed total file entities
           exact-edges references external dynamic ambiguous unresolved
           upserts deletes deferred batch-size phase written skipped
           elapsed-seconds archive-path]
    :as event}]
  (case stage
    :discover-start "Discovering source files..."
    :legacy-graph-archived (str "Archived the interrupted legacy graph at " archive-path
                                "; rebuilding from a fresh database...")
    :discover-complete (format "Discovered %d supported files (%d diagnostics)" files diagnostics)
    :parse-progress (format "Parsing %d/%d: %s" completed total file)
    :parse-complete (format "Parsed %d/%d files" completed total)
    :analyzer-phase-start (format "Analyzer phase started: %s" (name phase))
    :analyzer-phase-complete (format "Analyzer phase completed: %s (%.1f ms)"
                                     (name phase) (double (:elapsed-ms event)))
    :semantic-start "Running configured semantic providers..."
    :semantic-complete "Semantic provider stage complete"
    :analyzer-finalize-start "Finalizing analyzer graph facts..."
    :analyzer-finalize-complete
    (format "Graph quality: %d exact edges, %d references (%d external, %d dynamic, %d ambiguous, %d unresolved)"
            exact-edges references external dynamic ambiguous unresolved)
    :semantic-reconcile-start "Reconciling semantic indexing jobs..."
    :semantic-reconcile-complete
    (format "Semantic reconciliation queued %d upserts and %d deletions (%d deferred)"
            upserts deletes deferred)
    :persist-start (format "Persisting %d entities in batches of %d..." entities batch-size)
    :persist-progress
    (case phase
      :upsert (format "Examined %d/%d entities (%d written, %d unchanged)"
                      completed total (or written 0) (or skipped 0))
      :cleanup (format "Removed %d/%d stale entities" completed total)
      (format "Processed %d/%d entities" completed total))
    :complete (format "Full analysis completed in %d seconds" elapsed-seconds)
    (str "Analysis stage: " (name stage))))

(def ^:private progress-ts-formatter
  (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss"))

(defn- print-analysis-progress! [event]
  (println (format "[%s] %s"
                   (.format (java.time.ZonedDateTime/now) progress-ts-formatter)
                   (analysis-progress-message event)))
  (flush))

(defn- print-analysis-result! [context result]
  (when-not (get-in context [:options :quiet?])
    (let [diags (diagnostic-count (:diagnostics result))]
      (println
       (case (:mode result)
         :overlay (format "Refreshed workspace overlay: %d files (%d changed, %d deleted)"
                          (:files result) (:changed result) (:deleted result))
         :base-ready (format "Global base snapshot ready (%d files)" (:files result))
         :check (format "Validated %d files and %d canonical entities: %d symbols, %d exact edges, %d references (%d diagnostics)"
                        (:files result) (:entities result) (:symbols result)
                        (:exact-edges result) (:references result) diags)
         :incremental (format "Analyzed %d files: %d changed, %d deleted (%d diagnostics)"
                              (:files result) (:changed result) (:deleted result) diags)
         (format "Analyzed %d files into %d entities (%d diagnostics)"
                 (:files result) (:entities result) diags))))
    (when-let [{:keys [enabled? queued-upserts queued-deletes deferred]} (:semantic result)]
      (when enabled?
        (println (format "Semantic indexing queued: %d upserts, %d deletions (%d deferred)"
                         (or queued-upserts 0) (or queued-deletes 0) (or deferred 0)))))
    (doseq [diagnostic (:diagnostics result)]
      (println "  " (diagnostic-message diagnostic)))))

(defmethod execute "analyze" [context _ args]
  (assert-known-flags! args #{"--full" "--check" "--no-service" "--promote-base" "--overlay-only"}
                       "Unknown analyze option: ")
  (let [flags (set args)
        force-full? (contains? flags "--full")
        check? (contains? flags "--check")
        one-shot? (or (no-service? context) (contains? flags "--no-service"))
        promote-base? (contains? flags "--promote-base")
        overlay-only? (contains? flags "--overlay-only")]
    (when (and check? (or force-full? promote-base? overlay-only?))
      (throw (ex-info "analyze --check cannot be combined with write flags" {:exit-code 2})))
    (when (and promote-base? overlay-only?)
      (throw (ex-info "analyze --promote-base and --overlay-only cannot be combined" {:exit-code 2})))
    (let [settings (load-config context)
          result
          (cond
            check? ((resolve-fn 'llm-context.analysis.check/check!) context settings)
            one-shot?
            (let [progress (when-not (get-in context [:options :quiet?]) print-analysis-progress!)
                  full? (or force-full?
                            (contains? #{:empty :incompatible :unavailable}
                                       (with-graph context settings
                                         #((resolve-fn 'llm-context.store/graph-state) %))))]
              (if full?
                ((resolve-fn 'llm-context.analysis.full/analyze!) context settings progress)
                ((resolve-fn 'llm-context.analysis.incremental/analyze!) context settings)))
            :else
            (global-value context
                          {:op :analyze :full? force-full?
                           :promote-base? promote-base? :overlay-only? overlay-only?}
                          {:request-timeout 86400000}))]
      (print-analysis-result! context result)
      0)))

(defn- require-argument [subcommand args]
  (or (first args)
      (throw (ex-info (str "query " subcommand " requires an argument") {:exit-code 2}))))

(defn- execute-query [graph semantic-client settings subcommand args]
  (case subcommand
    "stats" ((resolve-fn 'llm-context.query/stats) graph)
    "find-symbol" ((resolve-fn 'llm-context.query/find-symbol) graph (require-argument subcommand args))
    ("outline" "file-symbols") ((resolve-fn 'llm-context.query/outline-command) graph args)
    "files" ((resolve-fn 'llm-context.query/files-command) graph args)
    "search"
    (let [{:keys [term mode source-preference intent-rerank? semantic-timeout-ms explain?]}
          ((resolve-fn 'llm-context.query/parse-search-args) args)]
      ((resolve-fn 'llm-context.query/search-explain)
       graph semantic-client settings term
       {:mode mode :source-preference source-preference
        :intent-rerank? intent-rerank? :semantic-timeout-ms semantic-timeout-ms
        :include-features? (boolean explain?)}))
    "callers" ((resolve-fn 'llm-context.query/callers) graph (require-argument subcommand args))
    "callees" ((resolve-fn 'llm-context.query/callees-command) graph args)
    "trace" ((resolve-fn 'llm-context.query/trace-command) graph settings args)
    "entry-points" ((resolve-fn 'llm-context.query/entry-points) graph)
    "effects" ((resolve-fn 'llm-context.query/effects) graph)
    "unresolved" ((resolve-fn 'llm-context.query/unresolved-command) graph args)
    ("topics" "registrations" "dispatchers" "subscribers" "state-readers" "state-writers")
    ((resolve-fn 'llm-context.query/topics-command) graph subcommand args)
    (throw (ex-info (str "Unknown query: " subcommand) {:exit-code 2}))))

(defn- extract-query-display-options [subcommand args]
  (loop [remaining (seq args) forwarded [] format :edn limit nil]
    (if-let [arg (first remaining)]
      (cond
        (= "--format" arg)
        (let [v (second remaining)]
          (when-not (contains? #{"edn" "compact"} v)
            (throw (ex-info "query --format requires edn or compact" {:exit-code 2 :format v})))
          (recur (nnext remaining) forwarded (keyword v) limit))

        (and (= "--limit" arg) (not= "trace" subcommand))
        (let [v (second remaining) n (some-> v parse-long)]
          (when-not (pos-int? n)
            (throw (ex-info "query --limit requires a positive integer" {:exit-code 2 :limit v})))
          (recur (nnext remaining) forwarded format n))

        :else (recur (next remaining) (conj forwarded arg) format limit))
      (do
        (when (and limit (= "stats" subcommand))
          (throw (ex-info "query stats does not accept --limit" {:exit-code 2})))
        {:args forwarded :format format :limit limit}))))

(defn- limit-query-value [subcommand value limit]
  (let [cap (fn [xs] (if limit (vec (take limit xs)) (vec xs)))
        slice-key (fn [m k]
                    (let [xs (vec (get m k))]
                      {:value (if limit (assoc m k (vec (take limit xs))) m)
                       :total-count (count xs)}))]
    (cond
      (= "search" subcommand) (slice-key (assoc value :results (collapse-platforms (vec (:results value)))) :results)
      (and (= "find-symbol" subcommand) (map? value)) (slice-key value :suggestions)
      (contains? #{"outline" "file-symbols"} subcommand) (slice-key value :symbols)
      (= "trace" subcommand) {:value value :total-count (count (:results value))}
      (sequential? value)
      (let [xs (cond-> (vec value) (= "find-symbol" subcommand) collapse-platforms)]
        {:value (cap xs) :total-count (count xs)})
      :else {:value value :total-count nil})))

(defn- kw-name [k & [fallback]] (or (some-> k clojure.core/name) fallback))
(defn- compact-tag [kind platform] (str/join "/" (keep #(some-> % clojure.core/name) [kind platform])))
(defn- compact-loc [item] (str (:file item "?") ":" (or (:line item) 1)))
(defn- print-showing! [shown total label]
  (when (and total (< shown total))
    (println (format "# showing %d of %d %s" shown total label))))

(defn- print-compact-rows! [items total empty-msg label row-fn]
  (if (empty? items)
    (println empty-msg)
    (do (doseq [[idx item] (map-indexed vector items)]
          (println (row-fn idx item)))
        (print-showing! (count items) total label))))

(defn- print-compact-symbol-lines! [items total-count {:keys [with-search-meta?]}]
  (print-compact-rows!
   items total-count "No matches." "results"
   (fn [idx item]
     (let [label (or (:qualified-name item) (:name item) (:id item))
           loc (str (:file item "?") (when (:line item) (str ":" (:line item))))
           tag (compact-tag (:kind item)
                            (if-let [ps (seq (:platforms item))]
                              (str/join "+" (map clojure.core/name ps))
                              (:platform item)))
           channels (when (and with-search-meta? (seq (:matched-by item)))
                      (str/join "+" (sort (map clojure.core/name (:matched-by item)))))
           role (when with-search-meta? (kw-name (:source-role item)))
           meta-parts (vec (keep identity [channels role]))]
       (format "%d. %s  %s  [%s]  %s%s"
               (inc idx) label loc tag (:id item)
               (if (seq meta-parts) (str "  (" (str/join ", " meta-parts) ")") ""))))))

(defn- print-compact-query! [subcommand value {:keys [explain? total-count]}]
  (case subcommand
    "search"
    (let [results (:results value) retrieval (:retrieval value)]
      (when explain?
        (println
         (format "# search: %s status=%s latency=%dms shown=%d/%d source-pref=%s%s"
                 (kw-name (:mode retrieval) "hybrid")
                 (kw-name (:status retrieval) "unknown")
                 (long (or (:latency-ms retrieval) 0))
                 (count results)
                 (long (or total-count (count results)))
                 (kw-name (:resolved-source-preference retrieval) "none")
                 (if-let [qp (:query-plan retrieval)]
                   (format " plan=%s/%s (%s)"
                           (kw-name (:shape qp) "unknown")
                           (kw-name (:seed-mode qp) "single")
                           (kw-name (:reason qp) "unknown"))
                   ""))))
      (print-compact-symbol-lines! results (when-not explain? total-count) {:with-search-meta? true}))

    "find-symbol"
    (if (map? value)
      (do
        (println "No matches.")
        (when-let [suggestions (seq (:suggestions value))]
          (println "Suggestions:")
          (doseq [{:keys [id qualified-name platform edit-distance]} suggestions]
            (println (format "  %s  [%s]  %s  (distance %d)"
                             qualified-name (kw-name platform "unknown")
                             id (long (or edit-distance 0)))))
          (print-showing! (count suggestions) total-count "suggestions")))
      (print-compact-symbol-lines! value total-count {:with-search-meta? false}))

    ("outline" "file-symbols")
    (let [syms (vec (:symbols value)) total (long (or total-count (count syms)))]
      (println (format "# outline: %s (%d symbols)" (:file value) total))
      (print-compact-rows!
       syms total "No symbols." "symbols"
       (fn [_ {:keys [id name qualified-name kind platform line end-line signature]}]
         (let [loc (if (and end-line line (> end-line line)) (str "L" line "-" end-line) (str "L" (or line 1)))
               label (if (#{:symbol.kind/namespace :symbol.kind/module} kind)
                       (or qualified-name name id)
                       (or name qualified-name id))]
           (format "%-10s [%s]  %s%s  %s"
                   loc (compact-tag kind platform) label
                   (if (seq signature) (str "  " signature) "") id)))))

    "stats"
    (do
      (println (format "files=%d symbols=%d edges=%d references=%d topics=%d effects=%d aggregates=%d"
                       (long (:files value 0)) (long (:symbols value 0))
                       (long (:edges value 0)) (long (:references value 0))
                       (long (:topics value 0)) (long (:effects value 0))
                       (long (:aggregates value 0))))
      (when-let [langs (seq (:languages value))]
        (println (str "languages: "
                      (str/join ", " (map (fn [[k v]] (str (clojure.core/name k) "=" v))
                                          (sort-by (comp clojure.core/name key) langs)))))))

    "trace"
    (do
      (println (format "# trace: %s depth=%d limit=%d results=%d%s"
                       (:source value) (long (:depth value 0))
                       (long (:limit value 0)) (count (:results value))
                       (if (:truncated? value) " (truncated)" "")))
      (if (empty? (:results value))
        (println "No results.")
        (doseq [{:keys [id name depth]} (:results value)]
          (println (format "  depth %d: %s  %s" (long depth) name id)))))

    (print-compact-rows!
     (vec (or value [])) total-count
     (if (= "files" subcommand) "No indexed files." "No results.") "results"
     (fn [_ item]
       (case subcommand
         "files" (:file item)
         "callers" (format "%s  %s  [%s]  %s  (%s)"
                           (:name item) (compact-loc item)
                           (kw-name (:platform item) "unknown") (:id item)
                           (kw-name (:evidence item) "exact"))
         "callees" (if (= :external (:classification item))
                     (format "%s  line:%s  [%s/external]  (%s)"
                             (:target item) (or (:line item) 1)
                             (kw-name (:kind item) "ref")
                             (kw-name (:evidence item) "external"))
                     (format "%s  line:%s  [%s]  %s  (%s)"
                             (:name item) (or (:line item) 1)
                             (compact-tag (:kind item) (:platform item))
                             (:id item) (kw-name (:evidence item) "exact")))
         "entry-points" (format "%s  %s  [%s]  %s"
                                (or (:qualified-name item) (:name item) (:id item))
                                (compact-loc item)
                                (compact-tag (:kind item) (:platform item))
                                (:id item))
         "effects" (format "[%s]  %s  %s  %s  %s"
                           (kw-name (:kind item) "effect")
                           (or (:symbol item) (:symbol-id item))
                           (compact-loc item) (:symbol-id item) (or (:detail item) ""))
         "unresolved" (format "[%s]  %s  %s  %s  %s"
                              (compact-tag (:classification item) (:kind item))
                              (:target item) (or (:from item) (:from-id item))
                              (compact-loc item) (:from-id item))
         (format "[%s]  %s  %s  %s  %s  (%s)"
                 (kw-name (:relationship item) "topic") (:key item)
                 (or (:symbol item) (:symbol-id item))
                 (compact-loc item) (:symbol-id item) (:topic-id item)))))))

(defmethod execute "query" [context _ args]
  (let [subcommand (or (first args) "stats")
        {:keys [args format limit]} (extract-query-display-options subcommand (vec (next args)))
        settings (load-config context)
        [value global-meta]
        (if (no-service? context)
          [(with-compatible-graph context settings #(execute-query % nil settings subcommand args)) nil]
          (let [resp (global-response context {:op :query :subcommand subcommand :args args})]
            [(response-value resp) (:meta resp)]))
        {:keys [value total-count]} (limit-query-value subcommand value limit)
        explain? (and (= "search" subcommand) (boolean (some #{"--explain"} args)))]
    (when (= "search" subcommand)
      (let [{:keys [status error]} (:retrieval value)]
        (when (and (not explain?) (#{:timeout :unavailable :error} status))
          (binding [*out* *err*]
            (println (str "warning: semantic retrieval " (name status)
                          "; returning Datalevin FTS results"
                          (when error (str " (" error ")"))))))))
    (let [out (cond-> value
                (and (#{"stats" "search"} subcommand) (map? value) global-meta)
                (assoc :global global-meta))]
      (if (= :compact format)
        (print-compact-query! subcommand value {:explain? explain? :total-count total-count})
        (pprint! (if (and (= "search" subcommand) (not explain?))
                   (:results value)
                   out))))
    0))

(defn- semantic-status [context settings]
  (let [remote (response-value (global-response context {:op :semantic-status}))
        enabled? (get-in settings [:semantic :lateon-code :enabled])
        base-state (if enabled? :not-running :disabled)
        status (if (= unavailable remote)
                 {:graph-state :unknown :service-state :not-running
                  :runtime {:status base-state :worker-status base-state}}
                 remote)
        skipped (filter #(= :aggregate-analysis-skipped (:kind %))
                        (get-in status [:analysis-progress :result :diagnostics]))
        skipped-paths (distinct (keep :file skipped))]
    (cond-> status
      (:aggregate-analysis status)
      (assoc-in [:aggregate-analysis :skipped-files]
                (if (seq skipped-paths) (count skipped-paths) (count skipped))))))

(defn- parse-semantic-sync-options [arguments]
  (parse-options
   arguments {:wait? false :timeout-ms nil}
   {"--wait" {:type :bool :key :wait?}
    "--timeout-ms" {:type :pos-int :key :timeout-ms
                    :missing "semantic sync --timeout-ms requires a positive integer"}}
   (unknown-opt! "Unknown semantic sync option: ")))

(defn- parse-semantic-status-options [arguments]
  (parse-options
   arguments {:watch? false :verbose? false :interval-ms 2000}
   {"--watch" {:type :bool :key :watch?}
    "--verbose" {:type :bool :key :verbose?}
    "--interval-ms" {:type :pos-int :key :interval-ms
                     :missing "semantic status --interval-ms requires a positive integer"}}
   (unknown-opt! "Unknown semantic status option: ")))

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
        recent (get-in status [:runtime :worker-progress :recent-completed-symbols-per-second])
        per-min (get-in status [:runtime :worker-progress :documents-per-minute])]
    (cond
      (zero? (or pending 0)) 0.0
      (number? recent) (double recent)
      (number? per-min) (/ (double per-min) 60.0)
      (and previous-status (pos? (long (or elapsed-ms 0)))
           (number? (:indexed status)) (number? (:indexed previous-status)))
      (/ (* 1000.0 (max 0 (- (long (:indexed status)) (long (:indexed previous-status)))))
         (double elapsed-ms))
      :else 0.0)))

(defn- semantic-status-summary
  ([status] (semantic-status-summary status nil nil))
  ([status previous-status elapsed-ms]
   (if-let [pending (pending-document-count status)]
     (format "%d/%d documents indexed; %d pending, %d leased, %d failed, %d dirty; processing speed: %.2f docs/s"
             (long (or (:indexed status) 0)) (long (or (:desired status) 0))
             pending (long (or (:leased status) 0))
             (long (or (:failed status) 0)) (long (or (:dirty status) 0))
             (semantic-processing-speed status previous-status elapsed-ms))
     (str "semantic status unavailable" (when-let [err (:error status)] (str ": " err))))))

(defn- print-semantic-summary!
  ([status] (print-semantic-summary! status nil nil))
  ([status previous-status elapsed-ms]
   (println (semantic-status-summary status previous-status elapsed-ms))
   (println
    (if-let [{:keys [aggregates memberships semantic-documents skipped-files]}
             (:aggregate-analysis status)]
      (format "Aggregate analysis: %d aggregates, %d memberships; semantic documents: %s; skipped files: %d"
              (long (or aggregates 0)) (long (or memberships 0))
              (kw-name semantic-documents (str (or semantic-documents :unknown)))
              (long (or skipped-files 0)))
      "Aggregate analysis unavailable"))
   (when-let [diag (get-in status [:runtime :runtime-diagnostic])]
     (when (not= diag (get-in previous-status [:runtime :runtime-diagnostic]))
       (println (str (if (get diag :degrades-runtime? true)
                       "Warning: semantic inference is degraded: "
                       "Warning: ")
                     (:detail diag) " Action: " (:action diag)
                     ". Run 'llm-context doctor' for details."))))
   (when-let [inf (get-in status [:runtime :inference])]
     (when (and (seq (:fallback-reasons inf))
                (not= (:fallback-reasons inf)
                      (get-in previous-status [:runtime :inference :fallback-reasons])))
       (println (str "Warning: semantic inference is using "
                     ((resolve-fn 'llm-context.accelerator/describe) inf)
                     ". Run 'llm-context doctor' for details."))))
   (flush)))

(defn- wait-semantic-sync! [context settings initial timeout-ms]
  (let [lateon (get-in settings [:semantic :lateon-code])
        deadline (+ (System/currentTimeMillis)
                    (or timeout-ms (+ (:startup-timeout-ms lateon)
                                      (:visibility-timeout-ms lateon))))]
    (loop [status initial]
      (let [{:keys [worker-status worker-detail reason detail] rt-status :status} (:runtime status)]
        (cond
          (= :failed worker-status)
          (throw (ex-info (str "LateOn semantic worker failed" (when worker-detail (str ": " worker-detail)))
                          {:exit-code 1 :status status}))
          (pos? (:failed status))
          (throw (ex-info "Semantic synchronization has failed jobs" {:exit-code 1 :status status}))
          (#{:disabled :unavailable :failed :not-running} rt-status)
          (throw (ex-info (str "LateOn semantic runtime is not ready: " (name rt-status)
                               (when reason (str " (" (name reason) ")"))
                               (when detail (str " - " detail)))
                          {:exit-code 1 :status status}))
          (not (#{:starting :recovering :ready} rt-status))
          (throw (ex-info "LateOn semantic runtime reported an unknown state" {:exit-code 1 :status status}))
          (and (zero? (:pending status)) (zero? (:leased status))
               (zero? (:failed status)) (zero? (:dirty status))
               (= :complete (:completeness status)))
          (pprint! status)
          (>= (System/currentTimeMillis) deadline)
          (throw (ex-info "Timed out waiting for semantic synchronization" {:exit-code 1 :status status}))
          :else
          (do (Thread/sleep 250) (recur (semantic-status context settings))))))))

(defmethod execute "semantic" [context _ args]
  (let [subcommand (or (first args) "status")
        rest-args (next args)
        settings (load-config context)]
    (case subcommand
      "status"
      (let [{:keys [watch? verbose? interval-ms]} (parse-semantic-status-options rest-args)
            show! (fn [status prev elapsed]
                    (if verbose?
                      (do (when prev (println (str "\n# semantic status observed at " (java.time.Instant/now))))
                          (pprint! status) (flush))
                      (print-semantic-summary! status prev elapsed)))]
        (if-not watch?
          (show! (semantic-status context settings) nil nil)
          (loop [prev nil prev-ns nil]
            (let [now-ns (System/nanoTime)
                  status (try (semantic-status context settings)
                              (catch Throwable e {:graph-state :unknown :availability :unavailable
                                                  :error (.getMessage e)}))
                  elapsed (when prev-ns (long (/ (- now-ns prev-ns) 1000000)))]
              (if verbose?
                (do (println (str "\n# semantic status observed at " (java.time.Instant/now)))
                    (pprint! status) (flush))
                (print-semantic-summary! status prev elapsed))
              (Thread/sleep interval-ms)
              (recur status now-ns)))))

      "sync"
      (let [{:keys [wait? timeout-ms]} (parse-semantic-sync-options rest-args)
            initial (require-global-value context {:op :semantic-sync}
                                          "Semantic synchronization requires a running global daemon")]
        (if wait?
          (wait-semantic-sync! context settings initial timeout-ms)
          (pprint! initial)))

      "failures"
      (do (when (seq rest-args) (throw (ex-info "semantic failures does not accept options" {:exit-code 2})))
          (pprint! (require-global-value context {:op :semantic-failures}
                                         "Semantic failure inspection requires a running global daemon")))

      "dirty"
      (do (when (seq rest-args) (throw (ex-info "semantic dirty does not accept options" {:exit-code 2})))
          (pprint! (require-global-value context {:op :semantic-dirty}
                                         "Semantic dirty inspection requires a running global daemon")))

      "retry"
      (let [opts (set rest-args)]
        (assert-known-flags! rest-args #{"--failed" "--wait"} "Unknown semantic retry option: ")
        (when-not (contains? opts "--failed")
          (throw (ex-info "semantic retry currently requires --failed" {:exit-code 2})))
        (let [v (require-global-value context {:op :semantic-retry-failed}
                                      "Semantic retry requires a running global daemon")]
          (if (contains? opts "--wait")
            (execute context "semantic" ["sync" "--wait"])
            (pprint! v))))

      (throw (ex-info (str "Unknown semantic command: " subcommand) {:exit-code 2})))
    0))

(defmethod execute "stats" [context _ args] (execute context "query" (into ["stats"] args)))
(defmethod execute "entry-points" [context _ args] (execute context "query" (into ["entry-points"] args)))
(defmethod execute "side-effects" [context _ args] (execute context "query" (into ["effects"] args)))

(defn- parse-context-args [args defaults]
  (parse-options
   args defaults
   {"--intent" {:type :bool :key :intent?}
    "--source-preference" {:type :fn :missing "--source-preference requires auto, production, test, or none"
                           :parse #(assoc %1 :source-preference ((resolve-fn 'llm-context.source-role/normalize-preference) %2))}
    "--semantic-timeout-ms" {:type :pos-int :key :semantic-timeout-ms
                             :missing "--semantic-timeout-ms requires a positive integer"}
    "--seed-mode" {:type :fn :missing "--seed-mode requires auto, single, or multi"
                   :parse #(assoc %1 :seed-mode ((resolve-fn 'llm-context.intent/normalize-seed-mode) %2))}
    "--max-seeds" {:type :pos-int :key :max-seeds :missing "--max-seeds requires a positive integer"}
    "--max-tokens" {:type :long :key :max-tokens :missing "--max-tokens requires an integer"}
    "--depth" {:type :long :key :depth :missing "--depth requires an integer"}
    "--format" {:type :string :key :format :missing "--format requires edn or markdown"}
    "--direction" {:type :fn :missing "--direction requires a value"
                   :parse #(assoc %1 :directions
                                  (case %2
                                    "outgoing" #{:outgoing}
                                    "incoming" #{:incoming}
                                    "both" #{:outgoing :incoming}
                                    (throw (ex-info "--direction requires outgoing, incoming, or both" {:exit-code 2}))))}
    "--edge-kind" {:type :fn :missing "--edge-kind requires a value"
                   :parse #(update %1 :edge-kinds (fnil conj #{}) (keyword "edge.kind" %2))}}
   (fn [acc arg]
     (if (:focus acc)
       (throw (ex-info (str "Unexpected context argument: " arg) {:exit-code 2}))
       (assoc acc :focus arg)))))

(defmethod execute "context" [cli-context _ args]
  (let [settings (load-config cli-context)
        ctx-cfg (:context settings)
        options (parse-context-args
                 args {:max-tokens (:default-max-tokens ctx-cfg)
                       :depth (:trace-depth ctx-cfg)
                       :source-preference (:intent-source-preference ctx-cfg)
                       :seed-mode (:intent-seed-mode ctx-cfg)
                       :max-seeds (:intent-max-seeds ctx-cfg)
                       :intent-rerank? (:intent-rerank ctx-cfg)
                       :format "markdown"})]
    (when-not (:focus options)
      (throw (ex-info "context requires a symbol name, ID, or --intent query" {:exit-code 2})))
    (when-not (and (pos-int? (:max-tokens options)) (nat-int? (:depth options)))
      (throw (ex-info "context budgets must be positive tokens and non-negative depth" {:exit-code 2})))
    (let [format (keyword (:format options))
          _ (when-not (#{:edn :markdown} format)
              (throw (ex-info (str "Unsupported context format: " (:format options)) {:exit-code 2})))
          remote (if (no-service? cli-context)
                   unavailable
                   (global-value cli-context {:op :context :options (assoc options :format format)}))]
      (if-not (= unavailable remote)
        (if (= :edn format) (pprint! remote) (print remote))
        (with-compatible-graph cli-context settings
          (fn [graph]
            (let [packet
                  (if (:intent? options)
                    (let [attempt ((resolve-fn 'llm-context.query/semantic-search-attempt)
                                   nil settings (:focus options)
                                   {:mode :hybrid
                                    :semantic-timeout-ms (:semantic-timeout-ms options)
                                    :candidate-count (:intent-candidate-count ctx-cfg)})
                          search ((resolve-fn 'llm-context.query/search-explain-with-attempt)
                                  graph settings (:focus options) attempt
                                  (select-keys options [:source-preference :intent-rerank? :seed-mode :max-seeds]))
                          resolution ((resolve-fn 'llm-context.context/resolve-intent-focus) (:focus options) search)]
                      ((resolve-fn 'llm-context.context/build-from-seeds) graph options resolution))
                    ((resolve-fn 'llm-context.context/build) graph options))]
              (if (= :edn format)
                (pprint! packet)
                (print ((resolve-fn 'llm-context.context/markdown) packet))))))))
    0))

(defn- parse-export-args [args]
  (parse-options
   args {:format :edn :output nil :no-service? false}
   {"--format" {:type :keyword :key :format :missing "--format requires edn, json, jsonl, or markdown"}
    "--output" {:type :string :key :output :missing "--output requires a path or -"}
    "--no-service" {:type :bool :key :no-service?}}
   (unknown-opt! "Unexpected export argument: ")))

(defmethod execute "export" [cli-context _ args]
  (let [{:keys [format output] :as parsed} (parse-export-args args)
        settings (load-config cli-context)
        rendered (if (or (no-service? cli-context) (:no-service? parsed))
                   (with-compatible-graph cli-context settings
                     #((resolve-fn 'llm-context.export/render) % format))
                   (global-value cli-context {:op :export :format format}))]
    (if (or (nil? output) (= "-" output))
      (print rendered)
      (let [path (.normalize (.resolve ^java.nio.file.Path (:root cli-context) output))]
        (when-let [parent (.getParent path)]
          (Files/createDirectories parent (make-array FileAttribute 0)))
        (Files/writeString path rendered (make-array OpenOption 0))
        (println "Wrote" (str path))))
    0))

(defmethod execute "summary" [cli-context _ args]
  (execute cli-context "export" (concat ["--format" "markdown"] args)))

(defn- parse-gc-options [args defaults]
  (parse-options
   args defaults
   {"--dry-run" {:type :bool :key :dry-run?}
    "--overlay-ttl-days" {:type :pos-int :key :overlay-ttl-days
                          :missing "maintenance gc --overlay-ttl-days requires a value"
                          :invalid "--overlay-ttl-days requires a positive integer"}
    "--keep-bases" {:type :pos-int :key :keep-bases
                    :missing "maintenance gc --keep-bases requires a value"
                    :invalid "--keep-bases requires a positive integer"}}
   (unknown-opt! "Unknown maintenance gc option: ")))

(defmethod execute "maintenance" [cli-context _ args]
  (let [sub (or (first args) "repos")
        dispatch (fn [req local-fn]
                   (if-let [resp (global-request! nil req {:ensure-running? false})]
                     (response-value resp)
                     (local-fn ((resolve-fn 'llm-context.global.paths/data-dir)))))]
    (case sub
      "repos"
      (do (when-let [u (second args)]
            (throw (ex-info (str "Unknown maintenance repos option: " u) {:exit-code 2})))
          (pprint! (dispatch {:op :maintenance-repos}
                             (resolve-fn 'llm-context.global.maintenance/list-repos))))
      "gc"
      (let [settings (load-config cli-context)
            opts (parse-gc-options (next args)
                                   {:dry-run? false
                                    :overlay-ttl-days (get-in settings [:global :overlay-ttl-days] 7)
                                    :keep-bases (get-in settings [:global :keep-bases] 2)})]
        (pprint! (dispatch {:op :maintenance-gc :options opts}
                           (fn [dir]
                             ((resolve-fn (if (:dry-run? opts)
                                            'llm-context.global.maintenance/gc-plan
                                            'llm-context.global.maintenance/apply-gc!))
                              dir opts)))))
      (throw (ex-info (str "Unknown maintenance command: " (first args)) {:exit-code 2})))
    0))

(defn- print-global-start! [descriptor]
  (println (format "global service running (pid %d); socket: %s"
                   (:pid descriptor)
                   (or (:socket descriptor) (str (:host descriptor) ":" (:port descriptor))))))

(defmethod execute "service" [cli-context _ args]
  (let [subcommand (or (first args) "status")
        rest-args (next args)]
    (case subcommand
      "foreground"
      (do (assert-known-flags! rest-args #{"--systemd-socket"} "Unknown service foreground option: ")
          ((resolve-fn 'llm-context.global.server/start!)
           {:systemd-socket? (boolean (some #{"--systemd-socket"} rest-args))}))

      ("start" "restart")
      (do (when (= "restart" subcommand)
            ((resolve-fn 'llm-context.global.client/stop!)))
          (print-global-start!
           ((resolve-fn 'llm-context.global.client/ensure-running!)
            (global-request-opts cli-context {:no-autostart? false})))
          0)

      "status"
      (do (assert-known-flags! rest-args #{"--all"} "Unknown service status option: ")
          (let [req {:op :service-status :all? (boolean (some #{"--all"} rest-args))}
                resp (if-let [req-fn *in-process-global-request*]
                       (req-fn nil req {:ensure-running? false})
                       (global-request! nil req {:ensure-running? false}))]
            (cond
              (nil? resp) (do (println "not running") 0)
              (:ok resp) (do (pprint! (:value resp)) 0)
              :else (do (binding [*out* *err*]
                          (println (str (name (or (:type resp) :service/error)) ": " (:error resp))))
                        1))))

      "stop"
      (let [resp ((resolve-fn 'llm-context.global.client/stop!))]
        (cond
          (:ok resp) (do (println "stopped") 0)
          (nil? resp) (do (println "not running") 0)
          :else (throw (ex-info (or (:error resp) "Unable to stop the global daemon")
                                {:exit-code (or (:exit-code resp) 1) :type (:type resp)}))))

      (throw (ex-info (str "Unknown service command: " (first args)) {:exit-code 2})))))

(defmethod execute :default [_ command _]
  (throw (ex-info (str "Unknown command: " command) {:exit-code 2 :command command})))

(defn- print-error! [error]
  (let [{:keys [entity explain]} (ex-data error)]
    (println (.getMessage error))
    (when entity (println "Offending entity:" (pr-str entity)))
    (when-let [problem (first (:clojure.spec.alpha/problems explain))]
      (println "Validation failure:"
               (pr-str {:path (:path problem) :value (:val problem) :predicate (str (:pred problem))})))))

(defn run [args]
  (try
    (let [{:keys [project command args] :as options} (parse-args args)
          context (when (not (#{"help" "version"} command))
                    ((resolve-fn 'llm-context.project/context) (resolve-project-path project)))]
      (execute (assoc context :options options) command args))
    (catch clojure.lang.ExceptionInfo error
      (binding [*out* *err*] (print-error! error))
      (or (:exit-code (ex-data error)) 1))))

(defn run-captured-in-process
  "Run a CLI invocation in-process with isolated stdout/stderr, default cwd,
  and direct daemon request dispatch, returning {:exit-code :stdout :stderr}."
  [args {:keys [cwd global-request-fn]}]
  (let [out-w (StringWriter.) err-w (StringWriter.)
        exit-code (binding [*out* out-w *err* err-w
                            *default-cwd* (or cwd ".")
                            *in-process-global-request* global-request-fn]
                    (try (run (vec args))
                         (catch Throwable t
                           (binding [*out* *err*] (println (or (.getMessage t) (str t))))
                           1)))]
    (.flush out-w)
    (.flush err-w)
    {:exit-code (long (or exit-code 0)) :stdout (str out-w) :stderr (str err-w)}))
