(ns llm-context.query-test
  (:require [clojure.test :refer [deftest is]]
            [llm-context.config :as config]
            [llm-context.graph.read :as graph-read]
            [llm-context.model.ids :as ids]
            [llm-context.project :as project]
            [llm-context.query :as query]
            [llm-context.store :as store]
            [llm-context.test-support.db :as db-support])
  (:import [java.nio.file Files]))

(defn fixture []
  (let [root (Files/createTempDirectory "llm-context-query-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:src/a.clj"
              :file/path "src/a.clj" :file/language :language/clojure
              :file/content-hash (ids/content-hash "fixture")
              :file/size 7 :file/modified-at 1}
        symbol (fn [id name line]
                 {:entity/type :entity.type/symbol :symbol/id id :symbol/name name
                  :symbol/qualified-name (str "sample/" name)
                  :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
                  :symbol/platform :clj :symbol/analyzer :test
                  :symbol/scope :scope/top-level
                  :symbol/role :role/definition
                  :symbol/indexable? true
                  :source/start-line line :source/start-column 1
                  :source/end-line (+ line 2) :source/end-column 1})
        caller (assoc (symbol "symbol:caller" "caller" 1)
                      :symbol/signature "[connection]"
                      :symbol/doc "Initialize the persistent database connection")
        callee (symbol "symbol:callee" "callee" 5)
        edge {:entity/type :entity.type/edge :edge/id "edge:call"
              :edge/kind :edge.kind/calls :edge/from (:symbol/id caller)
              :edge/to (:symbol/id callee) :edge/target-text "callee"
              :edge/resolution :resolution/exact :edge/confidence 1.0
              :edge/evidence :test-exact
              :source/start-line 2 :source/start-column 2
              :source/end-line 2 :source/end-column 10}
        effect {:entity/type :entity.type/effect :effect/id "effect:log"
                :effect/kind :effect.kind/logging :effect/symbol (:symbol/id caller)
                :effect/detail "println" :effect/confidence 0.99
                :source/start-line 2 :source/start-column 2
                :source/end-line 2 :source/end-column 10}
        external {:entity/type :entity.type/reference
                  :reference/id "reference:external"
                  :reference/symbol (:symbol/id caller)
                  :reference/kind :edge.kind/calls
                  :reference/target-text "clojure.core/swap!"
                  :reference/qualified-target "clojure.core/swap!"
                  :reference/classification :external
                  :reference/evidence :test-reference
                  :source/start-line 2 :source/start-column 11}
        unresolved {:entity/type :entity.type/reference
                    :reference/id "reference:missing"
                    :reference/symbol (:symbol/id caller)
                    :reference/kind :edge.kind/calls
                    :reference/target-text "missing"
                    :reference/classification :unresolved
                    :reference/evidence :test-reference
                    :source/start-line 3 :source/start-column 1}
        topic {:entity/type :entity.type/topic :topic/id "topic:save"
               :topic/kind :event :topic/key ":save" :topic/platform :clj}
        topic-edge {:entity/type :entity.type/edge :edge/id "edge:dispatch"
                    :edge/kind :edge.kind/event-dispatches
                    :edge/from (:symbol/id caller) :edge/to (:topic/id topic)
                    :edge/target-text ":save"
                    :edge/resolution :resolution/exact :edge/confidence 1.0
                    :edge/evidence :test-topic
                    :source/start-line 3 :source/start-column 2}]
    {:project project :file file
     :entities [caller callee edge effect external unresolved topic topic-edge]}))

(deftest datalog-query-surface
  (let [{:keys [project file entities]} (fixture)]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file entities)
      (is (= 9 (:entities (query/stats graph))))
      (is (= 1 (:files (query/stats graph))))
      (is (= "sample/callee" (:qualified-name (first (query/symbols graph "callee")))))
      (is (= "sample/caller"
             (:qualified-name
              (first (query/symbols graph "persistent database")))))
      (is (= "sample/caller"
             (:qualified-name
              (first (query/symbols graph "initialize connection")))))
      (is (some #{"sample/caller"}
                (map :qualified-name
                     (:suggestions (query/find-symbol graph "callre")))))
      (is (= "sample/caller" (:name (first (query/callers graph "symbol:callee")))))
      (is (= "sample/callee" (:name (first (query/callees graph "symbol:caller")))))
      (is (= :external
             (:classification
              (second (query/callees graph "symbol:caller"
                                     {:include-external? true})))))
      (is (= "missing" (:target (first (query/unresolved graph)))))
      (is (empty? (query/unresolved graph {:classification :dynamic})))
      (is (= "sample/caller"
             (:symbol (first (query/topic-relationships graph ":save")))))
      (is (= [{:id "symbol:callee" :name "sample/callee" :depth 1}]
             (:results
              (query/transitive-callees graph "symbol:caller"))))
      (is (= :effect.kind/logging (:kind (first (query/effects graph)))))
      (is (= #{"symbol:caller"}
             (set (map :id (query/entry-points graph))))))))

(deftest aggregate-members-contribute-independent-lexical-candidates
  (let [{:keys [project file entities]} (fixture)
        owner (first entities)
        aggregate {:entity/type :entity.type/aggregate
                   :aggregate/id "aggregate:transports"
                   :aggregate/name "built-in-transports"
                   :aggregate/kind :aggregate.kind/literal-set
                   :aggregate/owner (:symbol/id owner)
                   :aggregate/file (:file/id file)
                   :aggregate/completeness :complete-static
                   :aggregate/member-count 2
                   :aggregate/member-kind :keyword
                   :aggregate/analyzer :neutral-fixture
                   :aggregate/search-text
                   "built-in transports rail river complete static registry"
                   :source/start-line 1 :source/start-column 1
                   :source/end-line 3 :source/end-column 1}
        member {:entity/type :entity.type/membership
                :membership/id "membership:river"
                :membership/aggregate (:aggregate/id aggregate)
                :membership/value ":river"
                :membership/value-kind :keyword
                :membership/ordinal 1
                :membership/evidence :literal
                :source/start-line 2 :source/start-column 2}]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file (into entities [aggregate member]))
      (let [results (query/aggregate-symbols graph "river" 10)]
        (is (= [(:symbol/id owner)] (mapv :id results)))
        (is (= :complete-static
               (get-in results [0 :aggregates 0 :completeness])))
        (is (= ":river"
               (get-in results [0 :aggregates 0 :members 0 :value]))))
      (with-redefs [query/symbols
                    (fn [_ received _]
                      (is (= "river" received)
                          "the lexical channel receives the unchanged query")
                      [])]
        (let [response
              (query/search-explain-with-attempt
               graph (config/defaults) "river"
               {:mode :fts-only :status :not-requested :candidates []}
               {:mode :fts-only :intent-rerank? true
                :intent-advisory
                {:provider :fixture :status :available
                 :suggested-shape :set :margin 0.8}})]
          (is (= [(:symbol/id owner)] (mapv :id (:results response))))
          (is (= :supported
                 (get-in response [:retrieval :query-plan
                                   :answerability :status]))))))))

(deftest advisory-flow-plan-requires-an-exact-candidate-relationship
  (let [{:keys [project file entities]} (fixture)
        candidates [{:id "symbol:caller" :name "validate-input"
                     :qualified-name "sample/validate-input" :file "src/a.clj"
                     :scope :scope/top-level :role :role/definition}
                    {:id "symbol:callee" :name "validate-output"
                     :qualified-name "sample/validate-output" :file "src/b.clj"
                     :scope :scope/top-level :role :role/definition}]
        advisory {:provider :mixedbread-32m :status :available
                  :suggested-shape :flow
                  :scores {:flow 10.0 :lookup 9.9 :set 9.8}
                  :margin 0.1}]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file entities)
      (with-redefs [query/symbols (fn [_ _ limit]
                                    ;; The original query is the only lexical
                                    ;; request and receives the full budget.
                                    (is (= 100 limit))
                                    candidates)]
        (let [response
              (query/search-explain-with-attempt
               graph (config/defaults) "how is input validated before output"
               {:mode :fts-only :status :not-requested :candidates []}
               {:mode :fts-only :intent-rerank? true
                :intent-advisory advisory})
              plan (get-in response [:retrieval :query-plan])]
          (is (= :flow (:shape plan)))
          (is (= :model-plus-structure (:planning-authority plan)))
          (is (= 1 (get-in plan [:structural-support
                                 :exact-relationships])))
          (is (= advisory (:advisory plan))))))))

(deftest advisory-flow-plan-rejects-non-execution-relationships
  (let [{:keys [project file entities]} (fixture)
        entities (mapv #(if (= "edge:call" (:edge/id %))
                          (assoc % :edge/kind :edge.kind/contains)
                          %)
                       entities)
        candidates [{:id "symbol:caller" :name "validate-input"
                     :qualified-name "sample/validate-input" :file "src/a.clj"
                     :scope :scope/top-level :role :role/definition}
                    {:id "symbol:callee" :name "validate-output"
                     :qualified-name "sample/validate-output" :file "src/b.clj"
                     :scope :scope/top-level :role :role/definition}]
        advisory {:provider :mixedbread-32m :status :available
                  :suggested-shape :flow :scores {:flow 10.0 :set 9.8}
                  :margin 0.2}]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file entities)
      (with-redefs [query/symbols (fn [_ _ _] candidates)]
        (let [response
              (query/search-explain-with-attempt
               graph (config/defaults) "how is input validated before output"
               {:mode :fts-only :status :not-requested :candidates []}
               {:mode :fts-only :intent-rerank? true
                :intent-advisory advisory})
              plan (get-in response [:retrieval :query-plan])]
          (is (= :adaptive (:shape plan)))
          (is (= :advisory-not-structurally-supported (:reason plan)))
          (is (= :shape-neutral-fallback (:planning-authority plan)))
          (is (= 0 (get-in plan [:structural-support
                                 :exact-relationships]))))))))

(defn trace-fixture [unrelated-count]
  (let [root (Files/createTempDirectory "llm-context-trace-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:src/trace.clj"
              :file/path "src/trace.clj" :file/language :language/clojure
              :file/content-hash (ids/content-hash "trace")
              :file/size 5 :file/modified-at 1}
        symbol (fn [id name line]
                 {:entity/type :entity.type/symbol :symbol/id id
                  :symbol/name name :symbol/qualified-name (str "trace/" name)
                  :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
                  :symbol/platform :clj :symbol/analyzer :test
                  :symbol/scope :scope/top-level :symbol/role :role/definition
                  :symbol/indexable? true
                  :source/start-line line :source/start-column 1
                  :source/end-line line :source/end-column 10})
        symbols [(symbol "symbol:source" "source" 1)
                 (symbol "symbol:a" "a" 2)
                 (symbol "symbol:b" "b" 3)
                 (symbol "symbol:c" "c" 4)
                 (symbol "symbol:non-call" "non-call" 5)]
        unrelated (mapv #(symbol (str "symbol:unrelated-" %)
                                 (str "unrelated-" %) (+ 10 %))
                        (range unrelated-count))
        edge (fn [id kind from to]
               {:entity/type :entity.type/edge :edge/id id :edge/kind kind
                :edge/from from :edge/to to :edge/target-text to
                :edge/resolution :resolution/exact :edge/confidence 1.0
                :edge/evidence :test-exact})
        edges [(edge "edge:source-a" :edge.kind/calls
                     "symbol:source" "symbol:a")
               (edge "edge:source-b" :edge.kind/calls
                     "symbol:source" "symbol:b")
               (edge "edge:a-c" :edge.kind/calls "symbol:a" "symbol:c")
               (edge "edge:b-c" :edge.kind/calls "symbol:b" "symbol:c")
               (edge "edge:cycle" :edge.kind/calls "symbol:c" "symbol:source")
               (edge "edge:contains" :edge.kind/contains
                     "symbol:source" "symbol:non-call")]]
    {:project project :file file
     :entities (vec (concat symbols unrelated edges))}))

(deftest trace-is-call-only-cycle-safe-bounded-and-deterministic
  (let [{:keys [project file entities]} (trace-fixture 0)]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file entities)
      (let [complete (query/transitive-callees
                      graph "symbol:source" {:depth 4 :limit 20})]
        (is (= [["symbol:a" 1] ["symbol:b" 1] ["symbol:c" 2]]
               (mapv (juxt :id :depth) (:results complete))))
        (is (false? (:truncated? complete)))
        (is (not-any? #{"symbol:non-call"}
                      (map :id (:results complete)))))
      (let [depth-limited (query/transitive-callees
                           graph "symbol:source" {:depth 1 :limit 20})]
        (is (true? (:truncated? depth-limited)))
        (is (= {:depth? true :limit? false}
               (:truncation depth-limited))))
      (let [result-limited (query/transitive-callees
                            graph "symbol:source" {:depth 4 :limit 1})]
        (is (= ["symbol:a"] (mapv :id (:results result-limited))))
        (is (= {:depth? false :limit? true}
               (:truncation result-limited))))
      (is (db-support/completes-while-monitor-held?
           graph #(query/transitive-callees graph "symbol:source") 2000)))))

(defn trace-operation-counts [unrelated-count]
  (let [{:keys [project file entities]} (trace-fixture unrelated-count)]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file entities)
      (:counts
       (db-support/with-operation-counts
         (query/transitive-callees graph "symbol:source"))))))

(deftest trace-database-cardinality-is-independent-of-disconnected-symbols
  (let [small (trace-operation-counts 0)
        large (trace-operation-counts 500)]
    (is (= small large))
    (is (<= (:query large) 4))
    (is (= 1 (:pull large)))
    (is (zero? (:entity large)))))

(deftest trace-command-validates-options-and-uses-configured-defaults
  (let [{:keys [project file entities]} (trace-fixture 0)
        settings (assoc (config/defaults) :context
                        {:default-max-tokens 8000
                         :trace-depth 1 :trace-limit 1})]
    (store/with-store [graph project settings]
      (store/replace-file! graph file entities)
      (is (= 1 (:depth (query/trace-command
                        graph settings ["symbol:source"]))))
      (is (= 1 (:limit (query/trace-command
                        graph settings ["symbol:source"]))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown query trace"
                            (query/trace-command
                             graph settings ["symbol:source" "--wat" "1"])))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"positive integer"
                            (query/trace-command
                             graph settings ["symbol:source" "--depth" "0"])))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown trace source"
                            (query/transitive-callees graph "symbol:missing"))))))

(deftest fuzzy-suggestions-evaluate-only-an-indexed-bounded-pool
  (let [{:keys [project file entities]} (trace-fixture 500)]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file entities)
      (let [calls (atom 0)
            original query/edit-distance
            measured
            (db-support/with-operation-counts
              (with-redefs [query/edit-distance
                            (fn [left right]
                              (swap! calls inc)
                              (original left right))]
                (query/symbol-suggestions graph "sourve")))]
        (is (some #{"trace/source"}
                  (map :qualified-name (:value measured))))
        (is (<= @calls 128))
        (is (= 1 (get-in measured [:counts :query])))
        (is (zero? (get-in measured [:counts :pull])))))))

(deftest indexed-substring-selection-is-a-lazy-fallback
  (let [{:keys [project file entities]} (fixture)]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file entities)
      (with-redefs [query/lexical-candidates
                    (fn [& _]
                      (throw (ex-info "fallback should not run" {})))]
        (is (= "sample/caller"
               (:qualified-name (first (query/symbols graph "caller")))))))))

(deftest below-margin-advisory-does-not-disqualify-canonical-functions
  (let [{:keys [project file entities]} (fixture)
        owner (first entities)
        agg {:entity/type :entity.type/aggregate
             :aggregate/id "aggregate:keys"
             :aggregate/name "stub-keys"
             :aggregate/kind :aggregate.kind/literal-set
             :aggregate/owner (:symbol/id owner)
             :aggregate/file (:file/id file)
             :aggregate/completeness :complete-static
             :aggregate/member-count 2
             :aggregate/member-kind :keyword
             :aggregate/analyzer :neutral-fixture
             :aggregate/search-text "stub keys alpha beta"
             :source/start-line 1 :source/start-column 1
             :source/end-line 2 :source/end-column 1}
        member {:entity/type :entity.type/membership
                :membership/id "membership:alpha"
                :membership/aggregate (:aggregate/id agg)
                :membership/value ":alpha"
                :membership/value-kind :keyword
                :membership/ordinal 1
                :membership/evidence :literal
                :source/start-line 1 :source/start-column 2}
        fn-candidate {:id "symbol:callee" :name "callee"
                      :qualified-name "sample/callee" :file "src/a.clj"
                      :scope :scope/top-level :role :role/definition}
        owner-candidate {:id "symbol:caller" :name "caller"
                         :qualified-name "sample/caller" :file "src/a.clj"
                         :scope :scope/top-level :role :role/definition}]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file (into entities [agg member]))
      (with-redefs [query/symbols (fn [_ _ _] [fn-candidate owner-candidate])
                    query/aggregate-symbols (fn [_ _ _] [])]
        (let [response
              (query/search-explain-with-attempt
               graph (config/defaults) "where is callee implemented"
               {:mode :fts-only :status :not-requested :candidates []}
               {:mode :fts-only
                :intent-rerank? true
                :intent-advisory {:provider :mixedbread-32m
                                  :status :available
                                  :suggested-shape :set
                                  :margin 0.017}})
              results (:results response)
              by-id (into {} (map (juxt :id identity)) results)]
          (is (true? (get-in by-id ["symbol:callee" :structurally-qualified?])))
          (is (= [:canonical-definition]
                 (get-in by-id ["symbol:callee" :structural-reasons])))
          (is (= :adaptive (get-in response [:retrieval :query-plan :shape])))
          (is (= :advisory-below-margin
                 (get-in response [:retrieval :query-plan :reason])))
          (is (= :unknown
                 (get-in response [:retrieval :query-plan
                                   :answerability :status]))))))))

(deftest fulltext-symbol-search-honors-limits-beyond-ten
  (let [root (Files/createTempDirectory "llm-context-fts-top-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:src/many.clj"
              :file/path "src/many.clj" :file/language :language/clojure
              :file/content-hash (ids/content-hash "many")
              :file/size 250 :file/modified-at 1}
        syms (mapv (fn [idx]
                     {:entity/type :entity.type/symbol
                      :symbol/id (format "symbol:stmt-%02d" idx)
                      :symbol/name (format "stmt-fn-%02d" idx)
                      :symbol/qualified-name (format "sample.many/stmt-fn-%02d" idx)
                      :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
                      :symbol/platform :clj :symbol/analyzer :test
                      :symbol/scope :scope/top-level :symbol/role :role/definition
                      :symbol/indexable? true
                      :symbol/doc "Statement dispatch helper"
                      :source/start-line (inc idx) :source/start-column 1
                      :source/end-line (+ idx 2) :source/end-column 1})
                   (range 25))]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file syms)
      (is (= 25 (count (query/symbols graph "many" 50))))
      (is (= 25 (count (query/find-symbol graph "many")))))))

(deftest outline-and-files-queries-resolve-paths-filter-and-sort
  (let [root (Files/createTempDirectory "llm-context-outline-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        f1 {:entity/type :entity.type/file :file/id "file:src/a/eval.janet"
            :file/path "src/a/eval.janet" :file/language :language/janet
            :file/content-hash (ids/content-hash "eval-a")
            :file/size 100 :file/modified-at 1}
        f2 {:entity/type :entity.type/file :file/id "file:src/b/eval.janet"
            :file/path "src/b/eval.janet" :file/language :language/janet
            :file/content-hash (ids/content-hash "eval-b")
            :file/size 100 :file/modified-at 1}
        f3 {:entity/type :entity.type/file :file/id "file:src/statements.janet"
            :file/path "src/statements.janet" :file/language :language/janet
            :file/content-hash (ids/content-hash "statements")
            :file/size 100 :file/modified-at 1}
        mk-sym (fn [fid id name qname kind line end-line sig]
                 (cond-> {:entity/type :entity.type/symbol
                          :symbol/id id :symbol/name name
                          :symbol/qualified-name qname
                          :symbol/kind kind :symbol/file fid
                          :symbol/platform :janet :symbol/analyzer :test
                          :symbol/scope :scope/top-level :symbol/role :role/definition
                          :symbol/indexable? true
                          :source/start-line line :source/start-column 1
                          :source/end-line end-line :source/end-column 10}
                   sig (assoc :symbol/signature sig)))
        s-mod (mk-sym (:file/id f3) "symbol:mod" "src/statements" "src/statements"
                      :symbol.kind/module 1 50 nil)
        s-var (mk-sym (:file/id f3) "symbol:v" "dispatch-table" "src/statements/dispatch-table"
                      :symbol.kind/variable 5 6 nil)
        s-fn2 (mk-sym (:file/id f3) "symbol:fn2" "second-fn" "src/statements/second-fn"
                      :symbol.kind/function 20 30 "[state]" )
        s-fn1 (mk-sym (:file/id f3) "symbol:fn1" "first-fn" "src/statements/first-fn"
                      :symbol.kind/function 10 18 "[stmt]")]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph f1 [(mk-sym (:file/id f1) "symbol:a" "alpha" "src/a/eval/alpha"
                                              :symbol.kind/function 1 2 "[]")])
      (store/replace-file! graph f2 [(mk-sym (:file/id f2) "symbol:b" "beta" "src/b/eval/beta"
                                              :symbol.kind/function 1 2 "[]")])
      (store/replace-file! graph f3 [s-mod s-fn2 s-var s-fn1])
      (let [full (query/outline graph "statements.janet")]
        (is (= "src/statements.janet" (:file full)))
        (is (= ["src/statements" "dispatch-table" "first-fn" "second-fn"]
               (mapv :name (:symbols full))))
        (is (= [1 5 10 20] (mapv :line (:symbols full))))
        (is (= [50 6 18 30] (mapv :end-line (:symbols full)))))
      (let [fns (query/outline-command graph ["src/statements.janet" "--kind" "function"])]
        (is (= ["first-fn" "second-fn"] (mapv :name (:symbols fns))))
        (is (= ["[stmt]" "[state]"] (mapv :signature (:symbols fns)))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Ambiguous file path"
                            (query/outline graph "eval.janet")))
      (is (= "src/a/eval.janet" (:file (query/outline graph "a/eval.janet"))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"did you mean"
                            (query/outline graph "statem")))
      (is (= ["src/a/eval.janet" "src/b/eval.janet" "src/statements.janet"]
             (mapv :file (query/files graph))))
      (is (= ["src/a/eval.janet" "src/b/eval.janet"]
             (mapv :file (query/files-command graph ["EVAL"])))))))

(deftest natural-language-query-ranks-the-dispatcher-over-alphabetical-ties
  ;; Regression for docs/agent-reports/20261130-034030-*: every symbol in the
  ;; file matched the path token "statements" equally, and ties fell back to
  ;; alphabetical order, so the dispatcher was not in the top 10.
  (let [root (Files/createTempDirectory "llm-context-dispatch-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:evaluator/statements.janet"
              :file/path "evaluator/statements.janet" :file/language :language/janet
              :file/content-hash (ids/content-hash "statements")
              :file/size 400 :file/modified-at 1}
        sym (fn [idx name doc]
              (cond-> {:entity/type :entity.type/symbol
                       :symbol/id (str "symbol:" name)
                       :symbol/name name
                       :symbol/qualified-name (str "evaluator/statements/" name)
                       :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
                       :symbol/platform :janet :symbol/analyzer :test
                       :symbol/scope :scope/top-level :symbol/role :role/definition
                       :symbol/indexable? true
                       :source/start-line (inc idx) :source/start-column 1
                       :source/end-line (+ idx 2) :source/end-column 1}
                doc (assoc :symbol/doc doc)))
        fillers (map-indexed (fn [i n] (sym (inc i) n nil))
                             ["eval-callsubr" "eval-chgvar" "eval-conditional" "eval-cpyf"
                              "eval-dcl" "eval-do" "eval-if" "eval-label" "eval-leave"
                              "eval-select" "eval-subr" "eval-when"])
        dispatcher (sym 40 "dispatch-eval-statement" "Evaluate one statement by its AST type.")]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file (vec (cons dispatcher fillers)))
      (is (= "dispatch-eval-statement"
             (:name (first (query/symbols graph "where are statements dispatched" 50))))))))

(deftest query-supports-separator-variants-literals-idf-cljc-and-excludes-contains-callers
  (let [root (Files/createTempDirectory "llm-context-query-fixes-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:src/eval.cljc"
              :file/path "src/eval.cljc" :file/language :language/clojure-common
              :file/content-hash (ids/content-hash "eval-cljc")
              :file/size 500 :file/modified-at 1}
        ns-sym {:entity/type :entity.type/symbol :symbol/id "symbol:ns"
                :symbol/name "eval" :symbol/qualified-name "eval"
                :symbol/kind :symbol.kind/namespace :symbol/file (:file/id file)
                :symbol/platform :clj :symbol/analyzer :test
                :symbol/scope :scope/namespace :symbol/role :role/namespace
                :symbol/indexable? false
                :source/start-line 1 :source/start-column 1
                :source/end-line 1 :source/end-column 10}
        disp-clj {:entity/type :entity.type/symbol :symbol/id "symbol:disp-clj"
                  :symbol/name "dispatch-eval-statement"
                  :symbol/qualified-name "eval/dispatch-eval-statement"
                  :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
                  :symbol/platform :clj :symbol/analyzer :test
                  :symbol/scope :scope/top-level :symbol/role :role/definition
                  :symbol/indexable? true
                  :symbol/doc "Evaluate statements."
                  :symbol/literals "DATE_COMMAND_RULES"
                  :source/start-line 3 :source/start-column 1
                  :source/end-line 5 :source/end-column 1}
        disp-cljs (assoc disp-clj
                         :symbol/id "symbol:disp-cljs"
                         :symbol/platform :cljs)
        common-fn (fn [i]
                    {:entity/type :entity.type/symbol :symbol/id (str "symbol:common-" i)
                     :symbol/name (str "generic-helper-" i)
                     :symbol/qualified-name (str "eval/generic-helper-" i)
                     :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
                     :symbol/platform :clj :symbol/analyzer :test
                     :symbol/scope :scope/top-level :symbol/role :role/definition
                     :symbol/indexable? true
                     :symbol/doc "Handle generic helper logic."
                     :source/start-line (+ 7 i) :source/start-column 1
                     :source/end-line (+ 8 i) :source/end-column 1})
        rare-fn {:entity/type :entity.type/symbol :symbol/id "symbol:rare"
                 :symbol/name "ovrdbf-apply"
                 :symbol/qualified-name "eval/ovrdbf-apply"
                 :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
                 :symbol/platform :clj :symbol/analyzer :test
                 :symbol/scope :scope/top-level :symbol/role :role/definition
                 :symbol/indexable? true
                 :source/start-line 21 :source/start-column 1
                 :source/end-line 23 :source/end-column 1}
        contains-edge {:entity/type :entity.type/edge :edge/id "edge:contains"
                       :edge/kind :edge.kind/contains
                       :edge/from "symbol:ns" :edge/to "symbol:rare"
                       :edge/target-text "ovrdbf-apply"
                       :edge/resolution :resolution/exact :edge/confidence 1.0
                       :edge/evidence :containment}
        call-edge {:entity/type :entity.type/edge :edge/id "edge:calls"
                   :edge/kind :edge.kind/calls
                   :edge/from "symbol:disp-clj" :edge/to "symbol:rare"
                   :edge/target-text "ovrdbf-apply"
                   :edge/resolution :resolution/exact :edge/confidence 1.0
                   :edge/evidence :direct-call}]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file
                           (into [ns-sym disp-clj disp-cljs rare-fn
                                  contains-edge call-edge]
                                 (map common-fn (range 4))))
      (let [snake-hits (query/symbols graph "dispatch_eval_statement")
            snake-find (query/find-symbol graph "dispatch_eval_statement")
            lit-hits (query/symbols graph "DATE_COMMAND_RULES")
            idf-hits (query/symbols graph "ovrdbf generic")
            rare-callers (query/callers graph "symbol:rare")]
        (is (= ["eval/dispatch-eval-statement"] (mapv :qualified-name snake-hits)))
        (is (= [:clj :cljs] (:platforms (first snake-hits))))
        (is (= 1 (count snake-find)))
        (is (= "eval/dispatch-eval-statement" (:qualified-name (first lit-hits))))
        (is (= "eval/ovrdbf-apply" (:qualified-name (first idf-hits))))
        (is (= ["eval/dispatch-eval-statement"] (mapv :name rare-callers)))))))

(deftest cljc-callers-expand-across-platforms-and-unresolved-filters
  (let [root (Files/createTempDirectory "llm-context-cljc-callers-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        cljc-file {:entity/type :entity.type/file :file/id "file:src/shared.cljc"
                   :file/path "src/shared.cljc" :file/language :language/clojure-common
                   :file/content-hash (ids/content-hash "shared-cljc")
                   :file/size 300 :file/modified-at 1}
        cljs-file {:entity/type :entity.type/file :file/id "file:src/ui.cljs"
                   :file/path "src/ui.cljs" :file/language :language/clojurescript
                   :file/content-hash (ids/content-hash "ui-cljs")
                   :file/size 200 :file/modified-at 1}
        sym (fn [id file platform qname line]
              {:entity/type :entity.type/symbol :symbol/id id
               :symbol/name (last (.split qname "/"))
               :symbol/qualified-name qname
               :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
               :symbol/platform platform :symbol/analyzer :test
               :symbol/scope :scope/top-level :symbol/role :role/definition
               :symbol/indexable? true
               :source/start-line line :source/start-column 1
               :source/end-line (+ line 2) :source/end-column 1})
        target-clj (sym "symbol:target-clj" cljc-file :clj "shared/query-facts" 1)
        target-cljs (sym "symbol:target-cljs" cljc-file :cljs "shared/query-facts" 1)
        shared-caller-clj (sym "symbol:sc-clj" cljc-file :clj "shared/helper" 5)
        shared-caller-cljs (sym "symbol:sc-cljs" cljc-file :cljs "shared/helper" 5)
        ui-caller (sym "symbol:ui-caller" cljs-file :cljs "ui/render" 1)
        edge1 {:entity/type :entity.type/edge :edge/id "edge:1"
               :edge/kind :edge.kind/calls :edge/from "symbol:sc-clj"
               :edge/to "symbol:target-clj" :edge/target-text "query-facts"
               :edge/resolution :resolution/exact :edge/confidence 1.0
               :edge/evidence :direct-call}
        edge2 {:entity/type :entity.type/edge :edge/id "edge:2"
               :edge/kind :edge.kind/calls :edge/from "symbol:sc-cljs"
               :edge/to "symbol:target-cljs" :edge/target-text "query-facts"
               :edge/resolution :resolution/exact :edge/confidence 1.0
               :edge/evidence :direct-call}
        edge3 {:entity/type :entity.type/edge :edge/id "edge:3"
               :edge/kind :edge.kind/calls :edge/from "symbol:ui-caller"
               :edge/to "symbol:target-cljs" :edge/target-text "query-facts"
               :edge/resolution :resolution/exact :edge/confidence 1.0
               :edge/evidence :direct-call}
        unref-cljs {:entity/type :entity.type/reference :reference/id "reference:u1"
                    :reference/symbol "symbol:target-cljs"
                    :reference/kind :edge.kind/calls
                    :reference/target-text "missing-cljs"
                    :reference/classification :unresolved
                    :reference/evidence :test-reference
                    :source/start-line 2 :source/start-column 3}
        unref-clj {:entity/type :entity.type/reference :reference/id "reference:u2"
                   :reference/symbol "symbol:target-clj"
                   :reference/kind :edge.kind/calls
                   :reference/target-text "missing-clj"
                   :reference/classification :unresolved
                   :reference/evidence :test-reference
                   :source/start-line 3 :source/start-column 3}]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph cljc-file
                           [target-clj target-cljs shared-caller-clj shared-caller-cljs
                            edge1 edge2 unref-cljs unref-clj])
      (store/replace-file! graph cljs-file [ui-caller edge3])
      (let [callers (query/callers graph "symbol:target-clj")]
        (is (= #{"shared/helper" "ui/render"} (set (map :name callers))))
        (is (= 2 (count callers))))
      (is (= ["missing-cljs"]
             (mapv :target (query/unresolved graph {:file "src/shared.cljc"
                                                    :platform :cljs
                                                    :kind :edge.kind/calls}))))
      (is (= [] (query/unresolved graph {:file "nonexistent_file.janet"}))))))

(deftest find-symbol-exact-match-short-circuits-before-fuzzy-fts
  (let [root (Files/createTempDirectory "llm-context-find-exact-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:parsers/command.janet"
              :file/path "parsers/command.janet" :file/language :language/janet
              :file/content-hash (ids/content-hash "cmd")
              :file/size 500 :file/modified-at 1}
        mk-sym (fn [idx name qname doc]
                 {:entity/type :entity.type/symbol
                  :symbol/id (str "symbol:" idx)
                  :symbol/name name
                  :symbol/qualified-name qname
                  :symbol/kind :symbol.kind/function
                  :symbol/file (:file/id file)
                  :symbol/platform :janet
                  :symbol/analyzer :test
                  :symbol/scope :scope/top-level
                  :symbol/role :role/definition
                  :symbol/indexable? true
                  :symbol/doc doc
                  :source/start-line (inc idx) :source/start-column 1
                  :source/end-line (+ idx 2) :source/end-column 1})
        target (mk-sym 0 "parse" "backend/shared/parsers/command/parse" "Parse command text")
        noise (mapv #(mk-sym (inc %)
                             (format "parse-helper-%02d" %)
                             (format "backend/shared/parsers/command/parse-helper-%02d" %)
                             "Parsers command helper.")
                    (range 30))]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file (into [target] noise))
      (let [exact (query/find-symbol graph "backend/shared/parsers/command/parse")
            snake (query/find-symbol graph "parse_helper_01")
            fuzzy (query/find-symbol graph "helper")]
        (is (= ["backend/shared/parsers/command/parse"] (mapv :qualified-name exact)))
        (is (= ["backend/shared/parsers/command/parse-helper-01"] (mapv :qualified-name snake)))
        (is (= 30 (count fuzzy)))))))

(deftest verbatim-literal-tier-and-precomputed-lexical-parity
  (let [root (Files/createTempDirectory "llm-context-lit-precompute-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:src/opts.janet"
              :file/path "src/opts.janet" :file/language :language/janet
              :file/content-hash (ids/content-hash "opts")
              :file/size 300 :file/modified-at 1}
        mk-sym (fn [id name qname doc lits kind]
                 (cond-> {:entity/type :entity.type/symbol
                          :symbol/id id :symbol/name name :symbol/qualified-name qname
                          :symbol/kind kind :symbol/file (:file/id file)
                          :symbol/platform :janet :symbol/analyzer :test
                          :symbol/scope :scope/top-level :symbol/role :role/definition
                          :symbol/indexable? true
                          :symbol/doc doc
                          :source/start-line 1 :source/start-column 1
                          :source/end-line 3 :source/end-column 1}
                   lits (assoc :symbol/literals lits)))
        verbatim-fn (mk-sym "symbol:prep" "prepare-external-input!"
                            "ext/prepare-external-input!"
                            "Prepare command options."
                            ":happy-path-mode" :symbol.kind/function)
        cross-fn (mk-sym "symbol:happy" "happy-path-ui"
                         "ui/happy-path-ui"
                         "Happy path UI button."
                         "HAPPY_PATH_MODE" :symbol.kind/function)
        alias-var (mk-sym "symbol:alias" "ext-entry" "api/ext-entry"
                          "Alias for ext/prepare-external-input!. Prepare command options."
                          nil :symbol.kind/variable)]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file [verbatim-fn cross-fn alias-var])
      (let [lit-results (query/symbols graph ":happy-path-mode" 10)
            precomputed (query/intent-lexical-results graph "Prepare command options" 50 false)
            attempt {:mode :hybrid :status :no-matches :candidates [] :latency-ms 0}
            direct (query/search-explain-with-attempt
                    graph (config/defaults) "Prepare command options" attempt {:mode :hybrid})
            reused (query/search-explain-with-attempt
                    graph (config/defaults) "Prepare command options" attempt
                    {:mode :hybrid :precomputed-lexical-results precomputed})]
        (is (= "symbol:prep" (:id (first lit-results))))
        (is (= (mapv :id (:results direct)) (mapv :id (:results reused))))
        (is (= ["symbol:prep" "symbol:alias"]
               (mapv :id (filter #(#{"symbol:prep" "symbol:alias"} (:id %))
                                 (:results direct)))))))))

(deftest tier1-literal-scoring-preserves-multi-option-handlers
  (let [root (Files/createTempDirectory "llm-context-lit-tier1-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        backend-file {:entity/type :entity.type/file :file/id "file:backend/shared/evaluator/state.janet"
                      :file/path "backend/shared/evaluator/state.janet" :file/language :language/janet
                      :file/content-hash (ids/content-hash "state")
                      :file/size 300 :file/modified-at 1}
        ui-file {:entity/type :entity.type/file :file/id "file:frontend/src/cljs/cl_viz/ui/date_commands.cljs"
                 :file/path "frontend/src/cljs/cl_viz/ui/date_commands.cljs" :file/language :language/clojurescript
                 :file/content-hash (ids/content-hash "date-ui")
                 :file/size 200 :file/modified-at 1}
        many-lits (apply str (interpose " "
                                        ["BYPASSED_LINES" "DATA_AREAS" "DATE_COMMAND_RULES"
                                         "DLYJOB_LOOP_REPEAT" "HAPPY_PATH_MODE" "JOB_SWITCHES"
                                         "LOOP_LIMITS" "MONMSG_CONFIG" ":bypassed-lines"
                                         ":data-areas" ":date-command-rules" ":dlyjob-loop-repeat"
                                         ":happy-path-mode" ":loop-limits" ":monmsg-config"]))
        normalize-fn {:entity/type :entity.type/symbol :symbol/id "symbol:normalize"
                      :symbol/name "normalize-cl-options"
                      :symbol/qualified-name "backend/shared/evaluator/state/normalize-cl-options"
                      :symbol/kind :symbol.kind/function :symbol/file (:file/id backend-file)
                      :symbol/platform :janet :symbol/analyzer :test
                      :symbol/scope :scope/top-level :symbol/role :role/definition
                      :symbol/indexable? true
                      :symbol/doc "Separate evaluator options and user overrides from ordinary CL variables."
                      :symbol/literals many-lits
                      :symbol/body-terms "normalize options initial vars monmsg config happy path mode date command rules limits"
                      :source/start-line 1 :source/start-column 1
                      :source/end-line 10 :source/end-column 1}
        ui-rules-fn {:entity/type :entity.type/symbol :symbol/id "symbol:ui-rules"
                     :symbol/name "rules"
                     :symbol/qualified-name "cl-viz.ui.date-commands/rules"
                     :symbol/kind :symbol.kind/function :symbol/file (:file/id ui-file)
                     :symbol/platform :cljs :symbol/analyzer :test
                     :symbol/scope :scope/top-level :symbol/role :role/definition
                     :symbol/indexable? true
                     :symbol/literals ":date-command-rules"
                     :symbol/body-terms "rules date command rules settings store"
                     :source/start-line 1 :source/start-column 1
                     :source/end-line 5 :source/end-column 1}]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph backend-file [normalize-fn])
      (store/replace-file! graph ui-file [ui-rules-fn])
      (is (= "symbol:normalize"
             (:id (first (query/symbols graph "DATE_COMMAND_RULES" 10)))))
      (is (= "symbol:normalize"
             (:id (first (query/symbols graph ":date-command-rules" 10))))))))

(deftest native-symbol-names-prefix-and-fuzzy-search
  (let [root (Files/createTempDirectory "llm-context-symnames-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:src/names.clj"
              :file/path "src/names.clj" :file/language :language/clojure
              :file/content-hash (ids/content-hash "symnames")
              :file/size 12 :file/modified-at 1}
        mk-sym (fn [id name line]
                 {:entity/type :entity.type/symbol :symbol/id id :symbol/name name
                  :symbol/qualified-name (str "sample/" name)
                  :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
                  :symbol/platform :clj :symbol/analyzer :test
                  :symbol/scope :scope/top-level :symbol/role :role/definition
                  :symbol/indexable? true
                  :source/start-line line :source/start-column 1
                  :source/end-line line :source/end-column 10})
        entities [(mk-sym "symbol:run" "run" 1)
                  (mk-sym "symbol:source" "source" 3)
                  (mk-sym "symbol:config-loader" "config-loader" 5)]]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file entities)
      (is (some #{"sample/run"}
                (map :qualified-name (query/symbol-suggestions graph "rnu"))))
      (is (some #{"sample/run"}
                (map :qualified-name
                     (:suggestions (query/find-symbol graph "rnu")))))
      (is (some #{"sample/source"}
                (map :qualified-name (query/symbol-suggestions graph "sourve"))))
      (is (some #{"sample/config-loader"}
                (map :qualified-name (query/lexical-candidates graph "conf" 10)))))))

(deftest single-token-mid-word-fallback-matches-when-fts-misses
  (let [root (Files/createTempDirectory "llm-context-midword-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:src/mid.clj"
              :file/path "src/mid.clj" :file/language :language/clojure
              :file/content-hash (ids/content-hash "midword")
              :file/size 10 :file/modified-at 1}
        sym {:entity/type :entity.type/symbol :symbol/id "symbol:ovr"
             :symbol/name "ovrfileref" :symbol/qualified-name "sample/ovrfileref"
             :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
             :symbol/platform :clj :symbol/analyzer :test
             :symbol/scope :scope/top-level :symbol/role :role/definition
             :symbol/indexable? true
             :source/start-line 1 :source/start-column 1
             :source/end-line 2 :source/end-column 1}]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file [sym])
      (let [measured (db-support/with-operation-counts
                       (query/lexical-candidates graph "filere" 10))]
        (is (= ["symbol:ovr"] (mapv :id (:value measured))))
        (is (= 2 (get-in measured [:counts :query])))))))

(deftest prepared-and-snapshot-cache-parity-across-transactions
  (let [{:keys [project file entities]} (fixture)
        [caller callee edge effect external unresolved topic topic-edge] entities
        agg1 {:entity/type :entity.type/aggregate
              :aggregate/id "aggregate:keys"
              :aggregate/name "stub-keys"
              :aggregate/kind :aggregate.kind/literal-set
              :aggregate/owner (:symbol/id caller)
              :aggregate/file (:file/id file)
              :aggregate/completeness :complete-static
              :aggregate/member-count 1
              :aggregate/member-kind :keyword
              :aggregate/analyzer :neutral-fixture
              :aggregate/search-text "stub keys alpha"
              :source/start-line 1 :source/start-column 1
              :source/end-line 2 :source/end-column 1}
        mem1 {:entity/type :entity.type/membership
              :membership/id "membership:alpha"
              :membership/aggregate (:aggregate/id agg1)
              :membership/value ":alpha"
              :membership/value-kind :keyword
              :membership/ordinal 1
              :membership/evidence :literal
              :source/start-line 1 :source/start-column 2}]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file
                           [caller callee edge effect external unresolved
                            topic topic-edge agg1 mem1])
      (let [db1 (store/database graph)]
        (is (= "Initialize the persistent database connection"
               (:doc (graph-read/symbol-by-id db1 "symbol:caller"))))
        (is (= "Initialize the persistent database connection"
               (:doc (graph-read/symbol-by-id db1 "symbol:caller"))))
        (is (nil? (graph-read/symbol-by-id db1 "symbol:missing")))
        (is (= #{"symbol:caller" "symbol:callee"}
               (set (keys (graph-read/symbols-by-ids
                           db1 ["symbol:caller" "symbol:callee" "symbol:added"])))))
        (is (= "sample/caller"
               (get-in (graph-read/symbol-summaries-by-ids db1 ["symbol:caller"])
                       ["symbol:caller" :qualified-name])))
        (is (= 1
               (-> (graph-read/aggregates-for-symbols db1 ["symbol:caller"])
                   (get "symbol:caller") first :member-count)))
        (is (= #{{:to "symbol:callee" :to-type :symbol :direction :outgoing}
                 {:to "topic:save" :to-type :topic :direction :outgoing}}
               (set (map #(select-keys % [:to :to-type :direction])
                         (graph-read/adjacent-exact
                          db1 ["symbol:caller"]
                          {:directions #{:outgoing}
                           :edge-kinds #{:edge.kind/calls :edge.kind/event-dispatches}
                           :limit 10})))))
        (is (= [{:from "symbol:caller" :to "topic:save"
                 :to-type :topic :direction :incoming}]
               (mapv #(select-keys % [:from :to :to-type :direction])
                     (graph-read/adjacent-exact
                      db1 ["topic:save"]
                      {:directions #{:incoming}
                       :edge-kinds #{:edge.kind/event-dispatches}
                       :limit 10})))))
      (let [file-v2 (assoc file :file/content-hash (ids/content-hash "fixture-v2"))
            caller-v2 (assoc caller :symbol/doc "Updated doc v2")
            added {:entity/type :entity.type/symbol :symbol/id "symbol:added"
                   :symbol/name "added" :symbol/qualified-name "sample/added"
                   :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
                   :symbol/platform :clj :symbol/analyzer :test
                   :symbol/scope :scope/top-level :symbol/role :role/definition
                   :symbol/indexable? true
                   :source/start-line 10 :source/start-column 1
                   :source/end-line 12 :source/end-column 1}
            edge2 {:entity/type :entity.type/edge :edge/id "edge:added"
                   :edge/kind :edge.kind/calls :edge/from (:symbol/id caller)
                   :edge/to (:symbol/id added) :edge/target-text "added"
                   :edge/resolution :resolution/exact :edge/confidence 1.0
                   :edge/evidence :test-exact
                   :source/start-line 2 :source/start-column 3
                   :source/end-line 2 :source/end-column 12}
            agg2 (assoc agg1 :aggregate/member-count 2)
            mem2 {:entity/type :entity.type/membership
                  :membership/id "membership:beta"
                  :membership/aggregate (:aggregate/id agg1)
                  :membership/value ":beta"
                  :membership/value-kind :keyword
                  :membership/ordinal 2
                  :membership/evidence :literal
                  :source/start-line 1 :source/start-column 10}]
        (store/replace-file! graph file-v2
                             [caller-v2 callee added edge edge2 effect external
                              unresolved topic topic-edge agg2 mem1 mem2])
        (let [db2 (store/database graph)]
          (is (= "Updated doc v2"
                 (:doc (graph-read/symbol-by-id db2 "symbol:caller"))))
          (is (= "sample/added"
                 (:qualified-name (graph-read/symbol-by-id db2 "symbol:added"))))
          (is (= #{"symbol:caller" "symbol:added"}
                 (set (keys (graph-read/symbols-by-ids
                             db2 ["symbol:caller" "symbol:added"])))))
          (is (= 2
                 (-> (graph-read/aggregates-for-symbols db2 ["symbol:caller"])
                     (get "symbol:caller") first :member-count)))
          (is (= #{"symbol:callee" "symbol:added" "topic:save"}
                 (set (map :to
                           (graph-read/adjacent-exact
                            db2 ["symbol:caller"]
                            {:directions #{:outgoing}
                             :edge-kinds #{:edge.kind/calls :edge.kind/event-dispatches}
                             :limit 10}))))))))))
