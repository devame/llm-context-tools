(ns llm-context.global.overlay-semantic
  "Symbol-level document-hash delta partitioning, content-addressed LateOn
  embeddings, and ColBERT MaxSim retrieval for per-workspace overlays."
  (:require [clojure.string :as str]
            [datalevin.core :as d]
            [llm-context.global.paths :as paths]
            [llm-context.global.repo :as repo]
            [llm-context.global.semantic-pool :as semantic-pool]
            [llm-context.semantic.document :as semantic-document]
            [llm-context.semantic.reconcile :as reconcile]
            [llm-context.semantic.state :as semantic-state]
            [llm-context.source :as source]
            [llm-context.store :as store])
  (:import [java.nio ByteBuffer ByteOrder]
           [java.nio.file Files LinkOption Paths]
           [java.util Base64]
           [java.util.function IntConsumer]
           [java.util.stream IntStream]))

(def embeddings-version 2)
(def ^:private delta-encode-batch-size 32)
(def ^:private sync-delta-chunk-threshold 30)
(def ^:private sync-wait-cap-ms 400)
(def ^:private async-batch-timeout-ms 15000)

(defn- doc-version [lateon]
  (long (or (:document-version lateon) semantic-document/current-document-version)))

(defn- warm-key [lateon]
  [(:model-revision lateon) (doc-version lateon)])

(defn- encode-embedding [{:keys [tokens dimension ^floats values]}]
  (let [bytes (byte-array (* (long tokens) (long dimension) Float/BYTES))]
    (-> (ByteBuffer/wrap bytes) (.order ByteOrder/LITTLE_ENDIAN) .asFloatBuffer (.put values))
    {:tokens (long tokens) :dimension (long dimension)
     :b64 (.encodeToString (Base64/getEncoder) bytes)}))

(defn- decode-embedding [{:keys [tokens dimension b64 values]}]
  (if values
    {:tokens (long tokens) :dimension (long dimension) :values values}
    (let [arr (float-array (* (long tokens) (long dimension)))]
      (-> (ByteBuffer/wrap (.decode (Base64/getDecoder) ^String b64))
          (.order ByteOrder/LITTLE_ENDIAN) .asFloatBuffer (.get arr))
      {:tokens (long tokens) :dimension (long dimension) :values arr})))

(defn max-sim-score
  "Compute ColBERT MaxSim score between query and document token embeddings."
  [{q-tokens :tokens q-dim :dimension ^floats q-vals :values}
   {d-tokens :tokens d-dim :dimension ^floats d-vals :values}]
  (when (and q-tokens d-tokens (pos? (long q-tokens)) (pos? (long d-tokens))
             (= (long q-dim) (long d-dim)) q-vals d-vals)
    (let [qt (int q-tokens) dt (int d-tokens) dim (int q-dim)
          dim4 (int (bit-and dim (int -4)))
          c1 (int 1) c2 (int 2) c3 (int 3) c4 (int 4)]
      (loop [qi (int 0) total 0.0]
        (if (= qi qt)
          total
          (let [q-off (unchecked-multiply-int qi dim)
                best (loop [di (int 0) mx Double/NEGATIVE_INFINITY]
                       (if (= di dt)
                         mx
                         (let [d-off (unchecked-multiply-int di dim)
                               s (loop [i (int 0) a0 0.0 a1 0.0 a2 0.0 a3 0.0]
                                   (if (< i dim4)
                                     (let [q0 (unchecked-add-int q-off i) d0 (unchecked-add-int d-off i)]
                                       (recur (unchecked-add-int i c4)
                                              (+ a0 (* (double (aget q-vals q0)) (double (aget d-vals d0))))
                                              (+ a1 (* (double (aget q-vals (unchecked-add-int q0 c1)))
                                                       (double (aget d-vals (unchecked-add-int d0 c1)))))
                                              (+ a2 (* (double (aget q-vals (unchecked-add-int q0 c2)))
                                                       (double (aget d-vals (unchecked-add-int d0 c2)))))
                                              (+ a3 (* (double (aget q-vals (unchecked-add-int q0 c3)))
                                                       (double (aget d-vals (unchecked-add-int d0 c3)))))))
                                     (loop [j i rem (+ (+ a0 a1) (+ a2 a3))]
                                       (if (< j dim)
                                         (recur (unchecked-inc-int j)
                                                (+ rem (* (double (aget q-vals (unchecked-add-int q-off j)))
                                                          (double (aget d-vals (unchecked-add-int d-off j))))))
                                         rem))))]
                           (recur (unchecked-inc-int di) (max mx s)))))]
            (recur (unchecked-inc-int qi) (+ total best))))))))

(def ^:private call-edge-kinds #{:edge.kind/calls :edge.kind/macro-invokes})

(defn- base-query-map [base-db ids q val-fn]
  (if (and base-db (seq ids))
    (into {} (map (fn [row] [(first row) (val-fn row)])) (d/q q base-db (vec (distinct ids))))
    {}))

(defn- base-incoming-caller-rows [base-db target-ids tombstone-syms]
  (if (and base-db (seq target-ids))
    (->> (d/q '[:find ?to-id ?from-id ?from-qname ?from-path :in $ [?to-id ...]
                :where [?to :symbol/id ?to-id] [?edge :edge/to ?to] [?edge :edge/kind ?k]
                [(contains? #{:edge.kind/calls :edge.kind/macro-invokes} ?k)]
                [?edge :edge/from ?from] [?from :symbol/id ?from-id]
                [?from :symbol/qualified-name ?from-qname]
                [?from :symbol/file ?ff] [?ff :file/path ?from-path]]
              base-db (vec (distinct target-ids)))
         (remove #(contains? tombstone-syms (second %)))
         (group-by first)
         (into {} (map (fn [[to-id rows]] [to-id (mapv (fn [[_ _ q p]] [q p]) rows)]))))
    {}))

(defn build-overlay-documents
  "Build versioned LateOn chunks for all indexable symbols in overlay."
  ([overlay settings] (build-overlay-documents nil overlay settings))
  ([base-graph overlay settings]
   (let [lateon (get-in settings [:semantic :lateon-code])
         ws-root (paths/canonical-path (:workspace-root overlay))
         base-db (when base-graph (store/database base-graph))
         tombstone-syms (or (:tombstone-symbol-ids overlay) #{})
         ov-syms (:symbols-by-id overlay)
         symbols-by-file (group-by :symbol/file (:raw-symbols overlay))
         missing-targets (filter #(and (string? %) (not (contains? ov-syms %)) (not (str/starts-with? % "topic:")))
                                 (map :edge/to (:edges overlay)))
         base-qnames (base-query-map base-db missing-targets
                                     '[:find ?id ?qname :in $ [?id ...]
                                       :where [?s :symbol/id ?id] [?s :symbol/qualified-name ?qname]]
                                     second)
         rels-by-symbol (reduce (fn [m e]
                                  (let [tid (:edge/to e)
                                        target (or (:qualified-name (get ov-syms tid)) (get base-qnames tid) (:edge/target-text e))]
                                    (update m (:edge/from e) (fnil conj []) {:kind (:edge/kind e) :target target})))
                                {} (:edges overlay))
         indexable-by-file (into {} (map (fn [f] [(:file/id f) (filterv semantic-document/indexable-symbol?
                                                                        (get symbols-by-file (:file/id f)))])
                                         (vals (:files-by-path overlay))))
         all-sids (vec (distinct (mapcat #(map :symbol/id %) (vals indexable-by-file))))
         missing-callers (->> all-sids
                              (mapcat #(get-in overlay [:edges-by-to %]))
                              (filter #(contains? call-edge-kinds (:edge/kind %)))
                              (map :edge/from)
                              (remove #(or (contains? ov-syms %) (contains? tombstone-syms %))))
         base-callers (base-query-map base-db missing-callers
                                      '[:find ?id ?qname ?path :in $ [?id ...]
                                        :where [?s :symbol/id ?id] [?s :symbol/qualified-name ?qname]
                                        [?s :symbol/file ?f] [?f :file/path ?path]]
                                      (fn [[_ q p]] [q p]))
         base-incoming (base-incoming-caller-rows base-db all-sids tombstone-syms)
         called-by-map (into {}
                             (map (fn [sid]
                                    (let [ov-rows (->> (get-in overlay [:edges-by-to sid])
                                                       (filter #(contains? call-edge-kinds (:edge/kind %)))
                                                       (keep (fn [e]
                                                               (let [fid (:edge/from e)]
                                                                 (or (when-let [s (get ov-syms fid)]
                                                                       [(:qualified-name s) (:file s)])
                                                                     (when-not (contains? tombstone-syms fid)
                                                                       (get base-callers fid)))))))]
                                      [sid (semantic-document/production-caller-qnames
                                            (concat ov-rows (get base-incoming sid)))])))
                             all-sids)
         raw-by-id (or (:raw-symbols-by-id overlay) (into {} (map (juxt :symbol/id identity)) (:raw-symbols overlay)))
         out-callees (->> (:edges overlay)
                          (filter #(contains? call-edge-kinds (:edge/kind %)))
                          (map :edge/to)
                          (filter #(and (string? %) (not (contains? raw-by-id %))
                                        (not (contains? tombstone-syms %)) (not (str/starts-with? % "topic:")))))
         base-callees (base-query-map base-db out-callees
                                      '[:find ?id ?qname ?doc ?sig :in $ [?id ...]
                                        :where [?s :symbol/id ?id] [?s :symbol/qualified-name ?qname]
                                        [(get-else $ ?s :symbol/doc "") ?doc]
                                        [(get-else $ ?s :symbol/signature "") ?sig]]
                                      (fn [[_ q d s]] {:qualified-name q :doc d :signature s}))
         callee-summaries (into {}
                                (map (fn [sid]
                                       [sid (->> (get-in overlay [:edges-by-from sid])
                                                 (filter #(contains? call-edge-kinds (:edge/kind %)))
                                                 (keep (fn [e]
                                                         (let [tid (:edge/to e)]
                                                           (when (and (string? tid) (not= sid tid))
                                                             (or (when-let [rs (get raw-by-id tid)]
                                                                   {:qualified-name (:symbol/qualified-name rs)
                                                                    :doc (:symbol/doc rs) :signature (:symbol/signature rs)})
                                                                 (when-not (contains? tombstone-syms tid) (get base-callees tid)))))))
                                                 (keep semantic-document/format-callee-summary)
                                                 distinct sort (take semantic-document/max-callee-summaries) vec)]))
                                all-sids)
         effects-by-sym (into {} (map (fn [[sid effs]]
                                        [sid (->> effs (keep #(some-> (:effect/kind %) name)) distinct sort vec)]))
                              (:effects-by-symbol overlay))]
     (vec
      (mapcat
       (fn [file]
         (let [path (.normalize (.resolve ws-root ^String (:file/path file)))]
           (when (Files/isRegularFile path (make-array LinkOption 0))
             (let [src (:content (source/read-utf8 path))
                   fid (:file/id file)
                   module-doc (->> (get symbols-by-file fid)
                                   (filter #(#{:symbol.kind/namespace :symbol.kind/module} (:symbol/kind %)))
                                   (sort-by :symbol/id)
                                   (keep (comp semantic-document/collapse-module-doc :symbol/doc))
                                   first)]
               (keep (fn [sym]
                       (try
                         (let [sid (:symbol/id sym)]
                           (semantic-document/build
                            lateon sym file src (get rels-by-symbol sid [])
                            (get-in overlay [:aggregates-by-owner sid] [])
                            {:module-doc module-doc :called-by (get called-by-map sid)
                             :effects (get effects-by-sym sid) :callee-summaries (get callee-summaries sid)}))
                         (catch Throwable _ nil)))
                     (get indexable-by-file fid))))))
       (vals (:files-by-path overlay)))))))

(defn- embedding-cache-key [lateon chunk]
  [(:model-revision lateon) (doc-version lateon) (:document-hash chunk) (:chunk-index chunk)])

(defn- compute-semantic-delta [base-graph overlay lateon rev ver base-wm-key]
  (let [docs (build-overlay-documents base-graph overlay {:semantic {:lateon-code lateon}})
        tombstones (:tombstone-symbol-ids overlay)
        base-indexed (if (and base-graph (seq tombstones))
                       (into {}
                             (keep (fn [[sid dhash mrev dver]]
                                     (when (and (= mrev rev) (= (long (or dver -1)) ver)) [sid dhash])))
                             (d/q '[:find ?sid ?dhash ?mrev ?dver :in $ ?provider [?sid ...]
                                    :where [?idx :semantic.indexed/provider ?provider]
                                    [?idx :semantic.indexed/symbol-id ?sid]
                                    [?idx :semantic.indexed/document-hash ?dhash]
                                    [?idx :semantic.indexed/model-revision ?mrev]
                                    [?idx :semantic.indexed/document-version ?dver]]
                                  (store/semantic-database base-graph) reconcile/provider (vec tombstones)))
                       {})
        reusable (into {} (keep (fn [{:keys [symbol-id document-hash]}]
                                  (when (= document-hash (get base-indexed symbol-id))
                                    [symbol-id document-hash])))
                       docs)
        delta-docs (filterv #(not (contains? reusable (:symbol-id %))) docs)
        delta-chunks (vec (mapcat :chunks delta-docs))
        stale-syms (into #{} (remove #(contains? reusable %)) (or tombstones #{}))]
    {:model-revision rev :document-version ver :base-watermark-key base-wm-key
     :reusable-base-hashes reusable :stale-base-symbol-ids stale-syms
     :delta-docs delta-docs :delta-chunks delta-chunks
     :total-overlay-docs (count docs) :reused-count (count reusable)
     :delta-doc-count (count delta-docs) :delta-chunk-count (count delta-chunks)}))

(defn semantic-delta
  "Partition overlay indexable symbols into reusable base symbols, changed/new
  delta symbols requiring LateOn encoding, and stale base symbol IDs."
  [base-graph overlay settings]
  (let [lateon (get-in settings [:semantic :lateon-code])
        rev (:model-revision lateon)
        ver (doc-version lateon)
        base-wm-key (when base-graph
                      (let [wm (semantic-state/watermark base-graph reconcile/provider)]
                        [(:semantic.watermark/graph-revision wm) (:semantic.watermark/index-generation wm)]))
        cache-atom (:semantic-delta-cache overlay)
        hit? #(and % (= rev (:model-revision %)) (= ver (:document-version %)) (= base-wm-key (:base-watermark-key %)))
        cached (when cache-atom @cache-atom)]
    (cond
      (hit? cached) cached
      cache-atom (locking cache-atom
                   (let [recheck @cache-atom]
                     (if (hit? recheck)
                       recheck
                       (let [res (compute-semantic-delta base-graph overlay lateon rev ver base-wm-key)]
                         (reset! cache-atom res)
                         res))))
      :else (compute-semantic-delta base-graph overlay lateon rev ver base-wm-key))))

(defn- load-cached-embeddings [pool overlay lateon]
  (let [cache-atom (:embeddings-cache overlay)
        in-mem (when cache-atom @cache-atom)
        rev (:model-revision lateon)
        ver (doc-version lateon)
        match? #(and % (= rev (:model-revision %)) (= ver (long (or (:document-version %) -1))))]
    (if (match? in-mem)
      (:chunks in-mem)
      (let [disk (when-let [p (:embeddings-path overlay)]
                   (repo/read-edn-safe (Paths/get p (make-array String 0))))]
        (if (and (match? disk) (= embeddings-version (:version disk)))
          (let [decoded (into {} (map (fn [[k v]]
                                        (let [b64 (:embedding v) emb (decode-embedding b64)]
                                          (when-let [c (:chunk v)]
                                            (semantic-pool/put-cached-embedding! pool (embedding-cache-key lateon c) emb))
                                          [k (assoc v :embedding emb :embedding-b64 b64)])))
                              (:chunks disk))]
            (when cache-atom (reset! cache-atom {:model-revision rev :document-version ver :chunks decoded}))
            decoded)
          {})))))

(defn- save-cached-embeddings! [overlay lateon chunks-map]
  (let [rev (:model-revision lateon)
        ver (doc-version lateon)
        enriched (into {} (map (fn [[k v]] [k (assoc v :embedding-b64 (or (:embedding-b64 v) (encode-embedding (:embedding v))))]))
                       chunks-map)]
    (when-let [cache-atom (:embeddings-cache overlay)]
      (reset! cache-atom {:model-revision rev :document-version ver :chunks enriched}))
    (when-let [p (:embeddings-path overlay)]
      (repo/write-edn-atomic!
       (Paths/get p (make-array String 0))
       {:version embeddings-version :model (:model lateon) :model-revision rev :document-version ver
        :chunks (into {} (map (fn [[k v]] [k (-> (dissoc v :embedding-b64) (assoc :embedding (:embedding-b64 v)))]))
                      enriched)}))))

(defn- resolve-delta-embeddings [pool overlay lateon delta-chunks]
  (let [cached (load-cached-embeddings pool overlay lateon)]
    (reduce
     (fn [{:keys [ready missing]} chunk]
       (let [cid (:id chunk) ckey (embedding-cache-key lateon chunk)
             lru-emb (semantic-pool/get-cached-embedding pool ckey)
             ov-entry (get cached cid)]
         (cond
           lru-emb {:ready (assoc ready cid (cond-> {:document-hash (:document-hash chunk) :chunk chunk :embedding lru-emb}
                                              (:embedding-b64 ov-entry) (assoc :embedding-b64 (:embedding-b64 ov-entry))))
                    :missing missing}
           (and ov-entry (= (:document-hash chunk) (:document-hash ov-entry)))
           (do (semantic-pool/put-cached-embedding! pool ckey (:embedding ov-entry))
               {:ready (assoc ready cid (assoc ov-entry :chunk chunk)) :missing missing})
           :else {:ready ready :missing (conj missing chunk)})))
     {:ready {} :missing []} delta-chunks)))

(defn- encode-batches-into-cache!
  [pool overlay lateon delta-chunks {:keys [deadline-ms batch-timeout-ms running-atom]}]
  (when (seq delta-chunks)
    (locking (or (:encode-lock overlay) overlay)
      (let [{initial-ready :ready initial-missing :missing} (resolve-delta-embeddings pool overlay lateon delta-chunks)
            rev (:model-revision lateon) ver (doc-version lateon)]
        (when (seq initial-missing)
          (loop [rem (partition-all delta-encode-batch-size initial-missing) acc initial-ready changed? false]
            (let [now (System/currentTimeMillis)]
              (if (or (empty? rem)
                      (and running-atom (not @running-atom))
                      (and deadline-ms (>= now (long deadline-ms))))
                (when changed? (save-cached-embeddings! overlay lateon acc))
                (let [batch (first rem)
                      req-timeout (if deadline-ms
                                    (max 100 (min (long (or batch-timeout-ms 5000)) (- (long deadline-ms) now)))
                                    (long (or batch-timeout-ms async-batch-timeout-ms)))
                      embs (try (semantic-pool/encode-texts
                                 pool (mapv :text batch)
                                 {:input-type :document :pool-factor (:pool-factor lateon) :timeout-ms req-timeout})
                                (catch Throwable _ nil))]
                  (if (and embs (= (count batch) (count embs)))
                    (let [next-acc (reduce (fn [m [chunk emb]]
                                             (semantic-pool/put-cached-embedding! pool (embedding-cache-key lateon chunk) emb)
                                             (assoc m (:id chunk) {:document-hash (:document-hash chunk) :chunk chunk
                                                                   :embedding emb :embedding-b64 (encode-embedding emb)}))
                                           acc (map vector batch embs))]
                      (when-let [ca (:embeddings-cache overlay)]
                        (reset! ca {:model-revision rev :document-version ver :chunks next-acc}))
                      (recur (next rem) next-acc true))
                    (when changed? (save-cached-embeddings! overlay lateon acc))))))))))))

(defn- overlay-job-key [overlay lateon]
  [(:workspace-root overlay) (:fingerprint overlay) (:model-revision lateon) (doc-version lateon)])

(defn maybe-warm-async!
  "Proactively schedule single-flight background encoding for missing overlay delta chunks
  without executing Datalog queries or disk cache reads on the calling request thread."
  [pool base-graph overlay settings]
  (when (and pool overlay (seq (:raw-symbols overlay)) (reconcile/enabled? settings))
    (let [lateon (get-in settings [:semantic :lateon-code])
          wkey (warm-key lateon)
          warmed-atom (:semantic-warmed-key overlay)]
      (when-not (and warmed-atom (= @warmed-atom wkey))
        (semantic-pool/submit-overlay-encode!
         pool (overlay-job-key overlay lateon)
         (fn []
           (let [chunks (:delta-chunks (semantic-delta base-graph overlay settings))]
             (when (seq chunks)
               (when (seq (:missing (resolve-delta-embeddings pool overlay lateon chunks)))
                 (encode-batches-into-cache! pool overlay lateon chunks
                                             {:batch-timeout-ms async-batch-timeout-ms :running-atom (:running pool)})))
             (when (and warmed-atom
                        (or (empty? chunks)
                            (empty? (:missing (resolve-delta-embeddings pool overlay lateon chunks)))))
               (reset! warmed-atom wkey)))))))))

(defn- score-overlay-entries [q-emb entries]
  (let [n (count entries)
        ^doubles scores (double-array n)
        score-at! (fn [idx]
                    (let [s (max-sim-score q-emb (:embedding (nth entries idx)))]
                      (aset scores idx (if (some? s) (double s) Double/NaN))))]
    (if (> n 64)
      (-> (IntStream/range 0 n) (.parallel) (.forEach (reify IntConsumer (accept [_ idx] (score-at! idx)))))
      (dotimes [idx n] (score-at! idx)))
    scores))

(defn- empty-semantic-result [freshness reused total]
  {:candidates [] :overlay-semantic-freshness freshness
   :reused-base-symbols reused :delta-chunks-total total :delta-chunks-encoded 0})

(defn search-overlay-semantic
  "Score changed/new overlay delta chunks against query via exact ColBERT MaxSim.
  Returns {:candidates [...] :overlay-semantic-freshness ...}."
  ([pool overlay settings query opts] (search-overlay-semantic pool nil overlay settings query opts))
  ([pool base-graph overlay settings query {:keys [top-k timeout-ms delta]}]
   (if-not (and overlay (seq (:raw-symbols overlay)) (not (str/blank? query)) (reconcile/enabled? settings))
     (empty-semantic-result :complete 0 0)
     (let [lateon (get-in settings [:semantic :lateon-code])
           effective-timeout (long (or timeout-ms (:query-timeout-ms lateon) 1500))
           deadline (+ (System/currentTimeMillis) effective-timeout)
           delta (or delta (semantic-delta base-graph overlay settings))
           delta-chunks (:delta-chunks delta)
           total-chunks (count delta-chunks)]
       (if (zero? total-chunks)
         (empty-semantic-result :complete (:reused-count delta) 0)
         (let [{initial-ready :ready initial-missing :missing}
               (resolve-delta-embeddings pool overlay lateon delta-chunks)
               job-key (overlay-job-key overlay lateon)
               had-missing? (boolean (seq initial-missing))]
           (when had-missing?
             (if (<= (count initial-missing) sync-delta-chunk-threshold)
               (let [budget (max 250 (- effective-timeout 250))]
                 (encode-batches-into-cache! pool overlay lateon delta-chunks
                                             {:deadline-ms (+ (System/currentTimeMillis) budget)
                                              :batch-timeout-ms budget :running-atom (:running pool)}))
               (do
                 (maybe-warm-async! pool base-graph overlay settings)
                 (let [wait-ms (min sync-wait-cap-ms (max 0 (- effective-timeout 350)))]
                   (when (and (pos? wait-ms)
                              (nil? (semantic-pool/await-overlay-encode! pool job-key wait-ms)))
                     (let [until (+ (System/currentTimeMillis) wait-ms)]
                       (loop []
                         (when (and (< (System/currentTimeMillis) until)
                                    (semantic-pool/overlay-encode-inflight? pool job-key)
                                    (seq (:missing (resolve-delta-embeddings pool overlay lateon delta-chunks))))
                           (Thread/sleep 25)
                           (recur)))))))))
           (let [{final-ready :ready final-missing :missing}
                 (if had-missing?
                   (resolve-delta-embeddings pool overlay lateon delta-chunks)
                   {:ready initial-ready :missing initial-missing})
                 freshness (if (empty? final-missing) :complete :syncing)]
             (if (seq final-missing)
               (maybe-warm-async! pool base-graph overlay settings)
               (when-let [wa (:semantic-warmed-key overlay)] (reset! wa (warm-key lateon))))
             (if (empty? final-ready)
               (empty-semantic-result freshness (:reused-count delta) total-chunks)
               (let [q-emb (first (try (semantic-pool/encode-texts
                                        pool [query] {:input-type :query :timeout-ms (max 250 (- deadline (System/currentTimeMillis)))})
                                       (catch Throwable _ nil)))
                     candidates
                     (if-not q-emb
                       []
                       (let [entries (vec (vals final-ready))
                             ^doubles scores (score-overlay-entries q-emb entries)]
                         (->> entries
                              (keep-indexed
                               (fn [idx {:keys [chunk]}]
                                 (let [score (aget scores idx)]
                                   (when-not (Double/isNaN score)
                                     {:document-id (:id chunk) :score score :overlay? true
                                      :metadata {:llm_symbol_id (:symbol-id chunk) :llm_file_id (:file-id chunk)
                                                 :llm_document_hash (:document-hash chunk) :llm_model_revision (:model-revision chunk)
                                                 :llm_document_version (:document-version chunk) :llm_chunk_index (:chunk-index chunk)}}))))
                              (sort-by (juxt (comp - :score) #(get-in % [:metadata :llm_symbol_id])))
                              (take (or top-k (:candidate-count lateon) 50))
                              vec)))]
                 {:candidates candidates :overlay-semantic-freshness freshness
                  :reused-base-symbols (:reused-count delta) :delta-chunks-total total-chunks
                  :delta-chunks-encoded (count final-ready)})))))))))
