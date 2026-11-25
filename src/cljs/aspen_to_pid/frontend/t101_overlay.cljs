(ns aspen-to-pid.frontend.t101-overlay
  "预览并应用显式 T101 运行与参考物流号映射。"
  (:require [re-frame.core :as rf]
            ["./t101-overlay.js" :as overlay]
            ["./input-archive.js" :as input-archive]))

(rf/reg-fx :t101-overlay/read
  (fn [{:keys [file model sheet token material]}]
    (-> (overlay/readOverlay file (clj->js model) material)
        (.then #(rf/dispatch [:t101-overlay/loaded token model sheet file (js->clj % :keywordize-keys true)]))
        (.catch #(rf/dispatch [:t101-overlay/error token (.-message %)])))))

(rf/reg-event-db :t101-overlay/material
  (fn [db [_ value]]
    (assoc db :t101-overlay-material value :t101-overlay-plan nil :t101-overlay-token nil
              :t101-overlay-message "物料名称已改变，请重新选择映射文件。")))

(rf/reg-event-fx :t101-overlay/load
  (fn [{:keys [db]} [_ file]]
    (if (and (:case db) file (true? (get-in db [:editor-server-features :t101_overlay_evidence]))
             (not (:input-loading? db)) (not (get-in db [:remote :drawing-busy?])))
      (let [token (str (random-uuid))]
        {:db (assoc db :t101-overlay-token token :t101-overlay-plan nil :t101-overlay-message "正在核对映射…")
         :t101-overlay/read {:file file :model (:case db) :sheet (get-in db [:drawing_book :active_id])
                             :token token :material (or (:t101-overlay-material db) "")}})
      {:db (assoc db :t101-overlay-message "请先加载 T101CONT 运行并更新服务，或等待当前图纸操作完成。")})))

(rf/reg-event-db :t101-overlay/loaded
  (fn [db [_ token model sheet file plan]]
    (if (not= token (:t101-overlay-token db)) db
      (cond
        (and (:pending-t101-overlay db) (not= (:digest plan) (get-in db [:pending-t101-overlay :digest])))
        (assoc db :t101-overlay-token nil :t101-overlay-plan nil :t101-overlay-message "请先保存并归档上一次映射，再导入其他映射。")
        (and (= model (:case db)) (= sheet (get-in db [:drawing_book :active_id]))
             (not (:input-loading? db)) (not (get-in db [:remote :drawing-busy?])))
        (assoc db :t101-overlay-token nil :t101-overlay-plan (assoc plan :base model :sheet sheet :file file)
                  :t101-overlay-message "请核对物流编号及名称后确认。")
        :else (assoc db :t101-overlay-token nil :t101-overlay-plan nil :t101-overlay-message "工艺或图页已变化，请重新选择映射文件。")))))

(rf/reg-event-db :t101-overlay/error
  (fn [db [_ token message]]
    (if (= token (:t101-overlay-token db))
      (assoc db :t101-overlay-token nil :t101-overlay-plan nil :t101-overlay-message message) db)))

(rf/reg-event-db :t101-overlay/discard
  (fn [db _] (assoc db :t101-overlay-token nil :t101-overlay-plan nil :t101-overlay-message "已放弃映射预览。")))

(rf/reg-event-db :t101-overlay/discard-pending
  (fn [db _]
    (assoc db :pending-t101-overlay nil :t101-overlay-message "已放弃待归档文件；已应用的编号未改变，可在保存后重新选择原文件归档。")))

(rf/reg-event-db :t101-overlay/apply
  (fn [db _]
    (let [plan (:t101-overlay-plan db)]
      (if-not (and plan (= (:base plan) (:case db)) (= (:sheet plan) (get-in db [:drawing_book :active_id]))
                   (true? (get-in db [:editor-server-features :t101_overlay_evidence]))
                   (not (:input-loading? db)) (not (get-in db [:remote :drawing-busy?])))
        (assoc db :t101-overlay-plan nil :t101-overlay-message "工艺、图页或保存状态已变化，请重新选择映射文件。")
        (try
          (let [candidate (js->clj (overlay/applyOverlay (clj->js (:case db))
                                                          (clj->js (select-keys plan [:overlay :operations :digest :material])))
                                   :keywordize-keys true)]
            (-> db (assoc :case candidate :t101-overlay-plan nil
                          :pending-t101-overlay {:file (:file plan) :digest (:digest plan) :sheet (:sheet plan)}
                          :t101-overlay-message "映射已应用到草稿；保存版本后将归档映射原文件，请在完成前保留页面。")
                (cond-> (:pid db) (update-in [:pid :items] #(mapv (fn [item] (if (contains? #{"confirmed" "rejected"} (:status item))
                                                                              (assoc item :status "needs-review" :reviewer nil) item)) %)))
                (update :generation inc)))
          (catch :default error (assoc db :t101-overlay-message (or (.-message error) "无法应用映射。"))))))))

(defn- overlay-target [snapshot id version sheet-id wanted]
  (let [book (:drawing_book snapshot)
        sheet (when book (first (filter #(= sheet-id (:id %)) (:sheets book))))
        content (if book (:snapshot sheet) (when (= sheet-id "legacy") snapshot))
        streams (get-in content [:case :streams])
        digests (set (keep identity (for [stream streams field [:tag :name]]
                                      (some->> (get-in stream [:field_provenance field :source_reference])
                                               (re-find #"sha256:([a-f0-9]{64})") second))))
        digest (or (when (contains? digests wanted) wanted) (when (= 1 (count digests)) (first digests)))]
    (when (and id version content digest) {:id id :version version :sheet sheet-id :digest digest})))

(defn- current-overlay-target [db]
  (let [saved (get-in db [:remote :drawing-saved])
        book (:drawing_book saved)
        sheet (if book (get-in db [:drawing_book :active_id]) "legacy")]
    (overlay-target saved (get-in db [:remote :drawing-id]) (get-in db [:remote :drawing-base]) sheet nil)))

(defn- overlay-url [{:keys [id version sheet digest]}]
  (str "/api/drawings/" (js/encodeURIComponent id) "/versions/" version "/t101-overlays/"
       (js/encodeURIComponent sheet) "/" digest))

(rf/reg-fx :t101-overlay/upload-file
  (fn [{:keys [target token file]}]
    (-> (input-archive/uploadInputSource (overlay-url target) file)
        (.then #(rf/dispatch [:t101-overlay/archive-success target token (js->clj % :keywordize-keys true)]))
        (.catch #(rf/dispatch [:t101-overlay/archive-error target token (.-message %)])))))

(rf/reg-event-fx :t101-overlay/auto-archive
  (fn [{:keys [db]} [_ id version snapshot]]
    (let [{:keys [file sheet digest]} (:pending-t101-overlay db)
          target (when (and file sheet digest) (overlay-target snapshot id version sheet digest))]
      (if (and target (= digest (:digest target)) (true? (get-in db [:editor-server-features :t101_overlay_evidence])))
        (let [token (str (random-uuid))]
          {:db (assoc db :t101-overlay-archive {:target target :token token :message "正在核对并归档映射原文件…"})
           :t101-overlay/upload-file {:target target :token token :file file}})
        (if file {:db (assoc db :t101-overlay-message "此版本未包含待归档的映射；请确认草稿后重新保存。") } {})))))

(rf/reg-event-fx :t101-overlay/archive-upload
  (fn [{:keys [db]} [_ file]]
    (when-let [target (current-overlay-target db)]
      (when (and file (true? (get-in db [:editor-server-features :t101_overlay_evidence])))
        (let [token (str (random-uuid))]
          {:db (assoc db :t101-overlay-archive {:target target :token token :message "正在核对并归档映射原文件…"})
           :t101-overlay/upload-file {:target target :token token :file file}})))))

(rf/reg-event-fx :t101-overlay/archive-check
  (fn [{:keys [db]} _]
    (when-let [target (current-overlay-target db)]
      (let [token (str (random-uuid))]
        {:db (assoc db :t101-overlay-archive {:target target :token token :message "正在检查映射归档…"})
         :http {:url (overlay-url target) :success [:t101-overlay/archive-success target token]
                :failure [:t101-overlay/archive-check-failed target token]}}))))

(rf/reg-event-db :t101-overlay/archive-success
  (fn [db [_ target token result]]
    (if (and (= target (get-in db [:t101-overlay-archive :target])) (= token (get-in db [:t101-overlay-archive :token])))
      (cond-> (assoc db :t101-overlay-archive {:target target :data result :message "映射原文件已归档并核对摘要。"}
                        :t101-overlay-message "映射原文件已归档并核对摘要。")
        (and (= (:id target) (get-in db [:remote :drawing-id])) (= (:version target) (get-in db [:remote :drawing-base])))
        (assoc-in [:remote :drawing-message] "图纸版本及映射原文件已保存。")
        (and (= (:digest target) (get-in db [:pending-t101-overlay :digest]))
             (= (:sheet target) (get-in db [:pending-t101-overlay :sheet]))) (assoc :pending-t101-overlay nil)) db)))

(rf/reg-event-db :t101-overlay/archive-error
  (fn [db [_ target token message]]
    (if (and (= target (get-in db [:t101-overlay-archive :target])) (= token (get-in db [:t101-overlay-archive :token])))
      (cond-> (assoc db :t101-overlay-archive {:target target :message (str "映射归档失败：" (or message "请重试"))}
                        :t101-overlay-message "映射尚未归档；请在此面板重试并保留源文件。")
        (and (= (:id target) (get-in db [:remote :drawing-id])) (= (:version target) (get-in db [:remote :drawing-base])))
        (assoc-in [:remote :drawing-message] "图纸已保存，但映射归档失败；请到绘图依据重试并保留源文件。")) db)))

(rf/reg-event-db :t101-overlay/archive-check-failed
  (fn [db [_ target token error]]
    (if (and (= target (get-in db [:t101-overlay-archive :target])) (= token (get-in db [:t101-overlay-archive :token])))
      (assoc db :t101-overlay-archive {:target target :message (if (= 404 (:http-status error)) "此映射尚未归档，可选择原文件补充。"
                                                                    (get-in error [:error :message] "查询映射归档失败。"))}) db)))

(defn panel [db]
  (let [plan (:t101-overlay-plan db) target (current-overlay-target db)
        archive (when (= target (get-in db [:t101-overlay-archive :target])) (:t101-overlay-archive db))]
    [:div.rules-panel
     [:h3 "T101 运行与参考物流号映射"]
     [:p.hint "用于 T101CONT 单块或连续流程候选；核对三条 Aspen 物流的温度、压力、流量和全部组成后预览编号，不改变候选设备或连接。数值一致不证明同次运行或间歇参考编号适用于连续模拟，来源和工程含义须审核。"]
     [:label.form-field "主要物料名称（可留空）"
      [:input {:value (or (:t101-overlay-material db) "") :max-length 30
               :on-change #(rf/dispatch [:t101-overlay/material (.. % -target -value)])}]]
     [:p.hint "填写后生成“含该物料进料、馏出液、塔底液”的描述；不填写则保留原名称。"]
     [:label.upload-button "选择运行映射 JSON"
      [:input {:type "file" :accept ".json,application/json" :disabled (or (nil? (:case db)) (not (true? (get-in db [:editor-server-features :t101_overlay_evidence])))
                             (get-in db [:remote :drawing-busy?]))
               :on-change (fn [event] (let [input (.-target event) file (aget (.-files input) 0)]
                                        (when file (rf/dispatch [:t101-overlay/load file])) (set! (.-value input) "")))}]]
     (when-not (true? (get-in db [:editor-server-features :t101_overlay_evidence]))
       [:p.hint (if (:editor-features-loaded? db) "当前服务不支持映射文件归档，请更新并重启服务。" "正在检查服务的映射归档能力…")])
     (when-let [message (:t101-overlay-message db)] [:p.hint {:role "status"} message])
     (when (:pending-t101-overlay db)
       [:button {:on-click #(rf/dispatch [:t101-overlay/discard-pending])} "放弃待归档文件"])
     (when target
       [:div
        [:p.hint (str "已保存 V" (:version target) " 的映射摘要：" (:digest target))]
        [:button {:on-click #(rf/dispatch [:t101-overlay/archive-check])} "检查映射归档"]
        (when (:pending-t101-overlay db)
          [:button {:on-click #(rf/dispatch [:t101-overlay/auto-archive (get-in db [:remote :drawing-id])
                                                            (get-in db [:remote :drawing-base]) (get-in db [:remote :drawing-saved])])}
           "重试归档待保存的映射"])
        [:label.upload-button "选择映射 JSON 归档"
         [:input {:type "file" :accept ".json,application/json"
                  :disabled (not (true? (get-in db [:editor-server-features :t101_overlay_evidence])))
                  :on-change (fn [event] (let [input (.-target event) file (aget (.-files input) 0)]
                                           (when file (rf/dispatch [:t101-overlay/archive-upload file])) (set! (.-value input) "")))}]]
        (when-let [message (:message archive)] [:p.hint {:role "status"} message])
        (when (:data archive) [:a {:href (str (overlay-url target) "/file") :download "t101-overlay.json"} "下载已归档映射文件"])])
     (when (:t101-overlay-token db) [:button {:on-click #(rf/dispatch [:t101-overlay/discard])} "取消读取"])
     (when plan
       [:div
        [:p (str "映射 SHA-256：" (:digest plan) "。确认并保存版本后将核对并归档原文件。")]
        [:ul (for [op (:operations plan)]
               ^{:key (:id op)} [:li (str (:id op) "：编号 " (or (:before_tag op) "待定") " → " (:after_tag op)
                                          "；名称 " (:before_name op) " → " (:after_name op))])]
        [:button {:on-click #(rf/dispatch [:t101-overlay/apply])} "确认应用物流号映射"]
        [:button {:on-click #(rf/dispatch [:t101-overlay/discard])} "放弃映射预览"]])]))
