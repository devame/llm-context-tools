(ns llm-context.parser.jtreesitter
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [llm-context.parser.native-lookup :as native-lookup]
            [llm-context.parser.provider :as provider])
  (:import [io.github.treesitter.jtreesitter Language Node Parser Tree]
           [java.io Closeable]
           [java.lang.foreign Arena SymbolLookup]
           [java.nio.file CopyOption Files LinkOption Path StandardCopyOption]
           [java.util HashMap Map Optional]
           [java.util.concurrent ConcurrentLinkedQueue]))

(def language-definitions
  {:language/janet {:library "tree-sitter-janet"
                    :symbol "tree_sitter_janet_simple"}})

(defonce ^:private loaded-core (atom nil))

(defn available-languages []
  (set (keys language-definitions)))

(defn- platform []
  (let [os (str/lower-case (System/getProperty "os.name"))
        arch (str/lower-case (System/getProperty "os.arch"))
        cpu (if (contains? #{"aarch64" "arm64"} arch) "aarch64" "x86_64")]
    (cond
      (str/includes? os "linux") {:prefix (str cpu "-linux-gnu-") :suffix ".so"}
      (or (str/includes? os "mac") (str/includes? os "darwin"))
      {:prefix (str cpu "-macos-") :suffix ".dylib"}
      (str/includes? os "windows") {:prefix (str cpu "-windows-") :suffix ".dll"}
      :else (throw (ex-info (str "Unsupported native platform: " os " / " arch)
                            {:os os :arch arch})))))

(defn- resource-name [library]
  (let [{:keys [prefix suffix]} (platform)]
    (str "lib/" prefix library suffix)))

(defn- extract-library! [^Path directory library]
  (let [resource (resource-name library)
        url (io/resource resource)]
    (when-not url
      (throw (ex-info (str "Native parser library is not packaged: " library)
                      {:library library :resource resource})))
    (Files/createDirectories directory
                             (make-array java.nio.file.attribute.FileAttribute 0))
    (let [target (.resolve directory (str (System/mapLibraryName library)))]
      (when-not (Files/exists target (make-array LinkOption 0))
        (with-open [input (io/input-stream url)]
          (Files/copy input target
                      (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))))
      target)))

(defn- load-core! [native-directory]
  (or @loaded-core
      (locking loaded-core
        (or @loaded-core
            (let [path (extract-library! native-directory "tree-sitter")]
              (System/setProperty "llm-context.tree-sitter.library" (str path))
              (.setContextClassLoader (Thread/currentThread)
                                      (native-lookup/provider-class-loader))
              (reset! loaded-core path))))))

(defn- load-language [^Arena arena native-directory language]
  (let [{:keys [library symbol]} (get language-definitions language)]
    (when-not library
      (throw (ex-info (str "No packaged Tree-sitter grammar for " language)
                      {:language language
                       :supported (set (keys language-definitions))})))
    (let [^String sym symbol
          path (extract-library! native-directory library)
          lookup (SymbolLookup/libraryLookup path arena)]
      (Language/load lookup sym))))

(declare node->map)

(defn- node->map [^Node node]
  (let [children (.getNamedChildren node)
        start-pt (.getStartPoint node)
        end-pt (.getEndPoint node)
        n (.size children)
        mapped-children (loop [i 0 acc (transient [])]
                          (if (< i n)
                            (recur (inc i) (conj! acc (node->map (.get children i))))
                            (persistent! acc)))]
    {:type (.getType node)
     :start-byte (.getStartByte node)
     :end-byte (.getEndByte node)
     :error? (.isError node)
     :missing? (.isMissing node)
     :children mapped-children
     :source/start-line (inc (.row start-pt))
     :source/start-column (inc (.column start-pt))
     :source/end-line (inc (.row end-pt))
     :source/end-column (inc (.column end-pt))}))

(defrecord JTreeSitterProvider [^Arena arena native-directory languages
                                ^ThreadLocal parsers-tl
                                ^ConcurrentLinkedQueue all-parsers]
  provider/ParserProvider
  (supported-languages [_] (available-languages))
  (parse-source [_ language source]
    (let [^Language grammar (or (get @languages language)
                                (get (swap! languages
                                            #(if (contains? % language)
                                               %
                                               (assoc % language
                                                      (load-language arena native-directory language))))
                                     language))
          ^Map tl-map (.get parsers-tl)
          ^Parser parser (or (.get tl-map language)
                             (let [p (Parser. grammar)]
                               (.put tl-map language p)
                               (.add all-parsers p)
                               p))
          ^String source-text source]
      (with-open [^Tree tree (.orElseThrow ^Optional (.parse parser source-text))]
        (let [^Node root-node (.getRootNode tree)]
          {:language language
           :source source-text
           :root (assoc (node->map root-node)
                        :has-error? (.hasError root-node))})))))

  Closeable
  (close [_]
    (loop []
      (when-let [^Parser p (.poll all-parsers)]
        (try (.close p) (catch Throwable _))
        (recur)))
    (.close arena)))

(defn open
  "Open the JVM Tree-sitter provider and extract packaged native libraries into
  project state. The core is process-global; grammar lookups live with the
  provider arena."
  [project]
  (let [directory (.resolve ^Path (:state-dir project) "native")]
    (load-core! directory)
    (->JTreeSitterProvider (Arena/ofShared) directory (atom {})
                           (ThreadLocal/withInitial
                            (reify java.util.function.Supplier
                              (get [_] (HashMap.))))
                           (ConcurrentLinkedQueue.))))
