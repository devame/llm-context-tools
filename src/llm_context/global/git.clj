(ns llm-context.global.git
  "Offline Git metadata, canonical repo-id resolution, base selection, and delta computation."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [llm-context.analysis.full :as full]
            [llm-context.global.paths :as paths]
            [llm-context.model.ids :as ids]
            [llm-context.parser.provider :as parser]
            [llm-context.project :as project])
  (:import [java.io BufferedInputStream ByteArrayOutputStream InputStream]
           [java.net URI]
           [java.nio.charset StandardCharsets]
           [java.nio.file FileSystems FileVisitResult Files LinkOption Path Paths SimpleFileVisitor
            StandardWatchEventKinds WatchKey WatchService]
           [java.nio.file.attribute BasicFileAttributes]
           [java.security MessageDigest]
           [java.util.concurrent ConcurrentHashMap TimeUnit]
           [java.util.concurrent.atomic AtomicLong]
           [java.util.zip ZipEntry ZipInputStream]))

(def ^:private git-timeout-seconds 30)
(def ^:private racy-mtime-window-ms 1500)
(def ^:private empty-links (make-array LinkOption 0))
(def ^:private ^ConcurrentHashMap git-dir-cache (ConcurrentHashMap.))
(def ^:private ^ConcurrentHashMap repo-id-cache (ConcurrentHashMap.))
(def ^:private ^ConcurrentHashMap ancestor-cache (ConcurrentHashMap.))
(def ^:private ^ConcurrentHashMap best-base-cache (ConcurrentHashMap.))
(def ^:private ^ConcurrentHashMap file-hash-cache (ConcurrentHashMap.))
(def ^:private ^ConcurrentHashMap delta-cache (ConcurrentHashMap.))
(def ^:private ^ConcurrentHashMap workspace-watchers (ConcurrentHashMap.))

(def ^:private ^ThreadLocal sha256-digest-tl
  (ThreadLocal/withInitial
   (reify java.util.function.Supplier
     (get [_] (MessageDigest/getInstance "SHA-256")))))

(defn- bounded-put! [^ConcurrentHashMap m k v max-size]
  (when (> (.size m) (int max-size))
    (.clear m))
  (.put m k v)
  v)

(defn- path-stamp [^Path path]
  (when (and path (Files/exists path empty-links))
    (try
      (let [attrs (Files/readAttributes path BasicFileAttributes empty-links)
            mtime (.lastModifiedTime attrs)]
        {:key [(.toInstant mtime) (.size attrs)]
         :mtime-ms (.toMillis mtime)})
      (catch Throwable _ nil))))

(defn- resolve-git-dir-info [^Path root]
  (loop [dir root]
    (when dir
      (let [dot-git (.resolve dir ".git")]
        (cond
          (Files/isDirectory dot-git empty-links)
          {:git-dir dot-git :common-dir dot-git}

          (Files/isRegularFile dot-git empty-links)
          (let [content (try (Files/readString dot-git) (catch Throwable _ nil))
                [_ raw-target] (when content (re-matches #"(?s)\s*gitdir:\s*([^\r\n]+).*" content))]
            (if-let [target (some-> raw-target str/trim not-empty)]
              (let [p (Paths/get target (make-array String 0))
                    git-dir (.normalize (if (.isAbsolute p) p (.resolve dir p)))
                    commondir-file (.resolve git-dir "commondir")
                    common-dir (if (Files/isRegularFile commondir-file empty-links)
                                 (let [raw-cd (str/trim (Files/readString commondir-file))
                                       cd-p (Paths/get raw-cd (make-array String 0))]
                                   (.normalize (if (.isAbsolute cd-p) cd-p (.resolve git-dir cd-p))))
                                 git-dir)]
                (when (Files/isDirectory git-dir empty-links)
                  {:git-dir git-dir :common-dir common-dir}))
              (recur (.getParent dir))))

          :else
          (recur (.getParent dir)))))))

(defn- git-dir-info [workspace-root]
  (let [root (paths/canonical-path workspace-root)
        key (str root)
        cached (.get git-dir-cache key)]
    (if (and cached (Files/isDirectory ^Path (:git-dir cached) empty-links))
      cached
      (when-let [resolved (resolve-git-dir-info root)]
        (bounded-put! git-dir-cache key resolved 512)))))

(defn run-git-bytes
  "Run an offline git command in workspace-root, capturing stdout bytes."
  [workspace-root args]
  (let [root-str (str (paths/canonical-path workspace-root))
        command (into ["git" "-C" root-str] args)
        builder (doto (ProcessBuilder. ^java.util.List command)
                  (.redirectErrorStream false))
        _ (.put (.environment builder) "GIT_TERMINAL_PROMPT" "0")
        process (.start builder)
        stdout-future (future (.readAllBytes (.getInputStream process)))
        stderr-future (future (.readAllBytes (.getErrorStream process)))
        finished? (.waitFor process git-timeout-seconds TimeUnit/SECONDS)]
    (if-not finished?
      (do
        (.destroyForcibly process)
        {:ok? false :exit -1 :stdout (byte-array 0)
         :stderr "git command timed out"})
      (let [exit (.exitValue process)]
        {:ok? (zero? exit)
         :exit exit
         :stdout @stdout-future
         :stderr (String. ^bytes @stderr-future StandardCharsets/UTF_8)}))))

(defn run-git
  [workspace-root args]
  (let [result (run-git-bytes workspace-root args)]
    (update result :stdout #(String. ^bytes % StandardCharsets/UTF_8))))

(defn git-repo? [workspace-root]
  (let [result (run-git workspace-root ["rev-parse" "--is-inside-work-tree"])]
    (and (:ok? result) (= "true" (str/trim (:stdout result))))))

(defn head-sha [workspace-root]
  (let [result (run-git workspace-root ["rev-parse" "--verify" "--quiet" "HEAD^{commit}"])]
    (when (:ok? result)
      (let [sha (str/trim (:stdout result))]
        (when (re-matches #"[0-9a-fA-F]{40,64}" sha)
          (str/lower-case sha))))))

(defn- read-packed-ref-sha [^Path common-dir ref-name]
  (let [packed (.resolve common-dir "packed-refs")]
    (when (Files/isRegularFile packed empty-links)
      (try
        (some (fn [line]
                (when (and (seq line)
                           (not (str/starts-with? line "#"))
                           (not (str/starts-with? line "^")))
                  (let [[sha line-ref] (str/split (str/trim line) #"\s+" 2)]
                    (when (and (= ref-name line-ref)
                               (re-matches #"[0-9a-fA-F]{40,64}" sha))
                      (str/lower-case sha)))))
              (str/split-lines (Files/readString packed)))
        (catch Throwable _ nil)))))

(defn read-head-sha-fast
  "Read HEAD commit SHA directly from .git/HEAD, loose ref files, or
  packed-refs, falling back to `git rev-parse` only when needed."
  [workspace-root]
  (if-let [{:keys [^Path git-dir ^Path common-dir]} (git-dir-info workspace-root)]
    (let [head-file (.resolve git-dir "HEAD")
          head-txt (when (Files/isRegularFile head-file empty-links)
                     (try (str/trim (Files/readString head-file))
                          (catch Throwable _ nil)))]
      (cond
        (and head-txt (re-matches #"[0-9a-fA-F]{40,64}" head-txt))
        (str/lower-case head-txt)

        (and head-txt (str/starts-with? head-txt "ref:"))
        (let [ref-name (str/trim (subs head-txt 4))
              ref-file (when (seq ref-name) (.resolve common-dir ref-name))
              loose-sha (when (and ref-file (Files/isRegularFile ref-file empty-links))
                          (try (str/trim (Files/readString ref-file))
                               (catch Throwable _ nil)))]
          (cond
            (and loose-sha (re-matches #"[0-9a-fA-F]{40,64}" loose-sha))
            (str/lower-case loose-sha)

            (seq ref-name)
            (or (read-packed-ref-sha common-dir ref-name)
                (head-sha workspace-root))

            :else (head-sha workspace-root)))

        :else (head-sha workspace-root)))
    (head-sha workspace-root)))

(defn commit-exists? [workspace-root sha]
  (when (and (string? sha) (not= "working-tree" sha))
    (:ok? (run-git workspace-root ["cat-file" "-e" (str sha "^{commit}")]))))

(defn ancestor? [workspace-root ancestor descendant]
  (when (and (string? ancestor) (not= "working-tree" ancestor)
             (string? descendant) (not= "working-tree" descendant))
    (if (= ancestor descendant)
      true
      (let [scope (or (some-> (git-dir-info workspace-root) :common-dir str)
                      (str (paths/canonical-path workspace-root)))
            cache-key [scope ancestor descendant]
            cached (.get ancestor-cache cache-key)]
        (if (some? cached)
          cached
          (let [ans? (boolean (:ok? (run-git workspace-root
                                             ["merge-base" "--is-ancestor" ancestor descendant])))]
            (when (and (re-matches #"[0-9a-fA-F]{40,64}" ancestor)
                       (re-matches #"[0-9a-fA-F]{40,64}" descendant))
              (bounded-put! ancestor-cache cache-key ans? 4096))
            ans?))))))

(defn- strip-trailing-git [path]
  (-> path
      (str/replace #"/+$" "")
      (str/replace #"\.git$" "")
      (str/replace #"/+$" "")))

(defn normalize-remote-url
  "Normalize SSH, SCP, HTTPS, and local git remote URLs into a canonical string."
  [url]
  (when-let [raw (some-> url str/trim)]
    (when (seq raw)
      (cond
        (or (str/starts-with? raw "file://")
            (str/starts-with? raw "/")
            (re-matches #"^[A-Za-z]:[/\\].*" raw))
        (let [path-str (if (str/starts-with? raw "file://")
                         (try (.getPath (URI/create raw))
                              (catch Throwable _ (subs raw 7)))
                         raw)
              resolved (str (paths/canonical-path path-str))]
          (strip-trailing-git (str/replace resolved "\\" "/")))

        (re-find #"^[A-Za-z][A-Za-z0-9+.-]*://" raw)
        (let [uri (URI/create raw)
              host (some-> (.getHost uri) str/lower-case)
              port (.getPort uri)
              scheme (some-> (.getScheme uri) str/lower-case)
              host-part (if (and (pos? port)
                                 (not (and (= "ssh" scheme) (= 22 port)))
                                 (not (and (= "https" scheme) (= 443 port)))
                                 (not (and (= "http" scheme) (= 80 port))))
                          (str host ":" port)
                          host)
              path (-> (or (.getPath uri) "")
                       (str/replace #"^/+" "")
                       strip-trailing-git
                       str/lower-case)]
          (if (seq path)
            (str host-part "/" path)
            host-part))

        (re-matches #"^(?:[^@:/]+@)?([^:/]+):(.+)$" raw)
        (let [[_ host path] (re-matches #"^(?:[^@:/]+@)?([^:/]+):(.+)$" raw)
              clean-path (-> path
                             (str/replace #"^/+" "")
                             strip-trailing-git
                             str/lower-case)]
          (str (str/lower-case host) "/" clean-path))

        :else
        (-> raw strip-trailing-git str/lower-case)))))

(defn- primary-remote [workspace-root]
  (let [origin (run-git workspace-root ["remote" "get-url" "origin"])]
    (if (and (:ok? origin) (not (str/blank? (:stdout origin))))
      {:name "origin" :url (str/trim (:stdout origin))}
      (let [remotes (run-git workspace-root ["remote"])]
        (when (:ok? remotes)
          (when-let [first-remote (->> (str/split-lines (:stdout remotes))
                                       (remove str/blank?)
                                       sort
                                       first)]
            (let [res (run-git workspace-root ["remote" "get-url" first-remote])]
              (when (and (:ok? res) (not (str/blank? (:stdout res))))
                {:name first-remote :url (str/trim (:stdout res))}))))))))

(defn- first-root-commit [workspace-root]
  (let [res (run-git workspace-root ["rev-list" "--max-parents=0" "HEAD"])]
    (when (:ok? res)
      (->> (str/split-lines (:stdout res))
           (remove str/blank?)
           sort
           first))))

(defn- compute-repo-id [workspace-root]
  (let [info (git-dir-info workspace-root)
        inside? (or (some? info) (git-repo? workspace-root))]
    (if-let [{:keys [name url]} (when inside? (primary-remote workspace-root))]
      (let [normalized (normalize-remote-url url)]
        {:repo-id (str "remote-" (subs (ids/sha256 normalized) 0 16))
         :source :remote
         :remote-name name
         :remote-url url
         :canonical-name normalized})
      (if-let [root-sha (when inside? (first-root-commit workspace-root))]
        {:repo-id (str "root-" root-sha)
         :source :root-commit
         :canonical-name root-sha}
        (let [real (str (paths/canonical-path workspace-root))]
          {:repo-id (str "dir-" (subs (ids/sha256 real) 0 16))
           :source :directory
           :canonical-name real})))))

(defn resolve-repo-id
  "Resolve canonical repo-id in order: explicit override, normalized remote URL,
  root commit SHA, or canonical directory realpath."
  [workspace-root explicit-override]
  (let [override (when (and (string? explicit-override)
                            (not (str/blank? explicit-override)))
                   (str/trim explicit-override))]
    (if override
      (do
        (when-not (re-matches #"[A-Za-z0-9._-]+" override)
          (throw (ex-info (str "Invalid repo-id: " override)
                          {:exit-code 2 :repo-id override})))
        {:repo-id override :source :explicit :canonical-name override})
      (let [root (paths/canonical-path workspace-root)
            root-str (str root)
            info (git-dir-info root)
            cfg-stamp (when info
                        (path-stamp (.resolve ^Path (:common-dir info) "config")))
            has-head? (boolean (when info (read-head-sha-fast root)))
            now (System/currentTimeMillis)
            cacheable? (if info
                         (or (nil? cfg-stamp)
                             (>= (- now (long (:mtime-ms cfg-stamp)))
                                 racy-mtime-window-ms))
                         (not (Files/exists (.resolve root ".git") empty-links)))
            cache-key (if info
                        [root-str (:key cfg-stamp) has-head?]
                        [root-str :non-git false])]
        (or (when cacheable? (.get repo-id-cache cache-key))
            (let [resolved (compute-repo-id root)]
              (when cacheable?
                (bounded-put! repo-id-cache cache-key resolved 512))
              resolved))))))

(defn- resolve-commit-ref [workspace-root ref]
  (let [res (run-git workspace-root ["rev-parse" "--verify" "--quiet" (str ref "^{commit}")])]
    (when (:ok? res)
      {:ref ref :sha (str/lower-case (str/trim (:stdout res)))})))

(defn resolve-default-ref
  "Resolve the default branch reference offline for base-ref (:auto or ref string)."
  [workspace-root base-ref]
  (when (and (git-repo? workspace-root) (head-sha workspace-root))
    (if (or (nil? base-ref) (= :auto base-ref))
      (let [sym (run-git workspace-root ["symbolic-ref" "-q" "refs/remotes/origin/HEAD"])
            sym-ref (when (:ok? sym)
                      (str/replace (str/trim (:stdout sym)) #"^refs/remotes/" ""))
            candidates (cond-> []
                         (and sym-ref (not (str/blank? sym-ref))) (conj sym-ref)
                         true (into ["origin/main" "origin/master" "main" "master" "HEAD"]))]
        (some #(resolve-commit-ref workspace-root %) candidates))
      (or (resolve-commit-ref workspace-root base-ref)
          (resolve-commit-ref workspace-root "HEAD")))))

(defn resolve-target-base-sha
  "Return the target merge-base SHA for base snapshots, or 'working-tree' for non-git."
  [workspace-root base-ref]
  (if-let [head (when (git-repo? workspace-root) (head-sha workspace-root))]
    (if-let [{:keys [sha]} (resolve-default-ref workspace-root base-ref)]
      (let [mb (run-git workspace-root ["merge-base" "HEAD" sha])]
        (if (:ok? mb)
          (str/lower-case (str/trim (:stdout mb)))
          head))
      head)
    "working-tree"))

(defn- split-nul [value]
  (if (str/blank? value)
    []
    (vec (remove str/blank? (str/split value #"\u0000")))))

(defn- excluded? [relative-path excluded]
  (some (fn [prefix]
          (let [prefix (str/replace prefix #"[/\\]+$" "")]
            (or (= relative-path prefix)
                (str/starts-with? relative-path (str prefix "/"))
                (and (not (str/includes? prefix "/"))
                     (contains? (set (str/split relative-path #"/")) prefix)))))
        excluded))

(defn- in-includes? [relative includes]
  (some (fn [include]
          (let [prefix (-> include
                           (str/replace #"^\./" "")
                           (str/replace #"[/\\]+$" ""))]
            (or (contains? #{"" "."} prefix)
                (= relative prefix)
                (str/starts-with? relative (str prefix "/")))))
        includes))

(defn supported-project-path? [relative config]
  (let [includes (get-in config [:analysis :include] ["."])
        excludes (set (get-in config [:analysis :exclude] []))
        language (parser/language-for-path relative)]
    (and language
         (contains? full/supported-languages language)
         (in-includes? relative includes)
         (not (excluded? relative excludes)))))

(defn changed-file-count
  "Count supported changed+untracked files against base-sha, or Long/MAX_VALUE if unreachable."
  [workspace-root base-sha config]
  (cond
    (= "working-tree" base-sha) 0
    (not (string? base-sha)) Long/MAX_VALUE
    :else
    (let [untracked-future (future (run-git workspace-root ["ls-files" "--others" "--exclude-standard" "-z"]))
          diff-res (run-git workspace-root ["diff" "--name-only" "-z" "--no-renames" "--relative" base-sha])
          untracked-res @untracked-future]
      (if-not (and (:ok? diff-res) (:ok? untracked-res))
        Long/MAX_VALUE
        (let [paths (->> (concat (split-nul (:stdout diff-res))
                                 (split-nul (:stdout untracked-res)))
                         distinct
                         (filter #(supported-project-path? % config)))]
          (count paths))))))

(defn- best-base-candidate [workspace-root shas match-kind max-files config]
  (->> shas
       (map (fn [sha]
              {:base-sha sha
               :match match-kind
               :changed-count (changed-file-count workspace-root sha config)}))
       (filter #(<= (:changed-count %) max-files))
       (sort-by (juxt :changed-count :base-sha))
       first))

(defn select-best-base
  "Select the best existing indexed base SHA for workspace-root:
  1. exact match with HEAD
  2. nearest indexed ancestor within overlay-max-files minimizing changed files
  3. nearest reachable base within overlay-max-files"
  [workspace-root indexed-shas config]
  (let [shas (vec (distinct indexed-shas))
        root (paths/canonical-path workspace-root)
        info (git-dir-info root)]
    (if (and (nil? info) (not (git-repo? root)))
      (when (some #{"working-tree"} shas)
        {:base-sha "working-tree" :match :exact :changed-count 0})
      (when-let [head (read-head-sha-fast root)]
        (let [shas (vec (remove #{"working-tree"} shas))
              max-files (get-in config [:global :overlay-max-files] 200)]
          (if (some #{head} shas)
            {:base-sha head :match :exact}
            (let [cache-key [(str root) head shas max-files]]
              (or (.get best-base-cache cache-key)
                  (let [selected
                        (or (best-base-candidate root
                                                 (filter #(ancestor? root % head) shas)
                                                 :ancestor max-files config)
                            (best-base-candidate root
                                                 (filter #(commit-exists? root %) shas)
                                                 :reachable max-files config))]
                    (when selected
                      (bounded-put! best-base-cache cache-key selected 512))
                    selected)))))))))

(defn- parse-name-status-z [stdout]
  (let [tokens (str/split (or stdout "") #"\u0000")]
    (loop [idx 0 acc []]
      (if (>= idx (count tokens))
        acc
        (let [status (nth tokens idx)]
          (if (str/blank? status)
            (recur (inc idx) acc)
            (if (or (str/starts-with? status "R")
                    (str/starts-with? status "C"))
              (let [old-path (nth tokens (inc idx) nil)
                    new-path (nth tokens (+ idx 2) nil)]
                (recur (+ idx 3)
                       (cond-> acc
                         old-path (conj [:deleted old-path])
                         new-path (conj [:added new-path]))))
              (let [path (nth tokens (inc idx) nil)]
                (recur (+ idx 2)
                       (if path
                         (conj acc [(cond
                                      (= "D" status) :deleted
                                      (= "A" status) :added
                                      :else :modified)
                                    path])
                         acc))))))))))

(defn- file-sha256 [^Path path]
  (let [path-str (str path)
        stamp (path-stamp path)
        now (System/currentTimeMillis)
        cacheable? (and stamp
                        (>= (- now (long (:mtime-ms stamp))) racy-mtime-window-ms))
        cached (when cacheable? (.get file-hash-cache path-str))]
    (if (and cached (= (:key stamp) (:key cached)))
      (:sha256 cached)
      (let [^MessageDigest digest (.get sha256-digest-tl)
            _ (.reset digest)
            hash (ids/hex-string (.digest digest (Files/readAllBytes path)))]
        (when cacheable?
          (bounded-put! file-hash-cache path-str {:key (:key stamp) :sha256 hash} 4096))
        hash))))

(def ^:private watch-events
  (into-array java.nio.file.WatchEvent$Kind
              [StandardWatchEventKinds/ENTRY_CREATE
               StandardWatchEventKinds/ENTRY_DELETE
               StandardWatchEventKinds/ENTRY_MODIFY]))

(def ^:private watcher-skip-dirs
  #{".git" ".llm-context" "node_modules" "target" ".cpcache" ".shadow-cljs"})

(defn- register-dir! [^WatchService ws ^ConcurrentHashMap keys-map ^Path dir]
  (when (and ws dir (Files/isDirectory dir empty-links))
    (try
      (let [wk (.register dir ws watch-events)]
        (.put keys-map wk dir)
        true)
      (catch Throwable _ false))))

(defn- register-tree! [^WatchService ws ^ConcurrentHashMap keys-map ^Path root]
  (try
    (Files/walkFileTree
     root
     (reify java.nio.file.FileVisitor
       (preVisitDirectory [_ dir _attrs]
         (let [^Path d dir
               name (some-> (.getFileName d) str)]
           (if (and (not (.equals d root))
                    (contains? watcher-skip-dirs name))
             FileVisitResult/SKIP_SUBTREE
             (do (register-dir! ws keys-map d)
                 FileVisitResult/CONTINUE))))
       (visitFile [_ _file _attrs] FileVisitResult/CONTINUE)
       (visitFileFailed [_ _file _exc] FileVisitResult/CONTINUE)
       (postVisitDirectory [_ _dir _exc] FileVisitResult/CONTINUE)))
    true
    (catch Throwable _ false)))

(defn close-workspace-watchers!
  "Close all active workspace WatchService instances and clear cached deltas."
  []
  (.clear delta-cache)
  (doseq [entry (.values workspace-watchers)]
    (when-let [^WatchService ws (:watcher entry)]
      (try (.close ws) (catch Throwable _))))
  (.clear workspace-watchers))

(defn- get-or-create-watcher [^Path root info]
  (let [root-str (str root)
        existing (.get workspace-watchers root-str)]
    (or existing
        (try
          (when (> (.size workspace-watchers) 64)
            (close-workspace-watchers!))
          (let [ws (.newWatchService (FileSystems/getDefault))
                keys-map (ConcurrentHashMap.)
                ok? (register-tree! ws keys-map root)]
            (when info
              (register-dir! ws keys-map (:git-dir info))
              (register-dir! ws keys-map (.resolve ^Path (:common-dir info) "refs/heads")))
            (if ok?
              (let [entry {:watcher ws
                           :keys keys-map
                           :seq (AtomicLong. 0)}]
                (or (.putIfAbsent workspace-watchers root-str entry)
                    entry))
              (do
                (try (.close ws) (catch Throwable _))
                nil)))
          (catch Throwable _ nil)))))

(defn- drain-watch-seq! [entry]
  (when entry
    (let [^WatchService ws (:watcher entry)
          ^ConcurrentHashMap keys-map (:keys entry)
          ^AtomicLong seq-num (:seq entry)]
      (try
        (loop [changed? false]
          (if-let [^WatchKey wk (.poll ws)]
            (let [dir ^Path (.get keys-map wk)
                  events (.pollEvents wk)]
              (when (pos? (.size events))
                (doseq [^java.nio.file.WatchEvent ev events]
                  (let [kind (.kind ev)]
                    (when (and dir
                               (not= kind StandardWatchEventKinds/OVERFLOW)
                               (= kind StandardWatchEventKinds/ENTRY_CREATE))
                      (let [^Path child (.resolve dir ^Path (.context ev))
                            cname (some-> (.getFileName child) str)]
                        (when (and (Files/isDirectory child empty-links)
                                   (not (contains? watcher-skip-dirs cname)))
                          (register-tree! ws keys-map child)))))))
              (when-not (.reset wk)
                (.remove keys-map wk))
              (recur true))
            (if changed?
              (.incrementAndGet seq-num)
              (.get seq-num))))
        (catch Throwable _ -1)))))

(defn- git-state-stamps [^Path root info dirty-paths]
  (let [head-path (.resolve ^Path (:git-dir info) "HEAD")
        index-path (.resolve ^Path (:git-dir info) "index")
        packed-path (.resolve ^Path (:common-dir info) "packed-refs")]
    {:head-sha (read-head-sha-fast root)
     :head (:key (path-stamp head-path))
     :index (:key (path-stamp index-path))
     :packed (:key (path-stamp packed-path))
     :dirty (mapv (fn [rel] [rel (:key (path-stamp (.resolve root ^String rel)))])
                  dirty-paths)}))

(defn- compute-workspace-delta [^Path root base-sha config]
  (let [max-bytes (get-in config [:analysis :max-file-bytes] 1048576)
        head (read-head-sha-fast root)
        untracked-future (future (run-git root ["ls-files" "--others" "--exclude-standard" "-z"]))
        diff-res (run-git root ["diff" "--name-status" "-z" "--no-renames" "--relative" base-sha])
        untracked-res @untracked-future
        _ (when-not (and (:ok? diff-res) (:ok? untracked-res))
            (throw (ex-info (str "Failed to compute git delta against " base-sha ": "
                                 (or (:stderr diff-res) (:stderr untracked-res)))
                            {:exit-code 1 :base-sha base-sha})))
        diff-entries (parse-name-status-z (:stdout diff-res))
        untracked (map (fn [p] [:added p]) (split-nul (:stdout untracked-res)))
        grouped (reduce (fn [m [kind p]]
                          (if-not (supported-project-path? p config)
                            m
                            (let [full (.normalize (.resolve root ^String p))]
                              (if (or (= kind :deleted)
                                      (not (Files/isRegularFile full empty-links)))
                                (-> m
                                    (update :deleted conj p)
                                    (update :added disj p)
                                    (update :modified disj p))
                                (if (> (Files/size full) max-bytes)
                                  m
                                  (update m kind conj p))))))
                        {:added #{} :modified #{} :deleted #{}}
                        (concat diff-entries untracked))
        added (vec (sort (:added grouped)))
        modified (vec (sort (set/difference (:modified grouped) (:added grouped))))
        deleted (vec (sort (:deleted grouped)))
        parse-paths (vec (sort (concat added modified)))
        tombstone-paths (set (concat deleted parse-paths))
        changed-count (+ (count deleted) (count parse-paths))
        fingerprint
        (if (zero? changed-count)
          (ids/sha256 (str base-sha "\u0000" (or head "") "\u0000clean"))
          (let [file-hashes (mapv (fn [rel]
                                    [rel (file-sha256 (.resolve root ^String rel))])
                                  parse-paths)]
            (ids/sha256 (pr-str [base-sha head deleted file-hashes]))))]
    {:base-sha base-sha
     :head-sha head
     :added added
     :modified modified
     :deleted deleted
     :tombstone-paths tombstone-paths
     :parse-paths parse-paths
     :changed-count changed-count
     :fingerprint fingerprint}))

(defn workspace-delta
  "Compute workspace changes relative to base-sha, filtered to supported analyzable files.
  Caches results per [workspace base-sha analysis-config] validated by WatchService and
  HEAD/index/dirty-file stat stamps."
  [workspace-root base-sha config]
  (let [^Path root (paths/canonical-path workspace-root)
        info (git-dir-info root)]
    (if (or (= "working-tree" base-sha)
            (and (nil? info) (not (git-repo? root))))
      {:base-sha "working-tree"
       :head-sha nil
       :added []
       :modified []
       :deleted []
       :tombstone-paths #{}
       :parse-paths []
       :changed-count 0
       :fingerprint (ids/sha256 "working-tree\u0000clean")}
      (let [watcher-entry (get-or-create-watcher root info)
            cache-key [(str root) base-sha (:analysis config)]
            cached (when (and watcher-entry info)
                     (.get delta-cache cache-key))
            cur-seq (drain-watch-seq! watcher-entry)]
        (if (and cached
                 (not (neg? (long cur-seq)))
                 (= cur-seq (:watch-seq cached))
                 (= (:stamps cached) (git-state-stamps root info (:dirty-paths cached))))
          (:delta cached)
          (let [pre-seq (drain-watch-seq! watcher-entry)
                delta (compute-workspace-delta root base-sha config)
                post-seq (drain-watch-seq! watcher-entry)]
            (when (and watcher-entry info (= pre-seq post-seq) (not (neg? (long post-seq))))
              (let [dirty-paths (vec (concat (:parse-paths delta) (:deleted delta)))
                    stamps (git-state-stamps root info dirty-paths)]
                (bounded-put! delta-cache cache-key
                              {:delta delta
                               :watch-seq post-seq
                               :dirty-paths dirty-paths
                               :stamps stamps}
                              256)))
            delta))))))

(defn extract-tree-to-temp!
  "Extract the git tree at sha into a temporary directory via git archive --format=zip.
  Writes the archive to a temp zip file before reading it so ZipInputStream
  stopping at the central directory never causes SIGPIPE on large repositories.
  Returns the temporary Path. Caller is responsible for deleting it."
  [workspace-root sha]
  (let [root-str (str (paths/canonical-path workspace-root))
        temp-dir (Files/createTempDirectory
                  "llm-context-base-tree-"
                  (make-array java.nio.file.attribute.FileAttribute 0))
        temp-zip (Files/createTempFile
                  "llm-context-base-archive-" ".zip"
                  (make-array java.nio.file.attribute.FileAttribute 0))
        builder (doto (ProcessBuilder. ^java.util.List
                                       ["git" "-C" root-str "archive" "--format=zip"
                                        "--output" (str temp-zip) (str sha)])
                  (.redirectErrorStream false))
        _ (.put (.environment builder) "GIT_TERMINAL_PROMPT" "0")
        process (.start builder)
        stderr-future (future (String. (.readAllBytes (.getErrorStream process))
                                       StandardCharsets/UTF_8))]
    (try
      (let [finished? (.waitFor process git-timeout-seconds TimeUnit/SECONDS)
            _ (when-not finished? (.destroyForcibly process))
            exit (when finished? (.exitValue process))
            err @stderr-future]
        (when-not (and finished? (zero? exit))
          (throw (ex-info (str "git archive failed for " sha " (exit " exit "): " err)
                          {:exit-code 1 :sha sha :git-exit exit}))))
      (with-open [zis (ZipInputStream.
                       (Files/newInputStream
                        temp-zip (make-array java.nio.file.OpenOption 0)))]
        (let [buf (byte-array 8192)]
          (loop []
            (when-let [^ZipEntry entry (.getNextEntry zis)]
              (let [name (.getName entry)
                    target (.normalize (.resolve temp-dir name))]
                (when-not (.startsWith target temp-dir)
                  (throw (ex-info "Unsafe archive entry escapes temp root" {:entry name})))
                (if (.isDirectory entry)
                  (Files/createDirectories target (make-array java.nio.file.attribute.FileAttribute 0))
                  (do
                    (when-let [parent (.getParent target)]
                      (Files/createDirectories parent (make-array java.nio.file.attribute.FileAttribute 0)))
                    (with-open [os (Files/newOutputStream target (make-array java.nio.file.OpenOption 0))]
                      (loop []
                        (let [n (.read zis buf)]
                          (when (pos? n)
                            (.write os buf 0 n)
                            (recur))))))))
              (.closeEntry zis)
              (recur)))))
      temp-dir
      (catch Throwable error
        (.destroyForcibly process)
        (try
          (with-open [entries (Files/walk temp-dir (make-array java.nio.file.FileVisitOption 0))]
            (doseq [^Path p (sort-by #(.getNameCount ^Path %) > (iterator-seq (.iterator entries)))]
              (Files/deleteIfExists p)))
          (catch Throwable _))
        (throw error))
      (finally
        (try
          (Files/deleteIfExists temp-zip)
          (catch Throwable _))))))

(defn show-file-bytes
  "Read raw file bytes at a git commit via git show."
  [workspace-root sha relative-path]
  (when (and (string? sha) (not= "working-tree" sha))
    (let [{:keys [ok? stdout]} (run-git-bytes workspace-root ["show" (str sha ":" relative-path)])]
      (when ok? stdout))))

(defn- read-batch-header-line [^BufferedInputStream bis]
  (let [baos (ByteArrayOutputStream. 128)]
    (loop []
      (let [b (.read bis)]
        (cond
          (neg? b) (when (pos? (.size baos))
                     (String. (.toByteArray baos) StandardCharsets/UTF_8))
          (= b 10) (String. (.toByteArray baos) StandardCharsets/UTF_8)
          (= b 13) (recur)
          :else (do (.write baos b) (recur)))))))

(defn show-files-batch
  "Read raw bytes for `relative-paths` at commit `sha` using a single
  `git cat-file --batch` subprocess."
  [workspace-root sha relative-paths]
  (let [rels (vec (distinct relative-paths))]
    (if (or (empty? rels) (not (string? sha)) (= "working-tree" sha))
      {}
      (try
        (let [^Process process (-> (ProcessBuilder.
                                    ^java.util.List
                                    ["git" "-C" (str (paths/canonical-path workspace-root))
                                     "cat-file" "--batch"])
                                   .start)
              writer-fut (future
                           (try
                             (with-open [out (java.io.BufferedOutputStream.
                                              (.getOutputStream process) 65536)]
                               (doseq [rel rels]
                                 (.write out (.getBytes (str sha ":" rel "\n") StandardCharsets/UTF_8)))
                               (.flush out))
                             (catch Throwable _ nil)))
              stderr-fut (future
                           (try
                             (with-open [err (.getErrorStream process)]
                               (.transferTo err (java.io.OutputStream/nullOutputStream)))
                             (catch Throwable _ nil)))]
          (try
            (let [bis (BufferedInputStream. (.getInputStream process) 65536)
                  result (reduce (fn [acc rel]
                                   (if-let [header (read-batch-header-line bis)]
                                     (let [parts (str/split header #" ")]
                                       (if (and (>= (count parts) 3)
                                                (= "blob" (nth parts 1)))
                                         (let [size (Long/parseLong (nth parts 2))
                                               bytes (.readNBytes bis (int size))
                                               _ (.read bis)]
                                           (if (= (alength bytes) (int size))
                                             (assoc acc rel bytes)
                                             acc))
                                         acc))
                                     acc))
                                 {}
                                 rels)]
              (.waitFor process git-timeout-seconds TimeUnit/SECONDS)
              result)
            (finally
              (when (.isAlive process)
                (.destroyForcibly process))
              @writer-fut
              @stderr-fut)))
        (catch Throwable _ {})))))
