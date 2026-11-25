(ns aspen-to-pid.csv-import-state
  "CSV 异步读取状态；只有最新请求且图页与工艺未变化才可显示预览。")

(defn begin [db token]
  (assoc db :stream-csv-token token :stream-csv-plan nil :stream-csv-message "正在读取本地 CSV…"))

(defn complete [db token model sheet plan]
  (if (or (nil? token) (not= token (:stream-csv-token db))) db
    (if (and (= model (:case db)) (= sheet (get-in db [:drawing_book :active_id])))
      (assoc db :stream-csv-token nil :stream-csv-plan (assoc plan :base model :sheet sheet) :stream-csv-message "请核对变更，确认后才会应用。")
      (assoc db :stream-csv-token nil :stream-csv-plan nil :stream-csv-message "读取期间工艺或图页已变化，请重新选择文件。"))))

(defn failed [db token message]
  (if (or (nil? token) (not= token (:stream-csv-token db))) db
    (assoc db :stream-csv-token nil :stream-csv-plan nil :stream-csv-message (or message "CSV 读取失败。"))))

(defn discard [db]
  (assoc db :stream-csv-token nil :stream-csv-plan nil :stream-csv-message "已放弃 CSV 预览。"))
