(ns llm-context.main-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [llm-context.analysis.check :as analysis-check]
            [llm-context.analysis.full :as analysis-full]
            [llm-context.cli :as cli]
            [llm-context.config :as config]
            [llm-context.global.client :as global-client]
            [llm-context.global.systemd :as global-systemd]
            [llm-context.main :as main]
            [llm-context.project :as project]
            [llm-context.runtime.setup :as runtime-setup]
            [llm-context.service.client :as service-client]
            [llm-context.service.daemon :as service-daemon]
            [llm-context.service.progress :as analysis-progress]
            [llm-context.storage :as storage]
            [llm-context.store :as store]
            [llm-context.version :as version])
  (:import [java.nio.file Files]))

(deftest basic-command-routing
  (testing "help is the default"
    (let [out (with-out-str (is (zero? (main/run []))))]
      (is (str/includes? out "Usage:"))))
  (testing "version is printable"
    (is (= (str version/value "\n")
           (with-out-str (main/run ["version"])))))
  (testing "unknown commands are usage errors"
    (is (= 2 (main/run ["no-such-command"])))))

(deftest setup-command-forwards-explicit-installation-confirmation
  (let [options (atom nil)]
    (with-redefs [runtime-setup/run!
                  (fn [value]
                    (reset! options value)
                    0)]
      (is (zero? (cli/execute (project/context ".")
                              "setup"
                              ["--install-cudnn" "--yes"]))))
    (is (= {:install-cudnn? true :yes? true} @options))))

(deftest global-argument-parsing
  (is (= {:project "/tmp/example"
          :quiet? true
          :command "analyze"
          :args ["--full"]}
         (cli/parse-args ["--quiet" "analyze" "-C" "/tmp/example" "--full"])))
  (is (= {:project "/tmp/example"
          :quiet? true
          :local? true
          :no-autostart? true
          :repo-id "custom-repo"
          :command "query"
          :args ["stats"]}
         (cli/parse-args ["--local" "--no-autostart" "--repo-id" "custom-repo"
                          "--quiet" "query" "-C" "/tmp/example" "stats"])))
  (is (= {:project "."
          :quiet? false
          :global? true
          :command "service"
          :args ["foreground"]}
         (cli/parse-args ["--global" "service" "foreground"])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo
                        #"requires an identifier"
                        (cli/parse-args ["query" "--repo-id"])))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo
                        #"requires a path"
                        (cli/parse-args ["analyze" "--project"]))))

(deftest context-intent-argument-parsing
  (is (= {:intent? true
          :focus "where is authentication handled?"
          :max-tokens 2000}
         (#'cli/parse-context-args
          ["--intent" "where is authentication handled?"
           "--max-tokens" "2000"]
          {}))))

(deftest analysis-progress-is-timestamped-and-counted
  (let [output
        (with-out-str
          (#'cli/print-analysis-progress!
           {:stage :analyzer-finalize-complete
            :exact-edges 1000 :references 25
            :external 20 :dynamic 2 :ambiguous 1 :unresolved 2}))]
    (is (re-find
         #"\[\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\] Graph quality: 1000 exact edges, 25 references"
         output))))

(deftest counted-analysis-diagnostics-print-once-with-occurrence-total
  (let [diagnostic {:level :warning
                    :kind :clj-kondo-hook-not-found
                    :message "hook files not found: hooks/example/missing"
                    :count 125}]
    (is (= (str "warning clj-kondo-hook-not-found: "
                "hook files not found: hooks/example/missing "
                "(125 occurrences)")
           (#'cli/diagnostic-message diagnostic)))
    (is (= 126 (#'cli/diagnostic-count
                [diagnostic {:kind :binary-file}])))))

(deftest semantic-status-surfaces-accelerator-fallback
  (let [output
        (with-out-str
          (#'cli/print-semantic-summary!
           {:desired 1
            :indexed 0
            :aggregate-analysis {:aggregates 0
                                 :memberships 0
                                 :semantic-documents :partial
                                 :skipped-files 0}
            :runtime {:inference {:accelerator :cpu
                                  :quantization :int8
                                  :fallback-reasons [:cudnn-missing]}}}))]
    (is (str/includes? output "Warning: semantic inference is using cpu/int8"))
    (is (str/includes? output "libcudnn.so.9"))
    (is (str/includes? output "llm-context doctor"))))

(deftest semantic-status-surfaces-runtime-provider-failure
  (let [output
        (with-out-str
          (#'cli/print-semantic-summary!
           {:desired 1
            :indexed 0
            :aggregate-analysis {:aggregates 0
                                 :memberships 0
                                 :semantic-documents :partial
                                 :skipped-files 0}
            :runtime {:runtime-diagnostic
                      {:detail "CUDA was selected, but the runtime could not detect a CUDA-capable device."
                       :action "fix NVIDIA/WSL CUDA device visibility, then restart the service"}}}))]
    (is (str/includes? output "runtime could not detect a CUDA-capable device"))
    (is (str/includes? output "fix NVIDIA/WSL CUDA device visibility"))))

(deftest semantic-status-does-not-repeat-a-batch-local-cuda-warning
  (let [detail "one CUDA compression batch fell back to CPU"
        diagnostic {:kind :cuda-compression-oom
                    :severity :warning
                    :degrades-runtime? false
                    :detail detail
                    :action "keep provider waves visibility bounded"}
        output
        (with-out-str
          (#'cli/print-semantic-summary!
           {:desired 1 :indexed 0
            :aggregate-analysis {:aggregates 0
                                 :memberships 0
                                 :semantic-documents :partial
                                 :skipped-files 0}
            :runtime {:runtime-diagnostic diagnostic}
            :health {:alerts [(assoc diagnostic
                                    :id "semantic-runtime/cuda-compression-oom")]}}))]
    (is (= 1 (count (re-seq (re-pattern detail) output))))
    (is (not (str/includes? output "semantic inference is degraded")))))

(deftest analyze-service-warning-surfaces-runtime-provider-failure
  (with-redefs [service-client/request
                (fn [_ _ _]
                  {:ok true
                   :value
                   {:runtime
                    {:status :ready
                     :runtime-diagnostic
                     {:detail "CUDA was selected, but the runtime could not detect a CUDA-capable device."
                      :action "fix NVIDIA/WSL CUDA device visibility"}}}})]
    (let [warning (#'cli/semantic-service-warning (project/context "."))]
      (is (str/includes? warning "runtime could not detect a CUDA-capable device"))
      (is (str/includes? warning "fix NVIDIA/WSL CUDA device visibility")))))

(deftest validation-errors-identify-the-offending-fact
  (let [entity {:entity/type :entity.type/reference
                :reference/target-text ""}
        error (ex-info
               "Invalid semantic graph entity"
               {:entity entity
                :explain
                {:clojure.spec.alpha/problems
                 [{:path [:reference/target-text]
                   :val ""
                   :pred 'clojure.core/seq}]}})
        output (with-out-str (#'cli/print-error! error))]
    (is (str/includes? output "Offending entity:"))
    (is (str/includes? output ":reference/target-text \"\""))
    (is (str/includes? output "Validation failure:"))))

(deftest project-context-is-canonical
  (let [context (project/context ".")]
    (is (.isAbsolute (:root context)))
    (is (= (.resolve (:root context) ".llm-context/db") (:db-dir context)))))

(deftest analysis-delegates-to-the-resident-service-owner
  (let [root (Files/createTempDirectory
              "llm-context-local-analysis-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})
        request (atom nil)]
    (with-redefs [service-client/request
                  (fn [_ payload options]
                    (reset! request [payload options])
                    {:ok true
                     :value {:mode :full :files 0 :entities 0
                             :diagnostics [] :semantic {:enabled? false}}})]
      (is (zero? (cli/execute context "analyze" ["--full"])))
      (is (= {:op :analyze :full? true} (first @request)))
      (is (= 86400000 (:request-timeout (second @request)))))))

(deftest incompatible-analysis-automatically-requests-a-full-rebuild
  (let [root (Files/createTempDirectory
              "llm-context-incompatible-analysis-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})
        request (atom nil)
        cli-checked-graph? (atom false)
        ran-full? (atom false)]
    (with-redefs [store/graph-state (fn [_]
                                     (reset! cli-checked-graph? true)
                                     :incompatible)
                  service-client/request
                  (fn [_ payload options]
                    (reset! request [payload options])
                    {:ok true
                     :value {:mode :full :files 1 :entities 1
                             :diagnostics []
                             :semantic {:enabled? false}}})]
      (is (zero? (cli/execute context "analyze" [])))
      (is (false? @cli-checked-graph?))
      (is (= {:op :analyze :full? false} (first @request)))
      (is (= 86400000 (:request-timeout (second @request)))))
    (with-redefs [service-client/request (constantly nil)
                  store/graph-state (constantly :incompatible)
                  analysis-full/analyze!
                  (fn [_ _ _]
                    (reset! ran-full? true)
                    {:mode :full :files 1 :entities 2
                     :diagnostics [] :semantic {:enabled? false}})]
      (is (zero? (cli/execute context "analyze" [])))
      (is (true? @ran-full?)))))

(deftest local-analysis-publishes-durable-progress-when-no-service-owns-project
  (let [root (Files/createTempDirectory
              "llm-context-local-analysis-progress-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})]
    (with-redefs [service-client/request (fn [& _] nil)
                  store/graph-state (constantly :empty)
                  analysis-full/analyze!
                  (fn [_ _ progress]
                    (progress {:stage :discover-start})
                    {:mode :full :files 1 :entities 2
                     :diagnostics [] :semantic {:enabled? false}})]
      (is (zero? (cli/execute context "analyze" ["--full"])))
      (let [snapshot (analysis-progress/read-state context)]
        (is (= :complete (:state snapshot)))
        (is (= :full-analysis (:operation snapshot)))
        (is (= :discover-start (:stage snapshot)))))))

(deftest local-semantic-analysis-starts-the-service-after-queueing-work
  (let [root (Files/createTempDirectory
              "llm-context-auto-service-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})
        started? (atom false)]
    (with-redefs [service-client/request (fn [& _] nil)
                  store/graph-state (constantly :empty)
                  analysis-full/analyze!
                  (fn [_ _ _]
                    {:mode :full :files 1 :entities 2
                     :diagnostics []
                     :semantic {:enabled? true :queued-upserts 2}})
                  service-daemon/start!
                  (fn [_]
                    (reset! started? true)
                    {:status :running :pid 42 :log-path "/tmp/service.log"})]
      (is (zero? (cli/execute context "analyze" ["--full"])))
      (is (true? @started?)))))

(deftest no-service-keeps-local-semantic-analysis-one-shot
  (let [root (Files/createTempDirectory
              "llm-context-no-auto-service-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})]
    (with-redefs [service-client/request (fn [& _] nil)
                  store/graph-state (constantly :empty)
                  analysis-full/analyze!
                  (fn [_ _ _]
                    {:mode :full :files 1 :entities 2
                     :diagnostics []
                     :semantic {:enabled? true :queued-upserts 2}})
                  service-daemon/start!
                  (fn [_] (throw (ex-info "service must not start" {})))]
      (is (zero? (cli/execute context "analyze" ["--full" "--no-service"]))))))

(deftest failed-automatic-service-start-is-reported
  (let [root (Files/createTempDirectory
              "llm-context-auto-service-failure-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})
        error-output (java.io.StringWriter.)
        exit-code (binding [*err* error-output]
                    (with-redefs [service-client/request (fn [& _] nil)
                                  store/graph-state (constantly :empty)
                                  analysis-full/analyze!
                                  (fn [_ _ _]
                                    {:mode :full :files 1 :entities 2
                                     :diagnostics []
                                     :semantic {:enabled? true}})
                                  service-daemon/start!
                                  (fn [_]
                                    (throw (ex-info "unable to launch service" {})))]
                      (cli/execute context "analyze" ["--full"])))]
    (is (= 1 exit-code))
    (is (str/includes? (str error-output)
                       "Semantic indexing service failed to start"))
    (is (str/includes? (str error-output) "unable to launch service"))))

(deftest incompatible-analysis-rebuilds-locally-when-no-service-owns-project
  (let [root (Files/createTempDirectory
              "llm-context-local-incompatible-analysis-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})]
    (with-redefs [service-client/request (fn [& _] nil)
                  store/graph-state (constantly :incompatible)
                  analysis-full/analyze!
                  (fn [_ _ progress]
                    (progress {:stage :discover-start})
                    {:mode :full :files 1 :entities 2
                     :diagnostics [] :semantic {:enabled? false}})]
      (is (zero? (cli/execute context "analyze" [])))
      (let [snapshot (analysis-progress/read-state context)]
        (is (= :complete (:state snapshot)))
        (is (= :full-analysis (:operation snapshot)))
        (is (= :discover-start (:stage snapshot)))))))

(deftest analysis-check-is-read-only-and-does-not-contact-the-service
  (let [root (Files/createTempDirectory
              "llm-context-analysis-check-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})
        checked? (atom false)]
    (with-redefs [service-client/request
                  (fn [& _]
                    (throw (ex-info "service must not be contacted" {})))
                  service-daemon/start!
                  (fn [_]
                    (throw (ex-info "service must not start" {})))
                  analysis-check/check!
                  (fn [_ _]
                    (reset! checked? true)
                    {:mode :check :files 1 :entities 2 :symbols 1
                     :exact-edges 0 :references 0 :diagnostics []})]
      (is (zero? (cli/execute context "analyze" ["--check"])))
      (is (true? @checked?))
      (is (not (Files/exists (:db-dir context)
                             (make-array java.nio.file.LinkOption 0)))))))

(deftest semantic-status-remains-available-without-a-service
  (let [root (Files/createTempDirectory
              "llm-context-semantic-status-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})
        output (with-out-str
                 (is (zero? (cli/execute context "semantic"
                                         ["status" "--verbose"]))))]
    (is (str/includes? output ":pending 0"))
    (is (str/includes? output ":status :not-running"))))

(deftest semantic-status-reports-aggregate-analysis-skips-separately
  (let [root (Files/createTempDirectory
              "llm-context-aggregate-status-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})
        status {:desired 4 :indexed 4 :pending 0 :leased 0 :failed 0 :dirty 0
                :completeness :complete
                :aggregate-analysis {:aggregates 2 :memberships 3
                                     :semantic-documents :complete}
                :analysis-progress
                {:result {:diagnostics
                          [{:kind :aggregate-analysis-skipped
                            :file "src/a.cljs"}
                           {:kind :aggregate-analysis-skipped
                            :file "src/a.cljs"}
                           {:kind :invalid-utf8
                            :file "src/b.cljs"}]}}}]
    (with-redefs [service-client/request
                  (fn [_ _] {:ok true :value status})]
      (is (= 1 (get-in (#'cli/semantic-status context (config/defaults))
                       [:aggregate-analysis :skipped-files]))))))

(deftest advertised-service-timeout-does-not-fall-back-to-direct-query
  (let [root (Files/createTempDirectory
              "llm-context-service-timeout-query-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})]
    (with-redefs [service-client/request
                  (fn [_ _]
                    {:ok false
                     :error "Project service request timed out"
                     :exit-code 1
                     :type :service/timeout})]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Project service request timed out"
           (cli/execute context "query" ["stats"]))))))

(deftest stopping-an-absent-or-reclaimed-service-is-idempotent
  (let [root (Files/createTempDirectory
              "llm-context-service-stop-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})
        output (with-out-str
                 (with-redefs [service-client/request (fn [& _] nil)]
                   (is (zero? (cli/execute context "service" ["stop"])))))]
    (is (= "not running\n" output))))

(deftest semantic-sync-requires-the-project-service
  (let [root (Files/createTempDirectory
              "llm-context-semantic-sync-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})]
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"requires a running project service"
         (cli/execute context "semantic" ["sync"])))))

(deftest semantic-sync-accepts-an-explicit-positive-wait-timeout
  (is (= {:wait? true :timeout-ms 1200000}
         (#'cli/parse-semantic-sync-options
          ["--wait" "--timeout-ms" "1200000"])))
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #"requires a positive integer"
       (#'cli/parse-semantic-sync-options ["--timeout-ms" "0"]))))

(deftest semantic-sync-reports-the-worker-failure-detail
  (let [root (Files/createTempDirectory
              "llm-context-semantic-worker-failure-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})
        status {:indexed 0 :dirty 1 :pending 10 :leased 0 :failed 0
                :runtime {:status :ready
                          :worker-status :failed
                          :worker-detail "fixture decoding failed"}}]
    (with-redefs [service-client/request
                  (fn [_ _] {:ok true :value status})]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"LateOn semantic worker failed: fixture decoding failed"
           (cli/execute context "semantic" ["sync" "--wait"]))))))

(deftest semantic-sync-waits-through-runtime-recovery
  (let [root (Files/createTempDirectory
              "llm-context-semantic-sync-recovery-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})
        calls (atom 0)
        recovering {:indexed 0 :desired 1 :pending 1 :leased 0 :failed 0
                    :dirty 0 :completeness :partial
                    :runtime {:status :recovering :worker-status :running}}
        ready (assoc recovering
                     :indexed 1 :pending 0 :completeness :complete
                     :runtime {:status :ready :worker-status :running})]
    (with-redefs [service-client/request
                  (fn [_ _]
                    {:ok true
                     :value (if (= 1 (swap! calls inc)) recovering ready)})]
      (is (zero? (cli/execute context "semantic" ["sync" "--wait"]))))
    (is (= 2 @calls))))

(deftest semantic-status-accepts-watch-options
  (is (= {:watch? true :verbose? true :interval-ms 1500}
         (#'cli/parse-semantic-status-options
          ["--watch" "--verbose" "--interval-ms" "1500"])))
  (is (= {:watch? false :verbose? false :interval-ms 2000}
         (#'cli/parse-semantic-status-options [])))
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #"requires a positive integer"
       (#'cli/parse-semantic-status-options ["--interval-ms" "0"]))))

(deftest semantic-status-summary-is-concise-and-reports-throughput
  (let [status {:desired 100
                :indexed 35
                :pending 65
                :leased 0
                :failed 0
                :dirty 0
                :runtime {:worker-progress
                          {:documents-per-minute 120.0}}
                :aggregate-analysis {:aggregates 12
                                     :memberships 24
                                     :semantic-documents :partial
                                     :skipped-files 1}}]
    (is (= "35/100 documents indexed; 65 pending, 0 leased, 0 failed, 0 dirty; processing speed: 2.00 docs/s\nAggregate analysis: 12 aggregates, 24 memberships; semantic documents: partial; skipped files: 1\n"
           (with-out-str (#'cli/print-semantic-summary! status))))
    (is (= "35/100 documents indexed; 65 pending, 0 leased, 0 failed, 0 dirty; processing speed: 2.00 docs/s"
           (#'cli/semantic-status-summary status)))
    (is (= "100/100 documents indexed; 0 pending, 0 leased, 0 failed, 0 dirty; processing speed: 0.00 docs/s"
           (#'cli/semantic-status-summary (assoc status :indexed 100
                                                 :pending 0))))))

(deftest semantic-status-summary-derives-speed-from-watch-samples
  (is (= "14/100 documents indexed; 86 pending, 0 leased, 0 failed, 0 dirty; processing speed: 2.00 docs/s"
         (#'cli/semantic-status-summary
          {:desired 100 :indexed 14}
          {:desired 100 :indexed 10}
          2000))))

(deftest semantic-status-prefers-recent-worker-throughput
  (is (= 3.5
         (#'cli/semantic-processing-speed
          {:desired 100 :indexed 50 :pending 50
           :runtime {:worker-progress
                     {:recent-completed-symbols-per-second 3.5
                      :documents-per-minute 120.0}}}
          nil nil))))

(deftest compact-copy-delegates-to-the-resident-service-owner
  (let [root (Files/createTempDirectory
              "llm-context-maintenance-copy-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})
        request (atom nil)
        output (with-out-str
                 (with-redefs
                  [service-client/request
                   (fn [_ payload options]
                     (reset! request [payload options])
                     {:ok true
                      :value {:verified? true
                              :copy-path (str (.resolve root "copy"))}})]
                   (is (zero? (cli/execute
                               context "maintenance"
                               ["compact-copy" "--output" "copy"])))))]
    (is (= {:op :maintenance-compact-copy
            :destination (str (.resolve root "copy"))}
           (first @request)))
    (is (= 86400000 (:request-timeout (second @request))))
    (is (str/includes? output ":verified? true"))))

(deftest maintenance-status-is-read-only-and-local
  (let [root (Files/createTempDirectory
              "llm-context-maintenance-status-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})
        requested? (atom false)
        output (with-out-str
                 (with-redefs [service-client/request
                               (fn [& _] (reset! requested? true))]
                   (is (zero? (cli/execute context "maintenance" ["status"])))))]
    (is (false? @requested?))
    (is (str/includes? output ":components"))
    (is (str/includes? output ":semantic-index"))))

(deftest maintenance-cleanup-is-dry-run-unless-apply-is-explicit
  (let [root (Files/createTempDirectory
              "llm-context-maintenance-cleanup-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})
        calls (atom [])]
    (with-redefs [storage/cleanup-plan
                  (fn [_ _ days] (swap! calls conj [:plan days]) {:applied? false})
                  storage/apply-cleanup!
                  (fn [_ _ days] (swap! calls conj [:apply days]) {:applied? true})]
      (with-out-str (cli/execute context "maintenance"
                                ["cleanup" "--older-than-days" "30"]))
      (with-out-str (cli/execute context "maintenance"
                                ["cleanup" "--older-than-days" "30" "--apply"])))
    (is (= [[:plan 30] [:apply 30]] @calls))))

(deftest global-cli-flag-validation-and-routing
  (let [root (Files/createTempDirectory
              "llm-context-global-cli-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root)) :options {:quiet? true})]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"cannot be combined"
                          (cli/execute context "analyze" ["--promote-base" "--overlay-only"])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"cannot be combined with write flags"
                          (cli/execute context "analyze" ["--check" "--promote-base"])))
    (is (= {:dry-run? true :overlay-ttl-days 3 :keep-bases 1}
           (#'cli/parse-gc-options ["--dry-run" "--overlay-ttl-days" "3" "--keep-bases" "1"]
                                   {:dry-run? false})))
    (is (= {:enable? true :executable "/usr/local/bin/llm-context"}
           (#'cli/parse-install-systemd-options
            ["--enable" "--executable" "/usr/local/bin/llm-context"])))
    (let [requests (atom [])]
      (with-redefs [global-client/request!
                    (fn [_ payload _]
                      (swap! requests conj payload)
                      {:ok true :value {:dry-run? true :eligible-overlays []}})]
        (let [out (with-out-str
                    (is (zero? (cli/execute context "maintenance" ["gc" "--dry-run"]))))]
          (is (str/includes? out ":dry-run? true"))
          (is (= :maintenance-gc (:op (first @requests)))))))
    (let [installed (atom nil)]
      (with-redefs [global-systemd/install!
                    (fn [opts]
                      (reset! installed opts)
                      {:socket-unit "/tmp/llm-context.socket"
                       :service-unit "/tmp/llm-context.service"
                       :enabled? false})]
        (let [out (with-out-str
                    (is (zero? (cli/execute context "service" ["install-systemd"]))))]
          (is (str/includes? out "llm-context.socket"))
          (is (= {:enable? false} @installed)))))))

(deftest initialization-confirms-the-project-root
  (let [root (Files/createTempDirectory
              "llm-context-init-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root)) :options {:quiet? false})
        output (with-in-str "yes\n"
                 (with-out-str (is (zero? (cli/execute context "init" [])))))]
    (is (str/includes? output (str root)))
    (is (= ["."] (get-in (config/load-config context) [:analysis :include]))))
  (let [root (Files/createTempDirectory
              "llm-context-init-cancel-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root)) :options {:quiet? false})]
    (with-in-str "no\n"
      (is (zero? (cli/execute context "init" []))))
    (is (not (Files/exists (:config-file context)
                           (make-array java.nio.file.LinkOption 0)))))
  (let [root (Files/createTempDirectory
              "llm-context-init-yes-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root)) :options {:quiet? false})]
    (is (zero? (cli/execute context "init" ["--yes"])))
    (is (Files/exists (:config-file context)
                      (make-array java.nio.file.LinkOption 0)))))

(deftest per-command-and-subcommand-help-output
  (is (= {:project "." :quiet? false :command "help" :args ["query"]}
         (cli/parse-args ["query" "--help"])))
  (is (= {:project "." :quiet? false :command "help" :args ["query" "search"]}
         (cli/parse-args ["query" "search" "--help"])))
  (is (= {:project "/tmp/repo" :quiet? false :command "help" :args ["context"]}
         (cli/parse-args ["-C" "/tmp/repo" "context" "-h"])))
  (with-redefs [project/context (fn [_]
                                  (throw (ex-info "help must not inspect project" {})))]
    (let [query-help (with-out-str (is (zero? (main/run ["query" "--help"]))))
          search-help (with-out-str (is (zero? (main/run ["query" "search" "--help"]))))
          search-via-help (with-out-str (is (zero? (main/run ["help" "query" "search"]))))
          context-help (with-out-str (is (zero? (main/run ["context" "--help"]))))]
      (is (str/includes? query-help "Subcommands:"))
      (is (str/includes? query-help "--limit"))
      (is (str/includes? query-help "--format"))
      (is (str/includes? search-help "--source-preference"))
      (is (str/includes? search-help "--mode"))
      (is (= search-help search-via-help))
      (is (str/includes? context-help "--intent"))
      (is (str/includes? context-help "--max-tokens"))
      (is (str/includes? context-help "--source-preference"))
      (is (not (str/includes? search-help "install-systemd")))))
  (is (= 2 (main/run ["help" "unknown-command"]))))

(deftest query-compact-format-and-limit-options
  (let [root (Files/createTempDirectory
              "llm-context-query-compact-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})
        sent (atom [])
        search-resp {:results [{:id "symbol:1"
                                :qualified-name "app.core/fn-1"
                                :file "src/app/core.clj" :line 10
                                :kind :symbol.kind/function :platform :clj
                                :matched-by #{:lateon :fts}
                                :source-role :production}
                               {:id "symbol:2"
                                :qualified-name "app.core/fn-2"
                                :file "src/app/core.clj" :line 20
                                :kind :symbol.kind/function :platform :clj
                                :matched-by #{:lateon}
                                :source-role :production}
                               {:id "symbol:3"
                                :qualified-name "app.core/fn-3"
                                :file "src/app/core.clj" :line 30
                                :kind :symbol.kind/function :platform :clj
                                :matched-by #{:fts}
                                :source-role :production}]
                     :retrieval {:mode :hybrid :status :ok :latency-ms 15
                                 :resolved-source-preference :production
                                 :query-plan {:shape :adaptive :seed-mode :multi
                                              :reason :shape-neutral-retrieval}}}]
    (with-redefs [service-client/request
                  (fn [_ payload]
                    (swap! sent conj payload)
                    (case (:subcommand payload)
                      "search" {:ok true :value search-resp}
                      "find-symbol" (if (= ["missing"] (:args payload))
                                      {:ok true
                                       :value {:matches []
                                               :suggestions [{:id "symbol:1"
                                                              :qualified-name "app.core/fn-1"
                                                              :platform :clj
                                                              :edit-distance 2}]}}
                                      {:ok true :value (:results search-resp)})
                      "callers" {:ok true
                                 :value [{:id "symbol:1" :name "app.core/fn-1"
                                          :file "src/app/core.clj" :line 12
                                          :platform :clj :evidence :clj-kondo-var-usage}]}
                      "callees" {:ok true
                                 :value [{:id "symbol:2" :name "app.core/fn-2"
                                          :line 14 :platform :clj
                                          :kind :edge.kind/calls :evidence :exact}
                                         {:target "clojure.core/inc"
                                          :line 15 :kind :edge.kind/calls
                                          :classification :external :evidence :ref}]}
                      "trace" {:ok true
                               :value {:source "symbol:1" :depth 2 :limit 1
                                       :truncated? true
                                       :results [{:id "symbol:2"
                                                  :name "app.core/fn-2" :depth 1}]}}
                      "stats" {:ok true
                               :value {:files 3 :symbols 10 :edges 5 :references 2
                                       :topics 0 :effects 1 :aggregates 0
                                       :languages {:language/clojure 3}}}))]
      (let [out (with-out-str
                  (is (zero? (cli/execute context "query"
                                          ["search" "loop" "--source-preference" "production"
                                           "--format" "compact" "--limit" "2"]))))]
        (is (= ["loop" "--source-preference" "production"] (:args (last @sent))))
        (is (str/includes? out "1. app.core/fn-1  src/app/core.clj:10  [function/clj]  symbol:1  (fts+lateon, production)"))
        (is (str/includes? out "2. app.core/fn-2  src/app/core.clj:20  [function/clj]  symbol:2  (lateon, production)"))
        (is (not (str/includes? out "app.core/fn-3")))
        (is (str/includes? out "# showing 2 of 3 results")))
      (let [out (with-out-str
                  (is (zero? (cli/execute context "query"
                                          ["search" "loop" "--explain"
                                           "--format" "compact" "--limit" "1"]))))]
        (is (str/includes? out "# search: hybrid status=ok latency=15ms shown=1/3 source-pref=production"))
        (is (str/includes? out "1. app.core/fn-1")))
      (let [out (with-out-str
                  (is (zero? (cli/execute context "query"
                                          ["find-symbol" "missing" "--format" "compact"]))))]
        (is (str/includes? out "No matches."))
        (is (str/includes? out "Suggestions:"))
        (is (str/includes? out "app.core/fn-1  [clj]  symbol:1  (distance 2)")))
      (let [out (with-out-str
                  (is (zero? (cli/execute context "query"
                                          ["callers" "symbol:2" "--format" "compact"]))))]
        (is (str/includes? out "app.core/fn-1  src/app/core.clj:12  [clj]  symbol:1")))
      (let [out (with-out-str
                  (is (zero? (cli/execute context "query"
                                          ["callees" "symbol:1" "--include-external" "--format" "compact"]))))]
        (is (str/includes? out "app.core/fn-2  line:14  [calls/clj]  symbol:2"))
        (is (str/includes? out "clojure.core/inc  line:15  [calls/external]")))
      (let [out (with-out-str
                  (is (zero? (cli/execute context "query"
                                          ["trace" "symbol:1" "--limit" "1" "--format" "compact"]))))]
        (is (= ["symbol:1" "--limit" "1"] (:args (last @sent))))
        (is (str/includes? out "# trace: symbol:1 depth=2 limit=1 results=1 (truncated)"))
        (is (str/includes? out "depth 1: app.core/fn-2  symbol:2")))
      (let [out (with-out-str
                  (is (zero? (cli/execute context "query" ["stats" "--format" "compact"]))))]
        (is (str/includes? out "files=3 symbols=10 edges=5"))
        (is (str/includes? out "languages: clojure=3"))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"edn or compact"
                          (cli/execute context "query" ["stats" "--format" "json"])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"positive integer"
                          (cli/execute context "query" ["find-symbol" "x" "--limit" "0"])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"edn or compact"
                          (cli/execute context "query" ["stats" "--format" "json"])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"positive integer"
                          (cli/execute context "query" ["find-symbol" "x" "--limit" "0"])))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"does not accept --limit"
                          (cli/execute context "query" ["stats" "--limit" "5"])))))

(deftest query-outline-and-files-cli-help-and-compact-formatting
  (with-redefs [project/context (fn [_]
                                  (throw (ex-info "help must not inspect project" {})))]
    (let [outline-help (with-out-str (is (zero? (main/run ["query" "outline" "--help"]))))
          alias-help (with-out-str (is (zero? (main/run ["query" "file-symbols" "--help"]))))
          files-help (with-out-str (is (zero? (main/run ["query" "files" "--help"]))))]
      (is (str/includes? outline-help "--kind"))
      (is (str/includes? outline-help "--format"))
      (is (= outline-help alias-help))
      (is (str/includes? files-help "pattern"))))
  (let [root (Files/createTempDirectory
              "llm-context-outline-cli-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        context (assoc (project/context (str root))
                       :options {:quiet? true :local? true})
        sent (atom [])]
    (with-redefs [service-client/request
                  (fn [_ payload]
                    (swap! sent conj payload)
                    (case (:subcommand payload)
                      ("outline" "file-symbols")
                      {:ok true
                       :value {:file "backend/shared/evaluator.janet"
                               :symbols [{:id "symbol:mod"
                                          :name "backend/shared/evaluator"
                                          :qualified-name "backend/shared/evaluator"
                                          :kind :symbol.kind/module
                                          :platform :janet
                                          :line 1 :end-line 100}
                                         {:id "symbol:f1"
                                          :name "eval-program"
                                          :qualified-name "backend/shared/evaluator/eval-program"
                                          :kind :symbol.kind/function
                                          :platform :janet
                                          :signature "[program]"
                                          :line 12 :end-line 45}
                                         {:id "symbol:f2"
                                          :name "eval-step"
                                          :qualified-name "backend/shared/evaluator/eval-step"
                                          :kind :symbol.kind/function
                                          :platform :janet
                                          :signature "[step state]"
                                          :line 47 :end-line 80}]}}
                      "files"
                      {:ok true
                       :value [{:file "backend/shared/evaluator.janet"}
                               {:file "backend/shared/evaluator/statements.janet"}]}))]
      (let [out (with-out-str
                  (is (zero? (cli/execute context "query"
                                          ["outline" "evaluator.janet" "--kind" "function"
                                           "--format" "compact" "--limit" "2"]))))]
        (is (= ["evaluator.janet" "--kind" "function"] (:args (last @sent))))
        (is (str/includes? out "# outline: backend/shared/evaluator.janet (3 symbols)"))
        (is (str/includes? out "L1-100"))
        (is (str/includes? out "eval-program  [program]  symbol:f1"))
        (is (not (str/includes? out "eval-step")))
        (is (str/includes? out "# showing 2 of 3 symbols")))
      (let [out (with-out-str
                  (is (zero? (cli/execute context "query"
                                          ["files" "evaluator" "--format" "compact" "--limit" "1"]))))]
        (is (= ["evaluator"] (:args (last @sent))))
        (is (str/includes? out "backend/shared/evaluator.janet"))
        (is (not (str/includes? out "statements.janet")))
        (is (str/includes? out "# showing 1 of 2 results"))))))
