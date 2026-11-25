(ns aspen-to-pid.branch-layout-check
  "支路候选图面对象的有限归属检查；不是正式图纸契约或工程审核。"
  (:require [clojure.set :as set]))

(defn- number-in? [value low high]
  (and (number? value) (Double/isFinite (double value)) (<= low value high)))

(defn- point? [value]
  (and (map? value) (= #{"x" "y"} (set (keys value)))
       (number-in? (get value "x") -1000000 1000000)
       (number-in? (get value "y") -1000000 1000000)))

(defn check
  "要求先验证工艺候选；只校验位置、折点和物流标注，不修改输入。"
  [model content]
  (let [streams (get model "streams")
        nodes (set (concat (map #(str "unit:" (get % "id")) (get model "units"))
                           (map #(str "junction:" (get % "id")) (get model "junctions"))
                           (for [stream streams [side label] [["from" "in"] ["to" "out"]]
                                 :when (nil? (get stream side))]
                             (str "boundary:" label ":" (get stream "id")))))
        edges (set (map #(str "stream:" (get % "id")) streams))
        positions (get content "positions") routes (get content "routes")
        offsets (get content "label_offsets" {})
        positions-ok (and (map? positions) (set/subset? (set (keys positions)) nodes)
                          (every? point? (vals positions)))
        routes-ok (and (map? routes) (set/subset? (set (keys routes)) edges)
                       (every? #(and (vector? %) (<= (count %) 1000) (every? point? %)) (vals routes)))
        labels-ok (and (map? offsets) (set/subset? (set (keys offsets)) edges)
                       (every? #(and (map? %) (set/subset? #{"distance" "offset"} (set (keys %)))
                                     (set/subset? (set (keys %)) #{"distance" "offset" "badge_distance"})
                                     (number-in? (get % "distance") 0 1)
                                     (number-in? (get % "offset") -1000 1000)
                                     (or (not (contains? % "badge_distance")) (number-in? (get % "badge_distance") 0 1))) (vals offsets)))]
    {:valid (boolean (and positions-ok routes-ok labels-ok))
     :positions_valid (boolean positions-ok) :routes_valid (boolean routes-ok)
     :labels_valid (boolean labels-ok)}))
