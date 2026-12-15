(ns aspen-to-pid.frontend.unit-symbol
  "为当前图页的单台设备选择图例，绑定和依据随图纸版本保存。"
  (:require [clojure.string :as str]
            [re-frame.core :as rf]
            [aspen-to-pid.frontend.pid-drag :as drag]
            ["./legacy-model-guard.js" :as legacy]
            ["./customer-symbols-v2.js" :as customer-symbols]))

(defn customer-choices [unit]
  (let [category (case (:type unit) "heat-exchanger" "换热器" "pump" "泵" "vessel" "容器" "other" "其他设备" nil)]
    (if category (filter #(= category (:category %)) (js->clj customer-symbols/symbols :keywordize-keys true)) [])))

(defn- customer-copy [unit entry id]
  (let [files (str/join "、" (map #(if (= % 1) "一" "二") (sort (distinct (map :file (:sources entry))))))]
    {:id id :kind (:type unit) :name (:name entry) :shape "customer-vector" :color "#ffffff"
     :vector_snapshot (:geometry entry) :source (str "客户图例（" files "）转换副本，待核对")
     :catalog {:asset_version "customer-dxf-v2" :drawing_scope "待确认" :license "客户提供，分发范围待确认"
               :cad_block (:name entry) :ports "图面锚点待核对" :review_status "unreviewed"}}))

(defn- current-unit [db]
  (let [{:keys [kind id]} (:selected-element db)]
    (when (= kind "unit") (first (filter #(= id (:id %)) (get-in db [:case :units]))))))

(defn- current-binding [db unit]
  (let [bindings (get-in db [:case :drawing_rules :unit_symbols]) id (:id unit)]
    (or (get bindings id) (get bindings (keyword id)))))

(defn- base [db unit]
  {:case (:case db) :symbols (:symbols db) :mapping (:mapping db)
   :sheet (get-in db [:drawing_book :active_id]) :unit (:id unit)})

(rf/reg-event-db :unit-symbol/draft
  (fn [db [_ field value]]
    (if-let [unit (current-unit db)]
      (let [current-base (base db unit)
            db (if (= current-base (:unit-symbol-base db)) db
                 (assoc db :unit-symbol-base current-base
                        :unit-symbol-form {:symbol_id (or (:symbol_id (current-binding db unit)) "") :reason ""}))]
        (-> db (assoc-in [:unit-symbol-form field] value) (assoc :unit-symbol-message nil))) db)))

(rf/reg-event-db :unit-symbol/discard
  (fn [db _] (assoc db :unit-symbol-base nil :unit-symbol-form nil :unit-symbol-message "已放弃图例选择。")))

(defn apply-choice [db unit symbol_id reason]
  (let [builtin-id (when (str/starts-with? (or symbol_id "") "builtin/") (subs symbol_id 8))
        builtin (when builtin-id (first (filter #(= builtin-id (:id %)) (customer-choices unit))))
        copy-id (when builtin (str (:id builtin) "-" (:type unit)))
        copied (when builtin (customer-copy unit builtin copy-id))
        existing (when copied (first (filter #(= copy-id (:id %)) (:symbols db))))
        copied (when copied (if (and existing (not= existing copied)) (assoc copied :id (str (random-uuid))) copied))
        chosen (if builtin copied (when (seq symbol_id) (first (filter #(and (= symbol_id (:id %)) (= (:type unit) (:kind %))) (:symbols db)))))
        add-copy? (and builtin (not-any? #(= (:id copied) (:id %)) (:symbols db)))
        bindings (get-in db [:case :drawing_rules :unit_symbols] {})
        id (:id unit)]
    (cond
      (or (nil? unit)
          (not (or (legacy/supportsLegacyModel (clj->js (:case db)))
                   (and (:branch-ai-trial? db) (drag/supported? db)))) (not (drag/editable-version? db))
          (not (true? (get-in db [:editor-server-features :unit_symbol_binding]))))
      (assoc db :unit-symbol-message "设备、图页或图例已变化，请重新选择。")
      (or (str/blank? reason) (> (count reason) 200))
      (assoc db :unit-symbol-message "请填写不超过 200 字的图例选择依据。")
      (and (seq symbol_id) (nil? chosen))
      (assoc db :unit-symbol-message "所选图例不存在或与设备类型不匹配。")
      (and (seq symbol_id) (>= (count bindings) 100) (nil? (current-binding db unit)))
      (assoc db :unit-symbol-message "当前图页的专属图例绑定已达上限。")
      (and add-copy? (>= (count (:symbols db)) 500))
      (assoc db :unit-symbol-message "图例库已达上限，请先整理未使用的图例。")
      :else
      (let [next-bindings (cond-> (dissoc bindings id (keyword id))
                            (seq symbol_id) (assoc (keyword id) {:symbol_id (:id chosen) :source_reference reason}))]
        (-> db
            (cond-> add-copy? (update :symbols conj copied))
            (update-in [:case :drawing_rules] #(cond-> (or % {})
                                                  (seq next-bindings) (assoc :unit_symbols next-bindings)
                                                  (empty? next-bindings) (dissoc :unit_symbols)))
            (cond-> (:pid db) (update-in [:pid :items] #(mapv (fn [item]
              (if (contains? #{"confirmed" "rejected"} (:status item))
                (assoc item :status "needs-review" :reviewer nil) item)) %)))
            (assoc :unit-symbol-base nil :unit-symbol-form nil
                   :unit-symbol-message "图例已应用到当前图页；请核对轮廓和端口，运行布局检查并保存图纸。")
            (update :generation (fnil inc 0)))))))

(rf/reg-event-db :unit-symbol/apply
  (fn [db _]
    (let [unit (current-unit db) {:keys [symbol_id reason]} (:unit-symbol-form db)]
      (if (= (base db unit) (:unit-symbol-base db))
        (apply-choice db unit symbol_id (str/trim (or reason "")))
        (assoc db :unit-symbol-message "设备、图页或图例已变化，请重新选择。")))))

(defn panel [db]
  (when-let [unit (current-unit db)]
    (let [draft? (= (base db unit) (:unit-symbol-base db))
          current (current-binding db unit)
          form (if draft? (:unit-symbol-form db) {:symbol_id (or (:symbol_id current) "") :reason ""})
          choices (filter #(= (:type unit) (:kind %)) (:symbols db))
          customer (customer-choices unit)
          disabled? (or (not (legacy/supportsLegacyModel (clj->js (:case db)))) (not (drag/editable-version? db))
                        (not (true? (get-in db [:editor-server-features :unit_symbol_binding]))))]
      [:details.inspector-section.inspector-collapsible
       [:summary "当前设备图例"]
       [:p.hint "只影响当前图页的这台设备；图例的用途、轮廓和端口仍需核对。"]
       (when current [:p.hint (str "当前专属图例依据：" (:source_reference current))])
       [:label.property-field "设备图例"
        [:select {:disabled disabled? :value (:symbol_id form)
                  :on-change #(rf/dispatch-sync [:unit-symbol/draft :symbol_id (.. % -target -value)])}
         [:option {:value ""} "使用该类型的默认图例"]
         (when (and (seq (:symbol_id form)) (not (str/starts-with? (:symbol_id form) "builtin/"))
                    (not-any? #(= (:symbol_id form) (:id %)) choices))
           [:option {:value (:symbol_id form) :disabled true} "已绑定图例不存在或类型不匹配"])
         (when (seq customer)
           [:optgroup {:label "客户内置图例（复制到本图纸）"}
            (for [entry customer]
              ^{:key (:id entry)} [:option {:value (str "builtin/" (:id entry))} (:name entry)])])
         [:optgroup {:label "已保存的设备图例"}
          (for [symbol choices]
            ^{:key (:id symbol)} [:option {:value (:id symbol)} (str (:name symbol) " [" (:id symbol) "]")])]]]
       (when draft?
         [:label.property-field "选择依据"
          [:input {:disabled disabled? :max-length 200 :value (or (:reason form) "")
                   :placeholder "例如：客户图例中确认的换热器"
                   :on-change #(rf/dispatch-sync [:unit-symbol/draft :reason (.. % -target -value)])}]])
       [:button {:disabled (or disabled? (not draft?)) :on-click #(rf/dispatch [:unit-symbol/apply])} "应用设备图例"]
       [:button {:disabled (not draft?) :on-click #(rf/dispatch [:unit-symbol/discard])} "放弃图例修改"]
       (when disabled? [:p.hint "当前图纸版本或服务暂不支持此处编辑；请核对版本并重启更新后的服务。"] )
       [:p.hint "客户图例会固定到当前图纸；切换后，请在端口编辑中逐项核对轮廓和锚点。"]
       (when-let [message (:unit-symbol-message db)] [:p.hint {:role "status"} message])])))
