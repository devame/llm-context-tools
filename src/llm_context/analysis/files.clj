(ns llm-context.analysis.files
  (:require [clojure.string :as str]
            [llm-context.parser.provider :as parser]
            [llm-context.project :as project]
            [llm-context.source :as source])
  (:import [java.nio.charset StandardCharsets]
           [java.nio.file FileVisitResult Files LinkOption Path SimpleFileVisitor]
           [java.nio.file.attribute BasicFileAttributes]))

(def ^:private empty-links (make-array LinkOption 0))

(defn- prepare-excludes [excluded]
  (mapv (fn [prefix]
          (let [p (str/replace prefix #"[/\\]+$" "")]
            {:prefix p
             :slash (str p "/")
             :single? (not (str/includes? p "/"))}))
        excluded))

(defn- excluded? [relative-path prepared-excluded]
  (let [segments (delay (set (str/split relative-path #"/")))]
    (boolean
     (some (fn [{:keys [prefix slash single?]}]
             (or (= relative-path prefix)
                 (str/starts-with? relative-path slash)
                 (and single? (contains? @segments prefix))))
           prepared-excluded))))

(defn- walk-files
  "Walk one include root while pruning excluded directories before descent."
  [project ^Path include-root prepared-excluded]
  (let [found (transient [])
        visitor
        (proxy [SimpleFileVisitor] []
          (preVisitDirectory [^Path directory ^BasicFileAttributes _]
            (let [relative (project/relative-path project directory)]
              (if (and (not= directory include-root)
                       (excluded? relative prepared-excluded))
                FileVisitResult/SKIP_SUBTREE
                FileVisitResult/CONTINUE)))
          (visitFile [^Path file ^BasicFileAttributes attributes]
            (when (.isRegularFile attributes)
              (conj! found file))
            FileVisitResult/CONTINUE))]
    (Files/walkFileTree include-root visitor)
    (persistent! found)))

(defn- binary? [^bytes bytes]
  (let [n (min 8192 (alength bytes))]
    (loop [i 0]
      (if (< i n)
        (if (zero? (aget bytes i))
          true
          (recur (inc i)))
        false))))

(defn- git-files
  "Return tracked and non-ignored project files, or nil when Git is not
  available/applicable so discovery can fall back to the filesystem walk."
  [project]
  (let [^Path root (:root project)
        git-marker (.resolve root ".git")]
    (when (Files/exists git-marker empty-links)
      (try
        (let [process (-> (ProcessBuilder.
                           ^java.util.List
                           ["git" "-C" (:root-str project) "ls-files" "-z"
                            "--cached" "--others" "--exclude-standard"])
                          (.redirectErrorStream true)
                          .start)
              output (String. (.readAllBytes (.getInputStream process))
                              StandardCharsets/UTF_8)
              exit (.waitFor process)]
          (when (zero? exit)
            (->> (str/split output #"\u0000")
                 (remove str/blank?)
                 (mapv #(.normalize (.resolve root ^String %))))))
        (catch Throwable _ nil)))))

(defn- in-includes? [project path includes]
  (let [relative (project/relative-path project path)]
    (some (fn [include]
            (let [prefix (-> include
                             (str/replace #"^\./" "")
                             (str/replace #"[/\\]+$" ""))]
              (or (contains? #{"" "."} prefix)
                  (= relative prefix)
                  (str/starts-with? relative (str prefix "/")))))
          includes)))

(defn- read-source-entry [{:keys [^Path path relative language size]}]
  (let [bytes (Files/readAllBytes path)]
    (if (binary? bytes)
      {:diagnostic {:level :warning :kind :binary-file :file relative}}
      (let [{:keys [content malformed? malformed-offset]}
            (source/decode-utf8 bytes)]
        {:file {:path path
                :relative-path relative
                :language language
                :content content
                :size size
                :modified-at (.toMillis (Files/getLastModifiedTime path empty-links))}
         :diagnostic (when malformed?
                       {:level :warning
                        :kind :invalid-utf8
                        :file relative
                        :byte-offset malformed-offset
                        :message (str "Malformed UTF-8 was replaced with "
                                      "U+FFFD for deterministic analysis")})}))))

(defn discover
  "Discover supported source files without following symlinked directories.
  Return analyzable file inputs and explicit skip diagnostics."
  [project config supported-languages]
  (let [^Path root (:root project)
        includes (get-in config [:analysis :include])
        excludes (prepare-excludes (set (get-in config [:analysis :exclude])))
        max-bytes (get-in config [:analysis :max-file-bytes])
        include-paths (mapv (fn [include]
                              [include (.normalize (.resolve root ^String include))])
                            includes)
        missing (for [[include ^Path path] include-paths
                      :when (not (Files/exists path empty-links))]
                  {:level :warning :kind :missing-include :path include})
        repository-files (git-files project)
        candidates (->> (if (some? repository-files)
                          (filter #(in-includes? project % includes) repository-files)
                          (->> include-paths
                               (keep (fn [[_ ^Path path]]
                                       (when (Files/exists path empty-links)
                                         path)))
                               (mapcat #(walk-files project % excludes))))
                        distinct
                        (filter #(Files/isRegularFile ^Path % empty-links))
                        (sort-by str))
        pre-diags (transient (vec missing))
        readable (transient [])]
    (doseq [^Path path candidates
            :let [relative (project/relative-path project path)]
            :when (not (excluded? relative excludes))
            :let [language (parser/language-for-path relative)]
            :when (some? language)]
      (let [size (Files/size path)]
        (cond
          (not (contains? supported-languages language))
          (conj! pre-diags {:level :warning :kind :grammar-unavailable
                            :file relative :language language})

          (> size max-bytes)
          (conj! pre-diags {:level :warning :kind :file-too-large
                            :file relative :size size})

          :else
          (conj! readable {:path path :relative relative
                           :language language :size size}))))
    (let [to-read (persistent! readable)
          entries (if (> (count to-read) 32)
                    (vec (pmap read-source-entry to-read))
                    (mapv read-source-entry to-read))
          files-out (transient [])
          diags-out pre-diags]
      (doseq [{:keys [file diagnostic]} entries]
        (when file (conj! files-out file))
        (when diagnostic (conj! diags-out diagnostic)))
      {:files (persistent! files-out)
       :diagnostics (persistent! diags-out)})))

(defn candidate-inventory-stale?
  "Lightweight staleness check comparing discovered file paths, sizes, and
  modification timestamps against `expected-files`, re-reading bytes only when
  stat metadata changed or unexpected files exist."
  [project config supported-languages expected-files expected-diagnostics]
  (let [^Path root (:root project)
        includes (get-in config [:analysis :include])
        excludes (prepare-excludes (set (get-in config [:analysis :exclude])))
        max-bytes (get-in config [:analysis :max-file-bytes])
        include-paths (mapv (fn [include]
                              [include (.normalize (.resolve root ^String include))])
                            includes)
        repository-files (git-files project)
        candidates (->> (if (some? repository-files)
                          (filter #(in-includes? project % includes) repository-files)
                          (->> include-paths
                               (keep (fn [[_ ^Path path]]
                                       (when (Files/exists path empty-links)
                                         path)))
                               (mapcat #(walk-files project % excludes))))
                        distinct
                        (filter #(Files/isRegularFile ^Path % empty-links)))
        expected-by-path (into {} (map (juxt :relative-path identity)) expected-files)
        known-skipped (into #{}
                            (comp (filter #(contains? #{:binary-file :file-too-large :grammar-unavailable}
                                                      (:kind %)))
                                  (map :file))
                            expected-diagnostics)]
    (loop [rem candidates
           matched 0]
      (if-let [^Path path (first rem)]
        (let [relative (project/relative-path project path)]
          (if (excluded? relative excludes)
            (recur (next rem) matched)
            (let [language (parser/language-for-path relative)]
              (cond
                (nil? language)
                (recur (next rem) matched)

                (not (contains? supported-languages language))
                (if (contains? known-skipped relative)
                  (recur (next rem) matched)
                  true)

                :else
                (let [attrs (Files/readAttributes path BasicFileAttributes empty-links)
                      size (.size attrs)
                      mtime (.toMillis (.lastModifiedTime attrs))]
                  (cond
                    (> size max-bytes)
                    (if (contains? known-skipped relative)
                      (recur (next rem) matched)
                      true)

                    :else
                    (if-let [exp (get expected-by-path relative)]
                      (if (and (= size (:size exp))
                               (= mtime (:modified-at exp)))
                        (recur (next rem) (inc matched))
                        (let [bytes (Files/readAllBytes path)]
                          (if (binary? bytes)
                            true
                            (let [{:keys [content]} (source/decode-utf8 bytes)]
                              (if (= content (:content exp))
                                (recur (next rem) (inc matched))
                                true)))))
                      (if (contains? known-skipped relative)
                        (recur (next rem) matched)
                        true))))))))
        (not= matched (count expected-by-path))))))
