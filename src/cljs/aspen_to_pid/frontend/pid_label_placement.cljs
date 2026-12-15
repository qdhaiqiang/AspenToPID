(ns aspen-to-pid.frontend.pid-label-placement
  "P&ID 可见物流及信号标注的有限、可取消的图面整理。"
  (:require ["./branch-pid-labels.js" :as labels]))

(defn schedule! [active? timer graph container content on-labels]
  (when @timer (js/clearTimeout @timer))
  (letfn [(attempt [remaining settle?]
            (when (and @active? on-labels)
              (let [result (js->clj (labels/placeBranchPidLabels graph container
                                                                   (clj->js (or (:label_offsets content) {})))
                                    :keywordize-keys true)]
                (cond
                  (and (pos? remaining) (:complete result) (or settle? (:changed result)))
                  (reset! timer (js/setTimeout #(attempt (dec remaining) false) 200))
                  (and (not (:complete result)) (pos? remaining)
                         (contains? #{"画布尚未完成渲染" "部分线路未能测量" "部分标注尚未渲染" "部分标注未能测量" "部分编号尚未渲染"}
                                    (:reason result)))
                  (reset! timer (js/setTimeout #(attempt (dec remaining) settle?) 200))
                  :else (on-labels result)))))]
    (reset! timer (js/setTimeout #(attempt 10 true) 200))))
