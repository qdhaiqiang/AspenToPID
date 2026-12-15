(ns aspen-to-pid.frontend.draft-recovery
  "首次导入草稿的本地恢复；不能替代服务端版本。"
  (:require ["./draft-recovery.js" :as recovery]
            [aspen-to-pid.frontend.remote :as remote]
            [re-frame.core :as rf]
            [re-frame.db :as rdb]))

(defonce ^:private session
  (recovery/createSession (str (random-uuid)) #(rf/dispatch [:recovery/error (.-message %)])
                          (fn [id _ sequence] (rf/dispatch [:recovery/saved id sequence]))))
(defonce ^:private timer (atom nil))
(defonce ^:private sequence-number (atom 0))

(defn belongs? [db row]
  (let [payload (.-payload row) owner (aget payload "session_id") session (get-in db [:session :id])
        drawing (some-> (aget payload "base") .-id)]
    (and session (if owner (= owner session)
                     (if drawing (some #(= drawing (:id %)) (get-in db [:remote :drawings]))
                         (nil? (:case db)))))))

(defn- active-recovery [db] (or (:pending-input db) (:recovery-source db)))

(defn- payload [db]
  (let [pending (active-recovery db)]
    {:session_id (get-in db [:session :id]) :snapshot (remote/drawing-snapshot db) :source (:source pending) :bytes (:bytes pending)
     :base (:base pending) :name (get-in db [:remote :drawing-name]) :editor (get-in db [:remote :editor])
     :reason (get-in db [:remote :reason]) :grouping (:book-import-grouping db)}))

(defn- schedule! []
  (rf/dispatch [:recovery/scheduled])
  (when @timer (js/clearTimeout @timer))
  (let [sequence (swap! sequence-number inc)]
    (reset! timer (js/setTimeout
                   (fn []
                     (let [db @rdb/app-db pending (active-recovery db)]
                       (when pending
                         (.save session (:id pending) (clj->js (payload db)) sequence)))) 500))))

(rf/reg-event-db :recovery/error
  (fn [db [_ message]] (assoc db :recovery-error message :recovery-message nil)))
(rf/reg-event-db :recovery/scheduled
  (fn [db _] (if (:recovery-error db) db (assoc db :recovery-message "正在保存本地恢复草稿…"))))
(rf/reg-event-db :recovery/saved
  (fn [db [_ id sequence]] (if (and (= id (:id (active-recovery db))) (= sequence @sequence-number))
                             (assoc db :recovery-message "本地恢复草稿已保存。") db)))
(rf/reg-event-db :recovery/retry
  (fn [db _]
    (when-let [id (:id (active-recovery db))] (.retry session id) (schedule!))
    (assoc db :recovery-error nil)))
(rf/reg-fx :recovery/list
  (fn [_] (-> (.readAll session)
              (.then #(rf/dispatch [:recovery/listed (vec (array-seq %))]))
              (.catch #(rf/dispatch [:recovery/error (.-message %)])))))
(rf/reg-event-fx :recovery/scan (fn [_ _] {:recovery/list true}))
(rf/reg-event-db :recovery/listed
  (fn [db [_ rows]] (assoc db :recovery-rows rows)))

(rf/reg-fx :recovery/claim
  (fn [{:keys [row before owner]}]
    (-> (recovery/verifyPayload (.-payload row) (.-id row))
        (.then (fn [_] (.claim session row)))
        (.then (fn [claimed] (-> (recovery/verifyPayload (.-payload claimed) (.-id claimed))
                                 (.then (fn [_] claimed)))))
        (.then #(rf/dispatch [:recovery/restored % before owner]))
        (.catch #(rf/dispatch [:recovery/error (.-message %)])))))
(rf/reg-event-fx :recovery/restore
  (fn [{:keys [db]} [_ row]]
    (if (or (get-in db [:remote :drawing-busy?]) (not (belongs? db row)))
      {:db (assoc db :recovery-error "请等待图纸操作结束。")}
      {:db (assoc db :recovery-error nil)
       :recovery/claim {:row row :before (remote/drawing-snapshot db) :owner (get-in db [:session :id])}})))

(rf/reg-event-db :recovery/restored
  (fn [db [_ row before owner]]
    (if (or (not= owner (get-in db [:session :id])) (not= before (remote/drawing-snapshot db)))
      (assoc db :recovery-error "恢复期间画布发生变化，未覆盖当前草稿；请重新选择恢复。")
      (let [p (.-payload row)
            snapshot (remote/normalize-snapshot (js->clj (.-snapshot p) :keywordize-keys true))
            source (js->clj (.-source p) :keywordize-keys true)
            raw-base (js->clj (aget p "base") :keywordize-keys true)
            base (when raw-base (update raw-base :snapshot remote/normalize-snapshot))
            restored {:id (.-id row) :source source :bytes (.-bytes p) :base base}]
        (-> db (merge snapshot)
            (assoc :drawing_book (:drawing_book snapshot)
                   :pending-input (when (and (not base) source (.-bytes p)) restored)
                   :recovery-source (when (or base (not source)) restored)
                   :book-import-grouping (js->clj (aget p "grouping") :keywordize-keys true)
                   :recovery-error nil :selected-element nil :pid-ui {} :port-drafts {})
            (update :remote merge {:drawing-id (:id base) :drawing-base (:version base) :drawing-head (:version base)
                                   :drawing-saved (:snapshot base) :drawing-shared (:shared base) :drawing-versions []
                                   :drawing-name (.-name p) :editor (or (.-editor p) "") :reason (or (.-reason p) "")
                                   :drawing-conflict? false :drawing-message (if base
                                     "已恢复本地草稿并关联保存时的版本；请检查后保存。"
                                     "已恢复本地草稿；请检查后保存为服务器版本。")})
            (update :generation inc))))))

(rf/reg-event-db :recovery/track-version
  (fn [db _]
    (if (or (active-recovery db) (nil? (:case db)) (:input-loading? db)) db
      (let [id (get-in db [:remote :drawing-id]) version (get-in db [:remote :drawing-base])
            base (when (and id version) {:id id :version version :snapshot (get-in db [:remote :drawing-saved])
                                         :shared (get-in db [:remote :drawing-shared])})]
        (assoc db :recovery-source {:id (str (random-uuid)) :base base :source nil :bytes nil})))))

(rf/reg-event-db :recovery/follow-saved
  (fn [db [_ pending base]]
    (if (= [(:id base) (:version base)] [(get-in db [:remote :drawing-id]) (get-in db [:remote :drawing-base])])
      (assoc db :recovery-source (assoc pending :base base)) db)))
(rf/reg-event-db :recovery/clear-source
  (fn [db [_ id]] (if (= id (get-in db [:recovery-source :id])) (assoc db :recovery-source nil) db)))

(rf/reg-fx :recovery/remove
  (fn [id] (-> (.remove session id)
               (.then #(rf/dispatch [:recovery/scan]))
               (.catch #(rf/dispatch [:recovery/error (.-message %)])))))

(rf/reg-fx :recovery/delete-row
  (fn [row]
    (-> (.claim session row)
        (.then (fn [claimed] (.remove session (.-id claimed))))
        (.then #(rf/dispatch [:recovery/scan]))
        (.catch #(rf/dispatch [:recovery/error (.-message %)])))))
(rf/reg-event-fx :recovery/delete (fn [_ [_ row]] {:recovery/delete-row row}))

(rf/reg-global-interceptor
 (rf/->interceptor
  :id :recover-unsaved-first-import
  :after
  (fn [context]
    (let [event (first (rf/get-coeffect context :event)) before (rf/get-coeffect context :db)
          after (rf/get-effect context :db) old-pending (active-recovery before) new-pending (active-recovery after)]
      (when (and after new-pending
                 (not (and old-pending (= (payload before) (payload after)))))
        (schedule!))
      (when (and after (:case before) (:case after) (nil? new-pending)
                 (not (contains? #{:input-loaded :library-loaded :remote/library-loaded :remote/drawing-opened :recovery/restored} event))
                 (not= (remote/drawing-snapshot before) (remote/drawing-snapshot after)))
        (rf/dispatch [:recovery/track-version]))
      (when (and (= event :remote/drawing-saved) old-pending after)
        (if (= (remote/drawing-snapshot after) (get-in after [:remote :drawing-saved]))
          (do (rf/dispatch [:recovery/forget (:id old-pending)])
              (rf/dispatch [:recovery/clear-source (:id old-pending)]))
          (let [base {:id (get-in after [:remote :drawing-id]) :version (get-in after [:remote :drawing-base])
                      :snapshot (get-in after [:remote :drawing-saved]) :shared (get-in after [:remote :drawing-shared])}
                next-pending (assoc old-pending :base base)]
            (.save session (:id old-pending) (clj->js (assoc (payload before) :base base)) (swap! sequence-number inc))
            (rf/dispatch [:recovery/follow-saved next-pending base]))))
      context))))
(rf/reg-event-fx :recovery/forget (fn [_ [_ id]] {:recovery/remove id}))
