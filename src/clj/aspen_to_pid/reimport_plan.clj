(ns aspen-to-pid.reimport-plan
  "只读识别结构差异和必要依赖；不生成或提交目标模型。"
  (:require [aspen-to-pid.contract :as contract]
            [aspen-to-pid.evidence :as evidence]
            [clojure.set :as set]
            [clojure.string :as str]))

(defn- invalid! [message]
  (throw (ex-info message {:error/code :invalid})))

(defn- by-id [items] (into {} (map (juxt #(get % "id") identity) items)))
(defn- op-key [& parts] (str/join ":" parts))
(defn- delta [old new]
  {:added (sort (set/difference (set (keys new)) (set (keys old))))
   :removed (sort (set/difference (set (keys old)) (set (keys new))))
   :common (sort (set/intersection (set (keys old)) (set (keys new))))})
(defn- operation [key kind before after]
  {:key key :kind kind :before before :after after})

(defn- endpoint-op-key [stream side]
  (op-key "stream" "endpoint" stream side))

(defn- field-op-key [stream field]
  (op-key "stream" "field" stream field))

(defn- changed-object-fields [domain identity-key old-objects new-objects incoming-items ids fields]
  (let [indices (into {} (map-indexed (fn [index item] [(get item "id") index]) incoming-items))]
    (mapcat
     (fn [id]
       (let [a (get old-objects id) b (get new-objects id)]
         (keep (fn [field]
                 (let [before (get a field) after (get b field)
                       present-before (contains? a field) present-after (contains? b field)
                       origin (or (get-in a ["field_provenance" field "origin"]) "unknown")]
                   (when (or (not= before after) (not= present-before present-after))
                     (assoc (operation (op-key domain "field" id field) (str domain "-field") before after)
                            identity-key id :field field :source_index (get indices id)
                            :before_present present-before :after_present present-after
                            :previous_origin origin
                            :protected (and (some? before) (contains? #{"manual" "assumption" "unknown"} origin))))))
               fields))) ids)))

(defn- changed-case-fields [domain old incoming fields]
  (keep (fn [field]
          (let [before (get old field) after (get incoming field)
                before? (contains? old field) after? (contains? incoming field)
                origin (or (get-in old ["field_provenance" field "origin"]) "unknown")]
            (when (or (not= before after) (not= before? after?))
              (assoc (operation (op-key domain "field" field) (str domain "-field") before after)
                     :field field :before_present before? :after_present after?
                     :source_path (if (= domain "case") (str "/" field) (str "/simulation/" field))
                     :previous_origin origin
                     :protected (and (some? before) (contains? #{"manual" "assumption" "unknown"} origin)))))) fields))

(defn- changed-port-fields [uid pid old incoming unit-index port-index]
  (keep (fn [field]
          (let [before (get old field) after (get incoming field)
                before? (contains? old field) after? (contains? incoming field)
                origin (or (get-in old ["field_provenance" field "origin"]) "unknown")]
            (when (or (not= before after) (not= before? after?))
              (assoc (operation (op-key "port" "field" uid pid field) "port-field" before after)
                     :unit_id uid :port_id pid :field field :before_present before? :after_present after?
                     :source_path (str "/units/" unit-index "/ports/" port-index "/" field)
                     :previous_origin origin
                     :protected (and (some? before) (contains? #{"manual" "assumption" "unknown"} origin))))))
        ["side" "offset" "symbol_binding" "service" "phase" "process_role"]))

(defn- changed-design-conditions [old-units new-units unit-indices ids]
  (mapcat (fn [uid]
            (let [old (get-in old-units [uid "design_conditions"] {})
                  incoming (get-in new-units [uid "design_conditions"] {})]
              (keep (fn [field]
                      (let [before (get old field) after (get incoming field)
                            before? (contains? old field) after? (contains? incoming field)]
                        (when (or (not= before after) (not= before? after?))
                          (assoc (operation (op-key "unit" "design" uid field) "unit-design" before after)
                                 :unit_id uid :field field :before_present before? :after_present after?
                                 :source_path (str "/units/" (get unit-indices uid) "/design_conditions/" field)
                                 :previous_origin "manual-or-unverified" :protected before?))))
                    ["temperature_k" "pressure_pa_abs"]))) ids))

(def ^:private engineering-spec-field-order
  "设备工程规格字段的对照顺序；与 contract 目录一致。"
  ["material" "inner_diameter_mm" "tangent_height_mm" "length_mm" "volume_m3" "tray_count" "tray_spacing_mm"
   "packing_height_mm" "heat_exchange_area_m2" "rated_flow_m3_h" "head_m" "motor_power_kw"
   "weight_empty_kg" "weight_operating_kg"])

(defn- changed-engineering-specs [old-units new-units unit-indices ids]
  (mapcat (fn [uid]
            (let [old (get-in old-units [uid "engineering_specs"] {})
                  incoming (get-in new-units [uid "engineering_specs"] {})]
              (keep (fn [field]
                      (let [before (get old field) after (get incoming field)
                            before? (contains? old field) after? (contains? incoming field)]
                        (when (or (not= before after) (not= before? after?))
                          (assoc (operation (op-key "unit" "spec" uid field) "unit-spec" before after)
                                 :unit_id uid :field field :before_present before? :after_present after?
                                 :source_path (str "/units/" (get unit-indices uid) "/engineering_specs/" field)
                                 :previous_origin "manual-or-unverified" :protected before?))))
                    engineering-spec-field-order))) ids))

(defn- identity-collisions [kind old-ids new-ids unit-id]
  (->> (set/union (set old-ids) (set new-ids))
       (group-by str/lower-case) vals (filter #(> (count %) 1))
       (map (fn [ids] (cond-> {:object_type kind :ids (vec (sort ids))}
                        unit-id (assoc :unit_id unit-id))))
       (sort-by (juxt :object_type :unit_id :ids))))

(defn- attach-dependencies [op old-units new-units old-streams new-streams op-keys]
  (let [kind (:kind op) uid (:unit_id op) port (:port_id op)
        target (:after op)
        add-key (when (and (contains? #{"stream-add" "stream-endpoint"} kind) (map? target))
                  (let [unit (get target "unit_id") port-id (get target "port_id")
                        old-unit (get old-units unit)
                        old-ports (by-id (get old-unit "ports"))]
                    (cond
                      (nil? old-unit) (op-key "unit" "add" unit)
                      (nil? (get old-ports port-id)) (op-key "port" "add" unit port-id)
                      (not= (get-in old-ports [port-id "direction"])
                            (get-in (by-id (get-in new-units [unit "ports"])) [port-id "direction"]))
                      (op-key "port" "direction" unit port-id))))
        occupied-keys (when (and (contains? #{"stream-add" "stream-endpoint"} kind) (map? target))
                        (for [[sid stream] old-streams
                              side ["from" "to"]
                              :let [endpoint (get stream side) next-stream (get new-streams sid)
                                    next-end (get next-stream side)]
                              :when (and (= target endpoint) (not (and (= sid (:stream_id op)) (= side (:side op))))
                                         (not= endpoint next-end))]
                          (if (nil? next-stream) (op-key "stream" "remove" sid)
                              (endpoint-op-key sid side))))
        detach? (contains? #{"unit-remove" "port-remove" "port-direction"} kind)
        detach-keys (when detach?
                      (for [[sid stream] old-streams
                            side ["from" "to"]
                            :let [endpoint (get stream side)]
                            :when (and (= uid (get endpoint "unit_id"))
                                       (or (= kind "unit-remove") (= port (get endpoint "port_id"))))
                            :let [next-stream (get new-streams sid) next-end (get next-stream side)]
                            :when (not= endpoint next-end)]
                        (if (nil? next-stream) (op-key "stream" "remove" sid)
                            (endpoint-op-key sid side))))
        component-add-keys (when (and (= "stream-field" kind) (= "mass_fractions" (:field op)) (map? target))
                             (map #(op-key "component" "add" %) (keys target)))
        component-remove-keys (when (= "component-remove" kind)
                                (for [[sid stream] old-streams
                                      :let [before (get stream "mass_fractions") next-stream (get new-streams sid)
                                            after (get next-stream "mass_fractions")]
                                      :when (and (map? before) (contains? before (:component_id op))
                                                 (not= before after))]
                                  (if (nil? next-stream) (op-key "stream" "remove" sid)
                                      (field-op-key sid "mass_fractions"))))
        design-unit-key (when (and (contains? #{"unit-design" "unit-spec"} kind) (nil? (get old-units uid))) (op-key "unit" "add" uid))
        new-stream-key (when (and (= "stream-field" kind) (nil? (get old-streams (:stream_id op))))
                         (op-key "stream" "add" (:stream_id op)))
        dependencies (->> (concat (when add-key [add-key]) (when design-unit-key [design-unit-key]) (when new-stream-key [new-stream-key]) occupied-keys detach-keys component-add-keys component-remove-keys)
                          (filter op-keys) distinct sort vec)]
    (assoc op :depends_on dependencies)))

(defn structural-plan
  "列出结构及物流工况差异和已知依赖，供人工核对；不是可提交决策。"
  [old incoming]
  (when-not (and (contract/legacy-editable-case? old) (contract/legacy-editable-case? incoming)
                 (contract/valid-case? old) (contract/valid-case? incoming))
    (invalid! "工艺模型不符合数据契约"))
  (when-not (and (= (get old "case_id") (get incoming "case_id"))
                 (= (get-in old ["provenance" "origin"]) (get-in incoming ["provenance" "origin"])))
    (invalid! "案例身份或来源类型不同，不能自动建立结构对照"))
  (let [old-components (by-id (get old "components")) new-components (by-id (get incoming "components"))
        old-units (by-id (get old "units")) new-units (by-id (get incoming "units"))
        old-streams (by-id (get old "streams")) new-streams (by-id (get incoming "streams"))
        cd (delta old-components new-components) ud (delta old-units new-units) sd (delta old-streams new-streams)
        components (concat (map #(assoc (operation (op-key "component" "add" %) "component-add" nil (get new-components %)) :component_id %) (:added cd))
                           (map #(assoc (operation (op-key "component" "remove" %) "component-remove" (get old-components %) nil) :component_id %) (:removed cd)))
        units (concat (map #(assoc (operation (op-key "unit" "add" %) "unit-add" nil (dissoc (get new-units %) "design_conditions" "engineering_specs")) :unit_id %) (:added ud))
                      (map #(assoc (operation (op-key "unit" "remove" %) "unit-remove" (get old-units %) nil) :unit_id %) (:removed ud)))
        unit-indices (into {} (map-indexed (fn [index unit] [(get unit "id") index]) (get incoming "units")))
        changed-units (mapcat (fn [uid]
                                (let [a (get old-units uid) b (get new-units uid)
                                      ap (by-id (get a "ports")) bp (by-id (get b "ports")) pd (delta ap bp)
                                      port-indices (into {} (map-indexed (fn [index port] [(get port "id") index]) (get b "ports")))]
                                  (concat
                                   (when (not= (get a "type") (get b "type"))
                                     [(assoc (operation (op-key "unit" "type" uid) "unit-type" (get a "type") (get b "type")) :unit_id uid)])
                                   (map #(assoc (operation (op-key "port" "add" uid %) "port-add" nil (get bp %)) :unit_id uid :port_id %) (:added pd))
                                   (map #(assoc (operation (op-key "port" "remove" uid %) "port-remove" (get ap %) nil) :unit_id uid :port_id %) (:removed pd))
                                   (keep (fn [pid]
                                           (when (not= (get-in ap [pid "direction"]) (get-in bp [pid "direction"]))
                                             (assoc (operation (op-key "port" "direction" uid pid) "port-direction"
                                                               (get-in ap [pid "direction"]) (get-in bp [pid "direction"]))
                                                    :unit_id uid :port_id pid))) (:common pd))
                                   (mapcat (fn [pid] (changed-port-fields uid pid (get ap pid) (get bp pid) (get unit-indices uid) (get port-indices pid))) (:common pd))))) (:common ud))
        new-stream-baselines (into {} (map (fn [id] [id (assoc (dissoc (get new-streams id) "field_provenance") "temperature_k" nil "pressure_pa_abs" nil "mass_flow_kg_h" nil "mass_fractions" nil)]) (:added sd)))
        streams (concat (map #(assoc (operation (op-key "stream" "add" %) "stream-add" nil (get new-stream-baselines %)) :stream_id %) (:added sd))
                        (map #(assoc (operation (op-key "stream" "remove" %) "stream-remove" (get old-streams %) nil) :stream_id %) (:removed sd))
                        (mapcat (fn [sid]
                                  (keep (fn [side]
                                          (let [a (get-in old-streams [sid side]) b (get-in new-streams [sid side])]
                                            (when (not= a b)
                                              (assoc (operation (endpoint-op-key sid side) "stream-endpoint" a b)
                                                     :stream_id sid :side side)))) ["from" "to"])) (:common sd)))
        component-fields (changed-object-fields "component" :component_id old-components new-components (get incoming "components") (:common cd) ["name" "cas"])
        unit-fields (changed-object-fields "unit" :unit_id old-units new-units (get incoming "units") (:common ud) ["name" "tag" "process_role"])
        design-fields (changed-design-conditions old-units new-units unit-indices (sort (concat (:common ud) (:added ud))))
        spec-fields (changed-engineering-specs old-units new-units unit-indices (sort (concat (:common ud) (:added ud))))
        stream-fields (changed-object-fields "stream" :stream_id old-streams new-streams (get incoming "streams") (:common sd)
                                             ["name" "tag" "temperature_k" "pressure_pa_abs" "mass_flow_kg_h" "mass_fractions" "boundary"])
        new-stream-fields (map #(assoc % :before_present false :previous_origin "unknown" :protected false)
                               (changed-object-fields "stream" :stream_id new-stream-baselines new-streams (get incoming "streams") (:added sd)
                                                      ["temperature_k" "pressure_pa_abs" "mass_flow_kg_h" "mass_fractions"]))
        case-fields (changed-case-fields "case" old incoming ["title" "candidate_scheme"])
        simulation-fields (changed-case-fields "simulation" (get old "simulation") (get incoming "simulation") ["run_status" "property_method" "aspen_version"])
        all (vec (concat components units changed-units streams case-fields simulation-fields component-fields unit-fields design-fields spec-fields stream-fields new-stream-fields))
        op-keys (set (map :key all))
        add-stream-targets (fn [op]
                             (if (= "stream-add" (:kind op))
                               (let [stream (:after op)
                                     endpoint-deps (mapcat (fn [side]
                                                             (:depends_on (attach-dependencies (assoc op :after (get stream side) :side side) old-units new-units old-streams new-streams op-keys))) ["from" "to"])
                                     deps endpoint-deps]
                                 (assoc op :depends_on (vec (sort (distinct deps)))))
                               (attach-dependencies op old-units new-units old-streams new-streams op-keys)))
        result (mapv add-stream-targets all)
        ambiguous (vec (concat (identity-collisions "component" (keys old-components) (keys new-components) nil)
                               (identity-collisions "unit" (keys old-units) (keys new-units) nil)
                               (identity-collisions "stream" (keys old-streams) (keys new-streams) nil)
                               (mapcat (fn [uid]
                                         (identity-collisions "port" (keys (by-id (get-in old-units [uid "ports"])))
                                                              (keys (by-id (get-in new-units [uid "ports"]))) uid))
                                       (:common ud))))]
    {:operations result :case_insensitive_identity_conflicts ambiguous
     :unverified ["历史身份、字段来源、图例、图页引用和 P&ID 候选尚未校验" "仅列出部分结构及物流工况依赖；不能仅凭本检查确认保存"]}))

(defn check-dependencies
  "仅检查已知依赖是否被选中；结果不是有效模型或提交许可。"
  [plan selected]
  (when-not (and (vector? selected) (every? string? selected) (= (count selected) (count (set selected))))
    (invalid! "所选结构项无效"))
  (let [operations (:operations plan) by-key (into {} (map (juxt :key identity) operations))
        chosen (set selected) unknown (sort (set/difference chosen (set (keys by-key))))]
    (when (seq unknown) (invalid! "所选结构项不在当前预览中"))
    {:missing (->> selected (mapcat (fn [key] (for [dep (:depends_on (get by-key key)) :when (not (contains? chosen dep))]
                                              {:operation key :dependency dep}))) vec)
     :case_insensitive_identity_conflicts (:case_insensitive_identity_conflicts plan)
     :unverified (:unverified plan)
     :note "仅检查已知依赖；模型、历史身份和工程影响尚未验证，不能据此提交。"}))

(defn- edit-id [items id f]
  (mapv (fn [item] (if (= id (get item "id")) (f item) item)) items))

(defn- preview-operation [model op]
  (let [kind (:kind op) uid (:unit_id op) pid (:port_id op) sid (:stream_id op)
        item (or (:after op) (:before op))]
    (case kind
      "case-field" (if (:after_present op) (assoc model (:field op) (:after op)) (dissoc model (:field op)))
      "simulation-field" (update model "simulation" (fn [simulation] (if (:after_present op) (assoc simulation (:field op) (:after op)) (dissoc simulation (:field op)))))
      "component-add" (update model "components" conj (:after op))
      "component-remove" (update model "components" (fn [items] (filterv #(not= (get item "id") (get % "id")) items)))
      "component-field" (update model "components" edit-id (:component_id op) #(if (:after_present op) (assoc % (:field op) (:after op)) (dissoc % (:field op))))
      "unit-add" (update model "units" conj (:after op))
      "unit-remove" (update model "units" (fn [items] (filterv #(not= uid (get % "id")) items)))
      "unit-type" (update model "units" edit-id uid #(assoc % "type" (:after op)))
      "unit-field" (update model "units" edit-id uid #(if (:after_present op) (assoc % (:field op) (:after op)) (dissoc % (:field op))))
      "unit-design" (update model "units" edit-id uid
                            (fn [unit] (let [conditions (if (:after_present op)
                                                         (assoc (get unit "design_conditions" {}) (:field op) (:after op))
                                                         (dissoc (get unit "design_conditions" {}) (:field op)))]
                                         (if (seq conditions) (assoc unit "design_conditions" conditions)
                                           (dissoc unit "design_conditions")))))
      "unit-spec" (update model "units" edit-id uid
                          (fn [unit] (let [specs (if (:after_present op)
                                                   (assoc (get unit "engineering_specs" {}) (:field op) (:after op))
                                                   (dissoc (get unit "engineering_specs" {}) (:field op)))]
                                       (if (seq specs) (assoc unit "engineering_specs" specs)
                                         (dissoc unit "engineering_specs")))))
      "port-add" (update model "units" edit-id uid #(update % "ports" conj (:after op)))
      "port-remove" (update model "units" edit-id uid #(update % "ports" (fn [ports] (filterv (fn [port] (not= pid (get port "id"))) ports))))
      "port-direction" (update model "units" edit-id uid #(update % "ports" edit-id pid (fn [port] (assoc port "direction" (:after op)))))
      "port-field" (update model "units" edit-id uid #(update % "ports" edit-id pid (fn [port] (if (:after_present op) (assoc port (:field op) (:after op)) (dissoc port (:field op))))))
      "stream-add" (update model "streams" conj (:after op))
      "stream-remove" (update model "streams" (fn [items] (filterv #(not= sid (get % "id")) items)))
      "stream-endpoint" (update model "streams" edit-id sid #(assoc % (:side op) (:after op)))
      "stream-field" (update model "streams" edit-id sid #(if (:after_present op) (assoc % (:field op) (:after op)) (dissoc % (:field op))))
      (invalid! "未知结构操作"))))

(defn unrepresented-differences
  "在内存采用所有已列出项，再列出仍不能逐项选择的源模型差异；不校验或返回模型。"
  ([old incoming plan] (unrepresented-differences old incoming plan 0))
  ([old incoming plan offset]
   (let [represented (reduce preview-operation old (:operations plan))]
     (evidence/process-differences-page represented incoming offset 20))))

(defn preview-selected-structure
  "从源数据重算只读候选并检查契约；不处理来源、图形、历史或保存。"
  [old incoming selected]
  (let [plan (structural-plan old incoming)
        check (check-dependencies plan selected)
        chosen (set selected)
        blocked? (or (seq (:missing check)) (seq (:case_insensitive_identity_conflicts plan)))
        candidate (when-not blocked? (reduce preview-operation old (filter #(contains? chosen (:key %)) (:operations plan))))]
    {:candidate candidate
     :model_valid (when candidate (boolean (contract/valid-case? candidate)))
     :model_diagnostics (when candidate (contract/case-validation-diagnostics candidate))
     :missing (:missing check)
     :case_insensitive_identity_conflicts (:case_insensitive_identity_conflicts plan)
     :note "仅检查所选项形成的临时工艺模型；不能仅凭本检查保存，还须重新验证字段来源、历史身份、图例和图册。"}))

(defn page-binding-check
  "只读检查临时模型全部显式绑定与单页映射和锚点的字段一致性；不证明图例适用。"
  [model page]
  (when model
    (let [content (get page "content")
          overrides (or (get-in page ["case_local" "drawing_rules" "unit_symbols"])
                        (get-in content ["case" "drawing_rules" "unit_symbols"])
                        (get-in model ["drawing_rules" "unit_symbols"]) {})
          units (by-id (get model "units"))
          symbols (by-id (get content "symbols"))
          unit-issues (for [[uid binding] overrides
                            :let [unit (get units uid) symbol (get symbols (get binding "symbol_id"))
                                  reason (cond (nil? unit) "本页专属图例绑定的设备已删除"
                                               (nil? symbol) "本页专属图例不存在"
                                               (not= (get unit "type") (get symbol "kind")) "本页专属图例与设备类型不匹配"
                                               :else nil)]
                            :when reason]
                        {:unit_id uid :port_id nil :reason reason})
          issues (for [unit (get model "units") port (get unit "ports")
                       :let [binding (get port "symbol_binding")] :when binding
                       :let [kind (get unit "type") symbol-id (or (get-in page ["case_local" "drawing_rules" "unit_symbols" (get unit "id") "symbol_id"])
                                                                    (contract/unit-symbol-id model unit (get content "mapping")))
                             symbol (first (filter (fn [item] (and (= symbol-id (get item "id")) (= kind (get item "kind"))))
                                                   (get content "symbols")))
                             anchor (first (filter (fn [item] (= (get binding "port_id") (get item "id")))
                                                   (get-in symbol ["catalog" "port_definitions"])))
                             reason (cond
                                      (nil? symbol) "设备类型未配置有效图例"
                                      (not= symbol-id (get binding "symbol_id")) "端口绑定的图例与本页映射不同"
                                      (nil? anchor) "图例中不存在绑定锚点"
                                      (not= (get port "direction") (get anchor "direction")) "端口方向与图例锚点不同"
                                      (not= (get port "side") (get anchor "side")) "端口方位与图例锚点不同"
                                      (not= (get port "offset") (get anchor "offset")) "端口偏移与图例锚点不同"
                                      :else nil)] :when reason]
                   {:unit_id (get unit "id") :port_id (get port "id") :reason reason})
          all (vec (concat unit-issues issues))]
      {:checked true :conflicts (vec (take 20 all)) :total (count all) :truncated (> (count all) 20)})))

(defn selected-page-impacts
  "只读列出选择涉及的旧图面和候选；不清理图页、不修改审核状态。"
  [old plan pages selected]
  (check-dependencies plan selected)
  (let [chosen (set selected)
        ops (filter #(contains? chosen (:key %)) (:operations plan))
        removed-units (set (keep #(when (= "unit-remove" (:kind %)) (:unit_id %)) ops))
        removed-streams (set (keep #(when (= "stream-remove" (:kind %)) (:stream_id %)) ops))
        changed-unit-ids (set (keep #(when (= "unit-type" (:kind %)) (:unit_id %)) ops))
        changed-ports (set (keep #(when (contains? #{"port-remove" "port-direction" "port-field"} (:kind %)) [(:unit_id %) (:port_id %)]) ops))
        direct-streams (set (keep #(when (contains? #{"stream-remove" "stream-endpoint"} (:kind %)) (:stream_id %)) ops))
        attached-streams (set (keep (fn [stream]
                                      (when (some (fn [endpoint]
                                                    (or (or (contains? changed-unit-ids (get endpoint "unit_id"))
                                                            (contains? removed-units (get endpoint "unit_id")))
                                                        (contains? changed-ports [(get endpoint "unit_id") (get endpoint "port_id")])))
                                                  [(get stream "from") (get stream "to")])
                                        (get stream "id"))) (get old "streams")))
        review-streams (set/union direct-streams attached-streams)
        required-kinds (set (keep (fn [op] (case (:kind op)
                                           "unit-add" (get (:after op) "type")
                                           "unit-type" (:after op)
                                           nil)) ops))]
    (mapv
     (fn [page]
       (let [content (get page "content") positions (get content "positions") routes (get content "routes")
             offsets (get content "label_offsets") candidates (get-in content ["pid" "items"])
             mapping (get content "mapping") symbols (get content "symbols")]
         {:sheet_id (get-in page ["sheet" "id"])
          :old_routes_requiring_review (vec (sort (filter #(contains? routes (str "stream:" %)) review-streams)))
          :removed_unit_positions (vec (sort (filter #(contains? positions (str "unit:" %)) removed-units)))
          :removed_stream_boundary_positions (vec (sort (for [id removed-streams side ["in" "out"]
                                                              :let [key (str "boundary:" side ":" id)]
                                                              :when (contains? positions key)] key)))
          :removed_stream_label_offsets (vec (sort (filter #(contains? offsets (str "stream:" %)) removed-streams)))
          :removed_stream_candidates (mapv (fn [item] {:id (get item "id") :stream_id (get item "stream_id") :status (get item "status")})
                                           (filter #(contains? removed-streams (get % "stream_id")) candidates))
          :missing_symbol_types (vec (sort (remove (fn [kind]
                                                     (let [symbol-id (get mapping kind)]
                                                       (some #(and (= symbol-id (get % "id")) (= kind (get % "kind"))) symbols))) required-kinds)))
          :decisions_needing_review (if (seq chosen) (count (filter #(contains? #{"confirmed" "rejected"} (get % "status")) candidates)) 0)}))
     pages)))
