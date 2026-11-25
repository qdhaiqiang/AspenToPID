(ns aspen-to-pid.tables
  "按不可变图纸版本生成设备表、物流表与可导出的 CSV。"
  (:require [aspen-to-pid.api :as api]
            [aspen-to-pid.excel :as excel]
            [aspen-to-pid.store :as store]
            [clojure.string :as str]
            [ring.util.response :as response]))

(def ^:private type-labels
  {"distillation-column" "精馏塔" "heat-exchanger" "换热器" "pump" "泵"
   "vessel" "容器" "other" "其他"})

(def ^:private equipment-columns
  [{:key "id" :label "设备 ID"} {:key "tag" :label "设备位号"}
   {:key "name" :label "设备名称"} {:key "type" :label "设备类型"}
   {:key "inlet_streams" :label "输入物流"} {:key "outlet_streams" :label "输出物流"}
   {:key "design_temperature_k" :label "设计温度 (K)"} {:key "design_temperature_source" :label "设计温度依据"}
   {:key "design_pressure_pa_abs" :label "设计压力 (Pa，绝压)"} {:key "design_pressure_source" :label "设计压力依据"}])

(def ^:private fraction-precision "保存数值的十进制表示，极小数使用科学计数法；非源文件原始文本")

(def ^:private stream-columns
  [{:key "id" :label "物流 ID"} {:key "tag" :label "物流位号"} {:key "name" :label "物流名称"}
   {:key "from" :label "来源"} {:key "to" :label "去向"} {:key "temperature_k" :label "温度 (K)"}
   {:key "pressure_pa_abs" :label "压力 (Pa，绝压)"} {:key "mass_flow_kg_h" :label "质量流量 (kg/h)"}
   {:key "mass_fractions" :label "组分质量分数"} {:key "phase" :label "相态"}
   {:key "temperature_source" :label "温度来源及依据"} {:key "pressure_source" :label "压力来源及依据"}
   {:key "flow_source" :label "流量来源及依据"} {:key "fractions_source" :label "组成来源及依据"}
   {:key "undeclared_components" :label "未声明组分"}
   {:key "boundary_material" :label "图外物料"} {:key "boundary_location" :label "图外来源或去向"}
   {:key "boundary_area" :label "图外界区"} {:key "boundary_source" :label "图外描述来源"}])

(def ^:private pid-columns
  [{:key "id" :label "候选 ID"} {:key "tag" :label "位号"} {:key "function" :label "候选功能"}
   {:key "stream" :label "关联物流"} {:key "status" :label "审核状态"} {:key "reviewer" :label "审核人（未认证）"}
   {:key "specification" :label "规格或量程"} {:key "specification_basis" :label "规格或量程依据"} {:key "note" :label "说明"}])

(def ^:private status-labels
  {"proposed" "待审核" "confirmed" "已确认候选" "rejected" "已拒绝" "needs-review" "待复核"})

(def ^:private signal-columns
  [{:key "id" :label "信号关系 ID"} {:key "source_id" :label "起点候选 ID"}
   {:key "target_id" :label "终点候选 ID"} {:key "basis" :label "关系依据"}
   {:key "state" :label "关系状态"} {:key "withdrawal_basis" :label "撤回依据"}
   {:key "signal_type" :label "信号类型"} {:key "terminals" :label "接点"}
   {:key "source_terminal" :label "起点接点"} {:key "target_terminal" :label "终点接点"}
   {:key "details_basis" :label "信号详情依据"} {:key "engineering_review" :label "工程签署"}])

(defn- signal-rows
  "投影明确保存的候选关系、用户填写的详情和撤回，不推断信号或签署。"
  [pid]
  (mapv (fn [signal]
          (let [details (get signal "details") source (get details "source_terminal") target (get details "target_terminal")]
            {"id" (get signal "id") "source_id" (get signal "source_id")
             "target_id" (get signal "target_id") "basis" (get signal "basis")
             "state" ({"draft" "草稿" "withdrawn" "已撤回"} (get signal "state"))
             "withdrawal_basis" (get signal "withdrawal_basis")
             "signal_type" (get details "signal_type")
             "terminals" (when (or source target) (str (or source "待定") " → " (or target "待定")))
             "source_terminal" source "target_terminal" target "details_basis" (get details "basis") "engineering_review" nil}))
        (get pid "signals" [])))

(defn- pid-rows
  "从同一版本 P&ID 候选生成阀门或仪表表，不推定设备规格。"
  [model pid kind]
  (let [streams (into {} (map (juxt #(get % "id") identity) (get model "streams")))]
    (mapv (fn [item]
            (let [sid (get item "stream_id")]
              {"id" (get item "id") "tag" (get item "tag") "function" (get item "function")
               "stream" (str (get-in streams [sid "name"]) " [" sid "]")
               "status" (get status-labels (get item "status")) "reviewer" (get item "reviewer")
               "specification" (get item "specification") "specification_basis" (get item "specification_basis") "note" (get item "note")}))
          (filter #(= kind (get % "kind")) (get pid "items")))))

(defn- endpoint-label
  "明确区分设备端口、连接点端口和界外边界；未知或混合端点拒绝投影。"
  [units junctions branch? endpoint side]
  (if (nil? endpoint)
    (if (= side "from") "输入边界" "输出边界")
    (let [keys (when (map? endpoint) (set (keys endpoint)))
          unit? (= keys #{"unit_id" "port_id"}) junction? (= keys #{"junction_id" "port_id"})
          owner-id (get endpoint (if unit? "unit_id" "junction_id")) port-id (get endpoint "port_id")
          owner (get (if unit? units junctions) owner-id)
          port (first (filter #(= port-id (get % "id")) (get owner "ports")))
          direction (if (= side "from") "out" "in")]
      (when-not (and (or unit? (and branch? junction?)) owner port (= direction (get port "direction")))
        (throw (ex-info "物流表端点不存在、方向无效或包含未知字段" {:error/code :invalid})))
      (str (when junction? "连接点 ") (get owner "name") " [" owner-id " / " port-id "]"))))

(defn- streams-for
  "列出与设备指定方向端口相连的物流。"
  [streams unit-id side]
  (let [connected (filter #(= unit-id (get-in % [side "unit_id"])) streams)]
    (if (seq connected)
      (str/join "；" (map #(str (get % "name") " [" (get % "id") "]") connected))
      "无已连接物流")))

(defn- format-fraction
  "保留保存数值的十进制表示；极小数采用科学计数法，不宣称恢复源文件原始文本。"
  [value]
  (let [decimal (.stripTrailingZeros (bigdec value))]
    (if (<= (.scale decimal) 18) (.toPlainString decimal) (.toString decimal))))

(defn- fraction-label
  "按案例组分顺序展示已提供的质量分数。"
  [components fractions]
  (str/join "；" (for [component components
                      :let [id (get component "id")]
                      :when (contains? fractions id)]
                  (str (get component "name") " [" id "]: " (format-fraction (get fractions id))))))

(defn- undeclared-components
  "按案例组分列出未明确声明的 ID；空组成不能被误判为全部为零。"
  [components fractions]
  (cond
    (empty? components) "案例未列组分"
    (nil? fractions) "组成待定"
    :else (let [missing (map #(get % "id") (remove #(contains? fractions (get % "id")) components))]
            (if (seq missing) (str/join "、" missing) "无未声明组分"))))

(def ^:private origin-labels
  {"aspen-export" "Aspen 导出（输入声明）" "manual" "人工填写" "calculation" "计算（输入声明）"
   "imported" "导入文件（输入声明）" "assumption" "假设" "synthetic" "合成" "unknown" "来源未确认"})

(defn- field-source
  "来源只描述快照中的声明，不证明 Aspen 文件、人员或计算结果已经核实。"
  [stream field]
  (if-let [metadata (get-in stream ["field_provenance" field])]
    (let [origin (get origin-labels (get metadata "origin") "来源未确认")
          reference (get metadata "source_reference")]
      (str origin (when (and (string? reference) (not (str/blank? reference))) (str " · " reference))))
    "未记录"))

(defn project
  "根据服务端图纸版本生成表格投影；未知字段以 nil 表示。"
  [version]
  (let [model (get-in version [:snapshot "case"])
        units (get model "units") streams (get model "streams")
        unit-map (into {} (map (juxt #(get % "id") identity) units))
        branch? (= "0.3.0" (get model "schema_version"))
        junction-map (into {} (map (juxt #(get % "id") identity) (get model "junctions")))
        type-names (merge type-labels (into {} (map (juxt #(get % "id") #(get % "label")) (get-in version [:snapshot "equipment_types"]))))
        album (get-in version [:snapshot "drawing_book"])
        active-sheet (first (filter #(= (get album "active_id") (get % "id")) (get album "sheets")))
        equipment (mapv (fn [unit]
                          {"id" (get unit "id") "tag" (get unit "tag") "name" (get unit "name")
                           "type" (get type-names (get unit "type") (get unit "type"))
                           "inlet_streams" (streams-for streams (get unit "id") "to")
                           "outlet_streams" (streams-for streams (get unit "id") "from")
                           "design_temperature_k" (get-in unit ["design_conditions" "temperature_k" "value"])
                           "design_temperature_source" (get-in unit ["design_conditions" "temperature_k" "source_reference"])
                           "design_pressure_pa_abs" (get-in unit ["design_conditions" "pressure_pa_abs" "value"])
                           "design_pressure_source" (get-in unit ["design_conditions" "pressure_pa_abs" "source_reference"])}) units)
        flow (mapv (fn [stream]
                     {"id" (get stream "id") "tag" (get stream "tag") "name" (get stream "name")
                      "from" (endpoint-label unit-map junction-map branch? (get stream "from") "from")
                      "to" (endpoint-label unit-map junction-map branch? (get stream "to") "to")
                      "temperature_k" (get stream "temperature_k")
                      "pressure_pa_abs" (get stream "pressure_pa_abs")
                      "mass_flow_kg_h" (get stream "mass_flow_kg_h")
                      "mass_fractions" (when-some [fractions (get stream "mass_fractions")] (fraction-label (get model "components") fractions))
                      "phase" nil
                      "temperature_source" (field-source stream "temperature_k")
                      "pressure_source" (field-source stream "pressure_pa_abs")
                      "flow_source" (field-source stream "mass_flow_kg_h")
                      "fractions_source" (field-source stream "mass_fractions")
                      "boundary_material" (get-in stream ["boundary" "material"])
                      "boundary_location" (get-in stream ["boundary" "location"])
                      "boundary_area" (get-in stream ["boundary" "area"])
                      "boundary_source" (when (get stream "boundary") (field-source stream "boundary"))
                      "undeclared_components" (undeclared-components (get model "components") (get stream "mass_fractions"))}) streams)]
    {:drawing_id (:id version) :version (:version version) :head_version (:head_version version)
     :case_title (get model "title") :case_id (get model "case_id")
     :sheet_title (get active-sheet "title") :sheet_kind (get active-sheet "kind")
     :provenance (get model "provenance") :simulation (get model "simulation")
     :projection_version (if branch? (if (:formal-branch? version) "9-branch" "8-preview-branch") "8") :fraction_precision fraction-precision :missing_value "待定"
     :pid_generated (boolean (get-in version [:snapshot "pid"]))
     :pid_valves {:columns pid-columns :rows (pid-rows model (get-in version [:snapshot "pid"]) "valve")}
     :pid_instruments {:columns pid-columns :rows (pid-rows model (get-in version [:snapshot "pid"]) "instrument")}
     :pid_signals {:columns signal-columns :rows (signal-rows (get-in version [:snapshot "pid"]))}
     :equipment {:columns equipment-columns :rows equipment}
     :streams {:columns stream-columns :rows flow}}))

(defn project-book
  "按保存版本逐图页投影；相同对象在不同页分别保留，不推断去重。"
  [version]
  (let [snapshot (:snapshot version)
        album (get snapshot "drawing_book")
        sheets (or (seq (get album "sheets"))
                   [{"id" "legacy" "title" (get-in snapshot ["case" "title"]) "kind" "pfd" "snapshot" snapshot}])
        page-columns [{:key "sheet_id" :label "图页 ID"} {:key "sheet_title" :label "图页名称"}
                      {:key "sheet_kind" :label "图种"} {:key "case_id" :label "案例 ID"}]
        projections (mapv (fn [sheet]
                            (let [page-id (get sheet "id")
                                  page-snapshot (assoc (get sheet "snapshot") "drawing_book" (assoc (or album {}) "active_id" page-id))
                                  page (project (assoc version :snapshot page-snapshot))]
                              {:sheet sheet :page page})) sheets)
        page-rows (mapv (fn [{:keys [sheet page]}]
                          {"sheet_id" (get sheet "id") "sheet_title" (get sheet "title")
                           "sheet_kind" (get sheet "kind") "case_id" (:case_id page)
                           "pid_generated" (if (:pid_generated page) "已生成" "未生成")}) projections)
        combine (fn [key columns]
                  {:columns (into page-columns columns)
                   :rows (vec (mapcat (fn [{:keys [sheet page]}]
                                        (map #(merge {"sheet_id" (get sheet "id") "sheet_title" (get sheet "title")
                                                      "sheet_kind" (get sheet "kind") "case_id" (:case_id page)} %)
                                             (get-in page [key :rows]))) projections))})]
    {:drawing_id (:id version) :version (:version version) :head_version (:head_version version)
     :book? true :sheet_count (count projections) :case_title "图册逐页汇总" :fraction_precision fraction-precision
     :projection_version (cond (some #(= "9-branch" (get-in % [:page :projection_version])) projections) "book-7-branch"
                               (some #(= "8-preview-branch" (get-in % [:page :projection_version])) projections) "book-7-preview-branch"
                               :else "book-6")
     :pid_generated (boolean (some #(get-in % [:page :pid_generated]) projections))
     :pages {:columns (conj page-columns {:key "pid_generated" :label "P&ID 候选"}) :rows page-rows}
     :equipment (combine :equipment equipment-columns) :streams (combine :streams stream-columns)
     :pid_valves (combine :pid_valves pid-columns) :pid_instruments (combine :pid_instruments pid-columns)
     :pid_signals (combine :pid_signals signal-columns)}))

(defn- requested-version
  "校验图纸标识和版本号并读取对应快照。"
  [db request]
  (let [id (get-in request [:path-params :id])
        version (some-> (get-in request [:path-params :version]) parse-long)]
    (when-not (and (string? id) (re-matches #"[A-Za-z0-9-]{1,80}" id) version (pos? version))
      (throw (ex-info "图纸标识或版本号无效" {:error/code :invalid})))
    (assoc (store/get-version db "drawing" id version) :formal-branch? true)))

(defn get-tables
  "读取指定不可变图纸版本的两张表。"
  [db request]
  (api/execute #(-> (api/json-response 200 (project (requested-version db request)))
                    (response/header "Cache-Control" "no-store"))))

(defn get-book-tables
  "按保存版本提供逐图页表格；重复对象保留在各自图页。"
  [db request]
  (api/execute #(-> (api/json-response 200 (project-book (requested-version db request)))
                    (response/header "Cache-Control" "no-store"))))

(defn get-xlsx
  "按指定保存版本生成包含设备、物流和 P&ID 候选的 Excel 工作簿。"
  [db request]
  (api/execute
   #(let [version (requested-version db request) projection (project version)
          bytes (excel/workbook-bytes projection)]
      (-> (response/response (java.io.ByteArrayInputStream. bytes))
          (response/content-type "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
          (response/header "Content-Length" (str (alength bytes)))
          (response/header "Content-Disposition" (str "attachment; filename=\"drawing-" (:id version) "-v" (:version version) ".xlsx\""))
          (response/header "X-Aspen-Projection-Version" (:projection_version projection))
          (response/header "X-Aspen-Workbook-Version" "4")
          (response/header "Cache-Control" "no-store")))))

(defn get-book-xlsx
  "导出所选不可变版本的全部图页，逐页保留重复对象。"
  [db request]
  (api/execute
   #(let [version (requested-version db request) projection (project-book version)
          bytes (excel/workbook-bytes projection)]
      (-> (response/response (java.io.ByteArrayInputStream. bytes))
          (response/content-type "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
          (response/header "Content-Length" (str (alength bytes)))
          (response/header "Content-Disposition" (str "attachment; filename=\"drawing-book-" (:id version) "-v" (:version version) ".xlsx\""))
          (response/header "X-Aspen-Projection-Version" (:projection_version projection))
          (response/header "X-Aspen-Workbook-Version" "4")
          (response/header "Cache-Control" "no-store")))))

(defn- csv-cell
  "转义 CSV；对可能被表格软件执行的文本前置单引号。"
  [value]
  (let [text (if (nil? value) "待定" (str value))
        text (if (and (string? value) (re-find #"^[\t\r\n]|^[\s\p{Z}]*[=+@-]" text)) (str "'" text) text)]
    (str "\"" (str/replace text "\"" "\"\"") "\"")))

(defn- csv-text
  "输出带 UTF-8 BOM 的 RFC 4180 风格 CSV。"
  [{:keys [columns rows]}]
  (str "\uFEFF" (str/join "\r\n"
                          (cons (str/join "," (map (comp csv-cell :label) columns))
                                (map (fn [row] (str/join "," (map #(csv-cell (get row (:key %))) columns))) rows)))
       "\r\n"))

(defn- branch-preview-projection [db request]
  (let [drawing-id (get-in request [:path-params :id]) draft-id (get-in request [:path-params :draft-id])]
    (when-not (and (string? drawing-id) (re-matches #"[A-Za-z0-9-]{1,80}" drawing-id)
                   (string? draft-id) (re-matches #"[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}" draft-id))
      (throw (ex-info "图纸或草稿标识无效" {:error/code :invalid})))
    (let [record (store/get-branch-preview-record db drawing-id draft-id)]
      (when-not (:replay_verified record) (throw (ex-info "草稿无法按当前规则重放，不能生成表格" {:error/code :invalid})))
      (let [saved (store/get-version db "drawing" drawing-id (:base_version record))
            original (:snapshot saved) book (get original "drawing_book")
            sheet (when book (first (filter #(= (:page_id record) (get % "id")) (get book "sheets"))))
            content (if book (get sheet "snapshot") (when (= "legacy" (:page_id record)) original))]
        (when-not content (throw (ex-info "草稿基准图页不存在" {:error/code :not-found})))
        (let [snapshot (cond-> (assoc content "case" (:candidate record) "pid" nil)
                         book (assoc "drawing_book" (assoc book "active_id" (:page_id record))))
              projection (project (assoc saved :snapshot snapshot))]
          (assoc (select-keys projection [:drawing_id :version :case_title :case_id :sheet_title :sheet_kind
                                          :projection_version :fraction_precision :missing_value :equipment :streams])
                 :draft_id draft-id :draft_name (:name record)
                 :stale (not= (:base_version record) (:head_version saved))
                 :note "支路草稿表格预览，未修改正式图纸，不包含 P&ID；工艺、图面和工程内容均需审核。"))))))

(defn get-branch-preview-tables [db request]
  (api/execute #(-> (api/json-response 200 (branch-preview-projection db request))
                    (response/header "Cache-Control" "no-store"))))

(defn get-branch-preview-xlsx [db request]
  (api/execute
   #(let [projection (branch-preview-projection db request)]
      (when (:stale projection) (throw (ex-info "草稿基准已过期，不能下载表格；可先查看历史草稿。" {:error/code :conflict})))
      (let [bytes (excel/workbook-bytes projection)]
        (-> (response/response (java.io.ByteArrayInputStream. bytes))
            (response/content-type "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
            (response/header "Content-Length" (str (alength bytes)))
            (response/header "Content-Disposition" "attachment; filename=\"branch-draft-preview.xlsx\"")
            (response/header "X-Aspen-Projection-Version" (:projection_version projection))
            (response/header "X-Aspen-Workbook-Version" "4")
            (response/header "Cache-Control" "no-store"))))))

(defn get-branch-preview-csv [db request]
  (api/execute
   #(let [projection (branch-preview-projection db request)
          table (case (get-in request [:path-params :table]) "equipment" :equipment "streams" :streams nil)]
      (when-not table (throw (ex-info "表格类型不存在" {:error/code :not-found})))
      (when (:stale projection) (throw (ex-info "草稿基准已过期，不能下载表格；可先查看历史草稿。" {:error/code :conflict})))
      (let [metadata (str "\uFEFF" (csv-cell (str "支路草稿预览 · 图纸 " (:drawing_id projection)
                                              " · V" (:version projection) " · 草稿 " (:draft_id projection)
                                              " · 未修改正式图纸，未工程审核")) "\r\n")
            csv (csv-text (get projection table))]
        (-> (response/response (str metadata (subs csv 1)))
            (response/content-type "text/csv; charset=utf-8")
            (response/header "Content-Disposition" (str "attachment; filename=\"branch-draft-preview-" (name table) ".csv\""))
            (response/header "X-Aspen-Projection-Version" (:projection_version projection))
            (response/header "Cache-Control" "no-store"))))))

(defn get-csv
  "导出指定图纸版本的设备表或物流表。"
  [db request]
  (api/execute
   #(let [version (requested-version db request)
          kind (get-in request [:path-params :table])
          table (case kind "equipment" :equipment "streams" :streams "pid-valves" :pid_valves "pid-instruments" :pid_instruments "pid-signals" :pid_signals nil)]
      (when-not table (throw (ex-info "表格类型不存在" {:error/code :not-found})))
      (let [projection (project version)]
        (-> (response/response (csv-text (get projection table)))
            (response/content-type "text/csv; charset=utf-8")
            (response/header "Content-Disposition" (str "attachment; filename=\"" kind "-" (:id version) "-v" (:version version) ".csv\""))
            (response/header "X-Aspen-Projection-Version" (:projection_version projection))
            (response/header "Cache-Control" "no-store"))))))

(defn get-book-csv
  "导出指定版本的图册逐页表格；不按名称或案例猜测对象去重。"
  [db request]
  (api/execute
   #(let [version (requested-version db request)
          kind (get-in request [:path-params :table])
          table (case kind "pages" :pages "equipment" :equipment "streams" :streams
                      "pid-valves" :pid_valves "pid-instruments" :pid_instruments "pid-signals" :pid_signals nil)]
      (when-not table (throw (ex-info "表格类型不存在" {:error/code :not-found})))
      (let [projection (project-book version)]
        (-> (response/response (csv-text (get projection table)))
            (response/content-type "text/csv; charset=utf-8")
            (response/header "Content-Disposition" (str "attachment; filename=\"book-" kind "-" (:id version) "-v" (:version version) ".csv\""))
            (response/header "X-Aspen-Projection-Version" (:projection_version projection))
            (response/header "Cache-Control" "no-store"))))))
