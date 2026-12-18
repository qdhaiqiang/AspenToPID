(ns aspen-to-pid.api
  "实现受限的图纸和图例版本 HTTP 接口。"
  (:require [aspen-to-pid.evidence :as evidence]
            [aspen-to-pid.review-events :as reviews]
            [aspen-to-pid.review-excel :as workbook]
            [aspen-to-pid.branch-topology :as branch-topology]
            [aspen-to-pid.branch-layout-check :as branch-layout-check]
            [aspen-to-pid.branch-edit :as branch-edit]
            [aspen-to-pid.contract :as contract]
            [aspen-to-pid.limits :as limits]
            [aspen-to-pid.shared-model :as shared-model]
            [aspen-to-pid.reimport-plan :as reimport-plan]
            [aspen-to-pid.reimport-draft :as reimport-draft]
            [aspen-to-pid.reimport-audit :as reimport-audit]
            [aspen-to-pid.reimport-source :as reimport-source]
            [aspen-to-pid.cad :as cad]
            [aspen-to-pid.store :as store]
            [aspen-to-pid.repository :as repo]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [ring.util.response :as response]))

(def ^:private max-body limits/max-json-request-bytes)

(defn- fail!
  "抛出可安全返回给客户端的错误。"
  [code message]
  (throw (ex-info message {:error/code code})))

(defn json-response
  "生成统一的 JSON 响应。"
  [status data]
  (-> (response/response (json/write-str data))
      (response/status status)
      (response/content-type "application/json; charset=utf-8")))

(defn same-origin? [request]
  (let [headers (:headers request) origin (get headers "origin") host (get headers "host")]
    (or (nil? origin) (= origin (str "http://" host)) (= origin (str "https://" host)))))

(defn- safe-request?
  "只接受 JSON 请求，浏览器来源必须与当前主机一致。"
  [request]
  (let [content-type (get-in request [:headers "content-type"] "")]
    (and (str/starts-with? (str/lower-case content-type) "application/json") (same-origin? request))))

(defn- safe-reimport-request? [request]
  (or (safe-request? request)
      (and (same-origin? request) (some? (get-in request [:headers "x-selection-byte-length"]))
           (= "application/octet-stream" (str/lower-case (get-in request [:headers "content-type"] ""))))))

(defn body-json
  "读取有大小上限的 JSON 请求，不将数据写入日志。"
  [request]
  (when-not (safe-request? request) (fail! :invalid "请求必须来自当前站点并使用 application/json"))
  (let [body (:body request)
        bytes (if body (.readNBytes ^java.io.InputStream body (inc max-body)) (byte-array 0))]
    (when (> (alength bytes) max-body) (fail! :too-large "请求超过 4 MB"))
    (let [decoder (doto (.newDecoder java.nio.charset.StandardCharsets/UTF_8)
                    (.onMalformedInput java.nio.charset.CodingErrorAction/REPORT)
                    (.onUnmappableCharacter java.nio.charset.CodingErrorAction/REPORT))
          decoded-raw (try (str (.decode decoder (java.nio.ByteBuffer/wrap bytes)))
                           (catch java.nio.charset.CharacterCodingException _
                             (fail! :invalid "请求必须是有效 UTF-8 编码")))
          decoded (reimport-source/strip-leading-bom decoded-raw)]
      (try
        (reimport-source/validate-json-text! decoded)
        (json/read-str decoded)
        (catch Exception _ (fail! :invalid "请求不是有效 JSON，或含重复字段、无效 Unicode、超范围数字或多余数据"))))))

(defn- kind!
  "检查 API 资源类型。"
  [request]
  (let [kind (get-in request [:path-params :kind])]
    (when-not (contains? #{"drawing" "library"} kind) (fail! :not-found "资源类型不存在"))
    kind))

(defn- asset-id!
  "检查 URL 中的资源标识。"
  [request]
  (let [id (get-in request [:path-params :id])]
    (when-not (and (string? id) (re-matches #"[A-Za-z0-9-]{1,80}" id)) (fail! :invalid "资源标识无效"))
    id))

(defn- version!
  "检查 URL 中的正整数版本。"
  [request]
  (let [version (some-> (get-in request [:path-params :version]) parse-long)]
    (when-not (and version (pos? version)) (fail! :invalid "版本号无效"))
    version))

(defn- message!
  "检查可选的版本说明。"
  [body default-message]
  (let [message (get body "message" default-message)]
    (when-not (and (string? message) (<= (count message) 200)) (fail! :invalid "版本说明无效"))
    message))

(defn- editor! [body]
  (let [editor (get body "editor")]
    (when-not (or (nil? editor) (and (string? editor) (<= (count editor) 100)))
      (fail! :invalid "修改人填写无效"))
    editor))

(defn- handle-error
  "将已知错误映射为状态码，其余错误不暴露实现细节。"
  [error]
  (let [code (if (instance? io.undertow.server.RequestTooBigException error) :too-large (:error/code (ex-data error)))
        status (case code :invalid 422 :too-large 413 :not-found 404 :conflict 409 :unavailable 503 500)]
    (json-response status {:error {:code (name (or code :internal))
                                   :message (if (instance? io.undertow.server.RequestTooBigException error)
                                              "请求超过服务大小上限；请拆分后重试。"
                                              (if code (ex-message error) "服务器处理失败"))}})))

(defn execute
  "执行请求函数并返回安全错误响应。"
  [f]
  (try (f) (catch Exception error (handle-error error))))

(defn preview-branch-edit
  "在内存预览明确的支路操作；不保存，不检查历史及跨页影响。"
  [request]
  (execute #(let [body (body-json request)]
              (when-not (and (map? body) (= #{"case" "operations"} (set (keys body))))
                (fail! :invalid "请求只能包含案例 case 和操作 operations"))
              (-> (json-response 200 (branch-edit/preview (get body "case") (get body "operations")))
                  (response/header "Cache-Control" "no-store")))))

(defn check-branch-candidate
  "只读检查显式支路候选模型并汇总已声明流量；不保存、不判定平衡或工程正确性。"
  [request]
  (execute #(let [body (body-json request)]
              (when-not (and (map? body) (= #{"case"} (set (keys body))))
                (fail! :invalid "请求只能包含候选案例 case"))
              (let [candidate (get body "case") checked (branch-topology/check-complete-candidate candidate)
                    result (cond-> (assoc checked :note "只按候选值汇总质量流量；未判定连接点平衡、组分守恒或工程正确性。")
                             (:candidate_contract_ok checked)
                             (assoc :junction_flow_summary (branch-topology/junction-flow-summary candidate)))]
                (-> (json-response 200 result)
                    (response/header "Cache-Control" "no-store"))))))

(defn branch-upgrade-preview
  "对指定历史图页生成只读升级报告；不返回模型、不创建版本。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) page-id (get-in request [:path-params :sheet-id])
                  _ (when-not (and (string? page-id) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" page-id))
                      (fail! :invalid "图页标识无效"))
                  saved (store/get-version db "drawing" id version)
                  snapshot (:snapshot saved)
                  pages (get-in snapshot ["drawing_book" "sheets"])
                  sheet (when pages (first (filter (fn [page] (= page-id (get page "id"))) pages)))
                  content (if pages (get sheet "snapshot") (when (= page-id "legacy") snapshot))]
              (when-not content (fail! :not-found "该版本没有指定图页"))
              (when-let [problem (contract/validate-snapshot "drawing" snapshot)]
                (fail! :invalid (str "保存版本不符合当前数据契约，无法预览：" problem)))
              (let [result (branch-topology/preview-upgrade (get content "case"))]
                (-> (json-response 200 {:drawing_id id :version version :head_version (:head_version saved)
                                        :sheet_id page-id :report (:report result)})
                    (response/header "Cache-Control" "no-store"))))))

(defn branch-book-upgrade-preview
  "只读检查已保存图册每页的旧模型；仅报告明确保存的共享绑定，不推断连接。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request)
                  saved (store/get-version db "drawing" id version)
                  snapshot (:snapshot saved)
                  _ (when-let [problem (contract/validate-snapshot "drawing" snapshot)]
                      (fail! :invalid (str "保存版本不符合当前数据契约，无法预览：" problem)))
                  sheets (or (get-in snapshot ["drawing_book" "sheets"])
                             [{"id" "legacy" "kind" "pfd" "title" "旧版单图" "snapshot" snapshot}])
                  bindings (get-in saved [:shared_model :page_models])
                  pages (mapv (fn [sheet]
                                (let [page-id (get sheet "id") content (get sheet "snapshot")
                                      decisions (get-in content ["pid" "items"] [])
                                      report (:report (branch-topology/preview-upgrade (get content "case")))]
                                  {:sheet_id page-id :title (get sheet "title") :kind (get sheet "kind")
                                   :model_id (get bindings page-id)
                                   :input_source_declared (boolean (get content "input_source"))
                                   :pid_candidate_count (count decisions)
                                   :pid_decision_count (count (filter (fn [item] (contains? #{"confirmed" "rejected"} (get item "status"))) decisions))
                                   :report report})) sheets)]
              (-> (json-response 200 {:drawing_id id :version version :head_version (:head_version saved)
                                      :binding_scope (if bindings "shared" "independent") :pages pages
                                      :note "仅检查保存的图页及明确共享绑定；不推断跨页连接，不迁移、不保存，也不证明工程正确性。"})
                  (response/header "Cache-Control" "no-store")))))

(defn replay-branch-draft [db request]
  (execute #(let [id (asset-id! request) version (version! request) body (body-json request)]
              (when-not (and (map? body) (= #{"page_id" "events"} (set (keys body))))
                (fail! :invalid "请求必须包含图页和草稿事件"))
              (-> (json-response 200 (store/replay-branch-preview db id version (get body "page_id") (get body "events")))
                  (response/header "Cache-Control" "no-store")))))

(defn create-branch-draft
  "保存只读基准上的支路操作记录，不创建正式图纸版本。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) body (body-json request)]
              (when-not (and (map? body) (= #{"page_id" "client_draft_id" "name" "events"} (set (keys body))))
                (fail! :invalid "请求必须包含图页、客户端草稿标识、名称和事件"))
              (-> (json-response 201 (store/create-branch-preview-record!
                                      db id version (get body "page_id") (get body "client_draft_id")
                                      (get body "name") (get body "events")))
                  (response/header "Cache-Control" "no-store")))))

(defn experimental-commit-branch [db request]
  (execute #(let [id (asset-id! request) draft-id (get-in request [:path-params :draft-id]) body (body-json request)]
              (when-not (and (map? body) (= #{"expected_version"} (set (keys body))))
                (fail! :invalid "请提供预期版本"))
              (json-response 201 (store/experimental-commit-branch-draft! db id draft-id (get body "expected_version"))))))

(defn experimental-save-branch-geometry [db request]
  (execute #(let [id (asset-id! request) body (body-json request)]
              (when-not (and (map? body) (= #{"expected_version" "snapshot" "message" "editor"} (set (keys body))))
                (fail! :invalid "支路图面保存请求无效"))
              (editor! body)
              (json-response 201 (store/experimental-save-branch-geometry! db id (get body "expected_version")
                                                                           (get body "snapshot") (message! body "支路图面调整"))))))

(defn branch-draft-stream-history [db request]
  (execute #(let [id (asset-id! request) draft-id (get-in request [:path-params :draft-id])]
              (when-not (and (string? draft-id)
                             (re-matches #"[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}" draft-id))
                (fail! :invalid "支路草稿标识无效"))
              (-> (json-response 200 (store/branch-preview-stream-history db id draft-id))
                  (response/header "Cache-Control" "no-store")))))

(defn branch-draft-impact [db request]
  (execute #(let [id (asset-id! request) draft-id (get-in request [:path-params :draft-id])]
              (when-not (and (string? draft-id)
                             (re-matches #"[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}" draft-id))
                (fail! :invalid "支路草稿标识无效"))
              (-> (json-response 200 (store/get-branch-preview-impact db id draft-id))
                  (response/header "Cache-Control" "no-store")))))

(defn branch-draft-application-preview [db request]
  (execute #(let [id (asset-id! request) draft-id (get-in request [:path-params :draft-id])]
              (when-not (and (string? draft-id)
                             (re-matches #"[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}" draft-id))
                (fail! :invalid "支路草稿标识无效"))
              (-> (json-response 200 (store/get-branch-application-preview db id draft-id))
                  (response/header "Cache-Control" "no-store")))))

(defn branch-draft-application-page-preview [db request]
  (execute #(let [id (asset-id! request) draft-id (get-in request [:path-params :draft-id])
                  page-id (get-in request [:path-params :page-id])]
              (when-not (and (string? draft-id)
                             (re-matches #"[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}" draft-id))
                (fail! :invalid "支路草稿标识无效"))
              (-> (json-response 200 (store/get-branch-application-page-preview db id draft-id page-id))
                  (response/header "Cache-Control" "no-store")))))

(defn list-branch-drafts [db request]
  (execute #(-> (json-response 200 {:items (store/list-branch-preview-records db (asset-id! request))})
                (response/header "Cache-Control" "no-store"))))

(defn get-branch-draft [db request]
  (execute #(let [id (asset-id! request) draft-id (get-in request [:path-params :draft-id])]
              (when-not (and (string? draft-id)
                             (re-matches #"[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}" draft-id))
                (fail! :invalid "支路草稿标识无效"))
              (let [record (store/get-branch-preview-record db id draft-id)
                    capabilities (set (str/split (or (:query-string request) "") #"&"))
                    supports-unit? (contains? capabilities "branch_unit_positions=1")
                    supports-fields? (contains? capabilities "branch_field_edits=1")
                    supports-boundary? (contains? capabilities "branch_boundary_edits=1")
                    supports-unit-edits? (contains? capabilities "branch_unit_edits=1")
                    supports-unit-removal? (contains? capabilities "branch_unit_removal=1")
                    supports-unit-ports? (contains? capabilities "branch_unit_ports=1")
                    supports-unit-design? (contains? capabilities "branch_unit_design=1")
                    supports-drawing-rules? (contains? capabilities "branch_drawing_rules=1")
                    supports-design-rule? (contains? capabilities "branch_equipment_design_rule=1")
                    needs-unit? (some (fn [event] (= "move-unit" (get event "kind"))) (:events record))
                    needs-fields? (some (fn [event] (some (fn [op] (= "change-object-label" (get op "action"))) (get event "operations"))) (:events record))
                    needs-boundary? (some (fn [event] (some (fn [op] (= "change-stream-boundary" (get op "action"))) (get event "operations"))) (:events record))
                    needs-unit-edits? (some (fn [event] (some (fn [op] (= "add-unit" (get op "action"))) (get event "operations"))) (:events record))
                    needs-unit-removal? (some (fn [event] (some (fn [op] (= "remove-unit" (get op "action"))) (get event "operations"))) (:events record))
                    needs-unit-ports? (some (fn [event] (some (fn [op] (contains? #{"add-unit-port" "change-unit-port" "remove-unit-port"} (get op "action"))) (get event "operations"))) (:events record))
                    needs-unit-design? (some (fn [event] (some (fn [op] (= "change-unit-design-condition" (get op "action"))) (get event "operations"))) (:events record))
                    needs-drawing-rules? (some (fn [event] (some (fn [op] (= "change-drawing-rule" (get op "action"))) (get event "operations"))) (:events record))
                    needs-design-rule? (some (fn [event] (some (fn [op] (and (= "change-drawing-rule" (get op "action")) (= "require_equipment_design_conditions" (get op "field")))) (get event "operations"))) (:events record))
                    visible (if (or (and needs-design-rule? (not supports-design-rule?)) (and needs-unit? (not supports-unit?)) (and needs-fields? (not supports-fields?))
                                    (and needs-boundary? (not supports-boundary?)) (and needs-unit-edits? (not supports-unit-edits?))
                                    (and needs-unit-removal? (not supports-unit-removal?)) (and needs-unit-ports? (not supports-unit-ports?))
                                    (and needs-unit-design? (not supports-unit-design?)) (and needs-drawing-rules? (not supports-drawing-rules?)))
                              (assoc record :replay_verified false
                                     :note "此草稿含当前客户端未声明支持的操作；仅可查看冻结记录，请更新页面。")
                              record)]
                (-> (json-response 200 visible)
                    (response/header "Cache-Control" "no-store"))))))

(defn model-migration-preview
  "按不可变版本只读比较全部案例与图页，不修改或合并数据。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request)
                  saved (store/get-version db "drawing" id version)]
              (when-let [problem (contract/validate-snapshot "drawing" (:snapshot saved))]
                (fail! :invalid (str "保存版本不符合当前数据契约，无法预览迁移：" problem)))
              (let [result (assoc (evidence/migration-preview (:snapshot saved))
                                  :drawing_id id :version version :head_version (:head_version saved))]
                (-> (json-response 200 result) (response/header "Cache-Control" "no-store"))))))

(defn model-migration-draft
  "仅验证用户显式分组与无损还原，不持久化草案或修改图纸。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request)
                  body (body-json request)]
              (when-not (and (map? body) (= #{"assignments"} (set (keys body))))
                (fail! :invalid "请求只能包含图页模型分组 assignments"))
              (let [saved (store/get-version db "drawing" id version)
                    snapshot (:snapshot saved)
                    draft (shared-model/build-draft snapshot (get body "assignments"))]
                (when-not (= snapshot (shared-model/restore-snapshot draft))
                  (fail! :invalid "迁移草案不能无损还原源图册"))
                (-> (json-response 200 {:drawing_id id :version version :head_version (:head_version saved)
                                        :roundtrip_verified true
                                        :models (mapv (fn [[model-id pages]]
                                                        {:model_id model-id
                                                         :page_ids (mapv (fn [page] (get-in page ["sheet" "id"])) pages)})
                                                      (sort-by key (group-by (fn [page] (get page "model_id")) (get draft "pages"))))
                                        :note "只读验证；草案未保存，模型身份仍须人工确认，未执行迁移。"})
                    (response/header "Cache-Control" "no-store"))))))

(defn create-model-migration-plan
  "保存基于最新版本的分组记录，不执行迁移。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) body (body-json request)]
              (when-not (and (map? body) (= #{"assignments"} (set (keys body))))
                (fail! :invalid "请求只能包含图页模型分组 assignments"))
              (-> (json-response 201 (store/create-model-migration-plan! db id version (get body "assignments")))
                  (response/header "Cache-Control" "no-store")))))

(defn list-model-migration-plans
  "读取分组记录；过期记录保留但不可视为当前验证。"
  [db request]
  (execute #(-> (json-response 200 {:items (store/list-model-migration-plans db (asset-id! request))})
                (response/header "Cache-Control" "no-store"))))

(defn- model-id! [request]
  (let [id (get-in request [:path-params :model-id])]
    (when-not (and (string? id) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" id))
      (fail! :invalid "模型标识无效"))
    id))

(defn- read-selection-prefix
  "解析长度受限的 UTF-8 字符串数组；不允许其他 JSON 值或尾随数据。"
  [bytes]
  (let [decoder (doto (.newDecoder java.nio.charset.StandardCharsets/UTF_8)
                  (.onMalformedInput java.nio.charset.CodingErrorAction/REPORT)
                  (.onUnmappableCharacter java.nio.charset.CodingErrorAction/REPORT))
        decoded (try (str (.decode decoder (java.nio.ByteBuffer/wrap bytes)))
                     (catch java.nio.charset.CharacterCodingException _ (fail! :invalid "所选变更必须是有效 UTF-8")))]
    (try
      (with-open [parser (.createParser (com.fasterxml.jackson.core.JsonFactory.) ^String decoded)]
        (when-not (= com.fasterxml.jackson.core.JsonToken/START_ARRAY (.nextToken parser))
          (throw (ex-info "选择必须是数组" {})))
        (loop [items []]
          (let [token (.nextToken parser)]
            (cond
              (= token com.fasterxml.jackson.core.JsonToken/END_ARRAY)
              (do (when (.nextToken parser) (throw (ex-info "存在多余数据" {}))) items)
              (= token com.fasterxml.jackson.core.JsonToken/VALUE_STRING)
              (if (< (count items) 20000) (recur (conj items (.getText parser)))
                  (throw (ex-info "选择过多" {})))
              :else (throw (ex-info "选择必须是字符串数组" {}))))))
      (catch Exception _ (fail! :invalid "所选变更必须是单个字符串数组，最多 20000 项")))))

(defn- read-reimport-payload
  "读取原始文件与可选选择列表；精确文件摘要独立于选择数据。"
  [request]
  (when-not (safe-reimport-request? request) (fail! :invalid "请求必须来自当前站点并使用受支持的文件格式"))
  (let [limit (* 2 1024 1024)
        prefix-text (get-in request [:headers "x-selection-byte-length"])
        prefix-length (when (and (string? prefix-text) (re-matches #"[0-9]{1,7}" prefix-text)) (parse-long prefix-text))
        _ (when (and (some? prefix-text) (not (and prefix-length (<= 2 prefix-length (* 4 1024 1024)))))
            (fail! :invalid "所选变更长度无效"))
        selection-header (get-in request [:headers "x-structural-selection"])
        _ (when (and (some? prefix-text) (some? selection-header)) (fail! :invalid "不能同时使用两种选择格式"))
        _ (when (and selection-header (> (count selection-header) 4096)) (fail! :too-large "所选结构项过多"))
        body (:body request) full-limit (+ limit (or prefix-length 0))
        full-bytes (if body (.readNBytes ^java.io.InputStream body (inc full-limit)) (byte-array 0))
        _ (when (> (alength full-bytes) full-limit) (fail! :too-large "结果文件超过 2 MB"))
        _ (when (< (alength full-bytes) (or prefix-length 0)) (fail! :invalid "所选变更数据不完整"))
        selection (if prefix-length
                    (read-selection-prefix (java.util.Arrays/copyOfRange full-bytes (int 0) (int prefix-length)))
                    (when (some? selection-header)
                      (if (str/blank? selection-header) [] (str/split selection-header #"," -1))))
        _ (when (and selection (> (count selection) (if prefix-length 20000 20)))
            (fail! :invalid "选择超过当前传输格式上限"))
        source (java.util.Arrays/copyOfRange full-bytes (int (or prefix-length 0)) (int (alength full-bytes)))
        parsed (reimport-source/parse-source source) sha (:sha256 parsed)
        expected-sha (get-in request [:headers "x-source-sha256"])]
    (when (or (and (some? selection) (nil? expected-sha)) (and expected-sha (not= sha expected-sha)))
      (fail! :conflict "源文件摘要已变化，请从第一页重新核对"))
    {:bytes (:bytes parsed) :incoming (:model parsed) :sha sha :expected-sha expected-sha :selection selection}))

(defn preview-reimport-file
  "只读解析准确源字节并比对指定共享模型；不创建导入计划或修改版本。"
  [db request]
  (execute
   #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
          payload (read-reimport-payload request)
          bytes (:bytes payload) incoming (:incoming payload) sha (:sha payload) selection (:selection payload)
          shared (store/get-shared-model-revision db id version)
          old (get-in shared [:draft "models" model-id])
          _ (when-not old (fail! :not-found "共享模型不存在"))
          process (dissoc incoming "drawing_rules" "engineering_basis")
          offset-text (get-in request [:headers "x-difference-offset"] "0")
          offset (when (and (string? offset-text) (re-matches #"[0-9]{1,10}" offset-text)) (parse-long offset-text))
          _ (when-not (and (some? offset) (<= 0 offset 2147483647)) (fail! :invalid "差异分页位置无效"))
          op-offset-text (get-in request [:headers "x-operation-offset"] "0")
          op-offset (when (and (string? op-offset-text) (re-matches #"[0-9]{1,10}" op-offset-text)) (parse-long op-offset-text))
          _ (when-not (and (some? op-offset) (<= 0 op-offset 2147483647)) (fail! :invalid "变更分页位置无效"))
          audit-offset-text (get-in request [:headers "x-audit-offset"] "0")
          audit-offset (when (and (string? audit-offset-text) (re-matches #"[0-9]{1,10}" audit-offset-text)) (parse-long audit-offset-text))
          _ (when-not (and (some? audit-offset) (<= 0 audit-offset 2147483647)) (fail! :invalid "审计分页位置无效"))
          remaining-offset-text (get-in request [:headers "x-unrepresented-offset"] "0")
          remaining-offset (when (and (string? remaining-offset-text) (re-matches #"[0-9]{1,10}" remaining-offset-text)) (parse-long remaining-offset-text))
          _ (when-not (and (some? remaining-offset) (<= 0 remaining-offset 2147483647)) (fail! :invalid "未支持差异分页位置无效"))
          _ (when (and (or (pos? offset) (pos? op-offset) (pos? audit-offset) (pos? remaining-offset)) (nil? (:expected-sha payload)))
              (fail! :conflict "源文件摘要已变化，请从第一页重新核对"))
          differences (evidence/process-differences-page old process offset 20)
          changed? (:any_difference differences)
          comparable? (and (= (get old "case_id") (get process "case_id"))
                           (= (get-in old ["provenance" "origin"]) (get-in process ["provenance" "origin"])))
          structure (when comparable? (reimport-plan/structural-plan old process))
          operations (:operations structure)
          remaining-first (when structure (reimport-plan/unrepresented-differences old process structure))
          remaining-page (when structure (if (zero? remaining-offset) remaining-first
                                          (reimport-plan/unrepresented-differences old process structure remaining-offset)))
          _ (when (and selection (nil? structure)) (fail! :invalid "结构对照不可用"))
          op-page (vec (take 20 (drop op-offset operations)))
          visible-keys (set (map :key op-page))
          selected-keys (set selection)
          history-ops (filter (fn [op] (or (contains? visible-keys (:key op)) (contains? selected-keys (:key op)))) operations)
          history (when structure (store/shared-reimport-historical-identities db id model-id history-ops (get old "case_id") (get-in old ["provenance" "origin"])))
          selection-preview (when selection (reimport-plan/preview-selected-structure old process selection))
          selection-check (when selection-preview (dissoc selection-preview :candidate))
          book-candidate (when (seq selection) (reimport-draft/preview-book (:draft shared) model-id process selection sha))
          candidate-model (get-in book-candidate [:draft "models" model-id])
          candidate-json (when (:available book-candidate) (json/write-str (shared-model/restore-snapshot (:draft book-candidate))))
          remaining-snapshot (when candidate-model (evidence/process-differences-page candidate-model process 0 20000))
          book-preview (when book-candidate
                         (cond-> (select-keys book-candidate [:available :blockers :provenance_prepared :large_original_count])
                           candidate-json (assoc :snapshot_size_bytes (alength (.getBytes ^String candidate-json java.nio.charset.StandardCharsets/UTF_8))
                                                 :snapshot_limit_bytes limits/max-serialized-snapshot-bytes
                                                 :snapshot_size_ok (limits/preview-snapshot-fits? candidate-json))
                           remaining-snapshot (assoc :remaining_total (count (:items remaining-snapshot))
                                                     :remaining_truncated (:truncated remaining-snapshot))))
          audit (when (seq selection) (reimport-audit/preview-audit old process sha selection))
          affected (filter (fn [page] (= model-id (get page "model_id"))) (get-in shared [:draft "pages"]))
          selected-impacts (when selection
                             (mapv (fn [page impact]
                                     (assoc impact :binding_check (reimport-plan/page-binding-check (:candidate selection-preview) page)))
                                   affected (reimport-plan/selected-page-impacts old structure affected selection)))]
      (-> (json-response 200 {:drawing_id id :version version :head_version (:head_version shared)
                              :model_id model-id :file_sha256 sha :file_size_bytes (alength bytes)
                              :page_local_fields_not_compared (filterv (fn [field] (contains? incoming field)) ["drawing_rules" "engineering_basis"])
                              :case_id_matches (= (get old "case_id") (get process "case_id"))
                              :structural_plan (when structure
                                                 {:total (count operations)
                                                  :items (mapv (fn [op] (select-keys op [:key :kind :unit_id :port_id :component_id :stream_id :side :field :before :after :before_present :after_present :protected :previous_origin :source_index :source_path :depends_on])) op-page)
                                                  :offset op-offset
                                                  :next_offset (when (< (+ op-offset 20) (count operations)) (+ op-offset 20))
                                                  :truncated (< (+ op-offset 20) (count operations))
                                                  :case_insensitive_identity_conflicts (:case_insensitive_identity_conflicts structure)
                                                  :unrepresented_differences (assoc remaining-page :exceeds_preview_limit (:truncated remaining-first))
                                                  :historical_identity history
                                                  :unverified (:unverified structure)})
                              :differences differences
                              :selection_check selection-check
                              :book_preview book-preview
                              :audit_preview (when audit {:total (:selected_count audit) :offset audit-offset
                                                          :items (mapv (fn [item] (select-keys item [:key :source_path :source_present :before_present :after_present :before_json :after_json])) (take 20 (drop audit-offset (:changes audit))))
                                                          :next_offset (when (< (+ audit-offset 20) (:selected_count audit)) (+ audit-offset 20))
                                                          :truncated (< (+ audit-offset 20) (:selected_count audit)) :note (:note audit)})
                              :selected_page_impacts selected-impacts
                              :affected_pages (mapv (fn [page]
                                                      {:sheet_id (get-in page ["sheet" "id"])
                                                       :decisions_needing_review (if changed?
                                                                                   (count (filter (fn [item] (contains? #{"confirmed" "rejected"} (get item "status")))
                                                                                                  (get-in page ["content" "pid" "items"]))) 0)}) affected)
                              :note "只读核对；仅支持约定 JSON。尚未创建版本，保存须重新验证并明确确认。"})
          (response/header "Cache-Control" "no-store")))))

(defn commit-reimport
  "要求明确确认并重新解析源文件；事务内重新校验并保存。"
  [db request]
  (execute
   #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
          _ (when-not (= "apply" (get-in request [:headers "x-reimport-confirm"]))
              (fail! :invalid "必须明确确认所选重导入变更"))
          payload (read-reimport-payload request) selection (:selection payload)]
      (when-not (seq selection) (fail! :invalid "请先选择要确认的变更"))
      (-> (json-response 201 (store/commit-reimport! db id version model-id (:bytes payload) selection (:expected-sha payload)))
          (response/header "Cache-Control" "no-store")))))

(defn reimport-evidence-page
  "按版本分页读取已保存的完整重导入差异；不返回原始文件字节。"
  [db request]
  (execute
   #(let [id (asset-id! request) version (version! request)
          offset-text (get-in request [:path-params :offset])
          offset (when (and (string? offset-text) (re-matches #"[0-9]{1,10}" offset-text)) (parse-long offset-text))
          _ (when-not (and (some? offset) (<= 0 offset 2147483647)) (fail! :invalid "证据分页位置无效"))
          data (store/get-reimport-evidence db id version) changes (:changes data)
          items (vec (take 20 (drop offset changes))) next-offset (when (< (+ offset 20) (count changes)) (+ offset 20))]
      (-> (json-response 200 (assoc (select-keys data [:drawing_id :version :base_version :model_id :source_sha256 :source_size_bytes :created_at])
                                    :total (count changes) :items items :offset offset :next_offset next-offset
                                    :exclusions_recorded (some? (:exclusions data))
                                    :exclusions_total (when (some? (:exclusions data)) (count (:exclusions data)))
                                    :note "该记录保存准确输入与所选变更；不证明来源真实性或构成工程签署。"))
          (response/header "Cache-Control" "no-store")))))

(defn reimport-exclusions-page
  "分页读取保存模型与源的工艺差异；旧记录可能没有这份快照。"
  [db request]
  (execute
   #(let [id (asset-id! request) version (version! request)
          offset-text (get-in request [:path-params :offset])
          offset (when (and (string? offset-text) (re-matches #"[0-9]{1,10}" offset-text)) (parse-long offset-text))
          _ (when-not (and (some? offset) (<= 0 offset 2147483647)) (fail! :invalid "未采用差异分页位置无效"))
          data (store/get-reimport-evidence db id version) exclusions (:exclusions data)
          items (vec (take 20 (drop offset exclusions))) next-offset (when (< (+ offset 20) (count exclusions)) (+ offset 20))]
      (-> (json-response 200 {:drawing_id id :version version :source_sha256 (:source_sha256 data)
                              :recorded (some? exclusions) :total (when (some? exclusions) (count exclusions))
                              :items items :offset offset :next_offset next-offset
                              :note "保存后的工艺模型与源文件的差异；包含未采用的源值及系统生成的来源记录。图页独立字段不在比较范围。"})
          (response/header "Cache-Control" "no-store")))))

(defn reimport-source-download
  "按版本下载已校验摘要的准确源文件。"
  [db request]
  (execute
   #(let [id (asset-id! request) version (version! request)
          data (store/get-reimport-evidence db id version)]
      (-> (response/response (java.io.ByteArrayInputStream. ^bytes (:source_bytes data)))
          (response/content-type "application/json; charset=utf-8")
          (response/header "Content-Disposition" (str "attachment; filename=\"reimport-v" version ".json\""))
          (response/header "X-Content-Type-Options" "nosniff")
          (response/header "Cache-Control" "no-store")))))

(defn archive-input-source
  "仅对已保存图页接收原始 JSON 字节并追加来源证据。"
  [db request]
  (execute
   #(let [id (asset-id! request) version (version! request) page-id (get-in request [:path-params :page-id])
          _ (when-not (and (same-origin? request)
                           (= "application/octet-stream" (str/lower-case (get-in request [:headers "content-type"] ""))))
              (fail! :invalid "输入文件须来自当前站点并使用二进制请求"))
          body (:body request) bytes (if body (.readNBytes ^java.io.InputStream body (inc (* 2 1024 1024))) (byte-array 0))
          _ (when (> (alength bytes) (* 2 1024 1024)) (fail! :too-large "输入文件超过 2 MB"))
          saved (store/archive-input-source! db id version page-id bytes)]
      (-> (json-response 200 (assoc saved :note "摘要与图页登记一致；不证明导入映射、来源真实性或工程审核。"))
          (response/header "Cache-Control" "no-store")))))

(defn input-source-evidence
  "读取指定版本图页的归档元数据。"
  [db request]
  (execute
   #(let [data (store/get-input-source-evidence db (asset-id! request) (version! request) (get-in request [:path-params :page-id]))]
      (-> (json-response 200 (assoc (dissoc data :source_bytes) :note "摘要与图页登记一致；不证明导入映射、来源真实性或工程审核。"))
          (response/header "Cache-Control" "no-store")))))

(defn input-source-download
  "重新核对摘要后下载原始字节。"
  [db request]
  (execute
   #(let [version (version! request)
          data (store/get-input-source-evidence db (asset-id! request) version (get-in request [:path-params :page-id]))]
      (-> (response/response (java.io.ByteArrayInputStream. ^bytes (:source_bytes data)))
          (response/content-type "application/json; charset=utf-8")
          (response/header "Content-Disposition" (str "attachment; filename=\"input-v" version ".json\""))
          (response/header "X-Content-Type-Options" "nosniff")
          (response/header "Cache-Control" "no-store")))))

(defn archive-t101-overlay
  "归档已保存图页声明的映射 JSON 原始字节。"
  [db request]
  (execute
   #(let [id (asset-id! request) version (version! request) page-id (get-in request [:path-params :page-id])
          digest (get-in request [:path-params :digest])
          _ (when-not (and (same-origin? request)
                           (= "application/octet-stream" (str/lower-case (get-in request [:headers "content-type"] ""))))
              (fail! :invalid "映射文件须来自当前站点并使用二进制请求"))
          body (:body request) bytes (if body (.readNBytes ^java.io.InputStream body (inc (* 2 1024 1024))) (byte-array 0))
          _ (when (> (alength bytes) (* 2 1024 1024)) (fail! :too-large "映射文件超过 2 MB"))
          saved (store/archive-t101-overlay! db id version page-id digest bytes)]
      (-> (json-response 200 (assoc saved :note "摘要与版本的物流编号来源一致；不证明当前工况或工程适用性。"))
          (response/header "Cache-Control" "no-store")))))

(defn t101-overlay-evidence
  "读取特定图纸版本的映射归档元数据。"
  [db request]
  (execute
   #(let [data (store/get-t101-overlay-evidence db (asset-id! request) (version! request)
                                                (get-in request [:path-params :page-id]) (get-in request [:path-params :digest]))]
      (-> (json-response 200 (assoc (dissoc data :source_bytes) :note "摘要与版本的物流编号来源一致；不证明当前工况或工程适用性。"))
          (response/header "Cache-Control" "no-store")))))

(defn t101-overlay-download
  "重新核对版本和摘要后下载映射文件原始字节。"
  [db request]
  (execute
   #(let [version (version! request)
          data (store/get-t101-overlay-evidence db (asset-id! request) version
                                                 (get-in request [:path-params :page-id]) (get-in request [:path-params :digest]))]
      (-> (response/response (java.io.ByteArrayInputStream. ^bytes (:source_bytes data)))
          (response/content-type "application/json; charset=utf-8")
          (response/header "Content-Disposition" (str "attachment; filename=\"t101-overlay-v" version ".json\""))
          (response/header "X-Content-Type-Options" "nosniff")
          (response/header "Cache-Control" "no-store")))))

(defn commit-model-migration
  "显式提交已保存分组；事务创建新版本并保留旧版本。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) body (body-json request)
                  plan-id (get body "plan_id")]
              (when-not (and (map? body) (= #{"plan_id"} (set (keys body)))
                             (string? plan-id) (re-matches #"[A-Za-z0-9-]{1,80}" plan-id))
                (fail! :invalid "分组记录标识无效"))
              (-> (json-response 201 (store/commit-model-migration! db id version plan-id))
                  (response/header "Cache-Control" "no-store")))))

(defn preview-shared-model-update
  "只读计算模型变更、图页与 P&ID 复核影响。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (body-json request)]
              (when-not (and (map? body) (contains? #{#{"model"} #{"model" "journal"} #{"model" "page_id"} #{"model" "journal" "page_id"}} (set (keys body)))
                             (or (not (contains? body "journal")) (vector? (get body "journal")))
                             (or (not (contains? body "page_id"))
                                 (and (string? (get body "page_id")) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" (get body "page_id")))))
                (fail! :invalid "请求只能包含模型数据和可选修改记录"))
              (let [model (get body "model")
                    result (store/prepare-shared-model-update db id version model-id model (get body "journal") (get body "page_id"))
                    shared (:shared result) old (get-in shared [:draft "models" model-id])]
                (-> (json-response 200 {:drawing_id id :version version :head_version (:head_version shared)
                                        :model_id model-id :differences (evidence/process-differences old model)
                                        :affected_pages (:affected_pages result)
                                        :note "只读预览；保存会创建新版本并将受影响的已决定 P&ID 候选退回待复核。"})
                    (response/header "Cache-Control" "no-store"))))))

(defn apply-shared-model-update
  "重新校验并原子保存全部关联图页，不采纳结构变更。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (body-json request)]
              (when-not (and (map? body) (contains? #{#{"model"} #{"model" "journal"} #{"model" "page_id"} #{"model" "journal" "page_id"}} (set (keys body)))
                             (or (not (contains? body "journal")) (vector? (get body "journal")))
                             (or (not (contains? body "page_id"))
                                 (and (string? (get body "page_id")) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" (get body "page_id")))))
                (fail! :invalid "请求只能包含模型数据和可选修改记录"))
              (-> (json-response 201 (store/update-shared-model! db id version model-id (get body "model") (get body "journal") (get body "page_id")))
                  (response/header "Cache-Control" "no-store")))))

(defn add-shared-page
  "以显式来源图页创建关联模型的新图页。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) body (body-json request)]
              (when-not (and (map? body) (= #{"source_page_id" "page_id" "kind"} (set (keys body))))
                (fail! :invalid "请求只能包含来源图页、新图页标识及图种"))
              (-> (json-response 201 (store/add-shared-page! db id version (get body "source_page_id") (get body "page_id") (get body "kind") (= "branch_model=1" (:query-string request))))
                  (response/header "Cache-Control" "no-store")))))
(defn remove-shared-page
  "显式移除没有 P&ID 候选且不是模型最后引用的共享图页。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) body (body-json request)]
              (when-not (and (map? body) (= #{"page_id"} (set (keys body))))
                (fail! :invalid "请求只能包含要删除的图页标识"))
              (-> (json-response 201 (store/remove-shared-page! db id version (get body "page_id") (= "branch_model=1" (:query-string request))))
                  (response/header "Cache-Control" "no-store")))))
(defn- reconnect-body! [request]
  (let [body (body-json request)]
    (when-not (and (map? body) (contains? #{#{"model"} #{"model" "journal"} #{"model" "page_id"} #{"model" "journal" "page_id"}} (set (keys body)))
                   (or (not (contains? body "journal")) (vector? (get body "journal")))
                   (or (not (contains? body "page_id"))
                       (and (string? (get body "page_id")) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" (get body "page_id")))))
      (fail! :invalid "请求只能包含模型数据和可选修改记录"))
    body))

(defn preview-shared-unit-addition
  "只读预览明确设备新增及跨页影响。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (reconnect-body! request) model (get body "model")
                  result (store/prepare-shared-unit-addition db id version model-id model (get body "journal") (get body "page_id"))
                  shared (:shared result) old (get-in shared [:draft "models" model-id])]
              (-> (json-response 200 {:drawing_id id :version version :head_version (:head_version shared)
                                      :model_id model-id :unit_id (:unit_id result)
                                      :differences (evidence/process-differences old model) :affected_pages (:affected_pages result)
                                      :note "只读预览；新增设备不会自动连接物流。各页初始位置由布局生成，须核对图例、端口、位置及候选。"})
                  (response/header "Cache-Control" "no-store")))))

(defn apply-shared-unit-addition
  "明确确认后，重新校验并原子新增一台共享模型设备。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (reconnect-body! request)]
              (-> (json-response 201 (store/add-shared-unit! db id version model-id (get body "model") (get body "journal") (get body "page_id")))
                  (response/header "Cache-Control" "no-store")))))
(defn preview-shared-unit-removal
  "只读预览未连接设备删除、图页位置及候选影响。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (reconnect-body! request) model (get body "model")
                  result (store/prepare-shared-unit-removal db id version model-id model (get body "journal") (get body "page_id"))
                  shared (:shared result) old (get-in shared [:draft "models" model-id])]
              (-> (json-response 200 {:drawing_id id :version version :head_version (:head_version shared)
                                      :model_id model-id :removed_unit_id (:unit_id result)
                                      :differences (evidence/process-differences old model) :affected_pages (:affected_pages result)
                                      :note "只读预览；仅可删除未连接设备。所列设备位置会从关联页移除，已决定候选退回待复核，旧版本保留。"})
                  (response/header "Cache-Control" "no-store")))))

(defn apply-shared-unit-removal
  "明确确认后，重新校验并原子删除一台未连接设备。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (reconnect-body! request)]
              (-> (json-response 201 (store/remove-shared-unit! db id version model-id (get body "model") (get body "journal") (get body "page_id")))
                  (response/header "Cache-Control" "no-store")))))
(defn- port-change-body! [request]
  (let [body (body-json request)]
    (when-not (and (map? body)
                   (contains? #{#{"model" "operation"} #{"model" "operation" "journal"}
                                #{"model" "operation" "page_id"} #{"model" "operation" "journal" "page_id"}} (set (keys body)))
                   (contains? #{"add" "remove"} (get body "operation"))
                   (or (not (contains? body "journal")) (vector? (get body "journal")))
                   (or (not (contains? body "page_id"))
                       (and (string? (get body "page_id")) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" (get body "page_id")))))
      (fail! :invalid "请求只能包含端口操作、模型和可选修改记录"))
    body))

(defn preview-shared-port-change
  "只读预览一个端口增删及跨页影响。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (port-change-body! request) model (get body "model") operation (get body "operation")
                  result (store/prepare-shared-port-change db id version model-id model (get body "journal") (get body "page_id") operation)
                  shared (:shared result) old (get-in shared [:draft "models" model-id])]
              (-> (json-response 200 {:drawing_id id :version version :head_version (:head_version shared)
                                      :model_id model-id :unit_id (:unit_id result) :port_id (:port_id result) :operation operation
                                      :differences (evidence/process-differences old model) :affected_pages (:affected_pages result)
                                      :note "只读预览；新增端口不自动连接物流，已连接端口不能删除。须逐页核对符号、端口及候选。"})
                  (response/header "Cache-Control" "no-store")))))

(defn apply-shared-port-change
  "明确确认后，重新校验并原子增删一个端口。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (port-change-body! request)]
              (-> (json-response 201 (store/change-shared-port! db id version model-id (get body "model") (get body "journal")
                                                                  (get body "page_id") (get body "operation")))
                  (response/header "Cache-Control" "no-store")))))
(defn preview-shared-stream-change
  "只读预览一条物流增删及跨页影响。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (port-change-body! request) model (get body "model") operation (get body "operation")
                  result (store/prepare-shared-stream-change db id version model-id model (get body "journal") (get body "page_id") operation)
                  shared (:shared result) old (get-in shared [:draft "models" model-id])]
              (-> (json-response 200 {:drawing_id id :version version :head_version (:head_version shared)
                                      :model_id model-id :stream_change_id (:stream_id result) :operation operation
                                      :differences (evidence/process-differences old model) :affected_pages (:affected_pages result)
                                      :note "只读预览；物流端点须明确，已有 P&ID 候选的物流不能删除。删除会移除所列折点、界外位置和标注偏移。"})
                  (response/header "Cache-Control" "no-store")))))

(defn apply-shared-stream-change
  "明确确认后，重新校验并原子增删一条物流。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (port-change-body! request)]
              (-> (json-response 201 (store/change-shared-stream! db id version model-id (get body "model") (get body "journal")
                                                                    (get body "page_id") (get body "operation")))
                  (response/header "Cache-Control" "no-store")))))
(defn preview-shared-port-geometry
  "只读预览一个端口图面方位及跨页影响。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (reconnect-body! request) model (get body "model")
                  result (store/prepare-shared-port-geometry db id version model-id model (get body "journal") (get body "page_id"))
                  shared (:shared result) old (get-in shared [:draft "models" model-id])]
              (-> (json-response 200 {:drawing_id id :version version :head_version (:head_version shared)
                                      :model_id model-id :geometry_unit_id (:unit_id result) :geometry_port_id (:port_id result)
                                      :differences (evidence/process-differences old model) :affected_pages (:affected_pages result)
                                      :note "只读预览；关联物流的所列旧折点会重置，须逐页核对图例、端口、走线和候选。"})
                  (response/header "Cache-Control" "no-store")))))

(defn apply-shared-port-geometry
  "明确确认后，重新校验并原子保存端口图面方位。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (reconnect-body! request)]
              (-> (json-response 201 (store/change-shared-port-geometry! db id version model-id (get body "model") (get body "journal") (get body "page_id")))
                  (response/header "Cache-Control" "no-store")))))
(defn preview-shared-unit-type
  "只读预览一台设备类型及跨页影响。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (reconnect-body! request) model (get body "model")
                  result (store/prepare-shared-unit-type db id version model-id model (get body "journal") (get body "page_id"))
                  shared (:shared result) old (get-in shared [:draft "models" model-id])]
              (-> (json-response 200 {:drawing_id id :version version :head_version (:head_version shared)
                                      :model_id model-id :type_unit_id (:unit_id result)
                                      :differences (evidence/process-differences old model) :affected_pages (:affected_pages result)
                                      :note "只读预览；旧图例锚点及关联物流的所列旧折点会清除，须逐页核对设备类型、图例、端口、走线和候选。"})
                  (response/header "Cache-Control" "no-store")))))

(defn apply-shared-unit-type
  "明确确认后，重新校验并原子保存设备类型。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (reconnect-body! request)]
              (-> (json-response 201 (store/change-shared-unit-type! db id version model-id (get body "model") (get body "journal") (get body "page_id")))
                  (response/header "Cache-Control" "no-store")))))
(defn preview-shared-reconnection
  "只读预览单条物流重连的工艺、折点和候选影响。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (reconnect-body! request) model (get body "model")
                  result (store/prepare-shared-reconnection db id version model-id model (get body "journal") (get body "page_id"))
                  shared (:shared result) old (get-in shared [:draft "models" model-id])]
              (-> (json-response 200 {:drawing_id id :version version :head_version (:head_version shared)
                                      :model_id model-id :stream_id (:stream_id result)
                                      :differences (evidence/process-differences old model) :affected_pages (:affected_pages result)
                                      :note "只读预览；保存会重置所列旧折点并使已决定的 P&ID 候选退回待复核，候选位置和新走线须逐页核对。"})
                  (response/header "Cache-Control" "no-store")))))

(defn apply-shared-reconnection
  "明确确认后，重新校验并原子保存一条物流的跨页重连。"
  [db request]
  (execute #(let [id (asset-id! request) version (version! request) model-id (model-id! request)
                  body (reconnect-body! request)]
              (-> (json-response 201 (store/reconnect-shared-model! db id version model-id (get body "model") (get body "journal") (get body "page_id")))
                  (response/header "Cache-Control" "no-store")))))
(defn validate-drawing-book
  "校验独立图册或带显式分组的共享图册；不保存任何数据。"
  [request]
  (execute #(let [body (body-json request) book (get body "book") format (get body "format")
                  v1? (and (map? body) (= #{"format" "book"} (set (keys body))) (= "aspen-drawing-book/v1" format))
                  v2? (and (map? body) (= #{"format" "book" "page_models"} (set (keys body))) (= "aspen-drawing-book/v2" format))
                  v3? (and (map? body) (= #{"format" "book" "page_models"} (set (keys body)))
                           (= "aspen-drawing-book/v3" format) (= "branch_model=1" (:query-string request)))
                  active (first (filter (fn [sheet] (= (get sheet "id") (get book "active_id"))) (get book "sheets")))
                  snapshot (when (map? (get active "snapshot")) (assoc (get active "snapshot") "drawing_book" book))]
              (when-not (and (or v1? v2? v3?) snapshot
                             (nil? (if v3?
                                     (contract/validate-branch-preview-snapshot snapshot
                                       (fn [model] (true? (:candidate_contract_ok (branch-topology/check-complete-candidate model))))
                                       branch-layout-check/check)
                                     (contract/validate-snapshot "drawing" snapshot))))
                (fail! :invalid "图册格式、图页或工艺数据无效"))
              (when (and v3? (some (fn [content] (some? (get content "pid")))
                                   (cons snapshot (map (fn [sheet] (get sheet "snapshot")) (get book "sheets")))))
                (fail! :invalid "支路图册中的 P&ID 依赖原图纸版本历史，暂不能导入为新图纸"))
              (when (and v3? (not (store/branch-snapshot? snapshot)))
                (fail! :invalid "支路图册格式与内容不一致"))
              (when (or v2? (and v3? (some? (get body "page_models"))))
                (let [draft (shared-model/build-draft snapshot (get body "page_models"))]
                  (when-not (= snapshot (shared-model/restore-snapshot draft))
                    (fail! :invalid "共享图册分组无法无损还原"))))
              (json-response 200 {:format format :book book :page_models (when (or v2? v3?) (get body "page_models"))}))))

(defn list-assets
  "列出图纸或图例库。"
  [db request]
  (execute #(json-response 200 {:items (store/list-assets db (kind! request))})))

(defn- initial-source-request [request]
  (let [content-type (str/lower-case (get-in request [:headers "content-type"] ""))]
    (when (= content-type "application/octet-stream")
      (when-not (same-origin? request) (fail! :invalid "请求必须来自当前站点"))
      (let [length (some-> (get-in request [:headers "x-drawing-metadata-length"]) parse-long)
            limit (+ max-body (* 2 1024 1024))]
        (when-not (and length (pos? length) (<= length max-body))
          (fail! :invalid "图纸元数据长度无效"))
        (let [raw (if-let [stream (:body request)] (.readNBytes ^java.io.InputStream stream (inc limit)) (byte-array 0))]
          (when (> (alength raw) limit) (fail! :too-large "图纸及输入文件超过大小上限"))
          (when (or (<= (alength raw) length) (> (- (alength raw) length) (* 2 1024 1024)))
            (fail! :invalid "输入文件长度无效"))
          (let [metadata (java.util.Arrays/copyOfRange raw 0 (int length))
                bytes (java.util.Arrays/copyOfRange raw (int length) (alength raw))
                body (body-json (-> request
                                    (assoc :body (java.io.ByteArrayInputStream. metadata))
                                    (assoc-in [:headers "content-type"] "application/json")))]
            {:body body :bytes bytes}))))))

(defn create-asset
  "创建第一版；默认图例库使用固定标识，图纸使用随机标识。"
  [db request]
  (execute #(let [kind (kind! request) initial (initial-source-request request)
                  body (if initial (:body initial) (body-json request))
                  client-id (when initial (get body "client_drawing_id"))
                  _ (when (and client-id (not (and (= kind "drawing") (string? client-id)
                                                    (re-matches #"[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}" client-id))))
                      (fail! :invalid "首次保存标识无效"))
                  id (if (= kind "library") "default" (or client-id (str (java.util.UUID/randomUUID))))
                  name (get body "name") message (message! body "初始版本")
                  editor (editor! body) assignments (get body "shared_assignments")
                  source (when initial {:pages (get body "input_source_pages") :bytes (:bytes initial)})]
              (when (and (contains? body "shared_assignments") (not (map? assignments)))
                (fail! :invalid "共享分组无效"))
              (when (and (not initial) (contains? body "input_source_pages"))
                (fail! :invalid "缺少输入文件字节"))
              (json-response 201
                             (try (store/create-asset! db kind id name (get body "snapshot") message editor assignments source
                                                       (= "branch_model=1" (:query-string request)) (get body "session_id"))
                                  (catch clojure.lang.ExceptionInfo error
                                    (if (and client-id (= :conflict (:error/code (ex-data error)))
                                             (= (or (get body "session_id") id)
                                                (:session_id (repo/find-asset (:datasource db) {:kind kind :id id}))))
                                      (store/retry-initial-source-save db id name (get body "snapshot") message editor assignments source)
                                      (throw error))))))))

(defn read-version
  "读取最新或指定版本的完整快照。"
  [db request]
  (execute #(let [kind (kind! request) id (asset-id! request)
                  version (when (get-in request [:path-params :version]) (version! request))
                  saved (store/get-version db kind id version)]
              (when (and (= kind "drawing") (store/unsupported-model-version? (:snapshot saved)))
                (fail! :conflict "此图纸使用当前工作台不支持的工艺模型版本，请更新工作台"))
              (when (and (= kind "drawing") (store/branch-snapshot? (:snapshot saved))
                         (not= "branch_model=1" (:query-string request)))
                (fail! :conflict "此图纸包含支路连接点，当前客户端不支持；请更新工作台"))
              (json-response 200 saved))))

(defn list-versions
  "列出版本历史。"
  [db request]
  (execute #(json-response 200 {:items (store/list-versions db (kind! request) (asset-id! request))})))

(defn save-version
  "用乐观并发控制保存新版本。"
  [db request]
  (execute #(let [kind (kind! request) id (asset-id! request) body (body-json request)]
              (json-response 201 (store/save-version! db kind id (get body "expected_version")
                                                      (get body "snapshot") (message! body "保存版本") nil (editor! body))))))

(defn restore-version
  "以历史版本内容创建新版本，不覆盖历史。"
  [db request]
  (execute #(let [kind (kind! request) id (asset-id! request) body (body-json request)]
              (json-response 201 (store/restore-version! db kind id (get body "expected_version")
                                                         (get body "source_version") (message! body "恢复历史版本") (editor! body)
                                                         (= "branch_model=1" (:query-string request)))))))

(defn template-book [db request]
  (execute #(-> (json-response 200 (reviews/template-book db (asset-id! request) (version! request)))
                (response/header "Cache-Control" "no-store")
                (response/header "Content-Disposition" "attachment; filename=distillation-template.json"))))

(defn review-workbook [db request]
  (execute
   #(let [ctx (reviews/handle db (asset-id! request) (version! request) nil)
          base (:register ctx)]
      (if (= :get (:request-method request))
        (-> (response/response (java.io.ByteArrayInputStream. (workbook/export-book base)))
            (response/content-type "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
            (response/header "Cache-Control" "no-store")
            (response/header "Content-Disposition" (str "attachment; filename=review-v" (:version ctx) ".xlsx")))
        (do
          (when-not (and (same-origin? request) (= "application/octet-stream" (get-in request [:headers "content-type"])) (:body request))
            (fail! :invalid "须从当前工作台上传 Excel。"))
          (let [file (workbook/import-book base (.readNBytes ^java.io.InputStream (:body request) 4100001))
                result (reviews/compare! ctx {"register" file})]
            (-> (json-response 200 (assoc result :register file))
                (response/header "Cache-Control" "no-store"))))))))

(defn design-review [db request]
  (execute #(json-response 200 (reviews/handle db (asset-id! request) (version! request)
                                               (when (= :post (:request-method request)) (body-json request))))))

(defn drawing-evidence
  "读取指定保存版本的依据、数据门禁和版本差异。"
  [db request]
  (execute #(json-response 200 (store/get-drawing-evidence db (asset-id! request) (version! request)))))

(defn checked-drawing-evidence
  "仅当数据门禁没有阻断项时返回核查包；不代表工程审批。"
  [db request]
  (execute #(let [report (store/get-drawing-evidence db (asset-id! request) (version! request))]
              (when-not (and (= "ready-for-review" (or (get-in report [:evidence "gate"]) (get-in report [:evidence :gate])))
                             (= "ready-for-review" (:current_gate report)))
                (fail! :invalid "保存时或当前规则的数据门禁尚有阻断项，请先在绘图依据中处理"))
              (json-response 200 report))))

(defn cad-capabilities
  "报告当前 CAD 适配器支持的格式和操作。"
  [adapter _request]
  (json-response 200 (cad/capabilities adapter)))

(defn cad-job
  "向 CAD 适配器提交请求；未实现时不创建虚假任务。"
  [adapter request]
  (execute #(let [result (cad/submit-job! adapter (body-json request))]
              (if (= "not-implemented" (:status result))
                (json-response 501 {:error {:code "not-implemented" :message (:message result)}})
                (json-response 202 result)))))
