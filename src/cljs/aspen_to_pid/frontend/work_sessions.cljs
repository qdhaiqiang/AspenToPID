(ns aspen-to-pid.frontend.work-sessions
  (:require [aspen-to-pid.frontend.remote :as remote]
            [aspen-to-pid.frontend.state :as state]
            [aspen-to-pid.frontend.session-log :as log]
            [re-frame.core :as rf]
            ["./session-io.js" :as io]))

(defn- clj-data [x] (js->clj x :keywordize-keys true))
(defn- session-id [db] (get-in db [:session :id]))
(defn- fresh [db]
  (let [library (or (:platform-library db) (get-in db [:remote :library-saved]) (remote/library-snapshot (state/initial-state)))
        remote-settings (select-keys (:remote db) [:library-base :library-head :library-versions :library-saved
                                                   :library-message :library-conflict? :editor])]
    (-> (state/initial-state)
        (merge library (select-keys db [:sessions :platform-library :ai-config :editor-server-features :local-library? :recovery-rows]))
        (update :remote merge remote-settings)
        (assoc :platform-library library :load-token (inc (:load-token db)) :generation (inc (:generation db))))))

(rf/reg-event-fx :session/list
  (fn [_ _] {:http {:url "/api/sessions" :success [:session/listed] :failure [:session/list-error]}}))
(rf/reg-event-db :session/listed (fn [db [_ data]] (assoc db :sessions (:items data) :session-list-error nil)))
(rf/reg-event-db :session/list-error (fn [db [_ data]] (assoc db :session-list-error (get-in data [:error :message] "会话列表读取失败。"))))

(rf/reg-fx :session/read
  (fn [[id token]]
    (-> (io/flush id)
        (.then #(io/request (str "/api/sessions/" id)))
        (.then #(rf/dispatch [:session/opened token (clj-data %)]))
        (.catch #(rf/dispatch [:session/failed token (.-message %)])))))

(rf/reg-fx :session/remember (fn [id] (io/activeId (when (string? id) id))))

(rf/reg-event-fx :session/navigate
  (fn [{:keys [db]} [_ target]]
    (cond
      (or (:session-request db) (:input-loading? db) (:proposal-busy? db) (get-in db [:remote :drawing-busy?]) (get-in db [:remote :library-busy?]))
      {:db (assoc db :session-error "请等待当前操作完成再切换会话。")}
      (and (:case db) (not (remote/saved-view? (remote/drawing-snapshot db) (get-in db [:remote :drawing-saved]))))
      {:db (assoc db :session-after-save target :session-error nil) :dispatch [:remote/save-drawing]}
      (= target :new) {:db (fresh db) :session/remember false :workspace/activate :drawing :dispatch [:session/list]}
      :else (let [token (str (random-uuid))]
              {:db (assoc db :session-request token :session-error nil) :session/read [target token]}))))

(rf/reg-event-db :session/failed
  (fn [db [_ token message]] (if (= token (:session-request db)) (assoc db :session-request nil :session-error message) db)))

(rf/reg-fx :session/submit
  (fn [[session token draft]]
    (-> (if session (io/flush session) (js/Promise.resolve))
        (.then #(io/upload session (clj->js draft)))
        (.then #(rf/dispatch [:session/opened token (clj-data %)]))
        (.catch #(rf/dispatch [:session/failed token (.-message %)])))))

(rf/reg-event-fx :session/material
  (fn [{:keys [db]} [_ draft]]
    (when-not (:session-request db)
      (let [token (str (random-uuid))]
        {:db (assoc db :session-request token :session-error nil)
         :session/submit [(session-id db) token draft]}))))

(defn- source-file [message] (first (filter #(= "application/json" (:media_type %)) (:files message))))

(rf/reg-fx :session/read-source
  (fn [[session message]]
    (-> (io/sourceFile session (clj->js (source-file message)))
        (.then #(rf/dispatch [:session/source-ready session (:id message) % (= "t101" (:source message))]))
        (.catch #(rf/dispatch [:session/source-error session (:id message) (.-message %)])))))

(rf/reg-event-db :session/source-error
  (fn [db [_ id msg error]] (if (= [id msg] [(session-id db) (:session-source-message db)])
                            (assoc db :session-error error :session-source-message nil) db)))

(rf/reg-event-fx :session/source-ready
  (fn [{:keys [db]} [_ id msg file legacy?]]
    (when (= [id msg] [(session-id db) (:session-source-message db)])
      {:dispatch [:load-input {:file file :legacy? legacy?}]})))

(rf/reg-event-fx :session/opened
  (fn [{:keys [db]} [_ token {:keys [id messages drawings] :as session}]]
    (when (= token (:session-request db))
      (let [same? (= id (session-id db))
            base (if same? db (fresh db))
            source (last (filter :source messages))
            latest (first drawings)
            load-source? (and source (not latest) (not (:case base)))
            next-db (-> base (assoc :session (dissoc session :messages :drawings) :proposal-history messages
                                    :session-request nil :session-error nil :session-form-key (str (random-uuid))
                                    :session-source-message (when load-source? (:id source)))
                        (assoc-in [:remote :drawings] drawings))]
        (cond-> {:db next-db :session/remember id :dispatch-n [[:session/list]]}
          (not same?) (assoc :workspace/activate :drawing)
          (and latest (not same?)) (update :dispatch-n conj [:remote/open-drawing (:id latest) nil])
          load-source? (assoc :session/read-source [id source]))))))

(rf/reg-event-db :session/legend-mode
  (fn [db [_ show?]]
    (cond
      (and show? (nil? (:drawing-library db)))
      (merge db {:drawing-library (remote/library-snapshot db)} (or (:platform-library db) (remote/library-snapshot (state/initial-state))))
      (and (not show?) (:drawing-library db))
      (-> db (merge (:drawing-library db)) (dissoc :drawing-library))
      :else db)))

(rf/reg-global-interceptor
 (rf/->interceptor
  :id :session/workspace
  :after
  (fn [ctx]
    (let [event (first (rf/get-coeffect ctx :event)) before (rf/get-coeffect ctx :db)
          db (rf/get-effect ctx :db) id (session-id db)
          library (or (rf/get-effect ctx :write-library)
                      (when (and (= event :library-loaded) (:local-library? db)) (remote/library-snapshot db)))
          opening? (and (= event :input-loaded) (:session-source-message db) (:case db)
                        (not (:input-loading? db)) (nil? (:error db)))
          intent (:session-after-save before)
          after (cond-> db
                  opening? (assoc-in [:drawing_book :sheets 0 :description] (log/sheet-description db))
                  library (assoc :platform-library library)
                  (and library (:case before) (not (:drawing-library before))
                       (contains? #{:remote/library-loaded :library-loaded :remote/library-restored} event)) (merge (remote/library-snapshot before))
                  (and id (contains? #{:input-loaded :input-failed} event)) (dissoc :session-source-message)
                  (and intent (contains? #{:remote/drawing-saved :remote/drawing-failed :remote/save-drawing} event)
                       (not (get-in db [:remote :drawing-busy?]))) (dissoc :session-after-save))]
      (when opening?
        (rf/dispatch [:session/log id (str "已从模拟数据生成流程图 · " (get-in db [:case :title]))])
        (rf/dispatch [:remote/save-drawing]))
      (when (and intent (= event :remote/drawing-saved) (= (remote/drawing-snapshot db) (get-in db [:remote :drawing-saved])))
        (rf/dispatch [:session/navigate intent]))
      (if (and db (not= db after)) (rf/assoc-effect ctx :db after) ctx)))))

(defn start! []
  (rf/dispatch [:session/list])
  (when-let [id (io/activeId)] (rf/dispatch [:session/navigate id])))
