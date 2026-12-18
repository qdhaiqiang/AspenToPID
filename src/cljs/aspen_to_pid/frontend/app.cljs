(ns aspen-to-pid.frontend.app
  "P0 工业工作站、图纸版本和图例管理入口。"
  (:require [aspen-to-pid.frontend.layout-reflow :as reflow]
            [aspen-to-pid.frontend.journal]
            [aspen-to-pid.frontend.draft-recovery :as recovery]
            [aspen-to-pid.frontend.book-ui :as book-ui]
            [aspen-to-pid.frontend.sheet-book :as book]
            [aspen-to-pid.frontend.canvas :as canvas]
            [aspen-to-pid.frontend.pid-drag :as drag]
            [aspen-to-pid.frontend.dxf :as dxf]
            [aspen-to-pid.frontend.plot-browser :as plot-browser]
            [aspen-to-pid.frontend.drawing-basis :as basis]
            [aspen-to-pid.frontend.engineering-library :as library]
            [aspen-to-pid.frontend.design-conditions :as design]
            [aspen-to-pid.frontend.engineering-specs :as eng-specs]
            [aspen-to-pid.frontend.engineering-semantics :as eng-semantics]
            [aspen-to-pid.frontend.unit-symbol :as unit-symbol]
            [aspen-to-pid.frontend.continuous-candidate-ui :as candidate-ui]
            [aspen-to-pid.frontend.change-proposal :as proposal]
            [aspen-to-pid.frontend.work-sessions :as sessions]
            [aspen-to-pid.frontend.workspace-panels :as panels]
            [aspen-to-pid.frontend.session-ui :as session-ui]
            [aspen-to-pid.frontend.editor :as editor]
            [aspen-to-pid.frontend.legend :as legend]
            [aspen-to-pid.frontend.provenance :as provenance]
            [aspen-to-pid.frontend.pid :as pid] [aspen-to-pid.frontend.port-editor :as port-editor]
            [aspen-to-pid.frontend.remote :as remote]
            [aspen-to-pid.frontend.state :as state] [clojure.string :as str]
            [aspen-to-pid.frontend.storage :as storage]
            [aspen-to-pid.frontend.tables :as tables]
            [aspen-to-pid.frontend.json-viewer :as json-viewer]
            ["./t101-reference-book.js" :as customer-reference]
            ["./continuous-candidate.js" :as continuous-candidate]
            [reagent.core :as r]
            [reagent.dom.client :as rdc]
            [re-frame.core :as rf]))

(def ^:private views
  [{:id :drawing :label "流程图" :hint "流程图工作台"}
   {:id :book :label "图册与图签" :hint "多图页、项目资料与图签"}
   {:id :knowledge :label "工程知识库" :hint "工艺方案、标准索引与知识审核"}
   {:id :basis :label "绘图依据" :hint "当前草稿的图例、端口和未决项"}
   {:id :pid :label "P&ID 初稿" :hint "阀门和仪表候选审核"}
   {:id :versions :label "图纸版本" :hint "图纸与图例版本管理"}
   {:id :tables :label "设备与物流表" :hint "所选图纸版本的配套表格"}
   {:id :data :label "数据查看" :hint "导入 JSON 的结构与数据值"}
   {:id :legends :label "图例管理" :hint "图例库与设备类型映射"}
   {:id :dxf :label "DXF 交换" :hint "DXF 导出与差异识别"}])

(defonce ^:private active-view (r/atom :drawing))
(defonce ^:private show-model-browser? (r/atom false))
(defonce ^:private more-open? (r/atom false))
(def ^:private show-inspector? canvas/show-inspector?)
(def ^:private inspector-mode canvas/inspector-mode)

(defn- replace-input? []
  (let [db @(rf/subscribe [:app])]
    (or (nil? (:case db))
        (= (remote/drawing-snapshot db) (get-in db [:remote :drawing-saved]))
        (js/confirm "当前画布或图册有未保存的修改，加载新案例会替换它们。继续吗？"))))

(defn- expand-single-candidate!
  "将当前单模块展开为独立的待审核候选草稿，保留工况和名称。"
  [_event]
  (let [db @(rf/subscribe [:app]) model (:case db)
        reason (continuous-candidate/expansionProtection (clj->js model))]
    (if reason
      (js/alert reason)
      (when (replace-input?)
        (let [candidate (continuous-candidate/expandSingle (clj->js model))]
          (reset! active-view :drawing)
          (rf/dispatch [:load-input {:prepared (js->clj candidate :keywordize-keys true) :selection ""
                                     :prepared-source (:input_source db) :prepared-bytes (get-in db [:pending-input :bytes])}]))))))

(defn- expand-selected-candidate!
  "按用户明确选择生成独立候选；工艺变化或端口资料无法继承时拒绝。"
  [base selection]
  (let [db @(rf/subscribe [:app]) model (:case db)
        reason (continuous-candidate/expansionProtection (clj->js model))]
    (when-not (= base model) (throw (js/Error. "当前工艺已变化，请重新选择物流。")))
    (when reason (throw (js/Error. reason)))
    (if (replace-input?)
      (let [candidate (continuous-candidate/expandSelected (clj->js model) (clj->js selection))]
        (reset! active-view :drawing)
        (reset! more-open? false)
        (rf/dispatch [:load-input {:prepared (js->clj candidate :keywordize-keys true) :selection ""
                                   :prepared-source (:input_source db) :prepared-bytes (get-in db [:pending-input :bytes])}])
        true)
      false)))

(defn- open-customer-reference!
  "打开独立的客户间歇参考图册；不改变连续模拟数据。"
  [_event]
  (when (replace-input?)
    (reset! active-view :drawing)
    (rf/dispatch [:book/import (js/File. #js [customer-reference/fileText] "t101-reference-book.json"
                                        #js {:type "application/json"})])))

(def ^:private view-icons
  {:drawing "M3 5h6v5H3z M15 14h6v5h-6z M9 7.5h4v9h2 M15 5h6v5h-6z M13 7.5h2"
   :book "M4 4h12v15H4z M8 2h12v15h-4 M7 8h6 M7 11h6 M7 14h4"
   :knowledge "M12 6Q7 3 2 5v14q5-2 10 1 5-3 10-1V5q-5-2-10 1v14"
   :basis "M6 3h9l3 3v15H6z M15 3v4h3 M9 11h6 M9 14h6 M9 17h4"
   :pid "M4 5v14 M20 5v14 M4 8h5l3-3 3 3h5 M4 16h5l3 3 3-3h5 M9 8l3 3 3-3"
   :versions "M12 3a9 9 0 1 1-8.5 6 M3 4v5h5 M12 7v5l3 2"
   :tables "M3 5h18v14H3z M3 10h18 M3 14h18 M9 5v14 M15 5v14"
   :data "M9 3c-2 0-2.5 1-2.5 2.5V8c0 1.2-.8 2-2 2 1.2 0 2 .8 2 2v2.5C6.5 18 7 19 9 19 M15 3c2 0 2.5 1 2.5 2.5V8c0 1.2.8 2 2 2-1.2 0-2 .8-2 2v2.5c0 1.5-.5 2.5-2.5 2.5"
   :legends "M4 4h6v6H4z M14 4h6v6h-6z M4 14h6v6H4z M14 17h6 M17 14v6"
   :dxf "M4 7h12 M13 4l3 3-3 3 M20 17H8 M11 14l-3 3 3 3"})

(defn- activate-view!
  "切换工作区，并在存在对应图页时同步当前图页。"
  [id]
  (when (or (= id :legends) (= @active-view :legends)) (rf/dispatch [:session/legend-mode (= id :legends)]))
  (when (and (= @active-view :pid) (not= id :pid))
    (pid/capture-before-exit!))
  (when (contains? #{:drawing :pid} id)
    (let [db @(rf/subscribe [:app])
          wanted (if (= id :pid) "pid" "pfd")
          current (book/current-sheet db)
          target (if (= wanted (:kind current)) current
                     (first (filter (fn [sheet] (= wanted (:kind sheet))) (get-in db [:drawing_book :sheets]))))]
      (when (and target (not= (:id current) (:id target)))
        (rf/dispatch [:book/switch (:id target)]))))
  (when (#{:knowledge :basis} id) (library/load!))
  (reset! active-view id))

(rf/reg-event-fx :knowledge/open (fn [_ _] {:workspace/activate :knowledge}))

(defn- open-basis-section! [section-id]
  (activate-view! :basis)
  (js/requestAnimationFrame
   (fn []
     (when-let [section (.getElementById js/document section-id)]
       (set! (.-open section) true)
       (.scrollIntoView section #js {:block "start"})))))

(rf/reg-fx :workspace/activate (fn [view] (reset! show-inspector? false) (activate-view! view)))

(rf/reg-fx :workspace/focus-chat (fn [_] (panels/set-open! :chat true)
                                    (r/after-render #(some-> (.getElementById js/document "proposal-command") .focus))))
(rf/reg-event-fx :workspace/focus-chat (fn [_ _] {:workspace/focus-chat true}))

(defn- nav-button
  "以图标和文字显示工作区入口。"
  [{:keys [id label hint]}]
  [:button {:type "button" :class (when (= @active-view id) "active") :title hint
            :aria-current (when (= @active-view id) "page") :on-click #(do (panels/close-compact-menu!) (activate-view! id))}
   [:svg.workspace-icon {:viewBox "0 0 24 24" :aria-hidden true :focusable false}
    [:path {:d (get view-icons id)}]]
   [:span label]])

(defn- pending-controls
  "统计仍需人工核对的阀门与仪表候选。"
  [db]
  (filter #(and (contains? #{"valve" "instrument"} (:kind %)) (= "proposed" (:status %)))
          (get-in db [:pid :items])))

(defn- candidate-marks?
  "是否存在名称末尾带“（候选）”的设备或物流。"
  [case]
  (some #(str/ends-with? (str (:name %)) "（候选）")
        (concat (:units case) (:streams case))))

(defn- more-menu
  "低频入口收进“更多”菜单，保持命令栏只呈现主流程。"
  [db]
  (let [case (:case db)]
    [:div.toolbar-section.commandbar-more
     [proposal/access-dialog db]
     [:span.toolbar-caption {:aria-hidden true} "更多"]
     [:div.toolbar-actions
      [:button {:type "button" :aria-expanded @more-open? :on-click #(swap! more-open? not)} "更多 ▾"]
      (when @more-open?
        [:<>
         [:div.more-backdrop {:on-click #(reset! more-open? false)}]
         [:div.more-menu {:role "menu"}
          [:button {:type "button" :role "menuitem"
                    :disabled (or (:input-loading? db) (:book-import-request db) (get-in db [:remote :drawing-busy?]))
                    :title "打开客户提供的 T-101 间歇参考流程，9 台设备和 31 条物流，与连续 Aspen 单模块独立"
                    :on-click #(do (reset! more-open? false) (open-customer-reference! nil))} "打开客户完整参考图"]
          (when (and case (continuous-candidate/canExpand (clj->js case)))
            [:button {:type "button" :role "menuitem"
                      :disabled (or (:input-loading? db) (:book-import-request db) (get-in db [:remote :drawing-busy?]))
                      :title "根据当前单模块新建待审核候选；保留工况、名称和编号，原图面、附件及审核记录不自动继承"
                      :on-click #(do (reset! more-open? false) (expand-single-candidate! nil))} "展开连续流程候选"])
          (when (candidate-ui/applicable? case)
            [:button {:type "button" :role "menuitem"
                      :disabled (or (:input-loading? db) (:book-import-request db) (get-in db [:remote :drawing-busy?]))
                      :on-click #(candidate-ui/open! case)} "选择物流展开典型连续候选"])
          (when (candidate-ui/opened?) [candidate-ui/panel case expand-selected-candidate!])
          (when (and case (candidate-marks? case))
            [:button {:type "button" :role "menuitem"
                      :disabled (or (:input-loading? db) (:book-import-request db) (get-in db [:remote :drawing-busy?]))
                      :title "一次清除所有设备和物流名称末尾的“（候选）”；名称仍可逐台修改，候选状态由图签“草稿 · 待工程审核”表达"
                      :on-click #(do (reset! more-open? false) (rf/dispatch [:case/clear-candidate-marks]))} "清除全部候选标记"])
          [:div.more-separator]
          [:button {:type "button" :role "menuitem" :on-click #(do (reset! more-open? false) (swap! show-model-browser? not))}
           (if @show-model-browser? "收起面板：模型树" "展开面板：模型树")]
          [:button {:type "button" :role "menuitem" :on-click #(do (reset! more-open? false) (swap! show-inspector? not))}
           (if @show-inspector? "收起面板：对象属性" "展开面板：对象属性")]
          [:div.more-separator]
          (when (#{"manager" "visitor"} (get-in db [:editor-server-features :ai_edit_access]))
            [:button {:type "button" :role "menuitem"
                      :on-click #(do (reset! more-open? false) (rf/dispatch [:proposal/access-open true]))} "改图权限"])
          [:button {:type "button" :role "menuitem" :on-click #(do (reset! more-open? false) (activate-view! :legends))} "图例管理"]
          [:button {:type "button" :role "menuitem" :on-click #(do (reset! more-open? false) (activate-view! :dxf))} "DXF 交换"]]])]]))

(defn- commandbar
  "按数据导入、编辑、核对、保存与输出的工作顺序组织共享操作。"
  [{:keys [case selected] :as db}]
  (let [pending (count (pending-controls db))]
    [:div.client-commandbar
     [:div.toolbar-section
      [:span.toolbar-caption "绘图任务"]
      [session-ui/toolbar db]]
     [:div.toolbar-separator]
     [:div.toolbar-section
      [:span.toolbar-caption "编辑图面"]
      [:div.toolbar-actions
       [panels/toolbar-toggle :menu]
       [panels/toolbar-toggle :chat]
       [:button {:disabled (or (nil? case) (get-in db [:remote :drawing-busy?]))
                 :title (cond (reflow/preview? db) "退出预览，返回原版本"
                              (drag/editable-version? db) "重排当前图页，保留手工位置、折线、测点和标注"
                              :else "只预览当前历史图页的重排效果，保留原版本")
                 :on-click #(rf/dispatch [:reset-layout])}
        (if (reflow/preview? db) "退出重排预览" "一键重新排版")]]]
     [:div.toolbar-separator]
     [:div.toolbar-section
      [:span.toolbar-caption "核对与审核"]
      [:div.toolbar-actions
       [:button.primary {:disabled (or (nil? case) (zero? pending))
                         :title (if (pos? pending) "打开阀门与仪表核对面板" "当前没有待核对的阀门与仪表候选")
                         :on-click #(do (reset! active-view :drawing) (reset! inspector-mode :controls) (reset! show-inspector? true))}
        (str "核对阀门与仪表" (when (pos? pending) (str "（" pending " 项待办）")))]]]
     [:div.toolbar-separator]
     [:div.toolbar-section
      [:span.toolbar-caption "保存与输出"]
      [:div.toolbar-actions
       [:button.primary {:disabled (or (nil? case) (:input-loading? db) (get-in db [:remote :drawing-busy?]) (not (drag/editable-version? db)))
                         :on-click #(rf/dispatch [:remote/save-drawing])} "保存图纸版本"]
       [:button {:disabled (nil? case) :on-click #(rf/dispatch [:download-case])} "下载工艺 JSON"]]]
     [more-menu db]
     [:div.command-note "P0 · 工程审核前预览"]]))

(defn- model-browser
  "以模型树展示当前案例中的设备与物流。"
  [{:keys [case selected-element bulk-selection] :as db}]
  [:aside.dock-panel.model-browser {:aria-label "工艺模型浏览器"}
   [:div.panel-heading "工艺模型浏览器"]
   [:div.model-content
    [:div.tree-root [:span.tree-icon "▾"] (or (:title case) "等待输入数据")]
    [:div.tree-group (str "设备 (" (count (:units case)) ")")]
    (for [unit (:units case)]
      ^{:key (:id unit)}
      [:div.model-unit-row
       [:input {:type "checkbox" :aria-label (str "批量选择 " (:name unit))
                :checked (contains? (or bulk-selection #{}) (:id unit))
                :on-change #(rf/dispatch-sync [:editor/toggle-bulk (:id unit) (.. % -target -checked)])}]
       [:button.tree-item {:class (when (and (= "unit" (:kind selected-element)) (= (:id unit) (:id selected-element))) "selected")
                           :on-click #(do (activate-view! :drawing)
                                          (reset! show-inspector? true)
                                          (reset! inspector-mode :properties)
                                          (rf/dispatch [:select-element "unit" (:id unit) (:name unit) true]))}
        [:span.tree-icon "◇"] [:span (:name unit)] [:small (:id unit)]]])
    [:div.bulk-arrange
     [:span (str "批量选择 " (count bulk-selection) " 台")]
     [:p.hint "拖动任一选中设备可整体移动；物流连接和手工折点保持不变。"]
     [:button {:on-click #(rf/dispatch [:editor/arrange "align-left"])} "左对齐"]
     [:button {:on-click #(rf/dispatch [:editor/arrange "align-top"])} "顶部对齐"]
     [:button {:on-click #(rf/dispatch [:editor/arrange "space-horizontal"])} "水平等间距"]
     [:button {:on-click #(rf/dispatch [:editor/arrange "space-vertical"])} "垂直等间距"]
     (when-let [message (:editor-message db)] [:p.hint {:role "status"} message])]
    (when (seq (:junctions case))
      [:<> [:div.tree-group (str "连接点 (" (count (:junctions case)) ")")]
       (for [junction (:junctions case)]
         ^{:key (:id junction)}
         [:button.tree-item {:class (when (and (= "junction" (:kind selected-element)) (= (:id junction) (:id selected-element))) "selected")
                             :on-click #(do (activate-view! :drawing)
                                            (reset! show-inspector? true)
                                            (reset! inspector-mode :properties)
                                            (rf/dispatch [:select-element "junction" (:id junction) (:name junction) true]))}
          [:span.tree-icon "●"] [:span (:name junction)] [:small (:id junction)]])])
    [:div.tree-group (str "物流 (" (count (:streams case)) ")")]
    (for [stream (:streams case)]
      ^{:key (:id stream)}
      [:button.tree-item {:class (when (and (= "stream" (:kind selected-element)) (= (:id stream) (:id selected-element))) "selected")
                          :on-click #(do (activate-view! :drawing)
                                         (reset! show-inspector? true)
                                         (reset! inspector-mode :properties)
                                         (rf/dispatch [:select-element "stream" (:id stream) (:name stream) true]))}
       [:span.tree-icon "⌁"] [:span (:name stream)] [:small (:id stream)]])
    ]])

(defn- endpoint-field
  "选择物流的来源或去向；提供边界和已定义的对应方向接口。"
  [model side value]
  (let [direction (if (= side :from) "out" "in")]
    [:label.property-field (if (= side :from) "来源端点" "去向端点")
     [:select {:value (or value "boundary") :on-change #(rf/dispatch-sync [:connection-draft side (.. % -target -value)])}
      [:option {:value "boundary"} "界外"]
      (for [unit (:units model) port (:ports unit) :when (= direction (:direction port))]
        ^{:key (str (:id unit) "/" (:id port))}
        [:option {:value (str (:id unit) "/" (:id port))} (str (or (:tag unit) (:name unit)) " / " (:id port))])]]))

(defn- property-inspector
  "展示案例信息和选中对象的可编辑属性。"
  [{:keys [case selected-element label-draft tag-draft from-draft to-draft process-draft] :as db}]
  [:div
   [:div.inspector-section
    [:div.inspector-heading "当前对象"]
    [:div.property-row [:span "类型"] [:strong (if selected-element (cond (= "unit" (:kind selected-element)) "设备" (= "stream" (:kind selected-element)) "物流" (= "junction" (:kind selected-element)) "连接点" :else "未知") "未选择")]]
    [:div.property-row [:span "标识"] [:code (or (:id selected-element) "—")]]
    [:label.property-field {:for "entity-name"} "名称"]
    [:input#entity-name {:value label-draft :disabled (or (not (contains? #{"unit" "stream"} (:kind selected-element))) (= "0.3.0" (:schema_version case))) :max-length 100
                         :on-change #(rf/dispatch-sync [:label-draft (.. % -target -value)])}]
    [:label.property-field {:for "entity-tag"} "位号（可留空）"]
    [:input#entity-tag {:value (or tag-draft "") :disabled (or (not (contains? #{"unit" "stream"} (:kind selected-element))) (= "0.3.0" (:schema_version case))) :max-length 80
                        :placeholder "待定" :on-change #(rf/dispatch-sync [:tag-draft (.. % -target -value)])}]
    [:button.primary.inspector-save {:disabled (or (not (contains? #{"unit" "stream"} (:kind selected-element))) (= "0.3.0" (:schema_version case)))
                                     :on-click #(rf/dispatch [:apply-label])} "确认修改"]
    (when-let [feedback (:label-feedback db)]
      [:p {:class (if (:ok? feedback) "hint" "error-message") :role "status"} (:text feedback)])
    [:p.hint (if (= "0.3.0" (:schema_version case))
               "支路版本暂不能在这里修改设备和物流名称或位号；连接点、物流及工况可在绘图依据的支路临时预览中调整。"
               "在画布或左侧模型树中选择设备、物流。名称和位号修改需确认，并保存图纸版本。") ]
    (when (contains? #{"unit" "stream"} (:kind selected-element))
      [:button {:disabled (or (nil? (get-in db [:remote :drawing-base]))
                              (not= (remote/drawing-snapshot db) (get-in db [:remote :drawing-saved])))
                :on-click #(reset! active-view :tables)} "在版本表中查看选中对象"])
    (when (= "stream" (:kind selected-element))
      [:div.inspector-section
       [:div.inspector-heading "物流连接"]
       (if (= "0.3.0" (:schema_version case))
         (let [stream (first (filter #(= (:id selected-element) (:id %)) (:streams case)))
               endpoint (fn [ref] (cond (nil? ref) "界外" (:junction_id ref) (str "连接点 " (:junction_id ref) "/" (:port_id ref))
                                         :else (str "设备 " (:unit_id ref) "/" (:port_id ref))))]
           [:div [:p.hint (str "当前：" (endpoint (:from stream)) " → " (endpoint (:to stream)))]
            [:p.hint (if (true? (get-in db [:editor-server-features :branch_boundary_edits]))
                       "修改连接或图外描述请到绘图依据的支路临时预览，明确内容并核对后生成新版本。"
                       "修改连接请到绘图依据的支路临时预览；当前服务尚不支持修改支路图外描述。") ]])
         [:<>
       (let [stream (first (filter #(= (:id selected-element) (:id %)) (:streams case)))]
         (when (and stream (or (nil? (:from stream)) (nil? (:to stream))))
           [:div.inspector-section
            [:div.inspector-heading "图外连接描述"]
            (for [[field label] [[:material "图外物料名称"] [:location "来源或去向"]]]
              ^{:key (name field)} [:label.property-field label
                [:input {:value (get-in db [:boundary-draft field] "") :max-length 200
                         :placeholder "待定" :on-change #(rf/dispatch-sync [:boundary/draft field (.. % -target -value)])}]])
            [:label.property-field "界区"
             [:select {:value (get-in db [:boundary-draft :area] "")
                       :on-change #(rf/dispatch-sync [:boundary/draft :area (.. % -target -value)])}
              [:option {:value ""} "待定"] [:option {:value "ISBL"} "ISBL"] [:option {:value "OSBL"} "OSBL"]]]
            [:button {:disabled (not (true? (get-in db [:editor-server-features :boundary_description])))
                      :on-click #(rf/dispatch [:boundary/apply])} "应用图外描述"]
            (when-not (true? (get-in db [:editor-server-features :boundary_description]))
              [:p.hint "当前服务不支持图外描述，请更新并重启服务。"])
            (when-let [message (:boundary-message db)] [:p.hint {:role "status"} message])]))
       [endpoint-field case :from from-draft]
       [:button {:on-click #(rf/dispatch [:editor/pick-mode "from" :reconnect])} "在画布选择新出口"]
       [endpoint-field case :to to-draft]
       [:button {:on-click #(rf/dispatch [:editor/pick-mode "to" :reconnect])} "在画布选择新入口"]
       (when (:connect-pick db) [:button {:on-click #(rf/dispatch [:editor/cancel-mode])} "取消端口选择"])
       (let [stream (first (filter #(= (:id selected-element) (:id %)) (:streams case)))
             endpoint (fn [ref] (if ref (str (:unit_id ref) "/" (:port_id ref)) "界外"))]
         [:p.hint (str "当前：" (endpoint (:from stream)) " → " (endpoint (:to stream))
                       "；拟修改：" (if (= from-draft "boundary") "界外" from-draft)
                       " → " (if (= to-draft "boundary") "界外" to-draft))])
       [:p.hint "可拖动所选物流两端的蓝色圆点至设备端口；绿色为空闲且方向匹配，橙色为已占用，灰色为方向不匹配；Esc 取消。"]
       (when-let [message (:editor-message db)] [:p.hint {:role "status"} message])
       [:button {:on-click #(rf/dispatch [:apply-connection])} "确认连接变更"]
       [:p.hint "变更工程连接后需重新审核；不能占用已有接口。"]])
       [:div.inspector-heading "物流走线"]
       [:button {:disabled (not (contains? (:routes db) (str "stream:" (:id selected-element))))
                 :on-click #(rf/dispatch [:reset-stream-route (:id selected-element)])} "恢复自动走线"]
       [:p.hint "只清除当前物流的手工折点，不改变工艺连接；请检查并保存。"]
       (when (and (= "0.3.0" (:schema_version case)) (:editor-message db))
         [:p.hint {:role "status"} (:editor-message db)])
       [:div.inspector-heading "物流编号框位置"]
       [:button {:disabled (or (not (true? (get-in db [:editor-server-features :stream_badge_position])))
                              (not-any? #(and (= (:id selected-element) (:id %)) (seq (:tag %))) (:streams case)))
                 :on-click #(rf/dispatch [:shift-stream-badge -0.1])} "编号框沿线前移"]
       [:button {:disabled (or (not (true? (get-in db [:editor-server-features :stream_badge_position])))
                              (not-any? #(and (= (:id selected-element) (:id %)) (seq (:tag %))) (:streams case)))
                 :on-click #(rf/dispatch [:shift-stream-badge 0.1])} "编号框沿线后移"]
       [:button {:disabled (or (not (true? (get-in db [:editor-server-features :stream_badge_position])))
                              (not (contains? (get-in db [:label_offsets (str "stream:" (:id selected-element))]) :badge_distance)))
                 :on-click #(rf/dispatch [:reset-stream-badge])} "编号框恢复自动位置"]
       [:p.hint "选择有位号的物流后可沿线调整编号框；调整会固定当前名称位置，请保存版本。"]
       (when-not (true? (get-in db [:editor-server-features :stream_badge_position]))
         [:p.hint "当前服务不支持保存编号框位置，请更新并重启服务。"])
       [:div.inspector-heading "物流标注位置"]
       [:button {:on-click #(rf/dispatch [:shift-stream-label :offset -30])} "偏移 −30"]
       [:button {:on-click #(rf/dispatch [:shift-stream-label :offset 30])} "偏移 +30"]
       [:button {:on-click #(rf/dispatch [:shift-stream-label :distance -0.1])} "沿线前移"]
       [:button {:on-click #(rf/dispatch [:shift-stream-label :distance 0.1])} "沿线后移"]
       [:p.hint "调整后请重新检查布局；DXF 将偏移投影到其自身线路，位置可能不同。"]
       [:div.inspector-heading "物流工况"]
       (if (= "0.3.0" (:schema_version case))
         [:p.hint "支路版本的物流工况请在绘图依据的支路临时预览中修改并核对。"]
         [:<>
       (for [[field label] [[:temperature_k "温度 (K)"] [:pressure_pa_abs "压力 (Pa，绝压)"] [:mass_flow_kg_h "质量流量 (kg/h)"]]]
         ^{:key (name field)} [:label.property-field label
          [:input {:type "text" :inputMode "decimal" :value (get process-draft field "") :placeholder "待定"
                   :on-change #(rf/dispatch-sync [:process-draft field (.. % -target -value)])}]])
       [:button {:on-click #(rf/dispatch [:apply-process])} "确认工况修改"]
       [:p.hint "温度、压力和质量流量可留空，空值表示待定；数值按所示单位输入。"]])])]
   (when (= "junction" (:kind selected-element))
     (let [junction (first (filter #(= (:id selected-element) (:id %)) (:junctions case)))
           connections (for [stream (:streams case) side [:from :to]
                             :let [endpoint (get stream side)]
                             :when (and junction (= (:id junction) (:junction_id endpoint)))]
                         {:stream stream :side side :port (:port_id endpoint)})]
       [:div.inspector-section
        [:div.inspector-heading "连接点端口与物流"]
        [:p.hint (str "来源：" (or (get-in junction [:source :origin]) "待定")
                      "；依据：" (or (get-in junction [:source :source_reference]) "待定"))]
        [:ul (for [port (:ports junction)]
               ^{:key (:id port)} [:li (str (:id port) " · " (if (= "in" (:direction port)) "输入" "输出"))])]
        (if (seq connections)
          [:ul (for [{:keys [stream side port]} connections]
                 ^{:key (str (:id stream) ":" (name side))}
                 [:li (str (or (:tag stream) (:id stream)) " · " (:name stream) " · " port
                           (if (= side :from) "（由连接点流出）" "（流入连接点）"))])]
          [:p.hint "当前没有明确连接到该连接点的物流。"])
        [:p.hint "如需变更名称、端口或连接，请在绘图依据的支路临时预览中修改并核对。"]]))
   (when (= "unit" (:kind selected-element))
     [:div.inspector-section
      [:div.inspector-heading "设备类型"]
      [:label.property-field "类型"
       [:select {:value (or (:unit-type-draft db) "")
                 :on-change #(rf/dispatch-sync [:unit-type/draft (.. % -target -value)])}
        (for [{:keys [value label]} (state/all-kinds db)] ^{:key value} [:option {:value value} label])]]
      [:button {:on-click #(rf/dispatch [:unit-type/apply])} "应用设备类型"]
      [:p.hint "切换类型会清除原图例锚点和相关折点；请重新核对端口。"]
      (when-let [message (:unit-type-message db)] [:p.hint {:role "status"} message])])
   [design/panel db]
   [eng-specs/panel db]
   [eng-semantics/panel db]
   [unit-symbol/panel db]
   [port-editor/panel db]
   (when (contains? #{"unit" "stream"} (:kind selected-element)) [provenance/panel db])
   [:details.inspector-section.inspector-collapsible
    [:summary "案例信息"]
    [:div.property-row [:span "数据来源"] [:code (or (get-in case [:provenance :origin]) "—")]]
    [:div.property-row [:span "模拟状态"] [:code (or (get-in case [:simulation :run_status]) "—")]]
    [:div.property-row [:span "设备 / 物流"] [:code (str (count (:units case)) " / " (count (:streams case)))]]
    [:p.hint "拖动设备调整位置，选中物流后可编辑折点。保存版本后可恢复画布布局。"]]])

(defn- inspector
  "在同一停靠区切换对象属性和自然语言修改。"
  [db]
  [:aside.dock-panel.properties {:aria-label "编辑面板"}
   [:div.panel-heading "编辑面板"]
   [:div.inspector-tabs {:aria-label "编辑面板功能"}
    [:button {:type "button" :class (when (= @inspector-mode :properties) "active")
              :aria-pressed (= @inspector-mode :properties)
              :on-click #(reset! inspector-mode :properties)} "对象属性"]
    [:button {:type "button" :class (when (= @inspector-mode :tools) "active")
              :aria-pressed (= @inspector-mode :tools)
              :on-click #(reset! inspector-mode :tools)} "绘图工具"]
    [:button {:type "button" :class (when (= @inspector-mode :controls) "active")
              :aria-pressed (= @inspector-mode :controls)
              :on-click #(reset! inspector-mode :controls)} "阀门与仪表"]
    [:button {:type "button" :on-click #(reset! show-inspector? false)} "收起属性"]]
   (case @inspector-mode :tools [editor/panel db] :controls [pid/pfd-panel db] [property-inspector db])])

(defn- customer-reference? [case]
  (= "sha256:70e660a6398b56d5f035f0ad50c4f993fc2c45bdd1e6ffb7031ef9b36a29d484"
     (get-in case [:provenance :source_reference])))

(defn- drawing-workspace
  "保持图纸画布挂载，以便切换工作区时保留编辑状态。"
  [{:keys [case error symbols mapping positions routes generation] :as db}]
  [:section.drawing-workspace {:class (when (not= @active-view :drawing) "is-background")
                               :aria-hidden (not= @active-view :drawing)}
   [:div.document-tabs
    [:div.document-tab.active "流程图" [:span.tab-indicator "PFD"]]
    [:span.document-name (or (get-in db [:remote :drawing-name]) "未命名流程图")]]
   [:div.drawing-meta
    [:div [:strong (or (:title case) "等待输入数据")]
     [:span (when case (str "  ·  " (count (:units case)) " 个设备 / " (count (:streams case)) " 条物流"))]]
    [:div.drawing-actions
     [:button {:type "button" :disabled (nil? case) :on-click #(open-basis-section! "basis-review")} "规范与选型"]
     [:button {:type "button" :disabled (nil? case) :on-click #(open-basis-section! "basis-knowledge")} "知识依据"]
     [:button {:type "button" :disabled (nil? case)
               :on-click #(do (reset! inspector-mode :controls) (reset! show-inspector? true))} "阀门与仪表"]
     [:button {:type "button" :disabled (nil? case)
               :on-click #(do (reset! inspector-mode :tools) (reset! show-inspector? true))} "绘图编辑"]
     [:span.review-state "待工程审核"]]]
   [:div.edit-hint "滚轮缩放 · 按住滚轮平移 · 双击滚轮适应画布 · 左键选择或拖动设备 · Esc 取消绘制"]
   (when error [:div.inline-error {:role "alert"} error])
   (when-let [recovery-error (:recovery-error db)]
     [:div.inline-error {:role "alert"} (str "本地草稿恢复：" recovery-error)
      (when (or (:pending-input db) (:recovery-source db))
        [:button {:on-click #(rf/dispatch [:recovery/retry])} "重试本地保存"])])
   (when (and (or (:pending-input db) (:recovery-source db)) (:recovery-message db)) [:div.operation-message {:role "status"} (:recovery-message db)])
   (when (and case (not (customer-reference? case)))
     (let [missing (filter #(or (nil? (:mass_flow_kg_h %)) (nil? (:mass_fractions %))) (:streams case))
           missing-legends (state/missing-symbol-types db)
           pending (pending-controls db)
           layout (:layout-summary db)
           layout-count (when layout (+ (:errors layout) (:warnings layout)))
           items (cond-> []
                   (seq missing-legends) (conj (str (count missing-legends) " 个设备类型缺图例（图中已用占位符显示）"))
                   (seq missing) (conj (str (count missing) " 条物流的流量或组成待补充"))
                   (seq pending) (conj (str (count pending) " 个阀门、仪表待核对"))
                   (pos? (or layout-count 0)) (conj (if (pos? (:errors layout))
                                                      (str "布局检查 " (:errors layout) " 项错误、" (:warnings layout) " 项提示")
                                                      (str "布局检查 " (:warnings layout) " 项提示"))))]
       (when (seq items)
         [:div.drawing-tasks {:role "status"}
          [:span.drawing-tasks-summary (str "待处理：" (str/join " · " items))]
          (when (seq missing-legends)
            [:button {:type "button" :on-click #(activate-view! :legends)} "补齐图例"])
          (when (seq missing)
            [:button {:type "button"
                      :on-click #(open-basis-section! (if (= "0.3.0" (:schema_version case))
                                                      "basis-branch-preview" "basis-stream-csv"))}
             (if (= "0.3.0" (:schema_version case)) "查看支路数据" "补充物流数据")])
          (when (seq pending)
            [:button {:type "button" :on-click #(do (reset! inspector-mode :controls)
                                                    (reset! show-inspector? true))} "核对阀门与仪表"])
          (when (pos? (or layout-count 0))
            [:button {:type "button"
                      :on-click #(when-let [toggle (.querySelector js/document ".drawing-workspace .review-toggle")]
                                   (.click toggle))} "查看检查"])])))
   (when (customer-reference? case)
     [:div.reference-notice
      [:span "客户 T-101 间歇参考图：连续模拟值仅作静态对照；设备接管、阀门、仪表与图例待核对，部分物流数据缺失。"]
      [:details
       [:summary "对照客户参考图（转换预览，不可编辑）"]
       [:p "转换副本可能缺少图元或存在差异，须与原 DWG 核对。"]
       [:a {:href "/fixtures/t101-reference-preview.png" :target "_blank" :rel "noopener noreferrer"}
        [:img {:src "/fixtures/t101-reference-preview.png" :loading "lazy"
               :alt "客户 T-101 间歇精馏参考图的转换预览，点击可放大"
               :style {:width "100%" :max-height "45vh" :object-fit "contain"}}]]]
      (when-let [controls (not-empty (get-in case [:engineering_basis :controls]))]
        [:details
         [:summary "查看已有控制、阀门与仪表依据（文字，未连入图面）"]
         [:pre {:style {:white-space "pre-wrap" :margin-bottom 0}} controls]])])
   (when (:book-import-request db) [:div.operation-message {:role "status"} "正在读取并校验图册…"])
   (when-let [message (get-in db [:remote :drawing-message])]
     (when-not (contains? #{"已加载服务器版本" "已加载新流程；首次保存将创建独立图纸。"} message)
       [:div.operation-message {:role "status"} message]))
   [:div.canvas-frame {:class (when @canvas/fit-sheet? "fit-sheet")}
    (if case
      [canvas/canvas case symbols mapping positions routes (:label_offsets db) (+ generation (or (:pfd-revision db) 0)) (:drawing_book db) (book/current-sheet db)]
      [:div.canvas.empty "正在加载案例…"])]] )

(defn- app
  "组合工业工作站菜单、停靠面板与各业务工作区。"
  []
  (let [db @(rf/subscribe [:app])]
    [:div.industrial-shell
     [:header.client-titlebar
      [:div.titlebar-product [:span.titlebar-mark "HC"] [:strong "HC · 流程图"]
       [:em "PROCESS ENGINEERING WORKSTATION"]]
      [:div.titlebar-document (or (get-in db [:session :title]) "绘图工作台")]
      [:div.titlebar-runtime [:span "P0"] [:span "本地工作区"]]]
     (if (and (:session db) (:case db) (not (#{:legends :knowledge} @active-view)))
       [commandbar db]
       [:div.session-topbar
        [session-ui/toolbar db]
        [:div.toolbar-actions {:style {:margin-inline-start "auto"}}
         (when-not (= @active-view :knowledge)
           [:button {:on-click #(activate-view! :knowledge)} "工程知识库"])
         (if (#{:legends :knowledge} @active-view)
           [:button {:on-click #(activate-view! :drawing)} "返回绘图会话"]
           [:button {:on-click #(activate-view! :legends)} "图例管理"])]])
     (when-let [problem (or (:session-error db) (:session-list-error db))] [:div.inline-error {:role "alert"} problem])
     (cond
       (= @active-view :knowledge) [library/panel]
       (= @active-view :legends)
       [:main.session-library [storage/library-panel db] [legend/panel]]
       (nil? (:session db)) [session-ui/home db #(activate-view! :legends)]
       (nil? (:case db))
       [:main.session-pending [:h1 (get-in db [:session :title])]
        (when-let [drafts (seq (filter #(recovery/belongs? db %) (:recovery-rows db)))]
          [:details [:summary "恢复浏览器中的草稿"]
           (for [row drafts] ^{:key (.-id row)} [:button {:on-click #(rf/dispatch [:recovery/restore row])}
                                                 (or (some-> row .-payload .-name) "恢复草稿")])])
        (when (or (:session-source-message db) (:input-loading? db) (get-in db [:remote :drawing-busy?]))
          [:p {:role "status"} "正在打开工艺数据…"])
        ^{:key (get-in db [:session :id])} [proposal/panel db]]
       :else
       [:<> [book-ui/tabs db #(reset! active-view %)]
     [panels/workstation
      [:nav.workspace-rail {:aria-label "工作区导航"}
       [:div.workspace-rail-heading "工作区"]
       (for [view (remove #(#{:legends :dxf} (:id %)) views)] ^{:key (:id view)} [nav-button view])
       [:div.workspace-rail-heading.rail-more-heading "更多工具"]
       (for [view (filter #(#{:legends :dxf} (:id %)) views)] ^{:key (:id view)} [nav-button view])]
      (when @show-model-browser? [model-browser db])
      [:main.centre-column
       [plot-browser/browser db @active-view]
       [drawing-workspace db]
       [:div.feature-page.book-page-wrap {:hidden (not= @active-view :book)}
        (when (= @active-view :book) [book-ui/panel db #(reset! active-view %)])]
       [:div.feature-page {:hidden (not= @active-view :basis)} [basis/panel]]
       [:div.feature-page {:hidden (not= @active-view :pid)} [pid/panel (= @active-view :pid)]]
       [:div.feature-page {:hidden (not= @active-view :versions)} [storage/panel]]
       [:div.feature-page {:hidden (not= @active-view :tables)}
        [tables/panel (fn [kind id label]
                        (reset! show-inspector? true)
                        (reset! inspector-mode :properties)
                        (activate-view! :drawing)
                        (rf/dispatch [:select-element kind id label true]))]]
       [:div.feature-page {:hidden (not= @active-view :data)} [json-viewer/panel db]]
       [:div.feature-page {:hidden (not= @active-view :dxf)} [dxf/panel]]]
      [:aside.session-dock {:aria-label "绘图会话"} ^{:key (get-in db [:session :id])} [proposal/panel db]]
      (when @show-inspector? [:div.session-properties [inspector db]])]])
     [:footer.client-statusbar
      [:span "就绪 · 本地工作区"]
      [:span (str (when-let [version (get-in db [:remote :drawing-base])] (str "图纸 V" version "  ·  "))
                  "JSON 不含画布位置  ·  DWG 同步待验证")]]]))

(defn- editor-shortcut! [event]
  (let [target (.-target event) tag (some-> target .-tagName str/lower-case)
        key (some-> event .-key str/lower-case) db @(rf/subscribe [:app])
        editing-text? (or (contains? #{"input" "textarea" "select"} tag) (.-isContentEditable target)
                          (when (fn? (.-closest target)) (.closest target "input,textarea,select,[contenteditable=''],[contenteditable='true']")))
        modifier? (or (.-ctrlKey event) (.-metaKey event))
        busy? (or (:draw-mode db) (:connect-pick db) (:box-mode db) (:input-loading? db)
                  (get-in db [:remote :drawing-busy?]))
        redo? (or (and (= key "y") (not (.-shiftKey event))) (and (= key "z") (.-shiftKey event)))
        undo? (and (= key "z") (not (.-shiftKey event)))]
    (when (and (contains? #{:drawing :pid} @active-view) (= key "escape") (not editing-text?)
               (or (:draw-mode db) (:connect-pick db) (:box-mode db)))
      (.preventDefault event)
      (rf/dispatch [:editor/cancel-mode]))
    (when (and (contains? #{:drawing :pid} @active-view) modifier? (not (.-altKey event)) (not editing-text?)
               (not busy?) (not (.-defaultPrevented event)) (not (.-repeat event)) (not (.-isComposing event))
               (or (and undo? (seq (:undo-stack db))) (and redo? (seq (:redo-stack db)))))
      (.preventDefault event)
      (rf/dispatch [(if redo? :editor/redo :editor/undo)]))))

(defonce ^:private shortcut-installed? (atom false))
(defonce ^:private root (atom nil))

(defn init
  "初始化状态、默认案例和 React 页面。"
  []
  (when-not @shortcut-installed?
    (.addEventListener js/document "keydown" editor-shortcut!)
    (reset! shortcut-installed? true))
  (r/set-default-compiler! (r/create-compiler {:function-components true}))
  (rf/dispatch-sync [:initialize])
  (library/load!)
  (sessions/start!)
  (rf/dispatch [:remote/init])
  (rf/dispatch [:recovery/scan])
  (rf/dispatch [:proposal/load-config])
  (rf/dispatch [:editor/load-capabilities])
  (reset! root (rdc/create-root (.getElementById js/document "app")))
  (rdc/render @root [app]))
