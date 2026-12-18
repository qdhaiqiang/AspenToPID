(ns aspen-to-pid.distillation-patterns
  "条款筛选与典型调节关系核对。仅使用已声明的对象和信号。")

(def questions
  [[:inventory "回流罐液位操纵量" {"distillate" "馏出量 · D" "reflux" "回流量 · L"}]
   [:pressureMode "操作压力制度" {"positive" "加压" "normal" "常压" "vacuum" "减压"}]
   [:td24 "热媒温度超过介质 TD24" {"yes" "是" "no" "否"}]
   [:solvent "脱溶剂用途" {"yes" "是" "no" "否"}]
   [:flammable "涉及甲、乙类易燃介质" {"yes" "是" "no" "否"}]
   [:sif "已分配安全仪表功能" {"yes" "是" "no" "否"}]
   [:major "属于重大设计变更" {"yes" "是" "no" "否"}]])

(def clause-details
  {"AQ-PACK" "设计包、物能平衡及文件目录位置"
   "AQ-AIR" "通风与惰性气体作业场所核对依据"
   "AQ-TRIP" "安全目标、停车及联锁审查位置"
   "AQ-GAS" "检测组分、报警和布置依据或排除理由"
   "AQ-FLARE" "排放工况、处置系统与火炬适用性资料"
   "AQ-MON" "温压远传、报警、底温联锁及加压保护核对位置"
   "AQ-HOT" "热稳定性资料及紧急措施索引"
   "AQ-SOL" "独立测温、远传和低液位测量依据"
   "AQ-VAC" "破真空介质及防倒流措施位置"
   "AQ-PID" "安全控制、阀门故障位和非正常操作依据"
   "AQ-SRS" "SIF、SRS 及试验验证资料"
   "AQ-MOC" "变更编号、风险评估及审批记录"})

(defn clause-tasks [profile path pid pid?]
  (let [p (:professional profile) adopted (set (:standards profile))
        tower (:tower path) pressure (:pressureMode p)
        fine (and (adopted "STD-19") (= "fine" (:industry p)))
        safety (adopted "STD-13")
        task (fn [id text unknown]
               [id tower [(select-keys path [:overhead :product :bottom :reflux])
                          (:interlocks pid) (:signals pid)
                          (map #(select-keys % [:id :tag :stream_id :function :symbol_code :specification :equipment_anchor]) (:items pid))
                          (map #(dissoc % :position :tap :valve_offset) (:utilities pid))]
                (str (when unknown "适用条件待确认 · ") text) unknown])]
    (when tower
      (concat
       (when (and safety (= "yes" (:major p)))
         [(task "AQ-MOC" "§9.2.3 · 复核重大变更实施前的风险评估。" false)])
       (when fine
         [(task "AQ-PACK" "§7.1.2 · 核对工艺包目录、物能平衡及自控资料。" false)])
       (when (and fine pid?)
         [(task "AQ-AIR" "§7.2.2.2 · 核查通风及惰性气体作业条件。" false)])
       (when (and safety pid?)
         [(task "AQ-TRIP" "§8.5.6 · 核实联锁及停车系统审查记录。" false)
          (task "AQ-GAS" "§8.5.7 · 核查检测组分、报警及布置的适用性。" false)
          (task "AQ-FLARE" "§8.5.8 · 核查排放工况、泄放去向及火炬条件。" false)])
       (when (and safety pid?)
         (cond-> [(task "AQ-PID" "§8.5.5 · 核对安全控制、故障位和非正常操作。" false)]
           (not= "no" (:sif p)) (conj (task "AQ-SRS" "§8.6.3～4 · 核对 SIF 分配及 SRS。" (nil? (:sif p))))))
       (when (and fine pid?)
         (cond-> [(task "AQ-MON" (str "§7.2.2.3 · 核对温压监控和底温联锁。"
                                      (when (= pressure "positive") "加压工况另查超压泄放和处置。"))
                        (nil? pressure))]
           (not= "no" (:td24 p))
           (conj (task "AQ-HOT" "§7.2.2.4 · 核实热媒温度、TD24 与应急措施。" (nil? (:td24 p))))
           (not= "no" (:solvent p))
           (conj (task "AQ-SOL" "§7.2.2.5 · 脱溶剂测温独立性及低液位覆盖。" (nil? (:solvent p))))
           (and (or (nil? pressure) (= pressure "vacuum")) (not= "no" (:flammable p)))
           (conj (task "AQ-VAC" "§7.2.2.6 · 核对真空工况、介质类别、破真空及防倒流。"
                       (or (nil? pressure) (nil? (:flammable p)))))))))))

(defn- one [xs] (when (= 1 (count xs)) (first xs)))

(defn patterns [model pid path profile]
  (let [tower (:tower path) drum (:drum path)
        items (remove #(= "rejected" (:status %)) (:items pid))
        signals (filter #(= "draft" (:state %)) (:signals pid))
        feed (one (for [s (:streams model) :when (and (= tower (get-in s [:to :unit_id]))
                                                      (not= s (:reflux path)) (not= s (:boilup path)))] (:id s)))
        selected ({"distillate" "TD-D" "reflux" "TD-L"} (get-in profile [:professional :inventory]))
        find-loop
        (fn [id label unit stream]
          (let [source (one (filter #(and (= "instrument" (:kind %))
                                           (if unit
                                             (and (= "LIC" (:symbol_code %)) (= unit (get-in % [:equipment_anchor :unit_id])))
                                             (and (= id "TD-F") (= "FIC" (:symbol_code %)) stream (= stream (:stream_id %))))) items))
                valve (when stream (one (filter #(and (= "valve" (:kind %)) (= stream (:stream_id %))
                                                       (= ({"TD-D" "塔顶产品阀" "TD-L" "回流阀" "TD-F" "进料阀" "TD-B" "塔底产品阀"} id)
                                                          (:function %))) items)))
                src (:id source) dst (:id valve)
                links (filter #(or (= src (:source_id %)) (= dst (:target_id %))) signals)
                pair (and src dst (= 1 (count links)) (= src (:source_id (first links))) (= dst (:target_id (first links))))
                occupied (and (seq links) (not pair))
                status (cond (and (= selected id) occupied) "conflict"
                             pair "pass" (= selected id) "missing" :else "manual")]
            [id status (str label (when (= id selected) " · 已选")
                            (cond pair " · 信号配对一致，测点另核"
                                  occupied " · 存在其他信号占用，复核串级或控制权"
                                  (and src dst) " · 缺少草稿信号" :else " · 需唯一匹配的仪表、物流和调节阀"))
             (vec (distinct (keep identity (concat [unit stream src dst] (map :id links)))))
             (when (and (= selected id) (= "missing" status) src dst (empty? links)
                        (= "proposed" (:status source) (:status valve))
                        (= tower (:tower profile)) (< (count (:signals pid)) 600))
               {:rule id :source_id src :target_id dst})]))]
    (when tower
      [(find-loop "TD-D" "LIC → 馏出阀" drum (get-in path [:distillate :id]))
       (find-loop "TD-L" "LIC → 回流阀" drum (get-in path [:reflux :id]))
       (find-loop "TD-B" "LIC → 塔底产品阀" tower (get-in path [:product :id]))
       (find-loop "TD-F" "FIC → 进料阀" nil feed)])))
