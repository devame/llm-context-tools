(ns llm-context.analysis.incremental
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [datalevin.core :as d]
            [llm-context.analysis.canonical :as canonical]
            [llm-context.analysis.clj-kondo :as clj-kondo]
            [llm-context.analysis.files :as files]
            [llm-context.analysis.full :as full]
            [llm-context.analysis.janet :as janet]
            [llm-context.analysis.manifest :as manifest]
            [llm-context.analysis.project-analyzer :as project-analyzer]
            [llm-context.graph.read :as graph-read]
            [llm-context.model.canonical-hash :as canonical-hash]
            [llm-context.model.ids :as ids]
            [llm-context.model.schema :as schema]
            [llm-context.semantic.reconcile :as semantic-reconcile]
            [llm-context.semantic.document :as semantic-document]
            [llm-context.store :as store]))

(def supported-languages full/supported-languages)

(defn index-present?
  ([project config]
   (store/with-store [graph project config]
     (index-present? graph)))
  ([graph]
   (graph-read/any-file? (store/database graph))))

(defn- changed-output?
  [existing {:keys [file]}]
  (let [record (get existing (:file/path file))]
    (or (nil? record)
        (not= (:file/content-hash file) (:hash record))
        (not= (:file/semantic-hash file) (:semantic-hash record)))))

(defn- reactivate-metadata!
  [graph config candidate]
  (store/write-graph-metadata!
   graph
   {:analyzer-name full/analyzer-name
    :analyzer-version (get-in candidate [:analyzers :clj-kondo :version])
    :analyzer-configuration-fingerprint
    (get-in candidate [:analyzers :clj-kondo :configuration-fingerprint])
    :semantic-fingerprint-version canonical-hash/contract-version
    :janet-catalog-version (get-in candidate [:analyzers :janet
                                               :catalog-version])
    :semantic-document-version
    (get-in config [:semantic :lateon-code :document-version])
    :semantic-index-name
    (get-in config [:semantic :lateon-code :index-name])}))

(defn- expected-contracts [project config]
  {:llm-context/analyzer-name full/analyzer-name
   :llm-context/analyzer-version clj-kondo/analyzer-version
   :llm-context/analyzer-configuration-fingerprint
   (clj-kondo/config-fingerprint project)
   :llm-context/janet-catalog-version janet/catalog-version
   :llm-context/semantic-fingerprint-version canonical-hash/contract-version
   :llm-context/semantic-document-version
   (get-in config [:semantic :lateon-code :document-version])
   :llm-context/semantic-index-name
   (get-in config [:semantic :lateon-code :index-name])})

(defn- contracts-compatible? [metadata expected]
  (every? (fn [[attribute value]] (= value (get metadata attribute))) expected))

(defn- inventory-unchanged? [discovered existing]
  (and (= (count existing) (count discovered))
       (every? (fn [{:keys [relative-path content content-hash]}]
                 (and (contains? existing relative-path)
                      (= (or content-hash (ids/content-hash content))
                         (get-in existing [relative-path :hash]))))
               discovered)))

(defn- expected-analyzers [project]
  {:clj-kondo {:version clj-kondo/analyzer-version
                :configuration-fingerprint
                (clj-kondo/config-fingerprint project)}
   :janet {:catalog-version janet/catalog-version}
   :semantic-fingerprint {:version canonical-hash/contract-version}})

(defn- active-manifests [graph project]
  (manifest/load-active
   project
   (semantic-document/graph-revision (store/database graph))
   (expected-analyzers project)))

(defn- expanded-platforms [record]
  (or (:platforms record)
      (when-let [platform (:platform record)] [platform])
      []))

(defn- var-qualified-name [record]
  (let [ns-str (str (:ns record))
        proto (:protocol-name record)
        sym-name (if proto (str proto "." (:name record)) (str (:name record)))]
    (str ns-str "/" sym-name)))

(defn- snapshot-exported-keys [snapshot]
  (set
   (concat
    (for [record (get-in snapshot [:analysis :namespace-definitions])
          platform (expanded-platforms record)]
      [platform (str (:name record))])
    (for [record (get-in snapshot [:analysis :var-definitions])
          platform (expanded-platforms record)]
      [platform (var-qualified-name record)]))))

(defn- snapshot-export-signatures [snapshot]
  (set
   (concat
    (for [record (get-in snapshot [:analysis :namespace-definitions])
          platform (expanded-platforms record)]
      [platform (str (:name record)) false (boolean (:private record))])
    (for [record (get-in snapshot [:analysis :var-definitions])
          platform (expanded-platforms record)]
      [platform (var-qualified-name record)
       (boolean (:macro record)) (boolean (:private record))]))))

(defn- qname-namespace ^String [^String qname]
  (let [idx (.lastIndexOf qname "/")]
    (if (pos? idx)
      (subs qname 0 idx)
      qname)))

(defn- symmetric-delta [old-set new-set]
  (set/union (set/difference old-set new-set)
             (set/difference new-set old-set)))

(defn- affected-closure
  "Compute the changed paths plus their 1-hop reverse dependents for export
  signatures that actually changed (added, removed, macro/private toggle, or
  renamed)."
  [manifests base-affected changed-export-keys]
  (if (empty? changed-export-keys)
    (set base-affected)
    (let [target-keys (into #{} (map second) changed-export-keys)
          namespaces (into #{} (map (comp qname-namespace str second)) changed-export-keys)]
      (into (set base-affected)
            (keep (fn [[path manifest]]
                    (when (and (not (contains? base-affected path))
                               (or (some target-keys (:referenced-targets manifest))
                                   (some namespaces (:imported-namespaces manifest))))
                      path)))
            manifests))))

(defn- clojure-source? [file]
  (contains? clj-kondo/clojure-languages (:language file)))

(defn- janet-source? [file]
  (= :language/janet (:language file)))

(defn- edn-source? [file]
  (= :language/edn-data (:language file)))

(defn- topic-entity? [entity]
  (= :entity.type/topic (:entity/type entity)))

(defn- remove-topic-ids [output drop-ids]
  (if (empty? drop-ids)
    output
    (project-analyzer/with-fingerprint
      (update output :entities #(filterv (fn [e]
                                           (not (and (topic-entity? e)
                                                     (contains? drop-ids (:topic/id e)))))
                                         %)))))

(def ^:private ref-attributes
  #{:symbol/file :edge/from :edge/to :reference/symbol :effect/symbol
    :aggregate/owner :aggregate/file :membership/aggregate})

(def ^:private entity-type-rank
  {:entity.type/symbol 0
   :entity.type/edge 1
   :entity.type/reference 2
   :entity.type/effect 3
   :entity.type/aggregate 4
   :entity.type/membership 5
   :entity.type/topic 6})

(defn- db-entity->canonical [^java.util.HashMap eid->id entity]
  (let [cleaned (dissoc entity :db/id :symbol/search-text :symbol/name-search-text)]
    (reduce-kv
     (fn [m k v]
       (if (and (contains? ref-attributes k) (map? v) (:db/id v))
         (assoc m k (.get eid->id (:db/id v)))
         m))
     cleaned
     cleaned)))

(defn- db-eid-identity-map ^java.util.HashMap [db]
  (let [m (java.util.HashMap.)]
    (doseq [attr [:file/id :symbol/id :topic/id :aggregate/id]
            d (d/datoms db :ave attr)]
      (.put m (:e d) (:v d)))
    m))

(defn- janet-external-from-symbols [syms]
  (let [janet-syms (filterv #(= :janet (:symbol/platform %)) syms)
        modules (into {}
                      (keep (fn [s]
                              (when (= :symbol.kind/module (:symbol/kind s))
                                [(:symbol/qualified-name s) s])))
                      janet-syms)
        mod-by-file (into {} (map (fn [[mname sym]] [(:symbol/file sym) mname])) modules)
        exports (reduce (fn [acc s]
                          (if (or (= :symbol.kind/module (:symbol/kind s))
                                  (:symbol/private? s))
                            acc
                            (let [qn (:symbol/qualified-name s)
                                  mname (or (get mod-by-file (:symbol/file s))
                                            (qname-namespace qn))]
                              (assoc-in acc [mname (:symbol/name s)] s))))
                        {}
                        janet-syms)]
    {:external-modules modules :external-exports exports}))

(defn- unaffected-db-context
  "Pull surviving unaffected symbols and base topics from Datalevin so
  incremental analysis needs zero `:output` storage inside manifest shards."
  [db ^java.util.HashMap eid->id unaffected-file-ids]
  (let [unaffected-feids (keep #(d/entid db [:file/id %]) unaffected-file-ids)
        sym-eids (into [] (mapcat #(map :e (d/datoms db :vae :symbol/file %))) unaffected-feids)
        syms (if (seq sym-eids)
               (mapv #(db-entity->canonical eid->id %) (d/pull-many db '[*] sym-eids))
               [])
        topic-eids (mapv :e (d/datoms db :ave :topic/id))
        topics (if (seq topic-eids)
                 (mapv #(dissoc % :db/id) (d/pull-many db '[*] topic-eids))
                 [])
        targets (into (into {} (map (fn [s] [[:symbol/id (:symbol/id s)] s])) syms)
                      (map (fn [t] [[:topic/id (:topic/id t)] t]))
                      topics)]
    {:symbols syms
     :topics-by-id (into {} (map (juxt :topic/id identity)) topics)
     :external-targets targets}))

(defn- reconstruct-unaffected-output
  [db ^java.util.HashMap eid->id path fid by-path]
  (let [file-eid (d/entid db [:file/id fid])
        file-ent (let [f (-> (d/pull db '[*] file-eid)
                             (dissoc :db/id))]
                   (if-let [mtime (get-in by-path [path :modified-at])]
                     (assoc f :file/modified-at mtime)
                     f))
        lang (:file/language file-ent)]
    (if (= :language/edn-data lang)
      {:file file-ent :entities [] :diagnostics []}
      (let [sym-eids (mapv :e (d/datoms db :vae :symbol/file file-eid))
            agg-eids (mapv :e (d/datoms db :vae :aggregate/file file-eid))
            edge-eids (mapcat #(map :e (d/datoms db :vae :edge/from %)) sym-eids)
            ref-eids (mapcat #(map :e (d/datoms db :vae :reference/symbol %)) sym-eids)
            eff-eids (mapcat #(map :e (d/datoms db :vae :effect/symbol %)) sym-eids)
            mem-eids (mapcat #(map :e (d/datoms db :vae :membership/aggregate %)) agg-eids)
            all-eids (vec (distinct (concat sym-eids edge-eids ref-eids eff-eids agg-eids mem-eids)))
            raw-ents (if (seq all-eids) (d/pull-many db '[*] all-eids) [])
            sorted-ents (->> raw-ents
                             (sort-by (juxt #(get entity-type-rank (:entity/type %) 99)
                                            :db/id))
                             (mapv #(db-entity->canonical eid->id %)))]
        {:file file-ent
         :entities sorted-ents
         :diagnostics []
         :status :ok
         :preserve? false}))))

(defn- reconcile-closure-outputs
  [db eid->id files affected-files finalized-fresh old-files by-path unaffected-paths topics-by-id]
  (let [fresh-by-path (into {} (map (juxt (comp :file/path :file) identity)) finalized-fresh)
        unaffected-by-path
        (into {}
              (map (fn [p]
                     [p (reconstruct-unaffected-output
                         db eid->id p (get-in old-files [p :file-id]) by-path)]))
              unaffected-paths)
        all-topic-owners
        (reduce (fn [owners [p out]]
                  (reduce (fn [acc e]
                            (let [to (:edge/to e)]
                              (if (and (= :entity.type/edge (:entity/type e))
                                       (string? to)
                                       (.startsWith ^String to "topic:"))
                                (update acc to #(if (and % (pos? (compare p %))) % p))
                                acc)))
                          owners
                          (:entities out)))
                {}
                (concat unaffected-by-path fresh-by-path))
        adjusted-fresh
        (into {}
              (map (fn [[p out]]
                     (let [drop-ids (into #{}
                                          (keep (fn [e]
                                                  (when (and (topic-entity? e)
                                                             (not= p (get all-topic-owners (:topic/id e))))
                                                    (:topic/id e))))
                                          (:entities out))]
                       [p (remove-topic-ids out drop-ids)])))
              fresh-by-path)
        adjusted-unaffected
        (let [topics-for-path (reduce-kv (fn [m tid owner-path]
                                           (if-let [t (get topics-by-id tid)]
                                             (update m owner-path (fnil conj []) t)
                                             m))
                                         {}
                                         all-topic-owners)]
          (into {}
                (map (fn [[p out]]
                       (let [ts (get topics-for-path p)]
                         [p (if (seq ts)
                              (project-analyzer/with-fingerprint
                                (update out :entities #(into (vec %) ts)))
                              out)])))
                unaffected-by-path))]
    {:outputs (mapv (fn [{:keys [relative-path]}]
                      (or (get adjusted-fresh relative-path)
                          (get adjusted-unaffected relative-path)))
                    files)
     :changed-outputs (mapv #(get adjusted-fresh (:relative-path %)) affected-files)}))

(defn- empty-clojure-snapshot [project]
  {:analysis {}
   :diagnostics []
   :analyzer-version clj-kondo/analyzer-version
   :configuration-fingerprint (clj-kondo/config-fingerprint project)})

(defn- closure-candidate
  ([graph project config progress]
   (closure-candidate graph project config progress
                      (files/discover project config supported-languages
                                      (manifest/load-stat-hints project))))
  ([graph project config progress {:keys [files diagnostics]}]
   (let [db (store/database graph)
         active (active-manifests graph project)
         old-files (:files active)]
     (when (and active (= (set (keys old-files))
                          (set (keys (graph-read/files-by-path db)))))
       (let [by-path (into {} (map (juxt :relative-path identity)) files)
             changed-paths
             (into #{}
                   (keep (fn [[path file]]
                           (let [ch (or (:content-hash file)
                                        (ids/content-hash (:content file)))]
                             (when (not= ch (get-in old-files [path :content-hash]))
                               path))))
                   by-path)
             added-paths (set/difference (set (keys by-path))
                                         (set (keys old-files)))
             changed-paths (into changed-paths added-paths)
             deleted-paths (set/difference (set (keys old-files))
                                           (set (keys by-path)))
             dirty-paths (into changed-paths deleted-paths)]
         (when (and (seq dirty-paths)
                    (every? #(get-in old-files [% :language]) deleted-paths))
           (let [changed-files (mapv (comp files/hydrate-file by-path) (sort changed-paths))
                 changed-clojure (filterv clojure-source? changed-files)
                 changed-clojure-paths (into #{} (map :relative-path) changed-clojure)
                 deleted-clojure-paths (into #{}
                                             (filter #(contains? clj-kondo/clojure-languages
                                                                 (get-in old-files [% :language])))
                                             deleted-paths)
                 changed-janet (filterv janet-source? changed-files)
                 changed-janet-paths (into #{} (map :relative-path) changed-janet)
                 deleted-janet-paths (into #{}
                                           (filter #(= :language/janet
                                                       (get-in old-files [% :language])))
                                           deleted-paths)
                 changed-clj-snapshot (when (seq changed-clojure)
                                        (clj-kondo/analyze! project changed-clojure))
                 old-clj-sigs (into #{}
                                    (mapcat #(or (get-in old-files [% :export-signatures])
                                                 (get-in old-files [% :exported-keys])))
                                    (into changed-clojure-paths deleted-clojure-paths))
                 new-clj-sigs (if changed-clj-snapshot
                                (snapshot-export-signatures changed-clj-snapshot)
                                #{})
                 clj-delta (into #{}
                                 (map (fn [sig] [(first sig) (second sig)]))
                                 (symmetric-delta old-clj-sigs new-clj-sigs))
                 eid->id (db-eid-identity-map db)
                 janet-delta
                 (if (and (empty? changed-janet) (empty? deleted-janet-paths))
                   #{}
                   (let [deleted-janet-keys (into #{}
                                                  (mapcat #(get-in old-files [% :exported-keys]))
                                                  deleted-janet-paths)]
                     (if (empty? changed-janet)
                       deleted-janet-keys
                       (let [non-changed-janet-fids
                             (into #{}
                                   (keep (fn [[p m]]
                                           (when (and (= :language/janet (:language m))
                                                      (not (contains? dirty-paths p)))
                                             (:file-id m))))
                                   old-files)
                             base-janet-ctx (janet-external-from-symbols
                                             (:symbols (unaffected-db-context db eid->id non-changed-janet-fids)))
                             jsnap (janet/analyze project changed-janet base-janet-ctx)
                             old-j-sigs (into #{}
                                              (mapcat #(or (get-in old-files [% :export-signatures])
                                                           (get-in old-files [% :exported-keys])))
                                              changed-janet-paths)
                             new-j-sigs (into #{}
                                              (comp (mapcat :entities)
                                                    (filter #(= :entity.type/symbol (:entity/type %)))
                                                    (map #(vector (:symbol/platform %)
                                                                  (:symbol/qualified-name %)
                                                                  (boolean (:symbol/macro? %))
                                                                  (boolean (:symbol/private? %)))))
                                              (:outputs jsnap))
                             delta-keys (into deleted-janet-keys
                                              (map (fn [sig] [(first sig) (second sig)]))
                                              (symmetric-delta old-j-sigs new-j-sigs))]
                         delta-keys))))
                 changed-export-keys (into clj-delta janet-delta)
                 affected-paths (affected-closure old-files dirty-paths changed-export-keys)
                 affected-existing (set/intersection affected-paths (set (keys by-path)))
                 affected-files (mapv (comp files/hydrate-file by-path) (sort affected-existing))
                 affected-clojure-paths (into #{} (comp (filter clojure-source?) (map :relative-path)) affected-files)
                 unaffected-paths (vec (sort (set/difference (set (keys by-path)) affected-existing)))
                 unaffected-file-ids (into #{} (map #(get-in old-files [% :file-id])) unaffected-paths)
                 {:keys [symbols topics-by-id external-targets]}
                 (unaffected-db-context db eid->id unaffected-file-ids)
                 clj-external-syms (filterv #(contains? #{:clj :cljs} (:symbol/platform %)) symbols)
                 {:keys [external-modules external-exports]} (janet-external-from-symbols symbols)
                 clojure-snapshot
                 (cond
                   (empty? affected-clojure-paths) (empty-clojure-snapshot project)
                   (= affected-clojure-paths changed-clojure-paths) changed-clj-snapshot
                   :else (clj-kondo/analyze! project (filterv clojure-source? affected-files)))
                 fresh (project-analyzer/analyze
                        project affected-files progress
                        {:clojure-snapshot clojure-snapshot
                         :external-symbols clj-external-syms
                         :external-modules external-modules
                         :external-exports external-exports
                         :defer-finalization? true})
                 finalized-fresh (project-analyzer/finalize-outputs
                                  affected-files (:outputs fresh)
                                  {:external-targets external-targets})
                 {:keys [outputs changed-outputs]}
                 (reconcile-closure-outputs
                  db eid->id files affected-files finalized-fresh old-files by-path unaffected-paths topics-by-id)
                 preserved (filterv :preserve? outputs)]
             (when (seq preserved)
               (throw
                (ex-info
                 "Incremental analysis produced an incomplete snapshot; existing graph was preserved"
                 {:exit-code 1 :type :analysis/incomplete-snapshot
                  :files (mapv (comp :file/path :file) preserved)
                  :diagnostics (vec (mapcat :diagnostics preserved))})))
             {:started (System/nanoTime)
              :files affected-files
              :all-files files
              :file-count (count files)
              :source-inventory (full/source-inventory files)
              :outputs outputs
              :changed-outputs changed-outputs
              :reused-manifests (select-keys old-files unaffected-paths)
              :entities (vec (mapcat (fn [{:keys [file entities]}]
                                       (cons file entities))
                                     outputs))
              :analysis-metrics
              (assoc (:analysis-metrics fresh)
                     :incremental-closure
                     {:changed (count changed-paths)
                      :deleted (count deleted-paths)
                      :affected (count affected-existing)
                      :reused (count unaffected-paths)})
              :analyzers (expected-analyzers project)
              :diagnostics (vec (concat diagnostics (:diagnostics fresh)
                                        (mapcat :diagnostics changed-outputs)))})))))))

(defn commit-candidate!
  "Persist only changed/deleted files from a fully prepared candidate. The
  caller coordinates this mutation boundary."
  [graph project config candidate]
  ;; Incremental mutation cannot recover an interrupted or format-incompatible
  ;; full snapshot because it has no authoritative old baseline to preserve.
  (store/assert-query-compatible! graph)
  (let [files (or (:all-files candidate) (:files candidate))
        scanned (set (map :relative-path files))
        existing (graph-read/files-by-path (store/database graph))
        check-outputs (or (:changed-outputs candidate) (:outputs candidate))
        metadata (store/graph-metadata graph)
        fingerprint-compatible?
        (= canonical-hash/contract-version
           (:llm-context/semantic-fingerprint-version metadata))
        changed (if fingerprint-compatible?
                  (filterv #(changed-output? existing %) check-outputs)
                  (:outputs candidate))
        deleted (->> (keys existing) (remove scanned) sort vec)
        updating? (boolean (or (seq changed) (seq deleted)))
        total-mutations (+ (count changed) (count deleted))
        manifest-candidate (cond-> candidate
                             (:changed-outputs candidate)
                             (assoc :outputs (:changed-outputs candidate)))]
    ;; File replacements are individually atomic, but a cross-file semantic
    ;; snapshot may span several of them. Mark the graph unavailable before
    ;; the first mutation so a process interruption cannot advertise a mixed
    ;; project revision as ready.
    (when updating?
      (store/begin-full-replacement! graph))
    (let [apply-mutations!
          (fn []
            (doseq [path deleted]
              (let [file-id (get-in existing [path :id])]
                (if (semantic-reconcile/enabled? config)
                  (store/delete-file-and-mark!
                   graph file-id
                   [(semantic-reconcile/dirty-entity file-id nil :delete)])
                  (store/delete-file! graph file-id))))
            (doseq [{:keys [file entities]} changed]
              (if (semantic-reconcile/enabled? config)
                (store/replace-file-and-mark!
                 graph file entities
                 [(semantic-reconcile/dirty-entity
                   (:file/id file) (:file/content-hash file) :upsert)])
                (store/replace-file! graph file entities))))]
      (if (> total-mutations 4)
        (store/with-batched-sync! graph apply-mutations!)
        (apply-mutations!)))
    (when updating?
      (store/prune-orphan-topics! graph)
      (reactivate-metadata! graph config candidate))
    (let [graph-revision (semantic-document/graph-revision
                          (store/database graph))
          manifest-index (manifest/write! project manifest-candidate graph-revision)
          result
          {:mode :incremental
           :files (count files)
           :changed (count changed)
           :deleted (count deleted)
           :entities (reduce + 0 (map #(inc (count (:entities %))) changed))
           :analysis-metrics (:analysis-metrics candidate)
           :analyzers (:analyzers candidate)
           :manifest {:version (:version manifest-index)
                      :graph-revision graph-revision
                      :files (count (:files manifest-index))}
           :diagnostics (:diagnostics candidate)
           :started (:started candidate)}]
      result)))

(defn finish-candidate!
  [graph project config result]
  (let [semantic-plan (semantic-reconcile/reconcile! graph project config)]
    (-> result
        (dissoc :started)
        (assoc :semantic semantic-plan)
        (update :diagnostics into (:diagnostics semantic-plan)))))

(defn unchanged-result
  "Return the no-analyzer result when source inventory and every active
  analyzer contract match, otherwise nil."
  ([graph project config]
   (store/assert-query-compatible! graph)
   (unchanged-result graph project config
                     (files/discover project config supported-languages
                                     (manifest/load-stat-hints project))))
  ([graph project config {:keys [files diagnostics]}]
   (store/assert-query-compatible! graph)
   (let [existing (graph-read/files-by-path (store/database graph))
         metadata (store/graph-metadata graph)
         expected (expected-contracts project config)]
     (when (and (inventory-unchanged? files existing)
                (contracts-compatible? metadata expected)
                (manifest/active-index-valid?
                 project
                 (semantic-document/graph-revision (store/database graph))
                 (expected-analyzers project)
                 (map :relative-path files)))
       (let [semantic-plan (semantic-reconcile/reconcile! graph project config)]
         {:mode :incremental
          :files (count files)
          :changed 0
          :deleted 0
          :entities 0
          :analysis-metrics {:short-circuit true
                             :discovered-files (count files)}
          :semantic semantic-plan
          :analyzers
          {:clj-kondo
           {:version clj-kondo/analyzer-version
            :configuration-fingerprint
            (:llm-context/analyzer-configuration-fingerprint expected)}
           :janet {:catalog-version janet/catalog-version}
           :semantic-fingerprint {:version canonical-hash/contract-version}}
          :diagnostics (vec (concat diagnostics
                                    (:diagnostics semantic-plan)))})))))

(defn prepare-current
  "Return an unchanged result or a source-current closure/full candidate."
  [graph project config progress]
  (store/assert-query-compatible! graph)
  (let [discovered (files/discover project config supported-languages
                                   (manifest/load-stat-hints project))]
    (if-let [unchanged (unchanged-result graph project config discovered)]
      {:complete-result unchanged}
      (let [closure (closure-candidate graph project config progress discovered)
            candidate (or closure
                          (full/prepare-current
                           project config progress :incremental))]
        (if (and closure (full/stale-candidate? project config closure))
          (full/prepare-current project config progress :incremental)
          candidate)))))

(defn- analyze-graph! [graph project config]
  (let [prepared (prepare-current graph project config nil)]
    (cond
      (:complete-result prepared) (:complete-result prepared)
      (:stale? prepared) prepared
      :else
      (finish-candidate!
       graph project config
       (commit-candidate! graph project config prepared)))))

(defn analyze!
  "Run authoritative project analyzers, then persist only source or semantic
  fingerprints that changed."
  ([project config]
   (store/with-store [graph project config]
     (analyze-graph! graph project config)))
  ([graph project config]
   (analyze-graph! graph project config)))
