(ns llm-context.semantic.prf-test
  (:require [clojure.test :refer [deftest is]]
            [llm-context.lexical :as lexical]
            [llm-context.semantic.prf :as prf]))

(deftest rm3-prf-extracts-high-idf-feedback-terms-and-lifts-vocabulary-mismatch
  (let [vocab-doc {:name "process-mmrun-files"
                   :qualified-name "cl-viz.mmrun.preprocessor/process-mmrun-files"
                   :file "src/mmrun/preprocessor.cljs"
                   :kind :symbol.kind/function
                   :doc "Orchestrate preprocessor pipeline."
                   :body-terms "mmrun runf2 runf3 preprocessor batch"}
        seed-1 {:name "start-batch!"
                :qualified-name "cl-viz.queue/start-batch!"
                :file "src/queue.cljs"
                :kind :symbol.kind/function
                :doc "Start batch evaluation."
                :body-terms "runf2 runf3 preprocessor uploaded report"}
        seed-2 {:name "run-pipeline!"
                :qualified-name "cl-viz.queue/run-pipeline!"
                :file "src/queue.cljs"
                :kind :symbol.kind/function
                :doc "Run preprocessor step for uploaded files."
                :body-terms "mmrun runf3 preprocessor batch"}
        seed-3 {:name "load-saved-batch!"
                :qualified-name "cl-viz.core/load-saved-batch!"
                :file "src/core.cljs"
                :kind :symbol.kind/function
                :doc "Load saved mmrun batch."
                :body-terms "mmrun runf2 runf3"}
        noise (map (fn [i]
                     {:name (str "util-" i)
                      :qualified-name (str "util/fn-" i)
                      :file "src/util.cljs"
                      :kind :symbol.kind/function
                      :doc "Common helper logic."
                      :body-terms "helper common generic payload"})
                   (range 18))
        all-syms (concat [seed-1 seed-2 seed-3 vocab-doc] noise)
        stats (lexical/build-corpus-stats all-syms)
        entries [{:k [:s1] :tier 2 :stage1-score 0.30 :enriched seed-1}
                 {:k [:s2] :tier 2 :stage1-score 0.28 :enriched seed-2}
                 {:k [:s3] :tier 2 :stage1-score 0.25 :enriched seed-3}
                 {:k [:vocab] :tier 2 :stage1-score 0.08 :enriched vocab-doc}
                 {:k [:noise] :tier 2 :stage1-score 0.08 :enriched (first noise)}]
        ft-map (into {} (map (fn [e] [(:k e) (lexical/symbol-field-tokens (:enriched e))]) entries))
        {:keys [scores telemetry]} (prf/feedback-scores
                                    entries
                                    (lexical/query-terms "parsed run reports into batch programs")
                                    stats ft-map
                                    {:production-only? true})
        exp-terms (set (map :term (:expansion-terms telemetry)))]
    (is (true? (:applied? telemetry)))
    (is (some #{"runf2" "runf3" "preprocessor" "mmrun"} exp-terms))
    (is (not (contains? exp-terms "helper")))
    (is (> (double (get scores [:vocab] 0.0)) 0.5))
    (is (zero? (double (get scores [:noise] 0.0))))))
