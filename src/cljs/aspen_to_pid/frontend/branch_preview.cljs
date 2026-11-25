(ns aspen-to-pid.frontend.branch-preview
  "临时支路预览：显式工艺端点，未接入正式保存及工程审核。"
  (:require [aspen-to-pid.frontend.branch-canvas :as canvas]
            [aspen-to-pid.frontend.branch-pid-canvas :as pid-canvas]
            [aspen-to-pid.branch-layout :as branch-layout]
            [aspen-to-pid.frontend.remote :as remote]
            [aspen-to-pid.frontend.state :as app-state]
            [clojure.string :as str]
            [re-frame.core :as rf]))

(defn- target [db]
  (let [id (get-in db [:remote :drawing-id]) version (get-in db [:remote :drawing-base])
        page (get-in db [:drawing_book :active_id]) saved (get-in db [:remote :drawing-saved])]
    (when (and id version saved (or (nil? (:drawing_book saved))
                                    (some #(= page (:id %)) (get-in saved [:drawing_book :sheets]))))
      {:id id :version version :page page})))

(defn- saved-baseline [db]
  (let [saved (get-in db [:remote :drawing-saved]) book (:drawing_book saved)
        page (get-in db [:drawing_book :active_id])
        sheet (when book (first (filter #(= page (:id %)) (:sheets book))))]
    (if book (when sheet (assoc (:snapshot sheet) :drawing_book (assoc book :active_id page))) saved)))

(defn- current? [db state]
  (and (not (:expired? state)) (:target state) (= (:target state) (target db))
       (= (:base state) (remote/drawing-snapshot db))))

(rf/reg-event-db :branch/form
  (fn [db [_ key value]] (assoc-in db [:branch-ui :form key] value)))
(rf/reg-event-db :branch/load-composition
  (fn [db _]
    (let [state (:branch-ui db) id (get-in state [:form :composition-stream])
          stream (first (filter #(= id (:id %)) (get-in state [:candidate :streams])))]
      (if (and stream (not (:busy? state)) (current? db state))
        (assoc-in db [:branch-ui :composition-editor]
                  {:stream-id id :baseline stream :offset 0
                   :values (into {} (map (fn [[key value]] [(name key) (str value)]) (:mass_fractions stream)))})
        (assoc-in db [:branch-ui :message] "请选择当前预览中的物流后再载入组成。")))))

(rf/reg-event-db :branch/composition-value
  (fn [db [_ id value]] (assoc-in db [:branch-ui :composition-editor :values id] value)))
(rf/reg-event-db :branch/composition-page
  (fn [db [_ offset]] (assoc-in db [:branch-ui :composition-editor :offset] offset)))

(rf/reg-event-db :branch/error
  (fn [db [_ message]] (assoc-in db [:branch-ui :message] message)))
(rf/reg-event-db :branch/canvas-error
  (fn [db [_ candidate message]]
    (if (= candidate (get-in db [:branch-ui :candidate]))
      (assoc-in db [:branch-ui :message] (str "支路预览图无法绘制：" message)) db)))
(rf/reg-event-db :branch/discard
  (fn [db _] (dissoc db :branch-ui)))

(rf/reg-event-fx :branch/start
  (fn [{:keys [db]} [_ proposal-operation]]
    (let [context (target db) base (remote/drawing-snapshot db) saved (saved-baseline db)]
      (if-not (and context (= base saved))
        {:db (assoc-in db [:branch-ui :message] "请先保存当前图页，再创建支路临时预览。")}
        (let [candidate (if (= "0.3.0" (get-in db [:case :schema_version])) (:case db)
                            (assoc (:case db) :schema_version "0.3.0" :junctions [])) token (str (random-uuid))]
          {:db (assoc db :branch-ui {:target context :base base :candidate nil :token token :busy? true :history [] :redo-history [] :events [] :form {}
                                     :message "正在检查已保存工艺数据…" :from-proposal? (boolean proposal-operation)})
           :http {:url "/api/pfd/branch-candidate-check" :method "POST" :body {:case candidate}
                  :success [:branch/started context token candidate proposal-operation] :failure [:branch/failure context token]}})))))

(defn- same-request? [db context token]
  (and (= context (get-in db [:branch-ui :target])) (= token (get-in db [:branch-ui :token]))))

(defn- expire-request [db]
  (update db :branch-ui merge {:busy? false :token nil :expired? true
                               :message "请求期间原图或图页已变化；结果未应用，请重新创建预览。"}))

(rf/reg-event-db :branch/started
  (fn [db [_ context token candidate proposal-operation result]]
    (cond
      (not (same-request? db context token)) db
      (not (current? db (:branch-ui db))) (expire-request db)
      (:candidate_contract_ok result)
      (update db :branch-ui merge {:candidate candidate :busy? false :token nil
                                   :reserved-units (set (map (comp str/lower-case :id) (:units candidate)))
                                   :reserved-unit-ports (into {} (map (fn [unit] [(str/lower-case (:id unit)) (set (map (comp str/lower-case :id) (:ports unit)))]) (:units candidate)))
                                   :reserved-streams (set (map (comp str/lower-case :id) (:streams candidate)))
                                   :reserved-junctions (set (map (comp str/lower-case :id) (:junctions candidate)))
                                   :reserved-ports (into {} (map (fn [junction] [(str/lower-case (:id junction))
                                                                                   (set (map (comp str/lower-case :id) (:ports junction)))])
                                                                 (:junctions candidate)))
                                   :junction-positions {} :unit-positions {} :route-overrides {} :label-overrides {}
                                   :staged (if proposal-operation [proposal-operation] [])
                                   :message (if proposal-operation "名称或位号修改已加入待核对；核对、保存草稿并查看跨页影响后生成新版本。" "已创建临时预览；请显式添加连接点和物流。")})
      :else (update db :branch-ui merge {:busy? false :token nil :checks result
                                         :message "已保存模型存在契约或身份问题，请先在原图处理。"}))))

(rf/reg-event-fx :branch/start-from-proposal
  (fn [{:keys [db]} [_ plan]]
    (let [context (target db) base (remote/drawing-snapshot db) saved (saved-baseline db)
          state (:branch-ui db) kind (:kind plan) id (:id plan) after (:after plan)
          tag? (= "set-tag" (:operation plan))
          ready? (and context (= base saved) (= plan (:proposal db)) (= (:case-snapshot plan) (:case db))
                      (or (nil? (:selection-snapshot plan)) (= (:selection-snapshot plan) (select-keys (:selected-element db) [:kind :id])))
                      (string? (:request-text plan)) (<= 1 (count (:request-text plan)) 300)
                      (= (:sheet-id plan) (get-in db [:drawing_book :active_id]))
                      (contains? #{nil "rename" "set-tag"} (:operation plan))
                      (true? (get-in db [:editor-server-features (if tag? :branch_ai_tag :branch_ai_label)]))
                      (contains? #{"unit" "stream"} kind) (string? id)
                      (if tag? (or (nil? after) (and (string? after) (not (str/blank? after))))
                          (and (string? after) (not (str/blank? after)))))
          busy? (or (:busy? state) (:candidate state) (seq (:staged state)) (seq (:events state)))
          operation {:action "change-object-label" :kind kind :id id :field (if tag? "tag" "name") :value after
                     :reason (str "自然语言指令：" (:request-text plan))}]
      (cond
        (not ready?) {:db (assoc db :proposal-message "请先保存当前图页并重新核对提案；原图未改变。")}
        busy? {:db (assoc db :proposal-message "已有支路预览，请先保存或丢弃该预览；现有草稿未覆盖。")}
        :else {:db (assoc db :proposal nil :proposal-message "名称或位号修改已送入支路待核对；原图尚未改变。")
               :dispatch [:branch/start operation] :workspace/activate :basis}))))

(defn- identity-key [value]
  (when (string? value) (str/lower-case value)))

(defn- remember-identities [state operations]
  (reduce (fn [current operation]
            (case (:action operation)
              "add-unit" (let [unit (:unit operation) id (identity-key (:id unit))]
                           (-> current (update :reserved-units (fnil conj #{}) id)
                               (update-in [:reserved-unit-ports id] (fnil into #{}) (keep (comp identity-key :id) (:ports unit)))))
              "add-unit-port" (update-in current [:reserved-unit-ports (identity-key (:unit_id operation))] (fnil conj #{}) (identity-key (get-in operation [:port :id])))
              "add-junction" (let [junction (:junction operation) id (identity-key (:id junction))]
                               (-> current (update :reserved-junctions (fnil conj #{}) id)
                                   (update-in [:reserved-ports id] (fnil into #{}) (keep (comp identity-key :id) (:ports junction)))))
              "add-junction-port" (let [id (identity-key (:junction_id operation)) port (identity-key (get-in operation [:port :id]))]
                                    (update-in current [:reserved-ports id] (fnil conj #{}) port))
              "add-stream" (update current :reserved-streams (fnil conj #{}) (identity-key (get-in operation [:stream :id])))
              current)) state operations))

(defn- reused-identity? [state operation]
  (case (:action operation)
    "add-unit" (contains? (or (:reserved-units state) #{}) (identity-key (get-in operation [:unit :id])))
    "add-unit-port" (contains? (get-in state [:reserved-unit-ports (identity-key (:unit_id operation))] #{}) (identity-key (get-in operation [:port :id])))
    "add-junction" (contains? (or (:reserved-junctions state) #{}) (identity-key (get-in operation [:junction :id])))
    "add-stream" (contains? (or (:reserved-streams state) #{}) (identity-key (get-in operation [:stream :id])))
    "add-junction-port" (contains? (get-in state [:reserved-ports (identity-key (:junction_id operation))] #{})
                                   (identity-key (get-in operation [:port :id])))
    false))

(rf/reg-event-fx :branch/check-flow
  (fn [{:keys [db]} _]
    (let [state (:branch-ui db) context (:target state) candidate (:candidate state) token (str (random-uuid))]
      (if (and candidate (seq (:junctions candidate)) (empty? (:staged state))
               (not (:busy? state)) (current? db state))
        {:db (update db :branch-ui merge {:busy? true :token token :flow-check nil :message "正在汇总当前候选的连接点质量流量…"})
         :http {:url "/api/pfd/branch-candidate-check" :method "POST" :body {:case candidate}
                :success [:branch/flow-checked context token candidate] :failure [:branch/failure context token]}}
        {:db (assoc-in db [:branch-ui :message] "请先应用或移除待核对操作，并确认预览仍有效。")}))))

(rf/reg-event-db :branch/flow-checked
  (fn [db [_ context token candidate result]]
    (cond
      (not (same-request? db context token)) db
      (or (not (current? db (:branch-ui db))) (not= candidate (get-in db [:branch-ui :candidate]))) (expire-request db)
      (:candidate_contract_ok result)
      (update db :branch-ui merge {:busy? false :token nil :flow-check {:candidate candidate :rows (:junction_flow_summary result)}
                                   :message "流量汇总完成；请核对数据来源和工艺条件。"})
      :else (update db :branch-ui merge {:busy? false :token nil :checks result :flow-check nil
                                         :message "候选模型未通过契约检查，未计算连接点流量。"}))))

(rf/reg-event-db :branch/stage
  (fn [db [_ operation]]
    (let [state (:branch-ui db)]
      (cond
        (not (and (:candidate state) (not (:busy? state)) (current? db state) (< (count (:staged state)) 100)))
        (assoc-in db [:branch-ui :message] "原图已变化、正在处理，或待核对操作已达 100 项。")
        (reused-identity? state operation)
        (assoc-in db [:branch-ui :message] "该 ID 在本次临时预览中已使用，不能作为新身份复用；可更换 ID 或丢弃并重新创建预览。")
        :else (cond-> (-> db (update-in [:branch-ui :staged] (fnil conj []) operation)
                          (assoc-in [:branch-ui :message] "操作已加入待核对清单；请按顺序检查后一次应用。"))
                (= "add-stream" (:action operation))
                (update-in [:branch-ui :form] dissoc :stream-tag :stream-flow :stream-flow-reason :stream-temperature
                           :stream-temperature-reason :stream-pressure :stream-pressure-reason))))))

(rf/reg-event-db :branch/remove-staged
  (fn [db [_ index]]
    (let [state (:branch-ui db)]
      (if (and (current? db state) (not (:busy? state)))
        (update-in db [:branch-ui :staged] #(vec (keep-indexed (fn [i x] (when (not= i index) x)) %))) db))))

(rf/reg-event-fx :branch/submit
  (fn [{:keys [db]} _]
    (let [state (:branch-ui db) context (:target state) candidate (:candidate state) operations (:staged state) token (str (random-uuid))]
      (if (and candidate (seq operations) (not (:busy? state)) (current? db state)
               (< (count (:events state)) 100)
               (<= (+ (count operations) (reduce + (map #(count (:operations %)) (:events state)))) 1000))
        {:db (update db :branch-ui merge {:busy? true :token token :message "正在一次核对全部待选支路变更…"})
         :http {:url "/api/pfd/branch-edit-preview" :method "POST" :body {:case candidate :operations operations}
                :success [:branch/applied context token candidate] :failure [:branch/failure context token]}}
        {:db (assoc-in db [:branch-ui :message] "请先暂存操作，确保原图未变化；草稿最多 100 次操作或撤销、共 1000 项操作。")}))))

(defn- unchanged-route-overrides [before after routes]
  (let [old (into {} (map (juxt :id identity) (:streams before)))
        ids (set (for [stream (:streams after) :let [prior (get old (:id stream))]
                       :when (and prior (= (select-keys prior [:from :to]) (select-keys stream [:from :to])))] (:id stream)))]
    (select-keys routes ids)))

(rf/reg-event-db :branch/applied
  (fn [db [_ context token before result]]
    (cond
      (not (same-request? db context token)) db
      (or (not (current? db (:branch-ui db))) (not= before (get-in db [:branch-ui :candidate]))) (expire-request db)
      (:valid result)
      (let [previous-changes (get-in db [:branch-ui :changes])
            remembered (remember-identities (:branch-ui db) (get-in db [:branch-ui :staged]))]
        (-> db (assoc :branch-ui (merge remembered {:candidate (:candidate result) :busy? false :token nil :checks nil :staged [] :redo-history []
                                                     :message "整组变更已加入临时预览；尚未保存或工程审核。"}))
            (update-in [:branch-ui :events] (fnil conj []) {:kind "apply" :operations (get-in db [:branch-ui :staged])})
            (update-in [:branch-ui :history] #(vec (take-last 50 (conj (or % []) {:candidate before :changes previous-changes :positions (get-in db [:branch-ui :junction-positions]) :unit-positions (get-in db [:branch-ui :unit-positions]) :routes (get-in db [:branch-ui :route-overrides]) :labels (get-in db [:branch-ui :label-overrides])}))))
            (update-in [:branch-ui :changes] #(vec (take-last 100 (into (or % []) (:changes result)))))
            (update-in [:branch-ui :junction-positions] #(select-keys % (map :id (:junctions (:candidate result)))))
            (update-in [:branch-ui :unit-positions] #(select-keys % (map :id (:units (:candidate result)))))
            (update-in [:branch-ui :route-overrides] #(unchanged-route-overrides before (:candidate result) %))
            (update-in [:branch-ui :label-overrides] #(unchanged-route-overrides before (:candidate result) %))))
      :else (update db :branch-ui merge {:busy? false :token nil :checks (:checks result)
                                         :message "所选变更未通过检查，临时模型未改变。"}))))

(rf/reg-event-db :branch/failure
  (fn [db [_ context token error]]
    (cond
      (not (same-request? db context token)) db
      (not (current? db (:branch-ui db))) (expire-request db)
      :else (update db :branch-ui merge {:busy? false :token nil :message (get-in error [:error :message] "支路预览请求失败")}))))

(defn- normalized-positions [positions]
  (into {} (map (fn [[id point]] [(name id) point]) positions)))

(rf/reg-event-db :branch/move-unit
  (fn [db [_ candidate id x y]]
    (let [state (:branch-ui db) point {:x x :y y} previous (get-in state [:unit-positions id])]
      (if (and (true? (get-in db [:editor-server-features :branch_unit_positions]))
               (= candidate (:candidate state)) (current? db state) (not (:busy? state))
               (empty? (:staged state)) (< (count (:events state)) 100)
               (some #(= id (:id %)) (:units candidate))
               (number? x) (number? y) (js/Number.isFinite x) (js/Number.isFinite y)
               (<= -1000000 x 1000000) (<= -1000000 y 1000000) (not= point previous))
        (-> db
            (update-in [:branch-ui :history] #(vec (take-last 50 (conj (or % [])
                                                   {:candidate candidate :changes (:changes state) :positions (:junction-positions state)
                                                    :unit-positions (:unit-positions state) :routes (:route-overrides state) :labels (:label-overrides state)}))))
            (assoc-in [:branch-ui :redo-history] [])
            (update-in [:branch-ui :events] (fnil conj []) {:kind "move-unit" :unit_id id :x x :y y})
            (assoc-in [:branch-ui :unit-positions id] point)
            (assoc-in [:branch-ui :message] "设备位置已更新；保存支路草稿后可恢复。"))
        (-> db (update-in [:branch-ui :canvas-revision] (fnil inc 0))
            (assoc-in [:branch-ui :message] "设备未移动：请确认服务支持、预览有效且位置在允许范围内。"))))))

(rf/reg-event-db :branch/move-junction
  (fn [db [_ candidate id x y]]
    (let [state (:branch-ui db) point {:x x :y y} previous (get-in state [:junction-positions id])]
      (if (and (= candidate (:candidate state)) (current? db state) (not (:busy? state))
               (empty? (:staged state)) (< (count (:events state)) 100)
               (some #(= id (:id %)) (:junctions candidate))
               (number? x) (number? y) (js/Number.isFinite x) (js/Number.isFinite y)
               (<= -1000000 x 1000000) (<= -1000000 y 1000000) (not= point previous))
        (-> db
            (update-in [:branch-ui :history] #(vec (take-last 50 (conj (or % [])
                                                   {:candidate candidate :changes (:changes state) :positions (:junction-positions state) :unit-positions (:unit-positions state) :routes (:route-overrides state) :labels (:label-overrides state)}))))
            (assoc-in [:branch-ui :redo-history] [])
            (update-in [:branch-ui :events] (fnil conj []) {:kind "move-junction" :junction_id id :x x :y y})
            (assoc-in [:branch-ui :junction-positions id] point)
            (assoc-in [:branch-ui :message] "连接点位置已更新；保存支路草稿后可恢复。"))
        (-> db (update-in [:branch-ui :canvas-revision] (fnil inc 0))
            (assoc-in [:branch-ui :message] "连接点未移动：请确认预览有效、没有待核对操作且位置在允许范围内。"))))))

(rf/reg-event-db :branch/set-route
  (fn [db [_ candidate id vertices]]
    (let [state (:branch-ui db) old (get-in state [:route-overrides id])
          valid-point? (fn [point] (and (map? point) (= #{:x :y} (set (keys point)))
                                        (every? #(and (number? %) (js/Number.isFinite %) (<= -1000000 % 1000000))
                                                [(:x point) (:y point)])))]
      (if (and (= candidate (:candidate state)) (current? db state) (not (:busy? state))
               (empty? (:staged state)) (< (count (:events state)) 100)
               (some #(= id (:id %)) (:streams candidate)) (vector? vertices) (<= (count vertices) 1000)
               (every? valid-point? vertices) (not= vertices old))
        (-> db
            (update-in [:branch-ui :history] #(vec (take-last 50 (conj (or % [])
                                                   {:candidate candidate :changes (:changes state) :positions (:junction-positions state) :unit-positions (:unit-positions state)
                                                    :routes (:route-overrides state) :labels (:label-overrides state)}))))
            (assoc-in [:branch-ui :redo-history] [])
            (update-in [:branch-ui :events] (fnil conj []) {:kind "set-route" :stream_id id :vertices vertices})
            (assoc-in [:branch-ui :route-overrides id] vertices)
            (assoc-in [:branch-ui :message] "物流折点已更新；保存支路草稿后可恢复。"))
        (-> db (update-in [:branch-ui :canvas-revision] (fnil inc 0))
            (assoc-in [:branch-ui :message] "折点未更新：请确认预览有效、没有待核对操作且坐标在允许范围内。"))))))

(rf/reg-event-db :branch/set-label
  (fn [db [_ id distance offset]]
    (let [state (:branch-ui db) candidate (:candidate state) label {:distance distance :offset offset}]
      (if (and candidate (current? db state) (not (:busy? state)) (empty? (:staged state))
               (< (count (:events state)) 100) (some #(= id (:id %)) (:streams candidate))
               (number? distance) (js/Number.isFinite distance) (<= 0 distance 1)
               (number? offset) (js/Number.isFinite offset) (<= -1000 offset 1000)
               (not= label (get-in state [:label-overrides id])))
        (-> db (update-in [:branch-ui :history] #(vec (take-last 50 (conj (or % [])
                           {:candidate candidate :changes (:changes state) :positions (:junction-positions state) :unit-positions (:unit-positions state)
                            :routes (:route-overrides state) :labels (:label-overrides state)}))))
            (assoc-in [:branch-ui :redo-history] [])
            (update-in [:branch-ui :events] (fnil conj []) {:kind "set-label" :stream_id id :distance distance :offset offset})
            (assoc-in [:branch-ui :label-overrides id] label)
            (assoc-in [:branch-ui :message] "物流标注位置已更新；保存支路草稿后可恢复。"))
        (assoc-in db [:branch-ui :message] "请选择物流并填写有效的沿线位置（0 到 1）和偏移（-1000 到 1000），或更改当前值。")))))

(defn- page-id [db context]
  (if (:drawing_book (get-in db [:remote :drawing-saved])) (:page context) "legacy"))

(defn- history-depths [events]
  (reduce (fn [[undo redo] event]
            (case (:kind event)
              "undo" [(dec undo) (inc redo)]
              "redo" [(inc undo) (dec redo)]
              [(inc undo) 0])) [0 0] events))
(defn- undo-depth [events] (first (history-depths events)))
(defn- redo-depth [events] (second (history-depths events)))
(defn- branch-snapshot [state]
  {:candidate (:candidate state) :changes (:changes state) :positions (:junction-positions state) :unit-positions (:unit-positions state)
   :routes (:route-overrides state) :labels (:label-overrides state)})

(rf/reg-event-fx :branch/undo
  (fn [{:keys [db]} _]
    (let [state (:branch-ui db) history (:history state) context (:target state)
          events (conj (or (:events state) []) {:kind "undo"})]
      (cond
        (not (and (current? db state) (not (:busy? state)) (empty? (:staged state))
                  (< (count (:events state)) 100) (pos? (undo-depth (:events state))))) {:db db}
        (seq history)
        {:db (-> db (assoc-in [:branch-ui :events] events)
                 (update-in [:branch-ui :redo-history] (fnil conj []) (branch-snapshot state))
                 (assoc-in [:branch-ui :candidate] (:candidate (peek history)))
                 (assoc-in [:branch-ui :history] (pop history))
                 (assoc-in [:branch-ui :changes] (:changes (peek history)))
                 (assoc-in [:branch-ui :junction-positions] (:positions (peek history)))
                 (assoc-in [:branch-ui :unit-positions] (:unit-positions (peek history)))
                 (assoc-in [:branch-ui :route-overrides] (:routes (peek history)))
                 (assoc-in [:branch-ui :label-overrides] (:labels (peek history)))
                 (assoc-in [:branch-ui :checks] nil)
                 (assoc-in [:branch-ui :message] "已撤销上一步临时预览。"))}
        :else
        (let [token (str (random-uuid))]
          {:db (update db :branch-ui merge {:busy? true :token token :message "正在重放保存前的操作…"})
           :http {:url (str "/api/drawings/" (:id context) "/versions/" (:version context) "/branch-draft-replay")
                  :method "POST" :body {:page_id (page-id db context) :events events}
                  :success [:branch/undo-replayed context token (:candidate state) events]
                  :failure [:branch/failure context token]}})))))

(rf/reg-event-fx :branch/redo
  (fn [{:keys [db]} _]
    (let [state (:branch-ui db) redo-history (:redo-history state) context (:target state)
          events (conj (or (:events state) []) {:kind "redo"})]
      (cond
        (not (and (current? db state) (not (:busy? state)) (empty? (:staged state))
                  (< (count (:events state)) 100) (pos? (redo-depth (:events state))))) {:db db}
        (seq redo-history)
        (let [next (peek redo-history)]
          {:db (-> db (assoc-in [:branch-ui :events] events)
                   (update-in [:branch-ui :history] #(vec (take-last 50 (conj (or % []) (branch-snapshot state)))))
                   (assoc-in [:branch-ui :redo-history] (pop redo-history))
                   (assoc-in [:branch-ui :candidate] (:candidate next)) (assoc-in [:branch-ui :changes] (:changes next))
                   (assoc-in [:branch-ui :junction-positions] (:positions next)) (assoc-in [:branch-ui :unit-positions] (:unit-positions next)) (assoc-in [:branch-ui :route-overrides] (:routes next))
                   (assoc-in [:branch-ui :label-overrides] (:labels next)) (assoc-in [:branch-ui :checks] nil)
                   (assoc-in [:branch-ui :message] "已重做上一步临时预览。"))})
        :else
        (let [token (str (random-uuid))]
          {:db (update db :branch-ui merge {:busy? true :token token :message "正在重放保存前的操作…"})
           :http {:url (str "/api/drawings/" (:id context) "/versions/" (:version context) "/branch-draft-replay")
                  :method "POST" :body {:page_id (page-id db context) :events events}
                  :success [:branch/undo-replayed context token (:candidate state) events]
                  :failure [:branch/failure context token]}})))))

(rf/reg-event-db :branch/undo-replayed
  (fn [db [_ context token before events result]]
    (cond
      (not (same-request? db context token)) db
      (or (not (current? db (:branch-ui db))) (not= before (get-in db [:branch-ui :candidate]))
          (not= (pop events) (get-in db [:branch-ui :events]))) (expire-request db)
      :else (update db :branch-ui merge {:candidate (:candidate result) :events events :history [] :redo-history [] :checks nil
                    :changes (vec (take-last 100 (:changes result))) :junction-positions (normalized-positions (:junction_positions result)) :unit-positions (normalized-positions (:unit_positions result)) :route-overrides (normalized-positions (:route_overrides result)) :label-overrides (normalized-positions (:label_overrides result)) :busy? false :token nil
                    :reserved-units (set (:reserved_units result))
                    :reserved-unit-ports (into {} (map (fn [[id ports]] [(name id) (set ports)]) (:reserved_unit_ports result)))
                    :reserved-junctions (set (:reserved_junctions result))
                    :reserved-streams (set (:reserved_streams result))
                    :reserved-ports (into {} (map (fn [[id ports]] [(name id) (set ports)]) (:reserved_ports result)))
                    :message (if (= "redo" (:kind (peek events))) "已重放并重做上一步预览；正式图纸未修改。"
                                 "已重放并撤销保存前的上一步预览；正式图纸未修改。")}))))

(rf/reg-event-fx :branch/save
  (fn [{:keys [db]} _]
    (let [state (:branch-ui db) context (:target state) name (str/trim (get-in state [:form :draft-name] ""))
          request {:page_id (page-id db context) :name name :events (or (:events state) [])}
          prior (:save-retry state)
          body (assoc request :client_draft_id (if (= request (dissoc prior :client_draft_id))
                                                (:client_draft_id prior) (str (random-uuid))))
          token (str (random-uuid))]
      (if (and (:candidate state) (current? db state) (not (:busy? state)) (empty? (:staged state))
               (not (str/blank? name)) (<= (count name) 100))
        {:db (update db :branch-ui merge {:busy? true :token token :save-retry body :message "正在保存独立支路草稿…"})
         :http {:url (str "/api/drawings/" (:id context) "/versions/" (:version context) "/branch-drafts")
                :method "POST" :body body :success [:branch/saved context token] :failure [:branch/save-failure context token]}}
        {:db (assoc-in db [:branch-ui :message] "请输入不超过 100 字的草稿名称，先核对或移除待核对操作，并确保原图未变化。")}))))

(rf/reg-event-db :branch/saved
  (fn [db [_ context token result]]
    (cond
      (not (same-request? db context token)) db
      (not (current? db (:branch-ui db))) (expire-request db)
      (or (:stale result) (not (:replay_verified result)) (not= (:candidate result) (get-in db [:branch-ui :candidate]))
          (not= (normalized-positions (:junction_positions result)) (get-in db [:branch-ui :junction-positions]))
          (not= (normalized-positions (:unit_positions result)) (get-in db [:branch-ui :unit-positions]))
          (not= (normalized-positions (:route_overrides result)) (get-in db [:branch-ui :route-overrides]))
          (not= (normalized-positions (:label_overrides result)) (get-in db [:branch-ui :label-overrides])))
      (update db :branch-ui merge {:busy? false :token nil :expired? true
                                   :message "草稿虽已保存，但基准已过期或服务器重放结果不一致；请重新核对后再继续。"})
      :else (update db :branch-ui merge {:busy? false :token nil :save-retry nil :saved-id (:id result)
                                        :message "支路草稿已保存；正式图纸未修改，仍须工程审核。"}))))

(rf/reg-event-db :branch/save-failure
  (fn [db [_ context token error]]
    (cond
      (not (same-request? db context token)) db
      (not (current? db (:branch-ui db))) (expire-request db)
      :else (update db :branch-ui merge {:busy? false :token nil
                    :message (str (get-in error [:error :message] "保存失败") "；可再次保存相同内容以安全重试。")}))))

(rf/reg-event-fx :branch/upgrade-report
  (fn [{:keys [db]} _]
    (if-let [context (target db)]
      (let [token (str (random-uuid))
            page (if (get-in db [:remote :drawing-saved :drawing_book]) (:page context) "legacy")]
        {:db (assoc db :branch-upgrade {:target context :token token :message "正在检查已保存图页…"})
         :http {:url (str "/api/drawings/" (js/encodeURIComponent (:id context))
                          "/versions/" (:version context) "/sheets/" (js/encodeURIComponent page) "/branch-upgrade-preview")
                :success [:branch/upgrade-reported context token]
                :failure [:branch/upgrade-failed context token]}})
      {:db (assoc db :branch-upgrade {:message "请先打开已保存图纸。"})})))

(rf/reg-event-db :branch/upgrade-reported
  (fn [db [_ context token result]]
    (cond
      (not= token (get-in db [:branch-upgrade :token])) db
      (not= context (target db)) (dissoc db :branch-upgrade)
      :else (assoc db :branch-upgrade {:target context :result result}))))

(rf/reg-event-db :branch/upgrade-failed
  (fn [db [_ context token error]]
    (cond
      (not= token (get-in db [:branch-upgrade :token])) db
      (not= context (target db)) (dissoc db :branch-upgrade)
      :else (assoc db :branch-upgrade {:target context :message (get-in error [:error :message] "升级预览失败")}))))

(defn- book-upgrade-target [db]
  (when-let [context (target db)] (select-keys context [:id :version])))

(rf/reg-event-fx :branch/book-upgrade-report
  (fn [{:keys [db]} _]
    (if-let [context (book-upgrade-target db)]
      (let [token (str (random-uuid))]
        {:db (assoc db :branch-book-upgrade {:target context :token token :message "正在检查已保存图册…"})
         :http {:url (str "/api/drawings/" (js/encodeURIComponent (:id context))
                          "/versions/" (:version context) "/branch-book-upgrade-preview")
                :success [:branch/book-upgrade-reported context token]
                :failure [:branch/book-upgrade-failed context token]}})
      {:db (assoc db :branch-book-upgrade {:message "请先打开已保存图纸。"})})))

(rf/reg-event-db :branch/book-upgrade-reported
  (fn [db [_ context token result]]
    (cond
      (not= token (get-in db [:branch-book-upgrade :token])) db
      (not= context (book-upgrade-target db)) (dissoc db :branch-book-upgrade)
      :else (assoc db :branch-book-upgrade {:target context :result result}))))

(rf/reg-event-db :branch/book-upgrade-failed
  (fn [db [_ context token error]]
    (cond
      (not= token (get-in db [:branch-book-upgrade :token])) db
      (not= context (book-upgrade-target db)) (dissoc db :branch-book-upgrade)
      :else (assoc db :branch-book-upgrade {:target context :message (get-in error [:error :message] "图册升级预览失败")}))))

(rf/reg-event-fx :branch/list
  (fn [{:keys [db]} _]
    (if-let [context (target db)]
      (let [token (str (random-uuid))]
        {:db (assoc db :branch-list {:target context :token token :message "正在读取草稿…"})
         :http {:url (str "/api/drawings/" (:id context) "/branch-drafts")
                :success [:branch/listed context token] :failure [:branch/list-failed context token]}})
      {:db (assoc db :branch-list {:message "请先打开已保存图纸。"})})))

(rf/reg-event-db :branch/listed
  (fn [db [_ context token result]]
    (if (and (= context (target db)) (= token (get-in db [:branch-list :token])))
      (assoc db :branch-list {:target context :items (:items result) :message "请选择与当前图页和版本一致的草稿。"}) db)))
(rf/reg-event-db :branch/list-failed
  (fn [db [_ context token error]]
    (if (and (= context (target db)) (= token (get-in db [:branch-list :token])))
      (assoc db :branch-list {:target context :message (get-in error [:error :message] "读取草稿失败")}) db)))

(rf/reg-event-fx :branch/tables
  (fn [{:keys [db]} [_ item]]
    (if-let [context (target db)]
      (let [token (str (random-uuid))]
        {:db (assoc db :branch-tables {:target context :token token :message "正在生成支路草稿表格…"})
         :http {:url (str "/api/drawings/" (:id context) "/branch-drafts/" (:id item) "/tables-preview")
                :success [:branch/tables-loaded context token] :failure [:branch/tables-failed context token]}})
      {:db db})))
(rf/reg-event-db :branch/tables-loaded
  (fn [db [_ context token result]]
    (if (and (= context (target db)) (= token (get-in db [:branch-tables :token])))
      (assoc db :branch-tables {:target context :result result :offset 0 :kind "streams"}) db)))
(rf/reg-event-db :branch/tables-failed
  (fn [db [_ context token error]]
    (if (and (= context (target db)) (= token (get-in db [:branch-tables :token])))
      (assoc db :branch-tables {:target context :message (get-in error [:error :message] "草稿表格生成失败")}) db)))
(rf/reg-event-db :branch/tables-page
  (fn [db [_ offset]] (assoc-in db [:branch-tables :offset] (max 0 offset))))
(rf/reg-event-db :branch/tables-kind
  (fn [db [_ kind]]
    (if (contains? #{"streams" "equipment"} kind)
      (update db :branch-tables merge {:kind kind :offset 0}) db)))

(rf/reg-event-fx :branch/history
  (fn [{:keys [db]} [_ item]]
    (if-let [context (target db)]
      (let [token (str (random-uuid))]
        {:db (assoc db :branch-history {:target context :token token :message "正在核查历史物流 ID…"})
         :http {:url (str "/api/drawings/" (:id context) "/branch-drafts/" (:id item) "/stream-history")
                :success [:branch/history-loaded context token] :failure [:branch/history-failed context token]}})
      {:db db})))
(rf/reg-event-db :branch/history-loaded
  (fn [db [_ context token result]]
    (if (and (= context (target db)) (= token (get-in db [:branch-history :token])))
      (assoc db :branch-history {:target context :result result}) db)))
(rf/reg-event-db :branch/history-failed
  (fn [db [_ context token error]]
    (if (and (= context (target db)) (= token (get-in db [:branch-history :token])))
      (assoc db :branch-history {:target context :message (get-in error [:error :message] "历史身份检查失败")}) db)))

(rf/reg-event-fx :branch/impact
  (fn [{:keys [db]} [_ item]]
    (if-let [context (target db)]
      (let [token (str (random-uuid))]
        {:db (assoc db :branch-impact {:target context :token token :message "正在核对已保存草稿的图页影响…"})
         :http {:url (str "/api/drawings/" (:id context) "/branch-drafts/" (:id item) "/impact")
                :success [:branch/impacted context token] :failure [:branch/impact-failed context token]}})
      {:db db})))

(rf/reg-event-db :branch/impacted
  (fn [db [_ context token result]]
    (if (and (= context (target db)) (= token (get-in db [:branch-impact :token])))
      (assoc db :branch-impact {:target context :result result}) db)))
(rf/reg-event-db :branch/impact-failed
  (fn [db [_ context token error]]
    (if (and (= context (target db)) (= token (get-in db [:branch-impact :token])))
      (assoc db :branch-impact {:target context :message (get-in error [:error :message] "影响检查失败")}) db)))

(rf/reg-event-fx :branch/experimental-commit
  (fn [{:keys [db]} [_]]
    (let [context (target db) state (:branch-application db) result (:result state) before (remote/drawing-snapshot db)
          token (str (random-uuid))]
      (if (and context (= context (:target state)) (:available result) (not (:stale result))
               (= "clear" (get-in result [:history_precheck :status]))
               (true? (get-in result [:history_precheck :complete]))
               (= (:version context) (:base_version result)) (= before (saved-baseline db))
               (not (:commit-busy? state)))
        {:db (assoc-in db [:branch-application :commit-busy?] token)
         :http {:url (str "/api/drawings/" (:id context) "/branch-drafts/" (:draft_id result) "/experimental-commit")
                :method "POST" :body {:expected_version (:version context)}
                :success [:branch/experimental-committed context token before] :failure [:branch/experimental-commit-failed context token]}}
        {:db (assoc-in db [:branch-application :message] "请先保存原图，并重新模拟无冲突的支路草稿。") }))))

(rf/reg-event-fx :branch/experimental-committed
  (fn [{:keys [db]} [_ context token before result]]
    (if (and (= context (get-in db [:branch-application :target])) (= token (get-in db [:branch-application :commit-busy?])))
      {:db (dissoc db :branch-ui :branch-application :branch-list)
       :dispatch [:remote/drawing-opened before result]}
      {:db db})))

(rf/reg-event-db :branch/experimental-commit-failed
  (fn [db [_ context token error]]
    (if (and (= context (get-in db [:branch-application :target])) (= token (get-in db [:branch-application :commit-busy?])))
      (-> db (assoc-in [:branch-application :commit-busy?] nil)
          (assoc-in [:branch-application :message] (get-in error [:error :message] "支路版本提交失败"))) db)))

(rf/reg-event-fx :branch/simulate-application
  (fn [{:keys [db]} [_ item]]
    (if-let [context (target db)]
      (let [token (str (random-uuid))]
        {:db (assoc db :branch-application {:target context :token token :message "正在模拟已保存草稿的跨页影响…"}
                       :branch-application-sheet nil)
         :http {:url (str "/api/drawings/" (:id context) "/branch-drafts/" (:id item) "/application-preview")
                :success [:branch/application-simulated context token] :failure [:branch/application-failed context token]}})
      {:db db})))

(rf/reg-event-db :branch/application-simulated
  (fn [db [_ context token result]]
    (if (and (= context (target db)) (= token (get-in db [:branch-application :token])))
      (assoc db :branch-application {:target context :result result}) db)))

(rf/reg-event-fx :branch/show-application-sheet
  (fn [{:keys [db]} [_ sheet-id]]
    (let [context (target db) result (get-in db [:branch-application :result])
          draft-id (:draft_id result) token (str (random-uuid))]
      (if (and context draft-id (= context (get-in db [:branch-application :target]))
               (some #(and (= sheet-id (:sheet_id %)) (contains? #{"pfd" "pid"} (:kind %))) (:affected_pages result)))
        {:db (assoc db :branch-application-sheet {:target context :draft-id draft-id :token token :message "正在构造只读图页…"})
         :http {:url (str "/api/drawings/" (js/encodeURIComponent (:id context)) "/branch-drafts/"
                          (js/encodeURIComponent draft-id) "/application-preview/pages/" (js/encodeURIComponent sheet-id))
                :success [:branch/application-sheet-loaded context draft-id token]
                :failure [:branch/application-sheet-failed context draft-id token]}}
        {:db db}))))

(rf/reg-event-db :branch/application-sheet-loaded
  (fn [db [_ context draft-id token result]]
    (if (and (= context (target db)) (= draft-id (get-in db [:branch-application :result :draft_id]))
             (= token (get-in db [:branch-application-sheet :token])))
      (assoc db :branch-application-sheet {:target context :draft-id draft-id :load-id token :result result}) db)))

(rf/reg-event-db :branch/application-sheet-failed
  (fn [db [_ context draft-id token error]]
    (if (and (= context (target db)) (= draft-id (get-in db [:branch-application :result :draft_id]))
             (= token (get-in db [:branch-application-sheet :token])))
      (assoc db :branch-application-sheet {:target context :draft-id draft-id
                                          :message (get-in error [:error :message] "图页预览失败")}) db)))

(rf/reg-event-db :branch/application-canvas-error
  (fn [db [_ context draft-id load-id message]]
    (if (and (= context (target db)) (= draft-id (get-in db [:branch-application-sheet :draft-id]))
             (= load-id (get-in db [:branch-application-sheet :load-id])))
      (assoc-in db [:branch-application-sheet :message] (str "图页绘制失败：" message)) db)))

(rf/reg-event-db :branch/application-canvas-warning
  (fn [db [_ context draft-id load-id {:keys [ids budget-exceeded]}]]
    (if (and (= context (target db)) (= draft-id (get-in db [:branch-application-sheet :draft-id]))
             (= load-id (get-in db [:branch-application-sheet :load-id])))
      (assoc-in db [:branch-application-sheet :message]
                (str (when budget-exceeded "自动避让达到计算上限，未完成。 ")
                     "有 " (count ids) " 个候选无法自动避开对象包围框，请检查布局："
                     (str/join "、" (take 3 ids)) (when (> (count ids) 3) "等"))) db)))

(rf/reg-event-db :branch/application-label-result
  (fn [db [_ context draft-id load-id result]]
    (if (and (= context (target db)) (= draft-id (get-in db [:branch-application-sheet :draft-id]))
             (= load-id (get-in db [:branch-application-sheet :load-id])))
      (assoc-in db [:branch-application-sheet :label-check] result) db)))

(rf/reg-event-db :branch/application-page
  (fn [db [_ page]]
    (let [items (get-in db [:branch-application :result :blockers])
          last-page (max 0 (quot (max 0 (dec (count items))) 20))]
      (if (and (integer? page) (<= 0 page last-page)
               (= (get-in db [:branch-application :target]) (target db)))
        (assoc-in db [:branch-application :page] page) db))))

(rf/reg-event-db :branch/application-failed
  (fn [db [_ context token error]]
    (if (and (= context (target db)) (= token (get-in db [:branch-application :token])))
      (assoc db :branch-application {:target context :message (get-in error [:error :message] "跨页模拟失败")}) db)))

(rf/reg-event-fx :branch/open
  (fn [{:keys [db]} [_ item]]
    (let [context (target db) base (remote/drawing-snapshot db) token (str (random-uuid))]
      (if (and context (= base (saved-baseline db)) (= (:version context) (:base_version item))
               (= (page-id db context) (:page_id item)) (not (:stale item)))
        {:db (assoc db :branch-open {:target context :base base :token token :previous (:branch-ui db)})
         :http {:url (str "/api/drawings/" (:id context) "/branch-drafts/" (:id item) "?branch_unit_positions=1&branch_field_edits=1&branch_boundary_edits=1&branch_unit_edits=1&branch_unit_removal=1&branch_unit_ports=1&branch_unit_design=1&branch_drawing_rules=1&branch_equipment_design_rule=1")
                :success [:branch/opened context token] :failure [:branch/open-failed context token]}}
        {:db (assoc-in db [:branch-list :message] "草稿已过期或不属于当前已保存图页；请先打开对应版本和图页。")}))))

(rf/reg-event-db :branch/opened
  (fn [db [_ context token result]]
    (let [request (:branch-open db)]
      (cond
        (not (and (= token (:token request)) (= context (:target request)))) db
        (or (not= context (target db)) (not= (:base request) (remote/drawing-snapshot db))
            (not= (:previous request) (:branch-ui db)))
        (-> db (dissoc :branch-open) (assoc-in [:branch-list :message] "读取期间原图或支路预览已变化，未打开草稿。"))
        (or (:stale result) (not (:replay_verified result)) (not= (:version context) (:base_version result))
            (not= (page-id db context) (:page_id result)))
        (-> db (dissoc :branch-open) (assoc-in [:branch-list :message] "草稿已过期或无法按当前规则重放，不能继续编辑。"))
        :else
        (-> db (dissoc :branch-open)
            (assoc :branch-ui {:target context :base (:base request) :candidate (:candidate result)
                               :events (:events result) :history [] :redo-history [] :staged [] :form {:draft-name (:name result)}
                               :saved-id (:id result) :changes (vec (take-last 100 (:changes result)))
                               :junction-positions (normalized-positions (:junction_positions result)) :unit-positions (normalized-positions (:unit_positions result))
                               :route-overrides (normalized-positions (:route_overrides result))
                               :label-overrides (normalized-positions (:label_overrides result))
                               :reserved-units (set (:reserved_units result))
                    :reserved-unit-ports (into {} (map (fn [[id ports]] [(name id) (set ports)]) (:reserved_unit_ports result)))
                    :reserved-junctions (set (:reserved_junctions result))
                    :reserved-streams (set (:reserved_streams result))
                               :reserved-ports (into {} (map (fn [[id ports]] [(name id) (set ports)]) (:reserved_ports result)))
                               :message "草稿已恢复；撤销保存前的操作时会从原图重新重放事件。正式图纸未修改。"}))))))
(rf/reg-event-db :branch/open-failed
  (fn [db [_ context token error]]
    (if (and (= token (get-in db [:branch-open :token])) (= context (target db)))
      (-> db (dissoc :branch-open) (assoc-in [:branch-list :message] (get-in error [:error :message] "打开草稿失败"))) db)))

(defn- text-field [form key label]
  [:label.form-field [:span label]
   [:input {:value (get form key "") :max-length 500 :on-change #(rf/dispatch-sync [:branch/form key (.. % -target -value)])}]])

(defn- choose [form key label options]
  [:label.form-field [:span label]
   [:select {:value (get form key "") :on-change #(rf/dispatch-sync [:branch/form key (.. % -target -value)])}
    [:option {:value ""} "请选择"]
    (for [[value text] options] ^{:key value} [:option {:value value} text])]])

(defn- endpoint-options [candidate direction]
  (concat [["boundary" "界外边界"]]
          (for [unit (:units candidate) port (:ports unit) :when (= direction (:direction port))]
            [(str "unit|" (:id unit) "|" (:id port)) (str "设备 " (:name unit) " [" (:id unit) "] / " (:id port))])
          (for [junction (:junctions candidate) port (:ports junction) :when (= direction (:direction port))]
            [(str "junction|" (:id junction) "|" (:id port)) (str "连接点 " (:name junction) " [" (:id junction) "] / " (:id port))])))

(defn- endpoint [value]
  (cond
    (= value "boundary") nil
    (str/blank? value) ::missing
    :else (let [[kind id port :as parts] (str/split value #"\|")]
            (if (and (= 3 (count parts)) (seq id) (seq port))
              (case kind "unit" {:unit_id id :port_id port} "junction" {:junction_id id :port_id port} ::missing)
              ::missing))))

(defn- clean [form key] (str/trim (or (get form key) "")))
(defn- show-error! [message] (rf/dispatch [:branch/error message]))

(defn- add-unit! [form db]
  (let [id (clean form :unit-id) unit-name (clean form :unit-name) tag (clean form :unit-tag)
        kind (clean form :unit-type) reason (clean form :unit-reason)
        source {:origin "manual" :source_reference reason}
        ports (->> (range 1 5)
                   (mapv (fn [index] {:id (clean form (keyword (str "unit-port-" index "-id")))
                                      :direction (clean form (keyword (str "unit-port-" index "-direction")))
                                      :side (clean form (keyword (str "unit-port-" index "-side")))}))
                   (filterv #(some seq (vals %)))
                   (mapv #(assoc % :field_provenance {:side source})))
        unit (cond-> {:id id :name unit-name :type kind :ports ports
                      :field_provenance {:name source :type source}}
               (seq tag) (assoc :tag tag)
               (seq tag) (assoc-in [:field_provenance :tag] source))]
    (if (or (some str/blank? [id unit-name kind reason])
            (not (some #(= kind (:value %)) (app-state/all-kinds db)))
            (nil? (get (:mapping db) kind)) (empty? ports)
            (some #(or (str/blank? (:id %)) (not (contains? #{"in" "out"} (:direction %)))
                       (not (contains? #{"left" "right" "top" "bottom"} (:side %)))) ports))
      (show-error! "请填写设备 ID、名称、可用类型、依据和至少一个明确方向及位置的端口。")
      (rf/dispatch [:branch/stage {:action "add-unit" :unit unit}]))))

(defn- add-junction! [form]
  (let [id (clean form :junction-id) name (clean form :junction-name) reference (clean form :junction-source)
        rows (mapv (fn [[id-key direction-key]] {:id (clean form id-key) :direction (clean form direction-key)})
                   [[:p1-id :p1-direction] [:p2-id :p2-direction] [:p3-id :p3-direction]])
        ports (filterv #(or (seq (:id %)) (seq (:direction %))) rows)]
    (if (or (str/blank? id) (str/blank? name) (empty? ports)
            (some #(or (str/blank? (:id %)) (not (contains? #{"in" "out"} (:direction %)))) ports))
      (show-error! "请填写连接点 ID、名称及至少一个明确方向的端口。")
      (rf/dispatch [:branch/stage {:action "add-junction" :junction {:id id :name name :ports ports
                       :source {:origin (if (seq reference) "manual" "unknown") :source_reference (not-empty reference)}}}]))))

(defn- rename-junction! [form]
  (let [id (clean form :rename-junction) new-name (clean form :rename-name) reason (clean form :rename-reason)]
    (if (or (str/blank? id) (str/blank? new-name) (str/blank? reason))
      (show-error! "请选择连接点并填写新名称和修改依据。")
      (rf/dispatch [:branch/stage {:action "rename-junction" :id id :name new-name :reason reason}]))))

(defn- change-object-label! [form]
  (let [kind (clean form :label-kind) id (clean form :label-object) field (clean form :label-field)
        raw (clean form :label-value) reason (clean form :label-reason)
        value (if (and (= field "tag") (str/blank? raw)) nil raw)]
    (if (or (not (contains? #{"unit" "stream"} kind)) (str/blank? id)
            (not (contains? #{"name" "tag"} field)) (and (= field "name") (str/blank? raw)) (str/blank? reason))
      (show-error! "请选择对象和字段，填写有效名称或位号以及修改依据。")
      (rf/dispatch [:branch/stage {:action "change-object-label" :kind kind :id id :field field :value value :reason reason}]))))

(defn- change-stream-boundary! [form candidate]
  (let [id (clean form :boundary-stream) material (clean form :boundary-material)
        location (clean form :boundary-location) area (clean form :boundary-area)
        reason (clean form :boundary-reason) stream (first (filter #(= id (:id %)) (:streams candidate)))
        side (when stream (cond (nil? (:from stream)) "from" (nil? (:to stream)) "to"))
        details (cond-> {} (seq material) (assoc :material material) (seq location) (assoc :location location)
                        (seq area) (assoc :area area))
        value (when (seq details) (assoc details :side side))]
    (if (or (nil? side) (str/blank? reason) (not (contains? #{"" "ISBL" "OSBL"} area)))
      (show-error! "请选择具有界外端的物流、有效界区，并填写修改依据。")
      (rf/dispatch [:branch/stage {:action "change-stream-boundary" :id id :value value :reason reason}]))))

(defn- add-port! [form]
  (let [id (clean form :port-junction) port-id (clean form :port-id) direction (clean form :port-direction) reason (clean form :port-reason)]
    (if (or (str/blank? id) (str/blank? port-id) (not (contains? #{"in" "out"} direction)) (str/blank? reason))
      (show-error! "请选择连接点，并填写端口 ID、方向和依据。")
      (rf/dispatch [:branch/stage {:action "add-junction-port" :junction_id id :port {:id port-id :direction direction} :reason reason}]))))

(defn- change-port-direction! [form]
  (let [id (clean form :port-junction) port-id (clean form :port-id) direction (clean form :port-direction) reason (clean form :port-reason)]
    (if (or (str/blank? id) (str/blank? port-id) (not (contains? #{"in" "out"} direction)) (str/blank? reason))
      (show-error! "请选择连接点，并填写端口 ID、新方向和修改依据。")
      (rf/dispatch [:branch/stage {:action "change-junction-port-direction" :junction_id id :id port-id :direction direction :reason reason}]))))

(defn- remove-port! [form]
  (let [id (clean form :port-junction) port-id (clean form :port-id) reason (clean form :port-reason)]
    (if (or (str/blank? id) (str/blank? port-id) (str/blank? reason))
      (show-error! "请选择连接点，并填写待删除的端口 ID 和依据。")
      (rf/dispatch [:branch/stage {:action "remove-junction-port" :junction_id id :id port-id :reason reason}]))))

(defn- reconnect! [form]
  (let [id (clean form :reconnect-stream) side (clean form :reconnect-side) selected (endpoint (clean form :reconnect-target)) reason (clean form :reconnect-reason)]
    (if (or (str/blank? id) (not (contains? #{"from" "to"} side)) (= selected ::missing) (str/blank? reason))
      (show-error! "请选择物流、端点、明确的目标及修改依据。")
      (rf/dispatch [:branch/stage {:action "reconnect" :stream_id id :side side :endpoint selected :reason reason}]))))

(defn- valid-flow-text? [raw]
  (or (str/blank? raw)
      (and (re-matches #"(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?" raw)
           (let [flow (js/Number raw)]
             (and (js/Number.isFinite flow) (<= 0 flow 1.0e15)
                  (not (and (zero? flow) (re-find #"[1-9]" (first (str/split raw #"[eE]" 2))))))))))

(defn- optional-condition-valid? [raw reason limit]
  (if (str/blank? raw) (str/blank? reason)
      (and (valid-flow-text? raw) (<= 0.000001 (js/Number raw) limit) (not (str/blank? reason)))))

(defn- add-stream! [form]
  (let [id (clean form :stream-id) name (clean form :stream-name) tag (clean form :stream-tag) from (endpoint (clean form :stream-from))
        to (endpoint (clean form :stream-to)) reason (clean form :stream-reason)
        raw-flow (clean form :stream-flow) flow-reason (clean form :stream-flow-reason)
        raw-temperature (clean form :stream-temperature) temperature-reason (clean form :stream-temperature-reason)
        raw-pressure (clean form :stream-pressure) pressure-reason (clean form :stream-pressure-reason)
        supplied? (not (str/blank? raw-flow)) flow (when supplied? (js/Number raw-flow))
        temperature (when-not (str/blank? raw-temperature) (js/Number raw-temperature))
        pressure (when-not (str/blank? raw-pressure) (js/Number raw-pressure))
        valid-flow? (and (valid-flow-text? raw-flow)
                         (if supplied? (not (str/blank? flow-reason)) (str/blank? flow-reason)))
        source {:origin "manual" :source_reference reason}
        fields (cond-> {:name source :from source :to source}
                 (seq tag) (assoc :tag source)
                 supplied? (assoc :mass_flow_kg_h {:origin "manual" :source_reference flow-reason})
                 (some? temperature) (assoc :temperature_k {:origin "manual" :source_reference temperature-reason})
                 (some? pressure) (assoc :pressure_pa_abs {:origin "manual" :source_reference pressure-reason}))]
    (cond
      (or (str/blank? id) (str/blank? name) (= from ::missing) (= to ::missing) (str/blank? reason))
      (show-error! "请填写物流 ID、名称、两个明确端点和来源依据。")
      (> (count tag) 80) (show-error! "物流位号不能超过 80 个字符。")
      (not valid-flow?) (show-error! "质量流量须为 0 到 1e15 kg/h 的数字，并填写流量依据；未知可留空。")
      (not (optional-condition-valid? raw-temperature temperature-reason 1.0e12))
      (show-error! "温度须为有效 K 数值并填写温度依据；未知时两项均留空。")
      (not (optional-condition-valid? raw-pressure pressure-reason 1.0e15))
      (show-error! "绝压须为有效 Pa 数值并填写压力依据；未知时两项均留空。")
      :else (rf/dispatch [:branch/stage {:action "add-stream" :stream (cond-> {:id id :name name :from from :to to
                           :temperature_k temperature :pressure_pa_abs pressure :mass_flow_kg_h flow :mass_fractions nil
                           :field_provenance fields} (seq tag) (assoc :tag tag))}]))))

(defn- change-stream-flow! [form]
  (let [id (clean form :edit-flow-stream) raw (clean form :edit-flow-value) reason (clean form :edit-flow-reason)]
    (if (or (str/blank? id) (str/blank? reason) (not (valid-flow-text? raw)))
      (show-error! "请选择物流，填写有效质量流量或留空表示待定，并填写修改依据。")
      (rf/dispatch [:branch/stage {:action "change-stream-flow" :id id
                                   :value (when-not (str/blank? raw) (js/Number raw)) :reason reason}]))))

(defn- condition-label [field]
  (get {"temperature_k" "温度（K）" "pressure_pa_abs" "绝压（Pa）"} field "工况"))

(defn- change-drawing-rule! [form basis?]
  (let [field (if basis? "basis" (clean form :project-rule-field))
        state (clean form :project-rule-state) raw (clean form :project-rule-basis)
        reason (clean form :project-rule-reason)
        value (if basis? (not-empty raw) (case state "true" true "false" false "unset" nil ::invalid))]
    (if (or (str/blank? field) (str/blank? reason) (= value ::invalid)
            (and (= field "require_equipment_design_conditions")
                 (not (true? (get-in @(rf/subscribe [:app]) [:editor-server-features :equipment_design_rule])))))
      (show-error! "请选择受当前服务支持的规则及设置，并填写修改依据。")
      (rf/dispatch [:branch/stage {:action "change-drawing-rule" :field field :value value :reason reason}]))))

(defn- change-unit-design! [form]
  (let [id (clean form :design-unit) field (clean form :design-field)
        raw (clean form :design-value) reason (clean form :design-reason)
        limit (get {"temperature_k" 1.0e12 "pressure_pa_abs" 1.0e15} field)
        value (when-not (str/blank? raw) (js/Number raw))]
    (if (or (str/blank? id) (nil? limit) (str/blank? reason) (not (valid-flow-text? raw))
            (and value (not (<= 0.000001 value limit))))
      (show-error! "请选择设备和设计温度或绝压，填写有效数值或留空表示待定，并填写依据。")
      (rf/dispatch [:branch/stage {:action "change-unit-design-condition" :id id :field field :value value :reason reason}]))))

(defn- change-stream-condition! [form]
  (let [id (clean form :condition-stream) field (clean form :condition-field)
        raw (clean form :condition-value) reason (clean form :condition-reason)
        limit (get {"temperature_k" 1.0e12 "pressure_pa_abs" 1.0e15} field)
        number (when-not (str/blank? raw) (js/Number raw))]
    (if (or (str/blank? id) (nil? limit) (str/blank? reason) (not (valid-flow-text? raw))
            (and number (not (<= 0.000001 number limit))))
      (show-error! "请选择物流和温度或绝压，填写有效数值或留空表示待定，并填写修改依据。")
      (rf/dispatch [:branch/stage {:action "change-stream-condition" :id id :field field :value number :reason reason}]))))

(defn- change-stream-composition! [form state]
  (let [id (clean form :composition-stream) reason (clean form :composition-reason)
        editor (:composition-editor state) candidate (:candidate state)
        stream (first (filter #(= id (:id %)) (:streams candidate)))
        values (:values editor) components (:components candidate)
        selected (for [component components :let [key (:id component) raw (str/trim (get values key ""))]
                       :when (not (str/blank? raw))] [key raw])
        invalid? (some (fn [[_ raw]] (or (not (valid-flow-text? raw)) (> (js/Number raw) 1))) selected)
        fractions (when (and (seq selected) (not invalid?)) (into {} (map (fn [[key raw]] [key (js/Number raw)]) selected)))
        total (when fractions (reduce + 0 (vals fractions)))]
    (cond
      (or (str/blank? id) (str/blank? reason) (not= id (:stream-id editor)) (not= stream (:baseline editor)))
      (show-error! "请选择物流，载入当前组成并填写修改依据；物流变化后需重新载入。")
      invalid? (show-error! "质量分数须为 0 到 1 的有效数字；未填写的组分保持未声明。")
      (and fractions (> (js/Math.abs (- total 1)) 1.0e-8))
      (show-error! "已填写的质量分数之和必须为 1；全部留空表示组成待定。")
      :else (rf/dispatch [:branch/stage {:action "change-stream-composition" :id id :fractions fractions :reason reason}]))))

(defn- set-label! [form]
  (let [id (clean form :label-stream) distance (clean form :label-distance) offset (clean form :label-offset)]
    (if (or (str/blank? id) (str/blank? distance) (str/blank? offset))
      (show-error! "请选择物流并填写沿线位置和偏移。")
      (rf/dispatch [:branch/set-label id (js/Number distance) (js/Number offset)]))))

(defn- remove-stream! [form]
  (let [id (clean form :remove-stream) reason (clean form :remove-stream-reason)]
    (if (or (str/blank? id) (str/blank? reason))
      (show-error! "请选择物流并填写删除依据。")
      (rf/dispatch [:branch/stage {:action "remove-stream" :id id :reason reason}]))))

(defn- change-unit-port! [form action]
  (let [unit-id (clean form :edit-unit-port-unit) id (clean form :edit-unit-port-id)
        direction (clean form :edit-unit-port-direction) side (clean form :edit-unit-port-side)
        reason (clean form :edit-unit-port-reason)]
    (if (or (some str/blank? [unit-id id reason])
            (and (not= action "remove-unit-port")
                 (or (not (contains? #{"in" "out"} direction)) (not (contains? #{"left" "right" "top" "bottom"} side)))))
      (show-error! "请明确选择设备、端口 ID 和依据；新增或修改时还需选择方向和位置。")
      (rf/dispatch [:branch/stage (case action
                                    "add-unit-port" {:action action :unit_id unit-id :port {:id id :direction direction :side side} :reason reason}
                                    "change-unit-port" {:action action :unit_id unit-id :id id :direction direction :side side :reason reason}
                                    "remove-unit-port" {:action action :unit_id unit-id :id id :reason reason})]))))

(defn- remove-unit! [form]
  (let [id (clean form :remove-unit) reason (clean form :remove-unit-reason)]
    (if (or (str/blank? id) (str/blank? reason))
      (show-error! "请选择设备并填写删除依据。")
      (rf/dispatch [:branch/stage {:action "remove-unit" :id id :reason reason}]))))

(defn- remove-junction! [form]
  (let [id (clean form :port-junction) reason (clean form :port-reason)]
    (if (or (str/blank? id) (str/blank? reason))
      (show-error! "请选择要删除的连接点并填写修改依据。")
      (rf/dispatch [:branch/stage {:action "remove-junction" :id id :reason reason}]))))

(defn- planning-model [candidate operations]
  ;; Only populates selection lists; the server validates the ordered batch before it changes the preview.
  (reduce (fn [model operation]
            (case (:action operation)
              "add-unit" (update model :units conj (:unit operation))
              "remove-unit" (update model :units #(filterv (fn [u] (not= (:id operation) (:id u))) %))
              "add-unit-port" (update model :units #(mapv (fn [u] (if (= (:unit_id operation) (:id u)) (update u :ports conj (:port operation)) u)) %))
              "remove-unit-port" (update model :units #(mapv (fn [u] (if (= (:unit_id operation) (:id u)) (update u :ports (fn [ports] (filterv (fn [port] (not= (:id operation) (:id port))) ports))) u)) %))
              "change-unit-port" (update model :units #(mapv (fn [u] (if (= (:unit_id operation) (:id u))
                    (update u :ports (fn [ports] (mapv (fn [port] (if (= (:id operation) (:id port)) (assoc port :direction (:direction operation) :side (:side operation)) port)) ports))) u)) %))
              "add-junction" (update model :junctions conj (:junction operation))
              "rename-junction" (update model :junctions #(mapv (fn [j] (if (= (:id operation) (:id j)) (assoc j :name (:name operation)) j)) %))
              "remove-junction" (update model :junctions #(filterv (fn [j] (not= (:id operation) (:id j))) %))
              "add-junction-port" (update model :junctions #(mapv (fn [j] (if (= (:junction_id operation) (:id j))
                                                        (update j :ports conj (:port operation)) j)) %))
              "change-junction-port-direction" (update model :junctions #(mapv (fn [j] (if (= (:junction_id operation) (:id j))
                    (update j :ports (fn [ports] (mapv (fn [port] (if (= (:id operation) (:id port)) (assoc port :direction (:direction operation)) port)) ports))) j)) %))
              "remove-junction-port" (update model :junctions #(mapv (fn [j] (if (= (:junction_id operation) (:id j))
                                                           (update j :ports (fn [ports] (filterv (fn [port] (not= (:id operation) (:id port))) ports))) j)) %))
              "reconnect" (update model :streams #(mapv (fn [stream]
                                                           (if (= (:stream_id operation) (:id stream))
                                                             (assoc stream (keyword (:side operation)) (:endpoint operation)) stream)) %))
              "change-stream-boundary" (update model :streams #(mapv (fn [stream]
                                                                   (if (= (:id operation) (:id stream))
                                                                     (if-let [value (:value operation)] (assoc stream :boundary value) (dissoc stream :boundary)) stream)) %))
              "change-object-label" (let [collection (if (= "unit" (:kind operation)) :units :streams)
                                          field (keyword (:field operation))]
                                      (update model collection #(mapv (fn [item] (if (= (:id operation) (:id item))
                                                                                   (assoc item field (:value operation)) item)) %)))
              "add-stream" (update model :streams conj (:stream operation))
              "remove-stream" (update model :streams #(filterv (fn [stream] (not= (:id operation) (:id stream))) %))
              model)) candidate operations))

(defn- action-label [action]
  (get {"change-drawing-rule" "修改图页绘图规则" "change-unit-design-condition" "修改设备设计条件" "add-unit-port" "新增设备端口" "change-unit-port" "修改设备端口" "remove-unit-port" "删除设备端口" "remove-unit" "删除设备" "add-unit" "新增设备" "add-junction" "新增连接点" "rename-junction" "修改连接点名称" "remove-junction" "删除连接点"
        "add-junction-port" "新增连接点端口" "change-junction-port-direction" "修改端口方向" "remove-junction-port" "删除连接点端口"
        "change-stream-boundary" "修改图外物料及去向" "change-object-label" "修改设备或物流名称/位号" "add-stream" "新增物流" "remove-stream" "删除物流" "reconnect" "重连物流" "change-stream-flow" "修改物流质量流量" "change-stream-composition" "修改物流组成" "change-stream-condition" "修改物流温度或绝压"} action "待核对操作"))

(defn- issue-label [issue]
  (get {"IDENTITY_COLLISION" "对象 ID 重复或仅大小写不同"
        "TOPOLOGY_SHAPE" "连接点、端口或来源格式无效"
        "TWO_BOUNDARIES" "物流两端不能同时为界外"
        "INVALID_ENDPOINT" "物流端点不存在或方向不匹配"
        "PORT_OCCUPIED" "端口已被多条物流占用"} (:code issue) "候选数据未通过检查"))

(defn- draft-tables-panel [db]
  (let [state (:branch-tables db) report (:result state) kind (or (:kind state) "streams")
        table (get report (keyword kind)) rows (:rows table) columns (:columns table) offset (or (:offset state) 0)
        title (if (= kind "equipment") "设备" "物流")]
    [:div.branch-staged
     [:h4 (str "支路草稿" title "表（预览）")]
     (when-let [message (:message state)] [:p.hint {:role "status"} message])
     (when report
       [:div
        [:p.hint (str (:note report) " 基于 V" (:version report) " · 草稿 " (:draft_id report)
                      (when (:stale report) " · 基准已过期"))]
        [:p.hint (str "组分精度：" (:fraction_precision report) "；未声明组分列出未提供质量分数的 ID，不等于零。")]
        [:p.hint "Excel 中超过 15 位有效数字、极小数或大数按文本保存，不能直接用于数值计算；CSV 可能被表格软件重新解析。"]
        [:div.form-actions
         [:button {:on-click #(rf/dispatch [:branch/tables-kind "streams"]) :aria-pressed (= kind "streams")} "物流表"]
         [:button {:on-click #(rf/dispatch [:branch/tables-kind "equipment"]) :aria-pressed (= kind "equipment")} "设备表"]]
        [:div.basis-table-scroll
         [:table.basis-table
          [:thead [:tr (for [column columns] ^{:key (:key column)} [:th (:label column)])]]
          [:tbody (for [row (take 20 (drop offset rows))]
                    ^{:key (:id row)} [:tr (for [column columns :let [key (keyword (:key column)) value (get row key)]]
                                             ^{:key (:key column)} [:td {:class (cond (contains? #{"mass_fractions" "undeclared_components"} (:key column)) "fraction-cell"
                                                                                      (contains? #{"temperature_k" "pressure_pa_abs" "mass_flow_kg_h"} (:key column)) "numeric-cell")}
                                                                    (str (if (nil? value) "待定" value))])])]]]
        [:div.form-actions
         [:button {:disabled (zero? offset) :on-click #(rf/dispatch [:branch/tables-page (max 0 (- offset 20))])} "上一页"]
         [:span (str (if (seq rows) (inc offset) 0) "–" (min (count rows) (+ offset 20)) " / " (count rows))]
         [:button {:disabled (>= (+ offset 20) (count rows)) :on-click #(rf/dispatch [:branch/tables-page (+ offset 20)])} "下一页"]
         (when-not (:stale report)
           [:span.form-actions
            [:a {:href (str "/api/drawings/" (js/encodeURIComponent (get-in state [:target :id]))
                            "/branch-drafts/" (js/encodeURIComponent (:draft_id report)) "/tables-preview/" kind "/csv")
                 :download true} (str "下载草稿" title " CSV")]
            [:a {:href (str "/api/drawings/" (js/encodeURIComponent (get-in state [:target :id]))
                            "/branch-drafts/" (js/encodeURIComponent (:draft_id report)) "/tables-preview.xlsx")
                 :download true} "下载草稿 Excel"]])]])]))

(rf/reg-event-db :branch/component-page
  (fn [db [_ junction-id offset]] (assoc-in db [:branch-ui :component-pages junction-id] offset)))

(defn- component-summary [row state]
  (let [items (:component_summary row) total (count items)
        requested (get-in state [:component-pages (:junction_id row)] 0)
        offset (min requested (* 20 (max 0 (quot (dec total) 20))))]
    [:details.basis-item
     [:summary (str "组分流量明细（" total " 项）")]
     [:p.hint "仅当每条关联物流都明确给出该组分质量分数和质量流量时计算；未列组分不自动补零。结果为浮点近似，非零极小乘积无法可靠表示时不汇总。"]
     (if (empty? items)
       [:p.hint (if (nil? items) "未收到组分汇总，请重新检查。" "案例未列出组分，不能计算组分流量。")]
       [:div
        [:ul (for [component (take 20 (drop offset items))]
               ^{:key (:component_id component)}
               [:li [:strong (str (:name component) " [" (:component_id component) "]：")]
                (if (:complete component)
                  [:span (str "输入 " (:incoming_kg_h component) " kg/h；输出 " (:outgoing_kg_h component)
                              " kg/h；差值 " (:difference_kg_h component) " kg/h。")]
                  [:span (str "未完成。" (when (seq (:missing_streams component))
                                           (str " 缺少数据：" (str/join "、" (:missing_streams component)) "。"))
                              (when (seq (:precision_limited_streams component))
                                (str " 非零极小乘积无法可靠表示：" (str/join "、" (:precision_limited_streams component)) "。")))])])]
        (when (> total 20)
          [:div.form-actions
           [:button {:disabled (zero? offset) :on-click #(rf/dispatch [:branch/component-page (:junction_id row) (max 0 (- offset 20))])} "上一页组分"]
           [:span (str (inc offset) "–" (min total (+ offset 20)) " / " total)]
           [:button {:disabled (>= (+ offset 20) total) :on-click #(rf/dispatch [:branch/component-page (:junction_id row) (+ offset 20)])} "下一页组分"]])])]))

(defn- composition-editor [form state ready? streams]
  (let [candidate (:candidate state) id (clean form :composition-stream) editor (:composition-editor state)
        stream (first (filter #(= id (:id %)) (:streams candidate)))
        current? (and stream (= id (:stream-id editor)) (= stream (:baseline editor)))
        components (:components candidate) total (count components)
        offset (min (or (:offset editor) 0) (* 20 (max 0 (quot (dec total) 20))))]
    [:details.basis-item [:summary "修改物流组成"]
     [:p.hint "先载入当前组成；未填写的组分保持未声明，显式零需填写 0。已填质量分数之和须为 1；全部留空表示待定。原始组成记录超过长度上限时会拒绝修改。"]
     [:div.branch-form-grid [choose form :composition-stream "物流" streams]
      [text-field form :composition-reason "组成修改依据"]]
     [:button {:disabled (not ready?) :on-click #(rf/dispatch [:branch/load-composition])} "载入当前物流组成"]
     (when editor
       [:div
        (when-not current? [:p.error-message "物流或其数据已变化，请重新载入后编辑。"])
        (if (empty? components)
          [:p.hint "案例没有组分；全部留空仅可将已有组成设为待定。"]
          [:div
           [:div.branch-form-grid
            (for [component (take 20 (drop offset components))]
              ^{:key (:id component)}
              [:label.form-field [:span (str (:name component) " [" (:id component) "] 质量分数")]
               [:input {:value (get-in editor [:values (:id component)] "") :max-length 80 :disabled (not current?)
                        :on-change #(rf/dispatch-sync [:branch/composition-value (:id component) (.. % -target -value)])}]])]
           (when (> total 20)
             [:div.form-actions
              [:button {:disabled (zero? offset) :on-click #(rf/dispatch [:branch/composition-page (max 0 (- offset 20))])} "上一页组成"]
              [:span (str (inc offset) "–" (min total (+ offset 20)) " / " total)]
              [:button {:disabled (>= (+ offset 20) total) :on-click #(rf/dispatch [:branch/composition-page (+ offset 20)])} "下一页组成"]])])])
     [:button {:disabled (or (not ready?) (not current?)) :on-click #(change-stream-composition! form state)} "将组成修改加入待核对"]]))

(defn- junction-description [junction]
  (if-not junction "不存在"
    (let [source (:source junction)
          origin (case (:origin source) "manual" "人工" "imported" "导入声明" "unknown" "未知" (or (:origin source) "未记录"))]
      (str (:name junction) "；端口 "
           (str/join "、" (map (fn [port] (str (:id port) "（" (case (:direction port) "in" "入" "out" "出" (:direction port)) "）")) (:ports junction)))
           "；来源 " origin (when-let [reference (:source_reference source)] (str " / " reference))))))

(defn- identity-scope-label [scope]
  (case scope
    "components" "组分"
    "units" "设备"
    "streams" "物流"
    "junctions" "连接点"
    (let [[kind id part] (str/split (or scope "") #"/")]
      (if (and id (= part "ports") (contains? #{"unit" "junction"} kind))
        (str (if (= kind "unit") "设备 " "连接点 ") id " 的端口")
        (or scope "身份")))))

(defn- application-sheet-canvas [content sheet sheet-state junction-positions]
  (let [on-error #(rf/dispatch [:branch/application-canvas-error (:target sheet-state) (:draft-id sheet-state)
                                (:load-id sheet-state) %])
        on-warning #(rf/dispatch [:branch/application-canvas-warning (:target sheet-state) (:draft-id sheet-state)
                                  (:load-id sheet-state) %])
        on-labels #(rf/dispatch [:branch/application-label-result (:target sheet-state) (:draft-id sheet-state)
                                 (:load-id sheet-state) %])]
    (if (= "pid" (:kind sheet))
      [pid-canvas/canvas content (:sheet_id sheet) on-error on-warning on-labels]
      [canvas/canvas (:case content) (:symbols content) (:mapping content) (:positions content)
       (:routes content) (:label_offsets content) junction-positions false (:sheet_id sheet) on-error])))

(defn panel [db]
  (let [state (:branch-ui db) form (:form state) candidate (:candidate state) live? (current? db state)
        busy? (:busy? state) ready? (and candidate live? (not busy?))
        planning (when candidate (planning-model candidate (:staged state)))
        positions (merge (get-in state [:base :positions])
                         (into {} (map (fn [[id point]] [(str "unit:" id) point]) (:unit-positions state))))
        routes (when candidate (merge (branch-layout/unchanged-stream-layout (:base state) candidate :routes)
                                      (into {} (map (fn [[id points]] [(str "stream:" id) points]) (:route-overrides state)))))
        label-offsets (when candidate (merge (branch-layout/unchanged-stream-layout (:base state) candidate :label_offsets)
                                             (into {} (map (fn [[id label]] [(str "stream:" id) label]) (:label-overrides state)))))
        directions [["in" "入口"] ["out" "出口"]]
        junctions (map (fn [j] [(:id j) (str (:name j) " [" (:id j) "]")]) (:junctions planning))
        streams (map (fn [s] [(:id s) (str (:name s) " [" (:id s) "]")]) (:streams planning))
        side (get form :reconnect-side)]
    [:div.basis-section-body.branch-preview-panel
     [:p.basis-notice "支路草稿可单独保存和恢复，不修改正式图纸。连接点、端口与物流须由您明确指定，图形与工艺仍需工程审核。"]
     [:div.branch-staged
      [:h4 "已保存图页的支路模型升级预览"]
      [:p.hint "只检查已保存版本；未保存的当前编辑不在报告中。不会升级、保存或推断任何连接。"]
      [:button {:disabled (or (nil? (target db)) (and (= (target db) (get-in db [:branch-upgrade :target]))
                                                        (some? (get-in db [:branch-upgrade :token]))))
                :on-click #(rf/dispatch [:branch/upgrade-report])} "检查已保存图页的升级影响"]
      (when (= (target db) (get-in db [:branch-upgrade :target]))
        (let [state (:branch-upgrade db) result (:result state) report (:report result)]
          [:div
           (when-let [message (:message state)] [:p.hint {:role "status"} message])
           (when report
             [:div
              [:p {:role "status"} (str "已保存 V" (:version result) " · 图页 " (:sheet_id result)
                                        " · " (:source_version report) " → " (:target_version report))]
              (when (not= (:version result) (:head_version result))
                [:p.basis-notice (str "服务器当前版本为 V" (:head_version result) "，此报告针对所选历史版本。")])
              [:p (str "新增连接点 " (:added_junctions report) "；推断连接 " (:inferred_connections report)
                       "；身份歧义" (if (:identity_ambiguous report) "存在，需处理" "未发现") "。")]
              (when (seq (:issues report))
                [:ul (for [[index issue] (map-indexed vector (:issues report))]
                       ^{:key index} [:li (str (identity-scope-label (:scope issue)) "：" (str/join "、" (:ids issue)))])])
              [:p.hint (:note report)]])]))]
     [:div.branch-staged
      [:h4 "已保存图册的支路升级影响"]
      [:p.hint "逐页查看明确的共享绑定、候选数量和身份歧义；不会推断跨页连接或修改版本。"]
      [:button {:disabled (or (nil? (book-upgrade-target db))
                              (and (= (book-upgrade-target db) (get-in db [:branch-book-upgrade :target]))
                                   (some? (get-in db [:branch-book-upgrade :token]))))
                :on-click #(rf/dispatch [:branch/book-upgrade-report])} "检查已保存图册的升级影响"]
      (when (= (book-upgrade-target db) (get-in db [:branch-book-upgrade :target]))
        (let [{:keys [message result]} (:branch-book-upgrade db)]
          [:div
           (when message [:p.hint {:role "status"} message])
           (when result
             [:div
              [:p {:role "status"} (str "已保存 V" (:version result) " · "
                                         (if (= "shared" (:binding_scope result)) "按已保存共享绑定" "独立图页")
                                         " · 共 " (count (:pages result)) " 页")]
              (when (not= (:version result) (:head_version result))
                [:p.basis-notice (str "服务器当前版本为 V" (:head_version result) "；本报告针对所选历史版本。")])
              [:ul (for [page (:pages result) :let [report (:report page)]]
                     ^{:key (:sheet_id page)}
                     [:li (str "图页 " (:sheet_id page) " · " (:title page) " · " (:kind page)
                               (when-let [model-id (:model_id page)] (str " · 共享模型 " model-id))
                               " · " (:source_version report) " → " (:target_version report)
                               " · P&ID 候选 " (:pid_candidate_count page) "，已决定 " (:pid_decision_count page)
                               " · 输入来源" (if (:input_source_declared page) "有记录" "未记录")
                               " · 身份歧义" (if (:identity_ambiguous report) "存在，需处理" "未发现"))
                      (when (seq (:issues report))
                        [:ul (for [[index issue] (map-indexed vector (:issues report))]
                               ^{:key index} [:li (str (identity-scope-label (:scope issue)) "：" (str/join "、" (:ids issue)))])])])]
              [:p.hint (:note result)]])]))]
     [:div.form-actions
      [:button {:disabled (or (and live? (or busy? candidate)) (nil? (target db)) (not= (remote/drawing-snapshot db) (saved-baseline db)))
                :on-click #(rf/dispatch [:branch/start])} "从已保存图页创建临时预览"]
      [:button {:disabled (or (not ready?) (seq (:staged state)) (not (pos? (undo-depth (:events state)))) (>= (count (:events state)) 100)) :on-click #(rf/dispatch [:branch/undo])} "撤销上一步预览"]
      [:button {:disabled (or (not ready?) (seq (:staged state)) (not (pos? (redo-depth (:events state)))) (>= (count (:events state)) 100)) :on-click #(rf/dispatch [:branch/redo])} "重做上一步预览"]
      [:button {:disabled (nil? state) :on-click #(rf/dispatch [:branch/discard])} "丢弃临时预览"]]
     [:div.branch-staged
      [:h4 "服务器支路草稿"]
      [text-field form :draft-name "草稿名称"]
      [:div.form-actions
       [:button {:disabled (or (not ready?) (seq (:staged state))) :on-click #(rf/dispatch [:branch/save])} "保存支路草稿"]
       [:button {:disabled (nil? (target db)) :on-click #(rf/dispatch [:branch/list])} "刷新支路草稿列表"]]
      [:p.hint "每次保存生成独立记录；最多 100 次操作或撤销、共 1000 项操作。待核对操作不会保存。"]
      (when-let [message (get-in db [:branch-list :message])] [:p.hint {:role "status"} message])
      (when (= (target db) (get-in db [:branch-list :target]))
        [:ul (for [item (get-in db [:branch-list :items])]
               ^{:key (:id item)} [:li [:span (str (:name item) " · V" (:base_version item) " · " (:page_id item)
                                                        (when (:stale item) " · 已过期") " · " (:created_at item) " · " (:id item))]
                [:button {:disabled (or (:stale item) busy?)
                          :on-click #(when (or (nil? candidate) (js/confirm "打开草稿会替换当前支路预览，继续？"))
                                       (rf/dispatch [:branch/open item]))} "打开草稿"]
                [:button {:on-click #(rf/dispatch [:branch/tables item])} "预览草稿表格"]
                [:button {:on-click #(rf/dispatch [:branch/impact item])} "检查图页影响"]
                [:button {:on-click #(rf/dispatch [:branch/simulate-application item])} "模拟跨页应用"]
                [:button {:on-click #(rf/dispatch [:branch/history item])} "检查历史对象 ID"]
                [:a {:href (str "/api/drawings/" (js/encodeURIComponent (:id (target db)))
                                "/branch-drafts/" (js/encodeURIComponent (:id item)))
                     :target "_blank" :rel "noopener noreferrer"} "查看冻结 JSON"]])])]
     (when (= (target db) (get-in db [:branch-tables :target]))
       [draft-tables-panel db])
     (when (= (target db) (get-in db [:branch-application :target]))
       [:div.branch-staged
        [:h4 "跨页应用模拟（只读）"]
        (when-let [message (get-in db [:branch-application :message])] [:p.hint {:role "status"} message])
        (when-let [result (get-in db [:branch-application :result])]
          [:div
           [:p.hint (str "基于 V" (:base_version result) " · 草稿 " (:draft_id result)
                         (when (:stale result) " · 基准已过期"))]
           (when-let [trace (:draft_trace result)]
             [:details
              [:summary "冻结草稿与重放依据"]
              [:p.hint (str "基准图页 " (:page_id trace) " · 保存规则 " (:saved_replay_version trace)
                            " · 当前重放规则 " (:current_replay_version trace) " · 事件 " (:event_count trace)
                            " · 当前有效工艺变更 " (:active_change_count trace))]
              [:p.hint (str "事件 SHA-256：" (:events_sha256 trace))]
              [:p.hint (str "工艺候选 SHA-256：" (:candidate_sha256 trace))]
              [:p.hint "事件可记录图面操作及撤销重做；摘要不是身份认证或签署。"]])
           (when-let [history (:history_precheck result)]
             [:div
              [:p {:role "status"}
               (str (case (:status history)
                      "clear" "本图纸历史身份初核未发现冲突"
                      "conflict" "本图纸历史身份初核发现冲突"
                      "incomplete" "本图纸历史身份检查未完成"
                      "本图纸历史身份状态未知")
                    " · 设备 " (or (:unit_conflict_count history) "未检查") "、设备端口 " (or (:unit_port_conflict_count history) "未检查") "、物流 " (:stream_conflict_count history) "、连接点 " (:junction_conflict_count history)
                    "、端口 " (:port_conflict_count history)
                    (when (and (= "conflict" (:status history)) (not (:complete history))) " · 历史检查未完成"))]
              [:p.hint (str "本次新增对象：设备 " (or (:checked_unit_count history) "未检查") "、设备端口 " (or (:checked_unit_port_count history) "未检查") "、物流 " (:checked_stream_count history) "、连接点 " (:checked_junction_count history)
                            "、端口 " (:checked_port_count history) "。 " (:scope history)
                            " 请使用“检查历史对象 ID”查看详情；不得据此正式提交。")]])
           (if (:available result)
             [:div
              [:p {:role "status"} "内存模拟已构造；候选字段已检查，活动图页与根图纸一致，不代表可以正式保存。"]
              [:button {:disabled (or (:stale result) (not= "clear" (get-in result [:history_precheck :status]))
                                       (not (true? (get-in result [:history_precheck :complete])))
                                       (some? (get-in db [:branch-application :commit-busy?])))
                        :on-click #(when (js/confirm "将支路草稿作为未经工程审核的新图纸版本保存，并同步受影响图页。继续？")
                                     (rf/dispatch [:branch/experimental-commit]))} "实验：生成支路图纸版本"]
              [:ul (for [page (:affected_pages result)]
                     ^{:key (:sheet_id page)} [:li
                       [:strong (str (:title page) " [" (:sheet_id page) "]")]
                       [:span (str (when (:is_draft_page page)
                                             (str " · 选中草稿页，覆盖设备 " (get-in page [:override_counts :unit_positions])
                                                  "、连接点 " (get-in page [:override_counts :junction_positions])
                                                  "、折点 " (get-in page [:override_counts :routes])
                                                  "、标注 " (get-in page [:override_counts :labels])))
                                   " · 模拟清理旧折点 " (count (:cleared_routes page))
                                   "、旧标注 " (count (:cleared_labels page))
                                   "、旧边界位置 " (count (:cleared_boundaries page))
                                   "、已删除对象位置 " (count (:cleared_node_positions page))
                                   " · 已决定候选待复核 " (:decisions_needing_review page)
                                   (when (:layout_objects_checked page) " · 图面对象归属已核对"))]
                       [:button {:on-click #(rf/dispatch [:branch/show-application-sheet (:sheet_id page)])}
                        (if (= "pfd" (:kind page)) "预览此 PFD 图页" "预览此 P&ID 候选示意")]
                       (when (seq (:cleared_routes page)) [:p.hint (str "旧折点：" (str/join "、" (:cleared_routes page)))])
                       (when (seq (:cleared_labels page)) [:p.hint (str "旧标注：" (str/join "、" (:cleared_labels page)))])
                       (when (seq (:cleared_boundaries page)) [:p.hint (str "旧边界：" (str/join "、" (:cleared_boundaries page)))])
                       (when (seq (:cleared_node_positions page)) [:p.hint (str "已删除对象位置：" (str/join "、" (:cleared_node_positions page)))])])]]
             (let [items (:blockers result) page (get-in db [:branch-application :page] 0)
                   start (* 20 page) total (count items)]
               [:div [:p.error-message {:role "alert"} "模拟被阻断，未构造跨页结果。"]
                [:p.hint (str "共 " total " 项阻断，当前显示 " (inc start) "–" (min total (+ start 20)) " 项。")]
                [:ul (for [[index blocker] (map-indexed vector (take 20 (drop start items)))]
                       ^{:key (+ start index)} [:li (str (:message blocker) " · 图页 " (:sheet_id blocker)
                                                       " · 候选 " (:candidate_id blocker) " · 物流 " (:stream_id blocker))])]
                (when (> total 20)
                  [:nav {:aria-label "跨页模拟阻断分页"}
                   [:button {:disabled (zero? page) :on-click #(rf/dispatch [:branch/application-page (dec page)])} "上一页阻断"]
                   [:button {:disabled (>= (+ start 20) total) :on-click #(rf/dispatch [:branch/application-page (inc page)])} "下一页阻断"]])]))
           (when (and (= (target db) (get-in db [:branch-application-sheet :target]))
                      (= (:draft_id result) (get-in db [:branch-application-sheet :draft-id])))
             (let [sheet-state (:branch-application-sheet db) sheet (:result sheet-state)
                   content (:snapshot sheet)
                   junction-positions (into {} (keep (fn [[id position]]
                                                       (let [key (name id)]
                                                         (when (str/starts-with? key "junction:")
                                                           [(subs key 9) position]))) (:positions content)))]
               [:div.branch-staged
                [:h4 (if (= "pid" (:kind sheet)) "受影响 P&ID 候选示意（只读）" "受影响 PFD 图页（只读）")]
                (when-let [message (:message sheet-state)] [:p.hint {:role "status"} message])
                (when sheet
                  [:div
                   [:p (str (:title sheet) " [" (:sheet_id sheet) "] · 基准 V" (:base_version sheet)
                            (when (:stale sheet) " · 基准已过期"))]
                   [:p.hint (:note sheet)]
                   (when-let [label-check (:label-check sheet-state)]
                     [:p.hint (if (:complete label-check)
                                (str "已尝试整理 " (:checked label-check) " 项物流标注；仍有 " (count (:unresolved label-check)) " 项存在近似接触，须运行布局检查。")
                                (str "自动标注未完成：" (:reason label-check) "；请人工检查。"))])
                   (when (not= "clear" (get-in sheet [:history_precheck :status]))
                     [:p.error-message "历史身份存在冲突或检查未完成，请查看跨页模拟报告。"])
                   [application-sheet-canvas content sheet sheet-state junction-positions]])]))
           [:p.hint (:note result)]])])
     (when (= (target db) (get-in db [:branch-impact :target]))
       [:div.branch-staged
        [:h4 "草稿图页影响（只读）"]
        (when-let [message (get-in db [:branch-impact :message])] [:p.hint {:role "status"} message])
        (when-let [report (get-in db [:branch-impact :result])]
          [:div
           [:p.hint (str "基于 V" (:base_version report) " · 草稿 " (:draft_id report)
                         (when (:stale report) " · 基准已过期") " · "
                         (if (= "explicit-shared-model" (:scope report)) "按已确认共享模型" "仅所选图页，未推断共享"))]
           [:details
            [:summary (str "连接点最终差异（" (count (:junction_differences report)) " 项）")]
            [:p.hint "比较所选基准和最终候选；中途新增后删除的连接点不列为最终差异。"]
            (if (seq (:junction_differences report))
              [:ul (for [change (:junction_differences report)]
                     ^{:key (:id change)} [:li
                       [:strong (str (case (:change change) "added" "新增" "removed" "删除" "modified" "修改" "变化") "连接点 " (:id change))]
                       [:p.hint (str "基准：" (junction-description (:before change)))]
                       [:p.hint (str "候选：" (junction-description (:after change)))]])]
              [:p.hint "最终候选与基准没有连接点差异。"])]
           (when-let [overrides (:drawing_overrides report)]
             [:details
              [:summary (str "选中图页的草稿图面覆盖（设备 " (count (:unit_positions overrides)) "、连接点 " (count (:junction_positions overrides))
                             "、折点 " (count (:routes overrides)) "、标注 " (count (:labels overrides)) "）")]
              [:p.hint (str "仅属于图页 " (:page_id overrides) " 的草稿；未同步至其他图页，未修改正式图纸。")]
              (when (seq (:unit_positions overrides))
                [:ul (for [{:keys [id position]} (:unit_positions overrides)]
                       ^{:key id} [:li (str "设备 " id "：(" (:x position) ", " (:y position) ")")])])
              (when (seq (:junction_positions overrides))
                [:ul (for [{:keys [id position]} (:junction_positions overrides)]
                       ^{:key id} [:li (str "连接点 " id "：(" (:x position) ", " (:y position) ")")])])
              (when (seq (:routes overrides))
                [:ul (for [{:keys [stream_id vertices]} (:routes overrides)]
                       ^{:key stream_id} [:li (str "物流 " stream_id " 折点："
                                                  (if (seq vertices)
                                                    (str/join " → " (map (fn [point] (str "(" (:x point) ", " (:y point) ")")) vertices))
                                                    "显式清空") )])])
              (when (seq (:labels overrides))
                [:ul (for [{:keys [stream_id position]} (:labels overrides)]
                       ^{:key stream_id} [:li (str "物流 " stream_id " 标注：沿线 " (:distance position) "，偏移 " (:offset position))])])])
           [:p.hint (str "新增物流：" (str/join "、" (:added_streams report)) "；删除物流：" (str/join "、" (:removed_streams report))
                         "；重连物流：" (str/join "、" (:reconnected_streams report))
                         "；质量流量变更：" (str/join "、" (:flow_changed_streams report))
                         "；组成变更：" (str/join "、" (:composition_changed_streams report))
                         "；温度或绝压变更：" (str/join "、" (:condition_changed_streams report)))]
           [:ul (for [page (:affected_pages report)]
                  ^{:key (:sheet_id page)} [:li
                    [:strong (str (:title page) " [" (:sheet_id page) "]")]
                    [:span (str " · 手工折点 " (count (:manual_routes page)) " · 手工标注 " (count (:manual_labels page))
                                " · 关联 P&ID 候选 " (count (:pid_references page))
                                " · 已决定候选待复核 " (:decisions_needing_review page))]
                    (when (seq (:manual_routes page)) [:p.hint (str "折点：" (str/join "、" (:manual_routes page)))])
                    (when (seq (:manual_labels page)) [:p.hint (str "标注：" (str/join "、" (:manual_labels page)))])
                    (when (seq (:pid_references page))
                      [:p.hint (str "候选：" (str/join "、" (map #(str (:id %) " [" (:stream_id %) "] / " (:status %)) (:pid_references page))) )])])]
           [:p.hint (:note report)]])])
     (when (= (target db) (get-in db [:branch-history :target]))
       [:div.branch-staged
        [:h4 "历史对象 ID（只读）"]
        (when-let [message (get-in db [:branch-history :message])] [:p.hint {:role "status"} message])
        (when-let [report (get-in db [:branch-history :result])]
          [:div
           [:p.hint (str "基于 V" (:base_version report) " · 草稿 " (:draft_id report)
                         (when (:stale report) " · 基准已过期") " · 新增物流 " (count (:checked_stream_ids report)) " 条")]
           [:p.hint (:scope report)]
           [:p.hint (if (:unit_history_checked report)
                      (str "新增设备 " (count (:checked_unit_ids report)) " 个；历史身份已检查。")
                      "设备历史身份检查未完成。")]
           (when (seq (:unit_matches report))
             [:ul (for [item (:unit_matches report)]
                    ^{:key (:unit_id item)} [:li (str "设备 " (:unit_id item) " 曾出现于 " (:version_count item)
                                                  " 个版本：" (str/join "、" (map #(str "V" %) (:versions item))))])])
           [:p.hint (str "新增设备端口 " (count (:checked_unit_ports report)) " 个。")]
           (when (seq (:unit_port_matches report))
             [:ul (for [item (:unit_port_matches report)]
                    ^{:key (str (:unit_id item) "/" (:port_id item))} [:li (str "设备 " (:unit_id item) " 的端口 " (:port_id item)
                      " 曾出现于 " (:version_count item) " 个版本：" (str/join "、" (map #(str "V" %) (:versions item))))])])
           (if (seq (:matches report))
             [:ul (for [item (:matches report)]
                    ^{:key (:stream_id item)} [:li (str "物流 " (:stream_id item) " 曾出现于 " (:version_count item)
                                                       " 个版本：" (str/join "、" (map #(str "V" %) (:versions item)))
                                                       (when (> (:version_count item) (count (:versions item))) " 等"))])]
             [:p.hint (if (:stream_history_checked report) "所检查的新增物流未发现历史 ID 冲突。"
                          "历史版本包含未支持的结构，物流身份检查未完成。")])
           (when (and (seq (:matches report)) (not (:stream_history_checked report)))
             [:p.hint "历史版本包含未支持的结构，物流身份检查未完成；以上仅为已发现的冲突。"])
           [:p.hint (if (:junction_history_checked report)
                      (str "已核查新增连接点 " (count (:checked_junction_ids report)) " 个、端口 " (count (:checked_junction_ports report)) " 个。")
                      "历史版本包含未支持的连接点结构，连接点及端口检查未完成。")]
           (when (seq (:junction_matches report))
             [:ul (for [item (:junction_matches report)]
                    ^{:key (:junction_id item)} [:li (str "连接点 " (:junction_id item) " 曾出现于 " (:version_count item)
                                                      " 个版本：" (str/join "、" (map #(str "V" %) (:versions item))))])])
           (when (seq (:junction_port_matches report))
             [:ul (for [item (:junction_port_matches report)]
                    ^{:key (str (:junction_id item) "/" (:port_id item))} [:li (str "连接点 " (:junction_id item) " 的端口 " (:port_id item)
                      " 曾出现于 " (:version_count item) " 个版本：" (str/join "、" (map #(str "V" %) (:versions item))))])])
           [:p.hint (:note report)]])])
     (when (and state (not live?)) [:p.error-message "原图、图页或版本已变化；此预览已失效，请重新创建。"])
     (when-let [message (:message state)] [:p.hint {:role "status"} message])
     (when-let [checks (:checks state)]
       [:div.reimport-blocked
        (for [[i issue] (map-indexed vector (:issues checks))] ^{:key i} [:p (str (issue-label issue) " · " (or (:scope issue) (:stream_id issue) (:endpoint issue) ""))])
        (for [[i issue] (map-indexed vector (get-in checks [:field_diagnostics :items]))]
          ^{:key (str "field-" i)} [:p (str (:path issue) "：" (:message issue))])])
     (when (and candidate live?)
       [:div
        [:p.hint (str "基于 V" (get-in state [:target :version]) " · " (count (:junctions candidate)) " 个连接点 · " (count (:streams candidate)) " 条物流。所有工况及来源仍须核对。")]
        [:p.hint "可拖动连接点或点击物流调整草稿折点；设备坐标及未改端点物流的手工折点继承已保存图页，端点发生变化的物流重新走线。"]
        [:div.branch-staged
         [:h4 "连接点质量流量核对"]
         [:p.hint "仅汇总当前已应用预览中明确填写的质量流量，不包含待核对操作；差值为输入减输出，未判定平衡或组分守恒。"]
         [:button {:disabled (or (not ready?) (empty? (:junctions candidate)) (seq (:staged state)))
                   :on-click #(rf/dispatch [:branch/check-flow])} "汇总连接点质量流量"]
         (when (= candidate (get-in state [:flow-check :candidate]))
           [:ul (for [row (get-in state [:flow-check :rows])]
                  ^{:key (:junction_id row)}
                  [:li [:strong (str (:name row) " [" (:junction_id row) "]")]
                   [:div (str "输入：" (if (seq (:incoming_streams row)) (str/join "、" (:incoming_streams row)) "未连接")
                              "；输出：" (if (seq (:outgoing_streams row)) (str/join "、" (:outgoing_streams row)) "未连接"))]
                   (if (:complete row)
                     [:div (str "输入合计 " (:incoming_kg_h row) " kg/h；输出合计 " (:outgoing_kg_h row)
                                " kg/h；差值 " (:difference_kg_h row) " kg/h。")
                      [component-summary row state]]
                     [:div (str "未完成：必须同时有输入和输出，且所有关联物流均填写质量流量。"
                                (when (seq (:missing_flow_streams row))
                                  (str " 未填写：" (str/join "、" (:missing_flow_streams row)) "。")))
                      [component-summary row state]])])])]
        [canvas/canvas candidate (:symbols db) (:mapping db) positions routes label-offsets
         (:junction-positions state) (and ready? (empty? (:staged state)) (< (count (:events state)) 100)) (:canvas-revision state)]
        [:div.branch-staged
         [:h4 (str "待核对操作（" (count (:staged state)) "/100）")]
         [:p.hint "先按顺序加入全部相关变更，再一次核对；待核对操作尚未改变预览图。"]
         (when (seq (:staged state))
           [:ol (for [[index operation] (map-indexed vector (:staged state))]
                  ^{:key index} [:li [:span (str (action-label (:action operation)) " · " (or (:id operation) (:stream_id operation)
                                                                                      (get-in operation [:junction :id]) (get-in operation [:stream :id]) (get-in operation [:unit :id]) (get-in operation [:port :id]) (:junction_id operation) (:unit_id operation) (:field operation))
                                                    (when (= "change-object-label" (:action operation))
                                                      (str " · " (if (= "name" (:field operation)) "名称" "位号") " → " (or (:value operation) "待定") " · 依据：" (:reason operation)))
                                                    (when (= "change-stream-flow" (:action operation))
                                                      (str " · 新质量流量 " (if (some? (:value operation)) (str (:value operation) " kg/h") "待定")
                                                           " · 依据：" (:reason operation)))
                                                    (when (= "change-drawing-rule" (:action operation))
                                                      (str " · 新设置 " (if (nil? (:value operation)) "未设置" (:value operation)) " · 依据：" (:reason operation)))
                                                    (when (= "change-unit-design-condition" (:action operation))
                                                      (str " · " (condition-label (:field operation)) "：" (or (:value operation) "待定") " · 依据：" (:reason operation)))
                                                    (when (= "change-stream-condition" (:action operation))
                                                      (str " · " (condition-label (:field operation)) "："
                                                           (if (some? (:value operation)) (:value operation) "待定") " · 依据：" (:reason operation))))]
                                 (when (= "change-stream-boundary" (:action operation))
                                   [:details [:summary "查看拟定图外描述"]
                                    [:p (str "依据：" (:reason operation))]
                                    [:pre (if (:value operation) (js/JSON.stringify (clj->js (:value operation)) nil 2) "清除描述")]])
                                 (when (= "add-unit" (:action operation))
                                   [:details [:summary "查看新增设备、端口及来源"]
                                    [:pre (js/JSON.stringify (clj->js (:unit operation)) nil 2)]])
                                 (when (= "add-stream" (:action operation))
                                   [:details [:summary "查看新增物流及来源"]
                                    [:pre (js/JSON.stringify (clj->js (:stream operation)) nil 2)]])
                                 (when (= "change-stream-composition" (:action operation))
                                   [:details [:summary "查看拟定组成和依据"]
                                    [:p (str "依据：" (:reason operation))]
                                    [:pre (if (nil? (:fractions operation)) "待定" (js/JSON.stringify (clj->js (:fractions operation)) nil 2))]])
                                 [:button {:disabled (not ready?) :on-click #(rf/dispatch [:branch/remove-staged index])} "移除"]])])
         [:button {:disabled (or (not ready?) (empty? (:staged state))) :on-click #(rf/dispatch [:branch/submit])} "核对并应用整组预览"]]
        [:details.basis-item [:summary "新增设备"]
         [:p.hint "设备和端口必须来自明确依据；端口位置用于绘图，不推断内部结构或连接。可在本次操作中填写最多四个端口。"]
         [:div.branch-form-grid
          [text-field form :unit-id "设备 ID"] [text-field form :unit-name "设备名称"]
          [text-field form :unit-tag "设备位号（可选）"]
          [choose form :unit-type "设备类型" (map (fn [{:keys [value label]}] [value label]) (filter #(get (:mapping db) (:value %)) (app-state/all-kinds db)))]
          [text-field form :unit-reason "设备及端口依据"]
          (for [index (range 1 5)]
            ^{:key index} [:div.branch-port-row
             [text-field form (keyword (str "unit-port-" index "-id")) (str "设备端口 " index " ID")]
             [choose form (keyword (str "unit-port-" index "-direction")) (str "设备端口 " index " 方向") directions]
             [choose form (keyword (str "unit-port-" index "-side")) (str "设备端口 " index " 位置") [["left" "左"] ["right" "右"] ["top" "上"] ["bottom" "下"]]]])]
         [:button {:disabled (or (not ready?) (not (true? (get-in db [:editor-server-features :branch_unit_edits]))))
                   :on-click #(add-unit! form db)} "将设备加入待核对"]
         (when-not (true? (get-in db [:editor-server-features :branch_unit_edits]))
           [:p.hint "当前服务不支持此操作，请更新并重启服务。"])]
        [:details.basis-item [:summary "增删或修改设备端口"]
         [:p.hint "端口的方向和图面位置需有依据；已连接端口不能直接删除或更改方向。填写已有端口 ID 可修改或删除。"]
         [:div.branch-form-grid
          [choose form :edit-unit-port-unit "端口所属设备" (map (fn [u] [(:id u) (str (:name u) " [" (:id u) "]")]) (:units planning))]
          [text-field form :edit-unit-port-id "设备端口 ID"]
          [choose form :edit-unit-port-direction "设备端口方向" directions]
          [choose form :edit-unit-port-side "设备端口位置" [["left" "左"] ["right" "右"] ["top" "上"] ["bottom" "下"]]]
          [text-field form :edit-unit-port-reason "端口修改依据"]]
         (when-let [unit (first (filter #(= (:id %) (clean form :edit-unit-port-unit)) (:units planning)))]
           [:p.hint (str "已有端口：" (str/join "、" (map #(str (:id %) "（" (:direction %) " / " (or (:side %) "位置待定") "）") (:ports unit))))])
         [:div.form-actions
          (for [[action label] [["add-unit-port" "将新增设备端口加入待核对"] ["change-unit-port" "将修改设备端口加入待核对"] ["remove-unit-port" "将删除设备端口加入待核对"]]]
            ^{:key action} [:button {:disabled (or (not ready?) (not (true? (get-in db [:editor-server-features :branch_unit_ports]))))
                                    :on-click #(change-unit-port! form action)} label])]
         (when-not (true? (get-in db [:editor-server-features :branch_unit_ports]))
           [:p.hint "当前服务不支持此操作，请更新并重启服务。"])]
        [:details.basis-item [:summary "删除设备"]
         [:p.hint "须先明确调整或删除该设备上的全部物流。删除不会改写历史版本，相关图页须重新检查。"]
         [:div.branch-form-grid
          [choose form :remove-unit "待删除设备" (map (fn [u] [(:id u) (str (:name u) " [" (:id u) "]")]) (:units planning))]
          [text-field form :remove-unit-reason "删除依据"]]
         [:button {:disabled (or (not ready?) (not (true? (get-in db [:editor-server-features :branch_unit_removal]))))
                   :on-click #(remove-unit! form)} "将设备删除加入待核对"]
         (when-not (true? (get-in db [:editor-server-features :branch_unit_removal]))
           [:p.hint "当前服务不支持此操作，请更新并重启服务。"])]
        [:details.basis-item [:summary "新增连接点"]
         [:div.branch-form-grid
          [text-field form :junction-id "连接点 ID"] [text-field form :junction-name "连接点名称"] [text-field form :junction-source "来源依据（未知可留空）"]
          (for [[id direction label] [[:p1-id :p1-direction "端口 1"] [:p2-id :p2-direction "端口 2"] [:p3-id :p3-direction "端口 3"]]]
            ^{:key (name id)} [:div.branch-port-row [text-field form id (str label " ID")] [choose form direction (str label " 方向") directions]])]
         [:button {:disabled (not ready?) :on-click #(add-junction! form)} "将连接点加入待核对"]]
        [:details.basis-item [:summary "修改连接点名称"]
         [:div.branch-form-grid [choose form :rename-junction "连接点" junctions]
          [text-field form :rename-name "新名称"] [text-field form :rename-reason "修改依据"]]
         [:button {:disabled (not ready?) :on-click #(rename-junction! form)} "将名称修改加入待核对"]]
        [:details.basis-item [:summary "增删连接点端口"]
         [:div.branch-form-grid [choose form :port-junction "连接点" junctions] [text-field form :port-id "端口 ID"]
          [choose form :port-direction "新增或修改后的方向" directions] [text-field form :port-reason "修改依据"]]
         [:div.form-actions [:button {:disabled (not ready?) :on-click #(add-port! form)} "将新增端口加入待核对"]
          [:button {:disabled (not ready?) :on-click #(change-port-direction! form)} "将端口方向修改加入待核对"]
          [:button {:disabled (not ready?) :on-click #(remove-port! form)} "将删除端口加入待核对"]
          [:button {:disabled (not ready?) :on-click #(remove-junction! form)} "将删除连接点加入待核对"]]]
        [:details.basis-item [:summary "修改设备或物流名称及位号"]
         [:p.hint "需填写修改依据；位号留空表示待定。原值和来源会保留，应用影响须逐页核对。"]
         [:div.branch-form-grid
          [choose form :label-kind "对象类型" [["unit" "设备"] ["stream" "物流"]]]
          [choose form :label-object "对象" (if (= "unit" (clean form :label-kind))
                                                (map (fn [u] [(:id u) (str (:name u) " [" (:id u) "]")]) (:units planning))
                                                streams)]
          [choose form :label-field "修改字段" [["name" "名称"] ["tag" "位号"]]]
          [text-field form :label-value "新名称或位号（位号可留空）"]
          [text-field form :label-reason "修改依据"]]
         [:button {:disabled (or (not ready?) (not (true? (get-in db [:editor-server-features :branch_field_edits]))))
                   :on-click #(change-object-label! form)} "将名称或位号修改加入待核对"]
         (when-not (true? (get-in db [:editor-server-features :branch_field_edits]))
           [:p.hint "当前服务不支持此操作，请更新并重启服务。"])]
        [:details.basis-item [:summary "重连已有物流"]
         [:div.branch-form-grid [choose form :reconnect-stream "物流" streams]
          [choose form :reconnect-side "修改端点" [["from" "来源"] ["to" "去向"]]]
          [choose form :reconnect-target "明确的新端点" (endpoint-options planning (if (= side "from") "out" "in"))]
          [text-field form :reconnect-reason "修改依据"]]
         [:button {:disabled (not ready?) :on-click #(reconnect! form)} "将重连加入待核对"]]
        [:details.basis-item [:summary "新增物流"]
         [:p.hint "温度、绝压和质量流量可选填，填写时各自提供依据；组成保持待定，不从其他物流复制。"]
         [:div.branch-form-grid [text-field form :stream-id "物流 ID"] [text-field form :stream-name "物流名称"]
          [text-field form :stream-tag "物流位号（可选）"]
          [choose form :stream-from "来源" (endpoint-options planning "out")]
          [choose form :stream-to "去向" (endpoint-options planning "in")]
          [text-field form :stream-reason "来源依据"]
          [text-field form :stream-flow "质量流量（kg/h，可留空）"] [text-field form :stream-flow-reason "流量依据（填写流量时必填）"]
          [text-field form :stream-temperature "温度（K，可留空）"] [text-field form :stream-temperature-reason "温度依据（填写温度时必填）"]
          [text-field form :stream-pressure "绝压（Pa，可留空）"] [text-field form :stream-pressure-reason "压力依据（填写绝压时必填）"]]
         [:button {:disabled (not ready?) :on-click #(add-stream! form)} "将物流加入待核对"]]
        [:details.basis-item [:summary "修改图外物料及来源去向"]
         [:p.hint "只可选择具有界外端的物流；全部留空表示清除描述，原值与来源会保留。界外端重新接入设备时，请先清除图外描述；改为界外端时，请先加入重连操作。"]
         [:div.branch-form-grid
          [choose form :boundary-stream "界外物流" (for [stream (:streams planning) :when (or (nil? (:from stream)) (nil? (:to stream)))]
                                                        [(:id stream) (str (:name stream) " [" (:id stream) "]")])]
          [text-field form :boundary-material "图外物料名称（可留空）"]
          [text-field form :boundary-location "来源或去向（可留空）"]
          [choose form :boundary-area "界区（可留空）" [["ISBL" "ISBL"] ["OSBL" "OSBL"]]]
          [text-field form :boundary-reason "修改依据"]]
         [:button {:disabled (or (not ready?) (not (true? (get-in db [:editor-server-features :branch_boundary_edits]))))
                   :on-click #(change-stream-boundary! form planning)} "将图外描述修改加入待核对"]
         (when-not (true? (get-in db [:editor-server-features :branch_boundary_edits]))
           [:p.hint "当前服务不支持此操作，请更新并重启服务。"])]
        [:details.basis-item [:summary "修改物流质量流量"]
         [:p.hint "仅修改已选择物流；留空表示待定，原始值和来源将保留。"]
         [:div.branch-form-grid [choose form :edit-flow-stream "物流" streams]
          [text-field form :edit-flow-value "新质量流量（kg/h，留空为待定）"] [text-field form :edit-flow-reason "流量修改依据"]]
         [:button {:disabled (not ready?) :on-click #(change-stream-flow! form)} "将流量修改加入待核对"]]
        [:details.basis-item [:summary "修改当前图页绘图规则"]
         [:p.hint "规则只作用于当前图页；规则依据留空表示清除。生成版本前须核对跨页影响，规则不代替工程审核。"]
         [:div.branch-form-grid
          [choose form :project-rule-field "绘图规则" (cond-> [["require_equipment_tags" "设备必须填写位号"] ["require_stream_tags" "物流必须填写位号"]
                                                        ["require_port_sides" "端口必须明确方位及偏移"] ["require_connected_ports" "所有端口必须明确连接"]
                                                        ["require_stream_conditions" "物流必须填写工况和组成"] ["require_verified_balance" "要求可检查质量平衡"]]
                                                 (true? (get-in db [:editor-server-features :equipment_design_rule]))
                                                 (conj ["require_equipment_design_conditions" "所有设备须填写设计温度、设计绝压及依据"]))]
          [choose form :project-rule-state "规则设置" [["true" "启用"] ["false" "关闭"] ["unset" "清除设置"]]]
          [text-field form :project-rule-basis "图页规则依据（留空可清除）"]
          [text-field form :project-rule-reason "修改依据"]]
         [:div.form-actions
          [:button {:disabled (or (not ready?) (not (true? (get-in db [:editor-server-features :branch_drawing_rules]))))
                    :on-click #(change-drawing-rule! form false)} "将绘图规则加入待核对"]
          [:button {:disabled (or (not ready?) (not (true? (get-in db [:editor-server-features :branch_drawing_rules]))))
                    :on-click #(change-drawing-rule! form true)} "将规则依据加入待核对"]]
         (when-not (true? (get-in db [:editor-server-features :branch_drawing_rules]))
           [:p.hint "当前服务不支持此操作，请更新并重启服务。"])]
        [:details.basis-item [:summary "修改设备设计条件"]
         [:p.hint "由用户明确填写设计值和依据，不从物流操作温压推断；留空表示待定，旧版本保留原值。"]
         [:div.branch-form-grid
          [choose form :design-unit "设计条件所属设备" (map (fn [u] [(:id u) (str (:name u) " [" (:id u) "]")]) (:units planning))]
          [choose form :design-field "设计条件字段" [["temperature_k" "设计温度（K）"] ["pressure_pa_abs" "设计绝压（Pa）"]]]
          [text-field form :design-value "设计值（留空为待定）"] [text-field form :design-reason "设计条件依据"]]
         [:button {:disabled (or (not ready?) (not (true? (get-in db [:editor-server-features :branch_unit_design]))))
                   :on-click #(change-unit-design! form)} "将设计条件加入待核对"]
         (when-not (true? (get-in db [:editor-server-features :branch_unit_design]))
           [:p.hint "当前服务不支持此操作，请更新并重启服务。"])]
        [:details.basis-item [:summary "修改物流温度或绝压"]
         [:p.hint "温度使用 K，压力使用 Pa 绝压；留空表示待定，原始值和来源将保留。"]
         [:div.branch-form-grid [choose form :condition-stream "物流" streams]
          [choose form :condition-field "工况字段" [["temperature_k" "温度（K）"] ["pressure_pa_abs" "绝压（Pa）"]]]
          [text-field form :condition-value "新值（对应字段单位，留空为待定）"] [text-field form :condition-reason "工况修改依据"]]
         [:button {:disabled (not ready?) :on-click #(change-stream-condition! form)} "将工况修改加入待核对"]]
        [composition-editor form state ready? streams]
        [:details.basis-item [:summary "调整物流标注"]
         [:p.hint "沿线位置为 0 到 1；正负偏移表示沿物流法线方向的图面距离。"]
         [:div.branch-form-grid [choose form :label-stream "物流" streams]
          [text-field form :label-distance "沿线位置（0 到 1）"] [text-field form :label-offset "法向偏移（-1000 到 1000）"]]
         [:button {:disabled (not ready?) :on-click #(set-label! form)} "调整标注位置"]]
        [:details.basis-item [:summary "删除物流"]
         [:p.hint "仅从当前草稿删除所选物流；生成新版本前需核对共享图页及工艺影响。"]
         [:div.branch-form-grid [choose form :remove-stream "物流" streams] [text-field form :remove-stream-reason "删除依据"]]
         [:button {:disabled (not ready?) :on-click #(remove-stream! form)} "将物流删除加入待核对"]]
        (when (seq (:changes state))
          [:details.basis-item [:summary (str "本次预览操作（" (count (:changes state)) "）")]
           [:ol (for [[i change] (map-indexed vector (:changes state))]
                  ^{:key i} [:li [:span (str (action-label (:action change)) " · " (:id change)
                                             (when (= "change-object-label" (:action change))
                                               (str " · " (if (= "name" (:field change)) "名称" "位号") "："
                                                    (or (:before change) "待定") " → " (or (:after change) "待定")))
                                             (when (= "change-stream-flow" (:action change))
                                               (str " · " (if (some? (:before change)) (str (:before change) " kg/h") "待定")
                                                    " → " (if (some? (:after change)) (str (:after change) " kg/h") "待定")))
                                             (when (= "change-stream-condition" (:action change))
                                               (str " · " (condition-label (:field change)) "："
                                                    (if (some? (:before change)) (:before change) "待定") " → "
                                                    (if (some? (:after change)) (:after change) "待定")))
                                             (when (:reason change) (str " · " (:reason change))))]
                             (when (= "change-drawing-rule" (:action change))
                               [:details [:summary "查看绘图规则前后值"]
                                [:p (str "修改前：" (if (nil? (:before change)) "未设置" (:before change)))]
                                [:p (str "修改后：" (if (nil? (:after change)) "未设置" (:after change)))]])
                             (when (= "change-unit-design-condition" (:action change))
                               [:details [:summary "查看设计条件前后值及来源"]
                                [:p "修改前"] [:pre (if (:before change) (js/JSON.stringify (clj->js (:before change)) nil 2) "待定")]
                                [:p "修改后"] [:pre (if (:after change) (js/JSON.stringify (clj->js (:after change)) nil 2) "待定")]])
                             (when (= "change-stream-boundary" (:action change))
                               [:details [:summary "查看图外描述前后值"]
                                [:p "修改前"] [:pre (if (:before change) (js/JSON.stringify (clj->js (:before change)) nil 2) "待定")]
                                [:p "修改后"] [:pre (if (:after change) (js/JSON.stringify (clj->js (:after change)) nil 2) "待定")]])
                             (when (= "change-stream-composition" (:action change))
                               [:details [:summary "查看组成前后值"]
                                [:p "修改前"] [:pre (if (nil? (:before change)) "待定" (js/JSON.stringify (clj->js (:before change)) nil 2))]
                                [:p "修改后"] [:pre (if (nil? (:after change)) "待定" (js/JSON.stringify (clj->js (:after change)) nil 2))]])])]])])]))
