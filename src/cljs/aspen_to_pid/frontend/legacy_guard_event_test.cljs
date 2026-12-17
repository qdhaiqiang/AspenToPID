(ns aspen-to-pid.frontend.legacy-guard-event-test
  "通过真实 re-frame 事件检查旧版编辑不得降级未知模型。"
  (:require [re-frame.core :as rf] [re-frame.db :as rf-db]
            [aspen-to-pid.frontend.state]
            [aspen-to-pid.frontend.pid]
            [aspen-to-pid.frontend.editor]
            [aspen-to-pid.frontend.design-conditions]
            [aspen-to-pid.frontend.port-editor]
            [aspen-to-pid.frontend.provenance]
            [aspen-to-pid.frontend.drawing-rules]
            [aspen-to-pid.frontend.drawing-basis]
            [aspen-to-pid.frontend.change-proposal :as proposal]
            [aspen-to-pid.frontend.session-log :as log]
            [aspen-to-pid.frontend.edit-actions :as actions]
            [aspen-to-pid.frontend.session-ui :as session-ui]
            [aspen-to-pid.frontend.dxf]
            [aspen-to-pid.frontend.remote :as remote]
            [clojure.string :as str]
            ["fs" :as fs]))

(defn- assert! [condition message]
  (when-not condition (throw (js/Error. message))))

(defn- fixture []
  (-> (js/JSON.parse (.readFileSync fs "fixtures/synthetic/fine-methanol-water.json" "utf8"))
      (js->clj :keywordize-keys true)
      (assoc-in [:provenance :origin] "manual")
      (assoc-in [:simulation :run_status] "unknown")
      (update-in [:units 0 :ports] conj {:id "reserve" :direction "in"})))

(defn- state-for [model kind]
  (let [unit? (= kind :unit)]
    {:case model :selected-element {:kind (if unit? "unit" "stream") :id (if unit? "column-01" "feed")}
     :unit-type-draft "pump" :mapping {"pump" "symbol"} :label-draft "合成名称" :tag-draft ""
     :process-draft {:temperature_k "320" :pressure_pa_abs "101325" :mass_flow_kg_h "100"}
     :process-source "合成依据" :from-draft "boundary" :to-draft "column-01/reserve"
     :design-base model :design-unit "column-01" :design-sheet nil
     :design-form {:temperature_k {:value "360" :source_reference "合成依据"}}
     :port-drafts {"column-01" {"feed" {:side "left" :offset "0.6"}}}
     :source-draft {:field :name :origin "manual" :reference "合成依据"}
     :rules-base model :rules-sheet nil :rules-form {:require_equipment_tags true}
     :basis-base model :basis-form {:utilities "合成依据"} :remote {:reason "合成依据"}
     :routes {} :generation 0}))

(defn- label-feedback-text [db] (get-in db [:label-feedback :text]))

(def checks
  [[[:unit-type/apply] :unit :unit-type-message]
   [[:apply-label] :unit label-feedback-text]
   [[:apply-process] :stream :error]
   [[:apply-connection] :stream :error]
   [[:design/apply] :unit :design-message]
   [[:port/apply "column-01" "feed"] :unit :error]
   [[:provenance/apply] :unit :source-message]
   [[:rules/apply] :unit :rules-message]
   [[:basis/apply] :unit :basis-message]])

(defn main []
  (try
    (let [model (js->clj (js/JSON.parse (.readFileSync fs "fixtures/synthetic/methanol-water-30-99-simulation.json" "utf8")) :keywordize-keys true)
          old {:unit_id "column-01" :side "left" :fraction 0.85 :dx -130 :dy 20}
          item {:id "bottom-lic" :equipment_anchor old :note "用户授权的典型连续精馏候选"
                :kind "instrument" :symbol_code "LIC" :stream_id "bottoms" :status "proposed"}
          db {:case (assoc-in model [:drawing_rules :cad_route_streams] ["feed"])
              :pid {:items [item]} :positions {"unit:column-01" {:x 555 :y 123}}
              :routes {"stream:feed" [{:x 40 :y 50}]} :pid_routes {"stream:feed" [{:x 90 :y 90}]}
              :label_offsets {"stream:feed" {:distance 0.25 :offset 30 :badge_distance 0.4}}
              :annotations [{:id "pin" :kind "text" :text "保留"}] :generation 1}]
      (doseq [manual [(assoc-in db [:pid :items 0 :equipment_anchor :dx] -125)
                      (assoc-in db [:pid :items 0 :status] "confirmed")
                      (assoc db :edit_journal [{:changes [{:path ["pid" "items" 0 "equipment_anchor" "side"]}]}])
                      (assoc db :edit_journal [{:event ":journal/checkpoint"}])]]
        (reset! rf-db/app-db manual)
        (rf/dispatch-sync [:reset-layout])
        (assert! (= (assoc manual :generation 2) (dissoc @rf-db/app-db :editor-message))
                 "重排改写了固定点、已审核仪表、手工测点或 CAD 折线")))
    (let [base (fixture)
          bad [(assoc base :schema_version "0.3.0")
               (assoc base :schema_version "0.3.0" :junctions [])
               (assoc base :schema_version "0.2.0" :junctions [])
               (assoc-in base [:streams 0 :to] {:junction_id "j" :port_id "p"})
               (assoc base :schema_version "9.0.0")]]
      (let [state (-> (state-for base :stream)
                      (assoc :drawing_book {:active_id "s1"} :routes {} :editor-server-features {:pid_independent_routes true})
                      (assoc :remote {:drawing-id "drawing-a" :drawing-base 3 :drawing-head 3}))
            context {:model base :sheet "s1" :drawing-id "drawing-a" :version 3}
            vertices [{:x 300.25 :y 200.5} {:x 400.75 :y 250.0}]]
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:pid/move-route context "stream:feed" vertices])
        (assert! (= vertices (get-in @rf-db/app-db [:pid_routes "stream:feed"])) "P&ID 折点未独立保存")
        (assert! (= base (:case @rf-db/app-db)) "P&ID 折点改变工艺模型")
        (doseq [changed [(assoc-in state [:drawing_book :active_id] "s2")
                         (assoc-in state [:remote :drawing-id] "drawing-b")
                         (assoc-in state [:remote :drawing-base] 4)
                         (assoc-in state [:remote :drawing-head] 4)
                         (assoc-in state [:case :title] "另一案例")]]
          (reset! rf-db/app-db changed)
          (rf/dispatch-sync [:pid/move-route context "stream:feed" vertices])
          (assert! (= (:case changed) (:case @rf-db/app-db)) "过期 P&ID 折点事件改变了工艺模型")
          (assert! (= (:routes changed) (:routes @rf-db/app-db)) "过期 P&ID 折点事件改变了路线")
          (when (and (= "s1" (get-in changed [:drawing_book :active_id])) (= "drawing-a" (get-in changed [:remote :drawing-id])))
            (assert! (> (:generation @rf-db/app-db) (:generation changed)) "过期图面没有恢复")))
        (reset! rf-db/app-db (-> state (assoc-in [:remote :drawing-base] nil) (assoc-in [:remote :drawing-head] nil)))
        (rf/dispatch-sync [:pid/move-route (assoc context :version nil) "stream:feed" vertices])
        (assert! (empty? (:routes @rf-db/app-db)) "缺少基线版本仍接受了 P&ID 折点")
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:pid/move-route context "signal:fake" vertices])
        (assert! (empty? (:routes @rf-db/app-db)) "信号线被误当物流修改")
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:pid/move-route context "stream:feed" [{:x js/NaN :y 1}]])
        (assert! (empty? (:routes @rf-db/app-db)) "无效 P&ID 折点被接受")
        (assert! (str/includes? (:editor-message @rf-db/app-db) "无效") "无效 P&ID 折点未提示")
        (let [branch (assoc base :schema_version "0.3.0" :junctions [])
              branch-state (-> state (assoc :case branch :editor-server-features {:formal_branch_model true :pid_independent_routes true}))]
          (reset! rf-db/app-db branch-state)
          (rf/dispatch-sync [:pid/move-route (assoc context :model branch) "stream:feed" vertices])
          (assert! (= vertices (get-in @rf-db/app-db [:pid_routes "stream:feed"])) "支路 P&ID 折点未保存")))
      (let [marked (assoc-in base [:drawing_rules :pid_cad_route_streams] ["feed" "cooled"])
            state (-> (state-for marked :stream)
                      (assoc :drawing_book {:active_id "s1"} :routes {} :editor-server-features {:pid_independent_routes true})
                      (assoc :remote {:drawing-id "drawing-a" :drawing-base 3 :drawing-head 3}))
            context {:model marked :sheet "s1" :drawing-id "drawing-a" :version 3}]
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:pid/move-route context "stream:feed" [{:x 40 :y 50}]])
        (assert! (= ["cooled"] (get-in @rf-db/app-db [:case :drawing_rules :pid_cad_route_streams])) "手工修改后未清除该 CAD 精确路线标记")
        (rf/dispatch-sync [:reset-layout])
        (assert! (= ["cooled"] (get-in @rf-db/app-db [:case :drawing_rules :pid_cad_route_streams])) "重排丢失 CAD 精确路线标记")
        (assert! (= [{:x 40 :y 50}] (get-in @rf-db/app-db [:pid_routes "stream:feed"])) "重排丢失手工折点"))
      (let [original {"stream:feed" [{:x 12 :y 34}] "stream:cooled" [{:x 56 :y 78}]}
            state (-> (state-for base :stream)
                      (assoc :drawing_book {:active_id "s1"} :routes original :editor-server-features {:pid_independent_routes true})
                      (assoc :remote {:drawing-id "drawing-a" :drawing-base 3 :drawing-head 3}))
            context {:model base :sheet "s1" :drawing-id "drawing-a" :version 3}
            vertices [{:x 40 :y 50}]]
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:pid/move-route context "stream:feed" vertices])
        (assert! (= original (:routes @rf-db/app-db)) "P&ID 修改改变了 PFD 路线")
        (assert! (= vertices (get-in @rf-db/app-db [:pid_routes "stream:feed"])) "P&ID 路线未保存")
        (assert! (= (get original "stream:cooled") (get-in @rf-db/app-db [:pid_routes "stream:cooled"])) "旧路线未继承")
        (reset! rf-db/app-db (assoc state :editor-server-features {}))
        (rf/dispatch-sync [:pid/move-route context "stream:feed" vertices])
        (assert! (nil? (:pid_routes @rf-db/app-db)) "旧服务不应接受独立路线"))
      (let [item {:id "candidate-a" :kind "valve" :stream_id "feed" :position nil}
            state (-> (state-for base :stream) (assoc :drawing_book {:active_id "s1"} :positions {} :pid {:items [item]})
                      (assoc :remote {:drawing-id "drawing-a" :drawing-base 3 :drawing-head 3}))
            context {:model base :sheet "s1" :drawing-id "drawing-a" :version 3 :generation 0 :started? true
                     :node-id "unit:column-01" :before nil}
            candidate-context (assoc context :node-id "pid:candidate-a" :before item)]
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:pid/move-base-node context "unit:column-01" 120 130])
        (assert! (= {:x 120 :y 130} (get-in @rf-db/app-db [:positions "unit:column-01"])) "P&ID 设备位置未更新")
        (assert! (= base (:case @rf-db/app-db)) "设备拖动改变了工艺模型")
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:pid/move-base-node (assoc context :node-id "boundary:in:feed") "boundary:in:feed" 40 50])
        (assert! (= {:x 40 :y 50} (get-in @rf-db/app-db [:positions "boundary:in:feed"])) "P&ID 图外连接符未移动")
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:pid/move-base-node (assoc context :node-id "boundary:out:feed") "boundary:out:feed" 40 50])
        (assert! (empty? (:positions @rf-db/app-db)) "不存在的图外连接符被移动")
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:pid/move candidate-context "candidate-a" 220 230])
        (assert! (= {:x 220 :y 230} (get-in @rf-db/app-db [:pid :items 0 :position])) "P&ID 候选位置未更新")
        (doseq [changed [(assoc-in state [:drawing_book :active_id] "s2")
                         (assoc-in state [:remote :drawing-id] "drawing-b")
                         (-> state (assoc-in [:remote :drawing-base] 4) (assoc-in [:remote :drawing-head] 4))
                         (assoc-in state [:remote :drawing-head] 4)
                         (assoc-in state [:case :title] "另一案例")
                         (assoc state :generation 1)]]
          (reset! rf-db/app-db changed)
          (rf/dispatch-sync [:pid/move-base-node context "unit:column-01" 120 130])
          (assert! (= (:positions changed) (:positions @rf-db/app-db)) "迟到设备拖动修改了位置")
          (reset! rf-db/app-db changed)
          (rf/dispatch-sync [:pid/move candidate-context "candidate-a" 220 230])
          (assert! (= (:pid changed) (:pid @rf-db/app-db)) "迟到候选拖动修改了草稿"))
        (doseq [[ctx id x y] [[context "unit:column-01" js/NaN 1]
                              [context "unit:column-01" 1000001 1]
                              [context "unit:missing" 1 1]
                              [(assoc context :started? false) "unit:column-01" 1 1]]]
          (reset! rf-db/app-db state)
          (rf/dispatch-sync [:pid/move-base-node ctx id x y])
          (assert! (empty? (:positions @rf-db/app-db)) "非法设备拖动被接受"))
        (reset! rf-db/app-db (assoc-in state [:positions "unit:column-01"] {:x 1 :y 2}))
        (rf/dispatch-sync [:pid/move-base-node context "unit:column-01" 120 130])
        (assert! (= {:x 1 :y 2} (get-in @rf-db/app-db [:positions "unit:column-01"])) "旧位置覆盖了新位置")
        (reset! rf-db/app-db (assoc-in state [:pid :items 0 :position] {:x 1 :y 2}))
        (rf/dispatch-sync [:pid/move candidate-context "candidate-a" 220 230])
        (assert! (= {:x 1 :y 2} (get-in @rf-db/app-db [:pid :items 0 :position])) "旧候选覆盖了新位置")
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:pid/move candidate-context "candidate-a" js/NaN 2])
        (assert! (nil? (get-in @rf-db/app-db [:pid :items 0 :position])) "非法候选坐标被接受")
        (let [unknown (assoc base :schema_version "9.0.0")
              invalid-state (assoc state :case unknown)
              invalid-context (assoc context :model unknown)
              invalid-candidate (assoc candidate-context :model unknown)]
          (reset! rf-db/app-db invalid-state)
          (rf/dispatch-sync [:pid/move-base-node invalid-context "unit:column-01" 120 130])
          (assert! (empty? (:positions @rf-db/app-db)) "未知模型接受了设备拖动")
          (reset! rf-db/app-db invalid-state)
          (rf/dispatch-sync [:pid/move invalid-candidate "candidate-a" 220 230])
          (assert! (nil? (get-in @rf-db/app-db [:pid :items 0 :position])) "未知模型接受了候选拖动"))
        (let [unsaved (assoc state :remote {:drawing-id nil :drawing-base nil :drawing-head nil})
              unsaved-context (assoc context :drawing-id nil :version nil)]
          (reset! rf-db/app-db unsaved)
          (rf/dispatch-sync [:pid/move-base-node unsaved-context "unit:column-01" 120 130])
          (assert! (= {:x 120 :y 130} (get-in @rf-db/app-db [:positions "unit:column-01"])) "未保存图册无法移动设备"))
        (let [branch (assoc base :schema_version "0.3.0" :junctions [{:id "j1"}])
              branch-state (assoc state :case branch :editor-server-features {:formal_branch_model true})
              branch-context (assoc context :model branch :node-id "junction:j1")]
          (reset! rf-db/app-db branch-state)
          (rf/dispatch-sync [:pid/move-base-node branch-context "junction:j1" 40 50])
          (assert! (= {:x 40 :y 50} (get-in @rf-db/app-db [:positions "junction:j1"])) "支路连接点未移动")))
      (let [state (-> (state-for base :stream) (assoc :drawing_book {:active_id "s1"} :positions {} :bulk-selection #{"column-01" "exchanger-01"})
                      (assoc :remote {:drawing-id "drawing-a" :drawing-base 3 :drawing-head 3}))
            context {:model base :sheet "s1" :drawing-id "drawing-a" :version 3 :generation 0 :started? true
                     :node-id "unit:column-01" :before nil :selection #{"column-01" "exchanger-01"}
                     :before-group {"unit:column-01" nil "unit:exchanger-01" nil}}
            moved {"unit:column-01" {:x 40 :y 50} "unit:exchanger-01" {:x 90 :y 100}}
            single-context (assoc context :selection #{})]
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:move-node single-context "unit:column-01" 40 50])
        (assert! (= {:x 40 :y 50} (get-in @rf-db/app-db [:positions "unit:column-01"])) "PFD 设备拖动未保存")
        (assert! (= base (:case @rf-db/app-db)) "PFD 设备拖动改变了工艺")
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:move-node (assoc context :node-id "boundary:in:feed") "boundary:in:feed" 40 50])
        (assert! (= {:x 40 :y 50} (get-in @rf-db/app-db [:positions "boundary:in:feed"])) "PFD 图外连接符未移动")
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:move-node context "unit:column-01" 40 50])
        (assert! (empty? (:positions @rf-db/app-db)) "多选拖动失败时错误移动了单台设备")
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:move-nodes context moved])
        (assert! (= moved (:positions @rf-db/app-db)) "PFD 多选拖动未保存")
        (doseq [changed [(assoc-in state [:drawing_book :active_id] "s2")
                         (assoc-in state [:remote :drawing-id] "drawing-b")
                         (-> state (assoc-in [:remote :drawing-base] 4) (assoc-in [:remote :drawing-head] 4))
                         (assoc-in state [:remote :drawing-head] 4)
                         (assoc-in state [:case :title] "另一案例") (assoc state :generation 1)]]
          (reset! rf-db/app-db changed)
          (rf/dispatch-sync [:move-node single-context "unit:column-01" 40 50])
          (assert! (= (:positions changed) (:positions @rf-db/app-db)) "迟到 PFD 设备拖动被接受")
          (reset! rf-db/app-db changed)
          (rf/dispatch-sync [:move-nodes context moved])
          (assert! (= (:positions changed) (:positions @rf-db/app-db)) "迟到 PFD 多选拖动被接受"))
        (doseq [[ctx id x y] [[single-context "unit:column-01" js/NaN 1]
                              [single-context "unit:column-01" 1000001 1]
                              [single-context "unit:missing" 1 1]
                              [(assoc single-context :started? false) "unit:column-01" 1 1]]]
          (reset! rf-db/app-db state)
          (rf/dispatch-sync [:move-node ctx id x y])
          (assert! (empty? (:positions @rf-db/app-db)) "无效 PFD 节点拖动被接受"))
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:move-node single-context "unit:column-01" js/NaN 1])
        (assert! (str/includes? (or (:error @rf-db/app-db) "") "未应用") "无效 PFD 拖动未显示错误")
        (rf/dispatch-sync [:move-node (assoc single-context :generation 1) "unit:column-01" 40 50])
        (assert! (nil? (:error @rf-db/app-db)) "成功重试后仍显示旧拖动错误")
        (reset! rf-db/app-db (assoc-in state [:positions "unit:column-01"] {:x 1 :y 2}))
        (rf/dispatch-sync [:move-node single-context "unit:column-01" 40 50])
        (assert! (= {:x 1 :y 2} (get-in @rf-db/app-db [:positions "unit:column-01"])) "PFD 旧坐标覆盖了新位置")
        (reset! rf-db/app-db (assoc state :bulk-selection #{"column-01"}))
        (rf/dispatch-sync [:move-nodes context moved])
        (assert! (empty? (:positions @rf-db/app-db)) "PFD 多选发生变化后仍移动")
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:move-nodes context (assoc-in moved ["unit:exchanger-01" :x] js/NaN)])
        (assert! (empty? (:positions @rf-db/app-db)) "PFD 多选非法坐标被接受")
        (let [unsaved (assoc state :remote {:drawing-id nil :drawing-base nil :drawing-head nil})
              ctx (assoc single-context :drawing-id nil :version nil)]
          (reset! rf-db/app-db unsaved)
          (rf/dispatch-sync [:move-node ctx "unit:column-01" 40 50])
          (assert! (= {:x 40 :y 50} (get-in @rf-db/app-db [:positions "unit:column-01"])) "未保存 PFD 无法移动"))
        (let [branch (assoc base :schema_version "0.3.0" :junctions [{:id "j1"}])
              branch-state (assoc state :case branch :editor-server-features {:formal_branch_model true})
              ctx (assoc single-context :model branch :node-id "junction:j1")]
          (reset! rf-db/app-db branch-state)
          (rf/dispatch-sync [:move-node ctx "junction:j1" 40 50])
          (assert! (= {:x 40 :y 50} (get-in @rf-db/app-db [:positions "junction:j1"])) "PFD 支路连接点未移动")))
      (let [state (-> (state-for base :stream) (assoc :drawing_book {:active_id "s1"} :routes {})
                      (assoc :remote {:drawing-id "drawing-a" :drawing-base 3 :drawing-head 3}))
            context {:model base :sheet "s1" :drawing-id "drawing-a" :version 3 :generation 0 :started? true
                     :node-id "stream:feed" :before nil}
            vertices [{:x 300 :y 200} {:x 400 :y 250}]]
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:move-line context "stream:feed" vertices])
        (assert! (= vertices (get-in @rf-db/app-db [:routes "stream:feed"])) "PFD 物流折点未保存")
        (assert! (= base (:case @rf-db/app-db)) "PFD 物流折点改变工艺模型")
        (reset! rf-db/app-db (assoc-in state [:routes "stream:feed"] vertices))
        (rf/dispatch-sync [:move-line (assoc context :before vertices) "stream:feed" []])
        (assert! (= [] (get-in @rf-db/app-db [:routes "stream:feed"])) "删除最后一个 PFD 折点失败")
        (doseq [changed [(assoc-in state [:drawing_book :active_id] "s2")
                         (assoc-in state [:remote :drawing-id] "drawing-b")
                         (-> state (assoc-in [:remote :drawing-base] 4) (assoc-in [:remote :drawing-head] 4))
                         (assoc-in state [:remote :drawing-head] 4)
                         (assoc-in state [:case :title] "另一案例") (assoc state :generation 1)
                         (assoc-in state [:routes "stream:feed"] [{:x 1 :y 2}])]]
          (reset! rf-db/app-db changed)
          (rf/dispatch-sync [:move-line context "stream:feed" vertices])
          (assert! (= (:routes changed) (:routes @rf-db/app-db)) "迟到 PFD 物流折点覆盖了当前线路"))
        (doseq [[ctx id points] [[context "stream:missing" vertices]
                                 [context "stream:feed" [{:x js/NaN :y 1}]]
                                 [context "stream:feed" [{:x 1000001 :y 1}]]
                                 [(assoc context :started? false) "stream:feed" vertices]]]
          (reset! rf-db/app-db state)
          (rf/dispatch-sync [:move-line ctx id points])
          (assert! (empty? (:routes @rf-db/app-db)) "无效 PFD 折点被接受"))
        (let [unsaved (assoc state :remote {:drawing-id nil :drawing-base nil :drawing-head nil})
              ctx (assoc context :drawing-id nil :version nil)]
          (reset! rf-db/app-db unsaved)
          (rf/dispatch-sync [:move-line ctx "stream:feed" vertices])
          (assert! (= vertices (get-in @rf-db/app-db [:routes "stream:feed"])) "未保存 PFD 无法调整折点")))
      (let [state (-> (state-for base :unit)
                      (assoc :drawing_book {:active_id "s1"} :generation 3
                             :positions {"unit:column-01" {:x 500 :y 600}}
                             :measured-positions {"unit:column-01" {:x 500 :y 600}}
                             :measured-sizes {"unit:column-01" {:width 100 :height 200}}
                             :auto-label-positions {"stream:feed" {:distance 0.6 :offset 30}}
                             :auto-badge-positions {"stream:feed" 0.7} :error nil))
            context {:model base :sheet "s1" :generation 3}
            positions {"unit:column-01" {:x 10 :y 20} "unit:exchanger-01" {:x 100 :y 200}}
            sizes {"unit:column-01" {:width 100 :height 200} "unit:exchanger-01" {:width 80 :height 100}}
            labels {"stream:feed" {:distance 0.4 :offset 20}} badges {"stream:feed" 0.3}]
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:canvas/measured context positions sizes])
        (assert! (= {:x 500 :y 600} (get-in @rf-db/app-db [:measured-positions "unit:column-01"])) "迟到测量覆盖了人工设备位置")
        (assert! (= {:x 100 :y 200} (get-in @rf-db/app-db [:measured-positions "unit:exchanger-01"])) "未变设备测量缺失")
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:canvas/auto-labels context labels badges])
        (assert! (= labels (:auto-label-positions @rf-db/app-db)) "当前图页自动标注未保存")
        (assert! (= badges (:auto-badge-positions @rf-db/app-db)) "当前图页物流编号位置未保存")
        (doseq [changed [(assoc-in state [:drawing_book :active_id] "s2")
                         (assoc state :generation 4)
                         (assoc-in state [:case :title] "另一案例")]]
          (reset! rf-db/app-db changed)
          (rf/dispatch-sync [:canvas/clear-measured context])
          (rf/dispatch-sync [:canvas/measured context positions sizes])
          (rf/dispatch-sync [:canvas/auto-labels context labels badges])
          (rf/dispatch-sync [:canvas-error context "过期画布错误"])
          (assert! (= (select-keys changed [:measured-positions :measured-sizes :auto-label-positions :auto-badge-positions :error])
                      (select-keys @rf-db/app-db [:measured-positions :measured-sizes :auto-label-positions :auto-badge-positions :error]))
                   "旧图页或画布的测量与错误覆盖了当前页面"))
        (reset! rf-db/app-db (assoc state :remote {:drawing-id "first-save" :drawing-base 1 :drawing-head 1}))
        (rf/dispatch-sync [:canvas/auto-labels context labels badges])
        (assert! (= labels (:auto-label-positions @rf-db/app-db)) "首次保存后当前画布的标注结果被错误拒绝"))
      (let [state (assoc (state-for base :unit) :generation 3 :drawing_book nil :measured-positions {"unit:column-01" {:x 4 :y 5}})
            old-context {:model base :sheet nil :generation 3}]
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:book/init])
        (assert! (= 4 (:generation @rf-db/app-db)) "单图创建图册未重建画布")
        (assert! (= "sheet-1" (get-in @rf-db/app-db [:drawing_book :active_id])) "单图创建图册失败")
        (rf/dispatch-sync [:canvas/measured old-context {"unit:column-01" {:x 10 :y 20}} {}])
        (assert! (= {:x 4 :y 5} (get-in @rf-db/app-db [:measured-positions "unit:column-01"])) "旧单图测量覆盖了新图册")
        (rf/dispatch-sync [:canvas/measured {:model base :sheet "sheet-1" :generation 4} {"unit:column-01" {:x 30 :y 40}} {}])
        (assert! (= {:x 30 :y 40} (get-in @rf-db/app-db [:measured-positions "unit:column-01"])) "新图册测量未生效"))
      (doseq [model bad [event kind message-key] checks]
        (reset! rf-db/app-db (state-for model kind))
        (rf/dispatch-sync event)
        (assert! (= model (:case @rf-db/app-db)) (str event " 修改了不支持的模型"))
        (assert! (= (select-keys (state-for model kind) [:routes :process-source :basis-form :rules-form :design-form :port-drafts])
                    (select-keys @rf-db/app-db [:routes :process-source :basis-form :rules-form :design-form :port-drafts]))
                 (str event " 修改了其他草稿数据"))
        (assert! (str/includes? (or (message-key @rf-db/app-db) "") "不支持此工艺模型版本")
                 (str event " 未显示版本提示")))
      (doseq [[event kind message-key] checks]
        (reset! rf-db/app-db (state-for base kind))
        (rf/dispatch-sync event)
        (assert! (= "0.2.0" (get-in @rf-db/app-db [:case :schema_version])) (str event " 未应用旧版正例：" (message-key @rf-db/app-db)))
        (assert! (not= base (:case @rf-db/app-db)) (str event " 未改变旧版正例")))
      (let [before [{:x 10 :y 20} {:x 50 :y 60}] after [{:x 30 :y 30} {:x 70 :y 70}]
            drawing (assoc (state-for base :unit) :annotations [{:id "mark-1" :kind "polyline" :points before}])]
        (reset! rf-db/app-db drawing)
        (rf/dispatch-sync [:editor/move-annotation "mark-1" before after])
        (assert! (= after (get-in @rf-db/app-db [:annotations 0 :points])) "线条移动未保存坐标")
        (assert! (= base (:case @rf-db/app-db)) "线条移动改变了工艺模型")
        (rf/dispatch-sync [:editor/move-annotation "mark-1" before [{:x 1 :y 1} {:x 2 :y 2}]])
        (assert! (= after (get-in @rf-db/app-db [:annotations 0 :points])) "过期拖动覆盖了线条")
        (rf/dispatch-sync [:editor/move-annotation "mark-1" after [{:x 1 :y 1} {:x 1000001 :y 2}]])
        (assert! (= after (get-in @rf-db/app-db [:annotations 0 :points])) "超出范围的坐标被接受"))
      (let [drawing (assoc (state-for base :unit) :annotations [] :editor-text-draft "合成文字"
                           :editor-server-features {:standalone_text true})]
        (reset! rf-db/app-db (assoc drawing :editor-server-features {}))
        (rf/dispatch-sync [:editor/start-text])
        (assert! (nil? (:draw-mode @rf-db/app-db)) "旧服务错误允许放置文字")
        (rf/dispatch-sync [:editor/add-text {:x 20 :y 30}])
        (assert! (empty? (:annotations @rf-db/app-db)) "旧服务错误接受文字")
        (reset! rf-db/app-db drawing)
        (rf/dispatch-sync [:editor/start-text])
        (assert! (= "text" (:draw-mode @rf-db/app-db)) "文字放置模式未开启")
        (rf/dispatch-sync [:editor/add-text {:x 20 :y 30}])
        (let [item (first (:annotations @rf-db/app-db)) id (:id item)]
          (assert! (= "text" (:kind item)) "未添加文字")
          (assert! (= base (:case @rf-db/app-db)) "添加文字改变工艺数据")
          (rf/dispatch-sync [:editor/move-text id {:x 20 :y 30} {:x 40 :y 50}])
          (assert! (= {:x 40 :y 50} (get-in @rf-db/app-db [:annotations 0 :position])) "文字坐标未更新")
          (rf/dispatch-sync [:editor/move-text id {:x 20 :y 30} {:x 60 :y 70}])
          (assert! (= {:x 40 :y 50} (get-in @rf-db/app-db [:annotations 0 :position])) "过期文字移动被接受")))
      (let [state (assoc (state-for base :unit) :rules-base base :rules-sheet nil
                         :rules-form {:require_equipment_design_conditions true} :editor-server-features {})]
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:rules/apply])
        (assert! (= base (:case @rf-db/app-db)) "旧服务被错误允许启用设备设计条件规则")
        (reset! rf-db/app-db (assoc state :editor-server-features {:equipment_design_rule true}))
        (rf/dispatch-sync [:rules/apply])
        (assert! (true? (get-in @rf-db/app-db [:case :drawing_rules :require_equipment_design_conditions])) "新服务未应用设备设计条件规则")
        (assert! (= (get-in base [:units]) (get-in @rf-db/app-db [:case :units])) "规则应用不得补造设备设计条件"))
      (let [requests (atom []) effects (atom [])
            positions {"unit:column-01" {:x 10 :y 20}}
            labels (into {} (map (fn [stream] [(str "stream:" (:id stream)) {:distance 0.5 :offset 0}]) (:streams base)))
            proposal-state (fn [model]
                             (assoc (state-for model :unit) :proposal-text "把设备 column-01 名称改为 合成塔"
                                    :ai-config {:enabled true} :label_offsets labels :measured-positions positions
                                    :positions positions :proposal {:operation "move" :kind "unit" :id "column-01"
                                    :sheet-id nil :case-snapshot model :before {:x 10 :y 20} :after {:x 30 :y 20}}))]
        (rf/reg-fx :http #(swap! requests conj %))
        (rf/reg-fx :dispatch #(swap! effects conj %))
        (rf/reg-fx :dispatch-n #(swap! effects into %))
        (let [state (assoc (proposal-state base) :remote {:drawing-id "drawing-a" :drawing-base 2 :drawing-head 3 :drawing-name "测试图"})]
          (reset! requests []) (reset! rf-db/app-db state)
          (rf/dispatch-sync [:remote/save-drawing])
          (assert! (empty? @requests) "历史版本仍向服务端发送保存请求")
          (assert! (str/includes? (get-in @rf-db/app-db [:remote :drawing-message]) "历史版本") "历史保存缺少只读提示")
          (reset! requests []) (reset! rf-db/app-db (assoc-in state [:remote :drawing-head] 2))
          (rf/dispatch-sync [:remote/save-drawing])
          (assert! (= 1 (count @requests)) "最新版本保存被错误阻止")
          (reset! requests []) (reset! rf-db/app-db (assoc state :remote {:drawing-name "新图"}))
          (rf/dispatch-sync [:remote/save-drawing])
          (assert! (= 1 (count @requests)) "未保存图纸首次保存被错误阻止")
          (reset! requests []))
        (let [features {:ai_edit_runs_v1 true :ai_edit_access "manager" :ai_edit_online true}
              db (assoc (state-for base :unit) :editor-server-features features :ai-config {:enabled true})
              edit "E-104 上增加仪表"
              route #(proposal/command-event % edit)]
          (assert! (= [:edit-actions/start :pi] (route db)) "授权环境应直接生成改图任务")
          (assert! (= [:edit-actions/start :pi] (route (assoc-in db [:editor-server-features :ai_edit_access] "member"))) "成员改图入口失效")
          (doseq [flags [{:ai_edit_access "visitor"} {:ai_edit_online false} {:ai_edit_access nil}]]
            (assert! (= [:edit-actions/start :local] (route (update db :editor-server-features merge flags))) "不可用时应在本地解析"))
          (assert! (= [:proposal/generate-pid "生成P&ID"] (proposal/command-event db "生成P&ID")) "生成图页指令路由错误")
          (assert! (= [:edit-actions/start :pi] (proposal/command-event (assoc db :edit-actions {:questions [{:index 0}]}) "查看参考图")) "追问应继续已有任务")
          (assert! (= [:proposal/reference "整理出图要求"] (proposal/command-event db "整理出图要求")) "资料问题被误识别为改图")
          (reset! requests [])
          (reset! rf-db/app-db (assoc db :session {:id "test-session"} :proposal-text "查看参考图的要求"))
          (proposal/send-command!)
          (assert! (= false (get-in (first @requests) [:body :include_images])) "普通问题不应发送原图")
          (reset! requests []))
        (let [command "整理本会话的出图要求"]
          (reset! rf-db/app-db (assoc (state-for base :unit) :proposal-text "生成P&ID"))
          (rf/dispatch-sync [:proposal/text command])
          (proposal/send-command!)
          (proposal/send-command!)
          (assert! (= [command] (mapv :text (filter #(= "user" (:role %)) (:proposal-history @rf-db/app-db))))
                   "立即提交应发送最新输入一次")
          (assert! (= "" (:proposal-text @rf-db/app-db)) "提交后输入框应清空"))
        (let [rows [{:op "instrument" :key 0 :tag "TI-1117" :description "温度指示" :location "E-104 本体"}
                    {:op "bind" :key 0 :anchor {:unit_id "cooler"}}
                    {:op "instrument" :key 10 :tag "PI-1118" :description "压力指示" :location "E-104 本体"}
                    {:op "bind" :key 10 :anchor {:unit_id "cooler"}}]
              display (actions/preview-rows rows)
              text (actions/preview-text rows)]
          (assert! (= [0 10] (mapv :key display)) "温度和压力应各自保留可移除的组")
          (assert! (= [(rows 1) (rows 3)] (mapv :measurement display)) "每块表必须显示自己的绑定")
          (assert! (and (str/includes? text "2 块仪表") (str/includes? text "TI-1117") (str/includes? text "PI-1118"))
                   "历史摘要应保留仪表数量和位号")
          (assert! (= (subvec rows 0 1) (actions/preview-rows (subvec rows 0 1))) "不得隐藏不完整的修改项"))
        (let [start (assoc (proposal-state base) :proposal nil :proposal-history [] :proposal-text "把设备 column-01 向右移动 50")
              controls (fn [db]
                         (let [[_ [history _ buttons]] (proposal/panel db)]
                           (assert! (= session-ui/history history) "预览必须放在会话记录内")
                           buttons))]
          (reset! rf-db/app-db start)
          (rf/dispatch-sync [:proposal/prepare])
          (let [ready @rf-db/app-db
                reply (peek (:proposal-history ready))]
            (assert! (and (= "assistant" (:role reply)) (= (:id reply) (:proposal-reply-id ready))
                          (some? (controls ready))) "提案未关联助手回复")
            (assert! (nil? (:proposal-reply-id (log/submit ready "下一条"))) "新消息复用了上一条提案的操作")
            (rf/dispatch-sync [:proposal/discard])
            (assert! (and (nil? (controls @rf-db/app-db))
                          (= reply (second (:proposal-history @rf-db/app-db)))) "放弃后应保留回复并移除操作")))
        (let [invalid-text "把设备 column-01 向右移动"
              selected-text "把选中的设备向右移动 50"]
          (reset! rf-db/app-db (assoc (proposal-state base) :proposal nil :proposal-text invalid-text))
          (rf/dispatch-sync [:proposal/prepare])
          (assert! (= "" (:proposal-text @rf-db/app-db)) "已发送的本地指令仍在输入框")
          (assert! (= [invalid-text] (mapv :text (filter #(= "user" (:role %)) (:proposal-history @rf-db/app-db))))
                   "无法解析的原指令应在历史消息中保留一次")
          (assert! (nil? (:proposal @rf-db/app-db)) "无法解析的本地指令生成了提案")
          (reset! requests [])
          (reset! rf-db/app-db (assoc (proposal-state base) :proposal nil :proposal-text selected-text :selected-element nil))
          (rf/dispatch-sync [:proposal/ai-start])
          (assert! (= "" (:proposal-text @rf-db/app-db)) "已记录的模型校验错误回填了输入框")
          (assert! (empty? @requests) "对象未选中仍发送模型请求"))
        (let [text "把设备 column-01 向右移动 50"
              initial (-> (proposal-state base)
                          (assoc :proposal nil :proposal-text text :drawing_book {:active_id "s1"})
                          (assoc-in [:remote :drawing-id] "drawing-a"))
              start! (fn [] (reset! requests []) (reset! rf-db/app-db initial)
                       (rf/dispatch-sync [:proposal/ai-start])
                       (assert! (= 1 (count @requests)) "模型失败测试未发送请求")
                       (assert! (= "" (:proposal-text @rf-db/app-db)) "发送后输入框未清空")
                       (:failure (first @requests)))
              error {:error {:message "合成连接失败"}}]
          (let [failure (start!)]
            (rf/dispatch-sync (conj failure error))
            (assert! (= "" (:proposal-text @rf-db/app-db)) "模型失败后回填了旧指令")
            (assert! (= text (:text (first (:proposal-history @rf-db/app-db)))) "模型失败后原消息无法复用")
            (assert! (false? (:proposal-busy? @rf-db/app-db)) "失败后仍处于忙碌状态")
            (assert! (= base (:case @rf-db/app-db)) "模型失败修改了工艺模型"))
          (doseq [[path value] [[[:proposal-text] "新指令"] [[:drawing_book :active_id] "s2"]
                                [[:remote :drawing-id] "drawing-b"] [[:case :title] "已修改"]]]
            (let [failure (start!)]
              (swap! rf-db/app-db assoc-in path value)
              (rf/dispatch-sync (conj failure error))
              (assert! (= value (get-in @rf-db/app-db path)) "迟到错误覆盖了用户后续更改")
              (when (not= path [:proposal-text])
                (assert! (= "" (:proposal-text @rf-db/app-db)) "不同上下文恢复了旧指令"))))
          (let [failure (start!)]
            (swap! rf-db/app-db assoc :proposal-request-id "new-request")
            (rf/dispatch-sync (conj failure error))
            (assert! (:proposal-busy? @rf-db/app-db) "旧请求失败解除了新请求的忙碌状态")
            (assert! (= "" (:proposal-text @rf-db/app-db)) "旧请求失败覆盖了新请求输入"))
          (reset! requests []))
        (reset! rf-db/app-db (proposal-state base))
        (rf/dispatch-sync [:proposal/config-loaded {:enabled true :host "localhost"}])
        (assert! (and (false? (get-in @rf-db/app-db [:ai-config :enabled])) (true? (get-in @rf-db/app-db [:ai-config :outdated]))) "旧服务未被阻止")
        (rf/dispatch-sync [:proposal/ai-start])
        (assert! (empty? @requests) "旧服务错误接收了模型请求")
        (rf/dispatch-sync [:proposal/config-loaded {:enabled true :host "localhost" :proposal_validation_version 3}])
        (assert! (true? (get-in @rf-db/app-db [:ai-config :enabled])) "支持的服务未启用")
        (doseq [model bad event [[:proposal/prepare] [:proposal/ai-start] [:proposal/apply]]]
          (reset! rf-db/app-db (proposal-state model))
          (rf/dispatch-sync event)
          (assert! (= model (:case @rf-db/app-db)) (str event " 修改了不支持的模型"))
          (assert! (= positions (:positions @rf-db/app-db)) (str event " 修改了图面位置"))
          (assert! (str/includes? (or (:proposal-message @rf-db/app-db) "") "不支持此工艺模型版本")
                   (str event " 未显示版本提示")))
        (assert! (empty? @requests) "不支持的模型被发送到外部服务")
        (assert! (empty? @effects) "不支持的提案发送了编辑事件")
        (reset! rf-db/app-db (proposal-state base))
        (rf/dispatch-sync [:proposal/prepare])
        (assert! (= "column-01" (get-in @rf-db/app-db [:proposal :id])) "旧版本地提案失败")
        (reset! rf-db/app-db (proposal-state base))
        (rf/dispatch-sync [:proposal/ai-start])
        (assert! (= 1 (count @requests)) "旧版模型提案未发出请求")
        (let [selected-state (assoc (proposal-state base) :proposal nil :proposal-text "把选中的设备向右移动 50")]
          (reset! rf-db/app-db selected-state)
          (rf/dispatch-sync [:proposal/prepare])
          (assert! (= {:kind "unit" :id "column-01"} (get-in @rf-db/app-db [:proposal :selection-snapshot])) "选中对象未绑定到本地提案")
          (swap! rf-db/app-db assoc :selected-element {:kind "stream" :id "feed"})
          (rf/dispatch-sync [:proposal/apply])
          (assert! (= positions (:positions @rf-db/app-db)) "切换选中对象后错误应用了旧提案")
          (assert! (str/includes? (or (:proposal-message @rf-db/app-db) "") "已变化") "选中对象变化未提示")
          (reset! rf-db/app-db selected-state)
          (rf/dispatch-sync [:proposal/prepare])
          (swap! rf-db/app-db assoc :bulk-selection #{"column-01" "exchanger-01"})
          (rf/dispatch-sync [:proposal/apply])
          (assert! (= positions (:positions @rf-db/app-db)) "出现多选后错误应用了单设备提案")
          (reset! rf-db/app-db selected-state)
          (rf/dispatch-sync [:proposal/prepare])
          (rf/dispatch-sync [:proposal/apply])
          (assert! (= {:x 60 :y 20} (get-in @rf-db/app-db [:positions "unit:column-01"])) "选中设备提案未应用")
          (reset! requests [])
          (reset! rf-db/app-db selected-state)
          (rf/dispatch-sync [:proposal/ai-start])
          (let [request (last @requests)]
            (assert! (= "把设备 column-01向右移动 50" (get-in request [:body :text])) "模型请求没有绑定选中设备")
            (swap! rf-db/app-db assoc :selected-element {:kind "stream" :id "feed"})
            (rf/dispatch-sync (conj (:success request) {:proposal {:operation "move" :kind "unit" :id "column-01" :dx 50 :dy 0}}))
            (assert! (nil? (:proposal @rf-db/app-db)) "切换选择后的模型响应错误生成提案"))
          (reset! requests [])
          (reset! rf-db/app-db selected-state)
          (rf/dispatch-sync [:proposal/ai-start])
          (let [request (last @requests)]
            (rf/dispatch-sync (conj (:success request) {:proposal {:operation "move" :kind "unit" :id "exchanger-01" :dx 50 :dy 0}}))
            (assert! (nil? (:proposal @rf-db/app-db)) "模型提案指向其他对象时未拒绝"))
          (reset! requests [])
          (reset! rf-db/app-db (assoc selected-state :selected-element nil))
          (rf/dispatch-sync [:proposal/ai-start])
          (assert! (empty? @requests) "没有选中对象时仍向模型发送指令")
          (reset! rf-db/app-db (assoc selected-state :bulk-selection #{"column-01" "exchanger-01"}))
          (rf/dispatch-sync [:proposal/ai-start])
          (assert! (empty? @requests) "选中多个设备时仍向模型发送单设备指令"))
        (let [bulk-pos {"unit:column-01" {:x 10 :y 20} "unit:exchanger-01" {:x 80 :y 50}}
              bulk-sizes {"unit:column-01" {:width 20 :height 20} "unit:exchanger-01" {:width 20 :height 20}}
              bulk-state (assoc (proposal-state base) :proposal nil :proposal-text "把选中的设备左对齐"
                                :bulk-selection #{"column-01" "exchanger-01"} :positions bulk-pos
                                :measured-positions bulk-pos :measured-sizes bulk-sizes)]
          (reset! rf-db/app-db bulk-state)
          (rf/dispatch-sync [:proposal/prepare])
          (assert! (= "arrange" (get-in @rf-db/app-db [:proposal :operation])) "多设备排列提案未生成")
          (swap! rf-db/app-db assoc-in [:measured-positions "unit:exchanger-01" :x] 81)
          (rf/dispatch-sync [:proposal/apply])
          (assert! (= bulk-pos (:positions @rf-db/app-db)) "位置改变后错误应用了排列提案")
          (reset! rf-db/app-db bulk-state)
          (rf/dispatch-sync [:proposal/prepare])
          (swap! rf-db/app-db assoc-in [:proposal :after :unit:exchanger-01 :x] 999)
          (rf/dispatch-sync [:proposal/apply])
          (assert! (= bulk-pos (:positions @rf-db/app-db)) "错误的排列坐标被应用")
          (reset! rf-db/app-db bulk-state)
          (rf/dispatch-sync [:proposal/prepare])
          (rf/dispatch-sync [:proposal/apply])
          (assert! (= {:x 10 :y 50} (get-in @rf-db/app-db [:positions "unit:exchanger-01"])) "排列提案未应用")
          (assert! (= base (:case @rf-db/app-db)) "排列改变了工艺模型")
          (reset! requests [])
          (reset! rf-db/app-db bulk-state)
          (rf/dispatch-sync [:proposal/ai-start])
          (assert! (empty? @requests) "多设备排列错误发送给不支持的模型入口")
          (assert! (str/includes? (or (:text (last (:proposal-history @rf-db/app-db))) "") "请先选中") "多设备排列未提示需要选择设备")
          (reset! rf-db/app-db bulk-state)
          (rf/dispatch-sync [:proposal/ai-bulk-start])
          (assert! (empty? @requests) "旧服务错误接收了多设备模型提案")
          (let [new-state (assoc bulk-state :editor-server-features {:bulk_ai_proposal true})
                expected {:operation "arrange" :arrangement "align-left" :ids ["column-01" "exchanger-01"]}]
            (reset! rf-db/app-db new-state)
            (rf/dispatch-sync [:proposal/ai-bulk-start])
            (let [request (last @requests)]
              (rf/dispatch-sync (conj (:failure request) {:error {:message "合成故障"}}))
              (assert! (= "" (:proposal-text @rf-db/app-db)) "多设备模型失败后回填了旧指令"))
            (reset! rf-db/app-db new-state)
            (rf/dispatch-sync [:proposal/ai-bulk-start])
            (let [request (last @requests)]
              (assert! (= #{:text :selected_ids} (set (keys (:body request)))) "多设备请求暴露了图面或工艺数据")
              (rf/dispatch-sync (conj (:success request) {:proposal (assoc expected :arrangement "align-top")}))
              (assert! (nil? (:proposal @rf-db/app-db)) "错误排列的模型结果被接受"))
            (reset! rf-db/app-db new-state)
            (rf/dispatch-sync [:proposal/ai-bulk-start])
            (let [request (last @requests)]
              (swap! rf-db/app-db assoc :bulk-selection #{"column-01"})
              (rf/dispatch-sync (conj (:success request) {:proposal expected}))
              (assert! (nil? (:proposal @rf-db/app-db)) "选区变化后的模型结果被接受"))
            (reset! rf-db/app-db new-state)
            (rf/dispatch-sync [:proposal/ai-bulk-start])
            (let [request (last @requests)]
              (rf/dispatch-sync (conj (:success request) {:proposal expected}))
              (assert! (= "arrange" (get-in @rf-db/app-db [:proposal :operation])) "有效的多设备模型结果未形成预览")
              (rf/dispatch-sync [:proposal/apply])
              (assert! (= {:x 10 :y 50} (get-in @rf-db/app-db [:positions "unit:exchanger-01"])) "多设备模型提案未应用"))))
        (let [positions {"unit:column-01" {:x 10 :y 20} "unit:exchanger-01" {:x 80 :y 50}}
              sizes {"unit:column-01" {:width 20 :height 20} "unit:exchanger-01" {:width 20 :height 20}}
              state (assoc (proposal-state base) :proposal nil :proposal-text "把选中的设备整体向右移动 50"
                           :bulk-selection #{"column-01" "exchanger-01"} :positions positions
                           :measured-positions positions :measured-sizes sizes)]
          (reset! rf-db/app-db state)
          (rf/dispatch-sync [:proposal/prepare])
          (assert! (= "translate-right-50" (get-in @rf-db/app-db [:proposal :arrangement])) "多设备平移未生成预览")
          (swap! rf-db/app-db assoc :bulk-selection #{"column-01"})
          (rf/dispatch-sync [:proposal/apply])
          (assert! (= positions (:positions @rf-db/app-db)) "选区变化后应用了多设备平移")
          (reset! requests [])
          (reset! rf-db/app-db (assoc state :editor-server-features {:bulk_ai_proposal true}))
          (rf/dispatch-sync [:proposal/ai-bulk-start])
          (assert! (empty? @requests) "旧服务错误接收多设备平移")
          (reset! rf-db/app-db (assoc state :editor-server-features {:bulk_ai_proposal true :bulk_translate_ai true}))
          (rf/dispatch-sync [:proposal/ai-bulk-start])
          (let [request (last @requests)]
            (assert! (= #{:text :selected_ids} (set (keys (:body request)))) "平移请求包含额外数据")
            (rf/dispatch-sync (conj (:success request) {:proposal {:operation "arrange" :arrangement "translate-left-50" :ids ["column-01" "exchanger-01"]}}))
            (assert! (nil? (:proposal @rf-db/app-db)) "错误方向的模型结果被接受"))
          (reset! rf-db/app-db (assoc state :editor-server-features {:bulk_ai_proposal true :bulk_translate_ai true}))
          (rf/dispatch-sync [:proposal/ai-bulk-start])
          (let [request (last @requests)]
            (rf/dispatch-sync (conj (:success request) {:proposal {:operation "arrange" :arrangement "translate-right-50" :ids ["column-01" "exchanger-01"]}}))
            (rf/dispatch-sync [:proposal/apply])
            (assert! (= {:x 60 :y 20} (get-in @rf-db/app-db [:positions "unit:column-01"])) "第一台设备平移错误")
            (assert! (= {:x 130 :y 50} (get-in @rf-db/app-db [:positions "unit:exchanger-01"])) "第二台设备平移错误")
            (assert! (= base (:case @rf-db/app-db)) "多设备平移改变了工艺模型")))
        (let [boundary-state (assoc (proposal-state base) :proposal nil :selected-element {:kind "stream" :id "feed"}
                                    :proposal-text "把选中的物流的输入边界向右移动 50"
                                    :measured-positions {"boundary:in:feed" {:x 10 :y 20}}
                                    :positions {"boundary:in:feed" {:x 10 :y 20}})]
          (reset! rf-db/app-db boundary-state)
          (rf/dispatch-sync [:proposal/prepare])
          (assert! (= "move-boundary" (get-in @rf-db/app-db [:proposal :operation])) "边界提案未生成")
          (swap! rf-db/app-db assoc-in [:measured-positions "boundary:in:feed"] {:x 11 :y 20})
          (rf/dispatch-sync [:proposal/apply])
          (assert! (= {:x 10 :y 20} (get-in @rf-db/app-db [:positions "boundary:in:feed"])) "过期边界提案被应用")
          (reset! rf-db/app-db boundary-state)
          (rf/dispatch-sync [:proposal/prepare])
          (rf/dispatch-sync [:proposal/apply])
          (assert! (= {:x 60 :y 20} (get-in @rf-db/app-db [:positions "boundary:in:feed"])) "边界提案未应用")
          (assert! (= base (:case @rf-db/app-db)) "边界移动改变了工艺模型")
          (reset! requests [])
          (reset! rf-db/app-db boundary-state)
          (rf/dispatch-sync [:proposal/ai-start])
          (let [request (last @requests)]
            (rf/dispatch-sync (conj (:success request) {:proposal {:operation "move-boundary" :kind "stream" :id "feed" :side "in" :dx 50 :dy 0}}))
            (assert! (= {:x 60 :y 20} (get-in @rf-db/app-db [:proposal :after])) "模型边界提案未绑定位置")
            (rf/dispatch-sync [:proposal/apply])
            (assert! (= {:x 60 :y 20} (get-in @rf-db/app-db [:positions "boundary:in:feed"])) "模型边界提案未应用"))
          (reset! requests [])
          (reset! rf-db/app-db boundary-state)
          (rf/dispatch-sync [:proposal/ai-start])
          (let [request (last @requests)]
            (swap! rf-db/app-db assoc-in [:measured-positions "boundary:in:feed"] {:x 11 :y 20})
            (rf/dispatch-sync (conj (:success request) {:proposal {:operation "move-boundary" :kind "stream" :id "feed" :side "in" :dx 50 :dy 0}}))
            (assert! (nil? (:proposal @rf-db/app-db)) "边界位置变化后的模型结果被接受"))
          (reset! requests []))
        (reset! rf-db/app-db (proposal-state base))
        (rf/dispatch-sync [:proposal/apply])
        (assert! (= {:x 30 :y 20} (get-in @rf-db/app-db [:positions "unit:column-01"])) "旧版位置提案未应用")
        (reset! rf-db/app-db (assoc-in (proposal-state base) [:measured-positions "unit:column-01"] {:x 11 :y 20}))
        (rf/dispatch-sync [:proposal/apply])
        (assert! (= base (:case @rf-db/app-db)) "过期提案改变了模型")
        (assert! (= positions (:positions @rf-db/app-db)) "过期提案改变了位置")
        (assert! (str/includes? (or (:proposal-message @rf-db/app-db) "") "已变化") "过期提案没有提示")
        (reset! rf-db/app-db (assoc (proposal-state base) :proposal nil))
        (rf/dispatch-sync [:proposal/apply])
        (assert! (= base (:case @rf-db/app-db)) "空提案改变了模型")
        (assert! (= positions (:positions @rf-db/app-db)) "空提案改变了位置")
        (let [note {:id "text-1" :kind "text" :position {:x 10 :y 20} :text "原文字"}
              selected {:kind "annotation" :id "text-1"}
              state (assoc (proposal-state base) :proposal nil :proposal-text "请把选中的文字往右移 50"
                           :selected-element selected :annotations [note]
                           :editor-server-features {:standalone_text true :annotation_ai_proposal true})
              response {:proposal {:operation "move-text" :kind "annotation" :id "text-1" :dx 50 :dy 0}}]
          (reset! requests []) (reset! rf-db/app-db state)
          (rf/dispatch-sync [:proposal/ai-start])
          (let [request (last @requests)]
            (assert! (= "/api/ai/annotation-proposal" (:url request)) "图面模型请求路由错误")
            (assert! (= {:id "text-1" :kind "text"} (get-in request [:body :annotation])) "图面模型请求包含不必要的对象数据")
            (assert! (not (contains? (:body request) :case)) "图面模型请求不应发送工艺模型")
            (rf/dispatch-sync (conj (:success request) response))
            (assert! (= {:x 60 :y 20} (get-in @rf-db/app-db [:proposal :after])) "模型文字提案未生成"))
          (reset! requests []) (reset! rf-db/app-db state)
          (rf/dispatch-sync [:proposal/ai-start])
          (let [request (last @requests)]
            (rf/dispatch-sync (conj (:success request) (assoc-in response [:proposal :dx] 999)))
            (assert! (nil? (:proposal @rf-db/app-db)) "错误位移的模型结果被接受"))
          (reset! requests []) (reset! rf-db/app-db state)
          (rf/dispatch-sync [:proposal/ai-start])
          (let [request (last @requests)]
            (swap! rf-db/app-db assoc-in [:annotations 0 :text] "已变化")
            (rf/dispatch-sync (conj (:success request) response))
            (assert! (nil? (:proposal @rf-db/app-db)) "对象变化后的模型结果被接受"))
          (reset! requests []) (reset! rf-db/app-db state)
          (rf/dispatch-sync [:proposal/ai-start])
          (let [request (last @requests)]
            (swap! rf-db/app-db assoc :selected-element {:kind "stream" :id "feed"})
            (rf/dispatch-sync (conj (:success request) response))
            (assert! (nil? (:proposal @rf-db/app-db)) "切换选择后的模型结果被接受"))
          (reset! requests []) (reset! rf-db/app-db (assoc state :editor-server-features {:standalone_text true}))
          (rf/dispatch-sync [:proposal/ai-start])
          (assert! (empty? @requests) "旧服务不应接收图面模型请求"))
        (let [mark {:id "mark" :kind "polyline" :points [{:x 1 :y 2} {:x 3 :y 4}]}
              text-item {:id "text-1" :kind "text" :position {:x 1 :y 2} :text "原文字"}
              base-plan {:case-snapshot base :sheet-id nil}
              proposals [[{:operation "draw" :kind "annotation" :after [{:x 1 :y 2} {:x 3 :y 4}]} :editor/add-annotation]
                         [{:operation "add" :kind "unit" :id "u" :edit {:action "add-unit" :id "u"}} :editor/apply]
                         [{:operation "delete" :kind "annotation" :id "mark" :before mark :edit {:action "delete-annotation" :id "mark"}} :editor/apply]
                         [{:operation "move-annotation" :kind "annotation" :id "mark" :before mark :after [{:x 2 :y 2} {:x 4 :y 4}]} :editor/move-annotation]
                         [{:operation "move-text" :kind "annotation" :id "text-1" :before text-item :after {:x 11 :y 2}} :editor/move-text]
                         [{:operation "edit-text" :kind "annotation" :id "text-1" :before text-item :after "新文字"} :editor/set-text]
                         [{:operation "set-tag" :kind "unit" :id "column-01" :after "T-998"} :apply-label]
                         [{:operation "set-condition" :kind "stream" :id "feed" :field "temperature_k" :after 298.15} :apply-process]
                         [{:operation "reconnect" :kind "stream" :id "feed" :after {:from nil :to {:unit_id "column-01" :port_id "reserve"}}} :apply-connection]
                         [{:operation "rename" :kind "unit" :id "column-01" :before "旧名" :after "新名"} :apply-label]]]
          (doseq [[plan last-event] proposals]
            (reset! effects [])
            (reset! rf-db/app-db (assoc (proposal-state base) :annotations [mark text-item] :editor-server-features {:standalone_text true} :proposal (merge base-plan plan)))
            (rf/dispatch-sync [:proposal/apply])
            (assert! (= last-event (first (last @effects))) (str (:operation plan) " 未发送正确编辑事件"))
            (assert! (= base (:case @rf-db/app-db)) (str (:operation plan) " 事件提前改变了模型")))
          (assert! (str/includes? (or (:proposal-message @rf-db/app-db) "") "变更已应用") "重命名反馈不正确")
          (doseq [[plan _] proposals]
            (reset! effects [])
            (let [candidate (merge base-plan plan)
                  state (assoc (proposal-state base) :annotations [mark text-item]
                               :editor-server-features {:standalone_text true} :proposal candidate
                               :remote {:drawing-id "drawing-history" :drawing-base 2 :drawing-head 3})]
              (reset! rf-db/app-db state)
              (rf/dispatch-sync [:proposal/apply])
              (assert! (empty? @effects) (str (:operation plan) " 在历史版本仍发送编辑事件"))
              (assert! (= candidate (:proposal @rf-db/app-db)) "历史版本不应丢失提案")
              (assert! (= base (:case @rf-db/app-db)) "历史提案改动了工艺模型")
              (assert! (str/includes? (or (:proposal-message @rf-db/app-db) "") "历史版本") "历史提案缺少只读提示")))
          (reset! effects [])
          (reset! rf-db/app-db (assoc (proposal-state base) :annotations [(assoc mark :points [{:x 20 :y 2} {:x 30 :y 4}])]
                                      :proposal (merge base-plan {:operation "delete" :kind "annotation" :id "mark" :before mark})))
          (rf/dispatch-sync [:proposal/apply])
          (assert! (empty? @effects) "过期线条删除提案仍发送编辑事件")
          (assert! (str/includes? (or (:proposal-message @rf-db/app-db) "") "已变化") "过期线条提案没有提示")
          (reset! effects [])
          (reset! rf-db/app-db (assoc (proposal-state base) :annotations [(assoc mark :note "修改")]
                                      :proposal (merge base-plan {:operation "move-annotation" :kind "annotation" :id "mark"
                                                                  :before mark :after [{:x 2 :y 2} {:x 4 :y 4}]})))
          (rf/dispatch-sync [:proposal/apply])
          (assert! (empty? @effects) "过期线条移动提案仍发送编辑事件")
          (reset! effects [])
          (reset! rf-db/app-db (assoc (proposal-state base) :annotations [(assoc text-item :text "已变化")]
                                      :editor-server-features {:standalone_text true}
                                      :proposal (merge base-plan {:operation "edit-text" :kind "annotation" :id "text-1"
                                                                  :before text-item :after "新文字"})))
          (rf/dispatch-sync [:proposal/apply])
          (assert! (empty? @effects) "过期文字提案仍发送编辑事件")
          (reset! effects [])
          (reset! rf-db/app-db (assoc (proposal-state base) :annotations [text-item] :editor-server-features {}
                                      :proposal (merge base-plan {:operation "move-text" :kind "annotation" :id "text-1"
                                                                  :before text-item :after {:x 11 :y 2}})))
          (rf/dispatch-sync [:proposal/apply])
          (assert! (empty? @effects) "旧服务错误允许文字移动提案"))
        (reset! rf-db/app-db (assoc (proposal-state base) :proposal {:operation "label-offset" :kind "stream" :id "feed"
                                      :case-snapshot base :sheet-id nil :before {:distance 0.5 :offset 0}
                                      :after {:distance 0.5 :offset 30}}))
        (rf/dispatch-sync [:proposal/apply])
        (assert! (= 30 (get-in @rf-db/app-db [:label_offsets "stream:feed" :offset])) "标注偏移提案未应用")
        (let [route-state (assoc (proposal-state base) :proposal nil :proposal-text "把物流 feed 的折点设为 300,400；500,400")
              expected [{:x 300 :y 400} {:x 500 :y 400}]]
          (reset! rf-db/app-db route-state)
          (rf/dispatch-sync [:proposal/prepare])
          (assert! (= "route-vertices" (get-in @rf-db/app-db [:proposal :operation])) "折点提案未生成")
          (assert! (empty? (:routes @rf-db/app-db)) "确认前错误修改了折点")
          (rf/dispatch-sync [:proposal/apply])
          (assert! (= expected (get-in @rf-db/app-db [:routes "stream:feed"])) "折点提案未应用")
          (assert! (= base (:case @rf-db/app-db)) "折点提案改变了工艺模型")
          (reset! rf-db/app-db route-state)
          (rf/dispatch-sync [:proposal/prepare])
          (swap! rf-db/app-db assoc-in [:routes "stream:feed"] [{:x 10 :y 20}])
          (rf/dispatch-sync [:proposal/apply])
          (assert! (= [{:x 10 :y 20}] (get-in @rf-db/app-db [:routes "stream:feed"])) "过期折点提案覆盖了新路线")
          (assert! (str/includes? (or (:proposal-message @rf-db/app-db) "") "已变化") "过期折点提案没有提示")
          (reset! rf-db/app-db route-state)
          (rf/dispatch-sync [:proposal/prepare])
          (swap! rf-db/app-db assoc-in [:measured-positions "unit:column-01"] {:x 20 :y 20})
          (rf/dispatch-sync [:proposal/apply])
          (assert! (empty? (:routes @rf-db/app-db)) "位置过期的折点提案仍被应用"))
        (let [text "把物流 feed 的折点设为 300,400；500,400"
              response {:proposal {:operation "route-vertices" :kind "stream" :id "feed" :after [{:x 300 :y 400} {:x 500 :y 400}]}}
              pending (assoc (proposal-state base) :proposal nil :proposal-request-text text :proposal-busy? true)
              result-event [:proposal/ai-result base text nil positions labels nil {} response]]
          (reset! rf-db/app-db pending)
          (rf/dispatch-sync result-event)
          (assert! (= "route-vertices" (get-in @rf-db/app-db [:proposal :operation])) "模型折点提案未生成")
          (assert! (empty? (:routes @rf-db/app-db)) "模型提案确认前修改了路线")
          (rf/dispatch-sync [:proposal/apply])
          (assert! (= [{:x 300 :y 400} {:x 500 :y 400}] (get-in @rf-db/app-db [:routes "stream:feed"])) "模型折点提案未应用")
          (assert! (= base (:case @rf-db/app-db)) "模型折点提案改变了工艺模型")
          (reset! rf-db/app-db (assoc-in pending [:routes "stream:feed"] [{:x 1 :y 2}]))
          (rf/dispatch-sync result-event)
          (assert! (nil? (:proposal @rf-db/app-db)) "请求期间路线改变仍接受模型提案")
          (assert! (= [{:x 1 :y 2}] (get-in @rf-db/app-db [:routes "stream:feed"])) "模型提案覆盖了请求期间的路线")
          (reset! rf-db/app-db (assoc-in pending [:measured-positions "unit:column-01"] {:x 11 :y 20}))
          (rf/dispatch-sync result-event)
          (assert! (nil? (:proposal @rf-db/app-db)) "请求期间画布位置改变仍接受模型提案")
          (reset! rf-db/app-db pending)
          (rf/dispatch-sync (assoc result-event 8 {:proposal (assoc (:proposal response) :after [])}))
          (assert! (nil? (:proposal @rf-db/app-db)) "空折点模型提案被错误接受")
          (assert! (empty? (:routes @rf-db/app-db)) "空折点模型提案修改了路线"))
        (let [prior [{:x 10 :y 20}] other [{:x 50 :y 60}]
              route-state (assoc (proposal-state base) :proposal nil :proposal-text "把物流 feed 的路线恢复为自动走线"
                                 :routes {"stream:feed" prior "stream:cooled" other})]
          (reset! rf-db/app-db route-state)
          (rf/dispatch-sync [:reset-stream-route "feed"])
          (assert! (not (contains? (:routes @rf-db/app-db) "stream:feed")) "未恢复选中物流的自动走线")
          (assert! (= other (get-in @rf-db/app-db [:routes "stream:cooled"])) "重置修改了其他物流")
          (assert! (= base (:case @rf-db/app-db)) "重置折点改变工艺模型")
          (let [branch (assoc base :schema_version "0.3.0" :junctions [])
                unsupported (assoc route-state :case branch :editor-server-features {})
                supported (assoc-in unsupported [:editor-server-features :formal_branch_model] true)]
            (reset! rf-db/app-db unsupported)
            (rf/dispatch-sync [:reset-stream-route "feed"])
            (assert! (= prior (get-in @rf-db/app-db [:routes "stream:feed"])) "旧服务错误重置支路图纸")
            (reset! rf-db/app-db supported)
            (rf/dispatch-sync [:reset-stream-route "feed"])
            (assert! (not (contains? (:routes @rf-db/app-db) "stream:feed")) "支路图纸未恢复自动走线")
            (assert! (= other (get-in @rf-db/app-db [:routes "stream:cooled"])) "支路重置修改其他线路")
            (assert! (= branch (:case @rf-db/app-db)) "支路重置改变工艺模型"))
          (let [branch (assoc base :schema_version "0.3.0" :junctions [{:id "J1" :name "分流点" :ports [{:id "in" :direction "in"}]}])
                junction-state (assoc (proposal-state branch) :proposal nil :proposal-text "把选中的连接点向右移动 50"
                                      :selected-element {:kind "junction" :id "J1"}
                                      :editor-server-features {:formal_branch_model true}
                                      :measured-positions {"junction:J1" {:x 100 :y 200}}
                                      :positions {"junction:J1" {:x 100 :y 200}})]
            (reset! rf-db/app-db junction-state)
            (rf/dispatch-sync [:proposal/prepare])
            (assert! (= "move-junction" (get-in @rf-db/app-db [:proposal :operation])) "连接点提案未生成")
            (swap! rf-db/app-db assoc-in [:measured-positions "junction:J1"] {:x 101 :y 200})
            (rf/dispatch-sync [:proposal/apply])
            (assert! (= {:x 100 :y 200} (get-in @rf-db/app-db [:positions "junction:J1"])) "过期连接点提案被应用")
            (reset! rf-db/app-db junction-state)
            (rf/dispatch-sync [:proposal/prepare])
            (swap! rf-db/app-db assoc :selected-element {:kind "stream" :id "feed"})
            (rf/dispatch-sync [:proposal/apply])
            (assert! (= {:x 100 :y 200} (get-in @rf-db/app-db [:positions "junction:J1"])) "选择变化后连接点提案被应用")
            (reset! rf-db/app-db junction-state)
            (rf/dispatch-sync [:proposal/prepare])
            (rf/dispatch-sync [:proposal/apply])
            (assert! (= {:x 150 :y 200} (get-in @rf-db/app-db [:positions "junction:J1"])) "连接点位置未更新")
            (assert! (= branch (:case @rf-db/app-db)) "连接点移动改变工艺连接")
            (let [model-state (assoc-in junction-state [:editor-server-features :branch_ai_proposal] true)
                  response {:proposal {:operation "move-junction" :kind "junction" :id "J1" :dx 50 :dy 0}}]
              (reset! rf-db/app-db model-state)
              (rf/dispatch-sync [:proposal/ai-start])
              (let [request (last @requests)]
                (assert! (= "把连接点 J1向右移动 50" (get-in request [:body :text])) "选中连接点没有作为明确目标发送")
                (swap! rf-db/app-db assoc-in [:measured-positions "junction:J1"] {:x 101 :y 200})
                (rf/dispatch-sync (conj (:success request) response))
                (assert! (nil? (:proposal @rf-db/app-db)) "位置变化后的模型提案被接受"))
              (reset! rf-db/app-db model-state)
              (rf/dispatch-sync [:proposal/ai-start])
              (rf/dispatch-sync (conj (:success (last @requests)) response))
              (assert! (= "move-junction" (get-in @rf-db/app-db [:proposal :operation])) "模型连接点提案未生成")
              (rf/dispatch-sync [:proposal/apply])
              (assert! (= {:x 150 :y 200} (get-in @rf-db/app-db [:positions "junction:J1"])) "模型连接点提案未应用")
              (assert! (= branch (:case @rf-db/app-db)) "模型提案改变工艺模型")))
          (reset! rf-db/app-db (assoc route-state :case (first bad)))
          (rf/dispatch-sync [:reset-stream-route "feed"])
          (assert! (= prior (get-in @rf-db/app-db [:routes "stream:feed"])) "不支持的模型被重置折点")
          (reset! rf-db/app-db route-state)
          (rf/dispatch-sync [:proposal/prepare])
          (assert! (= "route-reset" (get-in @rf-db/app-db [:proposal :operation])) "重置折点提案未生成")
          (rf/dispatch-sync [:proposal/apply])
          (assert! (not (contains? (:routes @rf-db/app-db) "stream:feed")) "重置折点提案未应用")
          (assert! (= other (get-in @rf-db/app-db [:routes "stream:cooled"])) "重置提案修改了其他物流")
          (reset! rf-db/app-db route-state)
          (rf/dispatch-sync [:proposal/prepare])
          (swap! rf-db/app-db assoc-in [:routes "stream:feed"] [{:x 11 :y 20}])
          (rf/dispatch-sync [:proposal/apply])
          (assert! (= [{:x 11 :y 20}] (get-in @rf-db/app-db [:routes "stream:feed"])) "过期重置提案覆盖了新路线")
          (let [text "把物流 feed 的路线恢复为自动走线"
                response {:proposal {:operation "route-reset" :kind "stream" :id "feed" :after nil}}
                pending (assoc route-state :proposal-request-text text :proposal-busy? true)
                result-event [:proposal/ai-result base text nil positions labels nil (:routes route-state) response]]
            (reset! rf-db/app-db pending)
            (rf/dispatch-sync result-event)
            (assert! (= "route-reset" (get-in @rf-db/app-db [:proposal :operation])) "模型重置提案未生成")
            (rf/dispatch-sync [:proposal/apply])
            (assert! (not (contains? (:routes @rf-db/app-db) "stream:feed")) "模型重置提案未应用")
            (assert! (= other (get-in @rf-db/app-db [:routes "stream:cooled"])) "模型重置提案修改了其他物流")))
        (let [branch (assoc base :schema_version "0.3.0" :junctions [])
              state (-> (proposal-state branch)
                        (assoc :proposal nil :proposal-text "把设备 column-01 名称改为 合成塔"
                               :editor-server-features {:formal_branch_model true :branch_ai_label true :branch_field_edits true})
                        (assoc :remote {:drawing-id "drawing-a" :drawing-base 1 :drawing-head 1}))
              state (assoc-in state [:remote :drawing-saved] (remote/drawing-snapshot state))]
          (rf/reg-fx :workspace/activate #(swap! effects conj [:workspace/activate %]))
          (reset! rf-db/app-db (assoc-in state [:editor-server-features :branch_ai_label] false))
          (rf/dispatch-sync [:proposal/prepare])
          (assert! (nil? (:proposal @rf-db/app-db)) "旧服务错误允许支路名称提案")
          (reset! rf-db/app-db state)
          (rf/dispatch-sync [:proposal/prepare])
          (let [plan (:proposal @rf-db/app-db)]
            (assert! (= "合成塔" (:after plan)) "支路名称提案未生成")
            (reset! effects [])
            (rf/dispatch-sync [:proposal/apply])
            (assert! (= branch (:case @rf-db/app-db)) "确认提案时直接改写工艺")
            (assert! (some #(= :branch/start-from-proposal (first %)) @effects) "支路名称提案未进入受控流程")
            (reset! effects [])
            (swap! rf-db/app-db assoc-in [:branch-ui :candidate] branch)
            (rf/dispatch-sync [:branch/start-from-proposal plan])
            (assert! (= branch (get-in @rf-db/app-db [:branch-ui :candidate])) "现有支路预览被覆盖")
            (assert! (str/includes? (:proposal-message @rf-db/app-db) "已有支路预览") "未提示已有预览")
            (assert! (empty? @effects) "已有支路预览仍触发替换")
            (reset! rf-db/app-db (assoc state :proposal plan))
            (swap! rf-db/app-db assoc-in [:remote :drawing-saved :case :title] "已变化")
            (rf/dispatch-sync [:branch/start-from-proposal plan])
            (assert! (str/includes? (:proposal-message @rf-db/app-db) "先保存") "未保存图纸错误进入预览")
            (reset! rf-db/app-db (assoc state :proposal plan))
            (reset! effects []) (reset! requests [])
            (rf/dispatch-sync [:branch/start-from-proposal plan])
            (assert! (nil? (:proposal @rf-db/app-db)) "成功进入支路流程后仍保留旧提案")
            (assert! (some #(= [:workspace/activate :basis] %) @effects) "未打开绘图依据")
            (let [start (first (filter #(= :branch/start (first %)) @effects))]
              (assert! (= "change-object-label" (get-in start [1 :action])) "未转成显式名称操作")
              (rf/dispatch-sync start)
              (let [request (last @requests)]
                (assert! (= "/api/pfd/branch-candidate-check" (:url request)) "未检查支路候选")
                (rf/dispatch-sync (conj (:success request) {:candidate_contract_ok true}))
                (assert! (= "合成塔" (get-in @rf-db/app-db [:branch-ui :staged 0 :value])) "名称未放入待核对清单")
                (assert! (= branch (:case @rf-db/app-db)) "支路待核对流程改变正式图纸")))))
        (let [branch (-> base (assoc :schema_version "0.3.0" :junctions []) (assoc-in [:streams 0 :tag] "S-101"))
              state (-> (proposal-state branch)
                        (assoc :proposal nil :proposal-text "把物流 feed 位号改为 M-333"
                               :editor-server-features {:formal_branch_model true :branch_ai_label true :branch_ai_tag true :branch_field_edits true})
                        (assoc :remote {:drawing-id "drawing-a" :drawing-base 1 :drawing-head 1}))
              state (assoc-in state [:remote :drawing-saved] (remote/drawing-snapshot state))]
          (reset! rf-db/app-db (assoc-in state [:editor-server-features :branch_ai_tag] false))
          (rf/dispatch-sync [:proposal/prepare])
          (assert! (nil? (:proposal @rf-db/app-db)) "旧服务错误允许支路位号提案")
          (reset! rf-db/app-db state)
          (rf/dispatch-sync [:proposal/prepare])
          (let [plan (:proposal @rf-db/app-db)]
            (assert! (= "set-tag" (:operation plan)) "支路位号提案未生成")
            (reset! effects [])
            (rf/dispatch-sync [:branch/start-from-proposal plan])
            (let [start (first (filter #(= :branch/start (first %)) @effects))]
              (assert! (= "tag" (get-in start [1 :field])) "位号提案字段不正确")
              (assert! (= "M-333" (get-in start [1 :value])) "位号提案值不正确")
              (assert! (= branch (:case @rf-db/app-db)) "位号提案直接修改工艺")))
          (reset! rf-db/app-db (assoc state :proposal-text "把物流 feed 位号改为 待定"))
          (rf/dispatch-sync [:proposal/prepare])
          (let [plan (:proposal @rf-db/app-db)]
            (assert! (= "set-tag" (:operation plan)) "清除位号提案未生成")
            (assert! (nil? (:after plan)) "清除位号提案不是待定")
            (reset! effects []) (rf/dispatch-sync [:branch/start-from-proposal plan])
            (let [start (first (filter #(= :branch/start (first %)) @effects))]
              (assert! (= "tag" (get-in start [1 :field])) "清除位号字段不正确")
              (assert! (nil? (get-in start [1 :value])) "清除位号被改成其他值"))))
        (let [context {:drawing_id "drawing-a" :version 1}
              state (-> (state-for base :unit)
                        (assoc :dxf {:context context :encoded "synthetic" :report {:file_sha256 "sha"}
                                     :decisions {} :reviewer "tester"})
                        (update :remote merge {:drawing-id "drawing-a" :drawing-base 1 :drawing-head 1}))
              state (assoc-in state [:remote :drawing-saved] (remote/drawing-snapshot state))]
          (reset! requests [])
          (reset! effects [])
          (reset! rf-db/app-db state)
          (rf/dispatch-sync [:dxf/apply])
          (assert! (get-in @rf-db/app-db [:remote :drawing-busy?]) "DXF 回传期间未锁定图纸操作")
          (assert! (= 1 (count @requests)) "DXF 正例未发送请求")
          (rf/dispatch-sync [:dxf/apply-failed context {:http-status 422 :error {:message "synthetic failure"}}])
          (assert! (not (get-in @rf-db/app-db [:remote :drawing-busy?])) "DXF 失败后未解除锁定")
          (assert! (= "synthetic failure" (get-in @rf-db/app-db [:dxf :message])) "DXF 失败未显示原因")
          (reset! effects [])
          (reset! rf-db/app-db (assoc-in state [:remote :drawing-busy?] true))
          (rf/dispatch-sync [:dxf/apply-failed context {:error {:message "connection lost"}}])
          (assert! (str/includes? (get-in @rf-db/app-db [:dxf :message]) "结果不确定") "断线未说明保存状态未知")
          (assert! (nil? (get-in @rf-db/app-db [:dxf :report])) "断线后仍能使用旧报告提交")
          (assert! (some #(= :remote/drawing-history (first %)) @effects) "断线后未刷新版本历史")
          (reset! rf-db/app-db (assoc-in state [:remote :drawing-busy?] true))
          (rf/dispatch-sync [:dxf/apply-failed context {:http-status 500 :error {:message "server error"}}])
          (assert! (str/includes? (get-in @rf-db/app-db [:dxf :message]) "结果不确定") "服务端异常未说明保存状态未知")
          (assert! (nil? (get-in @rf-db/app-db [:dxf :report])) "服务端异常后仍能使用旧报告提交")
          (reset! requests [])
          (reset! rf-db/app-db (assoc-in state [:remote :drawing-busy?] true))
          (rf/dispatch-sync [:dxf/apply])
          (assert! (empty? @requests) "图纸正忙时 DXF 仍提交")
          (reset! rf-db/app-db (assoc state :input-loading? true))
          (rf/dispatch-sync [:dxf/apply])
          (assert! (empty? @requests) "流程加载期间 DXF 仍提交")
          (reset! effects [])
          (reset! rf-db/app-db (assoc-in state [:remote :drawing-id] "drawing-b"))
          (rf/dispatch-sync [:dxf/applied context (remote/drawing-snapshot state) {:id "drawing-a"}])
          (assert! (= "drawing-b" (get-in @rf-db/app-db [:remote :drawing-id])) "过期 DXF 结果改变了当前图纸")
          (assert! (not-any? #(= :remote/drawing-opened (first %)) @effects) "过期 DXF 结果打开了旧图纸")
          (assert! (some #(= :remote/load-drawings (first %)) @effects) "过期 DXF 结果未刷新图纸列表")))
      (let [state (assoc (state-for base :unit) :remote {:drawing-id "drawing-a" :drawing-base 1 :drawing-head 1 :drawing-busy? true})]
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:remote/drawing-history])
        (let [first-token (get-in @rf-db/app-db [:remote :drawing-history-token])]
          (rf/dispatch-sync [:remote/drawing-history])
          (let [second-token (get-in @rf-db/app-db [:remote :drawing-history-token])]
            (assert! (not= first-token second-token) "版本历史请求标识未更新")
            (rf/dispatch-sync [:remote/drawing-history-loaded "drawing-a" second-token {:items [{:version 2} {:version 1}]}])
            (rf/dispatch-sync [:remote/drawing-history-loaded "drawing-a" first-token {:items [{:version 1}]}])
            (assert! (= 2 (get-in @rf-db/app-db [:remote :drawing-head])) "旧历史结果覆盖了新版本")
            (rf/dispatch-sync [:remote/drawing-history-failed "drawing-a" first-token {:error {:message "old"}}])
            (assert! (get-in @rf-db/app-db [:remote :drawing-busy?]) "旧历史错误解除保存锁")
            (rf/dispatch-sync [:remote/drawing-history-failed "drawing-a" second-token {:error {:message "history failure"}}])
            (assert! (get-in @rf-db/app-db [:remote :drawing-busy?]) "历史错误解除保存锁")
            (assert! (= "history failure" (get-in @rf-db/app-db [:remote :drawing-history-error])) "历史错误未独立显示")
            (assert! (= 2 (get-in @rf-db/app-db [:remote :drawing-head])) "历史错误修改了上次结果"))))
      (let [state (assoc (state-for base :unit) :load-token 7 :input-loading? true :selected "old-case"
                         :remote {:drawing-id "drawing-a" :drawing-busy? true})]
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:input-loaded 7 (assoc base :case_id "different-case") false nil nil "different-case"])
        (assert! (= base (:case @rf-db/app-db)) "图纸操作期间迟到的输入覆盖了画布")
        (assert! (= "drawing-a" (get-in @rf-db/app-db [:remote :drawing-id])) "迟到输入替换了保存上下文")
        (assert! (= "old-case" (:selected @rf-db/app-db)) "迟到输入错误改变了案例选择")
        (assert! (not (:input-loading? @rf-db/app-db)) "拒绝输入后仍显示加载中")
        (assert! (str/includes? (:error @rf-db/app-db) "加载结果未应用") "拒绝输入未显示原因"))
      (let [model (-> base (update-in [:units 0 :ports] conj {:id "reserve-out" :direction "out"})
                      (assoc-in [:streams 0 :boundary] {:side "from" :material "原料" :location "旧上游" :area "ISBL"}))
            state (assoc (state-for model :stream) :from-draft "column-01/reserve-out" :to-draft "column-01/feed"
                         :boundary-draft {:material "原料" :location "新上游" :area "ISBL"})]
        (reset! rf-db/app-db state)
        (rf/dispatch-sync [:apply-connection])
        (assert! (= model (:case @rf-db/app-db)) "有图外描述时连接原界外端不应自动移动描述")
        (assert! (str/includes? (:error @rf-db/app-db) "先清空图外描述") "图外重连未提示清空描述")
        (rf/dispatch-sync [:boundary/apply])
        (assert! (= model (:case @rf-db/app-db)) "旧服务不应支持编辑图外描述")
        (reset! rf-db/app-db (assoc state :editor-server-features {:boundary_description true}))
        (rf/dispatch-sync [:boundary/apply])
        (assert! (= "新上游" (get-in @rf-db/app-db [:case :streams 0 :boundary :location])) "图外描述未更新")
        (assert! (= "from" (get-in @rf-db/app-db [:case :streams 0 :boundary :side])) "图外方向丢失")
        (assert! (str/includes? (get-in @rf-db/app-db [:case :streams 0 :field_provenance :boundary :original_json]) "旧上游") "图外描述原值未保留"))
      (let [items [{:id "i" :kind "instrument" :status "proposed"}
                   {:id "v" :kind "valve" :status "proposed"}]
            utility {:id "cw" :unit_id "exchanger-01" :direction "supply"
                     :tap {:side "right" :fraction 0.75}}]
        (reset! rf-db/app-db {:case base :pid {:schema_version "0.4.0" :items items :signals [] :lines [] :utilities [utility]}
                              :remote {} :pid-ui {:signal-form {:source "i" :target "v" :basis "待工程核对"}}})
        (rf/dispatch-sync [:pid/add-signal "test-signal"])
        (assert! (= "0.4.0" (get-in @rf-db/app-db [:pid :schema_version])) "新增信号时不得降级公用工程")
        (assert! (= 1 (count (get-in @rf-db/app-db [:pid :signals]))) "信号未生成")
        (rf/dispatch-sync [:pid/utility-tap "cw" :side "left"])
        (assert! (= "left" (get-in @rf-db/app-db [:pid :utilities 0 :tap :side])) "公用工程接管修改未应用")
        (rf/dispatch-sync [:pid/utility-tap "cw" :fraction 2])
        (assert! (= 0.75 (get-in @rf-db/app-db [:pid :utilities 0 :tap :fraction])) "非法接管比例不应应用"))
      (println "PASS: legacy edit and proposal guards; DXF, drawing history and input concurrency guards"))
    (catch :default error
      (.error js/console (or (.-stack error) (.-message error)))
      (set! (.-exitCode js/process) 1))))
