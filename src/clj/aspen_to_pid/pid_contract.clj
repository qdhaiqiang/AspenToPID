(ns aspen-to-pid.pid-contract
  "校验 P0 P&ID 候选及其版本间的审核状态。"
  (:require [clojure.set :as set] [clojure.string :as str]))

(defn- text-within?
  "校验非空长度受限文本。"
  [v limit]
  (and (string? v) (not (str/blank? v)) (<= (count v) limit)))

(defn- point?
  "校验 P&ID 符号的可选位置。"
  [p]
  (or (nil? p)
      (and (map? p) (= #{"x" "y"} (set (keys p)))
           (every? #(and (number? %) (Double/isFinite (double %)) (<= -1000000 % 1000000))
                   [(get p "x") (get p "y")]))))

(defn- pfd-anchor?
  "校验对象在线路上的比例及法向偏移；阀门必须位于管线中心。"
  [kind anchor]
  (or (nil? anchor)
      (and (map? anchor) (= #{"distance" "offset"} (set (keys anchor)))
           (let [distance (get anchor "distance") offset (get anchor "offset")]
             (and (number? distance) (Double/isFinite (double distance)) (<= 0 distance 1)
                  (number? offset) (Double/isFinite (double offset)) (<= -1000 offset 1000)
                  (or (not= kind "valve") (zero? offset)))))))

(defn- equipment-anchor? [unit-ids kind anchor]
  (or (nil? anchor)
      (and (= kind "instrument") (map? anchor)
           (= #{"unit_id" "side" "fraction" "dx" "dy"} (set (keys anchor)))
           (contains? unit-ids (get anchor "unit_id"))
           (contains? #{"left" "right" "top" "bottom"} (get anchor "side"))
           (every? #(and (number? %) (Double/isFinite (double %)))
                   [(get anchor "fraction") (get anchor "dx") (get anchor "dy")])
           (<= 0 (get anchor "fraction") 1)
           (<= -1000 (get anchor "dx") 1000)
           (<= -1000 (get anchor "dy") 1000))))

(defn- item?
  "校验候选对象、来源物流和审核字段。"
  [stream-ids unit-ids item]
  (let [status (get item "status") tag (get item "tag") reviewer (get item "reviewer")]
    (and (map? item)
         (set/subset? #{"id" "kind" "stream_id" "function" "tag" "status" "reviewer" "note" "position"} (set (keys item)))
         (set/subset? (set (keys item)) #{"id" "kind" "stream_id" "function" "tag" "status" "reviewer" "note" "position" "specification" "specification_basis" "pfd_anchor" "equipment_anchor" "symbol_code" "symbol"})
         (let [specification (get item "specification") basis (get item "specification_basis")]
           (or (and (nil? specification) (nil? basis))
               (and (text-within? specification 500) (text-within? basis 500))))
         (string? (get item "id")) (boolean (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,99}" (get item "id")))
         (contains? #{"valve" "instrument"} (get item "kind"))
         (pfd-anchor? (get item "kind") (get item "pfd_anchor"))
         (equipment-anchor? unit-ids (get item "kind") (get item "equipment_anchor"))
         (not (and (get item "pfd_anchor") (get item "equipment_anchor")))
         (let [code (get item "symbol_code")]
           (or (nil? code) (and (= "instrument" (get item "kind")) (string? code)
                                (boolean (re-matches #"[A-Za-z0-9-]{1,12}" code)))))
         (let [symbol (get item "symbol")]
           (or (nil? symbol)
               (and (map? symbol) (= #{"file" "name"} (set (keys symbol)))
                    (contains? #{1 2} (get symbol "file"))
                    (string? (get symbol "name")) (<= 1 (count (get symbol "name")) 100)
                    (or (not= symbol {"file" 1 "name" "蒸汽疏水阀"})
                        (and (= "valve" (get item "kind"))
                             (str/starts-with? (or (get item "stream_id") "") "utility:"))))))
         (contains? stream-ids (get item "stream_id"))
         (text-within? (get item "function") 100)
         (or (nil? tag) (text-within? tag 80))
         (contains? #{"proposed" "confirmed" "rejected" "needs-review"} status)
         (if (contains? #{"confirmed" "rejected"} status) (text-within? reviewer 100) (nil? reviewer))
         (string? (get item "note")) (<= (count (get item "note")) 500)
         (point? (get item "position")))))

(defn- fold-id [id]
  (when (string? id) (.toLowerCase ^String id java.util.Locale/ROOT)))

(defn- signal-details? [details]
  (let [fields ["signal_type" "source_terminal" "target_terminal"]]
    (and (map? details) (= #{"signal_type" "source_terminal" "target_terminal" "basis"} (set (keys details)))
         (every? #(or (nil? (get details %)) (text-within? (get details %) 100)) fields)
         (some #(some? (get details %)) fields)
         (text-within? (get details "basis") 500))))

(defn- valid-signals? [items signals]
  (let [signals (if (vector? signals) signals ::invalid)
        candidates (into {} (map (juxt #(get % "id") identity) items))
        ids (when (vector? signals) (map #(fold-id (get % "id")) signals))
        active-pairs (for [signal (if (vector? signals) signals []) :when (= "draft" (get signal "state"))]
                       [(fold-id (get signal "source_id")) (fold-id (get signal "target_id"))])]
    (and (vector? signals) (<= (count signals) 600)
         (or (empty? signals) (= (count items) (count (set (map #(fold-id (get % "id")) items)))))
         (= (count ids) (count (set ids))) (= (count active-pairs) (count (set active-pairs)))
         (every? (fn [signal]
                   (let [source (get candidates (get signal "source_id"))
                         target (get candidates (get signal "target_id"))
                         state (get signal "state") withdrawal (get signal "withdrawal_basis")]
                     (and (map? signal)
                          (set/subset? #{"id" "source_id" "target_id" "basis" "state" "withdrawal_basis"} (set (keys signal)))
                          (set/subset? (set (keys signal)) #{"id" "source_id" "target_id" "basis" "state" "withdrawal_basis" "details"})
                          (or (not (contains? signal "details")) (signal-details? (get signal "details")))
                          (string? (get signal "id")) (boolean (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,99}" (get signal "id")))
                          source target (not= (fold-id (get signal "source_id")) (fold-id (get signal "target_id")))
                          (text-within? (get signal "basis") 500)
                          (case state
                            "draft" (and (nil? withdrawal) (not= "rejected" (get source "status"))
                                         (not= "rejected" (get target "status")))
                            "withdrawn" (text-within? withdrawal 500)
                            false)))) signals))))

(defn- signal-transition-error [old-pid new-pid]
  (let [old-version (get old-pid "schema_version") next-version (get new-pid "schema_version")
        before (get old-pid "signals" []) after (get new-pid "signals" [])
        old-by-id (into {} (map (juxt #(get % "id") identity) before))
        next-by-id (into {} (map (juxt #(get % "id") identity) after))
        old-items (into {} (map (juxt #(get % "id") identity) (get old-pid "items")))
        next-items (into {} (map (juxt #(get % "id") identity) (get new-pid "items")))
        affected (set (mapcat (fn [signal] (when (not= signal (get old-by-id (get signal "id")))
                                             [(get signal "source_id") (get signal "target_id")])) after))]
    (cond
      (and (= "0.4.0" old-version) (not= "0.4.0" next-version)) "已有公用工程候选不能降级或清空"
      (and (= "0.3.0" old-version) (contains? #{"0.1.0" "0.2.0"} next-version)) "已有管线号字段不能降级或清空"
      (and (= "0.2.0" old-version) (= "0.1.0" next-version)) "已有信号关系不能降级或清空"
      (some #(not (contains? next-by-id (get % "id"))) before) "已有信号关系不能删除，请撤回并保留记录"
      (some (fn [old]
              (let [new (get next-by-id (get old "id"))]
                (or (not= (select-keys old ["id" "source_id" "target_id" "basis" "details"])
                          (select-keys new ["id" "source_id" "target_id" "basis" "details"]))
                    (and (= "withdrawn" (get old "state")) (not= old new))))) before)
      "信号关系的身份和依据不可改写；撤回后须以新身份重新创建"
      (some #(and (not (contains? old-by-id (get % "id"))) (not= "draft" (get % "state"))) after)
      "新增信号关系须先保存为草稿"
      (some (fn [id] (and (contains? #{"confirmed" "rejected"} (get-in old-items [id "status"]))
                          (not= "needs-review" (get-in next-items [id "status"])))) affected)
      "信号关系变更影响已决定候选，请先将相关候选退回待复核"
      (some #(contains? #{"confirmed" "rejected"} (get-in next-items [% "status"])) affected)
      "信号关系变更须先保存待审核候选，再记录审核决定"
      :else nil)))

(defn- line?
  "校验一条物流的管线号字段：至少填写一项，且须附依据。"
  [stream-ids line]
  (let [fields ["fluid_code" "dn" "pipe_class" "insulation"]]
    (and (map? line)
         (set/subset? (set (keys line)) #{"stream_id" "fluid_code" "dn" "pipe_class" "insulation" "basis"})
         (contains? stream-ids (get line "stream_id"))
         (some #(text-within? (get line %) 100) fields)
         (every? #(or (nil? (get line %)) (text-within? (get line %) 100)) fields)
         (text-within? (get line "basis") 500))))

(defn- valid-lines?
  "管线号字段按物流唯一；缺失字段保持待定，不虚构。"
  [stream-ids lines]
  (and (vector? lines) (<= (count lines) 300)
       (every? #(line? stream-ids %) lines)
       (= (count lines) (count (set (map #(get % "stream_id") lines))))))

(defn- utility?
  "校验公用工程候选：介质代号、关联设备和依据必填；仅声明关联，不代表接管。"
  [unit-ids utility]
  (and (map? utility)
       (set/subset? (set (keys utility)) #{"id" "fluid_code" "unit_id" "basis" "position" "direction" "tap" "kind" "valve_offset" "tag" "destination"})
       (let [direction (get utility "direction") tap (get utility "tap")]
         (or (and (nil? direction) (nil? tap))
             (and (contains? #{"supply" "return"} direction)
                  (map? tap) (= #{"side" "fraction"} (set (keys tap)))
                  (contains? #{"left" "right" "top" "bottom"} (get tap "side"))
                  (number? (get tap "fraction")) (Double/isFinite (double (get tap "fraction")))
                  (<= 0.05 (get tap "fraction") 0.95))))
       (let [kind (get utility "kind") offset (get utility "valve_offset")]
         (or (and (nil? kind) (nil? offset) (nil? (get utility "tag")) (nil? (get utility "destination")))
             (and (= "relief" kind) (= "return" (get utility "direction"))
                  (or (nil? (get utility "destination")) (text-within? (get utility "destination") 24))
                  (or (nil? (get utility "tag")) (text-within? (get utility "tag") 80))
                  (map? offset) (= #{"x" "y"} (set (keys offset)))
                  (every? #(and (number? %) (Double/isFinite (double %)) (<= -1000 % 1000))
                          [(get offset "x") (get offset "y")]))))
       (string? (get utility "id")) (boolean (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,99}" (get utility "id")))
       (string? (get utility "fluid_code")) (boolean (re-matches #"[A-Za-z0-9][A-Za-z0-9-]{0,19}" (get utility "fluid_code")))
       (contains? unit-ids (get utility "unit_id"))
       (text-within? (get utility "basis") 500)
       (point? (get utility "position"))))

(defn- valid-utilities?
  "公用工程候选按 ID 唯一；关联设备必须存在，不虚构接管。"
  [model utilities]
  (let [unit-ids (set (map #(get % "id") (get model "units")))]
    (and (vector? utilities) (<= (count utilities) 300)
         (every? #(utility? unit-ids %) utilities)
         (= (count utilities) (count (set (map #(get % "id") utilities)))))))

(defn- valid-interlocks? [model pid]
  (let [rows (get pid "interlocks")
        items (into {} (map (juxt #(get % "id") identity) (get pid "items")))
        units (into {} (map (juxt #(get % "id") identity) (get model "units")))
        utilities (set (map #(get % "id") (get pid "utilities")))
        tags (map #(get % "tag") (concat rows (get pid "items") (get pid "utilities") (get model "units")))
        tag-counts (frequencies (map str/upper-case (filter string? tags)))
        valid-effect? (fn [effect]
                        (let [id (get effect "id") item (get items id)]
                          (and (map? effect) (= #{"id" "kind" "action"} (set (keys effect)))
                               (case (get effect "kind")
                                 "valve" (and (= "valve" (get item "kind")) (not= "rejected" (get item "status"))
                                              (= "close" (get effect "action")))
                                 "pump" (and (= "pump" (get-in units [id "type"])) (= "stop" (get effect "action")))
                                 false))))]
    (and (vector? rows) (<= (count rows) 32)
         (= (count rows) (count (set (map #(get % "id") rows))))
         ;; Compare new cause tags against all existing devices, without changing
         ;; the legacy contract for unrelated equipment with duplicate tags.
         (every? #(and (string? (get % "tag")) (= 1 (get tag-counts (str/upper-case (get % "tag"))))) rows)
         (every? (fn [row]
                   (let [effects (get row "effects") id (get row "source_id") sensor (get items (get row "sensor_id"))]
                     (and (map? row) (= #{"id" "tag" "cause" "basis" "source_kind" "source_id" "effects"} (disj (set (keys row)) "sensor_id"))
                          (or (not (contains? row "sensor_id"))
                              (and (= "instrument" (get sensor "kind")) (not= "rejected" (get sensor "status"))
                                   (case (get row "source_kind")
                                     "unit" (= id (get-in sensor ["equipment_anchor" "unit_id"]))
                                     "utility" (= (str "utility:" id) (get sensor "stream_id")) false)))
                          (text-within? (get row "id") 100) (text-within? (get row "tag") 80)
                          (text-within? (get row "cause") 100) (text-within? (get row "basis") 500)
                          (case (get row "source_kind")
                            "unit" (contains? units id) "utility" (contains? utilities id) "manual" (nil? id) false)
                          (vector? effects) (<= (count effects) 24)
                          (= (count effects) (count (set (map #(select-keys % ["kind" "id"]) effects))))
                          (every? valid-effect? effects)))) rows))))

(defn- valid-pump-stations? [model pid]
  (let [stations (get pid "pump_stations")
        switches ["standby" "filter" "minimum_flow" "closed_vent" "closed_drain"]
        names (set (for [train ["A" "B"] element ["pump" "inlet" "strainer" "check" "outlet" "recycle" "vent" "drain"]]
                     (str train "-" element)))
        streams (into {} (map (juxt #(get % "id") identity) (get model "streams")))
        pumps (set (map #(get % "id") (filter #(= "pump" (get % "type")) (get model "units"))))
        used (set (keep #(some-> (get % "tag") str/upper-case)
                        (concat (get model "units") (get model "streams") (get pid "items")
                                (get pid "utilities") (get pid "interlocks"))))]
    (and (vector? stations) (<= (count stations) 24)
         (= (count stations) (count (set (map #(get % "unit_id") stations))))
         (every? (fn [station]
                   (let [uid (get station "unit_id") tags (get station "tags")]
                     (and (map? station)
                          (= (into #{"unit_id" "inlet" "outlet" "tags" "basis"} switches) (disj (set (keys station)) "thermal_relief" "return_unit_id"))
                          (or (not (contains? station "thermal_relief")) (boolean? (get station "thermal_relief")))
                          (every? #(boolean? (get station %)) switches)
                          (contains? pumps uid)
                          (or (not (contains? station "return_unit_id"))
                              (some #(and (= (get % "id") (get station "return_unit_id"))
                                          (= "distillation-column" (get % "type"))) (get model "units")))
                          (= uid (get-in streams [(get station "inlet") "to" "unit_id"]))
                          (= uid (get-in streams [(get station "outlet") "from" "unit_id"]))
                          (text-within? (get station "basis") 500)
                          (map? tags) (= (if (contains? station "thermal_relief") (conj names "A-thermal" "B-thermal") names) (set (keys tags)))
                          (every? #(and (string? %) (re-matches #"[A-Za-z0-9][A-Za-z0-9._/-]{0,23}" %)) (vals tags)))))
                 stations)
         (let [tags (map str/upper-case (mapcat #(vals (get % "tags")) stations))]
           (and (= (count tags) (count (set tags))) (not-any? used tags))))))

(defn valid-pid?
  "nil 代表尚未生成；校验非空 P&ID 的候选和位号唯一性。"
  [model pid]
  (or (nil? pid)
      (let [items (get pid "items") stream-ids (set (map #(get % "id") (get model "streams")))
            item-stream-ids (into stream-ids (for [utility (get pid "utilities")
                                                   :when (and (get utility "direction") (get utility "tap"))]
                                               (str "utility:" (get utility "id"))))
            ids (map #(get % "id") items)
            tags (map #(str/lower-case (str/trim (get % "tag")))
                      (filter #(get % "tag") (concat items (filter #(= "relief" (get % "kind")) (get pid "utilities" [])))))]
        (and (map? pid)
             (case (get pid "schema_version")
               "0.1.0" (= #{"schema_version" "source_version" "items"} (set (keys pid)))
               "0.2.0" (and (= #{"schema_version" "source_version" "items" "signals"} (set (keys pid)))
                            (valid-signals? items (get pid "signals")))
               "0.3.0" (and (= #{"schema_version" "source_version" "items" "signals" "lines"} (set (keys pid)))
                            (valid-signals? items (get pid "signals"))
                            (valid-lines? stream-ids (get pid "lines")))
               "0.4.0" (and (= #{"schema_version" "source_version" "items" "signals" "lines" "utilities"} (disj (set (keys pid)) "interlocks" "pump_stations"))
                            (or (not (contains? pid "pump_stations")) (valid-pump-stations? model pid))
                            (or (not (contains? pid "interlocks")) (valid-interlocks? model pid))
                            (valid-signals? items (get pid "signals"))
                            (valid-lines? stream-ids (get pid "lines"))
                            (valid-utilities? model (get pid "utilities")))
               false)
             (integer? (get pid "source_version")) (pos? (get pid "source_version"))
             (vector? items) (<= (count items) 600)
             (every? #(item? item-stream-ids (set (map (fn [unit] (get unit "id")) (get model "units"))) %) items)
             (= (count ids) (count (set ids))) (= (count tags) (count (set tags)))))))

(defn
 transition-error
 "保护已审核候选：关联工艺或工程语义变化后必须重新审核。"
 [before after expected-version]
 (let
  [old-pid
   (get before "pid")
   new-pid
   (get after "pid")
   prior
   (into
    {}
    (map
     (juxt (fn* [%1] (get %1 "id")) identity)
     (get old-pid "items")))
   decided
   (filter
    (fn* [%1] (contains? #{"rejected" "confirmed"} (get %1 "status")))
    (get new-pid "items"))]
  (cond
   (and
    (nil? old-pid)
    new-pid
    (not= expected-version (get new-pid "source_version")))
   "P&ID 候选基线版本与当前图纸版本不一致"
   (and
    old-pid
    new-pid
    (not=
     (get old-pid "source_version")
     (get new-pid "source_version")))
   "不能修改已有 P&ID 候选的基线版本"
   (and old-pid (nil? new-pid))
   "已有 P&ID 候选不能通过普通保存清空；请保留其审核记录"
   (signal-transition-error old-pid new-pid)
   (signal-transition-error old-pid new-pid)
   (some (fn [[id old]]
           (let [next (first (filter #(= id (get % "id")) (get new-pid "items")))]
             (and (get old "pfd_anchor") (nil? (get next "pfd_anchor"))))) prior)
   "不能通过普通保存移除已有阀门或仪表的管线绑定"
   (some (fn [[id old]]
           (let [next (first (filter #(= id (get % "id")) (get new-pid "items")))]
             (and (get old "equipment_anchor") (nil? (get next "equipment_anchor"))))) prior)
   "不能通过普通保存移除已有仪表的设备绑定"
   (and
    old-pid
    new-pid
    (not
     (set/subset?
      (set (keys prior))
      (set (map (fn* [%1] (get %1 "id")) (get new-pid "items"))))))
   "已有候选不能直接删除，请审核拒绝以保留记录"
   (and (not= (let [model (get before "case") rules (dissoc (get model "drawing_rules" {}) "cad_route_streams" "pid_cad_route_streams")]
                 (cond-> (dissoc model "drawing_rules") (seq rules) (assoc "drawing_rules" rules)))
               (let [model (get after "case") rules (dissoc (get model "drawing_rules" {}) "cad_route_streams" "pid_cad_route_streams")]
                 (cond-> (dissoc model "drawing_rules") (seq rules) (assoc "drawing_rules" rules)))) (seq decided))
   "工艺数据已变化，请将已审核候选退回待复核后保存"
   (some
    (fn
     [item]
     (let
      [old (get prior (get item "id"))]
      (or
       (nil? old)
       (not=
        (merge
         {"specification" nil, "specification_basis" nil, "pfd_anchor" nil, "equipment_anchor" nil, "symbol_code" nil, "symbol" nil}
         (select-keys
          old
          ["kind"
           "stream_id"
           "function"
           "tag"
           "note"
           "specification"
           "specification_basis"
           "pfd_anchor"
           "equipment_anchor"
           "symbol_code"
           "symbol"]))
        (merge
         {"specification" nil, "specification_basis" nil, "pfd_anchor" nil, "equipment_anchor" nil, "symbol_code" nil, "symbol" nil}
         (select-keys
          item
          ["kind"
           "stream_id"
           "function"
           "tag"
           "note"
           "specification"
           "specification_basis"
           "pfd_anchor"
           "equipment_anchor"
           "symbol_code"
           "symbol"]))))))
    decided)
   "候选尚未保存或工程语义发生变化，请先保存待审核或待复核版本，再记录审核决定"
   :else
   nil)))
