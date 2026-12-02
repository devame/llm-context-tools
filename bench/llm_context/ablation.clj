(ns llm-context.ablation
  "Leave-one-out ablation runner over offline `--explain` feature datasets or
  a real analyzed project corpus + v2 judgment file (`--corpus`)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [llm-context.analysis.full :as full]
            [llm-context.config :as config]
            [llm-context.graph.read :as graph-read]
            [llm-context.project :as project]
            [llm-context.query :as query]
            [llm-context.semantic.evaluation :as evaluation]
            [llm-context.semantic.hybrid :as hybrid]
            [llm-context.store :as store])
  (:import [java.io File]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def ablation-groups
  "Ordered [group weight-overrides] pairs disabling one active Tier-2 signal
  or damping multiplier at a time for leave-one-out evaluation."
  [[:semantic {:sem-scale-prose 0.0 :sem-scale-short 0.0}]
   [:bm25f {:bm25f-weight 0.0}]
   [:field-coverage {:field-cov-weight 0.0}]
   [:intent-shape {:shape-weight 0.0}]
   [:ppr {:ppr-weight 0.0}]
   [:hub {:hub-weight 0.0}]
   [:caller-centrality {:centrality-scale 0.0}]
   [:private-damping {:private-mult 1.0}]
   [:container-damping {:container-damp-prose 1.0 :container-damp-short 1.0}]
   [:alias-damping {:alias-damp 1.0}]
   [:contrastive-damping {:contrastive-damp 1.0}]])

(declare aggregate-metrics)

(defn- evaluate-weights [dataset weights]
  (aggregate-metrics
   (mapv (fn [entry]
           (let [ranked (->> (:candidates entry)
                             (sort-by (comp - #(hybrid/score-tier2-features weights (:features %)))))]
             (evaluation/ranked-metrics ranked entry)))
         dataset)))

(defn ablate-dataset
  "Run leave-one-out ablation across `ablation-groups` on `dataset` of
  `{:query :relevance :hard-negatives :candidates}` entries. Returns `:baseline`,
  `:ablations` sorted ascending by `:delta-ndcg` (largest drop first), and
  `:zero-impact-groups` where removing the signal causes negligible change."
  ([dataset]
   (ablate-dataset dataset hybrid/default-ranking-weights))
  ([dataset base-weights]
   (let [base-w (merge hybrid/default-ranking-weights base-weights)
         baseline (evaluate-weights dataset base-w)
         ablations
         (->> ablation-groups
              (map (fn [[group overrides]]
                     (let [ablated-w (merge base-w overrides)
                           metrics (evaluate-weights dataset ablated-w)
                           delta-ndcg (- (:ndcg metrics) (:ndcg baseline))
                           delta-mrr (- (:reciprocal-rank metrics)
                                        (:reciprocal-rank baseline))]
                       {:group group
                        :overrides overrides
                        :ndcg (:ndcg metrics)
                        :reciprocal-rank (:reciprocal-rank metrics)
                        :hit-1 (:hit-1 metrics)
                        :hit-10 (:hit-10 metrics)
                        :delta-ndcg delta-ndcg
                        :delta-mrr delta-mrr})))
              (sort-by (juxt :delta-ndcg :delta-mrr #(name (:group %))))
              vec)
         zero-impact (->> ablations
                          (filter (fn [{:keys [delta-ndcg delta-mrr]}]
                                    (and (< (Math/abs (double delta-ndcg)) 1.0e-9)
                                         (< (Math/abs (double delta-mrr)) 1.0e-9))))
                          (mapv :group))]
     {:query-count (:query-count baseline)
      :baseline baseline
      :ablations ablations
      :zero-impact-groups zero-impact})))

(defn- aggregate-metrics [per-query]
  (let [n (count per-query)]
    (if (zero? n)
      {:query-count 0 :ndcg 0.0 :reciprocal-rank 0.0 :hit-1 0.0 :hit-10 0.0}
      (let [inv-n (/ 1.0 (double n))]
        {:query-count n
         :ndcg (* inv-n (reduce + 0.0 (map :ndcg per-query)))
         :reciprocal-rank (* inv-n (reduce + 0.0 (map :reciprocal-rank per-query)))
         :hit-1 (* inv-n (count (filter #(= 1 (:first-relevant-rank %)) per-query)))
         :hit-10 (* inv-n (count (filter :hit? per-query)))}))))

(defn- delete-tree! [path]
  (doseq [^File f (reverse (file-seq (.toFile path)))]
    (.delete f)))

(defn evaluate-corpus
  "Analyze `project-path` into an isolated temporary store, evaluate pure
  `:fts-only` retrieval and build real graph-feature candidates with neutral
  `0.0` placeholder semantic scores against `queries-path` (format v2), then run
  `ablate-dataset`."
  [project-path queries-path]
  (let [corpus (evaluation/read-corpus-data queries-path)
        queries (:queries corpus)
        proj (project/context project-path)
        temp-dir (Files/createTempDirectory
                  "llm-context-ablation-" (make-array FileAttribute 0))
        cfg (-> (config/load-config proj)
                (assoc-in [:store :path] (str temp-dir))
                (assoc-in [:semantic :enabled] false))]
    (try
      (store/with-store [graph proj cfg]
        (full/analyze! graph proj cfg nil)
        (let [db (store/database graph)
              corpus-stats (graph-read/base-corpus-stats graph)
              fts-metrics
              (mapv (fn [q]
                      (let [res (query/search-explain-with-attempt
                                 graph cfg (:query q) nil {:mode :fts-only})]
                        (evaluation/ranked-metrics (:results res) q)))
                    queries)
              dataset
              (mapv (fn [q]
                      (let [lex-hits (query/intent-lexical-results
                                      graph (:query q) 60 false)
                            lex-ids (mapv :id lex-hits)
                            syms (into {} (map (juxt :id identity)) lex-hits)
                            sem-score-by-id (into {} (map (fn [id] [id 0.0])) lex-ids)
                            caller-counts (graph-read/production-caller-counts db lex-ids)
                            candidate-edges (graph-read/candidate-subgraph-edges
                                             db (vec (take 25 lex-ids)))
                            candidates (if (seq lex-ids)
                                         (hybrid/fuse-ranked-ids
                                          syms (:query q) lex-ids lex-ids
                                          {:semantic-score-by-id sem-score-by-id
                                           :caller-counts caller-counts
                                           :corpus-stats corpus-stats
                                           :candidate-edges candidate-edges
                                           :include-features? true})
                                         [])]
                        {:id (:id q)
                         :query (:query q)
                         :relevance (:relevance q)
                         :hard-negatives (:hard-negatives q)
                         :candidates candidates}))
                    queries)]
          {:corpus (:name corpus)
           :corpus-version (:corpus/version corpus)
           :semantic-channel :offline-placeholder
           :query-count (count queries)
           :fts-only-baseline (aggregate-metrics fts-metrics)
           :ablation (ablate-dataset dataset)}))
      (finally
        (delete-tree! temp-dir)))))

(defn- parse-args [args]
  (loop [rem (seq args)
         opts {}]
    (if-let [a (first rem)]
      (case a
        "--dataset" (recur (nnext rem) (assoc opts :dataset (second rem)))
        "--corpus" (recur (drop 3 rem)
                          (assoc opts
                                 :project (second rem)
                                 :queries (nth rem 2 nil)))
        (throw (ex-info (str "Unknown argument: " a) {:arg a})))
      opts)))

(defn -main [& args]
  (let [{:keys [dataset project queries]} (parse-args args)]
    (cond
      dataset
      (let [data (with-open [r (java.io.PushbackReader. (io/reader dataset))]
                   (edn/read r))]
        (pprint/pprint (ablate-dataset data)))

      (and project queries)
      (pprint/pprint (evaluate-corpus project queries))

      :else
      (throw (ex-info "Usage: clojure -M:ablation (--dataset <edn-file> | --corpus <project-dir> <queries.edn>)"
                      {:args (vec args)})))))
