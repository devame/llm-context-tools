(ns llm-context.runtime.doctor
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [llm-context.accelerator :as accelerator]
            [llm-context.analysis.clj-kondo :as clj-kondo]
            [llm-context.analysis.janet :as janet]
            [llm-context.dependencies :as dependencies]
            [llm-context.global.client :as global-client]
            [llm-context.global.git :as global-git]
            [llm-context.global.paths :as global-paths]
            [llm-context.global.repo :as global-repo]
            [llm-context.global.semantic-pool :as semantic-pool]
            [llm-context.parser.jtreesitter :as jtreesitter]
            [llm-context.parser.provider :as parser]
            [llm-context.semantic.reconcile :as semantic-reconcile]
            [llm-context.semantic.runtime :as semantic-runtime])
  (:import [java.nio.file Files LinkOption Path]))

(def minimum-java-feature (dependencies/value [:toolchain :minimum-java-feature]))

(defn java-feature
  ([] (.feature (Runtime/version)))
  ([version]
   (let [parts (str/split (str version) #"\.")
         major (if (= "1" (first parts)) (second parts) (first parts))]
     (Long/parseLong (re-find #"\d+" major)))))

(defn- check-provider [config project data-dir]
  (let [enabled? (semantic-reconcile/enabled? config)
        settings (get-in config [:semantic :lateon-code])
        exe (when enabled? (semantic-runtime/find-executable (first (:next-plaid-command settings))))
        onnx (when exe (semantic-runtime/onnx-runtime-path exe))
        model-dir (when enabled? (semantic-runtime/model-path (assoc project :state-dir data-dir) settings))
        entry (dependencies/value [:roles :semantic-retriever :entrypoint])
        model-ok? (boolean (and model-dir
                                (Files/isRegularFile (.resolve ^Path model-dir ^String entry)
                                                     (make-array LinkOption 0))))
        sel (when (and enabled? exe model-ok?)
              (try (accelerator/resolve-runtime settings exe model-dir)
                   (catch Throwable e {:error e})))]
    [{:check :next-plaid-api :required? enabled? :ok? (or (not enabled?) (some? exe))
      :detail (if-not enabled? "provider disabled"
                (or (some-> exe str (str " (requires " (dependencies/value [:semantic :next-plaid :version]) ")"))
                    (str (first (:next-plaid-command settings)) " not found")))}
     {:check :onnx-runtime :required? enabled? :ok? (or (not enabled?) (some? onnx))
      :detail (if-not enabled? "provider disabled"
                (or (some-> onnx str (str " (requires " (dependencies/value [:semantic :onnx-runtime :version]) ")"))
                    "ONNX Runtime shared library not found beside next-plaid-api"))}
     {:check :semantic-model :required? enabled? :ok? (or (not enabled?) model-ok?)
      :detail (if-not enabled? "provider disabled"
                (if model-ok? (str model-dir) (str "missing " entry " below " model-dir)))}
     {:check :semantic-accelerator :required? enabled?
      :warning? (and sel (seq (:fallback-reasons sel)))
      :ok? (or (not enabled?) (and sel (nil? (:error sel))))
      :detail (cond (not enabled?) "provider disabled"
                    (nil? exe) "NextPlaid executable unavailable"
                    (not model-ok?) "model path unavailable"
                    (:error sel) (.getMessage ^Throwable (:error sel))
                    :else (accelerator/describe sel))}]))

(defn check
  "Return structured read-only runtime checks."
  ([project config] (check project config {}))
  ([project config _opts]
   (let [runtime-dir (global-paths/runtime-dir)
         data-dir (global-paths/data-dir)
         java (java-feature)
         lateon-enabled? (semantic-reconcile/enabled? config)
         grammar-project (assoc project :state-dir data-dir)
         probe (global-client/probe {:runtime-dir (str runtime-dir)})
         socket-str (str (global-paths/socket-path runtime-dir))
         daemon-running? (= :ready (:status probe))
         daemon-status (when daemon-running?
                         (let [resp (global-client/request! nil {:op :service-status}
                                                            {:runtime-dir (str runtime-dir) :ensure-running? false})]
                           (when (:ok resp) (:value resp))))
         sidecar (:sidecar daemon-status)
         vram (or (:vram sidecar) (semantic-pool/query-gpu-vram))
         repo-info (global-git/resolve-repo-id (:root-str project)
                                               (or (get-in project [:options :repo-id])
                                                   (get-in config [:service :repo-id])))
         repo-meta (global-repo/read-edn-safe (global-paths/repo-meta-path data-dir (:repo-id repo-info)))
         matched-base (global-git/select-best-base (:root-str project) (:base-shas repo-meta) config)
         delta (when matched-base (global-git/workspace-delta (:root-str project) (:base-sha matched-base) config))]
     (vec
      (concat
       [{:check :java :required? true :ok? (>= java minimum-java-feature)
         :detail (str "JDK " java " (requires " minimum-java-feature "+)")}
        {:check :project-writable :required? true :ok? (Files/isWritable ^Path (:root project))
         :detail (:root-str project)}
        {:check :clj-kondo :required? true :ok? true :detail (str "embedded " clj-kondo/analyzer-version)}
        (let [r (io/resource janet/catalog-resource)]
          {:check :janet-catalog :required? true :ok? (some? r)
           :detail (if r (str "Janet " janet/catalog-version) (str "missing " janet/catalog-resource))})
        (try
          (with-open [p (jtreesitter/open grammar-project)]
            (parser/parse-source p :language/janet "(def x 1)"))
          {:check :janet-grammar :required? true :ok? true :detail "packaged Tree-sitter Janet grammar"}
          (catch Throwable e {:check :janet-grammar :required? true :ok? false :detail (.getMessage e)}))]
       (check-provider config project data-dir)
       [{:check :global-daemon :required? false :warning? (= :version-mismatch (:status probe))
         :ok? (not= :version-mismatch (:status probe))
         :detail (case (:status probe)
                   :ready (str "running (pid " (get-in probe [:descriptor :pid]) "); socket: " socket-str)
                   :version-mismatch (str "version-mismatch at " socket-str "; next CLI command restarts it")
                   (str "autostart-ready; socket: " socket-str))}
        {:check :global-repo :required? false :ok? true
         :detail (str "repo-id " (:repo-id repo-info) " (" (name (:source repo-info)) ")"
                      "; base-sha " (or (:base-sha matched-base) "unindexed")
                      "; overlay-files " (or (:changed-count delta) 0))}
        {:check :shared-sidecar :required? false
         :ok? (or (not lateon-enabled?) (not daemon-running?)
                  (contains? #{:ready :starting :disabled} (:status sidecar)))
         :detail (cond (not lateon-enabled?) "disabled"
                       daemon-running? (str (name (or (:status sidecar) :unknown))
                                            (when-let [pid (:pid sidecar)] (str " (pid " pid ")"))
                                            (when-let [inf (:inference sidecar)] (str "; " (accelerator/describe inf)))
                                            (when vram (str "; VRAM " (:used-mib vram) "/" (:total-mib vram) " MiB")))
                       :else (str "autostart-ready"
                                  (when vram (str "; GPU VRAM " (:used-mib vram) "/" (:total-mib vram) " MiB"))))}])))))

(defn healthy? [checks]
  (every? #(or (not (:required? %)) (:ok? %)) checks))

(defn print-report [checks]
  (doseq [{:keys [check required? ok? warning? detail]} checks]
    (println (format "%-5s %-20s %s%s"
                     (cond ok? (if warning? "warn" "ok") :else "fail")
                     (name check) detail (if required? "" " (optional)")))))
