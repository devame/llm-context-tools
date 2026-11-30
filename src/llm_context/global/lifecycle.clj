(ns llm-context.global.lifecycle
  "Process-level ownership, startup flock serialization, and descriptor management
  for the global llm-context daemon."
  (:require [clojure.edn :as edn]
            [llm-context.global.paths :as paths])
  (:import [java.io Closeable]
           [java.lang ProcessHandle]
           [java.nio.channels FileChannel FileLock OverlappingFileLockException]
           [java.nio.file AtomicMoveNotSupportedException Files LinkOption Path
            StandardCopyOption StandardOpenOption]))

(defn pid-alive? [pid]
  (when (integer? pid)
    (try
      (let [handle (ProcessHandle/of (long pid))]
        (and (.isPresent handle) (.isAlive ^ProcessHandle (.get handle))))
      (catch Throwable _ false))))

(defn current-pid []
  (.pid (ProcessHandle/current)))

(defrecord DaemonLease [^FileChannel channel ^FileLock lock]
  Closeable
  (close [_]
    (try
      (when (and lock (.isValid lock))
        (.release lock))
      (finally
        (when (and channel (.isOpen channel))
          (.close channel))))))

(defn try-acquire-daemon-lock! [^Path runtime-dir]
  (paths/ensure-dir-0700! runtime-dir)
  (let [lock-file (paths/daemon-lock-path runtime-dir)
        channel (FileChannel/open
                 lock-file
                 (into-array java.nio.file.OpenOption
                             [StandardOpenOption/CREATE StandardOpenOption/WRITE]))
        lock (try
               (.tryLock channel)
               (catch OverlappingFileLockException _ nil)
               (catch Throwable error
                 (.close channel)
                 (throw error)))]
    (if lock
      (do
        (paths/secure-perms! lock-file "rw-------")
        (->DaemonLease channel lock))
      (do
        (.close channel)
        nil))))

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
                           (into-array java.nio.file.OpenOption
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
    (if-not (Files/exists path (make-array LinkOption 0))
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

(defn- move-replacing! [^Path source ^Path target]
  (try
    (Files/move source target
                (into-array java.nio.file.CopyOption
                            [StandardCopyOption/ATOMIC_MOVE
                             StandardCopyOption/REPLACE_EXISTING]))
    (catch AtomicMoveNotSupportedException _
      (Files/move source target
                  (into-array java.nio.file.CopyOption
                              [StandardCopyOption/REPLACE_EXISTING])))))

(defn write-descriptor! [^Path runtime-dir descriptor]
  (paths/ensure-dir-0700! runtime-dir)
  (let [target (paths/descriptor-path runtime-dir)
        temporary (Files/createTempFile
                   runtime-dir ".service-" ".edn.tmp"
                   (make-array java.nio.file.attribute.FileAttribute 0))]
    (try
      (Files/writeString
       temporary (pr-str descriptor)
       (into-array java.nio.file.OpenOption
                   [StandardOpenOption/TRUNCATE_EXISTING
                    StandardOpenOption/WRITE]))
      (paths/secure-perms! temporary "rw-------")
      (move-replacing! temporary target)
      (paths/secure-perms! target "rw-------")
      target
      (finally
        (Files/deleteIfExists temporary)))))

(defn delete-owned! [^Path runtime-dir instance-id]
  (let [{:keys [exists? value]} (descriptor-snapshot runtime-dir)]
    (when (and exists? (= instance-id (:instance-id value)))
      (Files/deleteIfExists (paths/descriptor-path runtime-dir))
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
