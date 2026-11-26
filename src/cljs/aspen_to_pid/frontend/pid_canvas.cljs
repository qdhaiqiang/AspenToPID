(ns aspen-to-pid.frontend.pid-canvas
  "绘制并编辑 P0 P&ID 候选示意图。"
  (:require [aspen-to-pid.frontend.sheet-frame :as frame]
            [aspen-to-pid.frontend.pid-label-placement :as label-placement]
            [aspen-to-pid.frontend.canvas :as shared]
            [reagent.hooks :as hooks]
            [re-frame.core :as rf]
            ["@antv/x6" :refer [Graph]]
            ["./pid_diagram.js" :as diagram] ["./branch-pid-diagram.js" :as branch-diagram] ["./drawing-tools.js" :as drawing-tools]
            ["./proposal-preview.js" :as preview] ["./viewport-controls.js" :as viewport]
            ["./layer-presentation.js" :as layers]
            ["./pfd-review.js" :as review]))

(defn- mount!
  "创建画布，并同步对象选择与布局调整。"
  [container review-host graph-ref data symbols mapping positions routes pid annotations label-offsets-ref mode-ref]
  (let [graph (Graph. (clj->js {:container container :autoResize true :grid true :panning false :mousewheel {:enabled true :zoomAtMousePosition true :minScale 0.1 :maxScale 2}
                                 :background {:color "#fbfdff"}}))
        initial-db @(rf/subscribe [:app])
        route-context {:model data :sheet (get-in initial-db [:drawing_book :active_id])
                       :drawing-id (get-in initial-db [:remote :drawing-id]) :version (get-in initial-db [:remote :drawing-base])}
        save-route! (fn [event]
                      (let [^js edge (.-edge event)]
                        (when (and edge (= "stream" (.. edge (getData) -entityKind)))
                          (rf/dispatch [:pid/move-route (assoc route-context :version (get-in @(rf/subscribe [:app]) [:remote :drawing-base])) (.-id edge)
                                        (mapv (fn [point] {:x (diagram/pidToPfdX (.-x point)) :y (.-y point)})
                                              (array-seq (.getVertices edge)))]))))
        active? (atom true) label-timer (atom nil) drag-start (atom nil)
        place-labels! #(label-placement/schedule! active? label-timer graph container {:label_offsets (.-current label-offsets-ref)}
                                                 (fn [result] (rf/dispatch [:pid/label-result result])))
        dispose-viewport (viewport/install graph container #js {:padding 30 :maxScale 1.5})
        dispose-review (review/mountReview graph container review-host #js {:kind "pid"})
        dispose-drawing (drawing-tools/installDrawing graph #(.-current mode-ref)
                           #(rf/dispatch [:editor/add-annotation (js->clj % :keywordize-keys true)])
                           #(rf/dispatch [:editor/add-text (js->clj % :keywordize-keys true)]))
        resize-observer (js/ResizeObserver. (fn [_] (when @active? (js/requestAnimationFrame (fn [] (when @active? (.zoomToFit graph (clj->js {:padding 30 :maxScale 1.5}))))))))]
    (set! (.-current graph-ref) graph)
    (.observe resize-observer container)
    (.on graph "node:click"
         (fn [event]
           (when-not (:connect-pick @(rf/subscribe [:app]))
             (let [data (.getData (.-node event))]
               (case (.-entityKind data)
                 "pid-item" (rf/dispatch [:pid/select (.-entityId data)])
                 "annotation-text" (do (reset! shared/show-inspector? true) (reset! shared/inspector-mode :tools)
                                       (rf/dispatch [:editor/select-annotation (.-entityId data)]))
                 "unit" (do (reset! shared/show-inspector? true) (reset! shared/inspector-mode :properties)
                            (rf/dispatch [:select-element "unit" (.-entityId data) (.-name data)])) nil)))))
    (.on graph "node:port:click"
         (fn [event] (when (:connect-pick @(rf/subscribe [:app]))
                       (let [data (.getData (.-node event))]
                         (rf/dispatch [:editor/picked-port (.-entityId data) (.-port event)])))))
    (.on graph "edge:click"
         (fn [event]
           (let [^js edge (.-edge event) data (.getData edge) kind (.-entityKind data) db @(rf/subscribe [:app])]
             (doseq [^js cell (array-seq (.getEdges graph))] (.removeTools cell))
             (when (and (= kind "stream") (not (:draw-mode db)) (not (:connect-pick db))
                        (some? (get-in db [:remote :drawing-id]))
                        (integer? (get-in db [:remote :drawing-base])) (pos? (get-in db [:remote :drawing-base]))
                        (= (get-in db [:remote :drawing-base]) (get-in db [:remote :drawing-head]))
                        (not (layers/locked edge (clj->js @shared/layer-settings))))
               (.addTools edge (clj->js [{:name "vertices" :args {:onChanged (fn [change] (save-route! change) (place-labels!))}}])))
             (cond
               (= kind "annotation") (rf/dispatch [:editor/select-annotation (.-entityId data)])
               (contains? #{"stream" "pid-stream"} kind)
               (let [id (.-entityId data) db @(rf/subscribe [:app]) item (first (filter #(= id (:id %)) (get-in db [:case :streams])))]
                 (reset! shared/show-inspector? true) (reset! shared/inspector-mode :properties)
                 (rf/dispatch [:select-element "stream" id (:name item)]))))))
    (.on graph "edge:change:vertices"
         (fn [event]
           (let [options (.-options event)]
             (when (and options (.-ui options) (not (.-toolId options)))
               (save-route! event) (place-labels!)))))
    (.on graph "node:mousedown"
         (fn [event]
           (let [^js node (.-node event) item-data (.getData node) db @(rf/subscribe [:app])
                 node-id (.-id node) item-id (.-entityId item-data)
                 before (if (= "pid-item" (.-entityKind item-data))
                          (first (filter #(= item-id (:id %)) (get-in db [:pid :items])))
                          (get-in db [:positions node-id]))]
             (reset! drag-start (assoc route-context :generation (:generation initial-db)
                                       :drawing-id (get-in db [:remote :drawing-id])
                                       :version (get-in db [:remote :drawing-base])
                                       :node-id node-id :before before :started? true)))))
    (.on graph "node:moved"
         (fn [event]
           (let [^js node (.-node event) item-data (.getData node) point (.getPosition node)
                 start @drag-start
                 context (if (= (.-id node) (:node-id start)) start
                           (assoc route-context :generation (:generation initial-db) :node-id (.-id node) :started? false))]
             (reset! drag-start nil)
             (place-labels!)
             (case (.-entityKind item-data)
               "pid-item" (rf/dispatch [:pid/move context (.-entityId item-data) (.-x point) (.-y point)])
               "annotation-text" (rf/dispatch [:editor/move-text (.-entityId item-data) (js->clj (.-position item-data) :keywordize-keys true)
                                               (js->clj point :keywordize-keys true)])
               "unit" (rf/dispatch [:pid/move-base-node context (.-id node) (diagram/pidToPfdX (.-x point)) (.-y point)])
               "boundary" (rf/dispatch [:pid/move-base-node context (.-id node) (diagram/pidToPfdX (.-x point)) (.-y point)])
               "junction" (rf/dispatch [:pid/move-base-node context (.-id node) (diagram/pidToPfdX (.-x point)) (.-y point)])
               nil))))
    (-> (if (= "0.3.0" (:schema_version data))
          (branch-diagram/layoutBranchPid (clj->js data) (clj->js symbols) (clj->js mapping)
                                         (clj->js positions) (clj->js routes)
                                         (clj->js (or (.-current label-offsets-ref) {})) (clj->js pid) (clj->js annotations))
          (diagram/layoutPid (clj->js data) (clj->js symbols) (clj->js mapping)
                             (clj->js positions) (clj->js routes) (clj->js pid) nil
                             (clj->js {:avoidCandidateBoxes true :usePortMidpoint true
                                       :labelOffsets (or (.-current label-offsets-ref) {})
                                       :annotations annotations})))
        (.then (fn [result] (when @active?
                              (rf/dispatch [:pid/placement-warning (js->clj (.-placementWarnings result))
                                            (true? (.-placementBudgetExceeded result))])
                              (.fromJSON graph result) (drawing-tools/renderAnnotations graph (clj->js annotations)) (place-labels!) (.zoomToFit graph (clj->js {:padding 30 :maxScale 1.5}))
                              (js/requestAnimationFrame (fn [] (when @active?
                                (let [db @(rf/subscribe [:app])]
                                  (preview/show graph container (clj->js (:proposal db)) (clj->js (:case db)) (clj->js (or (:pid_routes db) (:routes db))) (clj->js (:pid db)) diagram/pfdToPidScale))))))))
        (.catch (fn [_] (when @active? (rf/dispatch [:pid/error "P&ID 示意图布局失败"])))))
    (fn [] (reset! active? false) (when @label-timer (js/clearTimeout @label-timer)) (dispose-drawing) (dispose-review) (dispose-viewport) (layers/cancelRefresh graph) (set! (.-current graph-ref) nil) (.disconnect resize-observer) (.dispose graph))))

(defn canvas
  "仅在语义或模型变化时重建，移动符号不会清除画布状态。"
  [data symbols mapping positions routes pid generation revision drawing-book sheet]
  (let [container (hooks/use-ref nil) review-ref (hooks/use-ref nil) graph-ref (hooks/use-ref nil) mode-ref (hooks/use-ref nil)
        label-offsets-ref (hooks/use-ref nil) db @(rf/subscribe [:app]) mode (:draw-mode db)]
    (set! (.-current mode-ref) mode)
    (set! (.-current label-offsets-ref) (:label_offsets db))
    (hooks/use-effect (fn [] (when (and (.-current container) (.-current review-ref))
                               (mount! (.-current container) (.-current review-ref) graph-ref data symbols mapping positions routes pid (:annotations db) label-offsets-ref mode-ref)))
                      [data symbols mapping generation revision])
    (hooks/use-effect (fn [] (when (and (.-current graph-ref) (.-current container))
                               (preview/show (.-current graph-ref) (.-current container) (clj->js (:proposal db)) (clj->js data) (clj->js routes) (clj->js pid) diagram/pfdToPidScale)) js/undefined)
                      [(:proposal db) data routes pid generation revision])
    [:div.pid-canvas-shell
     [:div.drawing-toolbar {:role "group" :aria-label "P&ID 操作"}
      [:div.drawing-review-slot {:ref review-ref}]
      [:div.pid-zoom-controls
       [:button {:on-click #(when-let [g (.-current graph-ref)] (.zoom g 0.2 (clj->js {:minScale 0.1 :maxScale 2}))) :aria-label "放大 P&ID"} "+"]
       [:button {:on-click #(when-let [g (.-current graph-ref)] (.zoom g -0.2 (clj->js {:minScale 0.1 :maxScale 2}))) :aria-label "缩小 P&ID"} "−"]
       [:button {:on-click #(when-let [g (.-current graph-ref)] (.zoomToFit g (clj->js {:padding 30 :maxScale 1.5})))} "适应画布"]]]
     [:div.drawing-sheet.editor-sheet
      [frame/header drawing-book sheet]
      [:div.sheet-body
       [:div.pid-canvas {:ref container :data-testid "pid-graph" :class (when (:connect-pick db) "is-picking") :title "滚轮缩放；按住滚轮平移；双击滚轮适应画布；Esc 取消绘制"}]]
      [frame/footer drawing-book sheet]]]))
