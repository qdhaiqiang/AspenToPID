(ns aspen-to-pid.frontend.branch-canvas
  "显示独立支路草稿；仅允许拖动明确的连接点，不改变正式工艺图。"
  (:require [reagent.hooks :as hooks]
            [re-frame.core :as rf]
            ["@antv/x6" :refer [Graph routerPresets]]
            ["./branch-diagram.js" :as diagram]
            ["./adaptive-router.js" :as adaptive]
            ["./auto-labels.js" :as labels]
            ["./pfd-review.js" :as review]
            ["./viewport-controls.js" :as viewport]))

(defn- mount! [container graph-ref data symbols mapping positions routes label-offsets junction-positions editable? unit-editable? on-error]
  (let [graph (Graph. (clj->js {:container container :autoResize false :grid true :panning false
                               :interacting (fn [view]
                                              (if editable?
                                                (case (some-> view .-cell .getData .-entityKind)
                                                  "junction" true
                                                  "unit" unit-editable?
                                                  "stream" #js {:edgeMovable false :arrowheadMovable false :edgeLabelMovable false
                                                                :vertexMovable true :vertexAddable true :vertexDeletable true :useEdgeTools true}
                                                  false)
                                                false)) :mousewheel {:enabled true :zoomAtMousePosition true :minScale 0.1 :maxScale 2}
                               :background {:color "#fbfdff"}}))
        active? (atom true)
        observer (js/ResizeObserver. (fn [_]
                   (when (and @active? (pos? (.-clientWidth container)) (pos? (.-clientHeight container)))
                     (.resize graph (.-clientWidth container) (.-clientHeight container)))))
        dispose-viewport (viewport/install graph container #js {:padding 35 :maxScale 1.2})
        dispose-review (review/mountReview graph container (.-parentElement container))
        label-layout (labels/mountAutoPlace graph container (fn [] (clj->js label-offsets)) (fn [_] nil))]
    (set! (.-current graph-ref) graph)
    (let [save-route! (fn [event]
                        (let [^js edge (.-edge event) edge-data (when edge (.getData edge))]
                          (when (and editable? edge (= "stream" (.-entityKind edge-data)))
                            (rf/dispatch-sync [:branch/set-route data (.-entityId edge-data)
                                               (js->clj (.getVertices edge) :keywordize-keys true)]))))]
      (.on graph "edge:click"
           (fn [event]
             (when editable?
               (doseq [^js edge (array-seq (.getEdges graph))] (.removeTools edge))
               (let [^js edge (.-edge event)]
                 (when (= "stream" (.. edge (getData) -entityKind))
                   (.addTools edge (clj->js [{:name "vertices" :args {:onChanged save-route!}}
                                              {:name "segments" :args {:anchor nil :onChanged save-route!}}])))))))
      (.on graph "edge:change:vertices"
           (fn [event]
             (let [options (.-options event)]
               (when (and editable? options (.-ui options) (not (.-toolId options))) (save-route! event))))))
    (.on graph "node:moved"
         (fn [event]
           (let [^js node (.-node event) node-data (.getData node) position (.getPosition node)]
             (when (and editable? (or (= "junction" (.-entityKind node-data))
                                      (and unit-editable? (= "unit" (.-entityKind node-data)))))
               (adaptive/refreshAfterNodeMove graph)
               (rf/dispatch-sync [(if (= "junction" (.-entityKind node-data)) :branch/move-junction :branch/move-unit)
                                  data (.-entityId node-data) (.-x position) (.-y position)])))))
    (.observe observer container)
    (-> (diagram/layoutBranchPreview (clj->js data) (clj->js symbols) (clj->js mapping)
                                     (clj->js (or positions {})) (clj->js (or routes {})) (clj->js (or label-offsets {}))
                                     (clj->js (or junction-positions {})))
        (.then (fn [drawing]
                 (when @active?
                   (.fromJSON graph (adaptive/installAdaptiveFallback drawing routerPresets))
                   (.resize graph (.-clientWidth container) (.-clientHeight container))
                   (.zoomToFit graph (clj->js {:padding 35 :maxScale 1.2}))
                   (.schedule label-layout))))
        (.catch (fn [error] (when @active?
                              (if on-error (on-error (.-message error))
                                  (rf/dispatch [:branch/canvas-error data (.-message error)]))))))
    (fn [] (reset! active? false) (.disconnect observer) (dispose-review) (dispose-viewport) (.dispose label-layout)
      (set! (.-current graph-ref) nil) (.dispose graph))))

(defn canvas [data symbols mapping positions routes label-offsets junction-positions editable? canvas-revision & [on-error]]
  (let [container (hooks/use-ref nil) graph-ref (hooks/use-ref nil)
        unit-editable? (true? (get-in @(rf/subscribe [:app]) [:editor-server-features :branch_unit_positions]))]
    (hooks/use-effect (fn [] (when (and (.-current container) data)
                               (mount! (.-current container) graph-ref data symbols mapping positions routes label-offsets junction-positions editable? unit-editable? on-error)))
                      [data symbols mapping positions routes label-offsets junction-positions editable? unit-editable? canvas-revision])
    [:div.branch-preview-shell
     [:div.form-actions
      [:button {:on-click #(when-let [graph (.-current graph-ref)] (.zoom graph 0.2 (clj->js {:minScale 0.1 :maxScale 2}))) :aria-label "放大支路预览"} "+"]
      [:button {:on-click #(when-let [graph (.-current graph-ref)] (.zoom graph -0.2 (clj->js {:minScale 0.1 :maxScale 2}))) :aria-label "缩小支路预览"} "−"]
      [:button {:on-click #(when-let [graph (.-current graph-ref)] (.zoomToFit graph (clj->js {:padding 35 :maxScale 1.2})))} "适应支路预览"]]
     [:div.branch-preview-graph {:ref container :data-testid "branch-preview-graph" :title (if editable? "可拖动设备和连接点（需服务支持），点击物流编辑折点；滚轮缩放，中键平移" "预览不可编辑；滚轮缩放，中键平移")}]]))
