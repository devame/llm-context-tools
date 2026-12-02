(ns llm-context.export
  (:require [clojure.data.json :as json]
            [clojure.string :as str]
            [datalevin.core :as d]
            [datalevin.db]
            [llm-context.graph.read :as graph-read]
            [llm-context.query :as query]
            [llm-context.store :as store]))

(def schema-version 1)

(def ^:private source-pattern
  [:source/start-line :source/start-column
   :source/end-line :source/end-column :source/snippet])

(def ^:private export-patterns
  {:entity.type/file
   [:entity/type :file/id :file/path :file/language :file/content-hash
    :file/size :file/modified-at]

   :entity.type/symbol
   (into [:entity/type :symbol/id :symbol/name :symbol/qualified-name
          :symbol/kind :symbol/signature :symbol/doc :symbol/file]
         source-pattern)

   :entity.type/edge
   (into [:entity/type :edge/id :edge/kind :edge/target-text
          :edge/resolution :edge/confidence :edge/from :edge/to]
         source-pattern)

   :entity.type/effect
   (into [:entity/type :effect/id :effect/kind :effect/detail
          :effect/confidence :effect/symbol]
         source-pattern)})

(defn- flatten-reference [entity reference output-key ^java.util.HashMap eid->id]
  (let [target (get entity reference)
        resolved (when target
                   (if (map? target)
                     (or (when-let [eid (:db/id target)] (.get eid->id eid))
                         (:file/id target)
                         (:symbol/id target)
                         (:topic/id target))
                     target))]
    (cond-> (dissoc entity reference)
      resolved (assoc output-key resolved))))

(defn- export-record [entity eid->id]
  (case (:entity/type entity)
    :entity.type/symbol
    (flatten-reference entity :symbol/file :symbol/file eid->id)

    :entity.type/edge
    (-> entity
        (flatten-reference :edge/from :edge/from eid->id)
        (flatten-reference :edge/to :edge/to eid->id))

    :entity.type/effect
    (flatten-reference entity :effect/symbol :effect/symbol eid->id)

    entity))

(defn entities [graph]
  (let [db (store/database graph)
        concrete? (instance? datalevin.db.DB db)
        ^java.util.HashMap eid->id
        (let [m (java.util.HashMap.)]
          (when concrete?
            (doseq [attr [:file/id :symbol/id :topic/id]]
              (doseq [datom (d/datoms db :ave attr)]
                (.put m (:e datom) (:v datom)))))
          m)
        eids-for-type
        (fn [type]
          (if concrete?
            (mapv :e (d/datoms db :ave :entity/type type))
            (d/q '[:find [?entity ...]
                   :in $ ?type
                   :where [?entity :entity/type ?type]]
                 db type)))]
    (->> export-patterns
         (mapcat (fn [[type pattern]]
                   (when-let [eids (seq (eids-for-type type))]
                     (map #(export-record % eid->id)
                          (d/pull-many db pattern eids)))))
         (sort-by (juxt :entity/type #(or (:file/id %) (:symbol/id %)
                                         (:edge/id %) (:effect/id %))))
         vec)))

(defn- keyword-string [value]
  (if-let [namespace (namespace value)]
    (str namespace "/" (name value))
    (name value)))

(defn json-ready [value]
  (cond
    (keyword? value) (keyword-string value)
    (map? value) (into (sorted-map)
                       (map (fn [[key item]]
                              [(if (keyword? key) (keyword-string key) (str key))
                               (json-ready item)])) value)
    (sequential? value) (mapv json-ready value)
    (set? value) (mapv json-ready (sort value))
    :else value))

(defn summary-markdown [graph]
  (let [db (store/database graph)
        stats (query/stats graph)
        entries (graph-read/summary-entry-points db)
        effects (graph-read/summary-effects db)
        unresolved-count (+ (long (get-in stats [:reference-classification :unresolved] 0))
                            (long (get-in stats [:reference-classification :ambiguous] 0)))]
    (str "# Semantic graph summary\n\n"
         "Generated from the Datalevin graph; no claims are inferred beyond stored facts.\n\n"
         "## Counts\n\n"
         "- Files: " (:files stats) "\n"
         "- Symbols: " (:symbols stats) "\n"
         "- Relationships: " (:edges stats) "\n"
         "- Effects: " (:effects stats) "\n"
         "- Unresolved or ambiguous relationships: " unresolved-count "\n\n"
         "## Languages\n\n"
         (if (seq (:languages stats))
           (str/join "\n" (for [[language count] (:languages stats)]
                              (str "- " (name language) ": " count)))
           "None")
         "\n\n## Entry points\n\n"
         (if (seq entries)
           (str/join "\n" (for [{:keys [qualified-name file line]} entries]
                              (str "- `" qualified-name "` — `" file ":" line "`")))
           "None")
         "\n\n## Observed effects\n\n"
         (if (seq effects)
           (str/join "\n" (for [{:keys [kind symbol file line]} effects]
                              (str "- " (name kind) ": `" symbol "` at `"
                                   file ":" line "`")))
           "None")
         "\n")))

(defn render [graph format]
  (case format
    :edn (str (pr-str {:schema/version schema-version
                       :entities (entities graph)})
              "\n")
    :json (json/write-str (json-ready {:schema/version schema-version
                                       :entities (entities graph)}))
    :jsonl (str (str/join "\n" (map #(json/write-str (json-ready %))
                                     (entities graph))) "\n")
    :markdown (summary-markdown graph)
    (throw (ex-info (str "Unsupported export format: " (name format))
                    {:exit-code 2 :format format}))))
