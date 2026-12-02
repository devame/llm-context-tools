(ns llm-context.intent
  "Repository-neutral natural-language query planning, structural
  qualification, and bounded traversal-root selection."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [llm-context.lexical :as lexical]))

(def seed-modes #{:auto :single :multi})

(def ^:private intent-stop-words
  #{"a" "an" "and" "are" "before" "code" "does" "for" "from" "how"
    "in" "is" "it" "of" "or" "repository" "the" "to" "what"
    "where" "which" "with"})

(defn normalize-seed-mode [value]
  (let [mode (cond
               (keyword? value) value
               (string? value) (keyword (str/lower-case value))
               (nil? value) :auto
               :else value)]
    (if (contains? seed-modes mode)
      mode
      (throw (ex-info "Seed mode must be auto, single, or multi"
                      {:exit-code 2 :seed-mode value})))))

(defn- short-singular [term]
  (cond
    (and (> (count term) 4) (str/ends-with? term "ies"))
    (str (subs term 0 (- (count term) 3)) "y")
    (and (> (count term) 3) (str/ends-with? term "s")
         (not (str/ends-with? term "ss")))
    (subs term 0 (dec (count term)))
    :else term))

(defn terms [value]
  (if (nil? value)
    #{}
    (let [s (if (string? value) value (str value))
          acc (transient #{})]
      (doseq [w (lexical/words s)]
        (when-not (or (contains? intent-stop-words w) (lexical/stop-word? w))
          (conj! acc w))
        (let [sing (short-singular w)]
          (when-not (or (contains? intent-stop-words sing) (lexical/stop-word? sing))
            (conj! acc sing)))
        (let [st (lexical/stem w)]
          (when-not (or (contains? intent-stop-words st) (lexical/stop-word? st))
            (conj! acc st))))
      (persistent! acc))))

(defn analyze
  "Create the retrieval-stage query plan. Automatic planning is deliberately
  shape-neutral: learned advice is applied only after broad retrieval, where
  repository structure can confirm or reject it."
  ([query] (analyze query {}))
  ([query {:keys [seed-mode max-seeds default-max-seeds multi-candidate-count
                  default-candidate-count semantic-candidate-count]
           :or {seed-mode :auto default-max-seeds 4
                multi-candidate-count 100 default-candidate-count 50
                semantic-candidate-count 50}}]
   (let [requested-mode (normalize-seed-mode seed-mode)
         shape (cond
                 (= requested-mode :multi) :set
                 (= requested-mode :single) :lookup
                 :else :adaptive)
         resolved-mode (if (= requested-mode :single) :single :multi)
         default-max-seeds (or default-max-seeds 4)
         default-candidate-count (or default-candidate-count 50)
         multi-candidate-count (or multi-candidate-count 100)
         max-seeds (max 1 (long (or max-seeds default-max-seeds)))
         max-seeds (if (= resolved-mode :single) 1 max-seeds)]
     {:shape shape
      :requested-seed-mode requested-mode
      :seed-mode resolved-mode
      :max-seeds max-seeds
      :candidate-count (if (= resolved-mode :multi)
                         multi-candidate-count default-candidate-count)
      ;; Semantic top-k has a direct latency cost and remains independent from
      ;; the unchanged-query lexical channel.
      :semantic-candidate-count semantic-candidate-count
      :query-terms (terms query)
      :reason (cond
                (not= requested-mode :auto) :explicit-seed-mode
                :else :shape-neutral-retrieval)})))

(defn- relevance-qualified? [candidate]
  (true? (:relevance-qualified? candidate)))

(defn- materially-qualified? [candidate]
  (true? (:structurally-qualified? candidate)))

(defn- complete-aggregate? [aggregate]
  (contains? #{:complete-static :complete-resolved}
             (:completeness aggregate)))

(defn confident-advisory-shape
  "Return the advisory shape only when the router is :available and its
  margin meets or exceeds minimum-advisory-margin."
  [advisory minimum-advisory-margin]
  (when (and (= :available (:status advisory))
             (>= (double (or (:margin advisory) 0.0))
                 (double (or minimum-advisory-margin 0.0))))
    (:suggested-shape advisory)))

(defn resolve-plan
  "Resolve an evidence plan from an explicit override or an advisory model
  prior plus retrieved structure. The advisory result never changes the
  candidate pool. Unsupported advice leaves the plan adaptive."
  [plan candidates {:keys [advisory exact-relationship-count
                           minimum-advisory-margin]}]
  (let [minimum-margin (double (or minimum-advisory-margin 0.0))
        margin (double (or (:margin advisory) 0.0))
        confident? (>= margin minimum-margin)
        suggestion (confident-advisory-shape advisory minimum-margin)
        relevant-count (count (filter relevance-qualified? candidates))
        qualified-count (count (filter materially-qualified? candidates))
        relationship-count (long (or exact-relationship-count 0))
        complete-aggregate-count
        (count (filter #(some complete-aggregate? (:aggregates %)) candidates))
        set-evidence? (or (pos? complete-aggregate-count)
                          (>= qualified-count 2))
        set-required? (or (= :set (:shape plan))
                          (and (= :auto (:requested-seed-mode plan))
                               (= :set suggestion)))
        answerability
        (cond
          (and set-required? set-evidence?)
          {:status :supported
           :required-evidence :complete-aggregate-or-qualified-set
           :reason :set-evidence-present}

          set-required?
          {:status :insufficient
           :required-evidence :complete-aggregate-or-qualified-set
           :reason :set-evidence-absent}

          :else
          {:status :unknown
           :required-evidence :query-shape-specific
           :reason :no-enforced-requirement})
        evidence-status (cond
                          (pos? qualified-count) :structural-evidence
                          (pos? relevant-count) :relevance-only
                          :else :no-evidence)
        seed-selection-authority (cond
                                   (pos? qualified-count) :structural
                                   (pos? relevant-count) :relevance-fallback
                                   :else :rank-fallback)
        support-base
        {:relevant-candidates relevant-count
         :qualified-candidates qualified-count
         :complete-aggregates complete-aggregate-count
         :exact-relationships relationship-count
         :advisory-margin margin
         :minimum-advisory-margin minimum-margin
         :advisory-confident? confident?}]
    (if (not= :auto (:requested-seed-mode plan))
      (assoc plan
             :planning-authority :caller
             :evidence-status evidence-status
             :seed-selection-authority seed-selection-authority
             :structural-support (assoc support-base :supports-advice? nil)
             :answerability answerability
             :advisory advisory)
      (let [supported?
            (case suggestion
              :lookup (and (= qualified-count 1)
                           (zero? relationship-count))
              :set set-evidence?
              :flow (and (>= qualified-count 2)
                         (pos? relationship-count))
              false)
            shape (if supported? suggestion :adaptive)
            seed-mode (if (= :lookup shape) :single :multi)
            max-seeds (case shape
                        :lookup 1
                        :flow (min 2 (:max-seeds plan))
                        (:max-seeds plan))]
        (assoc plan
               :shape shape
               :seed-mode seed-mode
               :max-seeds max-seeds
               :reason (cond
                         (not= :available (:status advisory))
                         :advisory-unavailable
                         (not confident?) :advisory-below-margin
                         (nil? suggestion) :advisory-invalid
                         supported? :advisory-structure-agreement
                         :else :advisory-not-structurally-supported)
               :planning-authority (if supported? :model-plus-structure
                                       :shape-neutral-fallback)
               :evidence-status evidence-status
               :seed-selection-authority seed-selection-authority
               :structural-support
               (assoc support-base :supports-advice? supported?)
               :answerability answerability
               :advisory advisory)))))

(defn- add-matching-terms! [acc query-terms text]
  (if (or (nil? text) (empty? query-terms))
    acc
    (let [s (if (string? text) text (str text))]
      (reduce (fn [m w]
                (let [m (if (contains? query-terms w) (conj! m w) m)
                      sing (short-singular w)
                      m (if (and (not= sing w) (contains? query-terms sing))
                          (conj! m sing)
                          m)
                      st (lexical/stem w)]
                  (if (and (not= st w) (not= st sing) (contains? query-terms st))
                    (conj! m st)
                    m)))
              acc
              (lexical/words s)))))

(defn- candidate-direct-terms [query-terms candidate]
  (if (empty? query-terms)
    #{}
    (let [acc (-> (transient #{})
                  (add-matching-terms! query-terms (:name candidate))
                  (add-matching-terms! query-terms (:qualified-name candidate))
                  (add-matching-terms! query-terms (:file candidate))
                  (add-matching-terms! query-terms (:signature candidate))
                  (add-matching-terms! query-terms (:doc candidate))
                  (add-matching-terms! query-terms (:literals candidate))
                  (add-matching-terms! query-terms (:body-terms candidate)))
          acc (reduce (fn [m {:keys [name kind completeness members]}]
                        (let [m (-> m
                                    (add-matching-terms! query-terms name)
                                    (add-matching-terms! query-terms (some-> kind clojure.core/name))
                                    (add-matching-terms! query-terms (some-> completeness clojure.core/name)))]
                          (reduce (fn [m2 {:keys [key value]}]
                                    (-> m2
                                        (add-matching-terms! query-terms key)
                                        (add-matching-terms! query-terms value)))
                                  m
                                  members)))
                      acc
                      (:aggregates candidate))]
      (persistent! acc))))

(defn- aggregate-evidence
  [plan candidate rank direct]
  (when (= :set (:advisory-shape plan))
    (if (and (some complete-aggregate? (:aggregates candidate))
             (<= rank 10)
             (seq direct))
      [[:complete-aggregate 4.0]]
      (when (seq (:aggregates candidate))
        [[:partial-aggregate 0.5]]))))

(defn- canonical-definition? [candidate]
  (and (contains? #{:scope/top-level :scope/namespace :scope/module}
                  (:scope candidate))
       (contains? #{:role/definition :role/macro :role/protocol
                    :role/variable :role/namespace :role/module}
                  (:role candidate))))

(defn- structural-evidence [plan candidate rank direct]
  (concat
   (aggregate-evidence plan candidate rank direct)
   (when (canonical-definition? candidate)
     [[:canonical-definition 1.0]])))

(defn- qualification-reasons
  "Return structural evidence that makes a candidate a valid traversal root
  for the requested answer shape. This uses canonical graph metadata, never
  repository vocabulary or path allowlists."
  ([plan evidence]
   (qualification-reasons plan evidence false))
  ([plan evidence allow-canonical-fallback?]
   (let [reasons (set (map first evidence))
         set-request? (= :set (:advisory-shape plan))]
     (if (and set-request? (not allow-canonical-fallback?))
       (set/intersection reasons #{:complete-aggregate})
       (set/intersection reasons #{:canonical-definition})))))

(defn qualify
  "Annotate lexical diagnostics and structural evidence without changing
  candidate order. Semantic ordering belongs to the learned reranker."
  [query candidates plan]
  (let [qterms (:query-terms plan)
        preliminary
        (mapv
         (fn [rank candidate]
           (let [direct (candidate-direct-terms qterms candidate)
                 evidence (vec (structural-evidence plan candidate rank direct))
                 qualification (qualification-reasons plan evidence false)]
             {:rank rank
              :candidate candidate
              :direct direct
              :evidence evidence
              :qualification qualification}))
         (range 1 (inc (count candidates))) candidates)
        fallback-canonical?
        (and (= :set (:advisory-shape plan))
             (not-any? #(contains? (:qualification %) :complete-aggregate)
                       preliminary))
        enriched
        (mapv
         (fn [{:keys [rank candidate direct evidence qualification]}]
           (let [qualification (if fallback-canonical?
                                 (qualification-reasons plan evidence true)
                                 qualification)
                 evidence-score (reduce + 0.0 (map second evidence))
                 score (+ (* 1.0 (count direct))
                          evidence-score)
                 relevance-reasons
                 (vec (map #(keyword (str "query-term-" %)) (sort direct)))
                 structural-reasons (vec (sort qualification))
                 evidence-reasons (vec (map first evidence))
                 structurally-qualified? (boolean (seq structural-reasons))]
             (assoc candidate
                    :pre-rerank-rank (or (:pre-rerank-rank candidate) rank)
                    :qualification-rank rank
                    :intent-score score
                    :relevance-qualified? (boolean (seq direct))
                    :relevance-reasons relevance-reasons
                    :structurally-qualified? structurally-qualified?
                    :structural-reasons structural-reasons
                    :evidence-reasons evidence-reasons)))
         preliminary)]
    {:results enriched
     :provider :built-in-structural-qualification
     :status :annotated
     :reordered? false}))

(defn- namespace-key [candidate]
  (some-> (:qualified-name candidate)
          (str/split #"/") first))

(defn- strong-semantic? [rank candidate]
  (and (contains? (:matched-by candidate) :lateon)
       (<= (long rank) 3)))

(defn select-seeds
  "Select bounded traversal roots. Multi-root plans prefer positive intent
  or top-3 semantic evidence and distinct files/namespaces, then fill remaining
  slots up to :max-seeds from the active candidate pool."
  [candidates plan]
  (if (or (= :single (:seed-mode plan)) (empty? candidates))
    (vec (take 1 candidates))
    (let [limit (:max-seeds plan)
          ranked (map-indexed (fn [idx c] [(inc idx) c]) candidates)
          structural (filter (comp :structurally-qualified? second) ranked)
          relevant-structural
          (mapv second
                (filter (fn [[rank c]]
                          (or (relevance-qualified? c)
                              (strong-semantic? rank c)))
                        structural))
          structural-only (mapv second structural)
          relevant (mapv second (filter (comp relevance-qualified? second) ranked))
          pool (vec (cond
                      (seq relevant-structural) relevant-structural
                      (seq structural-only) structural-only
                      (seq relevant) relevant
                      :else candidates))
          {:keys [selected]}
          (reduce (fn [{:keys [selected files namespaces] :as acc} candidate]
                    (if (= limit (count selected))
                      (reduced acc)
                      (let [file (:file candidate)
                            namespace (namespace-key candidate)]
                        (if (and (not (contains? files file))
                                 (not (contains? namespaces namespace)))
                          {:selected (conj selected candidate)
                           :files (conj files file)
                           :namespaces (conj namespaces namespace)}
                          acc))))
                  {:selected [] :files #{} :namespaces #{}}
                  pool)]
      (if (< (count selected) limit)
        (let [chosen (set (map :id selected))]
          (into selected
                (take (- limit (count selected))
                      (remove #(contains? chosen (:id %)) pool))))
        selected))))
