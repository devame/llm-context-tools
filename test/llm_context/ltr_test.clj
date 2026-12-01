(ns llm-context.ltr-test
  (:require [clojure.test :refer [deftest is testing]]
            [llm-context.ablation :as ablation]
            [llm-context.ltr :as ltr]
            [llm-context.semantic.hybrid :as hybrid]))

(deftest score-candidate-reproduces-fuse-ranked-ids-exactly
  (let [symbols {"s:exact" {:id "s:exact" :name "parse-record" :qualified-name "app/parse-record"
                            :file "src/app.clj" :doc "Exact target." :kind :symbol.kind/function :platform :clj}
                 "s:lit" {:id "s:lit" :name "error-handler" :qualified-name "app/error-handler"
                          :file "src/app.clj" :doc "Handles :err/bad." :literals ":err/bad"
                          :kind :symbol.kind/function :platform :clj}
                 "s:fn1" {:id "s:fn1" :name "parse-batch" :qualified-name "app/parse-batch"
                          :file "src/app.clj" :doc "Parse batch records rather than XML."
                          :body-terms "parse batch records stream" :kind :symbol.kind/function
                          :platform :clj :private? true}
                 "s:ns" {:id "s:ns" :name "app.core" :qualified-name "app.core"
                         :file "src/app.clj" :doc "Namespace container for parse records."
                         :body-terms "parse records container" :kind :symbol.kind/module
                         :platform :clj}
                 "s:alias" {:id "s:alias" :name "parse-alias" :qualified-name "app/parse-alias"
                            :file "src/alias.clj" :doc "Alias for app/parse-batch."
                            :body-terms "parse records" :kind :symbol.kind/variable :platform :clj}}
        opts {:semantic-score-by-id {"s:exact" 3.2 "s:lit" 2.5 "s:fn1" 4.5 "s:ns" 4.2 "s:alias" 3.8}
              :caller-counts {"s:fn1" 6 "s:ns" 1 "s:alias" 0}
              :candidate-edges [{:edge/from "s:fn1" :edge/to "s:ns" :edge/kind :edge.kind/calls}]
              :router-strategy :flow
              :include-features? true}
        custom-weights {:sem-scale-prose 0.08 :ppr-weight 0.06 :container-damp-prose 0.55 :alias-damp 0.50}
        res-default (hybrid/fuse-ranked-ids symbols "parse batch records rather than xml"
                                          ["s:fn1" "s:ns" "s:alias"]
                                          ["s:ns" "s:fn1" "s:alias"]
                                          opts)
        res-custom (hybrid/fuse-ranked-ids symbols "parse batch records rather than xml"
                                         ["s:fn1" "s:ns" "s:alias"]
                                         ["s:ns" "s:fn1" "s:alias"]
                                         (assoc opts :ranking-weights custom-weights))
        tier-res (hybrid/fuse-ranked-ids symbols "parse-record"
                                         ["s:fn1" "s:exact"]
                                         ["s:exact" "s:fn1"]
                                         opts)]
    (testing "exact match at default weights and shifted weights (< 1e-9)"
      (doseq [r res-default]
        (is (< (Math/abs (- (ltr/score-candidate hybrid/default-ranking-weights r)
                            (:score r)))
               1.0e-9)))
      (doseq [r res-custom]
        (is (< (Math/abs (- (ltr/score-candidate custom-weights r)
                            (:score r)))
               1.0e-9)))
      (doseq [r tier-res]
        (is (< (Math/abs (- (ltr/score-candidate hybrid/default-ranking-weights r)
                            (:score r)))
               1.0e-9))))))

(deftest coordinate-ascent-and-kfold-cv-are-deterministic-and-respect-tiers
  (let [mk-cand (fn [id tier lex-rrf cal-sem norm-bm25f]
                  {:id id
                   :qualified-name id
                   :score lex-rrf
                   :features {:tier tier
                              :score-aware? true
                              :prose-query? true
                              :lex-rrf lex-rrf
                              :sem-rrf (* 0.5 lex-rrf)
                              :lit-bonus 0.0
                              :cal-sem cal-sem
                              :norm-bm25f norm-bm25f
                              :field-cov norm-bm25f
                              :shape-bonus 0.0
                              :ppr 0.0 :hub 0.0 :prf 0.0
                              :prod-callers 0 :caller-centrality 0.0
                              :has-caller-counts? true
                              :private? false :container? false :alias? false
                              :contrastive-penalty? false :set-eligible? false
                              :lookup-strategy? false :flow-strategy? false
                              :term-count 4}})
        ;; True positive has strong cal-sem (1.0) & weak bm25f (0.0);
        ;; Distractor has slightly higher lex-rrf + strong bm25f (1.0) & zero cal-sem.
        mk-query (fn [qid]
                   (let [pos-id (str (name qid) "/pos")
                         neg-id (str (name qid) "/neg")]
                     {:id qid
                      :query "find matching handler"
                      :relevance [{:qualified-name pos-id :grade 3}]
                      :hard-negatives [{:qualified-name neg-id}]
                      :candidates [(mk-cand neg-id 2 0.060 0.0 1.0)
                                   (mk-cand pos-id 2 0.045 1.0 0.1)]}))
        ;; Adjust field-cov so both have equal field-cov=0.5 (lex-factor=1.0),
        ;; isolating cal-sem vs norm-bm25f cleanly:
        dataset (mapv (fn [idx]
                        (let [q (mk-query (keyword (str "q" idx)))]
                          (update q :candidates
                                  (fn [cs]
                                    (mapv #(assoc-in % [:features :field-cov] 0.5) cs)))))
                      (range 1 7))
        fit (ltr/coordinate-ascent dataset hybrid/default-ranking-weights {:passes 2 :l2-lambda 0.001})
        cv-1 (ltr/kfold-cross-validate dataset {:k 3 :seed 42 :passes 2 :l2-lambda 0.001})
        cv-2 (ltr/kfold-cross-validate dataset {:k 3 :seed 42 :passes 2 :l2-lambda 0.001})
        tier-cands [(mk-cand "app/tier2-huge" 2 1.0 1.0 1.0)
                    (mk-cand "app/tier0-exact" 0 0.001 0.0 0.0)
                    (mk-cand "app/tier1-lit" 1 0.002 0.0 0.0)]
        ranked-tiers (ltr/rank-candidates (:weights fit) tier-cands)]
    (is (< (:ndcg (ltr/evaluate-weights dataset hybrid/default-ranking-weights)) 0.7))
    (is (= 1.0 (:ndcg (:train-metrics fit))))
    (is (> (:learned-cv-ndcg cv-1) (:baseline-cv-ndcg cv-1)))
    (is (= cv-1 cv-2))
    (is (= ["app/tier0-exact" "app/tier1-lit" "app/tier2-huge"]
           (mapv :id ranked-tiers)))))

(deftest ablation-identifies-informative-and-zero-impact-signals
  (let [mk-cand (fn [id lex-rrf cal-sem norm-bm25f]
                  {:id id
                   :qualified-name id
                   :score lex-rrf
                   :features {:tier 2
                              :score-aware? true
                              :prose-query? true
                              :lex-rrf lex-rrf
                              :sem-rrf (* 0.5 lex-rrf)
                              :lit-bonus 0.0
                              :cal-sem cal-sem
                              :norm-bm25f norm-bm25f
                              :field-cov 0.5
                              :shape-bonus 0.0
                              :ppr 0.0 :hub 0.0 :prf 0.0
                              :prod-callers 0 :caller-centrality 0.0
                              :has-caller-counts? true
                              :private? false :container? false :alias? false
                              :contrastive-penalty? false :set-eligible? false
                              :lookup-strategy? false :flow-strategy? false
                              :term-count 4}})
        dataset [{:id :q1
                  :query "find semantic signal handler"
                  :relevance [{:qualified-name "q1/pos" :grade 3}]
                  :hard-negatives [{:qualified-name "q1/neg"}]
                  :candidates [(mk-cand "q1/pos" 0.055 1.0 0.0)
                               (mk-cand "q1/neg" 0.045 0.0 0.8)]}]
        res (ablation/ablate-dataset dataset)
        zero-set (set (:zero-impact-groups res))
        top-drop (first (:ablations res))]
    (is (= 1.0 (get-in res [:baseline :ndcg])))
    (is (= :semantic (:group top-drop)))
    (is (neg? (:delta-ndcg top-drop)))
    (is (not (contains? zero-set :semantic)))
    (is (every? zero-set [:ppr :hub :prf :set-bonus :alias-damping :contrastive-damping]))))
