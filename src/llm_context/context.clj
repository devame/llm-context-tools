(ns llm-context.context
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [datalevin.core :as d]
            [datalevin.db]
            [llm-context.graph.read :as graph-read]
            [llm-context.intent :as intent]
            [llm-context.lexical :as lexical]
            [llm-context.model.schema :as schema]
            [llm-context.query :as query]
            [llm-context.store :as store])
  (:import [java.util Comparator HashMap HashSet PriorityQueue]))

(def edge-costs
  {:edge.kind/calls 1.0
   :edge.kind/macro-invokes 1.0
   :edge.kind/references 1.0
   ;; Two half-edges form one symbol-topic-symbol bridge.
   :edge.kind/event-dispatches 0.5
   :edge.kind/subscribes 0.5
   :edge.kind/topic-registers 0.5
   :edge.kind/state-reads 0.5
   :edge.kind/state-writes 0.5
   :edge.kind/protocol-implements 1.25
   :edge.kind/implements 1.25
   :edge.kind/imports 2.0
   :edge.kind/contains 1.5})

(def default-edge-kinds (set (keys edge-costs)))

(defn estimate-tokens [value]
  (long (Math/ceil (/ (count (pr-str value)) 4.0))))

(defn- namespace-name [qualified]
  (some-> qualified symbol namespace))

(defn- proximity [focus neighbor]
  (cond
    (and (:file-id focus) (= (:file-id focus) (:file-id neighbor))) 0
    (= (namespace-name (:qualified-name focus))
       (namespace-name (:qualified-name neighbor))) 1
    :else 2))

(defn- node-neighbor [step current-id]
  (if (= current-id (:from step)) (:to step) (:from step)))

(defn- container-kind? [kind]
  (contains? #{:symbol.kind/namespace :symbol.kind/module} kind))

(defn- expandable-step?
  [catalog current-id step]
  ;; Containment may find a namespace/module owner, but a container is never
  ;; expanded downward through every member it contains.
  (not (and (= :edge.kind/contains (:kind step))
            (= current-id (:from step))
            (container-kind? (:kind (get catalog current-id))))))

(defn- queue-comparator []
  (reify Comparator
    (compare [_ left right]
      (compare [(:cost left) (:seed-index left) (:proximity left)
                (:qualified left) (:id left)]
               [(:cost right) (:seed-index right) (:proximity right)
                (:qualified right) (:id right)]))))

(defn- node-records [db ids]
  (let [syms (graph-read/symbols-by-ids db ids)]
    (if (some #(str/starts-with? (str %) "topic:") ids)
      (merge syms (graph-read/topics-by-ids db ids))
      syms)))

(defn- eav-val [db eid attr]
  (when-let [datom (first (d/datoms db :eav eid attr))]
    (:v datom)))

(defn- direct-node-step
  [db ^HashMap id-by-eid ^HashMap eid-by-id edge-eid direction edge-kinds]
  (when (= :resolution/exact (eav-val db edge-eid :edge/resolution))
    (let [kind (eav-val db edge-eid :edge/kind)]
      (when (contains? edge-kinds kind)
        (let [from-eid (eav-val db edge-eid :edge/from)
              to-eid (eav-val db edge-eid :edge/to)
              resolve-id
              (fn [eid]
                (or (.get id-by-eid eid)
                    (when eid
                      (let [sid (eav-val db eid :symbol/id)
                            tid (when-not sid (eav-val db eid :topic/id))
                            pair (cond
                                   sid [sid :symbol]
                                   tid [tid :topic]
                                   :else nil)]
                        (when pair
                          (.put id-by-eid eid pair)
                          (.put eid-by-id (first pair) eid)
                          pair)))))
              [from-id _] (resolve-id from-eid)
              [to-id to-type] (resolve-id to-eid)]
          (when (and from-id to-id)
            {:edge-id (eav-val db edge-eid :edge/id)
             :kind kind
             :from from-id
             :to to-id
             :direction direction
             :from-type :symbol
             :to-type to-type
             :evidence (eav-val db edge-eid :edge/evidence)
             :line (or (eav-val db edge-eid :source/start-line) 1)}))))))

(defn- node-adjacent-steps
  [db concrete? ^HashMap eid-by-id ^HashMap id-by-eid id directions edge-kinds limit]
  (if-not concrete?
    (graph-read/adjacent-exact db [id] {:directions directions
                                        :edge-kinds edge-kinds
                                        :limit limit})
    (let [topic? (str/starts-with? (str id) "topic:")
          eid (or (.get eid-by-id id)
                  (when-let [resolved (d/entid db [(if topic? :topic/id :symbol/id) id])]
                    (.put eid-by-id id resolved)
                    (.put id-by-eid resolved [id (if topic? :topic :symbol)])
                    resolved))]
      (if-not eid
        []
        (let [rows (transient [])]
          (when (and (directions :outgoing) (not topic?))
            (doseq [datom (d/datoms db :ave :edge/from eid)]
              (when-let [step (direct-node-step db id-by-eid eid-by-id
                                                (:e datom) :outgoing edge-kinds)]
                (conj! rows step))))
          (when (directions :incoming)
            (doseq [datom (d/datoms db :ave :edge/to eid)]
              (when-let [step (direct-node-step db id-by-eid eid-by-id
                                                (:e datom) :incoming edge-kinds)]
                (conj! rows step))))
          (->> (persistent! rows)
               (sort-by (juxt :kind :from :to :edge-id :direction))
               (take limit)
               vec))))))

(defn- traverse
  [db seeds {:keys [depth max-nodes directions edge-kinds query-terms candidate-scores]}]
  (let [intent-mode? (boolean (or (seq query-terms) (seq candidate-scores)))
        concrete? (instance? datalevin.db.DB db)
        ft-fn (when (seq query-terms)
                (graph-read/field-tokens-lookup db))
        queue (PriorityQueue. 32 (queue-comparator))
        seed-catalog (graph-read/symbols-by-ids db seeds)
        focus (get seed-catalog (first seeds))
        ^HashMap catalog (HashMap. ^java.util.Map seed-catalog)
        ^HashMap best (HashMap.)
        ^HashSet discovered (HashSet. ^java.util.Collection seeds)
        ^HashMap cov-cache (HashMap.)
        ^HashMap eid-by-id (HashMap.)
        ^HashMap id-by-eid (HashMap.)]
    (doseq [[seed-index seed] (map-indexed vector seeds)
            :let [symbol (get seed-catalog seed)]]
      (.add queue {:id seed :cost 0.0 :seed-index seed-index
                   :depth 0 :proximity 0
                   :qualified (:qualified-name symbol)
                   :path []}))
    (loop [selected []
           depth-truncated? false]
      (if (or (.isEmpty queue) (>= (count selected) max-nodes))
        {:order selected
         :catalog (into {} catalog)
         :graph-truncated? (or depth-truncated? (not (.isEmpty queue)))}
        (let [entry (.poll queue)
              id (:id entry)]
          (if (.containsKey best id)
            (recur selected depth-truncated?)
            (do
              (.put best id entry)
              (let [selected (conj selected entry)]
                (if (>= (:depth entry) depth)
                  (let [next-trunc?
                        (or depth-truncated?
                            (boolean
                             (some
                              (fn [step]
                                (not (.contains discovered (node-neighbor step id))))
                              (node-adjacent-steps
                               db concrete? eid-by-id id-by-eid
                               id directions edge-kinds 20))))]
                    (recur selected next-trunc?))
                  (let [raw-steps
                        (node-adjacent-steps
                         db concrete? eid-by-id id-by-eid
                         id directions edge-kinds
                         (if intent-mode?
                           (min 200 (* 3 (inc (- max-nodes (count selected)))))
                           (inc (- max-nodes (count selected)))))
                        steps (filterv #(expandable-step? catalog id %) raw-steps)
                        neighbor-ids
                        (persistent!
                         (let [seen-n (HashSet.)
                               acc (transient [])]
                           (doseq [step steps]
                             (let [nid (node-neighbor step id)]
                               (when (and (not (.containsKey best nid))
                                          (.add seen-n nid))
                                 (conj! acc nid))))
                           acc))
                        uncached-ids (into [] (remove #(.containsKey catalog %)) neighbor-ids)
                        fetched (when (seq uncached-ids)
                                  (node-records db uncached-ids))]
                    (when (seq fetched)
                      (.putAll catalog fetched))
                    (doseq [nid neighbor-ids]
                      (.add discovered nid))
                    (doseq [step steps
                            :let [neighbor-id (node-neighbor step id)
                                  neighbor (.get catalog neighbor-id)]
                            :when (and neighbor
                                       (not (.containsKey best neighbor-id)))]
                      (let [base-cost (double (get edge-costs (:kind step) 2.0))
                            step-cost (if (and intent-mode? (not= :topic (:to-type step)))
                                        (let [lex-rel (if (seq query-terms)
                                                        (let [cached (.get cov-cache neighbor-id)]
                                                          (if (some? cached)
                                                            (double cached)
                                                            (let [score
                                                                  (double
                                                                   (lexical/coverage-from-field-tokens
                                                                    query-terms
                                                                    (ft-fn neighbor)))]
                                                              (.put cov-cache neighbor-id score)
                                                              score)))
                                                        0.0)
                                              sem-rel (double (get candidate-scores neighbor-id 0.0))
                                              rel (min 1.5 (+ (* 0.8 lex-rel) (* 1.0 sem-rel)))]
                                          (/ base-cost (+ 1.0 rel)))
                                        base-cost)
                            path-step
                            (assoc (select-keys
                                    step [:edge-id :kind :from :to :direction
                                          :evidence :line])
                                   :id (:edge-id step)
                                   :cost step-cost)]
                        (.add queue
                              {:id neighbor-id
                               :cost (+ (:cost entry) (:cost path-step))
                               :seed-index Integer/MAX_VALUE
                               :depth (inc (:depth entry))
                               :proximity
                               (if (= :topic (:to-type step))
                                 0 (proximity focus neighbor))
                               :qualified
                               (or (:qualified-name neighbor) (:key neighbor)
                                   neighbor-id)
                               :path (conj (:path entry) path-step)})))
                    (recur selected depth-truncated?)))))))))))

(def ^:private max-inline-container-members 12)
(def ^:private max-inline-aggregate-members 12)
(def ^:private max-inline-set-aggregate-members 24)
(def ^:private max-aggregate-value-chars 200)
(def ^:private compact-aggregate-members 4)
(def ^:private compact-aggregate-value-chars 80)
(def ^:private compact-symbol-doc-chars 160)
(def ^:private max-tail-pack-candidates 64)
(def ^:private min-tail-pack-headroom 40)

(defn- truncate-text [s max-chars]
  (if (and (string? s) (> (count s) max-chars))
    (str (subs s 0 (max 1 (dec max-chars))) "…")
    s))

(defn- compact-aggregates
  [aggregates seed-aggregate-ids set-plan? compact-level]
  (let [val-limit (if (pos? compact-level)
                    compact-aggregate-value-chars
                    max-aggregate-value-chars)]
    (mapv (fn [{:keys [id members] :as aggregate}]
            (let [members (vec (or members []))
                  total (count members)
                  member-limit (cond
                                 (>= compact-level 2) 0
                                 (= compact-level 1) compact-aggregate-members
                                 (and set-plan? (contains? seed-aggregate-ids id))
                                 max-inline-set-aggregate-members
                                 :else max-inline-aggregate-members)
                  kept (mapv (fn [m]
                               (cond-> m
                                 (string? (:key m)) (update :key truncate-text 120)
                                 (string? (:value m)) (update :value truncate-text val-limit)))
                             (take member-limit members))
                  omitted (- total (count kept))]
              (cond-> (assoc aggregate :members kept)
                (pos? omitted) (assoc :total-members total
                                      :omitted-members omitted))))
          aggregates)))

(defn- compact-containers
  ([containers seed-ids selected-ids]
   (compact-containers containers seed-ids selected-ids 0))
  ([containers seed-ids selected-ids compact-level]
   (mapv (fn [{:keys [id members] :as container}]
           (let [total (count members)
                 kept (cond
                        (>= compact-level 2) []
                        (contains? seed-ids id)
                        (if (and (= compact-level 1) (> total compact-aggregate-members))
                          (subvec (vec members) 0 compact-aggregate-members)
                          members)
                        (and (zero? compact-level) (<= total max-inline-container-members))
                        members
                        :else
                        (filterv #(contains? selected-ids (:id %)) members))
                 omitted (- total (count kept))]
             (if (pos? omitted)
               (assoc container
                      :members kept
                      :total-members total
                      :omitted-members omitted)
               container)))
         containers)))

(defn- compact-focus-resolution
  [focus-resolution level]
  (cond
    (zero? level) focus-resolution

    (not= :intent (:mode focus-resolution))
    (if (= level 1)
      focus-resolution
      (-> (select-keys focus-resolution [:mode :strategy :selected :alternatives])
          (assoc :selected (mapv #(select-keys % [:id :qualified-name])
                                 (:selected focus-resolution))
                 :alternatives [])))

    (= level 1)
    (let [inv (:inventory focus-resolution)
          alts (:alternatives focus-resolution)]
      (cond-> (assoc focus-resolution
                     :selected (mapv #(select-keys % [:id :name :qualified-name
                                                     :file :rank :matched-by
                                                     :source-role])
                                     (:selected focus-resolution))
                     :alternatives (mapv #(select-keys % [:id :qualified-name :file])
                                         (take 4 alts))
                     :inventory (vec (take 8 inv))
                     :inventory-truncated? (boolean
                                            (or (:inventory-truncated? focus-resolution)
                                                (> (count inv) 8))))
        (:retrieval focus-resolution)
        (update :retrieval
                (fn [r]
                  (let [qp (:query-plan r)]
                    (cond-> (select-keys r [:status :mode :latency-ms
                                            :effective-timeout-ms
                                            :requested-source-preference
                                            :resolved-source-preference
                                            :source-preference-reason])
                      (:reranker r)
                      (assoc :reranker
                             (select-keys (:reranker r)
                                          [:provider :status :latency-ms
                                           :candidate-count :cache-hits
                                           :cache-misses]))
                      qp
                      (assoc :query-plan
                             (cond-> (select-keys qp [:shape :seed-mode
                                                      :planning-authority :reason
                                                      :evidence-status
                                                      :seed-selection-authority])
                               (:structural-support qp)
                               (assoc :structural-support
                                      (select-keys (:structural-support qp)
                                                   [:qualified-candidates
                                                    :exact-relationships
                                                    :complete-aggregates]))
                               (:answerability qp)
                               (assoc :answerability
                                      (select-keys (:answerability qp)
                                                   [:status :reason]))))))))))

    (= level 2)
    (cond-> (assoc focus-resolution
                   :selected (mapv #(select-keys % [:id :qualified-name :source-role])
                                   (:selected focus-resolution))
                   :alternatives []
                   :inventory []
                   :inventory-truncated? false)
      (:retrieval focus-resolution)
      (update :retrieval
              (fn [r]
                (let [qp (:query-plan r)]
                  (cond-> (select-keys r [:status :mode :resolved-source-preference])
                    qp (assoc :query-plan
                              (select-keys qp [:shape :seed-mode :reason])))))))

    :else
    (cond-> (assoc focus-resolution
                   :selected (mapv #(select-keys % [:id :qualified-name])
                                   (take 1 (:selected focus-resolution)))
                   :alternatives []
                   :inventory []
                   :inventory-truncated? false)
      (:retrieval focus-resolution)
      (update :retrieval #(select-keys % [:status :mode])))))

(defn- prefetch-packet-metadata [db symbol-ids]
  (let [ids (vec (distinct (remove nil? symbol-ids)))]
    (if (empty? ids)
      {:agg-by-owner {} :containers-by-id {} :effects-by-sym {} :ref-summaries-by-sym {}}
      {:agg-by-owner (graph-read/aggregates-for-symbols db ids)
       :containers-by-id (into {} (map (juxt :id identity))
                               (graph-read/containers-for-symbols db ids))
       :effects-by-sym (group-by :symbol-id (graph-read/effects-for-symbols db ids))
       :ref-summaries-by-sym (graph-read/reference-summaries-by-symbol db ids)})))

(defn- format-symbol-entry [sym entry compact-level]
  (let [sym (dissoc sym :literals :body-terms)
        doc (:doc sym)]
    (if (>= compact-level 3)
      (assoc (select-keys sym [:id :name :qualified-name :kind :file :line :signature])
             :path-cost (:cost entry))
      (cond-> (assoc sym
                     :path-cost (:cost entry)
                     :selected-path (if (>= compact-level 2)
                                      []
                                      (:path entry)))
        (and (>= compact-level 2) (string? doc)
             (> (count doc) compact-symbol-doc-chars))
        (assoc :doc (truncate-text doc compact-symbol-doc-chars))))))

(defn- format-topic-entry [topic entry]
  (assoc topic
         :path-cost (:cost entry)
         :selected-path (:path entry)))

(defn- merge-ref-summaries [ref-summaries-by-sym symbol-ids]
  (let [acc (HashMap.)]
    (doseq [sid symbol-ids
            :let [m (get ref-summaries-by-sym sid)]
            :when m
            [k v] m]
      (.put acc k (+ (long (or (.get acc k) 0)) (long v))))
    (if (zero? (.size acc))
      (sorted-map)
      (into (sorted-map) acc))))

(defn- packet-for-entries
  ([focus focus-resolution max-tokens traversal selected db]
   (packet-for-entries focus focus-resolution max-tokens traversal selected db 0 nil))
  ([focus focus-resolution max-tokens traversal selected db compact-level]
   (packet-for-entries focus focus-resolution max-tokens traversal selected db compact-level nil))
  ([focus focus-resolution max-tokens traversal selected db compact-level metadata]
   (let [selected-ids (set (map :id selected))
         seed-ids (set (map :id (:selected focus-resolution)))
         set-plan? (= :set (get-in focus-resolution [:retrieval :query-plan :shape]))
         selected-symbols (filter #(str/starts-with? (:id %) "symbol:")
                                  selected)
         selected-topics (filter #(str/starts-with? (:id %) "topic:")
                                 selected)
         catalog (:catalog traversal)
         symbol-ids (mapv :id selected-symbols)
         distinct-symbol-ids (distinct symbol-ids)
         relationships
         (->> selected
              (mapcat :path)
              (filter #(and (selected-ids (:from %))
                            (selected-ids (:to %))))
              (reduce (fn [result relationship]
                        (assoc result (:edge-id relationship) relationship))
                      (sorted-map))
              vals vec)
         agg-by-owner (when (<= compact-level 2)
                        (if metadata
                          (select-keys (:agg-by-owner metadata) distinct-symbol-ids)
                          (graph-read/aggregates-for-symbols db symbol-ids)))
         seed-aggregate-ids (when agg-by-owner
                              (->> (select-keys agg-by-owner seed-ids)
                                   vals (apply concat) (map :id) set))
         aggregates (if (<= compact-level 2)
                      (-> (->> agg-by-owner vals (apply concat) (sort-by :id) vec)
                          (compact-aggregates seed-aggregate-ids set-plan? compact-level))
                      [])
         containers (if (<= compact-level 2)
                      (let [raw (if metadata
                                  (->> distinct-symbol-ids
                                       (keep #(get (:containers-by-id metadata) %))
                                       (sort-by :name)
                                       vec)
                                  (graph-read/containers-for-symbols db symbol-ids))]
                        (compact-containers raw seed-ids selected-ids compact-level))
                      [])
         effects (if (>= compact-level 3)
                   []
                   (if metadata
                     (->> distinct-symbol-ids
                          (mapcat #(get (:effects-by-sym metadata) %))
                          (sort-by (juxt :symbol-id :line :kind))
                          vec)
                     (graph-read/effects-for-symbols db symbol-ids)))
         ref-diag (if (>= compact-level 3)
                    {}
                    {:references
                     (if metadata
                       (merge-ref-summaries (:ref-summaries-by-sym metadata)
                                            distinct-symbol-ids)
                       (graph-read/reference-summary db symbol-ids))})
         packet
         {:packet/version 4
          :focus focus
          :focus-resolution focus-resolution
          :budget
          (cond-> {:max-tokens max-tokens}
            (<= compact-level 2)
            (assoc :allocation
                   {:symbols (long (* max-tokens 0.60))
                    :relationships-and-topics (long (* max-tokens 0.25))
                    :effects (long (* max-tokens 0.10))
                    :diagnostics (- max-tokens
                                    (long (* max-tokens 0.60))
                                    (long (* max-tokens 0.25))
                                    (long (* max-tokens 0.10)))}))
          :symbols
          (mapv (fn [entry]
                  (format-symbol-entry (get catalog (:id entry)) entry compact-level))
                selected-symbols)
          :topics
          (if (>= compact-level 3)
            []
            (mapv (fn [entry]
                    (format-topic-entry (get catalog (:id entry)) entry))
                  selected-topics))
          :relationships relationships
          :aggregates aggregates
          :containers containers
          :effects effects
          :diagnostics ref-diag
          :truncation
          {:graph? (:graph-truncated? traversal)
           :token-budget? (< (count selected) (count (:order traversal)))}}]
     (-> packet
         (assoc :truncated? (boolean
                             (some true? (vals (:truncation packet)))))
         (assoc-in [:budget :estimated-tokens] (estimate-tokens packet))))))

(defn- make-packet-estimator
  [focus focus-resolution max-tokens traversal db compact-level metadata]
  (let [catalog (:catalog traversal)
        order-count (count (:order traversal))
        seed-ids (set (map :id (:selected focus-resolution)))
        set-plan? (= :set (get-in focus-resolution [:retrieval :query-plan :shape]))
        agg-by-owner (when (<= compact-level 2) (:agg-by-owner metadata))
        seed-aggregate-ids (when agg-by-owner
                             (->> (select-keys agg-by-owner seed-ids)
                                  vals (apply concat) (map :id) set))
        containers-by-id (when (<= compact-level 2) (:containers-by-id metadata))
        effects-by-sym (when (<= compact-level 2) (:effects-by-sym metadata))
        ref-summaries-by-sym (when (<= compact-level 2) (:ref-summaries-by-sym metadata))
        empty-pkt (-> (packet-for-entries focus focus-resolution max-tokens
                                          traversal [] db compact-level metadata)
                      (dissoc :truncated?)
                      (update :budget dissoc :estimated-tokens))
        base-chars (long (count (pr-str empty-pkt)))
        node-cache (HashMap.)
        edge-cache (HashMap.)
        entry-costs
        (fn [entry]
          (let [id (:id entry)]
            (or (.get node-cache id)
                (let [is-sym? (str/starts-with? id "symbol:")
                      rec (get catalog id)
                      sym-c (if is-sym?
                              (+ 1 (count (pr-str (format-symbol-entry rec entry compact-level))))
                              0)
                      top-c (if (and (not is-sym?) (< compact-level 3))
                              (+ 1 (count (pr-str (format-topic-entry rec entry))))
                              0)
                      aggs (when (and is-sym? (<= compact-level 2) agg-by-owner)
                             (compact-aggregates (get agg-by-owner id)
                                                 seed-aggregate-ids set-plan? compact-level))
                      agg-c (if (seq aggs)
                              (reduce + 0 (map #(+ 1 (count (pr-str %))) aggs))
                              0)
                      effs (when (and is-sym? (<= compact-level 2))
                             (get effects-by-sym id))
                      eff-c (if (seq effs)
                              (reduce + 0 (map #(+ 1 (count (pr-str %))) effs))
                              0)
                      res {:id id
                           :sym? is-sym?
                           :sym-chars sym-c
                           :top-chars top-c
                           :agg-chars agg-c
                           :agg-cnt (long (count aggs))
                           :eff-chars eff-c
                           :eff-cnt (long (count effs))
                           :container? (boolean (and is-sym? containers-by-id
                                                     (contains? containers-by-id id)))}]
                  (.put node-cache id res)
                  res))))
        edge-chars
        (fn [rel]
          (let [eid (:edge-id rel)]
            (or (.get edge-cache eid)
                (let [c (+ 1 (long (count (pr-str rel))))]
                  (.put edge-cache eid c)
                  c))))
        init-state
        (fn []
          {:cnt 0 :sym-sum 0 :sym-cnt 0 :top-sum 0 :top-cnt 0
           :agg-sum 0 :agg-cnt 0 :eff-sum 0 :eff-cnt 0
           :rel-sum 0 :rel-cnt 0 :seen-edges #{}
           :selected-ids #{} :sym-ids [] :has-containers? false})
        add-entry
        (fn [state entry]
          (let [c (entry-costs entry)
                next-ids (conj (:selected-ids state) (:id entry))
                [rel-sum rel-cnt seen-edges]
                (reduce (fn [[rs rc se] rel]
                          (let [eid (:edge-id rel)]
                            (if (and (not (contains? se eid))
                                     (contains? next-ids (:from rel))
                                     (contains? next-ids (:to rel)))
                              [(+ rs (long (edge-chars rel))) (inc rc) (conj se eid)]
                              [rs rc se])))
                        [(:rel-sum state) (:rel-cnt state) (:seen-edges state)]
                        (:path entry))]
            {:cnt (inc (:cnt state))
             :sym-sum (+ (:sym-sum state) (long (:sym-chars c)))
             :sym-cnt (if (:sym? c) (+ (:sym-cnt state) 1) (:sym-cnt state))
             :top-sum (+ (:top-sum state) (long (:top-chars c)))
             :top-cnt (if (pos? (:top-chars c)) (+ (:top-cnt state) 1) (:top-cnt state))
             :agg-sum (+ (:agg-sum state) (long (:agg-chars c)))
             :agg-cnt (+ (:agg-cnt state) (long (:agg-cnt c)))
             :eff-sum (+ (:eff-sum state) (long (:eff-chars c)))
             :eff-cnt (+ (:eff-cnt state) (long (:eff-cnt c)))
             :rel-sum rel-sum
             :rel-cnt rel-cnt
             :seen-edges seen-edges
             :selected-ids next-ids
             :sym-ids (if (:sym? c) (conj (:sym-ids state) (:id entry)) (:sym-ids state))
             :has-containers? (or (:has-containers? state) (:container? c))}))
        state-tokens
        (fn [state]
          (let [sym-d (if (pos? (:sym-cnt state)) (dec (:sym-sum state)) 0)
                top-d (if (pos? (:top-cnt state)) (dec (:top-sum state)) 0)
                agg-d (if (pos? (:agg-cnt state)) (dec (:agg-sum state)) 0)
                eff-d (if (pos? (:eff-cnt state)) (dec (:eff-sum state)) 0)
                rel-d (if (pos? (:rel-cnt state)) (dec (:rel-sum state)) 0)
                cont-d (if (and (:has-containers? state) (<= compact-level 2))
                         (let [raw (->> (distinct (:sym-ids state))
                                        (keep #(get containers-by-id %))
                                        (sort-by :name)
                                        vec)]
                           (max 0 (- (count (pr-str (compact-containers
                                                     raw seed-ids (:selected-ids state)
                                                     compact-level)))
                                     2)))
                         0)
                ref-d (if (and (<= compact-level 2) (seq (:sym-ids state)))
                        (let [merged (merge-ref-summaries ref-summaries-by-sym
                                                          (distinct (:sym-ids state)))]
                          (if (seq merged)
                            (- (count (pr-str merged)) 2)
                            0))
                        0)
                total-chars (+ base-chars sym-d top-d agg-d eff-d rel-d cont-d ref-d
                               (if (== (:cnt state) order-count) 2 0))]
            (long (Math/ceil (/ (double total-chars) 4.0)))))]
    {:init-state init-state
     :add-entry add-entry
     :state-tokens state-tokens
     :state-for-entries (fn [entries]
                          (reduce add-entry (init-state) entries))}))

(defn- entry-connected?
  [selected-ids {:keys [id path]}]
  (every? (fn [{:keys [from to]}]
            (and (or (= from id) (contains? selected-ids from))
                 (or (= to id) (contains? selected-ids to))))
          path))

(defn- largest-fitting-prefix
  ([focus focus-resolution max-tokens traversal order db]
   (largest-fitting-prefix focus focus-resolution max-tokens traversal order db 0 nil nil))
  ([focus focus-resolution max-tokens traversal order db compact-level]
   (largest-fitting-prefix focus focus-resolution max-tokens traversal order db compact-level nil nil))
  ([focus focus-resolution max-tokens traversal order db compact-level metadata estimator]
   (let [est (or estimator
                 (make-packet-estimator focus focus-resolution max-tokens
                                        traversal db compact-level metadata))
         init-state (:init-state est)
         add-entry (:add-entry est)
         state-tokens (:state-tokens est)
         n (count order)
         est-k (loop [i 0
                      st (init-state)
                      best 0]
                 (if (>= i n)
                   best
                   (let [next-st (add-entry st (nth order i))
                         tok (long (state-tokens next-st))]
                     (if (<= tok max-tokens)
                       (recur (inc i) next-st (inc i))
                       best))))]
     (loop [k (if (pos? est-k) est-k 1)]
       (let [packet (packet-for-entries focus focus-resolution max-tokens
                                        traversal (subvec order 0 k) db compact-level metadata)
             exact-tokens (get-in packet [:budget :estimated-tokens])]
         (cond
           (<= exact-tokens max-tokens)
           (if (and (= k est-k) (< k (count order)))
             ;; Check if exact-tokens allows 1 more entry if incremental estimate overcounted by 1 char.
             (let [next-k (inc k)
                   next-pkt (packet-for-entries focus focus-resolution max-tokens
                                                traversal (subvec order 0 next-k) db compact-level metadata)]
               (if (<= (get-in next-pkt [:budget :estimated-tokens]) max-tokens)
                 {:count next-k :packet next-pkt}
                 {:count k :packet packet}))
             {:count k :packet packet})

           (> k 1)
           (recur (dec k))

           :else
           nil))))))

(defn- symbol-stem-set [sym]
  (if-not sym
    #{}
    (into #{}
          (map lexical/stem)
          (mapcat lexical/words [(:name sym) (:qualified-name sym) (:doc sym)]))))

(defn- jaccard-similarity [a b]
  (if (or (empty? a) (empty? b))
    0.0
    (let [inter (count (set/intersection a b))
          union (+ (count a) (count b) (- inter))]
      (if (pos? union) (/ (double inter) (double union)) 0.0))))

(defn- mmr-score
  ([entry catalog file-counts max-jac-by-id]
   (let [sym (get catalog (:id entry))
         rel (/ 1.0 (+ 1.0 (double (:cost entry 0.0))))
         same-file (long (get file-counts (:file sym) 0))
         file-pen (* 0.35 (min 1.0 (/ (double same-file) 3.0)))
         max-jac (double (get max-jac-by-id (:id entry) 0.0))
         redundancy (+ file-pen (* 0.25 max-jac))]
     (- (* 0.72 rel) (* 0.28 redundancy))))
  ([entry catalog file-counts accepted-stems stem-sets]
   (let [id (:id entry)
         estems (get stem-sets id #{})
         max-jac (reduce max 0.0 (map #(jaccard-similarity estems %) accepted-stems))]
     (mmr-score entry catalog file-counts {id max-jac}))))

(defn- finalize-tail-packet
  [focus focus-resolution max-tokens traversal db compact-level metadata best-packet snapshots]
  (loop [snaps snapshots]
    (if (<= (count snaps) 1)
      best-packet
      (let [accepted (peek snaps)
            candidate (packet-for-entries focus focus-resolution max-tokens
                                          traversal accepted db compact-level metadata)]
        (if (<= (get-in candidate [:budget :estimated-tokens]) max-tokens)
          candidate
          (recur (pop snaps)))))))

(defn- select-fitting-packet
  "Pack the longest fitting traversal prefix, then skip oversized candidates (or
  apply MMR-guided selection in :intent mode) so smaller connected neighbors
  still use remaining token headroom."
  ([focus focus-resolution max-tokens traversal db]
   (select-fitting-packet focus focus-resolution max-tokens traversal db 0 nil))
  ([focus focus-resolution max-tokens traversal db compact-level]
   (select-fitting-packet focus focus-resolution max-tokens traversal db compact-level nil))
  ([focus focus-resolution max-tokens traversal db compact-level metadata]
   (let [order (vec (:order traversal))
         estimator (make-packet-estimator focus focus-resolution max-tokens
                                          traversal db compact-level metadata)
         {:keys [add-entry state-tokens state-for-entries]} estimator]
     (when-let [{best-k :count best-packet :packet}
                (largest-fitting-prefix focus focus-resolution max-tokens
                                        traversal order db compact-level metadata estimator)]
       (cond
         (= best-k (count order))
         best-packet

         (= :intent (:mode focus-resolution))
         (let [accepted (subvec order 0 best-k)
               catalog (:catalog traversal)
               pool (vec (map-indexed (fn [i e] (assoc e ::tail-idx i))
                                      (take max-tail-pack-candidates
                                            (subvec order (inc best-k)))))
               stem-sets (into {}
                               (map (fn [e]
                                      [(:id e) (symbol-stem-set (get catalog (:id e)))]))
                               (concat accepted pool))
               accepted-stems (mapv #(get stem-sets (:id %) #{}) accepted)
               init-max-jac (into {}
                                  (map (fn [e]
                                         (let [id (:id e)
                                               estems (get stem-sets id #{})]
                                           [id (reduce max 0.0
                                                       (map #(jaccard-similarity estems %)
                                                            accepted-stems))])))
                                  pool)
               init-st (state-for-entries accepted)]
           (loop [remaining pool
                  accepted accepted
                  selected-ids (set (map :id accepted))
                  file-counts (frequencies (keep #(some-> (get catalog (:id %)) :file) accepted))
                  max-jac-by-id init-max-jac
                  est-state init-st
                  cur-tokens (long (get-in best-packet [:budget :estimated-tokens]))
                  snapshots [accepted]]
             (let [headroom (- (long max-tokens) cur-tokens)]
               (if (or (empty? remaining) (< headroom min-tail-pack-headroom))
                 (finalize-tail-packet focus focus-resolution max-tokens traversal
                                       db compact-level metadata best-packet snapshots)
                 (let [connected (filterv #(entry-connected? selected-ids %) remaining)]
                   (if (empty? connected)
                     (finalize-tail-packet focus focus-resolution max-tokens traversal
                                           db compact-level metadata best-packet snapshots)
                     (let [chosen (first
                                   (sort-by
                                    (fn [e]
                                      [(- (mmr-score e catalog file-counts max-jac-by-id))
                                       (long (::tail-idx e))])
                                    connected))
                           entry (dissoc chosen ::tail-idx)
                           next-remaining (filterv #(not= (:id %) (:id entry)) remaining)
                           next-state (add-entry est-state entry)
                           next-tokens (long (state-tokens next-state))]
                       (if (<= next-tokens max-tokens)
                         (let [next-accepted (conj accepted entry)
                               f (some-> (get catalog (:id entry)) :file)
                               new-stems (get stem-sets (:id entry) #{})
                               next-max-jac
                               (if (empty? new-stems)
                                 max-jac-by-id
                                 (reduce (fn [m rem-entry]
                                           (let [rid (:id rem-entry)
                                                 rstems (get stem-sets rid #{})]
                                             (if (empty? rstems)
                                               m
                                               (let [prev (double (get m rid 0.0))
                                                     sim (jaccard-similarity rstems new-stems)]
                                                 (if (> sim prev)
                                                   (assoc m rid sim)
                                                   m)))))
                                         max-jac-by-id
                                         next-remaining))]
                           (recur next-remaining
                                  next-accepted
                                  (conj selected-ids (:id entry))
                                  (cond-> file-counts f (update f (fnil inc 0)))
                                  next-max-jac
                                  next-state
                                  next-tokens
                                  (conj snapshots next-accepted)))
                         (recur next-remaining
                                accepted
                                selected-ids
                                file-counts
                                max-jac-by-id
                                est-state
                                cur-tokens
                                snapshots)))))))))

         :else
         (let [accepted (subvec order 0 best-k)
               init-st (state-for-entries accepted)]
           (loop [remaining (seq (take max-tail-pack-candidates
                                       (subvec order (inc best-k))))
                  accepted accepted
                  selected-ids (set (map :id accepted))
                  est-state init-st
                  cur-tokens (long (get-in best-packet [:budget :estimated-tokens]))
                  snapshots [accepted]]
             (let [headroom (- (long max-tokens) cur-tokens)]
               (if (or (empty? remaining) (< headroom min-tail-pack-headroom))
                 (finalize-tail-packet focus focus-resolution max-tokens traversal
                                       db compact-level metadata best-packet snapshots)
                 (let [entry (first remaining)]
                   (if-not (entry-connected? selected-ids entry)
                     (recur (next remaining) accepted selected-ids est-state cur-tokens snapshots)
                     (let [next-state (add-entry est-state entry)
                           next-tokens (long (state-tokens next-state))]
                       (if (<= next-tokens max-tokens)
                         (let [next-accepted (conj accepted entry)]
                           (recur (next remaining)
                                  next-accepted
                                  (conj selected-ids (:id entry))
                                  next-state
                                  next-tokens
                                  (conj snapshots next-accepted)))
                         (recur (next remaining) accepted selected-ids est-state cur-tokens snapshots))))))))))))))

(defn- focus-candidate [rank matched-by symbol]
  {:id (:id symbol)
   :name (:name symbol)
   :qualified-name (:qualified-name symbol)
   :rank rank
   :matched-by matched-by})

(defn resolve-symbol-focus
  "Resolve the historical symbol-name-or-ID context focus without semantic
  retrieval. All returned selected IDs are canonical graph symbol IDs."
  [graph focus limit]
  (let [db (store/database graph)
        exact (graph-read/exact-symbols db focus limit)
        matches (or (seq exact)
                    (seq (query/symbols graph focus limit)))
        selected (mapv #(focus-candidate
                         (inc %1)
                         (if (seq exact) #{:exact} #{:fts})
                         %2)
                       (range)
                       (or (seq exact) (seq matches)))]
    (when-not (seq selected)
      (throw (ex-info (str "No symbol matches context focus: " focus)
                      {:exit-code 2 :focus focus
                       :suggestions (query/symbol-suggestions graph focus)})))
    {:mode :symbol
     :strategy (if (seq exact) :exact :lexical)
     :selected selected
     :alternatives []}))

(defn- summarize-aggregates [aggregates]
  (when (seq aggregates)
    (mapv #(select-keys % [:id :name :kind :completeness
                           :member-count :member-kind])
          aggregates)))

(defn resolve-intent-focus
  "Select one or more bounded, diverse traversal roots according to the
  inspectable query plan. Unselected results remain provenance only."
  [focus {:keys [results retrieval]}]
  (when-not (seq results)
    (throw
     (ex-info
      (str "No symbol matches context intent: " focus)
      {:exit-code 2 :focus focus :retrieval retrieval})))
  (let [results (lexical/collapse-platforms results)
        candidate
        (fn [rank symbol]
          (into {}
                (remove (comp nil? val))
                {:id (:id symbol)
                 :name (:name symbol)
                 :qualified-name (:qualified-name symbol)
                 :file (:file symbol)
                 :rank rank
                 :matched-by (:matched-by symbol)
                 :score (:score symbol)
                 :source-role (:source-role symbol)
                 :fused-rank (:fused-rank symbol)
                 :final-rank (:final-rank symbol)
                 :ranking-reason (:ranking-reason symbol)
                 :pre-rerank-rank (:pre-rerank-rank symbol)
                 :post-rerank-rank (:post-rerank-rank symbol)
                 :learned-score (:learned-score symbol)
                 :intent-score (:intent-score symbol)
                 :relevance-qualified? (:relevance-qualified? symbol)
                 :relevance-reasons (:relevance-reasons symbol)
                 :structurally-qualified? (:structurally-qualified? symbol)
                 :structural-reasons (:structural-reasons symbol)
                 :aggregates (summarize-aggregates (:aggregates symbol))}))
        candidates (mapv candidate (range 1 (inc (count results))) results)
        plan (or (:query-plan retrieval)
                 {:shape :lookup :seed-mode :single :max-seeds 1})
        selected-results (intent/select-seeds results plan)
        by-id (into {} (map (juxt :id identity)) candidates)
        selected (vec (keep #(get by-id (:id %)) selected-results))
        selected-ids (set (map :id selected))
        qualified (filter :structurally-qualified? candidates)
        inventory-limit 24
        inventory (if (= :set (:shape plan))
                    (mapv #(select-keys % [:qualified-name :file])
                          (take inventory-limit qualified))
                    [])
        alternatives (->> candidates
                          (remove #(contains? selected-ids (:id %)))
                          (take 4) vec)
        raw-scores (keep (fn [r]
                           (when-let [s (or (:blended-score r) (:score r))]
                             [(:id r) (max 0.0 (double s))]))
                         results)
        max-cand-score (reduce max 0.0 (map second raw-scores))
        candidate-scores (if (pos? max-cand-score)
                           (into {} (map (fn [[id s]] [id (/ s max-cand-score)])) raw-scores)
                           {})]
    (with-meta
      {:mode :intent
       :strategy (if (some #(contains? (:matched-by %) :lateon) selected)
                   :hybrid
                   :lexical-fallback)
       :selected selected
       :inventory inventory
       :inventory-truncated? (> (count qualified) inventory-limit)
       :alternatives alternatives
       :retrieval retrieval}
      {::candidate-scores candidate-scores})))

(defn build-from-seeds
  "Build a bounded context packet from an explicit focus-resolution record.
  Only canonical IDs in :selected seed traversal; alternatives are explanatory
  metadata and never become zero-cost traversal roots."
  [graph {:keys [focus max-tokens depth directions edge-kinds]
          :or {max-tokens 8000 depth 4 directions #{:outgoing :incoming}
               edge-kinds default-edge-kinds}}
   focus-resolution]
  (let [db (store/database graph)
        max-nodes (min 256 (max 1 (quot max-tokens 8)))
        seeds (mapv :id (:selected focus-resolution))
        existing (graph-read/symbols-by-ids db seeds)
        missing (vec (remove #(contains? existing %) seeds))]
    (when-not (seq seeds)
      (throw (ex-info "Context focus resolution selected no symbols"
                      {:exit-code 2 :focus focus})))
    (when (seq missing)
      (throw (ex-info "Context focus resolution contains unknown symbols"
                      {:exit-code 2 :focus focus :missing-symbol-ids missing})))
    (let [intent-mode? (= :intent (:mode focus-resolution))
          query-terms (when (and intent-mode? (not (str/blank? focus)))
                        (lexical/query-terms focus))
          candidate-scores (when intent-mode?
                             (::candidate-scores (meta focus-resolution)))
          traversal
          (traverse db seeds {:depth depth :max-nodes max-nodes
                              :directions (set directions)
                              :edge-kinds (set edge-kinds)
                              :query-terms query-terms
                              :candidate-scores candidate-scores})
          all-symbol-ids (into []
                               (comp (map :id)
                                     (filter #(str/starts-with? (str %) "symbol:")))
                               (:order traversal))
          metadata (delay (prefetch-packet-metadata db all-symbol-ids))]
      (or (select-fitting-packet
           focus focus-resolution max-tokens traversal db 0 @metadata)
          (let [res-1 (compact-focus-resolution focus-resolution 1)]
            (select-fitting-packet
             focus res-1 max-tokens traversal db 1 @metadata))
          (let [res-2 (compact-focus-resolution focus-resolution 2)]
            (select-fitting-packet
             focus res-2 max-tokens traversal db 2 @metadata))
          (let [res-3 (compact-focus-resolution focus-resolution 3)]
            (or (select-fitting-packet
                 focus res-3 max-tokens traversal db 3 nil)
                (let [minimum (packet-for-entries
                               focus res-3 Long/MAX_VALUE
                               traversal (subvec (vec (:order traversal)) 0 1) db 3 nil)
                      tokens (get-in minimum [:budget :estimated-tokens])]
                  (throw
                   (ex-info
                    (str "Context token budget is too small; minimum is approximately "
                         tokens)
                    {:exit-code 2 :minimum-tokens tokens})))))))))

(defn build
  [graph {:keys [focus max-tokens] :as options
          :or {max-tokens 8000}}]
  (let [max-nodes (min 256 (max 1 (quot max-tokens 8)))
        resolution (resolve-symbol-focus graph focus (min 32 max-nodes))]
    (build-from-seeds graph options resolution)))

(defn markdown [packet]
  (str "# Code context: " (:focus packet) "\n\n"
       "Estimated tokens: " (get-in packet [:budget :estimated-tokens])
       " / " (get-in packet [:budget :max-tokens])
       (when (:truncated? packet) " (truncated)") "\n\n"
       "Focus resolution: "
       (name (get-in packet [:focus-resolution :strategy]))
       " (`"
       (str/join "`, `"
                 (map :id (get-in packet [:focus-resolution :selected])))
       "`)\n"
       (when (= :intent (get-in packet [:focus-resolution :mode]))
         (str "Source preference: "
              (name (get-in packet [:focus-resolution :retrieval
                                    :requested-source-preference] :none))
              " → "
              (name (get-in packet [:focus-resolution :retrieval
                                    :resolved-source-preference] :none))
              " ("
              (name (get-in packet [:focus-resolution :retrieval
                                    :source-preference-reason]
                            :explicit-preference))
              ")\n"
              "Selected source role: "
              (str/join ", "
                        (distinct
                         (map #(name (:source-role % :unknown))
                              (get-in packet [:focus-resolution :selected]))))
              "\nQuery plan: "
              (name (get-in packet [:focus-resolution :retrieval
                                    :query-plan :shape] :lookup))
              " / "
              (name (get-in packet [:focus-resolution :retrieval
                                    :query-plan :seed-mode] :single))
              " (" (count (get-in packet [:focus-resolution :selected]))
              " selected)"
              "\nPlanning authority: "
              (name (get-in packet [:focus-resolution :retrieval
                                    :query-plan :planning-authority]
                            :unknown))
              " ("
              (name (get-in packet [:focus-resolution :retrieval
                                    :query-plan :reason]
                            :unknown))
              ")"
              "\nEvidence qualification: "
              (name (get-in packet [:focus-resolution :retrieval
                                    :query-plan :evidence-status]
                            :unknown))
              "; seed selection: "
              (name (get-in packet [:focus-resolution :retrieval
                                    :query-plan :seed-selection-authority]
                            :unknown))
              "\nStructural support: "
              (get-in packet [:focus-resolution :retrieval :query-plan
                              :structural-support :qualified-candidates] 0)
              " qualified candidates, "
              (get-in packet [:focus-resolution :retrieval :query-plan
                              :structural-support :exact-relationships] 0)
              " exact execution relationships"
              "\nComplete aggregate support: "
              (get-in packet [:focus-resolution :retrieval :query-plan
                              :structural-support :complete-aggregates] 0)
              "\nAnswerability: "
              (name (get-in packet [:focus-resolution :retrieval
                                    :query-plan :answerability :status]
                            :unknown))
              " ("
              (name (get-in packet [:focus-resolution :retrieval
                                    :query-plan :answerability :reason]
                            :not-evaluated))
              ")"
              "\nSemantic retrieval: "
              (name (get-in packet [:focus-resolution :retrieval :status]
                            :unknown))
              " in "
              (get-in packet [:focus-resolution :retrieval :latency-ms] 0)
              " ms, timeout "
              (get-in packet [:focus-resolution :retrieval
                              :effective-timeout-ms] 0)
              " ms"
              "\nLearned reranker: "
              (name (get-in packet [:focus-resolution :retrieval
                                    :reranker :provider] :none))
              " / "
              (name (get-in packet [:focus-resolution :retrieval
                                    :reranker :status] :unknown))
              " in "
              (get-in packet [:focus-resolution :retrieval
                              :reranker :latency-ms] 0)
              " ms; "
              (get-in packet [:focus-resolution :retrieval
                              :reranker :candidate-count] 0)
              " candidates; cache "
              (get-in packet [:focus-resolution :retrieval
                              :reranker :cache-hits] 0)
              " hit / "
              (get-in packet [:focus-resolution :retrieval
                              :reranker :cache-misses] 0)
              " miss"
              "\n"))
       "\n"
       (when (seq (:aggregates packet))
         (str "## Aggregates\n\n"
              (str/join
               "\n"
               (for [{:keys [id name kind completeness member-count
                             member-kind file line members omitted-members]}
                     (:aggregates packet)]
                 (str "- `" name "` — " (clojure.core/name kind)
                      ", " (clojure.core/name completeness) ", " member-count " "
                      (clojure.core/name member-kind) " members at `" file ":" line "`"
                      " (`" id "`)"
                      (when (or (seq members) (pos? (long (or omitted-members 0))))
                        (str "\n  - Members: "
                             (str/join
                              ", "
                              (concat
                               (map (fn [{:keys [key value evidence]}]
                                      (str (if key (str key " => " value) value)
                                           " [" (clojure.core/name evidence) "]"))
                                    members)
                               (when (pos? (long (or omitted-members 0)))
                                 [(str "… (+" omitted-members " other members)")]))))))))
              "\n\n"))
       (when (seq (:containers packet))
         (str "## Containers\n\n"
              (str/join
               "\n"
               (for [{:keys [id name kind completeness members omitted-members]}
                     (:containers packet)]
                 (str "- `" name "` — " (clojure.core/name kind)
                      ", " (clojure.core/name completeness)
                      " (`" id "`)"
                      (when (or (seq members) (pos? (long (or omitted-members 0))))
                        (str "\n  - Contains: "
                             (str/join
                              ", "
                              (concat
                               (map (fn [{:keys [qualified-name kind]}]
                                      (str "`" qualified-name "` ["
                                           (clojure.core/name kind) "]"))
                                    members)
                               (when (pos? (long (or omitted-members 0)))
                                 [(str "… (+" omitted-members " other members)")]))))))))
              "\n\n"))
       (when (seq (get-in packet [:focus-resolution :inventory]))
         (str "## Structurally qualified inventory\n\n"
              (str/join
               "\n"
               (for [{:keys [qualified-name file]}
                     (get-in packet [:focus-resolution :inventory])]
                 (str "- `" qualified-name "`"
                      (when file (str " — `" file "`")))))
              (when (get-in packet [:focus-resolution :inventory-truncated?])
                "\n- … additional qualified candidates omitted by the packet bound")
              "\n\n"))
       "## Symbols\n\n"
       (str/join
        "\n"
        (for [{:keys [id qualified-name kind file line signature doc
                      path-cost selected-path]} (:symbols packet)]
          (str "- `" qualified-name "` — " (name kind) " at `" file ":" line "`"
               " (`" id "`, path cost " path-cost ")"
               (when (seq signature) (str "\n  - Signature: `" signature "`"))
               (when (seq doc) (str "\n  - " (str/replace doc #"\s+" " ")))
               (when (seq selected-path)
                 (str "\n  - Selected path: "
                      (str/join " → " (map (comp name :kind) selected-path)))))))
       (let [shown (set (map :id (:symbols packet)))
             others (remove #(contains? shown (:id %))
                            (get-in packet [:focus-resolution :alternatives]))]
         (when (seq others)
           (str "\n\n## Other matches\n\n"
                (str/join
                 "\n"
                 (for [{:keys [id qualified-name file]} others]
                   (str "- `" qualified-name "` — in `" file "` (`" id "`)"))))))
       "\n\n## Topics\n\n"
       (if (seq (:topics packet))
         (str/join
          "\n"
          (for [{:keys [id kind key path-cost]} (:topics packet)]
            (str "- `" key "` — " (name kind) " (`" id
                 "`, path cost " path-cost ")")))
         "None")
       "\n\n## Relationships\n\n"
       (if (seq (:relationships packet))
         (str/join
          "\n"
          (for [{:keys [kind from to evidence line]} (:relationships packet)]
            (str "- " (name kind) ": `" from "` → `" to
                 "` (" (name evidence) ", line " line ")")))
         "None")
       "\n\n## Effects\n\n"
       (if (seq (:effects packet))
         (str/join "\n"
                   (for [{:keys [kind symbol-id detail]} (:effects packet)]
                     (str "- " (name kind) " in `" symbol-id "`: " detail)))
         "None")
       "\n\n## Diagnostic references\n\n"
       (pr-str (get-in packet [:diagnostics :references]))
       "\n"))
