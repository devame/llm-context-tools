(ns llm-context.service.contract
  "Versioned resident-service descriptor and RPC contract."
  (:require [llm-context.version :as version]))

(def protocol-version 1)
(def global-protocol-version 2)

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
  {:version version/value
   :application-version version/value
   :protocol-version global-protocol-version})

(defn global-compatibility [descriptor]
  (cond
    (nil? descriptor) :absent
    (not= global-protocol-version (:protocol-version descriptor)) :protocol-mismatch
    (not= version/value (or (:version descriptor) (:application-version descriptor))) :version-mismatch
    :else :compatible))
