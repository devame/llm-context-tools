(ns llm-context.semantic.graph-propagation
  "Query-conditioned 1-2 hop Personalized PageRank (PPR) and HITS Hub-Authority
  scoring over bounded Stage-1 candidate subgraphs."
  (:require [llm-context.lexical :as lexical]
            [llm-context.source-role :as source-role]))

(def edge-kind-weights
  {:edge.kind/calls 1.0
   :edge.kind/macro-invokes 0.9
   :edge.kind/references 0.5
   :edge.kind/topic-bridge 0.7})

(def ^:private direct-edge-kinds
  #{:edge.kind/calls :edge.kind/macro-invokes :edge.kind/references})

(def ^:private call-edge-kinds
  #{:edge.kind/calls :edge.kind/macro-invokes})

(def ^:private topic-edge-kinds
  #{:edge.kind/event-dispatches :edge.kind/subscribes :edge.kind/topic-registers})

(def ^:private container-kinds
  #{:symbol.kind/namespace :symbol.kind/module})

(def ^:private ppr-alpha 0.55)
(def ^:private max-topic-bridge-fanout 24)
(def ^:private max-ppr-seeds 20)

(defn- entry-key [entry]
  (or (:k entry) (lexical/canonical-key (or (:enriched entry) entry))))

(defn- eligible-entry?
  [production-only? overrides entry]
  (let [sym (or (:enriched entry) entry)
        tier (long (or (:tier entry) 2))
        file (:file sym)]
    (and (= 2 tier)
         (not (contains? container-kinds (:kind sym)))
         (if (and production-only? (string? file) (seq file))
           (= :production (source-role/classify file overrides))
           true))))

(defn- add-directed-edge [adj from-k to-k weight]
  (update-in adj [from-k to-k] (fnil max 0.0) (double weight)))

(defn- add-ppr-edge [adj from-k to-k weight]
  (let [w (double weight)]
    (-> adj
        (update-in [from-k to-k] (fnil + 0.0) w)
        (update-in [to-k from-k] (fnil + 0.0) (* 0.65 w)))))

(defn- seed-distribution [eligible]
  (let [top-seeds (->> eligible
                       (sort-by (juxt (comp - #(double (or (:stage1-score %) 0.0)))
                                      #(str (entry-key %))))
                       (take max-ppr-seeds)
                       vec)]
    (if (empty? top-seeds)
      {}
      (let [pos-scores (keep #(let [s (double (or (:stage1-score %) 0.0))]
                                (when (pos? s) s))
                             top-seeds)
            floor (if (seq pos-scores) (* 0.5 (double (reduce min pos-scores))) 0.0)
            weights (mapv (fn [e]
                            (max 0.0 (- (double (or (:stage1-score e) 0.0)) floor)))
                          top-seeds)
            total (double (reduce + 0.0 weights))]
        (if (pos? total)
          (zipmap (map entry-key top-seeds)
                  (map #(/ (double %) total) weights))
          (let [u (/ 1.0 (double (count top-seeds)))]
            (into {} (map (fn [e] [(entry-key e) u])) top-seeds)))))))

(defn- ppr-step [p0 out-adj out-degrees dist]
  (let [acc (reduce-kv
             (fn [m u r-u]
               (if (pos? (double r-u))
                 (if-let [nbrs (get out-adj u)]
                   (let [denom (+ (double (get out-degrees u 0.0)) 2.0)
                         scale (/ (* (- 1.0 ppr-alpha) (double r-u)) denom)]
                     (reduce-kv (fn [inner v w]
                                  (assoc inner v (+ (double (get inner v 0.0))
                                                    (* scale (double w)))))
                                m
                                nbrs))
                   m)
                 m))
             {}
             dist)]
    (reduce-kv (fn [m k p]
                 (assoc m k (+ (double (get m k 0.0)) (* ppr-alpha (double p)))))
               acc
               p0)))

(defn propagate
  "Compute normalized {:ppr {k double} :hub {k double}} scores in [0, 1] over
  Tier-2 non-container entries using 2-iteration PPR seeded from the top-20
  Stage-1 entries and HITS hub coupling across outgoing call/macro edges."
  ([entries edges]
   (propagate entries edges {}))
  ([entries edges {:keys [production-only? source-role-overrides]}]
   (let [eligible (filterv #(eligible-entry? production-only? source-role-overrides %) entries)]
     (if (or (< (count eligible) 2) (empty? edges))
       {:ppr {} :hub {}}
       (let [id->key (reduce (fn [m e]
                               (let [k (entry-key e)
                                     ids (or (seq (:ids-for-k e))
                                             (when-let [id (or (:id e) (get-in e [:enriched :id]))]
                                               [id]))]
                                 (reduce (fn [acc id] (assoc acc id k)) m ids)))
                             {}
                             eligible)
             {:keys [direct call-out out-targets topic-members]}
             (reduce
              (fn [acc {:keys [kind from to]}]
                (let [from-k (get id->key from)
                      to-k (get id->key to)]
                  (cond
                    (and from-k (contains? topic-edge-kinds kind) to)
                    (update-in acc [:topic-members to] (fnil conj #{}) from-k)

                    (and from-k (contains? direct-edge-kinds kind))
                    (let [acc (if (contains? call-edge-kinds kind)
                                (update-in acc [:out-targets from-k] (fnil conj #{}) to)
                                acc)]
                      (if (and to-k (not= from-k to-k))
                        (let [w (double (get edge-kind-weights kind 0.5))
                              acc (update acc :direct add-directed-edge from-k to-k w)]
                          (if (contains? call-edge-kinds kind)
                            (update-in acc [:call-out from-k] (fnil conj #{}) to-k)
                            acc))
                        acc))

                    :else acc)))
              {:direct {} :call-out {} :out-targets {} :topic-members {}}
              edges)
             topic-weight (double (:edge.kind/topic-bridge edge-kind-weights))
             direct+topics
             (reduce-kv
              (fn [adj _ members]
                (let [ks (vec members)]
                  (if (or (< (count ks) 2) (> (count ks) max-topic-bridge-fanout))
                    adj
                    (reduce (fn [a u]
                              (reduce (fn [inner v]
                                        (if (= u v)
                                          inner
                                          (add-directed-edge inner u v topic-weight)))
                                      a
                                      ks))
                            adj
                            ks))))
              direct
              topic-members)
             out-adj
             (reduce-kv
              (fn [adj u nbrs]
                (reduce-kv (fn [a v w] (add-ppr-edge a u v w)) adj nbrs))
              {}
              direct+topics)
             out-degrees
             (into {}
                   (map (fn [[u nbrs]] [u (reduce + 0.0 (vals nbrs))]))
                   out-adj)
             p0 (seed-distribution eligible)
             r2 (if (seq out-adj)
                  (->> p0
                       (ppr-step p0 out-adj out-degrees)
                       (ppr-step p0 out-adj out-degrees))
                  p0)
             ppr-gains
             (into {}
                   (keep (fn [e]
                           (let [k (entry-key e)
                                 gain (max 0.0 (- (double (get r2 k 0.0))
                                                  (* ppr-alpha (double (get p0 k 0.0)))))]
                             (when (pos? gain)
                               [k gain]))))
                   eligible)
             max-gain (reduce max 0.0 (vals ppr-gains))
             ppr-denom (max 0.05 max-gain)
             ppr-map (into {}
                           (map (fn [[k gain]] [k (min 1.0 (/ (double gain) ppr-denom))]))
                           ppr-gains)
             raw-hubs
             (into {}
                   (keep (fn [e]
                           (let [u (entry-key e)
                                 targets (get call-out u)
                                 matched (filterv #(pos? (double (get p0 % 0.0))) targets)
                                 m-count (count matched)]
                             (when (>= m-count 2)
                               (let [sum-p0 (reduce + 0.0 (map #(double (get p0 % 0.0)) matched))
                                     mult (min 1.0 (/ (double (dec m-count)) 2.0))
                                     out-deg (long (count (get out-targets u targets)))
                                     raw (/ (* mult sum-p0) (+ 1.0 (* 0.1 (double out-deg))))]
                                 (when (pos? raw)
                                   [u raw]))))))
                   eligible)
             max-hub (reduce max 0.0 (vals raw-hubs))
             hub-denom (max 0.15 max-hub)
             hub-map (into {}
                           (map (fn [[u raw]] [u (min 1.0 (/ (double raw) hub-denom))]))
                           raw-hubs)]
         {:ppr ppr-map
          :hub hub-map})))))
