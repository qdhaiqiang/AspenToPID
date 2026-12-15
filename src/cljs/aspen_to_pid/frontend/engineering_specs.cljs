(ns aspen-to-pid.frontend.engineering-specs
  "登记设备施工级工程规格（材质、尺寸、内件、重量等）及来源，不由几何或工况推断。"
  (:require [clojure.string :as str] [re-frame.core :as rf]
            ["./numeric-input.js" :as numeric] ["./legacy-model-guard.js" :as legacy]))

(def field-catalog
  "字段目录：类型、录入方式与适用设备类型；nil 表示全部类型适用。"
  [[:material "主体材质" :text nil]
   [:inner_diameter_mm "设备内径 (mm)" :number #{"distillation-column" "vessel"}]
   [:tangent_height_mm "切线间高度 (mm)" :number #{"distillation-column" "vessel"}]
   [:length_mm "筒体长度 (mm)" :number #{"vessel"}]
   [:volume_m3 "容积 (m³)" :number #{"distillation-column" "vessel" "other"}]
   [:tray_count "塔板数 (块)" :integer #{"distillation-column"}]
   [:tray_spacing_mm "塔板间距 (mm)" :number #{"distillation-column"}]
   [:packing_height_mm "填料层高度 (mm)" :number #{"distillation-column"}]
   [:heat_exchange_area_m2 "换热面积 (m²)" :number #{"heat-exchanger"}]
   [:rated_flow_m3_h "额定体积流量 (m³/h)" :number #{"pump" "other"}]
   [:head_m "扬程 (m)" :number #{"pump"}]
   [:motor_power_kw "电机功率 (kW)" :number #{"pump" "other"}]
   [:weight_empty_kg "设备空重 (kg)" :number nil]
   [:weight_operating_kg "操作重量 (kg)" :number nil]])

(defn fields-for
  "按设备类型筛选适用字段；未知类型显示全目录。"
  [unit-type]
  (filter (fn [[_ _ _ kinds]] (or (nil? kinds) (contains? kinds unit-type) (= "other" unit-type)))
          field-catalog))

(defn- current-unit
  [db]
  (let [{:keys [id kind]} (:selected-element db)]
    (when (= kind "unit") (first (filter #(= id (:id %)) (get-in db [:case :units]))))))

(defn values-for
  [unit]
  (into {} (for [[field] field-catalog :let [entry (get-in unit [:engineering_specs field])]]
             [field {:value (if (some? (:value entry)) (str (:value entry)) "")
                     :source_reference (or (:source_reference entry) "")}])))

(defn- same-target?
  [db unit]
  (and (:specs-base db) (= (:specs-unit db) (:id unit))
       (= (:specs-sheet db) (get-in db [:drawing_book :active_id]))))

(rf/reg-event-db :specs/draft
  (fn [db [_ field part value]]
    (let [unit (current-unit db)
          initial (if (same-target? db unit) db
                      (assoc db :specs-base (:case db) :specs-unit (:id unit)
                             :specs-sheet (get-in db [:drawing_book :active_id])
                             :specs-form (values-for unit)))]
      (if unit (-> initial (assoc-in [:specs-form field part] value) (assoc :specs-message nil)) db))))

(defn parse-entry
  "空值表示待定；非空规格要求有效数值（塔板数为正整数）及明确来源依据。"
  [form [field label mode _]]
  (let [text (str/trim (or (get-in form [field :value]) ""))
        reference (str/trim (or (get-in form [field :source_reference]) ""))]
    (when-not (str/blank? text)
      (let [value (case mode
                    :text (when (<= (count text) 120) text)
                    :integer (let [n (numeric/parseOptionalNumber text)]
                               (when (and (js/Number.isInteger n) (<= 1 n 1000)) n))
                    (let [n (numeric/parseOptionalNumber text)]
                      (when (and (js/Number.isFinite n) (<= 0.000001 n 1.0e12)) n)))]
        (when (nil? value)
          (throw (js/Error. (str label "录入无效：" (case mode
                                                     :text "不超过 120 字。"
                                                     :integer "须为 1–1000 的整数。"
                                                     "须为有效正数。")))))
        (when-not (<= 1 (count reference) 500)
          (throw (js/Error. (str label "须填写来源依据（500 字内）。"))))
        [field {:value value :source_reference reference}]))))

(rf/reg-event-db :specs/discard
  (fn [db _] (assoc db :specs-base nil :specs-form nil :specs-unit nil :specs-sheet nil
                    :specs-message "已放弃工程规格草稿。")))

(rf/reg-event-db :specs/apply
  (fn [db _]
    (let [unit (current-unit db)]
      (if-not (and (legacy/supportsLegacyModel (clj->js (:case db))) unit (same-target? db unit) (= (:specs-base db) (:case db)))
        (assoc db :specs-message (if (legacy/supportsLegacyModel (clj->js (:case db)))
                                   "设备、图页或工艺已变化；请放弃草稿并重新填写。"
                                   "当前编辑不支持此工艺模型版本或连接点；未修改模型。"))
        (try
          (let [specs (into {} (keep #(parse-entry (:specs-form db) %) (fields-for (:type unit))))
                updated (if (seq specs) (assoc unit :engineering_specs specs) (dissoc unit :engineering_specs))]
            (-> db
                (update-in [:case :units] #(mapv (fn [item] (if (= (:id unit) (:id item)) updated item)) %))
                (assoc-in [:case :schema_version] "0.2.0")
                (assoc-in [:case :provenance :review_status] "unreviewed")
                (cond-> (and (:pid db) (not= unit updated))
                  (update-in [:pid :items] #(mapv (fn [item] (if (contains? #{"confirmed" "rejected"} (:status item))
                    (assoc item :status "needs-review" :reviewer nil) item)) %)))
                (assoc :specs-base nil :specs-form nil :specs-unit nil :specs-sheet nil
                       :specs-message "工程规格已应用到草稿，请保存图纸版本。")))
          (catch :default error (assoc db :specs-message (.-message error))))))))

(defn panel
  "展示当前设备的工程规格录入；字段按设备类型筛选，留空为待定。"
  [db]
  (when-let [unit (current-unit db)]
    (let [draft? (same-target? db unit) form (if draft? (:specs-form db) (values-for unit))
          branch? (= "0.3.0" (get-in db [:case :schema_version]))]
      [:details.inspector-section.inspector-collapsible
       [:summary "设备工程规格（施工数据）"]
       [:p.hint (if branch? "支路图纸请在绘图依据的支路临时预览中修改设备工程规格。"
                    "材质、尺寸、内件与重量为设计值，须逐项附来源依据；留空为待定，不由图形或工况推断。")]
       (for [[field label mode] (fields-for (:type unit))]
         ^{:key (name field)}
         [:div
          [:label.property-field label
           [:input {:disabled branch? :type "text" :inputMode (if (= mode :text) "text" "decimal")
                    :placeholder "待定" :value (get-in form [field :value])
                    :on-change #(rf/dispatch-sync [:specs/draft field :value (.. % -target -value)])}]]
          [:label.property-field (str label "依据")
           [:input {:disabled branch? :type "text" :max-length 500 :placeholder "输入数据来源或设计依据"
                    :value (get-in form [field :source_reference])
                    :on-change #(rf/dispatch-sync [:specs/draft field :source_reference (.. % -target -value)])}]]])
       [:button {:disabled (or branch? (not draft?)) :on-click #(rf/dispatch [:specs/apply])} "应用设备工程规格"]
       [:button {:disabled (not draft?) :on-click #(rf/dispatch [:specs/discard])} "放弃设备工程规格修改"]
       (when-let [message (:specs-message db)] [:p.hint {:role "status"} message])])))
