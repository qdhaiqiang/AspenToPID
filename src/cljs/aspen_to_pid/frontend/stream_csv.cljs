(ns aspen-to-pid.frontend.stream-csv
  "读取并预览物流 CSV 数值，确认后应用到已有流程。"
  (:require [clojure.string :as str] [re-frame.core :as rf]
            [aspen-to-pid.csv-import-state :as import-state]
            ["./stream-csv-import.js" :as csv] ["./validation.js" :as validation]))

(rf/reg-fx :stream-csv/read
  (fn [{:keys [file model sheet token]}]
    (-> (csv/readCsv file (clj->js model))
        (.then #(rf/dispatch [:stream-csv/loaded token model sheet (js->clj % :keywordize-keys true)]))
        (.catch #(rf/dispatch [:stream-csv/error token (.-message %)])))))
(rf/reg-event-fx :stream-csv/load
  (fn [{:keys [db]} [_ file]]
    (if (and (:case db) file)
      (let [token (str (random-uuid))]
        {:db (import-state/begin db token)
         :stream-csv/read {:file file :model (:case db) :sheet (get-in db [:drawing_book :active_id]) :token token}})
      {:db (assoc db :stream-csv-message "请先加载工艺模型。")})))
(rf/reg-event-db :stream-csv/loaded
  (fn [db [_ token model sheet plan]] (import-state/complete db token model sheet plan)))
(rf/reg-event-db :stream-csv/error
  (fn [db [_ token message]] (import-state/failed db token message)))
(rf/reg-event-db :stream-csv/discard
  (fn [db _] (import-state/discard db)))
(rf/reg-event-db :stream-csv/apply
  (fn [db _]
    (let [plan (:stream-csv-plan db)]
      (if-not (and plan (= (:base plan) (:case db)) (= (:sheet plan) (get-in db [:drawing_book :active_id])))
        (assoc db :stream-csv-plan nil :stream-csv-message "工艺或图页已变化，请重新导入。")
        (try
          (let [candidate (js->clj (csv/applyCsv (clj->js (:case db)) (clj->js (select-keys plan [:digest :operations]))) :keywordize-keys true)
                balance (when (= "synthetic" (get-in candidate [:provenance :origin]))
                          (js->clj (validation/checkSyntheticBalanceDetails (clj->js candidate)) :keywordize-keys true))]
            (if (seq (:errors balance))
              (assoc db :stream-csv-message (str "未应用：" (str/join "；" (:errors balance))))
              (-> db (assoc :case candidate :stream-csv-plan nil
                            :stream-csv-message (str "CSV 已应用到草稿；请保存版本。" (when (seq (:skipped balance)) " 部分单元质量平衡未检查。")))
                  (cond-> (:pid db) (update-in [:pid :items] #(mapv (fn [item] (if (contains? #{"confirmed" "rejected"} (:status item))
                    (assoc item :status "needs-review" :reviewer nil) item)) %)))
                  (update :generation inc))))
          (catch :default error (assoc db :stream-csv-message (or (.-message error) "CSV 应用失败。"))))))))

(rf/reg-event-fx :stream-csv/download-template
  (fn [{:keys [db]} _]
    (let [case (:case db)
          components (map :id (:components case))
          header (str/join "," (concat ["stream_id" "temperature_C" "pressure_kPa_abs" "mass_flow_kg_h"]
                                       (map #(str "mass_fraction:" %) components)))
          number-text (fn [v] (when (some? v) (str v)))
          rows (for [s (:streams case)]
                 (str/join "," (concat [(:id s)]
                                       [(number-text (when (some? (:temperature_k s)) (- (:temperature_k s) 273.15)))
                                        (number-text (when (some? (:pressure_pa_abs s)) (/ (:pressure_pa_abs s) 1000)))
                                        (number-text (:mass_flow_kg_h s))]
                                       (repeat (count components) ""))))]
      {:download-text [(str/join "\r\n" (cons header rows)) "stream-results.csv" "text/csv"]})))

(defn panel [db]
  (let [plan (:stream-csv-plan db)]
    [:div.rules-panel
     [:h3 "将物流 CSV 应用到当前工艺"]
     [:p.hint "按物流 ID 更新已有工况；不会创建物流或推断连接。空单元格保持原值，填“待定”可清空对应工况。"]
     [:p.hint "下载的模板每行对应图上一条物流，并预填当前温度（℃）、压力（kPa 绝压）和质量流量（kg/h），直接修改后选择该文件导入即可。组分质量分数列留空表示不修改；更新组成时同一行必须填齐全部组分且合计为 1。"]
     [:button {:disabled (or (nil? (:case db)) (= "0.3.0" (:schema_version (:case db))))
               :on-click #(rf/dispatch [:stream-csv/download-template])} "下载当前物流 CSV 模板"]
     [:label.upload-button "选择物流 CSV" [:input {:type "file" :accept ".csv,text/csv" :disabled (nil? (:case db))
       :on-change (fn [event] (let [input (.-target event) file (aget (.-files input) 0)]
                                (when file (rf/dispatch [:stream-csv/load file])) (set! (.-value input) "")))}]]
     (when-let [message (:stream-csv-message db)] [:p.hint {:role "status"} message])
     (when (:stream-csv-token db) [:button {:on-click #(rf/dispatch [:stream-csv/discard])} "取消读取"])
     (when plan
       [:div
        [:p (str "源 SHA-256：" (:digest plan) "；涉及 " (count (:operations plan)) " 条物流。")]
        [:ul (for [op (:operations plan)]
               ^{:key (:id op)} [:li [:strong (str (:id op) " · CSV 第 " (:row op) " 行")]
                                [:ul (for [[field change] (:fields op)]
                                       ^{:key (name field)} [:li (str (name field) "：" (if (nil? (:before change)) "待定" (pr-str (:before change))) " → " (if (nil? (:after change)) "待定" (pr-str (:after change))) "（" (:column change) "）")])]])]
        [:button {:on-click #(rf/dispatch [:stream-csv/apply])} "确认应用 CSV 到草稿"]
        [:button {:on-click #(rf/dispatch [:stream-csv/discard])} "放弃 CSV 预览"]])]))
