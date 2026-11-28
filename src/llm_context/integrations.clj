(ns llm-context.integrations
  (:import [java.nio.file FileAlreadyExistsException Files OpenOption Path StandardOpenOption]))

(def guidance
  "# Using llm-context\n\nUse the persistent Datalevin semantic graph before broad source exploration.\n\n1. Run `llm-context query search <intent>` or `llm-context context --intent \"<natural-language intent>\"` directly from any workspace or worktree — the global daemon auto-starts transparently, shares base indexes by repository ID, and isolates uncommitted/branch edits via per-workspace delta overlays.\n2. Find exact symbols with `llm-context query find-symbol <name>`.\n3. Inspect exact callers/callees and typed event/state topics with `llm-context query`.\n4. Inspect external, dynamic, ambiguous, and unresolved observations explicitly with `llm-context query unresolved`.\n5. Run `llm-context analyze --promote-base` only if you want to manually advance the shared base snapshot; `--local` opts out of the global daemon for isolated runs.\n6. Read referenced source locations when implementation detail is needed.\n")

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
