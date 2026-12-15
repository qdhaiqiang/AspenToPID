(ns aspen-to-pid.frontend.engineering-semantics
  "编辑设备用途和端口介质语义，保留原值与依据。"
  (:require [re-frame.core :as rf]
            [aspen-to-pid.frontend.editor :as editor]
            ["./engineering-semantics.js" :as semantics]
            ["./legacy-model-guard.js" :as legacy]))

(defn- current-unit
  "返回当前选中的设备。"
  [db]
  (let [{:keys [kind id]} (:selected-element db)]
    (when (= kind "unit") (first (filter #(= id (:id %)) (get-in db [:case :units]))))))

(defn- same-target?
  "确认草稿仍对应原设备、图页和工艺快照。"
  [db unit]
  (and unit (:semantics-base db) (= (:semantics-unit db) (:id unit))
       (= (:semantics-sheet db) (get-in db [:drawing_book :active_id]))))

(rf/reg-event-db :semantics/draft
  (fn [db [_ path value]]
    (if-let [unit (current-unit db)]
      (let [next-db (if (same-target? db unit) db
                      (assoc db :semantics-base (:case db) :semantics-unit (:id unit)
                             :semantics-sheet (get-in db [:drawing_book :active_id])
                             :semantics-form (js->clj (semantics/createDraft (clj->js unit)) :keywordize-keys true)
                             :semantics-reason ""))]
        (-> next-db (assoc-in (into [:semantics-form] path) value) (assoc :semantics-message nil))) db)))

(rf/reg-event-db :semantics/reason
  (fn [db [_ value]] (assoc db :semantics-reason value)))

(rf/reg-event-db :semantics/discard
  (fn [db _] (assoc db :semantics-base nil :semantics-form nil :semantics-unit nil
                    :semantics-sheet nil :semantics-reason "" :semantics-message "已放弃工艺语义修改。")))

(rf/reg-event-db :semantics/apply
  (fn [db _]
    (let [unit (current-unit db)]
      (if-not (and unit (same-target? db unit) (= (:semantics-base db) (:case db))
                   (legacy/supportsLegacyModel (clj->js (:case db)))
                   (not (get-in db [:remote :drawing-shared])))
        (assoc db :semantics-message "设备、图页或工艺已变化，或当前模型暂不支持此编辑；请重新打开。")
        (try
          (let [updated (js->clj (semantics/applyDraft (clj->js unit) (clj->js (:semantics-form db))
                                                        (:semantics-reason db)) :keywordize-keys true)]
            (-> db
                (update :undo-stack (fnil conj []) (editor/snapshot db))
                (assoc :redo-stack [])
                (update-in [:case :units] #(mapv (fn [item] (if (= (:id item) (:id unit)) updated item)) %))
                (assoc-in [:case :schema_version] "0.2.0")
                (assoc-in [:case :provenance :review_status] "unreviewed")
                (cond-> (:pid db) (update-in [:pid :items] #(mapv (fn [item]
                  (if (contains? #{"confirmed" "rejected"} (:status item))
                    (assoc item :status "needs-review" :reviewer nil) item)) %)))
                (assoc :semantics-base nil :semantics-form nil :semantics-unit nil :semantics-sheet nil
                       :semantics-reason "" :semantics-message "已更新工艺语义，请核对并保存图纸版本。")
                (update :generation (fnil inc 0))))
          (catch :default error (assoc db :semantics-message (.-message error))))))))

(defn- phase-label
  "显示端口相态。"
  [phase]
  (case phase "vapor" "气相" "liquid" "液相" "mixed" "气液混合" "unknown" "未知" "未填写"))

(defn panel
  "在设备属性中编辑明确的用途、介质侧和相态。"
  [db]
  (when-let [unit (current-unit db)]
    (let [draft? (same-target? db unit)
          form (if draft? (:semantics-form db) (js->clj (semantics/createDraft (clj->js unit)) :keywordize-keys true))
          disabled? (or (not (legacy/supportsLegacyModel (clj->js (:case db)))) (get-in db [:remote :drawing-shared]))]
      [:details.inspector-section.inspector-collapsible
       [:summary "设备用途与端口介质"]
       [:p.hint (if disabled? "当前共享或支路模型暂不支持此处修改。" "填写来源后应用；典型方案自动填入的用途与相态均为待确认候选。")]
       [:label.property-field "设备用途编码"
        [:input {:disabled disabled? :value (:process_role form) :placeholder "例如 overhead-condenser"
                 :on-change #(rf/dispatch-sync [:semantics/draft [:process_role] (.. % -target -value)])}]]
       (for [[i port] (map-indexed vector (:ports form))]
         ^{:key (:id port)}
         [:div.port-editor-row
          [:strong (str "端口 " (:id port))]
          [:label "端口用途编码"
           [:input {:disabled disabled? :value (:process_role port) :placeholder "例如 vapor-in"
                    :on-change #(rf/dispatch-sync [:semantics/draft [:ports i :process_role] (.. % -target -value)])}]]
          [:label "介质侧"
           [:select {:disabled disabled? :value (:service port)
                     :on-change #(rf/dispatch-sync [:semantics/draft [:ports i :service] (.. % -target -value)])}
            [:option {:value ""} "未填写"] [:option {:value "process"} "工艺侧"]
            [:option {:value "utility"} "公用工程侧"] [:option {:value "unknown"} "未知"]]]
          [:label "相态"
           [:select {:disabled disabled? :value (:phase port)
                     :on-change #(rf/dispatch-sync [:semantics/draft [:ports i :phase] (.. % -target -value)])}
            (for [value ["" "vapor" "liquid" "mixed" "unknown"]]
              ^{:key value} [:option {:value value} (phase-label value)])]]])
       (when draft?
         [:label.property-field "修改依据"
          [:input {:disabled disabled? :max-length 500 :value (or (:semantics-reason db) "")
                   :placeholder "例如已确认工艺数据表"
                   :on-change #(rf/dispatch-sync [:semantics/reason (.. % -target -value)])}]])
       [:button {:disabled (or disabled? (not draft?)) :on-click #(rf/dispatch [:semantics/apply])} "应用工艺语义"]
       [:button {:disabled (not draft?) :on-click #(rf/dispatch [:semantics/discard])} "放弃修改"]
       (when-let [message (:semantics-message db)] [:p.hint {:role "status"} message])])) )
