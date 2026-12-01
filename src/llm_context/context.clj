(ns llm-context.context
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [llm-context.graph.read :as graph-read]
            [llm-context.intent :as intent]
            [llm-context.lexical :as lexical]
            [llm-context.model.schema :as schema]
            [llm-context.query :as query]
            [llm-context.store :as store])
  (:import [java.util Comparator PriorityQueue]))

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
  (merge (graph-read/symbols-by-ids db ids)
         (graph-read/topics-by-ids db ids)))

(defn- traverse
  [db seeds {:keys [depth max-nodes directions edge-kinds query-terms candidate-scores]}]
  (let [intent-mode? (boolean (or (seq query-terms) (seq candidate-scores)))
        queue (PriorityQueue. 32 (queue-comparator))
        seed-catalog (graph-read/symbols-by-ids db seeds)
        focus (get seed-catalog (first seeds))
        catalog (atom seed-catalog)
        best (atom {})
        discovered (atom (set seeds))
        depth-truncated? (atom false)]
    (doseq [[seed-index seed] (map-indexed vector seeds)
            :let [symbol (get seed-catalog seed)]]
      (.add queue {:id seed :cost 0.0 :seed-index seed-index
                   :depth 0 :proximity 0
                   :qualified (:qualified-name symbol)
                   :path []}))
    (loop [selected []]
      (if (or (.isEmpty queue) (>= (count selected) max-nodes))
        {:order selected :catalog @catalog
         :graph-truncated? (or @depth-truncated? (not (.isEmpty queue)))}
        (let [entry (.poll queue)
              id (:id entry)]
          (if (contains? @best id)
            (recur selected)
            (do
              (swap! best assoc id entry)
              (let [selected (conj selected entry)]
                (if (>= (:depth entry) depth)
                  (do
                    (when (some
                           (fn [step]
                             (not (contains? @discovered
                                             (node-neighbor step id))))
                           (graph-read/adjacent-exact
                            db [id] {:directions directions
                                     :edge-kinds edge-kinds :limit 20}))
                      (reset! depth-truncated? true))
                    (recur selected))
                  (let [steps
                        (graph-read/adjacent-exact
                         db [id] {:directions directions
                                  :edge-kinds edge-kinds
                                  :limit (if intent-mode?
                                           (min 200 (* 3 (inc (- max-nodes
                                                                 (count selected)))))
                                           (inc (- max-nodes
                                                   (count selected))))})
                        steps (filter #(expandable-step? @catalog id %) steps)
                        neighbor-ids
                        (->> steps
                             (map #(node-neighbor % id))
                             (remove #(contains? @best %))
                             distinct
                             vec)
                        neighbors (node-records db neighbor-ids)]
                    (swap! catalog merge neighbors)
                    (swap! discovered into neighbor-ids)
                    (doseq [step steps
                            :let [neighbor-id (node-neighbor step id)
                                  neighbor (get neighbors neighbor-id)]
                            :when (and neighbor
                                       (not (contains? @best neighbor-id)))]
                      (let [base-cost (double (get edge-costs (:kind step) 2.0))
                            step-cost (if (and intent-mode? (not= :topic (:to-type step)))
                                        (let [lex-rel (if (seq query-terms)
                                                        (lexical/coverage
                                                         query-terms
                                                         [(:name neighbor)
                                                          (:qualified-name neighbor)
                                                          (:signature neighbor)
                                                          (:doc neighbor)
                                                          (:literals neighbor)
                                                          (:body-terms neighbor)])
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
                    (recur selected)))))))))))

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

(defn- packet-for-entries
  ([focus focus-resolution max-tokens traversal selected db]
   (packet-for-entries focus focus-resolution max-tokens traversal selected db 0))
  ([focus focus-resolution max-tokens traversal selected db compact-level]
   (let [selected-ids (set (map :id selected))
         seed-ids (set (map :id (:selected focus-resolution)))
         set-plan? (= :set (get-in focus-resolution [:retrieval :query-plan :shape]))
         selected-symbols (filter #(str/starts-with? (:id %) "symbol:")
                                  selected)
         selected-topics (filter #(str/starts-with? (:id %) "topic:")
                                 selected)
         catalog (:catalog traversal)
         symbol-ids (mapv :id selected-symbols)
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
                        (graph-read/aggregates-for-symbols db symbol-ids))
         seed-aggregate-ids (when agg-by-owner
                              (->> (select-keys agg-by-owner seed-ids)
                                   vals (apply concat) (map :id) set))
         aggregates (if (<= compact-level 2)
                      (-> (->> agg-by-owner vals (apply concat) (sort-by :id) vec)
                          (compact-aggregates seed-aggregate-ids set-plan? compact-level))
                      [])
         containers (if (<= compact-level 2)
                      (compact-containers
                       (graph-read/containers-for-symbols db symbol-ids)
                       seed-ids selected-ids compact-level)
                      [])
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
                  (let [sym (dissoc (get catalog (:id entry)) :literals :body-terms)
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
                selected-symbols)
          :topics
          (if (>= compact-level 3)
            []
            (mapv (fn [entry]
                    (assoc (get catalog (:id entry))
                           :path-cost (:cost entry)
                           :selected-path (:path entry)))
                  selected-topics))
          :relationships relationships
          :aggregates aggregates
          :containers containers
          :effects (if (>= compact-level 3)
                     []
                     (graph-read/effects-for-symbols db symbol-ids))
          :diagnostics (if (>= compact-level 3)
                         {}
                         {:references
                          (graph-read/reference-summary db symbol-ids)})
          :truncation
          {:graph? (:graph-truncated? traversal)
           :token-budget? (< (count selected) (count (:order traversal)))}}]
     (-> packet
         (assoc :truncated? (boolean
                             (some true? (vals (:truncation packet)))))
         (assoc-in [:budget :estimated-tokens] (estimate-tokens packet))))))

(defn- entry-connected?
  [selected-ids {:keys [id path]}]
  (every? (fn [{:keys [from to]}]
            (and (or (= from id) (contains? selected-ids from))
                 (or (= to id) (contains? selected-ids to))))
          path))

(defn- largest-fitting-prefix
  ([focus focus-resolution max-tokens traversal order db]
   (largest-fitting-prefix focus focus-resolution max-tokens traversal order db 0))
  ([focus focus-resolution max-tokens traversal order db compact-level]
   (loop [low 1 high (count order) best nil]
     (if (> low high)
       best
       (let [middle (quot (+ low high) 2)
             packet (packet-for-entries focus focus-resolution max-tokens
                                        traversal (subvec order 0 middle) db compact-level)]
         (if (<= (get-in packet [:budget :estimated-tokens]) max-tokens)
           (recur (inc middle) high {:count middle :packet packet})
           (recur low (dec middle) best)))))))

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

(defn- mmr-score [entry catalog file-counts accepted-stems stem-sets]
  (let [sym (get catalog (:id entry))
        rel (/ 1.0 (+ 1.0 (double (:cost entry 0.0))))
        same-file (long (get file-counts (:file sym) 0))
        file-pen (* 0.35 (min 1.0 (/ (double same-file) 3.0)))
        estems (get stem-sets (:id entry) #{})
        max-jac (reduce max 0.0 (map #(jaccard-similarity estems %) accepted-stems))
        redundancy (+ file-pen (* 0.25 max-jac))]
    (- (* 0.72 rel) (* 0.28 redundancy))))

(defn- select-fitting-packet
  "Pack the longest fitting traversal prefix, then skip oversized candidates (or
  apply MMR-guided selection in :intent mode) so smaller connected neighbors
  still use remaining token headroom."
  ([focus focus-resolution max-tokens traversal db]
   (select-fitting-packet focus focus-resolution max-tokens traversal db 0))
  ([focus focus-resolution max-tokens traversal db compact-level]
   (let [order (vec (:order traversal))]
     (when-let [{best-k :count best-packet :packet}
                (largest-fitting-prefix focus focus-resolution max-tokens
                                        traversal order db compact-level)]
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
                               (concat accepted pool))]
           (loop [remaining pool
                  accepted accepted
                  selected-ids (set (map :id accepted))
                  file-counts (frequencies (keep #(some-> (get catalog (:id %)) :file) accepted))
                  accepted-stems (mapv #(get stem-sets (:id %) #{}) accepted)
                  best-packet best-packet]
             (let [headroom (- (long max-tokens)
                               (long (get-in best-packet [:budget :estimated-tokens])))]
               (if (or (empty? remaining) (< headroom min-tail-pack-headroom))
                 best-packet
                 (let [connected (filterv #(entry-connected? selected-ids %) remaining)]
                   (if (empty? connected)
                     best-packet
                     (let [chosen (first
                                   (sort-by
                                    (fn [e]
                                      [(- (mmr-score e catalog file-counts accepted-stems stem-sets))
                                       (long (::tail-idx e))])
                                    connected))
                           entry (dissoc chosen ::tail-idx)
                           next-remaining (filterv #(not= (:id %) (:id entry)) remaining)
                           next-accepted (conj accepted entry)
                           candidate (packet-for-entries
                                      focus focus-resolution max-tokens
                                      traversal next-accepted db compact-level)]
                       (if (<= (get-in candidate [:budget :estimated-tokens]) max-tokens)
                         (let [f (some-> (get catalog (:id entry)) :file)]
                           (recur next-remaining
                                  next-accepted
                                  (conj selected-ids (:id entry))
                                  (cond-> file-counts f (update f (fnil inc 0)))
                                  (conj accepted-stems (get stem-sets (:id entry) #{}))
                                  candidate))
                         (recur next-remaining
                                accepted
                                selected-ids
                                file-counts
                                accepted-stems
                                best-packet)))))))))

         :else
         (loop [remaining (seq (take max-tail-pack-candidates
                                     (subvec order (inc best-k))))
                accepted (subvec order 0 best-k)
                selected-ids (set (map :id accepted))
                best-packet best-packet]
           (let [headroom (- (long max-tokens)
                             (long (get-in best-packet [:budget :estimated-tokens])))]
             (if (or (empty? remaining) (< headroom min-tail-pack-headroom))
               best-packet
               (let [entry (first remaining)]
                 (if-not (entry-connected? selected-ids entry)
                   (recur (next remaining) accepted selected-ids best-packet)
                   (let [next-accepted (conj accepted entry)
                         candidate (packet-for-entries
                                    focus focus-resolution max-tokens
                                    traversal next-accepted db compact-level)]
                     (if (<= (get-in candidate [:budget :estimated-tokens]) max-tokens)
                       (recur (next remaining)
                              next-accepted
                              (conj selected-ids (:id entry))
                              candidate)
                       (recur (next remaining) accepted selected-ids best-packet)))))))))))))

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
                 :intent-qualified? (:intent-qualified? symbol)
                 :intent-reasons (:intent-reasons symbol)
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
        max-nodes (max 1 (quot max-tokens 8))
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
                        (intent/terms focus))
          candidate-scores (when intent-mode?
                             (::candidate-scores (meta focus-resolution)))
          traversal
          (traverse db seeds {:depth depth :max-nodes max-nodes
                              :directions (set directions)
                              :edge-kinds (set edge-kinds)
                              :query-terms query-terms
                              :candidate-scores candidate-scores})]
      (or (select-fitting-packet
           focus focus-resolution max-tokens traversal db 0)
          (let [res-1 (compact-focus-resolution focus-resolution 1)]
            (select-fitting-packet
             focus res-1 max-tokens traversal db 1))
          (let [res-2 (compact-focus-resolution focus-resolution 2)]
            (select-fitting-packet
             focus res-2 max-tokens traversal db 2))
          (let [res-3 (compact-focus-resolution focus-resolution 3)]
            (or (select-fitting-packet
                 focus res-3 max-tokens traversal db 3)
                (let [minimum (packet-for-entries
                               focus res-3 Long/MAX_VALUE
                               traversal (subvec (vec (:order traversal)) 0 1) db 3)
                      tokens (get-in minimum [:budget :estimated-tokens])]
                  (throw
                   (ex-info
                    (str "Context token budget is too small; minimum is approximately "
                         tokens)
                    {:exit-code 2 :minimum-tokens tokens})))))))))

(defn build
  [graph {:keys [focus max-tokens] :as options
          :or {max-tokens 8000}}]
  (let [max-nodes (max 1 (quot max-tokens 8))
        resolution (resolve-symbol-focus graph focus max-nodes)]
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
