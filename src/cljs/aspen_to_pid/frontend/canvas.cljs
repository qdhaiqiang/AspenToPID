(ns aspen-to-pid.frontend.canvas
  "渲染由输入数据生成的 P0 可编辑流程图。"
  (:require [aspen-to-pid.frontend.layout-reflow :as reflow]
            [aspen-to-pid.frontend.sheet-frame :as frame] [clojure.string :as str]
            [aspen-to-pid.frontend.pid-drag :as drag-context]
            [aspen-to-pid.frontend.remote :as remote]
            [reagent.hooks :as hooks] [reagent.core :as r]
            [re-frame.core :as rf]
            ["@antv/x6" :refer [Graph routerPresets]]
            ["./diagram.js" :as diagram] ["./branch-diagram.js" :as branch-diagram] ["./adaptive-router.js" :as adaptive-router] ["./pfd-review.js" :as review]
            ["./drawing-tools.js" :as drawing-tools] ["./auto-labels.js" :as auto-labels]
            ["./proposal-preview.js" :as preview] ["./viewport-controls.js" :as viewport]
            ["./port-status.js" :as port-status] ["./layer-presentation.js" :as layers]
            ["./reconnect-drag.js" :as reconnect] ["./box-selection.js" :as box-selection]
            ["./legacy-model-guard.js" :as legacy]
            ["./group-drag.js" :as group-drag] ["./vertex-tools.js" :as vertex-tools]
            ["./pfd-control-layer.js" :as pfd-control-layer]
            ["./cad-route-capture.js" :as cad-route-capture]))

(defonce ^:private cad-graph (atom nil))

(defn instrument-graph [generation sheet]
  (let [{:keys [graph context]} @cad-graph]
    (when (and graph (= generation (:generation context)) (= sheet (:sheet context))) graph)))

(defn valve-layout [db]
  (let [{:keys [graph context]} @cad-graph]
    (when (and graph (= (:model context) (:case db))
               (= (:generation context) (:generation db))
               (= (:sheet context) (get-in db [:drawing_book :active_id])))
      (review/capture graph (.-container graph) #js {:editTaps true}))))

(defn capture-plot-routes [db]
  (when (reflow/preview? db) (throw (js/Error. "请退出历史重排预览后导出原图。")))
  (let [{:keys [graph context]} @cad-graph]
    (when-not (and graph (= (:model context) (:case db))
                   (= (:generation context) (:generation db))
                   (= (:sheet context) (get-in db [:drawing_book :active_id])))
      (throw (js/Error. "请等待当前 PFD 画布绘制完成。")))
    (cad-route-capture/capture graph (clj->js (select-keys db [:case :pid])))))

(defn capture-cad-routes
  "仅将已保存版本的实绘路线交给 CAD 交换。"
  [db]
  (when-not (and (remote/saved-view? (remote/drawing-snapshot db) (get-in db [:remote :drawing-saved]))
                 (not (get-in db [:remote :drawing-busy?])))
    (throw (js/Error. "请先保存图纸，并打开对应的 PFD 图页等待绘制完成。")))
  (js->clj (capture-plot-routes db)))

(defonce show-inspector? (r/atom false))
(defonce inspector-mode (r/atom :properties))
(defonce layer-settings (r/atom {}))
(defonce fit-sheet? (r/atom false))
(defonce fullscreen-fallback? (r/atom false))

(defn- toggle-fullscreen! [element]
  (cond
    @fullscreen-fallback? (reset! fullscreen-fallback? false)
    (.-fullscreenElement js/document) (.exitFullscreen js/document)
    element (try
              (if (fn? (.-requestFullscreen element))
                (-> (.requestFullscreen element)
                    (.catch (fn [_] (reset! fullscreen-fallback? true))))
                (reset! fullscreen-fallback? true))
              (catch :default _ (reset! fullscreen-fallback? true)))))

(defn- select-cell!
  "将设备或物流选择同步到属性编辑面板。"
  [cell]
  (let [data (.getData cell)
        kind (.-entityKind data)]
    (cond
      (contains? #{"unit" "stream" "junction"} kind)
      (do (reset! show-inspector? true) (reset! inspector-mode :properties)
          (rf/dispatch [:select-element kind (.-entityId data) (.-name data)]))
      (= "pfd-control" kind)
      (do (reset! show-inspector? true) (reset! inspector-mode :controls)
          (rf/dispatch [:pfd-control/select (.-entityId data)])
          (rf/dispatch [:pid/select (.-entityId data)]))
      (= "pfd-signal" kind)
      (do (reset! show-inspector? true) (reset! inspector-mode :controls)
          (rf/dispatch [:pid/start-signal-edit (.-entityId data)]))
      (= "boundary" kind)
      (when-let [stream (first (filter #(= (.-entityId data) (:id %)) (get-in @(rf/subscribe [:app]) [:case :streams])))]
        (reset! show-inspector? true) (reset! inspector-mode :properties)
        (rf/dispatch [:select-element "stream" (:id stream) (:name stream)]))
      (contains? #{"annotation" "annotation-text"} kind) (do (reset! show-inspector? true) (reset! inspector-mode :tools)
                                                             (rf/dispatch [:editor/select-annotation (.-entityId data)])))))

(defn- save-route! [event route-start canvas-context]
  (let [^js edge (.-edge event)]
    (when (and edge (= "stream" (.. edge (getData) -entityKind)))
      (let [id (.-id edge) vertices (js->clj (.getVertices edge) :keywordize-keys true)
            context @route-start db @(rf/subscribe [:app])]
        (when (not= vertices (or (get-in db [:routes id]) []))
          (rf/dispatch-sync [:move-line (or context (assoc canvas-context :node-id id :started? false)) id vertices])
          (reset! route-start nil))))))

(defn- install-events!
  "监听节点、连线选择与节点拖动。"
  [^js graph container canvas-context]
  (let [route-start (atom nil)
        capture! (fn [event]
                   (if-let [tool (some-> (.-target event) (.closest ".x6-edge-tools[data-cell-id]"))]
                     (let [id (.getAttribute tool "data-cell-id") db @(rf/subscribe [:app])]
                       (reset! route-start (assoc canvas-context :started? true :node-id id
                                                  :drawing-id (get-in db [:remote :drawing-id])
                                                  :version (get-in db [:remote :drawing-base])
                                                  :before (get-in db [:routes id]))))
                     (reset! route-start nil)))]
    (.addEventListener container "mousedown" capture! true)
    (.addEventListener container "touchstart" capture! true)
    (.on graph "node:click" (fn [event] (when-not (:connect-pick @(rf/subscribe [:app])) (select-cell! (.-node event)))))
    (.on graph "node:port:click"
         (fn [event]
           (when (:connect-pick @(rf/subscribe [:app]))
             (let [node (.-node event) data (.getData node)]
               (rf/dispatch [:editor/picked-port (.-entityId data) (.-port event)])))))
    (.on graph "edge:click"
         (fn [event]
           (doseq [^js edge (array-seq (.getEdges graph))] (.removeTools edge))
           (let [^js edge (.-edge event)]
             (when (and (= "stream" (.. edge (getData) -entityKind))
                        (drag-context/editable-version? @(rf/subscribe [:app]))
                        (not (layers/locked edge (clj->js @layer-settings))))
               (.addTools edge (clj->js [{:name "segments" :args {:anchor nil :onChanged (fn [event] (save-route! event route-start canvas-context))}}
                                         {:name "vertices" :args {:onChanged (fn [event] (save-route! event route-start canvas-context))}}]))
               (vertex-tools/raiseVertexHandles container))
             (select-cell! edge))))
    (.on graph "edge:change:vertices"
         (fn [event]
         ;; 拖动期间工具会发出许多事件，结束时才记一次；双击删除顶点没有 toolId。
           (let [options (.-options event)]
             (when (and options (.-ui options) (not (.-toolId options)))
               (save-route! event route-start canvas-context)))))
    (let [group (atom nil) drag-start (atom nil)]
      (.on graph "node:move"
           (fn [event]
             (when-not (= "pfd-control" (.. event -node (getData) -entityKind))
               (let [node (.-node event) db @(rf/subscribe [:app]) selection (set (:bulk-selection db))]
                 (reset! group (group-drag/begin graph (clj->js (vec selection)) node
                                                 #(not (layers/locked % (clj->js @layer-settings)))))
                 (reset! drag-start (assoc canvas-context :started? true :node-id (.-id node)
                                           :drawing-id (get-in db [:remote :drawing-id])
                                           :version (get-in db [:remote :drawing-base])
                                           :before (get-in db [:positions (.-id node)])
                                           :selection selection
                                           :before-group (into {} (map (fn [id] [(str "unit:" id) (get-in db [:positions (str "unit:" id)])]) selection))))))))
      (.on graph "node:moving"
           (fn [event]
             (when (and @group (= (.-id (.-node event)) (.-id (.-anchor @group))))
               (group-drag/move @group))))
      (.on graph "node:moved"
           (fn [event]
             (when-not (= "pfd-control" (.. event -node (getData) -entityKind))
             (let [^js node (.-node event) position (.getPosition node) session @group
                   start @drag-start context (if (= (.-id node) (:node-id start)) start
                                                 (assoc canvas-context :node-id (.-id node) :started? false))]
               (reset! group nil) (reset! drag-start nil)
               (adaptive-router/refreshAfterNodeMove graph)
               (if (= "annotation-text" (.. node (getData) -entityKind))
                 (rf/dispatch [:editor/move-text (.. node (getData) -entityId)
                               (js->clj (.. node (getData) -position) :keywordize-keys true)
                               (js->clj position :keywordize-keys true)])
                 (if (and session (= (.-id node) (.-id (.-anchor session))))
                   (let [positions (js->clj (group-drag/positions session) :keywordize-keys true)]
                     (rf/dispatch [:move-nodes context (into {} (map (fn [[k v]] [(name k) v]) positions))]))
                   (rf/dispatch [:move-node context (.-id node) (.-x position) (.-y position)]))))))))
    (fn [] (.removeEventListener container "mousedown" capture! true)
      (.removeEventListener container "touchstart" capture! true))))

(defn- sync-selection!
  "高亮当前对象；仅模型树请求会移动视图定位，不改变画布数据。"
  [^js graph container selection request focused-ref]
  (doseq [element (array-seq (.querySelectorAll container ".x6-cell.is-current"))]
    (.remove (.-classList element) "is-current"))
  (when (and graph selection)
    (when-let [cell (.getCellById graph (str (:kind selection) ":" (:id selection)))]
      (when-let [view (.findViewByCell graph cell)]
        (let [element (.-container view)]
          (.add (.-classList element) "is-current")
          (when (and request (= (:kind request) (:kind selection)) (= (:id request) (:id selection))
                     (not= (:serial request) (.-current focused-ref)))
            (.centerCell graph cell)
            (set! (.-current focused-ref) (:serial request))
            (js/requestAnimationFrame #(.scrollIntoView element #js {:block "center" :inline "nearest"}))))))))

(defn- sync-bulk! [^js graph ids]
  (when graph
    (doseq [^js node (array-seq (.getNodes graph))]
      (let [data (.getData node) view (.findViewByCell graph node)]
        (when (and view (= "unit" (.-entityKind data)))
          (.toggle (.-classList (.-container view)) "is-bulk-selected" (boolean (contains? (or ids #{}) (.-entityId data)))))))))

(defn- sync-drag! [^js controller db layer-state]
  (when controller
    (let [selection (:selected-element db)]
      (.update controller (when (= "stream" (:kind selection)) (str "stream:" (:id selection)))
               (boolean (and (= "stream" (:kind selection)) (legacy/supportsLegacyModel (clj->js (:case db)))
                             (not (:draw-mode db)) (not (:box-mode db))
                             (not (get-in layer-state [:streams :hidden]))
                             (not (get-in layer-state [:streams :locked]))
                             (not (get-in layer-state [:equipment :hidden]))))))))

(defn- mount-graph!
  "布局并装载图形；释放后忽略尚未完成的布局结果。"
  [container review-host graph-ref focused-ref drag-ref control-ref data symbols mapping positions routes label-offsets annotations mode-ref box-ref viewport-ref]
  (let [graph (Graph. (clj->js {:container container :autoResize true :grid true :panning false :mousewheel {:enabled true :zoomAtMousePosition true :minScale 0.1 :maxScale 2}
                                :interacting (fn [view] (and (drag-context/editable-version? @(rf/subscribe [:app]))
                                                             (not (layers/locked (.-cell view) (clj->js @layer-settings)))))
                                :background {:color "#fbfdff"}}))
        initial-db @(rf/subscribe [:app])
        canvas-context {:model data :sheet (get-in initial-db [:drawing_book :active_id])
                        :generation (:generation initial-db) :drawing-id (get-in initial-db [:remote :drawing-id])
                        :version (get-in initial-db [:remote :drawing-base])}
        active? (atom true) loaded? (atom false) control-fitted? (atom false) viewport-restored? (atom false)
        control-controller (pfd-control-layer/install graph
                             #js {:start (fn [_ item]
                                           (let [db @(rf/subscribe [:app])]
                                             (clj->js (assoc canvas-context :started? true
                                                            :drawing-id (get-in db [:remote :drawing-id])
                                                            :version (get-in db [:remote :drawing-base])
                                                            :before (js->clj item :keywordize-keys true)))))
                                  :move (fn [id anchor context]
                                          (rf/dispatch-sync [(if (.-unit_id anchor) :pfd-control/move-equipment :pfd-control/move) id (js->clj anchor :keywordize-keys true)
                                                             (js->clj context :keywordize-keys true)]))
                                  :current #(clj->js (reflow/displayed-pid @(rf/subscribe [:app])))
                                  :error #(rf/dispatch [:pid/error %])
                                  :onSettled (fn [] (when (and @active? (not @control-fitted?) (not @viewport-restored?))
                                                      (reset! control-fitted? true)
                                                      (js/requestAnimationFrame #(when @active? (.zoomToFit graph (clj->js {:padding 35 :maxScale 1.5}))))))
                                  :afterSync #(layers/apply graph (clj->js @layer-settings))})
        resize-observer (js/ResizeObserver.
                         (fn [_]
                           (when (and @active? @loaded? (pos? (.-clientWidth container)) (pos? (.-clientHeight container)))
                             (js/requestAnimationFrame
                              (fn []
                                (when @active?
                                  (.resize graph (.-clientWidth container) (.-clientHeight container))
                                  (when (and @fit-sheet? (not (.isDragging control-controller)))
                                    (.zoomToFit graph (clj->js {:padding 35 :maxScale 1.5})))))))))
        drag-controller (reconnect/install graph container
                                           #js {:start #(rf/dispatch-sync [:editor/pick-mode % :reconnect])
                                                :drop #(rf/dispatch-sync [:editor/picked-port %1 %2])
                                                :cancel #(rf/dispatch-sync [:editor/cancel-mode])})
        dispose-box (box-selection/install graph container
                                           #js {:enabled #(boolean (.-current box-ref))
                                                :selectable #(not (layers/locked % (clj->js @layer-settings)))
                                                :complete #(rf/dispatch-sync [:editor/box-complete (js->clj %)])
                                                :cancel #(rf/dispatch-sync [:editor/cancel-mode])})
        dispose-viewport (viewport/install graph container #js {:padding 35 :maxScale 1.5})
        dispose-review (review/mountReview graph container review-host
                                           #js {:a1 (boolean (seq (get-in initial-db [:pid :items])))
                                                :onSummary (fn [summary]
                                                             (rf/dispatch [:layout/summary (when summary (js->clj summary :keywordize-keys true))]))})
        label-layout (auto-labels/mountAutoPlace graph container
                                                 #(clj->js (:label_offsets @(rf/subscribe [:app])))
                                                 (fn [labels badges]
                                                   (rf/dispatch [:canvas/auto-labels canvas-context
                                                                 (into {} (map (fn [[k v]] [(name k) v]) (js->clj labels :keywordize-keys true)))
                                                                 (into {} (map (fn [[k v]] [(name k) v]) (js->clj badges :keywordize-keys true)))])))
        dispose-drawing (drawing-tools/installDrawing graph #(.-current mode-ref)
                                                      #(rf/dispatch [:editor/add-annotation (js->clj % :keywordize-keys true)])
                                                      #(rf/dispatch [:editor/add-text (js->clj % :keywordize-keys true)]))
        dispose-vertex-priority (vertex-tools/installVertexPriority container)
        dispose-events (install-events! graph container canvas-context)
        dispose-annotation-drag (drawing-tools/installAnnotationDrag
                                 graph
                                 (fn [edge] (let [db @(rf/subscribe [:app])]
                                              (and (not (:draw-mode db)) (not (:box-mode db))
                                                   (not (:connect-pick db))
                                                   (not (layers/locked edge (clj->js @layer-settings))))))
                                 (fn [id before after] (rf/dispatch [:editor/move-annotation id
                                                                     (js->clj before :keywordize-keys true)
                                                                     (js->clj after :keywordize-keys true)])))]
    (set! (.-current graph-ref) graph)
    (reset! cad-graph {:graph graph :context canvas-context})
    (set! (.-current drag-ref) drag-controller)
    (set! (.-current control-ref) control-controller)
    (.observe resize-observer container)
    (rf/dispatch [:canvas/clear-measured canvas-context])
    (-> (if (= "0.3.0" (:schema_version data))
          (let [junction-positions (into {} (keep (fn [[id point]]
                                                    (when (and (string? id) (str/starts-with? id "junction:"))
                                                      [(subs id 9) point])) positions))]
            (branch-diagram/layoutBranchPreview (clj->js data) (clj->js symbols) (clj->js mapping)
                                                (clj->js positions) (clj->js routes) (clj->js label-offsets)
                                                (clj->js junction-positions)))
          (diagram/layoutDiagram (clj->js data) (clj->js symbols) (clj->js mapping) (clj->js positions) (clj->js routes) (clj->js label-offsets)))
        (.then (fn [result]
                 (when @active?
                   (.fromJSON graph (adaptive-router/installAdaptiveFallback result routerPresets))
                   (drawing-tools/renderAnnotations graph (clj->js annotations))
                   (.sync control-controller (clj->js (reflow/displayed-pid @(rf/subscribe [:app]))))
                   (layers/apply graph (clj->js @layer-settings))
                   (.schedule label-layout)
                   (reset! loaded? true)
                   (let [saved (.-current viewport-ref)]
                     (if (and saved
                              (= (:generation saved) (:generation initial-db))
                              (= (:width saved) (.-clientWidth container))
                              (= (:height saved) (.-clientHeight container)))
                       (do (reset! viewport-restored? true) (.matrix graph (:matrix saved)))
                       (.zoomToFit graph (clj->js {:padding 35 :maxScale 1.5}))))
                   (js/requestAnimationFrame
                    (fn [] (when @active?
                             (let [db @(rf/subscribe [:app])]
                               (sync-selection! graph container (:selected-element db) (:canvas-focus db) focused-ref)
                               (sync-drag! drag-controller db @layer-settings)
                               (sync-bulk! graph (:bulk-selection db))
                               (port-status/paintPorts graph (clj->js (:case db)) (:connect-pick db)
                                                       (when (= :reconnect (:connect-pick-purpose db)) (get-in db [:selected-element :id])))
                               (preview/show graph container (clj->js (:proposal db)) (clj->js (:case db)) (clj->js (:routes db)) (clj->js (:pid db)))))))
                   (let [nodes (js->clj (.-nodes result) :keywordize-keys true)]
                     (rf/dispatch [:canvas/measured canvas-context (into {} (map (fn [node] [(:id node) (select-keys node [:x :y])]) nodes))
                                   (into {} (map (fn [node] [(:id node) (select-keys node [:width :height])]) nodes))])))))
        (.catch (fn [error] (when @active? (rf/dispatch [:canvas-error canvas-context (.-message error)])))))
    (fn [] (when (= graph (:graph @cad-graph)) (reset! cad-graph nil)) (reset! active? false) (.disconnect resize-observer) (when (.-current graph-ref) (set! (.-current viewport-ref) {:matrix (.matrix graph) :width (.-clientWidth container) :height (.-clientHeight container) :generation (:generation initial-db)})) (dispose-events) (dispose-vertex-priority) (dispose-review) (dispose-viewport) (layers/cancelRefresh graph) (.dispose label-layout) (.dispose control-controller) (dispose-annotation-drag) (dispose-drawing) (dispose-box) (.dispose ^js drag-controller) (set! (.-current drag-ref) nil) (set! (.-current control-ref) nil) (set! (.-current graph-ref) nil) (.dispose graph))))

(defn canvas
  "挂载 X6 画布；仅在模型、图例或重新布局时重建。"
  [data symbols mapping positions routes label-offsets generation drawing-book sheet]
  (let [container (hooks/use-ref nil) review-ref (hooks/use-ref nil) graph-ref (hooks/use-ref nil) shell-ref (hooks/use-ref nil)
        focused-ref (hooks/use-ref nil) mode-ref (hooks/use-ref nil) drag-ref (hooks/use-ref nil) control-ref (hooks/use-ref nil) box-ref (hooks/use-ref nil) viewport-ref (hooks/use-ref nil) db @(rf/subscribe [:app])
        selection (:selected-element db) request (:canvas-focus db) mode (:draw-mode db)
        layer-state @layer-settings]
    (set! (.-current mode-ref) mode)
    (set! (.-current box-ref) (:box-mode db))
    (hooks/use-effect
     (fn []
       (when (and (.-current container) (.-current review-ref) data)
         (mount-graph! (.-current container) (.-current review-ref) graph-ref focused-ref drag-ref control-ref data symbols mapping positions routes label-offsets (:annotations db) mode-ref box-ref viewport-ref)))
     [data symbols mapping generation])
    (hooks/use-effect
     (fn [] (when-let [controller (.-current control-ref)]
              (.sync controller (clj->js (reflow/displayed-pid db)))) js/undefined)
     [(:pid db) generation])
    (hooks/use-effect
     (fn [] (when (and (.-current graph-ref) (.-current container))
              (sync-selection! (.-current graph-ref) (.-current container) selection request focused-ref)) js/undefined)
     [(:kind selection) (:id selection) (:serial request)])
    (hooks/use-effect
     (fn [] (when (and (.-current graph-ref) (.-current container))
              (preview/show (.-current graph-ref) (.-current container) (clj->js (:proposal db)) (clj->js data) (clj->js routes) (clj->js (:pid db)))) js/undefined)
     [(:proposal db) data routes (:pid db) generation])
    (hooks/use-effect
     (fn [] (when-let [graph (.-current graph-ref)]
              (port-status/paintPorts graph (clj->js data) (:connect-pick db)
                                      (when (= :reconnect (:connect-pick-purpose db)) (:id selection)))) js/undefined)
     [data (:connect-pick db) (:connect-pick-purpose db) (:id selection) generation])
    (hooks/use-effect
     (fn [] (when-let [graph (.-current graph-ref)] (layers/apply graph (clj->js layer-state))) js/undefined)
     [layer-state generation])
    (hooks/use-effect
     (fn [] (sync-drag! (.-current drag-ref) db layer-state) js/undefined)
     [(:kind selection) (:id selection) mode (:box-mode db) layer-state generation])
    (hooks/use-effect
     (fn [] (sync-bulk! (.-current graph-ref) (:bulk-selection db)) js/undefined)
     [(:bulk-selection db) generation])
    (hooks/use-effect
     (fn []
       (let [close! (fn [event] (when (and @fullscreen-fallback? (= "Escape" (.-key event)))
                                  (reset! fullscreen-fallback? false)))]
         (.addEventListener js/window "keydown" close!)
         (fn [] (.removeEventListener js/window "keydown" close!))))
     [])
    (hooks/use-effect
     (fn []
       (let [fit! (fn [] (js/requestAnimationFrame
                          (fn [] (js/requestAnimationFrame
                                  (fn [] (when-let [g (.-current graph-ref)]
                                           (.zoomToFit g (clj->js {:padding 35 :maxScale 1.5}))))))))]
         (.addEventListener js/document "fullscreenchange" fit!)
         (fit!)
         (fn [] (.removeEventListener js/document "fullscreenchange" fit!))))
     [@fullscreen-fallback?])
    [:div.pfd-canvas-shell {:ref shell-ref :class (when @fullscreen-fallback? "fullscreen-fallback")}
     [:div.drawing-toolbar {:role "group" :aria-label "流程图操作"}
      [:div.drawing-review-slot {:ref review-ref}]
      [:div.pid-zoom-controls
       [:button {:on-click #(when-let [g (.-current graph-ref)] (.zoom g 0.2 (clj->js {:minScale 0.1 :maxScale 2}))) :aria-label "放大 PFD"} "+"]
       [:button {:on-click #(when-let [g (.-current graph-ref)] (.zoom g -0.2 (clj->js {:minScale 0.1 :maxScale 2}))) :aria-label "缩小 PFD"} "−"]
       [:button {:on-click #(when-let [g (.-current graph-ref)] (.zoomToFit g (clj->js {:padding 35 :maxScale 1.5})))} "适应画布"]
       [:button {:aria-pressed @fit-sheet?
                 :on-click #(do (swap! fit-sheet? not)
                                (js/requestAnimationFrame
                                 (fn [] (js/requestAnimationFrame
                                         (fn [] (when-let [g (.-current graph-ref)]
                                                  (.zoomToFit g (clj->js {:padding 35 :maxScale 1.5}))))))))}
        (if @fit-sheet? "满宽显示" "整页显示")]
       (when (and (nil? (:pid db)) (some #(= "candidate-feed-valve" (:id %)) (:annotations db)))
         [:button {:on-click #(when-let [controller (.-current control-ref)]
                                (let [routes (.routes controller #js ["FEED" "CAND-REFLUX" "DIST" "CAND-OVERHEAD"])]
                                  (rf/dispatch [:pfd-control/upgrade (js->clj routes)])))} "转换旧图标为管线对象"])
       [:button {:aria-pressed (boolean (:box-mode db)) :on-click #(rf/dispatch [:editor/box-mode (not (:box-mode db))])} (if (:box-mode db) "取消框选" "框选设备")]
       [:button {:on-click #(toggle-fullscreen! (.-current shell-ref))} "全屏 / 退出"]]
      [:details.layer-controls
       [:summary "图层显示 / 画布锁定"]
       [:p.hint "仅影响本次画布显示和拖动，不改变数据或阻止属性面板修改。"]
       (for [[key label] [[:equipment "设备及边界"] [:streams "物流"] [:annotations "图面标注"]]]
         ^{:key (name key)}
         [:div.layer-row [:span label]
          [:label [:input {:type "checkbox" :checked (not (get-in layer-state [key :hidden]))
                           :on-change #(swap! layer-settings assoc-in [key :hidden] (not (.. % -target -checked)))}] "显示"]
          [:label [:input {:type "checkbox" :checked (boolean (get-in layer-state [key :locked]))
                           :on-change #(swap! layer-settings assoc-in [key :locked] (.. % -target -checked))}] "锁定"]])]]
     [:div.pfd-sheet-stage
      [:div.drawing-sheet.editor-sheet
       [frame/header drawing-book sheet]
       [:div.sheet-body
        [:div.canvas {:ref container :data-testid "graph" :class (when (:connect-pick db) "is-picking") :title "滚轮缩放；按住滚轮平移；双击滚轮适应画布；Esc 取消绘制"}]]
       [frame/footer drawing-book (assoc sheet :snapshot (select-keys db [:case :input_source]))]]]]))
