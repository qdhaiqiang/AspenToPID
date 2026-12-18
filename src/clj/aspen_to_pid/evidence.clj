(ns aspen-to-pid.evidence
  "对已保存图纸版本生成不可变的绘图依据、门禁和版本差异。"
  (:require [aspen-to-pid.contract :as contract]
            [aspen-to-pid.knowledge-trace :as trace]
            [aspen-to-pid.design-review :as design]
            [aspen-to-pid.sheet-review :as sheet-review]
            [aspen-to-pid.distillation-review :as review]
            [clojure.walk :as walk]
            [aspen-to-pid.engineering-library :as library]
            [aspen-to-pid.distillation-knowledge :as knowledge]
            [clojure.data.json :as json]
            [clojure.string :as str]))

(defn sha256 [value]
  (letfn [(canonical [v]
            (cond (map? v) (into (sorted-map) (map (fn [[k x]] [k (canonical x)]) v))
                  (vector? v) (mapv canonical v)
                  :else v))]
    (let [digest (.digest (java.security.MessageDigest/getInstance "SHA-256")
                          (.getBytes (json/write-str (canonical value)) java.nio.charset.StandardCharsets/UTF_8))]
      (apply str (map #(format "%02x" (bit-and 255 %)) digest)))))

(defn- pending? [x]
  (or (not (string? x)) (str/blank? x)
      (boolean (re-find #"(?i)(待定|待确认|待核对|unknown|unverified)" x))))

(defn- source-missing? [item field]
  (let [record (get-in item ["field_provenance" field])]
    (or (pending? (get record "origin")) (pending? (get record "source_reference")))))

(defn- sheets [snapshot]
  (if-let [book (get snapshot "drawing_book")]
    (mapv (fn [s] {:id (get s "id") :kind (get s "kind") :title (get s "title") :content (get s "snapshot")}) (get book "sheets"))
    [{:id "legacy" :kind "pfd" :title (get-in snapshot ["case" "title"]) :content snapshot}]))

(defn- cas-format-and-check-digit? [value]
  (if-let [[_ first-part second-part check] (and (string? value) (re-matches #"([0-9]{2,7})-([0-9]{2})-([0-9])" value))]
    (let [digits (reverse (str first-part second-part))
          sum (reduce + (map-indexed (fn [index digit] (* (inc index) (- (int digit) (int \0)))) digits))]
      (= (mod sum 10) (Long/parseLong check)))
    false))

(defn- case-colliding-ids [items]
  (->> items (keep #(get % "id")) (filter string?)
       (group-by #(.toLowerCase ^String % java.util.Locale/ROOT)) vals
       (filter #(> (count (set %)) 1)) (map #(vec (sort %))) (sort-by first)))

(defn- candidate-bindings-current? [model]
  (let [bindings (get-in model ["candidate_scheme" "bindings"])
        column (get bindings "column_id") streams (into {} (map (juxt #(get % "id") identity) (get model "streams")))
        feed (get streams (get bindings "feed_stream_id"))
        top (get streams (get bindings "distillate_stream_id"))
        bottom (get streams (get bindings "bottoms_stream_id"))]
    (and (some #(and (= column (get % "id")) (= "distillation-column" (get % "type"))) (get model "units"))
         (= {"unit_id" "CAND-FEED-PUMP" "port_id" "out"} (get feed "from"))
         (= {"unit_id" column "port_id" "feed"} (get feed "to"))
         (= {"unit_id" "CAND-REFLUX-DRUM" "port_id" "product"} (get top "from")) (nil? (get top "to"))
         (= {"unit_id" "CAND-REBOILER" "port_id" "bottoms"} (get bottom "from")) (nil? (get bottom "to")))))

(defn- module-note-issues [model annotations]
  (when-let [basis (get-in model ["candidate_scheme" "module_basis"])]
    (let [notes (into {} (keep (fn [note] (when (= "text" (get note "kind")) [(get note "id") (get note "text")])) annotations))
          duty-issues
          (keep (fn [[id field label]]
                  (when-let [text (get notes id)]
                    (let [match (re-find #"模块(?:冷凝|再沸)负荷\s*([-+\d.eE]+)\s*kW" text)
                          actual (try (when match (Double/parseDouble (second match))) (catch Exception _ nil))
                          expected (get-in basis [field "value"])]
                      (when-not (and (number? actual) (Double/isFinite actual) (number? expected)
                                     (== actual (double expected)))
                        {:entity id :message (str "模块" label "标注与结构化依据不一致，请核对或更新该标注。")}))))
                [["candidate-condenser-duty" "condenser_duty_kw" "冷凝负荷"]
                 ["candidate-reboiler-duty" "reboiler_duty_kw" "再沸负荷"]])
          stage-text (get notes "candidate-column-basis")
          stage-match (when stage-text (re-find #"[：:]\s*(\d+)\s*理论级" stage-text))
          stages (when stage-match (try (Long/parseLong (second stage-match)) (catch Exception _ nil)))
          sections (get-in basis ["packing_sections" "value"])
          shown (when stage-text (mapv (fn [[_ from to]]
                                         [(try (Long/parseLong from) (catch Exception _ nil))
                                          (try (Long/parseLong to) (catch Exception _ nil))])
                                       (re-seq #"(\d+)[–-](\d+)\s*级" stage-text)))
          bad-sections? (and stage-text (str/includes? stage-text "填料段")
                             (or (not (vector? sections)) (empty? shown) (> (count shown) (count sections))
                                 (some true? (map (fn [[from to] section]
                                                    (or (not (and (number? from) (number? (get section "stage_from")) (== from (get section "stage_from"))))
                                                        (not (and (number? to) (number? (get section "stage_to")) (== to (get section "stage_to")))))) shown sections))
                                 (and (< (count shown) (count sections))
                                      (not (str/includes? stage-text "完整分段见绘图依据")))))
          stage-issue (when (and stage-text (or (not (and (number? stages) (number? (get-in basis ["theoretical_stages" "value"]))
                                                         (== stages (get-in basis ["theoretical_stages" "value"])))) bad-sections?))
                        {:entity "candidate-column-basis" :message "理论级或填料段标注与结构化依据不一致，请核对或更新该标注。"})]
      (cond-> (vec duty-issues) stage-issue (conj stage-issue)))))

(defn- sheet-basis [{:keys [id kind title content]} renderer-fingerprint]
  (let [model (get content "case") rules (get model "drawing_rules" {}) mapping (get content "mapping")
        symbols (into {} (map (juxt #(get % "id") identity) (get content "symbols")))
        streams (get model "streams") issues (volatile! [])
        issue! (fn [severity code entity message]
                 (vswap! issues conj {:severity severity :code code :entity entity :message message}))
        equipment
        (mapv (fn [unit]
                (let [uid (get unit "id") symbol (get symbols (contract/unit-symbol-id model unit mapping))
                      selection (get-in model ["drawing_rules" "unit_symbols" uid])
                      catalog (get symbol "catalog")]
                  (when (and selection (pending? (get selection "source_reference")))
                    (issue! "blocker" "SYMBOL_SELECTION_SOURCE_PENDING" uid "设备专属图例的选择依据待确认"))
                  (doseq [[field label] [["asset_version" "图例版本"] ["drawing_scope" "适用范围"] ["license" "使用许可"]]]
                    (when (pending? (get catalog field))
                      (issue! "blocker" "SYMBOL_METADATA_PENDING" uid (str label "未提供或待确认"))))
                  (when (and (contract/engineering-shape? (get symbol "shape")) (nil? (get symbol "geometry_snapshot")))
                    (issue! "blocker" "SYMBOL_GEOMETRY_UNFROZEN" uid "预置图例的矢量定义尚未固定到图纸版本"))
                  (let [declaration (get catalog "usage_declaration") status (get declaration "status")]
                    (cond
                      (= status "project-restricted")
                      (issue! "blocker" "SYMBOL_USAGE_RESTRICTED" uid "登记方声明图例不允许在当前项目使用")
                      (not= status "project-allowed")
                      (issue! "blocker" "SYMBOL_USAGE_UNCONFIRMED" uid "图例在当前项目的使用许可未声明")
                      (not= (dissoc (get declaration "covers") "renderer_fingerprint") (contract/symbol-usage-basis symbol))
                      (issue! "blocker" "SYMBOL_USAGE_STALE" uid "图例或许可依据已变化，使用声明失效")
                      (nil? (get-in declaration ["covers" "renderer_fingerprint"]))
                      (issue! "blocker" "SYMBOL_RENDERER_UNBOUND" uid "使用声明未绑定绘图及 CAD 程序指纹")
                      (nil? renderer-fingerprint)
                      (issue! "blocker" "SYMBOL_RENDERER_UNAVAILABLE" uid "无法核对当前绘图及 CAD 程序指纹")
                      (not= renderer-fingerprint (get-in declaration ["covers" "renderer_fingerprint"]))
                      (issue! "blocker" "SYMBOL_RENDERER_CHANGED" uid "绘图、CAD 程序或依赖清单变化，使用声明须重新核对")))
                  (when (str/blank? (or (get unit "tag") "")) (issue! (if (get rules "require_equipment_tags") "blocker" "warning") "TAG_PENDING" uid "设备位号待定"))
                  (let [tray-source (get-in unit ["engineering_specs" "tray_count" "source_reference"])]
                    (when (and (string? tray-source)
                               (str/includes? tray-source "requested_input/theoretical_stages"))
                      (issue! "blocker" "TRAY_COUNT_FROM_THEORETICAL_STAGES" (str uid "/tray_count")
                              "塔板数的依据是 Aspen 理论级数，不能直接视为实际塔板数；请核对实际塔内件依据或清空该值。")))
                  (when (get rules "require_equipment_design_conditions")
                    (doseq [[field code label] [["temperature_k" "DESIGN_TEMPERATURE_PENDING" "设计温度"]
                                                ["pressure_pa_abs" "DESIGN_PRESSURE_PENDING" "设计绝压"]]]
                      (let [entry (get-in unit ["design_conditions" field])]
                        (when (or (nil? (get entry "value")) (pending? (get entry "source_reference")))
                          (issue! "blocker" code (str uid "/" field) (str "项目规则要求填写设备" label "及明确依据"))))))
                  (doseq [field (cond-> ["name" "type"] (some? (get unit "tag")) (conj "tag") (some? (get unit "process_role")) (conj "process_role"))]
                    (when (source-missing? unit field)
                      (issue! "blocker" "FIELD_SOURCE_PENDING" (str uid "/" field) "字段来源或来源依据待确认")))
                  (let [ports
                        (mapv (fn [port]
                                (let [pid (get port "id") binding (get port "symbol_binding")
                                      anchor (first (filter #(= (get binding "port_id") (get % "id")) (get catalog "port_definitions")))
                                      matches (and binding (= (get symbol "id") (get binding "symbol_id")) anchor
                                                   (= (get port "direction") (get anchor "direction"))
                                                   (= (get port "side") (get anchor "side"))
                                                   (= (get port "offset") (get anchor "offset")))
                                      attached (filter #(or (= {"unit_id" uid "port_id" pid} (get % "from"))
                                                            (= {"unit_id" uid "port_id" pid} (get % "to"))) streams)]
                                  (when (and (get rules "require_connected_ports") (empty? attached))
                                    (issue! "blocker" "PORT_UNCONNECTED" (str uid "/" pid) "项目规则要求端口有明确连接"))
                                  (when (and (get rules "require_port_sides") (or (nil? (get port "side")) (nil? (get port "offset"))))
                                    (issue! "blocker" "PORT_ORIENTATION_PENDING" (str uid "/" pid) "项目规则要求明确方位及偏移"))
                                  (when (and (seq attached) (not matches))
                                    (issue! "blocker" (if binding "PORT_BINDING_MISMATCH" "PORT_BINDING_MISSING") (str uid "/" pid)
                                            (if binding "图例锚点绑定与当前图例或图面位置不一致" "已连接端口未绑定当前图例锚点")))
                                  (doseq [field ["service" "phase" "process_role"]
                                          :when (and (contains? port field) (source-missing? port field))]
                                    (issue! "blocker" "PORT_SEMANTICS_SOURCE_PENDING" (str uid "/" pid "/" field)
                                            "端口工艺语义的来源或依据待确认"))
                                  {:port port :binding_status (cond matches "matched" binding "mismatch" :else "unbound")
                                   :streams (mapv #(get % "id") attached)})) (get unit "ports"))]
                    (let [used (filter #(seq (:streams %)) ports)
                          locations (keep (fn [p] (let [v (:port p)] (when (and (get v "side") (some? (get v "offset"))) [(get v "side") (get v "offset")]))) used)]
                      (when (not= (count locations) (count (set locations)))
                        (issue! "blocker" "PORT_LOCATION_OVERLAP" uid "多个已连接端口占用同一图面位置")))
                    {:id uid :tag (get unit "tag") :name (get unit "name") :type (get unit "type") :process_role (get unit "process_role")
                     :field_provenance (get unit "field_provenance") :design_conditions (get unit "design_conditions") :engineering_specs (get unit "engineering_specs")
                     :symbol symbol :symbol_selection (or selection {"source" "type-default"}) :ports ports})))
              (get model "units"))
        junctions (mapv (fn [junction]
                          (let [jid (get junction "id")]
                            {:id jid :name (get junction "name") :source (get junction "source")
                             :ports (mapv (fn [port]
                                            {:id (get port "id") :direction (get port "direction")
                                             :streams (mapv (fn [stream] (get stream "id"))
                                                            (filter (fn [stream]
                                                                      (or (= {"junction_id" jid "port_id" (get port "id")} (get stream "from"))
                                                                          (= {"junction_id" jid "port_id" (get port "id")} (get stream "to")))) streams))})
                                          (get junction "ports"))})) (get model "junctions" []))]
    (vswap! issues into (knowledge/check model))
    (doseq [junction junctions]
      (when (or (pending? (get-in junction [:source "source_reference"]))
                (= "unknown" (get-in junction [:source "origin"])))
        (issue! "blocker" "JUNCTION_SOURCE_PENDING" (:id junction) "连接点及端口的来源待确认")))
    (when (seq junctions)
      (issue! (if (get rules "require_verified_balance") "blocker" "warning")
              "JUNCTION_BALANCE_UNVERIFIED" id "支路连接点的质量及组分平衡尚未验证，不能作为平衡通过"))
    (doseq [[label scope items] [["组分" "components" (get model "components")]
                                 ["设备" "units" (get model "units")]
                                 ["物流" "streams" (get model "streams")]]
            ids (case-colliding-ids items)]
      (issue! "blocker" "IDENTITY_CASE_COLLISION" (str scope "/" (first ids))
              (str label " ID 仅大小写不同：" (str/join "、" ids) "；须核对身份")))
    (doseq [unit (get model "units") ids (case-colliding-ids (get unit "ports"))]
      (issue! "blocker" "IDENTITY_CASE_COLLISION" (str "units/" (get unit "id") "/ports/" (first ids))
              (str "设备 " (get unit "id") " 的端口 ID 仅大小写不同：" (str/join "、" ids) "；须核对身份")))
    (doseq [{:keys [entity message]} (module-note-issues model (get content "annotations"))]
      (issue! "blocker" "MODULE_ANNOTATION_STALE" entity message))
    (when (get model "candidate_scheme")
      (issue! "blocker" "CANDIDATE_SCHEME_UNCONFIRMED" id
              "连续精馏方案、设备、接管和控制为典型候选，请根据项目资料逐项核对。")
      (when-not (candidate-bindings-current? model)
        (issue! "blocker" "CANDIDATE_SCHEME_BINDINGS_STALE" id
                "候选方案登记的塔或三条物流与当前连接不一致；请重新核对方案与控制对象。")))
    (doseq [[index section] (map-indexed vector (get-in model ["candidate_scheme" "module_basis" "packing_sections" "value"] []))
            :when (> (get section "stage_from") (get section "stage_to"))]
      (issue! "blocker" "MODULE_PACKING_STAGE_RANGE" (str id "/packing_sections/" index)
              "Aspen 填料段起始级大于结束级，请核对原始输入；图面不会显示无效分段。"))
    (when (source-missing? model "title")
      (issue! "warning" "CASE_TITLE_SOURCE_PENDING" id "案例名称的字段来源或依据待确认"))
    (doseq [component (get model "components")
            field (cond-> ["name"] (some? (get component "cas")) (conj "cas"))]
      (when (source-missing? component field)
        (issue! "warning" "COMPONENT_SOURCE_PENDING" (str (get component "id") "/" field) "组分字段来源或依据待确认")))
    (let [simulation (get model "simulation") status (get simulation "run_status") method (get simulation "property_method")]
      (when (source-missing? simulation "run_status")
        (issue! "warning" "RUN_STATUS_SOURCE_PENDING" id "模拟运行状态的字段来源或依据待确认"))
      (when (= "aspen-export" (get-in model ["provenance" "origin"]))
        (issue! "warning" "RUN_STATUS_DECLARED_NOT_VERIFIED" id "Aspen 运行状态由输入方声明，本软件未核对原始 Aspen 记录"))
      (when (contains? #{"warning" "not-converged" "unknown"} status)
        (issue! "warning" "RUN_STATUS_UNVERIFIED" id (str "模拟运行状态为 " status "，须核对源记录及结果适用性")))
      (cond (str/blank? (or method ""))
            (issue! "warning" "PROPERTY_METHOD_PENDING" id "物性方法待定，须核对来源与适用性")
            (source-missing? simulation "property_method")
            (issue! "warning" "PROPERTY_METHOD_SOURCE_PENDING" id "物性方法的字段来源或依据待确认")))
    (doseq [component (get model "components")
            :let [cas (get component "cas")]
            :when (and (some? cas) (not (cas-format-and-check-digit? cas)))]
      (issue! "warning" "CAS_FORMAT_OR_CHECK_DIGIT" (get component "id")
              "CAS 号格式或校验位不正确，请核对来源；校验位不能证明物质身份"))
    (doseq [stream streams]
      (when (and (get rules "require_stream_conditions")
                 (or (some #(nil? (get stream %)) ["temperature_k" "pressure_pa_abs" "mass_flow_kg_h"])
                     (not (contract/composition-complete? model stream))))
        (issue! "blocker" "STREAM_CONDITIONS_PENDING" (get stream "id") "项目规则要求物流温度、绝压、质量流量及组成完整"))
      (when (or (nil? (get stream "mass_flow_kg_h")) (nil? (get stream "mass_fractions")))
        (issue! "warning" "STREAM_DATA_PENDING" (get stream "id") "质量流量或组成待定，不能视为零"))
      (when (and (map? (get stream "mass_fractions"))
                 (not (contract/composition-complete? model stream)))
        (issue! "warning" "STREAM_COMPOSITION_INCOMPLETE" (get stream "id")
                "组成未列出全部登记组分；缺项不能视为零"))
      (doseq [field (cond-> ["name" "from" "to" "mass_flow_kg_h" "mass_fractions"]
                      (some? (get stream "tag")) (conj "tag")
                      (some? (get stream "temperature_k")) (conj "temperature_k")
                      (some? (get stream "pressure_pa_abs")) (conj "pressure_pa_abs"))]
        (when (source-missing? stream field)
          (issue! "blocker" "FIELD_SOURCE_PENDING" (str (get stream "id") "/" field) "字段来源或来源依据待确认")))
      (when (str/blank? (or (get stream "tag") ""))
        (issue! (if (get rules "require_stream_tags") "blocker" "warning") "STREAM_TAG_PENDING" (get stream "id") "物流位号待定")))
    (when (and (= "synthetic" (get-in model ["provenance" "origin"]))
               (or (empty? (get model "components"))
                   (some #(or (nil? (get % "mass_flow_kg_h")) (not (contract/composition-complete? model %))) streams)))
      (issue! "warning" "BALANCE_INCOMPLETE" id "部分合成物流缺少流量或组成，相关单元未进行质量平衡检查"))
    (when (and (get rules "require_verified_balance")
               (or (not= "synthetic" (get-in model ["provenance" "origin"]))
                   (empty? (get model "components"))
                   (not (some (fn [unit] (and (some #(= (get unit "id") (get-in % ["from" "unit_id"])) streams)
                                              (some #(= (get unit "id") (get-in % ["to" "unit_id"])) streams))) (get model "units")))
                   (some #(or (nil? (get % "mass_flow_kg_h")) (not (contract/composition-complete? model %))) streams)))
      (issue! "blocker" "BALANCE_NOT_VERIFIED" id "项目规则要求可检查平衡；当前仅支持完整合成案例的质量平衡检查"))
    (let [decisions (filter #(contains? #{"confirmed" "rejected"} (get % "status")) (get-in content ["pid" "items"]))]
      (when (seq decisions)
        (issue! "warning" "PID_DECISION_UNVERIFIED" id
                (str "本页 " (count decisions) " 项候选决定的人员身份未认证；输入或首版已有记录的来源未核实，不能作为工程签署"))))
    (doseq [utility (get-in content ["pid" "utilities"]) :when (= "relief" (get utility "kind"))]
      (issue! "blocker" "RELIEF_DESIGN_PENDING" (get utility "id")
              "泄放候选需核对保护对象、泄放场景、接管、排放去向、整定压力和排量；不得作为已确认设施"))
    (doseq [signal (get-in content ["pid" "signals"]) :when (= "draft" (get signal "state"))]
      (issue! "blocker" "PID_SIGNAL_REVIEW_PENDING" (get signal "id")
              "明确填写的信号关系仍为草稿，具体接点、信号类型及工程审核待定"))
    (issue! "warning" "ENGINEERING_REVIEW_REQUIRED" id "图形、连接和依据仍需工程师审核；此检查不构成工程批准")
    {:sheet_id id :kind kind :title title :case_id (get model "case_id")
     :input_source (get content "input_source")
     :provenance (get model "provenance") :field_provenance (get model "field_provenance")
     :components (get model "components") :simulation (get model "simulation")
     :engineering_basis (get model "engineering_basis") :candidate_scheme (get model "candidate_scheme") :knowledge_revision knowledge/revision :drawing_rules rules :equipment equipment :junctions junctions :streams streams
     :signal_relations (get-in content ["pid" "signals"] [])
     :edit_journal (get content "edit_journal" []) :issues @issues}))

(defn- diff-values [before after]
  (let [changes (volatile! []) omitted (volatile! 0) limit 5000]
    (letfn [(emit! [path old new old? new?]
              (if (< (count @changes) limit)
                (vswap! changes conj {:path path :before_present old? :before old :after_present new? :after new})
                (vswap! omitted inc)))
            (walk [path old new old? new?]
              (cond
                (= "edit_journal" (last path)) nil
                (and old? new? (= old new)) nil
                (and old? new? (map? old) (map? new))
                (doseq [k (sort (set (concat (keys old) (keys new))))]
                  (walk (conj path k) (get old k) (get new k) (contains? old k) (contains? new k)))
                (and old? new? (vector? old) (vector? new))
                (doseq [i (range (max (count old) (count new)))]
                  (walk (conj path i) (get old i) (get new i) (< i (count old)) (< i (count new))))
                :else (emit! path old new old? new?)))]
      (when (some? before) (walk [] before after true true))
      {:items @changes :omitted @omitted :initial_version (nil? before)})))

(defn- canonical-process [value]
  (cond
    (map? value) (into {} (map (fn [[k v]] [k (canonical-process v)]) value))
    (vector? value) (let [items (mapv canonical-process value)]
                      (if (every? #(and (map? %) (string? (get % "id"))) items)
                        (vec (sort-by #(get % "id") items)) items))
    :else value))

(defn process-differences-page
  "按稳定路径分页比较；每页均从不可变输入重算，不缓存源文件。"
  [reference current offset limit]
  (when-not (and (integer? offset) (<= 0 offset 2147483647) (integer? limit) (<= 1 limit 20000))
    (throw (ex-info "差异分页参数无效" {:error/code :invalid})))
  (let [items (volatile! []) truncated? (volatile! false) seen (volatile! 0)]
    (letfn [(id-vector? [xs]
              (and (every? #(and (map? %) (string? (get % "id"))) xs)
                   (= (count xs) (count (set (map #(get % "id") xs))))))
            (emit! [path before after before? after?]
              (let [index @seen]
                (vswap! seen inc)
                (cond
                  (< index offset) nil
                  (< (count @items) limit) (vswap! items conj {:path path :before before :after after
                                                              :before_present before? :after_present after?})
                  :else (vreset! truncated? true))))
            (walk [path before after before? after?]
              (when-not (or @truncated? (and before? after? (= before after)))
                (cond
                  (and before? after? (map? before) (map? after))
                  (doseq [k (sort (set (concat (keys before) (keys after))))]
                    (walk (str path "/" k) (get before k) (get after k)
                          (contains? before k) (contains? after k)))
                  (and before? after? (vector? before) (vector? after)
                       (id-vector? before) (id-vector? after))
                  (let [a (into {} (map (juxt #(get % "id") identity) before))
                        b (into {} (map (juxt #(get % "id") identity) after))]
                    (doseq [id (sort (set (concat (keys a) (keys b))))]
                      (walk (str path "[id=" id "]") (get a id) (get b id)
                            (contains? a id) (contains? b id))))
                  (and before? after? (vector? before) (vector? after))
                  (doseq [i (range (max (count before) (count after)))]
                    (walk (str path "/" i) (get before i) (get after i)
                          (< i (count before)) (< i (count after))))
                  :else (emit! (if (empty? path) "/" path) before after before? after?))))]
      (walk "" reference current true true)
      {:items @items :truncated @truncated? :offset offset
       :next_offset (when @truncated? (+ offset limit)) :any_difference (pos? @seen)})))

(defn process-differences [reference current]
  (select-keys (process-differences-page reference current 0 20) [:items :truncated]))

(defn migration-preview
  "只读比较保存的独立图页；一致也必须经人工确认，绝不推断对象身份。"
  [snapshot]
  (let [groups (->> (sheets snapshot)
                    (group-by #(get-in % [:content "case" "case_id"]))
                    (sort-by key)
                    (mapv (fn [[case-id pages]]
                            (let [models (map #(get-in % [:content "case"]) pages)
                                  process-count (count (distinct (map #(canonical-process (dissoc % "drawing_rules" "engineering_basis")) models)))
                                  reference (first pages)
                                  reference-model (dissoc (get-in reference [:content "case"]) "drawing_rules" "engineering_basis")
                                  page-data (mapv (fn [{:keys [id kind title content]}]
                                                    {:id id :kind kind :title title
                                                     :differences (when (not= id (:id reference))
                                                                    (process-differences reference-model
                                                                      (dissoc (get content "case") "drawing_rules" "engineering_basis")))
                                                     :candidate_count (count (get-in content ["pid" "items"]))
                                                     :decided_count (count (filter #(contains? #{"confirmed" "rejected"} (get % "status"))
                                                                                   (get-in content ["pid" "items"])))}) pages)]
                              {:case_id case-id :reference_page_id (:id reference) :pages page-data :distinct_process_count process-count
                               :state (cond (= 1 (count pages)) "single" (> process-count 1) "conflict" :else "candidate")
                               :drawing_rules_differ (> (count (distinct (map #(get % "drawing_rules") models))) 1)
                               :engineering_basis_differ (> (count (distinct (map #(get % "engineering_basis") models))) 1)}))))]
    {:format "model-migration-preview/v1" :groups groups
     :note "只读预览；相同 ID 和相同数据均不能证明同一对象，迁移须人工核对并实施事务保护。"}))

(defn- page-identity-issues [pages]
  (mapv (fn [ids]
          {:severity "blocker" :code "PAGE_IDENTITY_CASE_COLLISION"
           :entity (str "pages/" (first ids))
           :message (str "图页 ID 仅大小写不同：" (str/join "、" ids) "；须核对图页身份")})
        (case-colliding-ids (map #(hash-map "id" (:id %)) pages))))

(defn- cross-page-issues [pages page-models]
  (let [bindings? (and (map? page-models)
                       (every? (fn [page] (string? (get page-models (:id page)))) pages))]
    (->> pages
         (group-by (fn [page] [(get-in page [:content "case" "case_id"])
                               (when bindings? (get page-models (:id page)))]))
         (keep (fn [[[case-id model-id] same-case]]
                 (let [models (map #(-> (get-in % [:content "case"])
                                        (dissoc "drawing_rules" "engineering_basis") canonical-process) same-case)]
                   (when (and case-id (> (count same-case) 1) (> (count (distinct models)) 1))
                     {:severity "blocker" :code "CASE_SNAPSHOT_DIVERGENCE" :entity case-id
                      :message (str (if model-id (str "同共享模型 " model-id " 的图页工艺数据不同：")
                                        "同案例图页的工艺数据不同，须逐页核对：")
                                    (str/join "、" (map :id same-case)))}))))
         vec)))

(defn- reviewed-page [{:keys [id kind content] :as sheet} renderer catalog]
  (let [page (sheet-basis sheet renderer)
        model (get content "case") pid (get content "pid")
        analysis (review/evaluate catalog (walk/keywordize-keys (select-keys model ["case_id" "engineering_basis" "candidate_scheme" "units" "streams"]))
                                  (walk/keywordize-keys pid) kind)]
    (cond-> (-> page (assoc :engineering_review analysis)
                (update :issues into (review/issues analysis id)))
      catalog (assoc :sheet_review (sheet-review/assessment catalog (walk/keywordize-keys (select-keys model ["units" "streams"])) analysis kind)
                     :knowledge_pack (:version library/pack)
                     :knowledge_usage (review/merge-refs catalog analysis (trace/references catalog model pid))))))

(defn- selection-issues [pages]
  (for [[[case-id tower] group] (group-by (juxt :case_id #(get-in % [:engineering_review :profile :tower])) pages)
        :when (and tower (some (fn [field] (> (count (set (keep #(get-in % (into [:engineering_review :profile] field)) group))) 1))
                               [[:method] [:professional :heat] [:professional :quality] [:professional :ratio] [:professional :inventory] [:professional :pressureMode] [:professional :industry] [:professional :date]]))]
    {:severity "blocker" :code "REVIEW_METHOD_MISMATCH" :entity tower
     :message (str case-id " / " tower  " 不同图页的项目条件、塔压、供热、质量控制、液位配对或回流比目标冲突，核对图页 " (str/join "、" (map :sheet_id group)))}))

(defn build
  "报告只描述此版本的结构检查；不推定来源、授权或工程审核通过。"
  ([before snapshot editor reason] (build before snapshot editor reason nil))
  ([before snapshot editor reason page-models]
   (build before snapshot editor reason page-models nil))
  ([before snapshot editor reason page-models catalog]
   (let [sheet-data (sheets snapshot)
         renderer-fingerprint (contract/renderer-fingerprint)
         pages (mapv #(reviewed-page % renderer-fingerprint catalog) sheet-data)
         register (design/inspect snapshot)
         issues (vec (concat (:issues register) (selection-issues pages) (page-identity-issues sheet-data) (cross-page-issues sheet-data page-models) (mapcat :issues pages)))]
     {:report_version "1.23.0" :design_review register :snapshot_sha256 (sha256 snapshot)
      :gate (if (some #(= "blocker" (:severity %)) issues) "blocked" "ready-for-review")
      :gate_scope "数据与图面锚点检查；不构成工程审批、图例授权证明或正式出图许可"
      :editor (when-not (str/blank? (or editor "")) editor)
      :editor_identity_verified false :reason (when-not (str/blank? (or reason "")) reason)
      :pages pages :issues issues :changes (diff-values before snapshot)})))
