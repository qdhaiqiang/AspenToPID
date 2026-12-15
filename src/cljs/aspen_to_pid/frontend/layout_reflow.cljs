(ns aspen-to-pid.frontend.layout-reflow
  "只更新可识别的旧版自动布局。没有来源记录的已保存坐标一律视为手工固定。"
  (:require [aspen-to-pid.frontend.pid-drag :as drag]
            [clojure.string :as str]
            ["./continuous-candidate.js" :as candidate]))

(defn- touched? [journal index]
  (some (fn [{:keys [event changes]}]
          (or (= event ":journal/checkpoint")
              (some (fn [{:keys [path]}]
                      (let [[root field i k] path]
                        (and (= root "pid") (or (nil? field)
                             (and (= field "items")
                                  (or (nil? i) (and (= i index)
                                      (contains? #{nil "id" "position" "equipment_anchor"} k))))))))
                    changes)))
        journal))

(defn- refresh-anchor [db]
  ;; Migrate only the exact old automatic placement. Never recreate an item,
  ;; change its bound unit, or replace an edited/reviewed instrument.
  (let [items (get-in db [:pid :items])
        index (first (keep-indexed #(when (= "bottom-lic" (:id %2)) %1) items))
        item (get items index)
        unit (get-in item [:equipment_anchor :unit_id])]
    (if (and unit (= "proposed" (:status item)) (nil? (:reviewer item))
             (= "instrument" (:kind item)) (= "LIC" (:symbol_code item))
             (nil? (:position item)) (nil? (:pfd_anchor item))
             (str/starts-with? (or (:note item) "") "用户授权的典型连续精馏候选")
             (= (:equipment_anchor item) {:unit_id unit :side "left" :fraction 0.85 :dx -130 :dy 20})
             (not (touched? (:edit_journal db) index)))
      (let [defaults (candidate/candidateDefaults (clj->js (:case db)))
            fresh (when defaults
                    (some #(when (= (:id item) (:id %)) %)
                          (:items (js->clj (.-pid defaults) :keywordize-keys true))))
            anchor (:equipment_anchor fresh)]
        (if (and (= unit (:unit_id anchor)) (= "right" (:side anchor))
                 (= (:stream_id item) (:stream_id fresh)))
          (assoc-in (:pid db) [:items index :equipment_anchor] anchor)
          (:pid db)))
      (:pid db))))

(defn preview? [db]
  (and (:layout-preview db)
       (= (:generation db) (get-in db [:layout-preview :generation]))
       (not (drag/editable-version? db))))

(defn displayed-pid [db]
  (if (preview? db) (get-in db [:layout-preview :pid]) (:pid db)))

(defn reflow [db _]
  (if (or (nil? (:case db)) (get-in db [:remote :drawing-busy?]))
    db
    ;; A fresh graph computes ELK placement for unpinned nodes, routing and
    ;; label avoidance with the original positions, routes and offsets.
    (let [next-db (-> db (update :generation (fnil inc 0))
                      (dissoc :layout-preview :layout-summary))]
      (cond
        (preview? db) (assoc next-db :editor-message "已返回历史版本原图。")
        (not (drag/editable-version? db))
        (assoc next-db :layout-preview {:generation (:generation next-db) :pid (refresh-anchor db)}
               :editor-message "历史版本重排预览。原版本保持不变，恢复为最新版后可重排并保存。")
        :else
        (let [pid (refresh-anchor db)]
          (cond-> (assoc next-db :editor-message "当前图页已重新排版，保留已保存的手工调整。")
            (not= pid (:pid db))
            (assoc :pid pid :editor-message "已更新当前图页的自动仪表位置，保留手工调整。可撤销或保存新版本。")))))))
