(ns llm-context.global.repo
  "Global repository registry, single-flight base snapshot management, local DB
  import, and asynchronous base promotion."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [llm-context.analysis.full :as full]
            [llm-context.analysis.incremental :as incremental]
            [llm-context.config :as config]
            [llm-context.global.git :as git]
            [llm-context.global.paths :as paths]
            [llm-context.model.schema :as schema]
            [llm-context.project :as project]
            [llm-context.semantic.document :as semantic-document]
            [llm-context.semantic.reconcile :as semantic-reconcile]
            [llm-context.semantic.state :as semantic-state]
            [llm-context.service.lifecycle :as local-lifecycle]
            [llm-context.store :as store])
  (:import [java.io Closeable]
           [java.nio.file AtomicMoveNotSupportedException Files LinkOption Path
            StandardCopyOption StandardOpenOption]
           [java.util WeakHashMap]
           [java.util.concurrent Executors ThreadFactory]))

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

(defn shutdown-registry! [{:keys [repos promotion-executor]}]
  (when promotion-executor
    (.shutdownNow ^java.util.concurrent.ExecutorService promotion-executor))
  (doseq [[_ repo-entry] @repos]
    (doseq [[_ base-handle] @(:bases repo-entry)]
      (try
        (.close ^Closeable (:graph base-handle))
        (catch Throwable _))))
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
  (let [doc-ver (get-in settings [:semantic :lateon-code :document-version] 4)]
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

(defn base-project-context
  [data-dir repo-id base-sha source-root source-reader]
  (let [root (paths/canonical-path source-root)
        state-dir (paths/base-state-dir data-dir repo-id base-sha)
        db-dir (paths/base-db-dir data-dir repo-id base-sha)]
    (paths/ensure-dir-0700! state-dir)
    {:root root
     :root-str (str root)
     :state-dir state-dir
     :db-dir db-dir
     :config-file (.resolve root "llm-context.edn")
     :source-reader source-reader}))

(defn- ready-base-shas-on-disk [data-dir repo-id]
  (let [bases-root (paths/bases-dir data-dir repo-id)]
    (if-not (Files/isDirectory bases-root (make-array LinkOption 0))
      []
      (with-open [stream (Files/list bases-root)]
        (->> (iterator-seq (.iterator stream))
             (filter #(Files/isDirectory ^Path % (make-array LinkOption 0)))
             (keep (fn [^Path dir]
                     (let [sha (str (.getFileName dir))
                           db-dir (paths/base-db-dir data-dir repo-id sha)
                           sem-meta (read-edn-safe
                                     (paths/base-semantic-meta-path data-dir repo-id sha))]
                       (when (and (Files/isDirectory db-dir (make-array LinkOption 0))
                                  (or (= :ready (:status sem-meta))
                                      (Files/exists (.resolve db-dir "data.mdb")
                                                    (make-array LinkOption 0))))
                         sha))))
             sort
             vec)))))

(defn- update-repo-meta! [data-dir repo-id repo-info]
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
                    proj (base-project-context data-dir repo-id base-sha workspace-root reader)
                    graph (store/open proj cfg)]
                (when-not (= :ready (store/graph-state graph))
                  (.close ^Closeable graph)
                  (throw (ex-info (str "Global base snapshot is not ready: " base-sha)
                                  {:exit-code 1 :type :global-repo/base-not-ready
                                   :repo-id repo-id :base-sha base-sha})))
                (let [handle {:repo-id repo-id
                              :base-sha base-sha
                              :graph graph
                              :generation (atom 0)
                              :analysis-mutex (Object.)
                              :semantic-lock (Object.)
                              :config cfg
                              :project proj
                              :index-name (get-in cfg [:semantic :lateon-code :index-name])
                              :last-used (atom (System/currentTimeMillis))}]
                  (swap! bases assoc base-sha handle)
                  handle)))))))

(defn close-base-handle! [repo-entry base-sha]
  (let [bases (:bases repo-entry)]
    (locking bases
      (when-let [handle (get @bases base-sha)]
        (swap! bases dissoc base-sha)
        (try
          (.close ^Closeable (:graph handle))
          (catch Throwable _))))))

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
                        (paths/ensure-dir-0700! (paths/base-dir data-dir repo-id target-sha))
                        (store/compact-copy! local-graph target-db)
                        (write-edn-atomic!
                         (paths/base-semantic-meta-path data-dir repo-id target-sha)
                         {:status :ready
                          :repo-id repo-id
                          :base-sha target-sha
                          :imported-from (str local-db)
                          :index-name (paths/base-index-name
                                       repo-id target-sha
                                       (get-in settings [:semantic :lateon-code :document-version] 4))
                          :created-at (System/currentTimeMillis)})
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
          existing-shas (ready-base-shas-on-disk data-dir repo-id)]
      (if (and (not force-rebuild?) (some #{target-sha} existing-shas))
        (open-base-handle! registry repo-entry target-sha workspace-root settings)
        (do
          ;; Close any existing warm handle before replacing files on disk.
          (close-base-handle! repo-entry target-sha)
          (let [clean-git? (and (not= "working-tree" target-sha)
                                (git/git-repo? workspace-root))
                temp-tree (when clean-git?
                            (git/extract-tree-to-temp! workspace-root target-sha))
                source-root (or temp-tree (paths/canonical-path workspace-root))
                reader (when-not temp-tree
                         (make-source-reader repo-entry target-sha workspace-root))
                proj (base-project-context data-dir repo-id target-sha source-root reader)
                cfg (base-config data-dir repo-id target-sha settings)]
            (try
              (when force-rebuild?
                (delete-tree! (paths/base-db-dir data-dir repo-id target-sha)))
              (paths/ensure-dir-0700! (paths/base-dir data-dir repo-id target-sha))
              (paths/ensure-dir-0700! (paths/base-semantic-dir data-dir repo-id target-sha))
              (let [result (full/analyze! proj cfg progress-fn)]
                (write-edn-atomic!
                 (paths/base-semantic-meta-path data-dir repo-id target-sha)
                 {:status :ready
                  :repo-id repo-id
                  :base-sha target-sha
                  :index-name (get-in cfg [:semantic :lateon-code :index-name])
                  :document-version (get-in cfg [:semantic :lateon-code :document-version] 4)
                  :created-at (System/currentTimeMillis)})
                (update-repo-meta! data-dir repo-id @(:repo-info repo-entry))
                {:handle (open-base-handle! registry repo-entry target-sha workspace-root settings)
                 :analysis-result result})
              (finally
                (when temp-tree
                  (delete-tree! temp-tree))))))))))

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
         base-ref (get-in settings [:global :base-ref] :auto)
         target-sha (git/resolve-target-base-sha workspace-root base-ref)]
     (cond
       (or force-full? promote-base?)
       (let [built (build-base-snapshot!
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
           (let [built (build-base-snapshot!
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

(defn semantic-freshness
  "Return :complete when no semantic jobs or dirty markers remain on base-handle, else :syncing."
  [base-handle settings]
  (if-not (semantic-reconcile/enabled? settings)
    :complete
    (let [summary (semantic-state/semantic-summary
                   (:graph base-handle) semantic-reconcile/provider
                   (System/currentTimeMillis))]
      (if (and (zero? (:pending summary 0))
               (zero? (:leased summary 0))
               (zero? (:dirty summary 0))
               (= :complete (:completeness summary)))
        :complete
        :syncing))))
