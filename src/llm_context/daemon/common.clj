(ns llm-context.daemon.common
  "Shared daemon lifecycle and socket server primitives for local and global
  resident services."
  (:require [clojure.edn :as edn]
            [llm-context.util.fs :as fs])
  (:import [java.io Closeable PrintWriter]
           [java.lang ProcessHandle]
           [java.nio.channels FileChannel FileLock OverlappingFileLockException]
           [java.nio.file Files OpenOption Path StandardOpenOption]
           [java.util.concurrent ArrayBlockingQueue ThreadFactory ThreadPoolExecutor
            ThreadPoolExecutor$AbortPolicy TimeUnit]))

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

(defn try-acquire-lock!
  ([^Path lock-file] (try-acquire-lock! lock-file nil))
  ([^Path lock-file {:keys [perms dir-0700?]}]
   (when-let [parent (.getParent lock-file)]
     (if dir-0700?
       (fs/ensure-dir-0700! parent)
       (fs/ensure-dir! parent)))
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
         (when perms
           (fs/secure-perms! lock-file perms))
         (->FileLease channel lock))
       (do
         (.close channel)
         nil)))))

(defn descriptor-snapshot [^Path path]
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
        {:path path :exists? true :valid? false :error error}))))

(defn write-descriptor! [^Path path descriptor]
  (fs/atomic-write-string!
   path (pr-str descriptor)
   {:prefix ".service-" :suffix ".edn.tmp" :permissions "rw-------"
    :create-dirs? true}))

(defn delete-owned! [^Path descriptor-path instance-id canonical-socket-fn]
  (let [{:keys [exists? value]} (descriptor-snapshot descriptor-path)]
    (when (and exists? (= instance-id (:instance-id value)))
      (Files/deleteIfExists descriptor-path)
      (when-let [^Path sock (canonical-socket-fn value)]
        (Files/deleteIfExists sock))
      true)))

(defn bounded-executor [thread-prefix threads queue-capacity]
  (let [n (atom 0)
        threads (int threads)
        capacity (int queue-capacity)
        factory (reify ThreadFactory
                  (newThread [_ r]
                    (doto (Thread. r (str thread-prefix (swap! n inc)))
                      (.setDaemon true))))]
    (ThreadPoolExecutor. threads threads 0 TimeUnit/MILLISECONDS
                         (ArrayBlockingQueue. capacity)
                         factory
                         (ThreadPoolExecutor$AbortPolicy.))))

(defn reject-busy! [output-stream error-message]
  (with-open [writer (PrintWriter. output-stream true)]
    (.println writer
              (pr-str {:ok false
                       :error error-message
                       :exit-code 1
                       :type :service/busy}))))
