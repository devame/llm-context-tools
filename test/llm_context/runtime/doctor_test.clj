(ns llm-context.runtime.doctor-test
  (:require [clojure.test :refer [deftest is]]
            [llm-context.config :as config]
            [llm-context.global.paths :as global-paths]
            [llm-context.project :as project]
            [llm-context.runtime.doctor :as doctor])
  (:import [java.nio.file Files LinkOption]))

(deftest java-version-parsing
  (is (= 8 (doctor/java-feature "1.8.0_402")))
  (is (= 21 (doctor/java-feature "21.0.7")))
  (is (= 25 (doctor/java-feature "25-ea"))))

(deftest required-and-optional-health
  (is (doctor/healthy? [{:required? true :ok? true}
                        {:required? false :ok? false}]))
  (is (not (doctor/healthy? [{:required? true :ok? false}]))))

(deftest doctor-renders-degraded-optional-checks-as-warnings
  (let [output (with-out-str
                 (doctor/print-report
                  [{:check :semantic-accelerator
                    :required? false
                    :ok? true
                    :warning? true
                    :detail "cpu/int8 (auto fallback: cudnn-missing)"}]))]
    (is (re-find #"warn  semantic-accelerator" output))))

(deftest global-mode-doctor-reports-daemon-repo-and-sidecar
  (let [root (Files/createTempDirectory
              "llm-context-doctor-global-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        rt (Files/createTempDirectory
            "llm-context-doctor-rt-"
            (make-array java.nio.file.attribute.FileAttribute 0))
        dd (Files/createTempDirectory
            "llm-context-doctor-dd-"
            (make-array java.nio.file.attribute.FileAttribute 0))]
    (with-redefs [global-paths/runtime-dir (fn [& _] rt)
                  global-paths/data-dir (fn [& _] dd)]
      (let [checks (doctor/check (project/context (str root)) (config/defaults))
            by-name (into {} (map (juxt :check identity)) checks)]
        (is (contains? by-name :global-daemon))
        (is (contains? by-name :global-repo))
        (is (contains? by-name :shared-sidecar))
        (is (not (contains? by-name :datalevin)))
        (is (not (Files/exists (.resolve root ".llm-context")
                               (make-array LinkOption 0))))))))
