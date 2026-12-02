(ns llm-context.service.lifecycle
  "Ownership and durable state for the project-local resident service.

  The OS-backed file lock is the source of truth. Descriptor and socket files
  are advertisements which may survive an abrupt process death."
  (:require [llm-context.daemon.common :as daemon-common]
            [llm-context.service.transport :as transport])
  (:import [java.nio.file Files Path]))

(defn descriptor-path ^Path [project]
  (.resolve ^Path (:state-dir project) "service.edn"))

(defn lock-path ^Path [project]
  (.resolve ^Path (:state-dir project) "service.lock"))

(defn try-acquire!
  "Try to acquire exclusive service ownership. Return a closeable lease or
  nil when a live process in this JVM or another process owns the project."
  [project]
  (daemon-common/try-acquire-lock! (lock-path project)))

(defn acquire!
  "Acquire exclusive service ownership or fail without waiting."
  [project]
  (or (try-acquire! project)
      (throw
       (ex-info "A service already owns this project"
                {:exit-code 2 :type :service/already-owned}))))

(defn descriptor-snapshot
  "Read the descriptor once, preserving its exact content for compare-and-
  delete recovery. Invalid EDN is represented explicitly rather than hidden."
  [project]
  (daemon-common/descriptor-snapshot (descriptor-path project)))

(defn write-descriptor!
  "Atomically publish a complete, owner-only service descriptor."
  [project descriptor]
  (daemon-common/write-descriptor! (descriptor-path project) descriptor))

(defn- canonical-socket-for [project descriptor]
  (when (and (= :unix (:transport descriptor))
             (= (str (transport/socket-path project))
                (:socket-path descriptor)))
    (transport/socket-path project)))

(defn reclaim-stale!
  "Reclaim one unreachable descriptor snapshot when no process owns the
  project service lock. The descriptor is re-read under the lock so a newer
  service advertisement can never be deleted by an older client."
  [project expected-content]
  (if-let [lease (try-acquire! project)]
    (with-open [_ lease]
      (let [{:keys [exists? content value]} (descriptor-snapshot project)]
        (cond
          (not exists?) {:status :absent}
          (not= expected-content content) {:status :changed}
          :else
          (do
            (Files/deleteIfExists (descriptor-path project))
            (when-let [^Path sock (canonical-socket-for project value)]
              (Files/deleteIfExists sock))
            {:status :reclaimed}))))
    {:status :owned}))

(defn delete-owned!
  "Delete service advertisements only when they still belong to instance-id.
  Callers must already own the service lock."
  [project instance-id]
  (daemon-common/delete-owned!
   (descriptor-path project)
   instance-id
   #(canonical-socket-for project %)))
