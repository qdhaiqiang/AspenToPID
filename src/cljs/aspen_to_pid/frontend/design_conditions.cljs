(ns aspen-to-pid.frontend.design-conditions
  "编辑设备设计温度、设计绝压与来源，不从物流工况推断。"
  (:require [clojure.string :as str] [re-frame.core :as rf]
            ["./numeric-input.js" :as numeric] ["./legacy-model-guard.js" :as legacy]))

(def fields [[:temperature_k "设计温度 (K)" 1.0e12]
             [:pressure_pa_abs "设计压力 (Pa，绝压)" 1.0e15]])

(defn- current-unit
  "读取当前选中的设备。"
  [db]
  (let [{:keys [id kind]} (:selected-element db)]
    (when (= kind "unit") (first (filter #(= id (:id %)) (get-in db [:case :units]))))))

(defn- values-for
  "把已有记录转换成可编辑文本。"
  [unit]
  (into {} (for [[field] fields :let [entry (get-in unit [:design_conditions field])]]
             [field {:value (if (some? (:value entry)) (str (:value entry)) "")
                     :source_reference (or (:source_reference entry) "")}])) )

(defn- same-target?
  "确认表单属于当前设备和图页。"
  [db unit]
  (and (:design-base db) (= (:design-unit db) (:id unit))
       (= (:design-sheet db) (get-in db [:drawing_book :active_id]))))

(rf/reg-event-db :design/draft
  (fn [db [_ field part value]]
    (let [unit (current-unit db)
          initial (if (same-target? db unit) db
                      (assoc db :design-base (:case db) :design-unit (:id unit)
                             :design-sheet (get-in db [:drawing_book :active_id])
                             :design-form (values-for unit)))]
      (if unit (-> initial (assoc-in [:design-form field part] value) (assoc :design-message nil)) db))))

(defn- parse-entry
  "空值表示待定；非空设计值要求正数及明确的来源依据。"
  [form [field label maximum]]
  (let [text (str/trim (or (get-in form [field :value]) ""))
        reference (str/trim (or (get-in form [field :source_reference]) ""))]
    (when-not (str/blank? text)
      (let [value (numeric/parseOptionalNumber text)]
        (when-not (and (js/Number.isFinite value) (<= 0.000001 value maximum)
                       (<= 1 (count reference) 500))
          (throw (js/Error. (str label "须为有效正数，并填写来源依据。"))))
        [field {:value value :source_reference reference}]))))

(rf/reg-event-db :design/discard
  (fn [db _] (assoc db :design-base nil :design-form nil :design-unit nil :design-sheet nil
                    :design-message "已放弃设计条件草稿。")))

(rf/reg-event-db :design/apply
  (fn [db _]
    (let [unit (current-unit db)]
      (if-not (and (legacy/supportsLegacyModel (clj->js (:case db))) unit (same-target? db unit) (= (:design-base db) (:case db)))
        (assoc db :design-message (if (legacy/supportsLegacyModel (clj->js (:case db)))
                                    "设备、图页或工艺已变化；请放弃草稿并重新填写。"
                                    "当前编辑不支持此工艺模型版本或连接点；未修改模型。"))
        (try
          (let [conditions (into {} (keep #(parse-entry (:design-form db) %) fields))
                updated (if (seq conditions) (assoc unit :design_conditions conditions) (dissoc unit :design_conditions))]
            (-> db
                (update-in [:case :units] #(mapv (fn [item] (if (= (:id unit) (:id item)) updated item)) %))
                (assoc-in [:case :schema_version] "0.2.0")
                (assoc-in [:case :provenance :review_status] "unreviewed")
                (cond-> (and (:pid db) (not= unit updated))
                  (update-in [:pid :items] #(mapv (fn [item] (if (contains? #{"confirmed" "rejected"} (:status item))
                    (assoc item :status "needs-review" :reviewer nil) item)) %)))
                (assoc :design-base nil :design-form nil :design-unit nil :design-sheet nil
                       :design-message "设计条件已应用到草稿，请保存图纸版本。")))
          (catch :default error (assoc db :design-message (.-message error))))))))

(defn panel
  "展示当前设备的设计条件和来源输入。"
  [db]
  (when-let [unit (current-unit db)]
    (let [draft? (same-target? db unit) form (if draft? (:design-form db) (values-for unit))
          branch? (= "0.3.0" (get-in db [:case :schema_version]))]
      [:details.inspector-section.inspector-collapsible
       [:summary "设备设计条件"]
       [:p.hint (if branch? "支路图纸请在绘图依据的支路临时预览中修改设备设计条件。" "设计值由用户提供，与物流操作温压分开；留空为待定。")]
       (for [[field label] fields]
         ^{:key (name field)}
         [:div
          [:label.property-field label
           [:input {:disabled branch? :type "text" :inputMode "decimal" :placeholder "待定" :value (get-in form [field :value])
                    :on-change #(rf/dispatch-sync [:design/draft field :value (.. % -target -value)])}]]
          [:label.property-field (str label "依据")
           [:input {:disabled branch? :type "text" :max-length 500 :placeholder "输入来源或设计依据" :value (get-in form [field :source_reference])
                    :on-change #(rf/dispatch-sync [:design/draft field :source_reference (.. % -target -value)])}]]])
       [:button {:disabled (or branch? (not draft?)) :on-click #(rf/dispatch [:design/apply])} "应用设备设计条件"]
       [:button {:disabled (not draft?) :on-click #(rf/dispatch [:design/discard])} "放弃设备设计条件修改"]
       (when-let [message (:design-message db)] [:p.hint {:role "status"} message])])) )
