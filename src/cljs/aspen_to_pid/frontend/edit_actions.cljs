(ns aspen-to-pid.frontend.edit-actions
  "Split an instruction into reviewable edits on the active sheet."
  (:require [aspen-to-pid.frontend.pid :as pid]
            [aspen-to-pid.frontend.editor :as editor]
            [aspen-to-pid.frontend.remote :as remote]
            [aspen-to-pid.edit-plan :as group]
            ["./edit-run.js" :as task]
            [clojure.string :as str]
            [re-frame.core :as rf]
            [aspen-to-pid.frontend.state :as state]
            [aspen-to-pid.frontend.canvas :as canvas]
            [aspen-to-pid.frontend.pid-canvas :as pid-canvas]
            [aspen-to-pid.frontend.unit-symbol :as unit-symbol]
            [aspen-to-pid.frontend.legend :as legend]
            [aspen-to-pid.frontend.session-log :as log]
            [aspen-to-pid.frontend.pfd-controls :as controls]
            [aspen-to-pid.frontend.pid-drag :as drag]
            ["./legacy-model-guard.js" :as legacy]
            ["./customer-symbols.js" :as customer]
            ["./pfd-control-layer.js" :as glyphs]
            ["./edit-actions.js" :as planner]))

(defn- context [db]
  [(get-in db [:remote :drawing-id]) (get-in db [:remote :drawing-base])
   (get-in db [:drawing_book :active_id]) (:case db) (:symbols db) (:mapping db) (:pid db)
   (:routes db) (:pid_routes db) (:positions db) (:label_offsets db) (:annotations db) (:selected-element db) (:bulk-selection db) (:drawing_book db) @canvas/layer-settings (:drawing-shared (:remote db))])

(defn- catalog [db]
  (let [types (distinct (map :type (get-in db [:case :units])))]
    (into (vec (:symbols db))
          (for [kind types entry (unit-symbol/customer-choices {:type kind})]
            {:id (str "builtin/" (:id entry)) :name (:name entry) :kind kind :customer true
             :shape "customer-vector" :vector_snapshot (:geometry entry) :color "#ffffff"}))))

(defn- history [db role text]
  (log/add db role text))

(defn- active-layout [db]
  (if (some #(and (= (:id %) (get-in db [:drawing_book :active_id])) (= (:kind %) "pid")) (get-in db [:drawing_book :sheets]))
    (pid-canvas/valve-layout db)
    (canvas/valve-layout db)))

(defn- evaluate-plan [db plan]
  (let [choices (catalog db)
        layout (when (some #{"valve" "instrument"} (:kinds plan))
                 (try (active-layout db)
                      (catch :default _ nil)))
        result (js->clj (planner/makePlan (clj->js (:clauses plan)) (clj->js (:kinds plan))
                          (clj->js (:answers plan)) (clj->js {:model (:case db) :pid (:pid db)
                            :symbols (mapv #(select-keys % [:id :kind :name :customer]) choices)
                            :mapping (:mapping db) :selected (:selection plan) :layout layout})) :keywordize-keys true)
        questions (:questions result)]
    (-> db (assoc :edit-actions (merge plan result) :proposal-busy? false :proposal-message nil)
        (log/offer (if (seq questions) (:prompt (first questions))
                              (str "请确认以下修改。\n" (str/join "\n" (map (fn [r] (str (:title r) " · " (:target r) "  " (when (seq (:before r)) (str (:before r) " → ")) (:after r))) (:rows result)))))))))

(defn pilot? [db] (true? (get-in db [:editor-server-features :ai_edit_runs_v1])))

(rf/reg-fx :edit-request
  (fn [[token op data]]
    (-> (task/run token op (clj->js data))
        (.then (fn [response]
                 (when response (rf/dispatch [:edit-actions/progress token (js->clj response :keywordize-keys true)]))))
        (.catch (fn [e] (rf/dispatch [:edit-actions/failed token {:message (.-message e)}]))))))

(defn- send! [db plan op payload]
  {:db (assoc db :edit-actions plan :proposal-busy? true :proposal-message nil)
   :edit-request [(:token plan) op payload]})

(defn- create-run [db plan]
  (try
    (let [snap (remote/drawing-snapshot db)
          geometry (active-layout db)]
      (cond
        (>= (count (:edit_journal db)) 2000) {:db (assoc db :proposal-message "图页修改记录已达上限，请先保存并分段记录。")}
        (some :locked (vals @canvas/layer-settings)) {:db (assoc db :proposal-message "画布图层已锁定，解锁后再预览。")}
        (nil? geometry) {:db (assoc db :proposal-message "请在编辑总图完成加载后重试。")}
        :else
        (send! db (assoc plan :run? true) "start"
          {:request_id (:token plan) :snapshot snap :selection (:selection plan) :geometry geometry
           :clauses (:clauses plan) :mode (name (:mode plan)) :positions (merge (:measured-positions db) (:positions db))
           :bulk (vec (:bulk-selection db)) :dimensions (:measured-sizes db) :labels (:auto-label-positions db)
           :drawing_id (get-in db [:remote :drawing-id]) :base_version (get-in db [:remote :drawing-base])
           :sheet_id (get-in db [:drawing_book :active_id])
           :catalog (mapv #(select-keys % [:id :kind :name :customer]) (catalog db))})))
    (catch :default e {:db (assoc db :proposal-message (.-message e))})))

(defn- classify [db plan]
  (cond
    (and (pilot? db) (#{:pi :local :direct} (:mode plan)))
    ;; Explicit indicator requests use the same server-side object, layout
    ;; and confirmation checks without depending on the online classifier.
    (create-run db (if (and (= 1 (count (:clauses plan))) (planner/explicitIndicator (first (:clauses plan))))
                     (assoc plan :mode :local) plan))
    (and (= :model (:mode plan)) (not-any? #(= "instrument" (planner/localKind %)) (:clauses plan)))
    {:db (assoc db :edit-actions plan :proposal-busy? true :proposal-message nil)
     :http {:url "/api/ai/edit-actions" :method "POST" :body {:clauses (:clauses plan)}
            :success [:edit-actions/received (:token plan)] :failure [:edit-actions/failed (:token plan)]}}
    :else {:db (evaluate-plan db (assoc plan :kinds (mapv planner/localKind (:clauses plan))))}))

(defn- start [db mode text]
  (when-let [p (:edit-actions db)] (when (:run? p) (task/run (:token p) "cancel" nil)))
  (let [parts (js->clj (planner/splitInstructions text) :keywordize-keys true)
        clean (-> db (assoc :proposal nil :edit-actions nil :proposal-message nil) (log/submit text))]
    (cond
      (or (:unclosed parts) (empty? (:clauses parts)) (> (count (:clauses parts)) 10) (> (count text) 300))
      {:db (history clean "assistant" "请补全引号，并在 300 字、10 个动作以内描述修改。")}
      (or (not (or (legacy/supportsLegacyModel (clj->js (:case db)))
                       (and (pilot? db) (#{:pi :local :direct} mode) (drag/supported? db))))
          (not (drag/editable-version? db)))
      {:db (history clean "assistant" "当前模型页不支持这组编辑，请打开可编辑的工艺模型页。")}
      :else
      (classify clean {:token (str (random-uuid)) :mode mode :base (context db) :selection (:selected-element db)
                       :text text :clauses (:clauses parts) :answers {}}))))

(defn- answer [db value]
  (let [plan (:edit-actions db) {:keys [index field]} (first (:questions plan))
        db (log/submit db value)]
    (cond
      (not= (:base plan) (context db)) {:db (assoc db :edit-actions nil :proposal-message "图页或对象已变化，请重新生成提案。")}
      (str/blank? value) {:db db}
      (:run? plan) (send! db plan "answers" {:question_id (str index "-" field) :answer_text value})
      (= field "placement") {:db (evaluate-plan db plan)}
      (= field "clause")
      (let [{:keys [clauses unclosed]} (js->clj (planner/splitInstructions value) :keywordize-keys true)
            prior (:clauses plan)
            revised (vec (concat (subvec prior 0 index) clauses (subvec prior (inc index))))
            shift (dec (count clauses))
            answers (into {} (keep (fn [[i a]] (when (not= i index) [(if (> i index) (+ i shift) i) a])) (:answers plan)))]
        (if (or unclosed (empty? clauses) (> (count revised) 10) (> (reduce + (map count revised)) 300))
          {:db (assoc db :proposal-message "请缩短补充说明并写完整名称。")}
          (classify db (-> plan (dissoc :rows :questions) (assoc :token (str (random-uuid)) :clauses revised :answers answers)))))
      :else (let [old (get-in plan [:answers index :tap])
                  combined (if (and (= field "tap") (seq old) (not (some #(= value (:value %)) (:options (first (:questions plan))))))
                             (str old " " value) value)]
              {:db (evaluate-plan db (assoc-in plan [:answers index (keyword field)] combined))}))))

(rf/reg-event-fx :edit-actions/start
  (fn [{:keys [db]} [_ mode]]
    (let [text (str/trim (or (:proposal-text db) ""))]
      (cond (:proposal-busy? db) {:db db}
            (seq (get-in db [:edit-actions :questions])) (answer db text)
            :else (start db mode text)))))

(rf/reg-event-fx :edit-actions/answer
  (fn [{:keys [db]} [_ value]] (if (and (not (:proposal-busy? db)) (seq (get-in db [:edit-actions :questions])))
                                  (answer db value) {:db db})))

(rf/reg-event-db :edit-actions/received
  (fn [db [_ token response]]
    (let [p (:edit-actions db)]
      (cond (not= token (:token p)) db
            (not= (:base p) (context db)) (assoc db :edit-actions nil :proposal-busy? false :proposal-message "对象已变化，请重新生成提案。")
            :else (evaluate-plan db (assoc p :kinds (:actions response)))))))

(rf/reg-event-db :edit-actions/failed
  (fn [db [_ token error]]
    (if (= token (get-in db [:edit-actions :token]))
      (-> db (assoc :edit-actions nil :proposal-busy? false)
          (history "assistant" (or (:message error) "未生成完整的修改预览，请补充对象和修改要求后重试。"))) db)))

(rf/reg-event-db :edit-actions/discard
  (fn [db _]
    (when (get-in db [:edit-actions :run?]) (task/run (get-in db [:edit-actions :token]) "cancel" nil))
    (-> db (assoc :edit-actions nil :proposal-busy? false :proposal-message nil)
                 (history "assistant" "已放弃这组修改。"))))

(defn- check! [ok message] (when-not ok (throw (js/Error. message))))

(defn- valve-symbol [description]
  (first (filter #(= description (.-name %)) customer/symbols)))

(defn- apply-row [db plan row]
  (let [{:keys [op id kind after symbol stream distance key]} row
        data (:payload row) value (:after data)
        route (str "stream:" id)
        pid-page? (some #(and (= (:id %) (get-in db [:drawing_book :active_id])) (= (:kind %) "pid")) (get-in db [:drawing_book :sheets]))
        route-key (if pid-page? :pid_routes :routes)
        pipe (first (filter #(= id (:id %)) (get-in db [:case :streams])))
        unit (first (filter #(= id (:id %)) (get-in db [:case :units])))
        request (str "用户改图指令：" (subs (:text plan) 0 (min 175 (count (:text plan)))))]
    (case op
      "move-junction" (state/place-node db (str "junction:" id) value)
      "set-tag"
      (let [x (if (= "unit" kind) unit pipe)
            result (state/apply-label-values (assoc db :branch-ai-trial? (:run? plan)) kind id (:name x) (or value "") request)]
        (check! (get-in result [:label-feedback :ok?]) "位号修改未通过校验。") result)
      ("move" "move-boundary")
      (let [ref (:relative data)]
        (cond-> (state/place-node db (if (= op "move") (str "unit:" id) (str "boundary:" (:side data) ":" id)) value)
          ref (assoc-in [:positions (str "unit:" (:reference_id ref))] (:reference_before ref))))
      "arrange" (reduce-kv (fn [acc k v] (state/place-node acc (name k) v)) db value)
      "route-reset" (assoc db route-key (dissoc (or (get db route-key) (:routes db)) route))
      "route-vertices" (assoc db route-key (assoc (or (get db route-key) (:routes db)) route value))
      "label-offset" (assoc-in db [:label_offsets route] value)
      "draw" (update db :annotations (fnil conj []) {:id (str "mark-" (:token plan) "-" key) :kind "polyline" :points value})
      ("move-text" "edit-text" "move-annotation")
      (let [field (case op "move-text" :position "edit-text" :text :points)]
        (update db :annotations #(mapv (fn [x] (if (= id (:id x)) (assoc x field value) x)) %)))
      ("add" "delete" "set-condition" "reconnect")
      (let [endpoint #(if % (str (:unit_id %) "/" (:port_id %)) "boundary")
            tmp (assoc db :selected-element {:kind "stream" :id id} :error nil)
            result (case op
                     "set-condition"
                     (let [fields (into {} (for [k [:temperature_k :pressure_pa_abs :mass_flow_kg_h]] [k (str (get pipe k))]))]
                       (state/apply-process (assoc tmp :process-source request :process-draft (assoc fields (keyword (:field data)) (str value))) nil))
                     "reconnect"
                     (state/apply-connection (-> tmp (assoc :from-draft (endpoint (:from value)) :to-draft (endpoint (:to value)))
                                                 (assoc-in [:remote :reason] request)) nil)
                     (editor/apply-edit db [nil (:edit data)]))]
        (check! (not= (:generation db) (:generation result)) (or (:error result) (:editor-message result) "修改未通过模型校验。"))
        (if (= op "reconnect")
          ;; Preserve existing locations when ELK would otherwise rearrange unrelated branches.
          (let [placed (if pid-page? (:positions db) (merge (:measured-positions db) (:positions db)))]
            (assoc result :positions
                   (cond-> placed
                     (:from value) (dissoc (str "boundary:in:" id))
                     (:to value) (dissoc (str "boundary:out:" id)))))
          result))
      "update_control"
      (-> db
          (update-in [:pid :items]
                     #(mapv (fn [obj] (if (= id (:id obj))
                                         (cond-> (assoc obj (keyword (:field row)) after)
                                           (:description row) (assoc :function (:description row))) obj)) %))
          (controls/invalidate-related id))
      ("add_signal" "withdraw_signal")
      (let [result (if (= op "add_signal")
                     (pid/add-signal (assoc-in db [:pid-ui :signal-form] {:source (:source row) :target (:dest row) :basis request})
                                     [nil (str "signal-" (:token plan) "-" key)])
                     (pid/withdraw-signal (assoc-in db [:pid-ui :signal-withdrawal id] request) [nil id]))]
        (check! (not= (:pid-ui-revision db) (:pid-ui-revision result)) (get-in result [:pid-ui :message]))
        result)
      "rename"
      (let [item (if (= kind "unit") unit (first (filter #(= id (:id %)) (get-in db [:case :streams]))))
            result (state/apply-label-values (assoc db :branch-ai-trial? (:run? plan)) kind id after (or (:tag item) "") request)]
        (check! (and item (get-in result [:label-feedback :ok?])) "名称变更未通过当前模型校验。") result)
      "symbol"
      (let [result (unit-symbol/apply-choice (assoc db :branch-ai-trial? (:run? plan)) unit symbol request)]
        (check! (and unit (not= (:generation db) (:generation result))) (:unit-symbol-message result)) result)
      ("instrument" "valve") db
      "bind"
      (let [valve (first (filter #(and (#{"valve" "instrument"} (:op %)) (= key (:key %))) (:rows plan)))
            pid (or (:pid db) {:schema_version "0.2.0" :source_version (or (get-in db [:remote :drawing-base]) 1) :items [] :signals []})
            valve-id (group/item-id (:token plan) key (:op valve))
            instrument? (= "instrument" (:op valve))
            symbol (when-not instrument? (valve-symbol (:valveType valve)))
            item (cond-> (controls/pipe-item valve-id (if instrument? "instrument" "valve") stream
                                         (or (:description valve) (:valveType valve)) request
                                         (when-not (:anchor row) {:distance distance :offset (or (:offset row) 0)}))
                   instrument? (assoc :symbol_code (:code valve) :tag (:tag valve)
                                      :note (str request (when (:anchor row) "。设备本体示意，介质侧和测点位置待确认") "。测点与候选位号待工程复核。"))
                   (:anchor row) (assoc :equipment_anchor (:anchor row))
                   symbol (assoc :symbol {:file (.-file symbol) :name (.-name symbol)}))]
        (check! (and valve (true? (get-in db [:editor-server-features :pfd_control_objects]))
                     (some #(= stream (:id %)) (get-in db [:case :streams])) (< (count (:items pid)) 600)
                     (not-any? #(= valve-id (:id %)) (:items pid))) "对象或管线已变化，请重新生成提案。")
        (-> db (assoc :pid (update pid :items conj item))
            (update :pid-ui-revision (fnil inc 0))))
      (throw (js/Error. "动作类型无法应用。")))))

(defn- trial [db plan]
  (let [after (reduce #(apply-row %1 plan %2) db (:rows plan))]
    (send! db (assoc plan :candidate (merge {:pid_routes nil} (select-keys after [:case :pid :symbols :mapping :routes :positions :pid_routes :label_offsets :annotations])))
           "layout" {:candidate (remote/drawing-snapshot after) :rows (:rows plan)})))

(defn- instrument-summary [rows]
  (str/join "\n" (for [{:keys [op tag description location]} rows :when (= op "instrument")]
                   (str tag " · " description " · " location))))

(defn- instrument-pair? [{:keys [rows]}]
  (= ["instrument" "bind"] (mapv :op rows)))

(defn preview-text [rows]
  (let [groups (group/groups rows)]
    (str (if (and (seq groups) (every? instrument-pair? groups))
           (str "拟新增 " (count groups) " 块仪表，请核对测点。")
           (str "已试排，请核对 " (count rows) " 项修改。"))
         (when-let [summary (not-empty (instrument-summary rows))]
           (str "\n" summary)))))

;; Only collapse the two rows for display. Review, selection and application
;; still use the original operations and their server-assigned group keys.
(defn preview-rows [rows]
  (mapcat (fn [{:keys [rows] :as g}]
            (if (instrument-pair? g)
              [(assoc (first rows) :measurement (second rows))]
              rows))
          (group/groups rows)))

(defn- locate! [db ids]
  (let [sheet (get-in db [:drawing_book :active_id])
        generation (:generation db)
        pid? (some #(and (= sheet (:id %)) (= "pid" (:kind %))) (get-in db [:drawing_book :sheets]))
        lookup (if pid? pid-canvas/instrument-graph canvas/instrument-graph)]
    (task/locate #(lookup generation sheet) (clj->js ids)
                 #(rf/dispatch [:edit-actions/locate-failed sheet generation]))))

(rf/reg-event-db :edit-actions/locate-failed
  (fn [db [_ sheet generation]]
    (if (and (= generation (:generation db)) (= sheet (get-in db [:drawing_book :active_id])))
      (assoc db :proposal-message "请打开对应图页的编辑总图，显示仪表图层后重新定位。") db)))

(rf/reg-event-fx :edit-actions/locate
  (fn [{:keys [db]} [_ ids]]
    (when (seq ids) (locate! db ids))
    {:db (assoc db :proposal-message nil)}))

(rf/reg-event-fx :edit-actions/progress
  (fn [{:keys [db]} [_ token result]]
    (let [previous (:edit-actions db)
          p (merge previous result)
          current (assoc db :edit-actions p :proposal-busy? false)
          issues (:questions p)]
      (cond
        (not= token (:token previous)) {:db db}
        (not= (:base previous) (context db))
        {:db (assoc db :edit-actions nil :proposal-busy? false :proposal-message "图纸或选择发生变化，旧提案已失效。")}
        :else
        (try
          (case (:state p)
            "awaiting_layout" (trial current p)
            "ready" {:db (log/offer current (preview-text (:rows p)))}
            "needs_input" {:db (log/offer current (:prompt (first issues)))}
            "released" {:db current :dispatch [:edit-actions/apply]}
            "answered" {:db (assoc current :edit-actions nil :proposal-message "没有需要应用的变化。")}
            {:db (assoc current :proposal-message (:message result))})
          (catch :default e {:db (assoc current :edit-actions nil :proposal-message (.-message e))}))))))

(rf/reg-event-fx :edit-actions/confirm
  (fn [{:keys [db]} _]
    (let [p (:edit-actions db)]
      (cond
        (or (:proposal-busy? db) (not (drag/editable-version? db)) (not= (:base p) (context db))) {:db (assoc db :proposal-message "请等待当前预览或重新生成。")}
        (not (:run? p)) {:dispatch [:edit-actions/apply]}
        (= "ready" (:state p)) (send! db p "apply" {:preview_digest (:preview_digest p) :idempotency_key (:token p)})
        :else {:db db}))))

(rf/reg-event-fx :edit-actions/skip
  (fn [{:keys [db]} [_ key]]
    (let [p (:edit-actions db)]
      (when (and (= (:base p) (context db)) (not (:proposal-busy? db)))
        (send! db (dissoc p :image :candidate) "selection" {:excluded (conj (vec (:excluded p)) key)})))))

(defn- apply-scope [db {:keys [scope]}]
  ;; Keep original per-sheet key types, journal, routes, symbols and offsets.
  (let [peers (into {} (map (juxt :id :snapshot) (:peers scope)))]
    (if (or (:structural scope) (empty? peers)) db
      (update-in db [:drawing_book :sheets]
        (fn [sheets]
          (mapv (fn [s]
                  (if-let [peer (get peers (:id s))]
                    (-> s
                        (update-in [:snapshot :case]
                          #(merge (dissoc (:case peer) :drawing_rules :engineering_basis)
                             (select-keys % [:drawing_rules :engineering_basis])))
                        (assoc-in [:snapshot :pid] (:pid peer)))
                    s)) sheets))))))

(rf/reg-event-db :edit-actions/apply
  (fn [db _]
    (let [p (:edit-actions db)]
      (cond (or (nil? p) (and (:run? p) (not= "released" (:state p))) (:proposal-busy? db) (seq (:questions p)) (empty? (:rows p))) db
            (or (not (drag/editable-version? db)) (not= (:base p) (context db)))
            (assoc db :edit-actions nil :proposal-message "图页或对象已变化，请重新生成提案。")
            :else
            (try (when (get-in p [:scope :structural]) (rf/dispatch [:book/preview-shared-update]))
                 (let [instruments (filter #(= "instrument" (:op %)) (:rows p))
                       ids (mapv #(group/item-id (:token p) (:key %) "instrument") instruments)
                       message (if (seq ids)
                                 (str "已应用到草稿，新增 " (count ids) " 块仪表，测点待确认。\n"
                                      (instrument-summary instruments) "\n请保存图纸版本。")
                                 "逐项预览的修改已应用到草稿。")
                       edited (if (:run? p)
                                (-> db (merge (:candidate p)) (apply-scope p) (update :pid-ui-revision (fnil inc 0)))
                                (reduce #(apply-row %1 p %2) db (:rows p)))
                       result (-> edited
                                  (assoc :edit-actions nil :proposal nil :error nil :proposal-message "修改已应用到草稿。")
                                  (update :generation (fnil inc 0))
                                  (history "assistant" message))]
                   (when (seq ids) (rf/dispatch [:edit-actions/locate ids]))
                   result)
                 (catch :default e (assoc db :proposal-message (.-message e))))))))

(defn uses-panel? [db]
  (and (legacy/supportsLegacyModel (clj->js (:case db)))
       (or (seq (get-in db [:edit-actions :questions])) (planner/handles (:proposal-text db)))))

(defn panel [db]
  (when-let [{:keys [rows questions base]} (:edit-actions db)]
    (if (not= base (context db))
      [:section.action-review [:p "图纸或选择已变化。请放弃旧提案，重新预览。"]
       [:button {:on-click #(rf/dispatch [:edit-actions/discard])} "放弃提案"]]

      (let [q (first questions)
            busy? (boolean (:proposal-busy? db))
            removable? (and (get-in db [:edit-actions :run?]) (not q) (> (count (group/groups rows)) 1))]
        [:section.proposal-card.action-review {:aria-label "逐项改图预览"}
         (when-let [steps (seq (get-in db [:edit-actions :trace]))]
           [:details [:summary "查看查图记录"]
            [:p (str "模型请求 " (get-in db [:edit-actions :requests]) " 次 · "
                     (str/join " → " (map {"resolve_target" "查对象" "get_neighborhood" "查相邻物流" "find_symbols" "查图例"
                                           "lookup_rules" "查规则" "list_controls" "查控制关系" "preview_changes" "提交提案"} steps))) ]])
         (when-let [{:keys [pages model_id structural]} (get-in db [:edit-actions :scope])]
           [:section.shared-impact
            [:strong (str "模型 " model_id " · 影响 " (count pages) " 张图页")]
            [:p (if structural "结构变更需通过共享模型事务保存，应用后将自动打开影响预览。"
                    "工艺字段按模型同步。新仪表、阀门、图例及位置只修改当前图页。")]
            (for [{:keys [sheet_id decisions_needing_review]} pages
                  :let [sheet (some #(when (= sheet_id (:id %)) %) (get-in db [:drawing_book :sheets]))]]
              ^{:key sheet_id} [:p (str (str/upper-case (:kind sheet)) " · " sheet_id " " (:title sheet)
                                        (when (pos? (or decisions_needing_review 0)) (str " · 需复核 " decisions_needing_review " 项")))])])
         (when-let [img (get-in db [:edit-actions :image])] [:details [:summary "查看局部试排图"] [:img {:src img :alt "局部试排图" :style {:width "100%"}}]])
         (when-let [review (get-in db [:edit-actions :review])]
           [:div
            (when (pos? (:remaining review)) [:p.hint (str "A1 总图仍有 " (:remaining review) " 项布局问题，本次新增 " (:added review) " 项。请核对分幅图。")])
            (when (seq (:resets review)) [:p (str "以下对象的审核结论将失效，请重新审核 " (str/join "、" (:resets review)))])])
         (for [[i row] (map-indexed vector (preview-rows rows))
               :let [binding-row (:measurement row)]]
           ^{:key i} [:section.action-preview {:data-action (:op row)}
                      (when (and removable? (not= "bind" (:op row)))
                        [:button.link.remove-group {:disabled busy? :title (str "移除 " (:target row) " 及其关联修改")
                                                    :on-click #(rf/dispatch [:edit-actions/skip (:key row)])} "移除此组"])
                      [:strong.action-title (str (if binding-row (:description row) (:title row)) " · " (:target row))]
                      (if binding-row
                        [:p {:data-action "bind"}
                         (str (:title binding-row) " · " (:location row)
                              (when-not (:anchor binding-row)
                                (str " · 沿流向 " (js/Math.round (* 100 (:distance binding-row))) "%")))]
                        [:p (if (seq (:before row)) (str (:before row) " → " (:after row)) (:after row))])
                      (when (= "symbol" (:op row))
                        (when-let [glyph (first (filter #(= (:symbol row) (:id %)) (catalog db)))]
                          [legend/symbol-preview glyph]))
                      (when (= "valve" (:op row))
                        [:svg.valve-preview {:viewBox "0 12 56 32" :width 66 :height 38 :aria-label (:valveType row)}
                         [:path {:d (glyphs/valveGlyph false (valve-symbol (:valveType row)))
                                 :fill "none" :stroke "currentColor" :stroke-width 2}]])
                      (when (= "bind" (:op row))
                        [:p.hint (str (:connection row) (if (:anchor row) " · 直接连接设备轮廓，介质侧和实际位置待确认" (str " · 沿流向 " (js/Math.round (* 100 (:distance row))) "%")))])])
         (for [ref (distinct (keep #(when (:anchor %) (:connection %)) rows))]
           ^{:key ref} [:p.hint (str ref "。引线连接设备轮廓，介质侧和实际位置待确认。")])
         (for [existing (distinct (keep :existing rows)) :when (seq existing)]
           ^{:key existing} [:p.hint (str "保留 " existing)])
         (when q [:div.action-question {:role "status"}
                  (when (> (count (get-in db [:edit-actions :clauses])) 1) [:p (:clause q)])
                  (for [{:keys [value label]} (:options q)]
                    ^{:key value} [:button {:on-click #(rf/dispatch [:edit-actions/answer value])} label])])
         [:div.chat-actions
          (when (and (not q) (or busy? (not (get-in db [:edit-actions :run?])) (= "ready" (get-in db [:edit-actions :state]))))
            [:button.primary {:disabled (boolean (or (empty? rows) busy?)) :on-click #(rf/dispatch [:edit-actions/confirm])}
             (if busy? "正在校验…" "确认应用到草稿")])
          [:button {:on-click #(rf/dispatch [:edit-actions/discard])} (if busy? "取消任务" "放弃提案")]]]))))
