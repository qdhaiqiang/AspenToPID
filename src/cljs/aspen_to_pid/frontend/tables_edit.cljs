(ns aspen-to-pid.frontend.tables-edit
  "设备与物流表的草稿编辑模式：值与依据成对写入草稿，图面即时同步，保存图纸版本后冻结。"
  (:require [aspen-to-pid.frontend.design-conditions :as dc]
            [aspen-to-pid.frontend.engineering-specs :as specs]
            [aspen-to-pid.frontend.state :as state]
            [clojure.string :as str]
            [re-frame.core :as rf]
            ["./legacy-model-guard.js" :as legacy]
            ["./numeric-input.js" :as numeric]))

(defn- text-or-empty [value] (if (some? value) (str value) ""))

(defn- provenance-source [item field]
  (or (get-in item [:field_provenance field :source_reference]) ""))

(defn- unit-form [unit]
  {:design (dc/values-for unit) :specs (specs/values-for unit)})

(defn- stream-form [stream]
  {:temperature_k {:value (text-or-empty (:temperature_k stream))
                   :source_reference (provenance-source stream :temperature_k)}
   :pressure_pa_abs {:value (text-or-empty (:pressure_pa_abs stream))
                     :source_reference (provenance-source stream :pressure_pa_abs)}
   :mass_flow_kg_h {:value (text-or-empty (:mass_flow_kg_h stream))
                    :source_reference (provenance-source stream :mass_flow_kg_h)}
   :boundary {:material (or (get-in stream [:boundary :material]) "")
              :location (or (get-in stream [:boundary :location]) "")
              :area (or (get-in stream [:boundary :area]) "")
              :source_reference (provenance-source stream :boundary)}})

(defn- initial-state [db]
  {:open? true :sheet (get-in db [:drawing_book :active_id])
   :unit-forms (into {} (map (fn [unit] [(:id unit) (unit-form unit)]) (get-in db [:case :units])))
   :stream-forms (into {} (map (fn [stream] [(:id stream) (stream-form stream)]) (get-in db [:case :streams])))
   :errors {} :message nil})

(rf/reg-event-db :tables-edit/toggle
  (fn [db _]
    (if (get-in db [:tables-edit :open?])
      (assoc db :tables-edit {:open? false})
      (if (:case db)
        (assoc db :tables-edit (initial-state db))
        db))))

(rf/reg-event-db :tables-edit/refresh
  (fn [db _]
    (if (:case db)
      (assoc db :tables-edit (assoc (initial-state db) :message "已按当前草稿重新填写，未应用的修改已放弃。"))
      db)))

(rf/reg-event-db :tables-edit/unit-field
  (fn [db [_ unit-id section field part value]]
    (assoc-in db [:tables-edit :unit-forms unit-id section field part] value)))

(rf/reg-event-db :tables-edit/stream-field
  (fn [db [_ stream-id field part value]]
    (assoc-in db [:tables-edit :stream-forms stream-id field part] value)))

(rf/reg-event-db :tables-edit/boundary-field
  (fn [db [_ stream-id part value]]
    (assoc-in db [:tables-edit :stream-forms stream-id :boundary part] value)))

(defn- parse-bounded
  "空白为待定（nil）；非空必须是范围内的有效数值。"
  [text label minimum maximum]
  (let [trimmed (str/trim (or text ""))]
    (when-not (str/blank? trimmed)
      (let [value (numeric/parseOptionalNumber trimmed)]
        (when-not (and (js/Number.isFinite value) (<= minimum value maximum))
          (throw (js/Error. (str label "须为 " minimum "–" maximum " 之间的有效数值，留空为待定。"))))
        value))))

(defn- apply-unit-form
  "把一台设备的设计条件与工程规格表单写入设备；表单缺失时保持原样，不静默清空。"
  [unit form]
  (if (nil? form)
    unit
    (let [conditions (into {} (keep #(dc/parse-entry (:design form) %) dc/fields))
          spec-entries (into {} (keep #(specs/parse-entry (:specs form) %) (specs/fields-for (:type unit))))
          with-design (if (seq conditions) (assoc unit :design_conditions conditions) (dissoc unit :design_conditions))]
      (if (seq spec-entries) (assoc with-design :engineering_specs spec-entries) (dissoc with-design :engineering_specs)))))

(defn- parse-boundary
  "校验图外表单；全空表示清除图外描述。"
  [stream form]
  (let [material (str/trim (or (:material form) ""))
        location (str/trim (or (:location form) ""))
        area (or (:area form) "")]
    (when (and (:from stream) (:to stream) (or (seq material) (seq location) (seq area)))
      (throw (js/Error. "两端均已连接，不能填写图外描述。")))
    (when (or (> (count material) 200) (> (count location) 200)
              (re-find #"[\r\n]" material) (re-find #"[\r\n]" location)
              (not (contains? #{"" "ISBL" "OSBL"} area)))
      (throw (js/Error. "图外物料及来源/去向须为不超过 200 字的单行文字；界区只能选择 ISBL 或 OSBL。")))
    (let [fields (cond-> {} (seq material) (assoc :material material)
                          (seq location) (assoc :location location)
                          (seq area) (assoc :area area))]
      (when (seq fields) (assoc fields :side (if (nil? (:from stream)) "from" "to"))))))

(defn- apply-stream-form
  "把一条物流的工况与图外表单写入物流；逐字段记录人工来源，表单缺失时保持原样。"
  [stream form boundary-editable?]
  (if (nil? form)
    stream
    (let [temperature (parse-bounded (get-in form [:temperature_k :value]) "温度" 0.000001 1.0e12)
          pressure (parse-bounded (get-in form [:pressure_pa_abs :value]) "压力" 0.000001 1.0e15)
          mass (parse-bounded (get-in form [:mass_flow_kg_h :value]) "质量流量" 0 1.0e15)
          with-conditions (-> stream
                              (state/set-manual-conditions {:temperature_k temperature}
                                                           (get-in form [:temperature_k :source_reference]))
                              (state/set-manual-conditions {:pressure_pa_abs pressure}
                                                           (get-in form [:pressure_pa_abs :source_reference]))
                              (state/set-manual-conditions {:mass_flow_kg_h mass}
                                                           (get-in form [:mass_flow_kg_h :source_reference])))
          boundary (when boundary-editable? (parse-boundary stream (:boundary form)))]
      (if (and boundary-editable? (not= (:boundary stream) boundary))
        (let [updated (state/set-manual-fields with-conditions {:boundary boundary}
                                               (get-in form [:boundary :source_reference]))]
          (if boundary updated (dissoc updated :boundary)))
        with-conditions))))

(defn- needs-review-items [items]
  (mapv (fn [item] (if (contains? #{"confirmed" "rejected"} (:status item))
                     (assoc item :status "needs-review" :reviewer nil) item)) items))

(rf/reg-event-db :tables-edit/apply-all
  (fn [db _]
    (let [case (:case db) edit (:tables-edit db)]
      (cond
        (not (legacy/supportsLegacyModel (clj->js case)))
        (assoc-in db [:tables-edit :message] "当前编辑不支持此工艺模型版本或连接点；未修改模型。")
        (not= (:sheet edit) (get-in db [:drawing_book :active_id]))
        (assoc-in db [:tables-edit :message] "图页已切换；请返回后重新打开编辑模式。")
        :else
        (let [boundary-editable? (true? (get-in db [:editor-server-features :boundary_description]))
              unit-results (map (fn [unit]
                                  (try {:id (:id unit) :after (apply-unit-form unit (get-in edit [:unit-forms (:id unit)])) :before unit}
                                       (catch :default error {:id (:id unit) :error (.-message error)})))
                                (:units case))
              stream-results (map (fn [stream]
                                    (try {:id (:id stream) :after (apply-stream-form stream (get-in edit [:stream-forms (:id stream)]) boundary-editable?) :before stream}
                                         (catch :default error {:id (:id stream) :error (.-message error)})))
                                  (:streams case))
              errors (into {} (keep (fn [{:keys [id error]}] (when error [id error]))
                                    (concat unit-results stream-results)))
              changed-units (into {} (keep (fn [{:keys [id before after]}] (when (and after (not= before after)) [id after])) unit-results))
              changed-streams (into {} (keep (fn [{:keys [id before after]}] (when (and after (not= before after)) [id after])) stream-results))
              changed? (or (seq changed-units) (seq changed-streams))
              next-case (cond-> case
                          (seq changed-units) (update :units #(mapv (fn [unit] (get changed-units (:id unit) unit)) %))
                          (seq changed-streams) (update :streams #(mapv (fn [stream] (get changed-streams (:id stream) stream)) %)))
              next-case (if changed?
                          (-> next-case (assoc :schema_version "0.2.0")
                              (assoc-in [:provenance :review_status] "unreviewed"))
                          next-case)
              summary (cond
                        (and (not changed?) (empty? errors)) "没有修改。"
                        (empty? errors) (str "已应用 " (count changed-units) " 台设备、" (count changed-streams)
                                             " 条物流到草稿；图面已同步，请保存图纸版本。")
                        :else (str "已应用 " (count changed-units) " 台设备、" (count changed-streams)
                                   " 条物流；" (count errors) " 行有误未应用，修正后重新应用。"))]
          (-> db
              (assoc :case next-case)
              (cond-> (and changed? (:pid db)) (update-in [:pid :items] needs-review-items))
              (cond-> changed? (update :generation (fnil inc 0)))
              (update :tables-edit
                      (fn [te]
                        (let [failed (set (keys errors))]
                          (assoc te
                                 :errors errors :message summary
                                 :unit-forms (into {} (map (fn [unit] [(:id unit) (if (contains? failed (:id unit))
                                                                                           (get-in te [:unit-forms (:id unit)])
                                                                                           (unit-form unit))])
                                                           (:units next-case)))
                                 :stream-forms (into {} (map (fn [stream] [(:id stream) (if (contains? failed (:id stream))
                                                                                              (get-in te [:stream-forms (:id stream)])
                                                                                              (stream-form stream))])
                                                             (:streams next-case)))))))))))))

(defn- unit-row [unit form]
  (let [type-label (or (:label (first (filter #(= (:value %) (:type unit)) state/kinds))) (:type unit))
        spec-fields (specs/fields-for (:type unit))
        registered (count (filter (fn [[field]] (some? (get-in unit [:engineering_specs field]))) spec-fields))]
    [:tr
     [:td (or (:tag unit) "待定")]
     [:td (:name unit)]
     [:td type-label]
     (for [field [:temperature_k :pressure_pa_abs]]
       ^{:key (name field)}
       [:<>
        [:td [:input {:type "text" :inputMode "decimal" :placeholder "待定" :aria-label (str (:name unit) " " (name field))
                      :value (get-in form [:design field :value])
                      :on-change #(rf/dispatch-sync [:tables-edit/unit-field (:id unit) :design field :value (.. % -target -value)])}]]
        [:td [:input {:type "text" :max-length 500 :placeholder "来源依据" :aria-label (str (:name unit) " " (name field) " 依据")
                      :value (get-in form [:design field :source_reference])
                      :on-change #(rf/dispatch-sync [:tables-edit/unit-field (:id unit) :design field :source_reference (.. % -target -value)])}]]])
     [:td [:input {:type "text" :max-length 120 :placeholder "待定" :aria-label (str (:name unit) " 主体材质")
                   :value (get-in form [:specs :material :value])
                   :on-change #(rf/dispatch-sync [:tables-edit/unit-field (:id unit) :specs :material :value (.. % -target -value)])}]]
     [:td [:input {:type "text" :max-length 500 :placeholder "来源依据" :aria-label (str (:name unit) " 材质依据")
                   :value (get-in form [:specs :material :source_reference])
                   :on-change #(rf/dispatch-sync [:tables-edit/unit-field (:id unit) :specs :material :source_reference (.. % -target -value)])}]]
     [:td
      [:details.tables-edit-specs
       [:summary (str "工程规格（已登记 " registered " 项）")]
       (for [[field label mode] spec-fields]
         ^{:key (name field)}
         [:div.tables-edit-spec-row
          [:span.tables-edit-spec-label label]
          [:input {:type "text" :inputMode (if (= mode :text) "text" "decimal") :placeholder "待定"
                   :aria-label (str (:name unit) " " label)
                   :value (get-in form [:specs field :value])
                   :on-change #(rf/dispatch-sync [:tables-edit/unit-field (:id unit) :specs field :value (.. % -target -value)])}]
          [:input {:type "text" :max-length 500 :placeholder "来源依据" :aria-label (str (:name unit) " " label " 依据")
                   :value (get-in form [:specs field :source_reference])
                   :on-change #(rf/dispatch-sync [:tables-edit/unit-field (:id unit) :specs field :source_reference (.. % -target -value)])}]])]]]))

(defn- stream-row [stream form boundary-editable?]
  (let [boundary-locked? (and (:from stream) (:to stream))]
    [:tr
     [:td (or (:tag stream) "待定")]
     [:td (:name stream)]
     (for [field [:temperature_k :pressure_pa_abs :mass_flow_kg_h]]
       ^{:key (name field)}
       [:<>
        [:td [:input {:type "text" :inputMode "decimal" :placeholder "待定" :aria-label (str (:name stream) " " (name field))
                      :value (get-in form [field :value])
                      :on-change #(rf/dispatch-sync [:tables-edit/stream-field (:id stream) field :value (.. % -target -value)])}]]
        [:td [:input {:type "text" :max-length 500 :placeholder "来源依据（可留空）" :aria-label (str (:name stream) " " (name field) " 依据")
                      :value (get-in form [field :source_reference])
                      :on-change #(rf/dispatch-sync [:tables-edit/stream-field (:id stream) field :source_reference (.. % -target -value)])}]]])
     [:td [:input {:type "text" :max-length 200 :placeholder (if boundary-locked? "两端已连接" "图外物料")
                   :disabled (or boundary-locked? (not boundary-editable?)) :aria-label (str (:name stream) " 图外物料")
                   :value (get-in form [:boundary :material])
                   :on-change #(rf/dispatch-sync [:tables-edit/boundary-field (:id stream) :material (.. % -target -value)])}]]
     [:td [:input {:type "text" :max-length 200 :placeholder (if boundary-locked? "两端已连接" "来源或去向")
                   :disabled (or boundary-locked? (not boundary-editable?)) :aria-label (str (:name stream) " 图外来源或去向")
                   :value (get-in form [:boundary :location])
                   :on-change #(rf/dispatch-sync [:tables-edit/boundary-field (:id stream) :location (.. % -target -value)])}]]
     [:td [:select {:disabled (or boundary-locked? (not boundary-editable?)) :aria-label (str (:name stream) " 图外界区")
                    :value (get-in form [:boundary :area])
                    :on-change #(rf/dispatch-sync [:tables-edit/boundary-field (:id stream) :area (.. % -target -value)])}
           [:option {:value ""} "待定"] [:option {:value "ISBL"} "ISBL"] [:option {:value "OSBL"} "OSBL"]]]
     [:td [:input {:type "text" :max-length 500 :placeholder "来源依据（可留空）"
                   :disabled (or boundary-locked? (not boundary-editable?)) :aria-label (str (:name stream) " 图外描述依据")
                   :value (get-in form [:boundary :source_reference])
                   :on-change #(rf/dispatch-sync [:tables-edit/boundary-field (:id stream) :source_reference (.. % -target -value)])}]]]))

(defn editor
  "草稿编辑视图：设备表与物流表的可编辑形态，全部应用后写入草稿。"
  [db]
  (let [case (:case db) edit (:tables-edit db)
        branch? (and (= "0.3.0" (:schema_version case))
                     (true? (get-in db [:editor-server-features :formal_branch_model])))
        boundary-editable? (true? (get-in db [:editor-server-features :boundary_description]))]
    (if (not= (:sheet edit) (get-in db [:drawing_book :active_id]))
      [:div.tables-edit
       [:p.table-notice "图页已切换，编辑表单仍属于之前的图页。"]
       [:div.form-actions
        [:button {:on-click #(rf/dispatch [:tables-edit/refresh])} "按当前图页重新填写"]]]
    [:div.tables-edit
     [:p.table-notice "编辑写入当前草稿：应用后图面即时更新，保存图纸版本后表格冻结；依据随值写入字段来源。留空为待定，清空已填值即恢复待定。组分质量分数请用“补充物流数据”面板或 CSV 导入。"]
     (when branch? [:p.error-message {:role "alert"} "支路图纸请在绘图依据的支路临时预览中修改，表格编辑不可用。"])
     (when-not boundary-editable? [:p.hint "当前服务不支持图外描述编辑，图外列已锁定；请更新并重启服务。"])
     [:section.generated-table
      [:div.generated-table-heading
       [:div [:h3 "设备表（草稿编辑）"] [:span.hint (str (count (:units case)) " 台设备")]]]
      [:div.generated-table-scroll
       [:table
        [:thead [:tr [:th "位号"] [:th "名称"] [:th "类型"]
                 [:th "设计温度 (K)"] [:th "温度依据"] [:th "设计压力 (Pa，绝压)"] [:th "压力依据"]
                 [:th "主体材质"] [:th "材质依据"] [:th "工程规格"]]]
        [:tbody (for [unit (:units case)]
                  ^{:key (:id unit)} [unit-row unit (get-in edit [:unit-forms (:id unit)])])]]]]
     [:section.generated-table
      [:div.generated-table-heading
       [:div [:h3 "物流表（草稿编辑）"] [:span.hint (str (count (:streams case)) " 条物流")]]]
      [:div.generated-table-scroll
       [:table
        [:thead [:tr [:th "位号"] [:th "名称"]
                 [:th "温度 (K)"] [:th "温度依据"] [:th "压力 (Pa，绝压)"] [:th "压力依据"] [:th "质量流量 (kg/h)"] [:th "流量依据"]
                 [:th "图外物料"] [:th "图外来源或去向"] [:th "图外界区"] [:th "图外依据"]]]
        [:tbody (for [stream (:streams case)]
                  ^{:key (:id stream)} [stream-row stream (get-in edit [:stream-forms (:id stream)]) boundary-editable?])]]]]
     [:div.form-actions
      [:button {:disabled branch? :on-click #(rf/dispatch [:tables-edit/apply-all])} "全部应用到草稿"]
      [:button {:on-click #(rf/dispatch [:tables-edit/refresh])} "放弃未应用修改"]]
     (when-let [message (:message edit)] [:p.table-notice {:role "status"} message])
     (for [[entity-id error] (:errors edit)]
       ^{:key entity-id} [:p.error-message {:role "alert"} (str entity-id "：" error)])])))
