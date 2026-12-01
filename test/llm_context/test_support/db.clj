(ns llm-context.test-support.db
  (:require [datalevin.core :as d]))

(def operation-keys
  [:query :entity :pull :pull-many :transact])

(defn empty-counts []
  (zipmap operation-keys (repeat 0)))

(defn prepared-kind
  "Resolve whether a Datalevin PreparedRead object is a :query or :pull."
  [local-kinds prepared]
  (or (.get ^java.util.Map local-kinds prepared)
      (when-let [v (try (requiring-resolve 'llm-context.graph.read/prepared-kinds)
                        (catch Throwable _ nil))]
        (.get ^java.util.Map @v prepared))
      :query))

(defmacro with-operation-counts
  "Evaluate body with Datalevin's public operations counted. Returns a map
  containing :value and :counts. The original functions are captured before
  with-redefs so Datalevin internals are not recursively wrapped."
  [& body]
  `(let [counts# (atom (empty-counts))
         local-kinds# (java.util.Collections/synchronizedMap (java.util.WeakHashMap.))
         query# d/q
         entity# d/entity
         pull# d/pull
         pull-many# d/pull-many
         transact# d/transact!
         prepare-q# d/prepare-q
         prepare-pull# d/prepare-pull
         execute-prepared# d/execute-prepared]
     (with-redefs [d/q (fn [& args#]
                         (swap! counts# update :query inc)
                         (apply query# args#))
                   d/entity (fn [& args#]
                              (swap! counts# update :entity inc)
                              (apply entity# args#))
                   d/pull (fn [& args#]
                            (swap! counts# update :pull inc)
                            (apply pull# args#))
                   d/pull-many (fn [& args#]
                                 (swap! counts# update :pull-many inc)
                                 (apply pull-many# args#))
                   d/transact! (fn [& args#]
                                 (swap! counts# update :transact inc)
                                 (apply transact# args#))
                   d/prepare-q (fn [& args#]
                                 (let [p# (apply prepare-q# args#)]
                                   (.put ^java.util.Map local-kinds# p# :query)
                                   p#))
                   d/prepare-pull (fn [& args#]
                                    (let [p# (apply prepare-pull# args#)]
                                      (.put ^java.util.Map local-kinds# p# :pull)
                                      p#))
                   d/execute-prepared (fn [prepared# & more#]
                                        (swap! counts# update (prepared-kind local-kinds# prepared#) inc)
                                        (apply execute-prepared# prepared# more#))]
       (let [value# (do ~@body)]
         {:value value#
          :counts @counts#}))))

(defn completes-while-monitor-held?
  "Return true when operation completes while another thread owns monitor."
  [monitor operation timeout-ms]
  (let [acquired (promise)
        release (promise)
        holder (future
                 (locking monitor
                   (deliver acquired true)
                   @release))]
    (deref acquired timeout-ms false)
    (let [work (future (operation))
          outcome (deref work timeout-ms ::timeout)]
      (deliver release true)
      (deref holder timeout-ms nil)
      (when (= ::timeout outcome)
        (future-cancel work))
      (not= ::timeout outcome))))
