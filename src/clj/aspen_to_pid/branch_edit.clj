(ns aspen-to-pid.branch-edit
  "仅在内存预览用户显式选择的支路变更；不写入版本。"
  (:require [aspen-to-pid.branch-topology :as topology]
            [aspen-to-pid.contract :as contract]
            [clojure.data.json :as json]
            [clojure.set :as set]
            [clojure.string :as str]))

(defn- invalid! [message] (throw (ex-info message {:error/code :invalid})))
(defn- id? [x] (and (string? x) (boolean (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" x))))
(defn- nonblank? [x limit] (and (string? x) (not (str/blank? x)) (<= (count x) limit)))
(defn- fold [s] (.toLowerCase ^String s java.util.Locale/ROOT))
(defn- keys-exact? [value expected] (and (map? value) (= expected (set (keys value)))))

(defn- ensure-new-id! [items id label]
  (when-not (id? id) (invalid! (str label " ID 无效")))
  (when (some #(= (fold id) (fold (get % "id"))) items)
    (invalid! (str label " ID 已存在或仅大小写不同"))))

(defn- provenance-present? [item field]
  (let [record (get-in item ["field_provenance" field]) origin (get record "origin")]
    (and (map? record)
         (or (= origin "unknown")
             (and (contains? #{"aspen-export" "manual" "calculation" "imported" "assumption" "synthetic"} origin)
                  (nonblank? (get record "source_reference") 500))))))

(defn- manual-source [stream side reason]
  (let [previous (get-in stream ["field_provenance" side])
        original-json (if (contains? previous "original_json") (get previous "original_json") (json/write-str (get stream side)))
        original-origin (or (get previous "original_origin") (get previous "origin") "unknown")
        original-source (if (contains? previous "original_origin")
                          (get previous "original_source_reference") (get previous "source_reference"))]
    (when-not (and (string? original-json)
                   (<= (count original-json) (if (= side "mass_fractions") contract/branch-composition-original-json-limit 2000)))
      (invalid! "原始值过长，无法完整记录"))
    (cond-> {"origin" "manual" "source_reference" reason "original_json" original-json "original_origin" original-origin}
      (string? original-source) (assoc "original_source_reference" original-source))))

(defn- manual-scalar-source [stream field reason]
  (let [previous (get-in stream ["field_provenance" field])
        original (cond (contains? previous "original_json") {"original_json" (get previous "original_json")}
                       (contains? previous "original_value") {"original_value" (get previous "original_value")}
                       :else {"original_value" (get stream field)})
        original-origin (or (get previous "original_origin") (get previous "origin") "unknown")
        original-source (if (contains? previous "original_origin")
                          (get previous "original_source_reference") (get previous "source_reference"))]
    (cond-> (merge {"origin" "manual" "source_reference" reason "original_origin" original-origin} original)
      (string? original-source) (assoc "original_source_reference" original-source))))

(defn- manual-composition-source [stream reason]
  (let [previous (get-in stream ["field_provenance" "mass_fractions"])
        stream (if (and (contains? previous "original_value") (not (contains? previous "original_json")))
                 (assoc-in stream ["field_provenance" "mass_fractions" "original_json"] (json/write-str (get previous "original_value")))
                 stream)]
    (manual-source stream "mass_fractions" reason)))

(defn- apply-one [{:keys [candidate changes reserved-junctions reserved-ports]} operation]
  (when-not (map? operation) (invalid! "支路操作格式无效"))
  (case (get operation "action")
    "add-junction"
    (let [junction (get operation "junction") id (get junction "id")]
      (when-not (keys-exact? operation #{"action" "junction"}) (invalid! "新增连接点字段无效"))
      (ensure-new-id! (get candidate "junctions") id "连接点")
      (when (contains? reserved-junctions (fold id)) (invalid! "同次预览中已使用的连接点 ID 不能重新作为新身份"))
      (let [ports (get junction "ports")]
        (when-not (and (vector? ports) (<= 1 (count ports) 40)
                       (every? #(and (keys-exact? % #{"id" "direction"}) (id? (get % "id"))
                                     (contains? #{"in" "out"} (get % "direction"))) ports)
                       (= (count ports) (count (set (map #(fold (get % "id")) ports)))))
          (invalid! "连接点端口格式无效或身份重复")))
      {:reserved-junctions (conj reserved-junctions (fold id))
       :reserved-ports (assoc reserved-ports (fold id) (set (map #(fold (get % "id")) (get junction "ports"))))
       :candidate (update candidate "junctions" conj junction)
       :changes (conj changes {:action "add-junction" :id id :before nil :after junction})})

    "rename-junction"
    (let [id (get operation "id") new-name (get operation "name") reason (get operation "reason")
          index (first (keep-indexed #(when (= id (get %2 "id")) %1) (get candidate "junctions")))
          junction (when (some? index) (get-in candidate ["junctions" index]))]
      (when-not (keys-exact? operation #{"action" "id" "name" "reason"}) (invalid! "修改连接点名称字段无效"))
      (when-not (and junction (nonblank? new-name 200) (nonblank? reason 500))
        (invalid! "修改名称须明确连接点、新名称和修改依据"))
      (when (= new-name (get junction "name")) (invalid! "连接点名称没有变化"))
      {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
       :candidate (assoc-in candidate ["junctions" index "name"] new-name)
       :changes (conj changes {:action "rename-junction" :id id :before (get junction "name") :after new-name :reason reason})})

    "change-object-label"
    (let [kind (get operation "kind") id (get operation "id") field (get operation "field")
          value (get operation "value") reason (get operation "reason")
          collection (case kind "unit" "units" "stream" "streams" nil)
          index (when collection (first (keep-indexed #(when (= id (get %2 "id")) %1) (get candidate collection))))
          item (when (some? index) (get-in candidate [collection index])) prior (get item field)
          previous-source (get-in item ["field_provenance" field])]
      (when-not (keys-exact? operation #{"action" "kind" "id" "field" "value" "reason"}) (invalid! "修改名称或位号字段无效"))
      (when-not (and item (contains? #{"name" "tag"} field) (nonblank? reason 500)
                     (or (and (= field "tag") (nil? value))
                         (and (nonblank? value (if (= field "name") 200 80)) (= value (str/trim value))
                              (not (re-find #"[\r\n\p{Cntrl}]" value)))))
        (invalid! "请选择设备或物流，填写有效名称或位号及修改依据"))
      (when (= prior value) (invalid! "名称或位号没有变化"))
      (let [source (manual-source item field reason)]
        {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
         :candidate (-> candidate (assoc-in [collection index field] value)
                        (assoc-in [collection index "field_provenance" field] source))
         :changes (conj changes {:action "change-object-label" :kind kind :id id :field field :before prior :after value
                                 :before_source previous-source :after_source source :reason reason})}))

    "remove-junction"
    (let [id (get operation "id") reason (get operation "reason") junction (first (filter #(= id (get % "id")) (get candidate "junctions")))]
      (when-not (keys-exact? operation #{"action" "id" "reason"}) (invalid! "删除连接点字段无效"))
      (when-not (and junction (nonblank? reason 500)) (invalid! "删除连接点须明确对象和修改依据"))
      (when (some (fn [stream] (some #(= id (get-in stream [% "junction_id"])) ["from" "to"])) (get candidate "streams"))
        (invalid! "连接点仍有物流连接，请先明确调整端点"))
      {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
       :candidate (update candidate "junctions" #(filterv (fn [x] (not= id (get x "id"))) %))
       :changes (conj changes {:action "remove-junction" :id id :before junction :after nil :reason reason})})

    "add-junction-port"
    (let [junction-id (get operation "junction_id") port (get operation "port") reason (get operation "reason")
          index (first (keep-indexed #(when (= junction-id (get %2 "id")) %1) (get candidate "junctions")))
          junction (when (some? index) (get-in candidate ["junctions" index])) id (get port "id")]
      (when-not (keys-exact? operation #{"action" "junction_id" "port" "reason"}) (invalid! "新增端口操作字段无效"))
      (when-not (and junction (nonblank? reason 500) (keys-exact? port #{"id" "direction"})
                     (id? id) (contains? #{"in" "out"} (get port "direction")))
        (invalid! "新增端口须明确连接点、端口、方向和修改依据"))
      (when (>= (count (get junction "ports")) 40) (invalid! "连接点端口数量已达上限"))
      (when (contains? (get reserved-ports (fold junction-id) #{}) (fold id))
        (invalid! "同次预览中已使用的端口 ID 不能重新作为新身份"))
      {:reserved-junctions reserved-junctions
       :reserved-ports (update reserved-ports (fold junction-id) (fnil conj #{}) (fold id))
       :candidate (update-in candidate ["junctions" index "ports"] conj port)
       :changes (conj changes {:action "add-junction-port" :junction_id junction-id :id id :before nil :after port :reason reason})})

    "change-junction-port-direction"
    (let [junction-id (get operation "junction_id") id (get operation "id") direction (get operation "direction") reason (get operation "reason")
          junction-index (first (keep-indexed #(when (= junction-id (get %2 "id")) %1) (get candidate "junctions")))
          junction (when (some? junction-index) (get-in candidate ["junctions" junction-index]))
          port-index (first (keep-indexed #(when (= id (get %2 "id")) %1) (get junction "ports")))
          port (when (some? port-index) (get-in junction ["ports" port-index]))]
      (when-not (keys-exact? operation #{"action" "junction_id" "id" "direction" "reason"})
        (invalid! "修改端口方向字段无效"))
      (when-not (and port (contains? #{"in" "out"} direction) (nonblank? reason 500))
        (invalid! "修改方向须明确连接点、端口、新方向和依据"))
      (when (= direction (get port "direction")) (invalid! "端口方向没有变化"))
      (when (some (fn [stream] (some #(and (= junction-id (get-in stream [% "junction_id"]))
                                          (= id (get-in stream [% "port_id"]))) ["from" "to"]))
                  (get candidate "streams"))
        (invalid! "端口仍有物流连接，请先明确调整端点"))
      {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
       :candidate (assoc-in candidate ["junctions" junction-index "ports" port-index "direction"] direction)
       :changes (conj changes {:action "change-junction-port-direction" :junction_id junction-id :id id
                               :before (get port "direction") :after direction :reason reason})})

    "remove-junction-port"
    (let [junction-id (get operation "junction_id") id (get operation "id") reason (get operation "reason")
          index (first (keep-indexed #(when (= junction-id (get %2 "id")) %1) (get candidate "junctions")))
          junction (when (some? index) (get-in candidate ["junctions" index]))
          port (first (filter #(= id (get % "id")) (get junction "ports")))]
      (when-not (keys-exact? operation #{"action" "junction_id" "id" "reason"}) (invalid! "删除端口操作字段无效"))
      (when-not (and port (nonblank? reason 500)) (invalid! "删除端口须明确连接点、端口和修改依据"))
      (when (<= (count (get junction "ports")) 1) (invalid! "连接点至少须保留一个端口"))
      (when (some (fn [stream] (some #(and (= junction-id (get-in stream [% "junction_id"]))
                                          (= id (get-in stream [% "port_id"]))) ["from" "to"]))
                  (get candidate "streams"))
        (invalid! "端口仍有物流连接，请先明确调整端点"))
      {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
       :candidate (update-in candidate ["junctions" index "ports"] #(filterv (fn [x] (not= id (get x "id"))) %))
       :changes (conj changes {:action "remove-junction-port" :junction_id junction-id :id id :before port :after nil :reason reason})})

    "add-unit"
    (let [unit (get operation "unit") id (get unit "id")
          fields (cond-> ["name" "type"] (some? (get unit "tag")) (conj "tag"))]
      (when-not (keys-exact? operation #{"action" "unit"}) (invalid! "新增设备字段无效"))
      (ensure-new-id! (get candidate "units") id "设备")
      (when-not (and (every? #(provenance-present? unit %) fields)
                     (every? #(provenance-present? % "side") (get unit "ports")))
        (invalid! "新增设备及端口位置须显式声明来源"))
      {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
       :candidate (update candidate "units" conj unit)
       :changes (conj changes {:action "add-unit" :id id :before nil :after unit})})

    "add-unit-port"
    (let [unit-id (get operation "unit_id") port (get operation "port") reason (get operation "reason")
          index (first (keep-indexed #(when (= unit-id (get %2 "id")) %1) (get candidate "units")))
          unit (when (some? index) (get-in candidate ["units" index]))]
      (when-not (keys-exact? operation #{"action" "unit_id" "port" "reason"}) (invalid! "新增设备端口操作字段无效"))
      (when-not (and unit (keys-exact? port #{"id" "direction" "side"}) (id? (get port "id"))
                     (contains? #{"in" "out"} (get port "direction"))
                     (contains? #{"left" "right" "top" "bottom"} (get port "side")) (nonblank? reason 500))
        (invalid! "新增设备端口须明确设备、端口、方向、图面位置和依据"))
      (ensure-new-id! (get unit "ports") (get port "id") "设备端口")
      (let [with-source (assoc port "field_provenance" {"side" {"origin" "manual" "source_reference" reason}})]
        {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
         :candidate (update-in candidate ["units" index "ports"] conj with-source)
         :changes (conj changes {:action "add-unit-port" :unit_id unit-id :id (get port "id") :before nil :after with-source :reason reason})}))

    "change-unit-port"
    (let [unit-id (get operation "unit_id") id (get operation "id") direction (get operation "direction")
          side (get operation "side") reason (get operation "reason")
          unit-index (first (keep-indexed #(when (= unit-id (get %2 "id")) %1) (get candidate "units")))
          unit (when (some? unit-index) (get-in candidate ["units" unit-index]))
          port-index (first (keep-indexed #(when (= id (get %2 "id")) %1) (get unit "ports")))
          port (when (some? port-index) (get-in unit ["ports" port-index]))
          occupied? (some (fn [stream] (some #(and (= unit-id (get-in stream [% "unit_id"])) (= id (get-in stream [% "port_id"]))) ["from" "to"])) (get candidate "streams"))]
      (when-not (keys-exact? operation #{"action" "unit_id" "id" "direction" "side" "reason"}) (invalid! "修改设备端口操作字段无效"))
      (when-not (and port (contains? #{"in" "out"} direction) (contains? #{"left" "right" "top" "bottom"} side) (nonblank? reason 500))
        (invalid! "修改设备端口须明确设备、端口、新方向、图面位置和依据"))
      (when (and (= direction (get port "direction")) (= side (get port "side"))) (invalid! "设备端口没有变化"))
      (when (and occupied? (not= direction (get port "direction"))) (invalid! "设备端口仍有物流连接，请先明确调整端点再修改方向"))
      (let [updated (cond-> (assoc port "direction" direction "side" side)
                      (not= side (get port "side")) (assoc-in ["field_provenance" "side"] (manual-source port "side" reason)))]
        {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
         :candidate (assoc-in candidate ["units" unit-index "ports" port-index] updated)
         :changes (conj changes {:action "change-unit-port" :unit_id unit-id :id id :before port :after updated :reason reason})}))

    "remove-unit-port"
    (let [unit-id (get operation "unit_id") id (get operation "id") reason (get operation "reason")
          index (first (keep-indexed #(when (= unit-id (get %2 "id")) %1) (get candidate "units")))
          unit (when (some? index) (get-in candidate ["units" index]))
          port (first (filter #(= id (get % "id")) (get unit "ports")))]
      (when-not (keys-exact? operation #{"action" "unit_id" "id" "reason"}) (invalid! "删除设备端口操作字段无效"))
      (when-not (and port (nonblank? reason 500)) (invalid! "删除设备端口须明确设备、端口和依据"))
      (when (<= (count (get unit "ports")) 1) (invalid! "设备至少须保留一个端口"))
      (when (some (fn [stream] (some #(and (= unit-id (get-in stream [% "unit_id"])) (= id (get-in stream [% "port_id"]))) ["from" "to"])) (get candidate "streams"))
        (invalid! "设备端口仍有物流连接，请先明确调整端点"))
      {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
       :candidate (update-in candidate ["units" index "ports"] #(filterv (fn [item] (not= id (get item "id"))) %))
       :changes (conj changes {:action "remove-unit-port" :unit_id unit-id :id id :before port :after nil :reason reason})})

    "remove-unit"
    (let [id (get operation "id") reason (get operation "reason")
          unit (first (filter #(= id (get % "id")) (get candidate "units")))]
      (when-not (keys-exact? operation #{"action" "id" "reason"}) (invalid! "删除设备操作字段无效"))
      (when-not (and unit (nonblank? reason 500)) (invalid! "删除设备须明确设备和依据"))
      (when (<= (count (get candidate "units")) 1) (invalid! "流程至少须保留一个设备"))
      (when (some (fn [stream] (some #(= id (get-in stream [% "unit_id"])) ["from" "to"])) (get candidate "streams"))
        (invalid! "设备仍有物流连接，请先明确删除物流或调整端点"))
      {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
       :candidate (update candidate "units" #(filterv (fn [item] (not= id (get item "id"))) %))
       :changes (conj changes {:action "remove-unit" :id id :before unit :after nil :reason reason})})

    "add-stream"
    (let [stream (get operation "stream") id (get stream "id")
          fields (concat ["name" "from" "to"]
                         (filter #(some? (get stream %)) ["tag" "temperature_k" "pressure_pa_abs" "mass_flow_kg_h" "mass_fractions"]))]
      (when-not (keys-exact? operation #{"action" "stream"}) (invalid! "新增物流字段无效"))
      (ensure-new-id! (get candidate "streams") id "物流")
      (when-not (every? #(provenance-present? stream %) fields)
        (invalid! "新增物流的已填写字段须显式声明来源；未知来源可标记 unknown"))
      {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
       :candidate (update candidate "streams" conj stream)
       :changes (conj changes {:action "add-stream" :id id :before nil :after stream})})

    "change-stream-boundary"
    (let [id (get operation "id") value (get operation "value") reason (get operation "reason")
          index (first (keep-indexed #(when (= id (get %2 "id")) %1) (get candidate "streams")))
          stream (when (some? index) (get-in candidate ["streams" index]))
          expected-side (when stream (cond (nil? (get stream "from")) "from" (nil? (get stream "to")) "to"))
          prior (get stream "boundary") previous-source (get-in stream ["field_provenance" "boundary"])
          text-valid? (fn [field] (or (not (contains? value field))
                                      (let [text (get value field)]
                                        (and (nonblank? text 200) (= text (str/trim text))
                                             (not (re-find #"[\r\n\p{Cntrl}]" text))))))]
      (when-not (keys-exact? operation #{"action" "id" "value" "reason"}) (invalid! "修改图外描述字段无效"))
      (when-not (and stream expected-side (nonblank? reason 500)
                     (or (nil? value)
                         (and (map? value) (set/subset? (set (keys value)) #{"side" "material" "location" "area"})
                              (= expected-side (get value "side")) (> (count value) 1)
                              (text-valid? "material") (text-valid? "location")
                              (or (not (contains? value "area")) (contains? #{"ISBL" "OSBL"} (get value "area"))))))
        (invalid! "图外描述须明确已有界外端、有效物料或来源/去向、界区及修改依据"))
      (when (= prior value) (invalid! "图外描述没有变化"))
      (let [source (manual-source stream "boundary" reason)]
        {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
         :candidate (cond-> (assoc-in candidate ["streams" index "field_provenance" "boundary"] source)
                      value (assoc-in ["streams" index "boundary"] value)
                      (nil? value) (update-in ["streams" index] dissoc "boundary"))
         :changes (conj changes {:action "change-stream-boundary" :id id :before prior :after value
                                 :before_source previous-source :after_source source :reason reason})}))

    "change-stream-flow"
    (let [id (get operation "id") value (get operation "value") reason (get operation "reason")
          index (first (keep-indexed #(when (= id (get %2 "id")) %1) (get candidate "streams")))
          stream (when (some? index) (get-in candidate ["streams" index]))
          prior (get stream "mass_flow_kg_h") previous-source (get-in stream ["field_provenance" "mass_flow_kg_h"])]
      (when-not (keys-exact? operation #{"action" "id" "value" "reason"}) (invalid! "修改流量字段无效"))
      (when-not (and stream (nonblank? reason 500)
                     (or (nil? value) (and (number? value) (Double/isFinite (double value)) (<= 0 value 1.0e15))))
        (invalid! "修改流量须明确物流、有效数值或待定及修改依据"))
      (when (or (= prior value) (and (number? prior) (number? value) (== prior value)))
        (invalid! "物流质量流量没有变化"))
      (let [new-source (manual-scalar-source stream "mass_flow_kg_h" reason)]
        {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
         :candidate (-> candidate (assoc-in ["streams" index "mass_flow_kg_h"] value)
                        (assoc-in ["streams" index "field_provenance" "mass_flow_kg_h"] new-source))
         :changes (conj changes {:action "change-stream-flow" :id id :before prior :after value
                                 :before_source previous-source :after_source new-source :reason reason})}))

    "change-drawing-rule"
    (let [field (get operation "field") value (get operation "value") reason (get operation "reason")
          flags #{"require_equipment_tags" "require_stream_tags" "require_port_sides" "require_connected_ports" "require_stream_conditions" "require_verified_balance" "require_equipment_design_conditions"}
          prior (get-in candidate ["drawing_rules" field])]
      (when-not (keys-exact? operation #{"action" "field" "value" "reason"}) (invalid! "绘图规则操作字段无效"))
      (when-not (and (nonblank? reason 500)
                     (or (and (contains? flags field) (or (nil? value) (boolean? value)))
                         (and (= field "basis") (or (nil? value) (nonblank? value 500)))))
        (invalid! "绘图规则须明确字段、有效设置和修改依据"))
      (when (= prior value) (invalid! "绘图规则没有变化"))
      (let [rules (cond-> (or (get candidate "drawing_rules") {}) (some? value) (assoc field value) (nil? value) (dissoc field))]
        {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
         :candidate (if (seq rules) (assoc candidate "drawing_rules" rules) (dissoc candidate "drawing_rules"))
         :changes (conj changes {:action "change-drawing-rule" :id field :before prior :after value :reason reason})}))

    "change-unit-design-condition"
    (let [id (get operation "id") field (get operation "field") value (get operation "value") reason (get operation "reason")
          index (first (keep-indexed #(when (= id (get %2 "id")) %1) (get candidate "units")))
          unit (when (some? index) (get-in candidate ["units" index]))
          limit (get {"temperature_k" 1.0e12 "pressure_pa_abs" 1.0e15} field)
          prior (get-in unit ["design_conditions" field])
          next (when (some? value) {"value" value "source_reference" reason})]
      (when-not (keys-exact? operation #{"action" "id" "field" "value" "reason"}) (invalid! "设备设计条件操作字段无效"))
      (when-not (and unit limit (nonblank? reason 500)
                     (or (nil? value) (and (number? value) (Double/isFinite (double value)) (<= 0.000001 value limit))))
        (invalid! "设备设计条件须明确设备、温度或绝压、有效数值或待定及依据"))
      (when (= prior next) (invalid! "设备设计条件没有变化"))
      (let [conditions (cond-> (or (get unit "design_conditions") {}) next (assoc field next) (nil? next) (dissoc field))
            updated (if (seq conditions) (assoc unit "design_conditions" conditions) (dissoc unit "design_conditions"))]
        {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
         :candidate (assoc-in candidate ["units" index] updated)
         :changes (conj changes {:action "change-unit-design-condition" :id id :field field :before prior :after next :reason reason})}))

    "change-stream-condition"
    (let [id (get operation "id") field (get operation "field") value (get operation "value") reason (get operation "reason")
          index (first (keep-indexed #(when (= id (get %2 "id")) %1) (get candidate "streams")))
          stream (when (some? index) (get-in candidate ["streams" index]))
          limit (get {"temperature_k" 1.0e12 "pressure_pa_abs" 1.0e15} field)
          prior (get stream field) previous-source (get-in stream ["field_provenance" field])]
      (when-not (keys-exact? operation #{"action" "id" "field" "value" "reason"}) (invalid! "修改工况字段无效"))
      (when-not (and stream limit (nonblank? reason 500)
                     (or (nil? value) (and (number? value) (Double/isFinite (double value)) (<= 0.000001 value limit))))
        (invalid! "修改工况须明确物流、温度或绝压、有效数值或待定及修改依据"))
      (when (or (= prior value) (and (number? prior) (number? value) (== prior value)))
        (invalid! "物流工况没有变化"))
      (let [new-source (manual-scalar-source stream field reason)]
        {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
         :candidate (-> candidate (assoc-in ["streams" index field] value)
                        (assoc-in ["streams" index "field_provenance" field] new-source))
         :changes (conj changes {:action "change-stream-condition" :id id :field field :before prior :after value
                                 :before_source previous-source :after_source new-source :reason reason})}))

    "change-stream-composition"
    (let [id (get operation "id") fractions (get operation "fractions") reason (get operation "reason")
          index (first (keep-indexed #(when (= id (get %2 "id")) %1) (get candidate "streams")))
          stream (when (some? index) (get-in candidate ["streams" index]))
          prior (get stream "mass_fractions") previous-source (get-in stream ["field_provenance" "mass_fractions"])]
      (when-not (keys-exact? operation #{"action" "id" "fractions" "reason"}) (invalid! "修改组成字段无效"))
      (when-not (and stream (nonblank? reason 500) (or (nil? fractions) (and (map? fractions) (seq fractions))))
        (invalid! "修改组成须明确物流、非空组成或待定及修改依据"))
      (when (= prior fractions) (invalid! "物流组成没有变化"))
      (let [new-source (manual-composition-source stream reason)]
        {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
         :candidate (-> candidate (assoc-in ["streams" index "mass_fractions"] fractions)
                        (assoc-in ["streams" index "field_provenance" "mass_fractions"] new-source))
         :changes (conj changes {:action "change-stream-composition" :id id :before prior :after fractions
                                 :before_source previous-source :after_source new-source :reason reason})}))

    "remove-stream"
    (let [id (get operation "id") reason (get operation "reason")
          stream (first (filter #(= id (get % "id")) (get candidate "streams")))]
      (when-not (keys-exact? operation #{"action" "id" "reason"}) (invalid! "删除物流字段无效"))
      (when-not (and stream (nonblank? reason 500)) (invalid! "删除物流须明确物流和修改依据"))
      {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
       :candidate (update candidate "streams" #(filterv (fn [item] (not= id (get item "id"))) %))
       :changes (conj changes {:action "remove-stream" :id id :before stream :after nil :reason reason})})

    "reconnect"
    (let [id (get operation "stream_id") side (get operation "side") endpoint (get operation "endpoint")
          reason (get operation "reason") index (first (keep-indexed #(when (= id (get %2 "id")) %1) (get candidate "streams")))
          stream (when (some? index) (get-in candidate ["streams" index]))]
      (when-not (keys-exact? operation #{"action" "stream_id" "side" "endpoint" "reason"}) (invalid! "重连操作字段无效"))
      (when-not (and stream (contains? #{"from" "to"} side) (nonblank? reason 500))
        (invalid! "重连须明确物流、端点和修改依据"))
      (when (= endpoint (get stream side)) (invalid! "物流端点没有变化"))
      {:reserved-junctions reserved-junctions :reserved-ports reserved-ports
       :candidate (-> candidate (assoc-in ["streams" index side] endpoint)
                      (assoc-in ["streams" index "field_provenance" side] (manual-source stream side reason)))
       :changes (conj changes {:action "reconnect" :id id :side side :before (get stream side)
                               :after endpoint :reason reason})})
    (invalid! "不支持的支路操作")))

(defn preview-with-reservations
  "服务端草稿重放使用可信的会话保留记录；仍不检查其他图纸或跨版本历史。"
  [model operations reservations]
  (when-not (:candidate_contract_ok (topology/check-complete-candidate model))
    (invalid! "源模型未通过候选数据契约"))
  (when-not (and (vector? operations) (<= 1 (count operations) 100))
    (invalid! "须提供 1 到 100 条显式支路操作"))
  (let [current-junctions (set (map #(fold (get % "id")) (get model "junctions")))
        current-ports (into {} (map (fn [j] [(fold (get j "id"))
                                             (set (map #(fold (get % "id")) (get j "ports")))]) (get model "junctions")))
        current-streams (set (map #(fold (get % "id")) (get model "streams")))
        current-units (set (map #(fold (get % "id")) (get model "units")))
        current-unit-ports (into {} (map (fn [unit] [(fold (get unit "id")) (set (map #(fold (get % "id")) (get unit "ports")))]) (get model "units")))
        initial {:candidate model :changes [] :reserved-units (set/union current-units (or (:units reservations) #{})) :reserved-streams (set/union current-streams (or (:streams reservations) #{}))
                 :reserved-junctions (set/union current-junctions (or (:junctions reservations) #{}))
                 :reserved-ports (merge-with set/union current-ports (or (:ports reservations) {}))
                 :reserved-unit-ports (merge-with set/union current-unit-ports (or (:unit-ports reservations) {}))}
        {:keys [candidate changes reserved-junctions reserved-ports reserved-streams reserved-units reserved-unit-ports]}
        (reduce (fn [state operation]
                  (let [add? (= "add-stream" (get operation "action")) id (get-in operation ["stream" "id"])
                        unit-add? (= "add-unit" (get operation "action")) unit-id (get-in operation ["unit" "id"])
                        port-add? (= "add-unit-port" (get operation "action")) owner (get operation "unit_id") port-id (get-in operation ["port" "id"])
                        _ (when (and add? (id? id) (contains? (:reserved-streams state) (fold id)))
                            (invalid! "本次草稿中已使用的物流 ID 不能重新作为新身份"))
                        _ (when (and unit-add? (id? unit-id) (contains? (:reserved-units state) (fold unit-id)))
                            (invalid! "本次草稿中已使用的设备 ID 不能重新作为新身份"))
                        _ (when (and port-add? (id? owner) (id? port-id) (contains? (get-in state [:reserved-unit-ports (fold owner)] #{}) (fold port-id)))
                            (invalid! "本次草稿中已使用的设备端口 ID 不能重新作为新身份"))
                        outcome (apply-one state operation)
                        unit-ports (:reserved-unit-ports state)
                        unit-ports (if (and unit-add? (id? unit-id)) (assoc unit-ports (fold unit-id) (set (keep #(when (id? (get % "id")) (fold (get % "id"))) (get-in operation ["unit" "ports"])))) unit-ports)
                        unit-ports (if (and port-add? (id? owner) (id? port-id)) (update unit-ports (fold owner) (fnil conj #{}) (fold port-id)) unit-ports)]
                    (assoc outcome :reserved-streams (if (and add? (id? id))
                                                       (conj (:reserved-streams state) (fold id))
                                                       (:reserved-streams state))
                                   :reserved-unit-ports unit-ports
                                   :reserved-units (if (and unit-add? (id? unit-id))
                                                     (conj (:reserved-units state) (fold unit-id))
                                                     (:reserved-units state))))) initial operations)
        candidate (assoc-in candidate ["provenance" "review_status"] "unreviewed")
        result (topology/check-complete-candidate candidate)
        report {:valid (:candidate_contract_ok result) :changes changes :checks result
                :note "只读预览，未保存；历史身份、跨页影响、P&ID、节点平衡和工程语义尚未检查。"}]
    (cond-> report (:candidate_contract_ok result)
      (assoc :candidate candidate :reservations {:junctions reserved-junctions :ports reserved-ports :streams reserved-streams :units reserved-units :unit-ports reserved-unit-ports}))))

(defn preview
  "严格预览一组显式操作；最终契约失败时不返回候选。未检查历史 ID、其他图页或 P&ID。"
  [model operations]
  (dissoc (preview-with-reservations model operations nil) :reservations))
