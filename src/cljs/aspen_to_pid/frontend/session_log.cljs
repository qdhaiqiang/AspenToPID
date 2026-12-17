(ns aspen-to-pid.frontend.session-log
  (:require [re-frame.core :as rf] [clojure.string :as str] ["./session-io.js" :as io]))

(defn add [db role text]
  (update db :proposal-history (fnil conj [])
          {:id (str (random-uuid)) :kind "chat" :role role :text text}))

(defn offer [db text]
  ;; Bind live controls by message ID. Only the plain reply goes into the
  ;; transcript, so opening history can never reactivate a past proposal.
  (let [next-db (add db "assistant" text)]
    (assoc next-db :proposal-reply-id (:id (peek (:proposal-history next-db))))))

(defn submit [db text]
  (cond-> (dissoc (add db "user" text) :proposal-reply-id)
    (= (str/trim text) (str/trim (or (:proposal-text db) ""))) (assoc :proposal-text "")))

(defn materials [db]
  (filterv #(contains? #{"opening" "material" "legacy"} (:kind %)) (:proposal-history db)))

(defn sheet-description [db]
  (let [items (materials db) note (some #(not-empty (str/trim (:text %))) (filter #(= "user" (:role %)) items))
        pictures (count (filter #(str/starts-with? (:media_type %) "image/") (mapcat :files items)))]
    (str/join " · " (cond-> [] note (conj (str "用户要求（待核对）" (if (<= (count note) 140) note
                                                            (str (subs note 0 140) "…（全文见会话）"))))
                              (pos? pictures) (conj (str "参考图 " pictures " 张，见会话绘图依据"))))))

(defn- status! [session promise]
  (-> promise (.then #(rf/dispatch [:session/chat-status session nil]))
      (.catch #(rf/dispatch [:session/chat-status session (.-message %)]))))

(rf/reg-event-db :session/chat-status
  (fn [db [_ id error]] (if (= id (get-in db [:session :id])) (assoc db :chat-sync-error error) db)))
(rf/reg-event-fx :session/retry-chat
  (fn [{:keys [db]} _] (let [id (get-in db [:session :id])] (status! id (io/flush id)) {})))
(rf/reg-event-db :session/log
  (fn [db [_ id text]] (if (= id (get-in db [:session :id])) (add db "assistant" text) db)))

(defn model-history [db]
  (->> (:proposal-history db) (filter #(= "chat" (:kind %))) (take-last 12)
       (mapv (fn [{:keys [role text]}] {:role role :text (subs text 0 (min 300 (count text)))}))))

(rf/reg-global-interceptor
 (rf/->interceptor
  :id :session/transcript
  :after
  (fn [ctx]
    (let [before (rf/get-coeffect ctx :db) after (rf/get-effect ctx :db)
          id (get-in after [:session :id]) event (first (rf/get-coeffect ctx :event))
          prior (:proposal-history before) history (:proposal-history after)]
      (when (and id (= id (get-in before [:session :id])))
        (when (and (> (count history) (count prior))
                   (= (peek prior) (get history (dec (count prior)))))
          (let [added (->> (subvec history (count prior)) (filter #(and (= "chat" (:kind %)) (nil? (:seq %)))) vec)]
            (when (seq added)
              (io/enqueue id (clj->js added))
              (status! id (io/flush id)))))
        (when (and (contains? #{:proposal/apply :edit-actions/apply :pid/generate :pid/generated :remote/drawing-saved} event)
                   (= (count prior) (count history)))
          (when-let [message (case event
                               :pid/generate (when (and (not (get-in after [:pid-ui :busy?])) (get-in after [:pid-ui :message])) (get-in after [:pid-ui :message]))
                               :pid/generated (when (not= (:pid before) (:pid after)) "已生成 P&ID 候选，可逐项核对。")
                               :remote/drawing-saved (str "已保存图纸 V" (get-in after [:remote :drawing-base]) " · " (get-in after [:remote :drawing-name]))
                               (:proposal-message after))]
            (rf/dispatch [:session/log id message]))))
      ctx))))
