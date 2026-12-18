(ns aspen-to-pid.frontend.drawing-basis
  "由当前草稿生成可下载的只读绘图依据。"
  (:require ["./drawing-basis.js" :as drawing-basis]
            ["./legacy-model-guard.js" :as legacy]
            ["./input-archive.js" :as input-archive]
            [aspen-to-pid.report-diff :as report-diff]
            [aspen-to-pid.knowledge-trace :as trace]
            [aspen-to-pid.frontend.remote :as remote]
            [aspen-to-pid.frontend.engineering-library :as library]
            [aspen-to-pid.frontend.review :as engineering]
            [aspen-to-pid.frontend.design-review :as design]
            [aspen-to-pid.frontend.drawing-rules :as rules]
            [aspen-to-pid.frontend.stream-csv :as stream-csv]
            [aspen-to-pid.frontend.t101-overlay :as t101-overlay]
            [aspen-to-pid.frontend.branch-preview :as branch-preview]
            [aspen-to-pid.frontend.result-reimport :as result-reimport]
            [aspen-to-pid.frontend.session-ui :as session-ui]
            [aspen-to-pid.frontend.session-log :as session-log]
            [clojure.string :as str]
            [re-frame.core :as rf]))

(defn- archive-target [db]
  (let [id (get-in db [:remote :drawing-id]) version (get-in db [:remote :drawing-base])
        saved (get-in db [:remote :drawing-saved]) active (get-in db [:drawing_book :active_id])
        saved-book (:drawing_book saved)
        sheet (when saved-book (first (filter #(= active (:id %)) (:sheets saved-book))))
        page (if saved-book (:id sheet) (when (= active "sheet-1") "legacy"))
        source (if saved-book (get-in sheet [:snapshot :input_source]) (:input_source saved))]
    (when (and id version page source) {:id id :version version :page-id page :source source})))

(defn- archive-key [target]
  ((juxt :id :version :page-id) target))

(defn- archive-url [{:keys [id version page-id]}]
  (str "/api/drawings/" (js/encodeURIComponent id) "/versions/" version
       "/input-sources/" (js/encodeURIComponent page-id)))

(rf/reg-fx :input-archive/upload-file
  (fn [{:keys [target token file]}]
    (-> (input-archive/uploadInputSource (archive-url target) file)
        (.then #(rf/dispatch [:input-archive/success target token (js->clj % :keywordize-keys true)]))
        (.catch #(rf/dispatch [:input-archive/error target token (.-message %)])))))

(rf/reg-event-fx :input-archive/upload
  (fn [{:keys [db]} [_ file]]
    (when-let [target (archive-target db)]
      (let [token (str (random-uuid))]
        {:db (assoc db :input-archive {:target (archive-key target) :token token :message "正在核对并归档原文件…"})
         :input-archive/upload-file {:target target :token token :file file}}))))

(rf/reg-event-fx :input-archive/check
  (fn [{:keys [db]} _]
    (when-let [target (archive-target db)]
      (let [token (str (random-uuid))]
        {:db (assoc db :input-archive {:target (archive-key target) :token token :message "正在查询归档…"})
         :http {:url (archive-url target) :success [:input-archive/success target token]
                :failure [:input-archive/check-failed target token]}}))))

(defn- archive-response-current? [db target token]
  (and (= (archive-key target) (get-in db [:input-archive :target]))
       (= token (get-in db [:input-archive :token]))
       (= (archive-key target) (some-> (archive-target db) archive-key))))

(rf/reg-event-db :input-archive/success
  (fn [db [_ target token result]]
    (if (archive-response-current? db target token)
      (assoc db :input-archive {:target (archive-key target) :data result :message "源文件已归档并核对摘要。"}) db)))

(rf/reg-event-db :input-archive/error
  (fn [db [_ target token message]]
    (if (archive-response-current? db target token)
      (assoc db :input-archive {:target (archive-key target) :message (or message "输入文件归档失败。")}) db)))

(rf/reg-event-db :input-archive/check-failed
  (fn [db [_ target token error]]
    (if (archive-response-current? db target token)
      (assoc db :input-archive {:target (archive-key target)
                                :message (if (= 404 (:http-status error)) "此版本图页尚未归档源文件。"
                                             (get-in error [:error :message] "查询归档失败。"))}) db)))

(defn- input-archive-panel [db]
  (if-let [target (archive-target db)]
    (let [state (when (= (archive-key target) (get-in db [:input-archive :target])) (:input-archive db))]
      [:div
       [:p.hint (str "归档已保存的 V" (:version target) " / 图页 " (:page-id target)
                     "；须选择与该版本登记的摘要一致的原文件。保存或恢复时会继承同图页摘要一致的已有附件；未归档的文件仍需提交。归档不证明导入映射、来源真实性或工程审核。")]
       [:p.hint (str "已保存版本登记 SHA-256：" (get-in target [:source :sha256])
                     "；格式：" (get-in target [:source :format]) "；字节数：" (get-in target [:source :size_bytes]))]
       [:button {:type "button" :on-click #(rf/dispatch [:input-archive/check])} "检查已归档文件"]
       [:label.upload-button "选择原 JSON 归档"
        [:input {:type "file" :accept ".json,application/json"
                 :on-change (fn [event] (let [input (.-target event) file (aget (.-files input) 0)]
                                          (when file (rf/dispatch [:input-archive/upload file]))
                                          (set! (.-value input) "")))}]]
       (when-let [message (:message state)] [:p.hint {:role "status"} message])
       (when-let [data (:data state)]
         [:div [:p.hint (str "SHA-256：" (:source_sha256 data) "；字节数：" (:source_size_bytes data)
                             "；归档时间：" (:created_at data))]
          [:a {:href (str (archive-url target) "/file") :download "input-source.json"} "下载已归档源文件"]])])
    (when (get-in db [:remote :drawing-id])
      [:p.hint "当前图页的已保存版本未登记输入文件摘要，或图页尚未保存。"])))

(defn- download!
  "下载包含完整设备、接口和物流的 JSON 依据。"
  [report]
  (let [blob (js/Blob. #js [(js/JSON.stringify (clj->js report) nil 2)] #js {:type "application/json"})
        url (.createObjectURL js/URL blob)
        anchor (.createElement js/document "a")]
    (set! (.-href anchor) url)
    (set! (.-download anchor) "pfd-drawing-basis.json")
    (.click anchor)
    (.revokeObjectURL js/URL url)))

(rf/reg-fx :basis/download-report download!)

(rf/reg-event-fx :basis/load-saved
  (fn [{:keys [db]} _]
    (let [id (get-in db [:remote :drawing-id]) version (get-in db [:remote :drawing-base])]
      (if (and id version)
        {:db (assoc db :basis-message "正在读取已保存版本的依据记录…")
         :http {:url (str "/api/drawings/" id "/versions/" version "/basis")
                :success [:basis/saved-loaded id version] :failure [:basis/saved-failed]}}
        {:db (assoc db :basis-message "请先保存图纸版本。")}))))
(rf/reg-event-db :basis/saved-loaded
  (fn [db [_ id version result]]
    (if (and (= id (get-in db [:remote :drawing-id])) (= version (get-in db [:remote :drawing-base])))
      (assoc db :basis-saved result :basis-message "已读取该版本的依据和修改记录。") db)))
(rf/reg-event-db :basis/saved-failed
  (fn [db [_ result]] (assoc db :basis-message (get-in result [:error :message] "读取依据失败。"))))
(rf/reg-event-fx :basis/request-checked
  (fn [{:keys [db]} _]
    (let [id (get-in db [:remote :drawing-id]) version (get-in db [:remote :drawing-base])]
      (if (and id version (= (remote/drawing-snapshot db) (get-in db [:remote :drawing-saved])))
        {:http {:url (str "/api/drawings/" id "/versions/" version "/basis/checked")
                :success [:basis/checked-loaded id version] :failure [:basis/saved-failed]}}
        {:db (assoc db :basis-message "当前草稿与已保存版本不同，请先保存并重新检查。")}))))
(rf/reg-event-fx :basis/checked-loaded
  (fn [{:keys [db]} [_ id version result]]
    (if (and (= id (get-in db [:remote :drawing-id])) (= version (get-in db [:remote :drawing-base]))
             (= (remote/drawing-snapshot db) (get-in db [:remote :drawing-saved])))
      {:db (assoc db :basis-message "数据门禁已通过；报告仍需工程审核。") :basis/download-report result}
      {:db (assoc db :basis-message "画布或版本已变化，请重新保存并检查。")})))
(rf/reg-event-db :basis/draft
  (fn [db [_ field value]]
    (let [first-edit? (nil? (:basis-base db))]
      (-> db
          (cond-> first-edit? (assoc :basis-base (:case db) :basis-form (or (get-in db [:case :engineering_basis]) {})))
          (assoc-in [:basis-form field] value)
          (assoc :basis-message nil)))))

(rf/reg-event-db :basis/discard
  (fn [db _] (assoc db :basis-base nil :basis-form nil :basis-message "已放弃未应用的依据草稿。")))

(rf/reg-event-db :basis/apply
  (fn [db _]
    (let [form (:basis-form db)]
      (if (and (legacy/supportsLegacyModel (clj->js (:case db))) (:case db) (:basis-base db) (= (:basis-base db) (:case db))
               (every? #(and (string? %) (<= (count %) 2000)) (vals (dissoc form :review))))
        (-> db
            (assoc-in [:case :engineering_basis] form)
            (assoc-in [:case :schema_version] "0.2.0")
            (assoc-in [:case :provenance :review_status] "unreviewed")
            (cond-> (:pid db) (update-in [:pid :items] #(mapv (fn [item] (if (contains? #{"confirmed" "rejected"} (:status item)) (assoc item :status "needs-review" :reviewer nil) item)) %)))
            (assoc :basis-base nil :basis-form nil :basis-message "已应用到草稿；请保存图纸版本。"))
        (assoc db :basis-message (if (legacy/supportsLegacyModel (clj->js (:case db)))
                                   "案例已变化或输入无效；请放弃草稿并重新编辑。"
                                   "当前编辑不支持此工艺模型版本或连接点；未修改模型。"))))))

(defn- added-issue-count [added]
  (+ (count (:global added)) (reduce + (map #(count (:issues %)) (:pages added)))))

(defn- added-issue-content [added]
  [:div
   (when (seq (:global added))
     [:ul (for [[index issue] (map-indexed vector (:global added))]
            ^{:key index} [:li (str (:entity issue) "：" (:message issue))])])
   (for [page (:pages added)]
     ^{:key (:sheet_id page)} [:div
       [:strong (str (or (:title page) "未命名图页") " [" (:sheet_id page) "]")]
       [:ul (for [[index issue] (map-indexed vector (:issues page))]
              ^{:key index} [:li (str (:entity issue) "：" (:message issue))])]])])

(defn- saved-panel [db]
  (let [id (get-in db [:remote :drawing-id]) version (get-in db [:remote :drawing-base])
        saved (:basis-saved db)
        same-version? (and saved (= id (:drawing_id saved)) (= version (:version saved)))
        current? (= (remote/drawing-snapshot db) (get-in db [:remote :drawing-saved]))
        evidence (:evidence saved) issues (:issues evidence) changes (get-in evidence [:changes :items])
        page-issues (set (mapcat :issues (:pages evidence)))
        global-issues (remove page-issues issues)
        new-blockers (report-diff/added evidence (:current_page_issues saved) (:current_issues saved) "blocker")
        new-warnings (report-diff/added evidence (:current_page_issues saved) (:current_issues saved) "warning")
        resolved-blockers (report-diff/resolved evidence (:current_page_issues saved) (:current_issues saved) "blocker")]
    [:div.basis-gate
     [:h3 "已保存版本的数据门禁与记录"]
     [:p.hint "草稿可随时保存。核查包要求关键字段来源及依据、图例登记和已连接端口的图面锚点完整；通过数据门禁仍不代表工程审核或正式出图许可。"]
     [:button {:disabled (or (nil? id) (nil? version)) :on-click #(rf/dispatch [:basis/load-saved])} "检查已保存版本"]
     (when-not current? [:p.table-notice "当前草稿与已保存版本不同；结果只对应已保存版本。请先保存草稿再检查。"])
     (when (seq (:edit_journal db))
       [:button {:disabled (or (nil? id) (not current?)) :on-click #(rf/dispatch [:journal/checkpoint])} "分段当前页的修改记录"])
     (when same-version?
       [:div
        [:p (str "版本 V" version " · " (if (:reconstructed saved) "旧版本按当前规则重建，非保存时记录" "保存时冻结")
                 " · 数据门禁：" (if (= "blocked" (:gate evidence)) "未通过" "可进入人工复核"))]
        ^{:key (str id "-" version)} [design/panel id version current?]
        (for [page (:pages evidence) :when (:knowledge_usage page)]
          ^{:key (:sheet_id page)}
          [:details [:summary (str (:title page) " · 保存时知识依据 " (count (:knowledge_usage page)) " 条")]
           (when-let [result (:engineering_review page)] [engineering/results result true])
           [library/citations (:knowledge_usage page) true]])
        (when-let [materials (seq (get-in saved [:session_basis :materials]))]
          [:details [:summary (str "该版本的会话资料（" (count materials) " 条）")]
           (for [m materials] ^{:key (:id m)} [session-ui/message (get-in saved [:session_basis :session_id]) m])])
        [:p (str "保存时检查器：" (or (:report_version evidence) "未知") " · 当前检查器：" (or (:current_report_version saved) "未知"))]
        [:p (str "按当前规则重新检查：" (if (= "ready-for-review" (:current_gate saved)) "可进入人工复核" "未通过"))]
        (when (pos? (added-issue-count new-blockers))
          [:div.reimport-blocked [:strong "当前规则新增的阻断项；保存时的历史记录保持不变。"]
           [added-issue-content new-blockers]])
        (when (pos? (added-issue-count resolved-blockers))
          [:details [:summary (str "当前规则不再报告的历史阻断项（" (added-issue-count resolved-blockers) " 项）；历史门禁保持不变")]
           [added-issue-content resolved-blockers]])
        (when (pos? (added-issue-count new-warnings))
          [:details [:summary (str "当前规则新增的提示（" (added-issue-count new-warnings) " 项）；历史记录保持不变")]
           [added-issue-content new-warnings]])
        [:p.hint (str "快照 SHA-256：" (:snapshot_sha256 evidence))]
        [:p (str "修改人：" (or (:editor evidence) "未填写") "（未认证） · 修改依据：" (or (:reason evidence) "未填写"))]
        [:h4 "检查结果"]
        (when (seq global-issues)
          [:ul (for [[i issue] (map-indexed vector global-issues)]
                 ^{:key i} [:li (str (if (= "blocker" (:severity issue)) "阻断 · " "待核对 · ") (:entity issue) "：" (:message issue))])])
        (for [page (:pages evidence) :when (seq (:issues page))]
          ^{:key (:sheet_id page)}
          [:details [:summary (str (or (:title page) "未命名图页") " [" (:sheet_id page) "] · " (count (:issues page)) " 项")]
           [:ul (for [[i issue] (map-indexed vector (:issues page))]
                  ^{:key i} [:li (str (if (= "blocker" (:severity issue)) "阻断 · " "待核对 · ") (:entity issue) "：" (:message issue))])]])
        [:button {:disabled (or (not current?) (not= "ready-for-review" (:gate evidence)) (not= "ready-for-review" (:current_gate saved)))
                  :on-click #(rf/dispatch [:basis/request-checked])} "下载数据门禁核查包"]
        [:h4 "逐次编辑记录（按图页）"]
        (for [page (:pages evidence)]
          ^{:key (:sheet_id page)}
          [:details
           [:summary (str (:title page) " · " (count (:edit_journal page)) " 条（身份未经认证）")]
           (if (seq (:edit_journal page))
             [:ol (for [[idx entry] (map-indexed vector (:edit_journal page))]
                    ^{:key idx} [:li
                                 [:strong (str (:timestamp entry) " · " (:event entry))]
                                 [:span (str " · 修改人：" (or (:editor entry) "未填写") " · 依据：" (or (:reason entry) "未填写"))]
                                 [:ul (for [[j change] (map-indexed vector (:changes entry))]
                                        ^{:key j} [:li (str (pr-str (:path change)) "：" (if (:before_present change) (:before_json change) "未存在")
                                                            " → " (if (:after_present change) (:after_json change) "已移除"))])]])]
             [:p.hint "此图页尚无逐次编辑记录；旧版本中的历史操作不能补造。"])])
        [:h4 "与上一保存版本的差异"]
        (if (get-in evidence [:changes :initial_version])
          [:p.hint "首版为初始快照，没有上一版本。"]
          (if (seq changes)
            [:ul (for [[i change] (map-indexed vector (take 100 changes))]
                   ^{:key i} [:li (str (pr-str (:path change)) "：" (if (:before_present change) (pr-str (:before change)) "未存在")
                                       " → " (if (:after_present change) (pr-str (:after change)) "已移除"))])]
            [:p.hint "与上一版本没有内容差异。 "]))
        (when (> (count changes) 100) [:p.hint (str "界面展示前 100 项；完整记录可从核查包查看，共 " (count changes) " 项。")])
        (when (pos? (or (get-in evidence [:changes :omitted]) 0))
          [:p.error-message (str "差异超过记录上限，另有 " (get-in evidence [:changes :omitted]) " 项未记录；请比较完整版本快照。")])])
     (when-let [message (:basis-message db)] [:p.hint {:role "status"} message])]))
(defn- endpoint-label
  "格式化明确端点；空端点是边界。"
  [endpoint boundary]
  (if endpoint (str (:unit_id endpoint) " / " (:port_id endpoint)) boundary))

(defn- equipment-details
  "按设备折叠图例来源、设计条件和实例端口。"
  [unit]
  [:details.basis-item
   [:summary [:strong (str (or (:tag unit) "位号待定") " · " (:name unit))]
    [:span.basis-item-meta (str (:id unit) " · " (count (:ports unit)) " 个端口")]]
   [:div.basis-item-body
    [:p (str "图例：" (or (get-in unit [:symbol :name]) "未绑定") " · " (or (get-in unit [:symbol :source]) "来源待定"))]
    [:p.hint (str "图例选择：" (if-let [source (get-in unit [:symbol_selection :source_reference])]
                                 (str "单台设备专属；依据：" source) "使用设备类型默认图例"))]
    [:p.hint (str "工艺用途：" (or (:process_role unit) "待定") "；来源："
                  (or (get-in unit [:field_provenance :process_role :origin]) "待定")
                  "；依据：" (or (get-in unit [:field_provenance :process_role :source_reference]) "待定"))]
    [:p.hint (str "名称来源：" (or (get-in unit [:field_provenance :name :origin]) "待定")
                  "；位号来源：" (or (get-in unit [:field_provenance :tag :origin]) "待定")
                  "；类型来源：" (or (get-in unit [:field_provenance :type :origin]) "待定"))]
    [:p.hint (str "设计温度：" (if-let [entry (get-in unit [:design_conditions :temperature_k])]
                                  (str (:value entry) " K（依据：" (:source_reference entry) "）") "待定")
                  "；设计绝压：" (if-let [entry (get-in unit [:design_conditions :pressure_pa_abs])]
                                  (str (:value entry) " Pa（依据：" (:source_reference entry) "）") "待定"))]
    (when-let [catalog (get-in unit [:symbol :catalog])]
      [:p.hint (str "图例版本：" (or (:asset_version catalog) "待定") "；范围：" (or (:drawing_scope catalog) "待定")
                    "；许可：" (or (:license catalog) "待定") "；CAD：" (or (:cad_block catalog) "待定")
                    "；端口说明：" (or (:ports catalog) "待定")
                    "；项目使用声明：" (case (get-in unit [:symbol :usage_state])
                                              "project-allowed" "登记方声明允许（未核验）"
                                              "project-restricted" "登记方声明不允许"
                                              "renderer-unverified" "绘图程序未绑定或已变化，须重新声明" "未声明"))])
    (when (get-in unit [:symbol :geometry_frozen])
      [:p.hint "预置图例的矢量定义及版本 1 图面端口引线算法已固定；完整渲染程序仍未固定。"])
    [:p.hint "图例和接管均须人工核对；图面锚点不是实际接管设计。"]
    [:div.basis-table-scroll
     [:table.basis-table
      [:thead [:tr [:th "端口"] [:th "方向"] [:th "用途 / 介质侧 / 相态"] [:th "方位 / 偏移"] [:th "关联物流"] [:th "图例锚点"] [:th "锚点来源"]]]
      [:tbody (for [port (:ports unit)]
                ^{:key (:id port)}
                [:tr [:td (:id port)] [:td (:direction port)]
                 [:td (str (or (:process_role port) "待定") " / " (or (:service port) "待定") " / " (or (:phase port) "待定"))]
                 [:td (str (or (:side port) "待定") " / " (if (nil? (:offset port)) "待定" (:offset port)))]
                 [:td (if (seq (:streams port)) (str/join "、" (:streams port)) "未连接")]
                 [:td (case (:binding_status port) "matched" "已匹配（待核对）" "mismatch" "失配" "未绑定")]
                 [:td (or (get-in port [:field_provenance :symbol_binding :origin]) "待定")]])]]]]])

(defn- stream-table
  "按物流汇总拓扑和工况，缺项显示待定。"
  [streams]
  [:div.basis-table-scroll
   [:table.basis-table
    [:thead [:tr [:th "物流"] [:th "来源 → 去向"] [:th "温度 (K)"] [:th "绝压 (Pa)"] [:th "质量流量 (kg/h)"] [:th "字段来源"]]]
    [:tbody
     (for [stream streams]
       ^{:key (:id stream)}
       [:tr
        [:td [:strong (or (:tag stream) "位号待定")] [:br] (str (:name stream) " [" (:id stream) "]")]
        [:td (str (endpoint-label (:from stream) "输入边界") " → " (endpoint-label (:to stream) "输出边界"))]
        (for [field [:temperature_k :pressure_pa_abs :mass_flow_kg_h]]
          ^{:key (name field)} [:td (if (nil? (get stream field)) "待定" (str (get stream field)))])
        [:td (str "名称：" (or (get-in stream [:field_provenance :name :origin]) "待定")
                  "；来源：" (or (get-in stream [:field_provenance :from :origin]) "待定")
                  "；去向：" (or (get-in stream [:field_provenance :to :origin]) "待定")
                  "；温度：" (or (get-in stream [:field_provenance :temperature_k :origin]) "待定")
                  "；绝压：" (or (get-in stream [:field_provenance :pressure_pa_abs :origin]) "待定")
                  "；流量：" (or (get-in stream [:field_provenance :mass_flow_kg_h :origin]) "待定")
                  "；组成：" (or (get-in stream [:field_provenance :mass_fractions :origin]) "待定"))]])]]])

(defn panel
  "按概览、版本门禁、数据来源及编辑分区展示当前绘图依据。"
  []
  (let [db @(rf/subscribe [:app])
        form (or (:basis-form db) (get-in db [:case :engineering_basis]) {})
        report (when (:case db)
                 (assoc (js->clj (drawing-basis/basis (clj->js (select-keys db [:case :symbols :mapping])))
                                  :keywordize-keys true) :input_source (:input_source db)
                        :knowledge_pack (:version @library/catalog) :knowledge_usage (library/usage db) :engineering_review (library/analysis db)
                        :session_basis {:session_id (get-in db [:session :id]) :materials (session-log/materials db)}))]
    [:section.storage-panel.basis-page
     [:div.section-heading
      [:div [:h2 "绘图依据"] [:p "按当前图页查看来源、规则、端口和待核对事项；保存后可检查对应版本。"]]
      (when report [:button {:on-click #(download! report)} "下载草稿依据 JSON"])]
     (when-let [items (seq (session-log/materials db))]
       [:details [:summary (str "本会话的出图要求和参考资料（" (count items) " 条）")]
        (for [m items] ^{:key (:id m)} [session-ui/message (get-in db [:session :id]) m])])
     (if-not report
       [:p.hint "请先加载工艺数据。"]
       [:div
        [:div.basis-overview
         [:div.basis-stat [:small "当前案例"] [:strong (:title report)]]
         [:div.basis-stat [:small "设备"] [:strong (count (:equipment report))]]
         [:div.basis-stat [:small "物流"] [:strong (count (:streams report))]]
         [:div.basis-stat.basis-stat-warning [:small "待核对事项"] [:strong (count (:unresolved report))]]]
        [:p.basis-notice "图例、端口和来源仍须工程审核；当前结果不构成正式出图许可。"]
        [:details.basis-section {:id "basis-review"}
         [:summary [:span [:strong "规范检查与精馏选型"] [:small "本页工况、采用标准、候选回路"]]]
         (when @library/error [:p.inline-error @library/error])
         [engineering/panel db]]
        [:details.basis-section {:id "basis-knowledge"}
         [:summary [:span [:strong "知识依据"] [:small (str (count (:knowledge_usage report)) " 条 · 当前图页")]]]
         (when @library/error [:p.inline-error @library/error])
         [library/citations (:knowledge_usage report) false]]
        [:details.basis-section
         [:summary [:span [:strong "版本与数据门禁"] [:small "检查已保存版本及修改记录"]]]
         [saved-panel db]]
        [:details.basis-section
         [:summary [:span [:strong "项目绘图规则"] [:small "当前图页的附加检查条件"]]]
         [rules/panel db]]
        [:details.basis-section {:id "basis-branch-preview" :open (true? (get-in db [:branch-ui :from-proposal?]))}
         [:summary [:span [:strong "支路临时预览"] [:small "显式连接点与物流；支持独立草稿"]]]
         [branch-preview/panel db]]
        [:details.basis-section
         [:summary [:span [:strong "重新导入模拟结果"] [:small "对照差异，选择更新已有物流工况"]]]
         [result-reimport/panel db]]
        [:details.basis-section
         [:summary [:span [:strong "导入 T101 物流号映射"] [:small "核对模拟数据并预览参考编号"]]]
         [t101-overlay/panel db]]
        [:details.basis-section {:id "basis-stream-csv"}
         [:summary [:span [:strong "导入物流 CSV"] [:small "预览并更新已有物流工况"]]]
         [stream-csv/panel db]]
        [:details.basis-section
         [:summary [:span [:strong "案例与组分来源"] [:small (str (count (:components report)) " 个组分 · 图例登记 " (:registry_version report))]]]
         [:div.basis-section-body
          (if-let [source (:input_source db)]
            [:p.hint (str "首次载入文件 SHA-256（浏览器登记）：" (:sha256 source) "；格式：" (:format source)
                          "；字节数：" (:size_bytes source) "。摘要不验证工程真实性。"
                          (when (:pending-input db) "首次保存会一并归档原文件；刷新或关闭页面前请先保存。"))]
            [:p.hint "当前图页未登记输入文件摘要（内置案例或旧图纸可能没有该记录）。"])
          [input-archive-panel db]
          (when-let [basis (get-in report [:candidate_scheme :module_basis])]
            [:div
             [:h4 (if (= "aspen-export" (get-in report [:provenance :origin])) "Aspen 模块依据" "输入模块依据")]
             [:p.hint "以下为带来源的模块数据，不代表候选设备的设计负荷或实际塔内件。"]
             [:ul (for [[key label unit] [[:condenser_duty_kw "模块冷凝负荷" " kW"]
                                          [:reboiler_duty_kw "模块再沸负荷" " kW"]
                                          [:theoretical_stages "输入理论级" " 级"]]
                        :let [record (get basis key)] :when record]
                    ^{:key (name key)} [:li (str label "：" (:value record) unit "；来源：" (:source_reference record))])]
             (when-let [sections (:packing_sections basis)]
               [:p (str "输入填料段：" (str/join "、" (map #(str (:stage_from %) "–" (:stage_to %) " 级") (:value sections)))
                        "；来源：" (:source_reference sections))])])
          (when-let [notes (not-empty (get-in db [:case :provenance :notes]))]
            [:div [:strong "原始来源说明"] [:p {:style {:white-space "pre-wrap"}} notes]])
          [:p (str "案例名称来源：" (or (get-in report [:field_provenance :title :origin]) "待定")
                   "；运行状态来源：" (or (get-in report [:simulation :field_provenance :run_status :origin]) "待定")
                   "；物性方法来源：" (or (get-in report [:simulation :field_provenance :property_method :origin]) "待定"))]
          [:p (str "模拟运行状态：" (or (get-in report [:simulation :run_status]) "待定")
                   "；物性方法：" (if (str/blank? (get-in report [:simulation :property_method])) "待定" (get-in report [:simulation :property_method])))]
          [:p.hint "CAS 仅检查格式和校验位；通过不代表已登记或与所填物质匹配。"]
          [:ul (for [component (:components report)]
                 ^{:key (:id component)} [:li (str (:name component) " [" (:id component) "] · CAS："
                    (if (nil? (:cas component)) "待定" (if (= "" (:cas component)) "（空）" (:cas component)))
                    "；名称来源：" (or (get-in component [:field_provenance :name :origin]) "待定") "；CAS 来源："
                    (or (get-in component [:field_provenance :cas :origin]) "待定"))])]]]
        [:details.basis-section
         [:summary [:span [:strong "设备、图例与端口"] [:small (str (count (:equipment report)) " 台设备，展开查看端口")]]]
         [:div.basis-section-body (for [unit (:equipment report)] ^{:key (:id unit)} [equipment-details unit])]]
        [:details.basis-section
         [:summary [:span [:strong "物流与工况"] [:small (str (count (:streams report)) " 条物流及其字段来源")]]]
         [:div.basis-section-body [stream-table (:streams report)]]]
        [:details.basis-section
         [:summary [:span [:strong "工程依据说明"] [:small "公用工程、控制意图、布局约束等"]]]
         [:div.basis-section-body
          [:p.hint "填写已知依据及来源；空白为待定，不代表没有公用工程或控制。"]
          (when (legacy/supportsLegacyModel (clj->js (:case db)))
            (let [notes (or (:unresolved form) "")
                  existing (set (str/split-lines notes))]
              [:label.basis-field [:span "追加知识参考"]
               [:select {:value ""
                         :on-change (fn [e]
                                      (let [key (.. e -target -value)]
                                        (when (seq key)
                                          (rf/dispatch-sync [:basis/draft :unresolved
                                                             (str notes (when (seq notes) "\n") (trace/marker key))]))))}
                [:option {:value ""} "选入其他待定事项，应用依据后生效"]
                (for [{:keys [id active type]} (:entries @library/catalog)
                      :let [mark (trace/marker id)]]
                  ^{:key id} [:option {:value id :disabled (or (existing mark) (= "rejected" (:status active))
                                                               (> (+ (count notes) (count mark) 1) 2000))}
                              (str id " " type " " (:title active))])]]))
          [:p.hint "删掉整行引用标记可取消手动参考。每次保存按当时的引用版本冻结，不自动改变流程或认定合规。"]
          (for [[field label] [[:utilities "公用工程"] [:controls "控制意图"] [:layout_constraints "布局约束"] [:unresolved "其他待定事项"]]]
            ^{:key (name field)} [:label.basis-field [:span label]
             [:textarea {:value (get form field "") :max-length 2000 :rows 2
                         :on-change #(rf/dispatch-sync [:basis/draft field (.. % -target -value)])}]])
          [:div.form-actions
           [:button {:disabled (nil? (:basis-base db)) :on-click #(rf/dispatch [:basis/apply])} "应用依据到草稿"]
           [:button {:disabled (nil? (:basis-base db)) :on-click #(rf/dispatch [:basis/discard])} "放弃依据草稿"]]
          (when-let [message (:basis-message db)] [:p.hint {:role "status"} message])]]
        [:details.basis-section
         [:summary [:span [:strong "待核对事项"] [:small (str (count (:unresolved report)) " 项需人工检查")]]]
         [:div.basis-section-body [:ul.basis-warnings
          (for [[idx warning] (map-indexed vector (:unresolved report))] ^{:key idx} [:li warning])]]]])]))
