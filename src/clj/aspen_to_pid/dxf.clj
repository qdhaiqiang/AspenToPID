(ns aspen-to-pid.dxf
  "受控 DXF 交换：基于不可变版本生成与核对，禁止静默更改工程语义。"
  (:require [aspen-to-pid.api :as api]
            [aspen-to-pid.contract :as contract]
            [aspen-to-pid.store :as store]
            [aspen-to-pid.repository :as repo]
            [clojure.data.json :as json]
            [clojure.java.io :as io]))

(defn- fail!
  "抛出可由 API 层转换的错误。"
  [code message]
  (throw (ex-info message {:error/code code})))

(defn- at-sheet [saved sheet-id]
  (if (nil? sheet-id)
    saved
    (let [book (get-in saved [:snapshot "drawing_book"])
          sheet (some #(when (= sheet-id (get % "id")) %) (get book "sheets"))]
      (when-not sheet (fail! :invalid "所选图页不在这个保存版本中。"))
      (assoc saved :snapshot (assoc (get sheet "snapshot") "drawing_book" (assoc book "active_id" sheet-id))))))

(defn- encode-rendering [version rendered]
  (when rendered
    (let [sheet-id (get-in version [:snapshot "drawing_book" "active_id"])]
      (json/write-str (if sheet-id {"sheet_id" sheet-id "rendered" rendered} rendered)))))

(defn- request-version
  "从请求获取并核验图纸和基线版本。"
  [db body]
  (let [id (get body "drawing_id") version (get body "version")]
    (when-not (and (string? id) (re-matches #"[A-Za-z0-9-]{1,80}" id)
                   (integer? version) (pos? version))
      (fail! :invalid "需要有效的图纸标识和基线版本"))
    (let [original (store/get-version db "drawing" id version)
          saved (assoc (at-sheet original (get body "sheet_id")) :original-active (get-in original [:snapshot "drawing_book" "active_id"]))
          book (get-in saved [:snapshot "drawing_book"])
          active (when book (first (filter #(= (get % "id") (get book "active_id")) (get book "sheets"))))]
      (when (and book (not (contains? #{"pfd" "pid"} (get active "kind"))))
        (fail! :invalid "仅支持已保存的 PFD 或 P&ID 活动图页"))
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

(defn- pid-page? [version]
  (let [book (get-in version [:snapshot "drawing_book"])]
    (= "pid" (get (first (filter #(= (get % "id") (get book "active_id")) (get book "sheets"))) "kind"))))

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

(defn- sha256-text [value]
  (let [digest (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes ^String value "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and 0xff %)) digest))))

(declare dwg-worker!)

(defn- exchange!
  "由工作进程基于不可变快照和导出基线重新计算差异。"
  [db version body operation]
  (let [encoded (get body "base64")]
    (when-not (and (string? encoded) (<= (count encoded) 2796204))
      (fail! :invalid "DXF 文件超过 2 MB 或编码无效"))
    (let [raw (try (.decode (java.util.Base64/getDecoder) ^String encoded)
                   (catch Exception _ (fail! :invalid "CAD 文件编码无效")))
          dwg? (and (>= (alength raw) 6)
                    (.startsWith (String. raw 0 6 java.nio.charset.StandardCharsets/US_ASCII) "AC10"))
          source-hash (when dwg? (apply str (map #(format "%02x" (bit-and 0xff %))
                                                 (.digest (java.security.MessageDigest/getInstance "SHA-256") raw))))
          converted (when dwg? (dwg-worker! {"operation" "read" "base64" encoded}))
          restored (when dwg? (worker! {"operation" "restore-dwg" "snapshot" (:snapshot version)
                                        "drawing_id" (:id version) "version" (:version version)
                                        "base64" (get converted "base64") "entity_xdata" (get converted "entity_xdata")}))
          common {"snapshot" (:snapshot version) "drawing_id" (:id version)
                  "version" (:version version) "base64" (if dwg? (get restored "base64") encoded)}
          export-id (get (worker! (assoc common "operation" "baseline")) "export_id")
          row (when export-id (repo/find-cad-export-baseline (:datasource db) {:id export-id}))
          _ (when (and export-id
                       (not (and row (= (:id version) (:drawing_id row)) (= (:version version) (:version row))
                                 (= (:rendered_sha256 row) (sha256-text (:rendered_json row))))))
              (fail! :invalid "未找到有效的网页路线导出基线，请重新导出"))
          stored (when row (json/read-str (:rendered_json row)))
          bound-sheet (or (get stored "sheet_id") (:original-active version))
          _ (when (and (get body "sheet_id") (not= (get body "sheet_id") bound-sheet))
              (fail! :invalid "这个 CAD 文件属于同版本的另一张模型页，请切换到对应图页再比较。"))
          source (at-sheet version bound-sheet)
          rendered (if (contains? stored "rendered") (get stored "rendered") stored)]
      (worker! (assoc common "snapshot" (:snapshot source) "operation" operation "rendered" rendered "export_id" export-id
                      "original_sha256" source-hash "decisions" (get body "decisions") "reviewer" (get body "reviewer" "")
                      "file_sha256" (get body "file_sha256"))))))

(defn- dwg-worker!
  "通过本地 dotnet 工作进程把受控 DXF 单向转换为 DWG；转换器回读校验后才交付。"
  [data]
  (let [dll "scripts/dwg_converter/bin/Release/net8.0/AspenDwgConverter.dll"]
    (when-not (.exists (io/file dll))
      (fail! :unavailable "DWG 转换器未构建；请先运行 dotnet build -c Release scripts/dwg_converter"))
    (let [dotnet (or (System/getenv "ASPEN_P0_DOTNET") "dotnet")
          builder (doto (ProcessBuilder. ^java.util.List [dotnet dll])
                    (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD))
          process (try (.start builder) (catch Exception _ (fail! :unavailable "DWG 转换依赖不可用，请安装 .NET 8 运行时")))
          output (future (slurp (.getInputStream process) :encoding "UTF-8"))]
      (try
        (with-open [writer (io/writer (.getOutputStream process) :encoding "UTF-8")]
          (.write writer (json/write-str data)))
        (when-not (.waitFor process 60 java.util.concurrent.TimeUnit/SECONDS)
          (.destroyForcibly process)
          (fail! :unavailable "DWG 转换超时"))
        (let [raw (deref output 5000 nil)
              result (try (when raw (json/read-str raw)) (catch Exception _ nil))]
          (when-not (map? result) (fail! :unavailable "DWG 工作进程无有效结果"))
          (when-let [message (get result "error")] (fail! :invalid message))
          result)
        (finally (when (.isAlive process) (.destroyForcibly process)))))))

(defn- require-dwg-verification! [result]
  (when-not (true? (get result "verified"))
    (fail! :invalid (or (get result "error") "DWG 独立回读未通过，未交付文件"))))

(defn- verify-dwg! [source converted]
  (let [python (or (System/getenv "ASPEN_P0_PYTHON") ".venv/bin/python")
        builder (doto (ProcessBuilder. ^java.util.List [python "scripts/dwg_verify.py"])
                  (.redirectError java.lang.ProcessBuilder$Redirect/DISCARD))
        process (try (.start builder) (catch Exception _ (fail! :unavailable "DWG 独立校验依赖不可用")))
        output (future (slurp (.getInputStream process) :encoding "UTF-8"))]
    (try
      (with-open [writer (io/writer (.getOutputStream process) :encoding "UTF-8")]
        (.write writer (json/write-str {"source" source "roundtrip" (get converted "roundtrip_dxf")
                                        "entity_xdata" (get converted "entity_xdata")})))
      (when-not (.waitFor process 30 java.util.concurrent.TimeUnit/SECONDS)
        (.destroyForcibly process)
        (fail! :unavailable "DWG 独立回读校验超时"))
      (let [raw (deref output 5000 nil)
            result (try (when raw (json/read-str raw)) (catch Exception _ nil))]
        (require-dwg-verification! result)
        result)
      (finally (when (.isAlive process) (.destroyForcibly process))))))

(defn export-dwg
  "基于不可变版本单向生成 DWG；范围与限制同 DXF 导出，未在真实 AutoCAD 验证。"
  [db request]
  (api/execute
   #(let [body (api/body-json request) version (request-version db body)
          _ (when (not= (pid-page? version) (= "pid" (get-in body ["rendered" "kind"])))
              (fail! :invalid "图页类型与采集的路线不一致，请重新打开图页。"))
          rendered (get body "rendered")
          _ (when (and (not rendered) (get body "sheet_id") (not= (:original-active version) (get body "sheet_id")))
              (fail! :invalid "跨图页导出需要所选图页的网页路线。"))
          encoded (encode-rendering version rendered)
          _ (when (and encoded (> (count (.getBytes ^String encoded "UTF-8")) (* 1024 1024)))
              (fail! :invalid "网页路线数据超过 1 MB"))
          export-id (when rendered (str (java.util.UUID/randomUUID)))
          dxf-result (worker! {"operation" "export" "snapshot" (:snapshot version)
                               "drawing_id" (:id version) "version" (:version version) "rendered" rendered "export_id" export-id})
          dwg (dwg-worker! {"base64" (get dxf-result "base64") "insert_owners" (get dxf-result "insert_owners")})
          verified (verify-dwg! (get dxf-result "base64") dwg)
          result (-> dwg (dissoc "roundtrip_dxf" "entity_xdata")
                     (assoc "verified" true "verified_objects" (get verified "objects") "verified_blocks" (get verified "blocks")))]
      (when rendered
        (repo/insert-cad-export-baseline! (:datasource db)
          {:id export-id :drawing_id (:id version) :version (:version version) :rendered_json encoded
           :rendered_sha256 (sha256-text encoded) :created_at (str (java.time.Instant/now))}))
      (api/json-response 200 (assoc result "drawing_id" (:id version) "version" (:version version)
                                    "extension" "dwg"
                                    "geometry_fidelity" (get dxf-result "geometry_fidelity")
                                    "message" "DWG 经 ACadSharp 转换及独立回读校验；仅支持可识别变更回写，打开后须核对图面")))))

(defn export-dxf
  "输出与指定不可变版本绑定的可编辑 DXF。"
  [db request]
  (api/execute
   #(let [body (api/body-json request) version (request-version db body)
          rendered (get body "rendered")
          print? (true? (get body "print_book"))
          _ (when (not= (pid-page? version) (= "pid" (get rendered "kind")))
              (fail! :invalid "图页类型与采集的路线不一致，请重新打开图页。"))
          _ (when (and (not rendered) (get body "sheet_id") (not= (:original-active version) (get body "sheet_id")))
              (fail! :invalid "跨图页导出需要所选图页的网页路线。"))
          encoded (encode-rendering version rendered)
          _ (when (and encoded (> (count (.getBytes ^String encoded "UTF-8")) (* 1024 1024)))
              (fail! :invalid "网页路线数据超过 1 MB"))
          export-id (when (and rendered (not print?)) (str (java.util.UUID/randomUUID)))
          result (worker! {"operation" (if print? "print-book" "export") "snapshot" (:snapshot version)
                           "drawing_id" (:id version) "version" (:version version)
                           "rendered" rendered "export_id" export-id})]
      (when export-id
        (repo/insert-cad-export-baseline! (:datasource db)
          {:id export-id :drawing_id (:id version) :version (:version version) :rendered_json encoded
           :rendered_sha256 (sha256-text encoded) :created_at (str (java.time.Instant/now))}))
      (api/json-response 200 (dissoc result "insert_owners")))))

(defn- preview-page [content sheet project]
  (if sheet
    (assoc content "drawing_book" {"schema_version" "1.0.0" "active_id" (get sheet "id") "project" project
                                   "sheets" [(assoc sheet "snapshot" content)]})
    content))

(defn preview-book
  "只读排版。草稿直接校验，已保存的模型页从指定版本取回，二者均不创建 CAD 回写基线。"
  [db request]
  (api/execute
   #(let [body (api/body-json request) rendered (get body "rendered")
          kind (get body "kind")
          _ (when-not (and (contains? #{"pfd" "pid"} kind) (map? rendered)
                           (contains? (if (= kind "pid") #{1 2} #{1}) (get rendered "plot_format"))
                           (= kind (get rendered "kind" "pfd"))
                           (<= (alength (.getBytes (json/write-str rendered) "UTF-8")) (* 1024 1024)))
              (fail! :invalid "分幅预览需要当前图面的有效路线。"))
          version (when (contains? body "drawing_id") (request-version db body))
          book (get-in version [:snapshot "drawing_book"])
          sheet (if version (some (fn [s] (when (= (get s "id") (get body "sheet_id")) s)) (get book "sheets"))
                    (get body "sheet"))
          _ (when (or (and version book (nil? sheet))
                      (and sheet (not= kind (get sheet "kind"))))
              (fail! :invalid "所选模型页与图种不匹配。"))
          content (if version (if book (get sheet "snapshot") (:snapshot version)) (get body "snapshot"))
          _ (when-not (and (map? content) (not (contains? content "drawing_book")))
              (fail! :invalid "预览需要一张有效的模型页。"))
          snapshot (preview-page content (some-> sheet (dissoc "snapshot"))
                                 (if version (get book "project") (get body "project")))]
      (when-not version
        (when-let [error (contract/validate-snapshot "drawing" snapshot)] (fail! :invalid error)))
      (when (and (= kind "pid") (nil? (get snapshot "pid"))) (fail! :invalid "请先生成 P&ID 候选。"))
      (api/json-response 200 (worker! {"operation" "preview-book" "drawing_id" (or (:id version) "preview")
                                      "version" (or (:version version) 0) "snapshot" snapshot "rendered" rendered})))))

(defn inspect-dxf
  "只比较差异，不修改图纸；基线过期时禁止应用。"
  [db request]
  (api/execute
   #(let [body (api/body-json request) version (request-version db body)
          result (exchange! db version body "inspect")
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
      (let [result (exchange! db version body "apply")]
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
