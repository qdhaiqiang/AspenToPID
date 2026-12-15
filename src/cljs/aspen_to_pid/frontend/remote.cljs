(ns aspen-to-pid.frontend.remote
  "通过服务端版本接口保存和恢复图纸与图例。"
  (:require ["./initial-source-save.js" :as initial-source-save]
            [aspen-to-pid.frontend.sheet-book :as book]
            [aspen-to-pid.frontend.pid-drag :as drag]
            [clojure.string :as str]
            [re-frame.core :as rf] [re-frame.db :as rdb]))

(defn drawing-snapshot
  "从当前状态提取可持久保存的完整图纸快照。"
  [db]
  (cond-> (book/content db)
    (:drawing_book db) (assoc :drawing_book (book/sync-active db))))

(defn saved-view? [snapshot saved]
  (or (= snapshot saved)
      (let [id (get-in snapshot [:drawing_book :active_id])
            book (:drawing_book saved)
            sheet (some #(when (= id (:id %)) %) (:sheets book))]
        (and sheet (= snapshot (assoc (:snapshot sheet) :drawing_book (assoc book :active_id id)))))))

(defn- branch-drawing? [snapshot]
  (boolean (some #(= "0.3.0" (:schema_version %))
                 (cons (:case snapshot) (map #(get-in % [:snapshot :case]) (get-in snapshot [:drawing_book :sheets]))))))

(defn library-snapshot
  "从当前状态提取图例定义和类型映射。"
  [db]
  (-> (select-keys db [:symbols :mapping :equipment_types]) (update :equipment_types #(or % []))))

(defn platform-snapshot [db]
  (if (:drawing-library db) (library-snapshot db) (or (:platform-library db) (library-snapshot db))))

(defn- string-keys
  "将 JSON 转换产生的关键字键还原为字符串。"
  [value]
  (into {} (map (fn [[key item]] [(name key) item]) value)))

(defn- normalize-content
  "还原单页快照中由 JSON 转换产生的动态标识。"
  [snapshot]
  (cond-> (-> snapshot (update :equipment_types #(or % [])) (update :annotations #(or % [])))
    (:case snapshot) (update :input_source identity)
    (:case snapshot) (assoc :pid (:pid snapshot) :edit_journal (or (:edit_journal snapshot) []))
    (:case snapshot) (update :label_offsets #(if (map? %) (string-keys %) {}))
    (:mapping snapshot) (update :mapping string-keys)
    (:positions snapshot) (update :positions string-keys)
    (:routes snapshot) (update :routes string-keys)
    (:pid_routes snapshot) (update :pid_routes string-keys)))

(defn normalize-snapshot
  "兼容历史单图，以及包含独立图页快照的图册。"
  [snapshot]
  (cond-> (normalize-content snapshot)
    (:drawing_book snapshot) (update-in [:drawing_book :sheets]
                                       #(mapv (fn [sheet] (update sheet :snapshot normalize-content)) %))))

(defn- emit-response!
  "根据 HTTP 状态向 re-frame 发送成功或失败事件。"
  [spec response data]
  (let [event (if (.-ok response) (:success spec) (:failure spec))
        payload (if (.-ok response) data (assoc data :http-status (.-status response)))]
    (rf/dispatch (conj event payload))))

(rf/reg-fx :http
           (fn [{:keys [url method body source-bytes] :as spec}]
             (try
               (let [session (get-in @rdb/app-db [:session :id])
                     current? (fn [] (or (= session (get-in @rdb/app-db [:session :id]))
                                         (contains? #{:proposal/config-loaded :editor/capabilities-loaded :remote/library-loaded
                                                      :remote/library-history-loaded :session/listed} (first (:success spec)))
                                         (= url "/api/health") (= url "/api/ai/status")))
                     options (if source-bytes
                               (let [encoded (initial-source-save/encodeInitialSourceSave (clj->js body) source-bytes)]
                                 #js {:method (or method "GET") :headers (.-headers encoded) :body (.-body encoded)})
                               (clj->js (cond-> {:method (or method "GET")}
                                          body (assoc :headers {"Content-Type" "application/json"}
                                                      :body (js/JSON.stringify (clj->js body))))))]
                 (-> (js/fetch url options)
                     (.then (fn [response]
                              (-> (.json response)
                                  (.then (fn [data] (when (current?) (emit-response! spec response (js->clj data :keywordize-keys true))))))))
                     (.catch (fn [_] (when (current?) (rf/dispatch (conj (:failure spec) {:error {:message (if source-bytes "连接中断，首次保存结果不确定；可重试相同内容或先检查图纸列表。" "无法连接服务端")}})))))))
               (catch :default error
                 (rf/dispatch (conj (:failure spec) {:error {:message (.-message error)}}))))))

(defn- matching-input-pages [snapshot source]
  (let [same-source? #(= (select-keys % [:sha256 :format :size_bytes])
                         (select-keys source [:sha256 :format :size_bytes]))]
    (if-let [book (:drawing_book snapshot)]
      (->> (:sheets book) (filter #(same-source? (get-in % [:snapshot :input_source]))) (mapv :id))
      (if (same-source? (:input_source snapshot)) ["legacy"] []))))

(rf/reg-event-fx :remote/init
  (fn [_ _] {:dispatch-n [[:remote/load-drawings] [:remote/load-library false]]}))
(rf/reg-event-db :remote/request-confirm
  (fn [db [_ message action]] (assoc-in db [:remote :pending-confirmation] {:message message :action action})))
(rf/reg-event-db :remote/cancel-action
  (fn [db _] (assoc-in db [:remote :pending-confirmation] nil)))
(rf/reg-event-fx :remote/confirm-action
  (fn [{:keys [db]} _]
    (let [action (get-in db [:remote :pending-confirmation :action])]
      (cond-> {:db (assoc-in db [:remote :pending-confirmation] nil)}
        action (assoc :dispatch action)))))
(rf/reg-event-db :remote/name
  (fn [db [_ value]] (assoc-in db [:remote :drawing-name] value)))
(rf/reg-event-db :remote/editor
  (fn [db [_ value]] (assoc-in db [:remote :editor] value)))
(rf/reg-event-db :remote/reason
  (fn [db [_ value]] (assoc-in db [:remote :reason] value)))

(rf/reg-event-db :remote/new-drawing
  (fn [db _]
    (cond-> (update db :remote merge {:drawing-open-seq (inc (get-in db [:remote :drawing-open-seq] 0))
                                     :drawing-id nil :drawing-base nil :drawing-head nil
                                     :drawing-versions [] :drawing-history-token nil :drawing-history-loading? false :drawing-history-error nil
                                     :drawing-saved nil :drawing-shared nil :review-record nil
                                     :drawing-conflict? false :drawing-message "新图纸尚未保存"})
      (and (:recovery-source db) (get-in db [:recovery-source :bytes]))
      (assoc :pending-input (-> (:recovery-source db) (dissoc :base) (assoc :id (str (random-uuid)))) :recovery-source nil)
      (and (:recovery-source db) (nil? (get-in db [:recovery-source :bytes])))
      (assoc :recovery-source {:id (str (random-uuid)) :base nil :source nil :bytes nil}))))

(rf/reg-event-fx :remote/load-drawings
  (fn [{:keys [db]} _]
    (let [token (str (random-uuid))]
      {:db (-> db (assoc-in [:remote :drawing-list-token] token)
               (assoc-in [:remote :drawing-list-loading?] true)
               (assoc-in [:remote :drawing-list-error] nil))
       :http {:url (if-let [session (get-in db [:session :id])] (str "/api/sessions/" session "/drawings") "/api/assets/drawing") :success [:remote/drawings-loaded token]
              :failure [:remote/drawing-list-failed token]}})))
(rf/reg-event-db :remote/drawing-list-failed
  (fn [db [_ token data]]
    (if (= token (get-in db [:remote :drawing-list-token]))
      (-> db (assoc-in [:remote :drawing-list-loading?] false)
          (assoc-in [:remote :drawing-list-error] (get-in data [:error :message] "图纸列表加载失败")))
      db)))
(rf/reg-event-db :remote/drawings-loaded
  (fn [db [_ token data]]
    (if (= token (get-in db [:remote :drawing-list-token]))
      (-> db (assoc-in [:remote :drawings] (:items data))
          (assoc-in [:remote :drawing-list-loading?] false)
          (assoc-in [:remote :drawing-list-error] nil))
      db)))
(rf/reg-event-fx :remote/drawing-failed
  (fn [{:keys [db]} [_ data]]
    (let [conflict? (= 409 (:http-status data))]
      (cond-> {:db (-> db (assoc-in [:remote :drawing-busy?] false)
                       (assoc-in [:remote :drawing-conflict?] conflict?)
                       (assoc-in [:remote :drawing-message]
                         (if conflict? (if (get-in db [:remote :drawing-id]) "服务器版本已变化，当前草稿仍在；请另存草稿或检查历史版本。"
                                           (get-in data [:error :message] "首次保存存在冲突，请检查图纸列表。"))
                             (get-in data [:error :message] "操作失败"))))}
        (and conflict? (get-in db [:remote :drawing-id]))
        (assoc :dispatch-n [[:remote/load-drawings] [:remote/drawing-history]])))))

(rf/reg-event-fx :remote/drawing-history
  (fn [{:keys [db]} _]
    (let [id (get-in db [:remote :drawing-id]) token (str (random-uuid))]
      (when id {:db (-> db (assoc-in [:remote :drawing-history-token] token)
                        (assoc-in [:remote :drawing-history-loading?] true)
                        (assoc-in [:remote :drawing-history-error] nil))
                :http {:url (str "/api/assets/drawing/" id "/versions")
                       :success [:remote/drawing-history-loaded id token]
                       :failure [:remote/drawing-history-failed id token]}}))))
(rf/reg-event-db :remote/drawing-history-loaded
  (fn [db [_ id token data]]
    (if (and (= id (get-in db [:remote :drawing-id])) (= token (get-in db [:remote :drawing-history-token])))
      (-> db (assoc-in [:remote :drawing-versions] (:items data))
          (assoc-in [:remote :drawing-head] (:version (first (:items data))))
          (assoc-in [:remote :drawing-history-loading?] false)
          (assoc-in [:remote :drawing-history-error] nil)) db)))
(rf/reg-event-db :remote/drawing-history-failed
  (fn [db [_ id token error]]
    (if (and (= id (get-in db [:remote :drawing-id])) (= token (get-in db [:remote :drawing-history-token])))
      (-> db (assoc-in [:remote :drawing-history-loading?] false)
          (assoc-in [:remote :drawing-history-error] (get-in error [:error :message] "版本历史加载失败"))) db)))

(rf/reg-event-fx :remote/save-drawing
  (fn [{:keys [db]} _]
    (let [{:keys [drawing-id drawing-base drawing-name drawing-busy?]} (:remote db)
          snapshot (drawing-snapshot db) name (str/trim (or drawing-name ""))
          pending (when-not drawing-id (:pending-input db))
          pages (when pending (matching-input-pages snapshot (:source pending)))]
      (cond
        drawing-busy? {}
        (:input-loading? db) {:db (assoc-in db [:remote :drawing-message] "请等待流程加载完成后再保存。")}
        (nil? (:case db)) {:db (assoc-in db [:remote :drawing-message] "请先加载工艺数据")}
        (not (drag/editable-version? db)) {:db (assoc-in db [:remote :drawing-message] "当前查看历史版本；请先恢复为最新版本后再保存。")}
        (and (nil? drawing-id) (= :pending (get-in db [:book-import-grouping :state])))
        {:db (assoc-in db [:remote :drawing-message] "请先核对导入分组并选择保留或作为独立图页。")}
        (and (some #(some :equipment_anchor (get-in % [:pid :items]))
                   (cons snapshot (map :snapshot (get-in snapshot [:drawing_book :sheets]))))
             (not (true? (get-in db [:editor-server-features :equipment_control_anchor]))))
        {:db (assoc-in db [:remote :drawing-message] "当前服务不支持设备仪表测点，请更新并重启服务。")}
        (and (some #(some :direction (get-in % [:pid :utilities]))
                   (cons snapshot (map :snapshot (get-in snapshot [:drawing_book :sheets]))))
             (not (true? (get-in db [:editor-server-features :pid_utility_pipes]))))
        {:db (assoc-in db [:remote :drawing-message] "当前服务不支持公用工程候选管线，请更新并重启服务。")}
        (and (some #(some (fn [item] (str/starts-with? (or (:stream_id item) "") "utility:")) (get-in % [:pid :items]))
                   (cons snapshot (map :snapshot (get-in snapshot [:drawing_book :sheets]))))
             (not (true? (get-in db [:editor-server-features :pid_utility_controls]))))
        {:db (assoc-in db [:remote :drawing-message] "当前服务不支持公用工程阀门与控制关系，请更新并重启服务。")}
        (and (some #(some (fn [utility] (= "relief" (:kind utility))) (get-in % [:pid :utilities]))
                   (cons snapshot (map :snapshot (get-in snapshot [:drawing_book :sheets]))))
             (not (true? (get-in db [:editor-server-features :pid_relief_candidates]))))
        {:db (assoc-in db [:remote :drawing-message] "当前服务不支持泄放候选，请更新并重启服务。")}
        (and (some :pfd_anchor (get-in db [:pid :items])) (not (true? (get-in db [:editor-server-features :pfd_control_objects]))))
        {:db (assoc-in db [:remote :drawing-message] "当前服务不支持保存管线绑定对象，请更新并重启服务。")}
        (and (some #(seq (get-in % [:drawing_rules :unit_symbols]))
                   (cons (:case snapshot) (map #(get-in % [:snapshot :case]) (get-in snapshot [:drawing_book :sheets]))))
             (not (true? (get-in db [:editor-server-features :unit_symbol_binding]))))
        {:db (assoc-in db [:remote :drawing-message] "当前服务不支持设备专属图例绑定，请更新并重启服务。")}
        (str/blank? name) {:db (assoc-in db [:remote :drawing-message] "请填写图纸名称")}
        (and pending (empty? pages)) {:db (assoc-in db [:remote :drawing-message] "无法将首次输入文件关联到当前图页，请重新导入后保存。")}
        :else {:db (-> db (assoc-in [:remote :drawing-busy?] true)
                        (assoc-in [:remote :drawing-message] "正在保存…"))
               :http {:url (if drawing-id (if (branch-drawing? snapshot)
                                                  (str "/api/drawings/" drawing-id "/experimental-branch-geometry")
                                                  (str "/api/assets/drawing/" drawing-id "/versions")) (if (branch-drawing? snapshot) "/api/assets/drawing?branch_model=1" "/api/assets/drawing"))
                      :method "POST"
                      :body (merge {:editor (get-in db [:remote :editor] "") :message (get-in db [:remote :reason] "")}
                                   (if drawing-id {:expected_version drawing-base :snapshot snapshot}
                                       (cond-> {:name name :snapshot snapshot}
                                         (get-in db [:session :id]) (assoc :session_id (get-in db [:session :id]))
                                         (= :shared (get-in db [:book-import-grouping :state]))
                                         (assoc :shared_assignments (get-in db [:book-import-grouping :assignments]))
                                         pending (assoc :input_source_pages pages :client_drawing_id (:id pending)))))
                      :source-bytes (:bytes pending)
                      :success [:remote/drawing-saved (boolean pending)] :failure [:remote/drawing-failed]}}))))

(rf/reg-event-fx :remote/drawing-saved
  (fn [{:keys [db]} [_ archived? result]]
    (let [saved (normalize-snapshot (:snapshot result))
          unchanged? (= saved (drawing-snapshot db))
          remote (merge (:remote db) {:drawing-id (:id result) :drawing-name (:name result)
                                      :drawing-history-token nil :drawing-history-loading? false :drawing-history-error nil
                                      :drawing-base (:version result) :drawing-head (:head_version result)
                                      :drawing-saved saved :drawing-shared (:shared_model result) :drawing-busy? false :drawing-conflict? false
                                      :drawing-message (if unchanged? (if archived? "图纸版本及首次输入文件已保存" "图纸版本已保存") "已保存，画布又发生变化，请再次保存")})]
      {:db (cond-> (assoc db :remote remote)
             archived? (assoc :pending-input nil)
             unchanged? (assoc :book-import-grouping nil)
             (and unchanged? (:pid db)) (assoc-in [:pid-ui :message] "P&ID 草稿和审核状态已保存到图纸版本。"))
       :dispatch-n (cond-> [[:remote/load-drawings] [:remote/drawing-history]]
                     (:pending-t101-overlay db) (conj [:t101-overlay/auto-archive (:id result) (:version result) saved]))})))

(rf/reg-event-fx :remote/open-drawing
  (fn [{:keys [db]} [_ id version]]
    {:db (assoc-in db [:remote :drawing-busy?] true)
     :http {:url (str "/api/assets/drawing/" id (when version (str "/versions/" version)) "?branch_model=1")
            :success [:remote/drawing-opened (drawing-snapshot db)] :failure [:remote/drawing-failed]}}))

(defn- apply-drawing
  "将服务器图纸快照加载到当前工作区，不覆盖图例库版本。"
  [db result]
  (let [snapshot (normalize-snapshot (:snapshot result))
        remote (merge (:remote db) {:drawing-open-seq (inc (get-in db [:remote :drawing-open-seq] 0))
                                    :drawing-id (:id result) :drawing-name (:name result)
                                    :drawing-versions (if (= (:id result) (get-in db [:remote :drawing-id]))
                                                        (get-in db [:remote :drawing-versions]) [])
                                    :drawing-history-token nil :drawing-history-loading? false :drawing-history-error nil
                                    :drawing-base (:version result) :drawing-head (:head_version result)
                                    :drawing-saved snapshot :drawing-shared (:shared_model result) :drawing-busy? false :review-record nil :drawing-conflict? false
                                    :drawing-message (if (= (:version result) (:head_version result))
                                                       "已加载服务器版本" "正在查看历史版本；保存前请恢复为新版本")})]
    (-> db (assoc :pid_routes nil) (merge snapshot) (assoc :drawing_book (:drawing_book snapshot) :pending-input nil :recovery-source nil :pending-t101-overlay nil :t101-overlay-archive nil :remote remote :book-import-grouping nil :book-message nil :pid-ui {} :port-drafts {} :selected "" :selected-element nil :label-draft "" :error nil)
        (update :generation inc))))

(rf/reg-event-fx :remote/drawing-opened
  (fn [{:keys [db]} [_ before result]]
    (if (= before (drawing-snapshot db))
      (let [opened (apply-drawing db result)]
        ;; A newly opened session starts on the drawing workspace. Mount the
        ;; saved P&ID before export, even if the picker already has that value.
        (cond-> {:db opened :dispatch-n [[:remote/load-drawings] [:remote/drawing-history]]}
          (and (:session db) (nil? (:case db)) (= "pid" (:kind (book/current-sheet opened))))
          (assoc :workspace/activate :pid)))
      {:db (-> db (assoc-in [:remote :drawing-busy?] false)
               (assoc-in [:remote :drawing-message] "服务器操作已完成，但画布期间发生变化；未覆盖当前画布，请重新打开"))
       :dispatch-n [[:remote/load-drawings] [:remote/drawing-history]]})))

(rf/reg-event-fx :remote/restore-drawing
  (fn [{:keys [db]} [_ version]]
    (let [{:keys [drawing-id drawing-head]} (:remote db)]
      {:db (assoc-in db [:remote :drawing-busy?] true)
       :http {:url (str "/api/assets/drawing/" drawing-id "/restore?branch_model=1") :method "POST"
              :body {:expected_version drawing-head :source_version version
                     :editor (get-in db [:remote :editor] "") :message (get-in db [:remote :reason] "")}
              :success [:remote/drawing-opened (drawing-snapshot db)] :failure [:remote/drawing-failed]}})))

(rf/reg-event-fx :remote/load-library
  (fn [{:keys [db]} [_ force?]]
    {:db (assoc-in db [:remote :library-busy?] true)
     :http {:url "/api/assets/library/default" :success [:remote/library-loaded force? (platform-snapshot db)]
            :failure [:remote/library-failed]}}))
(rf/reg-event-db :remote/library-failed
  (fn [db [_ data]]
    (-> db (assoc-in [:remote :library-busy?] false)
        (assoc-in [:remote :library-message]
                  (if (= 404 (:http-status data)) "服务器尚无图例版本，当前为本地草稿"
                      (get-in data [:error :message] "图例服务不可用"))))))

(rf/reg-event-fx :remote/library-loaded
  (fn [{:keys [db]} [_ force? before result]]
    (let [saved (library-snapshot (normalize-snapshot (:snapshot result)))
          local (platform-snapshot db)
          conflict? (or (not= before local)
                        (and (:local-library? db) (not= local saved) (not force?)))
          remote (merge (:remote db) {:library-base (:version result) :library-head (:head_version result)
                                      :library-saved saved :library-busy? false :library-conflict? conflict?
                                      :library-message (if conflict? "检测到不同的本地图例草稿，请选择保留本地或使用服务器版本" "已加载服务器图例")})
          next-db (cond-> (assoc db :remote remote) (not conflict?) (merge saved))]
      (cond-> {:db next-db :dispatch [:remote/library-history]}
        (not conflict?) (assoc :write-library saved)))))

(rf/reg-event-fx :remote/library-history
  (fn [_ _] {:http {:url "/api/assets/library/default/versions" :success [:remote/library-history-loaded]
                    :failure [:remote/library-history-failed]}}))
(rf/reg-event-db :remote/library-history-failed
  (fn [db [_ data]] (assoc-in db [:remote :library-message] (get-in data [:error :message] "图例历史加载失败"))))
(rf/reg-event-db :remote/library-history-loaded
  (fn [db [_ data]]
    (-> db (assoc-in [:remote :library-versions] (:items data))
        (assoc-in [:remote :library-head] (:version (first (:items data)))))))

(rf/reg-event-fx :remote/save-library
  (fn [{:keys [db]} [_ accept-local?]]
    (let [{:keys [library-base library-conflict? library-busy?]} (:remote db)
          snapshot (platform-snapshot db)]
      (cond
        library-busy? {}
        (and library-conflict? (not accept-local?))
        {:db (assoc-in db [:remote :library-message] "请先选择保留本地草稿或使用服务器版本")}
        :else {:db (-> db (assoc-in [:remote :library-busy?] true)
                        (assoc-in [:remote :library-message] "正在保存图例…"))
               :http {:url (if library-base "/api/assets/library/default/versions" "/api/assets/library")
                      :method "POST"
                      :body (if library-base {:expected_version library-base :snapshot snapshot}
                                {:name "默认图例库" :snapshot snapshot})
                      :success [:remote/library-saved] :failure [:remote/library-failed]}}))))

(rf/reg-event-fx :remote/library-saved
  (fn [{:keys [db]} [_ result]]
    (let [saved (library-snapshot (normalize-snapshot (:snapshot result)))
          same? (= saved (platform-snapshot db))
          remote (merge (:remote db) {:library-base (:version result) :library-head (:head_version result)
                                      :library-saved saved :library-conflict? false :library-busy? false
                                      :library-message (if same? "图例版本已保存" "已保存，当前图例又发生变化")})]
      {:db (assoc db :remote remote) :dispatch [:remote/library-history]})))

(rf/reg-event-fx :remote/restore-library
  (fn [{:keys [db]} [_ version]]
    {:db (assoc-in db [:remote :library-busy?] true)
     :http {:url "/api/assets/library/default/restore" :method "POST"
            :body {:expected_version (get-in db [:remote :library-head]) :source_version version}
            :success [:remote/library-restored (platform-snapshot db)] :failure [:remote/library-failed]}}))

(rf/reg-event-fx :remote/library-restored
  (fn [{:keys [db]} [_ before result]]
    (let [saved (library-snapshot (normalize-snapshot (:snapshot result)))
          unchanged? (= before (platform-snapshot db))
          next-db (cond-> db unchanged? (merge saved))]
      (cond-> {:db (update next-db :remote merge {:library-base (:version result) :library-head (:head_version result)
                                                  :library-saved saved :library-conflict? false :library-busy? false
                                                  :library-message (if unchanged? "已恢复为新的图例版本" "恢复已提交，当前草稿又发生变化")})
               :dispatch [:remote/library-history]}
        unchanged? (assoc :write-library saved)))))

(rf/reg-event-fx :remote/load-dxf-review
  (fn [_ [_ id version]]
    {:http {:url (str "/api/dxf/reviews/" id "/" version)
            :success [:remote/dxf-review-loaded] :failure [:remote/dxf-review-failed]}}))
(rf/reg-event-db :remote/dxf-review-loaded
  (fn [db [_ data]] (if (= (:drawing_id data) (get-in db [:remote :drawing-id]))
                       (assoc-in db [:remote :review-record] data) db)))
(rf/reg-event-db :remote/dxf-review-failed
  (fn [db [_ data]]
    (assoc-in db [:remote :drawing-message] (get-in data [:error :message] "DXF 审核记录加载失败"))))
(rf/reg-event-db :remote/close-dxf-review
  (fn [db _] (assoc-in db [:remote :review-record] nil)))
