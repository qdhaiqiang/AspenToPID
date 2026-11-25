(ns aspen-to-pid.sheet-snapshot
  "选择图册中指定图页的已保存基线；旧单图保留根快照。")

(defn saved-content [saved active-id]
  (when saved
    (if-let [book (:drawing_book saved)]
      (some (fn [sheet] (when (= active-id (:id sheet)) (:snapshot sheet))) (:sheets book))
      saved)))
