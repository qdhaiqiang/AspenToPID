(ns aspen-to-pid.frontend.sheet-book
  "图册页、当前画布快照与项目信息；图纸内容由现有模型提供。"
  (:require [aspen-to-pid.frontend.session-log :as session-log]
            [aspen-to-pid.pid-copy :as pid-copy] [re-frame.core :as rf] ["./book-file.js" :as book-file]))

(def snapshot-keys [:case :input_source :positions :routes :pid_routes :symbols :mapping :equipment_types :pid :label_offsets :annotations :edit_journal])

(defn content
  "提取单页内容；图册不嵌套进页面快照。"
  [db]
  (-> (select-keys (merge db (:drawing-library db)) snapshot-keys)
      (update :positions #(or % {})) (update :routes #(or % {})) (update :pid_routes identity) (update :equipment_types #(or % []))
      (update :label_offsets #(or % {})) (update :annotations #(or % [])) (update :edit_journal #(or % [])) (update :pid identity) (update :input_source identity)
      (cond-> (nil? (:pid_routes db)) (dissoc :pid_routes))))

(defn new-book
  "按当前模型建立一张 PFD 图页，未提供的信息留空。"
  [db]
  {:schema_version "1.0.0" :active_id "sheet-1"
   :project {:company "" :project_name "" :project_number "" :client "" :discipline ""}
   :sheets [{:id "sheet-1" :kind "pfd" :title (or (get-in db [:case :title]) "")
             :drawing_number "" :revision "" :scale "" :date "" :drawn_by "" :checked_by "" :approved_by ""
             :description "" :snapshot (content db)}]})

(defn sync-active
  "把正在编辑的画布内容归档到当前图页，不修改其他页。"
  [db]
  (when-let [book (:drawing_book db)]
    (let [id (:active_id book) current (content db)]
      (update book :sheets #(mapv (fn [sheet] (if (= id (:id sheet)) (assoc sheet :snapshot current) sheet)) %)))))

(defn current-sheet [db]
  (let [book (:drawing_book db)]
    (first (filter #(= (:id %) (:active_id book)) (:sheets book)))))

(defn- string-keys [value]
  (into {} (map (fn [[key item]] [(name key) item]) value)))

(defn normalize-content [snapshot]
  (cond-> (-> snapshot (update :equipment_types #(or % [])) (update :annotations #(or % [])) (update :input_source identity))
    (:case snapshot) (assoc :pid (:pid snapshot) :edit_journal (or (:edit_journal snapshot) []))
    (:case snapshot) (update :label_offsets #(if (map? %) (string-keys %) {}))
    (:mapping snapshot) (update :mapping string-keys)
    (:positions snapshot) (update :positions string-keys)
    (:routes snapshot) (update :routes string-keys)
    (:pid_routes snapshot) (update :pid_routes string-keys)))

(defn normalize-book [book]
  (update book :sheets #(mapv (fn [sheet] (update sheet :snapshot normalize-content)) %)))

(defn- load-sheet [db book id]
  (if-let [sheet (first (filter #(= id (:id %)) (:sheets book)))]
    (-> db (assoc :pid_routes nil) (merge (:snapshot sheet)) (assoc :drawing_book (assoc book :active_id id)
                                              :selected "" :selected-element nil :label-draft "" :pid-ui {} :port-drafts {})
        (update :generation (fnil inc 0)) (update :pid-ui-revision (fnil inc 0)))
    db))

(defn- import-context [db]
  {:content (content db) :book (sync-active db) :generation (:generation db)
   :drawing-id (get-in db [:remote :drawing-id]) :drawing-base (get-in db [:remote :drawing-base])
   :grouping (:book-import-grouping db)})

(rf/reg-fx :book/import-file
  (fn [{:keys [file token]}]
    (-> (book-file/validateBookFile file)
        (.then (fn [data] (rf/dispatch [:book/imported token (js->clj data :keywordize-keys true)])))
        (.catch (fn [error] (rf/dispatch [:book/import-failed token (or (.-message error) "图册读取或校验失败。")]))))))

(rf/reg-event-fx :book/import
  (fn [{:keys [db]} [_ file]]
    (if (get-in db [:remote :drawing-busy?])
      {:db (assoc db :book-message "请等待图纸保存完成后再导入。")}
      (let [token (str (random-uuid))]
        {:db (assoc db :book-import-request {:token token :context (import-context db)}
                    :book-message "正在读取并校验图册…")
         :book/import-file {:file file :token token}}))))

(rf/reg-event-db :book/message
  (fn [db [_ message]] (assoc db :book-message message)))

(rf/reg-event-db :book/import-failed
  (fn [db [_ token message]]
    (if (= token (get-in db [:book-import-request :token]))
      (assoc db :book-import-request nil :book-message message :error message)
      db)))

(rf/reg-event-db :book/imported
  (fn [db [_ token imported]]
    (let [request (:book-import-request db)]
      (cond
        (not= token (:token request)) db
        (or (get-in db [:remote :drawing-busy?]) (not= (:context request) (import-context db)))
        (assoc db :book-import-request nil :book-message "校验期间图纸已变化，未覆盖当前内容；请重新导入。"
               :error "校验期间图纸已变化，未覆盖当前内容；请重新导入。")
        :else
        (let [book (normalize-book (:book imported))
              bindings (when-let [models (:page_models imported)]
                         (into {} (map (fn [[id model-id]] [(name id) model-id]) models)))
              clean (update (assoc db :error nil :pending-input nil :recovery-source nil
                                   :recovery-error nil :recovery-message nil
                                   :pending-t101-overlay nil :t101-overlay-archive nil
                                   :t101-overlay-plan nil :t101-overlay-token nil :t101-overlay-message nil)
                            :remote merge {:drawing-id nil :drawing-base nil :drawing-head nil :drawing-versions []
                                              :drawing-saved nil :drawing-shared nil :drawing-name "导入图册" :drawing-message "图册已导入，尚未保存为服务端版本"})]
          (assoc (load-sheet clean book (:active_id book))
                 :book-import-request nil
                 :book-import-grouping (when bindings {:state :pending :assignments bindings})
                 :book-message (if bindings "已导入共享分组，请核对并选择导入方式。图册不含原始文件附件和版本历史，保存后请重新归档并复核。"
                                   "已导入图册；保存后创建新图纸。图册不含原始文件附件和版本历史，请重新归档原文件并复核。")))))))

(rf/reg-event-db :book/import-grouping-choice
  (fn [db [_ choice]]
    (if (and (contains? #{:shared :independent} choice) (:book-import-grouping db)
             (not (get-in db [:remote :drawing-busy?])))
      (-> db (assoc-in [:book-import-grouping :state] choice)
          (assoc :book-message (if (= choice :shared) "已选择保留分组；保存时会再次校验，身份仍须人工确认。"
                                   "已选择作为独立图页导入；共享分组不会保留。")))
      db)))

(rf/reg-fx :book/download-file
  (fn [{:keys [book page-models]}]
    (let [branch? (some #(= "0.3.0" (get-in % [:snapshot :case :schema_version])) (:sheets book))
          payload (cond-> {:format (cond branch? "aspen-drawing-book/v3" page-models "aspen-drawing-book/v2" :else "aspen-drawing-book/v1") :book book}
                    (or page-models branch?) (assoc :page_models page-models))
          blob (js/Blob. #js [(js/JSON.stringify (clj->js payload) nil 2)] #js {:type "application/json"})
          url (.createObjectURL js/URL blob) anchor (.createElement js/document "a")]
      (if (> (.-size blob) (* 4 1024 1024))
        (rf/dispatch [:book/message "图册超过 4 MB，无法导出为可重新导入的文件；请减少图页。"])
        (do (set! (.-href anchor) url) (set! (.-download anchor) "aspen-drawing-book.json") (.click anchor)))
      (.revokeObjectURL js/URL url))))

(rf/reg-event-fx :book/download
  (fn [{:keys [db]} _]
    (when-let [book (sync-active db)]
      (let [shared (get-in db [:remote :drawing-shared])
            snapshot (assoc (content db) :drawing_book book)]
        (cond
          (and (some #(= "0.3.0" (get-in % [:snapshot :case :schema_version])) (:sheets book))
               (some #(some? (get-in % [:snapshot :pid])) (:sheets book)))
          {:db (assoc db :book-message "含 P&ID 的支路图册依赖原版本历史，暂不能导出为可重导入文件；请保留原图纸。")}
          (:book-import-grouping db) {:db (assoc db :book-message "请先选择导入方式并保存图纸，再导出文件。")}
          (and shared (not= snapshot (get-in db [:remote :drawing-saved])))
          {:db (assoc db :book-message "共享图册草稿有未保存修改；请先保存或同步后再导出，避免遗漏分组。")}
          :else {:book/download-file {:book book :page-models (:page_models shared)}})))))

(rf/reg-event-db :book/init
  (fn [db _]
    (if (and (:case db) (nil? (:drawing_book db)))
      (-> db (assoc :drawing_book (new-book db)) (update :generation (fnil inc 0)))
      db)))

(rf/reg-event-db :book/switch
  (fn [db [_ id]]
    (if-let [book (sync-active db)] (load-sheet db book id) db)))

(rf/reg-event-db :book/add
  (fn [db [_ kind id]]
    (let [db (if (:drawing_book db) db (assoc db :drawing_book (new-book db)))
          book (sync-active db)]
      (if (and (:case db) (contains? #{"pfd" "pid"} kind) (< (count (:sheets book)) 20))
        (let [snapshot (cond-> (assoc (content db) :pid (when (= kind "pid")
                                                              (pid-copy/candidates-for-new-sheet (:pid db) (or (get-in db [:remote :drawing-base]) 1)))
                                                   :edit_journal [])
                         (= kind "pid") (assoc :annotations []))
              sheet {:id id :kind kind :title (if (= kind "pid") "P&ID 初稿" "新流程图")
                     :drawing_number "" :revision "" :scale "" :date "" :drawn_by "" :checked_by "" :approved_by ""
                     :description (session-log/sheet-description db) :snapshot snapshot}]
          (load-sheet db (update book :sheets conj sheet) id)) db))))

(rf/reg-event-db :book/project-field
  (fn [db [_ key value]]
    (if (and (contains? #{:company :project_name :project_number :client :discipline} key)
             (string? value) (<= (count value) 200))
      (assoc-in db [:drawing_book :project key] value) db)))

(rf/reg-event-db :book/sheet-field
  (fn [db [_ id key value]]
    (if (and (contains? #{:title :drawing_number :revision :scale :date :drawn_by :checked_by :approved_by :description} key)
             (string? value) (<= (count value) (if (= key :description) 2000 200)))
      (update-in db [:drawing_book :sheets] #(mapv (fn [sheet] (if (= id (:id sheet)) (assoc sheet key value) sheet)) %)) db)))

(rf/reg-event-db :book/remove
  (fn [db [_ id]]
    (let [book (sync-active db) sheet (first (filter #(= id (:id %)) (:sheets book)))]
      (if (and sheet (> (count (:sheets book)) 1) (nil? (get-in sheet [:snapshot :pid])))
        (let [sheets (filterv #(not= id (:id %)) (:sheets book))
              next-book (assoc book :sheets sheets)]
          (if (= id (:active_id book)) (load-sheet db next-book (:id (first sheets)))
              (assoc db :drawing_book next-book))) db))))
