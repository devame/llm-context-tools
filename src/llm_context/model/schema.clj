(ns llm-context.model.schema
  (:require [clojure.spec.alpha :as s]
            [clojure.string :as str]
            [llm-context.lexical :as lexical]))

(def graph-format-version 5)
(def search-schema-version 4)

(def entity-types #{:entity.type/file :entity.type/symbol :entity.type/edge
                    :entity.type/reference :entity.type/topic
                    :entity.type/effect :entity.type/aggregate
                    :entity.type/membership})
(def symbol-kinds #{:symbol.kind/function :symbol.kind/method :symbol.kind/class
                    :symbol.kind/interface :symbol.kind/module :symbol.kind/namespace
                    :symbol.kind/macro :symbol.kind/protocol
                    :symbol.kind/multimethod :symbol.kind/variable
                    :symbol.kind/constant :symbol.kind/type})
(def edge-kinds #{:edge.kind/calls :edge.kind/imports :edge.kind/extends
                  :edge.kind/implements :edge.kind/references :edge.kind/contains
                  :edge.kind/macro-invokes :edge.kind/protocol-implements
                  :edge.kind/event-dispatches :edge.kind/subscribes
                  :edge.kind/topic-registers :edge.kind/state-reads
                  :edge.kind/state-writes})
(def resolution-states #{:resolution/exact})
(def effect-kinds #{:effect.kind/file-read :effect.kind/file-write
                    :effect.kind/network :effect.kind/database-read
                    :effect.kind/database-write :effect.kind/process
                    :effect.kind/environment-read :effect.kind/global-mutation
                    :effect.kind/logging :effect.kind/unknown})
(def platforms #{:clj :cljs :janet :data})
(def symbol-scopes
  #{:scope/namespace :scope/module :scope/top-level :scope/method})
(def symbol-roles
  #{:role/definition :role/macro :role/protocol :role/method
    :role/variable :role/namespace :role/module})
(def reference-classifications
  #{:external :dynamic :ambiguous :unresolved})
(def topic-kinds
  #{:event :subscription :effect :coeffect :state-key})
(def aggregate-kinds
  #{:aggregate.kind/literal-set :aggregate.kind/literal-vector
    :aggregate.kind/literal-list :aggregate.kind/literal-map})
(def aggregate-completeness
  #{:complete-static :complete-resolved :partial-static :dynamic :unknown})
(def membership-value-kinds
  #{:string :keyword :symbol :number :boolean :nil :character
    :map :set :vector :list :other})

(s/def :entity/type entity-types)
(s/def :file/id (s/and string? #(str/starts-with? % "file:")))
(s/def :file/path (s/and string? seq))
(s/def :file/language keyword?)
(s/def :file/content-hash (s/and string? #(str/starts-with? % "sha256:")))
(s/def :file/size nat-int?)
(s/def :file/modified-at int?)
(s/def :file/semantic-hash
  (s/and string? #(str/starts-with? % "sha256:")))

(s/def :symbol/id (s/and string? #(str/starts-with? % "symbol:")))
(s/def :symbol/name (s/and string? seq))
(s/def :symbol/qualified-name (s/and string? seq))
(s/def :symbol/kind symbol-kinds)
(s/def :symbol/file :file/id)
(s/def :symbol/platform platforms)
(s/def :symbol/analyzer keyword?)
(s/def :symbol/scope symbol-scopes)
(s/def :symbol/role symbol-roles)
(s/def :symbol/indexable? boolean?)
(s/def :symbol/protocol-name (s/and string? seq))
(s/def :symbol/private? boolean?)
(s/def :symbol/macro? boolean?)
(s/def :symbol/arglists string?)
(s/def :symbol/signature string?)
(s/def :symbol/doc string?)
(s/def :symbol/literals (s/and string? seq))
(s/def :symbol/body-terms (s/and string? seq))
(s/def :symbol/search-text (s/and string? seq))

(s/def :edge/id (s/and string? #(str/starts-with? % "edge:")))
(s/def :edge/kind edge-kinds)
(s/def :edge/from :symbol/id)
(s/def :edge/to (s/or :symbol :symbol/id :topic :topic/id))
(s/def :edge/target-text (s/and string? seq))
(s/def :edge/resolution resolution-states)
(s/def :edge/confidence (s/and number? #(<= 0.0 (double %) 1.0)))
(s/def :edge/evidence keyword?)

(s/def :reference/id (s/and string? #(str/starts-with? % "reference:")))
(s/def :reference/symbol :symbol/id)
(s/def :reference/kind edge-kinds)
(s/def :reference/target-text (s/and string? seq))
(s/def :reference/qualified-target (s/and string? seq))
(s/def :reference/classification reference-classifications)
(s/def :reference/evidence keyword?)

(s/def :topic/id (s/and string? #(str/starts-with? % "topic:")))
(s/def :topic/kind topic-kinds)
(s/def :topic/key string?)
(s/def :topic/platform platforms)

(s/def :effect/id (s/and string? #(str/starts-with? % "effect:")))
(s/def :effect/kind effect-kinds)
(s/def :effect/symbol :symbol/id)
(s/def :effect/detail string?)
(s/def :effect/confidence (s/and number? #(<= 0.0 (double %) 1.0)))

(s/def :aggregate/id (s/and string? #(str/starts-with? % "aggregate:")))
(s/def :aggregate/name (s/and string? seq))
(s/def :aggregate/kind aggregate-kinds)
(s/def :aggregate/owner :symbol/id)
(s/def :aggregate/file :file/id)
(s/def :aggregate/completeness aggregate-completeness)
(s/def :aggregate/member-count nat-int?)
(s/def :aggregate/member-kind keyword?)
(s/def :aggregate/analyzer keyword?)
(s/def :aggregate/search-text (s/and string? seq))

(s/def :membership/id
  (s/and string? #(str/starts-with? % "membership:")))
(s/def :membership/aggregate :aggregate/id)
(s/def :membership/key string?)
(s/def :membership/value string?)
(s/def :membership/value-kind membership-value-kinds)
(s/def :membership/ordinal nat-int?)
(s/def :membership/evidence keyword?)

(s/def :source/start-line pos-int?)
(s/def :source/start-column pos-int?)
(s/def :source/end-line pos-int?)
(s/def :source/end-column pos-int?)
(s/def :source/snippet string?)
(s/def :source/start-byte nat-int?)
(s/def :source/end-byte nat-int?)

;; Datalevin does not have a portable arbitrary-EDN value type. Provenance is
;; therefore normalized into deterministic, queryable scalar attributes rather
;; than serialized as an opaque map.
(s/def :entity/evidence keyword?)
(s/def :entity/analyzer keyword?)
(s/def :entity/record-kind keyword?)

(def source-line-range-keys
  [:source/start-line :source/start-column
   :source/end-line :source/end-column])

(def source-byte-range-keys
  [:source/start-byte :source/end-byte])

(def source-range-keys
  (into source-line-range-keys source-byte-range-keys))

(defn valid-optional-source-range?
  "Compatibility predicate for persisted source coordinates. Existing
  analyzers may still emit partial line/column observations. A format-3 byte
  range, when present, is always a complete ordered pair and accompanies a
  complete line/column range."
  [entity]
  (let [has-sl? (contains? entity :source/start-line)
        has-sc? (contains? entity :source/start-column)
        has-el? (contains? entity :source/end-line)
        has-ec? (contains? entity :source/end-column)
        complete-lines? (and has-sl? has-sc? has-el? has-ec?)
        has-sb? (contains? entity :source/start-byte)
        has-eb? (contains? entity :source/end-byte)]
    (and (= has-sb? has-eb?)
         (or (not complete-lines?)
             (let [sl (:source/start-line entity)
                   el (:source/end-line entity)]
               (or (< sl el)
                   (and (= sl el)
                        (<= (:source/start-column entity)
                            (:source/end-column entity))))))
         (or (not has-sb?)
             (and complete-lines?
                  (<= (:source/start-byte entity)
                      (:source/end-byte entity)))))))

(s/def ::file
  (s/keys :req [:entity/type :file/id :file/path :file/language
                :file/content-hash :file/size :file/modified-at]
          :opt [:file/semantic-hash]))
(s/def ::symbol
  (s/and (s/keys :req [:entity/type :symbol/id :symbol/name
                       :symbol/qualified-name :symbol/kind :symbol/file
                       :symbol/platform :symbol/analyzer :symbol/scope
                       :symbol/role :symbol/indexable?]
                 :opt [:symbol/signature :symbol/doc
                       :symbol/literals
                       :symbol/body-terms
                       :symbol/search-text
                       :symbol/private? :symbol/macro? :symbol/arglists
                       :symbol/protocol-name
                       :source/start-line :source/start-column
                       :source/end-line :source/end-column
                       :source/start-byte :source/end-byte
                       :entity/evidence :entity/analyzer :entity/record-kind])
         valid-optional-source-range?))
(s/def ::edge
  (s/and
   (s/keys :req [:entity/type :edge/id :edge/kind :edge/from :edge/to
                 :edge/target-text :edge/resolution :edge/confidence
                 :edge/evidence]
           :opt [:source/start-line :source/start-column
                 :source/end-line :source/end-column
                 :source/start-byte :source/end-byte :source/snippet
                 :entity/evidence :entity/analyzer :entity/record-kind])
   #(= :resolution/exact (:edge/resolution %))
   #(= 1.0 (double (:edge/confidence %)))
   valid-optional-source-range?))
(s/def ::reference
  (s/and
   (s/keys :req [:entity/type :reference/id :reference/symbol
                 :reference/kind :reference/target-text
                 :reference/classification :reference/evidence]
           :opt [:reference/qualified-target
                 :source/start-line :source/start-column
                 :source/end-line :source/end-column
                 :source/start-byte :source/end-byte :source/snippet
                 :entity/evidence :entity/analyzer :entity/record-kind])
   valid-optional-source-range?))
(s/def ::topic
  (s/keys :req [:entity/type :topic/id :topic/kind :topic/key
                :topic/platform]))
(s/def ::effect
  (s/and
   (s/keys :req [:entity/type :effect/id :effect/kind :effect/symbol
                 :effect/detail :effect/confidence]
           :opt [:source/start-line :source/start-column
                 :source/end-line :source/end-column
                 :source/start-byte :source/end-byte :source/snippet
                 :entity/evidence :entity/analyzer :entity/record-kind])
   valid-optional-source-range?))
(s/def ::aggregate
  (s/and
   (s/keys :req [:entity/type :aggregate/id :aggregate/name
                 :aggregate/kind :aggregate/owner :aggregate/file
                 :aggregate/completeness :aggregate/member-count
                 :aggregate/member-kind :aggregate/analyzer]
           :opt [:aggregate/search-text
                 :source/start-line :source/start-column
                 :source/end-line :source/end-column
                 :source/start-byte :source/end-byte])
   valid-optional-source-range?))
(s/def ::membership
  (s/and
   (s/keys :req [:entity/type :membership/id :membership/aggregate
                 :membership/value :membership/value-kind
                 :membership/ordinal :membership/evidence]
           :opt [:membership/key
                 :source/start-line :source/start-column
                 :source/end-line :source/end-column
                 :source/start-byte :source/end-byte])
   valid-optional-source-range?))

(def entity-specs
  {:entity.type/file ::file
   :entity.type/symbol ::symbol
   :entity.type/edge ::edge
   :entity.type/reference ::reference
   :entity.type/topic ::topic
   :entity.type/effect ::effect
   :entity.type/aggregate ::aggregate
   :entity.type/membership ::membership})

(defn- pos-str? [v]
  (and (string? v) (pos? (.length ^String v))))

(defn- file-id-str? [v]
  (and (string? v) (.startsWith ^String v "file:")))

(defn- symbol-id-str? [v]
  (and (string? v) (.startsWith ^String v "symbol:")))

(defn- sha256-str? [v]
  (and (string? v) (.startsWith ^String v "sha256:")))

(defn- edge-id-str? [v]
  (and (string? v) (.startsWith ^String v "edge:")))

(defn- reference-id-str? [v]
  (and (string? v) (.startsWith ^String v "reference:")))

(defn- topic-id-str? [v]
  (and (string? v) (.startsWith ^String v "topic:")))

(defn- effect-id-str? [v]
  (and (string? v) (.startsWith ^String v "effect:")))

(defn- aggregate-id-str? [v]
  (and (string? v) (.startsWith ^String v "aggregate:")))

(defn- membership-id-str? [v]
  (and (string? v) (.startsWith ^String v "membership:")))

(defn- edge-target-id? [v]
  (and (string? v)
       (or (.startsWith ^String v "symbol:")
           (.startsWith ^String v "topic:"))))

(defn- exact-resolution? [v]
  (= :resolution/exact v))

(defn- unit-confidence-one? [v]
  (and (number? v) (= 1.0 (double v))))

(defn- unit-confidence? [v]
  (and (number? v)
       (let [d (double v)]
         (and (<= 0.0 d) (<= d 1.0)))))

(defn- symbol-kind-ok? [v] (contains? symbol-kinds v))
(defn- platform-ok? [v] (contains? platforms v))
(defn- symbol-scope-ok? [v] (contains? symbol-scopes v))
(defn- symbol-role-ok? [v] (contains? symbol-roles v))
(defn- edge-kind-ok? [v] (contains? edge-kinds v))
(defn- ref-class-ok? [v] (contains? reference-classifications v))
(defn- topic-kind-ok? [v] (contains? topic-kinds v))
(defn- effect-kind-ok? [v] (contains? effect-kinds v))
(defn- agg-kind-ok? [v] (contains? aggregate-kinds v))
(defn- agg-comp-ok? [v] (contains? aggregate-completeness v))
(defn- mem-kind-ok? [v] (contains? membership-value-kinds v))

(defn- opt-ok? [m k pred]
  (let [v (get m k ::absent)]
    (or (identical? v ::absent) (pred v))))

(defn- req-ok? [m k pred]
  (let [v (get m k ::absent)]
    (and (not (identical? v ::absent)) (pred v))))

(defn- opt-source-range-values-valid? [e]
  (and (opt-ok? e :source/start-line pos-int?)
       (opt-ok? e :source/start-column pos-int?)
       (opt-ok? e :source/end-line pos-int?)
       (opt-ok? e :source/end-column pos-int?)
       (opt-ok? e :source/start-byte nat-int?)
       (opt-ok? e :source/end-byte nat-int?)
       (valid-optional-source-range? e)))

(defn- opt-provenance-valid? [e]
  (and (opt-ok? e :entity/evidence keyword?)
       (opt-ok? e :entity/analyzer keyword?)
       (opt-ok? e :entity/record-kind keyword?)))

(defn- fast-valid-entity? [e]
  (and (map? e)
       (case (:entity/type e)
         :entity.type/file
         (and (req-ok? e :file/id file-id-str?)
              (req-ok? e :file/path pos-str?)
              (req-ok? e :file/language keyword?)
              (req-ok? e :file/content-hash sha256-str?)
              (req-ok? e :file/size nat-int?)
              (req-ok? e :file/modified-at int?)
              (opt-ok? e :file/semantic-hash sha256-str?))

         :entity.type/symbol
         (and (req-ok? e :symbol/id symbol-id-str?)
              (req-ok? e :symbol/name pos-str?)
              (req-ok? e :symbol/qualified-name pos-str?)
              (req-ok? e :symbol/kind symbol-kind-ok?)
              (req-ok? e :symbol/file file-id-str?)
              (req-ok? e :symbol/platform platform-ok?)
              (req-ok? e :symbol/analyzer keyword?)
              (req-ok? e :symbol/scope symbol-scope-ok?)
              (req-ok? e :symbol/role symbol-role-ok?)
              (req-ok? e :symbol/indexable? boolean?)
              (opt-ok? e :symbol/signature string?)
              (opt-ok? e :symbol/doc string?)
              (opt-ok? e :symbol/literals pos-str?)
              (opt-ok? e :symbol/body-terms pos-str?)
              (opt-ok? e :symbol/search-text pos-str?)
              (opt-ok? e :symbol/private? boolean?)
              (opt-ok? e :symbol/macro? boolean?)
              (opt-ok? e :symbol/arglists string?)
              (opt-ok? e :symbol/protocol-name pos-str?)
              (opt-source-range-values-valid? e)
              (opt-provenance-valid? e))

         :entity.type/edge
         (and (req-ok? e :edge/id edge-id-str?)
              (req-ok? e :edge/kind edge-kind-ok?)
              (req-ok? e :edge/from symbol-id-str?)
              (req-ok? e :edge/to edge-target-id?)
              (req-ok? e :edge/target-text pos-str?)
              (req-ok? e :edge/resolution exact-resolution?)
              (req-ok? e :edge/confidence unit-confidence-one?)
              (req-ok? e :edge/evidence keyword?)
              (opt-ok? e :source/snippet string?)
              (opt-source-range-values-valid? e)
              (opt-provenance-valid? e))

         :entity.type/reference
         (and (req-ok? e :reference/id reference-id-str?)
              (req-ok? e :reference/symbol symbol-id-str?)
              (req-ok? e :reference/kind edge-kind-ok?)
              (req-ok? e :reference/target-text pos-str?)
              (req-ok? e :reference/classification ref-class-ok?)
              (req-ok? e :reference/evidence keyword?)
              (opt-ok? e :reference/qualified-target pos-str?)
              (opt-ok? e :source/snippet string?)
              (opt-source-range-values-valid? e)
              (opt-provenance-valid? e))

         :entity.type/topic
         (and (req-ok? e :topic/id topic-id-str?)
              (req-ok? e :topic/kind topic-kind-ok?)
              (req-ok? e :topic/key string?)
              (req-ok? e :topic/platform platform-ok?))

         :entity.type/effect
         (and (req-ok? e :effect/id effect-id-str?)
              (req-ok? e :effect/kind effect-kind-ok?)
              (req-ok? e :effect/symbol symbol-id-str?)
              (req-ok? e :effect/detail string?)
              (req-ok? e :effect/confidence unit-confidence?)
              (opt-ok? e :source/snippet string?)
              (opt-source-range-values-valid? e)
              (opt-provenance-valid? e))

         :entity.type/aggregate
         (and (req-ok? e :aggregate/id aggregate-id-str?)
              (req-ok? e :aggregate/name pos-str?)
              (req-ok? e :aggregate/kind agg-kind-ok?)
              (req-ok? e :aggregate/owner symbol-id-str?)
              (req-ok? e :aggregate/file file-id-str?)
              (req-ok? e :aggregate/completeness agg-comp-ok?)
              (req-ok? e :aggregate/member-count nat-int?)
              (req-ok? e :aggregate/member-kind keyword?)
              (req-ok? e :aggregate/analyzer keyword?)
              (opt-ok? e :aggregate/search-text pos-str?)
              (opt-source-range-values-valid? e))

         :entity.type/membership
         (and (req-ok? e :membership/id membership-id-str?)
              (req-ok? e :membership/aggregate aggregate-id-str?)
              (req-ok? e :membership/value string?)
              (req-ok? e :membership/value-kind mem-kind-ok?)
              (req-ok? e :membership/ordinal nat-int?)
              (req-ok? e :membership/evidence keyword?)
              (opt-ok? e :membership/key string?)
              (opt-source-range-values-valid? e))

         false)))

(defn validate-entity!
  "Validate a canonical entity and return it unchanged."
  [entity]
  (let [spec (get entity-specs (:entity/type entity))]
    (when-not spec
      (throw (ex-info "Unknown semantic graph entity type"
                      {:entity entity :entity/type (:entity/type entity)})))
    (when-not (fast-valid-entity? entity)
      (throw (ex-info "Invalid semantic graph entity"
                      {:entity entity :explain (s/explain-data spec entity)})))
    entity))

(defn- normalized-identifier [value]
  (-> value
      (str/replace #"([\p{Ll}\p{N}])([\p{Lu}])" "$1 $2")
      (str/replace #"([\p{Lu}]+)([\p{Lu}][\p{Ll}])" "$1 $2")
      (str/replace #"[^\p{L}\p{N}]+" " ")
      str/lower-case
      str/trim))

(defn- symbol-file-text [symbol]
  (let [f (:symbol/file symbol)]
    (cond
      (map? f) (:file/path f)
      (and (string? f) (str/starts-with? f "file:")) (subs f 5)
      (string? f) f
      :else (:file symbol))))

(defn- indexed-token-set
  ^java.util.HashSet [segments]
  (let [seen (java.util.HashSet.)]
    (doseq [^String s segments
            :when (and (string? s) (pos? (.length s)))]
      (let [len (.length s)]
        (loop [i (int 0) start (int -1)]
          (if (< i len)
            (let [c (.charAt s i)]
              (if (Character/isLetterOrDigit c)
                (recur (unchecked-inc-int i) (if (neg? start) i start))
                (do
                  (when (not (neg? start))
                    (.add seen (.toLowerCase (.substring s start i))))
                  (recur (unchecked-inc-int i) (int -1)))))
            (when (not (neg? start))
              (.add seen (.toLowerCase (.substring s start))))))))
    seen))

(defn symbol-search-text
  "Build the deterministic full-text document stored for a symbol. Preserve
  source spellings while splitting camelCase/kebab-case/namespaces and appending
  distinct index-time stems for index/query stemming parity."
  [symbol]
  (let [file-path (symbol-file-text symbol)
        raw-values (into []
                         (filter #(and (string? %) (pos? (.length ^String %))))
                         [(:symbol/name symbol)
                          (:symbol/qualified-name symbol)
                          (:symbol/signature symbol)
                          (:symbol/doc symbol)
                          (:symbol/literals symbol)
                          (:symbol/body-terms symbol)
                          file-path])
        expanded (let [seen (java.util.HashSet.)
                       out (java.util.ArrayList.)]
                   (doseq [value raw-values]
                     (when (and (not (str/blank? value)) (.add seen value))
                       (.add out value))
                     (let [norm (normalized-identifier value)]
                       (when (and (not (str/blank? norm)) (.add seen norm))
                         (.add out norm))))
                   (vec out))
        already (indexed-token-set expanded)
        stems (let [seen (java.util.HashSet.)
                    out (java.util.ArrayList.)]
                (doseq [value raw-values
                        w (lexical/words value)
                        :when (not (lexical/stop-word? w))]
                  (let [st (lexical/stem w)]
                    (when (and (string? st)
                               (pos? (.length ^String st))
                               (not (.contains already st))
                               (.add seen st))
                      (.add out st))))
                (when-not (.isEmpty out)
                  (str/join " " out)))]
    (str/join "\n" (cond-> expanded
                     stems (conj stems)))))

(defn symbol-name-search-text
  "Build the identifier full-text document stored for a symbol (raw and
  normalized symbol/qualified names, split words, and stems) for native
  Datalevin prefix and fuzzy `symbol-names` search."
  [symbol]
  (let [raw-values (into []
                         (filter #(and (string? %) (pos? (.length ^String %))))
                         [(:symbol/name symbol)
                          (:symbol/qualified-name symbol)])
        expanded (let [seen (java.util.HashSet.)
                       out (java.util.ArrayList.)]
                   (doseq [value raw-values]
                     (when (and (not (str/blank? value)) (.add seen value))
                       (.add out value))
                     (let [norm (normalized-identifier value)]
                       (when (and (not (str/blank? norm)) (.add seen norm))
                         (.add out norm))))
                   (vec out))
        already (indexed-token-set expanded)
        extra-tokens (let [seen (java.util.HashSet.)
                           out (java.util.ArrayList.)]
                       (doseq [value raw-values
                               w (lexical/words value)
                               :when (and (not (str/blank? w))
                                          (not (.contains already w))
                                          (.add seen w))]
                         (.add out w))
                       (when-not (.isEmpty out)
                         (str/join " " out)))
        stems (let [seen (java.util.HashSet.)
                    out (java.util.ArrayList.)]
                (doseq [value raw-values
                        w (lexical/words value)
                        :when (not (str/blank? w))]
                  (let [st (lexical/stem w)]
                    (when (and (string? st)
                               (not (str/blank? st))
                               (not (.contains already st))
                               (.add seen st))
                      (.add out st))))
                (when-not (.isEmpty out)
                  (str/join " " out)))]
    (str/join "\n" (cond-> expanded
                     extra-tokens (conj extra-tokens)
                     stems (conj stems)))))

(defn with-symbol-search-text [entity]
  (if (= :entity.type/symbol (:entity/type entity))
    (assoc entity
           :symbol/search-text (symbol-search-text entity)
           :symbol/name-search-text (symbol-name-search-text entity))
    entity))

(defn with-derived-attributes [entity]
  (cond-> (with-symbol-search-text entity)
    (= :entity.type/aggregate (:entity/type entity))
    (assoc :aggregate/search-text
           (or (:aggregate/search-text entity)
               (str (:aggregate/name entity) "\n"
                    (name (:aggregate/kind entity)) "\n"
                    (name (:aggregate/completeness entity)))))))

(def semantic-datalevin-schema
  "Datalevin schema for the operational semantic queue, indexed cache, and
  watermark database (`<graph>-semantic`). Kept isolated from canonical graph
  entities so full canonical rebuilds never contend with or touch semantic state."
  {:semantic.dirty/id {:db/valueType :db.type/string
                       :db/unique :db.unique/identity}
   :semantic.dirty/provider {:db/valueType :db.type/keyword}
   :semantic.dirty/file-id {:db/valueType :db.type/string}
   :semantic.dirty/file-hash {:db/valueType :db.type/string
                              :db/noindex true}
   :semantic.dirty/operation {:db/valueType :db.type/keyword}
   :semantic.dirty/created-at {:db/valueType :db.type/long
                               :db/noindex true}
   :semantic.dirty/last-error-at {:db/valueType :db.type/long
                                  :db/noindex true}
   :semantic.dirty/last-error {:db/valueType :db.type/string
                               :db/noindex true}

   :semantic.job/id {:db/valueType :db.type/string
                     :db/unique :db.unique/identity}
   :semantic.job/provider {:db/valueType :db.type/keyword}
   :semantic.job/symbol-id {:db/valueType :db.type/string}
   :semantic.job/file-id {:db/valueType :db.type/string}
   :semantic.job/operation {:db/valueType :db.type/keyword}
   :semantic.job/document-hash {:db/valueType :db.type/string
                                :db/noindex true}
   :semantic.job/status {:db/valueType :db.type/keyword}
   :semantic.job/attempts {:db/valueType :db.type/long
                           :db/noindex true}
   :semantic.job/available-at {:db/valueType :db.type/long}
   :semantic.job/lease-owner {:db/valueType :db.type/string}
   :semantic.job/lease-until {:db/valueType :db.type/long}
   :semantic.job/accepted-at {:db/valueType :db.type/long}
   :semantic.job/last-error {:db/valueType :db.type/string
                             :db/noindex true}
   :semantic.job/updated-at {:db/valueType :db.type/long}

   :semantic.indexed/id {:db/valueType :db.type/string
                         :db/unique :db.unique/identity}
   :semantic.indexed/provider {:db/valueType :db.type/keyword}
   :semantic.indexed/symbol-id {:db/valueType :db.type/string}
   :semantic.indexed/file-id {:db/valueType :db.type/string}
   :semantic.indexed/document-hash {:db/valueType :db.type/string}
   :semantic.indexed/model-revision {:db/valueType :db.type/string}
   :semantic.indexed/document-version {:db/valueType :db.type/long}
   :semantic.indexed/chunk-count {:db/valueType :db.type/long
                                  :db/noindex true}
   :semantic.indexed/updated-at {:db/valueType :db.type/long
                                 :db/noindex true}

   :semantic.watermark/id {:db/valueType :db.type/string
                           :db/unique :db.unique/identity}
   :semantic.watermark/provider {:db/valueType :db.type/keyword}
   :semantic.watermark/state {:db/valueType :db.type/keyword
                              :db/noindex true}
   :semantic.watermark/last-success-at {:db/valueType :db.type/long
                                        :db/noindex true}
   :semantic.watermark/last-error-at {:db/valueType :db.type/long
                                      :db/noindex true}
   :semantic.watermark/last-error {:db/valueType :db.type/string
                                   :db/noindex true}
   :semantic.watermark/graph-revision {:db/valueType :db.type/string
                                       :db/noindex true}
   :semantic.watermark/index-generation {:db/valueType :db.type/string
                                         :db/noindex true}})

(def canonical-datalevin-schema
  "Datalevin schema for canonical codebase graph entities and metadata."
  {:llm-context/meta-key {:db/valueType :db.type/string
                          :db/unique :db.unique/identity}
   :llm-context/search-schema-version {:db/valueType :db.type/long
                                       :db/noindex true}
   :llm-context/graph-format {:db/valueType :db.type/long
                              :db/noindex true}
   :llm-context/analyzer-name {:db/valueType :db.type/string
                               :db/noindex true}
   :llm-context/replacement-strategy {:db/valueType :db.type/string
                                      :db/noindex true}
   :llm-context/analyzer-version {:db/valueType :db.type/string
                                  :db/noindex true}
   :llm-context/analyzer-configuration-fingerprint {:db/valueType :db.type/string
                                                  :db/noindex true}
   :llm-context/semantic-fingerprint-version {:db/valueType :db.type/long
                                              :db/noindex true}
   :llm-context/janet-catalog-version {:db/valueType :db.type/string
                                       :db/noindex true}
   :llm-context/semantic-document-version {:db/valueType :db.type/long
                                           :db/noindex true}
   :llm-context/semantic-index-name {:db/valueType :db.type/string
                                     :db/noindex true}
   :llm-context/corpus-stats {:db/valueType :db.type/string
                              :db/noindex true}

   :entity/type {:db/valueType :db.type/keyword}

   :file/id {:db/valueType :db.type/string
             :db/unique :db.unique/identity}
   :file/path {:db/valueType :db.type/string}
   :file/language {:db/valueType :db.type/keyword}
   :file/content-hash {:db/valueType :db.type/string
                       :db/noindex true}
   :file/size {:db/valueType :db.type/long
               :db/noindex true}
   :file/modified-at {:db/valueType :db.type/long
                      :db/noindex true}
   :file/semantic-hash {:db/valueType :db.type/string
                        :db/noindex true}

   :symbol/id {:db/valueType :db.type/string
               :db/unique :db.unique/identity}
   :symbol/name {:db/valueType :db.type/string}
   :symbol/qualified-name {:db/valueType :db.type/string}
   :symbol/kind {:db/valueType :db.type/keyword}
   :symbol/platform {:db/valueType :db.type/keyword}
   :symbol/analyzer {:db/valueType :db.type/keyword
                     :db/noindex true}
   :symbol/scope {:db/valueType :db.type/keyword
                  :db/noindex true}
   :symbol/role {:db/valueType :db.type/keyword
                 :db/noindex true}
   :symbol/indexable? {:db/valueType :db.type/boolean}
   :symbol/protocol-name {:db/valueType :db.type/string
                          :db/noindex true}
   :symbol/private? {:db/valueType :db.type/boolean
                     :db/noindex true}
   :symbol/macro? {:db/valueType :db.type/boolean
                   :db/noindex true}
   :symbol/arglists {:db/valueType :db.type/string
                     :db/noindex true}
   :symbol/file {:db/valueType :db.type/ref}
   :symbol/signature {:db/valueType :db.type/string
                      :db/noindex true}
   :symbol/doc {:db/valueType :db.type/string
                :db/noindex true}
   :symbol/literals {:db/valueType :db.type/string
                     :db/noindex true}
   :symbol/body-terms {:db/valueType :db.type/string
                       :db/noindex true}
   :symbol/search-text {:db/valueType :db.type/string
                        :db/noindex true
                        :db/fulltext true
                        :db.fulltext/domains ["symbols"]}
   :symbol/name-search-text {:db/valueType :db.type/string
                             :db/noindex true
                             :db/fulltext true
                             :db.fulltext/domains ["symbol-names"]}

   :edge/id {:db/valueType :db.type/string
             :db/unique :db.unique/identity}
   :edge/kind {:db/valueType :db.type/keyword}
   :edge/from {:db/valueType :db.type/ref}
   :edge/to {:db/valueType :db.type/ref}
   :edge/target-text {:db/valueType :db.type/string}
   :edge/resolution {:db/valueType :db.type/keyword}
   :edge/confidence {:db/valueType :db.type/double
                     :db/noindex true}
   :edge/evidence {:db/valueType :db.type/keyword
                   :db/noindex true}

   :reference/id {:db/valueType :db.type/string
                  :db/unique :db.unique/identity}
   :reference/symbol {:db/valueType :db.type/ref}
   :reference/kind {:db/valueType :db.type/keyword}
   :reference/target-text {:db/valueType :db.type/string}
   :reference/qualified-target {:db/valueType :db.type/string}
   :reference/classification {:db/valueType :db.type/keyword}
   :reference/evidence {:db/valueType :db.type/keyword
                        :db/noindex true}

   :topic/id {:db/valueType :db.type/string
              :db/unique :db.unique/identity}
   :topic/kind {:db/valueType :db.type/keyword}
   :topic/key {:db/valueType :db.type/string}
   :topic/platform {:db/valueType :db.type/keyword
                    :db/noindex true}

   :effect/id {:db/valueType :db.type/string
               :db/unique :db.unique/identity}
   :effect/kind {:db/valueType :db.type/keyword}
   :effect/symbol {:db/valueType :db.type/ref}
   :effect/detail {:db/valueType :db.type/string}
   :effect/confidence {:db/valueType :db.type/double
                       :db/noindex true}

   :aggregate/id {:db/valueType :db.type/string
                  :db/unique :db.unique/identity}
   :aggregate/name {:db/valueType :db.type/string
                    :db/noindex true}
   :aggregate/kind {:db/valueType :db.type/keyword}
   :aggregate/owner {:db/valueType :db.type/ref}
   :aggregate/file {:db/valueType :db.type/ref}
   :aggregate/completeness {:db/valueType :db.type/keyword}
   :aggregate/member-count {:db/valueType :db.type/long
                            :db/noindex true}
   :aggregate/member-kind {:db/valueType :db.type/keyword
                           :db/noindex true}
   :aggregate/analyzer {:db/valueType :db.type/keyword
                        :db/noindex true}
   :aggregate/search-text {:db/valueType :db.type/string
                           :db/noindex true
                           :db/fulltext true
                           :db.fulltext/domains ["aggregates"]}

   :membership/id {:db/valueType :db.type/string
                   :db/unique :db.unique/identity}
   :membership/aggregate {:db/valueType :db.type/ref}
   :membership/key {:db/valueType :db.type/string
                    :db/noindex true}
   :membership/value {:db/valueType :db.type/string}
   :membership/value-kind {:db/valueType :db.type/keyword
                           :db/noindex true}
   :membership/ordinal {:db/valueType :db.type/long
                        :db/noindex true}
   :membership/evidence {:db/valueType :db.type/keyword
                         :db/noindex true}

   :entity/evidence {:db/valueType :db.type/keyword
                     :db/noindex true}
   :entity/analyzer {:db/valueType :db.type/keyword
                     :db/noindex true}
   :entity/record-kind {:db/valueType :db.type/keyword
                        :db/noindex true}

   :source/start-line {:db/valueType :db.type/long
                       :db/noindex true}
   :source/start-column {:db/valueType :db.type/long
                         :db/noindex true}
   :source/end-line {:db/valueType :db.type/long
                     :db/noindex true}
   :source/end-column {:db/valueType :db.type/long
                       :db/noindex true}
   :source/start-byte {:db/valueType :db.type/long
                       :db/noindex true}
   :source/end-byte {:db/valueType :db.type/long
                     :db/noindex true}
   :source/snippet {:db/valueType :db.type/string
                    :db/noindex true}})

(def datalevin-schema
  (merge canonical-datalevin-schema semantic-datalevin-schema))
