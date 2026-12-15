(ns aspen-to-pid.frontend.editor
  "明确的工艺对象编辑、图面标注和会话内撤销。"
  (:require [clojure.string :as str] [re-frame.core :as rf]
            [aspen-to-pid.frontend.state :as state]
            [aspen-to-pid.frontend.pid-drag :as drag]
            [aspen-to-pid.sheet-snapshot :as sheet-snapshot]
            ["./model-editor.js" :as model-editor]
            ["./bulk-layout.js" :as bulk-layout]))

(def editable-keys [:case :symbols :mapping :positions :routes :pid_routes :label_offsets :annotations :pid])
(defn snapshot [db]
  (cond-> (select-keys db editable-keys)
    (get-in db [:remote :drawing-shared]) (assoc :drawing_book (:drawing_book db))))

(defn- restore [db item]
  (let [saved (sheet-snapshot/saved-content (get-in db [:remote :drawing-saved]) (get-in db [:drawing_book :active_id]))
        item (if (and (map? (:pid_routes saved)) (nil? (:pid_routes item)))
               (assoc item :pid_routes (or (:routes item) {})) item)
        model-changed? (not= (:case db) (:case item))]
    (cond-> (-> db (assoc :pid_routes nil) (merge item) (assoc :selected-element nil :pid-ui {} :error nil :proposal nil
                                        :editor-message "已更新草稿，请检查并保存图纸版本。")
                (update :generation (fnil inc 0)))
      model-changed? (assoc-in [:case :provenance :review_status] "unreviewed")
      (and model-changed? (:pid item)) (update-in [:pid :items] #(mapv (fn [x] (if (contains? #{"confirmed" "rejected"} (:status x)) (assoc x :status "needs-review" :reviewer nil) x)) %)))))

(defn- preserves-saved-candidates? [db item]
  (let [saved (sheet-snapshot/saved-content (get-in db [:remote :drawing-saved]) (get-in db [:drawing_book :active_id]))
        saved-pid (:pid saved)
        retained (into {} (map (juxt :id identity) (get-in item [:pid :items])))
        signals (into {} (map (juxt :id identity) (get-in item [:pid :signals])))]
    (and (every? (fn [old] (let [next (get retained (:id old))]
                             (and next (or (nil? (:pfd_anchor old)) (:pfd_anchor next))))) (:items saved-pid))
         (every? (fn [old] (let [next (get signals (:id old))]
                             (and next
                                  (= (select-keys old [:id :source_id :target_id :basis :details])
                                     (select-keys next [:id :source_id :target_id :basis :details]))
                                  (or (not= "withdrawn" (:state old)) (= old next))))) (:signals saved-pid)))))

(rf/reg-event-db :editor/undo
  (fn [db _]
    (if-let [item (peek (:undo-stack db))]
      (if (preserves-saved-candidates? db item)
        (-> (restore db item) (assoc :undo-stack (pop (:undo-stack db)))
            (update :redo-stack (fnil conj []) (snapshot db)))
        (assoc db :editor-message "不能撤销已保存的候选、管线绑定或控制关系记录；请使用审核和撤回操作。")) db)))
(rf/reg-event-db :editor/redo
  (fn [db _]
    (if-let [item (peek (:redo-stack db))]
      (if (preserves-saved-candidates? db item)
        (-> (restore db item) (assoc :redo-stack (pop (:redo-stack db)))
            (update :undo-stack (fnil conj []) (snapshot db)))
        (assoc db :editor-message "不能重做会移除已保存候选、管线绑定或控制关系记录的操作。")) db)))
(rf/reg-event-db :editor/field
  (fn [db [_ field value]] (assoc-in db [:editor-form field] value)))

(rf/reg-event-db :editor/toggle-bulk
  (fn [db [_ id checked?]]
    (update db :bulk-selection (fn [selection]
      ((if checked? conj disj) (or selection #{}) id)))))

(rf/reg-event-db :editor/box-mode
  (fn [db [_ enabled?]]
    (assoc db :box-mode (boolean enabled?) :draw-mode nil :connect-pick nil :connect-pick-purpose nil
           :editor-message (if enabled? "在画布空白处拖动框选设备；从左向右全包选，从右向左交叉选。Esc 取消。" "已取消框选。"))))
(rf/reg-event-db :editor/box-complete
  (fn [db [_ ids]]
    (let [valid (set (map :id (get-in db [:case :units]))) selected (set (filter valid ids))]
      (assoc db :box-mode false :bulk-selection selected
             :editor-message (str "已框选 " (count selected) " 台设备；可拖动任一选中设备整体移动，或在模型树中对齐、分布。")))))

(rf/reg-event-db :editor/arrange
  (fn [db [_ operation]]
    (try
      (let [ids (vec (filter (set (map :id (get-in db [:case :units]))) (:bulk-selection db)))
            positions (merge (:measured-positions db) (:positions db))
            result (js->clj (bulk-layout/arrange (clj->js ids) (clj->js positions)
                                                  (clj->js (:measured-sizes db)) operation) :keywordize-keys true)
            positions (into {} (map (fn [[k v]] [(name k) v]) result))]
        (-> db (update :positions merge positions) (update :measured-positions merge positions)
            (assoc :editor-message "已调整图面位置；工艺连接不变，请重新检查布局。")
            (update :generation inc)))
      (catch :default e (assoc db :editor-message (.-message e))))))
(rf/reg-event-db :editor/pick-mode
  (fn [db [_ side purpose]] (assoc db :connect-pick side :connect-pick-purpose purpose :draw-mode nil :box-mode false
                             :editor-message (case side "from" "请在画布点击设备的出口端口。" "to" "请在画布点击设备的入口端口。" "已取消端口选择。"))))
(rf/reg-event-db :editor/picked-port
  (fn [db [_ unit-id graph-port]]
    (let [side (:connect-pick db) prefix (str "port:" unit-id ":")
          port-id (when (and (string? graph-port) (str/starts-with? graph-port prefix)) (subs graph-port (count prefix)))
          unit (first (filter #(= unit-id (:id %)) (get-in db [:case :units])))
          port (first (filter #(= port-id (:id %)) (:ports unit)))
          direction (if (= side "from") "out" "in")
          reconnect? (= :reconnect (:connect-pick-purpose db))
          stream-id (when reconnect? (get-in db [:selected-element :id]))
          occupied? (some (fn [stream] (and (not= stream-id (:id stream))
                         (some #(and (= unit-id (:unit_id %)) (= port-id (:port_id %))) [(:from stream) (:to stream)]))) (get-in db [:case :streams]))]
      (cond
        (nil? side) db
        (not= direction (:direction port)) (assoc db :editor-message "端口方向不匹配，请选择对应的入口或出口。")
        occupied? (assoc db :editor-message "端口已被物流占用，请选择空闲端口。")
        :else (-> (if reconnect?
                    (assoc db (if (= side "from") :from-draft :to-draft) (str unit-id "/" port-id))
                    (assoc-in db [:editor-form (keyword side)] (str unit-id "/" port-id)))
                  (assoc :connect-pick nil :connect-pick-purpose nil
                         :editor-message (str "已选择端口 " unit-id "/" port-id (if reconnect? "；请核对并确认连接变更。" "；请填写物流 ID 和名称后添加。"))))))))

(rf/reg-event-db :editor/cancel-mode
  (fn [db _] (assoc db :draw-mode nil :connect-pick nil :connect-pick-purpose nil :box-mode false :editor-message "已取消当前绘图或端口选择。")))

(rf/reg-event-db :editor/draw-mode
  (fn [db [_ value]] (assoc db :draw-mode value :connect-pick nil :box-mode false :editor-message (when value "在画布空白处按住鼠标绘制，松开完成；线条只是图面标注。"))))
(rf/reg-event-db :editor/select-annotation
  (fn [db [_ id]]
    (let [item (first (filter #(= id (:id %)) (:annotations db)))]
      (assoc db :selected-element {:kind "annotation" :id id}
             :annotation-note-draft (or (if (= "text" (:kind item)) (:text item) (:note item)) "")))))

(rf/reg-event-db :editor/annotation-note-draft
  (fn [db [_ value]] (assoc db :annotation-note-draft value)))

(rf/reg-event-db :editor/apply-annotation-note
  (fn [db _]
    (let [id (get-in db [:selected-element :id]) note (str/trim (or (:annotation-note-draft db) ""))
          item (first (filter #(= id (:id %)) (:annotations db))) text? (= "text" (:kind item))]
      (if (and (= "annotation" (get-in db [:selected-element :kind])) item (<= (count note) 200)
               (or (not text?) (and (true? (get-in db [:editor-server-features :standalone_text]))
                                    (not (str/blank? note)) (not (re-find #"[\r\n]" note)))))
        (-> db (update :annotations #(mapv (fn [x] (if (= id (:id x))
                 (if text? (assoc x :text note) (if (str/blank? note) (dissoc x :note) (assoc x :note note))) x)) %))
            (assoc :editor-message "图面文字或批注已更新；不改变工艺模型。") (update :generation inc))
        (assoc db :editor-message (if (and text? (not (true? (get-in db [:editor-server-features :standalone_text]))))
                                    "当前服务不支持图面文字保存，请更新并重启服务。"
                                    "请选择图面标注；文字须为非空单行且不超过 200 字。"))))))
(defn- annotation-points?
  "检查图面线条点位范围，不创建工艺连接。"
  [points]
  (and (vector? points) (<= 2 (count points) 150)
       (every? #(and (every? number? [(:x %) (:y %)]) (every? js/Number.isFinite [(:x %) (:y %)])
                     (every? (fn [n] (<= -1000000 n 1000000)) [(:x %) (:y %)])) points)))

(rf/reg-event-fx :editor/load-capabilities
  (fn [_ _]
    {:http {:url "/api/health" :success [:editor/capabilities-loaded] :failure [:editor/capabilities-failed]}}))

(rf/reg-event-db :editor/capabilities-loaded
  (fn [db [_ result]] (assoc db :editor-server-features (or (:features result) {}) :editor-features-loaded? true)))

(rf/reg-event-db :editor/capabilities-failed
  (fn [db _] (assoc db :editor-server-features {} :editor-features-loaded? true)))

(rf/reg-event-db :editor/text-draft
  (fn [db [_ value]] (assoc db :editor-text-draft value)))

(rf/reg-event-db :editor/start-text
  (fn [db _]
    (let [text (str/trim (or (:editor-text-draft db) ""))]
      (cond
        (not (true? (get-in db [:editor-server-features :standalone_text])))
        (assoc db :editor-message "当前服务不支持图面文字保存，请更新并重启服务。")
        (and (not (str/blank? text)) (<= (count text) 200) (not (re-find #"[\r\n]" text)))
        (assoc db :draw-mode "text" :box-mode false :connect-pick nil :editor-message "请点击画布空白位置放置文字；Esc 取消。")
        :else (assoc db :editor-message "请先填写不超过 200 字的单行文字。")))))

(rf/reg-event-db :editor/add-text
  (fn [db [_ position]]
    (let [text (str/trim (or (:editor-text-draft db) ""))]
      (if (and (true? (get-in db [:editor-server-features :standalone_text]))
               (= "text" (:draw-mode db)) (annotation-points? [position position])
               (< (count (:annotations db)) 200) (not (str/blank? text)) (<= (count text) 200)
               (not (re-find #"[\r\n]" text)))
        (let [id (str "text-" (random-uuid))]
          (-> db (update :annotations (fnil conj []) {:id id :kind "text" :position position :text text})
              (assoc :draw-mode nil :selected-element {:kind "annotation" :id id} :annotation-note-draft text
                     :editor-message "图面文字已添加；不改变工艺连接。") (update :generation inc)))
        (assoc db :draw-mode nil :editor-message "图面文字无效或数量超过上限。")))))

(rf/reg-event-db :editor/move-text
  (fn [db [_ id before after expected-item]]
    (let [item (first (filter #(= id (:id %)) (:annotations db)))]
      (cond
        (not (true? (get-in db [:editor-server-features :standalone_text])))
        (-> db (assoc :editor-message "当前服务不支持图面文字保存，请更新并重启服务。") (update :generation inc))
        (or (not= "text" (:kind item)) (not= before (:position item))
            (and expected-item (not= expected-item item)))
        (-> db (assoc :editor-message "图面文字已变化，请重新拖动。") (update :generation inc))
        (not (annotation-points? [after after]))
        (-> db (assoc :editor-message "图面文字坐标无效。") (update :generation inc))
        (= before after) db
        :else (-> db (update :annotations #(mapv (fn [x] (if (= id (:id x)) (assoc x :position after) x)) %))
                  (assoc :editor-message "图面文字已移动；不改变工艺连接。") (update :generation inc))))))

(rf/reg-event-db :editor/set-text
  (fn [db [_ id expected-item value]]
    (let [item (first (filter #(= id (:id %)) (:annotations db))) text (if (string? value) (str/trim value) "")]
      (cond
        (not (true? (get-in db [:editor-server-features :standalone_text])))
        (assoc db :editor-message "当前服务不支持图面文字保存，请更新并重启服务。")
        (or (not= "text" (:kind item)) (not= expected-item item))
        (assoc db :editor-message "图面文字已变化，请重新生成提案。")
        (or (str/blank? text) (> (count text) 200) (re-find #"[\r\n]" text))
        (assoc db :editor-message "文字须为不超过 200 字的单行。")
        :else (-> db (update :annotations #(mapv (fn [x] (if (= id (:id x)) (assoc x :text text) x)) %))
                  (assoc :annotation-note-draft text :editor-message "图面文字已更新；不改变工艺连接。")
                  (update :generation inc))))))

(rf/reg-event-db :editor/move-annotation
  (fn [db [_ id before after]]
    (let [item (first (filter #(= id (:id %)) (:annotations db)))]
      (cond
        (or (nil? item) (not= before (:points item)))
        (-> db (assoc :editor-message "线条已变化，请重新拖动。") (update :generation inc))
        (not (annotation-points? after))
        (-> db (assoc :editor-message "线条坐标无效，请重新拖动。") (update :generation inc))
        (= before after) db
        :else (-> db (update :annotations #(mapv (fn [x] (if (= id (:id x)) (assoc x :points after) x)) %))
                  (assoc :editor-message "图面线条已移动；不改变工艺连接。") (update :generation inc))))))

(rf/reg-event-db :editor/add-annotation
  (fn [db [_ points]]
    (if (and (annotation-points? points) (< (count (:annotations db)) 200))
      (-> db (update :annotations (fnil conj []) {:id (str "mark-" (random-uuid)) :kind "polyline" :points points})
          (assoc :draw-mode nil :editor-message "图面线条已添加；不代表工艺物流。") (update :generation inc))
      (assoc db :draw-mode nil :editor-message "线条无效或数量超过上限。"))))

(def apply-edit
  (fn [db [_ edit]]
    (try
      (if (= (:action edit) "delete-annotation")
        (if-let [item (first (filter #(= (:id edit) (:id %)) (:annotations db)))]
          (-> db (update :annotations #(filterv (fn [x] (not= (:id x) (:id edit))) %))
              (assoc :selected-element nil :editor-message (if (= "text" (:kind item)) "图面文字已删除。" "图面线条已删除。")) (update :generation inc))
          (assoc db :editor-message "请选择图面标注。"))
        (let [model (js->clj (model-editor/applyEdit (clj->js (:case db)) (clj->js (:pid db)) (clj->js (:mapping db)) (clj->js edit)) :keywordize-keys true)
              id (:id edit) action (:action edit)]
          (-> db (assoc :case model :selected-element nil :error nil :editor-message "工艺对象已修改；请核对连接并保存图纸版本。")
              (cond-> (= action "delete-unit") (update :positions dissoc (str "unit:" id))
                      (= action "delete-stream") (update :positions dissoc (str "boundary:in:" id) (str "boundary:out:" id))
                      (= action "delete-stream") (update :routes dissoc (str "stream:" id))
                      (and (= action "delete-stream") (map? (:pid_routes db))) (update :pid_routes dissoc (str "stream:" id))
                      (= action "delete-stream") (update :label_offsets dissoc (str "stream:" id))
                      (:pid db) (update-in [:pid :items] #(mapv (fn [x] (if (contains? #{"confirmed" "rejected"} (:status x)) (assoc x :status "needs-review" :reviewer nil) x)) %)))
              (update :generation inc))))
      (catch :default e (assoc db :editor-message (.-message e))))))

(rf/reg-event-db :editor/apply apply-edit)

(defn- field [form key label placeholder]
  [:label.form-field label [:input {:value (get form key "") :placeholder placeholder
                                   :on-change #(rf/dispatch-sync [:editor/field key (.. % -target -value)])}]])
(defn- side-field [form key label default]
  [:label.form-field label [:select {:value (get form key default) :on-change #(rf/dispatch-sync [:editor/field key (.. % -target -value)])}
                            (for [[v l] [["left" "左"] ["right" "右"] ["top" "上"] ["bottom" "下"]]] ^{:key v} [:option {:value v} l])]])
(defn- endpoint [value]
  (when (and (string? value) (not= value "boundary"))
    (let [[u p] (str/split value #"/" 2)] {:unit_id u :port_id p})))
(defn- endpoint-select [model form field label direction]
  [:label.form-field label
   [:select {:value (get form field "boundary") :on-change #(rf/dispatch-sync [:editor/field field (.. % -target -value)])}
    [:option {:value "boundary"} "界外"]
    (for [unit (:units model) port (:ports unit) :when (= direction (:direction port))]
      ^{:key (str (:id unit) "/" (:id port))}
      [:option {:value (str (:id unit) "/" (:id port))} (str (or (:tag unit) (:name unit)) " / " (:id port))])]])

(defn panel [db]
  (let [f (:editor-form db) selected (:selected-element db)
        selected-annotation (first (filter #(= (:id selected) (:id %)) (:annotations db)))]
    [:section.editor-tools
     [:div.editor-heading "网页绘图工具"]
     (when-not (drag/editable-version? db) [:p.table-notice {:role "status"} "当前查看历史版本；请先恢复为最新版本后再编辑。"])
     [:div.editor-toolbar
      [:button {:disabled (empty? (:undo-stack db)) :on-click #(rf/dispatch [:editor/undo])} "撤销"]
      [:button {:disabled (empty? (:redo-stack db)) :on-click #(rf/dispatch [:editor/redo])} "重做"]
      (for [[mode label] [["line" "画直线"] ["rect" "画矩形"] ["pen" "自由画线"]]]
        ^{:key mode} [:button {:disabled (not (drag/editable-version? db)) :class (when (= mode (:draw-mode db)) "active")
                               :on-click #(rf/dispatch [:editor/draw-mode (when (not= mode (:draw-mode db)) mode)])} label])
      [:button {:disabled (or (nil? selected) (not (drag/editable-version? db)))
                :on-click #(when (js/confirm (str "确定删除选中的" (case (:kind selected) "unit" "设备" "stream" "物流" (if (= "text" (:kind selected-annotation)) "图面文字" "图面线条")) "？"))
                             (rf/dispatch [:editor/apply {:action (case (:kind selected) "unit" "delete-unit" "stream" "delete-stream" "delete-annotation") :id (:id selected)}]))} "删除选中"]]
     (when selected [:p.hint (str "已选择：" (case (:kind selected) "unit" "设备" "stream" "物流" (if (= "text" (:kind selected-annotation)) "图面文字" "图面线条")) " · " (:id selected))])
     [:div.editor-form
      [:label.form-field "新增图面文字"
       [:input {:value (or (:editor-text-draft db) "") :max-length 200 :placeholder "填写文字后点击画布放置"
                :on-change #(rf/dispatch-sync [:editor/text-draft (.. % -target -value)])}]]
      [:button {:disabled (or (not (drag/editable-version? db)) (not (true? (get-in db [:editor-server-features :standalone_text]))))
                :class (when (= "text" (:draw-mode db)) "active") :on-click #(rf/dispatch [:editor/start-text])} "放置文字"]
      (when-not (true? (get-in db [:editor-server-features :standalone_text]))
        [:p.hint (if (:editor-features-loaded? db) "当前服务不支持图面文字保存，请更新并重启服务。" "正在检查服务的文字保存能力…")])]
     (when (= "annotation" (:kind selected))
       [:div.editor-form
        [:label.form-field (if (= "text" (:kind selected-annotation)) "修改图面文字" "图面审查批注（最多 200 字）")
         [:textarea {:value (or (:annotation-note-draft db) "") :max-length 200
                     :on-change #(rf/dispatch-sync [:editor/annotation-note-draft (.. % -target -value)])}]]
        [:button {:on-click #(rf/dispatch [:editor/apply-annotation-note])} "保存批注到草稿"]])
     [:p.hint "画线、矩形和批注仅是图面审查标记，不能作为物流连接；可在 PFD 上拖动或选择后删除。工艺物流请使用下方新增物流。"]
     (when-let [message (:editor-message db)] [:p.editor-message {:role "status"} message])
     [:details
      [:summary "新增设备"]
      [:div.editor-form
       [field f :unit-id "设备 ID" "例如 filter-01"]
       [field f :unit-name "设备名称" "例如 过滤器"]
       [field f :unit-tag "设备位号（可留空）" "例如 F-101"]
       [:label.form-field "设备类型" [:select {:value (get f :unit-type "other") :on-change #(rf/dispatch-sync [:editor/field :unit-type (.. % -target -value)])}
                              (for [{:keys [value label]} (state/all-kinds db)] ^{:key value} [:option {:value value} label])]]
       [:p.hint "请填写需要的端口 ID 及图面方位；至少填写一个。未填写的端口不会自动创建。"]
       [field f :in-id "入口端口 ID（可留空）" "例如 in"] [side-field f :in-side "入口图面方位" "left"]
       [field f :out-id "出口端口 ID（可留空）" "例如 out"] [side-field f :out-side "出口图面方位" "right"]
       [:button.primary {:on-click #(rf/dispatch [:editor/apply {:action "add-unit" :id (:unit-id f) :name (:unit-name f) :tag (:unit-tag f) :type (get f :unit-type "other")
                                            :ports (vec (concat (when-not (str/blank? (:in-id f)) [{:id (:in-id f) :direction "in" :side (get f :in-side "left")}])
                                                                (when-not (str/blank? (:out-id f)) [{:id (:out-id f) :direction "out" :side (get f :out-side "right")}])))}])} "添加设备"]]]
     [:details
      [:summary "维护设备端口"]
      [:div.editor-form
       [:label.form-field "选择设备" [:select {:value (get f :port-unit (get-in db [:case :units 0 :id]))
                                             :on-change #(rf/dispatch-sync [:editor/field :port-unit (.. % -target -value)])}
                               (for [unit (get-in db [:case :units])] ^{:key (:id unit)} [:option {:value (:id unit)} (str (or (:tag unit) (:name unit)) " / " (:id unit))])]]
       [field f :port-id "端口 ID" "例如 inlet-2"]
       [:label.form-field "端口方向" [:select {:value (get f :port-direction "in") :on-change #(rf/dispatch-sync [:editor/field :port-direction (.. % -target -value)])}
                                 [:option {:value "in"} "入口"] [:option {:value "out"} "出口"]]]
       [side-field f :port-side "端口图面方位" "left"]
       [:button {:on-click #(rf/dispatch [:editor/apply {:action "add-port" :unit_id (get f :port-unit (get-in db [:case :units 0 :id]))
                                                        :id (:port-id f) :direction (get f :port-direction "in") :side (get f :port-side "left")}])} "添加端口"]
       [:p.hint "删除端口前须先解除其所有物流连接；设备至少保留一个端口。"]
       [:button {:on-click #(rf/dispatch [:editor/apply {:action "delete-port" :unit_id (get f :port-unit (get-in db [:case :units 0 :id])) :id (:port-id f)}])} "按 ID 删除端口"]]]
     [:details
      [:summary "新增物流 / 连接端口"]
      [:div.editor-form
       [field f :stream-id "物流 ID" "例如 feed-02"] [field f :stream-name "物流名称" "例如 进料"] [field f :stream-tag "物流位号（可留空）" "例如 S-102"]
       [endpoint-select (:case db) f :from "来源（出口）" "out"]
       [:button {:on-click #(rf/dispatch [:editor/pick-mode "from"])} "在画布选择出口端口"]
       [endpoint-select (:case db) f :to "去向（入口）" "in"]
       [:button {:on-click #(rf/dispatch [:editor/pick-mode "to"])} "在画布选择入口端口"]
       (when (:connect-pick db) [:button {:on-click #(rf/dispatch [:editor/pick-mode nil])} "取消端口选择"])
       [:p.hint "必须至少连接一台设备；同一端口不能重复使用。工况和组成为待定。"]
       [:button.primary {:on-click #(rf/dispatch [:editor/apply {:action "add-stream" :id (:stream-id f) :name (:stream-name f) :tag (:stream-tag f)
                                                           :from (endpoint (get f :from "boundary")) :to (endpoint (get f :to "boundary"))}])} "添加物流"]]]]))
