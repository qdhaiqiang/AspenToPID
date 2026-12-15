(ns aspen-to-pid.frontend.dxf
  "导出绑定版本的 DXF，并显示受控导入差异。"
  (:require ["./dxf-line-preview.js" :as line-preview]
            [aspen-to-pid.dxf-import-state :as import-state]
            [aspen-to-pid.frontend.remote :as remote]
            [aspen-to-pid.frontend.canvas :as canvas]
            [aspen-to-pid.frontend.pid-canvas :as pid-canvas]
            [clojure.string :as str]
            [re-frame.core :as rf]))

(defn- captured-routes [db]
  (let [book (:drawing_book db)
        sheet (first (filter #(= (:id %) (:active_id book)) (:sheets book)))]
    (if (= "pid" (:kind sheet)) (pid-canvas/capture-cad-routes db) (canvas/capture-cad-routes db))))

(defn- request-body
  "构造绑定图纸与不可变版本的请求。"
  [db]
  (import-state/context db))

(rf/reg-fx :dxf/read-file
  (fn [{:keys [file context token]}]
    (if (> (.-size file) (* 2 1024 1024))
      (rf/dispatch [:dxf/read-failed token context {:error {:message "DXF 文件不能超过 2 MB"}}])
      (let [reader (js/FileReader.)]
        (set! (.-onload reader)
              (fn [] (rf/dispatch [:dxf/file-read token context (second (.split (.-result reader) ","))])))
        (set! (.-onerror reader) #(rf/dispatch [:dxf/read-failed token context {:error {:message "DXF 文件读取失败"}}]))
        (.readAsDataURL reader file)))))

(rf/reg-fx :dxf/download
  (fn [data]
    (let [text (js/atob (:base64 data)) bytes (js/Uint8Array. (count text))
          extension (or (:extension data) "dxf")]
      (dotimes [i (count text)] (aset bytes i (.charCodeAt text i)))
      (let [blob (js/Blob. #js [bytes] #js {:type (case extension "dwg" "application/octet-stream" "html" "text/html;charset=utf-8" "application/dxf")})
            url (.createObjectURL js/URL blob) anchor (.createElement js/document "a")]
        (set! (.-href anchor) url)
        (set! (.-download anchor) (str "drawing-" (:drawing_id data) "-v" (:version data) "." extension))
        (.click anchor)
        (js/setTimeout #(.revokeObjectURL js/URL url) 1000)))))

(rf/reg-event-db :dxf/failure
  (fn [db [_ error]]
    (update db :dxf merge {:busy? false :message (get-in error [:error :message] "DXF 操作失败")})))

(rf/reg-event-fx :dxf/export
  (fn [{:keys [db]} [_ print?]]
    (try
      (let [rendered (captured-routes db)]
        {:db (update db :dxf merge {:busy? true :message "正在导出已保存版本和网页实际路线…"})
         :http {:url "/api/dxf/export" :method "POST" :body (cond-> (assoc (request-body db) :rendered rendered) print? (assoc :print_book true))
                :success (if print? [:dxf/print-ready] [:dxf/exported]) :failure [:dxf/failure]}})
      (catch :default error
        {:db (update db :dxf merge {:busy? false :message (.-message error)})}))))

(rf/reg-event-fx :dxf/print-ready
  (fn [{:keys [db]} [_ result]]
    {:db (update db :dxf merge {:busy? false
                                :message (str "已下载 " (:sheets result) " 页 A1 图册，可用浏览器打开并打印。")})
     :dxf/download result}))
(rf/reg-event-fx :dxf/exported
  (fn [{:keys [db]} [_ result]]
    {:db (update db :dxf merge {:busy? false :message (str "DXF 已生成。"
       (when-let [ids (seq (get-in result [:geometry_fidelity :label_conflicts]))]
         (str " 以下物流标注可能重叠，请在 CAD 中检查：" (str/join "、" ids) "。"))
       (when-let [hits (seq (get-in result [:geometry_fidelity :line_equipment_conflicts]))]
         (str " 物流可能穿过设备（共 " (get-in result [:geometry_fidelity :line_equipment_total]) " 处，最多列出 20 处）："
              (str/join "、" (map #(str (:stream_id %) "/" (:node_id %)) hits)) "；请检查 CAD 走线。"))
       (when-let [hits (seq (get-in result [:geometry_fidelity :line_crossings]))]
         (str " 物流可能交叉或重叠（共 " (get-in result [:geometry_fidelity :line_crossing_total]) " 组，最多列出 20 组）："
              (str/join "、" (map #(str/join " / " %) hits)) "；请核对交叉表达。"))
       (when (get-in result [:geometry_fidelity :label_check_limited]) " 图纸较大，标注与走线检查范围有限。")
       (if (= "pid-candidates" (get-in result [:geometry_fidelity :controls])) " P&ID 可审核回写管线对象位置，请检查文字、图框和工程内容。" " 已记录此次导出的路线基线；修改后可返回本页比较。"))})
     :dxf/download result}))

(rf/reg-event-fx :dxf/export-dwg
  (fn [{:keys [db]} _]
    (try
      (let [rendered (captured-routes db)]
        {:db (update db :dxf merge {:busy? true :message "正在生成并校验 DWG…"})
         :http {:url "/api/dwg/export" :method "POST" :body (assoc (request-body db) :rendered rendered)
                :success [:dxf/dwg-exported] :failure [:dxf/failure]}})
      (catch :default error
        {:db (update db :dxf merge {:busy? false :message (.-message error)})}))))
(rf/reg-event-fx :dxf/dwg-exported
  (fn [{:keys [db]} [_ result]]
    {:db (update db :dxf merge {:busy? false
                                :message (str "DWG 已生成（" (:dwg_version result) "，实体 " (:entities result)
                                              " 项，回读校验一致）；未在真实 AutoCAD 验证，打开后须逐项核对。"
                                              (when-let [ids (seq (get-in result [:geometry_fidelity :label_conflicts]))]
                                                (str " 以下标注可能重叠：" (str/join "、" ids) "。"))
                                              (when (get-in result [:geometry_fidelity :label_check_limited])
                                                " 图面标注检查范围有限。"))})
     :dxf/download result}))

(rf/reg-event-fx :dxf/select-file
  (fn [{:keys [db]} [_ file]]
    (let [token (str (random-uuid))]
      {:db (import-state/begin db token)
       :dxf/read-file {:file file :context (request-body db) :token token}})))

(rf/reg-event-db :dxf/cancel-read
  (fn [db _] (if (get-in db [:dxf :token]) (import-state/discard db) db)))

(rf/reg-event-db :dxf/read-failed
  (fn [db [_ token context error]] (import-state/failed db token context error)))
(rf/reg-event-fx :dxf/file-read
  (fn [{:keys [db]} [_ token context encoded]]
    (cond
      (not (import-state/active? db token)) {}
      (not= context (request-body db)) {:db (import-state/read-complete db token context encoded)}
      :else {:db (import-state/read-complete db token context encoded)
             :http {:url "/api/dxf/inspect" :method "POST" :body (assoc context :base64 encoded)
                    :success [:dxf/inspected token context] :failure [:dxf/read-failed token context]}})))
(rf/reg-event-db :dxf/inspected
  (fn [db [_ token context result]]
    (import-state/inspected db token context result)))

(rf/reg-event-db :dxf/decision
  (fn [db [_ key decision]] (assoc-in db [:dxf :decisions key] decision)))
(rf/reg-event-db :dxf/reviewer
  (fn [db [_ value]] (assoc-in db [:dxf :reviewer] value)))

(rf/reg-event-fx :dxf/apply
  (fn [{:keys [db]} _]
    (let [{:keys [encoded context report decisions reviewer]} (:dxf db)]
      (if (and (= context (request-body db)) (not (:blocked report)) (not (:stale report))
               (not (get-in db [:remote :drawing-busy?])) (not (:input-loading? db))
               (remote/saved-view? (remote/drawing-snapshot db) (get-in db [:remote :drawing-saved])))
        {:db (-> db (assoc-in [:remote :drawing-busy?] true)
                 (update :dxf merge {:busy? true :message "正在重新比较并保存审核记录…"}))
         :http {:url "/api/dxf/apply" :method "POST"
                :body (assoc context :base64 encoded :file_sha256 (:file_sha256 report)
                             :decisions decisions :reviewer (or reviewer ""))
                :success [:dxf/applied context (remote/drawing-snapshot db)] :failure [:dxf/apply-failed context]}}
        {:db (assoc-in db [:dxf :message] "请先等待图纸操作完成，并保存或处理当前画布修改，再重新比较。")}))))
(rf/reg-event-fx :dxf/apply-failed
  (fn [{:keys [db]} [_ context error]]
    (if (= context (request-body db))
      (let [uncertain? (or (nil? (:http-status error)) (>= (:http-status error) 500))
            conflict? (= 409 (:http-status error))
            refresh? (or uncertain? conflict?)
            message (if uncertain?
                      "连接中断或服务端异常，DXF 保存结果不确定；请先刷新并核对图纸版本，再重新比较。"
                      (get-in error [:error :message] "DXF 操作失败"))]
        (cond-> {:db (-> db (assoc-in [:remote :drawing-busy?] false)
                         (update :dxf merge (cond-> {:busy? false :message message}
                                              refresh? (assoc :report nil :context nil))))}
          refresh? (assoc :dispatch-n [[:remote/load-drawings] [:remote/drawing-history]])))
      {:db (update db :dxf merge {:busy? false :message "图纸已切换；请检查服务器版本后重新比较。"})
       :dispatch [:remote/load-drawings]})))
(rf/reg-event-fx :dxf/applied
  (fn [{:keys [db]} [_ context before result]]
    (if (= context (request-body db))
      {:db (assoc db :dxf {:busy? false :message "已保存处理结果和审核记录，生成新的图纸版本。"})
       :dispatch [:remote/drawing-opened before result]}
      {:db (assoc db :dxf {:busy? false :message "服务器已保存 DXF 结果；图纸已切换，未覆盖当前画布。"})
       :dispatch [:remote/load-drawings]})))

(defn- line-geometry-preview [item]
  (when-let [preview (some-> (:line_geometry item) clj->js line-preview/project)]
    [:div.dxf-line-preview
     [:p.hint "DXF 线形叠加：蓝色虚线为导出基线，橙色实线为修改后的 DXF。"]
     [:svg {:viewBox "0 0 300 150" :role "img" :aria-label "DXF 物流线形变化对照"
            :style {:width "300px" :max-width "100%" :height "150px" :background "#f5f8fa"}}
      [:polyline {:points (.-baseline preview) :fill "none" :stroke "#2466b2" :stroke-width 3 :stroke-dasharray "7 5"}]
      [:polyline {:points (.-cad preview) :fill "none" :stroke "#bf4d1c" :stroke-width 2}]]
     [:p.hint "此图对照导出基线与修改后的线路；采纳后请在网页复核端点和关联对象。"]]))

(defn- review-item
  "显示一条差异的原因、前后值和可用决定。"
  [item decision busy?]
  [:div.dxf-review-item
   [:div.dxf-review-head
    [:strong (:description item)]
    [:span {:class (str "review-badge " (:classification item))}
     (case (:classification item) "auto" "排版" "blocked" "阻断" "待审核")]]
   [:div.dxf-review-key (:key item)]
   [line-geometry-preview item]
   (when (or (some? (:before item)) (some? (:after item)))
     [:details [:summary "查看变更前后"] [:pre (str "基线：" (pr-str (:before item)) "\n修改：" (pr-str (:after item)))]])
   (when (seq (:dependencies item))
     [:p.hint (str "依赖同时采纳：" (str/join "、" (:dependencies item)))])
   (when (seq (:actions item))
     [:div.form-actions
      (when (some #{"accept"} (:actions item))
        [:button {:class (when (= decision "accept") "review-selected") :disabled busy?
                  :aria-pressed (= decision "accept")
                  :on-click #(rf/dispatch [:dxf/decision (:key item) "accept"])} "采纳变更"])
      [:button {:class (when (= decision "keep") "review-selected") :disabled busy?
                :aria-pressed (= decision "keep")
                :on-click #(rf/dispatch [:dxf/decision (:key item) "keep"])} "保留服务器内容"]])])

(defn panel
  "显示逐项 DXF 差异、处理决定和同步入口。"
  []
  (let [db @(rf/subscribe [:app]) {:keys [busy? message report context decisions reviewer]} (:dxf db)
        {:keys [drawing-id drawing-base drawing-saved drawing-busy?]} (:remote db)
        saved-book (:drawing_book drawing-saved)
        saved-sheet (first (filter #(= (:id %) (get-in db [:drawing_book :active_id])) (:sheets saved-book)))
        pid-page? (= "pid" (:kind saved-sheet))
        unsupported-page? (and saved-book (not (contains? #{"pfd" "pid"} (:kind saved-sheet))))
        current? (= context (request-body db))
        items (:items report)
        pending (filter #(and (seq (:actions %)) (nil? (get decisions (:key %)))) items)
        reviewer-needed? (some #(and (= "review" (:classification %)) (= "accept" (get decisions (:key %)))) items)
        unmet (filter #(and (= "accept" (get decisions (:key %)))
                            (some (fn [dependency] (not= "accept" (get decisions dependency))) (:dependencies %))) items)
        can-submit? (and (not drawing-busy?) (not (:input-loading? db)) (seq items) (empty? pending) (empty? unmet) (not (:blocked report)) (not (:stale report))
                         (or (not reviewer-needed?) (not (str/blank? reviewer))))]
    [:section.storage-panel
     [:div.section-heading [:div [:h2 "DXF 差异审核"]
                            [:p "支持 PFD 与 P&ID 图页导出、比较 DXF 或 DWG；P&ID 的位置及部分折点可审核回写。"]]]
     (if-not drawing-id
       [:p.hint "先保存或打开图纸版本。"]
       [:div
        [:p.hint (str "基线：" drawing-id " · V" drawing-base "。导出不包含未保存的画布修改。")]
        [:p.hint "选择已保存的模型页可导出该页的 A1 图册或 CAD。修改内容后请先保存版本。"]
        (when unsupported-page? [:p.error-message "当前图页类型暂不支持 CAD 导出。"])
        [:div.form-actions
         [:button {:disabled (or busy? unsupported-page?) :on-click #(rf/dispatch [:dxf/export true])} "下载 A1 打印图册"]
         [:button {:disabled (or busy? unsupported-page?) :on-click #(rf/dispatch [:dxf/export])} "导出可编辑 DXF"]
         [:button {:disabled (or busy? unsupported-page? (not (true? (get-in db [:editor-server-features :dwg_export]))))
                   :title "由受控 DXF 单向转换并回读校验；未在真实 AutoCAD 验证"
                   :on-click #(rf/dispatch [:dxf/export-dwg])} "导出 DWG"]
         [:label.upload-button "选择修改后的 DXF 或 DWG"
          [:input {:type "file" :accept ".dxf,.dwg" :disabled (or busy? unsupported-page?)
                   :on-change #(when-let [file (aget (.. % -target -files) 0)]
                                 (rf/dispatch [:dxf/select-file file])
                                 (set! (.. % -target -value) ""))}]]]
        (when (and busy? (get-in db [:dxf :token]))
          [:button {:on-click #(rf/dispatch [:dxf/cancel-read])} "取消比较"])
        (when message [:p.hint {:role "status"} message])
        (when (and report current?)
          [:div.dxf-review
           (when (:stale report) [:p.error-message "基线已过期：图纸已有新版本，不能同步。"])
           (when (:blocked report) [:p.error-message "存在阻断项，请先修复 DXF 并重新比较。"])
           [:p (str "共 " (count items) " 项差异，" (count pending) " 项待选择。可自动处理的位置默认采纳，折点须逐项决定。")]
           (if (seq items)
             (for [item items] ^{:key (:key item)} [review-item item (get decisions (:key item)) busy?])
             [:p.hint "未识别到差异，无需创建版本。"])
           (when (seq unmet)
             [:p.error-message "采纳的差异存在未采纳的关联项；请同时采纳关联项或保留服务器内容。"])
           (when reviewer-needed?
             [:label.form-field [:span "审核人（身份未认证）"]
              [:input {:value (or reviewer "") :max-length 100 :placeholder "填写工程师姓名"
                       :on-change #(rf/dispatch-sync [:dxf/reviewer (.. % -target -value)])}]])
           [:button.primary {:disabled (or busy? (not can-submit?)) :on-click #(rf/dispatch [:dxf/apply])}
            "保存处理结果并创建版本"]
           [:p.hint "变更前后、处理决定和文件摘要随版本保存；真实 AutoCAD/DWG 往返尚未验证。"]])])]))
