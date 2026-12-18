(ns aspen-to-pid.professional-review
  "国内标准版次、连续精馏工艺、配管和安全资料的图页复核。"
  (:require [clojure.string :as str]
            [aspen-to-pid.distillation-patterns :as patterns]
            #?(:cljs [goog.crypt :as crypt])
            #?(:cljs [goog.crypt.Sha256])))

(def editions
  {"STD-11" ["GB/T 20801.1-2025" "2026-05-01"]
   "STD-12" ["GB/T 35320-2017" "2017-12-29"]
   "STD-13" ["AQ/T 3033-2022" "2022-06-12"]
   "STD-14" ["SH/T 3011-2026" "2026-11-01"]
   "STD-15" ["SH/T 3012-2026" "2026-11-01"]
   "STD-16" ["HG/T 20507-2026" "2027-02-01"]
   "STD-17" ["GB/T 12241-2021" "2021-10-01"]
   "STD-18" ["GB/T 41261-2022" "2022-10-01"]
   "STD-19" ["AQ 3062-2025" "2025-10-18"]})
(def rule-ids #{"CN-TOP" "CN-RATIO" "CN-BOIL" "CN-DUTY" "CN-QUALITY" "CN-HEAT" "CN-PUMP" "CN-DRAIN" "CN-LINE" "CN-VALVE" "CN-HAZOP" "CN-CAUSE" "CN-RELIEF" "CN-SIS" "CN-ALARM" "CN-RECORD" "AQ-MON" "AQ-HOT" "AQ-SOL" "AQ-VAC" "AQ-PID" "AQ-SRS" "AQ-MOC" "AQ-PACK" "AQ-AIR" "AQ-TRIP" "AQ-GAS" "AQ-FLARE"})
(def settings
  (into [[:industry "项目行业" {"fine" "精细化工" "chemical" "化工" "petrochemical" "石油化工"}]
   [:stage "审查阶段" {"study" "方案研究" "basic" "基础设计" "detail" "详细设计 · 资料缺项阻断"}]
   [:quality "质量控制依据" {"temperature" "温度间接控制" "analysis" "在线组成分析"}]
   [:heat "塔底供热控制" {"direct" "温度直接调蒸汽" "cascade" "温度与蒸汽流量串级" "other" "非蒸汽加热"}]] patterns/questions))

(defn- text? [x n] (and (string? x) (not (str/blank? x)) (<= (count x) n)))
(defn- valid-date? [s]
  (and (string? s) (re-matches #"[0-9]{4}-[0-9]{2}-[0-9]{2}" s)
       #?(:clj (try (java.time.LocalDate/parse s) true (catch Exception _ false))
          :cljs (let [d (js/Date. s)] (and (js/Number.isFinite (.getTime d)) (= s (subs (.toISOString d) 0 10)))))))

(def record-fields {:object 140 :document 160 :edition 60 :locator 160 :reviewer 80 :note 360})
(def details (merge patterns/clause-details {"CN-CAUSE" "因果表动作（对象ID=close 或 stop，逗号分隔）"
              "CN-RELIEF" "泄放场景、计算书条目与排放去向"
              "CN-SIS" "SIF 编号、SRS 与独立性验证索引"
              "CN-DRAIN" "放空去向及排液去向"}))
(defn valid-record? [r]
  (and (map? r) (= (disj (set (keys r)) :detail) (into #{:rule :result :binding} (keys record-fields)))
       (if (and (= "verified" (:result r)) (details (:rule r)))
         (text? (:detail r) 900)
         (or (not (contains? r :detail)) (text? (:detail r) 900)))
       (rule-ids (:rule r)) (#{"open" "verified" "na"} (:result r))
       (string? (:binding r)) (re-matches #"[a-f0-9]{64}" (:binding r))
       (every? (fn [[k n]] (text? (r k) n)) record-fields)))
(def record-key (juxt :rule :object))
(defn valid? [p]
  (let [rules (into {:date valid-date? :ratio #(and (number? %) (pos? %) (<= % 1000000))
                     :tolerance #(and (number? %) (<= 0 % 100))
                     :records #(and (vector? %) (<= (count %) 600) (every? valid-record? %)
                                    (= (count %) (count (set (map record-key %)))))}
                    (for [[k _ values] settings] [k (set (keys values))]))]
    (and (map? p) (every? (fn [[k v]] (when-let [validate (rules k)] (validate v))) p))))

(defn- canonical [x]
  ;; 只序列化标识、工况和关系，不含画布坐标或审核人。
  (cond (map? x) (mapv (fn [[k v]] [(name k) (canonical v)]) (sort-by (comp name key) x))
        (sequential? x) (mapv canonical x)
        (number? x) #?(:clj (str (Double/doubleToLongBits (double x)))
                       :cljs (let [v (js/DataView. (js/ArrayBuffer. 8))]
                               (.setFloat64 v 0 x) (.toString (.getBigInt64 v 0))))
        :else x))

(defn- digest [x]
  (let [s (pr-str (canonical x))]
    #?(:clj (let [d (java.security.MessageDigest/getInstance "SHA-256")]
              (.formatHex (java.util.HexFormat/of) (.digest d (.getBytes s "UTF-8"))))
       :cljs (let [d (goog.crypt.Sha256.)]
               (.update d (crypt/stringToUtf8ByteArray s))
               (crypt/byteArrayToHex (.digest d))))))

(defn- one [xs] (when (= 1 (count xs)) (first xs)))
(defn- index [xs] (into {} (map (juxt :id identity) xs)))
(defn- connected [streams side unit]
  (when unit (filter #(= unit (get-in % [side :unit_id])) streams)))
(defn- role? [obj role fallback]
  (if-let [r (:process_role obj)] (= r role) (= (:id obj) fallback)))
(defn- via [units streams side unit role fallback]
  (let [ports (index (:ports (units unit)))]
    (one (filter (fn [s]
                   (let [p (ports (get-in s [side :port_id]))]
                     (and (= (if (= side :from) "out" "in") (:direction p))
                          (role? p role fallback)))) (connected streams side unit)))))

(defn- unit-of [units link side type role]
  (let [u (units (get-in link [side :unit_id]))]
    (when (and (= type (:type u)) (or (nil? (:process_role u)) (= role (:process_role u)))) (:id u))))

(defn- phase-link [units stream expected]
  (let [phases (keep (fn [end] (:phase ((index (:ports (units (:unit_id end)))) (:port_id end))))
                     [(:from stream) (:to stream)])]
    (when (and (seq phases) (every? #(= expected %) phases)) stream)))

(defn paths [model tower]
  (let [units (index (:units model)) streams (:streams model)
        t (when (= "distillation-column" (:type (units tower))) tower)
        edge (partial via units streams)
        vapor (phase-link units (edge :from t "overhead-out" "top") "vapor")
        condenser (unit-of units vapor :to "heat-exchanger" "overhead-condenser")
        liquid (phase-link units (edge :from condenser "condensate-out" "out") "liquid")
        drum (unit-of units liquid :to "vessel" "reflux-drum")
        distillate (phase-link units (edge :from drum "product-out" "product") "liquid")
        draw (phase-link units (edge :from drum "reflux-out" "reflux") "liquid")
        pump (unit-of units draw :to "pump" "reflux-pump")
        ret (phase-link units (edge :to t "reflux-in" "reflux") "liquid")
        reflux (when (and liquid draw ret (= 2 (count (connected streams :from drum)))
                          (= liquid (one (connected streams :to drum))) (or (= (:id ret) (:id draw))
                                                                            (and pump (= pump (get-in ret [:from :unit_id]))
                                                                                 (= ret (one (connected streams :from pump)))
                                                                                 (= draw (one (connected streams :to pump)))))) ret)
        bottom (phase-link units (edge :from t "bottoms-out" "bottom") "liquid")
        kettle (unit-of units bottom :to "heat-exchanger" "reboiler")
        return-stream (edge :to t "boilup-in" "boilup")
        boilup (or (phase-link units return-stream "vapor") (phase-link units return-stream "mixed"))
        reboiler (when (and kettle (= boilup (edge :from kettle "boilup-out" "boilup")) boilup) kettle)]
    {:tower t :overhead vapor :condenser condenser :condensate liquid :drum drum :draw draw
     :distillate distillate :reflux reflux :bottom bottom :reboiler reboiler :boilup boilup
     :product (phase-link units (edge :from reboiler "product-out" "bottoms") "liquid")}))

(defn- usable? [x] (and (text? x 2000) (not (re-find #"待定|待确认|待核|TBD|UNKNOWN" (str/upper-case x)))))
(defn- active [pid] (filter #(= "draft" (:state %)) (:signals pid)))
(defn- thermal [path pid p]
  (let [heat (:heat p) rb (:reboiler path)
        utilities (when rb (filter #(= rb (:unit_id %)) (:utilities pid)))
        supply (one (filter #(and (= "STM" (:fluid_code %)) (= "supply" (:direction %))) utilities))
        steam (when supply (str "utility:" (:id supply)))
        items (remove #(= "rejected" (:status %)) (:items pid))
        instrument (fn [stream sym] (when stream (one (filter #(and (= stream (:stream_id %)) (= sym (:symbol_code %))) items))))
        tic (instrument (get-in path [:product :id]) "TIC")
        fic (instrument steam "FIC")
        valve (when steam (one (filter #(and (= steam (:stream_id %)) (= "valve" (:kind %))
                                             (= "蒸汽调节阀" (:function %))) items)))
        required (case heat "direct" [tic valve] "cascade" [tic fic valve] [])
        pairs (mapv (fn [[a b]] [(:id a) (:id b)]) (partition 2 1 required))
        live (active pid) present (set (map (juxt :source_id :target_id) live))
        conflict (some (fn [[a b]] (some #(or (and (= a (:source_id %)) (not= b (:target_id %)))
                                              (and (= b (:target_id %)) (not= a (:source_id %)))) live)) pairs)
        absent (vec (remove present pairs))
        [state msg] (cond
                      (not heat) ["manual" "核实再沸热源与控制结构。"]
                      (not rb) ["missing" "未定位同塔再沸器，不能确定控制路径。"]
                      (= "other" heat) (if (some #(= "STM" (:fluid_code %)) utilities)
                                         ["conflict" "非蒸汽供热与再沸器供汽记录冲突。"] ["manual" "核对非蒸汽热源与调节设备，独立复核热源切断及关联联锁。"])
                      (not (every? some? required)) ["missing" "需唯一供汽、塔底产品 TIC、蒸汽调节阀，串级还需供汽 FIC。"]
                      conflict ["conflict" "测点或执行端已有其他信号，请核对串级和超驰关系。"]
                      (seq absent) ["missing" "已有仪表与阀门之间缺少草稿信号。"]
                      :else ["pass" "供热控制路径匹配，实际接点和阀型另核。"])]
    {:state state :message msg :pairs (when (every? some? required) pairs)
     :generate (when (and (= "missing" state) (seq absent) (every? some? required)
                          (every? #(= "proposed" (:status %)) required)
                          (<= (+ (count (:signals pid)) (count absent)) 600)) absent)
     :return (boolean (some #(and (= "COND" (:fluid_code %)) (= "return" (:direction %))) utilities))
     :steam steam}))

(defn append-level [pid candidate profile token]
  (update pid :signals conj (assoc (dissoc candidate :rule)
                                  :id (str "level-" token) :state "draft" :withdrawal_basis nil
                                  :basis (str (:rule candidate) " · " (:tower profile) " · " (:source profile) " · 待复核"))))

(defn append-heat [pid pairs profile token]
  (reduce (fn [result [i [a b]]]
            (update result :signals conj {:id (str "heat-" token "-" i) :source_id a :target_id b
                                          :basis (str "CN-HEAT · " (:tower profile) " · " (:source profile) " · 待复核")
                                          :state "draft" :withdrawal_basis nil})) pid (map-indexed vector pairs)))

(defn- finite-value [n]
  (when (#?(:clj Double/isFinite :cljs js/Number.isFinite) (double n)) n))

(defn- rounded [n]
  (let [magnitude (#?(:clj Math/abs :cljs js/Math.abs) (double n))]
    (if (or (< magnitude 0.0001) (> magnitude 1.0e10)) n
        (/ (#?(:clj Math/round :cljs js/Math.round) (* (double n) 10000.0)) 10000.0))))

(defn- relative-deviation [value target]
  (when (and (number? value) (number? target) (pos? target))
    (finite-value (* 100 (/ (- value target) target)))))

(defn- ratio-check [{:keys [reflux distillate draw]} p]
  (let [l (:mass_flow_kg_h reflux) d (:mass_flow_kg_h distillate)
        ratio (when (and (number? l) (not (neg? l)) (number? d) (pos? d)) (finite-value (/ (double l) (double d))))
        target (:ratio p) tolerance (:tolerance p)
        deviation (relative-deviation ratio target)
        [state message] (cond
                          (or (not reflux) (not distillate)) ["missing" "不能唯一定位同罐液相馏出与实际返塔物流。"]
                          (or (nil? l) (nil? d)) ["missing" "缺少返塔或液相馏出质量流量。"]
                          (zero? d) ["manual" "馏出流量为零，核对全回流工况，不计算比值。"]
                          (not ratio) ["missing" "流量方向或数值异常，核实工况。"]
                          (and target (nil? deviation)) ["missing" "偏差超出计算范围，请核实目标和流量。"]
                          (or (nil? deviation) (nil? tolerance)) ["manual" "已计算质量比，未同时登记目标及允许相对偏差。"]
                          (> (#?(:clj Math/abs :cljs js/Math.abs) (double deviation)) (+ tolerance 1.0e-9))
                          ["conflict" "计算质量比超出项目允许相对偏差。"]
                          :else ["pass" "质量比在项目允许相对偏差内。"])]
    {:state state :message message :ratio ratio :deviation deviation
     :flows (mapv #(select-keys % [:id :mass_flow_kg_h]) [reflux distillate])
     :origins (mapv #(get-in % [:field_provenance :mass_flow_kg_h]) [reflux distillate])
     :draw (:id draw)}))

(defn- edition-check [p id]
  (let [[code date] (editions id) day (:date p)]
    (cond
      (not (valid-date? day)) ["missing" (str code " · 未登记项目基准日，实施日 " date)]
      (neg? (compare day date)) ["conflict" (str code " · 项目基准日早于实施日 " date "，请核实采用版本。")]
      (and (= "STD-19" id) (not= "fine" (:industry p)))
      ["missing" "AQ 3062-2025 · 未确认精细化工范围，专项条款未展开。"]
      (and (#{"STD-14" "STD-15"} id) (not= "petrochemical" (:industry p)))
      ["manual" (str code " · 石油化工范围未确认，核对合同与适用性。")]
      :else ["manual" (str code " · 已到实施日，适用性和条款仍需核实。")])))

(defn- clean-item [item]
  (select-keys item [:id :kind :stream_id :tag :function :symbol_code :specification :specification_basis]))

(defn- pump-tasks [model pid]
  (let [stations (into {} (map (juxt :unit_id identity) (:pump_stations pid))) streams (index (:streams model))]
    (mapcat
     (fn [{:keys [id tag]}]
       (let [st (stations id) flow-ok (and st (= id (get-in streams [(:inlet st) :to :unit_id]))
                                           (= id (get-in streams [(:outlet st) :from :unit_id])))
             flags (fn [k] (if (get st k) "拟设" "未选"))]
         [["CN-PUMP" id [tag st flow-ok]
           (if flow-ok (str (:inlet st) " → " (:outlet st) " · 备用 " (flags :standby) " · 最小流量 " (flags :minimum_flow)
                            "，核对泵曲线与配管依据。") "核对泵组登记和吸排物流。")
           (not flow-ok)]
          ["CN-DRAIN" id [tag st] (str "密闭放空 " (flags :closed_vent) " · 密闭排液 " (flags :closed_drain)
                                       "，登记各自去向或不适用理由。") false]]))
     (filter #(= "pump" (:type %)) (:units model)))))

(defn- isolation [pid valve]
  (let [d (get-in valve [:pfd_anchor :distance])
        others (for [i (:items pid)
                     :when (and (= "valve" (:kind i)) (not= "rejected" (:status i))
                                (= (:stream_id valve) (:stream_id i)) (not= (:id valve) (:id i))
                                (str/includes? (:function i) "隔离"))
                     :let [x (get-in i [:pfd_anchor :distance])] :when (and d x (not= d x))]
                 [(if (< x d) "前" "后") (:id i)])]
    (vec (sort others))))

(defn- piping-tasks [model pid]
  (let [lines (into {} (map (juxt :stream_id identity) (:lines pid)))
        targets (set (map :target_id (active pid)))]
    (concat
     (pump-tasks model pid)
     (for [{:keys [id from to tag temperature_k pressure_pa_abs mass_flow_kg_h]} (:streams model)
           :let [line (lines id)
                 gaps (for [[k label] [[:fluid_code "介质"] [:dn "DN"] [:pipe_class "等级"] [:basis "依据"]]
                            :when (not (usable? (get line k)))] label)
                 estimate (str/starts-with? (or (:basis line) "") "水力初估")]]
       ["CN-LINE" id [tag from to line temperature_k pressure_pa_abs mass_flow_kg_h]
        (str (if (seq gaps) (str "缺 " (str/join "、" gaps)) "查管道等级表及设计边界") (when estimate " · DN 为水力初估"))
        (or (seq gaps) estimate)])
     (for [i (:items pid) :when (and (not= "rejected" (:status i))
                                     (or (= "instrument" (:kind i)) (targets (:id i))))
           :let [links (filter #(or (= (:id i) (:source_id %)) (= (:id i) (:target_id %))) (active pid))
                 isolation-pairs (when (= "valve" (:kind i)) (isolation pid i))
                 gap (not (every? usable? [(:tag i) (:specification i) (:specification_basis i)]))]]
       ["CN-VALVE" (:id i) [(clean-item i) links isolation-pairs]
        (str (:tag i) " " (:function i) (when gap " · 位号、规格或来源不全")
             (when isolation-pairs
               (str " · " (if (= 2 (count (set (map first isolation-pairs)))) "图上有前后隔离候选" "未识别完整前后隔离")
                    "，核对实际阀组、故障位与检修方案。"))) gap]))))

(defn- safety-tasks [model pid path pid?]
  (let [units (index (:units model)) items (index (:items pid)) tower (:tower path)
        reliefs (filter #(= "relief" (:kind %)) (:utilities pid))
        subjects (distinct (concat (remove nil? [tower (:drum path)]) (map :unit_id reliefs)))]
    (concat
     (for [id (remove nil? [tower (:condenser path) (:reboiler path)])]
       ["CN-HAZOP" id [(units id) (filter #(or (= id (get-in % [:from :unit_id])) (= id (get-in % [:to :unit_id]))) (:streams model))]
        "登记节点编号、偏差、保护措施及建议项处置记录。" false])
     (when pid?
       (concat
        (when tower
          [["CN-ALARM" tower [(units tower) (map :tag (:interlocks pid))] "登记报警清单、优先级及操作员响应程序。" false]])
        (for [id subjects
              :let [records (filter #(= id (:unit_id %)) reliefs)]]
          ["CN-RELIEF" id [(units id) (map #(dissoc % :position :tap :valve_offset) records)]
           (str (if (seq records) (str "候选 " (str/join "、" (map :id records))) "未登记泄放候选")
                " · 核对保护范围、场景、计算书和接收去向。") false])
        (mapcat
         (fn [{:keys [id tag source_kind sensor_id effects] :as trip}]
           (let [gap (or (empty? effects) (and (not= "manual" source_kind) (nil? sensor_id)))
                 facts [trip (clean-item (items sensor_id))
                        (map #(if (= "pump" (:kind %)) (:tag (units (:id %))) (clean-item (items (:id %)))) effects)]
                 text (str tag " · " (:cause trip) " → "
                           (str/join "、" (map #(str (:id %) "=" (:action %)) effects)))]
             [["CN-CAUSE" id facts (str text (when gap " · 测量来源或动作缺失")) gap]
              ["CN-SIS" id facts (str tag " · 核对 SIF 分配、独立性、SRS 和验证文件，或说明非 SIF 依据。") false]]))
         (:interlocks pid))
        (when (and tower (empty? (:interlocks pid)))
          [["CN-CAUSE" (str "tower:" tower) [tower] "无联锁清单，复核是否适用。" false]
           ["CN-SIS" (str "tower:" tower) [tower] "无安全功能分配记录，核对风险分析。" false]]))))))

(defn- actions-differ? [row record]
  (when (and (= "CN-CAUSE" (:rule record)) (= "verified" (:result record)))
    (let [expected (map str/trim (str/split (or (:detail record) "") #"[,，、]"))
          actual (map #(str (:id %) "=" (:action %)) (:effects row))]
      (not= (sort expected) (sort actual)))))

(defn- task-list [catalog model pid profile path pid?]
  (let [p (:professional profile)
        context [(:case_id model) (:tower profile) (:method profile) (:standards profile)
                 (dissoc p :records) (dissoc profile :professional :actor :standards)]
        records (into {} (map (juxt record-key identity) (:records p)))
        rows (concat (patterns/clause-tasks profile path pid pid?) (safety-tasks model pid path pid?) (when pid? (piping-tasks model pid)))
        tasks (mapv
               (fn [[rule object facts note gap]]
                 (let [record (records [rule object])
                       binding (digest [context rule (get-in catalog [rule :active :revision]) object facts])]
                   {:rule rule :object object :note note :gap (boolean gap) :binding binding
                    :state (cond (nil? record) "missing" (not= binding (:binding record)) "stale"
                                 (actions-differ? (first facts) record) "mismatch"
                                 :else (:result record))})) rows)
        seen (set (map record-key tasks))]
    (into tasks (for [record (:records p) :when (not (seen (record-key record)))]
                  (merge (select-keys record [:rule :object])
                         {:state "orphan" :note "关联对象已移除或图种、审查范围发生变化。"})))))

(defn- task-checks [tasks]
  (for [[id group] (sort-by key (group-by :rule tasks))
        :let [unresolved (filter #(or (:gap %) (#{"missing" "stale" "orphan" "open" "mismatch"} (:state %))) group)
              status (cond (some #(#{"stale" "orphan" "open" "mismatch"} (:state %)) group) "conflict"
                           (seq unresolved) "missing" :else "manual")]]
    [id status (str (when (some #(= "mismatch" (:state %)) group) "因果表动作不一致 · ") (count unresolved) " / " (count group) " 项待处理，详见专业资料台账。")
     (mapv :object unresolved)]))

(defn- duty-check [model path]
  (let [scheme (:candidate_scheme model)
        basis (when (= (:tower path) (get-in scheme [:bindings :column_id])) (:module_basis scheme))
        c (:condenser_duty_kw basis) r (:reboiler_duty_kw basis)]
    (cond
      (not (and (:value c) (:value r) (usable? (:source_reference c)) (usable? (:source_reference r))))
      ["missing" "缺少同一模块的冷凝或再沸热负荷及来源，核对热量衡算。"]
      (not (and (neg? (:value c)) (pos? (:value r))))
      ["manual" "模块热负荷偏离本项目移热负、供热正的记录口径，核实符号及运行工况。"]
      :else ["pass" (str "模块冷凝 " (:value c) " kW · 再沸 " (:value r) " kW，方向与来源字段匹配。")])))

(defn- quality-check [path pid p]
  (let [code ({"temperature" "TIC" "analysis" "AIC"} (:quality p))
        streams (set (keep #(get-in path [% :id]) [:overhead :distillate :product :bottom]))
        ids (set (for [i (:items pid)
                       :when (and (= code (:symbol_code i)) (= "instrument" (:kind i))
                                  (not= "rejected" (:status i))
                                  (or (streams (:stream_id i))
                                      (and (:tower path) (= (:tower path) (get-in i [:equipment_anchor :unit_id])))))]
                   (:id i)))]
    (cond
      (not code) ["manual" "登记温度间接控制或组成分析依据，复核压力与质量指标的关系。"]
      (or (empty? ids) (not (some #(ids (:source_id %)) (active pid))))
      ["missing" (str "未找到关联本塔的 " code " 及其有效信号，核对控制说明及测点。")]
      :else ["manual" (str "存在 " code " 信号，需核对质量指标、测点代表性与分析时滞。")])))

(defn evaluate [catalog model pid profile kind]
  (let [p (:professional profile) kb (index catalog)
        towers (filter #(= "distillation-column" (:type %)) (:units model))
        tower (or (:tower profile) (:id (one towers)))
        path (paths model tower) pid? (= "pid" kind)
        heat (thermal path pid p) ratio (ratio-check path p)
        tasks (task-list kb model pid profile path pid?)
        loops (patterns/patterns model pid path profile)
        candidate (some #(nth % 4) loops)
        selected (filter editions (:standards profile))
        [duty message] (duty-check model path)
        [quality reason] (quality-check path pid p)
        top? (every? path [:overhead :condenser :condensate :drum :reflux :distillate])
        boiled? (and (:reboiler path) (:product path))
        steam? (#{"cascade" "direct"} (:heat p))
        top-ids (mapv :id (keep path [:overhead :condensate :distillate :reflux]))
        rows (concat
              (for [id selected :let [[state text] (edition-check p id)]] [id state text []])
              (when (seq towers)
                (if-not (:tower path)
                  [["CN-TOP" "missing" "请选择要复核的目标塔。" (map :id towers)]]
                  [["CN-TOP" (if top? "pass" "missing")
                    (if top? "塔顶至回流罐、液相馏出与同塔回流路径可追踪。" "未定位唯一外置冷凝、馏出及回流路径，内置或多股系统另审。") top-ids]
                   ["CN-RATIO" (:state ratio)
                    (str (when (:ratio ratio) (str "质量回流比 " (rounded (:ratio ratio)) " · "))
                         (when (:deviation ratio) (str "相对偏差 " (rounded (:deviation ratio)) "% · ")) (:message ratio))
                    (keep :id (:flows ratio))]
                   ["CN-BOIL" (if (and boiled? (or (not steam?) (and (:return heat) (:steam heat)))) "pass" "missing")
                    (cond (not boiled?) "缺少唯一再沸器返塔与采出路径。"
                          (and steam? (not (and (:return heat) (:steam heat)))) "蒸汽供给或凝液回收记录不完整。"
                          :else "再沸引出、返塔与产品路径可追踪，实际设备型式另核。")
                    (keep :id (keep path [:bottom :boilup :product]))]
                   ["CN-DUTY" duty message [tower]]
                   ["CN-QUALITY" quality reason [tower]]
                   ["CN-HEAT" (:state heat) (:message heat) (into [tower] (mapcat identity (:pairs heat)))]]))
              (when (and (= "fine" (:industry p)) (not (some #{"STD-19"} selected)))
                [["STD-19" "missing" "精细化工项目请核实 AQ 3062-2025 适用性，当前未采用。" []]])
              (when (and (some #{"STD-13"} selected) (nil? (:major p)))
                [["AQ-MOC" "missing" "核实本次设计是否涉及重大变更。" (vec (keep identity [tower]))]])
              loops
              (task-checks tasks)
              (when (seq (:records p))
                (let [changes (filter #(#{"stale" "orphan"} (:state %)) tasks)]
                  [["CN-RECORD" (if (seq changes) "conflict" "manual")
                    "核对资料版本、适用对象和实际原件，变化项须重新登记。" (map :object changes)]])))
        checks (mapv (fn [[id state text ids]]
                       (let [entry (kb id) disabled (= "rejected" (get-in entry [:active :status]))
                             hard (or (= "conflict" state)
                                      (and (= "detail" (:stage p)) (= "missing" state))
                                      (and disabled (or (editions id) (= "detail" (:stage p)))))]
                         {:id id :status (if disabled "disabled" state)
                          :severity (cond hard "blocker" (and (= "pass" state) (not disabled)) "info" :else "warning")
                          :objects (vec ids)
                          :message (str (when disabled "依据已退回 · ")
                                        (when (and entry (not (editions id))) (str (get-in entry [:active :title]) " · ")) text)})) rows)]
    {:checks checks :tasks tasks :ratio ratio :tower (:tower path)
     :level (when (and top? candidate (kb (:rule candidate))
                       (not= "rejected" (get-in kb [(:rule candidate) :active :status]))
                       (not-any? #(and (or (editions (:id %)) (= "CN-TOP" (:id %))) (= "blocker" (:severity %))) checks))
              candidate)
     :heat (cond-> heat (or (not (:tower profile)) (not (kb "CN-HEAT"))
                            (some #(and (= "blocker" (:severity %)) (or (editions (:id %)) (= "CN-TOP" (:id %)))) checks)
                            (= "rejected" (get-in kb ["CN-HEAT" :active :status]))) (dissoc :generate))}))
