(ns llm-context.global.client
  "Protocol v2 client with transparent flock auto-start and version-mismatch replacement."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [llm-context.global.lifecycle :as lifecycle]
            [llm-context.global.paths :as paths]
            [llm-context.logs :as logs]
            [llm-context.service.contract :as contract])
  (:import [java.io InputStreamReader PrintWriter PushbackReader]
           [java.lang ProcessBuilder$Redirect ProcessHandle]
           [java.net InetAddress InetSocketAddress Socket
            StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels SocketChannel]
           [java.nio.file Files LinkOption Path Paths]))

(def ^:private default-connect-timeout-ms 750)
(def ^:private default-request-timeout-ms 30000)
(def ^:private start-timeout-ms 60000)

(defn- java-executable []
  (let [name (if (paths/windows?) "java.exe" "java")]
    (.resolve (.resolve (Paths/get (System/getProperty "java.home") (make-array String 0))
                        "bin")
              name)))

(defn spawn-command []
  [(str (java-executable))
   "--enable-native-access=ALL-UNNAMED"
   "-Xshare:off"
   "-cp" (System/getProperty "java.class.path")
   "clojure.main" "-m" "llm-context.main"
   "service" "foreground" "--global"])

(defn- read-response [input]
  (with-open [reader (PushbackReader. (InputStreamReader. input))]
    (let [response (edn/read {:eof ::eof} reader)]
      (when-not (and (map? response) (contains? response :ok))
        (throw (ex-info "Global daemon returned an invalid response envelope"
                        {:response response})))
      response)))

(defn- tcp-send [{:keys [host port token]} payload connect-timeout request-timeout]
  (with-open [socket (Socket.)]
    (.connect socket
              (InetSocketAddress.
               (or (some-> host InetAddress/getByName)
                   (InetAddress/getLoopbackAddress))
               (int port))
              (int connect-timeout))
    (.setSoTimeout socket (int request-timeout))
    (with-open [writer (PrintWriter. (.getOutputStream socket) true)]
      (.println writer (pr-str (assoc payload :protocol-version 2 :token token)))
      (read-response (.getInputStream socket)))))

(defn- unix-send [{:keys [socket socket-path token]} payload request-timeout]
  (let [sock (or socket socket-path)
        op (future
             (with-open [channel (SocketChannel/open StandardProtocolFamily/UNIX)]
               (.connect channel (UnixDomainSocketAddress/of (str sock)))
               (with-open [writer (PrintWriter. (Channels/newOutputStream channel) true)]
                 (.println writer (pr-str (assoc payload :protocol-version 2 :token token)))
                 (read-response (Channels/newInputStream channel)))))
        res (deref op request-timeout ::timeout)]
    (if (= ::timeout res)
      (do
        (future-cancel op)
        (throw (java.net.SocketTimeoutException.)))
      res)))

(defn- raw-send [descriptor payload {:keys [connect-timeout request-timeout]
                                      :or {connect-timeout default-connect-timeout-ms
                                           request-timeout default-request-timeout-ms}}]
  (try
    (case (or (:transport descriptor) :unix)
      :unix (unix-send descriptor payload request-timeout)
      :tcp (tcp-send descriptor payload connect-timeout request-timeout))
    (catch java.util.concurrent.ExecutionException error
      (throw (or (.getCause error) error)))))

(defn- usable-descriptor? [{:keys [transport token port socket socket-path pid]}]
  (and (string? token)
       (integer? pid)
       (case (or transport :unix)
         :unix (string? (or socket socket-path))
         :tcp (integer? port)
         false)))

(defn probe
  "Probe global daemon reachability and version compatibility without mutating state."
  ([] (probe {}))
  ([opts]
   (let [runtime-dir (paths/runtime-dir opts)
         {:keys [exists? valid? value]} (lifecycle/descriptor-snapshot runtime-dir)]
     (cond
       (not exists?)
       {:status :absent :runtime-dir runtime-dir}

       (or (not valid?) (not (usable-descriptor? value)))
       {:status :unreachable :reason :invalid-descriptor :runtime-dir runtime-dir
        :descriptor value}

       (not (lifecycle/pid-alive? (:pid value)))
       {:status :unreachable :reason :dead-pid :runtime-dir runtime-dir
        :descriptor value}

       :else
       (let [compat (contract/global-compatibility value)]
         (try
           (let [pong (raw-send value {:op :ping} {:request-timeout 1500})]
             (if (= {:ok true :value :pong} pong)
               {:status (if (= :compatible compat) :ready :version-mismatch)
                :compatibility compat
                :descriptor value
                :runtime-dir runtime-dir}
               {:status :unreachable :reason :bad-ping :descriptor value
                :runtime-dir runtime-dir}))
           (catch Throwable error
             {:status :unreachable :reason :connect-failed
              :error (.getMessage error) :descriptor value
              :runtime-dir runtime-dir})))))))

(defn- await-exit? [pid timeout-ms]
  (when (integer? pid)
    (let [handle (.orElse (ProcessHandle/of (long pid)) nil)]
      (if-not handle
        true
        (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
          (loop []
            (cond
              (not (.isAlive ^ProcessHandle handle)) true
              (>= (System/currentTimeMillis) deadline) false
              :else (do (Thread/sleep 50) (recur)))))))))

(defn stop!
  "Gracefully stop the global daemon (or reclaim stale files if dead)."
  ([] (stop! {}))
  ([opts]
   (let [runtime-dir (paths/runtime-dir opts)
         {:keys [exists? valid? value]} (lifecycle/descriptor-snapshot runtime-dir)
         pid (when valid? (:pid value))]
     (if-not exists?
       (do
         (lifecycle/cleanup-stale-if-dead! runtime-dir)
         nil)
       (if (and valid? (usable-descriptor? value) (lifecycle/pid-alive? pid))
         (let [same-pid? (= (long pid) (lifecycle/current-pid))
               response (try
                          (raw-send value {:op :stop} {:request-timeout 10000})
                          (catch Throwable error
                            {:ok false :error (.getMessage error)}))]
           (when-not same-pid?
             (when-not (await-exit? pid 10000)
               (when-let [handle (.orElse (ProcessHandle/of (long pid)) nil)]
                 (.destroy ^ProcessHandle handle)
                 (when-not (await-exit? pid 3000)
                   (.destroyForcibly ^ProcessHandle handle)
                   (await-exit? pid 3000))))
             (lifecycle/cleanup-stale-if-dead! runtime-dir))
           (if (:ok response) response {:ok true :value :stopped}))
         (do
           (lifecycle/cleanup-stale-if-dead! runtime-dir)
           nil))))))

(defn- try-socket-trigger!
  "Briefly touch service.sock when present so systemd --user socket activation
  can materialize the daemon and write service.edn."
  [^Path runtime-dir]
  (let [sock (paths/socket-path runtime-dir)]
    (when (and (not (paths/windows?))
               (Files/exists sock (make-array LinkOption 0)))
      (try
        (with-open [ch (SocketChannel/open StandardProtocolFamily/UNIX)]
          (.connect ch (UnixDomainSocketAddress/of sock)))
        true
        (catch Throwable _ false)))))

(defn- spawn-daemon! [opts ^Path runtime-dir ^Path data-dir]
  (let [logs-dir (paths/logs-dir runtime-dir)
        log-path (.resolve logs-dir "daemon.log")]
    (paths/ensure-dir-0700! logs-dir)
    (logs/rotate-before-start! log-path {:log-max-bytes 10485760
                                         :log-retained-files 3})
    (let [cmd (or (:spawn-command opts) (spawn-command))
          builder (doto (ProcessBuilder. ^java.util.List (vec cmd))
                    (.redirectErrorStream true)
                    (.redirectOutput
                     (ProcessBuilder$Redirect/appendTo (.toFile log-path))))
          env (.environment builder)]
      (.put env "LLM_CONTEXT_RUNTIME_DIR" (str runtime-dir))
      (.put env "LLM_CONTEXT_DATA_DIR" (str data-dir))
      (when-let [install-dir (System/getenv "LLM_CONTEXT_INSTALL_DIR")]
        (.put env "LLM_CONTEXT_INSTALL_DIR" install-dir))
      (when-let [mode (System/getenv "LLM_CONTEXT_MODE")]
        (.put env "LLM_CONTEXT_MODE" mode))
      (when-let [disable (or (when (:disable-sidecars? opts) "1")
                             (System/getenv "LLM_CONTEXT_DISABLE_SIDECARS"))]
        (.put env "LLM_CONTEXT_DISABLE_SIDECARS" disable))
      (let [process (.start builder)
            deadline (+ (System/currentTimeMillis) start-timeout-ms)]
        (loop []
          (let [status (probe opts)]
            (cond
              (= :ready (:status status))
              (:descriptor status)

              (not (.isAlive process))
              (throw (ex-info (str "Global daemon exited during startup; inspect " log-path)
                              {:exit-code 1
                               :type :global-service/startup-failed
                               :exit-value (.exitValue process)
                               :log-path (str log-path)}))

              (>= (System/currentTimeMillis) deadline)
              (throw (ex-info (str "Timed out waiting for global daemon startup; inspect " log-path)
                              {:exit-code 1
                               :type :global-service/startup-timeout
                               :log-path (str log-path)}))

              :else
              (do (Thread/sleep 100) (recur)))))))))

(defn ensure-running!
  "Ensure a compatible global daemon is running using the flock bootstrap handshake."
  ([] (ensure-running! {}))
  ([opts]
   (let [runtime-dir (paths/runtime-dir opts)
         data-dir (paths/data-dir opts)
         initial (probe opts)]
     (case (:status initial)
       :ready (:descriptor initial)
       (do
         (when (= :version-mismatch (:status initial))
           (stop! opts))
         (when (:no-autostart? opts)
           (throw (ex-info "Global llm-context daemon is not running (--no-autostart)"
                           {:exit-code 1
                            :type :global-service/not-running
                            :runtime-dir (str runtime-dir)})))
         (lifecycle/with-start-lock
           runtime-dir
           start-timeout-ms
           (fn []
             (let [recheck (probe opts)]
               (cond
                 (= :ready (:status recheck))
                 (:descriptor recheck)

                 (= :version-mismatch (:status recheck))
                 (do
                   (stop! opts)
                   (spawn-daemon! opts runtime-dir data-dir))

                 :else
                 (let [socket-triggered? (and (= :absent (:status recheck))
                                              (try-socket-trigger! runtime-dir))
                       after-trigger
                       (when socket-triggered?
                         (let [deadline (+ (System/currentTimeMillis) start-timeout-ms)]
                           (loop []
                             (let [p (probe opts)]
                               (cond
                                 (= :ready (:status p)) (:descriptor p)
                                 (>= (System/currentTimeMillis) deadline) nil
                                 :else (do (Thread/sleep 50) (recur)))))))]
                   (or after-trigger
                       (do
                         (lifecycle/cleanup-stale-if-dead! runtime-dir)
                         (spawn-daemon! opts runtime-dir data-dir)))))))))))))

(defn request!
  "Send one Protocol v2 request to the global daemon, auto-starting if needed."
  ([workspace-context payload] (request! workspace-context payload {}))
  ([workspace-context payload {:keys [ensure-running? request-timeout]
                               :or {ensure-running? true
                                    request-timeout default-request-timeout-ms}
                               :as opts}]
   (let [descriptor (if ensure-running?
                      (ensure-running! opts)
                      (let [p (probe opts)]
                        (when (= :ready (:status p))
                          (:descriptor p))))]
     (if-not descriptor
       nil
       (let [full-payload (cond-> (assoc payload :protocol-version 2)
                            workspace-context
                            (assoc :workspace-root (:root-str workspace-context))
                            (:repo-id opts)
                            (assoc :repo-id (:repo-id opts)))]
         (try
           (raw-send descriptor full-payload opts)
           (catch java.net.SocketTimeoutException _
             {:ok false
              :error (str "Global daemon request timed out after " request-timeout " ms")
              :exit-code 1
              :type :service/timeout})
           (catch java.net.ConnectException _
             {:ok false
              :error "Global daemon endpoint is unreachable"
              :exit-code 1
              :type :service/unreachable})
           (catch java.io.IOException error
             {:ok false
              :error (str "Global daemon communication failed: " (.getMessage error))
              :exit-code 1
              :type :service/io-error})))))))
