(ns aspen-to-pid.frontend.provenance
  "用户声明字段来源；不推断来源或验证声明真实性。"
  (:require [clojure.string :as str] [re-frame.core :as rf]
            ["./legacy-model-guard.js" :as legacy]))

(def unit-fields [[:name "名称"] [:tag "位号"] [:type "设备类型"]])
(def stream-fields [[:name "名称"] [:tag "位号"] [:from "来源端点"] [:to "去向端点"]
                    [:temperature_k "温度"] [:pressure_pa_abs "绝压"] [:mass_flow_kg_h "质量流量"] [:mass_fractions "组成"]])
(def origins [["unknown" "待定"] ["manual" "人工输入"] ["imported" "导入数据"] ["aspen-export" "模拟结果"]
              ["calculation" "计算值"] ["assumption" "假设"] ["synthetic" "合成示例"]])

(defn- selected-item [db]
  (let [{:keys [kind id]} (:selected-element db) path (if (= kind "unit") :units :streams)]
    (first (filter #(= id (:id %)) (get-in db [:case path])))))

(rf/reg-event-db :provenance/select-field
                 (fn [db [_ field]]
                   (let [entry (get-in (selected-item db) [:field_provenance field])]
                     (assoc db :source-draft {:field field :origin (or (:origin entry) "unknown") :reference (or (:source_reference entry) "")}))))
(rf/reg-event-db :provenance/draft
                 (fn [db [_ field value]] (assoc-in db [:source-draft field] value)))
(rf/reg-event-db :provenance/apply
  (fn [db _]
    (let [{:keys [kind id]} (:selected-element db)
          fields (if (= kind "unit") unit-fields stream-fields)
          {:keys [field origin reference]} (:source-draft db)
          path (if (= kind "unit") :units :streams)
          ref (str/trim (or reference ""))
          change-item (fn [item]
                        (if (= id (:id item))
                          (update-in item [:field_provenance field]
                                     (fn [old]
                                       (cond-> (assoc (or old {}) :origin origin)
                                         (not (str/blank? ref)) (assoc :source_reference ref)
                                         (str/blank? ref) (dissoc :source_reference))))
                          item))]
      (if (and (legacy/supportsLegacyModel (clj->js (:case db))) id (some #(= field (first %)) fields) (some #(= origin (first %)) origins)
               (<= (count ref) 500) (or (= origin "unknown") (not (str/blank? ref))))
        (-> db
            (update-in [:case path] #(mapv change-item %))
            (assoc-in [:case :schema_version] "0.2.0")
            (assoc-in [:case :provenance :review_status] "unreviewed")
            (assoc :error nil :source-message "来源声明已记录到草稿；真实性仍需核对。"))
        (assoc db :source-message (if (legacy/supportsLegacyModel (clj->js (:case db)))
                                    "请选择有效字段和来源；非待定来源必须填写依据。"
                                    "当前编辑不支持此工艺模型版本或连接点；未修改模型。"))))))

(defn panel [db]
  (when (:selected-element db)
    (let [fields (if (= "unit" (get-in db [:selected-element :kind])) unit-fields stream-fields)
          item (selected-item db) draft (:source-draft db)
          field (or (:field draft) :name) entry (get-in item [:field_provenance field])
          origin (or (:origin draft) (:origin entry) "unknown")
          reference (or (:reference draft) (:source_reference entry) "")]
      [:details.inspector-section.inspector-collapsible
       [:summary "字段来源声明"]
       [:p.hint "人工登记来源及依据，不自动验证真实性；不改变字段值。"]
       [:label.property-field "字段"
        [:select {:value (name field) :on-change #(rf/dispatch-sync [:provenance/select-field (keyword (.. % -target -value))])}
         (for [[key label] fields] ^{:key (name key)} [:option {:value (name key)} label])]]
       [:label.property-field "来源类型"
        [:select {:value origin :on-change #(rf/dispatch-sync [:provenance/draft :origin (.. % -target -value)])}
         (for [[value label] origins] ^{:key value} [:option {:value value} label])]]
       [:label.property-field "来源依据（非待定时必填）"
        [:input {:value reference :max-length 500 :on-change #(rf/dispatch-sync [:provenance/draft :reference (.. % -target -value)])}]]
       [:button {:on-click #(rf/dispatch [:provenance/apply])} "记录字段来源"]
       (when-let [message (:source-message db)] [:p.hint {:role "status"} message])])))
