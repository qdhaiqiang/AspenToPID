(ns aspen-to-pid.frontend.pid-drag
  "Validate the canvas identity captured when a P&ID node drag starts."
  (:require ["./legacy-model-guard.js" :as legacy]))

(defn supported? [db]
  (let [model (:case db)]
    (or (legacy/supportsLegacyModel (clj->js model))
        (and (= "0.3.0" (:schema_version model)) (vector? (:junctions model))
             (true? (get-in db [:editor-server-features :formal_branch_model]))))))

(defn node-ids [model]
  (let [units (map #(str "unit:" (:id %)) (:units model))
        junctions (map #(str "junction:" (:id %)) (:junctions model))
        boundaries (mapcat (fn [stream]
                             (concat (when (nil? (:from stream)) [(str "boundary:in:" (:id stream))])
                                     (when (nil? (:to stream)) [(str "boundary:out:" (:id stream))]))) (:streams model))]
    (set (concat units junctions boundaries))))

(defn layout-current? [db context]
  (and (map? context) (some? (:model context)) (= (:model context) (:case db))
       (= (:sheet context) (get-in db [:drawing_book :active_id]))
       (= (:generation context) (:generation db))))

(defn same-surface? [db context]
  (and (map? context)
       (= (:sheet context) (get-in db [:drawing_book :active_id]))
       (= (:drawing-id context) (get-in db [:remote :drawing-id]))
       (= (:generation context) (:generation db))))

(defn editable-version? [db]
  (let [{:keys [drawing-id drawing-base drawing-head]} (:remote db)]
    (or (and (nil? drawing-id) (nil? drawing-base) (nil? drawing-head))
        (and (some? drawing-id) (integer? drawing-base) (pos? drawing-base)
             (= drawing-base drawing-head)))))

(defn current? [db context]
  (and (true? (:started? context)) (same-surface? db context)
       (some? (:model context)) (= (:model context) (:case db))
       (= (:version context) (get-in db [:remote :drawing-base]))
       (editable-version? db)))

(defn point? [x y]
  (every? #(and (number? %) (js/Number.isFinite %) (<= -1000000 % 1000000)) [x y]))

(defn reject [db context message]
  (if (same-surface? db context)
    (-> db (assoc-in [:pid-ui :message] message) (update :generation (fnil inc 0)))
    db))
