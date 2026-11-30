(ns llm-context.intent.reranker-test
  (:require [clojure.test :refer [deftest is]]
            [llm-context.intent.reranker :as reranker]))

(defn- embedding [& values]
  {:tokens 1 :dimension (count values) :values (float-array values)})

(def model-settings
  {:model "mixedbread-ai/mxbai-edge-colbert-v0-32m"
   :model-revision "bb13a29ec9b1e7edd4ba8f7a0776c48b55cbad66"})

(def reranker-settings
  {:mode :enforce :candidate-count 2
   :query-timeout-ms 2000 :document-cache-size 8})

(deftest learned-max-sim-reorders-only-the-bounded-prefix-and-caches-documents
  (let [calls (atom [])
        encode-fn
        (fn [texts options]
          (swap! calls conj {:texts texts :options options})
          (case (:input-type options)
            :query [(embedding 1.0 0.0)]
            :document (mapv #(if (re-find #"qualified-name: app/b" %)
                               (embedding 1.0 0.0)
                               (embedding 0.0 1.0))
                            texts)))
        provider (reranker/create-with-encoder
                  encode-fn model-settings reranker-settings)
        candidates [{:id "a" :qualified-name "app/a"}
                    {:id "b" :qualified-name "app/b"}
                    {:id "c" :qualified-name "app/c"}]
        first-result (reranker/safely-rerank
                      provider "Which implementation is relevant?" candidates)
        second-result (reranker/safely-rerank
                       provider "Which implementation is relevant?" candidates)]
    (is (= ["b" "a" "c"] (mapv :id (:results first-result))))
    (is (= 2 (:candidate-count first-result)))
    (is (= 0 (:cache-hits first-result)))
    (is (= 2 (:cache-misses first-result)))
    (is (= 2 (:cache-hits second-result)))
    (is (zero? (:cache-misses second-result)))
    (is (= 1.0 (:learned-score (first (:results first-result)))))
    (is (= "Which implementation is relevant?"
           (get-in @calls [0 :texts 0])))
    (is (= 2 (count (filter #(= :query (get-in % [:options :input-type]))
                            @calls))))
    (is (= 1 (count (filter #(= :document
                                (get-in % [:options :input-type]))
                            @calls))))))

(deftest shadow-mode-exposes-scores-without-changing-order
  (let [encode-fn (fn [_ {:keys [input-type]}]
                    (if (= :query input-type)
                      [(embedding 1.0 0.0)]
                      [(embedding 0.0 1.0) (embedding 1.0 0.0)]))
        provider (reranker/create-with-encoder
                  encode-fn model-settings (assoc reranker-settings
                                                  :mode :shadow))
        result (reranker/safely-rerank
                provider "question" [{:id "a"} {:id "b"}])]
    (is (= ["a" "b"] (mapv :id (:results result))))
    (is (= :shadowed (:status result)))
    (is (:would-reorder? result))
    (is (false? (:reordered? result)))
    (is (every? number? (map :learned-score (:results result))))))

(deftest provider-failure-and-identity-mismatch-preserve-input-order
  (let [candidates [{:id "a"} {:id "b"}]
        failed
        (reify reranker/CandidateReranker
          (rerank [_ _ _] (throw (ex-info "encoder failed" {}))))
        invalid
        (reify reranker/CandidateReranker
          (rerank [_ _ _]
            {:provider :fixture :status :applied
             :results [{:id "unknown"} {:id "a"}]}))]
    (is (= ["a" "b"]
           (mapv :id (:results
                      (reranker/safely-rerank failed "question" candidates)))))
    (is (= :failed
           (:status (reranker/safely-rerank failed "question" candidates))))
    (let [result (reranker/safely-rerank invalid "question" candidates)]
      (is (= ["a" "b"] (mapv :id (:results result))))
      (is (= :identity-mismatch (:reason result))))))

(deftest timeout-and-changed-documents-are-visible
  (let [document-calls (atom 0)
        encode-fn
        (fn [texts {:keys [input-type]}]
          (if (= :query input-type)
            [(embedding 1.0 0.0)]
            (do
              (swap! document-calls + (count texts))
              (mapv (fn [_] (embedding 1.0 0.0)) texts))))
        provider (reranker/create-with-encoder
                  encode-fn model-settings reranker-settings)]
    (reranker/safely-rerank provider "question"
                            [{:id "a" :doc "first"}])
    (reranker/safely-rerank provider "question"
                            [{:id "a" :doc "changed"}])
    (is (= 2 @document-calls)))
  (let [timed-out
        (reify reranker/CandidateReranker
          (rerank [_ _ _]
            (throw (ex-info "request timed out"
                            {:type :next-plaid/transport-error
                             :timeout? true}))))
        result (reranker/safely-rerank timed-out "question" [{:id "a"}])]
    (is (= :timed-out (:status result)))
    (is (= ["a"] (mapv :id (:results result))))))

(deftest unrolled-primitive-max-sim-and-enriched-candidate-documents
  (let [q-5 {:tokens 2 :dimension 5
             :values (float-array [1.0 0.0 0.5 0.0 0.25
                                   0.0 1.0 0.0 0.5 -0.25])}
        d-5 {:tokens 2 :dimension 5
             :values (float-array [0.5 0.0 0.5 0.0 0.5
                                   0.0 0.5 1.0 0.5 0.0])}
        ;; qi=0 max dot = max(0.5+0.25+0.125=0.875, 0.5) = 0.875
        ;; qi=1 max dot = max(-0.125, 0.5+0.25=0.75) = 0.75
        ;; avg = (/ (+ 0.875 0.75) 2.0) = 0.8125
        expected-5 0.8125
        q-7 {:tokens 1 :dimension 7
             :values (float-array [1.0 2.0 3.0 4.0 5.0 6.0 7.0])}
        d-7 {:tokens 1 :dimension 7
             :values (float-array [0.5 0.5 0.5 0.5 0.5 0.5 0.5])}
        q-8 {:tokens 1 :dimension 8
             :values (float-array [1 2 3 4 5 6 7 8])}
        d-8 {:tokens 1 :dimension 8
             :values (float-array [1 1 1 1 1 1 1 1])}
        captured-docs (atom [])
        provider (reranker/create-with-encoder
                  (fn [texts {:keys [input-type]}]
                    (if (= :query input-type)
                      [q-5]
                      (do (swap! captured-docs into texts)
                          (mapv (constantly d-5) texts))))
                  model-settings reranker-settings)
        res (reranker/rerank provider "q"
                             [{:id "rich"
                               :qualified-name "app.core/rich"
                               :name "rich"
                               :kind :symbol.kind/function
                               :literals ":k1 :k2"
                               :calls ["app.util/a" "app.util/b"]
                               :called-by ["app.main/start"]
                               :effects [:effect.kind/network :effect.kind/logging]}
                              {:id "bare" :qualified-name "app.core/bare"}])]
    (is (< (Math/abs (- expected-5 (:learned-score (first (:results res))))) 1e-6))
    (is (< (Math/abs (- 14.0 (#'reranker/max-sim q-7 d-7))) 1e-6))
    (is (< (Math/abs (- 36.0 (#'reranker/max-sim q-8 d-8))) 1e-6))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"dimensions differ"
                          (#'reranker/max-sim q-5 d-7)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"empty token embedding"
                          (#'reranker/max-sim {:tokens 0 :dimension 5 :values (float-array 0)} d-5)))
    (let [rich-doc (first @captured-docs)
          bare-doc (second @captured-docs)]
      (is (clojure.string/includes? rich-doc "literals: :k1 :k2"))
      (is (clojure.string/includes? rich-doc "calls: app.util/a, app.util/b"))
      (is (clojure.string/includes? rich-doc "called-by: app.main/start"))
      (is (clojure.string/includes? rich-doc "effects: network, logging"))
      (is (not (clojure.string/includes? bare-doc "literals:")))
      (is (not (clojure.string/includes? bare-doc "calls:"))))))

(deftest workspace-options-override-shared-provider-mode-and-enabled
  (let [encode-calls (atom 0)
        encode-fn (fn [texts {:keys [input-type]}]
                    (swap! encode-calls inc)
                    (if (= :query input-type)
                      [(embedding 1.0 0.0)]
                      (mapv #(if (re-find #"qualified-name: app/b" %)
                               (embedding 1.0 0.0)
                               (embedding 0.0 1.0))
                            texts)))
        provider (reranker/create-with-encoder
                  encode-fn model-settings (assoc reranker-settings
                                                  :mode :shadow))
        candidates [{:id "a" :qualified-name "app/a"}
                    {:id "b" :qualified-name "app/b"}]
        disabled (reranker/safely-rerank
                  provider "question" candidates {:enabled false})
        enforced (reranker/safely-rerank
                  provider "question" candidates {:mode :enforce})
        with-nil (reranker/safely-rerank
                  provider "question" candidates {:mode nil})]
    (is (= :disabled (:status disabled)))
    (is (= :disabled-by-config (:reason disabled)))
    (is (false? (:reordered? disabled)))
    (is (= ["a" "b"] (mapv :id (:results disabled))))
    (is (= :applied (:status enforced)))
    (is (= :enforce (:mode enforced)))
    (is (true? (:reordered? enforced)))
    (is (= ["b" "a"] (mapv :id (:results enforced))))
    (is (= :shadowed (:status with-nil)))
    (is (= :shadow (:mode with-nil)))
    (is (false? (:reordered? with-nil)))
    (is (= 3 @encode-calls))))
