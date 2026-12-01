(ns llm-context.semantic.graph-propagation-test
  (:require [clojure.test :refer [deftest is]]
            [llm-context.semantic.graph-propagation :as gp]
            [llm-context.semantic.hybrid :as hybrid]))

(deftest ppr-and-hits-hub-promote-connected-neighbors-and-orchestrators
  (let [entries (concat
                 [{:k ["app/seed-1" "src/app.clj"] :ids-for-k ["s1"] :tier 2
                   :stage1-score 0.25
                   :enriched {:id "s1" :kind :symbol.kind/function :file "src/app.clj"}}
                  {:k ["app/seed-2" "src/app.clj"] :ids-for-k ["s2"] :tier 2
                   :stage1-score 0.22
                   :enriched {:id "s2" :kind :symbol.kind/function :file "src/app.clj"}}
                  {:k ["app/callee-target" "src/app.clj"] :ids-for-k ["callee"] :tier 2
                   :stage1-score 0.08
                   :enriched {:id "callee" :kind :symbol.kind/function :file "src/app.clj"}}
                  {:k ["app/isolated" "src/other.clj"] :ids-for-k ["iso"] :tier 2
                   :stage1-score 0.08
                   :enriched {:id "iso" :kind :symbol.kind/function :file "src/other.clj"}}
                  {:k ["app/orchestrator" "src/app.clj"] :ids-for-k ["orch"] :tier 2
                   :stage1-score 0.07
                   :enriched {:id "orch" :kind :symbol.kind/function :file "src/app.clj"}}
                  {:k ["app/super-hub" "src/util.clj"] :ids-for-k ["super"] :tier 2
                   :stage1-score 0.07
                   :enriched {:id "super" :kind :symbol.kind/function :file "src/util.clj"}}]
                 (map (fn [i]
                        {:k [(str "app/pad-" i) "src/pad.clj"]
                         :ids-for-k [(str "pad-" i)]
                         :tier 2
                         :stage1-score 0.01
                         :enriched {:id (str "pad-" i) :kind :symbol.kind/function :file "src/pad.clj"}})
                      (range 20)))
        super-edges (map (fn [i]
                           {:kind :edge.kind/calls :from "super" :to (str "ext-" i)})
                         (range 60))
        edges (concat
               [{:kind :edge.kind/calls :from "s1" :to "callee"}
                {:kind :edge.kind/calls :from "orch" :to "s1"}
                {:kind :edge.kind/calls :from "orch" :to "s2"}
                {:kind :edge.kind/calls :from "super" :to "s1"}
                {:kind :edge.kind/calls :from "super" :to "s2"}]
               super-edges)
        {:keys [ppr hub]} (gp/propagate entries edges {:production-only? true})]
    (is (> (get ppr ["app/callee-target" "src/app.clj"] 0.0)
           (get ppr ["app/isolated" "src/other.clj"] 0.0)))
    (is (= 0.0 (get ppr ["app/isolated" "src/other.clj"] 0.0)))
    (is (> (get hub ["app/orchestrator" "src/app.clj"] 0.0) 0.0))
    (is (> (get hub ["app/orchestrator" "src/app.clj"] 0.0)
           (get hub ["app/super-hub" "src/util.clj"] 0.0)))))

(deftest topic-bridges-and-production-filtering-and-tier-isolation
  (let [entries [{:k ["ui/disp" "src/ui.cljs"] :ids-for-k ["d1"] :tier 2
                  :stage1-score 0.25
                  :enriched {:id "d1" :kind :symbol.kind/function :file "src/ui.cljs"}}
                 {:k ["ui/reg" "src/ui.cljs"] :ids-for-k ["r1"] :tier 2
                  :stage1-score 0.05
                  :enriched {:id "r1" :kind :symbol.kind/function :file "src/ui.cljs"}}
                 {:k ["ui-test/t1" "test/ui_test.cljs"] :ids-for-k ["t1"] :tier 2
                  :stage1-score 0.05
                  :enriched {:id "t1" :kind :symbol.kind/function :file "test/ui_test.cljs"}}
                 {:k ["ui" "src/ui.cljs"] :ids-for-k ["ns1"] :tier 2
                  :stage1-score 0.20
                  :enriched {:id "ns1" :kind :symbol.kind/namespace :file "src/ui.cljs"}}]
        edges [{:kind :edge.kind/event-dispatches :from "d1" :to "topic:save"}
               {:kind :edge.kind/topic-registers :from "r1" :to "topic:save"}
               {:kind :edge.kind/calls :from "d1" :to "t1"}
               {:kind :edge.kind/contains :from "ns1" :to "r1"}]
        {:keys [ppr]} (gp/propagate entries edges {:production-only? true})]
    (is (> (get ppr ["ui/reg" "src/ui.cljs"] 0.0) 0.0))
    (is (nil? (get ppr ["ui-test/t1" "test/ui_test.cljs"])))
    (is (nil? (get ppr ["ui" "src/ui.cljs"]))))

  (let [symbols {"symbol:lit" {:id "symbol:lit"
                               :name "literal-holder"
                               :qualified-name "app/literal-holder"
                               :file "src/app.clj"
                               :literals ":special-opt"
                               :kind :symbol.kind/function
                               :platform :clj}
                 "symbol:seed" {:id "symbol:seed"
                                :name "seed-handler"
                                :qualified-name "app/seed-handler"
                                :file "src/app.clj"
                                :doc "Seed handler."
                                :kind :symbol.kind/function
                                :platform :clj}
                 "symbol:callee" {:id "symbol:callee"
                                  :name "target-callee"
                                  :qualified-name "app/target-callee"
                                  :file "src/app.clj"
                                  :doc "Connected helper."
                                  :kind :symbol.kind/function
                                  :platform :clj}
                 "symbol:isolated" {:id "symbol:isolated"
                                    :name "isolated-helper"
                                    :qualified-name "app/isolated-helper"
                                    :file "src/app.clj"
                                    :doc "Disconnected helper."
                                    :kind :symbol.kind/function
                                    :platform :clj}}
        edges [{:kind :edge.kind/calls :from "symbol:seed" :to "symbol:callee"}]
        sem-scores {"symbol:seed" 20.0 "symbol:callee" 10.0 "symbol:isolated" 10.0}
        ranked-tier2 (hybrid/fuse-ranked-ids
                      symbols "seed handler helper"
                      ["symbol:seed" "symbol:isolated" "symbol:callee"]
                      ["symbol:seed" "symbol:isolated" "symbol:callee"]
                      {:semantic-score-by-id sem-scores
                       :candidate-edges edges
                       :production-only? true})
        ranked-lit (hybrid/fuse-ranked-ids
                    symbols ":special-opt"
                    ["symbol:seed" "symbol:callee" "symbol:lit"]
                    ["symbol:seed" "symbol:callee" "symbol:lit"]
                    {:semantic-score-by-id (assoc sem-scores "symbol:lit" 5.0)
                     :candidate-edges edges
                     :production-only? true})]
    (is (< (.indexOf (mapv :id ranked-tier2) "symbol:callee")
           (.indexOf (mapv :id ranked-tier2) "symbol:isolated")))
    (is (= "symbol:lit" (:id (first ranked-lit))))))
