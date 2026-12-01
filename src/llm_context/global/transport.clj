(ns llm-context.global.transport
  "User-level transport for the global daemon: Unix domain sockets with optional
  systemd LISTEN_FDS adoption on Linux, and authenticated loopback TCP on Windows."
  (:require [llm-context.global.paths :as paths])
  (:import [java.io Closeable IOException InputStream OutputStream]
           [java.lang ProcessHandle]
           [java.lang.foreign Arena FunctionDescriptor Linker Linker$Option
            MemoryLayout$PathElement MemorySegment StructLayout ValueLayout]
           [java.lang.invoke MethodHandle]
           [java.net InetAddress ServerSocket Socket StandardProtocolFamily
            UnixDomainSocketAddress]
           [java.nio.channels Channels ServerSocketChannel SocketChannel]
           [java.nio.file Files Path]))

(defrecord Listener [resource accept-fn descriptor cleanup-fn]
  Closeable
  (close [_]
    (try
      (.close ^Closeable resource)
      (finally
        (cleanup-fn)))))

(defn input-stream ^InputStream [connection]
  (cond
    (instance? Socket connection) (.getInputStream ^Socket connection)
    (instance? SocketChannel connection) (Channels/newInputStream ^SocketChannel connection)
    :else (:input-stream connection)))

(defn output-stream ^OutputStream [connection]
  (cond
    (instance? Socket connection) (.getOutputStream ^Socket connection)
    (instance? SocketChannel connection) (Channels/newOutputStream ^SocketChannel connection)
    :else (:output-stream connection)))

(defn close-connection! [connection]
  (.close ^Closeable connection))

;; Lazy FFM bindings to POSIX socket syscalls for systemd LISTEN_FDS adoption.
(def ^:private eintr-errno 4)
(def ^:private fd-buffer-bytes 65536)
(def ^:private ^StructLayout capture-state-layout (Linker/captureStateLayout))
(def ^:private ^long errno-offset
  (.byteOffset capture-state-layout
               (into-array MemoryLayout$PathElement
                           [(MemoryLayout$PathElement/groupElement "errno")])))

(def ^:private libc-handles
  (delay
    (let [linker (Linker/nativeLinker)
          lookup (.defaultLookup linker)
          errno-opts (into-array Linker$Option
                                 [(Linker$Option/captureCallState
                                   (into-array String ["errno"]))])
          no-opts (make-array Linker$Option 0)
          find-sym (fn [sym desc opts]
                     (let [addr (.orElse (.find lookup sym) nil)]
                       (when-not addr
                         (throw (ex-info (str "Missing native symbol: " sym) {:symbol sym})))
                       (.downcallHandle linker addr desc opts)))]
      {:accept (find-sym "accept"
                         (FunctionDescriptor/of ValueLayout/JAVA_INT
                                                (into-array java.lang.foreign.MemoryLayout
                                                            [ValueLayout/JAVA_INT
                                                             ValueLayout/ADDRESS
                                                             ValueLayout/ADDRESS]))
                         errno-opts)
       :read (find-sym "read"
                       (FunctionDescriptor/of ValueLayout/JAVA_LONG
                                              (into-array java.lang.foreign.MemoryLayout
                                                          [ValueLayout/JAVA_INT
                                                           ValueLayout/ADDRESS
                                                           ValueLayout/JAVA_LONG]))
                       errno-opts)
       :write (find-sym "write"
                        (FunctionDescriptor/of ValueLayout/JAVA_LONG
                                               (into-array java.lang.foreign.MemoryLayout
                                                           [ValueLayout/JAVA_INT
                                                            ValueLayout/ADDRESS
                                                            ValueLayout/JAVA_LONG]))
                        errno-opts)
       :shutdown (find-sym "shutdown"
                           (FunctionDescriptor/of ValueLayout/JAVA_INT
                                                  (into-array java.lang.foreign.MemoryLayout
                                                              [ValueLayout/JAVA_INT
                                                               ValueLayout/JAVA_INT]))
                           no-opts)
       :close (find-sym "close"
                        (FunctionDescriptor/of ValueLayout/JAVA_INT
                                               (into-array java.lang.foreign.MemoryLayout
                                                           [ValueLayout/JAVA_INT]))
                        no-opts)})))

(defn- read-errno ^long [^MemorySegment state]
  (long (.get state ValueLayout/JAVA_INT errno-offset)))

(defn- fd-input-stream [^long client-fd ^MemorySegment read-buf ^MemorySegment errno-state]
  (let [^MethodHandle read-fn (:read @libc-handles)]
    (proxy [InputStream] []
      (read
        ([]
         (let [arr (byte-array 1)
               n (.read ^InputStream this arr 0 1)]
           (if (= n -1) -1 (bit-and 0xff (aget arr 0)))))
        ([^bytes buf off len]
         (cond
           (zero? len) 0
           :else
           (let [chunk-len (min (int len) (int fd-buffer-bytes))]
             (loop []
               (let [n (long (.invokeWithArguments
                              read-fn
                              (object-array [errno-state (int client-fd) read-buf (long chunk-len)])))]
                 (cond
                   (pos? n)
                   (do
                     (MemorySegment/copy read-buf ValueLayout/JAVA_BYTE 0 buf (int off) (int n))
                     (int n))
                   (zero? n) -1
                   (= eintr-errno (read-errno errno-state)) (recur)
                   :else (throw (IOException. (str "Native socket read failed (errno "
                                                   (read-errno errno-state) ")")))))))))))))

(defn- fd-output-stream [^long client-fd ^MemorySegment write-buf ^MemorySegment errno-state]
  (let [^MethodHandle write-fn (:write @libc-handles)]
    (proxy [OutputStream] []
      (write
        ([b]
         (if (integer? b)
           (let [arr (byte-array 1)]
             (aset-byte arr 0 (unchecked-byte b))
             (.write ^OutputStream this arr 0 1))
           (.write ^OutputStream this ^bytes b 0 (alength ^bytes b))))
        ([^bytes buf off len]
         (when (pos? len)
           (loop [total-written 0]
             (when (< total-written len)
               (let [chunk-len (min (int (- len total-written)) (int fd-buffer-bytes))]
                 (MemorySegment/copy buf (int (+ off total-written))
                                     write-buf ValueLayout/JAVA_BYTE 0 chunk-len)
                 (let [wrote
                       (loop [written 0]
                         (if (< written chunk-len)
                           (let [slice (if (zero? written)
                                         write-buf
                                         (.asSlice write-buf (long written)))
                                 n (long (.invokeWithArguments
                                          write-fn
                                          (object-array [errno-state (int client-fd)
                                                         slice (long (- chunk-len written))])))]
                             (cond
                               (pos? n) (recur (+ written (int n)))
                               (and (neg? n) (= eintr-errno (read-errno errno-state)))
                               (recur written)
                               :else
                               (throw (IOException. (str "Native socket write failed (errno "
                                                         (read-errno errno-state) ")")))))
                           written))]
                   (recur (+ total-written wrote))))))))))))

(defrecord FdConnection [^int fd ^Arena arena ^InputStream input-stream ^OutputStream output-stream]
  Closeable
  (close [_]
    (try
      (let [^MethodHandle close-fn (:close @libc-handles)]
        (.invokeWithArguments close-fn (object-array [(int fd)])))
      (finally
        (.close arena)))))

(defn- systemd-listen-fd []
  (let [listen-pid (some-> (System/getenv "LISTEN_PID") parse-long)
        listen-fds (some-> (System/getenv "LISTEN_FDS") parse-long)
        current-pid (.pid (ProcessHandle/current))]
    (when (and listen-pid (= listen-pid current-pid)
               listen-fds (>= listen-fds 1))
      3)))

(defn- open-fd-listener [listen-fd ^Path sock-path]
  (let [closed? (atom false)
        ^MethodHandle accept-fn (:accept @libc-handles)
        ^MethodHandle shutdown-fn (:shutdown @libc-handles)
        ^MethodHandle close-fn (:close @libc-handles)
        accept-arena (Arena/ofShared)
        accept-errno (.allocate accept-arena capture-state-layout)
        resource (reify Closeable
                   (close [_]
                     (when (compare-and-set! closed? false true)
                       (try (.invokeWithArguments shutdown-fn (object-array [(int listen-fd) (int 2)]))
                            (catch Throwable _))
                       (try (.invokeWithArguments close-fn (object-array [(int listen-fd)]))
                            (finally
                              (.close accept-arena))))))]
    (->Listener
     resource
     (fn []
       (let [client-fd
             (loop []
               (let [fd (int (.invokeWithArguments
                              accept-fn
                              (object-array [accept-errno (int listen-fd)
                                             MemorySegment/NULL MemorySegment/NULL])))]
                 (if (neg? fd)
                   (cond
                     @closed? (throw (java.nio.channels.AsynchronousCloseException.))
                     (= eintr-errno (read-errno accept-errno)) (recur)
                     :else (throw (IOException. (str "accept failed on systemd socket FD (errno "
                                                     (read-errno accept-errno) ")"))))
                   fd)))
             conn-arena (Arena/ofShared)
             read-buf (.allocate conn-arena (long fd-buffer-bytes) 8)
             write-buf (.allocate conn-arena (long fd-buffer-bytes) 8)
             read-errno-seg (.allocate conn-arena capture-state-layout)
             write-errno-seg (.allocate conn-arena capture-state-layout)]
         (->FdConnection client-fd
                         conn-arena
                         (fd-input-stream client-fd read-buf read-errno-seg)
                         (fd-output-stream client-fd write-buf write-errno-seg))))
     {:transport :unix
      :socket (str sock-path)
      :socket-path (str sock-path)
      :systemd-socket? true}
     (constantly nil))))

(defn open-listener
  "Open the global daemon socket listener under runtime-dir."
  ([^Path runtime-dir] (open-listener runtime-dir {}))
  ([^Path runtime-dir {:keys [systemd-socket?]}]
   (paths/ensure-dir-0700! runtime-dir)
   (if (paths/windows?)
     (let [server (ServerSocket. 0 50 (InetAddress/getLoopbackAddress))]
       (->Listener
        server
        #(.accept server)
        {:transport :tcp
         :host "127.0.0.1"
         :port (.getLocalPort server)}
        (constantly nil)))
     (let [sock-path (paths/socket-path runtime-dir)
           inherited (when systemd-socket? (System/inheritedChannel))
           listen-fd (when (and systemd-socket? (nil? inherited))
                       (systemd-listen-fd))]
       (cond
         (instance? ServerSocketChannel inherited)
         (let [^ServerSocketChannel ch inherited]
           (->Listener
            ch
            #(.accept ch)
            {:transport :unix
             :socket (str sock-path)
             :socket-path (str sock-path)
             :systemd-socket? true}
            (constantly nil)))

         listen-fd
         (open-fd-listener listen-fd sock-path)

         :else
         (do
           (Files/deleteIfExists sock-path)
           (let [server (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
             (try
               (.bind server (UnixDomainSocketAddress/of sock-path))
               (paths/secure-perms! sock-path "rw-------")
               (->Listener
                server
                #(.accept server)
                {:transport :unix
                 :socket (str sock-path)
                 :socket-path (str sock-path)
                 :systemd-socket? false}
                #(Files/deleteIfExists sock-path))
               (catch Throwable error
                 (.close server)
                 (Files/deleteIfExists sock-path)
                 (throw error))))))))))

(defn accept [^Listener listener]
  ((:accept-fn listener)))

(defn endpoint-descriptor [^Listener listener]
  (:descriptor listener))
