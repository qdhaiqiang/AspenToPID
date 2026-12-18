(ns aspen-to-pid.frontend.journal
  "记录浏览器中每次已应用的修改，身份未认证。"
  (:require [clojure.string :as str] [aspen-to-pid.frontend.remote :as remote]
            [aspen-to-pid.frontend.editor :as editor]
            [aspen-to-pid.frontend.pid-drag :as drag]
            [re-frame.core :as rf]
            ["./change-journal.js" :as journal]))

(def tracked
  #{:edit-actions/apply :apply-label :apply-process :apply-connection :design/apply :port/apply :basis/apply :review/apply :provenance/apply :rules/apply :stream-csv/apply :t101-overlay/apply :reimport/apply
    :move-node :move-nodes :move-line :reset-stream-route :shift-stream-label :shift-stream-badge :reset-stream-badge :reset-layout :proposal/apply
    :editor/apply :editor/add-annotation :editor/move-annotation :editor/add-text :editor/move-text :editor/set-text :editor/apply-annotation-note :editor/arrange :editor/undo :editor/redo
    :pid/move-base-node :pid/move-route :pid/move :pid/add :pid/apply-fields :pid/decide :pid/add-signal :pid/withdraw-signal :pid/replace-signal
    :pfd-control/init :pfd-control/bind :pfd-control/move :pfd-control/move-equipment :pfd-control/upgrade :unit-symbol/apply
    :type/add :type/rename :type/delete :unit-type/apply :save-symbol :map-symbol :delete-symbol :install-pfd-symbols})

(def book-edits #{:book/init :book/add :book/remove :book/project-field :book/sheet-field})

(defn- payload [db] (select-keys db [:case :symbols :mapping :equipment_types :positions :routes :pid_routes :label_offsets :annotations :pid]))

(rf/reg-event-db :journal/checkpoint
  (fn [db _]
    (let [id (get-in db [:remote :drawing-id]) version (get-in db [:remote :drawing-base])
          journal (:edit_journal db)]
      (if (and id version (seq journal) (= (remote/drawing-snapshot db) (get-in db [:remote :drawing-saved])))
        (assoc db :edit_journal [{:event ":journal/checkpoint" :timestamp (.toISOString (js/Date.))
                                  :editor (not-empty (get-in db [:remote :editor]))
                                  :reason (not-empty (get-in db [:remote :reason]))
                                  :changes [{:path ["history" "previous_version"] :before_present false :before_json nil
                                             :after_present true :after_json (str version)}]}]
                  :basis-message (str "已从 V" version " 分段；请保存新版本。旧记录仍在历史版本中。"))
        (assoc db :basis-message "请先保存当前图册，再分段修改记录。")))))
(rf/reg-global-interceptor
 (rf/->interceptor
  :id :drawing-action-journal
  :after
  (fn [context]
    (let [event (first (rf/get-coeffect context :event))
          before (rf/get-coeffect context :db)
          after (rf/get-effect context :db)]
      (if (and (:case before) (:case after) (not (drag/editable-version? before))
               (or (and (contains? tracked event) (not= (payload before) (payload after)))
                   (and (contains? book-edits event) (not= (:drawing_book before) (:drawing_book after)))))
        (assoc context :effects {:db (-> before
          (assoc :error "当前查看历史版本；请先恢复为最新版本后再编辑。"
                 :editor-message "当前查看历史版本；请先恢复为最新版本后再编辑。"
                 :book-message "当前查看历史版本；请先恢复为最新版本后再编辑。"
                 :book-add-message "当前查看历史版本；请先恢复为最新版本后再编辑。" :draw-mode nil)
          (update :generation (fnil inc 0)))})
        (if (and (contains? tracked event) (:case before) (:case after)
               (= (get-in before [:drawing_book :active_id]) (get-in after [:drawing_book :active_id])))
        (try
          (let [items (js->clj (journal/changes (clj->js (payload before)) (clj->js (payload after))) :keywordize-keys true)
                existing (or (:edit_journal before) [])]
            (cond
              (empty? items) context
              (>= (count existing) 2000) (assoc context :effects {:db (-> before (assoc :error "当前图页修改记录已达上限；请先保存，再到绘图依据中分段记录。") (update :generation (fnil inc 0)))})
              :else (let [changed? (not= (editor/snapshot before) (editor/snapshot after))
                          undoable? (and changed? (not (contains? #{:editor/undo :editor/redo} event)))
                          next (cond-> (assoc after :edit_journal
                                      (conj existing {:event (str event) :timestamp (.toISOString (js/Date.))
                                                      :editor (not-empty (get-in before [:remote :editor]))
                                                      :reason (not-empty (case event :unit-symbol/apply (get-in before [:unit-symbol-form :reason]) :edit-actions/apply (let [plan (:edit-actions before) text (if-let [receipt (:receipt plan)]
                                                                                                      (str "AI " receipt " · " (str/join "、" (map :title (:rows plan))))
                                                                                                      (:text plan ""))] (subs text 0 (min 200 (count text)))) (get-in before [:remote :reason]))) :changes items}))
                                 undoable? (assoc :undo-stack (vec (take-last 50 (conj (or (:undo-stack before) []) (editor/snapshot before)))) :redo-stack []))]
                      (rf/assoc-effect context :db next))))
          (catch :default _
            (assoc context :effects {:db (-> before (assoc :error "本次修改过大，无法完整记录；请拆分后操作。") (update :generation (fnil inc 0)))})))
        (if (and after (or (or (= :input-loaded event) (and (contains? #{:remote/drawing-opened :book/imported} event) (not= (:generation before) (:generation after))))
                           (not= (get-in before [:drawing_book :active_id]) (get-in after [:drawing_book :active_id]))))
          (rf/assoc-effect context :db (assoc after :undo-stack [] :redo-stack [] :edit-actions nil :draw-mode nil :box-mode false :connect-pick nil :connect-pick-purpose nil :bulk-selection #{} :layout-summary nil :stream-csv-token nil :stream-csv-plan nil :stream-csv-message nil :t101-overlay-token nil :t101-overlay-plan nil :t101-overlay-message nil :reimport-token nil :reimport-plan nil :reimport-selected [] :reimport-message nil :server-reimport nil))
          context)))))))
