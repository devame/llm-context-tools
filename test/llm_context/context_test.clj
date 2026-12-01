(ns llm-context.context-test
  (:require [clojure.test :refer [deftest is]]
            [llm-context.config :as config]
            [llm-context.context :as context]
            [llm-context.model.ids :as ids]
            [llm-context.project :as project]
            [llm-context.store :as store])
  (:import [java.nio.file Files]))

(deftest intent-focus-selects-one-seed-and-retains-bounded-alternatives
  (let [results
        (mapv (fn [index]
                {:id (str "symbol:" index)
                 :qualified-name (str "fixture/symbol-" index)
                 :source-role (if (zero? index) :production :test)
                 :fused-rank (inc index)
                 :final-rank (inc index)
                 :matched-by (if (zero? index) #{:lateon :fts} #{:lateon})
                 :score (/ 1.0 (inc index))})
              (range 7))
        retrieval {:status :ok :latency-ms 12}
        resolution
        (context/resolve-intent-focus
         "where is retry handled?"
         {:results results :retrieval retrieval})]
    (is (= :intent (:mode resolution)))
    (is (= :hybrid (:strategy resolution)))
    (is (= ["symbol:0"] (mapv :id (:selected resolution))))
    (is (= :production (get-in resolution [:selected 0 :source-role])))
    (is (= ["symbol:1" "symbol:2" "symbol:3" "symbol:4"]
           (mapv :id (:alternatives resolution))))
    (is (= retrieval (:retrieval resolution))))
  (is (= :lexical-fallback
         (:strategy
          (context/resolve-intent-focus
           "retry"
           {:results [{:id "symbol:retry"
                       :qualified-name "fixture/retry"
                       :matched-by #{:fts}
                       :score 0.1}]
            :retrieval {:status :unavailable}}))))
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo
       #"No symbol matches context intent"
       (context/resolve-intent-focus
        "missing intent"
        {:results [] :retrieval {:status :no-matches}}))))

(deftest intent-focus-selects-diverse-roots-for-set-plans
  (let [results [{:id "symbol:decoy" :qualified-name "fixture.noise/supported-db"
                  :file "src/noise.clj" :intent-score 9
                  :relevance-qualified? true :structurally-qualified? false
                  :matched-by #{:lateon}}
                 {:id "symbol:a" :qualified-name "fixture.a/routes"
                  :file "src/a.clj" :intent-score 4
                  :relevance-qualified? true :structurally-qualified? true
                  :matched-by #{:lateon}}
                 {:id "symbol:a-helper" :qualified-name "fixture.a/handler"
                  :file "src/a.clj" :intent-score 3
                  :relevance-qualified? true :structurally-qualified? true
                  :matched-by #{:lateon}}
                 {:id "symbol:b" :qualified-name "fixture.b/routes"
                  :file "src/b.clj" :intent-score 2
                  :relevance-qualified? true :structurally-qualified? true
                  :matched-by #{:fts}}]
        resolution
        (context/resolve-intent-focus
         "what modules expose endpoints?"
         {:results results
          :retrieval {:query-plan {:shape :set :seed-mode :multi
                                   :max-seeds 2}}})]
    (is (= ["symbol:a" "symbol:b"] (mapv :id (:selected resolution))))
    (is (= ["fixture.a/routes" "fixture.a/handler" "fixture.b/routes"]
           (mapv :qualified-name (:inventory resolution))))
    (is (= ["symbol:decoy" "symbol:a-helper"]
           (mapv :id (:alternatives resolution))))))

(deftest intent-markdown-discloses-qualification-and-seed-authority
  (let [packet {:focus "what are the supported databases"
                :budget {:estimated-tokens 10 :max-tokens 100}
                :focus-resolution
                {:mode :intent :strategy :lexical-fallback
                 :selected [{:id "symbol:db" :source-role :production}]
                 :retrieval
                 {:requested-source-preference :auto
                  :resolved-source-preference :production
                  :source-preference-reason :general-implementation-query
                  :status :ok :latency-ms 12 :effective-timeout-ms 5000
                  :query-plan
                  {:shape :adaptive :seed-mode :multi
                   :planning-authority :shape-neutral-fallback
                   :reason :advisory-not-structurally-supported
                   :evidence-status :relevance-only
                   :seed-selection-authority :relevance-fallback
                   :structural-support {:qualified-candidates 0
                                        :exact-relationships 0}}}}
                :symbols [] :relationships [] :topics [] :effects []}
        markdown (context/markdown packet)]
    (is (re-find #"Planning authority: shape-neutral-fallback" markdown))
    (is (re-find #"Evidence qualification: relevance-only" markdown))
    (is (re-find #"seed selection: relevance-fallback" markdown))
    (is (re-find #"0 qualified candidates, 0 exact execution relationships"
                 markdown))))

(deftest context-packets-are-focused-depth-bounded-and-renderable
  (let [root (Files/createTempDirectory "llm-context-packet-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:chain.clj"
              :file/path "chain.clj" :file/language :language/clojure
              :file/content-hash (ids/content-hash "chain")
              :file/size 5 :file/modified-at 1}
        make-symbol (fn [id name line]
                      {:entity/type :entity.type/symbol :symbol/id id :symbol/name name
                       :symbol/qualified-name (str "chain/" name)
                       :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
                       :symbol/platform :clj :symbol/analyzer :test
                       :symbol/scope :scope/top-level
                       :symbol/role :role/definition
                       :symbol/indexable? true
                       :symbol/signature (str "(defn " name " [])")
                       :source/start-line line :source/start-column 1
                       :source/end-line line :source/end-column 12})
        symbols [(make-symbol "symbol:a" "a" 1) (make-symbol "symbol:b" "b" 2)
                 (make-symbol "symbol:c" "c" 3)]
        edge (fn [id from to target line]
               {:entity/type :entity.type/edge :edge/id id :edge/kind :edge.kind/calls
                :edge/from from :edge/to to :edge/target-text target
                :edge/resolution :resolution/exact :edge/confidence 1.0
                :edge/evidence :test-exact
                :source/start-line line :source/start-column 1
                :source/end-line line :source/end-column 5})
        entities (concat symbols [(edge "edge:ab" "symbol:a" "symbol:b" "b" 1)
                                  (edge "edge:bc" "symbol:b" "symbol:c" "c" 2)])]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file entities)
      (let [packet (context/build graph {:focus "a" :depth 1 :max-tokens 1000})]
        (is (= 4 (:packet/version packet)))
        (is (= :exact (get-in packet [:focus-resolution :strategy])))
        (is (= ["symbol:a"]
               (mapv :id (get-in packet [:focus-resolution :selected]))))
        (is (= #{"symbol:a" "symbol:b"} (set (map :id (:symbols packet)))))
        (is (not-any? #(= "symbol:c" (:id %)) (:symbols packet)))
        (is (re-find #"Code context: a" (context/markdown packet)))
        (is (re-find #"Focus resolution: exact"
                     (context/markdown packet)))
        (is (<= (get-in packet [:budget :estimated-tokens]) 1000)))
      (let [resolution
            {:mode :intent
             :strategy :hybrid
             :selected [{:id "symbol:a" :rank 1 :matched-by #{:lateon}}]
             :alternatives [{:id "symbol:c" :rank 2
                             :matched-by #{:lateon}}]}
            packet
            (context/build-from-seeds
             graph {:focus "entry behavior" :depth 1 :max-tokens 1000}
             resolution)]
        (is (= resolution (:focus-resolution packet)))
        (is (= #{"symbol:a" "symbol:b"} (set (map :id (:symbols packet)))))
        (is (not-any? #(= "symbol:c" (:id %)) (:symbols packet))))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"unknown symbols"
           (context/build-from-seeds
            graph {:focus "missing" :depth 1 :max-tokens 1000}
            {:mode :intent :strategy :hybrid
             :selected [{:id "symbol:missing"}]
             :alternatives []}))))))

(deftest container-seeds-expand-to-exact-members
  (let [root (Files/createTempDirectory
              "llm-context-container-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:transport.clj"
              :file/path "src/neutral/transport.clj"
              :file/language :language/clojure
              :file/content-hash (ids/content-hash "transport")
              :file/size 9 :file/modified-at 1}
        symbol (fn [id name qualified kind line]
                 {:entity/type :entity.type/symbol :symbol/id id
                  :symbol/name name :symbol/qualified-name qualified
                  :symbol/kind kind :symbol/file (:file/id file)
                  :symbol/platform :clj :symbol/analyzer :test
                  :symbol/scope :scope/top-level :symbol/role :role/definition
                  :symbol/indexable? true
                  :source/start-line line :source/start-column 1
                  :source/end-line line :source/end-column 12})
        container (symbol "symbol:transport" "neutral.transport"
                          "neutral.transport" :symbol.kind/namespace 1)
        rail (symbol "symbol:rail" "rail" "neutral.transport/rail"
                     :symbol.kind/function 3)
        road (symbol "symbol:road" "road" "neutral.transport/road"
                     :symbol.kind/function 6)
        contains-edge
        (fn [id target line]
          {:entity/type :entity.type/edge :edge/id id
           :edge/kind :edge.kind/contains :edge/from (:symbol/id container)
           :edge/to (:symbol/id target) :edge/target-text (:symbol/name target)
           :edge/resolution :resolution/exact :edge/confidence 1.0
           :edge/evidence :analyzer-container
           :source/start-line line :source/start-column 1
           :source/end-line line :source/end-column 12})]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file!
       graph file
       [container rail road
        (contains-edge "edge:transport-rail" rail 3)
        (contains-edge "edge:transport-road" road 6)])
      (let [packet (context/build graph {:focus "neutral.transport"
                                         :depth 1 :max-tokens 1000})
            summary (first (:containers packet))]
        (is (= "symbol:transport" (:id summary)))
        (is (= :complete-static (:completeness summary)))
        (is (= ["neutral.transport/rail" "neutral.transport/road"]
               (mapv :qualified-name (:members summary))))
        (is (re-find #"neutral.transport/rail" (context/markdown packet)))))))

(deftest disconnected-symbols-do-not-enter-focused-context
  (let [root (Files/createTempDirectory
              "llm-context-packet-scaling-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:large.clj"
              :file/path "large.clj" :file/language :language/clojure
              :file/content-hash (ids/content-hash "large")
              :file/size 5 :file/modified-at 1}
        symbol (fn [id name line]
                 {:entity/type :entity.type/symbol
                  :symbol/id id :symbol/name name
                  :symbol/qualified-name (str "large/" name)
                  :symbol/kind :symbol.kind/function
                  :symbol/file (:file/id file)
                  :symbol/platform :clj :symbol/analyzer :test
                  :symbol/scope :scope/top-level
                  :symbol/role :role/definition
                  :symbol/indexable? true
                  :source/start-line line :source/start-column 1
                  :source/end-line line :source/end-column 5})
        focus (symbol "symbol:focus" "focus" 1)
        neighbor (symbol "symbol:neighbor" "neighbor" 2)
        noise (mapv (fn [index]
                      (symbol (str "symbol:noise-" index)
                              (str "noise-" index)
                              (+ index 10)))
                    (range 1000))
        edge {:entity/type :entity.type/edge :edge/id "edge:focus-neighbor"
              :edge/kind :edge.kind/calls
              :edge/from (:symbol/id focus) :edge/to (:symbol/id neighbor)
              :edge/target-text "neighbor"
              :edge/resolution :resolution/exact :edge/confidence 1.0
              :edge/evidence :test-exact
              :source/start-line 1 :source/start-column 1
              :source/end-line 1 :source/end-column 5}]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file (into [focus neighbor edge] noise))
      (let [packet (context/build
                    graph {:focus "symbol:focus"
                           :depth 1 :max-tokens 1000})]
        (is (= #{"symbol:focus" "symbol:neighbor"}
               (set (map :id (:symbols packet)))))
        (is (= ["edge:focus-neighbor"]
               (mapv :id (:relationships packet))))))))

(deftest high-degree-context-traversal-is-capped-before-pulling-records
  (let [root (Files/createTempDirectory
              "llm-context-packet-fanout-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:fanout.clj"
              :file/path "fanout.clj" :file/language :language/clojure
              :file/content-hash (ids/content-hash "fanout")
              :file/size 6 :file/modified-at 1}
        symbol (fn [id name line]
                 {:entity/type :entity.type/symbol
                  :symbol/id id :symbol/name name
                  :symbol/qualified-name (str "fanout/" name)
                  :symbol/kind :symbol.kind/function
                  :symbol/file (:file/id file)
                  :symbol/platform :clj :symbol/analyzer :test
                  :symbol/scope :scope/top-level
                  :symbol/role :role/definition
                  :symbol/indexable? true
                  :source/start-line line :source/start-column 1
                  :source/end-line line :source/end-column 5})
        focus (symbol "symbol:focus" "focus" 1)
        neighbors (mapv (fn [index]
                          (symbol (str "symbol:neighbor-" index)
                                  (str "neighbor-" index)
                                  (+ index 2)))
                        (range 200))
        edges (mapv (fn [index neighbor]
                      {:entity/type :entity.type/edge
                       :edge/id (str "edge:fanout-" index)
                       :edge/kind :edge.kind/calls
                       :edge/from (:symbol/id focus)
                       :edge/to (:symbol/id neighbor)
                       :edge/target-text (:symbol/name neighbor)
                       :edge/resolution :resolution/exact
                       :edge/confidence 1.0
                       :edge/evidence :test-exact
                       :source/start-line 1 :source/start-column 1
                       :source/end-line 1 :source/end-column 5})
                    (range) neighbors)]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file (into [focus] (concat neighbors edges)))
      (let [packet (context/build
                    graph {:focus "symbol:focus"
                           :depth 1 :max-tokens 400})]
        ;; The traversal ceiling is derived from the token budget (400 / 8),
        ;; so a hub cannot cause all 200 adjacent records to be pulled first.
        (is (<= (count (:symbols packet)) 50))
        (is (:truncated? packet))
        (is (<= (get-in packet [:budget :estimated-tokens]) 400))))))

(deftest typed-topic-bridges-connect-dispatchers-to-handlers
  (let [root (Files/createTempDirectory
              "llm-context-topic-path-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:events.cljs"
              :file/path "events.cljs"
              :file/language :language/clojurescript
              :file/content-hash (ids/content-hash "events")
              :file/size 6 :file/modified-at 1}
        symbol (fn [id name line]
                 {:entity/type :entity.type/symbol
                  :symbol/id id :symbol/name name
                  :symbol/qualified-name (str "events/" name)
                  :symbol/kind :symbol.kind/function
                  :symbol/file (:file/id file)
                  :symbol/platform :cljs :symbol/analyzer :test
                  :symbol/scope :scope/top-level
                  :symbol/role :role/definition
                  :symbol/indexable? true
                  :source/start-line line :source/start-column 1
                  :source/end-line line :source/end-column 8})
        dispatcher (symbol "symbol:dispatch" "dispatch!" 1)
        handler (symbol "symbol:handler" "handler" 10)
        noise (symbol "symbol:finalize" "finalize-batch!" 20)
        topic {:entity/type :entity.type/topic :topic/id "topic:saved"
               :topic/kind :event :topic/key ":saved"
               :topic/platform :cljs}
        edge (fn [id kind from line]
               {:entity/type :entity.type/edge :edge/id id :edge/kind kind
                :edge/from from :edge/to (:topic/id topic)
                :edge/target-text ":saved"
                :edge/resolution :resolution/exact :edge/confidence 1.0
                :edge/evidence :test-topic
                :source/start-line line :source/start-column 1
                :source/end-line line :source/end-column 5})]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file!
       graph file
       [dispatcher handler noise topic
        (edge "edge:dispatch-topic" :edge.kind/event-dispatches
              (:symbol/id dispatcher) 2)
        (edge "edge:register-topic" :edge.kind/topic-registers
              (:symbol/id handler) 11)])
      (let [packet (context/build
                    graph {:focus "symbol:dispatch"
                           :depth 2 :max-tokens 1200})
            by-id (into {} (map (juxt :id identity)) (:symbols packet))]
        (is (contains? by-id "symbol:handler"))
        (is (not (contains? by-id "symbol:finalize")))
        (is (= 1.0 (:path-cost (get by-id "symbol:handler"))))
        (is (= [:edge.kind/event-dispatches :edge.kind/topic-registers]
               (mapv :kind
                     (:selected-path (get by-id "symbol:handler")))))
        (is (= ":saved" (:key (first (:topics packet)))))
        (is (false? (get-in packet [:truncation :graph?])))))))

(deftest large-container-does-not-starve-direct-relationships-under-tight-budget
  (let [root (Files/createTempDirectory
              "llm-context-tight-budget-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        clj-file {:entity/type :entity.type/file :file/id "file:big.clj"
                  :file/path "src/big/ns.clj" :file/language :language/clojure
                  :file/content-hash (ids/content-hash "big-ns")
                  :file/size 100 :file/modified-at 1}
        mk-sym (fn [file-id platform id name qualified kind line doc]
                 (cond-> {:entity/type :entity.type/symbol
                          :symbol/id id :symbol/name name
                          :symbol/qualified-name qualified
                          :symbol/kind kind :symbol/file file-id
                          :symbol/platform platform :symbol/analyzer :test
                          :symbol/scope (if (#{:symbol.kind/namespace :symbol.kind/module} kind)
                                          :scope/namespace :scope/top-level)
                          :symbol/role :role/definition
                          :symbol/indexable? true
                          :source/start-line line :source/start-column 1
                          :source/end-line line :source/end-column 12}
                   doc (assoc :symbol/doc doc)))
        mk-edge (fn [id kind from to target line]
                  {:entity/type :entity.type/edge :edge/id id :edge/kind kind
                   :edge/from from :edge/to to :edge/target-text target
                   :edge/resolution :resolution/exact :edge/confidence 1.0
                   :edge/evidence :test-exact
                   :source/start-line line :source/start-column 1
                   :source/end-line line :source/end-column 5})
        ns-sym (mk-sym (:file/id clj-file) :clj "symbol:big-ns" "big.ns"
                       "big.ns" :symbol.kind/namespace 1 nil)
        focus (mk-sym (:file/id clj-file) :clj "symbol:focus" "focus"
                      "big.ns/focus" :symbol.kind/function 2 "Focus function.")
        callers (mapv #(mk-sym (:file/id clj-file) :clj
                               (str "symbol:caller-" %) (str "caller-" %)
                               (str "big.ns/caller-" %) :symbol.kind/function (+ 10 %) nil)
                      [1 2])
        callees (mapv #(mk-sym (:file/id clj-file) :clj
                               (str "symbol:callee-" %) (str "callee-" %)
                               (str "big.ns/callee-" %) :symbol.kind/function (+ 20 %) nil)
                      [1 2 3])
        huge-doc (apply str (repeat 350 "oversized documentation token padding "))
        huge-callee (mk-sym (:file/id clj-file) :clj "symbol:a-huge-callee" "a-huge-callee"
                            "big.ns/a-huge-callee" :symbol.kind/function 5 huge-doc)
        siblings (mapv #(mk-sym (:file/id clj-file) :clj
                                (str "symbol:sibling-" %) (str "sibling-" %)
                                (str "big.ns/sibling-" %) :symbol.kind/function (+ 40 %) nil)
                       (range 55))
        all-members (concat [focus huge-callee] callers callees siblings)
        contains-edges (map-indexed
                        (fn [i m]
                          (mk-edge (str "edge:ns-contains-" i) :edge.kind/contains
                                   (:symbol/id ns-sym) (:symbol/id m) (:symbol/name m) (+ 2 i)))
                        all-members)
        call-edges (concat
                    (map-indexed
                     (fn [i c]
                       (mk-edge (str "edge:caller-" i) :edge.kind/calls
                                (:symbol/id c) (:symbol/id focus) "focus" (+ 10 i)))
                     callers)
                    (map-indexed
                     (fn [i c]
                       (mk-edge (str "edge:callee-" i) :edge.kind/calls
                                (:symbol/id focus) (:symbol/id c) (:symbol/name c) (+ 20 i)))
                     callees)
                    [(mk-edge "edge:huge-callee" :edge.kind/calls
                              (:symbol/id focus) (:symbol/id huge-callee) "a-huge-callee" 5)])
        janet-file {:entity/type :entity.type/file :file/id "file:mod.janet"
                    :file/path "backend/mod.janet" :file/language :language/janet
                    :file/content-hash (ids/content-hash "mod-janet")
                    :file/size 100 :file/modified-at 1}
        jmod (mk-sym (:file/id janet-file) :janet "symbol:jmod" "backend/mod"
                     "backend/mod" :symbol.kind/module 1 nil)
        jfocus (mk-sym (:file/id janet-file) :janet "symbol:eval-loop" "eval-loop"
                       "backend/mod/eval-loop" :symbol.kind/function 2 nil)
        jcaller (mk-sym (:file/id janet-file) :janet "symbol:jcaller" "eval-caller"
                        "backend/mod/eval-caller" :symbol.kind/function 3 nil)
        jcallee (mk-sym (:file/id janet-file) :janet "symbol:jcallee" "eval-callee"
                        "backend/mod/eval-callee" :symbol.kind/function 4 nil)
        jsiblings (mapv #(mk-sym (:file/id janet-file) :janet
                                 (str "symbol:jsibling-" %) (str "j-sibling-" %)
                                 (str "backend/mod/j-sibling-" %) :symbol.kind/function (+ 10 %) nil)
                        (range 25))
        jcontains (map-indexed
                   (fn [i m]
                     (mk-edge (str "edge:jmod-contains-" i) :edge.kind/contains
                              (:symbol/id jmod) (:symbol/id m) (:symbol/name m) (+ 2 i)))
                   (concat [jfocus jcaller jcallee] jsiblings))
        jcalls [(mk-edge "edge:jcaller" :edge.kind/calls
                         (:symbol/id jcaller) (:symbol/id jfocus) "eval-loop" 3)
                (mk-edge "edge:jcallee" :edge.kind/calls
                         (:symbol/id jfocus) (:symbol/id jcallee) "eval-callee" 4)]]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph clj-file
                           (concat [ns-sym] all-members contains-edges call-edges))
      (let [packet (context/build graph {:focus "symbol:focus" :depth 2 :max-tokens 1500})
            by-id (into {} (map (juxt :id identity)) (:symbols packet))
            md (context/markdown packet)]
        (is (<= (get-in packet [:budget :estimated-tokens]) 1500))
        (is (not (contains? by-id "symbol:a-huge-callee")))
        (doseq [expected ["symbol:caller-1" "symbol:caller-2"
                          "symbol:callee-1" "symbol:callee-2" "symbol:callee-3"]]
          (is (contains? by-id expected) (str "Missing direct neighbor " expected))
          (is (= 1.0 (:path-cost (get by-id expected)))))
        (is (seq (:relationships packet)))
        (is (not (re-find #"## Relationships\n\nNone" md)))
        (is (not-any? #(re-find #"sibling-" (:id %)) (:symbols packet)))
        (when-let [c (first (:containers packet))]
          (is (pos? (long (or (:omitted-members c) 0))))
          (is (re-find #"other members" md))))

      (store/replace-file! graph janet-file
                           (concat [jmod jfocus jcaller jcallee] jsiblings jcontains jcalls))
      (let [jpacket (context/build graph {:focus "symbol:eval-loop" :depth 2 :max-tokens 1500})
            jby-id (into {} (map (juxt :id identity)) (:symbols jpacket))]
        (is (<= (get-in jpacket [:budget :estimated-tokens]) 1500))
        (is (= 1.0 (:path-cost (get jby-id "symbol:jcaller"))))
        (is (= 1.0 (:path-cost (get jby-id "symbol:jcallee"))))
        (is (>= (count (:relationships jpacket)) 2))
        (is (not-any? #(re-find #"jsibling-" (:id %)) (:symbols jpacket)))))))

(deftest intent-tight-budget-compacts-large-aggregates-and-resolution
  (let [root (Files/createTempDirectory
              "llm-context-intent-tight-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:limits.clj"
              :file/path "src/limits.clj" :file/language :language/clojure
              :file/content-hash (ids/content-hash "limits")
              :file/size 100 :file/modified-at 1}
        focus {:entity/type :entity.type/symbol
               :symbol/id "symbol:focus"
               :symbol/name "enforce-limit"
               :symbol/qualified-name "limits/enforce-limit"
               :symbol/kind :symbol.kind/function
               :symbol/file (:file/id file)
               :symbol/platform :clj :symbol/analyzer :test
               :symbol/scope :scope/top-level :symbol/role :role/definition
               :symbol/indexable? true
               :symbol/signature "[limit]"
               :symbol/doc "Enforces backward jump loop limits cleanly."
               :source/start-line 1 :source/start-column 1
               :source/end-line 5 :source/end-column 1}
        callee {:entity/type :entity.type/symbol
                :symbol/id "symbol:helper"
                :symbol/name "check-bounds"
                :symbol/qualified-name "limits/check-bounds"
                :symbol/kind :symbol.kind/function
                :symbol/file (:file/id file)
                :symbol/platform :clj :symbol/analyzer :test
                :symbol/scope :scope/top-level :symbol/role :role/definition
                :symbol/indexable? true
                :source/start-line 10 :source/start-column 1
                :source/end-line 12 :source/end-column 1}
        edge {:entity/type :entity.type/edge :edge/id "edge:call"
              :edge/kind :edge.kind/calls
              :edge/from "symbol:focus" :edge/to "symbol:helper"
              :edge/target-text "check-bounds"
              :edge/resolution :resolution/exact :edge/confidence 1.0
              :edge/evidence :test-exact
              :source/start-line 2 :source/start-column 1}
        long-val (apply str (repeat 25 "very-long-literal-token-"))
        agg {:entity/type :entity.type/aggregate
             :aggregate/id "aggregate:huge"
             :aggregate/name "huge-keys"
             :aggregate/kind :aggregate.kind/literal-vector
             :aggregate/owner "symbol:focus"
             :aggregate/file (:file/id file)
             :aggregate/completeness :complete-static
             :aggregate/member-count 20
             :aggregate/member-kind :string
             :aggregate/analyzer :test
             :source/start-line 1 :source/start-column 1
             :source/end-line 5 :source/end-column 1}
        members (mapv (fn [idx]
                        {:entity/type :entity.type/membership
                         :membership/id (str "membership:m-" idx)
                         :membership/aggregate "aggregate:huge"
                         :membership/value (str "item-" idx "-" long-val)
                         :membership/value-kind :string
                         :membership/ordinal idx
                         :membership/evidence :literal
                         :source/start-line 2 :source/start-column 2})
                      (range 20))
        raw-members (mapv #(hash-map :value (:membership/value %)) members)
        search-results
        (into [{:id "symbol:focus" :name "enforce-limit"
                :qualified-name "limits/enforce-limit" :file "src/limits.clj"
                :matched-by #{:lateon :fts} :score 0.03 :source-role :production
                :fused-rank 1 :final-rank 1 :learned-score 0.94
                :intent-score 3.0 :relevance-qualified? true
                :structurally-qualified? true
                :structural-reasons [:canonical-definition]
                :intent-qualified? true
                :aggregates [{:id "aggregate:huge" :name "huge-keys"
                              :kind :aggregate.kind/literal-vector
                              :completeness :complete-static
                              :member-count 20 :member-kind :string
                              :members raw-members}]}]
              (map (fn [i]
                     {:id "symbol:helper" :name (str "alt-" i)
                      :qualified-name (str "limits/alt-" i)
                      :file "src/limits.clj"
                      :matched-by #{:lateon} :score 0.01 :source-role :production
                      :aggregates [{:id (str "agg-" i) :name (str "alt-agg-" i)
                                    :members raw-members}]})
                   (range 4)))
        retrieval {:status :ok :mode :hybrid :latency-ms 40
                   :effective-timeout-ms 1500
                   :requested-source-preference :production
                   :resolved-source-preference :production
                   :source-preference-reason :explicit-preference
                   :reranker {:provider :mixedbread :status :shadow :latency-ms 12
                              :candidate-count 5 :cache-hits 1 :cache-misses 4}
                   :query-plan {:shape :adaptive :seed-mode :multi :max-seeds 4
                                :planning-authority :shape-neutral-fallback
                                :reason :advisory-below-margin
                                :evidence-status :structural-evidence
                                :seed-selection-authority :structural
                                :structural-support {:qualified-candidates 1
                                                     :exact-relationships 0
                                                     :complete-aggregates 1}
                                :answerability {:status :unknown
                                                :reason :no-enforced-requirement}}}
        resolution (context/resolve-intent-focus
                    "where are backward jump limits enforced"
                    {:results search-results :retrieval retrieval})]
    (is (nil? (get-in resolution [:selected 0 :aggregates 0 :members])))
    (is (nil? (get-in resolution [:alternatives 0 :aggregates 0 :members])))
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file (into [focus callee edge agg] members))
      (let [generous (context/build-from-seeds
                      graph {:focus "where are backward jump limits enforced"
                             :depth 2 :max-tokens 8000}
                      resolution)
            tight (context/build-from-seeds
                   graph {:focus "where are backward jump limits enforced"
                          :depth 2 :max-tokens 800}
                   resolution)
            tight-md (context/markdown tight)]
        (is (= resolution (:focus-resolution generous)))
        (is (<= (get-in tight [:budget :estimated-tokens]) 800))
        (is (pos? (long (or (get-in tight [:aggregates 0 :omitted-members]) 0))))
        (is (re-find #"other members" tight-md))
        (is (re-find #"Focus resolution:" tight-md))))))

(deftest multi-seed-traversal-preserves-search-rank-and-compaction-keeps-other-matches
  (let [root (Files/createTempDirectory "llm-context-seed-order-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:src/multi.clj"
              :file/path "src/multi.clj" :file/language :language/clojure
              :file/content-hash (ids/content-hash "multi")
              :file/size 100 :file/modified-at 1}
        z-best {:entity/type :entity.type/symbol :symbol/id "symbol:z-best"
                :symbol/name "zeta-primary" :symbol/qualified-name "z.core/zeta-primary"
                :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
                :symbol/platform :clj :symbol/analyzer :test
                :symbol/scope :scope/top-level :symbol/role :role/definition
                :symbol/indexable? true
                :source/start-line 1 :source/start-column 1
                :source/end-line 3 :source/end-column 1}
        a-second {:entity/type :entity.type/symbol :symbol/id "symbol:a-second"
                  :symbol/name "alpha-secondary" :symbol/qualified-name "a.helper/alpha-secondary"
                  :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
                  :symbol/platform :clj :symbol/analyzer :test
                  :symbol/scope :scope/top-level :symbol/role :role/definition
                  :symbol/indexable? true
                  :source/start-line 5 :source/start-column 1
                  :source/end-line 7 :source/end-column 1}
        alt {:entity/type :entity.type/symbol :symbol/id "symbol:alt"
             :symbol/name "other-match" :symbol/qualified-name "b.other/other-match"
             :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
             :symbol/platform :clj :symbol/analyzer :test
             :symbol/scope :scope/top-level :symbol/role :role/definition
             :symbol/indexable? true
             :source/start-line 9 :source/start-column 1
             :source/end-line 11 :source/end-column 1}
        search-results
        [{:id "symbol:z-best" :name "zeta-primary" :qualified-name "z.core/zeta-primary"
          :file "src/multi.clj" :matched-by #{:lateon} :score 0.08
          :scope :scope/top-level :role :role/definition
          :relevance-qualified? true :structurally-qualified? true
          :structural-reasons [:canonical-definition]}
         {:id "symbol:a-second" :name "alpha-secondary" :qualified-name "a.helper/alpha-secondary"
          :file "src/multi.clj" :matched-by #{:fts} :score 0.05
          :scope :scope/top-level :role :role/definition
          :relevance-qualified? true :structurally-qualified? true
          :structural-reasons [:canonical-definition]}
         {:id "symbol:alt" :name "other-match" :qualified-name "b.other/other-match"
          :file "src/multi.clj" :matched-by #{:fts} :score 0.02
          :scope :scope/top-level :role :role/definition
          :relevance-qualified? true :structurally-qualified? false}]
        resolution (context/resolve-intent-focus
                    "primary handler"
                    {:results search-results
                     :retrieval {:query-plan {:shape :set :seed-mode :multi :max-seeds 2}}})]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file [z-best a-second alt])
      (let [packet (context/build-from-seeds
                    graph {:focus "primary handler" :depth 1 :max-tokens 8000}
                    resolution)
            md (context/markdown packet)]
        (is (= ["z.core/zeta-primary" "a.helper/alpha-secondary"]
               (mapv :qualified-name (:symbols packet))))
        (is (= ["symbol:alt"] (mapv :id (get-in packet [:focus-resolution :alternatives]))))
        (is (re-find #"## Other matches" md))
        (is (re-find #"b\.other/other-match" md))))))

(deftest tight-budget-uses-level-3-compaction-and-strips-literals
  (let [root (Files/createTempDirectory "llm-context-tight-budget-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file {:entity/type :entity.type/file :file/id "file:src/tight.clj"
              :file/path "src/tight.clj" :file/language :language/clojure
              :file/content-hash (ids/content-hash "tight")
              :file/size 200 :file/modified-at 1}
        make-sym (fn [i]
                   {:entity/type :entity.type/symbol :symbol/id (str "symbol:t-" i)
                    :symbol/name (str "seed-" i)
                    :symbol/qualified-name (str "tight/seed-" i)
                    :symbol/kind :symbol.kind/function :symbol/file (:file/id file)
                    :symbol/platform :clj :symbol/analyzer :test
                    :symbol/scope :scope/top-level :symbol/role :role/definition
                    :symbol/indexable? true
                    :symbol/doc "Detailed docstring describing transport handling logic for tight budget verification."
                    :symbol/literals "LIT_ALPHA LIT_BETA LIT_GAMMA LIT_DELTA LIT_EPSILON LIT_ZETA"
                    :source/start-line (inc (* i 3)) :source/start-column 1
                    :source/end-line (+ 2 (* i 3)) :source/end-column 1})
        syms (mapv make-sym (range 4))
        search-results (mapv (fn [i]
                               {:id (str "symbol:t-" i)
                                :name (str "seed-" i)
                                :qualified-name (str "tight/seed-" i)
                                :file "src/tight.clj"
                                :matched-by #{:lateon}
                                :score (- 0.9 (* i 0.1))
                                :scope :scope/top-level
                                :role :role/definition
                                :relevance-qualified? true
                                :structurally-qualified? true
                                :structural-reasons [:canonical-definition]})
                             (range 4))
        resolution (context/resolve-intent-focus
                    "transport handler"
                    {:results search-results
                     :retrieval {:query-plan {:shape :set :seed-mode :multi :max-seeds 4}}})]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file syms)
      (let [packet (context/build-from-seeds
                    graph {:focus "transport handler" :depth 1 :max-tokens 600}
                    resolution)
            md (context/markdown packet)]
        (is (<= (count (:symbols packet)) 1))
        (is (every? #(not (contains? % :literals)) (:symbols packet)))
        (is (string? md))
        (is (re-find #"tight/seed-0" md)))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"Context token budget is too small"
           (context/build-from-seeds
            graph {:focus "transport handler" :depth 1 :max-tokens 50}
            resolution))))))

(deftest intent-traversal-biases-toward-query-relevant-and-diverse-neighbors
  (let [root (Files/createTempDirectory "llm-context-intent-bias-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file-a {:entity/type :entity.type/file :file/id "file:src/a.clj"
                :file/path "src/a.clj" :file/language :language/clojure
                :file/content-hash (ids/content-hash "file-a")
                :file/size 100 :file/modified-at 1}
        file-b {:entity/type :entity.type/file :file/id "file:src/b.clj"
                :file/path "src/b.clj" :file/language :language/clojure
                :file/content-hash (ids/content-hash "file-b")
                :file/size 100 :file/modified-at 1}
        mk-sym (fn [fid id name qname doc line]
                 {:entity/type :entity.type/symbol
                  :symbol/id id :symbol/name name :symbol/qualified-name qname
                  :symbol/kind :symbol.kind/function :symbol/file fid
                  :symbol/platform :clj :symbol/analyzer :test
                  :symbol/scope :scope/top-level :symbol/role :role/definition
                  :symbol/indexable? true :symbol/doc doc
                  :source/start-line line :source/start-column 1
                  :source/end-line (inc line) :source/end-column 1})
        mk-edge (fn [id from to target line]
                  {:entity/type :entity.type/edge :edge/id id :edge/kind :edge.kind/calls
                   :edge/from from :edge/to to :edge/target-text target
                   :edge/resolution :resolution/exact :edge/confidence 1.0
                   :edge/evidence :test-exact
                   :source/start-line line :source/start-column 1})
        seed (mk-sym (:file/id file-a) "symbol:seed" "route-request"
                     "a.core/route-request" "Route incoming worker evaluation." 1)
        unrelated (mk-sym (:file/id file-a) "symbol:a-unrelated" "aaa-logging-stub"
                          "a.core/aaa-logging-stub" "Write diagnostic line." 5)
        relevant (mk-sym (:file/id file-b) "symbol:z-relevant" "zzz-worker-eval"
                         "b.worker/zzz-worker-eval" "Evaluate worker transport payload." 1)
        search-results [{:id "symbol:seed" :name "route-request"
                         :qualified-name "a.core/route-request"
                         :file "src/a.clj" :matched-by #{:lateon :fts} :score 0.25
                         :scope :scope/top-level :role :role/definition
                         :relevance-qualified? true :structurally-qualified? true
                         :structural-reasons [:canonical-definition]}
                        {:id "symbol:z-relevant" :name "zzz-worker-eval"
                         :qualified-name "b.worker/zzz-worker-eval"
                         :file "src/b.clj" :matched-by #{:lateon} :score 0.18
                         :scope :scope/top-level :role :role/definition
                         :relevance-qualified? true :structurally-qualified? true}]
        resolution (context/resolve-intent-focus
                    "evaluate worker transport"
                    {:results search-results
                     :retrieval {:query-plan {:shape :lookup :seed-mode :single :max-seeds 1}}})]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file-b [relevant])
      (store/replace-file! graph file-a [seed unrelated
                                         (mk-edge "edge:e1" "symbol:seed" "symbol:a-unrelated" "aaa-logging-stub" 2)
                                         (mk-edge "edge:e2" "symbol:seed" "symbol:z-relevant" "zzz-worker-eval" 3)])
      (let [packet (context/build-from-seeds
                    graph {:focus "evaluate worker transport" :depth 1 :max-tokens 1200}
                    resolution)
            by-id (into {} (map (juxt :id identity)) (:symbols packet))]
        (is (< (:path-cost (get by-id "symbol:z-relevant"))
               (:path-cost (get by-id "symbol:a-unrelated"))))))))

(deftest mmr-tail-packing-prefers-diverse-connected-neighbor
  (let [order [{:id "seed" :cost 0.0 :depth 0 :path []}
               {:id "same-1" :cost 1.0 :depth 1 :path [{:edge-id "e1" :from "seed" :to "same-1"}]}
               {:id "huge" :cost 1.1 :depth 1 :path [{:edge-id "e2" :from "seed" :to "huge"}]}
               {:id "same-2" :cost 1.2 :depth 1 :path [{:edge-id "e3" :from "seed" :to "same-2"}]}
               {:id "other-1" :cost 1.2 :depth 1 :path [{:edge-id "e4" :from "seed" :to "other-1"}]}]
        catalog {"seed" {:id "seed" :name "route" :qualified-name "a/route" :file "src/a.clj"}
                 "same-1" {:id "same-1" :name "helper-one" :qualified-name "a/helper-one" :file "src/a.clj"}
                 "huge" {:id "huge" :name "huge" :qualified-name "a/huge" :file "src/a.clj"}
                 "same-2" {:id "same-2" :name "helper-two" :qualified-name "a/helper-two" :file "src/a.clj"}
                 "other-1" {:id "other-1" :name "worker" :qualified-name "b/worker" :file "src/b.clj"}}
        stem-sets (into {} (map (fn [[id sym]] [id (#'context/symbol-stem-set sym)])) catalog)
        file-counts {"src/a.clj" 2}
        accepted-stems [(get stem-sets "seed") (get stem-sets "same-1")]
        score-same2 (#'context/mmr-score (nth order 3) catalog file-counts accepted-stems stem-sets)
        score-other1 (#'context/mmr-score (nth order 4) catalog file-counts accepted-stems stem-sets)]
    (is (> score-other1 score-same2))))

(deftest context-packets-strip-internal-body-terms
  (let [root (Files/createTempDirectory "llm-context-strip-body-terms-"
                                        (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        file-a {:entity/type :entity.type/file :file/id "file:src/a.clj"
                :file/path "src/a.clj" :file/language :language/clojure
                :file/content-hash (ids/content-hash "file-a")
                :file/size 100 :file/modified-at 1}
        file-b {:entity/type :entity.type/file :file/id "file:src/b.clj"
                :file/path "src/b.clj" :file/language :language/clojure
                :file/content-hash (ids/content-hash "file-b")
                :file/size 100 :file/modified-at 1}
        sym-a {:entity/type :entity.type/symbol
               :symbol/id "symbol:seed-a" :symbol/name "alpha-fn"
               :symbol/qualified-name "a/alpha-fn"
               :symbol/kind :symbol.kind/function :symbol/file (:file/id file-a)
               :symbol/platform :clj :symbol/analyzer :test
               :symbol/scope :scope/top-level :symbol/role :role/definition
               :symbol/indexable? true :symbol/doc "Primary entry point."
               :symbol/body-terms "alpha internal body token"
               :source/start-line 1 :source/start-column 1
               :source/end-line 5 :source/end-column 1}
        sym-b {:entity/type :entity.type/symbol
               :symbol/id "symbol:nbr-b" :symbol/name "zzz-worker"
               :symbol/qualified-name "b/zzz-worker"
               :symbol/kind :symbol.kind/function :symbol/file (:file/id file-b)
               :symbol/platform :clj :symbol/analyzer :test
               :symbol/scope :scope/top-level :symbol/role :role/definition
               :symbol/indexable? true
               :symbol/body-terms "evaluator transport payload"
               :source/start-line 1 :source/start-column 1
               :source/end-line 5 :source/end-column 1}
        edge {:entity/type :entity.type/edge :edge/id "edge:a-to-b"
              :edge/kind :edge.kind/calls
              :edge/from "symbol:seed-a" :edge/to "symbol:nbr-b"
              :edge/target-text "zzz-worker"
              :edge/resolution :resolution/exact :edge/confidence 1.0
              :edge/evidence :test-exact
              :source/start-line 2 :source/start-column 1}
        search-results [{:id "symbol:seed-a" :name "alpha-fn"
                         :qualified-name "a/alpha-fn" :file "src/a.clj"
                         :matched-by #{:lateon :fts} :score 0.25
                         :scope :scope/top-level :role :role/definition
                         :relevance-qualified? true :structurally-qualified? true}]
        resolution (context/resolve-intent-focus
                    "evaluator transport payload"
                    {:results search-results
                     :retrieval {:query-plan {:shape :lookup :seed-mode :single :max-seeds 1}}})]
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file-b [sym-b])
      (store/replace-file! graph file-a [sym-a edge])
      (let [packet (context/build-from-seeds
                    graph {:focus "evaluator transport payload" :depth 1 :max-tokens 1200}
                    resolution)
            by-id (into {} (map (juxt :id identity)) (:symbols packet))]
        (is (every? #(not (contains? % :body-terms)) (:symbols packet)))
        ;; traverse still saw :body-terms on sym-b (< 1.0 edge cost instead of full 1.0)
        (is (< (:path-cost (get by-id "symbol:nbr-b")) 1.0))))))
