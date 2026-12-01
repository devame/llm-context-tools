(ns llm-context.lexical-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [llm-context.lexical :as lexical]))

(deftest stem-strips-common-suffixes-conservatively
  (is (= {"dispatched" "dispatch" "statements" "statement" "copies" "copy"
          "running" "run" "matches" "match" "class" "class" "status" "status"
          "loop" "loop" "evaluated" "evaluat" "analysis" "analysis"}
         (into {} (map (juxt identity lexical/stem))
               ["dispatched" "statements" "copies" "running" "matches" "class"
                "status" "loop" "evaluated" "analysis"]))))

(deftest query-terms-drop-stop-words-and-split-identifiers
  (is (= ["statement" "dispatch"] (lexical/query-terms "where are statements dispatched")))
  (is (= ["dispatch" "eval" "statement"] (lexical/query-terms "dispatch-eval-statement")))
  (testing "all stop words falls back to the words themselves"
    (is (= ["where" "is" "it"] (lexical/query-terms "where is it")))))

(deftest fulltext-query-adds-only-missing-stems
  (is (= "statements dispatched statement dispatch"
         (lexical/fulltext-query "where are statements dispatched")))
  (is (= "WASM worker native server evaluation evaluat"
         (lexical/fulltext-query "production between the WASM worker and the native server for evaluation")))
  (is (= "dispatch-eval-statement"
         (lexical/fulltext-query "dispatch-eval-statement")))
  (is (= "dispatch_eval_statement dispatch-eval-statement"
         (lexical/fulltext-query "dispatch_eval_statement"))))

(deftest coverage-counts-word-prefix-matches
  (let [terms (lexical/query-terms "where are statements dispatched")]
    (is (= 1.0 (lexical/coverage terms ["dispatch-eval-statement"
                                        "x/statements/dispatch-eval-statement"])))
    (is (= 0.5 (lexical/coverage terms ["eval-if"
                                        "x/statements/eval-if"])))
    (is (= 0.0 (lexical/coverage [] ["anything"])))
    (is (= 1.0 (lexical/coverage
                (lexical/query-terms "DATE_COMMAND_RULES")
                ["normalize" "DATE_COMMAND_RULES"])))))

(deftest identifier-normalization-literals-idf-and-platform-collapse
  (is (= "dispatch-eval-statement" (lexical/normalize-identifier "Dispatch_Eval_Statement")))
  (is (some #{"my-ns/eval-if"} (lexical/identifier-variants "my_ns/eval_if")))
  (is (lexical/exact-identifier-match? "dispatch_eval_statement"
                                       {:id "symbol:1" :name "dispatch-eval-statement"
                                        :qualified-name "x/dispatch-eval-statement"}))
  (is (lexical/exact-literal-match? "find DATE_COMMAND_RULES rules"
                                    {:literals "DATE_COMMAND_RULES LOOP_LIMITS"}))
  (is (not (lexical/exact-literal-match? "rules" {:literals "DATE_COMMAND_RULES"})))
  (let [terms ["rare" "common"]
        pool [{:name "common-1"} {:name "common-2"} {:name "common-3"} {:name "rare-1"}]
        stats (lexical/build-corpus-stats pool)
        weights (lexical/corpus-idf stats terms)]
    (is (> (get weights "rare") (get weights "common")))
    (is (> (lexical/corpus-idf-coverage terms weights (lexical/symbol-field-tokens {:name "rare-only"}))
           (lexical/corpus-idf-coverage terms weights (lexical/symbol-field-tokens {:name "common-only"})))))
  (is (= [{:id "s:1" :qualified-name "a/b" :file "a.cljc" :platform :clj
           :platforms [:clj :cljs] :matched-by #{:fts :lateon}}]
         (lexical/collapse-platforms
          [{:id "s:1" :qualified-name "a/b" :file "a.cljc" :platform :clj :matched-by #{:fts}}
           {:id "s:2" :qualified-name "a/b" :file "a.cljc" :platform :cljs :matched-by #{:lateon}}])))
  (is (lexical/exact-literal-match? ":file-flow/target" {:literals ":file-flow/target"}))
  (is (lexical/exact-literal-match? "file-flow/target" {:literals ":file-flow/target"}))
  (is (= 2 (lexical/exact-literal-match-count
            ":date-command-rules"
            {:literals "DATE_COMMAND_RULES :date-command-rules"})))
  (is (= 1 (lexical/exact-literal-match-count
            ":date-command-rules"
            {:literals "DATE_COMMAND_RULES"})))
  (is (= 1 (lexical/exact-literal-match-count
            ":date-command-rules"
            {:literals ":date-command-rules"})))
  (is (= 0 (lexical/exact-literal-match-count
            "rules"
            {:literals "DATE_COMMAND_RULES :date-command-rules"})))
  (is (= [{:id "s:1" :qualified-name "a/b" :file "a.cljc" :platform :clj
           :platforms [:clj :cljs] :matched-by #{:fts :lateon}
           :literals "CPYF_RULE"}]
         (lexical/collapse-platforms
          [{:id "s:1" :qualified-name "a/b" :file "a.cljc" :platform :clj
            :matched-by #{:fts} :literals "CPYF_RULE"}
           {:id "s:2" :qualified-name "a/b" :file "a.cljc" :platform :cljs
            :matched-by #{:lateon}}]))))

(deftest code-domain-stemming-meta-downweighting-field-weights-and-shape-hints
  (is (= #{"pars"} (set (map lexical/stem ["parse" "parses" "parsed" "parsing" "parser" "parsers"]))))
  (is (= #{"evaluat"} (set (map lexical/stem ["evaluate" "evaluated" "evaluator" "evaluation"]))))
  (is (lexical/verbatim-literal-match? ":happy-path-mode" {:literals ":happy-path-mode"}))
  (is (not (lexical/verbatim-literal-match? ":happy-path-mode" {:literals "HAPPY_PATH_MODE"})))
  (is (= #{"overrid"} (set (map lexical/stem ["override" "overridden" "overriding"]))))
  (is (= #{"persist"} (set (map lexical/stem ["persist" "persisted" "persistence" "persistent"]))))
  (let [terms (lexical/query-terms "Which production parser helper evaluates records?")
        pool [{:name "record-eval"} {:name "other-fn"}]
        stats (lexical/build-corpus-stats pool)
        weights (lexical/corpus-idf stats terms)]
    (is (< (get weights "production") (get weights "pars")))
    (is (< (get weights "helper") (get weights "evaluat")))
    (let [meta-only ["production" "helper"]
          meta-stats (lexical/build-corpus-stats [{:name "alpha"}])
          meta-weights (lexical/corpus-idf meta-stats meta-only)]
      (is (= (get meta-weights "production") (get meta-weights "helper")))))
  (let [terms ["pars"]
        weights {"pars" 1.0}
        name-hit {:name "parse" :qualified-name "x/parse"}
        doc-hit {:name "handle" :qualified-name "x/handle" :doc "Parse records"}
        lit-hit {:name "other" :qualified-name "x/other" :literals ":parse-rule"}]
    (is (> (lexical/corpus-idf-coverage terms weights (lexical/symbol-field-tokens name-hit))
           (lexical/corpus-idf-coverage terms weights (lexical/symbol-field-tokens doc-hit))))
    (is (> (lexical/corpus-idf-coverage terms weights (lexical/symbol-field-tokens doc-hit))
           (lexical/corpus-idf-coverage terms weights (lexical/symbol-field-tokens lit-hit)))))
  (is (> (lexical/intent-shape-bonus "Which predicate decides whether file is claimed?" {:name "claimed?"}) 0.0))
  (is (> (lexical/intent-shape-bonus "Where is the record persisted to storage?" {:name "persist!"}) 0.0))
  (is (> (lexical/intent-shape-bonus "Convert an entity into a map" {:name "entity->map"}) 0.0))
  (let [five-lits {:literals ":a :b :c :d :dlyjob-loop-repeat"}
        many-lits {:literals (apply str (interpose " " (concat [":dlyjob-loop-repeat"]
                                                               (map #(str ":k" %) (range 38)))))}]
    (is (> (lexical/literal-specificity 1 five-lits)
           (lexical/literal-specificity 1 many-lits)))
    (is (= 0.0 (lexical/literal-specificity 0 five-lits)))
    (is (= 0.0 (lexical/literal-specificity 1 {:name "no-literals"})))))

(deftest corpus-stats-idf-bm25f-and-bigram-proximity
  (let [s1 {:id "s:1" :name "evaluate-request" :qualified-name "app.eval/evaluate-request"
            :file "src/app/eval.cljs" :doc "Route evaluation request."
            :body-terms "standalone wasm worker ensure ready api evaluate"}
        s2 {:id "s:2" :name "handle-generic" :qualified-name "app.misc/handle-generic"
            :file "src/app/misc.cljs"
            :doc (str "Choose generic handler " (str/join " " (repeat 15 "extra")))}
        bg (map (fn [i]
                  {:id (str "s:bg-" i) :name (str "choose-" i)
                   :qualified-name (str "app.ui/choose-" i)
                   :file "src/app/ui.cljs" :doc "Choose generic UI output option."})
                (range 20))
        corpus (into [s1 s2] bg)
        stats (lexical/build-corpus-stats corpus)
        ;; Verify incremental merge equals fresh rebuild
        ov-new (assoc s2 :doc "Updated standalone wasm router.")
        merged (lexical/merge-corpus-stats
                stats
                (lexical/build-corpus-stats [s2])
                (lexical/build-corpus-stats [ov-new]))
        fresh (lexical/build-corpus-stats (into [s1 ov-new] bg))
        terms (lexical/query-terms "choose standalone wasm evaluation")
        weights (lexical/corpus-idf stats terms)
        bm-s1 (lexical/bm25f-score terms stats weights (lexical/symbol-field-tokens s1))
        bm-s2 (lexical/bm25f-score terms stats weights (lexical/symbol-field-tokens s2))
        bigram-hit {:name "a" :qualified-name "x/a" :doc "WASM worker evaluator"}
        bigram-miss {:name "a" :qualified-name "x/a" :doc "worker handles generic foo bar WASM evaluator"}
        bterms (lexical/query-terms "WASM worker")
        bweights (lexical/corpus-idf stats bterms)]
    (is (= (:doc-count fresh) (:doc-count merged)))
    (is (= (:df fresh) (:df merged)))
    (is (> (get weights "wasm") (get weights "choos")))
    (is (> bm-s1 bm-s2))
    (is (> (lexical/bigram-bonus bterms bweights (lexical/symbol-field-tokens bigram-hit))
           (lexical/bigram-bonus bterms bweights (lexical/symbol-field-tokens bigram-miss))))
    (let [flat-terms ["date" "command" "rule"]
          flat-weights {"date" 1.0 "command" 1.0 "rule" 1.0}
          name-only {:name "date-command-rules" :qualified-name "x/date-command-rules"}
          lits-only {:name "normalize-cl-options" :qualified-name "y/normalize-cl-options"
                     :literals "DATE_COMMAND_RULES :date-command-rules"}]
      (is (= 1.0 (lexical/corpus-flat-coverage
                  flat-terms flat-weights (lexical/symbol-field-tokens name-only))))
      (is (= 1.0 (lexical/corpus-flat-coverage
                  flat-terms flat-weights (lexical/symbol-field-tokens lits-only)))))))

(deftest contrastive-query-splitting-guards-positive-clause-and-preserves-without
  (let [rather (lexical/split-contrastive-query
                "Where does evaluator execute step rather than merely parsing command text?")
        instead (lexical/split-contrastive-query
                 "persist batch record instead of dropping failed items")
        without-q (lexical/split-contrastive-query
                   "evaluate CL program without modifying host files")
        short-pos (lexical/split-contrastive-query
                   "evaluate instead of parsing")]
    (is (true? (:contrastive? rather)))
    (is (= "Where does evaluator execute step" (:positive rather)))
    (is (some #{"pars"} (:negative-terms rather)))
    (is (not-any? #{"pars"} (lexical/query-terms (:positive rather))))
    (is (not (str/includes? (lexical/fulltext-query
                             "Where does evaluator execute step rather than merely parsing command text?")
                            "parsing")))
    (is (true? (:contrastive? instead)))
    (is (some #{"drop"} (:negative-terms instead)))
    (is (false? (:contrastive? without-q)))
    (is (false? (:contrastive? short-pos)))))
