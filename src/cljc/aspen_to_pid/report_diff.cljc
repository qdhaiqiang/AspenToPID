(ns aspen-to-pid.report-diff
  "按图页身份比较当前检查与保存时检查，避免跨页同名项互相抵消。")

(defn added [historical current-pages current-issues severity]
  (if (nil? current-pages)
    {:global (vec (filter #(and (= severity (:severity %)) (not (contains? (set (:issues historical)) %))) current-issues))
     :pages []}
    (let [old-pages (:pages historical)
          old-by-id (into {} (map (fn [page] [(:sheet_id page) (set (:issues page))]) old-pages))
          old-page-items (set (mapcat :issues old-pages))
          current-page-items (set (mapcat :issues current-pages))
          old-global (set (remove old-page-items (:issues historical)))
          global (filter #(and (= severity (:severity %))
                               (not (contains? current-page-items %))
                               (not (contains? old-global %))) current-issues)
          pages (keep (fn [page]
                        (let [old (get old-by-id (:sheet_id page) #{})
                              items (vec (filter #(and (= severity (:severity %)) (not (contains? old %))) (:issues page)))]
                          (when (seq items) (assoc (select-keys page [:sheet_id :title]) :issues items)))) current-pages)]
      {:global (vec global) :pages (vec pages)})))


(defn resolved [historical current-pages current-issues severity]
  (if (nil? current-pages)
    {:global (vec (filter #(and (= severity (:severity %)) (not (contains? (set current-issues) %))) (:issues historical)))
     :pages []}
    (added {:pages current-pages :issues current-issues} (:pages historical) (:issues historical) severity)))
