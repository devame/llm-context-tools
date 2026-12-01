(ns llm-context.ltr
  "Offline Coordinate Ascent learning-to-rank over `--explain` search features
  with deterministic k-fold cross-validation against graded nDCG@10."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [llm-context.semantic.evaluation :as evaluation]
            [llm-context.semantic.hybrid :as hybrid]))

(def ^:private tunable-weight-bounds
  [[:sem-scale-prose :linear [0.0 0.5]]
   [:sem-scale-short :linear [0.0 0.5]]
   [:bm25f-weight :linear [0.0 0.5]]
   [:field-cov-weight :linear [0.0 0.5]]
   [:shape-weight :linear [0.0 0.5]]
   [:ppr-weight :linear [0.0 0.5]]
   [:hub-weight :linear [0.0 0.5]]
   [:prf-weight :linear [0.0 0.5]]
   [:set-bonus-weight :linear [0.0 0.5]]
   [:centrality-scale :linear [0.0 0.5]]
   [:private-mult :mult [0.1 1.0]]
   [:container-damp-prose :mult [0.1 1.0]]
   [:container-damp-short :mult [0.1 1.0]]
   [:alias-damp :mult [0.1 1.0]]
   [:contrastive-damp :mult [0.1 1.0]]])

(def ^:private mult-grid
  [0.0 0.25 0.5 0.75 0.9 1.0 1.1 1.25 1.5 2.0 3.0 4.0])

(def ^:private linear-offsets
  [-0.02 -0.01 0.01 0.02])

(def ^:private mult-offsets
  [-0.10 -0.05 0.05 0.10])

(defn- clamp [x lo hi]
  (max (double lo) (min (double hi) (double x))))

(defn score-candidate
  "Compute candidate score under `weights` from attached `--explain` :features.
  Locks Tier 0/1 to their base score and reproduces `hybrid/fuse-ranked-ids`
  exact Tier-2 formula when `weights` equals `hybrid/default-ranking-weights`."
  [weights candidate]
  (let [features (:features candidate)]
    (if-not (map? features)
      (double (or (:score candidate) 0.0))
      (let [tier (long (or (:tier features) 2))]
        (if (or (zero? tier) (= 1 tier))
          (double (or (:stage1-score features) (:score candidate) 0.0))
          (let [rw (merge hybrid/default-ranking-weights weights)
                score-aware? (if (contains? features :score-aware?)
                               (boolean (:score-aware? features))
                               true)
                prose-query? (boolean (:prose-query? features))
                lookup-strategy? (boolean (:lookup-strategy? features))
                flow-strategy? (boolean (:flow-strategy? features))
                has-caller-counts? (if (contains? features :has-caller-counts?)
                                     (boolean (:has-caller-counts? features))
                                     (boolean (or (some? (:prod-callers features))
                                                  (some? (:caller-centrality features)))))
                priv-mult (if (and score-aware? has-caller-counts? (:private? features))
                            (double (:private-mult rw))
                            1.0)
                caller-centrality (double (or (:caller-centrality features)
                                              (when-let [pc (:prod-callers features)]
                                                (min 2.5 (Math/log1p (double pc))))
                                              0.0))
                centrality-mult (if (and score-aware? has-caller-counts?)
                                  (+ 1.0 (* (double (:centrality-scale rw)) caller-centrality))
                                  1.0)
                field-cov (double (or (:field-cov features) 0.0))
                lex-rrf (double (or (:lex-rrf features) 0.0))
                sem-rrf (double (or (:sem-rrf features) 0.0))
                lit-bonus (double (or (:lit-bonus features) 0.0))
                lex-factor (double (or (:lex-factor features)
                                       (if prose-query?
                                         (min 1.0 (+ 0.25 (* 1.5 field-cov)))
                                         1.0)))
                base-bm25f-w (double (:bm25f-weight rw))
                base-cov-w (double (:field-cov-weight rw))
                bm25f-w (if lookup-strategy? (* 1.08 base-bm25f-w) base-bm25f-w)
                cov-w (if lookup-strategy? (* 1.08 base-cov-w) base-cov-w)
                sem-scale (if prose-query?
                            (double (:sem-scale-prose rw))
                            (double (:sem-scale-short rw)))
                cal-sem (double (or (:cal-sem features) 0.0))
                norm-bm25f (double (or (:norm-bm25f features) 0.0))
                shape-bonus (double (or (:shape-bonus features) 0.0))
                stage1-score (if score-aware?
                               (* priv-mult
                                  centrality-mult
                                  (+ (* lex-factor lex-rrf)
                                     sem-rrf
                                     lit-bonus
                                     (* sem-scale cal-sem)
                                     (* bm25f-w norm-bm25f)
                                     (* cov-w field-cov)
                                     (* (double (:shape-weight rw)) shape-bonus)))
                               (double (or (:stage1-score features)
                                           (+ lex-rrf sem-rrf lit-bonus))))
                ppr-score (double (or (:ppr features) 0.0))
                hub-score (double (or (:hub features) 0.0))
                prf-score (double (or (:prf features) 0.0))
                prop-mult (if flow-strategy? 1.20 1.0)
                prop-bonus (if score-aware?
                             (* priv-mult centrality-mult prop-mult
                                (+ (* (double (:ppr-weight rw)) ppr-score)
                                   (* (double (:hub-weight rw)) hub-score)))
                             0.0)
                prf-bonus (if score-aware?
                            (* priv-mult centrality-mult (double (:prf-weight rw)) prf-score)
                            0.0)
                set-bonus (if (and score-aware? (:set-eligible? features))
                            (* priv-mult centrality-mult (double (:set-bonus-weight rw)))
                            0.0)
                contrastive-mult (if (and score-aware? (:contrastive-penalty? features))
                                   (double (:contrastive-damp rw))
                                   1.0)
                augmented (* contrastive-mult (+ stage1-score prop-bonus prf-bonus set-bonus))
                term-count (long (or (:term-count features) (if prose-query? 3 1)))
                container-mult (if (and (:container? features) (> term-count 1))
                                 (double (if (> term-count 2)
                                           (:container-damp-prose rw)
                                           (:container-damp-short rw)))
                                 1.0)
                alias-mult (if (:alias? features)
                             (double (:alias-damp rw))
                             1.0)]
            (* alias-mult container-mult augmented)))))))

(defn rank-candidates
  "Rank candidate maps under `weights`, preserving strict Tier-0 < Tier-1 <
  Tier-2 precedence followed by descending score and ascending qualified-name."
  [weights candidates]
  (->> candidates
       (sort-by (juxt #(long (or (get-in % [:features :tier]) 2))
                      (comp - #(score-candidate weights %))
                      #(or (:qualified-name %) (:id %) "")))
       vec))

(defn evaluate-weights
  "Evaluate `weights` over a dataset of `{:query :relevance :hard-negatives
  :candidates}` entries at cutoff k=10 using `evaluation/ranked-metrics`."
  [dataset weights]
  (let [n (count dataset)]
    (if (zero? n)
      {:query-count 0 :ndcg 0.0 :reciprocal-rank 0.0 :hit-1 0.0 :hit-10 0.0}
      (let [per-query
            (mapv (fn [{:keys [candidates] :as item}]
                    (let [ranked (vec (take 10 (rank-candidates weights candidates)))
                          m (evaluation/ranked-metrics ranked item)]
                      (assoc m :hit1? (= 1 (:first-relevant-rank m)))))
                  dataset)
            inv-n (/ 1.0 (double n))]
        {:query-count n
         :ndcg (* inv-n (reduce + 0.0 (map :ndcg per-query)))
         :reciprocal-rank (* inv-n (reduce + 0.0 (map :reciprocal-rank per-query)))
         :hit-1 (* inv-n (count (filter :hit1? per-query)))
         :hit-10 (* inv-n (count (filter :hit? per-query)))}))))

(defn- l2-distance-sq [weights init-weights]
  (reduce
   (fn [acc [k _ _]]
     (let [w0 (double (get init-weights k 0.0))
           w (double (get weights k w0))
           scale (max 0.01 (Math/abs w0))
           d (/ (- w w0) scale)]
       (+ acc (* d d))))
   0.0
   tunable-weight-bounds))

(defn- objective [dataset weights init-weights l2-lambda]
  (let [metrics (evaluate-weights dataset weights)
        penalty (* (double l2-lambda) (l2-distance-sq weights init-weights))]
    (assoc metrics :objective (- (:ndcg metrics) penalty))))

(defn- candidate-values-for-param [cur kind [lo hi]]
  (let [offsets (if (= :mult kind) mult-offsets linear-offsets)
        mults (map #(* (double cur) %) mult-grid)
        adds (map #(+ (double cur) %) offsets)]
    (->> (concat [(double cur)] mults adds)
         (map #(clamp % lo hi))
         (remove #(and (= :mult kind) (<= % 0.1)))
         (cons (clamp (double cur) lo hi))
         distinct
         vec)))

(defn coordinate-ascent
  "Coordinate ascent optimizing regularized nDCG@10 over `tunable-weight-bounds`."
  ([train-dataset]
   (coordinate-ascent train-dataset hybrid/default-ranking-weights {}))
  ([train-dataset init-weights]
   (coordinate-ascent train-dataset init-weights {}))
  ([train-dataset init-weights {:keys [passes l2-lambda]
                                :or {passes 3 l2-lambda 0.005}}]
   (let [base-w (merge hybrid/default-ranking-weights init-weights)
         init-eval (objective train-dataset base-w base-w l2-lambda)]
     (loop [pass 0
            best-w base-w
            best-eval init-eval]
       (if (>= pass passes)
         {:weights best-w
          :train-metrics (dissoc best-eval :objective)
          :objective (:objective best-eval)
          :passes-run pass}
         (let [[next-w next-eval improved?]
               (reduce
                (fn [[w cur-eval changed?] [param kind bounds]]
                  (let [cur-val (double (get w param))
                        candidates (candidate-values-for-param cur-val kind bounds)
                        [best-param-w best-param-eval param-changed?]
                        (reduce
                         (fn [[bw be ch] v]
                           (if (= v cur-val)
                             [bw be ch]
                             (let [tw (assoc w param v)
                                   te (objective train-dataset tw base-w l2-lambda)]
                               (if (> (:objective te) (+ (:objective be) 1.0e-12))
                                 [tw te true]
                                 [bw be ch]))))
                         [w cur-eval false]
                         candidates)]
                    [best-param-w best-param-eval (or changed? param-changed?)]))
                [best-w best-eval false]
                tunable-weight-bounds)]
           (if-not improved?
             {:weights next-w
              :train-metrics (dissoc next-eval :objective)
              :objective (:objective next-eval)
              :passes-run (inc pass)}
             (recur (inc pass) next-w next-eval))))))))

(defn kfold-cross-validate
  "Deterministic k-fold cross-validation of `coordinate-ascent` over `dataset`."
  ([dataset]
   (kfold-cross-validate dataset {}))
  ([dataset {:keys [k seed init-weights passes l2-lambda]
             :or {k 5 seed 42 init-weights hybrid/default-ranking-weights
                  passes 3 l2-lambda 0.005}}]
   (let [n (count dataset)]
     (when (< n 2)
       (throw (ex-info "k-fold cross-validation requires at least 2 queries"
                       {:query-count n})))
     (let [eff-k (min k n)
           base-w (merge hybrid/default-ranking-weights init-weights)
           rng (java.util.Random. (long seed))
           al (java.util.ArrayList. ^java.util.Collection (vec dataset))
           _ (java.util.Collections/shuffle al rng)
           shuffled (vec al)
           indexed-folds (mapv (fn [idx item] [(mod idx eff-k) item])
                               (range n) shuffled)
           fold-results
           (mapv
            (fn [fold]
              (let [test-set (mapv second (filter #(= fold (first %)) indexed-folds))
                    train-set (mapv second (remove #(= fold (first %)) indexed-folds))
                    fit (coordinate-ascent train-set base-w
                                           {:passes passes :l2-lambda l2-lambda})
                    base-m (evaluate-weights test-set base-w)
                    learned-m (evaluate-weights test-set (:weights fit))]
                {:fold fold
                 :train-size (count train-set)
                 :test-size (count test-set)
                 :baseline-ndcg (:ndcg base-m)
                 :learned-ndcg (:ndcg learned-m)
                 :baseline-mrr (:reciprocal-rank base-m)
                 :learned-mrr (:reciprocal-rank learned-m)
                 :weights (:weights fit)}))
            (range eff-k))
           mean-of (fn [kf]
                     (/ (reduce + 0.0 (map kf fold-results))
                        (double eff-k)))
           base-cv-ndcg (mean-of :baseline-ndcg)
           learned-cv-ndcg (mean-of :learned-ndcg)
           full-fit (coordinate-ascent shuffled base-w
                                       {:passes passes :l2-lambda l2-lambda})]
       {:k eff-k
        :seed seed
        :l2-lambda l2-lambda
        :query-count n
        :baseline-cv-ndcg base-cv-ndcg
        :learned-cv-ndcg learned-cv-ndcg
        :delta-cv-ndcg (- learned-cv-ndcg base-cv-ndcg)
        :baseline-cv-mrr (mean-of :baseline-mrr)
        :learned-cv-mrr (mean-of :learned-mrr)
        :fold-results (mapv #(dissoc % :weights) fold-results)
        :full-fit-weights (:weights full-fit)
        :full-fit-train-metrics (:train-metrics full-fit)}))))

(defn- parse-args [args]
  (loop [rem (seq args)
         opts {:folds 5 :seed 42 :l2 0.005 :passes 3}]
    (if-let [a (first rem)]
      (case a
        "--dataset" (recur (nnext rem) (assoc opts :dataset (second rem)))
        "--folds" (recur (nnext rem) (assoc opts :folds (parse-long (second rem))))
        "--seed" (recur (nnext rem) (assoc opts :seed (parse-long (second rem))))
        "--l2" (recur (nnext rem) (assoc opts :l2 (parse-double (second rem))))
        "--passes" (recur (nnext rem) (assoc opts :passes (parse-long (second rem))))
        (throw (ex-info (str "Unknown argument: " a) {:arg a})))
      opts)))

(defn -main [& args]
  (let [{:keys [dataset folds seed l2 passes]} (parse-args args)]
    (when-not dataset
      (throw (ex-info "Usage: clojure -M:ltr --dataset <edn-file> [--folds 5] [--seed 42] [--l2 0.005]" {})))
    (let [data (with-open [r (java.io.PushbackReader. (io/reader dataset))]
                 (edn/read r))
          res (kfold-cross-validate data {:k folds :seed seed :l2-lambda l2 :passes passes})]
      (pprint/pprint res))))
