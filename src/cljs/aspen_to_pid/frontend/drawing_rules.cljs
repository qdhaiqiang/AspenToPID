(ns aspen-to-pid.frontend.drawing-rules
  "项目自定义的绘图数据检查；不替代图面或工程审核。"
  (:require [re-frame.core :as rf] [clojure.string :as str] ["./legacy-model-guard.js" :as legacy]))

(def flags [[:require_equipment_tags "设备必须填写位号"]
            [:require_stream_tags "物流必须填写位号"]
            [:require_port_sides "端口必须明确方位及偏移"]
            [:require_connected_ports "所有端口必须明确连接"]
            [:require_stream_conditions "物流必须填写温度、绝压、流量和组成"]
            [:require_verified_balance "要求可检查质量平衡（仅完整合成案例支持）"]
            [:require_equipment_design_conditions "所有设备须填写设计温度、设计绝压及依据"]])

(rf/reg-event-db :rules/draft
  (fn [db [_ field value]]
    (let [db (if (:rules-base db) db (assoc db :rules-base (:case db)
                                             :rules-sheet (get-in db [:drawing_book :active_id])
                                             :rules-form (or (get-in db [:case :drawing_rules]) {})))]
      (assoc-in db [:rules-form field] value))))
(rf/reg-event-db :rules/discard
  (fn [db _] (assoc db :rules-base nil :rules-form nil :rules-sheet nil :rules-message "已放弃规则草稿。")))
(rf/reg-event-db :rules/apply
  (fn [db _]
    (let [form (cond-> (:rules-form db) (nil? (get-in db [:rules-form :crossing_style])) (dissoc :crossing_style))]
      (if (and (legacy/supportsLegacyModel (clj->js (:case db))) (:rules-base db) (= (:rules-base db) (:case db))
               (= (:rules-sheet db) (get-in db [:drawing_book :active_id]))
               (or (not (contains? form :require_equipment_design_conditions))
                   (true? (get-in db [:editor-server-features :equipment_design_rule])))
               (every? (fn [[key value]] (case key
                                           :basis (and (string? value) (<= (count value) 500))
                                           :crossing_style (contains? #{"jump" "gap"} value)
                                           :unit_symbols (and (map? value) (<= (count value) 100)
                                             (every? (fn [[id binding]]
                                               (and (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" (name id))
                                                    (map? binding) (= #{:symbol_id :source_reference} (set (keys binding)))
                                                    (string? (:symbol_id binding)) (not (str/blank? (:source_reference binding)))
                                                    (<= (count (:source_reference binding)) 500))) value))
                                           (and (some #(= key (first %)) flags) (boolean? value)))) form))
        (-> db (assoc-in [:case :drawing_rules] form) (assoc-in [:case :schema_version] "0.2.0")
            (assoc-in [:case :provenance :review_status] "unreviewed")
            (assoc :rules-base nil :rules-form nil :rules-sheet nil :rules-message "规则已应用到当前图页草稿；保存版本后可检查。"))
        (assoc db :rules-message (if (legacy/supportsLegacyModel (clj->js (:case db)))
                                   "图页或工艺已变化，或规则无效；请放弃草稿并重新编辑。"
                                   "当前编辑不支持此工艺模型版本或连接点；未修改模型。"))))))

(defn panel [db]
  (let [form (or (:rules-form db) (get-in db [:case :drawing_rules]) {})
        branch? (= "0.3.0" (get-in db [:case :schema_version]))]
    [:div.rules-panel
     [:h3 "项目绘图规则"]
     [:p.hint (if branch? "支路图纸请在绘图依据的支路临时预览中修改当前图页规则。" "可为当前图页增加阻断条件；已有数据、图例和端口门禁始终生效。规则声明不证明符合规范。")]
     (for [[key label] flags]
       ^{:key (name key)} [:label.rule-choice
        [:input {:disabled (or branch? (and (= key :require_equipment_design_conditions)
                                            (not (true? (get-in db [:editor-server-features :equipment_design_rule])))))
                 :type "checkbox" :checked (boolean (get form key))
                 :on-change #(rf/dispatch-sync [:rules/draft key (.. % -target -checked)])}] [:span label]])
     (when-not (true? (get-in db [:editor-server-features :equipment_design_rule]))
       [:p.hint "当前服务尚不支持设备设计条件规则，请更新并重启服务。"])
     [:label.book-field [:span "不连接管线的交叉表达"]
      [:select {:disabled branch? :value (or (:crossing_style form) "")
                :on-change #(let [value (.. % -target -value)]
                              (rf/dispatch-sync [:rules/draft :crossing_style (when-not (= "" value) value)]))}
       [:option {:value ""} "沿用默认或历史图纸规则"]
       [:option {:value "jump"} "跨线弧"]
       [:option {:value "gap"} "断线让行"]]]
     [:p.hint "此设置只控制图面表达，不表示交叉管线相连；当前指定该设置时无法导出 DXF。"]
     [:label.book-field [:span "规则依据或项目说明（可选）"]
      [:input {:disabled branch? :value (get form :basis "") :max-length 500
               :on-change #(rf/dispatch-sync [:rules/draft :basis (.. % -target -value)])}]]
     [:div.form-actions
      [:button {:disabled (or branch? (nil? (:rules-base db))) :on-click #(rf/dispatch [:rules/apply])} "应用绘图规则"]
      [:button {:disabled (nil? (:rules-base db)) :on-click #(rf/dispatch [:rules/discard])} "放弃规则修改"]]
     (when-let [message (:rules-message db)] [:p.hint {:role "status"} message])]))
