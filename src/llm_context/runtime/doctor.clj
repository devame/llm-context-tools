(ns llm-context.runtime.doctor
  (:require [clojure.string :as str]
            [llm-context.accelerator :as accelerator]
            [clojure.java.io :as io]
            [llm-context.analysis.clj-kondo :as clj-kondo]
            [llm-context.analysis.janet :as janet]
            [llm-context.dependencies :as dependencies]
            [llm-context.global.client :as global-client]
            [llm-context.global.git :as global-git]
            [llm-context.global.paths :as global-paths]
            [llm-context.global.repo :as global-repo]
            [llm-context.global.semantic-pool :as semantic-pool]
            [llm-context.intent.router :as intent-router]
            [llm-context.parser.jtreesitter :as jtreesitter]
            [llm-context.parser.provider :as parser]
            [llm-context.semantic.artifacts :as artifacts]
            [llm-context.semantic.reconcile :as semantic-reconcile]
            [llm-context.semantic.runtime :as semantic-runtime]
            [llm-context.storage :as storage])
  (:import [java.nio.file Files Path]))

(def minimum-java-feature
  (dependencies/value [:toolchain :minimum-java-feature]))

(defn java-feature
  ([] (.feature (Runtime/version)))
  ([version]
   (let [parts (str/split (str version) #"\.")
         major (if (= "1" (first parts)) (second parts) (first parts))]
     (Long/parseLong (re-find #"\d+" major)))))

(defn- verify-model-check
  [check-key enabled? disabled-detail model-path revision verification]
  (let [ok? (and model-path
                 (empty? (:missing verification))
                 (empty? (:mismatched verification)))]
    {:ok? ok?
     :check
     {:check check-key
      :required? (boolean enabled?)
      :ok? (or (not enabled?) ok?)
      :detail
      (cond
        (not enabled?) disabled-detail
        ok? (str model-path " @ " (subs revision 0 12))
        (seq (:missing verification))
        (str "missing " (str/join ", " (:missing verification))
             " below " model-path)
        :else
        (str "checksum mismatch: "
             (str/join ", " (:mismatched verification))))}}))

(defn- common-runtime-checks
  [project config {:keys [verify-checksums? storage-project storage-config
                           grammar-project]}]
  (let [java (java-feature)
        java-check {:check :java
                    :required? true
                    :ok? (>= java minimum-java-feature)
                    :detail (str "JDK " java " (requires " minimum-java-feature "+)")}
        writable-check {:check :project-writable
                        :required? true
                        :ok? (Files/isWritable ^Path (:root project))
                        :detail (:root-str project)}
        storage-check
        (try
          (let [{:keys [safe? usable-bytes minimum-free-space-bytes probe-path]}
                (storage/status storage-project storage-config)]
            {:check :storage-capacity :required? true :ok? safe?
             :detail
             (format "%.1f GiB usable at %s; %.1f GiB reserve required"
                     (storage/gibibytes usable-bytes) probe-path
                     (storage/gibibytes minimum-free-space-bytes))})
          (catch Throwable error
            {:check :storage-capacity :required? true :ok? false
             :detail (.getMessage error)}))
        clj-kondo-check
        {:check :clj-kondo :required? true :ok? true
         :detail (str "embedded " clj-kondo/analyzer-version)}
        janet-catalog-check
        (let [resource (io/resource janet/catalog-resource)]
          {:check :janet-catalog :required? true :ok? (some? resource)
           :detail (if resource
                     (str "Janet " janet/catalog-version)
                     (str "missing " janet/catalog-resource))})
        janet-grammar-check
        (try
          (with-open [provider (jtreesitter/open grammar-project)]
            (parser/parse-source provider :language/janet "(def x 1)"))
          {:check :janet-grammar :required? true :ok? true
           :detail "packaged Tree-sitter Janet grammar"}
          (catch Throwable error
            {:check :janet-grammar :required? true :ok? false
             :detail (.getMessage error)}))
        lateon-enabled? (semantic-reconcile/enabled? config)
        lateon-settings (get-in config [:semantic :lateon-code])
        executable (when lateon-enabled?
                     (semantic-runtime/find-executable
                      (first (:next-plaid-command lateon-settings))))
        runtime-check
        {:check :next-plaid-api
         :required? lateon-enabled?
         :ok? (or (not lateon-enabled?) (some? executable))
         :detail
         (cond
           (not lateon-enabled?) "provider disabled"
           executable
           (str executable " (requires " artifacts/next-plaid-version ")")
           :else
           (str (first (:next-plaid-command lateon-settings)) " not found"))}
        onnx-path (when executable
                    (semantic-runtime/onnx-runtime-path executable))
        onnx-check
        {:check :onnx-runtime
         :required? lateon-enabled?
         :ok? (or (not lateon-enabled?) (some? onnx-path))
         :detail
         (cond
           (not lateon-enabled?) "provider disabled"
           onnx-path
           (str onnx-path " (requires " artifacts/onnx-runtime-version ")")
           :else "library not found beside next-plaid-api")}
        model-path (when lateon-enabled?
                     (semantic-runtime/model-path project lateon-settings))
        model-verification
        (when model-path
          (artifacts/verify-model model-path {:verify-checksums? verify-checksums?}))
        {model-ok? :ok? model-check :check}
        (verify-model-check
         :lateon-model lateon-enabled? "provider disabled"
         model-path artifacts/model-revision model-verification)
        selection
        (when (and lateon-enabled? executable model-path)
          (try
            (accelerator/resolve-runtime lateon-settings executable model-path)
            (catch clojure.lang.ExceptionInfo error
              {:error error})))
        accelerator-check
        {:check :semantic-accelerator
         :required? lateon-enabled?
         :warning? (and selection (seq (:fallback-reasons selection)))
         :ok? (or (not lateon-enabled?)
                  (and selection (nil? (:error selection))))
         :detail
         (cond
           (not lateon-enabled?) "provider disabled"
           (nil? executable) "NextPlaid executable unavailable"
           (nil? model-path) "model path unavailable"
           (:error selection) (.getMessage ^Throwable (:error selection))
           :else (accelerator/describe selection))}
        cuda-host-check
        (let [cuda-requested? (contains? #{:auto :cuda}
                                         (:accelerator lateon-settings))
              cached-host (or (get-in selection [:cuda-readiness :host])
                              (some-> (:error selection) ex-data :readiness :host))
              host (when (and lateon-enabled? cuda-requested?)
                     (or cached-host
                         (accelerator/cuda-host-readiness lateon-settings executable)))]
          {:check :cuda-host
           :required? false
           :warning? (and host (not (:ready? host)))
           :ok? true
           :detail
           (cond
             (not lateon-enabled?) "provider disabled"
             (not cuda-requested?) "CUDA not requested; configured for CPU"
             :else (accelerator/describe-host host))})
        router-settings (get-in config [:context :query-router])
        router-enabled? (:enabled router-settings)
        reranker-enabled? (get-in config [:context :candidate-reranker :enabled])
        advisory-enabled? (or router-enabled? reranker-enabled?)
        router-model-path (when advisory-enabled?
                            (semantic-runtime/model-path project router-settings))
        router-verification
        (when router-model-path
          (artifacts/verify-query-router-model
           router-model-path {:verify-checksums? verify-checksums?}))
        {router-model-ok? :ok? router-model-check :check}
        (verify-model-check
         :query-router-model advisory-enabled? "router and reranker disabled"
         router-model-path artifacts/query-router-model-revision router-verification)]
    {:prefix-checks [java-check writable-check storage-check
                     clj-kondo-check janet-catalog-check janet-grammar-check]
     :provider-checks [runtime-check onnx-check model-check
                       accelerator-check cuda-host-check router-model-check]
     :lateon-enabled? lateon-enabled?
     :executable executable
     :onnx-path onnx-path
     :model-ok? model-ok?
     :router-enabled? router-enabled?
     :reranker-enabled? reranker-enabled?
     :advisory-enabled? advisory-enabled?
     :router-model-ok? router-model-ok?}))

(defn- check-global
  "Return structured runtime checks for global multi-worktree daemon mode."
  [project config {:keys [verify-checksums?]}]
  (let [runtime-dir (global-paths/runtime-dir)
        data-dir (global-paths/data-dir)
        {:keys [prefix-checks provider-checks lateon-enabled?]}
        (common-runtime-checks
         project config
         {:verify-checksums? verify-checksums?
          :storage-project {:root data-dir}
          :storage-config (assoc-in config [:store :path] (str data-dir))
          :grammar-project (assoc project :state-dir data-dir)})
        probe (global-client/probe {:runtime-dir (str runtime-dir)})
        socket-str (str (global-paths/socket-path runtime-dir))
        daemon-running? (= :ready (:status probe))
        daemon-status (when daemon-running?
                        (let [resp (global-client/request!
                                    nil {:op :service-status}
                                    {:runtime-dir (str runtime-dir) :ensure-running? false})]
                          (when (:ok resp) (:value resp))))
        global-daemon-check
        {:check :global-daemon
         :required? false
         :warning? (= :version-mismatch (:status probe))
         :ok? (not= :version-mismatch (:status probe))
         :detail
         (case (:status probe)
           :ready (str "running (pid " (get-in probe [:descriptor :pid]) "); socket: " socket-str)
           :version-mismatch (str "version-mismatch at " socket-str "; next CLI command restarts it")
           (str "autostart-ready; socket: " socket-str))}
        repo-info (global-git/resolve-repo-id
                   (:root-str project)
                   (or (get-in project [:options :repo-id])
                       (get-in config [:service :repo-id])))
        repo-meta (global-repo/read-edn-safe
                   (global-paths/repo-meta-path data-dir (:repo-id repo-info)))
        matched-base (global-git/select-best-base (:root-str project) (:base-shas repo-meta) config)
        delta (when matched-base
                (global-git/workspace-delta (:root-str project) (:base-sha matched-base) config))
        global-repo-check
        {:check :global-repo
         :required? false
         :ok? true
         :detail (str "repo-id " (:repo-id repo-info)
                      " (" (name (:source repo-info)) ")"
                      "; base-sha " (or (:base-sha matched-base) "unindexed")
                      "; overlay-files " (or (:changed-count delta) 0))}
        sidecar (:sidecar daemon-status)
        vram (or (:vram sidecar) (semantic-pool/query-gpu-vram))
        shared-sidecar-check
        {:check :shared-sidecar
         :required? false
         :ok? (or (not lateon-enabled?)
                  (not daemon-running?)
                  (contains? #{:ready :starting :disabled} (:status sidecar)))
         :detail
         (cond
           (not lateon-enabled?) "disabled"
           daemon-running?
           (str (name (or (:status sidecar) :unknown))
                (when-let [pid (:pid sidecar)] (str " (pid " pid ")"))
                (when-let [inf (:inference sidecar)]
                  (str "; " (accelerator/describe inf)))
                (when vram
                  (str "; VRAM " (:used-mib vram) "/" (:total-mib vram) " MiB")))
           :else
           (str "autostart-ready"
                (when vram
                  (str "; GPU VRAM " (:used-mib vram) "/" (:total-mib vram) " MiB"))))}]
    (vec (concat prefix-checks
                 provider-checks
                 [global-daemon-check global-repo-check shared-sidecar-check]))))

(defn check
  "Return structured runtime checks. Optional semantic providers are reported
  without making exact graph analysis unavailable."
  ([project config]
   (check project config {}))
  ([project config opts]
   (check-global project config opts)))

(defn healthy? [checks]
  (every? #(or (not (:required? %)) (:ok? %)) checks))

(defn print-report [checks]
  (doseq [{:keys [check required? ok? warning? detail]} checks]
    (println (format "%-5s %-20s %s%s"
                     (cond ok? (if warning? "warn" "ok")
                           :else "fail")
                     (name check)
                     detail
                     (if required? "" " (optional)")))))
