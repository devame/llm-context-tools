(ns llm-context.store-test
  (:require [clojure.test :refer [deftest is]]
            [datalevin.core :as d]
            [llm-context.config :as config]
            [llm-context.model.ids :as ids]
            [llm-context.model.schema :as schema]
            [llm-context.project :as project]
            [llm-context.semantic.reconcile :as semantic-reconcile]
            [llm-context.semantic.state :as semantic-state]
            [llm-context.store :as store]
            [llm-context.test-support.db :as db-support])
  (:import [java.nio.file Files]))

(defn temp-project []
  (project/context (str (Files/createTempDirectory "llm-context-store-"
                                                   (make-array java.nio.file.attribute.FileAttribute 0)))))

(defn file-entity [path content]
  {:entity/type :entity.type/file
   :file/id (ids/file-id path)
   :file/path path
   :file/language :language/clojure
   :file/content-hash (ids/content-hash content)
   :file/size (count (.getBytes content java.nio.charset.StandardCharsets/UTF_8))
   :file/modified-at 100})

(defn symbol-entity [file name line]
  (let [parts {:file-id (:file/id file) :kind :symbol.kind/function
               :qualified-name name :signature "[]"
               :start-line line :start-column 1}]
    {:entity/type :entity.type/symbol
     :symbol/id (ids/symbol-id parts)
     :symbol/name name
     :symbol/qualified-name name
     :symbol/kind :symbol.kind/function
     :symbol/file (:file/id file)
     :symbol/platform :clj
     :symbol/analyzer :test
     :symbol/scope :scope/top-level
     :symbol/role :role/definition
     :symbol/indexable? true
     :symbol/signature "[]"
     :source/start-line line :source/start-column 1
     :source/end-line line :source/end-column 10}))

(defn fulltext-symbol-names [graph query]
  (set
   (store/query
    graph
    '[:find [?name ...]
      :in $ ?query
      :where
      [(fulltext $ ?query {:domains ["symbols"]})
       [[?symbol ?attribute ?value]]]
      [?symbol :symbol/qualified-name ?name]]
    [query])))

(deftest native-datalevin-round-trip
  (let [project (temp-project)
        file (file-entity "src/a.clj" "(defn a [])")
        symbol (symbol-entity file "sample/a" 1)]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file [symbol])
      (is (= #{["sample/a"]}
             (store/query graph
                          '[:find ?name :where [_ :symbol/qualified-name ?name]]
                          [])))
      (is (= 2 (count (store/query graph
                                  '[:find [?entity ...]
                                    :where [?entity :entity/type _]] [])))))))

(deftest graph-format-metadata-gates-legacy-derived-state
  (let [project (temp-project)
        settings (config/defaults)
        file (file-entity "src/legacy.clj" "(defn legacy [])")]
    (store/with-store [graph project settings]
      (is (= :empty (store/graph-state graph)))
      (store/replace-file! graph file [])
      (is (= :incompatible (store/graph-state graph)))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"analyze --full"
           (store/assert-query-compatible! graph)))
      (store/write-graph-metadata!
       graph {:analyzer-name "fixture"
              :analyzer-version "1"
              :janet-catalog-version "1.41.2"
              :semantic-document-version 2
              :semantic-index-name "llm-context-v2"})
      (is (= :ready (store/graph-state graph)))
      (is (= schema/graph-format-version
             (:llm-context/graph-format (store/graph-metadata graph)))))))

(deftest version-one-search-index-is-resumably-backfilled-with-grams
  (let [project (temp-project)
        file (file-entity "src/legacy.clj" "legacy")
        symbol (assoc (symbol-entity file "sample/legacy-loader" 1)
                      :symbol/doc "Evaluate historical project state")
        legacy-schema (reduce-kv (fn [m k v]
                                   (assoc m k (dissoc v :db/noindex)))
                                 {}
                                 (dissoc schema/datalevin-schema
                                         :symbol/name-search-text))
        path (.normalize (.resolve (:root project) ".llm-context/db"))]
    (Files/createDirectories path
                             (make-array java.nio.file.attribute.FileAttribute 0))
    (with-open [connection (d/get-conn (str path) legacy-schema)]
      (d/transact! connection
                   [(assoc file :db/id -1)
                    (assoc symbol :db/id -2 :symbol/file -1
                           :symbol/search-text
                           (schema/symbol-search-text symbol))
                    {:llm-context/meta-key "search-index"
                     :llm-context/search-schema-version 1}]))
    (store/with-store [graph project (config/defaults)]
      (is (= #{["sample/legacy-loader"]}
             (store/query
              graph
              '[:find ?qualified
                :where
                [(fulltext $ "historical project"
                           {:domains ["symbols"]})
                 [[?symbol ?attribute ?value]]]
                [?symbol :symbol/qualified-name ?qualified]]
              [])))
      (is (= #{["sample/legacy-loader"]}
             (store/query
              graph
              '[:find ?qualified
                :where
                [(fulltext $ "evaluat"
                           {:domains ["symbols"]})
                 [[?symbol ?attribute ?value]]]
                [?symbol :symbol/qualified-name ?qualified]]
              [])))
      (is (= schema/search-schema-version
             (store/query
              graph
              '[:find ?version .
                :where [?meta :llm-context/meta-key "search-index"]
                       [?meta :llm-context/search-schema-version ?version]]
              [])))
      (is (= #{["sample/legacy-loader"]}
             (store/query
              graph
              '[:find ?qualified
                :where
                [(fulltext $ {:prefix "legac"}
                           {:domains ["symbol-names"]})
                 [[?symbol _ _]]]
                [?symbol :symbol/qualified-name ?qualified]]
              [])))
      (is (= #{["sample/legacy-loader"]}
             (store/query
              graph
              '[:find ?qualified
                :where
                [(fulltext $ {:fuzzy "loger" :max-edits 2 :transpositions? true}
                           {:domains ["symbol-names"]})
                 [[?symbol _ _]]]
                [?symbol :symbol/qualified-name ?qualified]]
              []))))))

(deftest replacement-and-deletion-are-cascading
  (let [project (temp-project)
        file (file-entity "src/a.clj" "old")
        old-symbol (symbol-entity file "sample/old" 1)
        new-file (file-entity "src/a.clj" "new")
        new-symbol (symbol-entity new-file "sample/new" 2)]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file [old-symbol])
      (is (= #{"sample/old"} (fulltext-symbol-names graph "old")))
      (store/replace-file! graph new-file [new-symbol])
      (is (empty? (fulltext-symbol-names graph "old")))
      (is (= #{"sample/new"} (fulltext-symbol-names graph "new")))
      (is (= #{"sample/new"}
             (set (store/query graph
                               '[:find [?name ...]
                                 :where [_ :symbol/qualified-name ?name]]
                               []))))
      (store/delete-file! graph (:file/id new-file))
      (is (empty? (fulltext-symbol-names graph "new")))
      (is (empty? (store/query graph
                               '[:find [?entity ...]
                                 :where [?entity :entity/type _]]
                               []))))))

(deftest retained-file-facts-update-in-place-and-remove-stale-attributes
  (let [project (temp-project)
        file (file-entity "src/a.clj" "old")
        target-file (file-entity "src/target.clj" "target")
        symbol (assoc (symbol-entity file "sample/a" 1)
                      :symbol/doc "old documentation")
        target (symbol-entity target-file "sample/target" 1)
        edge {:entity/type :entity.type/edge
              :edge/id "edge:retained"
              :edge/kind :edge.kind/calls
              :edge/from (:symbol/id symbol)
              :edge/to (:symbol/id target)
              :edge/target-text "sample/target"
              :edge/resolution :resolution/exact
              :edge/confidence 1.0
              :edge/evidence :test-exact
              :source/snippet "(target)"}
        reference {:entity/type :entity.type/reference
                   :reference/id "reference:retained"
                   :reference/symbol (:symbol/id symbol)
                   :reference/kind :edge.kind/calls
                   :reference/target-text "dynamic-target"
                   :reference/classification :dynamic
                   :reference/evidence :test-dynamic
                   :source/snippet "(dynamic-target)"}
        effect {:entity/type :entity.type/effect
                :effect/id "effect:retained"
                :effect/kind :effect.kind/logging
                :effect/symbol (:symbol/id symbol)
                :effect/detail "old detail"
                :effect/confidence 1.0
                :source/snippet "(println value)"}
        new-file (file-entity "src/a.clj" "new")
        new-symbol (dissoc symbol :symbol/doc)
        new-edge (dissoc edge :source/snippet)
        new-reference (dissoc reference :source/snippet)
        new-effect (-> effect
                       (assoc :effect/detail "new detail")
                       (dissoc :source/snippet))]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph target-file [target])
      (store/replace-file! graph file [symbol edge reference effect])
      (store/replace-file! graph new-file
                           [new-symbol new-edge new-reference new-effect])
      (is (= #{["edge:retained"]
               ["reference:retained"]
               ["effect:retained"]}
             (set
              (store/query
               graph
               '[:find ?identity
                 :where
                 (or [_ :edge/id ?identity]
                     [_ :reference/id ?identity]
                     [_ :effect/id ?identity])]
               []))))
      (is (every? (fn [m]
                    (and (nil? (:symbol/doc m))
                         (nil? (:source/snippet m))))
                  (let [db (store/database graph)]
                    (d/pull-many db [:symbol/doc :source/snippet]
                                 (d/q '[:find [?e ...]
                                        :where [?e :entity/type _]]
                                      db)))))
      (doseq [attr [:symbol/doc :symbol/body-terms :symbol/search-text
                    :symbol/name-search-text :source/snippet]]
        (is (true? (get-in (d/schema (:connection graph)) [attr :db/noindex]))))
      (is (= #{["new detail"]}
             (store/query
              graph
              '[:find ?detail :where [_ :effect/detail ?detail]]
              []))))))

(deftest retained-symbols-retract-obsolete-name-search-tokens
  (let [project (temp-project)
        file (file-entity "src/grams.clj" "old")
        symbol (assoc (symbol-entity file "sample/stable" 1)
                      :symbol/name "obsolete")
        changed (file-entity "src/grams.clj" "new")
        updated (assoc symbol :symbol/name "fresh")]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file [symbol])
      (store/replace-file! graph changed [updated])
      (is (empty? (store/query
                   graph
                   '[:find ?id
                     :where
                     [(fulltext $ {:prefix "obs"}
                                {:domains ["symbol-names"]})
                      [[?symbol _ _]]]
                     [?symbol :symbol/id ?id]] [])))
      (is (= #{[(:symbol/id symbol)]}
             (store/query
              graph
              '[:find ?id
                :where
                [(fulltext $ {:prefix "fre"}
                           {:domains ["symbol-names"]})
                 [[?symbol _ _]]]
                [?symbol :symbol/id ?id]] []))))))

(defn replacement-operation-counts [symbol-count]
  (let [project (temp-project)
        file (file-entity "src/cardinality.clj" "old")
        symbols (mapv #(symbol-entity file (str "sample/item-" %) (inc %))
                      (range symbol-count))
        changed (file-entity "src/cardinality.clj" "new")]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file symbols)
      (:counts
       (db-support/with-operation-counts
         (store/replace-file! graph changed symbols))))))

(deftest file-replacement-planning-has-constant-database-cardinality
  (let [small (replacement-operation-counts 50)
        large (replacement-operation-counts 500)]
    (is (= small large))
    (is (<= (:query large) 12))
    (is (zero? (:entity large)))
    (is (zero? (:pull large)))
    ;; One pull resolves owned identities and one reads their full attributes.
    ;; Both operations are provider-native and remain constant as the file grows.
    (is (= 2 (:pull-many large)))
    (is (= 1 (:transact large)))))

(deftest file-mutations-can-atomically-assert-semantic-dirty-markers
  (let [project (temp-project)
        file (file-entity "src/a.clj" "old")
        symbol (symbol-entity file "sample/a" 1)]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file-and-mark!
       graph file [symbol]
       [(semantic-reconcile/dirty-entity
         (:file/id file) (:file/content-hash file) :upsert 10)])
      (is (= #{["sample/a"]}
             (store/query graph
                          '[:find ?name
                            :where [_ :symbol/qualified-name ?name]]
                          [])))
      (is (= :upsert
             (:semantic.dirty/operation
              (first (semantic-state/dirty-records
                      graph :lateon-code)))))
      (store/delete-file-and-mark!
       graph (:file/id file)
       [(semantic-reconcile/dirty-entity
         (:file/id file) nil :delete 20)])
      (is (empty? (store/query graph
                               '[:find [?entity ...]
                                 :where [?entity :entity/type _]]
                               [])))
      (let [marker (first (semantic-state/dirty-records
                           graph :lateon-code))]
        (is (= :delete (:semantic.dirty/operation marker)))
        (is (nil? (:semantic.dirty/file-hash marker)))))))

(deftest whole-graph-replacement-resolves-forward-cross-file-references
  (let [project (temp-project)
        source-file (file-entity "src/source.clj" "source")
        target-file (file-entity "src/target.clj" "target")
        source (symbol-entity source-file "sample/source" 1)
        target (symbol-entity target-file "sample/target" 1)
        edge {:entity/type :entity.type/edge
              :edge/id "edge:forward"
              :edge/kind :edge.kind/calls
              :edge/from (:symbol/id source)
              :edge/to (:symbol/id target)
              :edge/target-text "sample/target"
              :edge/resolution :resolution/exact
              :edge/confidence 1.0
              :edge/evidence :test-exact}]
    (store/with-store [graph project (config/defaults)]
      ;; The edge intentionally precedes its target in input order.
      (store/replace-all! graph [source-file source edge target-file target])
      (is (= #{["edge:forward" "sample/target"]}
             (store/query graph
                          '[:find ?edge-id ?target-name
                            :where [?edge :edge/id ?edge-id]
                                   [?edge :edge/to ?target]
                                   [?target :symbol/qualified-name ?target-name]]
                          [])))
      (store/replace-all! graph [])
      (is (empty? (store/query graph
                               '[:find [?entity ...]
                                 :where [?entity :entity/type _]]
                               []))))))

(deftest transaction-order-puts-reference-targets-first
  (let [file (file-entity "src/a.clj" "source")
        symbol (symbol-entity file "sample/a" 1)
        edge {:entity/type :entity.type/edge :edge/id "edge:a"
              :edge/from (:symbol/id symbol) :edge/to (:symbol/id symbol)}
        effect {:entity/type :entity.type/effect :effect/id "effect:a"
                :effect/symbol (:symbol/id symbol)}]
    (is (= [:entity.type/file :entity.type/symbol
            :entity.type/edge :entity.type/effect]
           (mapv :entity/type
                 (#'store/dependency-order [effect edge symbol file]))))))

(deftest duplicate-canonical-identities-are-rejected
  (let [project (temp-project)
        file (file-entity "src/a.clj" "source")]
    (store/with-store [graph project (config/defaults)]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Duplicate canonical entity identities"
           (store/replace-all! graph [file file]))))))

(deftest exact-edges-cannot-target-missing-graph-identities
  (let [project (temp-project)
        file (file-entity "src/a.clj" "source")
        source (symbol-entity file "sample/source" 1)
        edge {:entity/type :entity.type/edge
              :edge/id "edge:missing"
              :edge/kind :edge.kind/calls
              :edge/from (:symbol/id source)
              :edge/to "symbol:missing"
              :edge/target-text "sample/missing"
              :edge/resolution :resolution/exact
              :edge/confidence 1.0
              :edge/evidence :test-exact}]
    (store/with-store [graph project (config/defaults)]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"relationships refer to missing owners or targets"
           (store/replace-all! graph [file source edge]))))))

(deftest every-canonical-relationship-requires-an-asserted-owner
  (let [project (temp-project)
        file (file-entity "src/a.clj" "source")
        symbol (symbol-entity file "sample/source" 1)
        missing-file-symbol
        (assoc symbol :symbol/id "symbol:missing-file-owner"
               :symbol/file "file:missing")
        missing-from
        {:entity/type :entity.type/edge
         :edge/id "edge:missing-from"
         :edge/kind :edge.kind/calls
         :edge/from "symbol:missing"
         :edge/to (:symbol/id symbol)
         :edge/target-text "sample/source"
         :edge/resolution :resolution/exact
         :edge/confidence 1.0
         :edge/evidence :test-exact}
        missing-reference
        {:entity/type :entity.type/reference
         :reference/id "reference:missing-owner"
         :reference/symbol "symbol:missing"
         :reference/kind :edge.kind/calls
         :reference/target-text "dynamic"
         :reference/classification :dynamic
         :reference/evidence :test-dynamic}
        missing-effect
        {:entity/type :entity.type/effect
         :effect/id "effect:missing-owner"
         :effect/kind :effect.kind/logging
         :effect/symbol "symbol:missing"
         :effect/detail "fixture"
         :effect/confidence 1.0}]
    (store/with-store [graph project (config/defaults)]
      (doseq [snapshot [[file missing-file-symbol]
                        [file symbol missing-from]
                        [file missing-reference]
                        [file missing-effect]]]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"relationships refer to missing owners or targets"
             (store/validate-replacement! graph snapshot)))))))

(deftest file-replacement-rejects-facts-owned-by-another-file
  (let [project (temp-project)
        file-a (file-entity "src/a.clj" "a")
        file-b (file-entity "src/b.clj" "b")
        symbol-a (symbol-entity file-a "sample/a" 1)
        symbol-b (symbol-entity file-b "sample/b" 1)
        edge {:entity/type :entity.type/edge
              :edge/id "edge:foreign-owner"
              :edge/kind :edge.kind/calls
              :edge/from (:symbol/id symbol-b)
              :edge/to (:symbol/id symbol-a)
              :edge/target-text "sample/a"
              :edge/resolution :resolution/exact
              :edge/confidence 1.0
              :edge/evidence :test-exact}]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file-a [symbol-a])
      (store/replace-file! graph file-b [symbol-b])
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"facts owned by another file"
           (store/replace-file! graph file-a [symbol-a edge]))))))

(deftest interrupted-full-replacement-is-explicitly-unavailable-until-activation
  (let [project (temp-project)
        settings (config/defaults)
        file (file-entity "src/a.clj" "source")
        symbol (symbol-entity file "sample/source" 1)]
    (store/with-store [graph project settings]
      (store/replace-all! graph [file symbol])
      (store/begin-full-replacement! graph)
      (is (= :unavailable (store/graph-state graph)))
      (is (= :graph/update-incomplete
             (try
               (store/assert-query-compatible! graph)
               nil
               (catch clojure.lang.ExceptionInfo error
                 (:type (ex-data error))))))
      (store/write-graph-metadata!
       graph {:analyzer-name "fixture"
              :analyzer-version "1"
              :janet-catalog-version "1.41.2"
              :semantic-document-version 2
              :semantic-index-name "llm-context-v2"})
      (is (= :ready (store/graph-state graph))))))

(deftest semantic-reset-uses-operational-identities-and-preserves-graph
  (let [project (temp-project)
        file (file-entity "src/a.clj" "source")
        symbol (symbol-entity file "sample/a" 1)]
    (store/with-store [graph project (config/defaults)]
      (store/replace-all! graph [file symbol])
      (d/transact!
       (store/semantic-connection graph)
       [{:semantic.dirty/id "dirty:a" :semantic.dirty/provider :lateon-code
         :semantic.dirty/file-id (:file/id file)
         :semantic.dirty/operation :upsert :semantic.dirty/created-at 1}
        {:semantic.job/id "job:a" :semantic.job/provider :lateon-code
         :semantic.job/symbol-id (:symbol/id symbol)
         :semantic.job/file-id (:file/id file) :semantic.job/operation :upsert
         :semantic.job/status :pending :semantic.job/attempts 0
         :semantic.job/available-at 1 :semantic.job/updated-at 1}
        {:semantic.indexed/id "indexed:a"
         :semantic.indexed/provider :lateon-code
         :semantic.indexed/symbol-id (:symbol/id symbol)
         :semantic.indexed/file-id (:file/id file)
         :semantic.indexed/document-hash "sha256:a"
         :semantic.indexed/model-revision "revision"
         :semantic.indexed/document-version 3
         :semantic.indexed/chunk-count 1 :semantic.indexed/updated-at 1}
        {:semantic.watermark/id "watermark:a"
         :semantic.watermark/provider :lateon-code
         :semantic.watermark/state :complete}])
      (is (= 4 (store/reset-semantic-state! graph)))
      (is (= #{(:file/id file)}
             (set (store/query graph
                               '[:find [?id ...] :where [_ :file/id ?id]] []))))
      (is (= #{(:symbol/id symbol)}
             (set (store/query graph
                               '[:find [?id ...] :where [_ :symbol/id ?id]] []))))
      (is (empty? (d/q '[:find [?entity ...]
                         :where [?entity :semantic.job/id _]]
                       (store/semantic-database graph)))))))

(deftest incremental-topic-cleanup-retracts-only-unreferenced-topics
  (let [project (temp-project)
        file (file-entity "src/a.cljs" "source")
        symbol (assoc (symbol-entity file "sample/a" 1)
                      :symbol/platform :cljs)
        topic {:entity/type :entity.type/topic :topic/id "topic:cleanup"
               :topic/kind :state-key :topic/key "[:saved]"
               :topic/platform :cljs}
        edge {:entity/type :entity.type/edge :edge/id "edge:topic-cleanup"
              :edge/kind :edge.kind/state-reads
              :edge/from (:symbol/id symbol) :edge/to (:topic/id topic)
              :edge/target-text "[:saved]"
              :edge/resolution :resolution/exact :edge/confidence 1.0
              :edge/evidence :test-topic}]
    (store/with-store [graph project (config/defaults)]
      (store/replace-all! graph [file symbol topic edge])
      (is (zero? (store/prune-orphan-topics! graph)))
      (store/replace-file! graph file [symbol])
      (is (empty? (store/query graph
                               '[:find [?id ...] :where [?edge :edge/id ?id]]
                               [])))
      (is (= 1 (store/prune-orphan-topics! graph)))
      (is (empty? (store/query graph
                               '[:find [?id ...] :where [?topic :topic/id ?id]]
                               []))))))

(deftest whole-graph-replacement-commits-bounded-batches
  (let [project (temp-project)
        file-a (file-entity "src/a.clj" "source-a")
        file-b (file-entity "src/b.clj" "source-b")
        symbols (mapv (fn [index]
                        (symbol-entity (if (even? index) file-a file-b)
                                       (str "sample/function-" index)
                                       (inc index)))
                      (range 205))
        events (atom [])
        guarded (atom [])]
    (store/with-store [graph project (config/defaults)]
      (store/replace-all! graph
                          (concat symbols [file-b file-a])
                          {:batch-size 100
                           :max-transaction-weight 400
                           :before-transaction #(swap! guarded conj %)
                           :on-progress #(swap! events conj %)})
      (is (seq @events))
      (is (= (count @events) (count @guarded)))
      (is (every? #(= :upsert (:phase %)) @guarded))
      (is (every? #(= :upsert (:phase %)) @events))
      (is (= 207 (:completed (last @events))))
      (is (every? #(<= (:transaction-weight %) 400) @events))
      (is (= 207
             (count (store/query graph
                                 '[:find [?entity ...]
                                   :where [?entity :entity/type _]]
                                 [])))))))

(deftest identical-whole-graph-replay-skips-provider-writes
  (let [project (temp-project)
        file (file-entity "src/replay.clj" "source")
        source (symbol-entity file "sample/source" 1)
        target (symbol-entity file "sample/target" 2)
        edge {:entity/type :entity.type/edge
              :edge/id "edge:replay"
              :edge/kind :edge.kind/calls
              :edge/from (:symbol/id source)
              :edge/to (:symbol/id target)
              :edge/target-text "target"
              :edge/resolution :resolution/exact
              :edge/confidence 1.0
              :edge/evidence :test-exact}
        desired [file source target edge]
        events (atom [])
        guarded (atom [])]
    (store/with-store [graph project (config/defaults)]
      (store/replace-all! graph desired)
      (with-redefs [d/transact!
                    (fn [& _]
                      (throw (ex-info "unchanged replay wrote to Datalevin" {})))]
        (store/replace-all! graph desired
                            {:batch-size 2
                             :before-transaction #(swap! guarded conj %)
                             :on-progress #(swap! events conj %)}))
      (is (empty? @guarded))
      (is (= 4 (:completed (last @events))))
      (is (= 0 (:written (last @events))))
      (is (= 4 (:skipped (last @events))))
      (is (false? (:transaction-submitted? (last @events)))))))

(deftest changed-reference-is-not-skipped-during-whole-graph-replay
  (let [project (temp-project)
        file (file-entity "src/reference.clj" "source")
        source (symbol-entity file "sample/source" 1)
        target-a (symbol-entity file "sample/target-a" 2)
        target-b (symbol-entity file "sample/target-b" 3)
        edge {:entity/type :entity.type/edge
              :edge/id "edge:reference-change"
              :edge/kind :edge.kind/calls
              :edge/from (:symbol/id source)
              :edge/to (:symbol/id target-a)
              :edge/target-text "target"
              :edge/resolution :resolution/exact
              :edge/confidence 1.0
              :edge/evidence :test-exact}
        initial [file source target-a target-b edge]
        desired (conj (vec (butlast initial))
                      (assoc edge :edge/to (:symbol/id target-b)))
        events (atom [])]
    (store/with-store [graph project (config/defaults)]
      (store/replace-all! graph initial)
      (store/replace-all! graph desired
                          {:on-progress #(swap! events conj %)})
      (is (= 1 (:written (last @events))))
      (is (= 4 (:skipped (last @events))))
      (is (= (:symbol/id target-b)
             (d/q '[:find ?target-id .
                    :in $ ?edge-id
                    :where
                    [?edge :edge/id ?edge-id]
                    [?edge :edge/to ?target]
                    [?target :symbol/id ?target-id]]
                  (store/database graph) (:edge/id edge)))))))

(deftest interrupted-whole-graph-replacement-converges-on-retry
  (let [project (temp-project)
        old-file (file-entity "src/a.clj" "old")
        desired-file (file-entity "src/a.clj" "new")
        retained (assoc (symbol-entity old-file "sample/retained" 1)
                        :symbol/doc "obsolete documentation")
        desired-retained (dissoc retained :symbol/doc)
        added (symbol-entity desired-file "sample/added" 2)
        stale-file (file-entity "src/stale.clj" "stale")
        stale-symbol (symbol-entity stale-file "sample/stale" 1)
        desired [desired-file desired-retained added]
        desired-identities
        #{(:file/id desired-file)
          (:symbol/id desired-retained)
          (:symbol/id added)}]
    (store/with-store [graph project (config/defaults)]
      (store/replace-all! graph
                          [old-file retained stale-file stale-symbol])
      (let [retained-eid
            (d/q '[:find ?entity .
                   :in $ ?id
                   :where [?entity :symbol/id ?id]]
                 (store/database graph) (:symbol/id retained))]
        (d/transact!
         (store/semantic-connection graph)
         [{:semantic.dirty/id "dirty:resume"
           :semantic.dirty/provider :lateon-code
           :semantic.dirty/file-id (:file/id old-file)
           :semantic.dirty/operation :upsert
           :semantic.dirty/created-at 1}])
        ;; The progress callback runs after a durable batch. Model an abrupt
        ;; stop there, then repeat the exact complete snapshot.
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"simulated interruption"
             (store/replace-all!
              graph desired
              {:batch-size 1
               :on-progress
               (fn [{:keys [phase completed]}]
                 (when (and (= :upsert phase) (= 1 completed))
                   (throw (ex-info "simulated interruption" {}))))})))
        (store/replace-all! graph desired {:batch-size 1})
        (is (= desired-identities
               (set
                (concat
                 (store/query graph
                              '[:find [?id ...] :where [_ :file/id ?id]] [])
                 (store/query graph
                              '[:find [?id ...] :where [_ :symbol/id ?id]]
                              [])))))
        (is (= retained-eid
               (d/q '[:find ?entity .
                      :in $ ?id
                      :where [?entity :symbol/id ?id]]
                    (store/database graph) (:symbol/id retained))))
        (is (nil? (:symbol/doc
                   (d/pull (store/database graph) '[*] retained-eid))))
        (is (= "dirty:resume"
               (d/q '[:find ?id .
                      :where [_ :semantic.dirty/id ?id]]
                    (store/semantic-database graph))))))))

(deftest whole-graph-stale-cleanup-avoids-native-retract-entity-expansion
  (let [project (temp-project)
        file (file-entity "src/cleanup.clj" "source")
        symbols (mapv #(symbol-entity file (str "sample/stale-" %) (inc %))
                      (range 205))]
    (store/with-store [graph project (config/defaults)]
      (store/replace-all! graph (cons file symbols))
      (let [eids (vec
                  (store/query
                   graph
                   '[:find [?entity ...]
                     :where [?entity :symbol/id _]] []))
            transactions (atom [])]
        (with-redefs [d/transact!
                      (fn [_ tx]
                        (swap! transactions conj tx)
                        nil)]
          (#'store/transact-stale-cleanup-batches!
           (:connection graph) eids 1000 nil nil))
        (is (= 3 (count @transactions)))
        (is (every? #(<= (count %) 10000) @transactions))
        (is (every?
             (fn [tx]
               (every? #(= :db/retract (first %)) tx))
             @transactions))))))

(deftest legacy-interrupted-full-replacement-is-archived-before-rebuild
  (let [project (temp-project)
        settings (config/defaults)
        file (file-entity "src/legacy.clj" "legacy")
        db-path (store/database-path project settings)]
    (store/with-store [graph project settings]
      (store/replace-all! graph [file])
      ;; Reproduce the marker written by the former erase-first implementation,
      ;; which predates the durable replacement-strategy attribute.
      (d/transact! (:connection graph)
                   [{:llm-context/meta-key store/graph-metadata-key
                     :llm-context/graph-format schema/graph-format-version
                     :llm-context/analyzer-name "update-in-progress"}]))
    (let [{:keys [status path]}
          (store/recover-legacy-full-replacement! project settings)]
      (is (= :archived status))
      (is (Files/exists path (make-array java.nio.file.LinkOption 0)))
      (is (not (Files/exists db-path
                             (make-array java.nio.file.LinkOption 0))))
      ;; Recovery is a move, not a deletion: the interrupted graph remains
      ;; inspectable while the configured path starts cleanly.
      (let [connection (d/get-conn (str path) schema/datalevin-schema)]
        (try
          (is (= #{(:file/id file)}
                 (set (d/q '[:find [?id ...]
                             :where [_ :file/id ?id]]
                           (d/db connection)))))
          (finally
            (d/close connection))))
      (store/with-store [fresh project settings]
        (is (= :empty (store/graph-state fresh)))))))

(deftest format-four-database-is-archived-on-full-recovery
  (let [project (temp-project)
        settings (config/defaults)
        file (file-entity "src/v4.clj" "v4")
        db-path (store/database-path project settings)
        legacy-schema (reduce-kv (fn [m k v]
                                   (assoc m k (dissoc v :db/noindex)))
                                 {}
                                 (dissoc schema/datalevin-schema
                                         :symbol/name-search-text))]
    (Files/createDirectories db-path
                             (make-array java.nio.file.attribute.FileAttribute 0))
    (with-open [connection (d/get-conn (str db-path) legacy-schema)]
      (d/transact! connection
                   [(assoc file :db/id -1)
                    {:llm-context/meta-key store/graph-metadata-key
                     :llm-context/graph-format 4
                     :llm-context/replacement-strategy store/replacement-strategy}]))
    (let [{:keys [status path]}
          (store/recover-legacy-full-replacement! project settings)]
      (is (= :archived status))
      (is (Files/exists path (make-array java.nio.file.LinkOption 0)))
      (is (not (Files/exists db-path
                             (make-array java.nio.file.LinkOption 0))))
      (store/with-store [fresh project settings]
        (is (= :empty (store/graph-state fresh)))
        (doseq [attr [:symbol/doc :symbol/name-search-text]]
          (is (true? (get-in (d/schema (:connection fresh)) [attr :db/noindex]))))))))

(deftest current-interrupted-full-replacement-resumes-in-place
  (let [project (temp-project)
        settings (config/defaults)
        file (file-entity "src/current.clj" "current")
        db-path (store/database-path project settings)]
    (store/with-store [graph project settings]
      (store/replace-all! graph [file])
      (store/begin-full-replacement! graph))
    (is (= {:status :resumable}
           (store/recover-legacy-full-replacement! project settings)))
    (is (Files/exists db-path (make-array java.nio.file.LinkOption 0)))
    (store/with-store [graph project settings]
      (is (= :unavailable (store/graph-state graph)))
      (is (= store/replacement-strategy
             (:llm-context/replacement-strategy
              (store/graph-metadata graph)))))))

(deftest compact-copy-is-provider-native-and-verified-without-activation
  (let [project (temp-project)
        settings (config/defaults)
        file (file-entity "src/copy.clj" "copy")
        symbol (symbol-entity file "sample/copied" 1)
        destination (.resolve (:root project) "maintenance/compact-copy")]
    (store/with-store [graph project settings]
      (store/replace-all! graph [file symbol])
      (store/write-graph-metadata!
       graph {:analyzer-name "fixture"
              :analyzer-version "1"
              :janet-catalog-version "1"
              :semantic-document-version 5
              :semantic-index-name "fixture-v1"})
      (d/transact! (store/semantic-connection graph)
                   [{:semantic.dirty/id "dirty:copy"
                     :semantic.dirty/provider :lateon-code
                     :semantic.dirty/file-id (:file/id file)
                     :semantic.dirty/operation :upsert
                     :semantic.dirty/created-at 1}])
      (let [result (store/compact-copy! graph destination)]
        (is (true? (:verified? result)))
        (is (= (str destination) (:copy-path result)))
        (is (= 1 (get-in result [:identity-counts :file/id])))
        (is (= 1 (get-in result [:identity-counts :symbol/id])))
        (is (= 1 (get-in result [:identity-counts :semantic.dirty/id])))
        (is (= "fixture"
               (get-in result [:graph-metadata
                               :llm-context/analyzer-name]))))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo #"already exists"
           (store/compact-copy! graph destination))))))

(deftest compact-copy-rejects-live-database-relatives
  (let [project (temp-project)
        settings (config/defaults)]
    (store/with-store [graph project settings]
      (let [source (store/database-path project settings)]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"separate from the live database"
             (store/compact-copy! graph source)))
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"separate from the live database"
             (store/compact-copy! graph (.resolve source "nested"))))))))

(deftest target-file-replacement-preserves-inbound-evidence
  (let [project (temp-project)
        source-file (file-entity "src/source.clj" "source")
        target-file (file-entity "src/target.clj" "target")
        source (symbol-entity source-file "sample/source" 1)
        target (symbol-entity target-file "sample/target" 1)
        edge {:entity/type :entity.type/edge
              :edge/id "edge:inbound"
              :edge/kind :edge.kind/calls
              :edge/from (:symbol/id source)
              :edge/to (:symbol/id target)
              :edge/target-text "target"
              :edge/resolution :resolution/exact
              :edge/confidence 1.0
              :edge/evidence :test-exact}]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph source-file [source])
      (store/replace-file! graph target-file [target])
      (store/transact! graph [edge])
      (store/delete-file! graph (:file/id target-file))
      (is (empty? (store/query graph
                               '[:find [?id ...]
                                 :where [?edge :edge/id ?id]]
                               []))))))

(deftest file-replacement-owns-aggregate-memberships-atomically
  (let [project (temp-project)
        file (file-entity "src/catalog.clj" "catalog")
        owner (symbol-entity file "neutral.catalog/providers" 1)
        aggregate-id (ids/aggregate-id
                      {:owner-id (:symbol/id owner)
                       :kind :aggregate.kind/literal-set})
        aggregate {:entity/type :entity.type/aggregate
                   :aggregate/id aggregate-id
                   :aggregate/name "providers"
                   :aggregate/kind :aggregate.kind/literal-set
                   :aggregate/owner (:symbol/id owner)
                   :aggregate/file (:file/id file)
                   :aggregate/completeness :complete-static
                   :aggregate/member-count 1
                   :aggregate/member-kind :keyword
                   :aggregate/analyzer :fixture}
        membership {:entity/type :entity.type/membership
                    :membership/id
                    (ids/membership-id {:aggregate-id aggregate-id
                                        :ordinal 0 :value ":river"})
                    :membership/aggregate aggregate-id
                    :membership/value ":river"
                    :membership/value-kind :keyword
                    :membership/ordinal 0
                    :membership/evidence :literal}]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file [owner aggregate membership])
      (is (= #{aggregate-id}
             (set (store/query graph
                               '[:find [?id ...]
                                 :where [_ :aggregate/id ?id]] []))))
      (is (= #{":river"}
             (set (store/query graph
                               '[:find [?value ...]
                                 :where [_ :membership/value ?value]] []))))
      (store/replace-file! graph file [owner])
      (is (empty? (store/query graph
                               '[:find [?id ...]
                                 :where [_ :aggregate/id ?id]] [])))
      (is (empty? (store/query graph
                               '[:find [?id ...]
                                 :where [_ :membership/id ?id]] []))))))
