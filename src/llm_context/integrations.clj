(ns llm-context.integrations
  (:import [java.nio.file FileAlreadyExistsException Files OpenOption Path StandardOpenOption]))

(def guidance
  (str
   "# Using llm-context\n\n"
   "Prefer the persistent Datalevin semantic graph before grep/file scans. The global daemon auto-starts transparently, shares base indexes by repository ID, and isolates uncommitted edits via per-workspace delta overlays.\n\n"
   "- **Discover options:** run `llm-context <command> --help` or `llm-context query <subcommand> --help`.\n"
   "- **File outlines (before grepping `defn`):** run `llm-context query outline <file-or-suffix> [--kind function] --format compact` to list every indexed symbol in line order.\n"
   "- **Check indexed files:** run `llm-context query files [pattern] --format compact`.\n"
   "- **Exact/substring symbol lookup:** run `llm-context query find-symbol <name> --format compact --limit 20`.\n"
   "- **Hybrid semantic + FTS search:** run `llm-context query search \"<intent>\" --source-preference production --format compact --limit 10` (use `--source-preference test` for tests/fixtures).\n"
   "- **Natural-language context packet:** run `llm-context context --intent \"<question>\" --source-preference production --max-tokens 1200` (tight budgets down to 800 work) or `llm-context context <symbol-id> --depth 2 --max-tokens 2000`.\n"
   "- **Call graph & references:** use `llm-context query callers|callees|trace|unresolved --format compact`.\n"
   "- **If an intent query is weak:** rephrase into shorter keywords, or pivot to `query find-symbol` / `query outline` instead of abandoning the graph. Reserve `grep`/`rg` for non-indexed text (Markdown, CSS, logs, config prose).\n"
   "- **Manual base promotion:** run `llm-context analyze --promote-base` only to advance the shared base snapshot; `--local` opts out of the global daemon.\n"))

(def targets
  {:claude ".claude/skills/llm-context/SKILL.md"
   :codex ".agents/skills/llm-context/SKILL.md"
   :generic ".llm-context/AGENT.md"})

(defn install! [project target force?]
  (let [relative (get targets target)]
    (when-not relative
      (throw (ex-info (str "Unknown integration target: " (name target))
                      {:exit-code 2 :target target :supported (set (keys targets))})))
    (let [path (.resolve ^Path (:root project) ^String relative)]
      (when-let [parent (.getParent path)]
        (Files/createDirectories parent
                                 (make-array java.nio.file.attribute.FileAttribute 0)))
      (try
        (Files/writeString path guidance
                           (into-array OpenOption
                                       (if force?
                                         [StandardOpenOption/CREATE
                                          StandardOpenOption/TRUNCATE_EXISTING
                                          StandardOpenOption/WRITE]
                                         [StandardOpenOption/CREATE_NEW
                                          StandardOpenOption/WRITE])))
        path
        (catch FileAlreadyExistsException _
          (throw (ex-info (str "Integration already exists: " path
                               "; pass --force to replace it")
                          {:exit-code 2 :path (str path)})))))))
