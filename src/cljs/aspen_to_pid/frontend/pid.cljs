(ns aspen-to-pid.frontend.pid
  "维护 P&ID 候选草稿、布局及人工审核。"
  (:require [aspen-to-pid.frontend.engineering-library :as library]
            [aspen-to-pid.frontend.review :as engineering]
            [aspen-to-pid.distillation-review :as review]
            [aspen-to-pid.frontend.sheet-book :as book]
            [aspen-to-pid.frontend.pid-drag :as pid-drag]
            [aspen-to-pid.frontend.pfd-controls :as controls]
            [aspen-to-pid.frontend.sheet-frame :as frame]
            [aspen-to-pid.frontend.pid-canvas :as canvas]
            [aspen-to-pid.frontend.canvas :as shared]
            [aspen-to-pid.frontend.remote :as remote]
            [aspen-to-pid.sheet-snapshot :as sheet-snapshot]
            ["./customer-symbols.js" :as customer-symbols]
            ["./pump-station.js" :as pump-station]
            ["./continuous-candidate.js" :as continuous]
            [clojure.string :as str]
            [re-frame.core :as rf]))

(defn capture-before-exit! [] (canvas/capture-before-exit!))

(def ^:private status-labels
  {"proposed" "待审核" "confirmed" "已确认候选" "rejected" "已拒绝" "needs-review" "待复核"})

(defn- candidate
  "按 ID 查找当前候选。"
  [db id]
  (first (filter #(= id (:id %)) (get-in db [:pid :items]))))

(defn- change-item
  "更新一个候选并保留其他对象及顺序。"
  [db id f]
  (update-in db [:pid :items] #(mapv (fn [item] (if (= id (:id item)) (f item) item)) %)))

(defn- field-values
  "提取影响候选工程语义的字段。"
  [item]
  (merge {:specification nil :specification_basis nil :symbol_code nil :pfd_anchor nil :equipment_anchor nil :symbol nil}
         (select-keys item [:function :tag :stream_id :note :specification :specification_basis :symbol_code :pfd_anchor :equipment_anchor :symbol])))

(def ^:private customer-symbol-options (conj (js->clj customer-symbols/symbols :keywordize-keys true) {:file 1 :name "蒸汽疏水阀"}))

(defn- symbol-option-value [file name] (str file ":" name))

(defn- parse-symbol-option
  [v]
  (when-not (str/blank? (or v ""))
    (let [[file name] (str/split v #":" 2)]
      (when (and (re-matches #"[12]" (or file "")) (seq name)) {:file (parse-long file) :name name}))))

(defn- valid-symbol?
  "图形引用来自客户图例，可为空（阀门默认截止阀、仪表默认圆形）。"
  [symbol]
  (or (nil? symbol)
      (and (map? symbol) (contains? #{1 2} (:file symbol)) (string? (:name symbol))
           (<= (count (:name symbol)) 100))))

(defn- valid-tag?
  "位号可待定；已填写时在全部候选中不重复。"
  [db item]
  (let [tag (:tag item)]
    (or (nil? tag)
        (and (not (str/blank? tag)) (<= (count tag) 80)
             (not-any? #(and (not= (:id item) (:id %)) (:tag %)
                             (= (str/lower-case tag) (str/lower-case (:tag %))))
                       (concat (get-in db [:pid :items])
                               (filter #(= "relief" (:kind %)) (get-in db [:pid :utilities]))))))))

(rf/reg-event-db :pid/error
                 (fn [db [_ message]] (assoc-in db [:pid-ui :message] message)))

(rf/reg-event-db :pid/label-result
                 (fn [db [_ result]] (assoc-in db [:pid-ui :label-check] result)))

(rf/reg-event-db :pid/placement-warning
                 (fn [db [_ ids budget-exceeded]]
                   (assoc-in db [:pid-ui :placement-warning]
                             (when (seq ids)
                               (str (when budget-exceeded "自动避让达到计算上限，未完成。 ")
                                    "有 " (count ids) " 个候选需要调整或核对："
                                    (str/join "、" (take 3 ids)) (when (> (count ids) 3) "等") "；请检查接点和布局。")))))

(rf/reg-event-fx :pid/generate
                 (fn [{:keys [db]} _]
                   (let [{:keys [drawing-id drawing-base drawing-head drawing-saved]} (:remote db)]
                     (cond
                       (or (nil? drawing-id) (nil? drawing-base)) {:db (assoc-in db [:pid-ui :message] "请先保存或打开图纸版本。")}
                       (not= drawing-base drawing-head) {:db (assoc-in db [:pid-ui :message] "请先打开或恢复最新图纸版本。")}
                       (not= (remote/drawing-snapshot db) drawing-saved) {:db (assoc-in db [:pid-ui :message] "请先保存当前画布和工艺修改。")}
                       (:pid db) {:db (assoc-in db [:pid-ui :message] "已有 P&ID 候选，不能覆盖；可逐项修改或拒绝。")}
                       :else {:db (update db :pid-ui merge {:busy? true :message "正在生成候选…"})
                              :http {:url (str "/api/drawings/" drawing-id "/versions/" drawing-base "/pid-candidates")
                                     :success [:pid/generated drawing-id drawing-base (remote/drawing-snapshot db)]
                                     :failure [:pid/generate-failed]}}))))

(rf/reg-event-db :pid/generate-failed
                 (fn [db [_ error]]
                   (update db :pid-ui merge {:busy? false :message (get-in error [:error :message] "候选生成失败")})))

(rf/reg-event-db :pid/generated
                 (fn [db [_ id version before result]]
                   (if (and (= id (get-in db [:remote :drawing-id])) (= version (get-in db [:remote :drawing-base]))
                            (= before (remote/drawing-snapshot db)) (nil? (:pid db)))
                     (-> db (assoc :pid (:pid result)) (update :pid-ui-revision (fnil inc 0))
                         (assoc :pid-ui {:busy? false :message (str "已生成候选草稿，依据图纸 V" version
                           (when-let [items (seq (get-in result [:session_basis :materials]))] (str " 及 " (count items) " 条会话资料")) "，请逐项核对。")}))
                     (update db :pid-ui merge {:busy? false :message "生成期间图纸发生变化，未覆盖当前草稿。"}))))

(rf/reg-event-db :pid/select
                 (fn [db [_ id]]
                   (if-let [item (candidate db id)]
                     (update db :pid-ui merge {:selected id :draft (field-values item) :message nil}) db)))
(rf/reg-event-db :pid/field
                 (fn [db [_ key value]] (assoc-in db [:pid-ui :draft key] value)))
(rf/reg-event-db :pid/reviewer
                 (fn [db [_ value]] (assoc-in db [:pid-ui :reviewer] value)))
(rf/reg-event-db :pid/new-stream
                 (fn [db [_ value]] (assoc-in db [:pid-ui :new-stream] value)))

(rf/reg-event-db :pid/line-select
                 (fn [db [_ stream-id]]
                   (let [line (first (filter #(= stream-id (:stream_id %)) (get-in db [:pid :lines])))]
                     (assoc-in db [:pid-ui :line-form]
                               (merge {:stream_id stream-id}
                                      (select-keys line [:fluid_code :dn :pipe_class :insulation :basis]))))))

(rf/reg-event-db :pid/line-field
                 (fn [db [_ key value]] (assoc-in db [:pid-ui :line-form key] value)))

(defn- line-values
  "整理管线号字段录入；未填项保持 nil（待定）。"
  [form]
  (let [trim #(not-empty (str/trim (or % "")))]
    {:stream_id (:stream_id form)
     :fluid_code (trim (:fluid_code form)) :dn (trim (:dn form))
     :pipe_class (trim (:pipe_class form)) :insulation (trim (:insulation form))
     :basis (trim (:basis form))}))

(rf/reg-event-db :pid/apply-line
                 (fn [db _]
                   (let [{:keys [stream_id fluid_code dn pipe_class insulation basis] :as values}
                         (update (line-values (get-in db [:pid-ui :line-form])) :stream_id
                                 #(or % (get-in db [:case :streams 0 :id])))
                         fields [fluid_code dn pipe_class insulation]
                         lines (get-in db [:pid :lines] [])
                         line (merge {:stream_id stream_id} (into {} (filter second) {:fluid_code fluid_code :dn dn :pipe_class pipe_class :insulation insulation}) {:basis basis})]
                     (cond
                       (nil? (:pid db)) (assoc-in db [:pid-ui :message] "请先生成候选。")
                       (not (true? (get-in db [:editor-server-features :pid_line_fields])))
                       (assoc-in db [:pid-ui :message] "当前服务不支持管线号字段，请更新并重启服务。")
                       (not (some #(= stream_id (:id %)) (get-in db [:case :streams])))
                       (assoc-in db [:pid-ui :message] "请选择有效的物流。")
                       (not-any? some? fields)
                       (assoc-in db [:pid-ui :message] "介质代号、DN、管道等级、隔热代号至少填写一项；未填项保持待定。")
                       (some #(> (count (or % "")) 100) fields)
                       (assoc-in db [:pid-ui :message] "管线号字段每项不超过 100 字。")
                       (or (nil? basis) (> (count basis) 500))
                       (assoc-in db [:pid-ui :message] "请填写不超过 500 字的字段依据。")
                       :else
                       (let [next-lines (if (some #(= stream_id (:stream_id %)) lines)
                                          (mapv #(if (= stream_id (:stream_id %)) line %) lines)
                                          (conj lines line))]
                         (-> db (assoc-in [:pid :lines] next-lines)
                             (update :pid #(assoc % :schema_version (if (:utilities %) "0.4.0" "0.3.0")))
                             (update-in [:pid :signals] #(or % []))
                             (update :pid-ui-revision (fnil inc 0))
                             (update :pid-ui merge {:line-form values
                                                    :message "管线号字段已应用；图面编号框将显示已录入项，未填项仍待定。请保存图纸版本。"})))))))

(defn- utility-values
  "整理公用工程候选录入。"
  [form]
  (let [trim #(not-empty (str/trim (or % "")))]
    {:unit_id (:unit_id form) :fluid_code (some-> (trim (:fluid_code form)) str/upper-case) :basis (trim (:basis form))}))

(rf/reg-event-db :pid/utility-field
                 (fn [db [_ key value]] (assoc-in db [:pid-ui :utility-form key] value)))

(rf/reg-event-db :pid/apply-utility
                 (fn [db [_ id]]
                   (let [{:keys [unit_id fluid_code basis]} (update (utility-values (get-in db [:pid-ui :utility-form]))
                                                                    :unit_id #(or % (get-in db [:case :units 0 :id])))
                         utilities (get-in db [:pid :utilities] [])]
                     (cond
                       (nil? (:pid db)) (assoc-in db [:pid-ui :message] "请先生成候选。")
                       (not (true? (get-in db [:editor-server-features :pid_utilities])))
                       (assoc-in db [:pid-ui :message] "当前服务不支持公用工程候选，请更新并重启服务。")
                       (not (some #(= unit_id (:id %)) (get-in db [:case :units])))
                       (assoc-in db [:pid-ui :message] "请选择有效的设备。")
                       (or (nil? fluid_code) (not (re-matches #"[A-Za-z0-9][A-Za-z0-9-]{0,19}" fluid_code)))
                       (assoc-in db [:pid-ui :message] "介质代号须为 1–20 位字母、数字或短横线，如 CW、STM、N2。")
                       (or (nil? basis) (> (count basis) 500))
                       (assoc-in db [:pid-ui :message] "请填写不超过 500 字的关联依据。")
                       (>= (count utilities) 300) (assoc-in db [:pid-ui :message] "公用工程候选数量已达上限。")
                       :else
                       (-> db (update-in [:pid :utilities] (fnil conj [])
                                         {:id id :fluid_code fluid_code :unit_id unit_id :basis basis :position nil})
                           (update :pid (fn [p] (-> p (assoc :schema_version "0.4.0")
                                                       (update :signals #(or % [])) (update :lines #(or % [])))))
                           (update :pid-ui-revision (fnil inc 0))
                           (update :pid-ui merge {:utility-form {:unit_id unit_id}
                                                  :message "已新增公用工程候选（仅声明与设备的关联，非接管）；请审核后保存图纸版本。"}))))))

(rf/reg-event-db :pid/move-utility
                 (fn [db [_ id x y context]]
                   (let [current (first (filter #(= id (:id %)) (get-in db [:pid :utilities])))]
                     (if (and current (= current (:before context)) (pid-drag/current? db context)
                              (pid-drag/point? x y))
                       (-> db (update-in [:pid :utilities]
                                         #(mapv (fn [u] (if (= id (:id u)) (assoc u :position {:x x :y y}) u)) %))
                           (update :pid-ui-revision (fnil inc 0)))
                       (pid-drag/reject db context "公用工程对象已变化或版本不可编辑，请重新打开后重试。")))))

(rf/reg-event-db :pid/move-relief
                 (fn [db [_ id x y unit-x unit-y context]]
                   (let [current (first (filter #(= id (:id %)) (get-in db [:pid :utilities])))
                         dx (- x unit-x) dy (- y unit-y)]
                     (if (and (= "relief" (:kind current)) (= current (:before context))
                              (pid-drag/current? db context) (pid-drag/point? x y)
                              (pid-drag/point? unit-x unit-y) (<= -1000 dx 1000) (<= -1000 dy 1000))
                       (-> db (update-in [:pid :utilities]
                                         #(mapv (fn [u] (if (= id (:id u)) (assoc u :valve_offset {:x dx :y dy}) u)) %))
                           (update :pid-ui-revision (fnil inc 0)))
                       (pid-drag/reject db context "泄放候选已变化或位置无效，请重新打开后重试。")))))

(rf/reg-event-db :pid/relief-tag
                 (fn [db [_ id value]]
                   (let [current (first (filter #(= id (:id %)) (get-in db [:pid :utilities])))
                         tag (not-empty (str/trim (or value ""))) updated (assoc current :tag tag)]
                     (if (and (= "relief" (:kind current)) (pid-drag/editable-version? db)
                              (true? (get-in db [:editor-server-features :pid_relief_candidates])) (valid-tag? db updated))
                       (-> db (update-in [:pid :utilities]
                                         #(mapv (fn [u] (if (= id (:id u)) updated u)) %))
                           (update :pid-ui-revision (fnil inc 0)))
                       (assoc-in db [:pid-ui :message] "泄放候选位号无效或重复。")))))

(rf/reg-event-db :pid/relief-destination
  (fn [db [_ uid value]]
    (if (and (string? value) (<= (count value) 24) (pid-drag/editable-version? db))
      (-> db (update-in [:pid :utilities]
                        #(mapv (fn [u] (if (and (= uid (:id u)) (= "relief" (:kind u)))
                                         (if (str/blank? value) (dissoc u :destination) (assoc u :destination (str/trim value))) u)) %))
          (update :pid-ui-revision (fnil inc 0))) db)))

(rf/reg-event-db :pid/utility-tap
                 (fn [db [_ id key value]]
                   (let [utility (first (filter #(= id (:id %)) (get-in db [:pid :utilities])))
                         valid? (case key
                                  :side (contains? #{"left" "right" "top" "bottom"} value)
                                  :fraction (and (number? value) (js/Number.isFinite value) (<= 0.05 value 0.95))
                                  false)]
                     (if (and (:direction utility) valid? (pid-drag/editable-version? db))
                       (-> db (update-in [:pid :utilities]
                                         #(mapv (fn [u] (if (= id (:id u)) (assoc-in u [:tap key] value) u)) %))
                           (update :pid-ui-revision (fnil inc 0))) db))))

(rf/reg-event-db :pid/remove-utility
                 (fn [db [_ id]]
                   (cond
                     (some #(and (= "utility" (:source_kind %)) (= id (:source_id %))) (get-in db [:pid :interlocks]))
                     (assoc-in db [:pid-ui :message] "这条管线是保护联锁的测量来源，须保留其对象关联。")
                     (some #(= (str "utility:" id) (:stream_id %)) (get-in db [:pid :items]))
                     (assoc-in db [:pid-ui :message] "此管线仍有关联阀门或仪表，不能删除；请保留候选并审核关联对象。")
                     (and (:pid db) (true? (get-in db [:editor-server-features :pid_utilities])))
                     (-> db (update-in [:pid :utilities] #(vec (remove (fn [utility] (= id (:id utility))) %)))
                         (update :pid-ui-revision (fnil inc 0))
                         (update :pid-ui merge {:message "已移除公用工程候选；已保存版本中的记录保留在历史中。"}))
                     :else db)))

(rf/reg-event-db :pid/remove-line
                 (fn [db [_ stream-id]]
                   (if (and (:pid db) (true? (get-in db [:editor-server-features :pid_line_fields])))
                     (-> db (update-in [:pid :lines] #(vec (remove (fn [line] (= stream-id (:stream_id line))) %)))
                         (update :pid-ui-revision (fnil inc 0))
                         (update :pid-ui merge {:line-form {:stream_id stream-id}
                                                :message "已清除该物流的管线号字段，图面恢复待定；已保存版本中的记录保留在历史中。"}))
                     db)))

(rf/reg-event-db :pid/move
                 (fn [db [_ context id x y]]
                   (let [item (candidate db id)]
                     (if (and (pid-drag/current? db context) (pid-drag/supported? db) (= (str "pid:" id) (:node-id context))
                              item (= item (:before context)) (pid-drag/point? x y))
                       (change-item db id #(assoc % :position {:x x :y y}))
                       (pid-drag/reject db context "图纸或候选已变化，或坐标无效；本次 P&ID 拖动未应用。")))))

(rf/reg-event-db :pid/add
                 (fn [db [_ kind id bind?]]
                   (let [stream-id (or (get-in db [:pid-ui :new-stream]) (get-in db [:case :streams 0 :id]))
                         item (controls/pipe-item id kind stream-id (if (= kind "valve") "阀门候选" "仪表候选")
                                                 "人工新增候选，规格和必要性待审核"
                                                 (when bind? {:distance 0.5 :offset (if (= kind "valve") 0 -65)}))]
                     (if (and (:pid db) stream-id (< (count (get-in db [:pid :items])) 600)
                              (or (not bind?) (true? (get-in db [:editor-server-features :pfd_control_objects]))))
                       (-> db (update-in [:pid :items] conj item) (update :pid-ui-revision (fnil inc 0))
                           (update :pid-ui merge {:selected id :draft (field-values item) :message "已新增候选，请审核并保存图纸版本。"}))
                       (assoc-in db [:pid-ui :message] "请先生成 P&ID，且候选总数不能超过 600。")))))

(rf/reg-event-db :pid/apply-fields
                 (fn [db _]
                   (let [id (get-in db [:pid-ui :selected]) old (candidate db id) draft (get-in db [:pid-ui :draft])
                         function (str/trim (or (:function draft) "")) raw-tag (str/trim (or (:tag draft) ""))
                         code (not-empty (str/upper-case (str/trim (or (:symbol_code draft) ""))))
                         specification (not-empty (str/trim (or (:specification draft) "")))
                         specification-basis (not-empty (str/trim (or (:specification_basis draft) "")))
                         values {:function function :tag (when-not (str/blank? raw-tag) raw-tag)
                                 :stream_id (:stream_id draft) :note (or (:note draft) "")
                                 :specification specification :specification_basis specification-basis
                                 :symbol_code code :pfd_anchor (:pfd_anchor old) :equipment_anchor (:equipment_anchor old) :symbol (:symbol draft)}
                         updated (merge old values)
                         changed? (not= (field-values old) values)
                         reset? (and changed? (contains? #{"confirmed" "rejected"} (:status old)))
                         updated (cond-> updated reset? (assoc :status "needs-review" :reviewer nil))]
                     (cond
                       (nil? old) db
                       (and (= {:file 1 :name "蒸汽疏水阀"} (:symbol values))
                            (or (not= "valve" (:kind old))
                                (not (str/starts-with? (or (:stream_id values) "") "utility:"))))
                       (assoc-in db [:pid-ui :message] "蒸汽疏水阀图例目前仅支持 P&ID 公用工程候选管线。")
                       (or (str/blank? function) (> (count function) 100) (> (count (:note values)) 500)
                           (and code (or (not= "instrument" (:kind old)) (not (re-matches #"[A-Z0-9-]{1,12}" code))))
                           (not= (some? specification) (some? specification-basis))
                           (> (count (or specification "")) 500) (> (count (or specification-basis "")) 500)
                           (not (or (some #(= (:id %) (:stream_id values)) (get-in db [:case :streams]))
                                    (some #(and (:direction %) (= (str "utility:" (:id %)) (:stream_id values)))
                                          (get-in db [:pid :utilities])))))
                       (assoc-in db [:pid-ui :message] "请填写有效功能和关联物流；规格或量程与其依据须同时填写。")
                       (not (valid-symbol? (:symbol values))) (assoc-in db [:pid-ui :message] "图形选择无效。")
                       (not (valid-tag? db updated)) (assoc-in db [:pid-ui :message] "位号无效或与其他候选重复（含已拒绝项）。")
                       :else (-> db (change-item id (constantly updated)) (update :pid-ui-revision (fnil inc 0))
                                 (update :pid-ui merge {:draft (field-values updated)
                                                        :message (if reset? "工程语义已修改，候选退回待复核。" "字段已应用，请保存图纸版本。")})
                                 (cond-> changed? (controls/invalidate-related id)))))))

(rf/reg-event-db :pid/signal-field
                 (fn [db [_ key value]] (assoc-in db [:pid-ui :signal-form key] value)))

(rf/reg-event-db :pid/signal-withdrawal-field
                 (fn [db [_ id value]] (assoc-in db [:pid-ui :signal-withdrawal id] value)))

(rf/reg-event-db :pid/signal-page
                 (fn [db [_ page]]
                   (let [last-page (max 0 (quot (max 0 (dec (count (get-in db [:pid :signals] [])))) 20))]
                     (if (and (integer? page) (<= 0 page last-page)) (assoc-in db [:pid-ui :signal-page] page) db))))

(defn- invalidate-signal-candidates [db signal]
  (let [ids #{(:source_id signal) (:target_id signal)}]
    (update-in db [:pid :items]
               #(mapv (fn [item] (if (and (contains? ids (:id item)) (contains? #{"confirmed" "rejected"} (:status item)))
                                   (assoc item :status "needs-review" :reviewer nil) item)) %))))

(def add-signal
                 (fn [db [_ id]]
                   (let [{:keys [source target basis signal_type source_terminal target_terminal detail_basis]} (get-in db [:pid-ui :signal-form])
                         basis (str/trim (or basis "")) source-item (candidate db source) target-item (candidate db target)
                         signal-type (not-empty (str/trim (or signal_type ""))) source-terminal (not-empty (str/trim (or source_terminal "")))
                         target-terminal (not-empty (str/trim (or target_terminal ""))) detail-basis (not-empty (str/trim (or detail_basis "")))
                         has-details? (boolean (or signal-type source-terminal target-terminal))
                         details-input? (or has-details? detail-basis)
                         signals (get-in db [:pid :signals] []) items (get-in db [:pid :items])
                         ambiguous? (not= (count items) (count (set (map #(str/lower-case (:id %)) items))))
                         same-pair? (some #(and (= "draft" (:state %)) (= (some-> source str/lower-case) (some-> (:source_id %) str/lower-case))
                                                (= (some-> target str/lower-case) (some-> (:target_id %) str/lower-case))) signals)
                         signal (cond-> {:id id :source_id source :target_id target :basis basis :state "draft" :withdrawal_basis nil}
                                  has-details? (assoc :details {:signal_type signal-type :source_terminal source-terminal :target_terminal target-terminal :basis detail-basis}))]
                     (cond
                       (nil? (:pid db)) (assoc-in db [:pid-ui :message] "请先生成候选。")
                       (or (nil? source-item) (nil? target-item) (= (some-> source str/lower-case) (some-> target str/lower-case))
                           (= "rejected" (:status source-item)) (= "rejected" (:status target-item)))
                       (assoc-in db [:pid-ui :message] "请选择两个不同且未拒绝的候选作为起点和终点。")
                       ambiguous? (assoc-in db [:pid-ui :message] "候选 ID 存在大小写歧义，请先处理。")
                       (or (str/blank? basis) (> (count basis) 500)) (assoc-in db [:pid-ui :message] "请填写信号关系依据。")
                       (and details-input? (not (true? (get-in db [:editor-server-features :pid_signal_details]))))
                       (assoc-in db [:pid-ui :message] "当前服务不支持信号详情，请更新并重启服务。")
                       (and details-input? (or (not has-details?) (nil? detail-basis) (> (count detail-basis) 500)
                                               (some #(> (count (or % "")) 100) [signal-type source-terminal target-terminal])))
                       (assoc-in db [:pid-ui :message] "信号类型或接点与详情依据须同时填写；详情不超过 100 字，依据不超过 500 字。")
                       (or same-pair? (>= (count signals) 600)) (assoc-in db [:pid-ui :message] "相同方向的信号草稿已存在，或关系数量已达上限。")
                       (some #(= (str/lower-case (:id %)) (str/lower-case id)) signals) (assoc-in db [:pid-ui :message] "信号关系 ID 已存在。")
                       :else (-> db (update :pid #(assoc % :schema_version (if (contains? #{"0.3.0" "0.4.0"} (:schema_version %)) (:schema_version %) "0.2.0"))) (update-in [:pid :signals] (fnil conj []) signal)
                                 (invalidate-signal-candidates signal)
                                 (update :pid-ui-revision (fnil inc 0))
                                 (update :pid-ui merge {:signal-form {} :signal-page (quot (count signals) 20)
                                                        :message "已新增信号关系草稿，相关已决定候选退回待复核；未填写的详情仍待定，请保存。"}))))))

(rf/reg-event-db :pid/add-signal add-signal)

(rf/reg-event-db :pid/start-signal-edit
  (fn [db [_ id]]
    (if-let [signal (first (filter #(and (= id (:id %)) (= "draft" (:state %))) (get-in db [:pid :signals])))]
      (let [details (:details signal)]
        (update db :pid-ui merge {:editing-signal id
          :signal-form {:source (:source_id signal) :target (:target_id signal) :basis (:basis signal)
                        :signal_type (:signal_type details) :source_terminal (:source_terminal details)
                        :target_terminal (:target_terminal details) :detail_basis (:basis details)}
          :message "可修改起点、终点和依据；已保存的原关系会保留撤回记录。"})) db)))

(rf/reg-event-db :pid/cancel-signal-edit
  (fn [db _] (update db :pid-ui merge {:editing-signal nil :signal-form {} :message nil})))

(defn- edited-signal
  "根据编辑表单构造具有新身份的待审核信号关系。"
  [id form]
  (let [trim #(not-empty (str/trim (or % "")))
        signal-type (trim (:signal_type form)) source-terminal (trim (:source_terminal form))
        target-terminal (trim (:target_terminal form)) detail-basis (trim (:detail_basis form))
        has-details? (boolean (or signal-type source-terminal target-terminal))]
    (cond-> {:id id :source_id (:source form) :target_id (:target form) :basis (trim (:basis form))
             :state "draft" :withdrawal_basis nil}
      (or has-details? detail-basis)
      (assoc :details {:signal_type signal-type :source_terminal source-terminal :target_terminal target-terminal :basis detail-basis}))))

(defn- edited-signal-error
  "检查信号对象、依据与有效关系的唯一性。"
  [db old-id signal]
  (let [source (candidate db (:source_id signal)) target (candidate db (:target_id signal))
        details (:details signal) fields (when details [(:signal_type details) (:source_terminal details) (:target_terminal details)])
        duplicate? (some #(and (not= old-id (:id %)) (= "draft" (:state %))
                               (= (:source_id signal) (:source_id %)) (= (:target_id signal) (:target_id %))) (get-in db [:pid :signals]))]
    (cond
      (or (nil? source) (nil? target) (= (:id source) (:id target))
          (= "rejected" (:status source)) (= "rejected" (:status target))) "请选择两个不同且未拒绝的对象。"
      (or (str/blank? (:basis signal)) (> (count (:basis signal)) 500)) "请填写不超过 500 字的关系依据。"
      (and details (not (true? (get-in db [:editor-server-features :pid_signal_details])))) "当前服务不支持信号详情。"
      (and details (or (not-any? some? fields) (str/blank? (:basis details))
                       (> (count (:basis details)) 500) (some #(> (count (or % "")) 100) fields))) "信号详情和依据无效。"
      duplicate? "相同方向的信号关系已存在。"
      :else nil)))

(rf/reg-event-db :pid/replace-signal
  (fn [db [_ new-id]]
    (let [old-id (get-in db [:pid-ui :editing-signal])
          old (first (filter #(= old-id (:id %)) (get-in db [:pid :signals])))
          saved (sheet-snapshot/saved-content (get-in db [:remote :drawing-saved]) (get-in db [:drawing_book :active_id]))
          persisted? (boolean (some #(= old-id (:id %)) (get-in saved [:pid :signals])))
          new (edited-signal (if persisted? new-id old-id) (get-in db [:pid-ui :signal-form]))
          error (edited-signal-error db old-id new)]
      (cond
        (not= "draft" (:state old)) (assoc-in db [:pid-ui :message] "请选择尚未撤回的关系。")
        error (assoc-in db [:pid-ui :message] error)
        (and persisted? (>= (count (get-in db [:pid :signals])) 600)) (assoc-in db [:pid-ui :message] "关系数量已达上限。")
        :else
        (let [why (str "修改关系；新依据：" (:basis new))
              why (subs why 0 (min 500 (count why)))
              signals (mapv #(if (= old-id (:id %)) (if persisted? (assoc % :state "withdrawn" :withdrawal_basis why) new) %)
                            (get-in db [:pid :signals]))
              signals (cond-> signals persisted? (conj new))]
          (-> db (assoc-in [:pid :signals] signals)
              (invalidate-signal-candidates old) (invalidate-signal-candidates new)
              (update :pid-ui-revision (fnil inc 0))
              (update :pid-ui merge {:editing-signal nil :signal-form {} :message "已更新关系草稿；原已保存关系保留撤回记录，请保存图纸。"})))))))

(def withdraw-signal
                 (fn [db [_ id]]
                   (let [signal (first (filter #(= id (:id %)) (get-in db [:pid :signals])))
                         basis (str/trim (or (get-in db [:pid-ui :signal-withdrawal id]) ""))]
                     (cond
                       (not= "draft" (:state signal)) db
                       (or (str/blank? basis) (> (count basis) 500)) (assoc-in db [:pid-ui :message] "请填写撤回依据。")
                       :else (-> db
                                 (update-in [:pid :signals] #(mapv (fn [item] (if (= id (:id item))
                                                                                (assoc item :state "withdrawn" :withdrawal_basis basis) item)) %))
                                 (invalidate-signal-candidates signal)
                                 (update :pid-ui-revision (fnil inc 0))
                                 (update :pid-ui merge {:message "已撤回信号关系草稿，相关已决定候选退回待复核；原记录保留，请保存。"}))))))

(rf/reg-event-db :pid/withdraw-signal withdraw-signal)

(rf/reg-event-db :pid/decide
                 (fn [db [_ decision]]
                   (let [id (get-in db [:pid-ui :selected]) item (candidate db id)
                         reviewer (str/trim (or (get-in db [:pid-ui :reviewer]) ""))
                         draft (get-in db [:pid-ui :draft])
                         saved (sheet-snapshot/saved-content (get-in db [:remote :drawing-saved]) (get-in db [:drawing_book :active_id]))
                         saved-item (first (filter #(= id (:id %)) (get-in saved [:pid :items])))
                         related (fn [pid] (filterv #(or (= id (:source_id %)) (= id (:target_id %))) (:signals pid)))]
                     (cond
                       (nil? item) db
                       (not= (field-values item) (-> draft
                                                     (update :tag #(when-not (str/blank? %) (str/trim %)))
                                                     (update :specification #(when-not (str/blank? %) (str/trim %)))
                                                     (update :specification_basis #(when-not (str/blank? %) (str/trim %)))))
                       (assoc-in db [:pid-ui :message] "请先应用字段修改，再进行审核。")
                       (and (contains? #{"confirmed" "rejected"} decision)
                            (or (not= (:case db) (:case saved))
                                (nil? saved-item)
                                (not= (related (:pid db)) (related (:pid saved)))
                                (not= (:kind saved-item) (:kind item))
                                (not= (field-values saved-item) (field-values item))))
                       (assoc-in db [:pid-ui :message] "工艺或候选尚未保存或发生变化；请先保存待审核或待复核版本，再记录审核决定。")
                       (and (= decision "rejected") (some #(= id (:sensor_id %)) (get-in db [:pid :interlocks])))
                       (assoc-in db [:pid-ui :message] "此仪表是保护联锁的测点。请先复核联锁配置。")
                       (and (= decision "rejected")
                            (some (fn [row] (some #(and (= "valve" (:kind %)) (= id (:id %))) (:effects row)))
                                  (get-in db [:pid :interlocks])))
                       (assoc-in db [:pid-ui :message] "先在保护联锁因果矩阵中解除这个阀门的动作，再拒绝该阀门。")
                       (and (= decision "rejected")
                            (some #(and (= "draft" (:state %)) (or (= id (:source_id %)) (= id (:target_id %)))) (get-in db [:pid :signals])))
                       (assoc-in db [:pid-ui :message] "该候选仍被信号关系草稿引用，请先撤回关系。")
                       (or (str/blank? reviewer) (> (count reviewer) 100)) (assoc-in db [:pid-ui :message] "请填写审核人姓名。")
                       (and (= decision "confirmed") (not (valid-tag? db item))) (assoc-in db [:pid-ui :message] "位号与其他候选重复，请先修改。")
                       :else (-> db (change-item id #(assoc % :status decision :reviewer reviewer))
                                 (update :pid-ui-revision (fnil inc 0))
                                 (assoc-in [:pid-ui :message] "已记录审核决定，请保存图纸版本。"))))))

(defn- field
  "显示单个候选文本输入。"
  [label key value limit]
  [:label.form-field [:span label]
   [:input {:value (or value "") :max-length limit :on-change #(rf/dispatch-sync [:pid/field key (.. % -target -value)])}]])

(defn- editor
  "显示候选字段和审核控件。"
  [db]
  (let [{:keys [selected draft reviewer message]} (:pid-ui db)
        item (candidate db selected) streams (get-in db [:case :streams])]
    [:div.pid-editor
     [:h3 "候选属性与审核"]
     (if-not item [:p.hint "请在图中或列表选择候选。"]
             [:div
              [:p.pid-object-id (str (if (= "valve" (:kind item)) "阀门" "仪表") " · " (:id item))]
              [:p.hint (str "状态：" (get status-labels (:status item)) " · 规格/量程：" (or (:specification item) "待定"))]
              [field "候选功能" :function (:function draft) 100]
              [field "位号（可待定）" :tag (:tag draft) 80]
              (when (= "instrument" (:kind item)) [field "仪表字母代号" :symbol_code (:symbol_code draft) 12])
              (cond
                (:equipment_anchor item) [:p.hint (str "已绑定设备 " (get-in item [:equipment_anchor :unit_id]) "；轮廓测点为待确认候选。")]
                (:pfd_anchor item) [:p.hint (if (str/starts-with? (or (:stream_id item) "") "utility:")
                                              "已绑定 P&ID 公用工程候选管线；拖动对象可调整位置。"
                                              "已绑定 PFD 物流；拖动对象可调整在线路上的位置。") ]
                :else [:button {:disabled (= "rejected" (:status item)) :on-click #(rf/dispatch [:pfd-control/bind (:id item)])} "绑定到 PFD 管线"])
              [field "规格或量程（可待定）" :specification (:specification draft) 500]
              [field "规格或量程依据" :specification_basis (:specification_basis draft) 500]
              [:label.form-field [:span (if (:equipment_anchor item) "参考物流（测点绑定设备）" "关联物流")]
               [:select {:value (:stream_id draft) :on-change #(rf/dispatch-sync [:pid/field :stream_id (.. % -target -value)])}
                (for [stream streams] ^{:key (:id stream)} [:option {:value (:id stream)} (str (:name stream) " [" (:id stream) "]")])
                (for [utility (get-in db [:pid :utilities]) :when (:direction utility)]
                  ^{:key (:id utility)} [:option {:value (str "utility:" (:id utility))} (str "公用工程 " (:fluid_code utility) " [" (:id utility) "]")])]]
              [:label.form-field [:span "图面图形（客户图例；图形适用性需核对）"]
               [:select {:value (if-let [symbol (:symbol draft)] (symbol-option-value (:file symbol) (:name symbol)) "")
                         :on-change #(rf/dispatch-sync [:pid/field :symbol (parse-symbol-option (.. % -target -value))])}
                [:option {:value ""} (if (= "valve" (:kind item)) "默认（截止阀 · 客户图例一）" "默认（圆形仪表符号）")]
                (for [file [1 2]]
                  ^{:key file}
                  [:optgroup {:label (str "客户图例（" (if (= 1 file) "一" "二") "）")}
                   (for [s (filter #(= file (:file %)) customer-symbol-options)]
                     ^{:key (symbol-option-value file (:name s))}
                     [:option {:value (symbol-option-value file (:name s))} (:name s)])])]]
              [:label.form-field [:span "说明"]
               [:textarea {:value (or (:note draft) "") :max-length 500 :rows 3
                           :on-change #(rf/dispatch-sync [:pid/field :note (.. % -target -value)])}]]
              [:button {:on-click #(rf/dispatch [:pid/apply-fields])} "应用字段修改"]
              [:label.form-field [:span "审核人（身份未认证）"]
               [:input {:value (or reviewer "") :max-length 100 :on-change #(rf/dispatch-sync [:pid/reviewer (.. % -target -value)])}]]
              [:p.hint "确认或拒绝前需：先应用字段修改，再保存包含候选的图纸版本，并填写审核人。"]
              [:div.form-actions
               [:button.primary {:on-click #(rf/dispatch [:pid/decide "confirmed"])} "确认候选"]
               [:button {:on-click #(rf/dispatch [:pid/decide "rejected"])} "拒绝候选"]]
              (when (:reviewer item) [:p.hint (str "最近审核人：" (:reviewer item) "（身份未认证）")])])
     (when message [:p.pid-message {:role "status"} message])]))

(defn- candidate-list
  "显示所有候选，包括拒绝的历史决定。"
  [db]
  (let [items (get-in db [:pid :items])
        streams (into (into {} (map (juxt :id :name) (get-in db [:case :streams])))
                      (map (fn [u] [(str "utility:" (:id u)) (str "公用工程 " (:fluid_code u))]) (get-in db [:pid :utilities])))]
    [:div.pid-list
     [:h3 (str "阀门与仪表候选 · " (count items))]
     (for [item items]
       ^{:key (:id item)}
       [:button.pid-list-item {:class (when (= (:id item) (get-in db [:pid-ui :selected])) "selected")
                               :on-click #(rf/dispatch [:pid/select (:id item)])}
        [:span [:strong (or (:tag item) "位号待定")] " · " (:function item)
         [:small (if-let [unit (get-in item [:equipment_anchor :unit_id])] (str "设备 " unit " · 测点待确认") (str (get streams (:stream_id item)) " [" (:stream_id item) "]"))]]
        [:span.pid-status (get status-labels (:status item))]])]))

(defn- signal-panel [db]
  (let [items (get-in db [:pid :items]) available (remove #(= "rejected" (:status %)) items)
        signals (get-in db [:pid :signals] []) form (get-in db [:pid-ui :signal-form])
        page (get-in db [:pid-ui :signal-page] 0) start (* 20 page) total (count signals)]
    [:div.pid-signals
     [:h3 (str "明确的信号关系草稿 · " (count signals))]
     [:p.hint "关系以对象为起点和终点；修改已保存的关系会保留撤回记录并创建新草稿。"]
     [:div.branch-form-grid
      [:label.form-field [:span "信号起点候选"]
       [:select {:value (or (:source form) "") :on-change #(rf/dispatch-sync [:pid/signal-field :source (.. % -target -value)])}
        [:option {:value ""} "请选择起点"]
        (for [item available] ^{:key (:id item)}
             [:option {:value (:id item)} (str (:id item) " · " (or (:tag item) "位号待定") " · " (if-let [unit (get-in item [:equipment_anchor :unit_id])] (str "设备 " unit) (str "物流 " (:stream_id item))))])]]
      [:label.form-field [:span "信号终点候选"]
       [:select {:value (or (:target form) "") :on-change #(rf/dispatch-sync [:pid/signal-field :target (.. % -target -value)])}
        [:option {:value ""} "请选择终点"]
        (for [item available] ^{:key (:id item)}
             [:option {:value (:id item)} (str (:id item) " · " (or (:tag item) "位号待定") " · " (if-let [unit (get-in item [:equipment_anchor :unit_id])] (str "设备 " unit) (str "物流 " (:stream_id item))))])]]
      [:label.form-field [:span "信号关系依据"]
       [:input {:value (or (:basis form) "") :max-length 500
                :on-change #(rf/dispatch-sync [:pid/signal-field :basis (.. % -target -value)])}]]
      (for [[key label] [[:signal_type "信号类型（可留空）"] [:source_terminal "起点接点（可留空）"] [:target_terminal "终点接点（可留空）"]]]
        ^{:key (name key)} [:label.form-field [:span label]
                            [:input {:value (or (get form key) "") :max-length 100 :disabled (not (true? (get-in db [:editor-server-features :pid_signal_details])))
                                     :on-change #(rf/dispatch-sync [:pid/signal-field key (.. % -target -value)])}]])
      [:label.form-field [:span "信号详情依据（填写详情时必填）"]
       [:input {:value (or (:detail_basis form) "") :max-length 500 :disabled (not (true? (get-in db [:editor-server-features :pid_signal_details])))
                :on-change #(rf/dispatch-sync [:pid/signal-field :detail_basis (.. % -target -value)])}]]]
     (when-not (true? (get-in db [:editor-server-features :pid_signal_details]))
       [:p.hint "当前服务不支持信号详情，请更新并重启服务；仍可记录不含详情的关系草稿。"])
     (if (get-in db [:pid-ui :editing-signal])
       [:div.form-actions
        [:button.primary {:on-click #(rf/dispatch [:pid/replace-signal (str "sig-" (random-uuid))])} "保存关系修改"]
        [:button {:on-click #(rf/dispatch [:pid/cancel-signal-edit])} "取消关系修改"]]
       [:button {:on-click #(rf/dispatch [:pid/add-signal (str "sig-" (random-uuid))])} "新增信号关系草稿"])
     (when-let [message (get-in db [:pid-ui :message])] [:p.hint {:role "status"} message])
     (when (seq signals)
       [:div
        [:p.hint (str "共 " total " 项，显示 " (inc start) "–" (min total (+ start 20)) " 项。")]
        [:ul (for [signal (take 20 (drop start signals))]
               ^{:key (:id signal)}
               [:li
                [:p (str (:id signal) " · " (:source_id signal) " → " (:target_id signal)
                         " · " (if (= "draft" (:state signal)) (if (:details signal) "草稿，详情待复核" "草稿，接点待定") "已撤回"))]
                [:p.hint (str "依据：" (:basis signal))]
                (when-let [details (:details signal)]
                  [:p.hint (str "类型：" (or (:signal_type details) "待定") "；起点接点：" (or (:source_terminal details) "待定")
                                "；终点接点：" (or (:target_terminal details) "待定") "；详情依据：" (:basis details))])
                (if (= "draft" (:state signal))
                  [:div.form-actions
                   [:button {:on-click #(rf/dispatch [:pid/start-signal-edit (:id signal)])} "编辑关系"]
                   [:label.form-field [:span "撤回依据"]
                    [:input {:value (or (get-in db [:pid-ui :signal-withdrawal (:id signal)]) "") :max-length 500
                             :on-change #(rf/dispatch-sync [:pid/signal-withdrawal-field (:id signal) (.. % -target -value)])}]]
                   [:button {:on-click #(rf/dispatch [:pid/withdraw-signal (:id signal)])} "撤回信号关系"]]
                  [:p.hint (str "撤回依据：" (:withdrawal_basis signal))])])]
        (when (> total 20)
          [:nav {:aria-label "信号关系分页"}
           [:button {:disabled (zero? page) :on-click #(rf/dispatch [:pid/signal-page (dec page)])} "上一页信号"]
           [:button {:disabled (>= (+ start 20) total) :on-click #(rf/dispatch [:pid/signal-page (inc page)])} "下一页信号"]])])]))

(defn- line-summary [line]
  (str/join " · " (filter some? [(:fluid_code line) (when (:dn line) (str "DN" (:dn line)))
                                 (:pipe_class line) (:insulation line)])))

(defn- line-panel
  "录入管线号字段（HG/T 20519 组合号预留）；缺项保持待定，须附依据。"
  [db]
  (let [streams (get-in db [:case :streams]) lines (get-in db [:pid :lines] [])
        form (get-in db [:pid-ui :line-form])
        enabled? (true? (get-in db [:editor-server-features :pid_line_fields]))
        selected (or (:stream_id form) (get-in streams [0 :id]))
        existing (set (map :stream_id lines))]
    [:div.pid-lines
     [:h3 (str "管线号字段 · " (count lines))]
     [:p.hint "格式预留：介质代号-序号-DN-等级-隔热。只录入有依据的字段，未填项在图面保持待定，不虚构。"]
     [:div.branch-form-grid
      [:label.form-field [:span "物流"]
       [:select {:value (or selected "") :on-change #(rf/dispatch-sync [:pid/line-select (.. % -target -value)])}
        (for [stream streams] ^{:key (:id stream)} [:option {:value (:id stream)} (str (:name stream) " [" (:id stream) "]")])]]
      (for [[key label] [[:fluid_code "介质代号（可留空）"] [:dn "DN（可留空）"] [:pipe_class "管道等级（可留空）"] [:insulation "隔热代号（可留空）"]]]
        ^{:key (name key)} [:label.form-field [:span label]
                            [:input {:value (or (get form key) "") :max-length 100 :disabled (not enabled?)
                                     :list (when (= key :dn) "pid-dn-series")
                                     :on-change #(rf/dispatch-sync [:pid/line-field key (.. % -target -value)])}]])
      [:datalist {:id "pid-dn-series"}
       (for [dn [15 20 25 32 40 50 65 80 100 125 150 200 250 300 350 400 450 500 600]]
         ^{:key dn} [:option {:value (str dn)}])]
      [:label.form-field [:span "字段依据（必填）"]
       [:input {:value (or (:basis form) "") :max-length 500 :disabled (not enabled?)
                :on-change #(rf/dispatch-sync [:pid/line-field :basis (.. % -target -value)])}]]]
     (when-not enabled? [:p.hint "当前服务不支持管线号字段，请更新并重启服务。"])
     [:div.form-actions
      [:button {:disabled (not enabled?) :on-click #(rf/dispatch [:pid/apply-line])} "应用管线号字段"]
      (when (contains? existing selected)
        [:button {:disabled (not enabled?) :on-click #(rf/dispatch [:pid/remove-line selected])} "清除该物流字段"])]
     (when (seq lines)
       [:ul (for [line lines]
              ^{:key (:stream_id line)}
              [:li [:p (str (:stream_id line) " · " (line-summary line))]
               [:p.hint (str "依据：" (:basis line))]])])]))

(defn- utility-panel
  "录入公用工程候选：介质代号 + 关联设备 + 依据；仅声明关联，非接管。"
  [db]
  (let [units (get-in db [:case :units]) utilities (get-in db [:pid :utilities] [])
        form (get-in db [:pid-ui :utility-form])
        enabled? (true? (get-in db [:editor-server-features :pid_utilities]))
        unit-names (into {} (map (juxt :id :name) units))
        selected (or (:unit_id form) (get-in units [0 :id]))]
    [:div.pid-utilities
     [:h3 (str "公用工程与泄放候选 · " (count utilities))]
     [:p.hint "供回管线及接管位置为待确认候选；可拖动边界并调整接管位置。历史旗帜的点线仍仅表示关联。"]
     [:div.branch-form-grid
      [:label.form-field [:span "关联设备"]
       [:select {:value (or selected "") :disabled (not enabled?)
                 :on-change #(rf/dispatch-sync [:pid/utility-field :unit_id (.. % -target -value)])}
        (for [unit units] ^{:key (:id unit)} [:option {:value (:id unit)} (str (:name unit) " [" (:id unit) "]")])]]
      [:label.form-field [:span "介质代号（如 CW/CWR/STM/N2）"]
       [:input {:value (or (:fluid_code form) "") :max-length 20 :disabled (not enabled?)
                :on-change #(rf/dispatch-sync [:pid/utility-field :fluid_code (.. % -target -value)])}]]
      [:label.form-field [:span "关联依据（必填）"]
       [:input {:value (or (:basis form) "") :max-length 500 :disabled (not enabled?)
                :on-change #(rf/dispatch-sync [:pid/utility-field :basis (.. % -target -value)])}]]]
     (when-not enabled? [:p.hint "当前服务不支持公用工程候选，请更新并重启服务。"])
     [:div.form-actions
      [:button {:disabled (not enabled?) :on-click #(rf/dispatch [:pid/apply-utility (str "ut-" (random-uuid))])} "新增公用工程候选"]]
     (when (seq utilities)
       [:ul (for [utility utilities]
              ^{:key (:id utility)}
              [:li [:p (str (if (= "relief" (:kind utility)) "保护泄放候选" (:fluid_code utility)) " → " (get unit-names (:unit_id utility) (:unit_id utility))
                            " [" (:unit_id utility) "]")]
               [:p.hint (str "依据：" (:basis utility))]
               (when (= "relief" (:kind utility))
                 [:label.form-field [:span "安全阀位号（待确认）"]
                  [:input {:value (or (:tag utility) "") :max-length 80 :disabled (not enabled?)
                           :on-change #(rf/dispatch-sync [:pid/relief-tag (:id utility) (.. % -target -value)])}]])
               (when (:direction utility)
                 [:div.branch-form-grid
                  [:label.form-field [:span "候选接管方位"]
                   [:select {:value (get-in utility [:tap :side]) :disabled (not enabled?)
                             :on-change #(rf/dispatch [:pid/utility-tap (:id utility) :side (.. % -target -value)])}
                    (for [[v label] [["left" "左"] ["right" "右"] ["top" "上"] ["bottom" "下"]]]
                      ^{:key v} [:option {:value v} label])]]
                  [:label.form-field [:span "候选接管比例（0.05–0.95）"]
                   [:input {:type "number" :min 0.05 :max 0.95 :step 0.05 :value (get-in utility [:tap :fraction])
                            :disabled (not enabled?)
                            :on-change #(rf/dispatch [:pid/utility-tap (:id utility) :fraction (js/parseFloat (.. % -target -value))])}]]])
               (when (= "relief" (:kind utility))
                 [:label.form-field [:span "候选泄放界区"]
                  [:input {:key (:destination utility) :default-value (:destination utility) :max-length 24 :disabled (not enabled?)
                           :on-blur #(rf/dispatch [:pid/relief-destination (:id utility) (.. % -target -value)])}]])
               [:button {:disabled (not enabled?) :on-click #(rf/dispatch [:pid/remove-utility (:id utility)])} "移除"]])])]))

(defn detail-editable? [db]
  (and (pid-drag/editable-version? db) (not (:input-loading? db)) (not (get-in db [:remote :drawing-busy?]))))

(defn- missing-project-details [model pid]
  (when (and (= "0.4.0" (:schema_version pid)) (not (and (contains? pid :pump_stations) (contains? pid :interlocks))))
    (let [previous (clj->js pid)
          updated (continuous/completeProjectDetails (clj->js model) previous)]
      (when-not (identical? previous updated) (js->clj updated :keywordize-keys true)))))

(rf/reg-event-db :pid/complete-project-details
  (fn [db _]
    (if-let [updated (and (detail-editable? db) (missing-project-details (:case db) (:pid db)))]
      (-> db (assoc :pid updated) (update :pid-ui-revision (fnil inc 0)))
      db)))

(rf/reg-event-db :pid/interlock-action
  (fn [db [_ row-id kind id action active?]]
    (if (or (not (detail-editable? db))
            (not (some #(= row-id (:id %)) (get-in db [:pid :interlocks]))))
      db
      (-> db
          (update-in [:pid :interlocks]
                     (fn [rows]
                       (mapv (fn [row]
                               (if (= row-id (:id row))
                                 (update row :effects
                                         (fn [effects]
                                           (let [remaining (filterv #(not (and (= id (:id %)) (= kind (:kind %)))) effects)]
                                             (cond-> remaining active? (conj {:id id :kind kind :action action})))))
                                 row)) rows)))
          (update :pid-ui-revision (fnil inc 0))))))

(defn- pump-tag-error [db uid part value]
  (let [model (:case db) pid (:pid db)
        used (concat (keep :tag (concat (:units model) (:streams model) (:items pid) (:utilities pid) (:interlocks pid)))
                     (for [station (:pump_stations pid) [key tag] (:tags station)
                           :when (not= [uid part] [(:unit_id station) key])] tag))]
    (cond
      (not (and (string? value) (re-matches #"[A-Za-z0-9][A-Za-z0-9._/-]{0,23}" value)))
      "位号应以字母或数字开头，最长 24 个字符，可使用点、下划线、斜杠和连字符。"
      (some #(= (str/upper-case value) (str/upper-case %)) used)
      (str "图纸中已有位号 " value "，请填写唯一位号。"))))

(rf/reg-event-db :pid/pump-detail
  (fn [db [_ uid field value part]]
    (let [station (first (filter #(= uid (:unit_id %)) (get-in db [:pid :pump_stations])))
          tag? (= field :tags)]
      (if-not (and (detail-editable? db) station
                   (if tag? (contains? (:tags station) part)
                       (and (#{:standby :filter :minimum_flow :closed_vent :closed_drain :thermal_relief} field)
                            (boolean? value))))
        db
        (if-let [message (when tag? (pump-tag-error db uid part value))]
          (assoc-in db [:pid-ui :pump-tag-error] {:unit_id uid :message message})
          (cond-> (update db :pid-ui dissoc :pump-tag-error)
            (not= value (if tag? (get-in station [:tags part]) (get station field)))
            (-> (update-in [:pid :pump_stations]
                           #(mapv (fn [s] (if (= uid (:unit_id s))
                                            (if tag? (assoc-in s [:tags part] value) (assoc s field value)) s)) %))
                (update :pid-ui-revision (fnil inc 0)))))))))

(defn- pump-panel [db selected-unit]
  (let [stations (filter #(or (nil? selected-unit) (= selected-unit (:unit_id %))) (get-in db [:pid :pump_stations]))
        disabled? (not (detail-editable? db))
        error (get-in db [:pid-ui :pump-tag-error])]
    (when (seq stations)
      [(if selected-unit :div.panel :details.panel)
       (when-not selected-unit [:summary "泵组配管详图"])
       (for [station stations
             :let [uid (:unit_id station)
                   drawing (js->clj (pump-station/schematic (clj->js (:case db)) (clj->js station)) :keywordize-keys true)]]
         ^{:key uid}
         [:section {:data-pump-station uid}
          [:h3 (:title drawing)]
          [:p.hint (:basis station)]
          [:div.form-actions
           (for [[field name] [[:standby "备用支路 B"] [:filter "吸入口过滤器"] [:minimum_flow "最小流量返回"]
                               [:closed_vent "密闭放空"] [:closed_drain "密闭排液"] [:thermal_relief "隔离液段热泄放"]]]
             ^{:key field}
             [:label [:input {:type "checkbox" :checked (get station field) :disabled disabled?
                              :on-change #(rf/dispatch [:pid/pump-detail uid field (.. % -target -checked) nil])}] name])]
          [:svg {:view-box "0 0 800 390" :width "100%" :role "img" :aria-label (:title drawing)}
           (for [p (:paths drawing)]
             ^{:key (:id p)}
             (if-let [d (:svg p)]
               [:path {:d d :stroke "#203c50" :fill "none" :stroke-width 0.65}]
               [:polyline {:points (str/join " " (map #(str/join "," %) (:points p))) :stroke "#203c50" :fill "none" :stroke-width 0.65}]))
           (for [[x y] (:dots drawing)] ^{:key [x y]} [:circle {:cx x :cy y :r 1.4 :fill "#203c50"}])
           (for [d (:devices drawing) :let [g (get (:glyphs drawing) (keyword (:kind d)))]]
             ^{:key (:id d)}
             [:g
              [:g {:transform (str "translate(" (:x d) " " (:y d) ") rotate(" (:angle d) ")")}
               (for [[i p] (map-indexed vector (:paths g))]
                 ^{:key i} [:path {:d (:d p) :fill (case (:fill p) "ink" "#203c50" "paper" "#fff" "none")
                                   :stroke (if (= "ink" (:stroke p)) "#203c50" "none") :stroke-width 0.65}])
               (for [[i t] (map-indexed vector (:texts g))]
                 ^{:key i} [:text {:x (:x t) :y (:y t) :font-size (/ (:height t) 0.716)} (:text t)])]
              [:text {:x (:labelX d) :y (:labelY d) :text-anchor "middle" :font-size 5.1} (:tag d)]])
           (for [[i t] (map-indexed vector (:labels drawing))]
             ^{:key i} [:text {:x (:x t) :y (:y t) :text-anchor (:align t) :font-size (* 1.28 (:height t))} (:text t)])]
          [(if selected-unit :div :details)
           [(if selected-unit :h4 :summary) "编辑支路设备与阀门位号"]
           (when (= uid (:unit_id error)) [:p.plot-error {:role "alert"} (:message error)])
           [:div.form-grid
            (for [d (:devices drawing)]
              ^{:key [(:id d) (:tag d)]}
              [:label (str (:train d) "　" (:name d))
               [:input {:default-value (:tag d) :max-length 24 :disabled disabled? :data-part (:id d)
                        :on-key-down #(when (= "Enter" (.-key %)) (.blur (.-target %)))
                        :on-blur (fn [e]
                                   (let [input (.-target e) value (.-value input)]
                                     (when (not= value (:tag d))
                                       (set! (.-value input) (:tag d))
                                       (rf/dispatch-sync [:pid/pump-detail uid :tags value (keyword (:id d))]))))}]])]]])])))

(defn- interlock-panel [db target]
  (let [pid (:pid db) model (:case db) all-rows (:interlocks pid)
        rows (if target (filter (comp (set (:row_ids target)) :id) all-rows) all-rows)
        disabled? (not (detail-editable? db))
        linked (set (mapcat #(map (juxt :kind :id) (:effects %)) all-rows))
        valves (filter #(and (= "valve" (:kind %)) (not= "rejected" (:status %))
                             (or (contains? linked ["valve" (:id %)]) (str/starts-with? (or (:tag %) "") "SDV-")))
                       (:items pid))
        pumps (filter #(= "pump" (:type %)) (:units model))
        targets (concat (for [v valves] ["valve" (:id v) "close" (str "关闭 " (or (:tag v) (:function v)))])
                        (for [p pumps] ["pump" (:id p) "stop" (str "停 " (or (:tag p) (:name p)))]))
        ;; Put the columns printed on this sheet first and keep other possible actions available.
        col-order (zipmap (:columns target) (range))
        ordered-targets (if target (sort-by #(get col-order (subvec % 0 3) (count col-order)) targets) targets)
        sensors (into {} (map (juxt :id :tag) (:items pid)))
        unit-names (into {} (map (juxt :id #(or (:tag %) (:name %))) (:units model)))
        sources (into {} (concat (for [u (:units model)] [["unit" (:id u)] (or (:tag u) (:name u))])
                                 (for [u (:utilities pid)] [["utility" (:id u)] (str (:fluid_code u) " / " (get unit-names (:unit_id u) (:unit_id u)))])))]
    (when (seq rows)
      [(if target :section.panel :details.panel)
       [(if target :h3 :summary) "保护联锁因果矩阵"]
       [:p.hint "核对起因和拟采取的动作。勾选变更后保存图纸版本，A1 图册会同步更新。"]
       (when-let [tags (seq (map :tag (filter #(not= "manual" (:source_kind %)) rows)))]
         [:p.hint (str "待核定设定值与单位　" (str/join "、" tags))])
       [:div.pid-interlock-table
        [:table
         [:thead [:tr [:th {:scope "col"} "起因位号"] [:th {:scope "col"} "触发条件"] [:th {:scope "col"} "测点 / 对象"]
                  (for [[kind id _ label] ordered-targets]
                    ^{:key [kind id]} [:th {:scope "col"} label])]]
         [:tbody
          (for [row rows
                :let [effects (set (map (juxt :kind :id :action) (:effects row)))]]
            ^{:key (:id row)}
            [:tr {:data-interlock (:id row)}
             [:th {:scope "row"} (:tag row)] [:td (:cause row)]
             [:td (str (when-let [tag (get sensors (:sensor_id row))] (str tag " / "))
                       (get sources [(:source_kind row) (:source_id row)] "现场"))]
             (for [[kind id action label] ordered-targets]
               ^{:key [kind id]}
               [:td [:input {:type "checkbox" :disabled disabled?
                             :aria-label (str (:tag row) " " label) :data-effect-kind kind :data-effect-id id
                             :checked (contains? effects [kind id action])
                             :on-change #(rf/dispatch [:pid/interlock-action (:id row) kind id action (.. % -target -checked)])}]])])]]]])))

(defn page-editor [db target]
  (case (:kind target)
    "pump" [pump-panel db (:unit_id target)]
    "interlocks" [interlock-panel db target]
    nil))

(defn pfd-panel
  "在 PFD 工作区维护与物流绑定的对象及信号关系。"
  [db]
  (let [pid (:pid db) streams (get-in db [:case :streams]) ui (:pid-ui db)
        disabled? (or (not (pid-drag/editable-version? db)) (not (true? (get-in db [:editor-server-features :pfd_control_objects]))))]
    [:div.pfd-control-editor
     [:h3 "阀门、仪表与控制关系"]
     [:p.hint "对象绑定到所选物流；阀门位于管线上，仪表及信号随管线和对象移动。候选需工程确认。"]
     (if-not pid
       [:button {:disabled disabled? :on-click #(rf/dispatch [:pfd-control/init])} "启用管线对象"]
       [:<>
        [:div.pid-add
         [:label.form-field "关联物流"
          [:select {:value (or (:new-stream ui) (get-in streams [0 :id]))
                    :on-change #(rf/dispatch-sync [:pid/new-stream (.. % -target -value)])}
           (for [stream streams] ^{:key (:id stream)} [:option {:value (:id stream)} (str (:name stream) " [" (:id stream) "]")])]]
         [:div.form-actions
          [:button {:disabled disabled? :on-click #(rf/dispatch [:pid/add "valve" (str "v-" (random-uuid)) true])} "新增管线阀门"]
          [:button {:disabled disabled? :on-click #(rf/dispatch [:pid/add "instrument" (str "i-" (random-uuid)) true])} "新增管线仪表"]]]
        [editor db]
        [candidate-list db]
        [signal-panel db]])
     (when disabled? [:p.hint "请打开最新版本并确认服务支持管线对象。"])
     (when (and (not pid) (:message ui)) [:p.pid-message {:role "status"} (:message ui)])]))

(defn panel
  "显示 P&ID 示意图、候选管理和审核；隐藏时释放画布。"
  [active?]
  (let [db @(rf/subscribe [:app]) {:keys [case symbols mapping positions routes pid generation pid-ui-revision]} db
        {:keys [drawing-id drawing-base drawing-head drawing-saved drawing-busy?]} (:remote db)
        ui (:pid-ui db) streams (:streams case) dirty? (not (remote/saved-view? (remote/drawing-snapshot db) drawing-saved))]
    [:section.storage-panel.pid-panel
     (when (:case db)
       [:details.basis-section [:summary "P&ID 规范检查"]
        (when @library/catalog [engineering/results (review/evaluate (:entries @library/catalog) (:case db) (:pid db) "pid") false])])
     [:details.basis-section [:summary "当前 P&ID 知识依据"]
      [library/citations (library/usage db) false]]
     [:div.section-heading [:div [:h2 "P&ID 初稿与候选审核"]
                            [:p "已绑定的阀门随管线定位，仪表测点以引线关联；控制关系与接管仍须审核。"]]]
     [:div.form-actions
      [:button {:disabled (nil? pid) :on-click #(do (reset! shared/inspector-mode :tools) (reset! shared/show-inspector? true))} "绘图编辑"]
      [:button {:on-click #(rf/dispatch [:workspace/focus-chat])} "在会话中改图"]
      [:button {:disabled (empty? (:undo-stack db)) :on-click #(rf/dispatch [:editor/undo])} "撤销"]
      [:button {:disabled (empty? (:redo-stack db)) :on-click #(rf/dispatch [:editor/redo])} "重做"]
      [:button.primary {:disabled (or (:busy? ui) (some? pid) (nil? drawing-id) (not= drawing-base drawing-head))
                        :on-click #(rf/dispatch [:pid/generate])} "生成阀门与仪表候选"]
      (when (and active? (detail-editable? db) (missing-project-details case pid))
        [:button {:on-click #(rf/dispatch [:pid/complete-project-details])} "补全泵组与联锁候选"])
      [:button {:disabled (or drawing-busy? (nil? drawing-id) (nil? pid) (not= drawing-base drawing-head))
                :on-click #(rf/dispatch [:remote/save-drawing])} "保存图纸版本"]]
     (when (and drawing-id (not= drawing-base drawing-head)) [:p.table-notice "当前查看历史版本；请先恢复为最新版本后再编辑和保存。"])
     (when (and drawing-id (get-in db [:remote :drawing-message])) [:p.hint (get-in db [:remote :drawing-message])])
     (when (and drawing-id dirty?) [:p.table-notice "当前有未保存的工艺或 P&ID 修改，请先保存；表格只显示已保存版本。"])
     (when-not pid [:p.hint "先保存或打开最新图纸版本，再生成候选；已生成的草稿不会被覆盖。"])
     (when (and (nil? pid) (:message ui)) [:p.hint {:role "status"} (:message ui)])
     (when (and (nil? pid) active? case)
       [:div.pid-drawing
        [:div.drawing-sheet.editor-sheet
         [frame/header (:drawing_book db) (book/current-sheet db)]
         [:div.sheet-placeholder "P&ID 尚未生成；请先保存图纸并生成候选。"]
         [frame/footer (:drawing_book db) (if (= "pid" (:kind (book/current-sheet db))) (book/current-sheet db) {:kind "pid" :title "P&ID 初稿"})]]])
     (when (and pid active?)
       [:div
        [:p.hint (str "候选基于图纸 V" (:source_version pid) " 生成。拖动设备或候选符号可调整位置；点击物流可调整 P&ID 折点，不改变 PFD 走线。候选关联不代表已确认接管或控制关系。")]
        (when-let [warning (:placement-warning ui)] [:p.error-message {:role "status"} warning])
        (when-let [result (:label-check ui)]
          [:p.hint (if (:complete result)
                     (str "已尝试整理 " (:checked result) " 项物流或信号标注；仍有 " (count (:unresolved result)) " 项存在近似接触，须运行布局检查。")
                     (str "自动标注未完成：" (:reason result) "；请人工检查。"))])
        (when (some #(contains? #{"confirmed" "rejected"} (:status %)) (:items pid))
          [:p.table-notice "候选决定的人员身份未认证；输入或首版已有记录的来源未核实，不构成工程签署。"])
        [:div.pid-workarea
         [:div.pid-drawing [canvas/canvas case symbols mapping positions (or (:pid_routes db) routes) pid generation (or pid-ui-revision 0) (:drawing_book db) (if (= "pid" (:kind (book/current-sheet db))) (book/current-sheet db) {:kind "pid" :title "P&ID 初稿"})]]
         [editor db]]
        [line-panel db]
        [utility-panel db]
        [interlock-panel db nil]
        [pump-panel db nil]
        [:div.pid-add
         [:label "关联物流 "
          [:select {:value (or (:new-stream ui) (get-in streams [0 :id]))
                    :on-change #(rf/dispatch-sync [:pid/new-stream (.. % -target -value)])}
           (for [stream streams] ^{:key (:id stream)} [:option {:value (:id stream)} (str (:name stream) " [" (:id stream) "]")])]]
         [:button {:on-click #(rf/dispatch [:pid/add "valve" (str "m-" (random-uuid))])} "新增阀门候选"]
         [:button {:on-click #(rf/dispatch [:pid/add "instrument" (str "m-" (random-uuid))])} "新增仪表候选"]]
        [signal-panel db]
        [candidate-list db]])
     (when (and (not active?) (:message ui)) [:p.hint (:message ui)])]))
