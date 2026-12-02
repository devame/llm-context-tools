(ns llm-context.global.repo
  "Global repository registry, single-flight base snapshot management, local DB
  import, and asynchronous base promotion."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [datalevin.core :as d]
            [llm-context.analysis.full :as full]
            [llm-context.analysis.incremental :as incremental]
            [llm-context.config :as config]
            [llm-context.global.git :as git]
            [llm-context.global.paths :as paths]
            [llm-context.model.schema :as schema]
            [llm-context.project :as project]
            [llm-context.semantic.reconcile :as semantic-reconcile]
            [llm-context.semantic.state :as semantic-state]
            [llm-context.service.lifecycle :as local-lifecycle]
            [llm-context.store :as store])
  (:import [java.io Closeable]
           [java.nio.file AtomicMoveNotSupportedException CopyOption FileVisitOption
            Files LinkOption Path Paths StandardCopyOption StandardOpenOption]
           [java.nio.file.attribute FileAttribute]
           [java.util.concurrent Executors ThreadFactory]))

(def ^:private no-follow-links
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn- delete-tree! [^Path path]
  (when (Files/exists path (make-array LinkOption 0))
    (with-open [entries (Files/walk path (make-array java.nio.file.FileVisitOption 0))]
      (doseq [^Path entry (sort-by #(.getNameCount ^Path %) >
                                   (iterator-seq (.iterator entries)))]
        (Files/deleteIfExists entry)))))

(defn- move-replacing! [^Path source ^Path target]
  (try
    (Files/move source target
                (into-array java.nio.file.CopyOption
                            [StandardCopyOption/ATOMIC_MOVE
                             StandardCopyOption/REPLACE_EXISTING]))
    (catch AtomicMoveNotSupportedException _
      (Files/move source target
                  (into-array java.nio.file.CopyOption
                              [StandardCopyOption/REPLACE_EXISTING])))))

(defn- resolve-configured-path ^Path [^Path root path-str]
  (let [candidate (Paths/get (str path-str) (make-array String 0))]
    (.normalize
     (if (.isAbsolute candidate)
       candidate
       (.resolve root candidate)))))

(defn- copy-dir-preserving-attrs!
  "Copy source-dir into target-dir via staging-parent, preserving file
  attributes including mtimes and SQLite WAL files."
  [^Path source-dir ^Path target-dir ^Path staging-parent]
  (paths/ensure-dir-0700! (.getParent target-dir))
  (paths/ensure-dir-0700! staging-parent)
  (let [prefix (str (.getFileName target-dir) "-")
        staging-dir (Files/createTempDirectory
                     staging-parent prefix (make-array FileAttribute 0))
        copy-opts (into-array CopyOption
                              [StandardCopyOption/COPY_ATTRIBUTES
                               StandardCopyOption/REPLACE_EXISTING])]
    (try
      (let [dirs (with-open [stream (Files/walk source-dir (make-array FileVisitOption 0))]
                   (reduce
                    (fn [dir-acc ^Path p]
                      (if (= source-dir p)
                        (conj dir-acc [p staging-dir])
                        (let [rel (.relativize source-dir p)
                              dest (.resolve staging-dir rel)]
                          (cond
                            (Files/isDirectory p no-follow-links)
                            (do
                              (Files/createDirectories dest (make-array FileAttribute 0))
                              (conj dir-acc [p dest]))

                            (Files/isRegularFile p no-follow-links)
                            (do
                              (when-let [parent (.getParent dest)]
                                (Files/createDirectories parent (make-array FileAttribute 0)))
                              (Files/copy p dest copy-opts)
                              dir-acc)

                            :else dir-acc))))
                    []
                    (iterator-seq (.iterator stream))))]
        (doseq [[^Path src ^Path dest] (sort-by #(.getNameCount ^Path (first %)) > dirs)]
          (try
            (Files/setLastModifiedTime dest (Files/getLastModifiedTime src no-follow-links))
            (catch Throwable _))))
      (move-replacing! staging-dir target-dir)
      target-dir
      (catch Throwable error
        (try (delete-tree! staging-dir) (catch Throwable _))
        (throw error))
      (finally
        (try (Files/deleteIfExists staging-parent) (catch Throwable _))))))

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

(defn import-local-snapshot!
  "Copy a local .llm-context/db plus its NextPlaid LateOn and query-router
  indexes into the canonical global base store."
  [^Path data-dir repo-id base-sha ws-proj local-settings settings local-graph]
  (let [data-dir (.normalize (.toAbsolutePath data-dir))
        target-db (paths/base-db-dir data-dir repo-id base-sha)
        doc-ver (get-in settings [:semantic :lateon-code :document-version] 5)
        base-index-name (paths/base-index-name repo-id base-sha doc-ver)
        source-meta (store/graph-metadata local-graph)
        local-index-name (or (:llm-context/semantic-index-name source-meta)
                             (get-in local-settings [:semantic :lateon-code :index-name]
                                     "llm-context-v5"))
        local-sem-root (resolve-configured-path
                        (:root ws-proj)
                        (get-in local-settings [:semantic :lateon-code :index-path]
                                ".llm-context/semantic/next-plaid"))
        local-sem-dir (.resolve local-sem-root ^String local-index-name)
        target-sem-dir (.resolve (paths/shared-semantic-index-dir data-dir)
                                 ^String base-index-name)
        router-index-name (get-in local-settings [:context :query-router :index-name]
                                  "llm-context-query-shapes-v1")
        local-router-dir (.resolve
                          (resolve-configured-path
                           (:root ws-proj)
                           (get-in local-settings [:context :query-router :index-path]
                                   ".llm-context/query-router/next-plaid"))
                          ^String router-index-name)
        target-router-dir (.resolve (paths/shared-router-index-dir data-dir)
                                    ^String router-index-name)]
    (paths/ensure-dir-0700! (paths/base-dir data-dir repo-id base-sha))
    (store/compact-copy! local-graph target-db)
    (let [semantic-imported?
          (boolean
           (when (and (Files/isDirectory local-sem-dir no-follow-links)
                      (not (Files/exists target-sem-dir no-follow-links)))
             (copy-dir-preserving-attrs!
              local-sem-dir target-sem-dir (.resolve data-dir "semantic/.import-staging"))
             true))
          watermark-reset? (atom false)]
      (with-open [imported-graph (store/open
                                  (base-project-context data-dir repo-id base-sha
                                                        (:root ws-proj) nil)
                                  (base-config data-dir repo-id base-sha settings))]
        (store/update-semantic-index-name! imported-graph base-index-name)
        (when semantic-imported?
          (let [summary (semantic-state/semantic-summary
                         imported-graph semantic-reconcile/provider
                         (System/currentTimeMillis))
                wm (:watermark summary)]
            (when (and (= :complete (:completeness summary))
                       (pos? (long (:desired summary 0)))
                       (= :degraded (:semantic.watermark/state wm)))
              (semantic-state/record-watermark!
               imported-graph
               (cond-> {:provider semantic-reconcile/provider
                        :state :idle}
                 (:semantic.watermark/graph-revision wm)
                 (assoc :graph-revision (:semantic.watermark/graph-revision wm))
                 (:semantic.watermark/index-generation wm)
                 (assoc :index-generation (:semantic.watermark/index-generation wm))
                 (:semantic.watermark/last-success-at wm)
                 (assoc :last-success-at (:semantic.watermark/last-success-at wm))))
              (reset! watermark-reset? true)))))
      (let [router-imported?
            (boolean
             (when (and (Files/isDirectory local-router-dir no-follow-links)
                        (not (Files/exists target-router-dir no-follow-links)))
               (copy-dir-preserving-attrs!
                local-router-dir target-router-dir
                (.resolve data-dir "query-router/.import-staging"))
               true))]
        (write-edn-atomic!
         (paths/base-semantic-meta-path data-dir repo-id base-sha)
         {:status :ready
          :repo-id repo-id
          :base-sha base-sha
          :imported-from (str (:db-dir ws-proj))
          :index-name base-index-name
          :document-version doc-ver
          :semantic-imported? semantic-imported?
          :created-at (System/currentTimeMillis)})
        (invalidate-base-shas-cache! data-dir repo-id)
        (cond-> {:repo-id repo-id
                 :base-sha base-sha
                 :source-path (str (:db-dir ws-proj))
                 :target-path (str target-db)
                 :verified? true
                 :semantic-imported? semantic-imported?
                 :semantic-index-name base-index-name
                 :router-imported? router-imported?
                 :watermark-reset? @watermark-reset?}
          semantic-imported?
          (assoc :semantic-source-path (str local-sem-dir)
                 :semantic-target-path (str target-sem-dir)))))))

(defn- try-import-local-db!
  "One-time import of a clean local .llm-context/db when no global base exists."
  [registry repo-entry workspace-root settings]
  (let [ws-proj (project/context (str (paths/canonical-path workspace-root)))
        local-db (:db-dir ws-proj)
        data-dir (:data-dir registry)
        repo-id (:repo-id repo-entry)]
    (when (and (Files/isDirectory local-db (make-array LinkOption 0))
               (Files/exists (.resolve local-db "data.mdb") (make-array LinkOption 0)))
      (when-let [lease (local-lifecycle/try-acquire! ws-proj)]
        (with-open [_ lease]
          (let [local-settings (config/load-config ws-proj)
                head (git/head-sha workspace-root)
                target-sha (or head "working-tree")
                clean? (or (= "working-tree" target-sha)
                           (zero? (git/changed-file-count workspace-root target-sha local-settings)))]
            (when clean?
              (let [target-db (paths/base-db-dir data-dir repo-id target-sha)]
                (when-not (Files/exists target-db (make-array LinkOption 0))
                  (let [local-graph (store/open ws-proj local-settings)]
                    (try
                      (when (= :ready (store/graph-state local-graph))
                        (import-local-snapshot!
                         data-dir repo-id target-sha ws-proj local-settings settings local-graph)
                        (update-repo-meta! data-dir repo-id @(:repo-info repo-entry))
                        target-sha)
                      (finally
                        (.close ^Closeable local-graph)))))))))))))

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
             disk-shas (if (empty? disk-shas)
                         (if-let [imported (try-import-local-db!
                                            registry repo-entry workspace-root settings)]
                           [imported]
                           [])
                         disk-shas)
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
