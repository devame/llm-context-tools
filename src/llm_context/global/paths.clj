(ns llm-context.global.paths
  "XDG-compliant runtime and persistent repository store paths for the global daemon."
  (:require [clojure.string :as str]
            [llm-context.model.ids :as ids])
  (:import [java.nio.file Files LinkOption Path Paths]
           [java.nio.file.attribute PosixFilePermissions]))

(defn windows? []
  (.startsWith (.toLowerCase (System/getProperty "os.name" "")) "windows"))

(defn- non-blank [value]
  (when (and (some? value) (not (str/blank? (str value))))
    (str/trim (str value))))

(defn- normalize-path ^Path [value]
  (.normalize (.toAbsolutePath (Paths/get (str value) (make-array String 0)))))

(defn canonical-path ^Path [value]
  (let [path (normalize-path value)]
    (if (Files/exists path (make-array LinkOption 0))
      (.toRealPath path (make-array LinkOption 0))
      path)))

(defn runtime-dir
  "Resolve the user-level runtime directory for the global socket and lock."
  ([] (runtime-dir nil))
  ([opts]
   (let [override (non-blank (:runtime-dir opts))
         env-override (non-blank (System/getenv "LLM_CONTEXT_RUNTIME_DIR"))
         xdg-runtime (non-blank (System/getenv "XDG_RUNTIME_DIR"))]
     (cond
       override (normalize-path override)
       env-override (normalize-path env-override)
       xdg-runtime (.resolve (normalize-path xdg-runtime) "llm-context")
       (windows?) (.resolve (normalize-path
                             (or (non-blank (System/getenv "LOCALAPPDATA"))
                                 (System/getProperty "user.home")))
                            "llm-context/state")
       :else (.resolve (normalize-path (System/getProperty "user.home"))
                       ".local/state/llm-context")))))

(defn data-dir
  "Resolve the persistent global repository store directory."
  ([] (data-dir nil))
  ([opts]
   (let [override (non-blank (:data-dir opts))
         env-override (non-blank (System/getenv "LLM_CONTEXT_DATA_DIR"))
         xdg-data (non-blank (System/getenv "XDG_DATA_HOME"))]
     (cond
       override (normalize-path override)
       env-override (normalize-path env-override)
       xdg-data (.resolve (normalize-path xdg-data) "llm-context")
       (windows?) (.resolve (normalize-path
                             (or (non-blank (System/getenv "LOCALAPPDATA"))
                                 (System/getProperty "user.home")))
                            "llm-context/share")
       :else (.resolve (normalize-path (System/getProperty "user.home"))
                       ".local/share/llm-context")))))

(defn secure-perms! ^Path [^Path path perms]
  (try
    (Files/setPosixFilePermissions path (PosixFilePermissions/fromString perms))
    (catch UnsupportedOperationException _)
    (catch java.io.IOException _))
  path)

(defn ensure-dir-0700! ^Path [^Path dir]
  (Files/createDirectories dir (make-array java.nio.file.attribute.FileAttribute 0))
  (secure-perms! dir "rwx------"))

(defn socket-path ^Path [runtime]
  (.resolve ^Path runtime "service.sock"))

(defn descriptor-path ^Path [runtime]
  (.resolve ^Path runtime "service.edn"))

(defn daemon-lock-path ^Path [runtime]
  (.resolve ^Path runtime "service.lock"))

(defn start-lock-path ^Path [runtime]
  (.resolve ^Path runtime "@service.start.lock"))

(defn logs-dir ^Path [runtime]
  (.resolve ^Path runtime "logs"))

(defn shared-semantic-index-dir ^Path [data]
  (.resolve ^Path data "semantic/next-plaid"))

(defn shared-router-index-dir ^Path [data]
  (.resolve ^Path data "query-router/next-plaid"))

(defn repos-dir ^Path [data]
  (.resolve ^Path data "repos"))

(defn repo-dir ^Path [data repo-id]
  (.resolve (repos-dir data) (str repo-id)))

(defn repo-meta-path ^Path [data repo-id]
  (.resolve (repo-dir data repo-id) "meta.edn"))

(defn bases-dir ^Path [data repo-id]
  (.resolve (repo-dir data repo-id) "bases"))

(defn base-dir ^Path [data repo-id base-sha]
  (.resolve (bases-dir data repo-id) (str base-sha)))

(defn base-db-dir ^Path [data repo-id base-sha]
  (.resolve (base-dir data repo-id base-sha) "db"))

(defn base-semantic-dir ^Path [data repo-id base-sha]
  (.resolve (base-dir data repo-id base-sha) "semantic"))

(defn base-semantic-meta-path ^Path [data repo-id base-sha]
  (.resolve (base-semantic-dir data repo-id base-sha) "meta.edn"))

(defn base-state-dir ^Path [data repo-id base-sha]
  (.resolve (base-dir data repo-id base-sha) "state"))

(defn overlays-dir ^Path [data repo-id]
  (.resolve (repo-dir data repo-id) "overlays"))

(defn workspace-hash [workspace-root]
  (subs (ids/sha256 (str (canonical-path workspace-root))) 0 16))

(defn overlay-dir ^Path [data repo-id workspace-root]
  (.resolve (overlays-dir data repo-id) (workspace-hash workspace-root)))

(defn overlay-meta-path ^Path [data repo-id workspace-root]
  (.resolve (overlay-dir data repo-id workspace-root) "meta.edn"))

(defn overlay-data-path ^Path [data repo-id workspace-root]
  (.resolve (overlay-dir data repo-id workspace-root) "overlay.edn"))

(defn overlay-embeddings-path ^Path [data repo-id workspace-root]
  (.resolve (overlay-dir data repo-id workspace-root) "embeddings.edn"))

(defn overlay-state-dir ^Path [data repo-id workspace-root]
  (.resolve (overlay-dir data repo-id workspace-root) "state"))

(defn base-index-name [repo-id base-sha document-version]
  (let [repo-hash (subs (ids/sha256 (str repo-id ":" base-sha)) 0 16)
        short-sha (subs base-sha 0 (min 12 (count base-sha)))
        safe-sha (str/replace short-sha #"[^A-Za-z0-9_-]" "_")]
    (str "lc_" repo-hash "_" safe-sha "_v" document-version)))
