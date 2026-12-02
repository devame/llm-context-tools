(ns llm-context.util.fs
  "Shared filesystem primitives: normalized/canonical paths, restrictive POSIX
  permissions, atomic file replacement, and recursive directory deletion."
  (:require [clojure.string :as str])
  (:import [java.nio.charset StandardCharsets]
           [java.nio.file AtomicMoveNotSupportedException Files LinkOption OpenOption
            Path Paths StandardCopyOption StandardOpenOption]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]))

(def ^"[Ljava.nio.file.LinkOption;" no-follow
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(def ^"[Ljava.nio.file.LinkOption;" empty-link-options
  (make-array LinkOption 0))

(def ^"[Ljava.nio.file.attribute.FileAttribute;" empty-file-attrs
  (make-array FileAttribute 0))

(defn non-blank [value]
  (when (and (some? value) (not (str/blank? (str value))))
    (str/trim (str value))))

(defn normalize-path ^Path [value]
  (.normalize (.toAbsolutePath (Paths/get (str value) (make-array String 0)))))

(defn canonical-path ^Path [value]
  (let [path (normalize-path value)]
    (if (Files/exists path empty-link-options)
      (.toRealPath path empty-link-options)
      path)))

(defn secure-perms! ^Path [^Path path perms]
  (try
    (Files/setPosixFilePermissions path (PosixFilePermissions/fromString perms))
    (catch UnsupportedOperationException _)
    (catch java.io.IOException _))
  path)

(defn ensure-dir! ^Path [^Path dir]
  (Files/createDirectories dir empty-file-attrs))

(defn ensure-dir-0700! ^Path [^Path dir]
  (ensure-dir! dir)
  (secure-perms! dir "rwx------"))

(defn move-replacing! [^Path source ^Path target]
  (try
    (Files/move source target
                (into-array StandardCopyOption
                            [StandardCopyOption/ATOMIC_MOVE
                             StandardCopyOption/REPLACE_EXISTING]))
    (catch AtomicMoveNotSupportedException _
      (Files/move source target
                  (into-array StandardCopyOption
                              [StandardCopyOption/REPLACE_EXISTING])))))

(defn atomic-write-bytes!
  ([^Path target ^bytes content]
   (atomic-write-bytes! target content nil))
  ([^Path target ^bytes content {:keys [prefix suffix permissions create-dirs?]}]
   (let [parent (.getParent target)]
     (when (and create-dirs? parent)
       (ensure-dir! parent))
     (let [temporary (Files/createTempFile
                      parent (or prefix ".tmp-") (or suffix ".tmp")
                      empty-file-attrs)]
       (try
         (Files/write temporary content
                      (into-array OpenOption
                                  [StandardOpenOption/TRUNCATE_EXISTING
                                   StandardOpenOption/WRITE]))
         (when permissions
           (secure-perms! temporary permissions))
         (move-replacing! temporary target)
         (when permissions
           (secure-perms! target permissions))
         target
         (finally
           (Files/deleteIfExists temporary)))))))

(defn atomic-write-string!
  ([^Path target ^String content]
   (atomic-write-string! target content nil))
  ([^Path target ^String content opts]
   (atomic-write-bytes! target (.getBytes content StandardCharsets/UTF_8) opts)))

(defn delete-tree! [^Path dir]
  (when (Files/exists dir no-follow)
    (with-open [stream (Files/walk dir (make-array java.nio.file.FileVisitOption 0))]
      (doseq [^Path p (sort-by #(.getNameCount ^Path %) >
                               (iterator-seq (.iterator stream)))]
        (Files/deleteIfExists p)))))
