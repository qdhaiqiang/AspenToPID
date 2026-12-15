(ns aspen-to-pid.frontend.result-reimport
  "安全预览并选用同一流程的新模拟工况。"
  (:require [clojure.string :as str] [re-frame.core :as rf]
            [aspen-to-pid.reimport-server-state :as server-state]
            [aspen-to-pid.frontend.remote :as remote]
            ["./result-reimport.js" :as reimport]))

(def field-labels {:title "案例标题" :candidate_scheme "连续精馏候选方案及绑定" :run_status "运行状态" :property_method "物性方法" :aspen_version "Aspen 版本" :side "图面方位" :offset "端口偏移" :symbol_binding "图例端口绑定" :process_role "工艺用途" :service "介质侧" :phase "相态" :name "名称" :tag "位号" :cas "CAS 号" :temperature_k "温度 (K)" :pressure_pa_abs "绝压 (Pa)"
                   :mass_flow_kg_h "质量流量 (kg/h)" :mass_fractions "质量分数" :boundary "图外描述"})
(defn- display-value [v] (if (nil? v) "待定" (if (map? v) (js/JSON.stringify (clj->js v)) (str v))))

(def ^:private spec-field-labels
  "设备工程规格字段中文名；与工程规格面板目录一致。"
  {"material" "主体材质" "inner_diameter_mm" "设备内径 (mm)" "tangent_height_mm" "切线间高度 (mm)"
   "length_mm" "筒体长度 (mm)" "volume_m3" "容积 (m³)" "tray_count" "塔板数 (块)"
   "tray_spacing_mm" "塔板间距 (mm)" "packing_height_mm" "填料层高度 (mm)"
   "heat_exchange_area_m2" "换热面积 (m²)" "rated_flow_m3_h" "额定体积流量 (m³/h)"
   "head_m" "扬程 (m)" "motor_power_kw" "电机功率 (kW)"
   "weight_empty_kg" "设备空重 (kg)" "weight_operating_kg" "操作重量 (kg)"})

(defn- structural-label [key]
  (let [[domain action id sub field] (str/split key #":")]
    (case [domain action]
      ["case" "field"] (str "更新" (get field-labels (keyword id) id))
      ["simulation" "field"] (str "更新模拟" (get field-labels (keyword id) id))
      ["component" "add"] (str "新增组分 " id)
      ["component" "remove"] (str "移除组分 " id)
      ["component" "field"] (str "更新组分 " id " 的" (get field-labels (keyword sub) sub))
      ["unit" "add"] (str "新增设备 " id)
      ["unit" "remove"] (str "移除设备 " id)
      ["unit" "type"] (str "修改设备类型 " id)
      ["unit" "field"] (str "更新设备 " id " 的" (get field-labels (keyword sub) sub))
      ["unit" "design"] (str "更新设备 " id " 的" (if (= sub "temperature_k") "设计温度 (K)" "设计绝压 (Pa)"))
      ["unit" "spec"] (str "更新设备 " id " 的" (get spec-field-labels sub sub))
      ["port" "add"] (str "新增端口 " id "/" sub)
      ["port" "remove"] (str "移除端口 " id "/" sub)
      ["port" "direction"] (str "修改端口方向 " id "/" sub)
      ["port" "field"] (str "更新端口 " id "/" sub " 的" (get field-labels (keyword field) field))
      ["stream" "add"] (str "新增物流 " id)
      ["stream" "remove"] (str "移除物流 " id)
      ["stream" "field"] (str "更新物流 " id " 的" (get field-labels (keyword sub) sub))
      ["stream" "endpoint"] (str "重连物流 " id " 的" (if (= sub "from") "来源" "去向"))
      key)))

(rf/reg-fx :reimport/read
  (fn [{:keys [file model sheet token]}]
    (-> (js/fetch "/schema/aspen-result.schema.json")
        (.then (fn [response] (if (.-ok response) (.json response) (throw (js/Error. "无法读取数据契约")))))
        (.then #(reimport/readFile file (clj->js model) %))
        (.then #(rf/dispatch [:reimport/loaded token model sheet (js->clj % :keywordize-keys true)]))
        (.catch #(rf/dispatch [:reimport/failed token model sheet (.-message %)])))))

(rf/reg-event-fx :reimport/load
  (fn [{:keys [db]} [_ file]]
    (if (and (:case db) file)
      (let [token (str (random-uuid))]
        {:db (assoc db :reimport-token token :reimport-plan nil :reimport-selected [] :reimport-message "正在读取并对照文件…")
         :reimport/read {:file file :model (:case db) :sheet (get-in db [:drawing_book :active_id]) :token token}})
      {:db (assoc db :reimport-message "请先加载工艺模型。")})))

(rf/reg-event-db :reimport/loaded
  (fn [db [_ token model sheet plan]]
    (if (not= token (:reimport-token db)) db
      (if (and (= model (:case db)) (= sheet (get-in db [:drawing_book :active_id])))
        (assoc db :reimport-token nil :reimport-plan (assoc plan :base model :sheet sheet)
                  :reimport-selected (mapv :key (filter :selected (:operations plan)))
                  :reimport-message "请核对差异并选择需要更新的字段。")
        (assoc db :reimport-token nil :reimport-plan nil :reimport-message "读取期间工艺或图页已变化，请重新选择文件。")))))
(rf/reg-event-db :reimport/failed
  (fn [db [_ token model sheet message]]
    (if (or (nil? token) (not= token (:reimport-token db))) db
      (assoc db :reimport-token nil :reimport-plan nil
             :reimport-message (if (and (= model (:case db)) (= sheet (get-in db [:drawing_book :active_id])))
                                 (or message "读取文件失败。")
                                 "读取期间工艺或图页已变化，请重新选择文件。")))))
(rf/reg-event-db :reimport/toggle
  (fn [db [_ key checked?]]
    (update db :reimport-selected (fn [items] (let [remaining (vec (remove #(= key %) items))] (if checked? (conj remaining key) remaining))))))
(rf/reg-event-db :reimport/select
  (fn [db [_ all?]] (assoc db :reimport-selected (if all? (mapv :key (get-in db [:reimport-plan :operations])) []))))
(rf/reg-event-db :reimport/discard
  (fn [db _] (assoc db :reimport-plan nil :reimport-selected [] :reimport-token nil :reimport-message "已放弃导入预览。")))

(rf/reg-fx :server-reimport/read
  (fn [{:keys [file context token offset operations-offset audit-offset remaining-offset expected-sha selection]}]
    (let [url (str "/api/drawings/" (js/encodeURIComponent (:drawing context)) "/versions/" (:version context)
                   "/shared-models/" (js/encodeURIComponent (:model context)) "/reimport-file-preview")
          encoded (when (some? selection) (.encode (js/TextEncoder.) (js/JSON.stringify (clj->js selection))))
          payload (if encoded (js/Blob. #js [encoded file] #js {:type "application/octet-stream"}) file)
          headers (cond-> {"Content-Type" (if encoded "application/octet-stream" "application/json") "X-Difference-Offset" (str (or offset 0))
                           "X-Operation-Offset" (str (or operations-offset 0)) "X-Audit-Offset" (str (or audit-offset 0)) "X-Unrepresented-Offset" (str (or remaining-offset 0))}
                    expected-sha (assoc "X-Source-SHA256" expected-sha)
                    encoded (assoc "X-Selection-Byte-Length" (str (.-byteLength encoded))))]
      (-> (js/fetch url #js {:method "POST" :headers (clj->js headers) :body payload})
          (.then (fn [response]
                   (-> (.json response)
                       (.then (fn [body]
                                (if (.-ok response) body
                                  (throw (js/Error. (or (some-> body .-error .-message) "服务端核对失败。")))))))))
          (.then #(rf/dispatch [:server-reimport/finished token context (js->clj % :keywordize-keys true) nil]))
          (.catch #(rf/dispatch [:server-reimport/finished token context nil (or (.-message %) "服务端核对失败。")]))))))

(rf/reg-event-fx :server-reimport/load
  (fn [{:keys [db]} [_ file]]
    (let [context (server-state/context db)]
      (cond
        (or (nil? context) (nil? file)) {:db (assoc db :server-reimport {:message "请选择已保存的共享模型图页。"})}
        (> (.-size file) (* 2 1024 1024)) {:db (assoc db :server-reimport {:message "结果文件不能超过 2 MB。"})}
        :else (let [token (str (random-uuid))]
                {:db (assoc-in (server-state/begin db token) [:server-reimport :source-file] file)
                 :server-reimport/read {:file file :context context :token token :offset 0}})))))

(rf/reg-event-fx :server-reimport/page
  (fn [{:keys [db]} [_ direction]]
    (let [{:keys [result context source-file]} (:server-reimport db)
          current (get-in result [:differences :offset])
          offset (case direction :next (get-in result [:differences :next_offset])
                                 :previous (when (and (number? current) (pos? current)) (max 0 (- current 20))) nil)]
      (if (and result source-file (= context (server-state/context db)) (number? offset))
        (let [token (str (random-uuid))]
          {:db (-> (server-state/begin db token)
                   (assoc-in [:server-reimport :source-file] source-file)
                   (assoc-in [:server-reimport :selected] (get-in db [:server-reimport :selected])))
           :server-reimport/read {:file source-file :context context :token token :offset offset
                                  :operations-offset (get-in result [:structural_plan :offset] 0)
                                  :selection (not-empty (get-in db [:server-reimport :selected]))
                                  :expected-sha (:file_sha256 result)}})
        {:db (assoc db :server-reimport {:message "核对结果已变化，请重新选择文件。"})}))))

(rf/reg-event-fx :server-reimport/operations-page
  (fn [{:keys [db]} [_ direction]]
    (let [{:keys [result context source-file selected]} (:server-reimport db)
          current (get-in result [:structural_plan :offset])
          offset (case direction :next (get-in result [:structural_plan :next_offset])
                                 :previous (when (and (number? current) (pos? current)) (max 0 (- current 20))) nil)]
      (if (and result source-file (= context (server-state/context db)) (number? offset))
        (let [token (str (random-uuid))]
          {:db (-> (server-state/begin db token)
                   (assoc-in [:server-reimport :source-file] source-file)
                   (assoc-in [:server-reimport :selected] selected))
           :server-reimport/read {:file source-file :context context :token token
                                  :offset (get-in result [:differences :offset] 0)
                                  :operations-offset offset :selection (not-empty selected)
                                  :expected-sha (:file_sha256 result)}})
        {:db (assoc db :server-reimport {:message "核对结果已变化，请重新选择文件。"})}))))

(rf/reg-event-fx :server-reimport/audit-page
  (fn [{:keys [db]} [_ direction]]
    (let [{:keys [result context source-file selected]} (:server-reimport db)
          current (get-in result [:audit_preview :offset])
          offset (case direction :next (get-in result [:audit_preview :next_offset])
                                 :previous (when (and (number? current) (pos? current)) (max 0 (- current 20))) nil)]
      (if (and result source-file (seq selected) (= context (server-state/context db)) (number? offset))
        (let [token (str (random-uuid))]
          {:db (-> (server-state/begin db token)
                   (assoc-in [:server-reimport :source-file] source-file)
                   (assoc-in [:server-reimport :selected] selected))
           :server-reimport/read {:file source-file :context context :token token
                                  :offset (get-in result [:differences :offset] 0)
                                  :operations-offset (get-in result [:structural_plan :offset] 0)
                                  :audit-offset offset :selection selected :expected-sha (:file_sha256 result)}})
        {:db (assoc db :server-reimport {:message "核对结果已变化，请重新选择文件。"})}))))

(rf/reg-event-fx :server-reimport/remaining-page
  (fn [{:keys [db]} [_ direction]]
    (let [{:keys [result context source-file selected]} (:server-reimport db)
          current (get-in result [:structural_plan :unrepresented_differences :offset])
          offset (case direction :next (get-in result [:structural_plan :unrepresented_differences :next_offset])
                                 :previous (when (and (number? current) (pos? current)) (max 0 (- current 20))) nil)]
      (if (and result source-file (= context (server-state/context db)) (number? offset))
        (let [token (str (random-uuid))]
          {:db (-> (server-state/begin db token)
                   (assoc-in [:server-reimport :source-file] source-file)
                   (assoc-in [:server-reimport :selected] selected))
           :server-reimport/read {:file source-file :context context :token token
                                  :offset (get-in result [:differences :offset] 0)
                                  :operations-offset (get-in result [:structural_plan :offset] 0)
                                  :remaining-offset offset :selection (not-empty selected) :expected-sha (:file_sha256 result)}})
        {:db (assoc db :server-reimport {:message "核对结果已变化，请重新选择文件。"})}))))

(rf/reg-event-db :server-reimport/toggle
  (fn [db [_ key checked?]]
    (let [server (:server-reimport db) keys (set (map :key (get-in server [:result :structural_plan :items])))]
      (if (and (= (:context server) (server-state/context db)) (contains? keys key)
               (or (not checked?) (< (count (:selected server)) 20000) (some #{key} (:selected server))))
        (-> db
            (update-in [:server-reimport :selected] (fn [items]
                                                      (let [remaining (vec (remove #(= key %) items))]
                                                        (if checked? (conj remaining key) remaining))))
            (update-in [:server-reimport :result] dissoc :selection_check)
            (update :server-reimport dissoc :confirm? :reviewed?))
        db))))

(rf/reg-event-db :server-reimport/select-page
  (fn [db [_ select?]]
    (let [server (:server-reimport db) current (vec (:selected server))
          page-keys (mapv :key (get-in server [:result :structural_plan :items]))
          page-set (set page-keys) current-set (set current)
          next (if select? (into current (remove current-set page-keys)) (vec (remove page-set current)))]
      (if (and (= (:context server) (server-state/context db)) (:result server) (<= (count next) 20000))
        (-> db (assoc-in [:server-reimport :selected] next)
            (update-in [:server-reimport :result] dissoc :selection_check)
            (update :server-reimport dissoc :confirm? :reviewed?))
        db))))

(rf/reg-event-fx :server-reimport/check
  (fn [{:keys [db]} _]
    (let [{:keys [result context source-file selected]} (:server-reimport db)]
      (if (and result source-file (seq selected) (<= (count selected) 20000) (= context (server-state/context db)))
        (let [token (str (random-uuid))]
          {:db (-> (server-state/begin db token)
                   (assoc-in [:server-reimport :source-file] source-file)
                   (assoc-in [:server-reimport :selected] selected))
           :server-reimport/read {:file source-file :context context :token token
                                  :offset (get-in result [:differences :offset] 0)
                                  :operations-offset (get-in result [:structural_plan :offset] 0)
                                  :expected-sha (:file_sha256 result) :selection selected}})
        {:db (assoc db :server-reimport {:message "核对结果已变化，请重新选择文件。"})}))))

(rf/reg-event-db :server-reimport/finished
  (fn [db [_ token context result error]] (server-state/finish db token context result error)))
(rf/reg-event-db :server-reimport/discard
  (fn [db _] (server-state/discard db)))

(defn- saved-baseline [db]
  (let [draft (remote/drawing-snapshot db) saved (get-in db [:remote :drawing-saved])
        active (get-in draft [:drawing_book :active_id])
        page (first (filter #(= active (:id %)) (get-in saved [:drawing_book :sheets])))]
    (if (= active (get-in saved [:drawing_book :active_id])) saved
      (when page (assoc (:snapshot page) :drawing_book (assoc (:drawing_book saved) :active_id active))))))

(defn- reimport-commit-ready? [db]
  (let [server (:server-reimport db) result (:result server) selected (set (:selected server))
        history (get-in result [:structural_plan :historical_identity :matches])]
    (boolean
     (and (seq selected) (<= (count selected) 1000) (:reviewed? server) (:source-file server) (:selection_check result)
          (true? (get-in result [:book_preview :available]))
          (true? (get-in result [:book_preview :snapshot_size_ok]))
          (false? (get-in result [:book_preview :remaining_truncated]))
          (not-any? #(contains? selected (:key %)) history)
          (= (:context server) (server-state/context db))
          (= (:version result) (:head_version result) (get-in db [:remote :drawing-head]))
          (= (remote/drawing-snapshot db) (saved-baseline db))
          (not (:token server)) (not (:reimport-commit db)) (not (get-in db [:remote :drawing-busy?]))))))

(rf/reg-event-db :server-reimport/request-commit
  (fn [db _]
    (if (reimport-commit-ready? db) (assoc-in db [:server-reimport :confirm?] true)
      (assoc-in db [:server-reimport :message] "请先保存草稿、核对所有差异并确认；当前保存最多 1000 项。"))))

(rf/reg-event-db :server-reimport/reviewed
  (fn [db [_ value]]
    (if (and (get-in db [:server-reimport :result :selection_check])
             (= (get-in db [:server-reimport :context]) (server-state/context db)))
      (-> db (assoc-in [:server-reimport :reviewed?] (boolean value))
          (update :server-reimport dissoc :confirm?)) db)))

(rf/reg-event-db :server-reimport/cancel-commit
  (fn [db _] (update db :server-reimport dissoc :confirm?)))

(rf/reg-fx :server-reimport/commit-request
  (fn [{:keys [file context token selected sha]}]
    (let [encoded (.encode (js/TextEncoder.) (js/JSON.stringify (clj->js selected)))
          payload (js/Blob. #js [encoded file] #js {:type "application/octet-stream"})
          url (str "/api/drawings/" (js/encodeURIComponent (:drawing context)) "/versions/" (:version context)
                   "/shared-models/" (js/encodeURIComponent (:model context)) "/reimports")]
      (-> (js/fetch url #js {:method "POST" :headers #js {"Content-Type" "application/octet-stream"
                                                            "X-Selection-Byte-Length" (str (.-byteLength encoded))
                                                            "X-Source-SHA256" sha "X-Reimport-Confirm" "apply"}
                             :body payload})
          (.then (fn [response]
                   (-> (.json response)
                       (.then (fn [data]
                                (if (.-ok response)
                                  (rf/dispatch [:server-reimport/commit-finished token (js->clj data :keywordize-keys true) nil])
                                  (rf/dispatch [:server-reimport/commit-finished token nil (or (some-> data .-error .-message) "保存失败")])))))))
          (.catch (fn [_] (rf/dispatch [:server-reimport/commit-finished token nil "无法连接服务端；请检查版本后再重试。"])))))))

(rf/reg-event-fx :server-reimport/commit
  (fn [{:keys [db]} _]
    (if (and (get-in db [:server-reimport :confirm?]) (reimport-commit-ready? db))
      (let [server (:server-reimport db) token (str (random-uuid)) before (remote/drawing-snapshot db)]
        {:db (-> db (assoc :reimport-commit {:token token :context (:context server) :before before}
                           :reimport-commit-result nil)
                 (assoc-in [:remote :drawing-busy?] true)
                 (update :server-reimport dissoc :confirm?))
         :server-reimport/commit-request {:file (:source-file server) :context (:context server) :token token
                                          :selected (:selected server) :sha (get-in server [:result :file_sha256])}})
      {:db (-> db (update :server-reimport dissoc :confirm?)
               (assoc-in [:server-reimport :message] "图纸、选择或版本已变化，请重新核对。"))})))

(rf/reg-event-fx :server-reimport/commit-finished
  (fn [{:keys [db]} [_ token result error]]
    (let [outcome (server-state/commit-outcome db token (remote/drawing-snapshot db))]
      (if (= outcome :ignore) {}
        (let [before (get-in db [:reimport-commit :before])
              clean (-> db (assoc :reimport-commit nil) (assoc-in [:remote :drawing-busy?] false))]
          (cond
            error {:db (assoc clean :reimport-commit-result (str "重导入未保存：" error)) :dispatch [:remote/load-drawings]}
            (= outcome :apply) {:db (assoc clean :reimport-commit-result (str "重导入已保存为 V" (get-in result [:drawing :version]) "；请检查图面和工程依据。"))
                                :dispatch [:remote/drawing-opened before (:drawing result)]}
            :else {:db (assoc clean :reimport-commit-result (str "服务器已保存 V" (get-in result [:drawing :version]) "；期间工作区发生变化，当前画布未覆盖，请手动打开该版本。"))
                   :dispatch [:remote/load-drawings]}))))))

(defn- other-page-impacts [db ids]
  (js->clj (reimport/otherPageImpacts (clj->js (:drawing_book db)) (get-in db [:case :case_id])
                                      (get-in db [:drawing_book :active_id]) (clj->js (vec ids)))
           :keywordize-keys true))

(defn- other-page-fields [db operations]
  (js->clj (reimport/otherPageFieldImpacts (clj->js (:drawing_book db)) (get-in db [:case :case_id])
                                           (get-in db [:drawing_book :active_id]) (clj->js operations) (clj->js (:case db)))
           :keywordize-keys true))

(rf/reg-event-db :reimport/apply
  (fn [db _]
    (let [plan (:reimport-plan db) selected (:reimport-selected db)]
      (if-not (and plan (= (:base plan) (:case db)) (= (:sheet plan) (get-in db [:drawing_book :active_id])))
        (assoc db :reimport-plan nil :reimport-selected [] :reimport-message "工艺或图页已变化，请重新导入。")
        (try
          (let [candidate (js->clj (reimport/apply (clj->js (:case db)) (clj->js (select-keys plan [:digest :format :structural :operations])) (clj->js selected)) :keywordize-keys true)
                ids (set (map :id (filter #(some #{(:key %)} selected) (:operations plan))))
                affected (filter #(contains? #{"confirmed" "rejected"} (:status %)) (get-in db [:pid :items]))
                other-pages (other-page-impacts db ids)]
            (-> db (assoc :case candidate :reimport-plan nil :reimport-selected []
                          :reimport-message (str "已更新 " (count selected) " 项工况；" (count affected) " 项已审核 P&ID 候选转为待复核。"
                                                 (when (seq other-pages) (str " 另有 " (count other-pages) " 张图页包含相关物流，需人工核对；其他图页未自动更新。"
                                                   (when (get-in db [:remote :drawing-shared]) " 如需更新同一共享模型的图页，请前往图册与图签预览并确认跨页工艺同步。")))
                                                 "请检查并保存图纸版本。"))
                (cond-> (:pid db) (assoc :pid (js->clj (reimport/invalidatePageDecisions (clj->js (:pid db))) :keywordize-keys true)))
                (update :generation inc)))
          (catch :default error (assoc db :reimport-message (or (.-message error) "应用失败。"))))))))

(defn- structure-panel [structure selected selection-check selected-page-impacts book-preview audit-preview]
  (let [selected (set selected)]
    [:details {:open true}
     [:summary (str "结构及物流工况变更（" (:total structure) " 项）")]
     [:p.hint "选择拟采用的变更并检查依赖、图册和来源；确认保存前请核对未选及未支持差异。"]
     [:p.hint (str "当前从第 " (inc (:offset structure)) " 项开始，显示 " (count (:items structure)) " 项；已选 " (count selected) " / 20000 项。")]
     [:div.form-actions
      (when (pos? (:offset structure)) [:button {:on-click #(rf/dispatch [:server-reimport/operations-page :previous])} "上一页变更"])
      (when (some? (:next_offset structure)) [:button {:on-click #(rf/dispatch [:server-reimport/operations-page :next])} "下一页变更"]) ]
     (when (seq (:case_insensitive_identity_conflicts structure))
       [:p.error-message (str "标识大小写冲突：" (display-value (:case_insensitive_identity_conflicts structure)))])
     (when-let [remaining (:unrepresented_differences structure)]
       (when (:any_difference remaining)
         [:div.reimport-blocked
          [:strong "以下源文件差异暂不能在此逐项选择："]
          [:ul (for [[index item] (map-indexed vector (:items remaining))]
                 ^{:key index} [:li (str (:path item) "："
                                          (if (:before_present item) (display-value (:before item)) "不存在") " → "
                                          (if (:after_present item) (display-value (:after item)) "不存在"))])]
          [:p.hint (str "当前从第 " (inc (:offset remaining)) " 项开始。")]
          [:div.form-actions
           (when (pos? (:offset remaining)) [:button {:on-click #(rf/dispatch [:server-reimport/remaining-page :previous])} "上一页未支持差异"])
           (when (some? (:next_offset remaining)) [:button {:on-click #(rf/dispatch [:server-reimport/remaining-page :next])} "下一页未支持差异"])]
          (when (:exceeds_preview_limit remaining) [:p.hint "请逐页核对所有未支持差异；保存只采用所选项，保存模型与源的差异将记录在证据中。"])]))
     (when-let [history (:historical_identity structure)]
       [:div
        [:p.hint (:scope history)]
        (when (seq (:matches history))
          [:div.reimport-blocked [:strong "拟新增的标识曾在共享版本使用，需核对身份："]
           [:ul (for [item (:matches history)]
                  ^{:key (:key item)}
                  [:li (str (structural-label (:key item)) " · 版本 " (str/join "、" (:versions item))
                            (when (> (:version_count item) (count (:versions item)))
                              (str " 等共 " (:version_count item) " 个版本")))])]])])
     [:div.form-actions
      [:button {:disabled (> (+ (count selected) (count (remove #(contains? selected (:key %)) (:items structure)))) 20000)
                :on-click #(rf/dispatch-sync [:server-reimport/select-page true])} "全选本页"]
      [:button {:disabled (not-any? #(contains? selected (:key %)) (:items structure))
                :on-click #(rf/dispatch-sync [:server-reimport/select-page false])} "清除本页选择"]]
     [:ul
      (for [op (:items structure)]
        ^{:key (:key op)}
        [:li [:label
              [:input {:type "checkbox" :checked (contains? selected (:key op)) :disabled (and (>= (count selected) 20000) (not (contains? selected (:key op))))
                       :on-change (fn [event] (rf/dispatch-sync [:server-reimport/toggle (:key op) (.. event -target -checked)]))}]
              (str (structural-label (:key op))
                   (when (contains? #{"case-field" "simulation-field" "component-field" "unit-field" "unit-design" "unit-spec" "stream-field" "port-field"} (:kind op))
                     (str "：" (if (:before_present op) (display-value (:before op)) "不存在")
                          " → " (if (:after_present op) (display-value (:after op)) "不存在")
                          (if (:source_path op) (str " · 源文件 " (:source_path op))
                            (str " · 源文件" ({"component-field" "组分" "unit-field" "设备" "stream-field" "物流"} (:kind op)) "第 " (inc (:source_index op)) " 项"))
                          (when (contains? #{"unit-design" "unit-spec"} (:kind op)) " · 来源依据为输入方声明，须工程核实；不由操作工况或几何推算")
                          (when (:protected op)
                            (if (contains? #{"unit-design" "unit-spec"} (:kind op)) " · 已有设计值，须核对后决定"
                              (str " · 原值为人工或来源未确认（" (:previous_origin op) "）")))))
                   (when (seq (:depends_on op))
                     (str " · 依赖 " (str/join "、" (map structural-label (:depends_on op))))) )]])]
     [:button {:disabled (empty? selected) :on-click (fn [] (rf/dispatch [:server-reimport/check]))}
      "检查所选依赖（只读）"]
     (when selection-check
       [:div
        (if (seq (:missing selection-check))
          [:div.reimport-blocked [:strong "所选项目缺少依赖："]
           [:ul (for [item (:missing selection-check)]
                  ^{:key (str (:operation item) "-" (:dependency item))}
                  [:li (str (structural-label (:operation item)) " 需要 " (structural-label (:dependency item)))])]]
          [:p.hint "所选项目没有发现缺少的已知依赖；保存前还会重新检查版本、历史身份和图册。"])
        (case (:model_valid selection-check)
          true [:p.hint "临时工艺模型通过数据契约校验；尚未验证来源及图纸影响。"]
          false [:p.error-message "所选变更形成的临时工艺模型未通过数据契约校验；请调整选择或补齐相关字段。"]
          [:p.hint "存在未满足依赖或身份冲突，未构造临时工艺模型。"])
        (when-let [diagnostics (:model_diagnostics selection-check)]
          [:div.reimport-blocked
           [:p.hint (:note diagnostics)]
           [:ul (for [[index item] (map-indexed vector (:items diagnostics))]
                  ^{:key index} [:li (str (:path item) "：" (:message item))])]
           (when (:truncated diagnostics) [:p.error-message (str "仅显示前 20 项，共 " (:total diagnostics) " 项。")])])
        (when book-preview
          (if (:available book-preview)
            [:div
             [:p.hint "已在内存构造带导入来源的关联图册，图纸契约和候选状态检查通过；来源真实性及工程图面仍需核查。"]
             (if (:snapshot_size_ok book-preview)
               [:p.hint (str "图册预估 " (:snapshot_size_bytes book-preview) " 字节，已为提交记录预留空间；保存时仍会重新核对上限。")]
               [:p.error-message (str "图册预估 " (:snapshot_size_bytes book-preview) " 字节，接近或超过可保存上限；请拆分图册。")])
             (if (:remaining_truncated book-preview)
               [:p.error-message "保存模型与源的差异超过 20000 项，不能完整记录，无法保存。"]
               [:p.hint (str "保存模型与源预计有 " (:remaining_total book-preview) " 项差异（含系统来源记录）；图页独立字段未比较。")])
             (when (pos? (:large_original_count book-preview))
               [:p.hint (str (:large_original_count book-preview) " 项原值较长，须由完整审计和历史版本保留；目前均未保存。")])]
            [:div.reimport-blocked [:strong "未构造有效的临时图册："]
             [:ul (for [[index blocker] (map-indexed vector (:blockers book-preview))]
                    ^{:key index} [:li (str (when (:sheet_id blocker) (str (:sheet_id blocker) "：")) (:message blocker))])]]))
        (when audit-preview
          [:details {:open true}
           [:summary (str "审计候选 · " (:total audit-preview) " 项（未保存）")]
           [:p.hint (:note audit-preview)]
           [:ul (for [item (:items audit-preview)]
                  ^{:key (:key item)}
                  [:li (str (structural-label (:key item)) " · 原字段" (if (:before_present item) "存在" "不存在")
                            " · 新字段" (if (:after_present item) "存在" "不存在")
                            " · 源位置 " (or (:source_path item) "源对象不存在")
                            (when (and (:source_path item) (not (:source_present item))) "（该字段不存在）"))
                   [:details [:summary "查看完整候选值"]
                    [:pre (str "之前：" (if (:before_present item) (:before_json item) "不存在")
                               "\n之后：" (if (:after_present item) (:after_json item) "不存在"))]]])]
           [:p.hint (str "当前从第 " (inc (:offset audit-preview)) " 项开始。")]
           [:div.form-actions
            (when (pos? (:offset audit-preview)) [:button {:on-click #(rf/dispatch [:server-reimport/audit-page :previous])} "上一页审计候选"])
            (when (some? (:next_offset audit-preview)) [:button {:on-click #(rf/dispatch [:server-reimport/audit-page :next])} "下一页审计候选"])]])
        [:p.hint (:note selection-check)]
        [:p.hint "以下是所选变更可能涉及的现有图面和候选，仅供复核；不会修改图页或审核状态。"]
        [:ul (for [page selected-page-impacts]
               ^{:key (:sheet_id page)}
               [:li [:strong (:sheet_id page)]
                [:ul
                 (when (seq (:old_routes_requiring_review page)) [:li (str "需复核旧折点的物流：" (str/join "、" (:old_routes_requiring_review page)))])
                 (when (seq (:removed_unit_positions page)) [:li (str "拟移除设备的现有位置：" (str/join "、" (:removed_unit_positions page)))])
                 (when (seq (:removed_stream_boundary_positions page)) [:li (str "拟移除物流的现有边界位置：" (str/join "、" (:removed_stream_boundary_positions page)))])
                 (when (seq (:removed_stream_label_offsets page)) [:li (str "拟移除物流的现有标签偏移：" (str/join "、" (:removed_stream_label_offsets page)))])
                 (when (seq (:removed_stream_candidates page)) [:li (str "拟移除物流的候选引用：" (display-value (:removed_stream_candidates page)))])
                 (when (seq (:missing_symbol_types page)) [:li.error-message (str "图页缺少设备类型的图例映射：" (str/join "、" (:missing_symbol_types page)))])
                 (if-let [binding (:binding_check page)]
                   [:li "显式图例锚点字段检查"
                    (if (seq (:conflicts binding))
                      [:ul (for [item (:conflicts binding)]
                             ^{:key (str (:unit_id item) "/" (:port_id item))}
                             [:li.error-message (str (:unit_id item) "/" (:port_id item) "：" (:reason item))])]
                      [:span "：未发现字段不一致；图例适用性仍须审核。"])
                    (when (:truncated binding) [:p.error-message (str "仅显示前 20 项，共 " (:total binding) " 项。")])]
                   [:li "未构造临时模型，未检查图例锚点。"])
                 [:li (str "已决定候选需复核：" (:decisions_needing_review page) " 项")]]])]])]))

(defn panel [db]
  (let [plan (:reimport-plan db) selected (set (:reimport-selected db))
        current? (and plan (= (:base plan) (:case db)) (= (:sheet plan) (get-in db [:drawing_book :active_id])))
        ids (set (map :id (filter #(contains? selected (:key %)) (:operations plan))))
        impacted (filter #(contains? ids (:stream_id %)) (get-in db [:pid :items]))
        decided (filter #(contains? #{"confirmed" "rejected"} (:status %)) (get-in db [:pid :items]))
        other-pages (other-page-impacts db ids)
        page-fields (other-page-fields db (filterv #(contains? selected (:key %)) (:operations plan)))
        server (:server-reimport db) server-context (server-state/context db)
        server-current? (and (:result server) (= server-context (:context server)))]
    [:div.rules-panel.reimport-panel
     [:h3 "对照重新导入模拟结果"]
     [:p.hint "选择同一案例的项目 JSON 或 aspen-flowsheet-export/v1 文件。先对照再逐项选用物流工况；设备布局、端口和图纸版本不会被替换。"]
     [:label.upload-button "选择结果 JSON" [:input {:type "file" :accept ".json,application/json" :disabled (nil? (:case db))
       :on-change (fn [event] (let [input (.-target event) file (aget (.-files input) 0)]
                                (when file (rf/dispatch [:reimport/load file])) (set! (.-value input) "")))}]]
     (when-let [message (:reimport-message db)] [:p.hint {:role "status"} message])
     (when-let [message (:reimport-commit-result db)] [:p.hint {:role "status"} message])
     (when (:reimport-token db) [:button {:on-click #(rf/dispatch [:reimport/discard])} "取消读取"])
     (when server-context
       [:div.reimport-blocked
        [:h4 "服务端核对原始约定 JSON"]
        [:p.hint "先只读核对已保存版本；检查通过后可确认保存所选变更，并保存源文件与审计记录。"]
        [:label.upload-button "选择 JSON 只读核对" [:input {:type "file" :accept ".json,application/json" :disabled (boolean (:reimport-commit db))
          :on-change (fn [event] (let [input (.-target event) file (aget (.-files input) 0)]
                                   (when file (rf/dispatch [:server-reimport/load file])) (set! (.-value input) "")))}]]
        (when-let [message (:message server)] [:p.hint {:role "status"} message])
        (when (:token server) [:button {:on-click #(rf/dispatch [:server-reimport/discard])} "取消服务端核对"])
        (when (and (:result server) (not server-current?)) [:p.error-message "图纸、图页或工艺已变化，请重新核对。"])
        (when server-current?
          (let [result (:result server) differences (get-in result [:differences :items])]
            [:div
             [:p (str "模型 " (:model_id result) " · V" (:version result) " / 最新 V" (:head_version result)
                      " · SHA-256：" (:file_sha256 result) " · " (:file_size_bytes result) " 字节")]
             (when-not (:case_id_matches result) [:p.error-message "案例 ID 不一致，不能视为同一模型。"])
             (when (seq (:page_local_fields_not_compared result))
               [:p.hint (str "图页独立字段未比较：" (str/join "、" (:page_local_fields_not_compared result)))])
             [:p.hint (str "本页从第 " (inc (get-in result [:differences :offset] 0)) " 条开始，显示 " (count differences) " 条。")]
             (when (get-in result [:differences :truncated]) [:p.hint "还有后续差异；请逐页核对。"])
             [:div.form-actions
              (when (pos? (get-in result [:differences :offset] 0)) [:button {:on-click #(rf/dispatch [:server-reimport/page :previous])} "上一页差异"])
              (when (some? (get-in result [:differences :next_offset])) [:button {:on-click #(rf/dispatch [:server-reimport/page :next])} "下一页差异"])]
             [:ul (for [[i item] (map-indexed vector differences)]
                    ^{:key i} [:li (str (:path item) "：" (if (:before_present item) (display-value (:before item)) "不存在")
                                         " → " (if (:after_present item) (display-value (:after item)) "不存在"))])]
             (if-let [structure (:structural_plan result)]
               [structure-panel structure (:selected server) (:selection_check result) (:selected_page_impacts result) (:book_preview result) (:audit_preview result)]
               [:p.error-message "案例 ID 或来源类型不同，不能自动建立结构对照。"])
             (when (:selection_check result)
               [:label.reimport-item
                [:input {:type "checkbox" :checked (boolean (:reviewed? server))
                         :on-change #(rf/dispatch-sync [:server-reimport/reviewed (.. % -target -checked)])}]
                [:span "我已逐页核对所选变更、其他差异、来源及各图页影响；未选择的差异保留原值。"]])
             [:button.primary {:disabled (not (reimport-commit-ready? db)) :on-click #(rf/dispatch [:server-reimport/request-commit])} "保存所选变更为新版本"]
             (when (and (:selection_check result) (not (reimport-commit-ready? db)))
               [:p.hint "保存要求：最新版本、无未保存草稿、图册及大小检查通过、无所选历史 ID 冲突；当前最多保存 1000 项，并须确认已逐页核对。"])
             (when (:confirm? server)
               [:div.confirm-box {:role "alert"}
                [:p (str "确认仅保存所选 " (count (:selected server)) " 项？其他差异保持原值；系统会保存最终模型与源的工艺差异、原始文件和审计记录，并将关联图页已决定候选退回复核。")]
                [:button.primary {:on-click #(rf/dispatch [:server-reimport/commit])} "确认保存"]
                [:button {:on-click #(rf/dispatch [:server-reimport/cancel-commit])} "取消"]])
             [:ul (for [page (:affected_pages result)]
                    ^{:key (:sheet_id page)} [:li (str (:sheet_id page) "：" (:decisions_needing_review page) " 项已决定候选需复核")])]]))])
     (when plan
       [:div
        [:p (str "源 SHA-256：" (:digest plan))]
        (when-not current? [:p.error-message "预览已过期，请重新选择文件。"])
        (when (seq (:structural plan))
          [:div.reimport-blocked [:strong "拓扑或案例不一致，不能直接更新工况："]
           [:ul (for [[i issue] (map-indexed vector (:structural plan))] ^{:key i} [:li issue])]])
        [:p (str "可比较的数值差异 " (count (:operations plan)) " 项；新文件为待定而保留原值 " (count (:unknown plan)) " 项。")]
        (when (seq (:operations plan))
          [:div
           [:p.hint "人工修改或来源不明的已有值默认不选；请核对来源后自行决定。单次最多应用 30 项。"]
           [:div.form-actions [:button {:on-click #(rf/dispatch [:reimport/select true])} "全选（含人工值）"]
            [:button {:on-click #(rf/dispatch [:reimport/select false])} "清空选择"]]
           [:div.reimport-list
            (for [op (:operations plan)]
              ^{:key (:key op)} [:label.reimport-item
                [:input {:type "checkbox" :checked (contains? selected (:key op)) :disabled (or (not current?) (seq (:structural plan)))
                         :on-change #(rf/dispatch-sync [:reimport/toggle (:key op) (.. % -target -checked)])}]
                [:span [:strong (str (:id op) " · " (get field-labels (keyword (:field op)) (:field op)))]
                 [:span (str (display-value (:before op)) " → " (display-value (:after op)))]
                 (when (:protected op) [:small (str "已有值由人工修改或来源未确认（" (:previous_origin op) "），默认不覆盖")])]])]])
        (when (seq (:unknown plan))
          [:details [:summary (str "新文件为待定，保留原值（" (count (:unknown plan)) " 项）")]
           [:ul (for [[i item] (map-indexed vector (:unknown plan))] ^{:key i} [:li (str (:id item) " · " (get field-labels (keyword (:field item)) (:field item)) "：" (display-value (:before item)) " → 新文件待定")])]])
        (when (seq (:other plan))
          [:details [:summary (str "其他差异（本次不更新，" (count (:other plan)) " 项）")]
           [:ul (for [[i item] (map-indexed vector (:other plan))] ^{:key i} [:li (str (:label item) "：" (if (:before_missing item) "不存在" (display-value (:before item))) " → " (if (:after_missing item) "不存在" (display-value (:after item))))])]])
        [:p (str "已选 " (count selected) " 项，涉及当前页 " (count ids) " 条物流和 " (count impacted) " 项关联 P&ID 候选；当前页全部 " (count decided) " 项已审核候选将转为待复核。")]
        (when (seq other-pages)
          [:div.reimport-blocked [:strong "其他图页不会自动同步，请逐页核对："]
           [:ul (for [[i page] (map-indexed vector other-pages)] ^{:key i} [:li (str (:title page) " [" (:id page) "] · " (:stream_count page) " 条相关物流、" (:candidate_count page) " 项关联候选")])]])
        (when (seq page-fields)
          [:details [:summary "查看其他同案例图页的逐字段差异（仅预览）"]
           (for [page page-fields]
             ^{:key (:id page)} [:div
              [:strong (str (:title page) " [" (:id page) "]")]
              (when (seq (:structural page))
                [:div.reimport-blocked [:strong "工艺结构不同，字段值一致也不能视为可同步："]
                 [:ul (for [[i issue] (map-indexed vector (:structural page))] ^{:key i} [:li issue])]])
              [:ul (for [[i item] (map-indexed vector (:changes page))]
                     ^{:key i} [:li (str (:id item) " · " (get field-labels (keyword (:field item)) (:field item))
                                          "：该页 " (display-value (:current item)) "；本页原值 " (display-value (:before item))
                                          " → 拟更新 " (display-value (:after item)) " · "
                                          (case (:status item) "matches-base" "原值一致" "already-applied" "该页已有目标值" "conflict" "与该页原值冲突" "missing" "该页无此物流" "待核对")
                                          (when (:protected item) " · 人工或来源未确认"))])]])])
        [:div.form-actions [:button.primary {:disabled (or (not current?) (seq (:structural plan)) (empty? selected)) :on-click #(rf/dispatch [:reimport/apply])} "应用所选工况到草稿"]
         [:button {:on-click #(rf/dispatch [:reimport/discard])} "放弃预览"]]])]))
