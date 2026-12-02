(ns llm-context.accelerator
  "Resolve NextPlaid inference accelerator and precision settings."
  (:require [clojure.string :as str])
  (:import [java.nio.file Files LinkOption Path Paths]
           [java.util.concurrent TimeUnit]))

(def accelerators #{:auto :cpu :cuda})
(def quantizations #{:auto :int8 :fp32})

(defn- regular-file? [^Path path]
  (Files/isRegularFile path (make-array LinkOption 0)))

(defn- windows? []
  (str/starts-with? (str/lower-case (System/getProperty "os.name")) "windows"))

(defn- nvidia-smi-ready? []
  (some (fn [command]
          (try
            (let [proc (.start (ProcessBuilder. ^java.util.List [command "-L"]))]
              (and (.waitFor proc 2 TimeUnit/SECONDS)
                   (zero? (.exitValue proc))))
            (catch Throwable _ false)))
        (if (windows?)
          ["nvidia-smi.exe" "nvidia-smi"]
          ["nvidia-smi" "/usr/lib/wsl/lib/nvidia-smi"])))

(defn cuda-device-visible? []
  (or (Files/exists (Paths/get "/dev/dxg" (make-array String 0))
                    (make-array LinkOption 0))
      (Files/exists (Paths/get "/dev/nvidia0" (make-array String 0))
                    (make-array LinkOption 0))
      (boolean (nvidia-smi-ready?))))

(defn cuda-provider-paths [^Path executable]
  (let [directory (.getParent executable)
        win? (windows?)]
    {:cuda (.resolve directory (if win? "onnxruntime_providers_cuda.dll" "libonnxruntime_providers_cuda.so"))
     :shared (.resolve directory (if win? "onnxruntime_providers_shared.dll" "libonnxruntime_providers_shared.so"))}))

(defn cuda-library-directories [settings ^Path executable]
  (let [env (some-> (System/getenv "LLM_CONTEXT_CUDA_LIBRARY_PATHS") (str/split #":"))]
    (vec (distinct
          (map #(Paths/get ^String % (make-array String 0))
               (concat (when executable [(str (.getParent executable))])
                       env
                       (:cuda-library-paths settings)))))))

(defn cuda-readiness
  [_settings ^Path executable ^Path model-path]
  (let [{:keys [cuda shared]} (cuda-provider-paths executable)
        fp32-model (.resolve model-path "model.onnx")
        checks {:device-visible? (cuda-device-visible?)
                :cuda-provider-present? (regular-file? cuda)
                :shared-provider-present? (regular-file? shared)
                :fp32-model-present? (regular-file? fp32-model)}
        reasons (cond-> []
                  (not (:device-visible? checks)) (conj :cuda-device-not-visible)
                  (not (:cuda-provider-present? checks)) (conj :cuda-provider-missing)
                  (not (:shared-provider-present? checks)) (conj :shared-provider-missing)
                  (not (:fp32-model-present? checks)) (conj :fp32-model-missing))]
    (assoc checks :ready? (empty? reasons) :reasons reasons)))

(defn resolve-runtime
  "Resolve requested accelerator and precision into NextPlaid arguments."
  [settings ^Path executable ^Path model-path]
  (let [req-acc (:accelerator settings)
        req-quant (:quantization settings)
        readiness (cuda-readiness settings executable model-path)
        reasons (or (:reasons readiness) [])
        accelerator (case req-acc
                      :cpu :cpu
                      :cuda (if (:ready? readiness)
                              :cuda
                              (throw (ex-info "CUDA was requested but its runtime prerequisites are unavailable"
                                              {:type :accelerator/cuda-unavailable
                                               :reasons reasons
                                               :readiness readiness})))
                      :auto (if (:ready? readiness) :cuda :cpu))
        quantization (case req-quant
                       :auto (if (= :cuda accelerator) :fp32 :int8)
                       req-quant)
        _ (when (and (= :cuda accelerator) (= :int8 quantization))
            (throw (ex-info "NextPlaid CUDA requires the FP32 model"
                            {:type :accelerator/incompatible-quantization
                             :accelerator accelerator
                             :quantization quantization})))
        model-file (.resolve model-path (if (= :int8 quantization) "model_int8.onnx" "model.onnx"))]
    (when-not (regular-file? model-file)
      (throw (ex-info "The model artifact required by the selected runtime is missing"
                      {:type :accelerator/model-artifact-missing
                       :accelerator accelerator
                       :quantization quantization
                       :path (str model-file)})))
    (cond-> {:requested-accelerator req-acc
             :accelerator accelerator
             :requested-quantization req-quant
             :quantization quantization
             :encoding-sessions (if (= :cuda accelerator)
                                  (:cuda-encoding-sessions settings)
                                  (:encoding-sessions settings))
             :encoding-batch-size (if (= :cuda accelerator)
                                    (:cuda-encoding-batch-size settings)
                                    (:encoding-batch-size settings))
             :arguments (cond-> []
                          (= :cuda accelerator) (conj "--cuda")
                          (= :int8 quantization) (conj "--int8"))
             :fallback-reasons (when (and (= :auto req-acc) (= :cpu accelerator))
                                 (seq reasons))
             :cuda-readiness readiness}
      (:update-concurrency settings)
      (assoc :update-concurrency (if (= :cuda accelerator)
                                   (:cuda-update-concurrency settings)
                                   (:update-concurrency settings))))))

(defn configure-process-environment!
  "Prepend configured CUDA library directories to a child process environment."
  [^ProcessBuilder builder settings ^Path executable]
  (let [dirs (cuda-library-directories settings executable)]
    (when (seq (:cuda-library-paths settings))
      (let [env (.environment builder)
            var-name (if (windows?) "PATH" "LD_LIBRARY_PATH")
            existing (.get env var-name)]
        (.put env var-name
              (str/join java.io.File/pathSeparator
                        (cond-> (mapv str dirs) (seq existing) (conj existing)))))))
  builder)

(defn describe [selection]
  (str (name (:accelerator selection)) "/" (name (:quantization selection))
       (when-let [reasons (seq (:fallback-reasons selection))]
         (str " (auto fallback: " (str/join ", " (map name reasons)) ")"))))
