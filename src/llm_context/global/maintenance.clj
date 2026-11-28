(ns llm-context.global.maintenance
  "Global repository inventory, overlay/base garbage collection, and one-time
  local database import."
  (:require [llm-context.config :as config]
            [llm-context.global.git :as git]
            [llm-context.global.paths :as paths]
            [llm-context.global.repo :as repo]
            [llm-context.project :as project]
            [llm-context.service.lifecycle :as local-lifecycle]
            [llm-context.store :as store])
  (:import [java.io Closeable]
           [java.nio.file Files LinkOption Path Paths]))

(def ^:private no-follow
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn- direct-dirs [^Path parent]
  (if-not (Files/isDirectory parent no-follow)
    []
    (with-open [stream (Files/list parent)]
      (->> (iterator-seq (.iterator stream))
           (filter #(Files/isDirectory ^Path % no-follow))
           (sort-by #(str (.getFileName ^Path %)))
           vec))))

(defn- dir-stats [^Path dir]
  (if-not (Files/exists dir no-follow)
    {:files 0 :bytes 0 :modified-at 0}
    (with-open [stream (Files/walk dir (make-array java.nio.file.FileVisitOption 0))]
      (reduce (fn [acc ^Path p]
                (try
                  (let [mtime (.toMillis (Files/getLastModifiedTime p no-follow))]
                    (cond-> (update acc :modified-at max mtime)
                      (Files/isRegularFile p no-follow)
                      (-> (update :files inc)
                          (update :bytes + (Files/size p)))))
                  (catch Throwable _ acc)))
              {:files 0 :bytes 0 :modified-at 0}
              (iterator-seq (.iterator stream))))))

(defn- delete-tree! [^Path dir]
  (when (Files/exists dir no-follow)
    (with-open [stream (Files/walk dir (make-array java.nio.file.FileVisitOption 0))]
      (doseq [^Path p (sort-by #(.getNameCount ^Path %) >
                               (iterator-seq (.iterator stream)))]
        (Files/deleteIfExists p)))))

(defn list-repos
  "List registered global repository stores, base snapshots, overlays, and disk usage."
  [^Path data-dir]
  (let [repos-root (paths/repos-dir data-dir)]
    (mapv
     (fn [^Path repo-dir]
       (let [repo-id (str (.getFileName repo-dir))
             meta (or (repo/read-edn-safe (paths/repo-meta-path data-dir repo-id)) {})
             bases (mapv (fn [^Path bdir]
                           (let [sha (str (.getFileName bdir))
                                 smeta (repo/read-edn-safe
                                        (paths/base-semantic-meta-path data-dir repo-id sha))
                                 stats (dir-stats bdir)]
                             {:base-sha sha
                              :status (or (:status smeta) :unknown)
                              :created-at (or (:created-at smeta) (:modified-at stats))
                              :bytes (:bytes stats)
                              :files (:files stats)}))
                         (direct-dirs (paths/bases-dir data-dir repo-id)))
             overlays (mapv (fn [^Path odir]
                              (let [whash (str (.getFileName odir))
                                    ometa (repo/read-edn-safe (.resolve odir "meta.edn"))
                                    stats (dir-stats odir)]
                                {:workspace-hash whash
                                 :workspace-root (:workspace-root ometa)
                                 :base-sha (:base-sha ometa)
                                 :overlay-files (:overlay-files ometa)
                                 :last-used (or (:last-used ometa) (:modified-at stats))
                                 :bytes (:bytes stats)}))
                            (direct-dirs (paths/overlays-dir data-dir repo-id)))
             total-bytes (+ (reduce + 0 (map :bytes bases))
                            (reduce + 0 (map :bytes overlays)))]
         {:repo-id repo-id
          :canonical-name (:canonical-name meta)
          :remote-url (:remote-url meta)
          :source (:source meta)
          :bases bases
          :overlays overlays
          :total-bytes total-bytes}))
     (direct-dirs repos-root))))

(defn gc-plan
  "Compute overlays and superseded base snapshots eligible for garbage collection."
  ([^Path data-dir] (gc-plan data-dir {}))
  ([^Path data-dir {:keys [overlay-ttl-days keep-bases now]
                    :or {overlay-ttl-days 7 keep-bases 2}}]
   (when-not (and (integer? overlay-ttl-days) (pos? overlay-ttl-days))
     (throw (ex-info "--overlay-ttl-days must be a positive integer" {:exit-code 2})))
   (when-not (and (integer? keep-bases) (pos? keep-bases))
     (throw (ex-info "--keep-bases must be a positive integer" {:exit-code 2})))
   (let [now (long (or now (System/currentTimeMillis)))
         cutoff (- now (* (long overlay-ttl-days) 24 60 60 1000))
         repos (list-repos data-dir)
         plan
         (reduce
          (fn [acc {:keys [repo-id bases overlays]}]
            (let [classified-overlays
                  (map (fn [{:keys [workspace-hash workspace-root base-sha last-used bytes]}]
                         (let [ws-exists? (and (string? workspace-root)
                                               (Files/isDirectory
                                                (Paths/get workspace-root (make-array String 0))
                                                no-follow))
                               expired? (< (long (or last-used 0)) cutoff)
                               reason (cond
                                        (not ws-exists?) :missing-workspace
                                        expired? :ttl-expired
                                        :else nil)]
                           {:repo-id repo-id
                            :workspace-hash workspace-hash
                            :workspace-root workspace-root
                            :base-sha base-sha
                            :bytes bytes
                            :path (str (.resolve (paths/overlays-dir data-dir repo-id)
                                                 workspace-hash))
                            :eligible? (boolean reason)
                            :reason reason}))
                       overlays)
                  eligible-ov (filterv :eligible? classified-overlays)
                  protected-shas (set (keep #(when-not (:eligible? %) (:base-sha %))
                                            classified-overlays))
                  ordered-bases (sort-by #(- (long (or (:created-at %) 0))) bases)
                  eligible-bases
                  (->> ordered-bases
                       (map-indexed
                        (fn [idx {:keys [base-sha bytes]}]
                          (let [keep? (or (< idx keep-bases)
                                          (contains? protected-shas base-sha))]
                            (when-not keep?
                              {:repo-id repo-id
                               :base-sha base-sha
                               :bytes bytes
                               :path (str (paths/base-dir data-dir repo-id base-sha))
                               :reason :superseded}))))
                       (remove nil?)
                       vec)]
              (-> acc
                  (update :eligible-overlays into eligible-ov)
                  (update :eligible-bases into eligible-bases))))
          {:eligible-overlays [] :eligible-bases []}
          repos)
         reclaimable (+ (reduce + 0 (map :bytes (:eligible-overlays plan)))
                        (reduce + 0 (map :bytes (:eligible-bases plan))))]
     (assoc plan
            :dry-run? true
            :overlay-ttl-days overlay-ttl-days
            :keep-bases keep-bases
            :reclaimable-bytes reclaimable))))

(defn apply-gc!
  "Delete eligible overlays and superseded base snapshots from disk."
  ([^Path data-dir opts] (apply-gc! data-dir opts {}))
  ([^Path data-dir opts {:keys [on-evict-base on-evict-overlay]}]
   (let [plan (gc-plan data-dir opts)
         affected-repos (atom #{})]
     (doseq [{:keys [repo-id workspace-root path]} (:eligible-overlays plan)]
       (when on-evict-overlay
         (on-evict-overlay repo-id workspace-root))
       (delete-tree! (Paths/get path (make-array String 0)))
       (swap! affected-repos conj repo-id))
     (doseq [{:keys [repo-id base-sha path]} (:eligible-bases plan)]
       (when on-evict-base
         (on-evict-base repo-id base-sha))
       (delete-tree! (Paths/get path (make-array String 0)))
       (swap! affected-repos conj repo-id))
     (doseq [repo-id @affected-repos]
       (let [meta-path (paths/repo-meta-path data-dir repo-id)
             existing (or (repo/read-edn-safe meta-path) {})
             remaining-bases (mapv #(str (.getFileName ^Path %))
                                   (direct-dirs (paths/bases-dir data-dir repo-id)))]
         (repo/write-edn-atomic!
          meta-path
          (assoc existing
                 :base-shas remaining-bases
                 :updated-at (System/currentTimeMillis)))))
     {:dry-run? false
      :removed-overlays (:eligible-overlays plan)
      :removed-bases (:eligible-bases plan)
      :reclaimed-bytes (:reclaimable-bytes plan)})))

(defn import-local!
  "One-time import of an existing local .llm-context/db into the global base store."
  [^Path data-dir workspace-root settings repo-id-override]
  (let [ws-proj (project/context (str (paths/canonical-path workspace-root)))
        local-db (:db-dir ws-proj)]
    (when-not (and (Files/isDirectory local-db no-follow)
                   (Files/exists (.resolve local-db "data.mdb") no-follow))
      (throw (ex-info (str "No local graph database found at " local-db)
                      {:exit-code 2 :type :global/local-db-missing
                       :path (str local-db)})))
    (let [lease (local-lifecycle/try-acquire! ws-proj)]
      (when-not lease
        (throw (ex-info "Stop the local project service before importing its database"
                        {:exit-code 2 :type :service/already-owned})))
      (with-open [_ lease]
        (let [local-settings (config/load-config ws-proj)
              repo-info (git/resolve-repo-id workspace-root
                                             (or repo-id-override
                                                 (get-in settings [:service :repo-id])))
              repo-id (:repo-id repo-info)
              base-sha (or (git/head-sha workspace-root) "working-tree")
              target-db (paths/base-db-dir data-dir repo-id base-sha)]
          (when (Files/exists target-db no-follow)
            (throw (ex-info (str "Global base snapshot already exists for " repo-id " @ " base-sha)
                            {:exit-code 2 :type :global/base-already-exists
                             :repo-id repo-id :base-sha base-sha})))
          (let [local-graph (store/open ws-proj local-settings)]
            (try
              (store/assert-query-compatible! local-graph)
              (paths/ensure-dir-0700! (paths/base-dir data-dir repo-id base-sha))
              (store/compact-copy! local-graph target-db)
              (repo/write-edn-atomic!
               (paths/base-semantic-meta-path data-dir repo-id base-sha)
               {:status :ready
                :repo-id repo-id
                :base-sha base-sha
                :imported-from (str local-db)
                :index-name (paths/base-index-name
                             repo-id base-sha
                             (get-in settings [:semantic :lateon-code :document-version] 4))
                :created-at (System/currentTimeMillis)})
              (let [meta-path (paths/repo-meta-path data-dir repo-id)
                    existing (or (repo/read-edn-safe meta-path) {})
                    shas (vec (distinct (conj (or (:base-shas existing) []) base-sha)))]
                (repo/write-edn-atomic!
                 meta-path
                 (merge existing
                        (select-keys repo-info [:repo-id :source :canonical-name
                                                :remote-name :remote-url])
                        {:base-shas shas
                         :updated-at (System/currentTimeMillis)})))
              {:repo-id repo-id
               :base-sha base-sha
               :source-path (str local-db)
               :target-path (str target-db)
               :verified? true}
              (finally
                (.close ^Closeable local-graph)))))))))
