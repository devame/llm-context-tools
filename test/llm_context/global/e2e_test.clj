(ns llm-context.global.e2e-test
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [datalevin.core :as d]
            [llm-context.config :as config]
            [llm-context.global.client :as global-client]
            [llm-context.global.git :as git]
            [llm-context.global.lifecycle :as lifecycle]
            [llm-context.global.maintenance :as maintenance]
            [llm-context.global.merged-query :as merged-query]
            [llm-context.global.overlay-semantic :as overlay-semantic]
            [llm-context.global.paths :as paths]
            [llm-context.global.repo :as repo]
            [llm-context.global.server :as server]
            [llm-context.global.systemd :as systemd]
            [llm-context.intent.reranker :as candidate-reranker]
            [llm-context.intent.router :as intent-router]
            [llm-context.project :as project]
            [llm-context.semantic.document :as semantic-document]
            [llm-context.semantic.index :as semantic-index]
            [llm-context.semantic.state :as semantic-state]
            [llm-context.store :as store])
  (:import [java.io BufferedReader Closeable File InputStreamReader OutputStreamWriter]
           [java.lang ProcessHandle]
           [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels SocketChannel]
           [java.nio.file Files FileVisitOption LinkOption Path Paths]
           [java.nio.file.attribute FileAttribute FileTime]))

(defn- delete-tree! [^Path dir]
  (when (Files/exists dir (make-array LinkOption 0))
    (with-open [stream (Files/walk dir (make-array FileVisitOption 0))]
      (doseq [^Path p (sort-by #(.getNameCount ^Path %) >
                               (iterator-seq (.iterator stream)))]
        (Files/deleteIfExists p)))))

(defn- temp-dir [prefix]
  (Files/createTempDirectory
   prefix (make-array java.nio.file.attribute.FileAttribute 0)))

(defn- git! [dir & args]
  (let [res (git/run-git dir args)]
    (when-not (:ok? res)
      (throw (ex-info (str "git failed: " (pr-str args) " -> " (:stderr res))
                      res)))
    (:stdout res)))

(defn- configure-git-user! [dir]
  (git! dir "config" "user.name" "Test User")
  (git! dir "config" "user.email" "test@example.com")
  (git! dir "config" "commit.gpgsign" "false"))

(defn- write-project-files! [^Path dir]
  (Files/createDirectories (.resolve dir "src/app")
                           (make-array java.nio.file.attribute.FileAttribute 0))
  (spit (str (.resolve dir "src/app/math.clj"))
        (str "(ns app.math)\n\n"
             "(defn sum-values\n"
             "  \"Sum numeric values in a sequence.\"\n"
             "  [xs]\n"
             "  (reduce + 0 xs))\n\n"
             "(defn helper-unused\n"
             "  \"Standalone helper function for deletion or rename tests.\"\n"
             "  [x]\n"
             "  (inc x))\n"))
  (spit (str (.resolve dir "src/app/format.clj"))
        (str "(ns app.format)\n\n"
             "(defn format-total\n"
             "  \"Render the computed numeric total.\"\n"
             "  [n]\n"
             "  (str \"total=\" n))\n"))
  (spit (str (.resolve dir "src/app/core.clj"))
        (str "(ns app.core\n"
             "  (:require [app.math :as math]\n"
             "            [app.format :as fmt]))\n\n"
             "(defn compute-report\n"
             "  \"Compute formatted total from raw values.\"\n"
             "  [xs]\n"
             "  (let [total (math/sum-values xs)]\n"
             "    (fmt/format-total total)))\n")))

(defn- init-bare-and-clones! [^Path root & clone-names]
  (let [bare (.resolve root "origin.git")
        seed (.resolve root "seed")]
    (Files/createDirectories bare (make-array java.nio.file.attribute.FileAttribute 0))
    (git! bare "init" "--bare" "-b" "main")
    (git! root "clone" (str bare) (str seed))
    (configure-git-user! seed)
    (write-project-files! seed)
    (git! seed "add" ".")
    (git! seed "commit" "-m" "initial")
    (git! seed "push" "-u" "origin" "main")
    (let [clones (into {}
                       (map (fn [cname]
                              (let [p (.resolve root cname)]
                                (git! root "clone" (str bare) (str p))
                                (configure-git-user! p)
                                [cname p])))
                       clone-names)]
      {:bare bare :seed seed :clones clones})))

(defn- stub-semantic-client []
  (let [docs (atom {})]
    (reify semantic-index/SemanticIndex
      (index-health [_] {:healthy? true :model-ready? true :version-ready? true :ready? true})
      (ensure-index! [_] {:created? false})
      (add-documents! [_ ds]
        (doseq [d ds]
          (swap! docs assoc (:id d) d))
        {:ok true})
      (delete-symbols! [_ ids]
        (let [id-set (set ids)]
          (swap! docs #(into {} (remove (fn [[_ d]] (contains? id-set (:symbol-id d))) %))))
        {:ok true})
      (indexed-documents [_ ids]
        (let [id-set (set ids)]
          (->> (vals @docs)
               (filter #(contains? id-set (:symbol-id %)))
               vec)))
      (indexed-chunk-count [_ sym-id doc-hash]
        (count (filter #(and (= sym-id (:symbol-id %))
                             (or (nil? doc-hash) (= doc-hash (:document-hash %))))
                       (vals @docs))))
      (search-text [_ _ _] [])
      (close-index! [_] nil))))

(def ^:private embed-dim 128)

(defn- deterministic-encode-fn [texts _opts]
  (mapv (fn [text]
          (let [tokens (->> (re-seq #"[a-z0-9_-]+" (str/lower-case (or text "")))
                            distinct
                            (take 64)
                            vec)
                tokens (if (seq tokens) tokens ["empty"])
                n (count tokens)
                arr (float-array (* n embed-dim))]
            (doseq [[idx tok] (map-indexed vector tokens)]
              (let [bucket (Math/floorMod (.hashCode ^String tok) embed-dim)]
                (aset-float arr (+ (* idx embed-dim) bucket) 1.0)))
            {:tokens n :dimension embed-dim :values arr}))
        texts))

(defn- wait-daemon-ready! [runtime-dir timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [p (global-client/probe {:runtime-dir (str runtime-dir)})]
        (cond
          (= :ready (:status p)) (:descriptor p)
          (>= (System/currentTimeMillis) deadline)
          (throw (ex-info "Timed out waiting for test global daemon" {:probe p}))
          :else (do (Thread/sleep 40) (recur)))))))

(defn- with-test-daemon [rt dd opts f]
  (let [client (stub-semantic-client)
        runtime-starts (atom 0)
        router-starts (atom 0)
        settings (-> (config/defaults)
                     (assoc-in [:semantic :providers] [:lateon-code])
                     (assoc-in [:semantic :lateon-code :enabled] true)
                     (assoc-in [:semantic :lateon-code :idle-poll-ms] 100)
                     (assoc-in [:context :query-router :enabled] true)
                     (assoc-in [:context :candidate-reranker :enabled] false))
        srv-opts (merge {:runtime-dir (str rt)
                         :data-dir (str dd)
                         :settings settings
                         :encode-fn deterministic-encode-fn
                         :runtime-factory (fn [_ _]
                                            (swap! runtime-starts inc)
                                            {:status :ready
                                             :client client
                                             :client-for-index (fn [_] client)
                                             :endpoint "http://127.0.0.1:0"
                                             :inference {:accelerator :cpu :quantization :int8}})
                         :router-factory (fn [_ _]
                                           (swap! router-starts inc)
                                           {:status :ready
                                            :client (intent-router/unavailable :test-stub)
                                            :reranker (candidate-reranker/unavailable :test-stub)
                                            :process nil})}
                        opts)
        srv-future (future (server/start! srv-opts))]
    (try
      (wait-daemon-ready! rt 15000)
      (f {:rt (str rt)
          :dd (str dd)
          :runtime-starts runtime-starts
          :router-starts router-starts
          :srv-future srv-future})
      (finally
        (try (global-client/stop! {:runtime-dir (str rt)}) (catch Throwable _))
        (try (deref srv-future 10000 nil) (catch Throwable _))))))

(defn- req [rt ws-root payload]
  (let [ctx (when ws-root (project/context (str ws-root)))
        resp (global-client/request! ctx payload {:runtime-dir rt :ensure-running? false})]
    (when-not (:ok resp)
      (throw (ex-info (or (:error resp) "Request failed") (or resp {}))))
    resp))

(deftest phase-1-base-sharing-and-single-sidecar-pool
  (let [tmp (temp-dir "llm-context-e2e-p1-")
        rt (.resolve tmp "rt")
        dd (.resolve tmp "dd")]
    (try
      (let [{:keys [clones]} (init-bare-and-clones! (.resolve tmp "repo1") "c1" "c2")
            c1 (get clones "c1")
            c2 (get clones "c2")
            repo2 (.resolve tmp "repo2")]
        (Files/createDirectories (.resolve repo2 "src/other")
                                 (make-array java.nio.file.attribute.FileAttribute 0))
        (git! repo2 "init" "-b" "main")
        (configure-git-user! repo2)
        (spit (str (.resolve repo2 "src/other/alpha.clj"))
              "(ns other.alpha)\n(defn ping [] :pong)\n")
        (git! repo2 "add" ".")
        (git! repo2 "commit" "-m" "other")

        (with-test-daemon rt dd {}
          (fn [{:keys [runtime-starts]}]
            ;; 1. First query on c1 builds shared base snapshot.
            (let [r1 (req (str rt) c1 {:op :query :subcommand "stats" :args []})
                  t0 (System/nanoTime)
                  ;; 2. Immediate query on c2 hits shared base directly (<200ms).
                  r2 (req (str rt) c2 {:op :query :subcommand "stats" :args []})
                  elapsed-ms (/ (- (System/nanoTime) t0) 1000000.0)
                  f1 (req (str rt) c1 {:op :query :subcommand "find-symbol" :args ["compute-report"]})
                  f2 (req (str rt) c2 {:op :query :subcommand "find-symbol" :args ["compute-report"]})]
              (is (= :base (get-in r1 [:meta :source])))
              (is (= :base (get-in r2 [:meta :source])))
              (is (= 0 (get-in r2 [:meta :overlay-files])))
              (is (= (get-in r1 [:meta :repo-id]) (get-in r2 [:meta :repo-id])))
              (is (= (get-in r1 [:meta :base-sha]) (get-in r2 [:meta :base-sha])))
              (is (< elapsed-ms 200.0) (str "Expected instant base hit <200ms, got " elapsed-ms))

              ;; Repo-relative :file, caller-resolved :workspace-file
              (let [hit1 (first (:value f1))
                    hit2 (first (:value f2))]
                (is (= "src/app/core.clj" (:file hit1)))
                (is (= (:file hit1) (:file hit2)))
                (is (= (str (.normalize (.resolve c1 "src/app/core.clj"))) (:workspace-file hit1)))
                (is (= (str (.normalize (.resolve c2 "src/app/core.clj"))) (:workspace-file hit2))))

              ;; Zero .llm-context/ pollution in either clone
              (is (not (Files/exists (.resolve c1 ".llm-context") (make-array LinkOption 0))))
              (is (not (Files/exists (.resolve c2 ".llm-context") (make-array LinkOption 0))))

              ;; Second distinct repo shares single daemon & single sidecar
              (let [r3 (req (str rt) repo2 {:op :query :subcommand "stats" :args []})
                    st (req (str rt) nil {:op :service-status :all? true})]
                (is (not= (get-in r1 [:meta :repo-id]) (get-in r3 [:meta :repo-id])))
                (is (= 2 (count (get-in st [:value :loaded-repos]))))
                (is (= 1 @runtime-starts)))))))
      (finally
        (delete-tree! tmp)))))

(deftest phase-2-per-workspace-overlay-isolation-and-cross-boundary-edges
  (let [tmp (temp-dir "llm-context-e2e-p2-")
        rt (.resolve tmp "rt")
        dd (.resolve tmp "dd")]
    (try
      (let [{:keys [clones]} (init-bare-and-clones! (.resolve tmp "repo") "ws-a" "ws-b" "ws-c")
            ws-a (get clones "ws-a")
            ws-b (get clones "ws-b")
            ws-c (get clones "ws-c")]
        (with-test-daemon rt dd {}
          (fn [_]
            ;; Warm base cleanly from ws-c first
            (let [base-stats (req (str rt) ws-c {:op :query :subcommand "stats" :args []})]
              (is (= :base (get-in base-stats [:meta :source]))))

            ;; Workspace A adds a new file calling a base symbol (uncommitted)
            (spit (str (.resolve ws-a "src/app/audit.clj"))
                  (str "(ns app.audit\n"
                       "  (:require [app.math :as math]))\n\n"
                       "(defn audit-sum\n"
                       "  \"Verify regional ledger sum.\"\n"
                       "  [xs]\n"
                       "  (+ 1 (math/sum-values xs)))\n"))

            ;; Workspace B deletes src/app/format.clj and renames compute-report -> generate-ledger-report
            (Files/delete (.resolve ws-b "src/app/format.clj"))
            (spit (str (.resolve ws-b "src/app/core.clj"))
                  (str "(ns app.core\n"
                       "  (:require [app.math :as math]))\n\n"
                       "(defn generate-ledger-report\n"
                       "  \"Compute standalone ledger total.\"\n"
                       "  [xs]\n"
                       "  (math/sum-values xs))\n"))

            ;; Assert Workspace A sees base+overlay + bidirectional cross-boundary edges
            (let [a-audit (req (str rt) ws-a {:op :query :subcommand "find-symbol" :args ["app.audit/audit-sum"]})
                  audit-id (get-in a-audit [:value 0 :id])
                  a-callees (req (str rt) ws-a {:op :query :subcommand "callees" :args [audit-id]})
                  math-sum (req (str rt) ws-a {:op :query :subcommand "find-symbol" :args ["app.math/sum-values"]})
                  sum-id (get-in math-sum [:value 0 :id])
                  a-callers (req (str rt) ws-a {:op :query :subcommand "callers" :args [sum-id]})
                  a-outline (req (str rt) ws-a {:op :query :subcommand "outline" :args ["audit.clj"]})
                  a-files (req (str rt) ws-a {:op :query :subcommand "files" :args ["audit"]})
                  a-ctx (req (str rt) ws-a {:op :context :options {:focus "app.audit/audit-sum"
                                                                    :depth 2
                                                                    :max-tokens 4000
                                                                    :format :edn}})]
              (is (= :base+overlay (get-in a-audit [:meta :source])))
              (is (= 1 (get-in a-audit [:meta :overlay-files])))
              (is (= "src/app/audit.clj" (get-in a-outline [:value :file])))
              (is (= ["app.audit" "audit-sum"]
                     (mapv :name (get-in a-outline [:value :symbols]))))
              (is (= ["src/app/audit.clj"] (mapv :file (:value a-files))))
              (is (some #(= "app.math/sum-values" (:name %)) (:value a-callees)))
              (is (= #{"app.core/compute-report" "app.audit/audit-sum"}
                     (set (map :name (:value a-callers)))))
              (is (seq (get-in a-ctx [:value :focus-resolution :selected]))))

            ;; Assert Workspace B sees deleted file & renamed symbol gone cleanly, zero leakage from ws-a
            (let [b-fmt (req (str rt) ws-b {:op :query :subcommand "find-symbol" :args ["format-total"]})
                  b-old (req (str rt) ws-b {:op :query :subcommand "find-symbol" :args ["compute-report"]})
                  b-new (req (str rt) ws-b {:op :query :subcommand "find-symbol" :args ["generate-ledger-report"]})
                  b-sum (req (str rt) ws-b {:op :query :subcommand "find-symbol" :args ["app.math/sum-values"]})
                  b-callers (req (str rt) ws-b {:op :query :subcommand "callers"
                                                :args [(get-in b-sum [:value 0 :id])]})
                  b-outline (req (str rt) ws-b {:op :query :subcommand "outline" :args ["core.clj"]})
                  b-files-fmt (req (str rt) ws-b {:op :query :subcommand "files" :args ["format"]})
                  b-export (req (str rt) ws-b {:op :export :format :edn})]
              (is (empty? (get-in b-fmt [:value :matches])))
              (is (empty? (get-in b-old [:value :matches])))
              (is (= ["app.core/generate-ledger-report"]
                     (mapv :qualified-name (:value b-new))))
              (is (= ["app.core" "generate-ledger-report"]
                     (mapv :name (get-in b-outline [:value :symbols]))))
              (is (empty? (:value b-files-fmt)))
              (is (= #{"app.core/generate-ledger-report"}
                     (set (map :name (:value b-callers)))))
              (is (not (str/includes? (:value b-export) "audit-sum")))
              (is (not (str/includes? (pr-str b-callers) (str ws-a)))))

            ;; Assert Clean Workspace C still sees unmodified base
            (let [c-fmt (req (str rt) ws-c {:op :query :subcommand "find-symbol" :args ["format-total"]})
                  c-audit (req (str rt) ws-c {:op :query :subcommand "find-symbol" :args ["audit-sum"]})
                  c-files-audit (req (str rt) ws-c {:op :query :subcommand "files" :args ["audit"]})
                  c-files-fmt (req (str rt) ws-c {:op :query :subcommand "files" :args ["format"]})
                  c-export (req (str rt) ws-c {:op :export :format :edn})]
              (is (= :base (get-in c-fmt [:meta :source])))
              (is (= 1 (count (:value c-fmt))))
              (is (empty? (get-in c-audit [:value :matches])))
              (is (empty? (:value c-files-audit)))
              (is (= ["src/app/format.clj"] (mapv :file (:value c-files-fmt))))
              (is (not (str/includes? (:value c-export) (str ws-a))))
              (is (not (str/includes? (:value c-export) (str ws-b)))))

            ;; Verify overlay.edn contains no absolute workspace paths
            (let [repo-id (:repo-id (git/resolve-repo-id ws-a nil))
                  ov-text (Files/readString (paths/overlay-data-path dd repo-id ws-a))]
              (is (not (str/includes? ov-text (str ws-a))))))))
      (finally
        (delete-tree! tmp)))))

(deftest phase-3-delta-lateon-embeddings-gc-import-and-systemd
  (let [tmp (temp-dir "llm-context-e2e-p3-")
        rt (.resolve tmp "rt")
        dd (.resolve tmp "dd")
        sysd (.resolve tmp "systemd")]
    (try
      (let [{:keys [clones]} (init-bare-and-clones! (.resolve tmp "repo") "ws-a" "ws-c")
            ws-a (get clones "ws-a")
            ws-c (get clones "ws-c")
            repo-id (:repo-id (git/resolve-repo-id ws-a nil))]
        (with-test-daemon rt dd {}
          (fn [_]
            ;; Workspace A adds uncommitted file with distinct natural-language doc.
            (spit (str (.resolve ws-a "src/app/reconcile.clj"))
                  (str "(ns app.reconcile\n"
                       "  (:require [app.math :as math]))\n\n"
                       "(defn reconcile-regional-tax\n"
                       "  \"Reconcile anomalous ledger discrepancies across regional tax audits.\"\n"
                       "  [entries]\n"
                       "  (math/sum-values entries))\n"))

            (testing "Delta ColBERT MaxSim + RRF finds uncommitted overlay function"
              (let [hybrid-res (req (str rt) ws-a
                                    {:op :query :subcommand "search"
                                     :args ["anomalous tax audits" "--mode" "hybrid" "--explain"]})
                    lateon-res (req (str rt) ws-a
                                    {:op :query :subcommand "search"
                                     :args ["anomalous tax audits" "--mode" "lateon-only" "--explain"]})
                    h-top (first (get-in hybrid-res [:value :results]))
                    l-top (first (get-in lateon-res [:value :results]))]
                (is (= "app.reconcile/reconcile-regional-tax" (:qualified-name h-top)))
                (is (contains? (:matched-by h-top) :lateon))
                (is (= "app.reconcile/reconcile-regional-tax" (:qualified-name l-top)))
                (is (= #{:lateon} (:matched-by l-top)))
                (is (Files/isRegularFile (paths/overlay-embeddings-path dd repo-id ws-a)
                                         (make-array LinkOption 0))))
              ;; Clean workspace C does NOT see uncommitted ws-a semantic hits
              (let [c-res (req (str rt) ws-c
                               {:op :query :subcommand "search"
                                :args ["anomalous tax audits" "--mode" "lateon-only" "--explain"]})]
                (is (empty? (get-in c-res [:value :results])))))

            (testing "Deleting ws-a allows maintenance gc to reclaim only ws-a overlay"
              (delete-tree! ws-a)
              (let [dry (req (str rt) nil {:op :maintenance-gc
                                           :options {:dry-run? true :overlay-ttl-days 7 :keep-bases 2}})]
                (is (= 1 (count (get-in dry [:value :eligible-overlays]))))
                (is (= :missing-workspace
                       (get-in dry [:value :eligible-overlays 0 :reason]))))
              (let [live (req (str rt) nil {:op :maintenance-gc
                                            :options {:dry-run? false :overlay-ttl-days 7 :keep-bases 2}})]
                (is (= 1 (count (get-in live [:value :removed-overlays]))))
                (is (not (Files/exists (paths/overlay-dir dd repo-id ws-a)
                                       (make-array LinkOption 0))))
                ;; Base snapshot & clean clone remain intact
                (is (= 1 (count (:bases (first (maintenance/list-repos dd))))))
                (is (= :base (get-in (req (str rt) ws-c {:op :query :subcommand "stats" :args []})
                                     [:meta :source])))))))

        (testing "Local database import works into a fresh global store"
          (let [fresh-dd (.resolve tmp "dd-import")
                local-ws (.resolve tmp "repo/ws-c")
                proj (project/context (str local-ws))
                settings (config/defaults)
                sem-index-dir (.resolve (.resolve local-ws ".llm-context/semantic/next-plaid")
                                        "llm-context-v5")
                router-index-dir (.resolve (.resolve local-ws ".llm-context/query-router/next-plaid")
                                           "llm-context-query-shapes-v1")
                chunk-meta (.resolve sem-index-dir "0.metadata.json")
                expected-mtime-ms 1700000000000]
            ((requiring-resolve 'llm-context.analysis.full/analyze!) proj settings nil)
            (is (Files/isRegularFile (.resolve (:db-dir proj) "data.mdb")
                                     (make-array LinkOption 0)))
            ;; Seed 100% semantic coverage plus a stale :degraded watermark and local NextPlaid files.
            (with-open [local-g (store/open proj settings)]
              (store/reset-semantic-state! local-g)
              (let [db (store/database local-g)
                    rows (d/q '[:find ?sid ?fid
                                :where
                                [?s :symbol/id ?sid]
                                [?s :symbol/indexable? true]
                                [?s :symbol/file ?f]
                                [?f :file/id ?fid]]
                              db)
                    now (System/currentTimeMillis)]
                (doseq [[sid fid] rows]
                  (semantic-state/put-indexed!
                   local-g
                   {:provider :lateon-code
                    :symbol-id sid
                    :file-id fid
                    :document-hash "sha256:0000000000000000000000000000000000000000000000000000000000000000"
                    :model-revision (get-in settings [:semantic :lateon-code :model-revision])
                    :document-version (get-in settings [:semantic :lateon-code :document-version] 5)
                    :chunk-count 1
                    :updated-at now}))
                (semantic-state/record-watermark!
                 local-g
                 {:provider :lateon-code
                  :state :degraded
                  :last-error "/mnt/c: Input/output error"
                  :last-error-at 1000
                  :index-generation "gen-import-test-1"
                  :graph-revision (semantic-document/graph-revision (store/database local-g))})))
            (Files/createDirectories sem-index-dir (make-array FileAttribute 0))
            (spit (str (.resolve sem-index-dir "metadata.json")) "{\"num_documents\":3}\n")
            (spit (str (.resolve sem-index-dir "metadata.db")) "sqlite-main")
            (spit (str (.resolve sem-index-dir "metadata.db-wal")) "sqlite-wal-bytes")
            (spit (str chunk-meta) "[{\"llm_symbol_id\":\"test\"}]\n")
            (Files/setLastModifiedTime chunk-meta (FileTime/fromMillis expected-mtime-ms))
            (Files/createDirectories router-index-dir (make-array FileAttribute 0))
            (spit (str (.resolve router-index-dir "metadata.json")) "{\"num_documents\":3}\n")

            (let [imported (maintenance/import-local! fresh-dd (str local-ws) settings nil)
                  target-db-dir (paths/base-db-dir fresh-dd (:repo-id imported) (:base-sha imported))
                  target-sem-dir (.resolve (paths/shared-semantic-index-dir fresh-dd)
                                           (:semantic-index-name imported))
                  target-router-dir (.resolve (paths/shared-router-index-dir fresh-dd)
                                              "llm-context-query-shapes-v1")
                  copied-chunk-meta (.resolve target-sem-dir "0.metadata.json")]
              (is (true? (:verified? imported)))
              (is (true? (:semantic-imported? imported)))
              (is (true? (:router-imported? imported)))
              (is (true? (:watermark-reset? imported)))
              (is (Files/isRegularFile (.resolve target-db-dir "data.mdb")
                                       (make-array LinkOption 0)))
              (is (Files/isRegularFile (.resolve target-sem-dir "metadata.db")
                                       (make-array LinkOption 0)))
              (is (Files/isRegularFile (.resolve target-sem-dir "metadata.db-wal")
                                       (make-array LinkOption 0)))
              (is (Files/isRegularFile copied-chunk-meta (make-array LinkOption 0)))
              (is (= expected-mtime-ms
                     (.toMillis (Files/getLastModifiedTime copied-chunk-meta
                                                            (make-array LinkOption 0)))))
              (is (Files/isRegularFile (.resolve target-router-dir "metadata.json")
                                       (make-array LinkOption 0)))
              (with-open [global-g (store/open
                                    (repo/base-project-context fresh-dd (:repo-id imported)
                                                               (:base-sha imported) local-ws nil)
                                    (repo/base-config fresh-dd (:repo-id imported)
                                                      (:base-sha imported) settings))]
                (let [meta (store/graph-metadata global-g)
                      wm (semantic-state/watermark global-g :lateon-code)]
                  (is (= (:semantic-index-name imported)
                         (:llm-context/semantic-index-name meta)))
                  (is (not= "llm-context-v5" (:llm-context/semantic-index-name meta)))
                  (is (= :idle (:semantic.watermark/state wm)))
                  (is (= "gen-import-test-1" (:semantic.watermark/index-generation wm)))
                  (is (nil? (:semantic.watermark/last-error wm)))
                  (is (nil? (:semantic.watermark/last-error-at wm)))))
              ;; Local .llm-context/ artifacts remain intact as rollback backup
              (is (Files/isRegularFile (.resolve sem-index-dir "metadata.db-wal")
                                       (make-array LinkOption 0)))
              ;; Attempting second import rejects cleanly
              (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                    #"already exists"
                                    (maintenance/import-local! fresh-dd (str local-ws) settings nil))))))

        (testing "systemd unit rendering and install/uninstall"
          (let [res (systemd/install! {:systemd-dir (str sysd)
                                       :executable "/opt/bin/llm-context"
                                       :enable? false})]
            (is (Files/isRegularFile (Paths/get (:socket-unit res) (make-array String 0))
                                     (make-array LinkOption 0)))
            (is (Files/isRegularFile (Paths/get (:service-unit res) (make-array String 0))
                                     (make-array LinkOption 0)))
            (let [sock-txt (Files/readString (Paths/get (:socket-unit res) (make-array String 0)))
                  srv-txt (Files/readString (Paths/get (:service-unit res) (make-array String 0)))]
              (is (str/includes? sock-txt "ListenStream=%t/llm-context/service.sock"))
              (is (str/includes? srv-txt "ExecStart=/opt/bin/llm-context service foreground --global --systemd-socket")))
            (let [uninstalled (systemd/uninstall! {:systemd-dir (str sysd)
                                                   :skip-systemctl? true})]
              (is (= 2 (count (:removed uninstalled))))
              (is (not (Files/exists (.resolve sysd "llm-context.socket")
                                     (make-array LinkOption 0))))))))
      (finally
        (delete-tree! tmp)))))

(deftest phase-3-concurrent-multi-worktree-queries
  (let [tmp (temp-dir "llm-context-e2e-conc-")
        rt (.resolve tmp "rt")
        dd (.resolve tmp "dd")]
    (try
      (let [{:keys [clones]} (init-bare-and-clones! (.resolve tmp "repo") "w1" "w2" "w3")
            w1 (get clones "w1")
            w2 (get clones "w2")
            w3 (get clones "w3")]
        (spit (str (.resolve w2 "src/app/w2_only.clj"))
              "(ns app.w2-only)\n(defn w2-fn [] :w2)\n")
        (spit (str (.resolve w3 "src/app/w3_only.clj"))
              "(ns app.w3-only)\n(defn w3-fn [] :w3)\n")
        (with-test-daemon rt dd {}
          (fn [_]
            (let [workers
                  [(future
                     (dotimes [_ 8]
                       (let [r (req (str rt) w1 {:op :query :subcommand "find-symbol" :args ["compute-report"]})]
                         (is (= :base (get-in r [:meta :source])))
                         (is (= 1 (count (:value r)))))))
                   (future
                     (dotimes [_ 8]
                       (let [r (req (str rt) w2 {:op :query :subcommand "find-symbol" :args ["w2-fn"]})
                             absent (req (str rt) w2 {:op :query :subcommand "find-symbol" :args ["w3-fn"]})]
                         (is (= :base+overlay (get-in r [:meta :source])))
                         (is (= "app.w2-only/w2-fn" (:qualified-name (first (:value r)))))
                         (is (every? #(= "src/app/w2_only.clj" (:file %)) (:value r)))
                         (is (empty? (get-in absent [:value :matches]))))))
                   (future
                     (dotimes [_ 8]
                       (let [ctx (req (str rt) w3 {:op :context :options {:focus "app.w3-only/w3-fn"
                                                                          :depth 1
                                                                          :max-tokens 2000
                                                                          :format :edn}})]
                         (is (= :base+overlay (get-in ctx [:meta :source])))
                         (is (seq (get-in ctx [:value :focus-resolution :selected]))))))]]
              (doseq [w workers]
                @w)))))
      (finally
        (delete-tree! tmp)))))

(deftest phase-1-real-child-jvm-autostart-flock-race-and-version-replacement
  (let [tmp (temp-dir "llm-context-e2e-proc-")
        rt (.resolve tmp "rt")
        dd (.resolve tmp "dd")
        repo (.resolve tmp "repo")]
    (try
      (Files/createDirectories (.resolve repo "src/app")
                               (make-array java.nio.file.attribute.FileAttribute 0))
      (git! repo "init" "-b" "main")
      (configure-git-user! repo)
      (write-project-files! repo)
      (git! repo "add" ".")
      (git! repo "commit" "-m" "init")

      (let [opts {:runtime-dir (str rt)
                  :data-dir (str dd)
                  :disable-sidecars? true}]
        ;; Concurrent ensure-running! calls serialize on @service.start.lock and yield one PID
        (let [f1 (future (global-client/ensure-running! opts))
              f2 (future (global-client/ensure-running! opts))
              d1 @f1
              d2 @f2
              pid1 (:pid d1)]
          (is (= pid1 (:pid d2)))
          (is (not= pid1 (lifecycle/current-pid)))
          (is (lifecycle/pid-alive? pid1))

          ;; Query over real Unix domain socket works cleanly without .llm-context/
          (let [resp (global-client/request!
                      (project/context (str repo))
                      {:op :query :subcommand "stats" :args []}
                      (assoc opts :ensure-running? false))]
            (is (true? (:ok resp)))
            (is (= :base (get-in resp [:meta :source])))
            (is (not (Files/exists (.resolve repo ".llm-context") (make-array LinkOption 0)))))

          ;; Simulated version mismatch triggers drain, exit of old PID, and restart with new PID
          (lifecycle/write-descriptor!
           rt (assoc d1 :version "0.0.0-old" :application-version "0.0.0-old"))
          (is (= :version-mismatch (:status (global-client/probe opts))))
          (let [d3 (global-client/ensure-running! opts)
                pid3 (:pid d3)]
            (is (not= pid1 pid3))
            (is (not (lifecycle/pid-alive? pid1)))
            (is (lifecycle/pid-alive? pid3)))

          ;; Stop cleans descriptor, socket, and child process
          (global-client/stop! opts)
          (is (= :absent (:status (global-client/probe opts))))
          (is (not (Files/exists (paths/socket-path rt) (make-array LinkOption 0))))))
      (finally
        (try (global-client/stop! {:runtime-dir (str rt)}) (catch Throwable _))
        (delete-tree! tmp)))))

(deftest overlay-stats-languages-and-files-stay-consistent
  (let [tmp (temp-dir "llm-context-e2e-stats-")
        rt (.resolve tmp "rt")
        dd (.resolve tmp "dd")]
    (try
      (let [bare (.resolve tmp "origin.git")
            seed (.resolve tmp "seed")
            c1 (.resolve tmp "c1")]
        (Files/createDirectories bare (make-array FileAttribute 0))
        (git! bare "init" "--bare" "-b" "main")
        (git! tmp "clone" (str bare) (str seed))
        (configure-git-user! seed)
        (Files/createDirectories (.resolve seed "src/app") (make-array FileAttribute 0))
        (spit (str (.resolve seed "src/app/a.cljc")) "(ns app.a)\n(defn fa [x] x)\n")
        (spit (str (.resolve seed "src/app/b.cljc")) "(ns app.b)\n(defn fb [x] x)\n")
        (spit (str (.resolve seed "src/app/c.clj")) "(ns app.c)\n(defn fc [x] x)\n")
        (git! seed "add" ".")
        (git! seed "commit" "-m" "initial")
        (git! seed "push" "-u" "origin" "main")
        (git! tmp "clone" (str bare) (str c1))
        (configure-git-user! c1)

        (with-test-daemon rt dd {}
          (fn [_]
            (let [base-stats (req (str rt) c1 {:op :query :subcommand "stats" :args []})]
              (is (= :base (get-in base-stats [:meta :source])))
              (is (= 3 (get-in base-stats [:value :files])))
              (is (= {:language/clojure 1 :language/clojure-common 2}
                     (get-in base-stats [:value :languages]))))

            ;; Modify both .cljc files: counts must NOT double-count :language/clojure-common
            (spit (str (.resolve c1 "src/app/a.cljc")) "(ns app.a)\n(defn fa [x] (inc x))\n")
            (spit (str (.resolve c1 "src/app/b.cljc")) "(ns app.b)\n(defn fb [x] (dec x))\n")
            (let [mod-stats (req (str rt) c1 {:op :query :subcommand "stats" :args []})]
              (is (= :base+overlay (get-in mod-stats [:meta :source])))
              (is (= 2 (get-in mod-stats [:meta :overlay-files])))
              (is (= 3 (get-in mod-stats [:value :files])))
              (is (= {:language/clojure 1 :language/clojure-common 2}
                     (get-in mod-stats [:value :languages])))
              (is (= (get-in mod-stats [:value :files])
                     (reduce + 0 (vals (get-in mod-stats [:value :languages]))))))

            ;; Delete one .cljc file and add one .janet file: old language decrements, no zeros
            (Files/delete (.resolve c1 "src/app/b.cljc"))
            (spit (str (.resolve c1 "src/app/d.janet")) "(defn fd [x] (+ x 1))\n")
            (let [del-add-stats (req (str rt) c1 {:op :query :subcommand "stats" :args []})]
              (is (= :base+overlay (get-in del-add-stats [:meta :source])))
              (is (= 3 (get-in del-add-stats [:value :files])))
              (is (= {:language/clojure 1 :language/clojure-common 1 :language/janet 1}
                     (get-in del-add-stats [:value :languages])))
              (is (= (get-in del-add-stats [:value :files])
                     (reduce + 0 (vals (get-in del-add-stats [:value :languages])))))))))
      (finally
        (delete-tree! tmp)))))

(defn- big-clj-source
  ([edited-fn00? include-fn19? shift-lines?]
   (big-clj-source edited-fn00? include-fn19? shift-lines? false))
  ([edited-fn00? include-fn19? shift-lines? edit-batch?]
   (str "(ns app.big)\n\n"
        (when shift-lines? "\n\n\n")
        "(defn fn-00\n"
        (if edited-fn00?
          "  \"Modified stage zero behavior for overfetchtok urgent calibration.\"\n"
          "  \"Baseline stage zero behavior for bigpipeline coreflow overfetchtok urgent calibration.\"\n")
        "  [x]\n  (+ x " (if edited-fn00? 100 0) "))\n\n"
        (str/join
         "\n"
         (for [i (range 1 (if include-fn19? 20 19))]
           (format (str "(defn fn-%02d\n"
                        "  \"Process stage %02d for bigpipeline coreflow overfetchtok%s.\"\n"
                        "  [x]\n  (+ x %d))\n")
                   i i (if (or (<= i 9) (= i 19)) " urgent" "")
                   (if (and edit-batch? (<= i 9)) (+ 100 i) i)))))))

(defn- scoring-semantic-client [docs-atom search-calls-atom]
  (reify semantic-index/SemanticIndex
    (index-health [_] {:healthy? true :model-ready? true :version-ready? true :ready? true})
    (ensure-index! [_] {:created? false})
    (add-documents! [_ ds]
      (doseq [d ds]
        (swap! docs-atom assoc (:id d) d))
      {:ok true})
    (delete-symbols! [_ ids]
      (let [id-set (set ids)]
        (swap! docs-atom #(into {} (remove (fn [[_ d]] (contains? id-set (:symbol-id d))) %))))
      {:ok true})
    (indexed-documents [_ ids]
      (let [id-set (set ids)]
        (->> (vals @docs-atom)
             (filter #(contains? id-set (:symbol-id %)))
             vec)))
    (indexed-chunk-count [_ sym-id doc-hash]
      (count (filter #(and (= sym-id (:symbol-id %))
                           (or (nil? doc-hash) (= doc-hash (:document-hash %))))
                     (vals @docs-atom))))
    (search-text [_ query opts]
      (swap! search-calls-atom conj {:query query :top-k (:top-k opts)})
      (let [q-toks (distinct (re-seq #"[a-z0-9_-]+" (str/lower-case (or query ""))))]
        (->> (vals @docs-atom)
             (remove #(= "semantic-generation" (:file-id %)))
             (keep (fn [d]
                     (let [txt (str/lower-case (or (:text d) ""))
                           score (double (count (filter #(str/includes? txt %) q-toks)))]
                       (when (pos? score)
                         {:document-id (:id d)
                          :score score
                          :metadata {:llm_symbol_id (:symbol-id d)
                                     :llm_file_id (:file-id d)
                                     :llm_document_hash (:document-hash d)
                                     :llm_model_revision (:model-revision d)
                                     :llm_document_version (:document-version d)
                                     :llm_chunk_index (:chunk-index d)}}))))
             (sort-by (juxt (comp - :score) :document-id))
             (take (long (or (:top-k opts) 100)))
             vec)))
    (close-index! [_] nil)))

(deftest overlay-symbol-level-doc-hash-reuse-delta-lateon-and-overfetch
  (let [tmp (temp-dir "llm-context-e2e-doc-hash-")
        rt (.resolve tmp "rt")
        dd (.resolve tmp "dd")]
    (try
      (let [bare (.resolve tmp "origin.git")
            seed (.resolve tmp "seed")
            ws-a (.resolve tmp "ws-a")
            ws-c (.resolve tmp "ws-c")
            docs-atom (atom {})
            search-calls (atom [])
            encoded-docs (atom [])
            client (scoring-semantic-client docs-atom search-calls)
            encode-fn (fn [texts opts]
                        (when (= :document (:input-type opts))
                          (swap! encoded-docs into texts))
                        (deterministic-encode-fn texts opts))
            settings (-> (config/defaults)
                         (assoc-in [:semantic :providers] [:lateon-code])
                         (assoc-in [:semantic :lateon-code :enabled] true)
                         (assoc-in [:semantic :lateon-code :idle-poll-ms] 50)
                         (assoc-in [:context :query-router :enabled] false)
                         (assoc-in [:context :candidate-reranker :enabled] false))]
        (Files/createDirectories bare (make-array FileAttribute 0))
        (git! bare "init" "--bare" "-b" "main")
        (git! tmp "clone" (str bare) (str seed))
        (configure-git-user! seed)
        (Files/createDirectories (.resolve seed "src/app") (make-array FileAttribute 0))
        (spit (str (.resolve seed "src/app/big.clj")) (big-clj-source false true false))
        (spit (str (.resolve seed "src/app/extra.clj"))
              (str "(ns app.extra)\n\n"
                   (str/join "\n"
                             (for [i (range 90)]
                               (format "(defn extra-%02d\n  \"Helper %02d for overfetchtok batching.\"\n  [x]\n  (+ x %d))\n"
                                       i i i)))))
        (git! seed "add" ".")
        (git! seed "commit" "-m" "initial")
        (git! seed "push" "-u" "origin" "main")
        (doseq [c [ws-a ws-c]]
          (git! tmp "clone" (str bare) (str c))
          (configure-git-user! c))

        (with-test-daemon rt dd
          {:settings settings
           :encode-fn encode-fn
           :runtime-factory (fn [_ _]
                              {:status :ready
                               :client client
                               :client-for-index (fn [_] client)
                               :endpoint "http://127.0.0.1:0"
                               :inference {:accelerator :cpu :quantization :int8}})}
          (fn [_]
            ;; Warm base cleanly from ws-c and wait until background worker finishes indexing all 60+ symbols
            (req (str rt) ws-c {:op :query :subcommand "stats" :args []})
            (let [deadline (+ (System/currentTimeMillis) 15000)]
              (loop []
                (let [st (req (str rt) ws-c {:op :semantic-status})]
                  (when-not (and (= :complete (get-in st [:value :completeness]))
                                 (>= (get-in st [:value :indexed] 0) 110))
                    (when (>= (System/currentTimeMillis) deadline)
                      (throw (ex-info "Timed out waiting for base semantic indexing in test" st)))
                    (Thread/sleep 50)
                    (recur)))))

            (testing "1. Unchanged functions inside a modified overlay file reuse base LateOn embeddings"
              (spit (str (.resolve ws-a "src/app/big.clj")) (big-clj-source true true true))
              (reset! encoded-docs [])
              (reset! search-calls [])
              (let [res (req (str rt) ws-a
                             {:op :query :subcommand "search"
                              :args ["bigpipeline coreflow" "--mode" "lateon-only" "--explain"]})
                    hits (get-in res [:value :results])
                    by-qname (into {} (map (juxt :qualified-name identity)) hits)
                    ret (get-in res [:value :retrieval])]
                (is (= :complete (:overlay-semantic-freshness ret)))
                ;; app.big namespace + fn-01..fn-19 = 20 unchanged symbols in big.clj reuse base hashes
                (is (>= (:overlay-reused-base-symbols ret) 19))
                ;; Only modified fn-00 needed delta encoding (never the 19 untouched siblings)
                (is (= 1 (count @encoded-docs)))
                (is (str/includes? (first @encoded-docs) "fn-00"))
                (doseq [i (range 1 20)
                        :let [qn (format "app.big/fn-%02d" i)
                              hit (get by-qname qn)]]
                  (is hit (str "Missing untouched base LateOn hit for " qn))
                  (is (contains? (:matched-by hit) :lateon))
                  (is (= (str (.normalize (.resolve ws-a "src/app/big.clj")))
                         (:workspace-file hit))))))

            (testing "2. Brand-new overlay function without overlapping identifier tokens ranks via LateOn"
              (spit (str (.resolve ws-a "src/app/settlement.clj"))
                    (str "(ns app.settlement)\n\n"
                         "(defn reconcile-clearinghouse-settlement\n"
                         "  \"Cryptographic escrow ledger verification across clearinghouses.\"\n"
                         "  [tx]\n  tx)\n"))
              (let [res (req (str rt) ws-a
                             {:op :query :subcommand "search"
                              :args ["cryptographic escrow verification" "--mode" "lateon-only" "--explain"]})
                    top (first (get-in res [:value :results]))]
                (is (= "app.settlement/reconcile-clearinghouse-settlement" (:qualified-name top)))
                (is (= #{:lateon} (:matched-by top)))
                (is (= (str (.normalize (.resolve ws-a "src/app/settlement.clj")))
                       (:workspace-file top)))))

            (testing "3. Deleted overlay symbol is excluded from FTS & LateOn while staying live in clean checkout"
              (spit (str (.resolve ws-a "src/app/big.clj")) (big-clj-source true false true))
              (let [a-lateon (req (str rt) ws-a
                                  {:op :query :subcommand "search"
                                   :args ["fn-19 bigpipeline" "--mode" "lateon-only" "--explain"]})
                    a-hybrid (req (str rt) ws-a
                                  {:op :query :subcommand "search"
                                   :args ["fn-19" "--mode" "hybrid" "--explain"]})
                    c-lateon (req (str rt) ws-c
                                  {:op :query :subcommand "search"
                                   :args ["fn-19 bigpipeline" "--mode" "lateon-only" "--explain"]})]
                (is (not-any? #(= "app.big/fn-19" (:qualified-name %))
                              (get-in a-lateon [:value :results])))
                (is (not-any? #(= "app.big/fn-19" (:qualified-name %))
                              (get-in a-hybrid [:value :results])))
                (is (some #(and (= "app.big/fn-19" (:qualified-name %))
                                (contains? (:matched-by %) :lateon))
                          (get-in c-lateon [:value :results])))))

            (testing "4. High stale rejections trigger bounded base over-fetch"
              (reset! search-calls [])
              (let [res (req (str rt) ws-a
                             {:op :query :subcommand "search"
                              :args ["overfetchtok urgent" "--mode" "lateon-only" "--explain"]})
                    ret (get-in res [:value :retrieval])
                    top-ks (mapv :top-k @search-calls)]
                (is (not (:base-overfetched? ret)))
                (is (= [100] top-ks))
                ;; fn-00 (modified) and fn-19 (deleted) rejected in base without redundant over-fetch
                (is (= 2 (:rejected-stale-candidate-count ret))))
              (spit (str (.resolve ws-a "src/app/big.clj")) (big-clj-source true false true true))
              (reset! search-calls [])
              (let [res (req (str rt) ws-a
                             {:op :query :subcommand "search"
                              :args ["overfetchtok urgent" "--mode" "lateon-only" "--explain"]})
                    ret (get-in res [:value :retrieval])
                    top-ks (mapv :top-k @search-calls)]
                (is (true? (:base-overfetched? ret)))
                (is (= 122 (:base-overfetch-candidate-count ret)))
                (is (= [100 122] top-ks))
                ;; fn-00..fn-09 (modified) and fn-19 (deleted) rejected in base
                (is (= 11 (:rejected-stale-candidate-count ret))))))))
      (finally
        (delete-tree! tmp)))))

(defn- send-cli-fast-unix! [rt token cwd args]
  (let [desc (edn/read-string (slurp (str (paths/descriptor-path (Paths/get (str rt) (make-array String 0))))))
        sock (or (:socket-path desc) (:socket desc))]
    (with-open [ch (SocketChannel/open StandardProtocolFamily/UNIX)]
      (.connect ch (UnixDomainSocketAddress/of (str sock)))
      (let [writer (OutputStreamWriter. (Channels/newOutputStream ch) "UTF-8")
            reader (BufferedReader. (InputStreamReader. (Channels/newInputStream ch) "UTF-8"))]
        (.write writer (str (pr-str {:op :cli-fast
                                     :protocol-version 2
                                     :token (or token (:token desc))
                                     :cwd (str cwd)
                                     :args (vec args)})
                            "\n"))
        (.flush writer)
        (json/read-str (.readLine reader) :key-fn keyword)))))

(deftest cli-fast-unix-socket-executes-readonly-and-falls-back-on-writes
  (let [tmp (temp-dir "llm-context-e2e-cli-fast-")
        rt (.resolve tmp "rt")
        dd (.resolve tmp "dd")]
    (try
      (let [{:keys [clones]} (init-bare-and-clones! (.resolve tmp "repo") "c1")
            ws (get clones "c1")]
        (with-test-daemon rt dd {}
          (fn [_]
            (let [stats-resp (send-cli-fast-unix! rt nil ws ["query" "stats"])
                  stats-edn (edn/read-string (:stdout stats-resp))]
              (is (= 0 (:exit-code stats-resp)))
              (is (= "" (:stderr stats-resp)))
              (is (pos? (:entities stats-edn))))
            (let [rel-resp (send-cli-fast-unix! rt nil tmp ["-C" "repo/c1" "query" "find-symbol" "compute-report"])]
              (is (= 0 (:exit-code rel-resp)))
              (is (str/includes? (:stdout rel-resp) "app.core/compute-report")))
            (let [svc-resp (send-cli-fast-unix! rt nil tmp ["service" "status"])]
              (is (= 0 (:exit-code svc-resp)))
              (is (str/includes? (:stdout svc-resp) ":pid")))
            (is (= {:fallback true}
                   (send-cli-fast-unix! rt nil ws ["analyze" "--full"])))
            (is (= {:fallback true}
                   (send-cli-fast-unix! rt nil ws ["--local" "query" "stats"])))
            (is (= {:fallback true}
                   (send-cli-fast-unix! rt nil ws ["export" "--output" "graph.edn"])))
            (spit (str (.resolve ws "src/app/modes.clj"))
                  (str "(ns app.modes)\n\n"
                       "(def supported-modes\n"
                       "  \"Supported execution modes.\"\n"
                       "  #{:fast :safe})\n"))
            (let [ctx-resp (req (str rt) ws
                                {:op :context
                                 :options {:focus "supported modes"
                                           :intent? true
                                           :intent-rerank? true
                                           :depth 2
                                           :max-tokens 1200
                                           :format :markdown}})]
              (is (:ok ctx-resp))
              (is (str/includes? (:value ctx-resp) "supported-modes"))))) )
      (finally
        (delete-tree! tmp)))))

(deftest overlay-max-sim-score-and-parallel-scoring-match-reference
  (let [make-emb (fn [tokens dim seed]
                   (let [arr (float-array (* tokens dim))]
                     (dotimes [i (alength arr)]
                       (aset-float arr i (float (/ (- (mod (+ seed (* i 17)) 41) 20) 19.0))))
                     {:tokens tokens :dimension dim :values arr}))
        ref-max-sim (fn [{qt :tokens qd :dimension ^floats qv :values}
                         {dt :tokens dd :dimension ^floats dv :values}]
                      (reduce + 0.0
                              (for [qi (range qt)]
                                (apply max
                                       (for [di (range dt)]
                                         (reduce + 0.0
                                                 (for [k (range qd)]
                                                   (* (double (aget qv (+ (* qi qd) k)))
                                                      (double (aget dv (+ (* di dd) k)))))))))))
        q-odd (make-emb 3 127 7)
        d-odd (make-emb 5 127 13)
        expected-odd (ref-max-sim q-odd d-odd)
        actual-odd (overlay-semantic/max-sim-score q-odd d-odd)
        q-par (make-emb 4 128 3)
        entries (mapv (fn [idx]
                        {:chunk-key idx
                         :embedding (make-emb 6 128 (+ 11 (* idx 5)))})
                      (range 70))
        ^doubles parallel-scores (#'overlay-semantic/score-overlay-entries q-par entries)]
    (is (< (Math/abs (- (double actual-odd) (double expected-odd))) 1.0e-5))
    (is (= 70 (alength parallel-scores)))
    (dotimes [idx 70]
      (let [expected (overlay-semantic/max-sim-score q-par (:embedding (nth entries idx)))]
        (is (< (Math/abs (- (aget parallel-scores idx) (double expected))) 1.0e-9))))))

(deftest force-full-analysis-removes-base-analysis-staging
  (let [tmp (temp-dir "llm-context-e2e-staging-reset-")
        rt (.resolve tmp "rt")
        dd (.resolve tmp "dd")]
    (try
      (let [{:keys [clones]} (init-bare-and-clones! (.resolve tmp "repo") "c1")
            c1 (get clones "c1")]
        (with-test-daemon rt dd {}
          (fn [_]
            (let [r1 (req (str rt) c1 {:op :query :subcommand "stats" :args []})
                  repo-id (get-in r1 [:meta :repo-id])
                  base-sha (get-in r1 [:meta :base-sha])
                  staging-dir (.resolve (paths/base-state-dir dd repo-id base-sha)
                                        "analysis-staging")
                  stale-marker (.resolve staging-dir "stale-shard.edn.gz")]
              (Files/createDirectories staging-dir
                                       (make-array java.nio.file.attribute.FileAttribute 0))
              (spit (str stale-marker) "stale")
              (is (Files/exists stale-marker (make-array LinkOption 0)))
              (let [rebuild (req (str rt) c1 {:op :analyze :full? true})]
                (is (:ok rebuild))
                (is (not (Files/exists stale-marker (make-array LinkOption 0)))))))))
      (finally
        (delete-tree! tmp)))))

(deftest overlay-semantic-score-calibration-handles-small-and-divergent-pools
  (let [base-5 (mapv (fn [s] {:score s :metadata {:llm_symbol_id (str "b" s)}})
                     [3.5 3.4 3.3 3.2 3.1])
        small-ov [{:score 4.0 :metadata {:llm_symbol_id "o1"}}]
        scaled-small (merged-query/calibrate-overlay-semantic-scores base-5 small-ov)
        large-ov (mapv (fn [s] {:score s :metadata {:llm_symbol_id (str "o" s)}})
                       [7.0 5.0 3.0 2.0 1.0])
        scaled-large (merged-query/calibrate-overlay-semantic-scores base-5 large-ov)
        custom-scaled (merged-query/calibrate-overlay-semantic-scores
                       base-5 small-ov {:quantization-scale 0.75})]
    (is (< (Math/abs (- (* 4.0 0.99) (:score (first scaled-small)))) 1e-6))
    (is (< (Math/abs (- (* 7.0 0.99) (:score (first scaled-large)))) 1e-6))
    (is (< (Math/abs (- (* 1.0 0.99) (:score (last scaled-large)))) 1e-6))
    (is (< (Math/abs (- 3.0 (:score (first custom-scaled)))) 1e-6))
    (is (= small-ov (merged-query/calibrate-overlay-semantic-scores [] small-ov)))))

(deftest v5-thin-dispatcher-base-and-overlay-document-hash-parity
  (let [tmp (temp-dir "llm-context-e2e-v5-parity-")
        rt (.resolve tmp "rt")
        dd (.resolve tmp "dd")]
    (try
      (let [bare (.resolve tmp "origin.git")
            seed (.resolve tmp "seed")
            ws-a (.resolve tmp "ws-a")
            ws-c (.resolve tmp "ws-c")
            docs-atom (atom {})
            search-calls (atom [])
            encoded-docs (atom [])
            client (scoring-semantic-client docs-atom search-calls)
            encode-fn (fn [texts opts]
                        (when (= :document (:input-type opts))
                          (swap! encoded-docs into texts))
                        (deterministic-encode-fn texts opts))
            settings (-> (config/defaults)
                         (assoc-in [:semantic :providers] [:lateon-code])
                         (assoc-in [:semantic :lateon-code :enabled] true)
                         (assoc-in [:semantic :lateon-code :idle-poll-ms] 50)
                         (assoc-in [:context :query-router :enabled] false)
                         (assoc-in [:context :candidate-reranker :enabled] false))]
        (Files/createDirectories bare (make-array FileAttribute 0))
        (git! bare "init" "--bare" "-b" "main")
        (git! tmp "clone" (str bare) (str seed))
        (configure-git-user! seed)
        (Files/createDirectories (.resolve seed "src/app") (make-array FileAttribute 0))
        (spit (str (.resolve seed "src/app/callee.clj"))
              (str "(ns app.callee)\n\n"
                   "(defn verify-hmac-bearer\n"
                   "  \"Verify cryptographic HMAC bearer signature.\"\n"
                   "  [tok]\n"
                   "  tok)\n"))
        (spit (str (.resolve seed "src/app/dispatch.clj"))
              (str "(ns app.dispatch\n"
                   "  (:require [app.callee :as callee]))\n\n"
                   "(defn route-auth\n"
                   "  [tok]\n"
                   "  (callee/verify-hmac-bearer tok))\n\n"
                   "(defn sibling-flag [] :v1)\n"))
        (git! seed "add" ".")
        (git! seed "commit" "-m" "initial")
        (git! seed "push" "-u" "origin" "main")
        (doseq [c [ws-a ws-c]]
          (git! tmp "clone" (str bare) (str c))
          (configure-git-user! c))
        (with-test-daemon rt dd
          {:settings settings
           :encode-fn encode-fn
           :runtime-factory (fn [_ _]
                              {:status :ready
                               :client client
                               :client-for-index (fn [_] client)
                               :endpoint "http://127.0.0.1:0"
                               :inference {:accelerator :cpu :quantization :int8}})}
          (fn [_]
            (req (str rt) ws-c {:op :query :subcommand "stats" :args []})
            (let [deadline (+ (System/currentTimeMillis) 15000)]
              (loop []
                (let [st (req (str rt) ws-c {:op :semantic-status})]
                  (when-not (and (= :complete (get-in st [:value :completeness]))
                                 (>= (get-in st [:value :indexed] 0) 5))
                    (when (>= (System/currentTimeMillis) deadline)
                      (throw (ex-info "Timed out waiting for base semantic indexing in v5 parity test" st)))
                    (Thread/sleep 50)
                    (recur)))))
            ;; Untouched thin dispatcher route-auth calls callee/verify-hmac-bearer in base DB;
            ;; editing sibling-flag puts dispatch.clj in overlay and must reuse route-auth's v5 hash.
            (spit (str (.resolve ws-a "src/app/dispatch.clj"))
                  (str "(ns app.dispatch\n"
                       "  (:require [app.callee :as callee]))\n\n"
                       "(defn route-auth\n"
                       "  [tok]\n"
                       "  (callee/verify-hmac-bearer tok))\n\n"
                       "(defn sibling-flag [] :v2)\n"))
            (reset! encoded-docs [])
            (let [res (req (str rt) ws-a
                           {:op :query :subcommand "search"
                            :args ["cryptographic hmac bearer signature" "--mode" "lateon-only" "--explain"]})
                  hits (get-in res [:value :results])
                  ret (get-in res [:value :retrieval])
                  route-hit (first (filter #(= "app.dispatch/route-auth" (:qualified-name %)) hits))]
              (is (= :complete (:overlay-semantic-freshness ret)))
              ;; app.dispatch namespace + route-auth reuse exact base v5 hashes
              (is (>= (:overlay-reused-base-symbols ret) 2))
              ;; Only modified sibling-flag needed delta encoding
              (is (= 1 (count @encoded-docs)))
              (is (str/includes? (first @encoded-docs) "sibling-flag"))
              ;; Thin dispatcher route-auth is discoverable via callee summary docstring via base LateOn
              (is route-hit "Expected route-auth hit via v5 callee summary enrichment")
              (is (contains? (:matched-by route-hit) :lateon))))))
      (finally
        (delete-tree! tmp)))))
