(ns aspen-to-pid.frontend.branch-pid-canvas
  "支路跨页模拟的只读 P&ID 候选示意，不提供编辑或工程确认。"
  (:require [reagent.hooks :as hooks]
            [aspen-to-pid.frontend.pid-label-placement :as label-placement]
            ["@antv/x6" :refer [Graph]]
            ["./branch-pid-diagram.js" :as diagram]
            ["./drawing-tools.js" :as drawing-tools]
            ["./viewport-controls.js" :as viewport]
            ["./pfd-review.js" :as review]))

(defn- mount! [container graph-ref content on-error on-warning on-labels]
  (let [graph (Graph. (clj->js {:container container :autoResize true :grid true :panning false :interacting false
                               :mousewheel {:enabled true :zoomAtMousePosition true :minScale 0.1 :maxScale 2}
                               :background {:color "#fbfdff"}}))
        active? (atom true) label-timer (atom nil)
        dispose-viewport (viewport/install graph container #js {:padding 30 :maxScale 1})
        dispose-review (review/mountReview graph container (.-parentElement container) #js {:kind "pid"})]
    (set! (.-current graph-ref) graph)
    (-> (diagram/layoutBranchPid (clj->js (:case content)) (clj->js (:symbols content)) (clj->js (:mapping content))
                                 (clj->js (:positions content)) (clj->js (:routes content))
                                 (clj->js (or (:label_offsets content) {})) (clj->js (:pid content)))
        (.then (fn [drawing]
                 (when @active?
                   (.fromJSON graph drawing)
                   (when (and on-warning (seq (array-seq (.-placementWarnings drawing))))
                     (on-warning {:ids (js->clj (.-placementWarnings drawing))
                                  :budget-exceeded (true? (.-placementBudgetExceeded drawing))}))
                   (drawing-tools/renderAnnotations graph (clj->js (:annotations content)))
                   (js/requestAnimationFrame
                    (fn [] (when @active?
                             (.resize graph (.-clientWidth container) (.-clientHeight container))
                             (.zoomToFit graph (clj->js {:padding 30 :maxScale 1}))
                             (label-placement/schedule! active? label-timer graph container content on-labels)))))))
        (.catch (fn [error] (when (and @active? on-error) (on-error (.-message error))))))
    (fn [] (reset! active? false) (when @label-timer (js/clearTimeout @label-timer)) (dispose-review) (dispose-viewport)
      (set! (.-current graph-ref) nil) (.dispose graph))))

(defn canvas [content revision on-error on-warning on-labels]
  (let [container (hooks/use-ref nil) graph-ref (hooks/use-ref nil)]
    (hooks/use-effect (fn [] (when (and (.-current container) content)
                               (mount! (.-current container) graph-ref content on-error on-warning on-labels)))
                      [content revision])
    [:div.branch-preview-shell
     [:div.form-actions
      [:button {:on-click #(when-let [graph (.-current graph-ref)] (.zoom graph 0.2 (clj->js {:minScale 0.1 :maxScale 2})))
                :aria-label "放大 P&ID 候选预览"} "+"]
      [:button {:on-click #(when-let [graph (.-current graph-ref)] (.zoom graph -0.2 (clj->js {:minScale 0.1 :maxScale 2})))
                :aria-label "缩小 P&ID 候选预览"} "−"]
      [:button {:on-click #(when-let [graph (.-current graph-ref)] (.zoomToFit graph (clj->js {:padding 30 :maxScale 1})))} "适应 P&ID 候选预览"]]
     [:div.pid-canvas.branch-preview-graph {:ref container :data-testid "branch-pid-preview-graph" :title "只读候选示意；滚轮缩放，中键平移"}]]))
