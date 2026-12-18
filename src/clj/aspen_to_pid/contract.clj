(ns aspen-to-pid.contract
  "校验服务端保存的图纸和图例快照。"
  (:require [aspen-to-pid.pid-contract :as pid-contract]
            [aspen-to-pid.distillation-review :as review]
            [clojure.walk :as walk]
            [clojure.set :as set]
            [clojure.string :as str]))

(def ^:private kinds #{"distillation-column" "heat-exchanger" "pump" "vessel" "other"})
(def ^:private id-pattern #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}")
(def ^:private path-pattern #"[MmLlHhVvCcSsQqTtAaZz0-9eE.,+\s-]+")

(defn- text?
  "检查非空且长度受限的文本。"
  [x limit]
  (and (string? x) (not (str/blank? x)) (<= (count x) limit)))

(defn- id?
  "检查稳定标识符格式。"
  [x]
  (and (string? x) (boolean (re-matches id-pattern x))))

(defn- valid-keys?
  "检查对象同时满足必填字段和允许字段范围。"
  [value required allowed]
  (and (map? value) (set/subset? required (set (keys value)))
       (set/subset? (set (keys value)) allowed)))

(defn- unique-ids?
  "判断对象集合内的标识符是否唯一。"
  [xs]
  (= (count xs) (count (set (map #(get % "id") xs)))))

(defn- unique-tags?
  "非空位号在同类设备或物流中不区分大小写且不得重复。"
  [items]
  (let [tags (keep #(some-> (get % "tag") str/trim str/upper-case) items)]
    (= (count tags) (count (set tags)))))

(defn- number-in?
  "检查有限数字是否位于指定闭区间。"
  [x minimum maximum]
  (and (number? x) (Double/isFinite (double x)) (<= minimum x maximum)))

(def ^:private renderer-files
  ["src/cljs/aspen_to_pid/frontend/pfd-symbols.js" "src/cljs/aspen_to_pid/frontend/pfd-port-geometry-v1.js"
   "src/cljs/aspen_to_pid/frontend/pfd-symbol-renderer-v1.js"
   "src/cljs/aspen_to_pid/frontend/pfd-symbol-renderer-v2.js"
   "src/cljs/aspen_to_pid/frontend/customer-vector.js"
   "src/cljs/aspen_to_pid/frontend/customer-symbols.js"
   "src/cljs/aspen_to_pid/frontend/customer-symbols-v2.js"
   "src/cljs/aspen_to_pid/frontend/utility-symbols.js"
   "src/cljs/aspen_to_pid/frontend/pid-signal-router.js"
   "src/cljs/aspen_to_pid/frontend/pid-relief.js"
   "src/cljs/aspen_to_pid/frontend/pid-inline-controls.js"
   "src/cljs/aspen_to_pid/frontend/equipment-control-anchor.js"
   "src/cljs/aspen_to_pid/frontend/distillation-templates.js"
   "src/cljs/aspen_to_pid/frontend/distillation-interlocks.js" "src/cljs/aspen_to_pid/frontend/pump-station.js" "src/cljs/aspen_to_pid/frontend/pfd-control-model.js"
   "src/cljs/aspen_to_pid/frontend/pfd-control-layer.js"
   "src/cljs/aspen_to_pid/frontend/cad-route-capture.js"
   "src/cljs/aspen_to_pid/frontend/unit-symbols.js"
   "src/cljs/aspen_to_pid/frontend/diagram.js"
   "src/cljs/aspen_to_pid/frontend/branch-diagram.js"
   "src/cljs/aspen_to_pid/frontend/adaptive-router.js" "src/cljs/aspen_to_pid/frontend/boundary-orientation.js"
   "src/cljs/aspen_to_pid/frontend/auto-labels.js"
   "src/cljs/aspen_to_pid/frontend/spec-label.js"
   "src/cljs/aspen_to_pid/frontend/canvas.cljs"
   "src/cljs/aspen_to_pid/frontend/vertex-tools.js"
   "src/cljs/aspen_to_pid/frontend/pid_diagram.js"
   "src/cljs/aspen_to_pid/frontend/branch-pid-diagram.js"
   "src/cljs/aspen_to_pid/frontend/branch-pid-labels.js"
   "src/cljs/aspen_to_pid/frontend/pid_canvas.cljs"
   "src/cljs/aspen_to_pid/frontend/pid_drag.cljs"
   "src/cljs/aspen_to_pid/frontend/pid_label_placement.cljs"
   "src/cljs/aspen_to_pid/frontend/book_ui.cljs" "src/cljs/aspen_to_pid/frontend/sheet_frame.cljs"
   "src/cljs/aspen_to_pid/frontend/print-preflight.js" "src/cljs/aspen_to_pid/frontend/print-tiles.js" "resources/public/style.css" "scripts/dxf_exchange.py" "scripts/cad_paper.py" "scripts/dxf_layout.cjs"
   "scripts/dwg_verify.py" "scripts/dwg_converter/Program.cs"
   "package-lock.json" "requirements-poc.txt"])

(defn renderer-fingerprint
  "计算本机可核对的绘图、CAD 代码与锁定依赖指纹；文件不可读时保持未知。"
  []
  (try
    (let [digest (java.security.MessageDigest/getInstance "SHA-256")]
      (doseq [path renderer-files]
        (.update digest (.getBytes path java.nio.charset.StandardCharsets/UTF_8))
        (.update digest (byte 0))
        (.update digest (java.nio.file.Files/readAllBytes (.toPath (java.io.File. path))))
        (.update digest (byte 0)))
      (apply str (map #(format "%02x" (bit-and 255 %)) (.digest digest))))
    (catch Exception _ nil)))

(def ^:private engineering-shapes
  #{"pfd-column" "pfd-column-tall" "pfd-column-profile" "pfd-exchanger" "pfd-pump" "pfd-vessel"
    "pfd-exchanger-vertical" "pfd-vessel-horizontal" "pfd-pump-generic"})

(defn engineering-shape? [shape] (contains? engineering-shapes shape))

(defn- geometry-snapshot? [shape snapshot]
  (let [definition (get snapshot "definition") height (or (get definition "height") 200)
        required #{"label" "left" "right" "paths" "portMinY" "portMaxY"}
        allowed (into required ["height" "internalLabel" "noteY" "noteFontSize" "filled"])
        paths (get definition "paths")]
    (and (engineering-shape? shape)
         (valid-keys? snapshot #{"schema_version" "shape" "definition"} #{"schema_version" "shape" "definition"})
         (= "pfd-symbol-v1" (get snapshot "schema_version")) (= shape (get snapshot "shape"))
         (valid-keys? definition required allowed) (text? (get definition "label") 200)
         (number-in? height 40 1000) (number-in? (get definition "left") 0 144)
         (number-in? (get definition "right") (get definition "left") 144)
         (number-in? (get definition "portMinY") 0 height)
         (number-in? (get definition "portMaxY") (get definition "portMinY") height)
         (or (nil? (get definition "internalLabel")) (and (string? (get definition "internalLabel")) (<= (count (get definition "internalLabel")) 200)))
         (or (nil? (get definition "noteY")) (number-in? (get definition "noteY") 0 height))
         (or (nil? (get definition "noteFontSize")) (number-in? (get definition "noteFontSize") 1 100))
         (or (nil? (get definition "filled"))
             (and (vector? (get definition "filled"))
                  (= (count (get definition "filled")) (count (set (get definition "filled"))))
                  (every? (fn [i] (and (integer? i) (<= 0 i) (< i (count paths)))) (get definition "filled"))))
         (vector? paths) (<= 1 (count paths) 50)
         (every? (fn [path] (and (vector? path) (<= 2 (count path) 200)
                                 (every? (fn [point] (and (vector? point) (= 2 (count point))
                                                          (number-in? (first point) 0 144)
                                                          (number-in? (second point) 0 height))) path))) paths))))

(defn- customer-vector-snapshot? [snapshot]
  (and (valid-keys? snapshot #{"schema_version" "width" "height" "elements"}
                    #{"schema_version" "width" "height" "elements"})
       (= "customer-vector-v1" (get snapshot "schema_version"))
       (= 144 (get snapshot "width")) (= 74 (get snapshot "height"))
       (let [elements (get snapshot "elements")]
         (and (vector? elements) (<= 1 (count elements) 500)
              (every? (fn [element]
                        (case (get element "kind")
                          "path" (and (valid-keys? element #{"kind" "d" "fill" "stroke" "source_color"}
                                                   #{"kind" "d" "fill" "stroke" "source_color"})
                                      (text? (get element "d") 10000) (re-matches path-pattern (get element "d"))
                                      (contains? #{"none" "ink" "paper"} (get element "fill"))
                                      (contains? #{"none" "ink"} (get element "stroke")))
                          "text" (and (valid-keys? element #{"kind" "text" "font_size" "transform" "source_color"}
                                                   #{"kind" "text" "font_size" "transform" "source_color" "field" "default"})
                                      (string? (get element "text")) (<= (count (get element "text")) 200)
                                      (number-in? (get element "font_size") 0.000001 1000)
                                      (let [transform (get element "transform")]
                                        (and (vector? transform) (= 6 (count transform))
                                             (every? #(number-in? % -10000 10000) transform)))
                                      (or (not (contains? element "field")) (text? (get element "field") 200))
                                      (or (not (contains? element "default"))
                                          (and (string? (get element "default")) (<= (count (get element "default")) 200))))
                          false)) elements)
              (every? #(and (string? (get % "source_color"))
                            (re-matches #"#[0-9a-fA-F]{6}" (get % "source_color"))) elements)))))

(defn symbol-usage-basis
  "许可声明仅覆盖当时的图例内容和登记依据，不包含声明本身或审核状态。"
  [symbol]
  (assoc (select-keys symbol ["name" "kind" "shape" "color" "source" "path" "geometry_snapshot" "vector_snapshot"])
         "catalog" (dissoc (get symbol "catalog" {}) "usage_declaration" "review_status")))

(defn- symbol-catalog?
  "登记来源、许可与接口说明，记录不构成工程审核。"
  [catalog]
  (and (map? catalog)
       (set/subset? (set (keys catalog)) #{"asset_version" "drawing_scope" "license" "cad_block" "ports" "review_status" "port_definitions" "usage_declaration"})
       (every? (fn [[key value]]
                 (cond (= key "review_status") (= value "unreviewed")
                       (= key "usage_declaration")
                       (and (map? value)
                            (case (get value "status")
                              "project-allowed" (and (= #{"status" "covers"} (set (keys value))) (map? (get value "covers")))
                              "project-restricted" (= #{"status"} (set (keys value)))
                              "unconfirmed" (= #{"status"} (set (keys value)))
                              false))
                       (= key "port_definitions")
                       (and (vector? value) (<= (count value) 40) (unique-ids? value)
                            (every? (fn [p] (and (valid-keys? p #{"id" "direction" "side" "offset"} #{"id" "direction" "side" "offset"})
                                                 (id? (get p "id")) (contains? #{"in" "out"} (get p "direction"))
                                                 (contains? #{"left" "right" "top" "bottom"} (get p "side"))
                                                 (number-in? (get p "offset") 0.05 0.95))) value))
                       :else (and (string? value) (<= (count value) 500)))) catalog)))

(defn- valid-symbol?
  "检查单个受控图例，包括受限路径和来源。"
  [symbol]
  (let [shape (get symbol "shape") path (get symbol "path")]
    (and (valid-keys? symbol #{"id" "kind" "name" "shape" "color" "source"}
                          #{"id" "kind" "name" "shape" "color" "source" "path" "catalog" "geometry_snapshot" "vector_snapshot"})
         (id? (get symbol "id")) (id? (get symbol "kind"))
         (text? (get symbol "name") 100) (text? (get symbol "source") 100)
         (or (not (contains? symbol "catalog")) (symbol-catalog? (get symbol "catalog")))
         (or (not (contains? symbol "geometry_snapshot")) (geometry-snapshot? shape (get symbol "geometry_snapshot")))
         (if (= "customer-vector" shape) (customer-vector-snapshot? (get symbol "vector_snapshot"))
             (not (contains? symbol "vector_snapshot")))
         (or (not= "project-allowed" (get-in symbol ["catalog" "usage_declaration" "status"]))
             (let [covers (get-in symbol ["catalog" "usage_declaration" "covers"])
                   fingerprint (get covers "renderer_fingerprint")]
               (and (= (dissoc covers "renderer_fingerprint") (symbol-usage-basis symbol))
                    (or (nil? fingerprint) (and (string? fingerprint) (re-matches #"[a-f0-9]{64}" fingerprint))))))
         (contains? #{"rect" "ellipse" "path" "customer-vector" "pfd-column" "pfd-column-tall" "pfd-column-profile" "pfd-exchanger" "pfd-pump" "pfd-vessel" "pfd-exchanger-vertical" "pfd-vessel-horizontal" "pfd-pump-generic"} shape)
         (string? (get symbol "color")) (re-matches #"#[0-9a-fA-F]{6}" (get symbol "color"))
         (or (not= shape "path") (and (text? path 2000) (re-matches path-pattern path))))))

(defn valid-library?
  "检查图例、唯一标识与设备类型映射是否完整。"
  [library]
  (let [symbols (get library "symbols") mapping (get library "mapping")
        extra (get library "equipment_types" []) ids (map #(get % "id") extra)
        all-kinds (set/union kinds (set ids))]
    (and (map? library) (vector? extra) (<= (count extra) 100)
         (every? #(and (valid-keys? % #{"id" "label"} #{"id" "label"}) (id? (get % "id"))
                       (not (contains? kinds (str/lower-case (get % "id")))) (text? (get % "label") 100)) extra)
         (= (count ids) (count (set (map str/lower-case ids))))
         (= (count all-kinds) (+ (count kinds) (count ids)))
         (vector? symbols) (<= 1 (count symbols) 500)
         (every? #(and (valid-symbol? %) (contains? all-kinds (get % "kind"))) symbols)
         (unique-ids? symbols) (map? mapping) (= all-kinds (set (keys mapping)))
         (every? (fn [kind] (some #(and (= (get % "id") (get mapping kind))
                                        (= (get % "kind") kind)) symbols)) all-kinds))))

(declare field-provenance?)

(defn- component?
  "校验组分定义。"
  [x]
  (and (valid-keys? x #{"id" "name" "cas"} #{"id" "name" "cas" "field_provenance"})
       (or (not (contains? x "field_provenance")) (field-provenance? (get x "field_provenance") #{"name" "cas"}))
       (id? (get x "id")) (text? (get x "name") 200)
       (or (nil? (get x "cas")) (string? (get x "cas")))))

(declare field-provenance?)

(defn- port?
  "校验端口标识和方向。"
  [x]
  (and (valid-keys? x #{"id" "direction"} #{"id" "direction" "side" "offset" "symbol_binding" "service" "phase" "process_role" "field_provenance"})
       (or (not (contains? x "field_provenance")) (field-provenance? (get x "field_provenance") #{"side" "offset" "symbol_binding" "service" "phase" "process_role"}))
       (or (not (contains? x "symbol_binding"))
           (let [binding (get x "symbol_binding")]
             (and (valid-keys? binding #{"symbol_id" "port_id"} #{"symbol_id" "port_id"})
                  (id? (get binding "symbol_id")) (id? (get binding "port_id")))))
       (or (not (contains? x "service")) (contains? #{"process" "utility" "unknown"} (get x "service")))
       (or (not (contains? x "phase")) (contains? #{"vapor" "liquid" "mixed" "unknown"} (get x "phase")))
       (or (not (contains? x "process_role")) (id? (get x "process_role")))
       (id? (get x "id")) (contains? #{"in" "out"} (get x "direction"))
       (or (not (contains? x "side")) (contains? #{"left" "right" "top" "bottom"} (get x "side")))
       (or (not (contains? x "offset")) (number-in? (get x "offset") 0.05 0.95))))

(declare field-provenance?)

(defn- design-conditions?
  "设计温压须显式填写数值和来源，缺失字段保持待定。"
  [conditions]
  (and (map? conditions) (seq conditions)
       (set/subset? (set (keys conditions)) #{"temperature_k" "pressure_pa_abs"})
       (every? (fn [[field entry]]
                 (and (valid-keys? entry #{"value" "source_reference"} #{"value" "source_reference"})
                      (number-in? (get entry "value") 0.000001 (if (= field "temperature_k") 1.0e12 1.0e15))
                      (text? (get entry "source_reference") 500))) conditions)))

(def ^:private engineering-spec-text-fields #{"material"})

(def ^:private engineering-spec-fields
  "设备工程规格目录（施工级数据表字段）；数值字段为正数，塔板数为正整数，材质为文本。"
  (into engineering-spec-text-fields
        ["inner_diameter_mm" "tangent_height_mm" "length_mm" "volume_m3" "tray_count" "tray_spacing_mm"
         "packing_height_mm" "heat_exchange_area_m2" "rated_flow_m3_h" "head_m" "motor_power_kw"
         "weight_empty_kg" "weight_operating_kg"]))

(defn- engineering-specs?
  "设备工程规格须显式填写数值/文本和来源，缺失字段保持待定；不由几何或工况推断。"
  [specs]
  (and (map? specs) (seq specs)
       (set/subset? (set (keys specs)) engineering-spec-fields)
       (every? (fn [[field entry]]
                 (and (valid-keys? entry #{"value" "source_reference"} #{"value" "source_reference"})
                      (text? (get entry "source_reference") 500)
                      (cond
                        (contains? engineering-spec-text-fields field) (text? (get entry "value") 120)
                        (= field "tray_count") (and (integer? (get entry "value"))
                                                    (number-in? (get entry "value") 1 1000))
                        :else (number-in? (get entry "value") 0.000001 1.0e12))))
               specs)))

(defn- unit?
  "校验单元类型和端口列表。"
  [unit]
  (let [ports (get unit "ports")]
    (and (valid-keys? unit #{"id" "name" "type" "ports"} #{"id" "name" "type" "ports" "tag" "process_role" "field_provenance" "design_conditions" "engineering_specs"})
         (or (not (contains? unit "design_conditions")) (design-conditions? (get unit "design_conditions")))
         (or (not (contains? unit "engineering_specs")) (engineering-specs? (get unit "engineering_specs")))
         (id? (get unit "id")) (text? (get unit "name") 200) (or (nil? (get unit "tag")) (text? (get unit "tag") 80))
         (or (not (contains? unit "process_role")) (id? (get unit "process_role")))
         (id? (get unit "type")) (vector? ports) (<= 1 (count ports) 40)
         (every? port? ports) (unique-ids? ports)
         (or (not (contains? unit "field_provenance")) (field-provenance? (get unit "field_provenance") #{"name" "tag" "type" "process_role"})))))

(defn- endpoint?
  "判断端点是否存在并匹配流向；空值代表边界。"
  [units endpoint direction]
  (or (nil? endpoint)
      (and (valid-keys? endpoint #{"unit_id" "port_id"} #{"unit_id" "port_id"})
           (let [unit (get units (get endpoint "unit_id"))]
             (some #(and (= (get % "id") (get endpoint "port_id"))
                         (= (get % "direction") direction)) (get unit "ports"))))))

(def ^:dynamic ^:private *composition-original-json-limit* 2000)

(defn- field-provenance?
  "仅接受受支持工况字段的显式来源；历史来源不明时保持 unknown。"
  [metadata fields]
  (let [origins #{"aspen-export" "manual" "calculation" "imported" "assumption" "synthetic" "unknown"}]
    (and (map? metadata)
         (set/subset? (set (keys metadata)) fields)
         (every? (fn [[field entry]]
                   (and (valid-keys? entry #{"origin"} #{"origin" "source_reference" "original_value" "original_origin" "original_source_reference" "original_json"})
                        (contains? origins (get entry "origin"))
                        (or (not (contains? entry "source_reference"))
                            (and (string? (get entry "source_reference")) (<= (count (get entry "source_reference")) 500)))
                        (or (not (contains? entry "original_source_reference"))
                            (and (string? (get entry "original_source_reference")) (<= (count (get entry "original_source_reference")) 500)))
                        (or (not (contains? entry "original_json"))
                            (and (string? (get entry "original_json"))
                                 (<= (count (get entry "original_json"))
                                     (if (= field "mass_fractions") *composition-original-json-limit* 2000))))
                        (or (not (contains? entry "original_origin")) (contains? origins (get entry "original_origin")))
                        (or (not (contains? entry "original_value")) (nil? (get entry "original_value"))
                            (number-in? (get entry "original_value") -1.0e15 1.0e15))))
                 metadata))))

(defn- boundary-description?
  "界外描述仅接受明确物料、去向/来源和已知界区。"
  [value]
  (and (map? value) (< 1 (count value))
       (set/subset? (set (keys value)) #{"material" "location" "area" "side"})
       (contains? #{"from" "to"} (get value "side"))
       (or (not (contains? value "material")) (text? (get value "material") 200))
       (or (not (contains? value "location")) (text? (get value "location") 200))
       (or (not (contains? value "area")) (contains? #{"ISBL" "OSBL"} (get value "area")))))

(defn- stream?
  "校验物流的流向、单位数值、组分和质量分数。"
  [units component-ids stream]
  (let [source (get stream "from") target (get stream "to")
        fractions (get stream "mass_fractions") temp (get stream "temperature_k")
        pressure (get stream "pressure_pa_abs")]
    (and (valid-keys? stream #{"id" "name" "from" "to" "temperature_k" "pressure_pa_abs" "mass_flow_kg_h" "mass_fractions"}
                           #{"id" "name" "from" "to" "temperature_k" "pressure_pa_abs" "mass_flow_kg_h" "mass_fractions" "tag" "boundary" "field_provenance"})
         (id? (get stream "id")) (text? (get stream "name") 200) (or (nil? (get stream "tag")) (text? (get stream "tag") 80))
         (or source target) (endpoint? units source "out") (endpoint? units target "in")
         (or (not (contains? stream "boundary"))
             (and (not (and source target)) (boundary-description? (get stream "boundary"))
                  (if (nil? source) (= "from" (get-in stream ["boundary" "side"]))
                      (= "to" (get-in stream ["boundary" "side"])))))
         (or (nil? temp) (and (number-in? temp 0.000001 1.0e12)))
         (or (nil? pressure) (and (number-in? pressure 0.000001 1.0e15)))
         (or (nil? (get stream "mass_flow_kg_h")) (number-in? (get stream "mass_flow_kg_h") 0 1.0e15))
         (or (not (contains? stream "field_provenance")) (field-provenance? (get stream "field_provenance") #{"temperature_k" "pressure_pa_abs" "mass_flow_kg_h" "mass_fractions" "name" "tag" "from" "to" "boundary"}))
         (or (nil? fractions)
             (and (map? fractions) (seq fractions) (set/subset? (set (keys fractions)) component-ids)
                  (every? #(number-in? % 0 1) (vals fractions))
                  (<= (Math/abs (- 1.0 (double (reduce + (vals fractions))))) 1.0e-8))))))

(defn- valid-ports?
  "避免多条物流占用同一个单元端口。"
  [streams]
  (let [ports (for [stream streams side ["from" "to"]
                    :let [endpoint (get stream side)] :when endpoint]
                [(get endpoint "unit_id") (get endpoint "port_id")])]
    (= (count ports) (count (set ports)))))

(defn- simulation?
  "校验案例来源和模拟运行状态。"
  [model]
  (let [provenance (get model "provenance") simulation (get model "simulation")
        origin (get provenance "origin") status (get simulation "run_status")]
    (and (valid-keys? provenance #{"origin" "review_status"} #{"origin" "review_status" "source_reference" "notes"})
         (valid-keys? simulation #{"run_status" "property_method"} #{"run_status" "property_method" "aspen_version" "field_provenance"})
         (or (not (contains? simulation "field_provenance"))
             (field-provenance? (get simulation "field_provenance") #{"run_status" "property_method" "aspen_version"}))
         (or (nil? (get provenance "source_reference")) (string? (get provenance "source_reference")))
         (or (not (contains? provenance "notes")) (string? (get provenance "notes")))
         (or (nil? (get simulation "aspen_version")) (string? (get simulation "aspen_version")))
         (contains? #{"synthetic" "aspen-export" "manual"} origin)
         (contains? #{"unreviewed" "reviewed"} (get provenance "review_status"))
         (contains? #{"synthetic" "converged" "warning" "not-converged" "unknown"} status)
         (or (not= origin "synthetic") (= status "synthetic"))
         (or (nil? (get simulation "property_method")) (string? (get simulation "property_method"))))))

(defn composition-complete?
  "判断物流是否显式给出全部登记组分；缺项不视为零。"
  [model stream]
  (let [ids (map #(get % "id") (get model "components"))
        fractions (get stream "mass_fractions")]
    (and (seq ids) (map? fractions) (every? #(contains? fractions %) ids))))

(defn- synthetic-balanced?
  "检查合成案例中每个有进出物流单元的组分质量守恒。"
  [model]
  (if (not= "synthetic" (get-in model ["provenance" "origin"]))
    true
    (every?
     (fn [unit]
       (let [id (get unit "id") streams (get model "streams")
             incoming (filter #(= id (get-in % ["to" "unit_id"])) streams)
             outgoing (filter #(= id (get-in % ["from" "unit_id"])) streams)
             total (fn [items component]
                     (reduce + (map #(* (get % "mass_flow_kg_h")
                                        (get-in % ["mass_fractions" component])) items)))]
         (or (empty? incoming) (empty? outgoing) (empty? (get model "components"))
             (some #(nil? (get % "mass_flow_kg_h")) (concat incoming outgoing))
             (every? (fn [component]
                       (let [cid (get component "id")]
                         (or (some #(not (contains? (get % "mass_fractions") cid)) (concat incoming outgoing))
                             (<= (Math/abs (double (- (total incoming cid) (total outgoing cid)))) 1.0e-6))))
                     (get model "components")))))
     (get model "units"))))

(defn- engineering-basis?
  "工程依据是未审定说明，保留用户输入，不自动推断方案。"
  [basis]
  (and (map? basis)
       (set/subset? (set (keys basis)) #{"utilities" "controls" "layout_constraints" "unresolved" "review"})
       (or (not (contains? basis "review")) (review/valid-profile? (walk/keywordize-keys (get basis "review"))))
       (every? #(and (string? %) (<= (count %) 2000)) (vals (dissoc basis "review")))))

(defn- module-stage? [value]
  (and (number-in? value 1 10000) (== (double value) (Math/floor (double value)))))

(defn- sourced-module-value? [record value?]
  (and (valid-keys? record #{"value" "source_reference"} #{"value" "source_reference"})
       (text? (get record "source_reference") 500) (value? (get record "value"))))

(defn- module-basis? [basis]
  (and (valid-keys? basis #{} #{"condenser_duty_kw" "reboiler_duty_kw" "theoretical_stages" "packing_sections"})
       (every? (fn [[field record]]
                 (sourced-module-value? record
                   (case field
                     ("condenser_duty_kw" "reboiler_duty_kw") #(number-in? % -1000000000000 1000000000000)
                     "theoretical_stages" module-stage?
                     "packing_sections" (fn [sections]
                       (and (vector? sections) (<= (count sections) 100)
                            (every? (fn [section]
                                      (and (valid-keys? section #{"stage_from" "stage_to"} #{"stage_from" "stage_to"})
                                           (module-stage? (get section "stage_from")) (module-stage? (get section "stage_to")))) sections)))))) basis)))

(defn- candidate-scheme? [scheme]
  (let [bindings (get scheme "bindings")
        binding-keys #{"column_id" "feed_stream_id" "distillate_stream_id" "bottoms_stream_id"}]
    (and (valid-keys? scheme #{"id" "version" "status" "source_reference" "bindings"}
                      #{"id" "version" "status" "source_reference" "bindings" "module_basis"})
         (or (not (contains? scheme "module_basis")) (module-basis? (get scheme "module_basis")))
         (= "continuous-distillation" (get scheme "id")) (= "1.0.0" (get scheme "version"))
         (= "assumption" (get scheme "status")) (text? (get scheme "source_reference") 500)
         (valid-keys? bindings binding-keys binding-keys) (every? id? (vals bindings)))))

(defn- unit-symbol-bindings? [bindings]
  (and (map? bindings) (<= (count bindings) 100)
       (every? (fn [[unit-id binding]]
                 (and (id? unit-id) (valid-keys? binding #{"symbol_id" "source_reference"} #{"symbol_id" "source_reference"})
                      (id? (get binding "symbol_id")) (text? (get binding "source_reference") 500))) bindings)))

(defn unit-symbol-id
  "图页上的设备专属选择优先；缺失引用不回退为其他图例。"
  [model unit mapping]
  (let [bindings (get-in model ["drawing_rules" "unit_symbols"])]
    (if (contains? bindings (get unit "id"))
      (get-in bindings [(get unit "id") "symbol_id"])
      (get mapping (get unit "type")))))

(defn- unit-symbols-compatible? [model snapshot]
  (let [units (into {} (map (juxt #(get % "id") identity) (get model "units")))
        symbols (into {} (map (juxt #(get % "id") identity) (get snapshot "symbols")))]
    (every? (fn [[unit-id binding]]
              (let [unit (get units unit-id) symbol (get symbols (get binding "symbol_id"))]
                (and unit symbol (= (get unit "type") (get symbol "kind")))))
            (get-in model ["drawing_rules" "unit_symbols"] {}))))

(defn- drawing-rules? [rules]
  (let [flags #{"require_equipment_tags" "require_stream_tags" "require_port_sides" "require_connected_ports" "require_stream_conditions" "require_verified_balance" "require_equipment_design_conditions"}]
    (and (map? rules) (set/subset? (set (keys rules)) (conj flags "basis" "crossing_style" "unit_symbols" "cad_route_streams" "pid_cad_route_streams"))
         (every? (fn [[k v]] (case k
                               "basis" (and (string? v) (<= (count v) 500))
                               "crossing_style" (contains? #{"jump" "gap"} v)
                               "unit_symbols" (unit-symbol-bindings? v)
                               "cad_route_streams" (and (vector? v) (<= (count v) 300) (= (count v) (count (set v))) (every? id? v))
                               "pid_cad_route_streams" (and (vector? v) (<= (count v) 300) (= (count v) (count (set v))) (every? id? v))
                               (boolean? v))) rules))))
(defn valid-case-projection?
  "候选拓扑内部使用：以显式虚拟端口校验旧格式投影；不允许作为生产保存入口。"
  [model virtual-units]
  (try
    (let [components (get model "components") units (get model "units") streams (get model "streams")
          actual-units (into {} (map (juxt #(get % "id") identity) units))
          unit-map (merge actual-units virtual-units)
          component-ids (set (map #(get % "id") components))]
      (and (map? virtual-units) (<= (count virtual-units) 100)
           (empty? (set/intersection (set (keys actual-units)) (set (keys virtual-units))))
           (every? (fn [[id unit]]
                     (and (id? id) (map? unit) (= id (get unit "id"))
                          (vector? (get unit "ports")) (<= 1 (count (get unit "ports")) 40)
                          (every? port? (get unit "ports")) (unique-ids? (get unit "ports")))) virtual-units)
           (valid-keys? model #{"schema_version" "case_id" "title" "provenance" "simulation" "components" "units" "streams"}
                              #{"schema_version" "case_id" "title" "provenance" "simulation" "components" "units" "streams" "engineering_basis" "field_provenance" "drawing_rules" "candidate_scheme"})
           (or (not (contains? model "drawing_rules")) (drawing-rules? (get model "drawing_rules")))
           (or (not (contains? model "candidate_scheme")) (candidate-scheme? (get model "candidate_scheme")))
           (or (not (contains? model "field_provenance")) (field-provenance? (get model "field_provenance") #{"title" "candidate_scheme"}))
           (contains? #{"0.1.0" "0.2.0"} (get model "schema_version"))
           (id? (get model "case_id")) (text? (get model "title") 200) (simulation? model)
           (or (not (contains? model "engineering_basis")) (engineering-basis? (get model "engineering_basis")))
           (vector? components) (<= 0 (count components) 200) (every? component? components) (unique-ids? components)
           (vector? units) (<= 1 (count units) 100) (every? unit? units) (unique-ids? units) (unique-tags? units)
           (vector? streams) (<= 1 (count streams) 300) (unique-ids? streams) (unique-tags? streams)
           (every? #(stream? unit-map component-ids %) streams) (valid-ports? streams)
           (synthetic-balanced? model)))
    (catch Exception _ false)))

(defn legacy-editable-case?
  "限定旧版编辑路径的输入范围；升级正式契约时必须单独审查这些路径。"
  [model]
  (let [endpoint? (fn [endpoint]
                    (or (nil? endpoint)
                        (and (map? endpoint) (= #{"unit_id" "port_id"} (set (keys endpoint)))
                             (string? (get endpoint "unit_id")) (string? (get endpoint "port_id")))))]
    (and (map? model) (contains? #{"0.1.0" "0.2.0"} (get model "schema_version"))
         (not (contains? model "junctions")) (vector? (get model "streams"))
         (every? (fn [stream] (and (map? stream) (contains? stream "from") (contains? stream "to")
                                   (endpoint? (get stream "from")) (endpoint? (get stream "to"))))
                 (get model "streams")))))

(defn valid-case?
  "检查输入案例、连接引用、组分和数量上限。"
  [model]
  (valid-case-projection? model {}))

(defn case-projection-diagnostics
  "候选拓扑的部分字段定位；虚拟端口仅存在于内存投影中。"
  [model virtual-units]
  (when-not (valid-case-projection? model virtual-units)
    (try
      (let [units (get model "units") streams (get model "streams") components (get model "components")
            unit-map (merge (into {} (map (juxt #(get % "id") identity) units)) virtual-units)
            component-ids (set (map #(get % "id") components))
            invalid-units (for [unit units :when (not (unit? unit))]
                            {:path (str "/units[id=" (get unit "id") "]") :message "设备字段或端口不符合数据契约"})
            invalid-streams (for [stream streams :when (not (stream? unit-map component-ids stream))]
                              {:path (str "/streams[id=" (get stream "id") "]") :message "物流字段、端点方向或组分不符合数据契约"})
            occupancy (for [[endpoint uses] (group-by :endpoint
                                                      (for [stream streams side ["from" "to"]
                                                            :let [end (get stream side)] :when (map? end)]
                                                        {:endpoint [(get end "unit_id") (get end "port_id")]
                                                         :stream_id (get stream "id")}))
                            :when (> (count uses) 1)]
                        {:path (str "/units[id=" (first endpoint) "]/ports[id=" (second endpoint) "]")
                         :message (str "端口被多条连接占用：" (str/join "、" (map :stream_id uses)))})
            balance (when (and (= "synthetic" (get-in model ["provenance" "origin"])) (empty? invalid-streams))
                      (for [unit units :when (not (synthetic-balanced? (assoc model "units" [unit])))]
                        {:path (str "/units[id=" (get unit "id") "]") :message "合成案例的设备组分质量平衡未通过"}))
            issues (vec (concat invalid-units invalid-streams occupancy balance))]
        {:items (vec (take 20 issues)) :total (count issues) :truncated (> (count issues) 20)
         :note "仅定位部分常见问题；其他字段和约束仍可能不通过。"})
      (catch Exception _ {:items [] :total 0 :truncated false :note "无法定位具体问题；请检查模型全部字段和约束。"}))))

(def branch-composition-original-json-limit 32767)

(defn check-branch-case-projection
  "仅供支路临时候选检查；正式模型的来源上限仍为 2000 字符。"
  [model virtual-units]
  (binding [*composition-original-json-limit* branch-composition-original-json-limit]
    (let [valid? (valid-case-projection? model virtual-units)]
      {:valid valid?
       :diagnostics (when-not valid? (case-projection-diagnostics model virtual-units))})))

(defn case-validation-diagnostics
  "仅为无效模型定位部分常见问题；不是完整校验器或工程审核。"
  [model]
  (case-projection-diagnostics model {}))

(defn- point?
  "检查二维坐标为有限数且不超出原型范围。"
  [point]
  (and (valid-keys? point #{"x" "y"} #{"x" "y"}) (number-in? (get point "x") -1000000 1000000)
       (number-in? (get point "y") -1000000 1000000)))

(defn- layout-ids
  "从模型计算允许的位置和折线对象标识。"
  [model]
  (let [units (map #(str "unit:" (get % "id")) (get model "units"))
        streams (get model "streams")
        boundaries (for [stream streams [side label] [["from" "in"] ["to" "out"]]
                         :when (nil? (get stream side))]
                     (str "boundary:" label ":" (get stream "id")))]
    {:nodes (set (concat units boundaries))
     :edges (set (map #(str "stream:" (get % "id")) streams))}))

(defn- valid-layout?
  "检查位置、折点的所属对象及数量。"
  [model positions routes]
  (let [{:keys [nodes edges]} (layout-ids model)]
    (and (map? positions) (map? routes) (set/subset? (set (keys positions)) nodes)
         (set/subset? (set (keys routes)) edges) (every? point? (vals positions))
         (every? #(and (vector? %) (<= (count %) 1000) (every? point? %)) (vals routes)))))

(defn- valid-label-offsets?
  "检查物流标注沿线位置和法向偏移；缺失字段兼容历史图纸。"
  [model offsets]
  (let [edges (:edges (layout-ids model))]
    (and (map? offsets) (set/subset? (set (keys offsets)) edges)
         (every? #(and (valid-keys? % #{"distance" "offset"} #{"distance" "offset" "badge_distance"})
                       (number-in? (get % "distance") 0 1) (number-in? (get % "offset") -1000 1000)
                       (or (not (contains? % "badge_distance")) (number-in? (get % "badge_distance") 0 1))) (vals offsets)))))

(defn- valid-journal? [journal]
  (and (vector? journal) (<= (count journal) 2000)
       (every? (fn [entry]
                 (and (valid-keys? entry #{"event" "timestamp" "editor" "reason" "changes"} #{"event" "timestamp" "editor" "reason" "changes"})
                      (text? (get entry "event") 120) (text? (get entry "timestamp") 50)
                      (try (java.time.Instant/parse (get entry "timestamp")) true (catch Exception _ false))
                      (or (nil? (get entry "editor")) (and (string? (get entry "editor")) (<= (count (get entry "editor")) 100)))
                      (or (nil? (get entry "reason")) (and (string? (get entry "reason")) (<= (count (get entry "reason")) 200)))
                      (vector? (get entry "changes")) (<= 1 (count (get entry "changes")) 300)
                      (every? (fn [change]
                                (and (valid-keys? change #{"path" "before_present" "before_json" "after_present" "after_json"}
                                                       #{"path" "before_present" "before_json" "after_present" "after_json"})
                                     (vector? (get change "path")) (<= 1 (count (get change "path")) 30)
                                     (every? #(or (and (string? %) (<= (count %) 200)) (and (integer? %) (<= 0 % 10000))) (get change "path"))
                                     (every? (fn [[flag value]]
                                               (and (boolean? (get change flag))
                                                    (if (get change flag)
                                                      (and (string? (get change value)) (<= (count (get change value)) 4000))
                                                      (nil? (get change value)))))
                                             [["before_present" "before_json"] ["after_present" "after_json"]])))
                              (get entry "changes")))) journal)))
(declare validate-snapshot)

(defn- book-text? [value limit]
  (and (string? value) (<= (count value) limit)))

(defn drawing-content
  "归一化活动图页与图册根图纸共用的内容。"
  [snapshot]
  (-> (select-keys snapshot ["case" "input_source" "positions" "routes" "pid_routes" "symbols" "mapping" "equipment_types" "pid" "label_offsets" "annotations" "edit_journal"])
      (update "pid" identity)
      (update "pid_routes" identity)
      (update "input_source" identity)
      (update "equipment_types" #(or % []))
      (update "edit_journal" #(or % []))
      (update "annotations" #(or % []))
      (update "label_offsets" #(or % {}))))

(defn- valid-drawing-book?
  "单个图册包含独立页面快照；页面不能嵌套图册。"
  [book root validate-drawing]
  (let [project (get book "project") sheets (get book "sheets") active (get book "active_id")
        fields #{"id" "kind" "title" "drawing_number" "revision" "scale" "date" "drawn_by" "checked_by" "approved_by" "description" "snapshot"}
        text-fields ["title" "drawing_number" "revision" "scale" "date" "drawn_by" "checked_by" "approved_by"]]
    (and (valid-keys? book #{"schema_version" "project" "sheets" "active_id"} #{"schema_version" "project" "sheets" "active_id"})
         (= "1.0.0" (get book "schema_version")) (id? active)
         (valid-keys? project #{"company" "project_name" "project_number" "client" "discipline"} #{"company" "project_name" "project_number" "client" "discipline"})
         (every? #(book-text? % 200) (vals project))
         (vector? sheets) (<= 1 (count sheets) 20) (unique-ids? sheets)
         (every? (fn [sheet]
                   (and (valid-keys? sheet fields fields) (id? (get sheet "id"))
                        (contains? #{"pfd" "pid"} (get sheet "kind"))
                        (every? #(book-text? (get sheet %) 200) text-fields)
                        (book-text? (get sheet "description") 2000)
                        (map? (get sheet "snapshot"))
                        (not (contains? (get sheet "snapshot") "drawing_book"))
                        (nil? (validate-drawing (get sheet "snapshot"))))) sheets)
         (let [active-sheet (first (filter #(= active (get % "id")) sheets))]
           (and active-sheet (= (drawing-content root) (drawing-content (get active-sheet "snapshot"))))))))

(defn- valid-annotations? [annotations]
  (and (vector? annotations) (<= (count annotations) 200) (unique-ids? annotations)
       (every? (fn [item]
                 (and (id? (get item "id"))
                      (case (get item "kind")
                        "polyline" (and (valid-keys? item #{"id" "kind" "points"} #{"id" "kind" "points" "note"})
                                        (or (nil? (get item "note")) (text? (get item "note") 200))
                                        (vector? (get item "points")) (<= 2 (count (get item "points")) 150)
                                        (every? point? (get item "points")))
                        "text" (and (valid-keys? item #{"id" "kind" "position" "text"} #{"id" "kind" "position" "text"})
                                    (point? (get item "position")) (text? (get item "text") 200)
                                    (not (re-find #"[\r\n]" (get item "text"))))
                        false))) annotations)))

(defn- input-source? [source]
  (or (nil? source)
      (and (valid-keys? source #{"sha256" "format" "size_bytes"} #{"sha256" "format" "size_bytes"})
           (string? (get source "sha256")) (re-matches #"[a-f0-9]{64}" (get source "sha256"))
           (contains? #{"contract-json" "flowsheet-json" "legacy-t101-json"} (get source "format"))
           (integer? (get source "size_bytes")) (<= 0 (get source "size_bytes") (* 2 1024 1024)))))

(defn- validate-snapshot* [kind snapshot branch-checkers]
  (cond
    (not (map? snapshot)) "快照必须是 JSON 对象"
    (= kind "library") (when-not (and (valid-keys? snapshot #{"symbols" "mapping"} #{"symbols" "mapping" "equipment_types"})
                                      (valid-library? snapshot)) "图例或设备类型映射无效")
    (= kind "drawing") (let [model (get snapshot "case")
                             branch? (and branch-checkers (= "0.3.0" (get model "schema_version")))
                             layout (when branch? (try ((:layout branch-checkers) model snapshot) (catch Exception _ nil)))]
                          (cond (not (valid-keys? snapshot #{"case" "positions" "routes" "symbols" "mapping"}
                                                 #{"case" "input_source" "positions" "routes" "pid_routes" "symbols" "mapping" "equipment_types" "pid" "label_offsets" "annotations" "drawing_book" "edit_journal"})) "图纸快照字段无效"
                                (not (input-source? (get snapshot "input_source"))) "输入文件摘要或格式无效"
                                (not (if branch? (try ((:model branch-checkers) model) (catch Exception _ false))
                                         (valid-case? model))) "工艺数据或连接关系无效"
                                (not (valid-library? snapshot)) "图纸中的图例快照无效"
                                (not (every? #(contains? (get snapshot "mapping") (get % "type")) (get model "units"))) "设备类型未配置图例映射"
                                (not (unit-symbols-compatible? model snapshot)) "设备专属图例不存在、类型不匹配或引用的设备已删除"
                                (not (if branch? (and (:positions_valid layout) (:routes_valid layout))
                                         (valid-layout? model (get snapshot "positions") (get snapshot "routes")))) "画布位置或物流折线无效"
                                (and (some? (get snapshot "pid_routes"))
                                     (not (if branch?
                                            (:routes_valid (try ((:layout branch-checkers) model (assoc snapshot "routes" (get snapshot "pid_routes"))) (catch Exception _ nil)))
                                            (valid-layout? model (get snapshot "positions") (get snapshot "pid_routes"))))) "P&ID 折线无效"
                                (not (if branch? (:labels_valid layout)
                                         (valid-label-offsets? model (get snapshot "label_offsets" {})))) "物流标注位置无效"
                                (not (valid-annotations? (get snapshot "annotations" []))) "图面自由线条格式无效"
                                (not (valid-journal? (get snapshot "edit_journal" []))) "修改记录格式无效"
                                (not (try (pid-contract/valid-pid? model (get snapshot "pid")) (catch Exception _ false))) "P&ID 候选或审核状态无效"
                                (and (contains? snapshot "drawing_book")
                                     (not (try (valid-drawing-book? (get snapshot "drawing_book") snapshot
                                                                         #(validate-snapshot* "drawing" % branch-checkers))
                                               (catch Exception _ false)))) "图册、图页或活动图页内容无效"))
    :else "不支持的资源类型"))

(defn validate-snapshot
  "校验正式图纸或图例快照；继续拒绝 0.3 支路模型。"
  [kind snapshot]
  (validate-snapshot* kind snapshot nil))

(defn validate-branch-preview-snapshot
  "校验支路候选快照；调用方须显式提供模型和图面检查，校验结果不代表工程审核。"
  [snapshot model-check layout-check]
  (validate-snapshot* "drawing" snapshot {:model model-check :layout layout-check}))
