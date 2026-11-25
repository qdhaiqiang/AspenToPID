(ns aspen-to-pid.pfd-layout
  "运行受限的 PFD 几何检查，结果不代表工程审核。"
  (:require [aspen-to-pid.api :as api]
            [clojure.data.json :as json]
            [clojure.java.io :as io]))

(defn- fail!
  "返回可安全显示的检查错误。"
  [code message]
  (throw (ex-info message {:error/code code})))

(defn- run-worker!
  "向本地检查器传递几何快照并限制运行时间。"
  [spec]
  (let [python (or (System/getenv "ASPEN_P0_PYTHON") "python3")
        process (try (.start (doto (ProcessBuilder. ^java.util.List [python "scripts/pfd_layout_worker.py"])
                               (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD)))
                     (catch Exception _ (fail! :unavailable "布局检查器不可用")))
        output (future (slurp (.getInputStream process) :encoding "UTF-8"))]
    (try
      (with-open [writer (io/writer (.getOutputStream process) :encoding "UTF-8")]
        (.write writer (json/write-str spec)))
      (when-not (.waitFor process 15 java.util.concurrent.TimeUnit/SECONDS)
        (.destroyForcibly process)
        (fail! :unavailable "布局检查超时"))
      (let [result (try (some-> (deref output 5000 nil) json/read-str) (catch Exception _ nil))]
        (when-not (map? result) (fail! :unavailable "布局检查器无有效结果"))
        (when-let [message (get result "error")] (fail! :invalid message))
        result)
      (finally (when (.isAlive process) (.destroyForcibly process))))))

(defn review
  "检查请求中的实际画布几何；不保存图纸或更改工程语义。"
  [request]
  (api/execute #(api/json-response 200 (run-worker! (api/body-json request)))))
