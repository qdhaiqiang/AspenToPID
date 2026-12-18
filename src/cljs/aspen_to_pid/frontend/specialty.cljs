(ns aspen-to-pid.frontend.specialty
  (:require [aspen-to-pid.professional-review :as pro]
            [clojure.string :as str]
            [reagent.core :as r]))

(def states {"mismatch" "动作不符" "missing" "未登记" "verified" "已登记核对" "na" "不适用" "open" "待整改" "stale" "需复核" "orphan" "对象变化"})
(defn- update-setting [draft k v]
  (swap! draft update :professional
         (fn [p] (if (= "" v) (dissoc (or p {}) k) (assoc p k v)))))

(defn conditions [draft]
  (let [p (:professional @draft)]
    [:div
     [:h3 "项目与工艺条件"]
     [:p.hint "项目基准日用于核对标准实施日。详细设计阶段将专项资料缺项列为阻断，其他阶段保留待补提示。"]
     [:div.er-grid
      [:label "项目基准日" [:input {:type "date" :aria-label "项目基准日" :value (get p :date "")
                                :on-change #(update-setting draft :date (.. % -target -value))}]]
      (for [[k label opts] pro/settings]
        ^{:key k} [:label label
                   [:select {:aria-label label :value (get p k "") :on-change #(update-setting draft k (.. % -target -value))}
                    [:option {:value ""} "未确认"]
                    (for [[v text] opts] ^{:key v} [:option {:value v} text])]])
      (for [[k label limit] [[:ratio "目标质量回流比" 1000000] [:tolerance "允许相对偏差（%）" 100]]]
        ^{:key k} [:label label
                   [:input {:type "number" :aria-label label :step "any" :min 0 :max limit
                            :value (get p k "") :placeholder "按项目依据填写"
                            :on-change #(let [v (.. % -target -value)] (update-setting draft k (if (seq v) (js/Number v) "")))}]])]
     (when-not (pro/valid? (or p {})) [:p.inline-error "请检查日期、回流比（大于零）、偏差百分数或台账记录。"])]))

(defn metrics [{:keys [professional profile]}]
  (let [{:keys [tower ratio heat]} professional
        value (:ratio ratio)
        n (fn [x] (if (number? x) (str (js/Number (.toPrecision x 6))) "待补"))]
    (when tower
      [:div.sp-metrics
       [:div [:small (str "目标塔 · " tower (when-not (:tower profile) "（按单塔预览）"))]
        [:strong (str "质量回流比 " (if value (n value) "未计算"))]
        [:span (:message ratio)]]
       (for [[i flow] (map-indexed vector (:flows ratio))]
         ^{:key i}
         [:div [:small (str (if (zero? i) "返塔" "馏出") " · " (:id flow))]
          [:strong (str (n (:mass_flow_kg_h flow)) " kg/h")]
          [:span (let [origin (:origin (nth (:origins ratio) i))]
                   (get {"calculation" "计算值" "assumption" "假设值" "manual" "人工填写" "aspen-export" "Aspen 导出"} origin (or origin "来源待核")))]])
       [:details [:summary "工况来源与供热路径"]
        (for [[i source] (map-indexed vector (:origins ratio))]
          ^{:key i} [:p (str (if (zero? i) "返塔" "馏出") " · " (or (:source_reference source) "待核"))])
        [:p (:message heat)]
        (for [[a b] (:pairs heat)] ^{:key a} [:p a " → " b])]])))

(defn- save-entry! [draft task record]
  (let [key (pro/record-key task)]
    (swap! draft update-in [:professional :records]
           (fn [entries] (cond-> (filterv #(not= key (pro/record-key %)) entries)
                           record (conj record))))))

(defn- form [draft task record editing]
  (r/with-let [input (r/atom (merge {:result "open"} record))]
    (let [next-record (merge @input (select-keys task [:rule :object :binding]))]
      [:div.sp-form
       [:div.er-grid
        (for [[k text] [[:document "资料编号"] [:edition "资料版次"] [:locator "节点、页码或行号"] [:reviewer "核对人"] [:note "核对结论、去向或不适用理由"]]]
          ^{:key k} [:label text
                     [:input {:aria-label text :max-length (pro/record-fields k) :value (get @input k "")
                              :on-change #(swap! input assoc k (.. % -target -value))}]])
        (when-let [label (pro/details (:rule task))]
          [:label label
           [:input {:aria-label label :max-length 900 :value (:detail @input "")
                    :on-change #(let [v (.. % -target -value)]
                                  (if (str/blank? v) (swap! input dissoc :detail) (swap! input assoc :detail v)))}]])
        [:label "核对状态"
         [:select {:aria-label "核对状态" :value (:result @input)
                   :on-change #(swap! input assoc :result (.. % -target -value))}
          (for [id ["open" "verified" "na"]] ^{:key id} [:option {:value id} (states id)])]]]
       [:div.form-actions
        [:button.primary {:disabled (not (pro/valid-record? next-record))
                          :on-click #(do (save-entry! draft task next-record) (reset! editing nil))} "加入本页预览"]
        [:button {:on-click #(reset! editing nil)} "取消填写"]]])))

(defn ledger [result draft]
  (r/with-let [query (r/atom "") filter-id (r/atom "") editing (r/atom nil)]
    (let [tasks (get-in result [:professional :tasks])
          records (into {} (map (juxt pro/record-key identity) (get-in result [:profile :professional :records])))
          labels (into {} (for [c (:checks result)] [(:id c) (first (str/split (:message c) #" · "))]))
          shown (filter (fn [t] (and (or (empty? @filter-id) (= @filter-id (:rule t)))
                                     (str/includes? (str/lower-case (str (:object t) " " (:note t) " " (:rule t) " " (:document (records (pro/record-key t)))))
                                                    (str/lower-case @query)))) tasks)]
      (when (seq tasks)
        [:details.sp-ledger
         [:summary (str "专业资料台账 · " (count records) " / " (count tasks) " 项已登记")]
         [:p.hint (if draft "按对象填写资料编号和版次，先加入预览，再点「登记到本页」并保存版本。原件及人员身份需另核。"
                      "此处只读。登记记录不代表工程批准。")]
         [:div.er-grid
          [:input {:placeholder "查对象、位号、资料或检查编号" :aria-label "搜索专业资料" :value @query
                   :disabled (some? @editing) :on-change #(reset! query (.. % -target -value))}]
          [:select {:aria-label "筛选专项" :disabled (some? @editing) :value @filter-id :on-change #(reset! filter-id (.. % -target -value))}
           [:option {:value ""} "全部专项"]
           (for [id (sort (distinct (map :rule tasks)))]
             ^{:key id} [:option {:value id} (str id " · " (labels id))])]]
         [:div.sp-list
          (when-not (seq shown) [:p "未找到匹配对象。"])
          (for [{:keys [rule object state note gap] :as task} shown
                :let [key (pro/record-key task) record (records key)]]
            ^{:key (str rule "/" object)}
            [:article
             [:div.sp-title [:strong (str (labels rule) " · " object)]
              [:span.er-status {:class (case state ("open" "stale" "orphan" "mismatch") "conflict" "missing" "missing" "manual")} (states state)]]
             [:p (when gap [:b "图页字段待补 · "]) note]
             (when record
               [:p.sp-ref (str (:document record) " / " (:edition record) " · " (:locator record) " · " (:reviewer record) " · " (:note record) (when (:detail record) (str " · " (:detail record))))])
             (when draft
               (if (= key @editing)
                 [form draft task record editing]
                 [:div.form-actions
                  (when (:binding task) [:button {:disabled (some? @editing) :on-click #(reset! editing key)} (if record "重新核对" "登记资料")])
                  (when record [:button {:on-click #(save-entry! draft task nil)} "移除本次引用"])]))])]]))))
