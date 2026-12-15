(ns aspen-to-pid.frontend.tables
  "查看并导出与不可变图纸版本对应的设备表、物流表。"
  (:require [aspen-to-pid.frontend.remote :as remote]
            [aspen-to-pid.frontend.tables-edit :as tables-edit]
            [reagent.hooks :as hooks]
            [re-frame.core :as rf]))

(rf/reg-event-fx :tables/select-version
  (fn [{:keys [db]} [_ id version]]
    (if (and id version)
      {:db (assoc db :tables {:loading? true :target [id version]})
       :http {:url (str "/api/drawings/" id "/versions/" version "/tables")
              :success [:tables/loaded id version] :failure [:tables/failed id version]}}
      {:db (assoc db :tables {})})))

(rf/reg-event-db :tables/loaded
  (fn [db [_ id version result]]
    (if (and (= [id version] (get-in db [:tables :target]))
             (= id (get-in db [:remote :drawing-id]))
             (= version (get-in db [:remote :drawing-base])))
      (-> db (assoc :tables {:target [id version] :loading? false :result result})
          (update-in [:remote :drawing-head] #(max (or % 0) (or (:head_version result) 0)))) db)))

(rf/reg-event-db :tables/failed
  (fn [db [_ id version error]]
    (if (= [id version] (get-in db [:tables :target]))
      (assoc db :tables {:target [id version] :loading? false
                         :message (get-in error [:error :message] "表格加载失败")}) db)))

(rf/reg-event-db :tables/show-current
  (fn [db _] (assoc-in db [:tables :view] :current)))

(rf/reg-event-fx :tables/show-book
  (fn [{:keys [db]} _]
    (let [[id version] (get-in db [:tables :target])
          loading? (get-in db [:tables :book-loading?])
          cached (get-in db [:tables :book-result])]
      (cond
        (or (nil? id) (nil? version)) {}
        (or loading? cached) {:db (assoc-in db [:tables :view] :book)}
        :else {:db (-> db (assoc-in [:tables :view] :book)
                       (assoc-in [:tables :book-loading?] true)
                       (assoc-in [:tables :book-error] nil))
               :http {:url (str "/api/drawings/" id "/versions/" version "/book-tables")
                      :success [:tables/book-loaded id version] :failure [:tables/book-failed id version]}}))))

(rf/reg-event-db :tables/book-loaded
  (fn [db [_ id version result]]
    (if (and (= [id version] (get-in db [:tables :target]))
             (= id (get-in db [:remote :drawing-id]))
             (= version (get-in db [:remote :drawing-base])))
      (-> db (assoc-in [:tables :book-loading?] false) (assoc-in [:tables :book-result] result)) db)))

(rf/reg-event-db :tables/book-failed
  (fn [db [_ id version error]]
    (if (and (= [id version] (get-in db [:tables :target]))
             (= id (get-in db [:remote :drawing-id]))
             (= version (get-in db [:remote :drawing-base])))
      (-> db (assoc-in [:tables :book-loading?] false)
          (assoc-in [:tables :book-error] (get-in error [:error :message] "图册表格加载失败"))) db)))

(defn- table-block
  "渲染一个只读版本表并提供对应范围的 CSV 导出。"
  [title kind data id version selection locate! scope]
  [:section.generated-table
   [:div.generated-table-heading
    [:div [:h3 title] [:span.hint (str (count (:rows data)) " 条记录")]]
    [:a.table-download {:href (str "/api/drawings/" id "/versions/" version (if (= scope :book) "/book-tables/" "/tables/") kind "/csv")
                        :download true} "下载 CSV"]]
   [:div.generated-table-scroll
    [:table
     [:thead [:tr (for [column (:columns data)] ^{:key (:key column)} [:th {:scope "col"} (:label column)])]]
     [:tbody
      (for [row (:rows data)]
        ^{:key (str (or (:sheet_id row) "") ":" (or (:id row) ""))}
        [:tr {:class (when (and (= scope :current) selection (= (:kind selection) (case kind "equipment" "unit" "streams" "stream" nil))
                                (= (:id selection) (:id row))) "table-row-selected")}
         (for [column (:columns data)
               :let [value (get row (keyword (:key column)))]]
           ^{:key (:key column)}
           [:td {:class (str (when (nil? value) "pending-value ")
                             (cond (contains? #{"mass_fractions" "undeclared_components"} (:key column)) "fraction-cell"
                                   (contains? #{"temperature_k" "pressure_pa_abs" "mass_flow_kg_h" "design_temperature_k" "design_pressure_pa_abs"} (:key column)) "numeric-cell"))}
            (if (and (= "id" (:key column)) locate!)
              [:button.table-object-link {:on-click #(locate! (case kind "equipment" "unit" "streams" "stream") (:id row) (:name row))}
               (str value)]
              (if (nil? value) "待定" (str value)))])])]]]])

(defn panel
  "在所选版本变化时重新请求表格，忽略过期响应。"
  [locate!]
  (let [db @(rf/subscribe [:app])
        {:keys [drawing-id drawing-base drawing-head drawing-saved]} (:remote db)
        {:keys [loading? message result view book-loading? book-error book-result]} (:tables db)
        editing? (get-in db [:tables-edit :open?])
        book? (= view :book)
        dirty? (and (:case db) (not= (remote/drawing-snapshot db) drawing-saved))
        can-locate? (and (not dirty?) (= "pfd" (:sheet_kind result)))
        selection (:selected-element db)]
    (hooks/use-effect (fn [] (rf/dispatch [:tables/select-version drawing-id drawing-base]) js/undefined)
                      [drawing-id drawing-base])
    [:section.storage-panel.tables-panel
     [:div.section-heading
      [:div [:h2 "设备表与物流表"]
       [:p "根据服务器保存的图纸版本生成；未提供的工程数据标记为待定。"]]
      (when (:case db)
        [:button {:on-click #(rf/dispatch [:tables-edit/toggle])}
         (if editing? "返回版本表格" "编辑草稿")])]
     (cond
       editing? [tables-edit/editor db]
       (or (nil? drawing-id) (nil? drawing-base)) [:p.hint "请先保存或打开图纸版本。"]
       loading? [:p.hint {:role "status"} "正在生成版本表格…"]
       message [:div [:p.error-message {:role "alert"} message]
                [:button {:on-click #(rf/dispatch [:tables/select-version drawing-id drawing-base])} "重试"]]
       (and result (= drawing-id (:drawing_id result)) (= drawing-base (:version result)))
       [:div
        [:div.tables-meta
         [:strong (str (:case_title result) " · 图纸 V" (:version result))]
         [:span (str "最新版本 V" drawing-head " · 来源 " (get-in result [:provenance :origin])
                     " · 模拟状态 " (get-in result [:simulation :run_status]))]
         [:a.table-download {:href (str "/api/drawings/" drawing-id "/versions/" drawing-base "/tables.xlsx")
                             :download true} "下载当前页 Excel"]
         [:a.table-download {:href (str "/api/drawings/" drawing-id "/versions/" drawing-base "/book-tables.xlsx")
                             :download true} "下载全图册 Excel"]]
        (when (not= drawing-base drawing-head)
          [:p.table-notice "当前查看历史版本，表格对应此历史版本。"])
        (when dirty? [:p.table-notice "画布有未保存修改；表格仍对应上次保存的版本。保存后会自动更新。"])
        [:div.form-actions
         [:button {:aria-pressed (not book?) :on-click #(rf/dispatch [:tables/show-current])} "当前图页"]
         [:button {:aria-pressed book? :on-click #(rf/dispatch [:tables/show-book])} "全图册逐页"]]
        [:p.hint "全图册按图页列出数据，同一对象可能跨页重复，不可直接相加。"]
        [:p.hint "Excel 为避免精度损失，将超过 15 位有效数字、极小数或大数保存为文本；文本不能直接用于数值计算。CSV 在表格软件中打开时可能被重新解析。"]
        [:p.hint "位号读取图纸版本中的输入或已确认修改；缺失的位号、设计温压及相态显示待定。物流工况来源与依据来自所选版本中的记录，输入声明尚未核验；未记录不等于来源已确认。组分质量分数显示所保存数值的十进制表示，极小数使用科学计数法；不代表源文件的原始文本精度；未声明组分列出未提供质量分数的 ID，不等于零。"]
        (cond
          (and book? book-loading?) [:p.hint {:role "status"} "正在生成图册逐页表格…"]
          (and book? book-error) [:div [:p.error-message {:role "alert"} book-error]
                                  [:button {:on-click #(rf/dispatch [:tables/show-book])} "重试图册表格"]]
          :else
          (let [shown (if book? book-result result) scope (if book? :book :current)
                locate (when (and (not book?) can-locate?) locate!)]
            [:<>
             (when book? [table-block "图页清单" "pages" (:pages shown) drawing-id drawing-base nil nil scope])
             (if locate
               [:p.hint "点击设备或物流 ID，可在当前保存版本的 PFD 中定位。"]
               [:p.hint "全图册表格不提供跨页定位；当前图页须与所选版本一致且为 PFD 才能定位。"])
             [table-block "设备表" "equipment" (:equipment shown) drawing-id drawing-base selection locate scope]
             [table-block "物流表" "streams" (:streams shown) drawing-id drawing-base selection locate scope]
             (if (:pid_generated shown)
               [:div [table-block "P&ID 阀门候选表" "pid-valves" (:pid_valves shown) drawing-id drawing-base selection nil scope]
                [table-block "P&ID 仪表候选表" "pid-instruments" (:pid_instruments shown) drawing-id drawing-base selection nil scope]
                (if (contains? shown :pid_signals)
                  [:div [:p.hint "信号关系及已填写详情均为草稿；缺项与工程签署待定。"]
                   [table-block "P&ID 信号关系草稿表" "pid-signals" (:pid_signals shown) drawing-id drawing-base selection nil scope]]
                  [:p.hint "当前服务不支持信号关系表，请更新并重启服务。"])]
               [:p.hint (if book? "所选版本的各图页均未生成 P&ID 候选。" "当前图页尚未生成 P&ID 候选；其他图页可在全图册逐页查看。")])]))]
       :else [:p.hint "正在等待版本表格…"]) ]))
