(ns llm-context.global.repo
  "Global repository registry, single-flight base snapshot management, and
  asynchronous base promotion."
  (:require [clojure.edn :as edn]
            [datalevin.core :as d]
            [llm-context.analysis.full :as full]
            [llm-context.global.git :as git]
            [llm-context.global.paths :as paths]
            [llm-context.semantic.reconcile :as semantic-reconcile]
            [llm-context.semantic.state :as semantic-state]
            [llm-context.store :as store]
            [llm-context.util.fs :as fs])
  (:import [java.io Closeable]
           [java.nio.file Files LinkOption Path Paths StandardOpenOption]
           [java.util.concurrent Executors ThreadFactory]))

(def ^:private no-follow-links fs/no-follow)
(def ^:private delete-tree! fs/delete-tree!)
(def ^:private move-replacing! fs/move-replacing!)

(defn write-edn-atomic! [^Path target value]
  (let [parent (.getParent target)]
    (paths/ensure-dir-0700! parent)
    (let [tmp (Files/createTempFile parent ".tmp-" ".edn"
                                    (make-array java.nio.file.attribute.FileAttribute 0))]
      (try
        (Files/writeString tmp (str (pr-str value) "\n")
                           (into-array java.nio.file.OpenOption
                                       [StandardOpenOption/TRUNCATE_EXISTING
                                        StandardOpenOption/WRITE]))
        (paths/secure-perms! tmp "rw-------")
        (move-replacing! tmp target)
        (paths/secure-perms! target "rw-------")
        target
        (finally
          (Files/deleteIfExists tmp))))))

(defn read-edn-safe [^Path path]
  (when (Files/isRegularFile path (make-array LinkOption 0))
    (try
      (edn/read-string (Files/readString path))
      (catch Throwable _ nil))))

(defn create-registry
  ([^Path data-dir] (create-registry data-dir nil))
  ([^Path data-dir ^Path runtime-dir]
   (paths/ensure-dir-0700! (paths/repos-dir data-dir))
   (let [thread-n (atom 0)
         factory (reify ThreadFactory
                   (newThread [_ r]
                     (doto (Thread. r (str "llm-context-promote-" (swap! thread-n inc)))
                       (.setDaemon true))))]
     {:data-dir data-dir
      :runtime-dir runtime-dir
      :repos (atom {})
      :promotions (atom #{})
      :promotion-executor (Executors/newFixedThreadPool 2 factory)})))

(defn- close-handle-safely! [handle]
  (when handle
    (locking (:semantic-lock handle)
      (locking (:graph handle)
        (when (compare-and-set! (:closed? handle) false true)
          (try
            (.close ^Closeable (:graph handle))
            (catch Throwable _)))))))

(defn shutdown-registry! [{:keys [repos promotion-executor]}]
  (when promotion-executor
    (.shutdownNow ^java.util.concurrent.ExecutorService promotion-executor))
  (doseq [[_ repo-entry] @repos]
    (let [handles (locking (:bases repo-entry)
                    (let [vals-vec (vec (vals @(:bases repo-entry)))]
                      (reset! (:bases repo-entry) {})
                      vals-vec))]
      (doseq [base-handle handles]
        (close-handle-safely! base-handle))))
  (reset! repos {}))

(defn- get-or-create-repo-entry! [registry {:keys [repo-id] :as repo-info}]
  (let [repos (:repos registry)]
    (or (get @repos repo-id)
        (locking repos
          (or (get @repos repo-id)
              (let [entry {:repo-id repo-id
                           :repo-info (atom repo-info)
                           :writer-lock (Object.)
                           :bases (atom {})
                           :overlays (atom {})
                           :known-workspaces (atom #{})}]
                (swap! repos assoc repo-id entry)
                entry))))))

(defn record-workspace! [repo-entry workspace-root]
  (swap! (:known-workspaces repo-entry) conj (str (paths/canonical-path workspace-root))))

(defn base-config
  "Build a config pointing store, staging, and semantic index to global paths."
  [data-dir repo-id base-sha settings]
  (let [doc-ver (get-in settings [:semantic :lateon-code :document-version] 5)]
    (-> settings
        (assoc-in [:store :path] (str (paths/base-db-dir data-dir repo-id base-sha)))
        (assoc-in [:analysis :staging-directory]
                  (str (.resolve (paths/base-state-dir data-dir repo-id base-sha)
                                 "analysis-staging")))
        (assoc-in [:semantic :lateon-code :index-path]
                  (str (paths/shared-semantic-index-dir data-dir)))
        (assoc-in [:semantic :lateon-code :index-name]
                  (paths/base-index-name repo-id base-sha doc-ver)))))

(defn- make-source-reader [repo-entry base-sha fallback-root]
  (fn [relative-path]
    (if (= "working-tree" base-sha)
      (let [root (or (some (fn [ws]
                             (let [p (.resolve (paths/canonical-path ws) (str relative-path))]
                               (when (Files/isRegularFile p (make-array LinkOption 0))
                                 p)))
                           (cons fallback-root @(:known-workspaces repo-entry))))]
        (when root (Files/readAllBytes root)))
      (some (fn [ws]
              (when (Files/isDirectory (paths/canonical-path ws) (make-array LinkOption 0))
                (git/show-file-bytes ws base-sha relative-path)))
            (distinct (cons (str (paths/canonical-path fallback-root))
                            @(:known-workspaces repo-entry)))))))

(defn- make-source-batch-reader [repo-entry base-sha fallback-root]
  (fn [relative-paths]
    (let [rels (vec (distinct relative-paths))]
      (if (empty? rels)
        {}
        (if (= "working-tree" base-sha)
          (reduce (fn [m rel]
                    (let [p (some (fn [ws]
                                    (let [cand (.resolve (paths/canonical-path ws) (str rel))]
                                      (when (Files/isRegularFile cand no-follow-links)
                                        cand)))
                                  (cons fallback-root @(:known-workspaces repo-entry)))]
                      (if p
                        (assoc m rel (Files/readAllBytes p))
                        m)))
                  {}
                  rels)
          (or (some (fn [ws]
                      (when (Files/isDirectory (paths/canonical-path ws) no-follow-links)
                        (git/show-files-batch ws base-sha rels)))
                    (distinct (cons (str (paths/canonical-path fallback-root))
                                    @(:known-workspaces repo-entry))))
              {}))))))

(defn base-project-context
  ([data-dir repo-id base-sha source-root source-reader]
   (base-project-context data-dir repo-id base-sha source-root source-reader nil))
  ([data-dir repo-id base-sha source-root source-reader source-batch-reader]
   (let [root (paths/canonical-path source-root)
         state-dir (paths/base-state-dir data-dir repo-id base-sha)
         db-dir (paths/base-db-dir data-dir repo-id base-sha)]
     (paths/ensure-dir-0700! state-dir)
     (cond-> {:root root
              :root-str (str root)
              :state-dir state-dir
              :db-dir db-dir
              :config-file (.resolve root "llm-context.edn")
              :source-reader source-reader}
       source-batch-reader (assoc :source-batch-reader source-batch-reader)))))

(def ^:private ^java.util.concurrent.ConcurrentHashMap base-shas-cache
  (java.util.concurrent.ConcurrentHashMap.))

(def ^:private in-flight-base-builds
  (atom {}))

(defn invalidate-base-shas-cache!
  "Evict cached ready base SHAs for one repo or all repos."
  ([] (.clear base-shas-cache))
  ([data-dir repo-id]
   (when (and data-dir repo-id)
     (.remove base-shas-cache [(str data-dir) repo-id]))))

(defn- ready-base-shas-on-disk [data-dir repo-id]
  (let [bases-root (paths/bases-dir data-dir repo-id)]
    (if-not (Files/isDirectory bases-root no-follow-links)
      []
      (let [cache-key [(str data-dir) repo-id]
            building? (pos? (long (get @in-flight-base-builds cache-key 0)))
            dir-mtime (when-not building?
                        (try
                          (.toInstant
                           (.lastModifiedTime
                            (Files/readAttributes
                             bases-root
                             java.nio.file.attribute.BasicFileAttributes
                             no-follow-links)))
                          (catch Throwable _ nil)))
            cached (when-not building?
                     (.get base-shas-cache cache-key))]
        (if (and (not building?) cached dir-mtime (= dir-mtime (:mtime cached)))
          (:shas cached)
          (let [shas (with-open [stream (Files/list bases-root)]
                       (->> (iterator-seq (.iterator stream))
                            (filter #(Files/isDirectory ^Path % no-follow-links))
                            (keep (fn [^Path dir]
                                    (let [sha (str (.getFileName dir))
                                          db-dir (paths/base-db-dir data-dir repo-id sha)
                                          sem-meta (read-edn-safe
                                                    (paths/base-semantic-meta-path data-dir repo-id sha))]
                                      (when (and (Files/isDirectory db-dir no-follow-links)
                                                 (or (= :ready (:status sem-meta))
                                                     (Files/exists (.resolve db-dir "data.mdb")
                                                                   no-follow-links)))
                                        sha))))
                            sort
                            vec))]
            (when (and dir-mtime (not building?))
              (when (> (.size base-shas-cache) 256)
                (.clear base-shas-cache))
              (.put base-shas-cache cache-key {:mtime dir-mtime :shas shas}))
            shas))))))

(defn- update-repo-meta! [data-dir repo-id repo-info]
  (invalidate-base-shas-cache! data-dir repo-id)
  (let [meta-path (paths/repo-meta-path data-dir repo-id)
        existing (or (read-edn-safe meta-path) {})
        shas (ready-base-shas-on-disk data-dir repo-id)
        now (System/currentTimeMillis)
        updated (merge existing
                       (select-keys repo-info [:repo-id :source :canonical-name
                                               :remote-name :remote-url])
                       {:base-shas shas
                        :updated-at now})]
    (write-edn-atomic! meta-path updated)))

(defn- open-base-handle! [registry repo-entry base-sha workspace-root settings]
  (let [bases (:bases repo-entry)]
    (or (get @bases base-sha)
        (locking bases
          (or (get @bases base-sha)
              (let [data-dir (:data-dir registry)
                    repo-id (:repo-id repo-entry)
                    cfg (base-config data-dir repo-id base-sha settings)
                    reader (make-source-reader repo-entry base-sha workspace-root)
                    batch-reader (make-source-batch-reader repo-entry base-sha workspace-root)
                    proj (base-project-context data-dir repo-id base-sha workspace-root reader batch-reader)
                    graph (store/open proj cfg)]
                (when-not (= :ready (store/graph-state graph))
                  (.close ^Closeable graph)
                  (throw (ex-info (str "Global base snapshot is not ready: " base-sha)
                                  {:exit-code 1 :type :global-repo/base-not-ready
                                   :repo-id repo-id :base-sha base-sha})))
                (let [handle {:repo-id repo-id
                              :base-sha base-sha
                              :graph graph
                              :closed? (atom false)
                              :generation (atom 0)
                              :analysis-mutex (Object.)
                              :semantic-lock (Object.)
                              :config cfg
                              :project proj
                              :index-name (get-in cfg [:semantic :lateon-code :index-name])
                              :freshness-cache (atom nil)
                              :last-used (atom (System/currentTimeMillis))}]
                  (swap! bases assoc base-sha handle)
                  handle)))))))

(defn close-base-handle! [repo-entry base-sha]
  (let [bases (:bases repo-entry)
        handle (locking bases
                 (when-let [h (get @bases base-sha)]
                   (swap! bases dissoc base-sha)
                   h))]
    (close-handle-safely! handle)))

(defn build-base-snapshot!
  "Build or rebuild a base snapshot at target-sha under the per-repo writer lock."
  [registry repo-entry workspace-root target-sha settings {:keys [force-rebuild? progress-fn]}]
  (locking (:writer-lock repo-entry)
    (let [data-dir (:data-dir registry)
          repo-id (:repo-id repo-entry)
          build-key [(str data-dir) repo-id]
          existing-shas (ready-base-shas-on-disk data-dir repo-id)]
      (if (and (not force-rebuild?) (some #{target-sha} existing-shas))
        (open-base-handle! registry repo-entry target-sha workspace-root settings)
        (do
          ;; Close any existing warm handle before replacing files on disk.
          (close-base-handle! repo-entry target-sha)
          (swap! in-flight-base-builds update build-key (fnil inc 0))
          (invalidate-base-shas-cache! data-dir repo-id)
          (try
            (let [clean-git? (and (not= "working-tree" target-sha)
                                  (git/git-repo? workspace-root))
                  temp-tree (when clean-git?
                              (git/extract-tree-to-temp! workspace-root target-sha))
                  source-root (or temp-tree (paths/canonical-path workspace-root))
                  reader (when-not temp-tree
                           (make-source-reader repo-entry target-sha workspace-root))
                  batch-reader (when-not temp-tree
                                 (make-source-batch-reader repo-entry target-sha workspace-root))
                  proj (base-project-context data-dir repo-id target-sha source-root reader batch-reader)
                  cfg (base-config data-dir repo-id target-sha settings)]
              (try
                (when force-rebuild?
                  (delete-tree! (paths/base-db-dir data-dir repo-id target-sha))
                  (delete-tree! (.resolve (paths/base-state-dir data-dir repo-id target-sha)
                                          "analysis-staging")))
                (paths/ensure-dir-0700! (paths/base-dir data-dir repo-id target-sha))
                (paths/ensure-dir-0700! (paths/base-semantic-dir data-dir repo-id target-sha))
                (let [result (full/analyze! proj cfg progress-fn)]
                  (write-edn-atomic!
                   (paths/base-semantic-meta-path data-dir repo-id target-sha)
                   {:status :ready
                    :repo-id repo-id
                    :base-sha target-sha
                    :index-name (get-in cfg [:semantic :lateon-code :index-name])
                    :document-version (get-in cfg [:semantic :lateon-code :document-version] 5)
                    :created-at (System/currentTimeMillis)})
                  (update-repo-meta! data-dir repo-id @(:repo-info repo-entry))
                  {:handle (open-base-handle! registry repo-entry target-sha workspace-root settings)
                   :analysis-result result})
                (finally
                  (when temp-tree
                    (delete-tree! temp-tree)))))
            (finally
              (swap! in-flight-base-builds
                     (fn [m]
                       (let [n (dec (long (get m build-key 1)))]
                         (if (pos? n) (assoc m build-key n) (dissoc m build-key)))))
              (invalidate-base-shas-cache! data-dir repo-id))))))))

(defn resolve-base!
  "Resolve or build the base snapshot handle for workspace-root."
  ([registry workspace-root settings]
   (resolve-base! registry workspace-root settings {}))
  ([registry workspace-root settings {:keys [repo-id-override force-full? promote-base? progress-fn]}]
   (let [repo-info (git/resolve-repo-id workspace-root repo-id-override)
         repo-entry (get-or-create-repo-entry! registry repo-info)
         _ (reset! (:repo-info repo-entry) repo-info)
         _ (record-workspace! repo-entry workspace-root)
         data-dir (:data-dir registry)
         repo-id (:repo-id repo-info)
         base-ref (get-in settings [:global :base-ref] :auto)]
     (cond
       (or force-full? promote-base?)
       (let [target-sha (git/resolve-target-base-sha workspace-root base-ref)
             built (build-base-snapshot!
                    registry repo-entry workspace-root target-sha settings
                    {:force-rebuild? (boolean force-full?)
                     :progress-fn progress-fn})]
         {:repo-entry repo-entry
          :repo-info repo-info
          :base-handle (or (:handle built) built)
          :analysis-result (:analysis-result built)})

       :else
       (let [disk-shas (ready-base-shas-on-disk data-dir repo-id)
             match (git/select-best-base workspace-root disk-shas settings)]
         (if match
           (let [handle (open-base-handle! registry repo-entry (:base-sha match)
                                           workspace-root settings)]
             (reset! (:last-used handle) (System/currentTimeMillis))
             {:repo-entry repo-entry
              :repo-info repo-info
              :base-handle handle})
           (let [target-sha (git/resolve-target-base-sha workspace-root base-ref)
                 built (build-base-snapshot!
                        registry repo-entry workspace-root target-sha settings
                        {:force-rebuild? false
                         :progress-fn progress-fn})]
             {:repo-entry repo-entry
              :repo-info repo-info
              :base-handle (or (:handle built) built)
              :analysis-result (:analysis-result built)})))))))

(defn maybe-schedule-promotion!
  "Asynchronously build a newer merge-base snapshot when a workspace delta
  exceeds :overlay-max-files."
  [registry repo-entry workspace-root settings current-base-sha delta]
  (let [max-files (get-in settings [:global :overlay-max-files] 200)
        base-ref (get-in settings [:global :base-ref] :auto)]
    (when (and (> (:changed-count delta 0) max-files)
               (git/git-repo? workspace-root))
      (let [target-sha (git/resolve-target-base-sha workspace-root base-ref)
            repo-id (:repo-id repo-entry)
            key [repo-id target-sha]]
        (when (and target-sha
                   (not= "working-tree" target-sha)
                   (not= target-sha current-base-sha)
                   (not (some #{target-sha} (ready-base-shas-on-disk (:data-dir registry) repo-id)))
                   (not (contains? @(:promotions registry) key)))
          (let [added? (locking (:promotions registry)
                         (when-not (contains? @(:promotions registry) key)
                           (swap! (:promotions registry) conj key)
                           true))]
            (when added?
              (.submit ^java.util.concurrent.ExecutorService (:promotion-executor registry)
                       ^Runnable
                       (fn []
                         (try
                           (build-base-snapshot!
                            registry repo-entry workspace-root target-sha settings
                            {:force-rebuild? false})
                           (catch Throwable _)
                           (finally
                             (swap! (:promotions registry) disj key))))))))))))

(defn- any-semantic-dirty? [db provider]
  (boolean (d/q '[:find ?d .
                  :in $ ?p
                  :where [?d :semantic.dirty/provider ?p]]
                db provider)))

(defn- any-active-semantic-job? [db provider]
  (boolean (d/q '[:find ?j .
                  :in $ ?p
                  :where
                  [?j :semantic.job/provider ?p]
                  [?j :semantic.job/status ?s]
                  [(contains? #{:pending :leased} ?s)]]
                db provider)))

(defn semantic-freshness
  "Return :complete when no semantic jobs or dirty markers remain on base-handle, else :syncing."
  [base-handle settings]
  (if-not (semantic-reconcile/enabled? settings)
    :complete
    (let [graph (:graph base-handle)
          db (store/database graph)
          sem-db (store/semantic-database graph)
          provider semantic-reconcile/provider
          db-rev [(:max-tx db) (:max-eid db) (:max-tx sem-db) (:max-eid sem-db)]
          cache (:freshness-cache base-handle)
          cached (when cache @cache)]
      (if (and cached (= db-rev (:db-rev cached)))
        (:value cached)
        (if (or (any-semantic-dirty? sem-db provider)
                (any-active-semantic-job? sem-db provider))
          (do
            (when cache
              (reset! cache {:db-rev db-rev :value :syncing}))
            :syncing)
          (let [wm (semantic-state/watermark graph provider)
                gen (some-> (:generation base-handle) deref)
                cache-key [gen
                           (:semantic.watermark/state wm)
                           (:semantic.watermark/graph-revision wm)
                           (:semantic.watermark/last-success-at wm)
                           (:semantic.watermark/index-generation wm)]]
            (if (and cached (= cache-key (:key cached)))
              (do
                (when cache
                  (swap! cache assoc :db-rev db-rev))
                (:value cached))
              (let [summary (semantic-state/semantic-summary
                             graph provider (System/currentTimeMillis))
                    freshness (if (and (zero? (:pending summary 0))
                                       (zero? (:leased summary 0))
                                       (zero? (:dirty summary 0))
                                       (= :complete (:completeness summary)))
                                :complete
                                :syncing)]
                (when cache
                  (reset! cache {:db-rev db-rev :key cache-key :value freshness}))
                freshness))))))))
