(ns llm-context.semantic.evaluation-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [llm-context.semantic.evaluation :as evaluation]))

(defn- result
  ([qualified-name]
   (result qualified-name :clj))
  ([qualified-name platform]
   {:id (str "symbol:" (name platform) ":" qualified-name)
    :name (last (str/split qualified-name #"/"))
    :qualified-name qualified-name
    :platform platform
    :file "src/sample/core.cljc"
    :kind :symbol.kind/function}))

(deftest checked-in-retrieval-corpus-is-valid-and-balanced
  (let [corpus (evaluation/read-corpus-data
                "bench/retrieval-corpus/queries.edn")
        queries (:queries corpus)]
    (is (= 2 (:corpus/version corpus)))
    (is (= 24 (count queries)))
    (is (= {:clojure 12 :janet 10 :cross-language 2}
           (frequencies (map :language queries))))
    (is (= (count queries) (count (distinct (map :id queries)))))
    (is (every? seq (map :hard-negatives queries)))
    (is (every? #(some (comp #{3} :grade) (:relevance %)) queries))))

(deftest legacy-v0-and-v1-corpora-are-rejected
  (doseq [legacy [[{:query "authenticate a user"
                    :expected ["auth/authenticate"]}]
                  {:corpus/version 1
                   :queries [{:id :legacy/v1
                              :language :clojure
                              :query-type :behavior
                              :query "authenticate a user"
                              :relevance {"auth/authenticate" 3}
                              :hard-negatives []}]}]]
    (let [error (try
                  (evaluation/validate-corpus! legacy)
                  nil
                  (catch clojure.lang.ExceptionInfo thrown thrown))]
      (is error)
      (is (= 2 (:exit-code (ex-data error)))))))

(deftest corpus-validation-rejects-conflicting-judgments
  (let [invalid {:corpus/version 2
                 :queries
                 [{:id :duplicate
                   :language :clojure
                   :query-type :behavior
                   :query "find it"
                   :relevance [{:qualified-name "sample/find" :grade 3}]
                   :hard-negatives [{:qualified-name "sample/find"}]}]}
        error (try
                (evaluation/validate-corpus! invalid)
                nil
                (catch clojure.lang.ExceptionInfo thrown thrown))]
    (is error)
    (is (some #(re-find #"same selector" %) (:errors (ex-data error))))))

(deftest format-two-requires-maintainable-selectors
  (let [invalid {:corpus/version 2
                 :queries
                 [{:id :name-only
                   :language :clojurescript
                   :query-type :behavior
                   :query "find the implementation"
                   :relevance [{:name "find" :grade 3}]
                   :hard-negatives []}]}
        error (try
                (evaluation/validate-corpus! invalid)
                nil
                (catch clojure.lang.ExceptionInfo thrown thrown))]
    (is error)
    (is (some #(re-find #":id or :qualified-name" %)
              (:errors (ex-data error))))))

(deftest ranked-metrics-reward-order-and-expose-hard-negatives
  (let [judgment
        {:relevance [{:qualified-name "sample/primary" :grade 3}
                     {:qualified-name "sample/helper" :grade 1}]
         :hard-negatives [{:qualified-name "sample/lookalike"}]}]
    (testing "ideal ranking"
      (is (= {:hit? true
              :first-relevant-rank 1
              :reciprocal-rank 1.0
              :ndcg 1.0
              :hard-negative-before-relevant? false}
             (evaluation/ranked-metrics
              [(result "sample/primary") (result "sample/helper")]
              judgment))))
    (testing "a lookalike ahead of the answer is visible"
      (let [metrics (evaluation/ranked-metrics
                     [(result "sample/lookalike")
                      (result "sample/primary")]
                     judgment)]
        (is (= 2 (:first-relevant-rank metrics)))
        (is (= 0.5 (:reciprocal-rank metrics)))
        (is (< (:ndcg metrics) 1.0))
        (is (:hard-negative-before-relevant? metrics))))))

(deftest one-judgment-contributes-gain-only-once
  (let [judgment
        {:relevance [{:qualified-name "sample/shared" :grade 3}]
         :hard-negatives []}
        metrics (evaluation/ranked-metrics
                 [(result "sample/shared" :clj)
                  (result "sample/shared" :cljs)]
                 judgment)]
    (is (= 1.0 (:ndcg metrics)))
    (is (= 1.0 (:reciprocal-rank metrics)))))

(deftest selectors-distinguish-cljc-platforms
  (let [judgment
        {:relevance [{:qualified-name "sample/shared"
                      :platform :cljs :grade 3}]
         :hard-negatives [{:qualified-name "sample/shared"
                           :platform :clj}]}
        metrics (evaluation/ranked-metrics
                 [(result "sample/shared" :clj)
                  (result "sample/shared" :cljs)]
                 judgment)]
    (is (= 2 (:first-relevant-rank metrics)))
    (is (= 0.5 (:reciprocal-rank metrics)))
    (is (:hard-negative-before-relevant? metrics))))

(deftest paired-significance-tests-and-determinism
  (testing "identical scores yield p = 1.0 and zero delta"
    (let [base [0.5 0.7 0.2 0.9 0.4]
          boot (evaluation/paired-bootstrap-test base base {:samples 500 :seed 42})
          rand-exact (evaluation/paired-randomization-test base base)]
      (is (= 0.0 (:delta boot)))
      (is (= 1.0 (:p-value boot)))
      (is (= 0.0 (:delta rand-exact)))
      (is (= 1.0 (:p-value rand-exact)))
      (is (true? (:exact? rand-exact)))
      (is (= 32 (:trials rand-exact)))))
  (testing "exact n <= 12 sign-flip and Monte Carlo n > 12 detect real gains deterministically"
    (let [b10 (vec (repeat 10 0.25))
          c10 (vec (repeat 10 0.85))
          r-exact (evaluation/paired-randomization-test b10 c10)
          b15 (vec (map #(* 0.05 %) (range 1 16)))
          c15 (vec (map #(+ 0.35 (* 0.05 %)) (range 1 16)))
          boot-1 (evaluation/paired-bootstrap-test b15 c15 {:samples 2000 :seed 7})
          boot-2 (evaluation/paired-bootstrap-test b15 c15 {:samples 2000 :seed 7})
          rand-1 (evaluation/paired-randomization-test b15 c15 {:samples 2000 :seed 7})
          rand-2 (evaluation/paired-randomization-test b15 c15 {:samples 2000 :seed 7})]
      (is (true? (:exact? r-exact)))
      (is (= 1024 (:trials r-exact)))
      (is (< (:p-value r-exact) 0.01))
      (is (false? (:exact? rand-1)))
      (is (< (:p-value rand-1) 0.01))
      (is (< (:p-value boot-1) 0.01))
      (is (pos? (first (:ci-95 boot-1))))
      (is (= boot-1 boot-2))
      (is (= rand-1 rand-2)))))

(deftest detect-label-drift-catches-missing-aliases-and-shadows
  (let [syms {"app/canonical" {:qualified-name "app/canonical" :name "helper"
                               :kind :symbol.kind/function :doc "Canonical impl."}
              "app/reexport" {:qualified-name "app/reexport" :name "helper"
                              :kind :symbol.kind/variable :doc "Alias for app/canonical."}
              "app/ext-alias" {:qualified-name "app/ext-alias" :name "ext"
                               :kind :symbol.kind/variable :doc "Alias for external/missing."}
              "app/var-shadow" {:qualified-name "app/var-shadow" :name "helper"
                                :kind :symbol.kind/variable :doc "Local ref to helper."}}
        corpus {:corpus/version 2
                :queries
                [{:id :q-clean
                  :relevance [{:qualified-name "app/canonical" :grade 3}]}
                 {:id :q-missing
                  :relevance [{:qualified-name "app/gone" :grade 3}]}
                 {:id :q-alias-and-shadow
                  :relevance [{:qualified-name "app/reexport" :grade 3}
                              {:qualified-name "app/ext-alias" :grade 2}
                              {:qualified-name "app/var-shadow" :grade 1}]}]}
        report (evaluation/detect-label-drift corpus syms)
        issues-by-qname (group-by :qualified-name (:findings report))]
    (is (= 3 (:checked-queries report)))
    (is (= 5 (:checked-selectors report)))
    (is (empty? (get issues-by-qname "app/canonical")))
    (is (= #{:missing-symbol} (set (map :issue (get issues-by-qname "app/gone")))))
    (is (= #{:reexport-alias :canonical-shadow}
           (set (map :issue (get issues-by-qname "app/reexport")))))
    (is (= #{:reexport-alias}
           (set (map :issue (get issues-by-qname "app/ext-alias")))))
    (is (= #{:canonical-shadow}
           (set (map :issue (get issues-by-qname "app/var-shadow")))))))
