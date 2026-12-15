(ns aspen-to-pid.dxf-import-state
  "DXF 读取及比较使用请求标识，过期响应不能覆盖新的审核。")

(defn context [db]
  (cond-> {:drawing_id (get-in db [:remote :drawing-id]) :version (get-in db [:remote :drawing-base])}
    (get-in db [:drawing_book :active_id]) (assoc :sheet_id (get-in db [:drawing_book :active_id]))))

(defn active? [db token]
  (and (some? token) (= token (get-in db [:dxf :token]))))

(defn begin [db token]
  (update db :dxf merge {:token token :busy? true :message "正在读取 DXF…" :report nil :encoded nil}))

(defn read-complete [db token expected encoded]
  (cond
    (not (active? db token)) db
    (not= expected (context db))
    (update db :dxf merge {:token nil :busy? false :message "读取期间图纸版本已变，请重新选择 DXF。"})
    :else (update db :dxf merge {:encoded encoded :context expected :message "正在与版本基线比较…"})))

(defn inspected [db token expected result]
  (cond
    (not (active? db token)) db
    (not= expected (context db))
    (update db :dxf merge {:token nil :busy? false :report nil :message "比较期间图纸版本已变，请重新选择 DXF。"})
    :else (update db :dxf merge {:token nil :busy? false :report result :reviewer ""
                                 :decisions (into {} (for [item (:items result) :when (= "auto" (:classification item))]
                                                       [(:key item) "accept"]))
                                 :message "比较完成，请逐项处理待审核差异。"})))

(defn discard [db]
  (update db :dxf merge {:token nil :busy? false :report nil :encoded nil :context nil
                         :message "已取消比较；后续返回的结果将被忽略。"}))

(defn failed [db token expected error]
  (if-not (active? db token) db
    (update db :dxf merge {:token nil :busy? false :report nil
                           :message (if (= expected (context db)) (get-in error [:error :message] "DXF 操作失败")
                                        "操作期间图纸版本已变，请重新选择 DXF。")})))
