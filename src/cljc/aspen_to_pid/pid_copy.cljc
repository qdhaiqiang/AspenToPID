(ns aspen-to-pid.pid-copy
  "从同一工艺复制 P&ID 候选到新图页，不复制审核结论。")

(defn candidates-for-new-sheet
  "按来源版本复制未拒绝对象和有效信号；全部对象重置为待审核，保留管线锚点。"
  [pid source-version]
  (when (and (map? pid) (integer? source-version) (pos? source-version))
    (let [keyword-keys? (contains? pid :schema_version)
          key-of (fn [s] (if keyword-keys? (keyword s) s))
          items-key (key-of "items") signals-key (key-of "signals")
          id-key (key-of "id") status-key (key-of "status") reviewer-key (key-of "reviewer")
          position-key (key-of "position")
          items (->> (get pid items-key)
                     (remove #(= "rejected" (get % status-key)))
                     (mapv #(assoc % status-key "proposed" reviewer-key nil position-key nil)))
          ids (set (map #(get % id-key) items))
          signals (->> (get pid signals-key)
                       (filter #(and (= "draft" (get % (key-of "state")))
                                     (contains? ids (get % (key-of "source_id")))
                                     (contains? ids (get % (key-of "target_id")))))
                       vec)]
      (cond-> (assoc pid (key-of "source_version") source-version items-key items)
        (contains? pid signals-key) (assoc signals-key signals)))))
