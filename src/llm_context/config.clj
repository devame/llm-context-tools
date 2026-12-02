(ns llm-context.config
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [llm-context.accelerator :as accelerator]
            [llm-context.intent :as intent]
            [llm-context.model-packages :as model-packages]
            [llm-context.source-role :as source-role])
  (:import [java.io PushbackReader]
           [java.nio.file FileAlreadyExistsException Files LinkOption OpenOption Path
            Paths StandardOpenOption]
           [java.nio.file.attribute BasicFileAttributes]
           [java.util.concurrent ConcurrentHashMap]))

(def default-resource "llm_context/default-config.edn")

(def ^:private semantic-modes #{:background :disabled})
(def ^:private service-modes #{:global :local})
(def ^:private semantic-ingestion-profiles #{:steady :cold :auto})

(defn- non-blank-string? [value]
  (and (string? value) (not (str/blank? value))))

(defn- valid-repo-id? [value]
  (and (non-blank-string? value)
       (boolean (re-matches #"[A-Za-z0-9._-]+" value))))

(defn- positive-number? [value]
  (and (number? value) (pos? value)))

(defn- valid-source-role-override? [value]
  (and (map? value)
       (= #{:role :pattern} (set (keys value)))
       (contains? source-role/roles (:role value))
       (non-blank-string? (:pattern value))))

(defn deep-merge
  "Recursively merge configuration maps; user scalars and collections replace
  defaults rather than being concatenated implicitly."
  [& maps]
  (apply merge-with
         (fn [left right]
           (if (and (map? left) (map? right))
             (deep-merge left right)
             right))
         maps))

(defn read-edn [source]
  (with-open [reader (PushbackReader. (io/reader source))]
    (edn/read {:eof nil} reader)))

(def ^:private cached-defaults
  (delay (read-edn (io/resource default-resource))))

(defn defaults []
  @cached-defaults)

(def ^:private empty-link-options (make-array LinkOption 0))
(def ^:private ^ConcurrentHashMap loaded-config-cache (ConcurrentHashMap.))
(def ^:private max-config-cache-entries 64)
(def ^:private racy-mtime-window-ms 1500)

(defn- file-stamp [^Path path]
  (when (and path (Files/exists path empty-link-options))
    (try
      (let [attrs (Files/readAttributes path BasicFileAttributes empty-link-options)
            mtime (.lastModifiedTime attrs)]
        {:key [(.toInstant mtime) (.size attrs)]
         :mtime-ms (.toMillis mtime)})
      (catch Throwable _ nil))))

(defn- non-neg-int? [value]
  (and (integer? value) (not (neg? value))))

(defn- non-blank-vec? [value]
  (and (vector? value) (every? non-blank-string? value)))

(defn- non-empty-command? [value]
  (and (vector? value) (seq value) (every? non-blank-string? value)))

(defn- optional-non-blank? [value]
  (or (nil? value) (non-blank-string? value)))

(defn- matches-pattern? [re]
  (fn [value]
    (and (non-blank-string? value) (boolean (re-matches re value)))))

(defn- collect-path-errors [root rules]
  (keep (fn [[path pred msg]]
          (let [v (if (vector? path) (get-in root path) (get root path))]
            (when-not (pred v) msg)))
        rules))

(defn- field-rules [prefix specs]
  (mapv (fn [[k pred suffix]]
          [k pred (str prefix "/:" (name k) " " suffix)])
        specs))

(defn- common-next-plaid-rules [prefix index-name-msg]
  (field-rules
   prefix
   [[:enabled boolean? "must be true or false"]
    [:next-plaid-command non-empty-command? "must be a non-empty command vector"]
    [:model non-blank-string? "must be a non-blank string"]
    [:model-revision (matches-pattern? #"[0-9a-f]{40}") "must be a 40-character commit hash"]
    [:model-path optional-non-blank? "must be nil or a non-blank path"]
    [:accelerator #(contains? accelerator/accelerators %) "must be :auto, :cpu, or :cuda"]
    [:quantization #(contains? accelerator/quantizations %) "must be :auto, :int8, or :fp32"]
    [:cuda-library-paths non-blank-vec? "must be a vector of paths"]
    [:next-plaid-version (matches-pattern? #"\d+\.\d+\.\d+") "must be a semantic version"]
    [:index-path non-blank-string? "must be a non-blank path"]
    [:index-name (matches-pattern? #"[A-Za-z0-9_-]+") index-name-msg]
    [:startup-timeout-ms pos-int? "must be a positive integer"]
    [:query-timeout-ms pos-int? "must be a positive integer"]
    [:health-timeout-ms pos-int? "must be a positive integer"]
    [:update-timeout-ms pos-int? "must be a positive integer"]
    [:encoding-sessions pos-int? "must be a positive integer"]
    [:encoding-batch-size pos-int? "must be a positive integer"]
    [:cuda-encoding-sessions pos-int? "must be a positive integer"]
    [:cuda-encoding-batch-size pos-int? "must be a positive integer"]]))

(defn- next-plaid-section-errors [section prefix index-name-msg extra-specs]
  (when-let [section-errs
             (seq (concat
                   (when-not (map? section) [(str prefix " must be a map")])
                   (collect-path-errors
                    section (common-next-plaid-rules prefix index-name-msg))
                   (when (and (= :cuda (:accelerator section))
                              (= :int8 (:quantization section)))
                     [(str prefix " CUDA cannot use :int8 quantization")])
                   (collect-path-errors section (field-rules prefix extra-specs))))]
    section-errs))

(defn- validation-errors [config]
  (let [lateon (get-in config [:semantic :lateon-code])
        cold-ingestion (:cold-ingestion lateon)
        router (get-in config [:context :query-router])
        reranker (get-in config [:context :candidate-reranker])]
    (vec
     (concat
      (when-not (map? config)
        ["configuration must be an EDN map"])
      (collect-path-errors
       config
       [[[:analysis :include] #(and (vector? %) (every? string? %))
         ":analysis/:include must be a vector of paths"]
        [[:analysis :exclude] #(and (vector? %) (every? string? %))
         ":analysis/:exclude must be a vector of paths"]
        [[:analysis :max-file-bytes] pos-int?
         ":analysis/:max-file-bytes must be a positive integer"]
        [[:analysis :resumable-staging] boolean?
         ":analysis/:resumable-staging must be true or false"]
        [[:analysis :staging-directory] non-blank-string?
         ":analysis/:staging-directory must be a non-blank path"]
        [[:analysis :maximum-staging-generation-bytes] pos-int?
         ":analysis/:maximum-staging-generation-bytes must be a positive integer"]
        [[:store :path] string? ":store/:path must be a path string"]
        [[:store :max-transaction-weight] pos-int?
         ":store/:max-transaction-weight must be a positive integer"]
        [[:store :minimum-free-space-bytes] non-neg-int?
         ":store/:minimum-free-space-bytes must be a non-negative integer"]
        [[:store :maximum-operation-growth-bytes] pos-int?
         ":store/:maximum-operation-growth-bytes must be a positive integer"]
        [[:store :storage-sample-interval-ms] pos-int?
         ":store/:storage-sample-interval-ms must be a positive integer"]
        [[:store :free-space-probe-path] optional-non-blank?
         ":store/:free-space-probe-path must be nil or a non-blank path"]
        [[:service :mode] #(contains? service-modes %)
         ":service/:mode must be :global or :local"]
        [[:service :repo-id] #(or (nil? %) (valid-repo-id? %))
         ":service/:repo-id must be nil or match [A-Za-z0-9._-]+"]
        [[:global] map? ":global must be a map"]
        [[:global :base-ref] #(or (= :auto %) (non-blank-string? %))
         ":global/:base-ref must be :auto or a non-blank string"]
        [[:global :overlay-max-files] pos-int?
         ":global/:overlay-max-files must be a positive integer"]
        [[:global :overlay-ttl-days] pos-int?
         ":global/:overlay-ttl-days must be a positive integer"]
        [[:global :keep-bases] pos-int?
         ":global/:keep-bases must be a positive integer"]
        [[:global :gc-interval-ms] pos-int?
         ":global/:gc-interval-ms must be a positive integer"]
        [[:service :watch] boolean? ":service/:watch must be true or false"]
        [[:service :watch-initial] boolean?
         ":service/:watch-initial must be true or false"]
        [[:service :watch-debounce-ms] pos-int?
         ":service/:watch-debounce-ms must be a positive integer"]
        [[:service :request-threads] pos-int?
         ":service/:request-threads must be a positive integer"]
        [[:service :request-queue-capacity] pos-int?
         ":service/:request-queue-capacity must be a positive integer"]
        [[:service :log-max-bytes] pos-int?
         ":service/:log-max-bytes must be a positive integer"]
        [[:service :log-retained-files] non-neg-int?
         ":service/:log-retained-files must be a non-negative integer"]
        [[:context :default-max-tokens] pos-int?
         ":context/:default-max-tokens must be a positive integer"]
        [[:context :trace-depth] pos-int?
         ":context/:trace-depth must be a positive integer"]
        [[:context :trace-limit] pos-int?
         ":context/:trace-limit must be a positive integer"]
        [[:context :intent-source-preference] #(contains? source-role/preferences %)
         ":context/:intent-source-preference must be :auto, :production, :test, or :none"]
        [[:context :intent-seed-mode] #(contains? intent/seed-modes %)
         ":context/:intent-seed-mode must be :auto, :single, or :multi"]
        [[:context :intent-max-seeds] pos-int?
         ":context/:intent-max-seeds must be a positive integer"]
        [[:context :intent-rerank] boolean?
         ":context/:intent-rerank must be true or false"]
        [[:context :intent-candidate-count] pos-int?
         ":context/:intent-candidate-count must be a positive integer"]])
      (when-not (map? reranker) [":context/:candidate-reranker must be a map"])
      (collect-path-errors
       reranker
       (field-rules
        ":context/:candidate-reranker"
        [[:enabled boolean? "must be true or false"]
         [:blend-weight #(and (number? %) (<= 0.0 (double %) 1.0))
          "must be between 0.0 and 1.0"]
         [:candidate-count pos-int? "must be a positive integer"]
         [:query-timeout-ms pos-int? "must be a positive integer"]
         [:search-enabled boolean? "must be true or false"]
         [:search-candidate-count pos-int? "must be a positive integer"]
         [:search-timeout-ms pos-int? "must be a positive integer"]
         [:document-cache-size pos-int? "must be a positive integer"]]))
      (next-plaid-section-errors
       router ":context/:query-router"
       "must contain only letters, digits, underscore, or hyphen"
       [[:minimum-margin #(and (number? %) (not (neg? %)))
         "must be a non-negative number"]])
      (collect-path-errors
       config
       [[[:context :source-role-overrides]
         #(and (vector? %) (every? valid-source-role-override? %))
         ":context/:source-role-overrides must contain ordered {:role keyword :pattern glob} maps"]
        [[:semantic :providers] #(and (vector? %) (every? keyword? %))
         ":semantic/:providers must be a vector of keywords"]])
      (next-plaid-section-errors
       lateon ":semantic/:lateon-code"
       "must contain letters, digits, _ or -"
       [[:mode #(contains? semantic-modes %) "must be :background or :disabled"]
        [:nbits #(contains? #{2 4} %) "must be 2 or 4"]
        [:start-from-scratch nat-int? "must be non-negative"]
        [:document-version pos-int? "must be a positive integer"]
        [:max-document-bytes pos-int? "must be a positive integer"]
        [:chunk-overlap-lines nat-int? "must be a non-negative integer"]
        [:pool-factor pos-int? "must be a positive integer"]
        [:model-document-length pos-int? "must be a positive integer"]
        [:ingestion-profile #(contains? semantic-ingestion-profiles %)
         "must be :steady, :cold, or :auto"]
        [:update-batch-size pos-int? "must be a positive integer"]
        [:update-concurrency pos-int? "must be a positive integer"]
        [:cuda-update-concurrency pos-int? "must be a positive integer"]])
      (when-not (map? cold-ingestion)
        [":semantic/:lateon-code/:cold-ingestion must be a map"])
      (collect-path-errors
       cold-ingestion
       (field-rules
        ":semantic/:lateon-code/:cold-ingestion"
        [[:enabled boolean? "must be true or false"]
         [:backlog-threshold pos-int? "must be a positive integer"]
         [:exit-threshold pos-int? "must be a positive integer"]
         [:update-batch-size pos-int? "must be a positive integer"]
         [:update-concurrency pos-int? "must be a positive integer"]
         [:max-inflight-provider-documents pos-int? "must be a positive integer"]]))
      (when (and (pos-int? (:backlog-threshold cold-ingestion))
                 (pos-int? (:exit-threshold cold-ingestion))
                 (> (:exit-threshold cold-ingestion)
                    (:backlog-threshold cold-ingestion)))
        [":semantic/:lateon-code/:cold-ingestion/:exit-threshold must not exceed :backlog-threshold"])
      (when (and (pos-int? (:update-batch-size cold-ingestion))
                 (pos-int? (:max-inflight-provider-documents cold-ingestion))
                 (< (:max-inflight-provider-documents cold-ingestion)
                    (:update-batch-size cold-ingestion)))
        [":semantic/:lateon-code/:cold-ingestion/:max-inflight-provider-documents must hold at least one request"])
      (collect-path-errors
       lateon
       (field-rules
        ":semantic/:lateon-code"
        [[:backpressure-cooldown-ms pos-int? "must be a positive integer"]
         [:backpressure-recovery-successes pos-int? "must be a positive integer"]
         [:health-timeout-ms pos-int? "must be a positive integer"]
         [:startup-timeout-ms pos-int? "must be a positive integer"]
         [:update-timeout-ms pos-int? "must be a positive integer"]
         [:query-timeout-ms pos-int? "must be a positive integer"]
         [:candidate-count pos-int? "must be a positive integer"]
         [:n-ivf-probe pos-int? "must be a positive integer"]
         [:centroid-score-threshold #(or (nil? %) (positive-number? %))
          "must be nil or positive"]
         [:n-full-scores pos-int? "must be a positive integer"]
         [:lease-ms pos-int? "must be a positive integer"]
         [:visibility-timeout-ms pos-int? "must be a positive integer"]
         [:visibility-poll-ms pos-int? "must be a positive integer"]
         [:idle-poll-ms pos-int? "must be a positive integer"]
         [:retry-base-ms pos-int? "must be a positive integer"]
         [:retry-max-ms pos-int? "must be a positive integer"]
         [:max-attempts pos-int? "must be a positive integer"]]))
      (when (and (pos-int? (:retry-base-ms lateon))
                 (pos-int? (:retry-max-ms lateon))
                 (> (:retry-base-ms lateon) (:retry-max-ms lateon)))
        [":semantic/:lateon-code/:retry-base-ms must not exceed :retry-max-ms"])))))

(defn validate! [config]
  (when-let [errors (seq (validation-errors config))]
    (throw (ex-info (str "Invalid llm-context.edn: " (str/join "; " errors))
                    {:exit-code 2 :errors errors})))
  config)

(defn load-config
  "Load defaults, an optional verified installation model registry, and the
  optional project-local llm-context.edn file. Project configuration remains
  authoritative so a repository can deliberately select another verified
  model installation."
  [{:keys [^Path config-file]}]
  (let [cfg-str (some-> config-file str)
        reg-env (System/getenv "LLM_CONTEXT_MODEL_REGISTRY")
        reg-path (when (and reg-env (not (str/blank? reg-env)))
                   (try (Paths/get reg-env (make-array String 0))
                        (catch Throwable _ nil)))
        cfg-stamp (file-stamp config-file)
        reg-stamp (file-stamp reg-path)
        cache-key [cfg-str (:key cfg-stamp) reg-env (:key reg-stamp)]
        now (System/currentTimeMillis)
        cacheable? (and (or (nil? cfg-stamp)
                            (>= (- now (long (:mtime-ms cfg-stamp))) racy-mtime-window-ms))
                        (or (nil? reg-stamp)
                            (>= (- now (long (:mtime-ms reg-stamp))) racy-mtime-window-ms)))]
    (or (when cacheable? (.get loaded-config-cache cache-key))
        (let [user-config (when cfg-stamp
                            (read-edn (.toFile config-file)))
              registry (model-packages/read-registry reg-env)
              loaded (validate! (deep-merge (defaults)
                                            (model-packages/config-overlay registry)
                                            (or user-config {})))]
          (when cacheable?
            (when (> (.size loaded-config-cache) max-config-cache-entries)
              (.clear loaded-config-cache))
            (.put loaded-config-cache cache-key loaded))
          loaded))))

(defn init!
  "Create the canonical project configuration without overwriting user data."
  [{:keys [^Path config-file]}]
  (try
    (Files/writeString config-file
                       (str (slurp (io/resource default-resource)) "\n")
                       (into-array OpenOption [StandardOpenOption/CREATE_NEW
                                               StandardOpenOption/WRITE]))
    config-file
    (catch FileAlreadyExistsException _
      (throw (ex-info (str "Configuration already exists: " config-file)
                      {:exit-code 2 :path (str config-file)})))))
