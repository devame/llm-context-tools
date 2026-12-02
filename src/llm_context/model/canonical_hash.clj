(ns llm-context.model.canonical-hash
  "Streaming, deterministic hashes for semantic graph values."
  (:require [llm-context.model.ids :as ids])
  (:import [java.io BufferedOutputStream ByteArrayOutputStream DataOutputStream OutputStream]
           [java.nio.charset StandardCharsets]
           [java.security DigestOutputStream MessageDigest]
           [java.util Arrays]
           [java.util.concurrent ConcurrentHashMap]))

(def contract-version 1)

(def ^:private ^ConcurrentHashMap keyword-bytes-cache
  (ConcurrentHashMap. 512))

(def ^:private ^ConcurrentHashMap keyword-utf8-cache
  (ConcurrentHashMap. 512))

(def ^:private ^ThreadLocal sha256-digest-tl
  (ThreadLocal/withInitial
   (reify java.util.function.Supplier
     (get [_] (MessageDigest/getInstance "SHA-256")))))

(def ^:private ^ThreadLocal scratch-bytes-tl
  (ThreadLocal/withInitial
   (reify java.util.function.Supplier
     (get [_] (byte-array 4096)))))

(def ^:private ^ThreadLocal baos-tl
  (ThreadLocal/withInitial
   (reify java.util.function.Supplier
     (get [_] (ByteArrayOutputStream. 256)))))

(defn- write-bytes! [^DataOutputStream output ^bytes bytes]
  (.writeInt output (alength bytes))
  (.write output bytes))

(defn- write-text! [^DataOutputStream output value]
  (if (keyword? value)
    (let [bs (or (.get keyword-utf8-cache value)
                 (let [arr (.getBytes (str value) StandardCharsets/UTF_8)]
                   (when (< (.size keyword-utf8-cache) 4096)
                     (.putIfAbsent keyword-utf8-cache value arr))
                   arr))]
      (write-bytes! output bs))
    (let [^String s (if (string? value) value (str value))
          len (.length s)
          ^bytes scratch (.get scratch-bytes-tl)]
      (if (<= len (alength scratch))
        (loop [i (int 0)]
          (if (< i len)
            (let [c (int (.charAt s i))]
              (if (< c 128)
                (do
                  (aset-byte scratch i (unchecked-byte c))
                  (recur (unchecked-inc-int i)))
                (write-bytes! output (.getBytes s StandardCharsets/UTF_8))))
            (do
              (.writeInt output len)
              (.write output scratch 0 len))))
        (write-bytes! output (.getBytes s StandardCharsets/UTF_8))))))

(defn- compare-bytes [^bytes left ^bytes right]
  (Arrays/compareUnsigned left right))

(declare write-value!)

(defn- encoded-value [value]
  (if (keyword? value)
    (or (.get keyword-bytes-cache value)
        (let [^ByteArrayOutputStream bytes (.get baos-tl)
              _ (.reset bytes)
              output (DataOutputStream. bytes)]
          (write-value! output value)
          (.flush output)
          (let [arr (.toByteArray bytes)]
            (when (< (.size keyword-bytes-cache) 4096)
              (.putIfAbsent keyword-bytes-cache value arr))
            arr)))
    (let [^ByteArrayOutputStream bytes (.get baos-tl)
          _ (.reset bytes)
          output (DataOutputStream. bytes)]
      (write-value! output value)
      (.flush output)
      (.toByteArray bytes))))

(defn- ordered-encodings [values]
  (sort compare-bytes (mapv encoded-value values)))

(defn- write-map! [^DataOutputStream output value]
  (.writeInt output (count value))
  (doseq [[key-bytes key]
          (sort #(compare-bytes (first %1) (first %2))
                (mapv (fn [key] [(encoded-value key) key]) (keys value)))]
    (write-bytes! output key-bytes)
    (write-value! output (get value key))))

(defn- write-value! [^DataOutputStream output value]
  (cond
    (nil? value) (.writeByte output 0)
    (false? value) (.writeByte output 1)
    (true? value) (.writeByte output 2)
    (string? value) (do (.writeByte output 3) (write-text! output value))
    (keyword? value) (do (.writeByte output 4) (write-text! output value))
    (symbol? value) (do (.writeByte output 5) (write-text! output value))
    (integer? value) (do (.writeByte output 6) (write-text! output value))
    (ratio? value) (do (.writeByte output 7) (write-text! output value))
    (float? value) (do (.writeByte output 8)
                       (.writeLong output
                                   (Double/doubleToLongBits (double value))))
    (decimal? value) (do (.writeByte output 9) (write-text! output value))
    (char? value) (do (.writeByte output 10) (.writeInt output (int value)))
    (map? value) (do (.writeByte output 11) (write-map! output value))
    (set? value) (do (.writeByte output 12)
                     (.writeInt output (count value))
                     (doseq [bytes (ordered-encodings value)]
                       (write-bytes! output bytes)))
    (sequential? value) (do (.writeByte output 13)
                            (.writeInt output (count value))
                            (doseq [item value] (write-value! output item)))
    (uuid? value) (do (.writeByte output 14) (write-text! output value))
    (inst? value) (do (.writeByte output 15)
                      (.writeLong output (.getTime ^java.util.Date value)))
    :else
    (throw (ex-info "Unsupported canonical hash value"
                    {:type (some-> value class .getName)}))))

(defn order-by
  "Order values by one canonical key encoding without repeated rendering."
  [key-fn values]
  (mapv second
        (sort #(compare-bytes (first %1) (first %2))
              (mapv (fn [value] [(encoded-value (key-fn value)) value])
                    values))))

(defn hash-values
  "Hash an ordered collection directly into SHA-256 using the versioned
  type-tagged, length-delimited encoding."
  [values]
  (let [^MessageDigest digest (.get sha256-digest-tl)
        _ (.reset digest)
        output (DataOutputStream.
                (BufferedOutputStream.
                 (DigestOutputStream. (OutputStream/nullOutputStream) digest)
                 8192))
        values (if (counted? values) values (vec values))]
    (.writeInt output contract-version)
    (.writeInt output (count values))
    (doseq [value values]
      (write-value! output value))
    (.flush output)
    (str "sha256:" (ids/hex-string (.digest digest)))))
