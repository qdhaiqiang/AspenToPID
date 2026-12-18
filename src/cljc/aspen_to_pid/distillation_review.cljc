(ns aspen-to-pid.distillation-review
  "图页工程初筛。输入均用关键字键，外部报告中的 ID 始终用字符串。"
  (:require [clojure.string :as str]
            [aspen-to-pid.professional-review :as professional]))

(def version "3.0.0")
(def standards (into ["STD-01" "STD-02" "STD-03" "STD-04" "STD-05" "STD-06" "STD-09" "STD-10"]
                     (sort (keys professional/editions))))
(def fields
  [[:vapor "全工况净气相采出" {"positive" "持续为正","variable" "可降至零","zero" "始终为零"}]
   [:cooling "塔顶冷却介质" {"water" "冷却水","air" "仅空冷","evap" "汽化冷却剂","tempered" "调温水","other" "其他"}]
   [:gas "气相系统" {"direct" "直接外送","compressor" "压缩机","pre" "喷射器前有冷凝器","ejector" "喷射器直连","none" "无气相外送"}]
   [:range "冷凝温度范围" {"wide" "宽","narrow" "窄"}]
   [:throttle "允许调量且已核最小流速及结垢" {"yes" "是","no" "否"}]
   [:condenser "冷凝方式" {"total" "全凝" "partial" "分凝" "none" "无冷凝器"}]
   [:vent "持续大量不凝气需排出" {"yes" "是" "no" "否"}]
   [:submerged "冷凝液可液下进罐" {"yes" "是" "no" "否"}]
   [:gravity "可重力排液" {"yes" "是","no" "否"}]
   [:equalize "具备均压管" {"yes" "是","no" "否"}]
   [:area "可变冷凝面积" {"yes" "是","no" "否"}]
   [:subcool "具备过冷及热气旁路条件" {"yes" "是","no" "否"}]
   [:low "冷凝器低于罐且罐压较低" {"yes" "是","no" "否"}]
   [:full "允许满罐及产品变流量" {"yes" "是","no" "否"}]
   [:aux "辅助控压可用" {"yes" "是","no" "否"}]
   [:makeup "相容补气可用" {"yes" "是","no" "否"}]
   [:evapPressure "汽化侧可调压" {"yes" "是","no" "否"}]
   [:variablePressure "冷凝侧可变压" {"yes" "是","no" "否"}]])

;; 顺序与 Sloley 图号一致。这里是保守的项目候选条件，不是标准条款。
(def criteria
  [{:vapor "positive" :gas "direct"}
   {:vapor "positive" :gas "compressor"}
   {:vapor "positive" :gas "pre"}
   {:vapor "positive" :gas #{"pre" "ejector"} :makeup "yes"}
   {:vapor "positive" :gas #{"pre" "ejector"}}
   {:vapor "positive" :gas "ejector"}
   {:vapor "variable" :aux "yes"}
   {:vapor "variable" :makeup "yes"}
   {:vapor "zero" :area "yes" :gravity "yes" :equalize "yes" :submerged "yes"}
   {:vapor "zero" :area "yes" :gravity "yes" :equalize "yes"}
   {:vapor "zero" :range "wide" :subcool "yes"}
   {:vapor "zero" :full "yes"}
   {:vapor "zero" :low "yes" :subcool "yes"}
   {:vapor "zero" :cooling "evap" :area "yes"}
   {:vapor "zero" :cooling "evap" :evapPressure "yes"}
   {:vapor "zero" :cooling "tempered"}
   {:vapor "zero" :cooling "water" :throttle "yes"}
   {:vapor "zero" :cooling "air"}
   {:vapor "zero" :variablePressure "yes"}])

(defn method-id [n] (str "DIST-PC-" (if (< n 10) "00" "0") n))
(def method-ids (mapv method-id (range 1 20)))

(defn valid-profile? [p]
  (let [text? (fn [s n] (and (string? s) (not (str/blank? s)) (<= (count s) n)))
        rules (into {:tower #(and (string? %) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" %))
                     :actor #(text? % 80) :source #(text? % 300) :method (set method-ids)
                     :professional professional/valid?
                     :standards #(and (vector? %) (= (count %) (count (set %))) (every? (set standards) %))}
                    (for [[k _ values] fields] [k (set (keys values))]))]
    (and (map? p) (:actor p) (:source p)
         (every? (fn [[k v]] (when-let [validate (rules k)] (validate v))) p))))

(defn towers [model] (filterv #(= "distillation-column" (:type %)) (:units model)))
(defn- index [xs] (into {} (map (juxt :id identity) xs)))
(defn- rejected? [kb id] (= "rejected" (get-in kb [id :active :status])))
(defn inconsistency [p]
  (cond
    (and (= "zero" (:vapor p)) (= "yes" (:vent p))) "持续大量排气与零净气相不一致，请复核气量边界。"
    (and (= "positive" (:vapor p)) (= "none" (:gas p))) "持续正采出缺少气相外送系统。"
    (and (= "none" (:condenser p)) (or (:cooling p) (= "zero" (:vapor p)))) "无冷凝器与已填冷源或零净气相条件冲突。"
    (and (= "yes" (:low p)) (= "yes" (:gravity p))) "冷凝器低位布置与重力排液条件冲突，请核对标高。"))

(defn options [catalog profile]
  (let [kb (index catalog)]
    (mapv
     (fn [id rule]
       (let [tests (for [[k title labels] fields :let [want (rule k) actual (profile k)] :when want
                         :let [allowed (if (set? want) want #{want})]]
                     {:requirement (str title " · " (str/join "或" (map labels (sort allowed))))
                      :actual (labels actual) :match (cond (nil? actual) "unknown" (allowed actual) "yes" :else "no")})
             matches (set (map :match tests))
             status (cond (or (not (kb id)) (rejected? kb id) (rejected? kb "ENG-PC")) "disabled"
                          (or (matches "no") (inconsistency profile)) "excluded" (= id "DIST-PC-005") "manual"
                          (matches "unknown") "missing" :else "candidate")]
         {:id id :status status :tests (vec tests) :source (get-in kb [id :active :source])
          :title (get-in kb [id :active :title]) :revision (get-in kb [id :active :revision])
          :review (get-in kb [id :active :status])}))
     method-ids criteria)))

(defn- only [xs] (when (= 1 (count xs)) (first xs)))
(defn- port [units endpoint]
  (get (index (:ports (units (:unit_id endpoint)))) (:port_id endpoint)))
(defn path [model pid tower-id]
  (let [units (index (:units model)) streams (:streams model)
        top (only (for [{:keys [from] :as s} streams
                        :let [p (port units from)]
                        :when (and (= tower-id (:unit_id from)) (= "distillation-column" (:type (units tower-id)))
                                   (= "out" (:direction p)) (= "vapor" (:phase p))
                                   (if (:process_role p) (= "overhead-out" (:process_role p)) (= "top" (:id p))))] s))
        dest (units (get-in top [:to :unit_id]))
        exchanger (when (and (= "heat-exchanger" (:type dest))
                             (or (nil? (:process_role dest)) (= "overhead-condenser" (:process_role dest)))
                             (not= "liquid" (:phase (port units (:to top))))
                             (= "in" (:direction (port units (:to top))))) (:id dest))
        outlets (when exchanger (filter #(= exchanger (get-in % [:from :unit_id])) streams))
        water (when exchanger (filter #(and (= exchanger (:unit_id %)) (#{"CWS" "CWR"} (:fluid_code %))) (:utilities pid)))
        cws (only (filter #(and (= "CWS" (:fluid_code %)) (= "supply" (:direction %))) water))
        liquid (only (filter #(and (= "liquid" (:phase (port units (:from %))))
                                   (= "vessel" (:type (units (get-in % [:to :unit_id]))))
                                   (not= "vapor" (:phase (port units (:to %))))
                                   (= "in" (:direction (port units (:to %))))) outlets))
        gas (only (filter #(and (nil? (:to %)) (= "vapor" (:phase (port units (:from %))))) (if exchanger outlets [top])))]
    {:measurement (:id top) :condenser exchanger :water (mapv :id water)
     :targets {"DIST-PC-001" (:id gas) "DIST-PC-010" (:id liquid)
               "DIST-PC-017" (when cws (str "utility:" (:id cws)))}}))

(defn- active [pid] (filter #(= "draft" (:state %)) (:signals pid)))
(defn- pics [pid measurement]
  (filter #(and measurement (= measurement (:stream_id %)) (= "instrument" (:kind %))
                (= "PIC" (:symbol_code %)) (not= "rejected" (:status %))) (:items pid)))

(defn plan
  "只在唯一且无冲突的已有物流上提出草稿。历史信号和自定义阀门保留。"
  [model pid profile]
  (let [{:keys [measurement targets]} (path model pid (:tower profile))
        target (targets (:method profile)) sources (pics pid measurement)
        source (only sources) valves (filter #(and target (= target (:stream_id %)) (= "valve" (:kind %))) (:items pid))
        valve (only (filter #(and (= "cws-control" (:id %)) (= "utility:candidate-cws" target)
                                  (= "冷却水调节阀" (:function %)) (not= "rejected" (:status %))) valves))
        links (filter #(= (:id source) (:source_id %)) (active pid))
        linked (index (:items pid))
        result {:from measurement :to target :source (:id source) :valve (:id valve)}]
    (cond
      (not (:method profile)) {:manual "未指定方案，保留现有图元。"}
      (not (contains? targets (:method profile))) {:manual "仅登记方案。执行机构、旁路或多回路需工程师设计。"}
      (some #(and (= measurement (:stream_id %)) (= "PIC" (:symbol_code %)) (= "rejected" (:status %))) (:items pid))
      {:manual "已有被拒绝的塔顶 PIC，请先复核原决定。"}
      (not (and measurement target)) {:manual "缺少唯一塔顶测点、相态明确的操纵物流或本冷凝器的 CWS 供水，需核实拓扑。"}
      (> (count sources) 1) {:manual "同一物流有多个 PIC，请指定实际测点。"}
      (seq links) (if (and (= 1 (count links)) (= target (:stream_id (linked (:target_id (first links)))))
                           (= "valve" (:kind (linked (:target_id (first links))))))
                    (assoc result :existing true :valve (:target_id (first links)))
                    {:manual "已有 PIC 信号，需核查并按原流程撤回冲突信号。"})
      (and (seq valves) (not valve)) {:manual "目标物流已有阀门，请人工核对和绑定。"}
      (and valve (some #(= (:id valve) (:target_id %)) (active pid))) {:manual "候选阀已有信号，请复核控制关系。"}
      :else result)))

(defn withdraw-template [pid reason]
  (update pid :signals
          #(mapv (fn [s] (if (= "overhead-pressure-control" (:id s))
                           (assoc s :state "withdrawn" :withdrawal_basis reason) s)) %)))

(defn drawing-plan [model pid profile]
  (let [basic (plan model pid profile)
        signal ((index (:signals pid)) "overhead-pressure-control")
        items (index (:items pid))
        reason (str "改用 " (:method profile) " · " (:actor profile) " · " (:source profile))]
    (if (and (:manual basic) (#{"DIST-PC-001" "DIST-PC-010"} (:method profile))
             (= "draft" (:state signal)) (not (:details signal))
             (= "overhead-pic" (:source_id signal)) (= "cws-control" (:target_id signal))
             (= "proposed" (:status (items "overhead-pic"))) (= "proposed" (:status (items "cws-control")))
             (= "utility:candidate-cws" (:stream_id (items "cws-control"))))
      (let [replacement (plan model (withdraw-template pid reason) profile)]
        (if (and (= "overhead-pic" (:source replacement)) (:to replacement) (not (:existing replacement)))
          (assoc replacement :withdraw reason) basic))
      basic)))

(defn generate [pid {:keys [from to source valve existing manual withdraw]} profile token source-version]
  (if (or manual existing (not from) (not to)) pid
      (let [base (or pid {:schema_version "0.2.0" :source_version source-version :items []})
            basis (str (:method profile) " · " (:tower profile) " · " (:source profile) " · 选型初筛，待工程复核")
            item {:tag nil :status "proposed" :note basis :position nil :reviewer nil}
            a (or source (str "pic-" token)) b (or valve (str "pv-" token))]
        (-> base
            (cond-> withdraw (withdraw-template withdraw))
            (update :schema_version #(if (= "0.1.0" %) "0.2.0" %))
            (update :items (fn [items]
                             (cond-> items
                               (not source) (conj (assoc item :id a :stream_id from :kind "instrument" :symbol_code "PIC"
                                                         :function "塔顶压力控制" :pfd_anchor {:distance 0.24 :offset 80}))
                               (not valve) (conj (assoc item :id b :stream_id to :kind "valve" :function "塔压调节阀"
                                                        :pfd_anchor {:distance 0.5 :offset 0})))))
            (update :signals (fnil conj []) {:id (str "pc-" token) :source_id a :target_id b :basis basis
                                             :state "draft" :withdrawal_basis nil})))))

(defn- missing? [x]
  (or (str/blank? x) (re-find #"待定|待确认|待核|TBD|UNKNOWN" (str/upper-case x))))

(defn- duplicates [xs k]
  (let [groups (group-by #(some-> (get % k) str/trim str/upper-case) xs)]
    (sort (mapcat (fn [[tag group]] (when (and (seq tag) (> (count group) 1)) (map :id group))) groups))))

(defn- water-veto? [model]
  (let [basis (:engineering_basis model)]
    (boolean (re-find #"仅用?空冷|只用空冷|不(?:用|采用|设置)冷却水" (str (:utilities basis) " " (:controls basis))))))

(defn- control-check [model pid p choices]
  (let [{:keys [measurement water targets condenser]} (path model pid (:tower p))
        method (:method p) choice ((index choices) method)
        items (index (:items pid)) ids (set (map :id (pics pid measurement)))
        links (filter #(ids (:source_id %)) (active pid))
        bad-medium (and (seq water) (#{"air" "evap" "other"} (:cooling p)))
        water-paths (set (map #(str "utility:" %) water))
        target-items (map #(items (:target_id %)) links)
        water-link (some #(water-paths (:stream_id %)) target-items)
        expected (targets method)]
    (cond
      (inconsistency p) ["conflict" (inconsistency p)]
      (and (water-veto? model) (or (= "water" (:cooling p)) (seq water)
                                   (some #(= "candidate-cws" (:id %)) (:utilities pid))))
      ["conflict" "工程说明可能排除冷却水，请先核对介质与文字依据。"]
      (and method (not (:tower p))) ["conflict" "已指定方案但缺少目标塔。"]
      (not (:tower p)) ["missing" "未登记目标塔，模板回路适用性待核。"]
      (not (some #(= (:tower p) (:id %)) (towers model))) ["conflict" "指定塔与当前模型不一致。"]
      (and (= "total" (:condenser p)) (targets "DIST-PC-001"))
      ["conflict" "声明全凝但存在气相外送路径，核对冷凝器边界及不凝气。"]
      (and (= "none" (:condenser p)) condenser)
      ["conflict" "声明无冷凝器，但塔顶连接换热器，请核实设备角色。"]
      bad-medium ["conflict" (str "冷源与塔顶冷却水记录冲突 · " (str/join "、" water))]
      (and water-link (or (#{"positive" "variable"} (:vapor p)) (= "no" (:throttle p))
                          (and method (not= method "DIST-PC-017"))))
      ["conflict" "塔顶 PIC 仍指向冷却水，与选型条件不符，请核实信号。"]
      (not method) ["missing" "尚未指定塔压方案。"]
      (not= "candidate" (:status choice)) ["conflict" "所选方法被排除、条件不足或知识已退回。"]
      (not measurement) ["missing" "未找到唯一的塔顶气相出口，请核对端口。"]
      (and (seq links) (not (contains? targets method))) ["manual" "已有 PIC 信号，人工复核其与选用方法是否一致。"]
      (not (contains? targets method)) ["manual" "人工核对执行机构、辅助回路和工艺连接。"]
      (not expected) ["missing" "缺少相态或塔顶操纵路径，不能生成该回路。"]
      (empty? links) ["missing" (str "缺少塔顶 PIC 至 " expected " 的信号。")]
      (or (not= 1 (count links)) (not= 1 (count ids)) (not= "valve" (:kind (first target-items)))
          (not= expected (:stream_id (first target-items))))
      ["conflict" (str "PIC 控制关系与预期操纵物流不一致 · " expected)]
      :else ["pass" (str measurement " → " expected " 路径匹配，接点与阀型另审。")])))

(defn evaluate [catalog model pid kind]
  (let [profile (get-in model [:engineering_basis :review] {})
        adopted (set (:standards profile)) kb (index catalog)
        pid? (= "pid" kind) units (:units model) streams (:streams model)
        boundary (filter #(or (nil? (:from %)) (nil? (:to %))) streams)
        instruments (filter #(and (= "instrument" (:kind %)) (not= "rejected" (:status %))) (:items pid))
        lines (into {} (map (juxt :stream_id identity) (:lines pid)))
        utility (group-by :unit_id (:utilities pid))
        choices (when (or (:method profile) (:tower profile) (seq (towers model))) (options catalog profile))
        row (fn [id status message objects]
              (let [hard? (and (adopted "STD-01") (#{"ISO-EQ" "ISO-FLOW" "ISO-LOOP"} id))
                    disabled? (rejected? kb id)
                    status (if disabled? "disabled" status)]
                {:id id :status status :message (if disabled? "知识依据已退回，请重新审核。" message)
                 :objects (vec objects)
                 :severity (cond (or (= status "conflict") (and disabled? (or (adopted id) hard? (= "ENG-PC" id)))
                                     (and hard? (= status "missing"))) "blocker"
                                 (= "pass" status) "info" :else "warning")}))
        check (fn [id message errors] (row id (if (seq errors) "missing" "pass") message errors))
        [pc-state pc-message] (control-check model pid profile choices)
        checks (vec
                (concat
                 [(check "ISO-EQ" "设备类型、位号与重号"
                         (distinct (concat (for [u units :when (or (missing? (:tag u)) (#{"other" nil} (:type u)))] (:id u))
                                           (duplicates units :tag))))]
                 (if pid?
                   [(check "ISO-LINE" "工艺管线 DN 与等级，材质、压力等级及管线表另查"
                           (for [{:keys [id]} streams :let [line (lines id)]
                                 :when (or (missing? (:dn line)) (missing? (:pipe_class line)))] id))
                    (check "ISO-LOOP" "在用仪表的功能、位号与重号"
                           (if (seq instruments)
                             (distinct (concat (for [i instruments :when (or (missing? (:tag i)) (missing? (:function i)))] (:id i))
                                               (duplicates instruments :tag))) ["未登记仪表，确认是否适用"]))]
                   [(check "ISO-FLOW" "进出物料方向、名称与质量流量"
                           (concat (when-not (some #(nil? (:from %)) boundary) ["无进口"])
                                   (when-not (some #(nil? (:to %)) boundary) ["无出口"])
                                   (for [s boundary :when (or (missing? (:name s)) (nil? (:mass_flow_kg_h s))
                                                              (and (nil? (:from s)) (nil? (:to s))))] (:id s))))
                    (check "ISO-OP" "边界温度与绝压，代表性另核"
                           (if (seq boundary)
                             (for [s boundary :when (or (nil? (:temperature_k s)) (nil? (:pressure_pa_abs s)))] (:id s))
                             ["无边界记录"]))
                    (row "ISO-ENERGY" "manual" "核对能量方向及介质。以下换热器无完整供回记录，查热集成或其他能源"
                         (for [u units :when (= "heat-exchanger" (:type u))
                               :let [dirs (set (map :direction (filter #(not (missing? (:fluid_code %))) (utility (:id u)))))]
                               :when (not (and (dirs "supply") (dirs "return")))] (:id u)))])
                 (when (seq choices)
                   [(row "ENG-PC" pc-state pc-message (keep profile [:tower :method]))
                    (row "ENG-COND" "manual" "复核冷凝器温区、调量限制、过冷度和布置。" (keep profile [:tower]))
                    (row "ENG-SAFE" "manual" "核对危险性资料、冷源丧失工况、泄放计算书及联锁因果表。" (map :id (:interlocks pid)))])
                 (when (seq (active pid))
                   [(check "ENG-LV" "末端信号来源唯一性，多个来源需复核选择器或超驰说明"
                           (duplicates (active pid) :target_id))])
                 (for [id standards :when (and (adopted id) (not (professional/editions id)))]
                   (case id
                     "STD-10" (if (and pid? (seq (active pid)))
                                (check id "信号类型和起止端子抽查，过程控制需求另核"
                                       (for [s (active pid) :when (some #(missing? (get-in s [:details %]))
                                                                        [:signal_type :source_terminal :target_terminal])] (:id s)))
                                (row id "manual" "请结合 P&ID 与仪表清单核实适用性。" []))
                     "STD-09" (row id "manual" "对照安全信息目录核实资料版本、风险与变更。" [(:source profile)])
                     (row id "manual" (get-in kb [id :active (if pid? :pid :pfd)]) [])))))]
    (let [extra (professional/evaluate catalog model pid profile kind)]
      {:version version :kind kind :profile profile :choices choices
       :checks (into checks (:checks extra)) :professional (dissoc extra :checks)})))

(defn preview-drawing [catalog model pid profile]
  (let [plan (drawing-plan model pid profile)
        updated (generate pid plan profile "preview" 1)
        analysis (evaluate catalog (assoc-in model [:engineering_basis :review] profile) updated "pid")
        check (first (filter #(= "ENG-PC" (:id %)) (:checks analysis)))]
    (assoc plan :ready (boolean (and (:to plan) (not (:existing plan)) (= "pass" (:status check))
                                    (not-any? #(and (professional/editions (:id %)) (= "blocker" (:severity %))) (:checks analysis)))))))

(defn issues [{:keys [checks]} sheet-id]
  (for [{:keys [severity id message objects]} checks :when (not= "info" severity)]
    {:code (str "REVIEW_" id) :severity severity :entity (or (first objects) sheet-id)
     :message (str id " · " message (when (seq objects) (str " · " (str/join "、" (take 8 objects)))))}))

(defn- references [catalog {:keys [checks profile choices]}]
  (let [by-id (index checks) selected (:method profile)]
    (for [{:keys [id active] :as entry} catalog
          :let [check (by-id id)]
          :when (or check (= selected id) (= "STD-01" id)
                    (some #(and (= id (:id %)) (= "candidate" (:status %))) choices))]
      (merge (select-keys entry [:id :type :category :url]) active
             {:builtin_source (get-in entry [:original :source])
              :usage (cond (= id selected) "图页选型 · 待审核" check "工程初筛" (= "STD-01" id) "检查参考" :else "条件匹配 · 未选定")
              :objects (vec (:objects check))}))))

(defn merge-refs [catalog analysis refs]
  (let [rows (index (references catalog analysis))
        hits (set (map :id refs))]
    (into (mapv (fn [{:keys [id] :as ref}]
                  (if-let [extra (rows id)]
                    (-> ref (update :usage str " · " (:usage extra)) (update :objects into (:objects extra)))
                    ref)) refs)
          (for [id (sort (keys rows)) :when (not (hits id))] (rows id)))))
