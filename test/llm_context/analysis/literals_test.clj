(ns llm-context.analysis.literals-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [llm-context.analysis.clj-kondo :as clj-kondo]
            [llm-context.analysis.clojure :as clojure-analysis]
            [llm-context.analysis.janet :as janet]
            [llm-context.analysis.literals :as literals]
            [llm-context.config :as config]
            [llm-context.model.schema :as schema]
            [llm-context.project :as project]
            [llm-context.semantic.document :as semantic-document])
  (:import [java.nio.file Files]))

(deftest extract-string-literals-filters-and-ignores-comments-regex-docs
  (let [src (str "(defn build-eval-vars [m]\n"
                 "  \"Docs mention SKIP_DOC_LITERAL only.\"\n"
                 "  ; \"SKIP_COMMENT_LITERAL\"\n"
                 "  (let [ch \\\" rx #\"SKIP_REGEX_LITERAL\"\n"
                 "        url \"https://example.com/IGNORED_URL\"]\n"
                 "    {:date (get m \"DATE_COMMAND_RULES\")\n"
                 "     :loop (get m \"LOOP_LIMITS\")\n"
                 "     :route \"api/v1/users\"\n"
                 "     :plain \"hello world\"\n"
                 "     :short \"ab\"}))")
        extracted (literals/extract-string-literals src "Docs mention SKIP_DOC_LITERAL only.")]
    (is (string? extracted))
    (is (= #{"DATE_COMMAND_RULES" "LOOP_LIMITS" "api/v1/users"}
           (set (str/split extracted #" "))))))

(deftest janet-extracts-docs-signatures-and-body-literals
  (let [root (Files/createTempDirectory
              "llm-context-janet-meta-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        path (.resolve root "state.janet")
        content (str "(defn normalize-cl-options\n"
                     "  [opts]\n"
                     "  \"Normalize CL evaluation options and date rule maps.\"\n"
                     "  (get opts \"DATE_COMMAND_RULES\"))\n\n"
                     "(defn pre-doc-fn\n"
                     "  \"Pre-param Janet docstring.\"\n"
                     "  [x &opt y]\n"
                     "  (+ x (or y 0)))\n\n"
                     "(defn constant-str [x]\n"
                     "  \"SINGLE_RETURN_LITERAL\")\n\n"
                     "(def loop-cfg\n"
                     "  \"Loop configuration defaults.\"\n"
                     "  {:key \"LOOP_LIMITS\"})\n")
        _ (spit (str path) content)
        file {:path path :relative-path "state.janet" :language :language/janet
              :content content
              :size (count (.getBytes content java.nio.charset.StandardCharsets/UTF_8))
              :modified-at 1}
        result (janet/analyze (project/context (str root)) [file])
        symbols (->> (:outputs result)
                     (mapcat :entities)
                     (filter #(= :entity.type/symbol (:entity/type %)))
                     (into {} (map (juxt :symbol/name identity))))]
    (testing "post-param Clojure-style docstring and body literal"
      (let [s (get symbols "normalize-cl-options")
            search-text (schema/symbol-search-text s)]
        (is (= "Normalize CL evaluation options and date rule maps." (:symbol/doc s)))
        (is (= "[opts]" (:symbol/signature s)))
        (is (= "[opts]" (:symbol/arglists s)))
        (is (= "DATE_COMMAND_RULES" (:symbol/literals s)))
        (is (str/includes? search-text "DATE_COMMAND_RULES"))
        (is (str/includes? search-text "Normalize CL evaluation options"))))
    (testing "pre-param Janet docstring and signature"
      (let [s (get symbols "pre-doc-fn")]
        (is (= "Pre-param Janet docstring." (:symbol/doc s)))
        (is (= "[x &opt y]" (:symbol/signature s)))))
    (testing "single-form body string returner is a literal, not a docstring"
      (let [s (get symbols "constant-str")]
        (is (nil? (:symbol/doc s)))
        (is (= "SINGLE_RETURN_LITERAL" (:symbol/literals s)))))
    (testing "def meta docstring and literal"
      (let [s (get symbols "loop-cfg")]
        (is (= "Loop configuration defaults." (:symbol/doc s)))
        (is (= "LOOP_LIMITS" (:symbol/literals s)))))
    (testing "module symbol does not duplicate body literals"
      (is (nil? (:symbol/literals (get symbols "state")))))))

(deftest clojure-materializes-literals-into-symbol-and-semantic-header
  (let [root (Files/createTempDirectory
              "llm-context-clj-lits-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        rel "src/sample/eval.cljs"
        path (.resolve root rel)
        _ (Files/createDirectories (.getParent path)
                                   (make-array java.nio.file.attribute.FileAttribute 0))
        source (str "(ns sample.eval)\n"
                    "(defn build-eval-initial-vars [env]\n"
                    "  \"Construct initial evaluator state.\"\n"
                    "  (get env \"DATE_COMMAND_RULES\"))\n")
        _ (spit (str path) source)
        files [{:path path :relative-path rel :language :language/clojurescript
                :content source
                :size (count (.getBytes source java.nio.charset.StandardCharsets/UTF_8))
                :modified-at 1}]
        entities (->> files
                      (clj-kondo/analyze! (project/context (str root)))
                      (clojure-analysis/materialize files)
                      (mapcat :entities))
        file-entity (first (filter #(= :entity.type/file (:entity/type %)) entities))
        fn-entity (first (filter #(= "sample.eval/build-eval-initial-vars"
                                     (:symbol/qualified-name %))
                                 entities))
        doc (semantic-document/build
             (get-in (config/defaults) [:semantic :lateon-code])
             fn-entity
             file-entity
             source
             [])]
    (is (= "DATE_COMMAND_RULES" (:symbol/literals fn-entity)))
    (is (str/includes? (schema/symbol-search-text fn-entity) "DATE_COMMAND_RULES"))
    (is (str/includes? (get-in doc [:chunks 0 :text]) "Literals: DATE_COMMAND_RULES"))))
