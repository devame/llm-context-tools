(ns llm-context.intent.reranker
  "Learned candidate reranking over a bounded retrieval prefix. Semantic
  ordering is model-owned; deterministic structural checks happen later."
  (:require [clojure.string :as str]
            [llm-context.lexical :as lexical]
            [llm-context.semantic.next-plaid :as next-plaid])
  (:import [java.util LinkedHashMap Map]))

(defprotocol CandidateReranker
  (rerank [reranker query candidates]
    "Return the same candidates in learned relevance order with provenance."))

(defn- aggregate-document [aggregates]
  (when (seq aggregates)
    (str/join
     "\n"
     (mapcat
      (fn [{:keys [kind completeness member-count member-kind members]}]
        [(str "aggregate-kind: " (name kind))
         (str "aggregate-completeness: " (name completeness))
         (str "aggregate-member-kind: " (name member-kind))
         (str "aggregate-member-count: " member-count)
         (str "aggregate-members: "
              (str/join ", "
                        (map (fn [{:keys [key value]}]
                               (if key (str key " => " value) value))
                             (take 64 members))))])
      aggregates))))

(defn- truncate-text [s max-chars]
  (when s
    (let [s (str s)]
      (if (> (count s) max-chars)
        (subs s 0 max-chars)
        s))))

(defn- bounded-join [items limit]
  (when (seq items)
    (str/join ", " (take limit items))))

(defn- candidate-document [candidate]
  (->> [[:qualified-name (:qualified-name candidate)]
        [:name (:name candidate)]
        [:kind (:kind candidate)]
        [:signature (truncate-text (:signature candidate) 100)]
        [:documentation (truncate-text (:doc candidate) 160)]
        [:body-terms (truncate-text (:body-terms candidate) 120)]
        [:calls (bounded-join (:calls candidate) 5)]
        [:called-by (bounded-join (:called-by candidate) 5)]
        [:literals (truncate-text (:literals candidate) 100)]
        [:effects (when (seq (:effects candidate))
                    (str/join ", " (map #(if (keyword? %) (name %) (str %))
                                        (take 6 (:effects candidate)))))]
        [:source-path (:file candidate)]
        [:source-role (:source-role candidate)]
        [:aggregate-evidence (aggregate-document (:aggregates candidate))]]
       (keep (fn [[label value]]
               (when-not (str/blank? (str value))
                 (str (name label) ": " value))))
       (str/join "\n")))

(defn- lru-cache [maximum]
  (proxy [LinkedHashMap] [16 0.75 true]
    (removeEldestEntry [_]
      (> (.size ^Map this) maximum))))

(defn- cache-get [^Map cache key]
  (locking cache
    (when (.containsKey cache key)
      (.get cache key))))

(defn- cache-put! [^Map cache key value]
  (locking cache
    (.put cache key value))
  value)

(defn- remaining-ms [deadline]
  (max 0 (- deadline (System/currentTimeMillis))))

(defn- require-time! [deadline]
  (let [remaining (remaining-ms deadline)]
    (when (zero? remaining)
      (throw (ex-info "Learned candidate reranking timed out"
                      {:type :candidate-reranker/timed-out})))
    remaining))

(defn- max-sim
  [{query-tokens :tokens query-dimension :dimension query-values :values}
   {document-tokens :tokens document-dimension :dimension
    document-values :values}]
  (when-not (= query-dimension document-dimension)
    (throw (ex-info "Query and document embedding dimensions differ"
                    {:type :candidate-reranker/dimension-mismatch
                     :query-dimension query-dimension
                     :document-dimension document-dimension})))
  (when (or (zero? query-tokens) (zero? document-tokens))
    (throw (ex-info "Cannot score an empty token embedding"
                    {:type :candidate-reranker/empty-embedding})))
  (let [^floats q-vals query-values
        ^floats d-vals document-values
        qt (int query-tokens)
        dt (int document-tokens)
        dim (int query-dimension)
        dim4 (int (bit-and dim -4))]
    (loop [qi (int 0)
           total 0.0]
      (if (= qi qt)
        (/ total (double query-tokens))
        (let [q-off (int (* qi dim))
              best (loop [di (int 0)
                          mx Double/NEGATIVE_INFINITY]
                     (if (= di dt)
                       mx
                       (let [d-off (int (* di dim))
                             s (loop [i (int 0)
                                      a0 0.0 a1 0.0 a2 0.0 a3 0.0]
                                 (if (< i dim4)
                                   (let [q0 (int (+ q-off i))
                                         d0 (int (+ d-off i))]
                                     (recur (unchecked-add-int i (int 4))
                                            (+ a0 (* (double (aget q-vals q0))
                                                     (double (aget d-vals d0))))
                                            (+ a1 (* (double (aget q-vals (unchecked-add-int q0 (int 1))))
                                                     (double (aget d-vals (unchecked-add-int d0 (int 1))))))
                                            (+ a2 (* (double (aget q-vals (unchecked-add-int q0 (int 2))))
                                                     (double (aget d-vals (unchecked-add-int d0 (int 2))))))
                                            (+ a3 (* (double (aget q-vals (unchecked-add-int q0 (int 3))))
                                                     (double (aget d-vals (unchecked-add-int d0 (int 3))))))))
                                   (loop [j i
                                          rem (+ (+ a0 a1) (+ a2 a3))]
                                     (if (< j dim)
                                       (recur (unchecked-inc-int j)
                                              (+ rem (* (double (aget q-vals (int (+ q-off j))))
                                                        (double (aget d-vals (int (+ d-off j)))))))
                                       rem))))]
                         (recur (unchecked-inc-int di) (max mx s)))))]
          (recur (unchecked-inc-int qi) (+ total best)))))))

(defn- encode-documents
  [encode-fn cache candidates deadline]
  (let [entries (mapv (fn [candidate]
                        (let [document (candidate-document candidate)]
                          {:candidate candidate
                           :key [(:id candidate) document]
                           :document document}))
                      candidates)
        cached (mapv #(cache-get cache (:key %)) entries)
        missing-indexes (keep-indexed #(when (nil? %2) %1) cached)
        missing-entries (mapv entries missing-indexes)
        encoded
        (if (seq missing-entries)
          (encode-fn (mapv :document missing-entries)
                     {:input-type :document
                      :timeout-ms (require-time! deadline)})
          [])]
    (when-not (= (count missing-entries) (count encoded))
      (throw (ex-info "Candidate encoder returned an incomplete result"
                      {:type :candidate-reranker/invalid-response
                       :requested (count missing-entries)
                       :returned (count encoded)})))
    (doseq [[entry embedding] (map vector missing-entries encoded)]
      (cache-put! cache (:key entry) embedding))
    {:embeddings (mapv #(cache-get cache (:key %)) entries)
     :cache-hits (- (count entries) (count missing-entries))
     :cache-misses (count missing-entries)}))

(defn- z-stats [xs]
  (let [n (count xs)]
    (if (< n 2)
      {:mean (double (or (first xs) 0.0)) :sigma 0.0}
      (let [mean (/ (reduce + 0.0 xs) (double n))
            var (/ (reduce + 0.0 (map #(let [d (- (double %) mean)] (* d d)) xs))
                   (double n))]
        {:mean mean :sigma (Math/sqrt var)}))))

(defn- sigmoid [z]
  (/ 1.0 (+ 1.0 (Math/exp (- (double z))))))

(def ^:private learned-sigma-floor 0.012)

(defn- z-sigmoid-probs
  ([xs] (z-sigmoid-probs xs 1.0e-4))
  ([xs sigma-floor]
   (let [{:keys [mean sigma]} (z-stats xs)]
     (if (<= sigma 1.0e-4)
       (vec (repeat (count xs) 0.5))
       (let [eff-sigma (max sigma (double sigma-floor))]
         (mapv (fn [x]
                 (let [z (max -3.0 (min 3.0 (/ (- (double x) mean) eff-sigma)))]
                   (sigmoid z)))
               xs))))))

(defn- order-group [group mode blend-w]
  (let [learned-vals (mapv #(double (:learned-score % 0.0)) group)
        {:keys [mean sigma]} (z-stats learned-vals)
        eff-sigma (if (> sigma 1.0e-4) (max sigma learned-sigma-floor) 0.0)
        with-z (mapv (fn [c]
                       (let [z (if (> eff-sigma 1.0e-4)
                                 (/ (- (double (:learned-score c 0.0)) mean) eff-sigma)
                                 0.0)]
                         (assoc c :rerank-z-score z)))
                     group)]
    (cond
      (and (= :blend mode)
           (>= (count with-z) 2)
           (every? #(number? (:score %)) with-z))
      (let [p-learned (z-sigmoid-probs (mapv #(double (:learned-score % 0.0)) with-z)
                                       learned-sigma-floor)
            p-stage1 (z-sigmoid-probs (mapv #(double (:score % 0.0)) with-z)
                                      1.0e-4)
            w (max 0.0 (min 1.0 (double blend-w)))
            blended (mapv (fn [c pl ps]
                            (assoc c :blended-score (+ (* (- 1.0 w) (double ps))
                                                       (* w (double pl)))))
                          with-z p-learned p-stage1)]
        (vec (sort-by (juxt (comp - :blended-score) :pre-rerank-rank) blended)))

      :else
      (vec (sort-by (juxt (comp - :learned-score) :pre-rerank-rank) with-z)))))

(defn- order-scored-prefix [query scored settings]
  (let [mode (:mode settings :enforce)
        blend-w (:blend-weight settings 0.22)
        preferred-role (:preferred-role settings)
        role-constrained? (contains? #{:production :test} preferred-role)
        strata
        (group-by
         (fn [c]
           (let [exact? (lexical/exact-identifier-match? query c)
                 lit? (and (not exact?) (lexical/exact-literal-match? query c))
                 role-stratum (cond
                                exact? 0
                                (and role-constrained?
                                     (not= preferred-role (:source-role c))) 2
                                :else 1)
                 tier-sub (if (or exact? lit?) 0 1)]
             [role-stratum tier-sub]))
         scored)]
    (->> (sort (keys strata))
         (mapcat (fn [[_ tier-sub :as k]]
                   (let [group (get strata k)]
                     (if (zero? tier-sub)
                       (sort-by :pre-rerank-rank group)
                       (order-group group mode blend-w)))))
         vec)))

(defrecord NextPlaidCandidateReranker
    [encode-fn cache settings model model-revision]
  CandidateReranker
  (rerank [_ query candidates]
    (let [started (System/nanoTime)
          limit (min (count candidates) (:candidate-count settings))
          ranked-candidates
          (mapv #(assoc %1 :pre-rerank-rank %2)
                candidates (range 1 (inc (count candidates))))
          prefix (vec (take limit ranked-candidates))
          suffix (vec (drop limit ranked-candidates))]
      (if (empty? prefix)
        {:results (vec candidates)
         :provider :mixedbread-32m
         :status :not-needed
         :candidate-count 0
         :cache-hits 0 :cache-misses 0
         :latency-ms 0 :reordered? false}
        (let [deadline (+ (System/currentTimeMillis)
                          (:query-timeout-ms settings))
              query-embedding
              (or (:precomputed-query-embedding settings)
                  (first
                   (encode-fn [query]
                              {:input-type :query
                               :timeout-ms (require-time! deadline)})))
              _ (when-not query-embedding
                  (throw (ex-info "Query encoder returned no embedding"
                                  {:type :candidate-reranker/invalid-response})))
              _ (require-time! deadline)
              {:keys [embeddings cache-hits cache-misses]}
              (encode-documents encode-fn cache prefix deadline)
              scored
              (mapv
               (fn [rank candidate embedding]
                 (require-time! deadline)
                 (assoc candidate
                        :pre-rerank-rank rank
                        :learned-score (max-sim query-embedding embedding)))
               (range 1 (inc limit)) prefix embeddings)
              mode (:mode settings :enforce)
              ordered-prefix (order-scored-prefix query scored settings)
              model-ordered (vec (concat ordered-prefix suffix))
              apply? (contains? #{:enforce :blend} mode)
              scored-by-id (into {} (map (juxt :id identity) ordered-prefix))
              shadow-order
              (mapv (fn [rank candidate]
                      (let [s (get scored-by-id (:id candidate))]
                        (cond-> (assoc candidate
                                       :pre-rerank-rank rank
                                       :post-rerank-rank rank)
                          s (assoc :learned-score (:learned-score s)
                                   :rerank-z-score (:rerank-z-score s)))))
                    (range 1 (inc (count ranked-candidates)))
                    ranked-candidates)
              ordered (if apply? model-ordered shadow-order)
              results (mapv #(assoc %1 :post-rerank-rank %2)
                            ordered (range 1 (inc (count ordered))))]
          {:results results
           :provider :mixedbread-32m
           :status (if apply? :applied :shadowed)
           :mode mode
           :model model
           :model-revision model-revision
           :candidate-count limit
           :cache-hits cache-hits
           :cache-misses cache-misses
           :latency-ms (long (/ (- (System/nanoTime) started) 1000000))
           :would-reorder?
           (not= (mapv :id candidates) (mapv :id model-ordered))
           :reordered? (and apply?
                            (not= (mapv :id candidates)
                                  (mapv :id results)))})))))

(defn create-with-encoder
  "Construct a reranker from the exported encoding contract. This is also the
  stable provider seam for deterministic tests and future runtimes."
  [encode-fn model-settings reranker-settings]
  (->NextPlaidCandidateReranker
   encode-fn
   (lru-cache (:document-cache-size reranker-settings))
   reranker-settings
   (:model model-settings)
   (:model-revision model-settings)))

(defn create [client model-settings reranker-settings]
  (create-with-encoder
   #(next-plaid/encode-texts client %1 %2)
   model-settings reranker-settings))

(defn unavailable
  ([reason] (unavailable reason nil))
  ([reason detail]
   (with-meta
     (reify CandidateReranker
       (rerank [_ _ candidates]
         (cond-> {:results (vec candidates)
                  :provider :mixedbread-32m
                  :status :unavailable
                  :reason reason
                  :candidate-count 0
                  :cache-hits 0 :cache-misses 0
                  :latency-ms 0 :reordered? false}
           detail (assoc :detail detail))))
     {::unavailable true})))

(defn available?
  "True when provider is configured and ready for reranking."
  [provider]
  (and (some? provider)
       (not (::unavailable (meta provider)))))

(defn encode-query
  "Pre-encode `query` via provider so callers can overlap query encoding
  with external retrieval. Returns nil on unavailability or error."
  [provider query timeout-ms]
  (when (and (instance? NextPlaidCandidateReranker provider)
             (not (str/blank? query))
             (pos? (long (or timeout-ms 0))))
    (try
      (first ((:encode-fn provider) [query]
              {:input-type :query
               :timeout-ms (long timeout-ms)}))
      (catch Throwable _
        nil))))

(defn- valid-result? [input result]
  (let [input-ids (mapv :id input)
        output-ids (mapv :id (:results result))]
    (and (= (count input-ids) (count output-ids))
         (= (set input-ids) (set output-ids))
         (= (count output-ids) (count (distinct output-ids))))))

(defn safely-rerank
  "Apply an optional provider. Every failure preserves the original ordering
  and remains visible in provenance. Optional `opts` supports per-workspace
  overrides (`:enabled`, `:mode`, `:blend-weight`, `:candidate-count`,
  `:query-timeout-ms`, `:preferred-role`, `:precomputed-query-embedding`)."
  ([provider query candidates]
   (safely-rerank provider query candidates nil))
  ([provider query candidates opts]
   (cond
     (false? (:enabled opts))
     {:results (vec candidates)
      :provider :none :status :disabled :reason :disabled-by-config
      :candidate-count 0 :cache-hits 0 :cache-misses 0
      :latency-ms 0 :reordered? false}

     (nil? provider)
     {:results (vec candidates)
      :provider :none :status :unavailable :reason :not-configured
      :candidate-count 0 :cache-hits 0 :cache-misses 0
      :latency-ms 0 :reordered? false}

     :else
     (let [started (System/nanoTime)
           overrides (when (map? opts)
                       (into {} (filter (comp some? val))
                             (select-keys opts [:mode :blend-weight
                                                :candidate-count :query-timeout-ms
                                                :preferred-role
                                                :precomputed-query-embedding])))
           effective-provider (if (and (instance? NextPlaidCandidateReranker
                                                  provider)
                                       (seq overrides))
                                (update provider :settings merge overrides)
                                provider)]
       (try
         (let [result (rerank effective-provider query candidates)]
           (if (valid-result? candidates result)
             result
             {:results (vec candidates)
              :provider (or (:provider result) :unknown)
              :status :failed :reason :identity-mismatch
              :candidate-count 0 :cache-hits 0 :cache-misses 0
              :latency-ms (:latency-ms result 0) :reordered? false}))
         (catch Throwable error
           (let [data (ex-data error)]
             {:results (vec candidates)
              :provider :mixedbread-32m
              :status (if (or (= :candidate-reranker/timed-out (:type data))
                              (:timeout? data))
                        :timed-out :failed)
              :reason (or (:type data) :provider-error)
              :detail (.getMessage error)
              :candidate-count 0 :cache-hits 0 :cache-misses 0
              :latency-ms
              (long (/ (- (System/nanoTime) started) 1000000))
              :reordered? false})))))))
