(ns llm-context.service.contract
  "Versioned resident-service descriptor and RPC contract."
  (:require [clojure.java.io :as io]
            [llm-context.version :as version])
  (:import [java.net JarURLConnection]
           [java.nio.file Files LinkOption Paths]))

(def protocol-version 1)
(def global-protocol-version 2)

(defn current-jar-mtime
  "Return the mtime (epoch ms) of the running llm-context JAR, or nil from source."
  []
  (try
    (when-let [url (io/resource "llm_context/version.clj")]
      (when (= "jar" (.getProtocol url))
        (let [conn ^JarURLConnection (.openConnection url)
              jar-path (Paths/get (.toURI (.getJarFileURL conn)))]
          (when (Files/isRegularFile jar-path (make-array LinkOption 0))
            (.toMillis (Files/getLastModifiedTime jar-path (make-array LinkOption 0)))))))
    (catch Throwable _ nil)))

(defn runtime-identity []
  {:application-version version/value
   :protocol-version protocol-version})

(defn compatibility [descriptor]
  (cond
    (nil? descriptor) :absent
    (not= protocol-version (:protocol-version descriptor)) :protocol-mismatch
    (not= version/value (:application-version descriptor)) :version-mismatch
    :else :compatible))

(defn global-runtime-identity []
  (let [jar-mtime (current-jar-mtime)]
    (cond-> {:version version/value
             :application-version version/value
             :protocol-version global-protocol-version}
      jar-mtime (assoc :jar-mtime jar-mtime))))

(defn global-compatibility [descriptor]
  (let [local-mtime (current-jar-mtime)
        remote-mtime (:jar-mtime descriptor)]
    (cond
      (nil? descriptor) :absent
      (not= global-protocol-version (:protocol-version descriptor)) :protocol-mismatch
      (not= version/value (or (:version descriptor) (:application-version descriptor))) :version-mismatch
      (and local-mtime remote-mtime (not= (long local-mtime) (long remote-mtime))) :version-mismatch
      :else :compatible)))
