(ns aspen-to-pid.sheet-review
  "逐页冻结条款、参考图与可验证的结构事实。"
  (:require [aspen-to-pid.professional-review :as pro]
            [clojure.string :as str]))

(defn- matrix [catalog analysis]
  (let [selected (set (get-in analysis [:profile :standards]))
        checks (group-by :id (:checks analysis))
        tasks (group-by :rule (get-in analysis [:professional :tasks]))]
    (mapv
     (fn [{:keys [id url active original type]}]
       (let [parent (if (str/starts-with? id "STD-") id (if (str/starts-with? (or (:source original) (:source active) "") "AQ 3062") "STD-19" "STD-13"))
             check (first (checks id))
             state (cond (not (selected parent)) "未采用"
                         (= "rejected" (:status active)) "依据已退回"
                         (not check) (if (= id parent) "仅索引" "本页未触发")
                         (= "blocker" (:severity check)) "阻断"
                         (seq (tasks id)) (if (every? #(and (= "verified" (:state %)) (not (:gap %))) (tasks id))
                                            "已登记待审" "资料待核")
                         (= "pass" (:status check)) "初筛通过"
                         :else "人工核对")]
         {:id id :parent parent :source (or (:source original) (:source active)) :title (:title active) :url url
          :revision (:revision active) :state state :note (:message check) :objects (:objects check)}))
     (filter #(or (str/starts-with? (:id %) "STD-") (= "clause" (:type %))) catalog))))

(defn- facts [model analysis]
  (let [units (:units model)
        towers (filter #(= "distillation-column" (:type %)) units)
        tower (get-in analysis [:professional :tower])
        path (pro/paths model tower)
        pump (get-in path [:draw :to :unit_id])
        ports (into {} (map (juxt :id identity) (:ports (first (filter #(= tower (:id %)) towers)))))
        incoming (filter #(and tower (= tower (get-in % [:to :unit_id]))
                               (let [p (ports (get-in % [:to :port_id]))]
                                 (or (= "feed-in" (:process_role p)) (and (nil? (:process_role p)) (= "feed" (:id p)))))) (:streams model))
        exits (filter #(and tower (= tower (get-in % [:from :unit_id])) (= "vapor" (:phase (ports (get-in % [:from :port_id]))))) (:streams model))
        pump? (and pump (some #(and (= pump (:id %)) (= "pump" (:type %))) units))]
    {:towers (mapv :id towers) :tower tower :feeds (mapv :id incoming)
     :vapor_outlets (mapv :id exits)
     :head (when (and (:condenser path) (:drum path) (:reflux path) pump?)
             [tower (:condenser path) (:drum path) pump tower])
     :base (when (:reboiler path) [tower (:reboiler path) tower])
     :draw (some-> path :distillate :id)}))

(defn- comparison [f id]
  (let [{:keys [head base feeds towers draw]} f
        feed (str "可辨进料物流 " (count feeds) " 条，需另查备用进料口。")
        loop-note (if head (str "泵回流闭路 " (str/join " → " head)) "未辨明完整的带泵回流闭路。")]
    (case id
      "AT-HEAD" loop-note
      "AT-BASE" (if base (str/join " → " base) "再沸返塔未辨明。")
      "AT-PUMP" (if draw (str "罐侧产品物流 " draw "，与泵后分流不同。") "须核查泵出口支路。")
      "AT-FEED" feed
      ("AT-HEAT" "CASE-AH") (str "本页 " (count towers) " 座精馏塔。"
                                  (if (< (count towers) 2) "单页不足以证明跨塔热集成。" "逐塔核实能量耦合。"))
      "CASE-EC" (str "目标塔显式气相出口 " (count (:vapor_outlets f)) " 条，分支和并联换热须另核。")
      ("CASE-CQ-M" "CASE-CQ-E") (str loop-note " " feed (when draw " 产品从罐侧引出，核对与参考泵后分流的差异。"))
      nil)))

(defn assessment [catalog model analysis kind]
  (let [f (facts model analysis)]
    {:matrix (matrix catalog analysis) :facts f
     :references
     (vec (for [{:keys [id type active url route original]} catalog
                :when (and (#{"case" "atlas"} type) (not= "rejected" (:status active)))]
            {:id id :type type :revision (:revision active) :title (:title active) :source (or (:source original) (:source active))
             :status (:status active) :url url :route route :note (if (= "pid" kind) (:pid active) (:pfd active))
             :comparison (comparison f id)}))}))
