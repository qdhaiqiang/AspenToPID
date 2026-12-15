(ns aspen-to-pid.frontend.state
  "管理流程模型、图例和浏览器本地图例库。"
  (:require [aspen-to-pid.frontend.sheet-book :as book]
            [aspen-to-pid.frontend.pid-drag :as pid-drag]
            [clojure.string :as str]
            [re-frame.core :as rf]
            ["./validation.js" :as validation]
            ["./diagram.js" :as diagram] ["./symbol-fingerprint.js" :as symbol-fingerprint] ["./route-edit.js" :as route-edit]
            ["./input-loader.js" :as input-loader] ["./numeric-input.js" :as numeric]
            ["./continuous-candidate.js" :as continuous-candidate]
            ["./legacy-model-guard.js" :as legacy]))

(def kinds
  [{:value "distillation-column" :label "精馏塔"}
   {:value "heat-exchanger" :label "换热器"}
   {:value "pump" :label "泵"}
   {:value "vessel" :label "容器"}
   {:value "other" :label "其他"}])

(defn all-kinds
  "返回内置和用户维护的设备类型，保留稳定标识。"
  [db]
  (into kinds (map (fn [{:keys [id label]}] {:value id :label label}) (:equipment_types db))))

(def engineering-symbols
  [{:id "pfd-tower-profile" :kind "distillation-column" :name "精馏塔外轮廓（内件待定）" :shape "pfd-column-profile" :color "#ffffff" :source "参考 T-101 样图塔体外形自绘，内件与尺寸待定"}
   {:id "pfd-hx-vertical" :kind "heat-exchanger" :name "立式换热器（示意）" :shape "pfd-exchanger-vertical" :color "#ffffff" :source "按 ISO 10628 惯例自绘，待工程核对"}
   {:id "pfd-vessel-horizontal" :kind "vessel" :name "卧式容器（带集液包）" :shape "pfd-vessel-horizontal" :color "#ffffff" :source "内置客户图例（一）图形"}
   {:id "pfd-pump-generic" :kind "pump" :name "离心泵（客户图例）" :shape "pfd-pump-generic" :color "#ffffff" :source "内置客户图例（一）图形"}
   {:id "pfd-tower-tall" :kind "distillation-column" :name "高细精馏塔（内件待定）" :shape "pfd-column-tall" :color "#ffffff" :source "参照 T-101 塔体轮廓自绘，内件与尺寸待定"}
   {:id "pfd-heat" :kind "heat-exchanger" :name "卧式换热器" :shape "pfd-exchanger" :color "#ffffff" :source "参照 T-101 样图自绘，待工程审核"}
   {:id "pfd-pump" :kind "pump" :name "离心泵" :shape "pfd-pump" :color "#ffffff" :source "参照 T-101 样图自绘，待工程审核"}
   {:id "pfd-vessel" :kind "vessel" :name "立式容器" :shape "pfd-vessel" :color "#ffffff" :source "参照 T-101 样图自绘，待工程审核"}])

(def default-symbols
  (conj engineering-symbols {:id "other" :kind "other" :name "其他单元示意" :shape "rect" :color "#f2f4f6" :source "P0 自绘示意，未经规范审核"}))

(def default-mapping
  {"distillation-column" "pfd-tower-profile" "heat-exchanger" "pfd-hx-vertical"
   "pump" "pfd-pump-generic" "vessel" "pfd-vessel-horizontal" "other" "other"})

(def empty-form {:name "" :kind "distillation-column" :shape "rect" :color "#e5efff" :path "" :source "用户自定义，待审核"})

(defn- symbol-catalog?
  "图例登记仅保存文字说明，不赋予审核通过状态。"
  [catalog]
  (and (map? catalog)
       (every? #{:asset_version :drawing_scope :license :cad_block :ports :review_status :port_definitions :usage_declaration} (keys catalog))
       (every? (fn [[key value]]
                 (cond (= key :review_status) (= value "unreviewed")
                       (= key :usage_declaration)
                       (and (map? value)
                            (case (:status value)
                              "project-allowed" (and (= #{:status :covers} (set (keys value))) (map? (:covers value)))
                              "project-restricted" (= #{:status} (set (keys value)))
                              "unconfirmed" (= #{:status} (set (keys value)))
                              false))
                       (= key :port_definitions)
                       (and (vector? value) (<= (count value) 40) (= (count value) (count (set (map :id value))))
                            (every? (fn [p] (and (= #{:id :direction :side :offset} (set (keys p)))
                                                 (string? (:id p)) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" (:id p))
                                                 (contains? #{"in" "out"} (:direction p))
                                                 (contains? #{"left" "right" "top" "bottom"} (:side p))
                                                 (number? (:offset p)) (js/Number.isFinite (:offset p)) (<= 0.05 (:offset p) 0.95))) value))
                       :else (and (string? value) (<= (count value) 500)))) catalog)))

(defn- symbol-usage-basis [symbol]
  (assoc (select-keys symbol [:name :kind :shape :color :source :path :geometry_snapshot :vector_snapshot])
         :catalog (dissoc (or (:catalog symbol) {}) :usage_declaration :review_status)))

(defn- valid-library?
  "检查本地图例库的结构和映射，避免损坏数据进入画布。"
  [{:keys [symbols mapping equipment_types]}]
  (let [ids (map :id symbols) extra (or equipment_types [])
        builtin (set (map :value kinds)) extra-ids (map :id extra)
        types (into builtin extra-ids)]
    (and (vector? extra) (<= (count extra) 100)
         (every? #(and (= #{:id :label} (set (keys %)))
                       (string? (:id %)) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" (:id %))
                       (not (contains? builtin (str/lower-case (:id %))))
                       (string? (:label %)) (not (str/blank? (:label %))) (<= (count (:label %)) 100)) extra)
         (= (count extra-ids) (count (set (map str/lower-case extra-ids))))
         (vector? symbols) (<= 1 (count symbols) 500) (map? mapping) (= types (set (keys mapping)))
         (= (count ids) (count (set ids)))
         (every? #(and (string? (:id %)) (re-matches #"[A-Za-z0-9-]{1,80}" (:id %))
                       (string? (:name %)) (not (str/blank? (:name %)))
                       (contains? types (:kind %)) (contains? #{"rect" "ellipse" "path" "customer-vector" "pfd-column" "pfd-column-tall" "pfd-column-profile" "pfd-exchanger" "pfd-pump" "pfd-vessel" "pfd-exchanger-vertical" "pfd-vessel-horizontal" "pfd-pump-generic"} (:shape %))
                       (or (not= "path" (:shape %))
                           (and (string? (:path %)) (<= 1 (count (:path %)) 2000)
                                (re-matches #"[MmLlHhVvCcSsQqTtAaZz0-9eE.,+\s-]+" (:path %))))
                       (string? (:color %)) (re-matches #"#[0-9a-fA-F]{6}" (:color %))
                       (string? (:source %)) (not (str/blank? (:source %)))
                       (or (not (contains? % :catalog)) (symbol-catalog? (:catalog %)))
                       (or (not (contains? % :geometry_snapshot))
                           (diagram/validGeometrySnapshot (:shape %) (clj->js (:geometry_snapshot %))))
                       (if (= "customer-vector" (:shape %))
                         (diagram/validCustomerVectorSnapshot (clj->js (:vector_snapshot %)))
                         (not (contains? % :vector_snapshot)))
                       (or (not= "project-allowed" (get-in % [:catalog :usage_declaration :status]))
                           (let [covers (get-in % [:catalog :usage_declaration :covers]) fingerprint (:renderer_fingerprint covers)]
                             (and (= (dissoc covers :renderer_fingerprint) (symbol-usage-basis %))
                                  (or (nil? fingerprint) (and (string? fingerprint) (re-matches #"[a-f0-9]{64}" fingerprint))))))) symbols)
         (every? (fn [kind] (some #(and (= (:id %) (get mapping kind)) (= (:kind %) kind)) symbols)) types))))

(defn- response-json
  "将成功的 HTTP 响应转换为 JSON，失败时抛出错误。"
  [response]
  (if (.-ok response) (.json response) (throw (js/Error. "读取文件失败"))))

(defn- read-input
  "读取静态案例、本机 JSON 或旧项目 T101CONT 单块运行。"
  [{:keys [file url legacy? prepared prepared-source prepared-bytes]}]
  (cond prepared (js/Promise.resolve #js {:data (clj->js prepared) :source (when prepared-source (clj->js prepared-source))
                                          :bytes prepared-bytes})
        file (input-loader/readFile file (boolean legacy?))
        :else (-> (js/fetch url) (.then response-json) (.then (fn [data] #js {:data data :source nil})))))

(rf/reg-fx :load-input
           (fn [{:keys [token] :as options}]
             (-> (js/Promise.all #js [(.then (js/fetch "/schema/aspen-result.schema.json") response-json)
                                      (read-input options)])
                 (.then (fn [values]
                          (let [schema (aget values 0)
                                input (aget values 1)
                                data (aget input "data")
                                source (aget input "source")
                                validate (validation/createValidator schema)
                                result (validate data)]
                            (if (.-valid result)
                              (let [balance (if (= "synthetic" (aget data "provenance" "origin"))
                                              (js->clj (validation/checkSyntheticBalance data)) [])]
                                (if (seq balance)
                                  (rf/dispatch [:input-failed token (str/join "；" balance)])
                                  (rf/dispatch [:input-loaded token (js->clj data :keywordize-keys true) (boolean (:file options))
                                                (when source (js->clj source :keywordize-keys true))
                                                (aget input "bytes") (:selection options)])))
                              (rf/dispatch [:input-failed token (str/join "；" (js->clj (.-errors result)))])))))
                 (.catch (fn [error] (rf/dispatch [:input-failed token (.-message error)]))))))

(rf/reg-fx :read-library
           (fn [_]
             (try
               (when-let [raw (.getItem js/localStorage "aspen-p0-symbols-v1")]
                 (rf/dispatch [:library-loaded (js->clj (js/JSON.parse raw) :keywordize-keys true)]))
               (catch :default _ (rf/dispatch [:library-error "本地图例库读取失败，已使用默认图例。"])))))

(rf/reg-fx :write-library
           (fn [library]
             (try (.setItem js/localStorage "aspen-p0-symbols-v1" (js/JSON.stringify (clj->js library)))
                  (catch :default _ (rf/dispatch [:library-error "图例保存失败，请检查浏览器存储权限。"])))))

(rf/reg-fx :download-json
           (fn [data]
             (let [blob (js/Blob. #js [(js/JSON.stringify (clj->js data) nil 2)] #js {:type "application/json"})
                   url (.createObjectURL js/URL blob)
                   anchor (.createElement js/document "a")]
               (set! (.-href anchor) url)
               (set! (.-download anchor) "aspen-p0-edited.json")
               (.click anchor)
               (.revokeObjectURL js/URL url))))

(rf/reg-fx :download-text
           (fn [[text filename mime]]
             (let [blob (js/Blob. #js [text] #js {:type mime})
                   url (.createObjectURL js/URL blob)
                   anchor (.createElement js/document "a")]
               (set! (.-href anchor) url)
               (set! (.-download anchor) filename)
               (.click anchor)
               (.revokeObjectURL js/URL url))))

(defn initial-state []
  {:case nil :error nil :load-token 0 :selected ""
                         :symbols default-symbols :mapping default-mapping :equipment_types [] :type-form {:id "" :label "" :shape "rect"} :symbol-form empty-form
                         :symbol-ai-drafts [] :symbol-ai-busy? false :symbol-ai-message nil
                         :positions {} :routes {} :pid_routes nil :label_offsets {} :annotations [] :undo-stack [] :redo-stack [] :pid nil :generation 0 :selected-element nil :label-draft ""
                         :remote {:drawing-name "未命名流程图" :drawings [] :drawing-versions [] :library-versions []}})

(rf/reg-event-fx :initialize (fn [_ _] {:db (initial-state) :read-library true}))
(rf/reg-event-db :canvas-error
                 (fn [db [_ context message]] (if (pid-drag/layout-current? db context) (assoc db :error message) db)))
(rf/reg-event-db :library-error (fn [db [_ message]] (assoc db :library-error message)))
(defn- upgrade-unmodified-tower
  "仅升级本地未改动的旧内置塔图例草稿，不改动自定义图例或已保存图纸快照。"
  [library]
  (let [legacy {:id "pfd-tower" :kind "distillation-column" :name "精馏塔" :shape "pfd-column"
                :color "#ffffff" :source "参照 T-101 样图自绘，待工程审核"}
        tall {:id "pfd-tower-tall" :kind "distillation-column" :name "高细精馏塔（内件待定）" :shape "pfd-column-tall"
              :color "#ffffff" :source "参照 T-101 塔体轮廓自绘，内件与尺寸待定"}
        symbols (:symbols library)
        mapped (get-in library [:mapping "distillation-column"])
        old (first (filter #(= mapped (:id %)) symbols))
        replacement (first engineering-symbols)
        existing (first (filter #(= (:id replacement) (:id %)) symbols))]
    (if (and (or (and (= mapped "pfd-tower") (= old legacy))
                 (and (= mapped "pfd-tower-tall") (= old tall)))
             (or (nil? existing) (= existing replacement)))
      (-> library
          (assoc :symbols (if existing symbols (conj symbols replacement)))
          (assoc-in [:mapping "distillation-column"] (:id replacement)))
      library)))

(defn- upgrade-unmodified-equipment
  "只升级完全匹配旧内置定义的本地图例映射；保留自定义图例。"
  [library]
  (let [changes [["heat-exchanger" {:id "pfd-heat" :kind "heat-exchanger" :name "卧式换热器" :shape "pfd-exchanger" :color "#ffffff" :source "参照 T-101 样图自绘，待工程审核"} "pfd-hx-vertical"]
                 ["pump" {:id "pfd-pump" :kind "pump" :name "离心泵" :shape "pfd-pump" :color "#ffffff" :source "参照 T-101 样图自绘，待工程审核"} "pfd-pump-generic"]
                 ["vessel" {:id "pfd-vessel" :kind "vessel" :name "立式容器" :shape "pfd-vessel" :color "#ffffff" :source "参照 T-101 样图自绘，待工程审核"} "pfd-vessel-horizontal"]]]
    (reduce (fn [result [kind old replacement-id]]
              (let [symbols (:symbols result)
                    existing-old (first (filter #(= (:id old) (:id %)) symbols))
                    replacement (first (filter #(= replacement-id (:id %)) engineering-symbols))
                    existing-new (first (filter #(= replacement-id (:id %)) symbols))]
                (if (and (= (:id old) (get-in result [:mapping kind])) (= old existing-old)
                         (or (nil? existing-new) (= existing-new replacement)))
                  (-> result
                      (assoc :symbols (if existing-new symbols (conj symbols replacement)))
                      (assoc-in [:mapping kind] replacement-id))
                  result)))
            library changes)))

(rf/reg-event-db :library-loaded
                 (fn [db [_ library]]
                   (let [library (when (and (map? library) (map? (:mapping library)))
                                   (-> library (update :mapping #(into {} (map (fn [[k v]] [(name k) v]) %)))
                                       (update :equipment_types #(or % []))))]
                     (if (and library (valid-library? library))
                       (assoc (merge db (-> library upgrade-unmodified-tower upgrade-unmodified-equipment)) :local-library? true)
                       (assoc db :library-error "本地图例库格式无效，已使用默认图例；原数据未删除。")))))
(rf/reg-event-fx :load-input
                 (fn [{:keys [db]} [_ options]]
                   (let [token (inc (:load-token db))]
                     (if (get-in db [:remote :drawing-busy?])
                       {:db (assoc db :error "请等待图纸保存或打开完成，再加载新流程。")}
                       {:db (assoc db :load-token token :input-loading? true :error nil)
                        :load-input (assoc options :token token)}))))
(rf/reg-event-db :input-loaded
  (fn [db [_ token data custom? source bytes selection]]
    (if (= token (:load-token db))
      (if (or (get-in db [:remote :drawing-busy?])
              (and (some :boundary (:streams data)) (not (true? (get-in db [:editor-server-features :boundary_description])))))
        (assoc db :input-loading? false :error (if (get-in db [:remote :drawing-busy?])
                                                 "图纸操作正在进行，加载结果未应用；请在操作完成后重新加载。"
                                                 "当前服务不支持图外描述，请更新并重启服务后重新导入。"))
        (let [defaults (continuous-candidate/candidateDefaults (clj->js data))
                initial-positions (if defaults (update-vals (js->clj (.-positions defaults)) #(update-keys % keyword)) {})
                initial-annotations (if defaults (js->clj (.-annotations defaults) :keywordize-keys true) [])
                initial-pid (when (and defaults (.-pid defaults)) (js->clj (.-pid defaults) :keywordize-keys true))
                next-db (cond-> (-> db (assoc :case data :input_source source :pending-input (when (and source bytes) {:source source :bytes bytes :id (or (:session-source-message db) (str (random-uuid)))}) :recovery-source nil :positions initial-positions :routes {} :pid_routes nil :label_offsets {} :annotations initial-annotations :edit_journal [] :book-import-grouping nil :pid initial-pid :pid-ui {} :port-drafts {} :selected-element nil :label-draft "" :tag-draft "" :process-draft {} :error nil :input-loading? false
                                             :basis-saved nil :basis-message nil :basis-base nil :basis-form nil
                                             :rules-base nil :rules-form nil :rules-sheet nil :rules-message nil
                                             :stream-csv-plan nil :stream-csv-message nil :t101-overlay-token nil :t101-overlay-plan nil :t101-overlay-message nil :pending-t101-overlay nil :t101-overlay-archive nil :reimport-plan nil :reimport-selected [] :reimport-token nil :reimport-message nil :proposal nil :proposal-text "" :proposal-message nil)
                                      (update :remote merge {:drawing-id nil :drawing-base nil :drawing-head nil :drawing-versions []
                                                             :drawing-saved nil :drawing-shared nil :review-record nil :drawing-name (:title data)
                                                             :drawing-message (cond (and source bytes) "已加载新流程；首次保存会同时归档源文件，请在刷新前保存。"
                                                                                    source "已保留输入文件摘要；原文件请从原图纸或原件获取。"
                                                                                    :else "已加载新流程；首次保存将创建独立图纸。")})
                                      (update :generation inc))
                          custom? (assoc :selected "")
                          (and (not custom?) selection) (assoc :selected selection))]
            (assoc next-db :drawing_book (book/new-book next-db))))
      db)))
(rf/reg-event-db :input-failed
                 (fn [db [_ token message]] (if (= token (:load-token db)) (assoc db :input-loading? false :error message) db)))
(rf/reg-event-db :select-case (fn [db [_ value]] (assoc db :selected value)))
(rf/reg-event-db :select-element
                 (fn [db [_ kind id label locate?]]
                   (let [items (get-in db [:case (case kind "unit" :units "junction" :junctions :streams)])
                         item (first (filter #(= id (:id %)) items))]
                     (assoc db :selected-element {:kind kind :id id}
                            :canvas-focus (when locate? {:kind kind :id id :serial (inc (or (:canvas-focus-seq db) 0))})
                            :canvas-focus-seq (if locate? (inc (or (:canvas-focus-seq db) 0)) (:canvas-focus-seq db))
                            :unit-type-draft (or (:type item) "") :unit-type-message nil
                            :boundary-draft {:material (or (get-in item [:boundary :material]) "")
                                             :location (or (get-in item [:boundary :location]) "")
                                             :area (or (get-in item [:boundary :area]) "")}
                            :boundary-message nil
                            :source-draft {:field :name :origin (or (get-in item [:field_provenance :name :origin]) "unknown") :reference (or (get-in item [:field_provenance :name :source_reference]) "")} :source-message nil :label-draft label :tag-draft (or (:tag item) "") :label-feedback nil
                            :from-draft (if-let [ref (:from item)] (str (:unit_id ref) "/" (:port_id ref)) "boundary")
                            :to-draft (if-let [ref (:to item)] (str (:unit_id ref) "/" (:port_id ref)) "boundary")
                            :process-draft (into {} (for [k [:temperature_k :pressure_pa_abs :mass_flow_kg_h]]
                                                      [k (if (nil? (get item k)) "" (str (get item k)))]))))))
(rf/reg-event-db :label-draft (fn [db [_ value]] (assoc db :label-draft value :label-feedback nil)))
(rf/reg-event-db :tag-draft (fn [db [_ value]] (assoc db :tag-draft value :label-feedback nil)))
(defn set-manual-fields
  "为手动更改的文本或连接保留首次原值，不将案例来源冒充字段来源。"
  [item values reason]
  (reduce-kv
   (fn [result field value]
     (if (= (get result field) value)
       result
       (let [previous (get-in result [:field_provenance field])
             original (or (:original_json previous) (js/JSON.stringify (clj->js (get result field))))
             origin (or (:original_origin previous) (:origin previous) "unknown")
             source (if (contains? previous :original_origin) (:original_source_reference previous) (:source_reference previous))]
         (-> result (assoc field value)
             (assoc-in [:field_provenance field]
                       (cond-> {:origin "manual" :original_json original :original_origin origin}
                         source (assoc :original_source_reference source)
                         (not (str/blank? reason)) (assoc :source_reference reason)))))))
   item values))

(rf/reg-event-db :boundary/draft
                 (fn [db [_ field value]]
                   (if (contains? #{:material :location :area} field)
                     (assoc-in db [:boundary-draft field] value) db)))

(rf/reg-event-db :boundary/apply
                 (fn [db _]
                   (let [{:keys [kind id]} (:selected-element db)
                         item (first (filter #(= id (:id %)) (get-in db [:case :streams])))
                         draft (:boundary-draft db)
                         material (str/trim (or (:material draft) ""))
                         location (str/trim (or (:location draft) ""))
                         area (or (:area draft) "")
                         fields (cond-> {} (not (str/blank? material)) (assoc :material material)
                                         (not (str/blank? location)) (assoc :location location)
                                         (not (str/blank? area)) (assoc :area area))
                         value (when (seq fields) (assoc fields :side (if (nil? (:from item)) "from" "to")))]
                     (cond
                       (not (true? (get-in db [:editor-server-features :boundary_description])))
                       (assoc db :boundary-message "当前服务不支持图外描述，请更新并重启服务。")
                       (or (not (legacy/supportsLegacyModel (clj->js (:case db))))
                           (not= kind "stream") (nil? item) (and (:from item) (:to item)))
                       (assoc db :boundary-message "请选择当前支持的模型中一端连接图外的物流。")
                       (or (> (count material) 200) (> (count location) 200)
                           (re-find #"[\r\n]" material) (re-find #"[\r\n]" location)
                           (not (contains? #{"" "ISBL" "OSBL"} area)))
                       (assoc db :boundary-message "物料及来源/去向须为不超过 200 字的单行文字；界区只能选择 ISBL 或 OSBL。")
                       (= (:boundary item) (when (seq value) value))
                       (assoc db :boundary-message "图外描述没有变化。")
                       :else
                       (-> db
                           (update-in [:case :streams]
                                      #(mapv (fn [stream]
                                               (if (= id (:id stream))
                                                 (let [updated (set-manual-fields stream {:boundary (when (seq value) value)}
                                                                                  (get-in db [:remote :reason]))]
                                                   (if (seq value) updated (dissoc updated :boundary))) stream)) %))
                           (assoc-in [:case :provenance :review_status] "unreviewed")
                           (cond-> (:pid db) (update-in [:pid :items] #(mapv (fn [candidate]
                                                                               (if (contains? #{"confirmed" "rejected"} (:status candidate))
                                                                                 (assoc candidate :status "needs-review" :reviewer nil) candidate)) %)))
                           (assoc :boundary-message "图外描述已更新；请检查并保存图纸版本。" :error nil)
                           (update :generation inc))))))

(rf/reg-event-db :unit-type/draft
                 (fn [db [_ value]] (assoc db :unit-type-draft value :unit-type-message nil)))

(rf/reg-event-db :unit-type/apply
                 (fn [db _]
                   (let [{:keys [kind id]} (:selected-element db) desired (:unit-type-draft db)
                         unit (first (filter #(= id (:id %)) (get-in db [:case :units])))
                         affected (keep (fn [stream]
                                          (when (or (= id (get-in stream [:from :unit_id])) (= id (get-in stream [:to :unit_id])))
                                            (str "stream:" (:id stream)))) (get-in db [:case :streams]))]
                     (cond
                       (not (legacy/supportsLegacyModel (clj->js (:case db))))
                       (assoc db :unit-type-message "当前编辑不支持此工艺模型版本或连接点；未修改模型。")
                       (or (not= kind "unit") (nil? unit) (not (some #(= desired (:value %)) (all-kinds db)))
                           (nil? (get (:mapping db) desired)))
                       (assoc db :unit-type-message "请选择已配置图例的设备类型。")
                       (= desired (:type unit)) (assoc db :unit-type-message "设备类型没有变化。")
                       (or (get-in db [:case :drawing_rules :unit_symbols id])
                           (get-in db [:case :drawing_rules :unit_symbols (keyword id)]))
                       (assoc db :unit-type-message "该设备有专属图例；请先恢复类型默认图例，再更改类型。")
                       :else
                       (-> db
                           (update-in [:case :units]
                                      #(mapv (fn [item]
                                               (if (= id (:id item))
                                                 (-> (set-manual-fields item {:type desired} "用户手动指定设备类型")
                                                     (update :ports (fn [ports] (mapv (fn [port]
                                                                                       (if (:symbol_binding port)
                                                                                         (-> (set-manual-fields port {:symbol_binding nil} "设备类型变更清除旧图例锚点")
                                                                                             (dissoc :symbol_binding))
                                                                                         port)) ports)))) item)) %))
                           (update :routes #(apply dissoc % affected))
                           (cond-> (map? (:pid_routes db)) (update :pid_routes #(apply dissoc % affected)))
                           (assoc-in [:case :schema_version] "0.2.0")
                           (assoc-in [:case :provenance :review_status] "unreviewed")
                           (cond-> (:pid db) (update-in [:pid :items] #(mapv (fn [item]
                                                                               (if (contains? #{"confirmed" "rejected"} (:status item))
                                                                                 (assoc item :status "needs-review" :reviewer nil) item)) %)))
                           (assoc :unit-type-message "类型已更新；原图例锚点和相关折点已清除，请重新核对端口并保存。")
                           (update :generation inc))))))

(defn apply-label-values [db kind id value tag reason]
  (let [path (case kind "unit" :units "stream" :streams nil)
        branch? (and (:branch-ai-trial? db) (pid-drag/supported? db) (= "0.3.0" (get-in db [:case :schema_version])))
        editable? (or branch? (legacy/supportsLegacyModel (clj->js (:case db))))
        items (get-in db [:case path])
        duplicate? (and (not (str/blank? tag))
                        (some #(and (not= id (:id %)) (:tag %)
                                    (= (str/upper-case tag) (str/upper-case (str/trim (:tag %))))) items))]
    (if (and editable? path (some #(= id (:id %)) items) (not (str/blank? value)) (not duplicate?))
      (-> db
          (update-in [:case path] #(mapv (fn [item]
                                           (if (= id (:id item))
                                             (set-manual-fields item {:name value :tag (not-empty tag)} reason)
                                             item)) %))
          (assoc-in [:case :provenance :review_status] "unreviewed")
          (cond-> (not branch?) (assoc-in [:case :schema_version] "0.2.0"))
          (cond-> (:pid db)
            (update-in [:pid :items] #(mapv (fn [item]
                                              (if (contains? #{"confirmed" "rejected"} (:status item))
                                                (assoc item :status "needs-review" :reviewer nil)
                                                item)) %)))
          (assoc :error nil :label-feedback {:ok? true :text "已应用名称/位号修改；保存图纸版本后随版本生效。"}))
      (assoc db :error nil :label-feedback
             {:ok? false :text (if editable? "请选择设备或物流并填写名称；同类位号不能重复。"
                                   "当前编辑不支持此工艺模型版本或连接点；未修改模型。")}))))

(rf/reg-event-db :apply-label
  (fn [db _]
    (apply-label-values db (get-in db [:selected-element :kind]) (get-in db [:selected-element :id])
                        (str/trim (:label-draft db)) (str/trim (or (:tag-draft db) "")) (get-in db [:remote :reason]))))

(defn- strip-candidate-mark
  "去掉历史名称末尾的“（候选）”；名称本身仍是待确认占位，保留原来源并注明。"
  [item]
  (let [name (str (:name item))]
    (if (str/ends-with? name "（候选）")
      (let [previous (or (get-in item [:field_provenance :name]) {:origin "assumption"})
            note "候选标记已清除，名称仍为待确认占位"
            source (str (:source_reference previous) (when (:source_reference previous) "；") note)]
        (-> item
            (assoc :name (str/replace name #"（候选）$" ""))
            (assoc-in [:field_provenance :name] (assoc previous :source_reference source))))
      item)))

(rf/reg-event-db :case/clear-candidate-marks
                 (fn [db _]
                   (let [model (:case db)
                         marked? (fn [items] (some #(str/ends-with? (str (:name %)) "（候选）") items))]
                     (if (and (legacy/supportsLegacyModel (clj->js model))
                              (or (marked? (:units model)) (marked? (:streams model))))
                       (-> db
                           (update-in [:case :units] #(mapv strip-candidate-mark %))
                           (update-in [:case :streams] #(mapv strip-candidate-mark %))
                           (assoc-in [:case :provenance :review_status] "unreviewed")
                           (assoc-in [:case :schema_version] "0.2.0")
                           (assoc :error nil :label-feedback {:ok? true :text "已清除全部“候选”标记；保存图纸版本后随版本生效。"}))
                       db))))
(rf/reg-event-db :process-draft
                 (fn [db [_ field value]] (assoc-in db [:process-draft field] value)))

(defn- input-number
  "读取可为空的数值输入，非法数字返回非有限值。"
  [value]
  (numeric/parseOptionalNumber (or value "")))

(defn set-manual-conditions
  "仅为实际修改的字段记录人工来源和首次原值，不推断旧来源。"
  [stream values reason]
  (reduce-kv
   (fn [item field value]
     (if (= (get item field) value)
       item
       (let [previous (get-in item [:field_provenance field])
             original (if (contains? previous :original_json)
                        {:original_json (:original_json previous)}
                        {:original_value (if (contains? previous :original_value) (:original_value previous) (get item field))})
             origin (or (:original_origin previous) (:origin previous) "unknown")]
         (-> item (assoc field value)
             (assoc-in [:field_provenance field]
                       (cond-> (merge {:origin "manual" :original_origin origin} original)
                         (not (str/blank? reason)) (assoc :source_reference reason)
                         (if (contains? previous :original_origin) (:original_source_reference previous) (:source_reference previous))
                         (assoc :original_source_reference (if (contains? previous :original_origin) (:original_source_reference previous) (:source_reference previous)))))))))
   stream values))

(def apply-process
                 (fn [db _]
                   (let [id (get-in db [:selected-element :id]) fields (:process-draft db)
                         temperature (input-number (:temperature_k fields)) pressure (input-number (:pressure_pa_abs fields))
                         mass (input-number (:mass_flow_kg_h fields))
                         bounded? (fn [x limit] (and (number? x) (js/Number.isFinite x) (<= 0 x limit)))
                         invalid? (or (and (some? temperature) (or (not (bounded? temperature 1.0e12)) (< temperature 0.000001)))
                                      (and (some? pressure) (or (not (bounded? pressure 1.0e15)) (< pressure 0.000001)))
                                      (and (some? mass) (not (bounded? mass 1.0e15))))
                         model (update (:case db) :streams #(mapv (fn [s] (if (= id (:id s))
                                                                               (set-manual-conditions s {:temperature_k temperature :pressure_pa_abs pressure :mass_flow_kg_h mass} (or (:process-source db) (get-in db [:remote :reason]))) s)) %))
                         balance (when (and (legacy/supportsLegacyModel (clj->js (:case db))) (not invalid?) (= "synthetic" (get-in model [:provenance :origin])))
                                   (js->clj (validation/checkSyntheticBalance (clj->js model))))]
                     (if (or (not (legacy/supportsLegacyModel (clj->js (:case db))))
                             (not= "stream" (get-in db [:selected-element :kind])) invalid? (seq balance))
                       (if-not (legacy/supportsLegacyModel (clj->js (:case db)))
                         (assoc db :error "当前编辑不支持此工艺模型版本或连接点；未修改模型。")
                         (assoc db :process-source nil :error (if (seq balance) "合成案例修改后质量不守恒，未应用。" "工况数值无效：温度和绝压不得小于 0.000001，质量流量须为非负数；数值须在允许范围且可安全表示，留空表示待定。")))
                       (-> db (assoc :case (-> model (assoc-in [:provenance :review_status] "unreviewed") (assoc :schema_version "0.2.0")) :error nil :process-source nil)
                           (cond-> (:pid db) (update-in [:pid :items] #(mapv (fn [item] (if (contains? #{"confirmed" "rejected"} (:status item)) (assoc item :status "needs-review" :reviewer nil) item)) %)))
                           (update :generation inc))))))

(rf/reg-event-db :apply-process apply-process)

(rf/reg-event-db :connection-draft
                 (fn [db [_ side value]] (assoc db (if (= side :from) :from-draft :to-draft) value)))

(defn- endpoint-from-draft
  "将下拉框值映射为具有指定方向的实际设备接口。"
  [model value direction]
  (when-not (= value "boundary")
    (first (for [unit (:units model) port (:ports unit)
                 :when (and (= direction (:direction port)) (= value (str (:id unit) "/" (:id port))))]
             {:unit_id (:id unit) :port_id (:id port)}))))

(def apply-connection
                 (fn [db _]
                   (let [id (get-in db [:selected-element :id]) model (:case db)
                         original (first (filter #(= id (:id %)) (:streams model)))
                         from (endpoint-from-draft model (:from-draft db) "out")
                         to (endpoint-from-draft model (:to-draft db) "in")
                         malformed? (or (and (not= "boundary" (:from-draft db)) (nil? from))
                                        (and (not= "boundary" (:to-draft db)) (nil? to)) (and (nil? from) (nil? to)))
                         used? (some (fn [s] (and (not= id (:id s)) (or (and from (= from (:from s))) (and to (= to (:to s)))))) (:streams model))
                         next-model (update model :streams #(mapv (fn [s] (if (= id (:id s)) (set-manual-fields s {:from from :to to} (get-in db [:remote :reason])) s)) %))
                         balance (when (and (legacy/supportsLegacyModel (clj->js model)) (= "synthetic" (get-in model [:provenance :origin])))
                                   (js->clj (validation/checkSyntheticBalance (clj->js next-model))))]
                     (cond
                       (not (legacy/supportsLegacyModel (clj->js model)))
                       (assoc db :error "当前编辑不支持此工艺模型版本或连接点；未修改模型。")
                       (or (not= "stream" (get-in db [:selected-element :kind])) (nil? original) malformed? used? (seq balance))
                       (assoc db :error (if (seq balance) "合成案例修改连接后质量不守恒，未应用。" "连接无效或接口已被其他物流占用。"))
                       (and (:boundary original)
                            (or (and (nil? (:from original)) (some? from))
                                (and (nil? (:to original)) (some? to))))
                       (assoc db :error "图外描述仍绑定原边界；请先清空图外描述，再修改该端点。")
                       (and (= from (:from original)) (= to (:to original)))
                       (assoc db :error nil :editor-message "连接未变化。")
                       :else
                       (-> db (assoc :case (-> next-model (assoc-in [:provenance :review_status] "unreviewed") (assoc :schema_version "0.2.0")) :error nil)
                           (update :routes dissoc (str "stream:" id))
                           (cond-> (map? (:pid_routes db)) (update :pid_routes dissoc (str "stream:" id)))
                           (cond-> (:pid db) (update-in [:pid :items] #(mapv (fn [item] (if (contains? #{"confirmed" "rejected"} (:status item)) (assoc item :status "needs-review" :reviewer nil) item)) %)))
                           (update :generation inc))))))

(rf/reg-event-db :apply-connection apply-connection)

(rf/reg-event-db :canvas/clear-measured
                 (fn [db [_ context]]
                   (if (pid-drag/layout-current? db context)
                     (assoc db :measured-positions nil :measured-sizes nil :auto-label-positions nil :auto-badge-positions nil) db)))
(rf/reg-event-db :canvas/auto-labels
                 (fn [db [_ context labels badges]]
                   (if (pid-drag/layout-current? db context) (assoc db :auto-label-positions labels :auto-badge-positions badges) db)))
(rf/reg-event-db :canvas/measured
                 (fn [db [_ context positions sizes]]
                   (if (pid-drag/layout-current? db context)
                     (assoc db :measured-positions (merge positions (select-keys (or (:positions db) {}) (keys positions)))
                            :measured-sizes sizes)
                     db)))

(def ^:private pfd-drag-error "图纸、选区或位置已变化，或坐标无效；本次 PFD 拖动未应用。")

(defn- reject-pfd-drag [db context]
  (if (pid-drag/same-surface? db context)
    (-> db (assoc :error pfd-drag-error :editor-message pfd-drag-error)
        (update :generation (fnil inc 0)))
    db))

(defn- clear-pid-cad-routes [db]
  (if (get-in db [:case :drawing_rules :pid_cad_route_streams])
    (update-in db [:case :drawing_rules] dissoc :pid_cad_route_streams)
    db))

(defn place-node [db id point]
  (-> db (assoc-in [:positions id] point) (assoc-in [:measured-positions id] point) clear-pid-cad-routes))

(defn- clear-pfd-drag-error [db]
  (cond-> db
    (= pfd-drag-error (:error db)) (assoc :error nil)
    (= pfd-drag-error (:editor-message db)) (assoc :editor-message nil)))

(rf/reg-event-db :move-node
                 (fn [db [_ context id x y]]
                   (if (and (pid-drag/current? db context) (pid-drag/supported? db) (= id (:node-id context))
                            (contains? (pid-drag/node-ids (:case db)) id) (pid-drag/point? x y)
                            (not (and (str/starts-with? id "unit:") (> (count (:selection context)) 1)
                                      (contains? (:selection context) (subs id 5))))
                            (= (:before context) (get-in db [:positions id])))
                     (-> db (place-node id {:x x :y y}) clear-pfd-drag-error)
                     (reject-pfd-drag db context))))

(rf/reg-event-db :move-nodes
                 (fn [db [_ context positions]]
                   (let [valid-ids (set (map #(str "unit:" (:id %)) (get-in db [:case :units])))
                         selected (set (:bulk-selection db)) expected (set (map #(str "unit:" %) selected))
                         valid-point? (fn [point] (and (map? point) (= #{:x :y} (set (keys point)))
                                                       (pid-drag/point? (:x point) (:y point))))]
                     (if (and (pid-drag/current? db context) (pid-drag/supported? db)
                              (= selected (:selection context)) (map? positions) (<= 2 (count positions) 100)
                              (= expected (set (keys positions))) (contains? expected (:node-id context)) (every? valid-ids (keys positions))
                              (every? valid-point? (vals positions)) (map? (:before-group context))
                              (= expected (set (keys (:before-group context))))
                              (every? #(= (get (:before-group context) %) (get-in db [:positions %])) (keys positions)))
                       (-> db (update :positions merge positions) (update :measured-positions merge positions) clear-pid-cad-routes clear-pfd-drag-error
                           (assoc :editor-message "已整体移动所选设备；物流连接和手工折点未改变，请重新检查布局。"))
                       (reject-pfd-drag db context)))))
(rf/reg-event-db :pid/move-base-node
                 (fn [db [_ context id x y]]
                   (let [model (:case db)
                         supported? (pid-drag/supported? db)
                         allowed (pid-drag/node-ids model)]
                     (if (and (pid-drag/current? db context) supported? (= id (:node-id context))
                              (contains? allowed id) (pid-drag/point? x y) (= (:before context) (get-in db [:positions id])))
                       (-> db (assoc-in [:positions id] {:x x :y y}) clear-pid-cad-routes (update :pfd-revision (fnil inc 0)))
                       (pid-drag/reject db context "图纸或位置已变化，或坐标无效；本次 P&ID 拖动未应用。")))))
(rf/reg-event-db :move-line
                 (fn [db [_ context id vertices]]
                   (if (and (pid-drag/current? db context) (pid-drag/supported? db) (= id (:node-id context))
                            (= (:before context) (get-in db [:routes id]))
                            (route-edit/validRoute (clj->js (:case db)) id (clj->js vertices)))
                     (-> db (assoc-in [:routes id] vertices) clear-pfd-drag-error)
                     (reject-pfd-drag db context))))
(rf/reg-event-db :pid/move-route
                 (fn [db [_ context id vertices]]
                   (let [remote (:remote db)
                         current? (and (= (:model context) (:case db))
                                       (= (:sheet context) (get-in db [:drawing_book :active_id]))
                                       (= (:drawing-id context) (:drawing-id remote))
                                       (= (:version context) (:drawing-base remote))
                                       (some? (:drawing-id remote)) (integer? (:drawing-base remote)) (pos? (:drawing-base remote))
                                       (= (:drawing-base remote) (:drawing-head remote)))
                         supported? (or (legacy/supportsLegacyModel (clj->js (:case db)))
                                        (and (= "0.3.0" (get-in db [:case :schema_version]))
                                             (vector? (get-in db [:case :junctions]))
                                             (true? (get-in db [:editor-server-features :formal_branch_model]))))]
                     (cond
                       (not current?) (if (and (= (:sheet context) (get-in db [:drawing_book :active_id]))
                                               (= (:drawing-id context) (:drawing-id remote)))
                                        (-> db (assoc :editor-message "图纸已变化，本次折点修改未应用；请重新选择物流。") (update :generation inc))
                                        db)
                       (not (true? (get-in db [:editor-server-features :pid_independent_routes])))
                       (-> db (assoc :editor-message "当前服务不支持 P&ID 独立路线，请更新并重启服务。") (update :generation inc))
                       (and supported? (route-edit/validRoute (clj->js (:case db)) id (clj->js vertices)))
                       (-> db (assoc :pid_routes (assoc (or (:pid_routes db) (:routes db) {}) id vertices))
                           (cond-> (get-in db [:case :drawing_rules :pid_cad_route_streams])
                             (update-in [:case :drawing_rules :pid_cad_route_streams] #(vec (remove #{(subs id 7)} %))))
                           (assoc :editor-message "已调整 P&ID 折点；PFD 折点和工艺连接不变，请检查并保存。"))
                       :else (-> db (assoc :editor-message "物流折点无效，已恢复原线路。") (update :generation inc))))))

(rf/reg-event-db :reset-stream-route
                 (fn [db [_ id]]
                   (let [key (str "stream:" id)]
                     (if (and (or (legacy/supportsLegacyModel (clj->js (:case db)))
                                  (and (= "0.3.0" (get-in db [:case :schema_version]))
                                       (vector? (get-in db [:case :junctions]))
                                       (true? (get-in db [:editor-server-features :formal_branch_model]))))
                              (some #(= id (:id %)) (get-in db [:case :streams]))
                              (contains? (:routes db) key))
                       (-> db (update :routes dissoc key)
                           (cond-> (get-in db [:case :drawing_rules :cad_route_streams]) (update-in [:case :drawing_rules :cad_route_streams] #(vec (remove #{id} %))))
                           (assoc :editor-message "已恢复该物流的自动走线；请检查路线并保存。")
                           (update :generation inc))
                       (assoc db :editor-message "当前物流没有可恢复的手工折点，或当前工作台不支持该图纸版本。")))))

(rf/reg-event-db :shift-stream-label
                 (fn [db [_ field amount]]
                   (let [{:keys [kind id]} (:selected-element db) key (str "stream:" id)
                         current (or (get-in db [:label_offsets key])
                                     (get-in db [:auto-label-positions key])
                                     (js->clj (diagram/defaultLabelPosition (clj->js (:case db)) (clj->js (:symbols db))
                                                                            (clj->js (:mapping db)) id) :keywordize-keys true))
                         limits (if (= field :distance) [0 1] [-1000 1000])
                         value (max (first limits) (min (second limits) (+ (get current field) amount)))]
                     (if (= kind "stream")
                       (-> db (assoc-in [:label_offsets key] (assoc current field value)) (update :generation inc))
                       db))))

(rf/reg-event-db :shift-stream-badge
                 (fn [db [_ amount]]
                   (let [{:keys [kind id]} (:selected-element db) key (str "stream:" id)
                         stream (first (filter #(= id (:id %)) (get-in db [:case :streams])))
                         current (or (get-in db [:label_offsets key]) (get-in db [:auto-label-positions key])
                                     (js->clj (diagram/defaultLabelPosition (clj->js (:case db)) (clj->js (:symbols db))
                                                                            (clj->js (:mapping db)) id) :keywordize-keys true))
                         distance (or (:badge_distance current) (get-in db [:auto-badge-positions key]) 0.5)]
                     (if (and (= kind "stream") (:tag stream) (true? (get-in db [:editor-server-features :stream_badge_position])))
                       (-> db (assoc-in [:label_offsets key] (assoc current :badge_distance (max 0 (min 1 (+ distance amount)))))
                           (update :generation inc))
                       db))))

(rf/reg-event-db :reset-stream-badge
                 (fn [db _]
                   (let [{:keys [kind id]} (:selected-element db) key (str "stream:" id)]
                     (if (and (= kind "stream") (contains? (get-in db [:label_offsets key]) :badge_distance)
                              (true? (get-in db [:editor-server-features :stream_badge_position])))
                       (-> db (update-in [:label_offsets key] dissoc :badge_distance) (update :generation inc))
                       db))))

(rf/reg-event-db :reset-layout
                 (fn [db _] (-> db (assoc :positions {} :routes {} :pid_routes nil :label_offsets {})
                                (cond-> (or (get-in db [:case :drawing_rules :cad_route_streams])
                                            (get-in db [:case :drawing_rules :pid_cad_route_streams]))
                                  (update-in [:case :drawing_rules] dissoc :cad_route_streams :pid_cad_route_streams))
                                (update :generation inc))))
(rf/reg-event-db :layout/summary
                 (fn [db [_ summary]] (if (= (:layout-summary db) summary) db (assoc db :layout-summary summary))))
(rf/reg-event-fx :download-case (fn [{:keys [db]} _] {:download-json (:case db)}))

(rf/reg-event-fx :install-pfd-symbols
                 (fn [{:keys [db]} _]
                   (let [existing (set (map :id (:symbols db)))
                         additions (remove #(contains? existing (:id %)) engineering-symbols)
                         symbols (into (:symbols db) additions)
                         mapping (merge (:mapping db) (dissoc default-mapping "other"))
                         library {:symbols symbols :mapping mapping :equipment_types (or (:equipment_types db) [])}]
                     (if (valid-library? library)
                       {:db (-> db (assoc :symbols symbols :mapping mapping :library-error nil) (update :generation inc))
                        :write-library library}
                       {:db (assoc db :library-error "参考图例标识已被其他类型使用，请先检查图例库。")}))))

(defn- clear-usage-declaration [db]
  (if (get-in db [:symbol-form :catalog :usage_declaration])
    (update-in db [:symbol-form :catalog] dissoc :usage_declaration) db))

(rf/reg-event-db :symbol-field
                 (fn [db [_ field value]]
                   (let [db (clear-usage-declaration db)
                         db (if (and (= field :shape) (not= value (get-in db [:symbol-form :shape])))
                              (update db :symbol-form dissoc :geometry_snapshot :vector_snapshot) db)]
                     (assoc-in db [:symbol-form field] value))))

(rf/reg-event-db :symbol-vector-text
                 (fn [db [_ index value]]
                   (if (and (string? value) (<= (count value) 200)
                            (get-in db [:symbol-form :vector_snapshot :elements index :field]))
                     (-> (clear-usage-declaration db)
                         (assoc-in [:symbol-form :vector_snapshot :elements index :text] value)
                         (assoc-in [:symbol-form :catalog :review_status] "unreviewed"))
                     db)))

(rf/reg-event-db :symbol-freeze-geometry
                 (fn [db _]
                   (if-let [snapshot (diagram/freezeSymbolGeometry (get-in db [:symbol-form :shape]))]
                     (-> (clear-usage-declaration db)
                         (assoc-in [:symbol-form :geometry_snapshot] (js->clj snapshot :keywordize-keys true)))
                     db)))
(rf/reg-event-db :symbol-catalog-field
                 (fn [db [_ field value]]
                   (-> (clear-usage-declaration db) (assoc-in [:symbol-form :catalog field] value)
                       (assoc-in [:symbol-form :catalog :review_status] "unreviewed"))))

(rf/reg-event-db :symbol-usage-declaration
                 (fn [db [_ status]]
                   (if (contains? #{"unconfirmed" "project-restricted" "project-allowed"} status)
                     (assoc-in db [:symbol-form :catalog :usage_declaration]
                               (cond-> {:status status} (= status "project-allowed")
                                       (assoc :covers (assoc (symbol-usage-basis (:symbol-form db))
                                                             :renderer_fingerprint symbol-fingerprint/rendererFingerprint)))) db)))

(rf/reg-event-db :symbol-port-add
                 (fn [db _] (update-in (clear-usage-declaration db) [:symbol-form :catalog :port_definitions] (fnil conj []) {:id "" :direction "in" :side "left" :offset 0.5})))
(rf/reg-event-db :symbol-port-remove
                 (fn [db [_ index]] (update-in (clear-usage-declaration db) [:symbol-form :catalog :port_definitions] #(vec (keep-indexed (fn [i p] (when (not= i index) p)) %)))))
(rf/reg-event-db :symbol-port-field
                 (fn [db [_ index field value]]
                   (if (contains? #{:id :direction :side :offset} field)
                     (assoc-in (clear-usage-declaration db) [:symbol-form :catalog :port_definitions index field] (if (= field :offset) (if (str/blank? value) nil (js/Number value)) value)) db)))

(rf/reg-event-db :edit-symbol
                 (fn [db [_ symbol]] (assoc db :symbol-form symbol :library-error nil)))
(rf/reg-event-db :new-symbol
                 (fn [db _] (assoc db :symbol-form empty-form :library-error nil)))
(defn- symbol-bound-kinds [db symbol-id]
  (let [cases (cons (:case db) (map #(get-in % [:snapshot :case]) (get-in db [:drawing_book :sheets])))]
    (for [model cases unit (:units model)
          :let [bindings (get-in model [:drawing_rules :unit_symbols])
                selected (or (get bindings (:id unit)) (get bindings (keyword (:id unit))))]
          :when (= symbol-id (:symbol_id selected))]
      (:type unit))))

(rf/reg-event-fx :save-symbol
                 (fn [{:keys [db]} [_ new-id]]
                   (let [form (:symbol-form db)
                         symbol (assoc form :id (or (:id form) new-id))
                         symbols (conj (vec (remove #(= (:id %) (:id symbol)) (:symbols db))) symbol)
                         library {:symbols symbols :mapping (:mapping db) :equipment_types (or (:equipment_types db) [])}]
                     (if (and (valid-library? library) (every? #(= (:kind symbol) %) (symbol-bound-kinds db (:id symbol))))
                       {:db (assoc db :symbols symbols :symbol-form empty-form :library-error nil)
                        :write-library library}
                       {:db (assoc db :library-error "图例字段、类型映射或已有设备专属绑定不匹配，请检查。")}))))
(rf/reg-event-fx :map-symbol
                 (fn [{:keys [db]} [_ kind id]]
                   (let [mapping (assoc (:mapping db) kind id)
                         library {:symbols (:symbols db) :mapping mapping :equipment_types (or (:equipment_types db) [])}]
                     (if (valid-library? library)
                       {:db (assoc db :mapping mapping :library-error nil) :write-library library}
                       {:db (assoc db :library-error "图例与设备类型不匹配。")}))))
(rf/reg-event-fx :delete-symbol
                 (fn [{:keys [db]} [_ id]]
                   (if (or (some #{id} (vals (:mapping db))) (seq (symbol-bound-kinds db id)))
                     {:db (assoc db :library-error "该图例正在用于类型映射或设备专属绑定，请先解除绑定。")}
                     (let [symbols (vec (remove #(= (:id %) id) (:symbols db)))
                           library {:symbols symbols :mapping (:mapping db) :equipment_types (or (:equipment_types db) [])}]
                       {:db (assoc db :symbols symbols :symbol-form empty-form :library-error nil)
                        :write-library library}))))

(rf/reg-event-db :type/form
                 (fn [db [_ field value]]
                   (if (contains? #{:id :label :shape} field) (assoc-in db [:type-form field] value) db)))

(rf/reg-event-db :type/edit
                 (fn [db [_ id]]
                   (if-let [entry (first (filter #(= id (:id %)) (:equipment_types db)))]
                     (assoc db :type-form (assoc entry :editing? true :shape "rect") :library-error nil) db)))

(rf/reg-event-db :type/cancel
                 (fn [db _] (assoc db :type-form {:id "" :label "" :shape "rect"} :library-error nil)))

(rf/reg-event-fx :type/add
                 (fn [{:keys [db]} [_ symbol-id]]
                   (let [{:keys [id label shape editing?]} (:type-form db)
                         id (str/trim (or id "")) label (str/trim (or label ""))
                         extra (or (:equipment_types db) []) existing (some #(= id (:id %)) extra)
                         occupied (set (map #(str/lower-case (:value %)) (all-kinds db)))
                         valid? (and (boolean (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" id))
                                     (not (str/blank? label)) (<= (count label) 100))]
                     (cond
                       (not valid?) {:db (assoc db :library-error "类型编码须为字母、数字、点、下划线或连字符；名称不能为空。")}
                       (and editing? (not existing)) {:db (assoc db :library-error "该类型已不存在，请重新选择。")}
                       (and (not editing?) (contains? occupied (str/lower-case id))) {:db (assoc db :library-error "类型编码已存在。")}
                       (and (not editing?) (>= (count extra) 100)) {:db (assoc db :library-error "自定义类型最多 100 个。")}
                       :else
                       (let [types (if editing? (mapv #(if (= id (:id %)) (assoc % :label label) %) extra)
                                       (conj extra {:id id :label label}))
                             symbol {:id symbol-id :kind id :name label
                                     :shape shape :color "#ffffff" :source "用户新增示意图例，待审核"}
                             symbols (if editing? (:symbols db) (conj (:symbols db) symbol))
                             mapping (if editing? (:mapping db) (assoc (:mapping db) id symbol-id))
                             library {:symbols symbols :mapping mapping :equipment_types types}]
                         (if (valid-library? library)
                           {:db (-> db (assoc :equipment_types types :symbols symbols :mapping mapping
                                              :type-form {:id "" :label "" :shape "rect"} :library-error nil
                                              :library-message "设备类型及默认图例已保存到本地草稿；请保存图例版本。")
                                    (cond-> (not editing?) (assoc :symbol-form (assoc empty-form :kind id)))
                                    (update :generation inc))
                            :write-library library}
                           {:db (assoc db :library-error "类型或图例无效，请检查输入。")}))))))

(rf/reg-event-fx :type/delete
                 (fn [{:keys [db]} [_ id]]
                   (let [extra (or (:equipment_types db) [])
                         target (first (filter #(= id (:id %)) extra))
                         symbols-for-type (filter #(= id (:kind %)) (:symbols db))
                         used? (or (some #(= id (:type %)) (get-in db [:case :units]))
                                   (some (fn [sheet] (some #(= id (:type %)) (get-in sheet [:snapshot :case :units])))
                                         (get-in db [:drawing_book :sheets])))]
                     (cond
                       (nil? target) {:db (assoc db :library-error "内置类型不能删除，或自定义类型不存在。")}
                       used? {:db (assoc db :library-error "当前图册有设备使用此类型，请先调整设备类型。历史版本不受影响。")}
                       (> (count symbols-for-type) 1) {:db (assoc db :library-error "请先删除该类型的其他图例，仅保留默认图例。")}
                       :else (let [types (vec (remove #(= id (:id %)) extra))
                                   symbols (vec (remove #(= id (:kind %)) (:symbols db)))
                                   mapping (dissoc (:mapping db) id)
                                   library {:symbols symbols :mapping mapping :equipment_types types}]
                               (if (valid-library? library)
                                 {:db (-> db (assoc :equipment_types types :symbols symbols :mapping mapping
                                                    :type-form {:id "" :label "" :shape "rect"} :library-error nil
                                                    :library-message "类型已从当前图例草稿移除；历史版本保持原样。")
                                          (cond-> (= id (get-in db [:symbol-form :kind])) (assoc :symbol-form empty-form))
                                          (update :generation inc))
                                  :write-library library}
                                 {:db (assoc db :library-error "无法移除类型，请检查图例映射。")}))))))

(defn missing-symbol-types
  "返回当前案例与图册各页中尚未映射图例的设备类型，附代表名称；不阻塞加载。"
  [db]
  (let [mapped (set (keys (:mapping db)))
        units (concat (get-in db [:case :units])
                      (mapcat #(get-in % [:snapshot :case :units]) (get-in db [:drawing_book :sheets])))]
    (->> units
         (remove #(contains? mapped (:type %)))
         (group-by :type)
         (map (fn [[t us]] {:kind t :name (:name (first us))}))
         (sort-by :kind)
         vec)))

(rf/reg-event-fx :symbol-ai/generate
                 (fn [{:keys [db]} [_ items]]
                   (let [items (vec (filter #(and (string? (:kind %)) (not (str/blank? (:name %)))) items))]
                     (cond
                       (not (get-in db [:ai-config :enabled]))
                       {:db (assoc db :symbol-ai-message "尚未配置模型服务，无法生成补缺图例；可手工新增图例。")}
                       (:symbol-ai-busy? db) {:db db}
                       (empty? items) {:db (assoc db :symbol-ai-message "没有需要生成图例的设备类型。")}
                       (> (count items) 20) {:db (assoc db :symbol-ai-message "一次最多生成 20 个类型，请分批生成。")}
                       :else {:db (assoc db :symbol-ai-busy? true :symbol-ai-message nil)
                              :http {:url "/api/ai/symbol-proposal" :method "POST"
                                     :body {:items (mapv #(select-keys % [:kind :name]) items)}
                                     :success [:symbol-ai/result (set (map :kind items))]
                                     :failure [:symbol-ai/failed]}}))))

(rf/reg-event-db :symbol-ai/result
                 (fn [db [_ requested result]]
                   (let [drafts (->> (:symbols result)
                                     (filter #(and (map? %) (contains? requested (:kind %))
                                                   (or (and (= "path" (:shape %)) (string? (:path %)) (<= 1 (count (:path %)) 2000))
                                                       (string? (:error %)))))
                                     (map #(select-keys % [:kind :name :shape :path :source :error]))
                                     vec)
                         kept (vec (remove #(contains? (set (map :kind drafts)) (:kind %)) (or (:symbol-ai-drafts db) [])))]
                     (-> db
                         (assoc :symbol-ai-busy? false)
                         (assoc :symbol-ai-drafts (into kept drafts))
                         (assoc :symbol-ai-message (cond
                                                     (empty? drafts) "模型未返回可用图形；可重试或手工绘制。"
                                                     (some :error drafts) "部分类型未能生成有效图形，可重试或手工绘制。"
                                                     :else nil))))))

(rf/reg-event-db :symbol-ai/failed
                 (fn [db [_ error]]
                   (-> db (assoc :symbol-ai-busy? false
                                 :symbol-ai-message (get-in error [:error :message] "补缺图例生成失败")))))

(rf/reg-event-db :symbol-ai/edit-name
                 (fn [db [_ kind name]]
                   (if (and (string? name) (<= (count name) 100))
                     (update db :symbol-ai-drafts #(vec (map (fn [d] (if (= kind (:kind d)) (assoc d :name name) d)) (or % []))))
                     db)))

(rf/reg-event-db :symbol-ai/dismiss
                 (fn [db [_ kind]]
                   (update db :symbol-ai-drafts #(vec (remove (fn [d] (= kind (:kind d))) (or % []))))))

(defn- accept-ai-draft
  "把单个 AI 补缺草稿登记为新图例并完成类型映射；AI 图例始终标记为待审核，不覆盖已有映射。"
  [db draft]
  (let [kind (:kind draft) name (str/trim (or (:name draft) ""))]
    (cond
      (:error draft) {:error (str kind "：没有有效图形，未加入。")}
      (str/blank? name) {:error (str kind "：名称不能为空。")}
      (contains? (:mapping db) kind) {:error (str kind "：已有图例映射，未覆盖。")}
      :else
      (let [id (str "ai-" kind "-" (subs (str (random-uuid)) 0 8))
            extra (or (:equipment_types db) [])
            types (if (some #(= kind (:id %)) extra) extra (conj extra {:id kind :label name}))
            symbol {:id id :kind kind :name name :shape "path" :path (:path draft)
                    :color "#ffffff" :source (:source draft) :catalog {:review_status "unreviewed"}}
            symbols (conj (:symbols db) symbol)
            mapping (assoc (:mapping db) kind id)
            library {:symbols symbols :mapping mapping :equipment_types types}]
        (if (valid-library? library)
          {:db (-> db (assoc :equipment_types types :symbols symbols :mapping mapping) (update :generation inc))
           :library library}
          {:error (str kind "：未通过图例库校验，未加入。")})))))

(rf/reg-event-fx :symbol-ai/accept
                 (fn [{:keys [db]} [_ kind]]
                   (if-let [draft (first (filter #(= kind (:kind %)) (:symbol-ai-drafts db)))]
                     (let [{:keys [db library error]} (accept-ai-draft db draft)]
                       (if error
                         {:db (assoc db :symbol-ai-message error)}
                         {:db (-> db (update :symbol-ai-drafts #(vec (remove (fn [d] (= kind (:kind d))) (or % []))))
                                  (assoc :symbol-ai-message (str "已加入 AI 图例并映射 " kind "；来源标注为待工程核对，请保存图例版本。")))
                          :write-library library}))
                     {:db db})))

(rf/reg-event-fx :symbol-ai/accept-all
                 (fn [{:keys [db]} _]
                   (let [step (fn [acc draft]
                                (if (or (:error draft) (str/blank? (str/trim (or (:name draft) ""))) (contains? (:mapping (:db acc)) (:kind draft)))
                                  (update acc :skipped conj (:kind draft))
                                  (let [r (accept-ai-draft (:db acc) draft)]
                                    (if (:error r)
                                      (update acc :skipped conj (:kind draft))
                                      (-> acc (assoc :db (:db r) :library (:library r)) (update :accepted conj (:kind draft)))))))
                         result (reduce step {:db db :library nil :accepted [] :skipped []} (or (:symbol-ai-drafts db) []))
                         accepted (:accepted result)
                         final-db (-> (:db result)
                                      (update :symbol-ai-drafts #(vec (remove (fn [d] (some #{(:kind d)} accepted)) (or % []))))
                                      (assoc :symbol-ai-message
                                             (cond
                                               (and (seq accepted) (seq (:skipped result))) (str "已加入 " (count accepted) " 个 AI 图例；" (count (:skipped result)) " 个跳过（无有效图形或已有映射）；请保存图例版本。")
                                               (seq accepted) (str "已加入 " (count accepted) " 个 AI 图例，来源标注为待工程核对；请保存图例版本。")
                                               :else "没有可加入的图例；请先生成有效图形。")))]
                     (cond-> {:db final-db}
                       (:library result) (assoc :write-library (:library result))))))

(rf/reg-sub :app (fn [db _] db))
