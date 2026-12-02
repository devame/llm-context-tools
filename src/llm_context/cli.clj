(ns llm-context.cli
  (:require [clojure.pprint :as pprint]
            [clojure.string :as str]
            [llm-context.accelerator :as accelerator]
            [llm-context.config :as config]
            [llm-context.global.client :as global-client]
            [llm-context.health :as health]
            [llm-context.lexical :as lexical]
            [llm-context.model-packages :as model-packages]
            [llm-context.project :as project]
            [llm-context.runtime.setup :as runtime-setup]
            [llm-context.semantic.runtime :as semantic-runtime]
            [llm-context.service.client :as service-client]
            [llm-context.service.progress :as analysis-progress]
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
   (response-value (service-client/request context request)))
  ([context request options]
   (response-value (service-client/request context request options))))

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
       (global-client/request! cli-context request opts)))))

(defn- global-value
  ([cli-context request] (response-value (global-response cli-context request)))
  ([cli-context request extra-opts]
   (response-value (global-response cli-context request extra-opts))))

(defn usage []
  (str "llm-context " version/value "\n\n"
       "Usage: llm-context [global-options] <command> [command-options]\n\n"
       "Global options:\n"
       "  -C, --project PATH   Project root (default: current directory)\n"
       "  --local              Bypass global daemon and use local .llm-context/\n"
       "  --no-autostart       Fail immediately if global daemon is not running\n"
       "  --repo-id ID         Override canonical repository ID\n"
       "  -q, --quiet          Suppress informational output\n"
       "  -h, --help           Show this help\n\n"
       "Commands:\n"
       "  init [--yes]         Confirm the project root and write llm-context.edn\n"
       "  analyze              Update the semantic graph\n"
       "    --promote-base     Build or advance the shared base snapshot\n"
       "    --overlay-only     Refresh only the calling workspace's delta overlay\n"
       "    --full             Rebuild the active base snapshot from scratch\n"
       "    --check            Validate a source snapshot without writing data\n"
       "    --no-service       Run analysis in-process without starting a daemon\n"
       "  query                Query the semantic graph\n"
       "  semantic             Inspect or synchronize LateOn indexing\n"
       "  maintenance          Inspect storage, GC global overlays, or import local DB\n"
       "  models               Install or inspect verified model packages\n"
       "  context              Build a symbol or natural-language context packet\n"
       "  export               Export graph data\n"
       "  summary              Export a Markdown graph summary\n"
       "  integrate            Install agent guidance\n"
       "  service              Manage the global or local resident service\n"
       "  stats                Show graph statistics\n"
       "  entry-points         Show inferred entry points\n"
       "  side-effects         Show classified side effects\n"
        "  doctor               Check runtime capabilities\n"
        "  setup                Check GPU/CUDA prerequisites and offer safe fixes\n"
        "  version              Print the application version\n\n"
        "Run 'llm-context <command> --help' or 'llm-context help <command> [subcommand]' for command options.\n"))

(def ^:private query-subcommand-help
  (let [topic-help
        (fn [subcommand]
          (str "Usage: llm-context query " subcommand " <topic-id-or-key> [--limit N] [--format edn|compact]\n\n"
               "Inspect exact graph relationships for a typed event, subscription, or state topic.\n\n"
               "Options:\n"
               "  --limit N         Maximum relationships to display\n"
               "  --format FORMAT   Output format: edn (default) or compact\n"))
        outline-help
        (str "Usage: llm-context query outline <file-or-suffix> [options]\n"
             "Alias: llm-context query file-symbols <file-or-suffix> [options]\n\n"
             "List all indexed symbols in a single file ordered by source line range.\n"
             "Accepts an exact repository-relative path or an unambiguous suffix (e.g. evaluator.janet).\n\n"
             "Options:\n"
             "  --kind KIND       Filter by symbol kind (e.g. function, variable, macro, module)\n"
             "  --limit N         Maximum symbols to display\n"
             "  --format FORMAT   Output format: edn (default) or compact\n")]
    {"stats"
     (str "Usage: llm-context query stats [--format edn|compact]\n\n"
          "Show repository graph entity, language, symbol-kind, edge, and reference counts.\n\n"
          "Options:\n"
          "  --format FORMAT   Output format: edn (default) or compact\n")
     "outline" outline-help
     "file-symbols" outline-help
     "files"
     (str "Usage: llm-context query files [pattern] [--limit N] [--format edn|compact]\n\n"
          "List indexed repository files, optionally filtered by case-insensitive substring.\n\n"
          "Options:\n"
          "  --limit N         Maximum files to display\n"
          "  --format FORMAT   Output format: edn (default) or compact\n")
     "find-symbol"
     (str "Usage: llm-context query find-symbol <term> [--limit N] [--format edn|compact]\n\n"
          "Find symbols by exact name, substring, or full-text relevance.\n"
          "Returns edit-distance suggestions when no direct match exists.\n\n"
          "Options:\n"
          "  --limit N         Maximum matches (or suggestions) to display\n"
          "  --format FORMAT   Output format: edn (default) or compact\n")
     "search"
     (str "Usage: llm-context query search <query> [options]\n\n"
          "Search symbols using hybrid (LateOn semantic + Datalevin FTS), FTS-only,\n"
          "or LateOn-only retrieval.\n\n"
          "Options:\n"
          "  --mode MODE                    hybrid (default), fts-only, or lateon-only\n"
          "  --source-preference PREF       auto (default), production, test, or none\n"
          "  --intent-rerank                Enable learned reranking and structural qualification\n"
          "  --semantic-timeout-ms N        Override semantic query timeout in milliseconds\n"
          "  --limit N                      Maximum results to display\n"
          "  --format FORMAT                Output format: edn (default) or compact\n"
          "  --explain                      Include retrieval telemetry and query plan\n\n"
          "Examples:\n"
          "  llm-context query search \"backward GOTO loop\" --source-preference production --format compact --limit 5\n"
          "  llm-context query search \"authentication\" --mode fts-only --explain\n")
     "callers"
     (str "Usage: llm-context query callers <symbol-id> [--limit N] [--format edn|compact]\n\n"
          "List exact callers of a symbol.\n\n"
          "Options:\n"
          "  --limit N         Maximum callers to display\n"
          "  --format FORMAT   Output format: edn (default) or compact\n")
     "callees"
     (str "Usage: llm-context query callees <symbol-id> [--include-external] [--limit N] [--format edn|compact]\n\n"
          "List exact callees (and optionally external references) of a symbol.\n\n"
          "Options:\n"
          "  --include-external  Include unresolved external library targets\n"
          "  --limit N           Maximum callees to display\n"
          "  --format FORMAT     Output format: edn (default) or compact\n")
     "trace"
     (str "Usage: llm-context query trace <symbol-id> [--depth N] [--limit N] [--format edn|compact]\n\n"
          "Breadth-first trace over exact call edges starting from <symbol-id>.\n\n"
          "Options:\n"
          "  --depth N         Maximum call depth (default: configured trace-depth, usually 4)\n"
          "  --limit N         Maximum reached symbols (default: configured trace-limit, usually 200)\n"
          "  --format FORMAT   Output format: edn (default) or compact\n")
     "entry-points"
     (str "Usage: llm-context query entry-points [--limit N] [--format edn|compact]\n\n"
          "Show inferred entry-point functions and methods (zero incoming call edges).\n\n"
          "Options:\n"
          "  --limit N         Maximum entry points to display\n"
          "  --format FORMAT   Output format: edn (default) or compact\n")
     "effects"
     (str "Usage: llm-context query effects [--limit N] [--format edn|compact]\n\n"
          "Show statically classified side effects across analyzed symbols.\n\n"
          "Options:\n"
          "  --limit N         Maximum side effects to display\n"
          "  --format FORMAT   Output format: edn (default) or compact\n")
     "unresolved"
     (str "Usage: llm-context query unresolved [options]\n\n"
          "Inspect external, dynamic, ambiguous, and unresolved references.\n\n"
          "Options:\n"
          "  --file PATH              Filter by repository-relative file path\n"
          "  --platform LANG          Filter by platform (clj, cljs, janet)\n"
          "  --kind KIND              Filter by reference edge kind\n"
          "  --classification CLASS   Filter by unresolved, ambiguous, dynamic, or external\n"
          "  --limit N                Maximum references to display\n"
          "  --format FORMAT          Output format: edn (default) or compact\n")
     "topics" (topic-help "topics")
     "registrations" (topic-help "registrations")
     "dispatchers" (topic-help "dispatchers")
     "subscribers" (topic-help "subscribers")
     "state-readers" (topic-help "state-readers")
     "state-writers" (topic-help "state-writers")}))

(def ^:private command-help-specs
  {"query"
   {:text
    (str "Usage: llm-context query <subcommand> [arguments] [--limit N] [--format edn|compact]\n\n"
         "Query the semantic code graph.\n\n"
         "Subcommands:\n"
         "  stats                         Show graph entity and language counts (default)\n"
         "  outline <file>                List all indexed symbols in a file (alias: file-symbols)\n"
         "  files [pattern]               List indexed files matching optional substring\n"
         "  find-symbol <term>            Find symbols by exact name, substring, or FTS\n"
         "  search <query>                Hybrid (LateOn + FTS) or single-channel search\n"
         "  callers <symbol-id>           List exact callers of a symbol\n"
         "  callees <symbol-id>           List exact callees (optional --include-external)\n"
         "  trace <symbol-id>             Breadth-first transitive call trace\n"
         "  entry-points                  List functions/methods with no incoming calls\n"
         "  effects                       List statically classified side effects\n"
         "  unresolved                    List external, dynamic, ambiguous, unresolved refs\n"
         "  topics <id-or-key>            List all relationships for a topic\n"
         "  registrations|dispatchers|subscribers|state-readers|state-writers <topic>\n\n"
         "Display options (all query subcommands):\n"
         "  --limit N                     Maximum results to display\n"
         "  --format FORMAT               Output format: edn (default) or compact\n\n"
         "Run 'llm-context query <subcommand> --help' for subcommand options.\n")
    :subcommands query-subcommand-help}

   "context"
   {:text
    (str "Usage:\n"
         "  llm-context context <symbol-or-id> [options]\n"
         "  llm-context context --intent \"<natural-language query>\" [options]\n\n"
         "Build a token-bounded context packet using exact call, macro, protocol,\n"
         "and event/state topic graph traversal.\n\n"
         "Options:\n"
         "  --intent                    Resolve seeds from natural-language intent retrieval\n"
         "  --max-tokens N              Token budget (default: configured default-max-tokens, usually 8000)\n"
         "  --depth N                   Max graph traversal depth (default: configured trace-depth, usually 4)\n"
         "  --format FORMAT             markdown (default) or edn\n"
         "  --source-preference PREF    auto (default for intent), production, test, or none\n"
         "  --seed-mode MODE            auto (default), single, or multi\n"
         "  --max-seeds N               Max seed symbols for multi-root plans (default: 4)\n"
         "  --semantic-timeout-ms N     Override semantic query timeout in milliseconds\n"
         "  --direction DIR             outgoing, incoming, or both (default: both)\n"
         "  --edge-kind KIND            Restrict traversal to given edge kinds (repeatable)\n\n"
         "Examples:\n"
         "  llm-context context authenticate --depth 3 --max-tokens 4000\n"
         "  llm-context context --intent \"where are jump limits enforced?\" --source-preference production --max-tokens 1200\n")}

   "analyze"
   {:text
    (str "Usage: llm-context analyze [options]\n\n"
         "Discover, analyze, and persist canonical project graph facts and queue\n"
         "semantic indexing work.\n\n"
         "Options:\n"
         "  --promote-base   Build or advance the shared global base snapshot for HEAD\n"
         "  --overlay-only   Refresh only the calling workspace's delta overlay\n"
         "  --full           Rebuild the active snapshot from scratch\n"
         "  --check          Validate sources without opening or modifying any graph DB\n"
         "  --no-service     Run local analysis one-shot without starting a daemon\n")}

   "semantic"
   {:text
    (str "Usage: llm-context semantic <subcommand> [options]\n\n"
         "Inspect or synchronize LateOn semantic indexing.\n\n"
         "Subcommands:\n"
         "  status [--watch] [--interval-ms N] [--verbose]  Show indexing status (default)\n"
         "  sync [--wait] [--timeout-ms N]                  Trigger or wait for sync\n"
         "  failures                                        List failed indexing jobs\n"
         "  dirty                                           List dirty pending files\n"
         "  retry --failed [--wait]                         Requeue failed indexing jobs\n")
    :subcommands
    {"status" "Usage: llm-context semantic status [--watch] [--interval-ms N] [--verbose]\n\nShow LateOn semantic indexing status, coverage, and accelerator health.\n"
     "sync" "Usage: llm-context semantic sync [--wait] [--timeout-ms N]\n\nMark indexing work ready and optionally block until pending/dirty counts hit 0.\n"
     "failures" "Usage: llm-context semantic failures\n\nList terminal failed LateOn semantic indexing jobs.\n"
     "dirty" "Usage: llm-context semantic dirty\n\nList dirty files awaiting semantic reconciliation.\n"
     "retry" "Usage: llm-context semantic retry --failed [--wait]\n\nRequeue failed LateOn semantic indexing jobs.\n"}}

   "maintenance"
   {:text
    (str "Usage: llm-context maintenance <subcommand> [options]\n\n"
         "Inspect local or global storage, run GC, create compact copies, or import local graphs.\n\n"
         "Subcommands:\n"
         "  status                                     Inspect local/project storage usage (default)\n"
         "  compact-copy [--output PATH]               Create a verified compact local DB copy\n"
         "  cleanup --older-than-days N [--apply]      Plan or apply local artifact cleanup\n"
         "  repos                                      List registered global repository stores\n"
         "  gc [--dry-run] [--overlay-ttl-days N] [--keep-bases N]  Garbage-collect global overlays/bases\n"
         "  import-local [PATH]                        Import local .llm-context/ DB & indexes into global store\n")
    :subcommands
    {"status" "Usage: llm-context maintenance status\n\nInventory project-owned graph, semantic index, staging, recovery, and log storage.\n"
     "compact-copy" "Usage: llm-context maintenance compact-copy [--output PATH]\n\nCreate a provider-native compact graph copy without modifying the live DB.\n"
     "cleanup" "Usage: llm-context maintenance cleanup --older-than-days N [--apply]\n\nDry-run by default; pass --apply to delete eligible old recovery/staging archives.\n"
     "repos" "Usage: llm-context maintenance repos\n\nList repositories, base snapshots, and overlays in the global store.\n"
     "gc" "Usage: llm-context maintenance gc [--dry-run] [--overlay-ttl-days N] [--keep-bases N]\n\nPrune stale global workspace overlays and old base snapshots.\n"
     "import-local" "Usage: llm-context maintenance import-local [PATH]\n\nLosslessly import a workspace's local .llm-context/ graph and semantic indexes into the global store.\n"}}

   "service"
   {:text
    (str "Usage: llm-context service <subcommand> [options]\n\n"
         "Manage the global multi-worktree daemon or local project service.\n\n"
         "Subcommands:\n"
         "  start                          Start the daemon (default mode: global unless --local)\n"
         "  stop                           Stop the daemon\n"
         "  restart                        Restart the daemon\n"
         "  status [--all]                 Show service and sidecar status (--all shows all global repos)\n"
         "  foreground [--systemd-socket]  Run the daemon in the foreground\n"
         "  supervisor --format <type>     Generate systemd|launchd|windows service definition\n"
         "  install-systemd [--enable] [--executable PATH]  Install user systemd socket + service units\n"
         "  uninstall-systemd              Remove installed user systemd units\n")
    :subcommands
    {"start" "Usage: llm-context service start\n\nStart the global daemon (or local service with --local).\n"
     "stop" "Usage: llm-context service stop\n\nStop the running global daemon (or local service with --local).\n"
     "restart" "Usage: llm-context service restart\n\nStop and restart the running daemon.\n"
     "status" "Usage: llm-context service status [--all]\n\nInspect daemon PID, socket, sidecar readiness, and loaded repositories.\n"
     "foreground" "Usage: llm-context service foreground [--systemd-socket]\n\nRun the daemon in the foreground (supports systemd socket activation).\n"
     "supervisor" "Usage: llm-context service supervisor --format systemd|launchd|windows [--executable PATH] [--output PATH]\n\nRender a host supervisor unit file.\n"
     "install-systemd" "Usage: llm-context service install-systemd [--enable] [--executable PATH]\n\nInstall ~/.config/systemd/user/llm-context.{socket,service}.\n"
     "uninstall-systemd" "Usage: llm-context service uninstall-systemd\n\nDisable and remove user systemd units for llm-context.\n"}}

   "models"
   {:text
    (str "Usage: llm-context models install|status [options]\n\n"
         "Install or inspect verified retrieval and routing model packages.\n\n"
         "Subcommands:\n"
         "  install [--cache PATH] [--manifest PATH] [--manifest-sha256 HASH] [--roles ROLES] [--source-root ROLE=PATH]\n"
         "  status [--registry PATH]\n")}

   "export"
   {:text
    (str "Usage: llm-context export [--format edn|json|jsonl|markdown] [--output PATH|-]\n\n"
         "Export canonical graph entities or a Markdown summary.\n")}

   "summary"
   {:text
    (str "Usage: llm-context summary [--output PATH|-]\n\n"
         "Export a human-readable Markdown summary of the repository graph.\n")}

   "init"
   {:text
    (str "Usage: llm-context init [--yes]\n\n"
         "Confirm the canonical project root and write llm-context.edn.\n")}

   "integrate"
   {:text
    (str "Usage: llm-context integrate <claude|codex|generic> [--force]\n\n"
         "Install agent guidance templates into the repository.\n")}

   "doctor"
   {:text
    (str "Usage: llm-context doctor [--verify-checksums]\n\n"
         "Check JVM, native parser, GPU/CUDA, and model package runtime health.\n")}

   "setup"
   {:text
    (str "Usage: llm-context setup [--install-cudnn] [--yes]\n\n"
         "Check GPU/CUDA prerequisites and offer safe fixes.\n")}

   "stats"
   {:text
    (str "Usage: llm-context stats [--format edn|compact]\n\n"
         "Alias for 'llm-context query stats'.\n")}

   "entry-points"
   {:text
    (str "Usage: llm-context entry-points [--limit N] [--format edn|compact]\n\n"
         "Alias for 'llm-context query entry-points'.\n")}

   "side-effects"
   {:text
    (str "Usage: llm-context side-effects [--limit N] [--format edn|compact]\n\n"
         "Alias for 'llm-context query effects'.\n")}

   "version"
   {:text "Usage: llm-context version\n\nPrint the llm-context version.\n"}

   "help"
   {:text "Usage: llm-context help [<command> [subcommand]]\n\nShow top-level or command-specific help.\n"}})

(defn command-usage
  "Return top-level or per-command/subcommand help text."
  [args]
  (let [cmd (first (remove #(str/starts-with? % "-") args))]
    (if-not cmd
      (usage)
      (let [spec (get command-help-specs cmd)]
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

(defn- parse-model-options [args]
  (loop [remaining args
         result {:source-roots {}}]
    (if-let [arg (first remaining)]
      (case arg
        "--manifest" (recur (nnext remaining) (assoc result :manifest (second remaining)))
        "--manifest-sha256" (recur (nnext remaining) (assoc result :manifest-sha256 (second remaining)))
        "--cache" (recur (nnext remaining) (assoc result :cache (second remaining)))
        "--registry" (recur (nnext remaining) (assoc result :registry (second remaining)))
        "--roles" (recur (nnext remaining)
                           (assoc result :selected-roles
                                  (mapv keyword (str/split (or (second remaining) "") #","))))
        "--source-root"
        (let [[role path] (str/split (or (second remaining) "") #"=" 2)]
          (when (or (str/blank? role) (str/blank? path))
            (throw (ex-info "--source-root requires ROLE=PATH" {:exit-code 2})))
          (recur (nnext remaining) (assoc-in result [:source-roots (keyword role)] path)))
        (throw (ex-info (str "Unknown models option: " arg) {:exit-code 2})))
      result)))

(defmethod execute "models" [_ _ args]
  (let [[subcommand & options] args]
    (case subcommand
      "install"
      (let [parsed (parse-model-options options)
            cache (or (:cache parsed) (System/getenv "LLM_CONTEXT_MODEL_CACHE"))]
        (when (str/blank? cache)
          (throw (ex-info "models install requires --cache or LLM_CONTEXT_MODEL_CACHE"
                          {:exit-code 2})))
        (let [result (model-packages/install! (assoc parsed :cache cache))]
          (doseq [[role package] (:roles result)]
            (println (format "%s: %s@%s -> %s"
                             (name role) (:model package) (:revision package)
                             (:path package)))))
        0)

      "status"
      (let [parsed (parse-model-options options)
            registry (or (:registry parsed)
                         (System/getenv "LLM_CONTEXT_MODEL_REGISTRY"))
            installed (model-packages/read-registry registry)]
        (if installed
          (pprint/pprint installed)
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
    (println "Created" (str (config/init! context)))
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
                context (config/load-config context)
                {:verify-checksums? verify-checksums?})]
    ((resolve-fn 'llm-context.runtime.doctor/print-report) checks)
    (if ((resolve-fn 'llm-context.runtime.doctor/healthy?) checks) 0 1)))

(defmethod execute "setup" [_ _ args]
  (let [unknown (first (remove #{"--install-cudnn" "--yes"} args))]
    (when unknown
      (throw (ex-info (str "Unknown setup option: " unknown) {:exit-code 2})))
    (runtime-setup/run!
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
        progress-fn
        (fn [event]
          (analysis-progress/record! progress-state event)
          (when progress-printer
            (progress-printer event)))]
    (analysis-progress/begin! progress-state operation)
    (try
      (let [result
            (if full?
              ((resolve-fn 'llm-context.analysis.full/analyze!)
               context settings progress-fn)
              ((resolve-fn 'llm-context.analysis.incremental/analyze!)
               context settings))]
        (analysis-progress/complete! progress-state result)
        result)
      (catch Throwable error
        (analysis-progress/fail! progress-state error)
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
                     (semantic-runtime/find-executable
                      (first (:next-plaid-command lateon-settings))))
        model-path (when (and enabled? executable)
                     (semantic-runtime/model-path context lateon-settings))]
    (when (and enabled? executable model-path)
      (try
        (let [selection (accelerator/resolve-runtime
                         lateon-settings executable model-path)]
          (when-let [reasons (seq (:fallback-reasons selection))]
            (format
             "Warning: semantic inference is using %s. GPU acceleration was not selected; %s. Run 'llm-context doctor' for details."
             (accelerator/describe selection)
             (accelerator/fallback-actions reasons))))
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
    (let [response (service-client/request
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
    (let [settings (config/load-config context)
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
                                     (analysis-progress/create context))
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
    (let [results (lexical/collapse-platforms (vec (:results value)))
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
                  (= "find-symbol" subcommand) lexical/collapse-platforms)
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
        settings (config/load-config context)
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
          (pprint/pprint (if explain?
                           (cond-> value
                             global-meta (assoc :global global-meta))
                           (:results value)))))
      (let [out (if (and (= "stats" subcommand) (map? value) global-meta)
                  (assoc value :global global-meta)
                  value)]
        (if (= :compact format)
          (print-compact-query! subcommand out
                                {:explain? false :total-count total-count})
          (pprint/pprint out))))
    0))

(defn- local-semantic-status [context settings]
  (let [progress (analysis-progress/read-state context)]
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
                          (health/semantic-health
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
  (loop [remaining (seq arguments)
         parsed {:wait? false :timeout-ms nil}]
    (if-let [argument (first remaining)]
      (case argument
        "--wait" (recur (next remaining) (assoc parsed :wait? true))
        "--timeout-ms"
        (let [timeout-ms (some-> (second remaining) parse-long)]
          (when-not (pos-int? timeout-ms)
            (throw
             (ex-info "semantic sync --timeout-ms requires a positive integer"
                      {:exit-code 2})))
          (recur (nnext remaining) (assoc parsed :timeout-ms timeout-ms)))
        (throw (ex-info (str "Unknown semantic sync option: " argument)
                        {:exit-code 2})))
      parsed)))

(defn- parse-semantic-status-options [arguments]
  (loop [remaining (seq arguments)
         parsed {:watch? false :verbose? false :interval-ms 2000}]
    (if-let [argument (first remaining)]
      (case argument
        "--watch" (recur (next remaining) (assoc parsed :watch? true))
        "--verbose" (recur (next remaining) (assoc parsed :verbose? true))
        "--interval-ms"
        (let [interval-ms (some-> (second remaining) parse-long)]
          (when-not (pos-int? interval-ms)
            (throw
             (ex-info "semantic status --interval-ms requires a positive integer"
                      {:exit-code 2})))
          (recur (nnext remaining) (assoc parsed :interval-ms interval-ms)))
        (throw (ex-info (str "Unknown semantic status option: " argument)
                        {:exit-code 2})))
      parsed)))

(defn- print-verbose-semantic-status! [status]
  (println (str "\n# semantic status observed at "
                (java.time.Instant/now)))
  (pprint/pprint status)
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
             (accelerator/describe inference)
             ". Run 'llm-context doctor' for details."))))
   (flush)))

(defmethod execute "semantic" [context _ args]
  (let [subcommand (or (first args) "status")
        options (set (next args))
        settings (config/load-config context)]
    (case subcommand
      "status"
      (let [{:keys [watch? verbose? interval-ms]}
            (parse-semantic-status-options (next args))]
        (if-not watch?
          (let [status (semantic-status context settings)]
            (if verbose?
              (pprint/pprint status)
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
            (pprint/pprint initial)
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
                    (pprint/pprint status)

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
          (pprint/pprint value)))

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
          (pprint/pprint value)))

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
            (pprint/pprint value))))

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
  (let [settings (config/load-config cli-context)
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
        (if (= :edn format) (pprint/pprint remote) (print remote))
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
                :edn (pprint/pprint packet)
                :markdown (print ((resolve-fn 'llm-context.context/markdown) packet))
                (throw (ex-info (str "Unsupported context format: " (:format options))
                                {:exit-code 2})))))))
    0)))

(defn- parse-export-args [args]
  (loop [remaining (seq args) result {:format :edn :output nil}]
    (if-let [arg (first remaining)]
      (case arg
        "--format" (if-let [value (second remaining)]
                     (recur (nnext remaining) (assoc result :format (keyword value)))
                     (throw (ex-info "--format requires edn, json, jsonl, or markdown"
                                     {:exit-code 2})))
        "--output" (if-let [value (second remaining)]
                     (recur (nnext remaining) (assoc result :output value))
                     (throw (ex-info "--output requires a path or -" {:exit-code 2})))
        (throw (ex-info (str "Unexpected export argument: " arg) {:exit-code 2})))
      result)))

(defmethod execute "export" [cli-context _ args]
  (let [{:keys [format output]} (parse-export-args args)
        settings (config/load-config cli-context)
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
  (loop [remaining (seq args) output nil]
    (if-let [argument (first remaining)]
      (case argument
        "--output"
        (if-let [value (second remaining)]
          (recur (nnext remaining) value)
          (throw (ex-info "maintenance compact-copy --output requires a path"
                          {:exit-code 2})))
        (throw (ex-info (str "Unknown maintenance compact-copy option: " argument)
                        {:exit-code 2})))
      (let [relative (or output
                         (str ".llm-context/maintenance/graph-copy-"
                              (System/currentTimeMillis)))]
        (.normalize
         (let [path (java.nio.file.Paths/get relative (make-array String 0))]
           (if (.isAbsolute path)
             path
             (.resolve ^java.nio.file.Path (:root cli-context) path))))))))

(defn- parse-cleanup-options [args]
  (loop [remaining (seq args) options {:apply? false}]
    (if-let [argument (first remaining)]
      (case argument
        "--older-than-days"
        (if-let [value (second remaining)]
          (let [days (parse-long value)]
            (when-not (and days (pos? days))
              (throw (ex-info "--older-than-days requires a positive integer"
                              {:exit-code 2})))
            (recur (nnext remaining) (assoc options :older-than-days days)))
          (throw (ex-info "maintenance cleanup --older-than-days requires a value"
                          {:exit-code 2})))
        "--apply" (recur (next remaining) (assoc options :apply? true))
        (throw (ex-info (str "Unknown maintenance cleanup option: " argument)
                        {:exit-code 2})))
      (do
        (when-not (:older-than-days options)
          (throw (ex-info "maintenance cleanup requires --older-than-days DAYS"
                          {:exit-code 2})))
        options))))

(defn- parse-supervisor-options [args]
  (loop [remaining (seq args) options {}]
    (if-let [argument (first remaining)]
      (case argument
        "--format" (if-let [value (second remaining)]
                     (recur (nnext remaining) (assoc options :format (keyword value)))
                     (throw (ex-info "service supervisor --format requires a value"
                                     {:exit-code 2})))
        "--executable" (if-let [value (second remaining)]
                         (recur (nnext remaining) (assoc options :executable value))
                         (throw (ex-info "service supervisor --executable requires a path"
                                         {:exit-code 2})))
        "--output" (if-let [value (second remaining)]
                     (recur (nnext remaining) (assoc options :output value))
                     (throw (ex-info "service supervisor --output requires a path"
                                     {:exit-code 2})))
        (throw (ex-info (str "Unknown service supervisor option: " argument)
                        {:exit-code 2})))
      (do
        (when-not (:format options)
          (throw (ex-info "service supervisor requires --format systemd|launchd|windows"
                          {:exit-code 2})))
        options))))

(defn- parse-gc-options [args defaults]
  (loop [remaining (seq args) options defaults]
    (if-let [argument (first remaining)]
      (case argument
        "--dry-run" (recur (next remaining) (assoc options :dry-run? true))
        "--overlay-ttl-days"
        (if-let [value (second remaining)]
          (let [days (parse-long value)]
            (when-not (and days (pos? days))
              (throw (ex-info "--overlay-ttl-days requires a positive integer"
                              {:exit-code 2})))
            (recur (nnext remaining) (assoc options :overlay-ttl-days days)))
          (throw (ex-info "maintenance gc --overlay-ttl-days requires a value"
                          {:exit-code 2})))
        "--keep-bases"
        (if-let [value (second remaining)]
          (let [keep (parse-long value)]
            (when-not (and keep (pos? keep))
              (throw (ex-info "--keep-bases requires a positive integer"
                              {:exit-code 2})))
            (recur (nnext remaining) (assoc options :keep-bases keep)))
          (throw (ex-info "maintenance gc --keep-bases requires a value"
                          {:exit-code 2})))
        (throw (ex-info (str "Unknown maintenance gc option: " argument)
                        {:exit-code 2})))
      options)))

(defn- parse-install-systemd-options [args]
  (loop [remaining (seq args) options {:enable? false}]
    (if-let [argument (first remaining)]
      (case argument
        "--enable" (recur (next remaining) (assoc options :enable? true))
        "--executable"
        (if-let [value (second remaining)]
          (recur (nnext remaining) (assoc options :executable value))
          (throw (ex-info "service install-systemd --executable requires a path"
                          {:exit-code 2})))
        (throw (ex-info (str "Unknown service install-systemd option: " argument)
                        {:exit-code 2})))
      options)))

(defmethod execute "maintenance" [cli-context _ args]
  (case (or (first args) "status")
    "status"
    (do
      (when-let [unknown (second args)]
        (throw (ex-info (str "Unknown maintenance status option: " unknown)
                        {:exit-code 2})))
      (pprint/pprint
       ((resolve-fn 'llm-context.storage/inventory)
        cli-context (config/load-config cli-context)))
      0)
    "compact-copy"
    (let [destination (compact-copy-destination cli-context (next args))
          settings (config/load-config cli-context)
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
      (pprint/pprint result)
      0)
    "cleanup"
    (let [{:keys [apply? older-than-days]} (parse-cleanup-options (next args))
          operation (if apply?
                      'llm-context.storage/apply-cleanup!
                      'llm-context.storage/cleanup-plan)]
      (pprint/pprint
       ((resolve-fn operation) cli-context (config/load-config cli-context)
        older-than-days))
      0)
    "repos"
    (do
      (when-let [unknown (second args)]
        (throw (ex-info (str "Unknown maintenance repos option: " unknown)
                        {:exit-code 2})))
      (let [resp (global-client/request! nil {:op :maintenance-repos}
                                         {:ensure-running? false})
            result (if (some? resp)
                     (response-value resp)
                     ((resolve-fn 'llm-context.global.maintenance/list-repos)
                      ((resolve-fn 'llm-context.global.paths/data-dir))))]
        (pprint/pprint result)
        0))
    "gc"
    (let [settings (config/load-config cli-context)
          opts (parse-gc-options
                (next args)
                {:dry-run? false
                 :overlay-ttl-days (get-in settings [:global :overlay-ttl-days] 7)
                 :keep-bases (get-in settings [:global :keep-bases] 2)})
          resp (global-client/request! nil {:op :maintenance-gc :options opts}
                                       {:ensure-running? false})
          result (if (some? resp)
                   (response-value resp)
                   (let [data-dir ((resolve-fn 'llm-context.global.paths/data-dir))]
                     (if (:dry-run? opts)
                       ((resolve-fn 'llm-context.global.maintenance/gc-plan)
                        data-dir opts)
                       ((resolve-fn 'llm-context.global.maintenance/apply-gc!)
                        data-dir opts))))]
      (pprint/pprint result)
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
                         (project/context p)
                         cli-context)
            settings (config/load-config target-ctx)
            resp (global-client/request!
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
        (pprint/pprint result)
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
        (pprint/pprint
         ((resolve-fn 'llm-context.global.systemd/install!) options))
        0)
      "uninstall-systemd"
      (do
        (when-let [unknown (second args)]
          (throw (ex-info (str "Unknown service uninstall-systemd option: " unknown)
                          {:exit-code 2})))
        (pprint/pprint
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
      (let [mode (effective-mode cli-context (config/load-config cli-context))]
        (if (= :global mode)
          (do
            (print-global-start!
             (global-client/ensure-running!
              (global-request-opts cli-context {:no-autostart? false})))
            0)
          (let [result ((resolve-fn 'llm-context.service.daemon/start!)
                        cli-context)]
            (println (format "service %s (pid %d); log: %s"
                             (name (:status result)) (:pid result)
                             (:log-path result)))
            0)))
      "restart"
      (let [mode (effective-mode cli-context (config/load-config cli-context))]
        (if (= :global mode)
          (do
            (global-client/stop!)
            (print-global-start!
             (global-client/ensure-running!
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
      (let [mode (effective-mode cli-context (config/load-config cli-context))]
        (if (= :global mode)
          (let [unknown (first (remove #{"--all"} (next args)))
                _ (when unknown
                    (throw (ex-info (str "Unknown service status option: " unknown)
                                    {:exit-code 2})))
                all? (boolean (some #{"--all"} (next args)))
                response (if-let [req-fn *in-process-global-request*]
                           (req-fn nil {:op :service-status :all? all?}
                                   {:ensure-running? false})
                           (global-client/request!
                            nil {:op :service-status :all? all?}
                            {:ensure-running? false}))]
            (cond
              (nil? response) (do (println "not running") 0)
              (:ok response) (do (pprint/pprint (:value response)) 0)
              :else (do
                      (binding [*out* *err*]
                        (println (str (name (or (:type response) :service/error))
                                      ": " (:error response))))
                      1)))
          (let [response (service-client/request cli-context
                                                 {:op :semantic-status})]
            (cond
              (nil? response) (do (println "not running") 0)
              (:ok response) (do (pprint/pprint (:value response)) 0)
              :else (do
                      (binding [*out* *err*]
                        (println (str (name (or (:type response) :service/error))
                                      ": " (:error response))))
                      1)))))
      "stop"
      (let [mode (effective-mode cli-context (config/load-config cli-context))
            response (if (= :global mode)
                       (global-client/stop!)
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
             (= :local (effective-mode context (try (config/load-config context)
                                                    (catch Throwable _ (config/defaults))))))
    (when-let [snapshot (health/read-snapshot context)]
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
          context (when needs-project? (project/context (resolve-project-path project)))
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
