(ns llm-context.global.lifecycle
  "Process-level ownership, startup flock serialization, and descriptor management
  for the global llm-context daemon."
  (:require [llm-context.daemon.common :as daemon-common]
            [llm-context.global.paths :as paths])
  (:import [java.nio.channels FileChannel FileLock OverlappingFileLockException]
           [java.nio.file Files Path StandardOpenOption]))

(defn pid-alive? [pid]
  (daemon-common/pid-alive? pid))

(defn current-pid []
  (daemon-common/current-pid))

(defn try-acquire-daemon-lock! [^Path runtime-dir]
  (daemon-common/try-acquire-lock!
   (paths/daemon-lock-path runtime-dir)
   {:perms "rw-------" :dir-0700? true}))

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
  (daemon-common/descriptor-snapshot (paths/descriptor-path runtime-dir)))

(defn write-descriptor! [^Path runtime-dir descriptor]
  (paths/ensure-dir-0700! runtime-dir)
  (daemon-common/write-descriptor! (paths/descriptor-path runtime-dir) descriptor))

(defn delete-owned! [^Path runtime-dir instance-id]
  (daemon-common/delete-owned!
   (paths/descriptor-path runtime-dir)
   instance-id
   (fn [value]
     (when (and (= :unix (:transport value))
                (not (:systemd-socket? value)))
       (let [sock (paths/socket-path runtime-dir)]
         (when (= (str sock) (or (:socket value) (:socket-path value)))
           sock))))))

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
