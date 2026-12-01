(ns llm-context.semantic.document-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [llm-context.config :as config]
            [llm-context.global.overlay :as overlay]
            [llm-context.global.overlay-semantic :as overlay-semantic]
            [llm-context.model.ids :as ids]
            [llm-context.project :as project]
            [llm-context.semantic.document :as document]
            [llm-context.semantic.reconcile :as reconcile]
            [llm-context.semantic.state :as semantic-state]
            [llm-context.store :as store]
            [llm-context.store-test :as fixture]
            [llm-context.test-support.db :as db-support])
  (:import [java.nio.file Files]))

(def lateon
  (get-in (config/defaults) [:semantic :lateon-code]))

(deftest semantic-document-contract-is-version-five
  (is (= 5 document/current-document-version))
  (is (= 5 (:document-version lateon)))
  (is (= "llm-context-v5" (:index-name lateon))))

(defn file [path source language]
  {:entity/type :entity.type/file
   :file/id (ids/file-id path)
   :file/path path
   :file/language language
   :file/content-hash (ids/content-hash source)
   :file/size (count (.getBytes source java.nio.charset.StandardCharsets/UTF_8))
   :file/modified-at 1})

(defn symbol-entity [file id name start-line start-column end-line end-column]
  {:entity/type :entity.type/symbol
   :symbol/id id
   :symbol/name name
   :symbol/qualified-name (str "sample/" name)
   :symbol/kind :symbol.kind/function
   :symbol/file (:file/id file)
   :symbol/platform :clj
   :symbol/analyzer :test
   :symbol/scope :scope/top-level
   :symbol/role :role/definition
   :symbol/indexable? true
   :symbol/signature (str "(defn " name " [])")
   :source/start-line start-line
   :source/start-column start-column
   :source/end-line end-line
   :source/end-column end-column})

(deftest extracts-one-based-utf8-byte-ranges
  (let [source "ignored\n(defn café []\n  :ok)\ntrailing"]
    (is (= "(defn café []\n  :ok)"
           (document/extract-range
            source
            {:source/start-line 2 :source/start-column 1
             :source/end-line 3 :source/end-column 7}))))
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo #"exceeds file line count"
       (document/extract-range
        "one line"
        {:source/start-line 2 :source/start-column 1
         :source/end-line 2 :source/end-column 2}))))

(deftest format-three-byte-ranges-are-authoritative-for-unicode-source
  (let [source "ignore 😀\n(defn résumé [] :ok)\n"
        start (.indexOf source "(defn")
        end (+ start (count "(defn résumé [] :ok)"))
        start-byte (alength (.getBytes (subs source 0 start)
                                      java.nio.charset.StandardCharsets/UTF_8))
        end-byte (alength (.getBytes (subs source 0 end)
                                    java.nio.charset.StandardCharsets/UTF_8))]
    (is (= "(defn résumé [] :ok)"
           (document/extract-range
            source
            {:source/start-line 99 :source/start-column 99
             :source/end-line 99 :source/end-column 99
             :source/start-byte start-byte :source/end-byte end-byte})))))

(deftest document-text-and-hash-are-deterministic
  (let [source "(defn fetch [url]\n  (retry #(http/get url)))"
        file (file "src/http.clj" source :language/clojure)
        symbol (symbol-entity file "symbol:fetch" "fetch" 1 1 2 27)
        relationships [{:kind :edge.kind/calls :target "retry"}
                       {:kind :edge.kind/calls :target "http/get"}
                       {:kind :edge.kind/calls :target "retry"}]
        first (document/build lateon symbol file source relationships)
        second (document/build lateon symbol file source (reverse relationships))
        text (get-in first [:chunks 0 :text])]
    (is (= first second))
    (is (str/includes? text "Language: clojure"))
    (is (str/includes? text "Qualified name: sample/fetch"))
    (is (str/includes? text "Calls: http/get, retry"))
    (is (str/includes? text source))
    (is (= (:document-hash first)
           (get-in first [:chunks 0 :document-hash])))))

(deftest model-identity-changes-the-document-hash-and-format-drift-is-rejected
  (let [source "(defn a [] 1)"
        file (file "src/a.clj" source :language/clojure)
        symbol (symbol-entity file "symbol:a" "a" 1 1 1 14)
        base (document/build lateon symbol file source [])
        changed-model (document/build (assoc lateon :model-revision
                                             (apply str (repeat 40 "a")))
                                      symbol file source [])]
    (is (not= (:document-hash base) (:document-hash changed-model)))
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo #"document version is incompatible"
         (document/build (update lateon :document-version inc)
                         symbol file source [])))))

(deftest indexability-is-explicit-in-format-three
  (is (true? (document/indexable-symbol?
              3 {:symbol/kind :symbol.kind/function
                 :symbol/indexable? true})))
  (is (false? (document/indexable-symbol?
               3 {:symbol/kind :symbol.kind/function
                  :symbol/indexable? false})))
  (is (false? (document/indexable-symbol?
               3 {:symbol/kind :symbol.kind/function})))
  (is (true? (document/indexable-symbol?
              2 {:symbol/kind :symbol.kind/function})))
  (is (false? (document/indexable-symbol?
               2 {:symbol/kind :symbol.kind/namespace}))))

(deftest canonical-documents-deduplicate-or-reject-by-symbol-identity
  (let [document {:symbol-id "symbol:a"
                  :file-id "file:src/a.clj"
                  :document-hash "sha256:a"
                  :chunks []}]
    (is (= [document]
           (document/canonical-documents [document document])))
    (let [error
          (try
            (document/canonical-documents
             [document (assoc document :document-hash "sha256:b")])
            nil
            (catch clojure.lang.ExceptionInfo error error))]
      (is (= :semantic/document-conflict (:type (ex-data error))))
      (is (= "symbol:a" (:symbol-id (ex-data error)))))))

(deftest oversized-symbols-become-overlapping-bounded-chunks
  (let [lines (map #(str "  (println \"line-" % "\")\n") (range 30))
        source (str "(defn verbose []\n" (apply str lines) ")")
        file (file "src/verbose.clj" source :language/clojure)
        symbol (symbol-entity file "symbol:verbose" "verbose"
                              1 1 32 2)
        settings (assoc lateon :max-document-bytes 300
                        :chunk-overlap-lines 2)
        built (document/build settings symbol file source [])
        chunks (:chunks built)]
    (is (< 1 (count chunks)))
    (is (every? #(<= (count (.getBytes ^String (:text %)
                                      java.nio.charset.StandardCharsets/UTF_8))
                     (:max-document-bytes settings))
                chunks))
    (is (= (count chunks) (:chunk-count (first chunks))))
    (is (str/includes? (:text (second chunks)) "Chunk: 2/"))))

(deftest oversized-relationship-metadata-is-truncated-deterministically
  (let [source "(defn hub [] :ok)"
        file-entity (file "src/hub.clj" source :language/clojure)
        symbol (symbol-entity file-entity "symbol:hub" "hub" 1 1 1 18)
        relationships (mapv (fn [index]
                              {:kind :edge.kind/calls
                               :target (str "sample.target/operation-" index)})
                            (range 300))
        first (document/build lateon symbol file-entity source relationships)
        second (document/build lateon symbol file-entity source
                               (reverse relationships))
        texts (mapv :text (:chunks first))
        moderate (document/build lateon symbol file-entity source
                                 (subvec relationships 0 100))
        large-source (str "(defn hub []\n"
                          (apply str (map #(str "  (println " % ")\n")
                                          (range 250)))
                          ")")
        large-file (file "src/large-hub.clj" large-source
                         :language/clojure)
        large-symbol
        (assoc (symbol-entity large-file "symbol:large-hub" "large-hub"
                              1 1 252 2)
               :source/start-byte 0
               :source/end-byte
               (count (.getBytes large-source
                                 java.nio.charset.StandardCharsets/UTF_8)))
        large (document/build lateon large-symbol large-file
                              large-source relationships)]
    (is (= first second))
    (is (some #(str/includes? % "Metadata: [truncated]") texts))
    (is (not (str/includes? (get-in moderate [:chunks 0 :text])
                            "Metadata: [truncated]")))
    (is (str/includes? (get-in moderate [:chunks 0 :text])
                       "sample.target/operation-99"))
    (is (some #(str/includes? % source) texts))
    (is (every? #(<= (count (.getBytes ^String %
                                      java.nio.charset.StandardCharsets/UTF_8))
                     (:max-document-bytes lateon))
                texts))
    (is (<= (count (:chunks large)) 3))))

(deftest build-file-verifies-source-hash-and-skips-synthetic-modules
  (let [root (Files/createTempDirectory
              "llm-context-semantic-document-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        source "(defn useful []\n  (println :ok))"
        path (.resolve root "src/app.clj")
        file (file "src/app.clj" source :language/clojure)
        function (symbol-entity file "symbol:useful" "useful" 1 1 2 17)
        module (assoc (symbol-entity file "symbol:module" "app" 1 1 2 17)
                      :symbol/kind :symbol.kind/module
                      :symbol/scope :scope/module
                      :symbol/role :role/module
                      :symbol/indexable? false)]
    (Files/createDirectories (.getParent path)
                             (make-array java.nio.file.attribute.FileAttribute 0))
    (spit (str path) source)
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file [module function])
      (let [result (document/build-file graph project lateon (:file/id file))]
        (is (= :ready (:status result)))
        (is (= ["symbol:useful"] (mapv :symbol-id (:documents result)))))
      (is (db-support/completes-while-monitor-held?
           graph #(document/build-file graph project lateon (:file/id file))
           2000))
      (spit (str path) "(defn changed [] :new)")
      (let [result (document/build-file graph project lateon (:file/id file))]
        (is (= :source-changed (:status result)))
        (is (empty? (:documents result)))))))

(deftest build-file-reports-deleted-files
  (let [project (fixture/temp-project)]
    (store/with-store [graph project (config/defaults)]
      (is (= {:status :deleted :file-id "file:missing"
              :documents [] :diagnostics []}
             (document/build-file graph project lateon "file:missing"))))))

(defn document-build-operation-counts [symbol-count]
  (let [root (Files/createTempDirectory
              "llm-context-document-cardinality-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        lines (mapv #(str "(defn item-" % " [] " % ")")
                    (range symbol-count))
        source (str/join "\n" lines)
        path (.resolve root "src/cardinality.clj")
        file (file "src/cardinality.clj" source :language/clojure)
        symbols
        (mapv (fn [index line]
                (symbol-entity file (str "symbol:item-" index)
                               (str "item-" index) (inc index) 1
                               (inc index) (inc (count line))))
              (range symbol-count) lines)]
    (Files/createDirectories (.getParent path)
                             (make-array java.nio.file.attribute.FileAttribute 0))
    (spit (str path) source)
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file symbols)
      (store/write-graph-metadata!
       graph {:analyzer-name "fixture" :analyzer-version "1"
              :janet-catalog-version "1" :semantic-document-version 5
              :semantic-index-name "fixture"})
      (:counts
       (db-support/with-operation-counts
         (document/build-file graph project lateon (:file/id file)))))))

(deftest aggregate-evidence-is-labelled-in-semantic-document-text
  (let [source "(def providers #{:rail :road})"
        file (file "src/providers.clj" source :language/clojure)
        symbol (assoc (symbol-entity file "symbol:providers" "providers"
                                     1 1 1 (inc (count source)))
                      :symbol/kind :symbol.kind/variable
                      :symbol/doc "All built-in providers")
        aggregate {:id "aggregate:providers"
                   :kind :aggregate.kind/literal-set
                   :completeness :complete-static
                   :member-count 2 :member-kind :keyword
                   :members [{:ordinal 0 :value ":rail" :evidence :literal}
                             {:ordinal 1 :value ":road" :evidence :literal}]}
        built (document/build lateon symbol file source [] [aggregate])
        text (get-in built [:chunks 0 :text])]
    (is (str/includes? text "Aggregate kind: literal-set"))
    (is (str/includes? text "Aggregate completeness: complete-static"))
    (is (str/includes? text "Aggregate members: :rail, :road"))))

(deftest file-document-build-has-constant-database-cardinality
  (let [small (document-build-operation-counts 10)
        large (document-build-operation-counts 200)]
    (is (= small large))
    (is (= 9 (:query large)))
    (is (= 1 (:pull large)))
    (is (= 1 (:pull-many large)))
    (is (zero? (:transact large)))))

(deftest build-file-uses-the-same-replacement-decoding-as-analysis
  (let [root (Files/createTempDirectory
              "llm-context-malformed-document-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        path (.resolve root "src/app.clj")
        bytes (byte-array
               (concat (.getBytes "(defn useful [] \""
                                  java.nio.charset.StandardCharsets/UTF_8)
                       [(unchecked-byte 0xc4)]
                       (.getBytes "\")"
                                  java.nio.charset.StandardCharsets/UTF_8)))
        source "(defn useful [] \"\uFFFD\")"
        file (file "src/app.clj" source :language/clojure)
        function (symbol-entity file "symbol:useful" "useful" 1 1 1 20)]
    (Files/createDirectories (.getParent path)
                             (make-array java.nio.file.attribute.FileAttribute 0))
    (Files/write path bytes (make-array java.nio.file.OpenOption 0))
    (store/with-store [graph project (config/defaults)]
      (store/replace-file! graph file [function])
      (let [result (document/build-file graph project lateon (:file/id file))]
        (is (= :ready (:status result)))
        (is (= 1 (count (:documents result))))
        (is (str/includes? (get-in result [:documents 0 :chunks 0 :text])
                           "\uFFFD"))))))

(deftest enriched-document-headers-and-overlay-base-hash-parity
  (let [root (Files/createTempDirectory
              "llm-context-enriched-doc-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        long-doc (str "Transport\n  layer   " (apply str (repeat 260 "x")))
        target-src "(ns app.core)\n(defn target-fn [] (helper) (wrap))\n(defn helper [] 1)\n(defmacro wrap [] 2)\n"
        prod-src "(ns app.caller)\n(defn caller-1 [] :ok)\n"
        test-src "(ns app.caller-test)\n(defn test-caller [] :ok)\n"
        target-file (file "src/app/core.clj" target-src :language/clojure)
        prod-file (file "src/app/caller.clj" prod-src :language/clojure)
        test-file (file "test/app/caller_test.clj" test-src :language/clojure)
        _ (doseq [[rel txt] [[(:file/path target-file) target-src]
                             [(:file/path prod-file) prod-src]
                             [(:file/path test-file) test-src]]
                  :let [p (.resolve root ^String rel)]]
            (Files/createDirectories (.getParent p)
                                     (make-array java.nio.file.attribute.FileAttribute 0))
            (spit (str p) txt))
        ns-sym (assoc (symbol-entity target-file "symbol:ns" "app.core" 1 1 1 14)
                      :symbol/qualified-name "app.core"
                      :symbol/kind :symbol.kind/namespace
                      :symbol/scope :scope/namespace
                      :symbol/role :role/namespace
                      :symbol/doc long-doc
                      :symbol/indexable? true)
        target-sym (symbol-entity target-file "symbol:target" "target-fn" 2 1 2 39)
        helper-sym (assoc (symbol-entity target-file "symbol:helper" "helper" 3 1 3 18)
                          :symbol/qualified-name "app.core/helper")
        macro-sym (assoc (symbol-entity target-file "symbol:wrap" "wrap" 4 1 4 21)
                         :symbol/qualified-name "app.core/wrap"
                         :symbol/kind :symbol.kind/macro
                         :symbol/role :role/macro)
        prod-callers (mapv (fn [i]
                             (assoc (symbol-entity prod-file (format "symbol:p%02d" i)
                                                   (format "caller-%02d" i) 2 1 2 22)
                                    :symbol/qualified-name (format "app.caller/caller-%02d" i)))
                           (range 10))
        test-caller (assoc (symbol-entity test-file "symbol:t0" "test-caller" 2 1 2 25)
                           :symbol/qualified-name "app.caller-test/test-caller")
        target-edges [{:entity/type :entity.type/edge
                       :edge/id "edge:out-1"
                       :edge/kind :edge.kind/calls
                       :edge/from "symbol:target"
                       :edge/to "symbol:helper"
                       :edge/target-text "helper"
                       :edge/resolution :resolution/exact
                       :edge/confidence 1.0
                       :edge/evidence :test}
                      {:entity/type :entity.type/edge
                       :edge/id "edge:out-2"
                       :edge/kind :edge.kind/macro-invokes
                       :edge/from "symbol:target"
                       :edge/to "symbol:wrap"
                       :edge/target-text "wrap"
                       :edge/resolution :resolution/exact
                       :edge/confidence 1.0
                       :edge/evidence :test}]
        target-effects [{:entity/type :entity.type/effect
                         :effect/id "effect:1"
                         :effect/kind :effect.kind/network
                         :effect/symbol "symbol:target"
                         :effect/detail "http"
                         :effect/confidence 1.0
                         :source/start-line 2}
                        {:entity/type :entity.type/effect
                         :effect/id "effect:2"
                         :effect/kind :effect.kind/logging
                         :effect/symbol "symbol:target"
                         :effect/detail "log"
                         :effect/confidence 1.0
                         :source/start-line 2}]
        prod-edges (mapv (fn [i]
                           {:entity/type :entity.type/edge
                            :edge/id (format "edge:in-%02d" i)
                            :edge/kind (if (odd? i) :edge.kind/macro-invokes :edge.kind/calls)
                            :edge/from (format "symbol:p%02d" i)
                            :edge/to "symbol:target"
                            :edge/target-text "app.core/target-fn"
                            :edge/resolution :resolution/exact
                            :edge/confidence 1.0
                            :edge/evidence :test})
                         (range 10))
        test-edge {:entity/type :entity.type/edge
                   :edge/id "edge:in-test"
                   :edge/kind :edge.kind/calls
                   :edge/from "symbol:t0"
                   :edge/to "symbol:target"
                   :edge/target-text "app.core/target-fn"
                   :edge/resolution :resolution/exact
                   :edge/confidence 1.0
                   :edge/evidence :test}
        settings (config/defaults)]
    (store/with-store [graph project settings]
      (store/replace-file! graph target-file
                           (concat [ns-sym target-sym helper-sym macro-sym]
                                   target-edges target-effects))
      (store/replace-file! graph prod-file (concat prod-callers prod-edges))
      (store/replace-file! graph test-file [test-caller test-edge])
      (let [built (document/build-file graph project lateon (:file/id target-file))
            by-sid (into {} (map (juxt :symbol-id identity)) (:documents built))
            target-text (get-in by-sid ["symbol:target" :chunks 0 :text])
            ns-text (get-in by-sid ["symbol:ns" :chunks 0 :text])
            overlay-data {:version overlay/overlay-version
                          :tombstone-paths #{(:file/path target-file)}
                          :tombstone-file-ids #{(:file/id target-file)}
                          :tombstone-symbol-ids #{"symbol:ns" "symbol:target" "symbol:helper" "symbol:wrap"}
                          :removed-symbol-ids #{}
                          :suppressed-reference-ids #{}
                          :tombstoned-base-counts {}
                          :files {(:file/path target-file) target-file}
                          :entities (vec (concat [ns-sym target-sym helper-sym macro-sym]
                                                 target-edges target-effects))}
            ov (#'overlay/index-overlay (store/database graph) overlay-data root)
            ov-docs (overlay-semantic/build-overlay-documents graph ov settings)
            ov-by-sid (into {} (map (juxt :symbol-id identity)) ov-docs)]
        (is (str/includes? target-text "Module documentation: Transport layer "))
        (is (str/includes? target-text "..."))
        (is (not (str/includes? ns-text "Module documentation:")))
        (is (str/includes? target-text "Calls: app.core/helper, app.core/wrap"))
        (is (str/includes? target-text
                           (str "Called by: "
                                (str/join ", " (map #(format "app.caller/caller-%02d" %) (range 8))))))
        (is (not (str/includes? target-text "caller-08")))
        (is (not (str/includes? target-text "test-caller")))
        (is (str/includes? target-text "Effects: logging, network"))
        (is (= (into {} (map (fn [[k v]] [k (:document-hash v)])) by-sid)
               (into {} (map (fn [[k v]] [k (:document-hash v)])) ov-by-sid)))))))

(deftest semantic-delta-cache-invalidates-when-base-watermark-advances
  (let [root (Files/createTempDirectory
              "llm-context-delta-wm-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        project (project/context (str root))
        src "(ns app.core)\n(defn keep-fn [] 1)\n(defn edit-fn [] 2)\n"
        f (file "src/app/core.clj" src :language/clojure)
        p (.resolve root ^String (:file/path f))
        _ (Files/createDirectories (.getParent p)
                                   (make-array java.nio.file.attribute.FileAttribute 0))
        _ (spit (str p) src)
        ns-sym (assoc (symbol-entity f "symbol:ns" "app.core" 1 1 1 14)
                      :symbol/qualified-name "app.core"
                      :symbol/kind :symbol.kind/namespace
                      :symbol/scope :scope/namespace
                      :symbol/role :role/namespace)
        keep-sym (assoc (symbol-entity f "symbol:keep" "keep-fn" 2 1 2 20)
                        :symbol/qualified-name "app.core/keep-fn")
        edit-sym (assoc (symbol-entity f "symbol:edit" "edit-fn" 3 1 3 20)
                        :symbol/qualified-name "app.core/edit-fn")
        settings (config/defaults)]
    (store/with-store [graph project settings]
      (store/replace-file! graph f [ns-sym keep-sym edit-sym])
      (let [built (document/build-file graph project lateon (:file/id f))
            by-sid (into {} (map (juxt :symbol-id identity)) (:documents built))
            keep-doc (get by-sid "symbol:keep")
            overlay-data {:version overlay/overlay-version
                          :tombstone-paths #{(:file/path f)}
                          :tombstone-file-ids #{(:file/id f)}
                          :tombstone-symbol-ids #{"symbol:ns" "symbol:keep" "symbol:edit"}
                          :removed-symbol-ids #{}
                          :suppressed-reference-ids #{}
                          :tombstoned-base-counts {}
                          :files {(:file/path f) f}
                          :entities [ns-sym keep-sym edit-sym]}
            ov (#'overlay/index-overlay (store/database graph) overlay-data root)
            before (overlay-semantic/semantic-delta graph ov settings)]
        (is (= 0 (:reused-count before)))
        (is (= 3 (:delta-doc-count before)))
        (semantic-state/put-indexed!
         graph
         {:provider reconcile/provider
          :symbol-id "symbol:keep"
          :file-id (:file/id f)
          :document-hash (:document-hash keep-doc)
          :model-revision (:model-revision keep-doc)
          :document-version (:document-version keep-doc)
          :chunk-count (count (:chunks keep-doc))
          :updated-at 123456})
        (semantic-state/record-watermark!
         graph
         {:provider reconcile/provider
          :state :ready
          :last-success-at 123456
          :graph-revision (document/graph-revision (store/database graph))
          :index-generation 1})
        (let [after (overlay-semantic/semantic-delta graph ov settings)
              cached (overlay-semantic/semantic-delta graph ov settings)]
          (is (= 1 (:reused-count after)))
          (is (= 2 (:delta-doc-count after)))
          (is (identical? after cached)))))))

(deftest compact-tail-header-drops-verbose-metadata-on-continuation-chunks
  (let [lines (map #(str "  (step-" % " x \"payload-" % "\")\n") (range 28))
        source (str "(defn pipeline [x]\n" (apply str lines) "  x)")
        f (file "src/pipeline.clj" source :language/clojure)
        sym (assoc (symbol-entity f "symbol:pipeline" "pipeline" 1 1 30 5)
                   :symbol/doc "Long pipeline documentation explaining orchestration details."
                   :symbol/qualified-name "sample/pipeline")
        rels [{:kind :edge.kind/calls :target "sample/validate-input"}
              {:kind :edge.kind/calls :target "sample/emit-output"}]
        settings (assoc lateon :max-document-bytes 500 :chunk-overlap-lines 1)
        built (document/build settings sym f source rels []
                              {:called-by ["sample/api-entry"]
                               :effects ["io/write"]})
        chunks (:chunks built)
        c0 (:text (first chunks))
        c1 (:text (second chunks))
        body-of (fn [chunk-text]
                  (second (str/split chunk-text #"\n\nSource:\n" 2)))]
    (is (< 1 (count chunks)))
    (is (every? #(<= (count (.getBytes ^String (:text %)
                                      java.nio.charset.StandardCharsets/UTF_8))
                     (:max-document-bytes settings))
                chunks))
    (is (str/includes? c0 "Documentation: Long pipeline"))
    (is (str/includes? c0 "Calls: sample/emit-output, sample/validate-input"))
    (is (str/includes? c0 "Called by: sample/api-entry"))
    (is (not (str/includes? c1 "Documentation:")))
    (is (not (str/includes? c1 "Calls:")))
    (is (not (str/includes? c1 "Called by:")))
    (is (str/includes? c1 "Qualified name: sample/pipeline"))
    (is (str/includes? c1 "Chunk: 2/"))
    (is (> (count (body-of c1)) (count (body-of c0))))))

(deftest thin-dispatcher-callee-summaries-respect-size-kind-and-limit
  (let [short-src "(defn dispatch [x]\n  (helper x))"
        short-file (file "src/dispatch.clj" short-src :language/clojure)
        short-sym (assoc (symbol-entity short-file "symbol:dispatch" "dispatch" 1 1 2 14)
                         :symbol/qualified-name "sample/dispatch")
        doc-sym (assoc short-sym
                       :symbol/id "symbol:doc-dispatch"
                       :symbol/doc "Documented wrapper around helper.")
        long-lines (mapv #(str "  (step-" % " x)") (range 12))
        long-src (str "(defn monolithic [x]\n" (str/join "\n" long-lines) "\n  x)")
        long-file (file "src/mono.clj" long-src :language/clojure)
        long-sym (assoc (symbol-entity long-file "symbol:mono" "monolithic" 1 1 14 5)
                        :symbol/qualified-name "sample/monolithic")
        ns-sym (assoc (symbol-entity short-file "symbol:ns" "sample" 1 1 2 14)
                      :symbol/kind :symbol.kind/namespace
                      :symbol/qualified-name "sample")
        summaries (mapv #(document/format-callee-summary
                         {:qualified-name (str "sample/fn-" %)
                          :doc (str "Step " % " utility handler.")})
                        (reverse (range 5)))
        short-doc (document/build lateon short-sym short-file short-src [] []
                                  {:callee-summaries summaries})
        doc-fn-doc (document/build lateon doc-sym short-file short-src [] []
                                   {:callee-summaries summaries})
        long-doc (document/build lateon long-sym long-file long-src [] []
                                 {:callee-summaries summaries})
        ns-doc (document/build lateon ns-sym short-file short-src [] []
                               {:callee-summaries summaries})
        short-text (get-in short-doc [:chunks 0 :text])
        doc-fn-text (get-in doc-fn-doc [:chunks 0 :text])
        long-text (get-in long-doc [:chunks 0 :text])
        ns-text (get-in ns-doc [:chunks 0 :text])]
    (is (true? (document/thin-dispatcher? short-sym short-src)))
    (is (false? (document/thin-dispatcher? doc-sym short-src)))
    (is (false? (document/thin-dispatcher? long-sym long-src)))
    (is (false? (document/thin-dispatcher? ns-sym short-src)))
    (is (nil? (document/format-callee-summary
               {:qualified-name "sample/sig-only" :doc "" :signature "[a b]"})))
    (is (nil? (document/format-callee-summary
               {:qualified-name "sample/tiny-doc" :doc "Too short." :signature "[a]"})))
    (is (str/includes? short-text "Callee summaries:\n"))
    (is (str/includes? short-text "sample/fn-0: Step 0 utility handler."))
    (is (str/includes? short-text "sample/fn-2: Step 2 utility handler."))
    (is (not (str/includes? short-text "sample/fn-3")))
    (is (not (str/includes? doc-fn-text "Callee summaries:")))
    (is (not (str/includes? long-text "Callee summaries:")))
    (is (not (str/includes? ns-text "Callee summaries:")))))
