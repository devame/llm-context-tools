(ns llm-context.global.lifecycle
  "Process-level ownership, startup flock serialization, descriptor management,
  and compatibility checks for the global llm-context daemon."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [llm-context.global.paths :as paths]
            [llm-context.util.fs :as fs]
            [llm-context.version :as version])
  (:import [java.io Closeable]
           [java.lang ProcessHandle]
           [java.net JarURLConnection]
           [java.nio.channels FileChannel FileLock OverlappingFileLockException]
           [java.nio.file Files OpenOption Path Paths StandardOpenOption]))

(def global-protocol-version 2)

(defn current-jar-mtime
  "Return the mtime (epoch ms) of the running llm-context JAR, or nil from source."
  []
  (try
    (when-let [url (io/resource "llm_context/version.clj")]
      (when (= "jar" (.getProtocol url))
        (let [conn ^JarURLConnection (.openConnection url)
              jar-path (Paths/get (.toURI (.getJarFileURL conn)))]
          (when (Files/isRegularFile jar-path fs/empty-link-options)
            (.toMillis (Files/getLastModifiedTime jar-path fs/empty-link-options))))))
    (catch Throwable _ nil)))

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

(defn pid-alive? [pid]
  (when (integer? pid)
    (try
      (let [handle (ProcessHandle/of (long pid))]
        (and (.isPresent handle) (.isAlive ^ProcessHandle (.get handle))))
      (catch Throwable _ false))))

(defn current-pid []
  (.pid (ProcessHandle/current)))

(defrecord FileLease [^FileChannel channel ^FileLock lock]
  Closeable
  (close [_]
    (try
      (when (and lock (.isValid lock))
        (.release lock))
      (finally
        (when (and channel (.isOpen channel))
          (.close channel))))))

(defn try-acquire-daemon-lock! [^Path runtime-dir]
  (let [lock-file (paths/daemon-lock-path runtime-dir)]
    (fs/ensure-dir-0700! runtime-dir)
    (let [channel (FileChannel/open
                   lock-file
                   (into-array OpenOption
                               [StandardOpenOption/CREATE
                                StandardOpenOption/WRITE]))
          lock (try
                 (.tryLock channel)
                 (catch OverlappingFileLockException _ nil)
                 (catch Throwable error
                   (.close channel)
                   (throw error)))]
      (if lock
        (do
          (fs/secure-perms! lock-file "rw-------")
          (->FileLease channel lock))
        (do
          (.close channel)
          nil)))))

(defn acquire-daemon-lock! [^Path runtime-dir]
  (or (try-acquire-daemon-lock! runtime-dir)
      (throw (ex-info "Global llm-context daemon is already running"
                      {:exit-code 2 :type :global-service/already-owned}))))

(defonce ^:private jvm-start-locks (atom {}))

(defn- jvm-lock-for [^Path runtime-dir]
  (let [key (str (paths/canonical-path runtime-dir))]
    (or (get @jvm-start-locks key)
        (locking jvm-start-locks
          (or (get @jvm-start-locks key)
              (let [lock (Object.)]
                (swap! jvm-start-locks assoc key lock)
                lock))))))

(defn with-start-lock
  "Acquire the exclusive startup lock (@service.start.lock) with a bounded timeout,
  serializing both threads in this JVM and separate CLI processes."
  [^Path runtime-dir timeout-ms f]
  (paths/ensure-dir-0700! runtime-dir)
  (let [deadline (+ (System/currentTimeMillis) (long (or timeout-ms 30000)))
        lock-file (paths/start-lock-path runtime-dir)]
    (locking (jvm-lock-for runtime-dir)
      (with-open [channel (FileChannel/open
                           lock-file
                           (into-array OpenOption
                                       [StandardOpenOption/CREATE
                                        StandardOpenOption/WRITE]))]
        (paths/secure-perms! lock-file "rw-------")
        (let [^FileLock lock
              (loop []
                (let [acquired (try
                                 (.tryLock channel)
                                 (catch OverlappingFileLockException _ nil))]
                  (cond
                    acquired acquired
                    (>= (System/currentTimeMillis) deadline)
                    (throw (ex-info "Timed out waiting for global daemon startup lock"
                                    {:exit-code 1
                                     :type :global-service/start-lock-timeout
                                     :lock-path (str lock-file)}))
                    :else (do (Thread/sleep 25) (recur)))))]
          (try
            (f)
            (finally
              (when (.isValid lock)
                (.release lock)))))))))

(defn descriptor-snapshot [^Path runtime-dir]
  (let [path (paths/descriptor-path runtime-dir)]
    (if-not (Files/exists path fs/empty-link-options)
      {:path path :exists? false}
      (try
        (let [content (Files/readString path)]
          (try
            (let [value (edn/read-string content)]
              {:path path :exists? true :content content :value value
               :valid? (map? value)})
            (catch Throwable error
              {:path path :exists? true :content content :valid? false
               :error error})))
        (catch java.nio.file.NoSuchFileException _
          {:path path :exists? false})
        (catch Throwable error
          {:path path :exists? true :valid? false :error error})))))

(defn write-descriptor! [^Path runtime-dir descriptor]
  (paths/ensure-dir-0700! runtime-dir)
  (fs/atomic-write-string!
   (paths/descriptor-path runtime-dir)
   (pr-str descriptor)
   {:prefix ".service-" :suffix ".edn.tmp" :permissions "rw-------"
    :create-dirs? true}))

(defn delete-owned! [^Path runtime-dir instance-id]
  (let [{:keys [path exists? value]} (descriptor-snapshot runtime-dir)]
    (when (and exists? (= instance-id (:instance-id value)))
      (Files/deleteIfExists path)
      (when (and (= :unix (:transport value))
                 (not (:systemd-socket? value)))
        (let [sock (paths/socket-path runtime-dir)]
          (when (= (str sock) (or (:socket value) (:socket-path value)))
            (Files/deleteIfExists sock))))
      true)))

(defn cleanup-stale-if-dead!
  "Remove stale service.edn and service.sock only when no daemon holds service.lock
  and the recorded PID is absent or dead."
  [^Path runtime-dir]
  (when-let [lease (try-acquire-daemon-lock! runtime-dir)]
    (with-open [_ lease]
      (let [{:keys [exists? valid? value]} (descriptor-snapshot runtime-dir)
            pid (when valid? (:pid value))]
        (when (or (not exists?)
                  (not valid?)
                  (not (pid-alive? pid)))
          (Files/deleteIfExists (paths/descriptor-path runtime-dir))
          (Files/deleteIfExists (paths/socket-path runtime-dir))
          true)))))
