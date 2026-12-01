(ns llm-context.global.merged-view
  "Merged GraphStore and GraphRead backend combining an immutable Datalevin base
  snapshot with a per-workspace delta overlay."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [datalevin.core :as d]
            [llm-context.graph.read :as graph-read]
            [llm-context.semantic.reconcile :as semantic-reconcile]
            [llm-context.source-role :as source-role]
            [llm-context.store :as store])
  (:import [java.io Closeable]))

(defn- subtract-map [base-map sub-map add-map]
  (let [keys-set (set (concat (keys base-map) (keys sub-map) (keys add-map)))]
    (into (sorted-map)
          (keep (fn [k]
                  (let [v (+ (- (long (get base-map k 0))
                                (long (get sub-map k 0)))
                             (long (get add-map k 0)))]
                    (when (pos? v) [k v]))))
          keys-set)))

(defn- tombstoned-symbol? [overlay symbol-record]
  (contains? (:tombstone-file-ids overlay) (:file-id symbol-record)))

(defn- overlay-symbol? [overlay id]
  (contains? (:symbols-by-id overlay) id))

(defn- surviving-base-symbol-record [base-db overlay id]
  (when-not (overlay-symbol? overlay id)
    (when-let [rec (graph-read/symbol-by-id base-db id)]
      (when-not (tombstoned-symbol? overlay rec)
        rec))))

(defn- merged-symbol-by-id [base-db overlay id]
  (or (get (:symbols-by-id overlay) id)
      (when-let [rec (graph-read/symbol-by-id base-db id)]
        (when-not (tombstoned-symbol? overlay rec)
          rec))))

(defn- merged-symbols-by-ids [base-db overlay ids]
  (let [ids (vec (distinct ids))
        from-ov (select-keys (:symbols-by-id overlay) ids)
        remaining (remove #(contains? from-ov %) ids)
        from-base (if (seq remaining)
                    (into {}
                          (remove (fn [[_ rec]] (tombstoned-symbol? overlay rec)))
                          (graph-read/symbols-by-ids base-db remaining))
                    {})]
    (merge from-base from-ov)))

(defn- merged-symbol-summaries-by-ids [base-db overlay ids]
  (let [ids (vec (distinct ids))
        from-ov (into {}
                      (keep (fn [id]
                              (when-let [s (get (:symbols-by-id overlay) id)]
                                [id (select-keys s [:id :name :qualified-name :file :file-id :kind :platform])])))
                      ids)
        remaining (remove #(contains? from-ov %) ids)
        from-base (if (seq remaining)
                    (into {}
                          (remove (fn [[_ rec]] (tombstoned-symbol? overlay rec)))
                          (graph-read/symbol-summaries-by-ids base-db remaining))
                    {})]
    (merge from-base from-ov)))

(defn- merged-file-symbols [base-db overlay file-path]
  (if-let [ov-file (get (:files-by-path overlay) file-path)]
    (let [fid (:file/id ov-file)]
      (->> (:raw-symbols overlay)
           (filter #(= fid (:symbol/file %)))
           (map (fn [s]
                  (let [rec (get (:symbols-by-id overlay) (:symbol/id s))]
                    (cond-> rec
                      (:source/end-line s) (assoc :end-line (:source/end-line s))))))
           (sort-by (juxt #(or (:line %) 0)
                          #(or (:end-line %) (:line %) 0)
                          :name
                          :id))
           vec))
    (if (contains? (:tombstone-paths overlay) file-path)
      []
      (graph-read/file-symbols base-db file-path))))

(defn- merged-exact-symbols-batch [base-db overlay terms limit]
  (let [terms (vec (distinct (remove str/blank? terms)))]
    (if (empty? terms)
      []
      (let [ov-matches (->> terms
                            (mapcat (fn [term]
                                      (concat (when-let [by-id (get (:symbols-by-id overlay) term)] [by-id])
                                              (get (:symbols-by-name overlay) term)
                                              (get (:symbols-by-qname overlay) term))))
                            distinct)
            base-matches (->> (graph-read/exact-symbols-batch
                               base-db terms (when limit (* 2 (long limit))))
                              (remove #(or (tombstoned-symbol? overlay %)
                                           (overlay-symbol? overlay (:id %)))))
            sorted (->> (concat ov-matches base-matches)
                        distinct
                        (sort-by (juxt :qualified-name :id)))]
        (vec (if limit (take limit sorted) sorted))))))

(defn- merged-exact-symbols [base-db overlay term limit]
  (merged-exact-symbols-batch base-db overlay [term] limit))

(defn- merged-topics-by-ids [base-db overlay ids]
  (let [ids (vec (distinct ids))
        from-ov (select-keys (:topics-by-id overlay) ids)
        remaining (remove #(contains? from-ov %) ids)
        from-base (if (seq remaining) (graph-read/topics-by-ids base-db remaining) {})]
    (merge from-base from-ov)))

(defn- surviving-base-edge? [overlay edge]
  (let [from-id (or (get-in edge [:edge/from :symbol/id]) (:edge/from edge))
        to-id (or (get-in edge [:edge/to :symbol/id])
                  (get-in edge [:edge/to :topic/id])
                  (:edge/to edge))]
    (and (not (contains? (:tombstone-symbol-ids overlay) from-id))
         (not (contains? (:removed-symbol-ids overlay) to-id)))))

(defn- overlay-edge-record [direction edge]
  (let [from (:edge/from edge)
        to (:edge/to edge)]
    {:edge-id (:edge/id edge)
     :kind (:edge/kind edge)
     :from from
     :to to
     :direction direction
     :from-type :symbol
     :to-type (if (str/starts-with? (str to) "topic:") :topic :symbol)
     :evidence (:edge/evidence edge)
     :line (or (:source/start-line edge) 1)}))

(defn- merged-adjacent-exact
  [base-db overlay frontier-ids {:keys [directions edge-kinds limit]
                                 :or {directions #{:outgoing :incoming}
                                      limit 200}
                                 :as opts}]
  (if-not (and (seq frontier-ids) (pos? limit))
    []
    (let [kinds (set edge-kinds)
          tombstone-syms (:tombstone-symbol-ids overlay)
          removed-syms (:removed-symbol-ids overlay)
          base-limit (max 64 (* 4 (long limit)))
          base-rows (->> (graph-read/adjacent-exact base-db frontier-ids (assoc opts :limit base-limit))
                         (remove (fn [{:keys [from to]}]
                                   (or (contains? tombstone-syms from)
                                       (contains? removed-syms to)))))
          ov-rows
          (mapcat
           (fn [fid]
             (concat
              (when (directions :outgoing)
                (->> (get-in overlay [:edges-by-from fid])
                     (filter #(and (= :resolution/exact (:edge/resolution %))
                                   (contains? kinds (:edge/kind %))))
                     (map #(overlay-edge-record :outgoing %))))
              (when (directions :incoming)
                (->> (get-in overlay [:edges-by-to fid])
                     (filter #(and (= :resolution/exact (:edge/resolution %))
                                   (contains? kinds (:edge/kind %))))
                     (map #(overlay-edge-record :incoming %))))))
           frontier-ids)
          deduped (reduce (fn [m row]
                            (assoc m [(:edge-id row) (:direction row)] row))
                          {}
                          (concat base-rows ov-rows))]
      (->> (vals deduped)
           (sort-by (juxt :kind :from :to :edge-id :direction))
           (take limit)
           vec))))

(defn- merged-outgoing-call-targets [base-db overlay source-ids visited limit]
  (if-not (and (seq source-ids) (pos? limit))
    []
    (let [adj (merged-adjacent-exact base-db overlay source-ids
                                     {:directions #{:outgoing}
                                      :edge-kinds #{:edge.kind/calls}
                                      :limit (* 4 (long limit))})
          target-ids (->> adj
                          (map :to)
                          (remove #(or (contains? visited %)
                                       (str/starts-with? (str %) "topic:")))
                          distinct)
          syms (merged-symbols-by-ids base-db overlay target-ids)]
      (->> target-ids
           (keep (fn [tid]
                   (when-let [s (get syms tid)]
                     {:id tid :qualified-name (:qualified-name s)})))
           (sort-by (juxt :qualified-name :id))
           (take limit)
           vec))))

(defn- merged-aggregates-for-symbols [base-db overlay symbol-ids]
  (let [tombstoned (:tombstone-symbol-ids overlay)
        surviving-ids (remove #(contains? tombstoned %) symbol-ids)
        from-base (if (seq surviving-ids)
                    (graph-read/aggregates-for-symbols base-db surviving-ids)
                    {})
        from-ov (select-keys (:aggregates-by-owner overlay) symbol-ids)]
    (merge from-base from-ov)))

(defn- merged-containers-for-symbols [base-db overlay symbol-ids]
  (let [syms (merged-symbols-by-ids base-db overlay symbol-ids)
        containers (filter #(contains? #{:symbol.kind/namespace :symbol.kind/module}
                                       (:kind %))
                           (vals syms))]
    (if (empty? containers)
      []
      (let [cids (mapv :id containers)
            edges (merged-adjacent-exact base-db overlay cids
                                         {:directions #{:outgoing}
                                          :edge-kinds #{:edge.kind/contains}
                                          :limit 2000})
            member-ids (distinct (map :to edges))
            members-map (merged-symbols-by-ids base-db overlay member-ids)
            by-container (group-by :from edges)]
        (->> containers
             (keep (fn [c]
                     (when-let [ces (seq (get by-container (:id c)))]
                       {:id (:id c)
                        :name (:qualified-name c)
                        :kind (:kind c)
                        :completeness :complete-static
                        :members (->> ces
                                      (keep #(get members-map (:to %)))
                                      (map (fn [m]
                                             {:id (:id m)
                                              :name (:name m)
                                              :qualified-name (:qualified-name m)
                                              :kind (:kind m)
                                              :file (:file m)
                                              :line (or (:line m) 1)}))
                                      (sort-by (juxt :qualified-name :id))
                                      vec)})))
             (sort-by :name)
             vec)))))

(defn- merged-effects-for-symbols [base-db overlay symbol-ids]
  (let [tombstoned (:tombstone-symbol-ids overlay)
        surviving-ids (remove #(contains? tombstoned %) symbol-ids)
        from-base (if (seq surviving-ids)
                    (graph-read/effects-for-symbols base-db surviving-ids)
                    [])
        from-ov (mapcat (fn [sid]
                          (let [sym (get (:symbols-by-id overlay) sid)]
                            (map (fn [eff]
                                   {:kind (:effect/kind eff)
                                    :symbol-id sid
                                    :detail (:effect/detail eff)
                                    :confidence (:effect/confidence eff)
                                    :file (:file sym)
                                    :line (or (:source/start-line eff) 1)})
                                 (get-in overlay [:effects-by-symbol sid]))))
                        symbol-ids)]
    (->> (concat from-base from-ov)
         (sort-by (juxt :symbol-id :line :kind))
         vec)))

(defn- merged-production-caller-counts [base-db overlay symbol-ids]
  (if-not (seq symbol-ids)
    {}
    (let [ids (vec (distinct symbol-ids))
          tombstone-syms (or (:tombstone-symbol-ids overlay) #{})
          base-rows (graph-read/prepared-q
                     base-db
                     '[:find ?to-id ?from-id ?from-path
                       :in $ [?to-id ...]
                       :where
                       [?to :symbol/id ?to-id]
                       [?edge :edge/to ?to]
                       [?edge :edge/kind ?k]
                       [(contains? #{:edge.kind/calls :edge.kind/macro-invokes} ?k)]
                       [?edge :edge/from ?from]
                       [?from :symbol/id ?from-id]
                       [?from :symbol/file ?ff]
                       [?ff :file/path ?from-path]]
                     ids)
          by-target (reduce (fn [m [to-id from-id from-path]]
                              (if (and (not (contains? tombstone-syms from-id))
                                       (= :production (source-role/classify from-path)))
                                (update m to-id (fnil conj #{}) from-id)
                                m))
                            {}
                            base-rows)
          missing-ov-callers (->> ids
                                  (mapcat #(get-in overlay [:edges-by-to %]))
                                  (filter #(contains? #{:edge.kind/calls :edge.kind/macro-invokes}
                                                      (:edge/kind %)))
                                  (map :edge/from)
                                  (remove #(or (contains? (:symbols-by-id overlay) %)
                                               (contains? tombstone-syms %)))
                                  distinct
                                  vec)
          base-caller-paths (if (seq missing-ov-callers)
                              (into {}
                                    (graph-read/prepared-q
                                     base-db
                                     '[:find ?id ?path
                                       :in $ [?id ...]
                                       :where
                                       [?s :symbol/id ?id]
                                       [?s :symbol/file ?f]
                                       [?f :file/path ?path]]
                                     missing-ov-callers))
                              {})
          by-target (reduce (fn [acc to-id]
                              (reduce (fn [m edge]
                                        (let [fid (:edge/from edge)]
                                          (if (and (contains? #{:edge.kind/calls :edge.kind/macro-invokes}
                                                              (:edge/kind edge))
                                                   (not (contains? tombstone-syms fid)))
                                            (let [fpath (or (:file (get-in overlay [:symbols-by-id fid]))
                                                            (get base-caller-paths fid))]
                                              (if (and fpath
                                                       (= :production (source-role/classify fpath)))
                                                (update m to-id (fnil conj #{}) fid)
                                                m))
                                            m)))
                                      acc
                                      (get-in overlay [:edges-by-to to-id])))
                            by-target
                            ids)]
      (into {}
            (map (fn [[to-id callers]] [to-id (count callers)]))
            by-target))))

(defn- merged-reference-summary [base-db overlay symbol-ids]
  (let [tombstoned (:tombstone-symbol-ids overlay)
        suppressed (:suppressed-reference-ids overlay)
        surviving-ids (remove #(contains? tombstoned %) symbol-ids)
        base-rows (if (seq surviving-ids)
                    (graph-read/prepared-q
                     base-db
                     '[:find ?rid ?cls
                       :in $ [?sid ...]
                       :where
                       [?s :symbol/id ?sid]
                       [?r :reference/symbol ?s]
                       [?r :reference/id ?rid]
                       [?r :reference/classification ?cls]]
                     (vec surviving-ids))
                    [])
        base-freqs (frequencies (keep (fn [[rid cls]]
                                        (when-not (contains? suppressed rid) cls))
                                      base-rows))
        ov-freqs (frequencies (mapcat (fn [sid]
                                        (map :reference/classification
                                             (get-in overlay [:references-by-symbol sid])))
                                      symbol-ids))]
    (into (sorted-map) (merge-with + base-freqs ov-freqs))))

(defn- merged-reference-summaries-by-symbol [base-db overlay symbol-ids]
  (let [tombstoned (:tombstone-symbol-ids overlay)
        suppressed (:suppressed-reference-ids overlay)
        surviving-ids (vec (remove #(contains? tombstoned %) symbol-ids))
        base-rows (if (seq surviving-ids)
                    (graph-read/prepared-q
                     base-db
                     '[:find ?sid ?rid ?cls
                       :in $ [?sid ...]
                       :where
                       [?s :symbol/id ?sid]
                       [?r :reference/symbol ?s]
                       [?r :reference/id ?rid]
                       [?r :reference/classification ?cls]]
                     surviving-ids)
                    [])
        by-sym (reduce (fn [acc [sid rid cls]]
                         (if (contains? suppressed rid)
                           acc
                           (update-in acc [sid cls] (fnil inc 0))))
                       {}
                       base-rows)]
    (reduce (fn [acc sid]
              (reduce (fn [m r]
                        (update-in m [sid (:reference/classification r)] (fnil inc 0)))
                      acc
                      (get-in overlay [:references-by-symbol sid])))
            by-sym
            symbol-ids)))

(defn- called-symbol-ids [base-db overlay]
  (let [tombstone-syms (:tombstone-symbol-ids overlay)
        base-call-rows (graph-read/prepared-q
                        base-db
                        '[:find ?from-id ?to-id
                          :where
                          [?e :edge/kind :edge.kind/calls]
                          [?e :edge/from ?f]
                          [?f :symbol/id ?from-id]
                          [?e :edge/to ?t]
                          [?t :symbol/id ?to-id]])
        base-called (reduce (fn [s [from-id to-id]]
                              (if (contains? tombstone-syms from-id)
                                s
                                (conj s to-id)))
                            #{}
                            base-call-rows)]
    (reduce (fn [s [to-id edges]]
              (if (some #(= :edge.kind/calls (:edge/kind %)) edges)
                (conj s to-id)
                s))
            base-called
            (:edges-by-to overlay))))

(defn- merged-entry-points [base-db overlay]
  (let [tombstoned-files (:tombstone-file-ids overlay)
        called-ids (called-symbol-ids base-db overlay)
        ov-syms (filter #(contains? #{:symbol.kind/function :symbol.kind/method}
                                    (:kind %))
                        (vals (:symbols-by-id overlay)))
        ov-entries (->> ov-syms
                        (remove #(contains? called-ids (:id %)))
                        (map (fn [s]
                               {:id (:id s) :name (:name s)
                                :qualified-name (:qualified-name s)
                                :kind (:kind s) :file (:file s) :line (:line s)})))
        base-candidates (graph-read/prepared-q
                         base-db
                         '[:find ?id ?name ?qualified ?kind ?path ?line ?fid
                           :in $ [?kind ...]
                           :where
                           [?symbol :symbol/id ?id]
                           [?symbol :symbol/name ?name]
                           [?symbol :symbol/qualified-name ?qualified]
                           [?symbol :symbol/kind ?kind]
                           [?symbol :symbol/file ?file]
                           [?file :file/id ?fid]
                           [?file :file/path ?path]
                           [(get-else $ ?symbol :source/start-line 1) ?line]]
                         [:symbol.kind/function :symbol.kind/method])
        base-entries (->> base-candidates
                          (remove (fn [[id _ _ _ _ _ fid]]
                                    (or (contains? tombstoned-files fid)
                                        (overlay-symbol? overlay id)
                                        (contains? called-ids id))))
                          (map (fn [[id name qualified kind path line]]
                                 {:id id :name name :qualified-name qualified
                                  :kind kind :file path :line line})))]
    (->> (concat base-entries ov-entries)
         (sort-by (juxt :qualified-name :id))
         vec)))

(defn- merged-file-languages [base-db overlay]
  (let [tombstones (:tombstone-file-ids overlay)
        base-langs (into {}
                         (remove (fn [[fid _]] (contains? tombstones fid)))
                         (d/q '[:find ?fid ?lang
                                :where
                                [?f :file/id ?fid]
                                [?f :file/language ?lang]]
                              base-db))
        ov-langs (into {}
                       (keep (fn [[fid f]]
                               (when-let [lang (:file/language f)]
                                 [fid lang])))
                       (:files-by-id overlay))]
    (merge base-langs ov-langs)))

(defrecord OverlayDB [base-db overlay]
  graph-read/OverlayReadable
  (-entity-counts [_]
    (let [base-counts (graph-read/entity-counts base-db)
          sub (get-in overlay [:tombstoned-base-counts :entity-counts] {})
          add (get-in overlay [:overlay-counts :entity-counts] {})
          merged (into {} (subtract-map base-counts sub add))
          file-count (count (merged-file-languages base-db overlay))]
      (if (pos? file-count)
        (assoc merged :entity.type/file file-count)
        (dissoc merged :entity.type/file))))

  (-grouped-counts [_ attribute]
    (if (= :file/language attribute)
      (into (sorted-map) (frequencies (vals (merged-file-languages base-db overlay))))
      (let [base-counts (graph-read/grouped-counts base-db attribute)
            sub-key (case attribute
                      :symbol/kind :symbol-kinds
                      :edge/resolution :edge-resolution
                      :reference/classification :reference-classification
                      nil)
            sub (if sub-key (get-in overlay [:tombstoned-base-counts sub-key] {}) {})
            add (if sub-key (get-in overlay [:overlay-counts sub-key] {}) {})]
        (subtract-map base-counts sub add))))

  (-any-file? [_]
    (boolean (or (seq (:files-by-id overlay))
                 (pos? (- (long (get (graph-read/entity-counts base-db) :entity.type/file 0))
                          (long (get-in overlay [:tombstoned-base-counts :entity-counts :entity.type/file] 0)))))))

  (-any-entity? [this]
    (boolean (seq (graph-read/-entity-counts this))))

  (-files-by-path [_]
    (let [base (apply dissoc (graph-read/files-by-path base-db) (:tombstone-paths overlay))
          ov (into {}
                   (map (fn [[p f]]
                          [p {:id (:file/id f)
                              :hash (:file/content-hash f)
                              :semantic-hash (or (:file/semantic-hash f) "")}]))
                   (:files-by-path overlay))]
      (merge base ov)))

  (-file-hashes [_]
    (let [base (apply dissoc (graph-read/file-hashes base-db) (:tombstone-file-ids overlay))
          ov (into {} (map (fn [[fid f]] [fid (:file/content-hash f)])) (:files-by-id overlay))]
      (into (sorted-map) (merge base ov))))

  (-file-path [_ file-id]
    (if-let [f (get-in overlay [:files-by-id file-id])]
      (:file/path f)
      (when-not (contains? (:tombstone-file-ids overlay) file-id)
        (graph-read/file-path base-db file-id))))

  (-symbol-by-id [_ id]
    (merged-symbol-by-id base-db overlay id))

  (-exact-symbols [_ term]
    (merged-exact-symbols base-db overlay term nil))
  (-exact-symbols [_ term limit]
    (merged-exact-symbols base-db overlay term limit))
  (-exact-symbols-batch [_ terms limit]
    (merged-exact-symbols-batch base-db overlay terms limit))

  (-symbols-by-ids [_ ids]
    (merged-symbols-by-ids base-db overlay ids))

  (-symbol-summaries-by-ids [_ ids]
    (merged-symbol-summaries-by-ids base-db overlay ids))

  (-file-symbols [_ file-path]
    (merged-file-symbols base-db overlay file-path))

  (-aggregates-for-symbols [_ symbol-ids]
    (merged-aggregates-for-symbols base-db overlay symbol-ids))

  (-containers-for-symbols [_ symbol-ids]
    (merged-containers-for-symbols base-db overlay symbol-ids))

  (-adjacent-exact [_ frontier-ids opts]
    (merged-adjacent-exact base-db overlay frontier-ids opts))

  (-outgoing-call-targets [_ source-ids visited limit]
    (merged-outgoing-call-targets base-db overlay source-ids visited limit))

  (-topics-by-ids [_ ids]
    (merged-topics-by-ids base-db overlay ids))

  (-reference-summary [_ symbol-ids]
    (merged-reference-summary base-db overlay symbol-ids))

  (-reference-summaries-by-symbol [_ symbol-ids]
    (merged-reference-summaries-by-symbol base-db overlay symbol-ids))

  (-effects-for-symbols [_ symbol-ids]
    (merged-effects-for-symbols base-db overlay symbol-ids))

  (-production-caller-counts [_ symbol-ids]
    (merged-production-caller-counts base-db overlay symbol-ids))

  (-entry-points [_]
    (merged-entry-points base-db overlay))

  (-summary-entry-points [_]
    (->> (merged-entry-points base-db overlay)
         (take 20)
         (mapv #(select-keys % [:id :qualified-name :file :line]))))

  (-summary-effects [_]
    (let [tombstoned (:tombstone-symbol-ids overlay)
          base-limit (+ 20 (count tombstoned))
          base-rows (->> (graph-read/prepared-q
                          base-db
                          '[:find ?kind ?symbol-name ?path ?line ?sid
                            :in $ ?limit
                            :where
                            [?effect :effect/kind ?kind]
                            [?effect :effect/symbol ?symbol]
                            [?symbol :symbol/id ?sid]
                            [?symbol :symbol/qualified-name ?symbol-name]
                            [?symbol :symbol/file ?file]
                            [?file :file/path ?path]
                            [(get-else $ ?effect :source/start-line 1) ?line]
                            :order-by [?symbol-name :asc ?line :asc ?kind :asc]
                            :limit ?limit]
                          base-limit)
                         (remove #(contains? tombstoned (nth % 4)))
                         (map (fn [[kind sym file line]]
                                {:kind kind :symbol sym :file file :line line})))
          ov-rows (map (fn [eff]
                         (let [sym (get-in overlay [:symbols-by-id (:effect/symbol eff)])]
                           {:kind (:effect/kind eff)
                            :symbol (:qualified-name sym)
                            :file (:file sym)
                            :line (or (:source/start-line eff) 1)}))
                       (:effects overlay))]
      (->> (concat base-rows ov-rows)
           (sort-by (juxt :symbol :line :kind))
           (take 20)
           vec)))

  (-unresolved-reference-count [this]
    (let [cls (graph-read/-grouped-counts this :reference/classification)]
      (+ (long (get cls :unresolved 0))
         (long (get cls :ambiguous 0)))))

  (-semantic-candidate-state [_ provider symbol-ids]
    (let [tombstoned-files (:tombstone-file-ids overlay)
          surviving-ids (remove #(contains? (:tombstone-symbol-ids overlay) %) symbol-ids)]
      (if (seq surviving-ids)
        (graph-read/semantic-candidate-state base-db provider surviving-ids)
        {:indexed {} :jobs #{} :dirty-files #{}}))))

(defrecord OverlayGraph [base-graph overlay]
  store/GraphStore
  (database [_] (->OverlayDB (store/database base-graph) overlay))
  (transact! [_ _] (throw (ex-info "OverlayGraph is read-only" {})))
  (replace-all! [_ _] (throw (ex-info "OverlayGraph is read-only" {})))
  (replace-all! [_ _ _] (throw (ex-info "OverlayGraph is read-only" {})))
  (replace-file! [_ _ _] (throw (ex-info "OverlayGraph is read-only" {})))
  (replace-file-and-mark! [_ _ _ _] (throw (ex-info "OverlayGraph is read-only" {})))
  (delete-file! [_ _] (throw (ex-info "OverlayGraph is read-only" {})))
  (delete-file-and-mark! [_ _ _] (throw (ex-info "OverlayGraph is read-only" {})))
  (prune-orphan-topics! [_] 0)
  (query [_ _ _] (throw (ex-info "Direct Datalog query unsupported on OverlayGraph" {})))
  Closeable
  (close [_] nil))

(defn wrap-graph
  "Return OverlayGraph when overlay is non-nil, else base-graph directly."
  [base-graph overlay]
  (if overlay
    (->OverlayGraph base-graph overlay)
    base-graph))
