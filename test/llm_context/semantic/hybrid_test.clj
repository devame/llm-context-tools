(ns llm-context.semantic.hybrid-test
  (:require [clojure.test :refer [deftest is]]
            [llm-context.config :as config]
            [llm-context.query :as query]
            [llm-context.query-test :as fixture]
            [llm-context.semantic.fake-index :as fake]
            [llm-context.semantic.hybrid :as hybrid]
            [llm-context.semantic.index :as index]
            [llm-context.semantic.reconcile :as reconcile]
            [llm-context.semantic.state :as state]
            [llm-context.store :as store]))

(def settings
  (assoc-in (config/defaults) [:semantic :providers] [:lateon-code]))

(defn graph-fixture []
  (update (fixture/fixture) :entities
          (fn [entities]
            (mapv (fn [entity]
                    (if (= :entity.type/symbol (:entity/type entity))
                      (assoc entity
                             :symbol/scope :scope/top-level
                             :symbol/role :role/definition
                             :symbol/indexable? true)
                      entity))
                  entities))))

(defn indexed [symbol-id file-id hash]
  {:provider reconcile/provider
   :symbol-id symbol-id
   :file-id file-id
   :document-hash hash
   :model-revision
   (get-in settings [:semantic :lateon-code :model-revision])
   :document-version
   (get-in settings [:semantic :lateon-code :document-version])
   :chunk-count 2
   :updated-at 10})

(defn candidate [symbol-id file-id hash chunk score]
  {:document-id chunk
   :score score
   :metadata
   {:llm_symbol_id symbol-id
    :llm_file_id file-id
    :llm_document_hash hash
    :llm_model_revision
    (get-in settings [:semantic :lateon-code :model-revision])
    :llm_document_version
    (get-in settings [:semantic :lateon-code :document-version])
    :llm_chunk_index chunk}})

(deftest semantic-only-result-is-hydrated-from-the-graph
  (let [{:keys [project file entities]} (graph-fixture)
        client (fake/create)]
    (store/with-store [graph project settings]
      (store/replace-file! graph file entities)
      (state/put-indexed!
       graph (indexed "symbol:caller" (:file/id file) "sha256:caller"))
      (fake/set-search-results!
       client [(candidate "symbol:caller" (:file/id file)
                          "sha256:caller" 0 10.0)])
      (let [result (query/search graph client settings
                                 "retry network request")]
        (is (= ["symbol:caller"] (mapv :id result)))
        (is (= #{:lateon} (:matched-by (first result))))
        (is (= "src/a.clj" (:file (first result))))))))

(deftest source-preference-reorders-fresh-results-without-changing-scores
  (let [{:keys [project file entities]} (graph-fixture)
        client (fake/create)
        test-file (assoc file
                         :file/id "file:test/a_test.clj"
                         :file/path "test/a_test.clj")
        test-symbol
        {:entity/type :entity.type/symbol
         :symbol/id "symbol:test-reset"
         :symbol/name "reset-password-test"
         :symbol/qualified-name "sample-test/reset-password-test"
         :symbol/kind :symbol.kind/function
         :symbol/file (:file/id test-file)
         :symbol/platform :clj
         :symbol/analyzer :test
         :symbol/scope :scope/top-level
         :symbol/role :role/definition
         :symbol/indexable? true
         :source/start-line 1 :source/start-column 1
         :source/end-line 2 :source/end-column 1}]
    (store/with-store [graph project settings]
      (store/replace-file! graph file entities)
      (store/replace-file! graph test-file [test-symbol])
      (state/put-indexed!
       graph (indexed "symbol:test-reset" (:file/id test-file) "sha256:test"))
      (state/put-indexed!
       graph (indexed "symbol:caller" (:file/id file) "sha256:caller"))
      (fake/set-search-results!
       client [(candidate "symbol:test-reset" (:file/id test-file)
                          "sha256:test" 0 10.0)
               (candidate "symbol:caller" (:file/id file)
                          "sha256:caller" 0 9.0)])
      (let [none (query/search-explain
                  graph client settings "reset password"
                  {:mode :lateon-only :source-preference :none})
            production (query/search-explain
                        graph client settings "reset password"
                        {:mode :lateon-only :source-preference :production})
            test-auto (query/search-explain
                       graph client settings "which tests reset passwords?"
                       {:mode :lateon-only :source-preference :auto})
            exact-test (query/search-explain
                        graph client settings "sample-test/reset-password-test"
                        {:mode :lateon-only :source-preference :production})]
        (is (= ["symbol:test-reset" "symbol:caller"]
               (mapv :id (:results none))))
        (is (= ["symbol:caller" "symbol:test-reset"]
               (mapv :id (:results production))))
        (is (= ["symbol:test-reset" "symbol:caller"]
               (mapv :id (:results test-auto))))
        (is (= ["symbol:test-reset" "symbol:caller"]
               (mapv :id (:results exact-test))))
        (is (= [(/ 1.0 (+ hybrid/rrf-k 2.0)) (/ 1.0 (+ hybrid/rrf-k 1.0))]
               (mapv :score (:results production))))
        (is (= :production
               (get-in production [:retrieval :resolved-source-preference])))
        (is (= {:test 1 :production 1}
               (get-in production [:retrieval :source-role-counts])))
        (is (true?
             (get-in production [:retrieval :source-preference-reordered?])))))))

(deftest fts-only-does-not-contact-semantic-sidecar
  (let [{:keys [project file entities]} (graph-fixture)
        failing
        (reify index/SemanticIndex
          (index-health [_] {:ready? true})
          (ensure-index! [_] nil)
          (add-documents! [_ _] nil)
          (delete-symbols! [_ _] nil)
          (indexed-chunk-count [_ _ _] 0)
          (search-text [_ _ _]
            (throw (ex-info "FTS-only contacted LateOn" {})))
          (close-index! [_] nil))]
    (store/with-store [graph project settings]
      (store/replace-file! graph file entities)
      (let [response
            (query/search-explain graph failing settings "persistent database"
                                  {:mode :fts-only})]
        (is (= :fts-only (get-in response [:retrieval :mode])))
        (is (= :not-requested (get-in response [:retrieval :status])))
        (is (= #{:fts} (:matched-by (first (:results response)))))))))

(deftest lateon-only-excludes-lexical-candidates
  (let [{:keys [project file entities]} (graph-fixture)
        client (fake/create)]
    (store/with-store [graph project settings]
      (store/replace-file! graph file entities)
      (state/put-indexed!
       graph (indexed "symbol:callee" (:file/id file) "sha256:callee"))
      (fake/set-search-results!
       client [(candidate "symbol:callee" (:file/id file)
                          "sha256:callee" 0 10.0)])
      (let [response
            (query/search-explain graph client settings "caller"
                                  {:mode :lateon-only})]
        (is (= :lateon-only (get-in response [:retrieval :mode])))
        (is (= ["symbol:callee"] (mapv :id (:results response))))
        (is (= #{:lateon} (:matched-by (first (:results response)))))))))

(deftest search-mode-arguments-are-normalized
  (is (= {:term "where is auth handled?"
          :mode :lateon-only
          :source-preference :auto
          :intent-rerank? false
          :semantic-timeout-ms nil
          :explain? true}
         (query/parse-search-args
          ["where is auth handled?" "--mode" "lateon-only" "--explain"])))
  (is (= :none
         (:source-preference
          (query/parse-search-args
           ["auth" "--source-preference" "none"]))))
  (is (= :production
         (:source-preference
          (query/parse-search-args
           ["where is auth handled?" "--source-preference" "production"]))))
  (is (= 5000
         (:semantic-timeout-ms
          (query/parse-search-args
           ["where is auth handled?" "--semantic-timeout-ms" "5000"]))))
  (is (true?
       (:intent-rerank?
        (query/parse-search-args
         ["where is auth handled?" "--intent-rerank"]))))
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo
       #"Retrieval mode must be one of"
       (query/parse-search-args ["auth" "--mode" "unknown"]))))

(deftest multiple-chunks-collapse-to-the-best-symbol-score
  (let [{:keys [project file entities]} (graph-fixture)
        client (fake/create)]
    (store/with-store [graph project settings]
      (store/replace-file! graph file entities)
      (state/put-indexed!
       graph (indexed "symbol:caller" (:file/id file) "sha256:caller"))
      (fake/set-search-results!
       client [(candidate "symbol:caller" (:file/id file)
                          "sha256:caller" 0 2.0)
               (candidate "symbol:caller" (:file/id file)
                          "sha256:caller" 1 12.0)])
      (is (= 1 (count (query/search graph client settings "network retry")))))))

(deftest pending-dirty-deleted-and-model-mismatched-results-are-rejected
  (let [{:keys [project file entities]} (graph-fixture)
        client (fake/create)]
    (store/with-store [graph project settings]
      (store/replace-file! graph file entities)
      (state/put-indexed!
       graph (indexed "symbol:caller" (:file/id file) "sha256:caller"))
      (fake/set-search-results!
       client [(candidate "symbol:caller" (:file/id file)
                          "sha256:caller" 0 10.0)])
      (state/enqueue-job!
       graph {:provider reconcile/provider
              :symbol-id "symbol:caller" :file-id (:file/id file)
              :operation :upsert :document-hash "sha256:new"
              :available-at 10 :updated-at 10})
      (is (empty? (query/search graph client settings "unmatched concept")))
      (state/cancel-job! graph reconcile/provider "symbol:caller")
      (state/mark-dirty!
       graph {:provider reconcile/provider :file-id (:file/id file)
              :file-hash (:file/content-hash file)
              :operation :upsert :created-at 20})
      (is (empty? (query/search graph client settings "unmatched concept")))
      (state/clear-dirty! graph reconcile/provider (:file/id file))
      (fake/set-search-results!
       client [(assoc-in (candidate "symbol:caller" (:file/id file)
                                    "sha256:caller" 0 10.0)
                         [:metadata :llm_model_revision]
                         (apply str (repeat 40 "a")))])
      (is (empty? (query/search graph client settings "unmatched concept")))
      (store/delete-file! graph (:file/id file))
      (is (empty? (query/search graph client settings "unmatched concept"))))))

(deftest stale-graph-watermark-rejects-semantic-results-but-keeps-fts
  (let [{:keys [project file entities]} (graph-fixture)
        client (fake/create)]
    (store/with-store [graph project settings]
      (store/replace-file! graph file entities)
      (state/put-indexed!
       graph (indexed "symbol:caller" (:file/id file) "sha256:caller"))
      (state/record-watermark!
       graph {:provider reconcile/provider :state :ready
              :graph-revision "sha256:stale"})
      (fake/set-search-results!
       client [(candidate "symbol:caller" (:file/id file)
                          "sha256:caller" 0 10.0)])
      (let [result (query/search graph client settings
                                 "persistent database")]
        (is (= ["symbol:caller"] (mapv :id result)))
        (is (= #{:fts} (:matched-by (first result))))))))

(deftest exact-lexical-match-keeps-priority-and-fuses-provenance
  (let [{:keys [project file entities]} (graph-fixture)
        client (fake/create)]
    (store/with-store [graph project settings]
      (store/replace-file! graph file entities)
      (doseq [[id hash] [["symbol:caller" "sha256:caller"]
                         ["symbol:callee" "sha256:callee"]]]
        (state/put-indexed! graph (indexed id (:file/id file) hash)))
      (fake/set-search-results!
       client [(candidate "symbol:callee" (:file/id file)
                          "sha256:callee" 0 20.0)
               (candidate "symbol:caller" (:file/id file)
                          "sha256:caller" 0 10.0)])
      (let [result (query/search graph client settings "caller")]
        (is (= "symbol:caller" (:id (first result))))
        (is (= #{:fts :lateon} (:matched-by (first result))))))))

(deftest semantic-failure-falls-back-to-datalevin
  (let [{:keys [project file entities]} (graph-fixture)
        failing
        (reify index/SemanticIndex
          (index-health [_] {:ready? true})
          (ensure-index! [_] nil)
          (add-documents! [_ _] nil)
          (delete-symbols! [_ _] nil)
          (indexed-chunk-count [_ _ _] 0)
          (search-text [_ _ _]
            (throw (ex-info "offline" {:retriable? true})))
          (close-index! [_] nil))]
    (store/with-store [graph project settings]
      (store/replace-file! graph file entities)
      (let [result (query/search graph failing settings "persistent database")]
        (is (= ["symbol:caller"] (mapv :id result)))
        (is (= #{:fts} (:matched-by (first result))))))))

(deftest retrieval-explanation-distinguishes-timeouts-errors-and-no-matches
  (let [{:keys [project file entities]} (graph-fixture)
        client
        (fn [error]
          (reify index/SemanticIndex
            (index-health [_] {:ready? true})
            (ensure-index! [_] nil)
            (add-documents! [_ _] nil)
            (delete-symbols! [_ _] nil)
            (indexed-chunk-count [_ _ _] 0)
            (search-text [_ _ _] (throw error))
            (close-index! [_] nil)))]
    (store/with-store [graph project settings]
      (store/replace-file! graph file entities)
      (let [timeout
            (query/search-explain
             graph (client (java.util.concurrent.TimeoutException. "slow"))
             settings "persistent database")
            failure
            (query/search-explain
             graph (client (ex-info "offline" {}))
             settings "persistent database")
            no-matches
            (query/search-explain graph (fake/create) settings
                                  "persistent database")]
        (is (= :timeout (get-in timeout [:retrieval :status])))
        (is (= :error (get-in failure [:retrieval :status])))
        (is (= :no-matches (get-in no-matches [:retrieval :status])))
        (is (= ["symbol:caller"] (mapv :id (:results timeout))))
        (is (= 0 (get-in timeout [:retrieval :raw-candidate-count])))))))

(deftest fresh-and-stale-candidate-counts-are-observable
  (let [{:keys [project file entities]} (graph-fixture)
        client (fake/create)]
    (store/with-store [graph project settings]
      (store/replace-file! graph file entities)
      (state/put-indexed!
       graph (indexed "symbol:caller" (:file/id file) "sha256:caller"))
      (fake/set-search-results!
       client [(candidate "symbol:caller" (:file/id file)
                          "sha256:caller" 0 10.0)
               (candidate "symbol:callee" (:file/id file)
                          "sha256:stale" 0 9.0)])
      (let [retrieval
            (:retrieval
             (query/search-explain graph client settings "semantic concept"))]
        (is (= :ok (:status retrieval)))
        (is (= 2 (:raw-candidate-count retrieval)))
        (is (= 1 (:accepted-fresh-candidate-count retrieval)))
        (is (= 1 (:rejected-stale-candidate-count retrieval)))))))

(deftest interactive-deadline-allows-a-subsecond-lateon-response
  (let [{:keys [project file entities]} (graph-fixture)
        slow
        (reify index/SemanticIndex
          (index-health [_] {:ready? true})
          (ensure-index! [_] nil)
          (add-documents! [_ _] nil)
          (delete-symbols! [_ _] nil)
          (indexed-chunk-count [_ _ _] 0)
          (search-text [_ _ _]
            (Thread/sleep 600)
            [])
          (close-index! [_] nil))]
    (is (= 1500 (get-in settings
                        [:semantic :lateon-code :query-timeout-ms])))
    (store/with-store [graph project settings]
      (store/replace-file! graph file entities)
      (let [retrieval
            (:retrieval
             (query/search-explain graph slow settings
                                   "persistent database"))]
        (is (= :no-matches (:status retrieval)))
        (is (>= (:latency-ms retrieval) 500))
        (is (= 0 (:raw-candidate-count retrieval)))))))

(deftest per-request-timeout-and-candidate-count-reach-the-semantic-provider
  (let [seen (atom nil)
        client
        (reify index/SemanticIndex
          (index-health [_] {:ready? true})
          (ensure-index! [_] nil)
          (add-documents! [_ _] nil)
          (delete-symbols! [_ _] nil)
          (indexed-chunk-count [_ _ _] 0)
          (search-text [_ _ options]
            (reset! seen options)
            [])
          (close-index! [_] nil))
        attempt (query/semantic-search-attempt
                 client settings "list endpoint modules"
                 {:mode :hybrid :semantic-timeout-ms 5000
                  :candidate-count 100})]
    (is (= {:top-k 100 :timeout-ms 5000} @seen))
    (is (= 5000 (:requested-timeout-ms attempt)))
    (is (= 5000 (:effective-timeout-ms attempt)))))

(deftest fuse-ranked-ids-prioritizes-top-single-channel-collapses-cljc-and-damps-containers
  (let [make-noise (fn [prefix offset n]
                     (into {}
                           (map (fn [i]
                                  [(str "symbol:" prefix "-" i)
                                   {:id (str "symbol:" prefix "-" i)
                                    :name (str prefix "-" i)
                                    :qualified-name (str "n/" prefix "-" i)
                                    :file "src/noise.clj"
                                    :kind :symbol.kind/function
                                    :platform :clj}]))
                           (range offset (+ offset n))))
        symbols (merge (make-noise "lex" 0 30)
                       (make-noise "sem" 0 30)
                       {"symbol:dual-tail" {:id "symbol:dual-tail"
                                            :name "dual-tail"
                                            :qualified-name "n/dual-tail"
                                            :file "src/noise.clj"
                                            :kind :symbol.kind/function
                                            :platform :clj}
                        "symbol:top-sem" {:id "symbol:top-sem"
                                          :name "ovrdbf-handler"
                                          :qualified-name "a/ovrdbf-handler"
                                          :file "src/a.clj"
                                          :kind :symbol.kind/function
                                          :platform :clj}
                        "symbol:cljc-clj" {:id "symbol:cljc-clj"
                                           :name "shared-fn"
                                           :qualified-name "common/shared-fn"
                                           :file "src/common.cljc"
                                           :kind :symbol.kind/function
                                           :platform :clj}
                        "symbol:cljc-cljs" {:id "symbol:cljc-cljs"
                                            :name "shared-fn"
                                            :qualified-name "common/shared-fn"
                                            :file "src/common.cljc"
                                            :kind :symbol.kind/function
                                            :platform :cljs}
                        "symbol:ns-container" {:id "symbol:ns-container"
                                               :name "common"
                                               :qualified-name "common"
                                               :file "src/common.cljc"
                                               :kind :symbol.kind/namespace
                                               :platform :clj}})
        ;; With top-sem #1 semantic and cljc sharing rank across FTS/LateOn,
        ;; verify rank-1 semantic beats rank-30 dual noise and cljc collapses once.
        results (hybrid/fuse-ranked-ids
                 symbols "override handler flow"
                 (concat (map #(str "symbol:lex-" %) (range 29)) ["symbol:dual-tail"])
                 (concat ["symbol:top-sem" "symbol:cljc-clj" "symbol:cljc-cljs"]
                         (map #(str "symbol:sem-" %) (range 28))
                         ["symbol:dual-tail"]))]
    (is (= "symbol:top-sem" (:id (first results))))
    (let [shared (first (filter #(= "common/shared-fn" (:qualified-name %)) results))]
      (is (= 1 (count (filter #(= "common/shared-fn" (:qualified-name %)) results))))
      (is (= [:clj :cljs] (:platforms shared))))
    (let [damped-only (hybrid/fuse-ranked-ids
                       (select-keys symbols ["symbol:ns-container" "symbol:top-sem"])
                       "override handler flow"
                       ["symbol:ns-container"]
                       ["symbol:top-sem"])]
      (is (= "symbol:top-sem" (:id (first damped-only)))))
    (let [both-chans (hybrid/fuse-ranked-ids
                      symbols "shared handler flow"
                      ["symbol:cljc-clj"]
                      ["symbol:cljc-cljs"])]
      (is (= 1 (count both-chans)))
      (is (= #{:fts :lateon} (:matched-by (first both-chans))))
      (is (= [:clj :cljs] (:platforms (first both-chans)))))))

(deftest keyword-queries-prefer-dual-literal-bridge-and-avoid-prose-semantic-boost
  (let [symbols {"symbol:bridge" {:id "symbol:bridge"
                                  :name "normalize-cl-options"
                                  :qualified-name "state/normalize-cl-options"
                                  :file "src/state.janet"
                                  :literals "DLYJOB_LOOP_REPEAT :dlyjob-loop-repeat"
                                  :kind :symbol.kind/function
                                  :platform :janet}
                 "symbol:single" {:id "symbol:single"
                                  :name "alpha-pass"
                                  :qualified-name "state/alpha-pass"
                                  :file "src/state.janet"
                                  :literals ":dlyjob-loop-repeat"
                                  :kind :symbol.kind/function
                                  :platform :janet}
                 "symbol:prose-sem" {:id "symbol:prose-sem"
                                     :name "select-transport"
                                     :qualified-name "worker/select-transport"
                                     :file "src/worker.clj"
                                     :kind :symbol.kind/function
                                     :platform :clj}
                 "symbol:prose-lex" {:id "symbol:prose-lex"
                                     :name "worker-helper"
                                     :qualified-name "worker/worker-helper"
                                     :file "src/helper.clj"
                                     :kind :symbol.kind/function
                                     :platform :clj}}
        kw-results (hybrid/fuse-ranked-ids
                    symbols ":dlyjob-loop-repeat"
                    ["symbol:single" "symbol:bridge"]
                    ["symbol:single" "symbol:bridge"])
        prose-results (hybrid/fuse-ranked-ids
                       symbols "choose between wasm worker and native server"
                       ["symbol:prose-lex"]
                       ["symbol:prose-sem"])
        kw-only-top-lex-vs-sem (hybrid/fuse-ranked-ids
                                symbols ":dlyjob-loop-repeat"
                                ["symbol:bridge"]
                                ["symbol:single"])]
    (is (= "symbol:bridge" (:id (first kw-results))))
    (is (> (:score (first kw-results)) (:score (second kw-results))))
    (is (= "symbol:bridge" (:id (first kw-only-top-lex-vs-sem))))
    (is (= "symbol:prose-sem" (:id (first prose-results))))
    (is (> (:score (first prose-results)) (:score (second prose-results))))))

(deftest score-aware-hybrid-fusion-breaks-rrf-ties-without-changing-lateon-only
  (let [symbols {"symbol:a" {:id "symbol:a"
                             :name "persist-session!"
                             :qualified-name "app.storage/persist-session!"
                             :file "src/app/storage.cljs"
                             :doc "Write session record to storage."
                             :kind :symbol.kind/function
                             :platform :cljs}
                 "symbol:b" {:id "symbol:b"
                             :name "helper"
                             :qualified-name "app.util/helper"
                             :file "src/app/util.cljs"
                             :doc "Helper wrapper around persist session."
                             :kind :symbol.kind/function
                             :platform :cljs}}
        ;; Both have symmetric rank sums (lex=[b a], sem=[a b]), so plain RRF ties.
        tied-plain (hybrid/fuse-ranked-ids
                    symbols "persist session"
                    ["symbol:b" "symbol:a"]
                    ["symbol:a" "symbol:b"])
        score-aware (hybrid/fuse-ranked-ids
                     symbols "persist session"
                     ["symbol:b" "symbol:a"]
                     ["symbol:a" "symbol:b"]
                     {:semantic-score-by-id {"symbol:a" 19.0 "symbol:b" 10.0}})
        lateon-only (hybrid/fuse-ranked-ids
                     symbols "persist session"
                     []
                     ["symbol:a" "symbol:b"])]
    (is (= (:score (first tied-plain)) (:score (second tied-plain))))
    (is (= "symbol:a" (:id (first score-aware))))
    (is (> (:score (first score-aware)) (:score (second score-aware))))
    (is (= [(/ 1.0 (+ hybrid/rrf-k 1.0)) (/ 1.0 (+ hybrid/rrf-k 2.0))]
           (mapv :score lateon-only)))))

(deftest alias-damping-and-verbatim-literal-preference
  (let [symbols {"symbol:alias" {:id "symbol:alias"
                                 :name "handle-multi-program-evaluate"
                                 :qualified-name "mmrun/handle-multi-program-evaluate"
                                 :file "src/mmrun.cljs"
                                 :kind :symbol.kind/variable
                                 :doc "Alias for mmrun.queue/handle-multi-program-evaluate. Start queue."
                                 :platform :cljs}
                 "symbol:impl" {:id "symbol:impl"
                                :name "handle-multi-program-evaluate"
                                :qualified-name "mmrun.queue/handle-multi-program-evaluate"
                                :file "src/mmrun/queue.cljs"
                                :kind :symbol.kind/function
                                :doc "Start queue."
                                :platform :cljs}
                 "symbol:verbatim" {:id "symbol:verbatim"
                                    :name "prepare-external-input!"
                                    :qualified-name "eval/prepare-external-input!"
                                    :file "src/external.janet"
                                    :literals ":happy-path-mode"
                                    :kind :symbol.kind/function
                                    :platform :janet}
                 "symbol:cross" {:id "symbol:cross"
                                 :name "happy-toggle"
                                 :qualified-name "ui/happy-toggle"
                                 :file "src/ui.cljs"
                                 :literals "HAPPY_PATH_MODE"
                                 :kind :symbol.kind/function
                                 :platform :cljs}
                 "symbol:lower-lex-sem" {:id "symbol:lower-lex-sem"
                                         :name "new-cl-state"
                                         :qualified-name "state/new-cl-state"
                                         :file "src/state.janet"
                                         :literals ":happy-path-mode"
                                         :kind :symbol.kind/function
                                         :platform :janet}
                 "symbol:happy-ui" {:id "symbol:happy-ui"
                                    :name "happy-path-toggle"
                                    :qualified-name "ui/happy-path-toggle"
                                    :file "src/input.cljs"
                                    :literals ":happy-path-mode"
                                    :kind :symbol.kind/function
                                    :platform :cljs}
                 "symbol:pad-1" {:id "symbol:pad-1" :name "p1" :qualified-name "p/p1"
                                 :file "src/p.janet" :literals ":happy-path-mode"
                                 :kind :symbol.kind/function :platform :janet}
                 "symbol:pad-2" {:id "symbol:pad-2" :name "p2" :qualified-name "p/p2"
                                 :file "src/p.janet" :literals ":happy-path-mode"
                                 :kind :symbol.kind/function :platform :janet}
                 "symbol:pad-3" {:id "symbol:pad-3" :name "p3" :qualified-name "p/p3"
                                 :file "src/p.janet" :literals ":happy-path-mode"
                                 :kind :symbol.kind/function :platform :janet}
                 "symbol:pad-4" {:id "symbol:pad-4" :name "p4" :qualified-name "p/p4"
                                 :file "src/p.janet" :literals ":happy-path-mode"
                                 :kind :symbol.kind/function :platform :janet}
                 "symbol:sem-1" {:id "symbol:sem-1" :name "s1" :qualified-name "s/s1"
                                 :file "src/s.janet" :literals ":happy-path-mode"
                                 :kind :symbol.kind/function :platform :janet}
                 "symbol:sem-2" {:id "symbol:sem-2" :name "s2" :qualified-name "s/s2"
                                 :file "src/s.janet" :literals ":happy-path-mode"
                                 :kind :symbol.kind/function :platform :janet}
                 "symbol:sem-3" {:id "symbol:sem-3" :name "s3" :qualified-name "s/s3"
                                 :file "src/s.janet" :literals ":happy-path-mode"
                                 :kind :symbol.kind/function :platform :janet}
                 "symbol:sem-4" {:id "symbol:sem-4" :name "s4" :qualified-name "s/s4"
                                 :file "src/s.janet" :literals ":happy-path-mode"
                                 :kind :symbol.kind/function :platform :janet}}
        alias-vs-impl (hybrid/fuse-ranked-ids
                       symbols "queue multi program evaluate"
                       ["symbol:alias" "symbol:impl"]
                       ["symbol:alias" "symbol:impl"]
                       {:semantic-score-by-id {"symbol:alias" 15.0 "symbol:impl" 15.0}})
        exact-alias (hybrid/fuse-ranked-ids
                     symbols "mmrun/handle-multi-program-evaluate"
                     ["symbol:alias" "symbol:impl"]
                     ["symbol:alias" "symbol:impl"])
        lit-order (hybrid/fuse-ranked-ids
                   symbols ":happy-path-mode"
                   ["symbol:cross" "symbol:verbatim"]
                   ["symbol:cross" "symbol:verbatim"])
        lit-fts-priority (hybrid/fuse-ranked-ids
                          symbols ":happy-path-mode"
                          ["symbol:pad-1" "symbol:pad-2" "symbol:pad-3"
                           "symbol:verbatim" "symbol:pad-4"
                           "symbol:lower-lex-sem" "symbol:happy-ui"]
                          ["symbol:sem-1" "symbol:sem-2" "symbol:sem-3" "symbol:sem-4"
                           "symbol:happy-ui" "symbol:lower-lex-sem"])]
    (is (= ["symbol:impl" "symbol:alias"] (mapv :id alias-vs-impl)))
    (is (= "symbol:alias" (:id (first exact-alias))))
    (is (= ["symbol:verbatim" "symbol:cross"] (mapv :id lit-order)))
    (is (= "symbol:verbatim"
           (first (filter #(#{"symbol:verbatim" "symbol:lower-lex-sem" "symbol:happy-ui"} %)
                          (mapv :id lit-fts-priority)))))))

(deftest literal-specificity-and-prose-coverage-gating
  (let [many-lits (apply str (interpose " " (concat [":dlyjob-loop-repeat"]
                                                    (map #(str ":opt-" %) (range 38)))))
        lit-symbols {"symbol:focused" {:id "symbol:focused"
                                       :name "standard-cl-panel"
                                       :qualified-name "ui/standard-cl-panel"
                                       :file "src/ui.cljs"
                                       :literals ":a :b :c :d :dlyjob-loop-repeat"
                                       :kind :symbol.kind/function
                                       :platform :cljs}
                     "symbol:bag" {:id "symbol:bag"
                                   :name "new-cl-state"
                                   :qualified-name "state/new-cl-state"
                                   :file "src/state.janet"
                                   :literals many-lits
                                   :kind :symbol.kind/function
                                   :platform :janet}
                     "symbol:pad1" {:id "symbol:pad1" :name "p1" :qualified-name "p/p1"
                                    :file "src/p.janet" :literals ":dlyjob-loop-repeat"
                                    :kind :symbol.kind/function :platform :janet}
                     "symbol:pad2" {:id "symbol:pad2" :name "p2" :qualified-name "p/p2"
                                    :file "src/p.janet" :literals ":dlyjob-loop-repeat"
                                    :kind :symbol.kind/function :platform :janet}
                     "symbol:pad3" {:id "symbol:pad3" :name "p3" :qualified-name "p/p3"
                                    :file "src/p.janet" :literals ":dlyjob-loop-repeat"
                                    :kind :symbol.kind/function :platform :janet}
                     "symbol:pad4" {:id "symbol:pad4" :name "p4" :qualified-name "p/p4"
                                    :file "src/p.janet" :literals ":dlyjob-loop-repeat"
                                    :kind :symbol.kind/function :platform :janet}
                     "symbol:pad5" {:id "symbol:pad5" :name "p5" :qualified-name "p/p5"
                                    :file "src/p.janet" :literals ":dlyjob-loop-repeat"
                                    :kind :symbol.kind/function :platform :janet}}
        lit-ranked (hybrid/fuse-ranked-ids
                    lit-symbols ":dlyjob-loop-repeat"
                    ["symbol:pad1" "symbol:pad2" "symbol:pad3" "symbol:pad4"
                     "symbol:bag" "symbol:pad5" "symbol:focused"]
                    ["symbol:pad1" "symbol:focused" "symbol:pad2" "symbol:pad3"
                     "symbol:pad4" "symbol:bag"])
        prose-symbols {"symbol:accidental" {:id "symbol:accidental"
                                            :name "choose-monmsg-state"
                                            :qualified-name "monmsg/choose-monmsg-state"
                                            :file "src/monmsg.cljs"
                                            :doc "Pick selected state entry."
                                            :kind :symbol.kind/function
                                            :platform :cljs}
                       "symbol:semantic-target" {:id "symbol:semantic-target"
                                                 :name "evaluate-request"
                                                 :qualified-name "eval/evaluate-request"
                                                 :file "src/eval.cljs"
                                                 :doc "Dispatch WASM worker or native server API."
                                                 :kind :symbol.kind/function
                                                 :platform :cljs}
                       "symbol:high-cov-lex" {:id "symbol:high-cov-lex"
                                              :name "wasm-native-server-evaluation"
                                              :qualified-name "eval/wasm-native-server-evaluation"
                                              :file "src/eval.cljs"
                                              :doc "Choose WASM worker or native server for evaluation."
                                              :kind :symbol.kind/function
                                              :platform :cljs}
                       "symbol:s1" {:id "symbol:s1" :name "s1" :qualified-name "s/s1"
                                    :file "src/s.cljs" :kind :symbol.kind/function :platform :cljs}
                       "symbol:s2" {:id "symbol:s2" :name "s2" :qualified-name "s/s2"
                                    :file "src/s.cljs" :kind :symbol.kind/function :platform :cljs}
                       "symbol:s3" {:id "symbol:s3" :name "s3" :qualified-name "s/s3"
                                    :file "src/s.cljs" :kind :symbol.kind/function :platform :cljs}
                       "symbol:s4" {:id "symbol:s4" :name "s4" :qualified-name "s/s4"
                                    :file "src/s.cljs" :kind :symbol.kind/function :platform :cljs}
                       "symbol:s5" {:id "symbol:s5" :name "s5" :qualified-name "s/s5"
                                    :file "src/s.cljs" :kind :symbol.kind/function :platform :cljs}
                       "symbol:s6" {:id "symbol:s6" :name "s6" :qualified-name "s/s6"
                                    :file "src/s.cljs" :kind :symbol.kind/function :platform :cljs}}
        prose-query "choose between the WASM worker and the native server for evaluation"
        prose-ranked (hybrid/fuse-ranked-ids
                      prose-symbols prose-query
                      ["symbol:accidental" "symbol:high-cov-lex"]
                      ["symbol:s1" "symbol:s2" "symbol:s3" "symbol:s4"
                       "symbol:s5" "symbol:s6" "symbol:semantic-target"]
                      {:semantic-score-by-id {"symbol:s1" 20.0 "symbol:s2" 19.0
                                              "symbol:s3" 18.0 "symbol:s4" 17.0
                                              "symbol:s5" 16.0 "symbol:s6" 15.0
                                              "symbol:semantic-target" 14.5}})
        prose-ids (mapv :id prose-ranked)
        high-cov-first (hybrid/fuse-ranked-ids
                        prose-symbols prose-query
                        ["symbol:high-cov-lex" "symbol:accidental"]
                        ["symbol:s1" "symbol:s2" "symbol:s3" "symbol:s4"
                         "symbol:s5" "symbol:s6" "symbol:semantic-target"]
                        {:semantic-score-by-id {"symbol:s1" 20.0 "symbol:s2" 19.0
                                                "symbol:s3" 18.0 "symbol:s4" 17.0
                                                "symbol:s5" 16.0 "symbol:s6" 15.0
                                                "symbol:semantic-target" 14.5}})]
    (is (< (.indexOf (mapv :id lit-ranked) "symbol:focused")
           (.indexOf (mapv :id lit-ranked) "symbol:bag")))
    (is (< (.indexOf prose-ids "symbol:semantic-target")
           (.indexOf prose-ids "symbol:accidental")))
    (is (< (.indexOf prose-ids "symbol:high-cov-lex")
           (.indexOf prose-ids "symbol:accidental")))
    (is (< (.indexOf (mapv :id high-cov-first) "symbol:high-cov-lex")
           (.indexOf (mapv :id high-cov-first) "symbol:semantic-target")))))

(deftest production-centrality-and-private-prior-apply-only-in-hybrid-tier2
  (let [symbols {"symbol:hub" {:id "symbol:hub"
                               :name "helper-alpha"
                               :qualified-name "app.core/helper-alpha"
                               :file "src/app/core.cljs"
                               :doc "Core helper routine."
                               :kind :symbol.kind/function
                               :platform :cljs}
                 "symbol:priv" {:id "symbol:priv"
                                :name "helper-beta"
                                :qualified-name "app.core/helper-beta"
                                :file "src/app/core.cljs"
                                :doc "Core helper routine."
                                :private? true
                                :kind :symbol.kind/function
                                :platform :cljs}
                 "symbol:leaf" {:id "symbol:leaf"
                                :name "helper-gamma"
                                :qualified-name "app.core/helper-gamma"
                                :file "src/app/core.cljs"
                                :doc "Core helper routine."
                                :kind :symbol.kind/function
                                :platform :cljs}
                 "symbol:lit-hub" {:id "symbol:lit-hub"
                                   :name "lit-alpha"
                                   :qualified-name "app.core/lit-alpha"
                                   :file "src/app/core.cljs"
                                   :literals ":special-key"
                                   :kind :symbol.kind/function
                                   :platform :cljs}
                 "symbol:lit-leaf" {:id "symbol:lit-leaf"
                                    :name "lit-beta"
                                    :qualified-name "app.core/lit-beta"
                                    :file "src/app/core.cljs"
                                    :literals ":special-key"
                                    :kind :symbol.kind/function
                                    :platform :cljs}}
        caller-counts {"symbol:hub" 8 "symbol:leaf" 0 "symbol:priv" 0
                       "symbol:lit-hub" 10 "symbol:lit-leaf" 0}
        sem-scores {"symbol:hub" 12.0 "symbol:leaf" 12.0 "symbol:priv" 12.0}
        tied-hub-vs-leaf (hybrid/fuse-ranked-ids
                          symbols "core routine"
                          ["symbol:leaf" "symbol:hub"]
                          ["symbol:hub" "symbol:leaf"]
                          {:semantic-score-by-id sem-scores
                           :caller-counts caller-counts})
        tied-leaf-vs-priv (hybrid/fuse-ranked-ids
                           symbols "core routine"
                           ["symbol:priv" "symbol:leaf"]
                           ["symbol:leaf" "symbol:priv"]
                           {:semantic-score-by-id sem-scores
                            :caller-counts caller-counts})
        lateon-only (hybrid/fuse-ranked-ids
                     symbols "core routine"
                     []
                     ["symbol:priv" "symbol:leaf" "symbol:hub"])
        tier1-literal (hybrid/fuse-ranked-ids
                       symbols ":special-key"
                       ["symbol:lit-leaf" "symbol:lit-hub"]
                       ["symbol:lit-leaf" "symbol:lit-hub"]
                       {:semantic-score-by-id {"symbol:lit-hub" 15.0 "symbol:lit-leaf" 10.0}
                        :caller-counts caller-counts})
        tier1-no-callers (hybrid/fuse-ranked-ids
                          symbols ":special-key"
                          ["symbol:lit-leaf" "symbol:lit-hub"]
                          ["symbol:lit-leaf" "symbol:lit-hub"]
                          {:semantic-score-by-id {"symbol:lit-hub" 15.0 "symbol:lit-leaf" 10.0}})]
    (is (= ["symbol:hub" "symbol:leaf"] (mapv :id tied-hub-vs-leaf)))
    (is (= ["symbol:leaf" "symbol:priv"] (mapv :id tied-leaf-vs-priv)))
    (is (= [(/ 1.0 (+ hybrid/rrf-k 1.0))
            (/ 1.0 (+ hybrid/rrf-k 2.0))
            (/ 1.0 (+ hybrid/rrf-k 3.0))]
           (mapv :score lateon-only)))
    (is (= ["symbol:lit-leaf" "symbol:lit-hub"] (mapv :id tier1-literal)))
    (is (= tier1-literal tier1-no-callers))))

(deftest corpus-idf-ranks-distinctive-terms-over-generic-background
  (let [symbols {"symbol:eval" {:id "symbol:eval"
                                :name "evaluate-request"
                                :qualified-name "app.eval/evaluate-request"
                                :file "src/eval.cljs"
                                :doc "Choose between WASM worker and native evaluation transport."
                                :kind :symbol.kind/function
                                :platform :cljs}
                 "symbol:generic" {:id "symbol:generic"
                                   :name "choose-option"
                                   :qualified-name "app.ui/choose-option"
                                   :file "src/ui.cljs"
                                   :doc "Choose option."
                                   :kind :symbol.kind/function
                                   :platform :cljs}}
        extra-noise (map (fn [i]
                           {:id (str "bg:" i) :name (str "choose-" i)
                            :qualified-name (str "bg/choose-" i)
                            :file "src/bg.cljs" :doc "Choose generic item."})
                         (range 40))
        corpus-stats ((requiring-resolve 'llm-context.lexical/build-corpus-stats)
                      (concat (vals symbols) extra-noise))
        ranked (hybrid/fuse-ranked-ids
                symbols
                "choose WASM worker transport evaluation"
                ["symbol:generic" "symbol:eval"]
                ["symbol:generic" "symbol:eval"]
                {:semantic-score-by-id {"symbol:generic" 15.0
                                        "symbol:eval" 14.95}
                 :corpus-stats corpus-stats})]
    (is (= "symbol:eval" (:id (first ranked))))))

(deftest phase2-qpp-calibration-contrastive-and-router-strategy
  (let [symbols {"symbol:lex-winner" {:id "symbol:lex-winner"
                                      :name "native-evaluate-edn"
                                      :qualified-name "wasm/native-evaluate-edn"
                                      :file "src/wasm/api.janet"
                                      :doc "Native WASM EDN evaluation endpoint."
                                      :body-terms "native wasm evaluate edn endpoint request"
                                      :kind :symbol.kind/function
                                      :platform :janet}
                 "symbol:sem-flat-1" {:id "symbol:sem-flat-1"
                                      :name "generic-handler"
                                      :qualified-name "misc/generic-handler"
                                      :file "src/misc.janet"
                                      :doc "Handle generic call."
                                      :kind :symbol.kind/function
                                      :platform :janet}
                 "symbol:sem-flat-2" {:id "symbol:sem-flat-2"
                                      :name "other-handler"
                                      :qualified-name "misc/other-handler"
                                      :file "src/misc.janet"
                                      :doc "Other handler."
                                      :kind :symbol.kind/function
                                      :platform :janet}
                 "symbol:neg-only" {:id "symbol:neg-only"
                                    :name "parse-command"
                                    :qualified-name "cmd/parse-command"
                                    :file "src/parser.janet"
                                    :doc "Parse command text."
                                    :body-terms "parsing command lexer"
                                    :kind :symbol.kind/function
                                    :platform :janet}
                 "symbol:pos-named" {:id "symbol:pos-named"
                                     :name "evaluate-command"
                                     :qualified-name "eval/evaluate-command"
                                     :file "src/eval.janet"
                                     :doc "Evaluate command after parsing."
                                     :kind :symbol.kind/function
                                     :platform :janet}}
        ;; Peaked lexical channel vs flat semantic channel tilts QPP weight toward lexical
        qpp-res (hybrid/fuse-ranked-ids
                 symbols "native wasm evaluate edn endpoint"
                 ["symbol:lex-winner" "symbol:sem-flat-1" "symbol:sem-flat-2"]
                 ["symbol:sem-flat-1" "symbol:sem-flat-2" "symbol:lex-winner"]
                 {:semantic-score-by-id {"symbol:sem-flat-1" 10.02
                                         "symbol:sem-flat-2" 10.01
                                         "symbol:lex-winner" 10.00}
                  :router-strategy :lookup})
        telemetry (::hybrid/telemetry (meta qpp-res))
        ;; Contrastive query damps neg-only while preserving pos-named (which has positive term in name)
        neg-res (hybrid/fuse-ranked-ids
                 (select-keys symbols ["symbol:neg-only" "symbol:pos-named"])
                 "evaluate command behavior rather than parsing tokens"
                 ["symbol:neg-only" "symbol:pos-named"]
                 ["symbol:neg-only" "symbol:pos-named"]
                 {:semantic-score-by-id {"symbol:neg-only" 12.0 "symbol:pos-named" 12.0}})]
    (is (= "symbol:lex-winner" (:id (first qpp-res))))
    (is (= :lookup (:router-strategy telemetry)))
    (is (number? (get-in telemetry [:qpp :semantic-weight])))
    (is (< (get-in telemetry [:qpp :semantic-weight]) 1.6))
    (is (= "symbol:pos-named" (:id (first neg-res))))
    (is (true? (:contrastive (::hybrid/telemetry (meta neg-res))))))
  ;; Shift invariance: constant +100 offset must not change QPP confidence
  (let [flat-low (hybrid/channel-qpp [10.02 10.01 10.00])
        flat-high (hybrid/channel-qpp [110.02 110.01 110.00])
        peaked-low (hybrid/channel-qpp [20.0 5.0 4.9 4.8 4.7 4.6])
        peaked-high (hybrid/channel-qpp [120.0 105.0 104.9 104.8 104.7 104.6])]
    (is (< (Math/abs (- (:conf flat-low) (:conf flat-high))) 1.0e-6))
    (is (< (Math/abs (- (:conf peaked-low) (:conf peaked-high))) 1.0e-6))
    (is (> (:conf peaked-high) (:conf flat-low))))
  ;; PRF skips high-coverage queries and activates on low-coverage vocabulary-mismatch queries
  (let [vocab-syms {"symbol:s1" {:id "symbol:s1" :name "queue-start" :qualified-name "q/start"
                                 :file "src/q.clj" :doc "Enqueue report batch."
                                 :body-terms "preprocessor runf2 runf3" :kind :symbol.kind/function :platform :clj}
                    "symbol:s2" {:id "symbol:s2" :name "queue-step" :qualified-name "q/step"
                                 :file "src/q.clj" :doc "Step report pipeline."
                                 :body-terms "preprocessor runf2 runf3" :kind :symbol.kind/function :platform :clj}
                    "symbol:target" {:id "symbol:target" :name "process-mmrun" :qualified-name "p/process-mmrun"
                                     :file "src/p.clj" :doc "Handle mmrun files."
                                     :body-terms "preprocessor runf2 runf3" :kind :symbol.kind/function :platform :clj}
                    "symbol:exact-cov" {:id "symbol:exact-cov" :name "dlyjob-wait-loop-test"
                                        :qualified-name "t/dlyjob-wait-loop-test"
                                        :file "src/t.clj" :doc "DLYJOB wait loop test."
                                        :body-terms "dowhile mmd unrelated filler"
                                        :kind :symbol.kind/function :platform :clj}}
        high-cov-res (hybrid/fuse-ranked-ids
                      vocab-syms "dlyjob wait loop test"
                      ["symbol:exact-cov" "symbol:s1" "symbol:s2"]
                      ["symbol:s1" "symbol:s2" "symbol:exact-cov"]
                      {:semantic-score-by-id {"symbol:s1" 4.0 "symbol:s2" 3.9 "symbol:exact-cov" 3.8}})
        low-cov-res (hybrid/fuse-ranked-ids
                     vocab-syms "parsed run reports into batch programs"
                     ["symbol:s1" "symbol:s2" "symbol:target"]
                     ["symbol:s1" "symbol:s2" "symbol:target"]
                     {:semantic-score-by-id {"symbol:s1" 3.6 "symbol:s2" 3.5 "symbol:target" 3.4}})]
    (is (false? (get-in (meta high-cov-res) [::hybrid/telemetry :prf :applied?])))
    (is (true? (get-in (meta low-cov-res) [::hybrid/telemetry :prf :applied?])))))

(deftest collapse-chunks-corroboration-and-tie-breaking
  (let [c (fn [sid chunk-idx score]
            {:score score
             :metadata {:llm_symbol_id sid
                        :llm_chunk_index chunk-idx}})
        collapsed (hybrid/collapse-chunks
                   [(c "sym:single" 0 4.0)
                    (c "sym:multi" 1 2.0)
                    (c "sym:multi" 0 4.0)
                    (c "sym:neg2" 0 4.0)
                    (c "sym:neg2" 1 -1.0)
                    (c "sym:tie" 2 3.0)
                    (c "sym:tie" 0 3.0)])
        by-id (into {} (map (fn [x] [(get-in x [:metadata :llm_symbol_id]) x])) collapsed)]
    (is (= 4.0 (:score (get by-id "sym:single"))))
    (is (< (Math/abs (- 4.08 (:score (get by-id "sym:multi")))) 1.0e-9))
    (is (= 4.0 (:score (get by-id "sym:neg2"))))
    (is (= 0 (get-in by-id ["sym:tie" :metadata :llm_chunk_index])))
    (is (= "sym:multi" (get-in (first collapsed) [:metadata :llm_symbol_id])))))

(deftest ranking-weights-and-explain-features
  (let [symbols {"sym:sem" {:id "sym:sem" :name "alpha-dispatch" :qualified-name "app/alpha-dispatch"
                            :file "src/app.clj" :doc "Dispatch alpha events."
                            :body-terms "alpha event router handler" :kind :symbol.kind/function :platform :clj}
                 "sym:lex" {:id "sym:lex" :name "beta-worker" :qualified-name "app/beta-worker"
                            :file "src/app.clj" :doc "Handle worker queue dispatch events."
                            :body-terms "dispatch events worker queue" :kind :symbol.kind/function :platform :clj}
                 "sym:fill" {:id "sym:fill" :name "gamma-noop" :qualified-name "app/gamma-noop"
                             :file "src/app.clj" :doc "Unrelated helper."
                             :body-terms "other misc" :kind :symbol.kind/function :platform :clj}
                 "sym:exact" {:id "sym:exact" :name "worker" :qualified-name "worker"
                              :file "src/app.clj" :doc "Exact name." :kind :symbol.kind/function :platform :clj}}
        default-res (hybrid/fuse-ranked-ids
                     (select-keys symbols ["sym:sem" "sym:lex" "sym:fill"])
                     "handle worker queue dispatch events"
                     ["sym:lex" "sym:sem" "sym:fill"]
                     ["sym:sem" "sym:lex" "sym:fill"]
                     {:semantic-score-by-id {"sym:sem" 6.0 "sym:lex" 3.5 "sym:fill" 2.0}
                      :caller-counts {"sym:sem" 0 "sym:lex" 1 "sym:fill" 0}})
        explained (hybrid/fuse-ranked-ids
                   symbols
                   "handle worker queue dispatch events"
                   ["sym:lex" "sym:sem" "sym:fill" "sym:exact"]
                   ["sym:sem" "sym:lex" "sym:fill"]
                   {:semantic-score-by-id {"sym:sem" 6.0 "sym:lex" 3.5 "sym:fill" 2.0}
                    :caller-counts {"sym:sem" 0 "sym:lex" 1 "sym:fill" 0}
                    :include-features? true})
        reweighted (hybrid/fuse-ranked-ids
                    symbols
                    "handle worker queue dispatch events"
                    ["sym:lex" "sym:sem" "sym:fill" "sym:exact"]
                    ["sym:sem" "sym:lex" "sym:fill"]
                    {:semantic-score-by-id {"sym:sem" 6.0 "sym:lex" 3.5 "sym:fill" 2.0}
                     :caller-counts {"sym:sem" 0 "sym:lex" 1 "sym:fill" 0}
                     :ranking-weights {:sem-scale-prose 0.40 :bm25f-weight 0.0 :field-cov-weight 0.0}})]
    (is (every? #(not (contains? % :features)) default-res))
    (is (every? #(contains? % :features) explained))
    (is (every? #(every? (partial contains? (:features %))
                         [:tier :lex-rrf :sem-rrf :bm25f :norm-bm25f :field-cov
                          :sem-raw :cal-sem :ppr :hub :prf :shape-bonus
                          :prod-callers :caller-centrality :private? :container?
                          :alias? :contrastive-penalty? :stage1-score])
                explained))
    (is (= "sym:sem" (:id (first reweighted))))
    (let [exact-explain (hybrid/fuse-ranked-ids
                         symbols
                         "worker"
                         ["sym:lex" "sym:exact" "sym:sem"]
                         ["sym:sem" "sym:exact" "sym:lex"]
                         {:semantic-score-by-id {"sym:sem" 9.0 "sym:exact" 1.0 "sym:lex" 2.0}
                          :ranking-weights {:sem-scale-short 0.50}
                          :include-features? true})]
      (is (= "sym:exact" (:id (first exact-explain))))
      (is (= 0 (get-in (first exact-explain) [:features :tier]))))))

(deftest search-explain-includes-features-only-when-requested
  (let [{:keys [project file entities]} (graph-fixture)
        client (fake/create)]
    (store/with-store [graph project settings]
      (store/replace-file! graph file entities)
      (state/put-indexed!
       graph (indexed "symbol:caller" (:file/id file) "sha256:caller"))
      (fake/set-search-results!
       client [(candidate "symbol:caller" (:file/id file)
                          "sha256:caller" 0 10.0)])
      (let [default-res (query/search-explain graph client settings "retry network request" {:mode :hybrid})
            explain-res (query/search-explain graph client settings "retry network request"
                                              {:mode :hybrid :include-features? true})]
        (is (seq (:results default-res)))
        (is (every? #(not (contains? % :features)) (:results default-res)))
        (is (seq (:results explain-res)))
        (is (every? #(and (map? (:features %))
                          (number? (get-in % [:features :z-reranker])))
                    (:results explain-res)))))))
