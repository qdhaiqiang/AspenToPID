(ns aspen-to-pid.reimport-server-state
  "Read-only source preview state bound to the selected saved model and draft."
  (:require [clojure.string :as str]))

(defn context [db]
  (let [sheet (get-in db [:drawing_book :active_id])
        model (when (string? sheet) (get-in db [:remote :drawing-shared :page_models (keyword sheet)]))
        drawing (get-in db [:remote :drawing-id]) version (get-in db [:remote :drawing-base])]
    (when (and (string? drawing) (not (str/blank? drawing)) (integer? version) (pos? version) (string? model) (not (str/blank? model)))
      {:drawing drawing :version version :sheet sheet :model model :case (:case db)})))

(defn begin [db token]
  (assoc db :server-reimport {:token token :context (context db) :message "正在核对保存版本和源文件…"}))

(defn finish [db token context result error]
  (let [request (:server-reimport db)]
    (if (or (nil? token) (not= token (:token request))) db
      (if (and (= context (:context request)) (= context (aspen-to-pid.reimport-server-state/context db)))
        (assoc db :server-reimport (if error {:message error} {:result result :context context :source-file (:source-file request) :selected (:selected request) :message "只读核对完成；尚未应用。"}))
        (assoc db :server-reimport {:message "图纸、图页或工艺已变化，请重新核对。"})))))

(defn discard [db]
  (assoc db :server-reimport {:message "已取消服务端核对。"}))

(defn commit-outcome
  "保存响应仅能覆盖请求时完全相同的画布；其他情况保留当前工作区。"
  [db token current-snapshot]
  (let [request (:reimport-commit db)]
    (cond
      (or (nil? token) (not= token (:token request))) :ignore
      (and (= (:context request) (context db)) (= (:before request) current-snapshot)) :apply
      :else :preserve)))
