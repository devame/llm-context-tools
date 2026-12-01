(ns llm-context.intent-test
  (:require [clojure.test :refer [deftest is testing]]
            [llm-context.intent :as intent]))

(deftest automatic-query-plans-start-shape-neutral
  (is (= :adaptive (:shape (intent/analyze "how to reset password"))))
  (is (= :multi (:seed-mode (intent/analyze "what modules expose HTTP endpoints?"))))
  (is (= :shape-neutral-retrieval
         (:reason (intent/analyze "unusual wording the old rules never knew"))))
  (is (= :lookup (:shape (intent/analyze
                          "what modules expose HTTP endpoints?"
                          {:seed-mode :single}))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Seed mode"
                        (intent/normalize-seed-mode "everything"))))

(deftest repository-names-remain-meaningful-query-terms
  (is (contains? (:query-terms (intent/analyze "where is northwind configured?"))
                 "northwind"))
  (is (contains? (:query-terms (intent/analyze "where is metabase configured?"))
                 "metabase")))

(deftest advisory-shapes-require-structural-support
  (let [plan (intent/analyze "show the relevant code")
        advice {:provider :mixedbread-32m :status :available
                :suggested-shape :flow :scores {:flow 9.0 :set 8.0}
                :margin 1.0}
        candidates [{:id "a" :structurally-qualified? true
                     :structural-reasons [:call-source]}
                    {:id "b" :structurally-qualified? true
                     :structural-reasons [:call-target]}]
        supported (intent/resolve-plan
                   plan candidates
                   {:advisory advice :exact-relationship-count 1})
        unsupported (intent/resolve-plan
                     plan candidates
                     {:advisory advice :exact-relationship-count 0})]
    (is (= :flow (:shape supported)))
    (is (= :model-plus-structure (:planning-authority supported)))
    (is (= 2 (:max-seeds supported)))
    (is (= :adaptive (:shape unsupported)))
    (is (= :shape-neutral-fallback (:planning-authority unsupported)))
    (is (= advice (:advisory unsupported)))))

(deftest low-margin-advice-remains-visible-but-does-not-resolve-shape
  (let [advice {:status :available :suggested-shape :flow :margin 0.01}
        resolved (intent/resolve-plan
                  (intent/analyze "trace it")
                  [{:id "a" :structurally-qualified? true
                    :relevance-qualified? true
                    :intent-score 2 :structural-reasons [:call-source]}
                   {:id "b" :structurally-qualified? true
                    :relevance-qualified? true
                    :intent-score 1 :structural-reasons [:call-target]}]
                  {:advisory advice :minimum-advisory-margin 0.02
                   :exact-relationship-count 1})]
    (is (= :adaptive (:shape resolved)))
    (is (false? (get-in resolved [:structural-support
                                  :advisory-confident?])))
    (is (= advice (:advisory resolved)))))

(deftest explicit-overrides-remain-authoritative
  (let [plan (intent/analyze "anything" {:seed-mode :single})
        resolved (intent/resolve-plan
                  plan []
                  {:advisory {:status :available :suggested-shape :flow}
                   :exact-relationship-count 4})]
    (is (= :lookup (:shape resolved)))
    (is (= :single (:seed-mode resolved)))
    (is (= :caller (:planning-authority resolved)))
    (is (= :no-evidence (:evidence-status resolved)))
    (is (= :rank-fallback (:seed-selection-authority resolved)))))

(deftest structural-qualification-never-reorders-learned-results
  (let [query "what modules expose HTTP endpoints?"
        plan (intent/analyze query)
        candidates [{:id "model" :name "type->model"
                     :qualified-name "app.actions/type->model"
                     :file "src/app/actions.clj" :doc "Returns a model."
                     :score 0.031}
                    {:id "safe" :name "safe-url?"
                     :qualified-name "app.http/safe-url?"
                     :file "src/app/http.clj" :doc "Checks an HTTP URL."
                     :score 0.030}
                    {:id "routes" :name "routes"
                     :qualified-name "app.session.api/routes"
                     :file "src/app/session/api.clj" :doc "`/api/session` routes."
                     :scope :scope/top-level :role :role/variable
                     :score 0.012}]
        result (intent/qualify query candidates plan)]
    (is (= ["model" "safe" "routes"] (mapv :id (:results result))))
    (is (= 0.031 (:score (first (:results result)))))
    (is (false? (:structurally-qualified? (first (:results result)))))
    (is (= [:canonical-definition]
           (:structural-reasons (last (:results result)))))
    (is (true? (:structurally-qualified? (last (:results result)))))
    (is (false? (:structurally-qualified? (second (:results result)))))
    (is (seq (:relevance-reasons (second (:results result)))))
    (is (= :annotated (:status result)))
    (is (false? (:reordered? result)))))

(deftest multi-seed-selection-is-bounded-and-diverse
  (let [plan (assoc (intent/analyze "list API endpoints") :max-seeds 2)
        candidates [{:id "a" :file "src/a.clj" :qualified-name "app.a/routes"
                     :intent-score 4 :relevance-qualified? true :structurally-qualified? true}
                    {:id "a-helper" :file "src/a.clj" :qualified-name "app.a/handler"
                     :intent-score 3 :relevance-qualified? true :structurally-qualified? true}
                    {:id "b" :file "src/b.clj" :qualified-name "app.b/routes"
                     :intent-score 2 :relevance-qualified? true :structurally-qualified? true}]]
    (is (= ["a" "b"] (mapv :id (intent/select-seeds candidates plan))))))

(deftest endpoint-root-selection-rejects-broad-semantic-matches
  (let [plan (intent/analyze "what modules expose HTTP endpoints?")
        candidates [{:id "server" :file "server.clj"
                     :qualified-name "server/respond"
                     :intent-score 9.0 :relevance-qualified? true :structurally-qualified? false}
                    {:id "routes" :file "routes.clj"
                     :qualified-name "api/routes"
                     :intent-score 5.0 :relevance-qualified? true :structurally-qualified? true}]]
    (is (= ["routes"] (mapv :id (intent/select-seeds candidates plan))))))

(deftest relevance-does-not-masquerade-as-structural-qualification
  (let [query "what are the supported databases"
        plan (intent/analyze query)
        candidates
        [{:id "impersonation" :name "set-role-if-supported!"
          :qualified-name
          "metabase-enterprise.impersonation.driver/set-role-if-supported!"
          :file "enterprise/backend/src/impersonation/driver.clj"
          :signature "[driver conn database]"}
         {:id "versions" :name "supported-db-versions"
          :qualified-name "metabase.app-db.setup/supported-db-versions"
          :file "src/metabase/app_db/setup.clj"}
         {:id "search" :name "supported-db?"
          :qualified-name "metabase.search.appdb.core/supported-db?"
          :file "src/metabase/search/appdb/core.clj"}]
        results (:results (intent/qualify query candidates plan))
        advice (fn [shape]
                 {:provider :mixedbread-32m :status :available
                  :suggested-shape shape :margin 0.2})
        resolve (fn [shape relationships]
                  (intent/resolve-plan
                   plan results
                   {:advisory (advice shape)
                    :minimum-advisory-margin 0.02
                    :exact-relationship-count relationships}))]
    (is (every? :relevance-qualified? results))
    (is (every? (complement :structurally-qualified?) results))
    (is (every? empty? (map :structural-reasons results)))
    (doseq [[shape relationships] [[:lookup 0] [:set 0] [:flow 1]]]
      (let [resolved (resolve shape relationships)]
        (is (= :adaptive (:shape resolved)))
        (is (= :advisory-not-structurally-supported (:reason resolved)))
        (is (= :relevance-only (:evidence-status resolved)))
        (is (= :relevance-fallback (:seed-selection-authority resolved)))))))

(deftest automatic-shapes-consume-only-structural-qualification
  (let [plan (intent/analyze "show the relevant definitions")
        candidate (fn [id structural?]
                    {:id id :intent-score 2.0
                     :relevance-qualified? true
                     :structurally-qualified? structural?})
        advice (fn [shape]
                 {:status :available :suggested-shape shape :margin 0.2})]
    (is (= :lookup
           (:shape
            (intent/resolve-plan
             plan [(candidate "a" true) (candidate "b" false)]
             {:advisory (advice :lookup) :exact-relationship-count 0
              :minimum-advisory-margin 0.02}))))
    (is (= :set
           (:shape
            (intent/resolve-plan
             plan [(candidate "a" true) (candidate "b" true)]
             {:advisory (advice :set) :exact-relationship-count 0
              :minimum-advisory-margin 0.02}))))))
(deftest complete-aggregate-can-qualify-one-authoritative-set-root
  (let [query "which transport providers are available?"
        advisory {:provider :fixture :status :available
                  :suggested-shape :set :margin 0.8}
        plan (assoc (intent/analyze query) :advisory-shape :set)
        candidate
        {:id "symbol:providers"
         :name "built-in-providers"
         :qualified-name "neutral.transport/built-in-providers"
         :file "src/neutral/transport.clj"
         :aggregates
         [{:kind :aggregate.kind/literal-set
           :completeness :complete-static
           :member-count 3
           :member-kind :keyword
           :members [{:value ":rail"} {:value ":road"}
                     {:value ":river"}]}]}
        qualified (intent/qualify query [candidate] plan)
        result (first (:results qualified))
        resolved (intent/resolve-plan
                  plan (:results qualified)
                  {:advisory advisory :minimum-advisory-margin 0.1
                   :exact-relationship-count 0})]
    (is (:structurally-qualified? result))
    (is (= [:complete-aggregate] (:structural-reasons result)))
    (is (= :set (:shape resolved)))
    (is (= :model-plus-structure (:planning-authority resolved)))
    (is (= :supported (get-in resolved [:answerability :status])))
    (is (= 1 (get-in resolved [:structural-support
                               :complete-aggregates])))))

(deftest below-margin-set-advice-does-not-trigger-set-requirement
  (let [plan (intent/analyze "where are backward jump limits enforced")
        low-margin-set {:provider :mixedbread-32m
                        :status :available
                        :suggested-shape :set
                        :scores {:set 10.14 :lookup 10.12 :flow 10.11}
                        :margin 0.017}
        candidates [{:id "symbol:fn"
                     :name "check-jump-limit"
                     :qualified-name "app.eval/check-jump-limit"
                     :file "src/eval.clj"
                     :scope :scope/top-level
                     :role :role/definition}]
        advisory-shape (intent/confident-advisory-shape low-margin-set 0.02)
        qualified (:results
                   (intent/qualify
                    "where are backward jump limits enforced"
                    candidates
                    (cond-> plan
                      advisory-shape (assoc :advisory-shape advisory-shape))))
        resolved (intent/resolve-plan
                  plan qualified
                  {:advisory low-margin-set
                   :minimum-advisory-margin 0.02
                   :exact-relationship-count 0})]
    (is (nil? advisory-shape))
    (is (nil? (intent/confident-advisory-shape
               {:status :unavailable :suggested-shape :set :margin 0.9}
               0.02)))
    (is (= :set (intent/confident-advisory-shape
                 {:status :available :suggested-shape :set :margin 0.02}
                 0.02)))
    (is (true? (:structurally-qualified? (first qualified))))
    (is (= [:canonical-definition] (:structural-reasons (first qualified))))
    (is (= :adaptive (:shape resolved)))
    (is (= :advisory-below-margin (:reason resolved)))
    (is (= :unknown (get-in resolved [:answerability :status])))))

(deftest stray-tail-aggregates-under-set-advice-fall-back-to-canonical-definitions
  (let [query "where is conditional evaluation handled"
        plan (assoc (intent/analyze query) :advisory-shape :set)
        fns (mapv (fn [i]
                    {:id (str "symbol:fn-" i)
                     :name (str "eval-conditional-" i)
                     :qualified-name (str "app.eval/eval-conditional-" i)
                     :file "src/eval.clj"
                     :scope :scope/top-level
                     :role :role/definition})
                  (range 11))
        stray-map {:id "symbol:stray-map"
                   :name "unrelated-keys"
                   :qualified-name "app.schema/unrelated-keys"
                   :file "src/schema.clj"
                   :scope :scope/top-level
                   :role :role/variable
                   :aggregates [{:kind :aggregate.kind/literal-set
                                 :completeness :complete-static
                                 :member-count 3
                                 :members [{:value "a"}]}]}
        qualified (intent/qualify query (conj fns stray-map) plan)
        results (:results qualified)
        seeds (intent/select-seeds results (assoc plan :max-seeds 2))]
    (is (not (some #{:complete-aggregate} (:structural-reasons (last results)))))
    (is (true? (:structurally-qualified? (first results))))
    (is (= [:canonical-definition] (:structural-reasons (first results))))
    (is (= ["symbol:fn-0" "symbol:fn-1"] (mapv :id seeds)))))

(deftest qualify-matches-inflected-stems-and-body-terms
  (let [plan (intent/analyze "WASM worker native server evaluation")
        eval-req {:id "symbol:eval-req"
                  :name "evaluate-request"
                  :qualified-name "cl-viz.app.handlers.evaluation/evaluate-request"
                  :file "frontend/src/cljs/cl_viz/app/handlers/evaluation.cljs"
                  :body-terms "standalone wasm worker api evaluate"
                  :scope :scope/top-level
                  :role :role/definition}
        qualified (intent/qualify "WASM worker native server evaluation" [eval-req] plan)
        res (first (:results qualified))]
    (is (true? (:relevance-qualified? res)))
    (is (true? (:structurally-qualified? res)))
    (is (some #{"evaluat"} (:query-terms plan)))
    (is (some #{:query-term-evaluat} (:relevance-reasons res)))
    (is (some #{:query-term-wasm} (:relevance-reasons res)))))

(deftest select-seeds-admits-top3-pure-semantic-candidates
  (let [plan (assoc (intent/analyze "evaluate language dispatch") :max-seeds 2)
        candidates [{:id "symbol:sem-top1"
                     :file "src/eval.clj"
                     :qualified-name "app.eval/dispatch"
                     :matched-by #{:lateon}
                     :relevance-qualified? false
                     :structurally-qualified? true}
                    {:id "symbol:non-struct"
                     :file "src/noise.clj"
                     :qualified-name "app.noise/local"
                     :matched-by #{:lateon}
                     :relevance-qualified? true
                     :structurally-qualified? false}
                    {:id "symbol:lex-later"
                     :file "src/other.clj"
                     :qualified-name "app.other/evaluate"
                     :matched-by #{:fts}
                     :relevance-qualified? true
                     :structurally-qualified? true}]]
    (is (= ["symbol:sem-top1" "symbol:lex-later"]
           (mapv :id (intent/select-seeds candidates plan))))))
