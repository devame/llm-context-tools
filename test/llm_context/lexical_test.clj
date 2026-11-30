(ns llm-context.lexical-test
  (:require [clojure.test :refer [deftest is testing]]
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
  (is (= "where are statements dispatched statement dispatch"
         (lexical/fulltext-query "where are statements dispatched")))
  (is (= "dispatch-eval-statement"
         (lexical/fulltext-query "dispatch-eval-statement")))
  (is (= "dispatch_eval_statement dispatch-eval-statement"
         (lexical/fulltext-query "dispatch_eval_statement"))))

(deftest coverage-counts-word-prefix-matches
  (let [terms (lexical/query-terms "where are statements dispatched")]
    (is (= 1.0 (lexical/symbol-coverage terms {:name "dispatch-eval-statement"
                                                :qualified-name "x/statements/dispatch-eval-statement"})))
    (is (= 0.5 (lexical/symbol-coverage terms {:name "eval-if"
                                                :qualified-name "x/statements/eval-if"})))
    (is (= 0.0 (lexical/symbol-coverage [] {:name "anything"})))
    (is (= 1.0 (lexical/symbol-coverage
                (lexical/query-terms "DATE_COMMAND_RULES")
                {:name "normalize" :literals "DATE_COMMAND_RULES"})))))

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
        weights (lexical/term-idf-weights terms pool)]
    (is (> (get weights "rare") (get weights "common")))
    (is (> (lexical/weighted-coverage terms weights {:name "rare-only"})
           (lexical/weighted-coverage terms weights {:name "common-only"}))))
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
        weights (lexical/term-idf-weights terms pool)]
    (is (< (get weights "production") (get weights "pars")))
    (is (< (get weights "helper") (get weights "evaluat")))
    (let [meta-only ["production" "helper"]
          meta-weights (lexical/term-idf-weights meta-only [{:name "alpha"}])]
      (is (= (get meta-weights "production") (get meta-weights "helper")))))
  (let [terms ["pars"]
        weights {"pars" 1.0}
        name-hit {:name "parse" :qualified-name "x/parse"}
        doc-hit {:name "handle" :qualified-name "x/handle" :doc "Parse records"}
        lit-hit {:name "other" :qualified-name "x/other" :literals ":parse-rule"}]
    (is (> (lexical/field-weighted-coverage terms weights name-hit)
           (lexical/field-weighted-coverage terms weights doc-hit)))
    (is (> (lexical/field-weighted-coverage terms weights doc-hit)
           (lexical/field-weighted-coverage terms weights lit-hit))))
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
