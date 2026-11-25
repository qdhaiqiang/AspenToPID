(ns aspen-to-pid.frontend.change-proposal
  "将受限中文命令转为可审阅、可拒绝的名称变更。"
  (:require ["./change-proposal.js" :as proposal] ["./diagram.js" :as diagram]
            ["./legacy-model-guard.js" :as legacy]
            ["./bulk-proposal.js" :as bulk-proposal]
            ["./model-editor.js" :as model-editor] ["./proposal-preview.js" :as preview] ["./route-edit.js" :as route-edit]
            [aspen-to-pid.frontend.pid-drag :as drag]
            [re-frame.core :as rf] [reagent.hooks :as hooks] [clojure.string :as str]))

(rf/reg-event-db :proposal/text
                 (fn [db [_ text]] (assoc db :proposal-text text)))

(defn- chat [db role text]
  (update db :proposal-history #(vec (take-last 60 (conj (or % []) {:role role :text text})))))

(defn- label-position [db id]
  (or (get-in db [:label_offsets (str "stream:" id)])
      (get-in db [:auto-label-positions (str "stream:" id)])
      (js->clj (diagram/defaultLabelPosition (clj->js (:case db)) (clj->js (:symbols db)) (clj->js (:mapping db)) id) :keywordize-keys true)))

(defn- label-positions [db]
  (into {} (map (fn [stream] [(str "stream:" (:id stream)) (label-position db (:id stream))]) (get-in db [:case :streams]))))

(defn- branch-model? [db]
  (and (= "0.3.0" (get-in db [:case :schema_version]))
       (true? (get-in db [:editor-server-features :formal_branch_model]))))

(defn- supported-model? [db]
  (or (legacy/supportsLegacyModel (clj->js (:case db))) (branch-model? db)))

(defn- allowed-plan? [db plan]
  (or (not (branch-model? db))
      (contains? #{"move" "move-boundary" "move-junction" "arrange" "route-reset" "route-vertices" "label-offset"
                   "move-annotation" "move-text" "edit-text" "draw"} (:operation plan))
      (and (= "delete" (:operation plan)) (= "annotation" (:kind plan)))
      (and (contains? #{nil "rename"} (:operation plan)) (contains? #{"unit" "stream"} (:kind plan))
           (true? (get-in db [:editor-server-features :branch_ai_label])))
      (and (= "set-tag" (:operation plan)) (contains? #{"unit" "stream"} (:kind plan))
           (true? (get-in db [:editor-server-features :branch_ai_tag])))))

(rf/reg-event-db :proposal/prepare
                 (fn [db _]
                   (let [text (str/trim (or (:proposal-text db) ""))
                         started (-> db (chat "user" text) (assoc :proposal-text "" :proposal-request-text text))]
                     (cond
                       (not (supported-model? db))
                       (assoc db :proposal-message "当前提案不支持此工艺模型版本或连接点；未修改模型。")
                       (str/blank? text) (assoc db :proposal-message "请输入修改指令。")
                       :else (try
                         (let [bulk? (some? (bulk-proposal/operation text))
                               resolved (when-not bulk? (js->clj (proposal/resolveSelectedTarget text (clj->js (:case db)) (clj->js (:selected-element db)) (clj->js (:bulk-selection db)) (clj->js (:annotations db))) :keywordize-keys true))
                               plan (js->clj (if bulk?
                                               (bulk-proposal/propose text (clj->js (:case db)) (clj->js (vec (:bulk-selection db))) (clj->js (:measured-positions db)) (clj->js (:measured-sizes db)))
                                               (proposal/proposeChange (:text resolved) (clj->js (:case db)) (clj->js (:measured-positions db)) (clj->js (label-positions db)) (clj->js {:pid (:pid db) :mapping (:mapping db) :annotations (:annotations db) :dimensions (:measured-sizes db) :routes (:routes db)}))) :keywordize-keys true)
                               _ (when-not (allowed-plan? db plan)
                                   (throw (js/Error. "支路图纸支持名称、位号、图面位置、标注、文字和路线提案；其他工艺修改请使用支路编辑。")))
                               _ (when (and (:selection resolved) (not= (:selection resolved) (select-keys plan [:kind :id])))
                                   (throw (js/Error. "提案目标与选中对象不一致，请明确指令。")))]
                           (-> started (assoc :proposal (assoc plan :case-snapshot (:case db) :request-text text :sheet-id (get-in db [:drawing_book :active_id]) :positions-snapshot (:measured-positions db) :sizes-snapshot (:measured-sizes db) :selection-snapshot (:selection resolved)) :proposal-message nil)
                               (chat "assistant" "已生成本地提案，请查看画布预览并确认。")))
                         (catch :default error
                           (-> started (assoc :proposal nil :proposal-message nil :proposal-text (:proposal-text db))
                               (chat "assistant" (.-message error)))))))))

(rf/reg-event-db :proposal/discard
  (fn [db _] (-> db (assoc :proposal nil :proposal-message nil) (chat "assistant" "已放弃提案，图纸未修改。"))))

(defn- current-bulk-proposal? [db plan]
  (try
    (let [current (js->clj (bulk-proposal/propose (:request-text plan) (clj->js (:case db))
                                                  (clj->js (vec (:bulk-selection db))) (clj->js (:measured-positions db))
                                                  (clj->js (:measured-sizes db))) :keywordize-keys true)]
      (and (= (:positions-snapshot plan) (:measured-positions db)) (= (:sizes-snapshot plan) (:measured-sizes db))
           (= (select-keys plan [:operation :kind :ids :arrangement :before :after :dimensions])
              (select-keys current [:operation :kind :ids :arrangement :before :after :dimensions]))))
    (catch :default _ false)))

(defn- endpoint-draft
  "将审核通过的端点转换为既有属性检查器的受控输入。"
  [endpoint]
  (if endpoint (str (:unit_id endpoint) "/" (:port_id endpoint)) "boundary"))

(rf/reg-event-fx :proposal/apply
                 (fn [{:keys [db]} _]
                   (let [{:keys [operation kind id before after case-snapshot] :as plan} (:proposal db)
                         node-id (str "unit:" id)
                         unsupported? (or (not (supported-model? db)) (not (allowed-plan? db plan)))
                         text-unsupported? (and (or (contains? #{"move-text" "edit-text"} operation)
                                                    (and (= operation "delete") (= kind "annotation") (= "text" (:kind before))))
                                                (not (true? (get-in db [:editor-server-features :standalone_text]))))
                         stale? (or unsupported? text-unsupported? (not= (:sheet-id plan) (get-in db [:drawing_book :active_id]))
                                    (not= case-snapshot (:case db))
                                    (and (:selection-snapshot plan)
                                         (or (not= (:selection-snapshot plan) (select-keys (:selected-element db) [:kind :id]))
                                             (and (= "unit" kind) (> (count (:bulk-selection db)) 1))))
                                    (and (= operation "arrange") (not (current-bulk-proposal? db plan)))
                                    (and (= operation "move") (not= before (get-in db [:measured-positions node-id])))
                                    (and (= operation "move-junction")
                                         (or (not (branch-model? db)) (not= kind "junction")
                                             (not-any? #(= id (:id %)) (get-in db [:case :junctions]))
                                             (not (and (map? after) (every? #(and (number? %) (js/Number.isFinite %) (<= -1000000 % 1000000)) [(:x after) (:y after)])))
                                             (not= before (get-in db [:measured-positions (str "junction:" id)]))))
                                    (and (= operation "move-boundary")
                                         (or (not= kind "stream") (not (contains? #{"in" "out"} (:side plan)))
                                             (not (and (map? after) (every? #(and (number? %) (js/Number.isFinite %) (<= -1000000 % 1000000)) [(:x after) (:y after)])))
                                             (not= before (get-in db [:measured-positions (str "boundary:" (:side plan) ":" id)]))))
                                    (and (:relative plan) (or (not= (get-in plan [:relative :reference_before]) (get-in db [:measured-positions (str "unit:" (get-in plan [:relative :reference_id]))]))
                                                              (not= (get-in plan [:relative :size]) (get-in db [:measured-sizes node-id]))
                                                              (not= (get-in plan [:relative :reference_size]) (get-in db [:measured-sizes (str "unit:" (get-in plan [:relative :reference_id]))]))))
                                    (and (= operation "label-offset") (not= before (label-position db id)))
                                    (and (= operation "route-vertices")
                                         (or (not (vector? after)) (not (<= 1 (count after) 20))
                                             (not= before (get-in db [:routes (str "stream:" id)]))
                                             (not= (:positions-snapshot plan) (:measured-positions db))
                                             (not (route-edit/validRoute (clj->js (:case db)) (str "stream:" id) (clj->js after)))))
                                    (and (= operation "route-reset")
                                         (or (some? after) (not (vector? before)) (not (contains? (:routes db) (str "stream:" id)))
                                             (not= before (get-in db [:routes (str "stream:" id)]))
                                             (not= (:positions-snapshot plan) (:measured-positions db))
                                             (not (route-edit/validRoute (clj->js (:case db)) (str "stream:" id) (clj->js before)))))
                                    (and (contains? #{"delete" "move-annotation" "move-text" "edit-text"} operation) (= kind "annotation")
                                         (let [current (first (filter #(= id (:id %)) (:annotations db)))]
                                           (or (nil? current) (not= before current)))))]
                     (let [result (cond
                       (not (drag/editable-version? db))
                       {:db (assoc db :proposal-message "当前查看历史版本；请先恢复为最新版本后再应用提案。")}
                       (or (nil? plan) stale?) {:db (assoc db :proposal nil :proposal-message (cond
                                                   unsupported? "当前提案不支持此工艺模型版本或连接点；未修改模型。"
                                                   text-unsupported? "当前服务不支持图面文字保存，请更新并重启服务。"
                                                   :else "数据或位置已变化，请重新生成提案。"))}
                       (and (branch-model? db) (contains? #{nil "rename" "set-tag"} operation) (contains? #{"unit" "stream"} kind))
                       {:db (assoc db :proposal-message "正在准备支路名称或位号修改；原图尚未改变。")
                        :dispatch [:branch/start-from-proposal plan]}
                       (= operation "draw") {:db (assoc db :proposal nil :proposal-message "已提交图面线条；请检查并保存。")
                                             :dispatch [:editor/add-annotation after]}
                       (= operation "move-annotation") {:db (assoc db :proposal nil :proposal-message "已提交图面线条移动；不改变工艺连接，请检查并保存。")
                                                        :dispatch [:editor/move-annotation id (:points before) after]}
                       (= operation "move-text") {:db (assoc db :proposal nil :proposal-message "已提交图面文字移动；请检查并保存。")
                                                  :dispatch [:editor/move-text id (:position before) after before]}
                       (= operation "edit-text") {:db (assoc db :proposal nil :proposal-message "已提交图面文字修改；请检查并保存。")
                                                  :dispatch [:editor/set-text id before after]}
                       (contains? #{"add" "delete"} operation)
                       {:db (assoc db :proposal nil :proposal-message (if (= kind "annotation")
                                                                       (if (= "text" (:kind before)) "已提交图面文字删除；请检查并保存。" "已提交图面线条删除；不改变工艺连接，请检查并保存。")
                                                                       "已提交工艺编辑；请检查结果并保存。"))
                        :dispatch [:editor/apply (or (:edit plan) {:action (if (= kind "unit") "delete-unit" "delete-stream") :id id})]}
                       (= operation "arrange") {:db (let [positions (into {} (map (fn [[k v]] [(name k) v]) after))]
                                                        (-> db (update :positions merge positions) (update :measured-positions merge positions)
                                                            (assoc :proposal nil :proposal-message "设备排列已应用；工艺连接不变，请检查布局并保存。")
                                                            (update :generation inc)))}
                       (= operation "move") {:db (-> db (assoc-in [:positions node-id] after)
                                                     (assoc :proposal nil :proposal-message "设备已移动；请重新检查布局并保存图纸版本。")
                                                     (update :generation inc))}
                       (= operation "move-junction") {:db (-> db (assoc-in [:positions (str "junction:" id)] after)
                                                              (assoc :proposal nil :proposal-message "连接点已移动；工艺连接未改变，请检查线路并保存。")
                                                              (update :generation inc))}
                       (= operation "move-boundary") {:db (-> db (assoc-in [:positions (str "boundary:" (:side plan) ":" id)] after)
                                                              (assoc :proposal nil :proposal-message "图外连接符已移动；请重新检查布局并保存图纸版本。")
                                                              (update :generation inc))}
                       (= operation "route-vertices") {:db (-> db (assoc-in [:routes (str "stream:" id)] after)
                                                               (assoc :proposal nil :proposal-message "物流折点已更新；请检查路线并保存。")
                                                               (update :generation inc))}
                       (= operation "route-reset") {:db (-> db (update :routes dissoc (str "stream:" id))
                                                            (assoc :proposal nil :proposal-message "该物流已恢复自动走线；请检查路线并保存。")
                                                            (update :generation inc))}
                       (= operation "label-offset") {:db (-> db (assoc-in [:label_offsets (str "stream:" id)] after)
                                                             (assoc :proposal nil :proposal-message "标注位置已更新；请检查布局并保存。")
                                                             (update :generation inc))}
                       (= operation "set-tag")
                       {:db (assoc db :proposal nil :proposal-message "位号修改已提交；请检查并保存。")
                        :dispatch-n [[:select-element kind id (:name (first (filter #(= id (:id %)) (get-in db [:case (if (= kind "unit") :units :streams)]))))]
                                     [:tag-draft (or after "")] [:apply-label]]}
                       (= operation "set-condition")
                       {:db (assoc db :proposal nil :process-source (str "文字提案：" (:request-text plan)) :proposal-message "工况修改已提交；请检查并保存。")
                        :dispatch-n [[:select-element kind id (:name (first (filter #(= id (:id %)) (get-in db [:case :streams]))))]
                                     [:process-draft (keyword (:field plan)) (if (nil? after) "" (str after))] [:apply-process]]}
                       (= operation "reconnect")
                       {:db (assoc db :proposal nil :proposal-message "已提交重连；请检查工艺数据及可能的校验错误，再保存版本。")
                        :dispatch-n [[:select-element "stream" id (:name (first (filter #(= id (:id %)) (get-in db [:case :streams]))))]
                                     [:connection-draft :from (endpoint-draft (:from after))]
                                     [:connection-draft :to (endpoint-draft (:to after))]
                                     [:apply-connection]]}
                       :else {:db (assoc db :proposal nil :proposal-message "变更已应用到草稿；请检查并保存图纸版本。")
                              :dispatch-n [[:select-element kind id before] [:label-draft after] [:apply-label]]})]
                       (update result :db #(chat % "assistant" (:proposal-message %)))))))

(rf/reg-event-fx :proposal/load-config
                 (fn [_ _]
                   {:http {:url "/api/ai/status" :success [:proposal/config-loaded] :failure [:proposal/config-failed]}}))
(rf/reg-event-db :proposal/config-loaded
                 (fn [db [_ result]]
                   (assoc db :ai-config (if (and (:enabled result) (not= 3 (:proposal_validation_version result)))
                                          (assoc result :enabled false :outdated true)
                                          result))))
(rf/reg-event-db :proposal/config-failed
                 (fn [db _] (assoc db :ai-config {:enabled false})))

(rf/reg-event-fx :proposal/ai-start
  (fn [{:keys [db]} _]
    (let [model (:case db) text (:proposal-text db)]
      (if (and (supported-model? db) model (get-in db [:ai-config :enabled]) (not (:proposal-busy? db))
               (string? text) (<= 1 (count text) 300))
        (try
          (let [_ (when (some? (bulk-proposal/operation text))
                    (throw (js/Error. "多设备排列目前请使用“本地生成提案”。")))
                resolved (js->clj (proposal/resolveSelectedTarget text (clj->js model) (clj->js (:selected-element db)) (clj->js (:bulk-selection db)) (clj->js (:annotations db))) :keywordize-keys true)
                selection (:selection resolved) annotation? (= "annotation" (:kind selection))
                selected (when annotation? (first (filter #(= (:id selection) (:id %)) (:annotations db))))
                _ (when (and (branch-model? db) (not annotation?) (not (true? (get-in db [:editor-server-features :branch_ai_proposal]))))
                    (throw (js/Error. "当前服务不支持支路模型的自然语言提案，请更新服务。")))
                local-plan (when annotation?
                             (when-not (true? (get-in db [:editor-server-features :annotation_ai_proposal]))
                               (throw (js/Error. "当前服务不支持图面对象的模型提案；请更新服务或使用本地提案。")))
                             (js->clj (proposal/proposeChange (:text resolved) (clj->js model) (clj->js (:measured-positions db))
                                                             (clj->js (label-positions db))
                                                             (clj->js {:pid (:pid db) :mapping (:mapping db) :annotations (:annotations db)
                                                                       :dimensions (:measured-sizes db) :routes (:routes db)})) :keywordize-keys true))
                _ (when (and annotation? (not= selection (select-keys local-plan [:kind :id])))
                    (throw (js/Error. "提案目标与选中对象不一致，请明确指令。")))
                sheet (get-in db [:drawing_book :active_id])
                drawing-id (get-in db [:remote :drawing-id]) request-id (str (random-uuid))]
            {:db (-> db (chat "user" text) (assoc :proposal-busy? true :proposal nil :proposal-message nil :proposal-text "" :proposal-request-text text
                                                  :proposal-request-id request-id :proposal-request-selection selection))
             :http (if annotation?
                     {:url "/api/ai/annotation-proposal" :method "POST" :body {:text (:text resolved) :annotation (select-keys selected [:id :kind])}
                      :success [:proposal/ai-annotation-result model text sheet local-plan selection] :failure [:proposal/ai-failed request-id model text sheet drawing-id]}
                     {:url "/api/ai/proposal" :method "POST" :body {:text (:text resolved) :case model :history (vec (take-last 12 (:proposal-history db)))}
                      :success [:proposal/ai-result model text sheet (:measured-positions db) (label-positions db) (:measured-sizes db) (:routes db)] :failure [:proposal/ai-failed request-id model text sheet drawing-id]})})
          (catch :default error
            {:db (-> db (chat "user" text) (chat "assistant" (.-message error))
                     (assoc :proposal nil :proposal-message nil))}))
        {:db (assoc db :proposal-message (if (supported-model? db)
                                          "请先配置模型并填写修改指令。"
                                          "当前提案不支持此工艺模型版本或连接点；未发送数据。"))}))))

(rf/reg-event-fx :proposal/ai-bulk-start
  (fn [{:keys [db]} _]
    (let [model (:case db) text (:proposal-text db) sheet (get-in db [:drawing_book :active_id])
          drawing-id (get-in db [:remote :drawing-id]) request-id (str (random-uuid))]
      (if (and model (supported-model? db) (get-in db [:ai-config :enabled]) (not (:proposal-busy? db))
               (string? text) (<= 1 (count text) 300))
        (try
          (when-not (true? (get-in db [:editor-server-features :bulk_ai_proposal]))
            (throw (js/Error. "当前服务不支持多设备模型提案，请更新服务或使用本地提案。")))
          (when (and (some-> (bulk-proposal/operation text) (str/starts-with? "translate-"))
                     (not (true? (get-in db [:editor-server-features :bulk_translate_ai]))))
            (throw (js/Error. "当前服务不支持多设备平移模型提案，请更新服务或使用本地提案。")))
          (let [raw-plan (js->clj (bulk-proposal/propose text (clj->js model) (clj->js (vec (:bulk-selection db)))
                                                         (clj->js (:measured-positions db)) (clj->js (:measured-sizes db))) :keywordize-keys true)
                _ (when-not raw-plan (throw (js/Error. "请明确多设备排列方式。")))
                plan (assoc raw-plan :case-snapshot model :request-text text :sheet-id sheet
                                     :positions-snapshot (:measured-positions db) :sizes-snapshot (:measured-sizes db))]
            {:db (-> db (chat "user" text) (assoc :proposal-busy? true :proposal nil :proposal-message nil :proposal-text "" :proposal-request-text text :proposal-request-id request-id))
             :http {:url "/api/ai/bulk-proposal" :method "POST" :body {:text text :selected_ids (:ids plan)}
                    :success [:proposal/ai-bulk-result plan] :failure [:proposal/ai-failed request-id model text sheet drawing-id]}})
          (catch :default error
            {:db (-> db (chat "user" text) (chat "assistant" (.-message error))
                     (assoc :proposal nil :proposal-message nil))}))
        {:db (assoc db :proposal-message "请先配置模型并填写修改指令。")}))))

(rf/reg-event-db :proposal/ai-bulk-result
  (fn [db [_ plan result]]
    (let [returned (:proposal result)]
      (if (and (= (:case-snapshot plan) (:case db)) (= (:sheet-id plan) (get-in db [:drawing_book :active_id]))
               (= (:request-text plan) (:proposal-request-text db)) (current-bulk-proposal? db plan)
               (= #{:operation :arrangement :ids} (set (keys returned)))
               (= (:operation plan) (:operation returned)) (= (:arrangement plan) (:arrangement returned)) (= (:ids plan) (:ids returned)))
        (-> db (assoc :proposal-busy? false :proposal plan :proposal-message nil)
            (chat "assistant" "模型已生成提案，请查看画布预览并确认；图纸尚未修改。"))
        (-> db (assoc :proposal-busy? false :proposal nil :proposal-message nil)
            (chat "assistant" "请求期间选区或图面已变化，或模型提案无效；请重新生成。"))))))

(defn- annotation-result-matches? [local returned]
  (let [{:keys [operation kind id before after]} local
        identity? (and (= operation (:operation returned)) (= kind (:kind returned)) (= id (:id returned)))
        dx (:dx returned) dy (:dy returned)
        moved? (fn [a b] (and (number? dx) (number? dy) (js/Number.isFinite dx) (js/Number.isFinite dy)
                               (= (:x b) (+ (:x a) dx)) (= (:y b) (+ (:y a) dy))))]
    (and identity?
         (case operation
           "move-text" (and (= #{:operation :kind :id :dx :dy} (set (keys returned))) (moved? (:position before) after))
           "move-annotation" (and (= #{:operation :kind :id :dx :dy} (set (keys returned)))
                                  (= (count (:points before)) (count after))
                                  (every? true? (map moved? (:points before) after)))
           "edit-text" (and (= #{:operation :kind :id :after} (set (keys returned))) (= after (:after returned)))
           "delete" (= #{:operation :kind :id} (set (keys returned)))
           false))))

(rf/reg-event-db :proposal/ai-annotation-result
  (fn [db [_ model text sheet local-plan selection result]]
    (let [current (first (filter #(= (:id selection) (:id %)) (:annotations db)))
          returned (:proposal result)]
      (if (and (= model (:case db)) (= sheet (get-in db [:drawing_book :active_id])) (= text (:proposal-request-text db))
               (= selection (:proposal-request-selection db)) (= selection (select-keys (:selected-element db) [:kind :id]))
               (= (:before local-plan) current) (annotation-result-matches? local-plan returned))
        (-> db (assoc :proposal-busy? false :proposal (assoc local-plan :case-snapshot model :request-text text :sheet-id sheet
                                                            :selection-snapshot selection) :proposal-message nil)
            (chat "assistant" "模型已生成提案，请查看画布预览并确认；图纸尚未修改。"))
        (-> db (assoc :proposal-busy? false :proposal nil :proposal-message nil)
            (chat "assistant" "请求期间对象已变化，或模型提案无效；请重新生成。"))))))

(rf/reg-event-db :proposal/ai-result
                 (fn [db [_ model text sheet-id measured labels sizes routes result]]
                   (let [plan (:proposal result) move? (= "move" (:operation plan)) boundary-move? (= "move-boundary" (:operation plan)) junction-move? (= "move-junction" (:operation plan)) relative? (contains? #{"relative" "near"} (:operation plan)) near? (= "near" (:operation plan)) label? (= "label-offset" (:operation plan)) route? (= "route-vertices" (:operation plan)) reset-route? (= "route-reset" (:operation plan))
                         items (get model (case (:kind plan) "unit" :units "junction" :junctions :streams))
                         item (first (filter #(= (:id plan) (:id %)) items))
                         reference (when relative? (first (filter #(= (:reference_id plan) (:id %)) (:units model))))
                         relative-plan (when (and relative? item reference)
                                         (try (js->clj (if near? (proposal/nearMove (clj->js item) (clj->js reference) (clj->js measured) (clj->js sizes))
                                                           (proposal/relativeMove (clj->js item) (clj->js reference) (:direction plan) (clj->js measured) (clj->js sizes))) :keywordize-keys true)
                                              (catch :default _ nil)))
                         before (get measured (cond boundary-move? (str "boundary:" (:side plan) ":" (:id plan))
                                                    junction-move? (str "junction:" (:id plan))
                                                    :else (str "unit:" (:id plan))))
                         after (when (and (or move? boundary-move? junction-move?) before (number? (:dx plan)) (number? (:dy plan)))
                                 {:x (+ (:x before) (:dx plan)) :y (+ (:y before) (:dy plan))})
                         route-before (get routes (str "stream:" (:id plan)))
                         label-before (get labels (str "stream:" (:id plan)))
                         label-after (when (and label? label-before (number? (:offset plan)) (<= -1000 (:offset plan) 1000))
                                       (assoc label-before :offset (:offset plan)))
                         geometry-ok? (and after (every? #(and (js/Number.isFinite %) (<= -1000000 % 1000000)) (vals after)))
                         add? (= "add" (:operation plan))
                         valid-add? (when add?
                                      (try
                                        (let [result (js->clj (model-editor/applyEdit (clj->js model) (clj->js (:pid db)) (clj->js (:mapping db)) (clj->js (:edit plan))) :keywordize-keys true)
                                              added (first (filter #(= (:id plan) (:id %)) (get result (if (= "unit" (:kind plan)) :units :streams))))]
                                          (and (nil? item) (= added (:after plan))))
                                        (catch :default _ false)))
                         valid? (cond
                                  add? valid-add?
                                  relative? (and relative-plan (= measured (:measured-positions db)) (= sizes (:measured-sizes db)))
                                  move? (and (= "unit" (:kind plan)) (= measured (:measured-positions db)) geometry-ok?)
                                  junction-move? (and (= "junction" (:kind plan)) (branch-model? db) item
                                                      (= measured (:measured-positions db)) geometry-ok?)
                                  boundary-move? (and (= "stream" (:kind plan)) (contains? #{"in" "out"} (:side plan)) item
                                                      (nil? (get item (if (= "in" (:side plan)) :from :to)))
                                                      (= measured (:measured-positions db)) geometry-ok?)
                                  label? (and (= "stream" (:kind plan)) label-after (= label-before (label-position db (:id plan))))
                                  route? (and (= "stream" (:kind plan)) (vector? (:after plan)) (<= 1 (count (:after plan)) 20) (seq measured) (= measured (:measured-positions db))
                                              (= route-before (get-in db [:routes (str "stream:" (:id plan))]))
                                              (not= route-before (:after plan))
                                              (route-edit/validRoute (clj->js model) (str "stream:" (:id plan)) (clj->js (:after plan))))
                                  reset-route? (and (= "stream" (:kind plan)) (nil? (:after plan)) (seq measured) (= measured (:measured-positions db))
                                                    (contains? routes (str "stream:" (:id plan))) (vector? route-before)
                                                    (= route-before (get-in db [:routes (str "stream:" (:id plan))]))
                                                    (route-edit/validRoute (clj->js model) (str "stream:" (:id plan)) (clj->js route-before)))
                                  (= "delete" (:operation plan)) (= (:before plan) item)
                                  (= "set-tag" (:operation plan)) (= (:before plan) (:tag item))
                                  (= "reconnect" (:operation plan)) (and (= "stream" (:kind plan)) (= (:before plan) (select-keys item [:from :to])))
                                  :else (= (:before plan) (:name item)))
                         proposal (if relative? relative-plan (cond-> plan (or move? boundary-move? junction-move?) (assoc :before before :after after) label? (assoc :before label-before :after label-after) route? (assoc :before route-before :positions-snapshot measured) reset-route? (assoc :before route-before :positions-snapshot measured)))]
                     (if (and (allowed-plan? db proposal) (= model (:case db)) (= sheet-id (get-in db [:drawing_book :active_id])) (= text (:proposal-request-text db))
                              (or (nil? (:proposal-request-selection db))
                                  (and (= (:proposal-request-selection db) (select-keys (:selected-element db) [:kind :id]))
                                       (= (:proposal-request-selection db) (select-keys plan [:kind :id]))
                                       (or (not= "unit" (:kind plan)) (<= (count (:bulk-selection db)) 1))))
                              (or add? item) valid?)
                       (-> db (assoc :proposal-busy? false :proposal (assoc proposal :case-snapshot model :request-text text :sheet-id sheet-id
                                                                          :selection-snapshot (:proposal-request-selection db)) :proposal-message nil)
                           (chat "assistant" "模型已生成提案，请查看画布预览并确认；图纸尚未修改。"))
                       (-> db (assoc :proposal-busy? false :proposal nil :proposal-message nil)
                           (chat "assistant" "请求期间数据或位置已变化，或提案无效；请重新生成。"))))))
(rf/reg-event-db :proposal/ai-failed
  (fn [db [_ request-id model text sheet drawing-id error]]
    (if (not= request-id (:proposal-request-id db))
      db
      (let [restore? (and (= model (:case db)) (= sheet (get-in db [:drawing_book :active_id]))
                          (= drawing-id (get-in db [:remote :drawing-id]))
                          (= text (:proposal-request-text db))
                          (or (nil? (:proposal-text db)) (= "" (:proposal-text db))))]
        (-> db
            (assoc :proposal-busy? false :proposal nil :proposal-message nil)
            (cond-> restore? (assoc :proposal-text text))
            (chat "assistant" (get-in error [:error :message] "模型提案失败")))))))

(defn panel
  "展示受限命令与确认前后的变更。"
  [db]
  (let [plan (:proposal db) history-ref (hooks/use-ref nil)
        impact (when plan (js->clj (preview/affected (clj->js plan) (clj->js (:case db)) (clj->js (:routes db))
                                                     (clj->js (:pid db)) (clj->js (:measured-positions db)) (clj->js (:measured-sizes db))) :keywordize-keys true))]
    (hooks/use-effect (fn [] (when-let [element (.-current history-ref)]
                               (set! (.-scrollTop element) (.-scrollHeight element))) js/undefined)
                      [(count (:proposal-history db)) (:proposal-busy? db)])
    [:section.inspector-section.chat-section {:class (when plan "has-proposal")}
     [:div.chat-heading [:strong "AI 图纸助手"] [:span "提案需确认后应用"]]
     [:p.chat-subtitle (cond
                         (get-in db [:ai-config :outdated]) "模型服务版本过旧，请更新并重启服务；当前可使用本地规则。"
                         (get-in db [:ai-config :enabled]) (str "模型服务：" (get-in db [:ai-config :host]) " · 指令及设备、物流和连接信息将发送至模型服务。")
                         :else "模型未配置，可使用本地规则。")]
     [:div.chat-history {:ref history-ref :role "log" :aria-label "对话记录" :aria-live "polite"}
      (if (seq (:proposal-history db))
        (for [[i message] (map-indexed vector (:proposal-history db))]
          ^{:key i} [:div {:class (str "chat-message " (if (= "user" (:role message)) "chat-user" "chat-assistant"))}
                     [:strong (if (= "user" (:role message)) "我" "图纸助手")]
                     [:p (:text message)]])
        [:div.chat-empty [:strong "描述您想怎样修改"]
         [:p "例如：把精馏塔向右移动 50。"]
         [:p "选中设备后也可以说：把选中的设备向右移动 50。"]
         [:p "框选多台设备后可以说：把选中的设备左对齐，或把选中的设备整体向右移动 50。"]
         [:p "也可以说：塔顶冷凝器跟精馏塔应该紧挨着。"]
         [:p "提案会先预览，确认后才应用。"]])
      (when (:proposal-busy? db) [:div.chat-message.chat-assistant [:strong "图纸助手"] [:p "正在生成提案…"]])]
     (when plan
       [:div.proposal-card
        [:p (if (= "bulk-unit" (:kind plan)) (str "所选设备 " (str/join "、" (:ids plan))) (str (case (:kind plan) "unit" "设备 " "stream" "物流 " "junction" "连接点 " "图面 ") (:id plan)))]
        (when (seq (:overlaps impact)) [:p.error-message.proposal-overlap {:role "alert"} (str "目标位置可能与以下对象重叠：" (str/join "、" (map #(or (:tag %) (:name %) (:id %)) (:overlaps impact))))])
        (case (:operation plan)
          "arrange" [:div [:p (str "操作：" (bulk-proposal/describe (:arrangement plan)))]
                     [:p.hint "虚线框为目标位置；确认后只改变设备位置，不改变工艺连接。"]
                     [:p.hint "移动或排列可能使设备遮挡物流或文字；应用后请运行布局检查，必要时撤销或手动调整。"]]
          "draw" [:div [:p (str "图面线条坐标：" (js/JSON.stringify (clj->js (:after plan))))] [:p.hint "仅为图面标注，不代表物流。"]]
          "move-text" [:div [:p (str "原文字：" (get-in plan [:before :text]))]
                       [:p (str "原位置：" (js/JSON.stringify (clj->js (get-in plan [:before :position]))))]
                       [:p (str "新位置：" (js/JSON.stringify (clj->js (:after plan))))]]
          "edit-text" [:div [:p (str "原文字：" (get-in plan [:before :text]))] [:p (str "新文字：" (:after plan))]]
          "move-annotation" [:div [:p (str "原坐标：" (js/JSON.stringify (clj->js (get-in plan [:before :points]))))]
                             [:p (str "新坐标：" (js/JSON.stringify (clj->js (:after plan))))]
                             [:p.hint "仅移动图面线条，不改变工艺连接。"]]
          "add" [:div [:p "新增对象（工况待定）："] [:pre (js/JSON.stringify (clj->js (:after plan)) nil 2)]]
          "delete" [:div [:p "删除对象："] [:pre (js/JSON.stringify (clj->js (:before plan)) nil 2)] [:p.hint "系统会检查关联物流和 P&ID 审核记录。"]]
          "set-tag" [:div [:p (str "原位号：" (or (:before plan) "待定"))] [:p (str "新位号：" (or (:after plan) "待定"))]]
          "set-condition" [:div [:p (str "字段：" (name (:field plan)) " · 原值：" (or (:before plan) "待定"))]
                           [:p (str "输入：" (:input plan) " · 新值（内部单位）：" (or (:after plan) "待定"))]
                           [:p.hint "人工工况修改会保留首次原值并使相关 P&ID 候选待复核。"]]
          "route-reset" [:div [:p (str "当前手工折点：" (js/JSON.stringify (clj->js (:before plan))))]
                         [:p.hint "确认后移除该物流的手工折点并自动计算路线，不改变工艺连接。"]]
          "route-vertices" [:div [:p (str "原折点：" (if (nil? (:before plan)) "自动走线（无手工折点）" (js/JSON.stringify (clj->js (:before plan)))))]
                            [:p (str "新折点：" (js/JSON.stringify (clj->js (:after plan))))]
                            [:p.hint "蓝圈表示候选折点；确认后自动计算路线，不改变工艺连接。"]]
          "label-offset" [:div [:p (str "原标注偏移：" (get-in plan [:before :offset]))]
                          [:p (str "新标注偏移：" (get-in plan [:after :offset]))]
                          [:p.hint "仅调整图面标注，需重新检查布局。"]]
          "move-junction" [:div [:p (str "原位置：" (get-in plan [:before :x]) ", " (get-in plan [:before :y]))]
                           [:p (str "新位置：" (get-in plan [:after :x]) ", " (get-in plan [:after :y]))]
                           [:p.hint "只移动连接点图面位置，不改变物流端点；请检查相交和重叠。"]]
          "move-boundary" [:div [:p (str "图外" (if (= "in" (:side plan)) "输入" "输出") "连接符")]
                           [:p (str "原位置：" (get-in plan [:before :x]) ", " (get-in plan [:before :y]))]
                           [:p (str "新位置：" (get-in plan [:after :x]) ", " (get-in plan [:after :y]))]
                           [:p.hint "只调整图面位置，不改变物流连接；应用后请检查走线。"]]
          "move" [:div [:p (str "原位置：" (get-in plan [:before :x]) ", " (get-in plan [:before :y]))]
                  [:p (str "新位置：" (get-in plan [:after :x]) ", " (get-in plan [:after :y]))]
                  [:p.hint "平移后须重新检查管线及图面布局。"]]
          "reconnect" [:div [:p (str "原连接：" (endpoint-draft (get-in plan [:before :from])) " → " (endpoint-draft (get-in plan [:before :to])))]
                       [:p (str "新连接：" (endpoint-draft (get-in plan [:after :from])) " → " (endpoint-draft (get-in plan [:after :to])))]
                       [:p.hint "重连涉及工艺语义；系统检查引用、方向、占用及合成案例平衡，仍需工程师复核。"]]
          [:div [:p (str "原名称：" (:before plan))]
           [:p (str "新名称：" (:after plan))]
           [:p.hint "修改会使相关 P&ID 候选退回待复核。"]])
        [:div.proposal-impact
         [:strong "影响预览"]
         [:p (str "关联物流 " (count (:streams impact)) " 条 · 手工折线 " (:manualRoutes impact) " 条 · P&ID 候选 " (:candidates impact) " 项")]
         (when (seq (:streams impact)) [:p (str/join "、" (map #(or (:tag %) (:name %) (:id %)) (:streams impact)))])
         (when (pos? (:manualRoutes impact)) [:p.hint (case (:operation plan) "route-vertices" "确认后将用预览中的折点替换当前折点。" "route-reset" "确认后将清除当前物流的手工折点。" "手工折点会保留；请在应用后检查相关管线。")])
         (when (:relative plan) [:p.hint (str "相对放置使用建议间距 " (get-in plan [:relative :gap]) " 画布单位；请在图上核对。")])
         [:p.hint (case (:operation plan) "draw" "蓝色虚线是待确认的图面线条，不代表物流。" "route-vertices" "高亮为受影响物流，蓝圈表示候选折点；应用后请检查自动走线。" "route-reset" "高亮为受影响物流；确认后请检查自动走线。" "高亮为受影响对象；虚线框是位置预览，应用后线路仍需重新检查。") ]]
        [:div.proposal-actions
         [:button {:on-click #(rf/dispatch [:proposal/apply])} "确认应用到草稿"]
         [:button {:on-click #(rf/dispatch [:proposal/discard])} "放弃提案"]]])
     [:p.chat-note "记录保留在当前页面会话；工艺对象请求会发送最近 12 条作参考，图面对象或多选排列只发送本次指令和所选对象的 ID（图面对象还发送类型）。每次修改须明确对象和要求。"]
     [:label.property-field {:for "proposal-command"} "修改指令"]
     [:textarea#proposal-command {:value (or (:proposal-text db) "") :max-length 300 :rows 3
                                  :placeholder "描述要如何修改图纸…"
                                  :on-change #(rf/dispatch-sync [:proposal/text (.. % -target -value)])}]
     [:div.chat-actions
      [:button {:disabled (or (nil? (:case db)) (:proposal-busy? db) (str/blank? (:proposal-text db))) :on-click #(rf/dispatch [:proposal/prepare])} "本地生成提案"]
      [:button.primary {:disabled (or (nil? (:case db)) (not (get-in db [:ai-config :enabled])) (:proposal-busy? db) (str/blank? (:proposal-text db)))
                        :on-click #(rf/dispatch [(if (some? (bulk-proposal/operation (:proposal-text db))) :proposal/ai-bulk-start :proposal/ai-start)])} "发送给模型"]]
     (when-let [message (:proposal-message db)] [:p.hint {:role "status"} message])
     (when-let [message (:editor-message db)] [:p.hint {:role "status"} message])]))
