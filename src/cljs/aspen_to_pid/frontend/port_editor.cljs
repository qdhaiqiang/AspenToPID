(ns aspen-to-pid.frontend.port-editor
  "编辑设备端口的图面方位，并保留工程审核状态。"
  (:require [clojure.string :as str]
            [re-frame.core :as rf]
            ["./numeric-input.js" :as numeric] ["./legacy-model-guard.js" :as legacy]))

(rf/reg-event-db :port/draft
  (fn [db [_ unit-id port-id field value]]
    (assoc-in db [:port-drafts unit-id port-id field] value)))

(defn- affected-route?
  "判断物流是否连接到指定端口。"
  [stream unit-id port-id]
  (some #(= {:unit_id unit-id :port_id port-id} (get stream %)) [:from :to]))

(defn- unit-symbol [db unit]
  (let [bindings (get-in db [:case :drawing_rules :unit_symbols])
        binding (or (get bindings (:id unit)) (get bindings (keyword (:id unit))))
        id (if binding (:symbol_id binding) (get (:mapping db) (:type unit)))]
    (first (filter #(and (= id (:id %)) (= (:kind %) (:type unit))) (:symbols db)))))

(defn- record-port-changes [old updated reason]
  (reduce (fn [result field]
            (if (= (get old field) (get updated field)) result
              (let [previous (get-in old [:field_provenance field])
                    original-source (if (contains? previous :original_origin)
                                      (:original_source_reference previous) (:source_reference previous))]
                (assoc-in result [:field_provenance field]
                          (cond-> {:origin "manual" :original_json (or (:original_json previous) (js/JSON.stringify (clj->js (get old field))))
                                   :original_origin (or (:original_origin previous) (:origin previous) "unknown")}
                            (not (str/blank? reason)) (assoc :source_reference reason)
                            original-source (assoc :original_source_reference original-source))))))
          updated [:side :offset :symbol_binding]))

(rf/reg-event-db :port/apply
  (fn [db [_ unit-id port-id]]
    (let [unit (first (filter #(= unit-id (:id %)) (get-in db [:case :units])))
          port (first (filter #(= port-id (:id %)) (:ports unit)))
          symbol (unit-symbol db unit)
          draft (get-in db [:port-drafts unit-id port-id])
          prior (:symbol_binding port)
          chosen (if (contains? draft :binding) (:binding draft) (or (:port_id prior) ""))
          anchor (first (filter #(and (= chosen (:id %)) (= (:direction port) (:direction %)))
                                (get-in symbol [:catalog :port_definitions])))
          stale? (and (not (contains? draft :binding)) prior (not= (:symbol_id prior) (:id symbol)))
          side (if (seq chosen) (:side anchor) (or (:side draft) (:side port) (if (= "in" (:direction port)) "left" "right")))
          raw (str/trim (str (or (:offset draft) (:offset port) "")))
          offset (if (seq chosen) (:offset anchor) (numeric/parseOptionalNumber raw))
          valid? (and port (not stale?) (or (empty? chosen) anchor) (contains? #{"left" "right" "top" "bottom"} side)
                      (or (nil? offset) (and (js/Number.isFinite offset) (<= 0.05 offset 0.95))))
          affected (filter #(affected-route? % unit-id port-id) (get-in db [:case :streams]))]
      (if-not (and (legacy/supportsLegacyModel (clj->js (:case db))) valid?)
        (assoc db :error (if (legacy/supportsLegacyModel (clj->js (:case db)))
                           "图例锚点无效或已失配；请选择当前图例中方向匹配的锚点，或选择不绑定。"
                           "当前编辑不支持此工艺模型版本或连接点；未修改模型。"))
        (-> db
            (update-in [:case :units] #(mapv (fn [u] (if (= unit-id (:id u))
              (update u :ports (fn [ports] (mapv (fn [p] (if (= port-id (:id p))
                (record-port-changes p (cond-> (assoc p :side side)
                  (some? offset) (assoc :offset offset)
                  (nil? offset) (dissoc :offset)
                  (seq chosen) (assoc :symbol_binding {:symbol_id (:id symbol) :port_id chosen})
                  (empty? chosen) (dissoc :symbol_binding)) (get-in db [:remote :reason])) p)) ports))) u)) %))
            (assoc-in [:case :schema_version] "0.2.0")
            (assoc-in [:case :provenance :review_status] "unreviewed")
            (update :routes #(apply dissoc % (map (fn [s] (str "stream:" (:id s))) affected)))
            (cond-> (:pid db) (update-in [:pid :items] #(mapv (fn [item] (if (contains? #{"confirmed" "rejected"} (:status item))
              (assoc item :status "needs-review" :reviewer nil) item)) %)))
            (update-in [:port-drafts unit-id] dissoc port-id)
            (assoc :error nil)
            (update :generation inc))))))

(defn- port-row
  "渲染一个端口的图面锚点、方位和确认按钮。"
  [unit port draft symbol]
  (let [uid (:id unit) pid (:id port) prior (:symbol_binding port)
        chosen (if (contains? draft :binding) (:binding draft) (or (:port_id prior) ""))
        options (filter #(= (:direction port) (:direction %)) (get-in symbol [:catalog :port_definitions]))
        stale? (and prior (not (contains? draft :binding))
                    (or (not= (:symbol_id prior) (:id symbol)) (not-any? #(= (:port_id prior) (:id %)) options)))
        anchor (when-not stale? (first (filter #(= chosen (:id %)) options)))
        side (or (:side anchor) (:side draft) (:side port) (if (= "in" (:direction port)) "left" "right"))]
    [:div.port-editor-row
     [:strong (str pid " · " (if (= "in" (:direction port)) "入口" "出口"))]
     [:label "图例锚点"
      [:select {:value (if stale? "__stale__" chosen) :on-change #(rf/dispatch-sync [:port/draft uid pid :binding (.. % -target -value)])}
       [:option {:value ""} "不绑定（手动方位）"]
       (when stale? [:option {:value "__stale__" :disabled true} "原绑定已失效，请重新选择"])
       (for [anchor options] ^{:key (:id anchor)} [:option {:value (:id anchor)} (str (:id anchor) " · " (:side anchor) " / " (:offset anchor))])]]
     [:label "方位"
      [:select {:value side :disabled (and (seq chosen) (not stale?)) :on-change #(rf/dispatch-sync [:port/draft uid pid :side (.. % -target -value)])}
       [:option {:value "left"} "左"] [:option {:value "right"} "右"]
       [:option {:value "top"} "上"] [:option {:value "bottom"} "下"]]]
     [:label "相对偏移（0.05–0.95，留空为自动）"
      [:input {:type "text" :inputMode "decimal" :disabled (and (seq chosen) (not stale?))
               :value (or (:offset anchor) (:offset draft) (:offset port) "")
               :on-change #(rf/dispatch-sync [:port/draft uid pid :offset (.. % -target -value)])}]]
     [:button {:on-click #(rf/dispatch [:port/apply uid pid])} "确认端口"]]))

(defn panel
  "显示所选设备的可编辑端口。"
  [db]
  (let [selection (:selected-element db)
        unit (first (filter #(= (:id selection) (:id %)) (get-in db [:case :units])))]
    (when (and (= "unit" (:kind selection)) unit)
      [:details.inspector-section.inspector-collapsible
       [:summary "设备端口"]
       [:p.hint "方位和偏移为图面连接位置；确认后相关折线重置，并标记待工程审核。"]
       (for [port (:ports unit)]
         ^{:key (:id port)} [port-row unit port (get-in db [:port-drafts (:id unit) (:id port)]) (unit-symbol db unit)])])))
