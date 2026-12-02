(ns llm-context.analysis.effects
  (:require [clojure.string :as str]
            [llm-context.model.ids :as ids]))

(def patterns
  {:language/clojure
   [{:match #"^(?:clojure\.core/)?slurp$"
     :kind :effect.kind/file-read :confidence 0.99}
    {:match #"^(?:clojure\.core/)?spit$"
     :kind :effect.kind/file-write :confidence 0.99}
    {:match #"^(?:clojure\.core/)?(?:println|print|prn)$"
     :kind :effect.kind/logging :confidence 0.98}
    {:match #"^(?:clojure\.java\.shell/)?sh$"
     :kind :effect.kind/process :confidence 0.97}
    {:match #"^(?:next\.jdbc/)?execute!$"
     :kind :effect.kind/database-write :confidence 0.75}
    {:match #"^(?:datalevin\.core|datascript\.core)/transact!$"
     :kind :effect.kind/database-write :confidence 0.96}]

   :language/clojurescript
   [{:match #"^(?:cljs\.core/)?(?:swap!|reset!)$"
     :kind :effect.kind/global-mutation :confidence 0.99}
    {:match #"^(?:cljs\.core/)?(?:println|print|prn)$"
     :kind :effect.kind/logging :confidence 0.98}
    {:match #"^(?:js/)?fetch$"
     :kind :effect.kind/network :confidence 0.9}
    {:match #"^(?:datascript\.core|posh\.reagent|posh\.core)/transact!$"
     :kind :effect.kind/database-write :confidence 0.96}
    {:match #"^(?:js/)?Worker\.$"
     :kind :effect.kind/process :confidence 0.90}
    {:match #"^(?:js/)?(?:XMLHttpRequest\.|WebSocket\.|EventSource\.|(?:navigator\.)?sendBeacon)$"
     :kind :effect.kind/network :confidence 0.90}
    {:match #"^(?:js/)?(?:localStorage|sessionStorage|indexedDB)(?:/.*)?$"
     :kind :effect.kind/database-write :confidence 0.88}]

   :language/clojure-common
   [{:match #"^(?:(?:clojure|cljs)\.core/)?(?:swap!|reset!)$"
     :kind :effect.kind/global-mutation :confidence 0.99}
    {:match #"^(?:(?:clojure|cljs)\.core/)?(?:println|print|prn)$"
     :kind :effect.kind/logging :confidence 0.98}
    {:match #"^(?:datascript\.core|posh\.reagent|posh\.core)/transact!$"
     :kind :effect.kind/database-write :confidence 0.96}]

   :language/janet
   [{:match #"^slurp$"
     :kind :effect.kind/file-read :confidence 0.99}
    {:match #"^(?:spit|file/write)$"
     :kind :effect.kind/file-write :confidence 0.99}
    {:match #"^file/read$"
     :kind :effect.kind/file-read :confidence 0.99}
    {:match #"^(?:print|printf|prin|prinf|pp|eprint|eprintf)$"
     :kind :effect.kind/logging :confidence 0.96}
    {:match #"^(?:os/spawn|os/execute|file/popen)$"
     :kind :effect.kind/process :confidence 0.98}
    {:match #"^net/(?:connect|listen|accept|read|write)$"
     :kind :effect.kind/network :confidence 0.9}]})

(defn- has-whitespace? [^String s]
  (let [len (.length s)]
    (loop [i (int 0)]
      (when (< i len)
        (if (Character/isWhitespace (.charAt s i))
          true
          (recur (unchecked-inc-int i)))))))

(defn- normalize-target [target]
  (if (and (string? target) (not (has-whitespace? target)))
    target
    (-> (str target)
        str/trim
        (str/replace #"\s+" ""))))

(def ^:private pattern-cache (java.util.HashMap. 256))
(def ^:private cache-lock (Object.))
(def ^:private no-match ::none)

(defn- matching-pattern [language target]
  (let [k [language target]
        cached (locking cache-lock (.get pattern-cache k))]
    (cond
      (identical? cached no-match) nil
      (some? cached) cached
      :else
      (let [normalized (normalize-target target)
            found (some #(when (re-matches (:match %) normalized) %) (get patterns language))]
        (locking cache-lock
          (when (< (.size pattern-cache) 4096)
            (.put pattern-cache k (or found no-match))))
        found))))

(defn analyze
  "Convert only high-signal call facts into evidence-backed effect entities.
  Unknown and unqualified names are intentionally omitted rather than guessed."
  [language edges]
  (->> edges
       (keep (fn [edge]
               (when (and (= :edge.kind/calls (:edge/kind edge))
                          (:edge/from edge))
                 (when-let [{:keys [kind confidence]}
                            (matching-pattern language (:edge/target-text edge))]
                   (let [parts {:kind kind
                                :symbol-id (:edge/from edge)
                                :detail (:source/snippet edge)
                                :start-line (:source/start-line edge)
                                :start-column (:source/start-column edge)}]
                     (merge {:entity/type :entity.type/effect
                             :effect/id (ids/effect-id parts)
                             :effect/kind kind
                             :effect/symbol (:edge/from edge)
                             :effect/detail (or (:source/snippet edge)
                                                (:edge/target-text edge))
                             :effect/confidence confidence
                             :entity/evidence :resolved-external-call
                             :entity/analyzer :effect-analysis
                             :entity/record-kind :entity.type/effect}
                            (select-keys edge [:source/start-line :source/start-column
                                               :source/end-line :source/end-column
                                               :source/start-byte :source/end-byte
                                               :source/snippet])))))))
       vec))
