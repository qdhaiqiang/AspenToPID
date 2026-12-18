(ns aspen-to-pid.knowledge-trace
  "以图页实际对象计算知识引用。模板匹配不等于工艺事实或选型通过。"
  (:require [clojure.string :as str]))

(def project-flags
  [[:require_equipment_tags "设备必须填写位号" "核对设备清单和位号唯一性"]
   [:require_stream_tags "物流必须填写位号" "核对物流表和跨页标识，区分物流号与管线号"]
   [:require_port_sides "端口必须明确方位及偏移" "图面锚点不能替代实际接管方位与标高"]
   [:require_connected_ports "所有端口必须明确连接" "核实预留口及边界，不能为消除报错补造物流"]
   [:require_stream_conditions "物流必须填写温度、绝压、流量和组成" "保留单位和字段来源，未知值不得用零补齐"]
   [:require_verified_balance "要求可检查质量平衡（仅完整合成案例支持）" "支路、真实模拟及数据不完整时不得声称物料衡算已通过"]
   [:require_equipment_design_conditions "所有设备须填写设计温度、设计绝压及依据" "操作工况不等于设计条件，复核设备数据表和来源"]])

(defn- val-of [obj k] (get obj #?(:clj (name k) :cljs k)))
(defn- label [obj] (or (val-of obj :tag) (val-of obj :id)))
(defn- indexed [objs] (into {} (for [obj objs] [(val-of obj :id) obj])))

(defn- port-hits [units rule]
  (for [u units :when (= (:unit_role rule) (val-of u :process_role))
        p (val-of u :ports) :when (= (:port_role rule) (val-of p :process_role))]
    (str (val-of u :id) "/" (val-of p :id))))

(defn- overhead-path? [model item utility]
  (let [units (indexed (val-of model :units))
        stream ((indexed (val-of model :streams)) (val-of item :stream_id))
        from (val-of stream :from) to (val-of stream :to)
        tower (units (val-of from :unit_id)) exchanger (units (val-of to :unit_id))
        outlet ((indexed (val-of tower :ports)) (val-of from :port_id))]
    (and (= "distillation-column" (val-of tower :type))
         (= "heat-exchanger" (val-of exchanger :type))
         (= (val-of utility :unit_id) (val-of exchanger :id))
         (or (nil? (val-of exchanger :process_role)) (= "overhead-condenser" (val-of exchanger :process_role)))
         (= "out" (val-of outlet :direction))
         (if-let [role (val-of outlet :process_role)] (= role "overhead-out") (= "top" (val-of outlet :id))))))

(defn- signal-hit [{:keys [model signals items utilities]} [id from to]]
  (let [signal (signals id) a (items from) b (items to)
        cooling? (= "overhead-pressure-control" id)
        utility (utilities "candidate-cws")]
    (when (and a b (= [from to "draft"] (mapv #(val-of signal %) [:source_id :target_id :state]))
               (= "instrument" (val-of a :kind))
               (= (str/upper-case (last (str/split from #"-"))) (val-of a :symbol_code))
               (= (if (= "steam-fic" to) "instrument" "valve") (val-of b :kind))
               (or (not cooling?)
                   (and (= "PIC" (val-of a :symbol_code)) (overhead-path? model a utility)
                        (= "utility:candidate-cws" (val-of b :stream_id))
                        (= "CWS" (val-of utility :fluid_code))
                        (= "supply" (val-of utility :direction)))))
      [(str (label a) " → " (label b) " [" id "]")])))

(defn- match-entry [{:keys [model pid units items utilities trips] :as context}
                    {:keys [id signal trip rule flag]}]
  (cond
    flag (when (true? (val-of (val-of model :drawing_rules) (keyword flag)))
           ["项目检查已启用，结果见版本门禁" [flag]])
    rule ["端口检查" (port-hits units rule)]
    signal ["信号模板匹配" (signal-hit context signal)]
    trip (let [row (trips (first trip))]
           (when (= (nth trip 3) (val-of row :cause)) ["联锁原因匹配，动作另核" [(label row)]]))
    :else
    (case id
      "DIST-SCHEME" (let [scheme (val-of model :candidate_scheme)]
                      (when (= "continuous-distillation" (val-of scheme :id))
                        ["已登记方案" [(str (val-of scheme :id) "/" (val-of scheme :version))]]))
      "DIST-PUMP" ["泵组核对" (map #(val-of % :unit_id) (val-of pid :pump_stations))]
      "DIST-LINE" ["管线核对" (keep #(or (val-of % :stream_id) (val-of % :id)) (val-of pid :lines))]
      "DIST-UTILITY" ["介质核对" (for [[uid u] utilities :when (#{"CWS" "CWR" "STM" "COND"} (val-of u :fluid_code))] uid)]
      "DIST-RELIEF" ["泄放待核" (for [[uid u] utilities :when (= "relief" (val-of u :kind))] uid)]
      "DIST-GENERIC" ["通用占位" (for [[iid item] items :when (str/starts-with? (str (val-of item :note)) "通用占位候选")] iid)]
      nil)))

(defn marker [id] (str "[知识参考 " id "]"))

(defn references [catalog model pid]
  (let [context {:model model :pid pid :units (val-of model :units)
                 :items (indexed (remove #(= "rejected" (val-of % :status)) (val-of pid :items)))
                 :signals (indexed (val-of pid :signals)) :trips (indexed (val-of pid :interlocks))
                 :utilities (indexed (val-of pid :utilities))}
        by-id (into {} (map (juxt :id identity) catalog))
        pressure (when-let [s (:signal (by-id "DIST-LOOP-04"))] (signal-hit context s))
        notes (set (str/split-lines (str (val-of (val-of model :engineering_basis) :unresolved))))]
    (vec
     (for [{:keys [id active] :as entry} catalog
           :let [manual? (contains? notes (marker id))
                 [usage objects] (if (= id "DIST-PC-017") ["文献对照，适用性未确认" pressure]
                                    (match-entry context entry))]
           :when (or manual? (seq objects))]
       (merge (select-keys entry [:id :category :type :url :rule :signal :trip :flag :references])
              active {:builtin_source (get-in entry [:original :source])
                      :usage (or usage "图页声明参考，适用性待核")
                      :objects (cond-> (vec (sort objects)) manual? (conj "工程依据说明 / 其他待定事项"))})))))
