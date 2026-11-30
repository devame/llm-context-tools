(ns llm-context.global.transport
  "User-level transport for the global daemon: Unix domain sockets with optional
  systemd LISTEN_FDS adoption on Linux, and authenticated loopback TCP on Windows."
  (:require [llm-context.global.paths :as paths])
  (:import [java.io Closeable IOException InputStream OutputStream]
           [java.lang ProcessHandle]
           [java.lang.foreign Arena FunctionDescriptor Linker MemorySegment ValueLayout]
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
(def ^:private libc-handles
  (delay
    (let [linker (Linker/nativeLinker)
          lookup (.defaultLookup linker)
          find-sym (fn [sym desc]
                     (let [addr (.orElse (.find lookup sym) nil)]
                       (when-not addr
                         (throw (ex-info (str "Missing native symbol: " sym) {:symbol sym})))
                       (.downcallHandle linker addr desc
                                        (make-array java.lang.foreign.Linker$Option 0))))]
      {:accept (find-sym "accept"
                         (FunctionDescriptor/of ValueLayout/JAVA_INT
                                                (into-array java.lang.foreign.MemoryLayout
                                                            [ValueLayout/JAVA_INT
                                                             ValueLayout/ADDRESS
                                                             ValueLayout/ADDRESS])))
       :read (find-sym "read"
                       (FunctionDescriptor/of ValueLayout/JAVA_LONG
                                              (into-array java.lang.foreign.MemoryLayout
                                                          [ValueLayout/JAVA_INT
                                                           ValueLayout/ADDRESS
                                                           ValueLayout/JAVA_LONG])))
       :write (find-sym "write"
                        (FunctionDescriptor/of ValueLayout/JAVA_LONG
                                               (into-array java.lang.foreign.MemoryLayout
                                                           [ValueLayout/JAVA_INT
                                                            ValueLayout/ADDRESS
                                                            ValueLayout/JAVA_LONG])))
       :shutdown (find-sym "shutdown"
                           (FunctionDescriptor/of ValueLayout/JAVA_INT
                                                  (into-array java.lang.foreign.MemoryLayout
                                                              [ValueLayout/JAVA_INT
                                                               ValueLayout/JAVA_INT])))
       :close (find-sym "close"
                        (FunctionDescriptor/of ValueLayout/JAVA_INT
                                               (into-array java.lang.foreign.MemoryLayout
                                                           [ValueLayout/JAVA_INT])))})))

(defn- fd-input-stream [^long client-fd]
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
           (with-open [arena (Arena/ofConfined)]
             (let [seg (.allocate arena (long len))]
               (loop []
                 (let [n (long (.invokeWithArguments read-fn (object-array [(int client-fd) seg (long len)])))]
                   (cond
                     (pos? n)
                     (do
                       (MemorySegment/copy seg ValueLayout/JAVA_BYTE 0 buf (int off) (int n))
                       (int n))
                     (zero? n) -1
                     :else (throw (IOException. "Native socket read failed")))))))))))))

(defn- fd-output-stream [^long client-fd]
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
           (with-open [arena (Arena/ofConfined)]
             (let [seg (.allocate arena (long len))]
               (MemorySegment/copy buf (int off) seg ValueLayout/JAVA_BYTE 0 (int len))
               (loop [written 0]
                 (when (< written len)
                   (let [slice (if (zero? written) seg (.asSlice seg (long written)))
                         n (long (.invokeWithArguments write-fn
                                                       (object-array [(int client-fd) slice (long (- len written))])))]
                     (if (pos? n)
                       (recur (+ written (int n)))
                       (throw (IOException. "Native socket write failed"))))))))))))))

(defrecord FdConnection [^int fd ^InputStream input-stream ^OutputStream output-stream]
  Closeable
  (close [_]
    (let [^MethodHandle close-fn (:close @libc-handles)]
      (.invokeWithArguments close-fn (object-array [(int fd)])))))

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
        resource (reify Closeable
                   (close [_]
                     (when (compare-and-set! closed? false true)
                       (try (.invokeWithArguments shutdown-fn (object-array [(int listen-fd) (int 2)]))
                            (catch Throwable _))
                       (.invokeWithArguments close-fn (object-array [(int listen-fd)])))))]
    (->Listener
     resource
     (fn []
       (let [client-fd (int (.invokeWithArguments accept-fn
                                                  (object-array [(int listen-fd)
                                                                 MemorySegment/NULL
                                                                 MemorySegment/NULL])))]
         (when (neg? client-fd)
           (if @closed?
             (throw (java.nio.channels.AsynchronousCloseException.))
             (throw (IOException. "accept failed on systemd socket FD"))))
         (->FdConnection client-fd (fd-input-stream client-fd) (fd-output-stream client-fd))))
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
