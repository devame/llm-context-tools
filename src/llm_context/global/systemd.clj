(ns llm-context.global.systemd
  "Optional systemd --user socket and service unit templates and installer."
  (:require [clojure.string :as str]
            [llm-context.global.paths :as paths])
  (:import [java.nio.charset StandardCharsets]
           [java.nio.file Files LinkOption OpenOption Path Paths
            StandardOpenOption]
           [java.util.concurrent TimeUnit]))

(defn systemd-user-dir
  ([] (systemd-user-dir {}))
  ([opts]
   (let [override (or (:systemd-dir opts)
                      (let [env (System/getenv "LLM_CONTEXT_SYSTEMD_USER_DIR")]
                        (when-not (str/blank? env) env)))]
     (if override
       (.normalize (.toAbsolutePath (Paths/get (str override) (make-array String 0))))
       (.resolve (Paths/get (System/getProperty "user.home") (make-array String 0))
                 ".config/systemd/user")))))

(defn render-socket-unit []
  (str "[Unit]\n"
       "Description=llm-context Global Semantic Daemon Socket\n\n"
       "[Socket]\n"
       "ListenStream=%t/llm-context/service.sock\n"
       "SocketMode=0600\n"
       "DirectoryMode=0700\n"
       "RemoveOnStop=yes\n\n"
       "[Install]\n"
       "WantedBy=sockets.target\n"))

(defn render-service-unit
  ([] (render-service-unit nil))
  ([executable]
   (let [exec (if (and (string? executable) (not (str/blank? executable)))
                executable
                "%h/.local/bin/llm-context")]
     (str "[Unit]\n"
          "Description=llm-context Global Semantic Daemon\n"
          "Requires=llm-context.socket\n"
          "After=llm-context.socket\n\n"
          "[Service]\n"
          "Type=simple\n"
          "ExecStart=" exec " service foreground --global --systemd-socket\n"
          "Restart=on-failure\n"
          "RestartSec=2\n"
          "TimeoutStopSec=15\n\n"
          "[Install]\n"
          "WantedBy=default.target\n"))))

(defn- run-systemctl [args]
  (try
    (let [proc (-> (ProcessBuilder. ^java.util.List (into ["systemctl" "--user"] args))
                   (.redirectErrorStream true)
                   .start)
          finished? (.waitFor proc 10 TimeUnit/SECONDS)
          out (String. (.readAllBytes (.getInputStream proc)) StandardCharsets/UTF_8)]
      {:ok? (and finished? (zero? (.exitValue proc)))
       :exit (when finished? (.exitValue proc))
       :output out})
    (catch Throwable error
      {:ok? false :error (.getMessage error)})))

(defn install!
  "Write systemd --user socket and service units, optionally enabling the socket."
  ([] (install! {}))
  ([{:keys [enable? executable] :as opts}]
   (let [dir (systemd-user-dir opts)
         socket-file (.resolve dir "llm-context.socket")
         service-file (.resolve dir "llm-context.service")]
     (paths/ensure-dir-0700! dir)
     (Files/writeString socket-file (render-socket-unit)
                        (into-array OpenOption [StandardOpenOption/CREATE
                                                StandardOpenOption/TRUNCATE_EXISTING
                                                StandardOpenOption/WRITE]))
     (Files/writeString service-file (render-service-unit executable)
                        (into-array OpenOption [StandardOpenOption/CREATE
                                                StandardOpenOption/TRUNCATE_EXISTING
                                                StandardOpenOption/WRITE]))
     (let [systemctl-results
           (when enable?
             (let [reload (run-systemctl ["daemon-reload"])
                   enable (run-systemctl ["enable" "--now" "llm-context.socket"])]
               {:daemon-reload reload :enable enable}))]
       (cond-> {:socket-unit (str socket-file)
                :service-unit (str service-file)
                :enabled? (boolean enable?)}
         systemctl-results (assoc :systemctl systemctl-results))))))

(defn uninstall!
  "Disable and remove systemd --user socket and service units."
  ([] (uninstall! {}))
  ([{:keys [skip-systemctl?] :as opts}]
   (let [dir (systemd-user-dir opts)
         socket-file (.resolve dir "llm-context.socket")
         service-file (.resolve dir "llm-context.service")]
     (when-not skip-systemctl?
       (run-systemctl ["disable" "--now" "llm-context.socket" "llm-context.service"]))
     (let [removed (cond-> []
                     (Files/deleteIfExists socket-file) (conj (str socket-file))
                     (Files/deleteIfExists service-file) (conj (str service-file)))]
       (when-not skip-systemctl?
         (run-systemctl ["daemon-reload"]))
       {:removed removed}))))
