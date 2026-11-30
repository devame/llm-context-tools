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
  (is (= "dispatch-eval-statement" (lexical/fulltext-query "dispatch-eval-statement"))))

(deftest coverage-counts-word-prefix-matches
  (let [terms (lexical/query-terms "where are statements dispatched")]
    (is (= 1.0 (lexical/symbol-coverage terms {:name "dispatch-eval-statement"
                                                :qualified-name "x/statements/dispatch-eval-statement"})))
    (is (= 0.5 (lexical/symbol-coverage terms {:name "eval-if"
                                                :qualified-name "x/statements/eval-if"})))
    (is (= 0.0 (lexical/symbol-coverage [] {:name "anything"})))))
