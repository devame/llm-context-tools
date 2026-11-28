(ns llm-context.global.overlay-semantic
  "Per-workspace delta LateOn ColBERT chunk embeddings and MaxSim retrieval."
  (:require [clojure.string :as str]
            [llm-context.global.paths :as paths]
            [llm-context.global.repo :as repo]
            [llm-context.global.semantic-pool :as semantic-pool]
            [llm-context.model.schema :as schema]
            [llm-context.semantic.document :as semantic-document]
            [llm-context.semantic.reconcile :as reconcile]
            [llm-context.source :as source])
  (:import [java.nio ByteBuffer ByteOrder]
           [java.nio.file Files LinkOption Paths]
           [java.util Base64]))

(def embeddings-version 1)

(defn- encode-embedding [{:keys [tokens dimension ^floats values]}]
  (let [bytes (byte-array (* (long tokens) (long dimension) Float/BYTES))
        buf (-> (ByteBuffer/wrap bytes) (.order ByteOrder/LITTLE_ENDIAN) .asFloatBuffer)]
    (.put buf values)
    {:tokens (long tokens)
     :dimension (long dimension)
     :b64 (.encodeToString (Base64/getEncoder) bytes)}))

(defn- decode-embedding [{:keys [tokens dimension b64 values]}]
  (if values
    {:tokens (long tokens) :dimension (long dimension) :values values}
    (let [bytes (.decode (Base64/getDecoder) ^String b64)
          arr (float-array (* (long tokens) (long dimension)))]
      (-> (ByteBuffer/wrap bytes) (.order ByteOrder/LITTLE_ENDIAN) .asFloatBuffer (.get arr))
      {:tokens (long tokens) :dimension (long dimension) :values arr})))

(defn- dot-product [left left-off right right-off dim]
  (let [^floats left left
        ^floats right right
        left-off (long left-off)
        right-off (long right-off)
        dim (long dim)]
    (loop [i 0 acc 0.0]
      (if (= i dim)
        acc
        (recur (inc i) (+ acc (* (double (aget left (+ left-off i)))
                                 (double (aget right (+ right-off i))))))))))

(defn max-sim-score
  "Compute ColBERT MaxSim score between query and document token embeddings."
  [{q-tokens :tokens q-dim :dimension ^floats q-vals :values}
   {d-tokens :tokens d-dim :dimension ^floats d-vals :values}]
  (when (and (pos? q-tokens) (pos? d-tokens) (= q-dim d-dim))
    (let [dim (long q-dim)]
      (loop [qi 0 total 0.0]
        (if (= qi q-tokens)
          total
          (let [q-off (* qi dim)
                best (loop [di 0 mx Double/NEGATIVE_INFINITY]
                       (if (= di d-tokens)
                         mx
                         (let [s (dot-product q-vals q-off d-vals (* di dim) dim)]
                           (recur (inc di) (max mx s)))))]
            (recur (inc qi) (+ total best))))))))

(defn build-overlay-documents
  "Build versioned LateOn chunks for all indexable symbols in overlay."
  [overlay settings]
  (let [lateon (get-in settings [:semantic :lateon-code])
        ws-root (paths/canonical-path (:workspace-root overlay))
        symbols-by-file (group-by :symbol/file (:raw-symbols overlay))
        rels-by-symbol (reduce (fn [m e]
                                 (update m (:edge/from e) (fnil conj [])
                                         {:kind (:edge/kind e)
                                          :target (:edge/target-text e)}))
                               {}
                               (:edges overlay))]
    (vec
     (mapcat
      (fn [file]
        (let [path (.normalize (.resolve ws-root ^String (:file/path file)))]
          (when (Files/isRegularFile path (make-array LinkOption 0))
            (let [src (:content (source/read-utf8 path))
                  syms (filter #(semantic-document/indexable-symbol?
                                 schema/graph-format-version %)
                               (get symbols-by-file (:file/id file)))]
              (keep (fn [sym]
                      (try
                        (semantic-document/build
                         lateon sym file src
                         (get rels-by-symbol (:symbol/id sym) [])
                         (get-in overlay [:aggregates-by-owner (:symbol/id sym)] []))
                        (catch Throwable _ nil)))
                    syms)))))
      (vals (:files-by-path overlay))))))

(defn- load-cached-embeddings [overlay lateon]
  (let [cache-atom (:embeddings-cache overlay)
        in-mem @cache-atom
        rev (:model-revision lateon)
        ver (:document-version lateon)]
    (if (and in-mem
             (= rev (:model-revision in-mem))
             (= ver (:document-version in-mem)))
      (:chunks in-mem)
      (let [disk (when-let [p (:embeddings-path overlay)]
                   (repo/read-edn-safe (Paths/get p (make-array String 0))))]
        (if (and disk
                 (= embeddings-version (:version disk))
                 (= rev (:model-revision disk))
                 (= ver (:document-version disk)))
          (let [decoded (into {}
                              (map (fn [[k v]]
                                     [k (assoc v :embedding (decode-embedding (:embedding v)))]))
                              (:chunks disk))]
            (reset! cache-atom {:model-revision rev :document-version ver :chunks decoded})
            decoded)
          {})))))

(defn- save-cached-embeddings! [overlay lateon chunks-map]
  (let [rev (:model-revision lateon)
        ver (:document-version lateon)]
    (reset! (:embeddings-cache overlay)
            {:model-revision rev :document-version ver :chunks chunks-map})
    (when-let [p (:embeddings-path overlay)]
      (let [disk-chunks (into {}
                              (map (fn [[k v]]
                                     [k (assoc v :embedding (encode-embedding (:embedding v)))]))
                              chunks-map)]
        (repo/write-edn-atomic!
         (Paths/get p (make-array String 0))
         {:version embeddings-version
          :model (:model lateon)
          :model-revision rev
          :document-version ver
          :chunks disk-chunks})))))

(defn ensure-overlay-embeddings!
  "Encode any missing or modified overlay chunks using the shared semantic pool.
  Returns {chunk-id {:chunk ... :embedding ...}} or nil if encoding is unavailable."
  [pool overlay settings timeout-ms]
  (let [lateon (get-in settings [:semantic :lateon-code])
        docs (build-overlay-documents overlay settings)
        all-chunks (vec (mapcat :chunks docs))]
    (if (empty? all-chunks)
      {}
      (let [cached (load-cached-embeddings overlay lateon)
            missing (filterv (fn [chunk]
                               (let [entry (get cached (:id chunk))]
                                 (not (and entry
                                           (= (:document-hash chunk) (:document-hash entry))))))
                             all-chunks)
            batch-size (max 1 (long (or (:update-batch-size lateon) 32)))
            deadline (+ (System/currentTimeMillis)
                        (long (or timeout-ms (:query-timeout-ms lateon) 1500)))
            updated-chunks
            (if (empty? missing)
              cached
              (reduce
               (fn [acc batch]
                 (let [remaining (max 50 (- deadline (System/currentTimeMillis)))
                       embs (semantic-pool/encode-texts
                             pool
                             (mapv :text batch)
                             {:input-type :document
                              :pool-factor (:pool-factor lateon)
                              :timeout-ms remaining})]
                   (if (and embs (= (count batch) (count embs)))
                     (reduce (fn [m [chunk emb]]
                               (assoc m (:id chunk)
                                      {:document-hash (:document-hash chunk)
                                       :chunk chunk
                                       :embedding emb}))
                             acc
                             (map vector batch embs))
                     (reduced acc))))
               (select-keys cached (map :id all-chunks))
               (partition-all batch-size missing)))]
        (when (not= updated-chunks cached)
          (save-cached-embeddings! overlay lateon updated-chunks))
        (into {}
              (keep (fn [chunk]
                      (when-let [entry (get updated-chunks (:id chunk))]
                        [(:id chunk) (assoc entry :chunk chunk)])))
              all-chunks)))))

(defn search-overlay-semantic
  "Score overlay chunks against query via ColBERT MaxSim using the shared pool."
  [pool overlay settings query {:keys [top-k timeout-ms]}]
  (if-not (and overlay
               (seq (:raw-symbols overlay))
               (not (str/blank? query))
               (reconcile/enabled? settings))
    []
    (let [lateon (get-in settings [:semantic :lateon-code])
          effective-timeout (long (or timeout-ms (:query-timeout-ms lateon) 1500))
          deadline (+ (System/currentTimeMillis) effective-timeout)
          chunk-entries (ensure-overlay-embeddings! pool overlay settings effective-timeout)]
      (if (empty? chunk-entries)
        []
        (let [remaining (max 50 (- deadline (System/currentTimeMillis)))
              q-embs (semantic-pool/encode-texts
                      pool [query]
                      {:input-type :query :timeout-ms remaining})
              q-emb (first q-embs)]
          (if-not q-emb
            []
            (->> (vals chunk-entries)
                 (keep (fn [{:keys [chunk embedding]}]
                         (when-let [score (max-sim-score q-emb embedding)]
                           {:document-id (:id chunk)
                            :score (double score)
                            :overlay? true
                            :metadata {:llm_symbol_id (:symbol-id chunk)
                                       :llm_file_id (:file-id chunk)
                                       :llm_document_hash (:document-hash chunk)
                                       :llm_model_revision (:model-revision chunk)
                                       :llm_document_version (:document-version chunk)
                                       :llm_chunk_index (:chunk-index chunk)}})))
                 (sort-by (juxt (comp - :score)
                                #(get-in % [:metadata :llm_symbol_id])))
                 (take (or top-k (:candidate-count lateon) 50))
                 vec)))))))
