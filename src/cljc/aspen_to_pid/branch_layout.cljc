(ns aspen-to-pid.branch-layout
  "支路预览只沿用端点未变化物流的图面设置。")

(defn unchanged-stream-layout [base candidate key]
  (let [old (into {} (map (juxt :id identity) (get-in base [:case :streams])))
        keep-ids (set (for [stream (:streams candidate)
                            :let [prior (get old (:id stream))]
                            :when (and prior (= (:from stream) (:from prior)) (= (:to stream) (:to prior)))]
                        (str "stream:" (:id stream))))]
    (select-keys (get base key) keep-ids)))
