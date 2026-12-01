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
        (is (str/includes? (or (:symbol/body-terms s) "") "rules"))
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
    (is (str/includes? (or (:symbol/body-terms fn-entity) "") "command"))
    (is (str/includes? (schema/symbol-search-text fn-entity) "DATE_COMMAND_RULES"))
    (is (str/includes? (get-in doc [:chunks 0 :text]) "Literals: DATE_COMMAND_RULES"))))

(deftest extract-literals-keywords-filtering-and-priority
  (let [filler (str/join " " (map #(format "\"compound-item-%02d\"" %) (range 70)))
        src (str "(defn handle-flow [m]\n"
                 "  \"Docstring :doc/ignored SKIP_DOC.\"\n"
                 "  ; :comment/ignored \"SKIP_COMMENT\"\n"
                 "  (let [rx #\":regex/ignored \\\"SKIP_REGEX\\\"\"\n"
                 "        ch \\\" kw-ch \\:]\n"
                 "    {:generic [:id :type :else :name :ok :error]\n"
                 "     :compound :happy-path-mode\n"
                 "     :items [" filler "]\n"
                 "     :target :file-flow/target\n"
                 "     :sym :entity.type/symbol\n"
                 "     :key (get m \"UPPER_SNAKE_KEY\")}))")
        extracted (literals/extract-literals src "Docstring :doc/ignored SKIP_DOC.")
        tokens (set (str/split extracted #" "))]
    (is (string? extracted))
    (is (<= (count tokens) 64))
    (is (contains? tokens "UPPER_SNAKE_KEY"))
    (is (contains? tokens ":file-flow/target"))
    (is (contains? tokens ":entity.type/symbol"))
    (is (not (contains? tokens ":id")))
    (is (not (contains? tokens ":type")))
    (is (not (contains? tokens ":else")))
    (is (not (contains? tokens ":doc/ignored")))
    (is (not (contains? tokens "SKIP_DOC")))
    (is (not (contains? tokens ":comment/ignored")))
    (is (not (contains? tokens "SKIP_COMMENT")))
    (is (not (contains? tokens ":regex/ignored")))
    (is (not (contains? tokens "SKIP_REGEX")))))

(deftest janet-extracts-long-strings-buffers-and-distinctive-keywords
  (let [root (Files/createTempDirectory
              "llm-context-janet-lits-"
              (make-array java.nio.file.attribute.FileAttribute 0))
        path (.resolve root "lits.janet")
        content (str "(def sql-query ``CPYF_TARGET_QUERY``)\n\n"
                     "(def buf-val @\"BUFFER_MODE_KEY\")\n\n"
                     "(def long-buf @``LONG_BUFFER_RULES``)\n\n"
                     "(defn dispatch-rule [opts]\n"
                     "  (if (= (get opts :happy-path-mode) :date-command-rules)\n"
                     "    :ok\n"
                     "    :id))\n")
        _ (spit (str path) content)
        file {:path path :relative-path "lits.janet" :language :language/janet
              :content content
              :size (count (.getBytes content java.nio.charset.StandardCharsets/UTF_8))
              :modified-at 1}
        result (janet/analyze (project/context (str root)) [file])
        symbols (->> (:outputs result)
                     (mapcat :entities)
                     (filter #(= :entity.type/symbol (:entity/type %)))
                     (into {} (map (juxt :symbol/name identity))))]
    (is (= "CPYF_TARGET_QUERY" (get-in symbols ["sql-query" :symbol/literals])))
    (is (= "BUFFER_MODE_KEY" (get-in symbols ["buf-val" :symbol/literals])))
    (is (= "LONG_BUFFER_RULES" (get-in symbols ["long-buf" :symbol/literals])))
    (let [lits (get-in symbols ["dispatch-rule" :symbol/literals])
          toks (set (str/split (or lits "") #" "))]
      (is (contains? toks ":happy-path-mode"))
      (is (contains? toks ":date-command-rules"))
      (is (not (contains? toks ":ok")))
      (is (not (contains? toks ":id"))))))

(deftest extract-body-terms-captures-callees-comments-and-respects-bounds
  (let [filler (str/join " " (map #(format "domain-token-%02d" %) (range 80)))
        src (str "(defn evaluate-request [input final-vars]\n"
                 "  \"Skip DOC_UNIQUE_WORD from body extraction.\"\n"
                 "  ; Route between standalone WASM worker and native HTTP server\n"
                 "  (let [unused #\"REGEX_SKIP_WORD\" ch \\\" ]\n"
                 "    (when (standalone-wasm? input)\n"
                 "      (repeat-tag repeat-tag repeat-tag repeat-tag repeat-tag)\n"
                 "      (worker/evaluate input final-vars)\n"
                 "      (api/evaluate input " filler "))))")
        extracted (literals/extract-body-terms
                   src "Skip DOC_UNIQUE_WORD from body extraction.")
        toks (str/split (or extracted "") #" ")
        freqs (frequencies toks)]
    (is (string? extracted))
    (is (<= (count toks) 64))
    (is (<= (get freqs "repeat" 0) 3))
    (is (not (some #{"DOC" "UNIQUE" "doc" "unique" "REGEX" "regex"
                     "defn" "let" "when" "with" "and"} toks)))
    (is (some #{"standalone"} toks))
    (is (some #{"wasm"} toks))
    (is (< (.indexOf toks "standalone") (.indexOf toks "wasm")))
    (is (some #{"native"} toks))
    (is (some #{"worker"} toks))))
