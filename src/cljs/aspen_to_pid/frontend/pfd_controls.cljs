(ns aspen-to-pid.frontend.pfd-controls
  "维护 PFD 中绑定物流的阀门、仪表及其图面位置。"
  (:require [aspen-to-pid.frontend.pid-drag :as drag]
            [clojure.string :as str]
            [re-frame.core :as rf]
            ["./pfd-control-model.js" :as control-model]
            ["./legacy-model-guard.js" :as legacy]))

(defn pipe-item [id kind stream-id description note anchor]
  (cond-> {:id id :kind kind :stream_id stream-id :function description :tag nil
           :status "proposed" :reviewer nil :note note :position nil}
    anchor (assoc :pfd_anchor anchor)))

(defn invalidate-related
  "对象的关联或位置变化时，将相关已决定候选退回复核。"
  [db id]
  (let [signals (filter #(or (= id (:source_id %)) (= id (:target_id %))) (get-in db [:pid :signals]))
        ids (conj (set (mapcat (juxt :source_id :target_id) signals)) id)]
    (update-in db [:pid :items]
               #(mapv (fn [item] (if (and (contains? ids (:id item)) (contains? #{"confirmed" "rejected"} (:status item)))
                                   (assoc item :status "needs-review" :reviewer nil) item)) %))))

(defn- enabled?
  "仅在服务支持且当前图页允许编辑时修改对象。"
  [db]
  (and (true? (get-in db [:editor-server-features :pfd_control_objects]))
       (drag/editable-version? db) (legacy/supportsLegacyModel (clj->js (:case db)))))

(rf/reg-event-db :pfd-control/select
  (fn [db [_ id]] (assoc db :selected-element {:kind "pfd-control" :id id} :canvas-focus nil)))

(rf/reg-event-db :pfd-control/init
  (fn [db _]
    (cond (not (enabled? db)) (assoc-in db [:pid-ui :message] "当前服务或图纸不支持编辑管线对象。")
          (:pid db) db
          :else (-> db (assoc :pid {:schema_version "0.2.0" :source_version (or (get-in db [:remote :drawing-base]) 1)
                                    :items [] :signals []})
                    (assoc-in [:pid-ui :message] "已启用管线对象，请添加阀门或仪表并保存。")))))

(rf/reg-event-db :pfd-control/bind
  (fn [db [_ id]]
    (let [item (first (filter #(= id (:id %)) (get-in db [:pid :items])))]
      (cond (not (enabled? db)) (assoc-in db [:pid-ui :message] "当前服务或图纸不支持编辑管线对象。")
            (or (nil? item) (= "rejected" (:status item))) (assoc-in db [:pid-ui :message] "请选择未拒绝的候选对象。")
            (:pfd_anchor item) db
            (:equipment_anchor item) (assoc-in db [:pid-ui :message] "该仪表已绑定设备测点，不能同时绑定管线。")
            :else (-> db
                      (update-in [:pid :items] #(mapv (fn [x] (if (= id (:id x))
                         (assoc x :pfd_anchor {:distance 0.5 :offset (if (= "valve" (:kind x)) 0 -65)}) x)) %))
                      (invalidate-related id)
                      (update :pid-ui-revision (fnil inc 0))
                      (assoc-in [:pid-ui :message] "对象已绑定物流；请在图上调整位置并保存。"))))))

(rf/reg-event-db :pfd-control/move
  (fn [db [_ id anchor context]]
    (let [item (first (filter #(= id (:id %)) (get-in db [:pid :items])))
          distance (:distance anchor) offset (:offset anchor)
          valid? (and (number? distance) (js/Number.isFinite distance) (<= 0 distance 1)
                      (number? offset) (js/Number.isFinite offset) (<= -1000 offset 1000)
                      (or (not= "valve" (:kind item)) (zero? offset)))]
      (if (and (enabled? db) (drag/current? db context) item (= item (:before context)) valid?)
        (-> db
            (update-in [:pid :items] #(mapv (fn [x] (if (= id (:id x)) (assoc x :pfd_anchor anchor) x)) %))
            (invalidate-related id)
            (cond-> (= id (get-in db [:pid-ui :selected])) (assoc-in [:pid-ui :draft :pfd_anchor] anchor))
            (update :pid-ui-revision (fnil inc 0))
            (assoc-in [:pid-ui :message] "管线对象位置已更新；关联和审核状态请复核并保存。"))
        (drag/reject db context "图纸、管线或对象已变化，或位置无效；本次拖动未应用。")))))

(rf/reg-event-db :pfd-control/move-equipment
  (fn [db [_ id anchor context]]
    (let [item (first (filter #(= id (:id %)) (get-in db [:pid :items])))
          old (:equipment_anchor item) dx (:dx anchor) dy (:dy anchor)
          valid? (and old (= (select-keys old [:unit_id :side :fraction])
                             (select-keys anchor [:unit_id :side :fraction]))
                      (every? #(and (number? %) (js/Number.isFinite %) (<= -1000 % 1000)) [dx dy]))]
      (if (and (enabled? db) (drag/current? db context) item (= item (:before context)) valid?)
        (-> db
            (update-in [:pid :items] #(mapv (fn [x] (if (= id (:id x)) (assoc x :equipment_anchor anchor) x)) %))
            (invalidate-related id)
            (update :pid-ui-revision (fnil inc 0))
            (assoc-in [:pid-ui :message] "设备仪表位置已更新，测点和审核状态待复核。"))
        (drag/reject db context "图纸或设备仪表已变化，或位置无效；本次拖动未应用。")))))

(rf/reg-event-db :pfd-control/upgrade
  (fn [db [_ routes]]
    (cond
      (not (enabled? db)) (assoc-in db [:pid-ui :message] "当前服务或图纸不支持编辑管线对象。")
      (:pid db) (assoc-in db [:pid-ui :message] "已有阀门或仪表对象，未覆盖现有数据。")
      :else
      (try
        (let [out (control-model/upgradeLegacy (clj->js (:case db)) (clj->js (:annotations db))
                                               (or (get-in db [:remote :drawing-base]) 1) (clj->js routes))
              old-layout "图面阀门和仪表为可移动的独立标注，尚未与物流或控制关系绑定；调整设备或管线后须重新定位并审核。"
              new-layout "阀门和仪表按候选物流绑定，图面位置随管线变化；实际安装位置及控制关系须工程确认。"
              old-controls "进料流量、回流流量、回流罐液位及塔顶压力的阀门和仪表仅为图面候选；类型、位置、控制关系及位号待确认，未建立真实控制回路。阀门轮廓采用内置客户图例（一）的截止阀图形，实际阀型、执行器及适用性待确认。"
              new-controls "进料、回流、液位及压力对象与物流绑定；进料与回流的控制关系为待审核候选，实际类型、测点、阀型、执行器及接点待确认。阀门轮廓采用内置客户图例（一）的截止阀图形。"]
          (-> db (assoc :pid (js->clj (.-pid out) :keywordize-keys true)
                        :annotations (js->clj (.-annotations out) :keywordize-keys true))
              (cond-> (string? (get-in db [:case :engineering_basis :layout_constraints]))
                (update-in [:case :engineering_basis :layout_constraints] str/replace old-layout new-layout)
                (string? (get-in db [:case :engineering_basis :controls]))
                (update-in [:case :engineering_basis :controls] str/replace old-controls new-controls))
              (assoc-in [:case :provenance :review_status] "unreviewed")
              (update :generation inc)
              (assoc-in [:pid-ui :message] "已将旧图标转换为绑定管线的对象与待审核关系；请检查并保存。")))
        (catch :default error (assoc-in db [:pid-ui :message] (or (.-message error) "转换失败，旧图保留。")))))))
