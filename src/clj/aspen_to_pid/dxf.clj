(ns aspen-to-pid.dxf
  "受控 DXF 交换：基于不可变版本生成与核对，禁止静默更改工程语义。"
  (:require [aspen-to-pid.api :as api]
            [aspen-to-pid.store :as store]
            [clojure.data.json :as json]
            [clojure.java.io :as io]))

(defn- fail!
  "抛出可由 API 层转换的错误。"
  [code message]
  (throw (ex-info message {:error/code code})))

(defn- request-version
  "从请求获取并核验图纸和基线版本。"
  [db body]
  (let [id (get body "drawing_id") version (get body "version")]
    (when-not (and (string? id) (re-matches #"[A-Za-z0-9-]{1,80}" id)
                   (integer? version) (pos? version))
      (fail! :invalid "需要有效的图纸标识和基线版本"))
    (let [saved (store/get-version db "drawing" id version)
          book (get-in saved [:snapshot "drawing_book"])
          active (when book (first (filter #(= (get % "id") (get book "active_id")) (get book "sheets"))))]
      (when (and book (not= "pfd" (get active "kind")))
        (fail! :invalid "DXF 仅支持已保存的 PFD 活动图页；请切换并保存 PFD 后重新导出"))
      (let [model (get-in saved [:snapshot "case"])]
        (when-not (and (map? model) (contains? #{"0.1.0" "0.2.0"} (get model "schema_version"))
                       (not (contains? model "junctions")) (vector? (get model "streams")) (seq (get model "streams"))
                       (every? (fn [stream] (and (map? stream) (every? (fn [side]
                                                                          (let [endpoint (get stream side)]
                                                                            (and (contains? stream side)
                                                                                 (or (nil? endpoint) (and (map? endpoint)
                                                                                                         (= #{"unit_id" "port_id"} (set (keys endpoint))))))))
                                                                        ["from" "to"]))) (get model "streams")))
          (fail! :invalid "DXF 暂不支持支路连接点或未知工艺模型版本")))
      saved)))

(defn- worker!
  "通过有时间限制的本地工作进程处理 DXF；标准错误不进入响应。"
  [data]
  (let [python (or (System/getenv "ASPEN_P0_PYTHON") ".venv/bin/python")
        builder (doto (ProcessBuilder. ^java.util.List [python "scripts/dxf_exchange.py"])
                  (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD))
        process (try (.start builder) (catch Exception _ (fail! :unavailable "DXF 依赖不可用，请安装 requirements-poc.txt")))
        output (future (slurp (.getInputStream process) :encoding "UTF-8"))]
    (try
      (with-open [writer (io/writer (.getOutputStream process) :encoding "UTF-8")]
        (.write writer (json/write-str data)))
      (when-not (.waitFor process 30 java.util.concurrent.TimeUnit/SECONDS)
        (.destroyForcibly process)
        (fail! :unavailable "DXF 处理超时"))
      (let [raw (deref output 5000 nil)
            result (try (when raw (json/read-str raw)) (catch Exception _ nil))]
        (when-not (map? result) (fail! :unavailable "DXF 工作进程无有效结果"))
        (when-let [message (get result "error")] (fail! :invalid message))
        result)
      (finally (when (.isAlive process) (.destroyForcibly process))))))

(defn- exchange!
  "由工作进程基于不可变快照重新计算差异和审核结果。"
  [version body operation]
  (let [encoded (get body "base64")]
    (when-not (and (string? encoded) (<= (count encoded) 2796204))
      (fail! :invalid "DXF 文件超过 2 MB 或编码无效"))
    (worker! {"operation" operation "snapshot" (:snapshot version) "drawing_id" (:id version)
              "version" (:version version) "base64" encoded "decisions" (get body "decisions")
              "reviewer" (get body "reviewer" "") "file_sha256" (get body "file_sha256")})))

(defn- dwg-worker!
  "通过本地 dotnet 工作进程把受控 DXF 单向转换为 DWG；转换器回读校验后才交付。"
  [data]
  (let [dll "scripts/dwg_converter/bin/Release/net8.0/AspenDwgConverter.dll"]
    (when-not (.exists (io/file dll))
      (fail! :unavailable "DWG 转换器未构建；请先运行 dotnet build -c Release scripts/dwg_converter"))
    (let [dotnet (or (System/getenv "ASPEN_P0_DOTNET") "dotnet")
          builder (doto (ProcessBuilder. ^java.util.List [dotnet dll])
                    (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD))
          process (try (.start builder) (catch Exception _ (fail! :unavailable "DWG 转换依赖不可用，请安装 .NET 8 运行时")))]
      (try
        (with-open [writer (io/writer (.getOutputStream process) :encoding "UTF-8")]
          (.write writer (json/write-str data)))
        (when-not (.waitFor process 60 java.util.concurrent.TimeUnit/SECONDS)
          (.destroyForcibly process)
          (fail! :unavailable "DWG 转换超时"))
        (let [raw (slurp (.getInputStream process) :encoding "UTF-8")
              result (try (json/read-str raw) (catch Exception _ nil))]
          (when-not (map? result) (fail! :unavailable "DWG 工作进程无有效结果"))
          (when-let [message (get result "error")] (fail! :invalid message))
          result)
        (finally (when (.isAlive process) (.destroyForcibly process)))))))

(defn export-dwg
  "基于不可变版本单向生成 DWG；范围与限制同 DXF 导出，未在真实 AutoCAD 验证。"
  [db request]
  (api/execute
   #(let [body (api/body-json request) version (request-version db body)
          dxf-result (worker! {"operation" "export" "snapshot" (:snapshot version)
                               "drawing_id" (:id version) "version" (:version version)})
          dwg (dwg-worker! {"base64" (get dxf-result "base64")})]
      (api/json-response 200 (assoc dwg "drawing_id" (:id version) "version" (:version version)
                                    "extension" "dwg"
                                    "geometry_fidelity" (get dxf-result "geometry_fidelity")
                                    "message" "DWG 由 ACadSharp 单向转换并回读校验；未在真实 AutoCAD 验证，打开后须逐项核对")))))

(defn export-dxf
  "输出与指定不可变版本绑定的可编辑 DXF。"
  [db request]
  (api/execute
   #(let [body (api/body-json request) version (request-version db body)]
      (api/json-response 200 (worker! {"operation" "export" "snapshot" (:snapshot version)
                                       "drawing_id" (:id version) "version" (:version version)})))))

(defn inspect-dxf
  "只比较差异，不修改图纸；基线过期时禁止应用。"
  [db request]
  (api/execute
   #(let [body (api/body-json request) version (request-version db body)
          result (exchange! version body "inspect")
          stale? (not= (:version version) (:head_version version))]
      (api/json-response 200 (assoc result "head_version" (:head_version version)
                                    "stale" stale?)))))

(defn apply-dxf
  "重新计算差异并原子保存版本及每项审核决定。"
  [db request]
  (api/execute
   #(let [body (api/body-json request) version (request-version db body)]
      (when-not (= (:version version) (:head_version version))
        (fail! :conflict "图纸已有新版本，请重新导出并对比"))
      (let [result (exchange! version body "apply")]
        (api/json-response 201 (store/save-version! db "drawing" (:id version) (:version version)
                                                    (get result "snapshot") "DXF 差异审核" (get result "audit")))))))

(defn get-review
  "读取已保存版本的不可变审核记录。"
  [db request]
  (api/execute
   #(let [id (get-in request [:path-params :id])
          version (some-> (get-in request [:path-params :version]) parse-long)]
      (when-not (and (string? id) (re-matches #"[A-Za-z0-9-]{1,80}" id)
                     version (pos? version))
        (fail! :invalid "图纸标识或版本号无效"))
      (api/json-response 200 (store/get-dxf-review db id version)))))
