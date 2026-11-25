(ns aspen-to-pid.branch-topology
  "独立支路拓扑候选检查器；尚未用于输入、保存或工程审核。"
  (:require [aspen-to-pid.contract :as contract] [clojure.string :as str]))

(defn- identifier? [x]
  (and (string? x) (boolean (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" x))))

(defn- text? [x limit] (and (string? x) (not (str/blank? x)) (<= (count x) limit)))
(defn- keys-exact? [x expected] (and (map? x) (= (set (keys x)) expected)))
(defn- fold [x] (.toLowerCase ^String x java.util.Locale/ROOT))

(defn- port? [port]
  (and (keys-exact? port #{"id" "direction"}) (identifier? (get port "id"))
       (contains? #{"in" "out"} (get port "direction"))))

(defn- junction? [junction]
  (let [source (get junction "source") ports (get junction "ports")]
    (and (keys-exact? junction #{"id" "name" "ports" "source"})
         (identifier? (get junction "id")) (text? (get junction "name") 200)
         (keys-exact? source #{"origin" "source_reference"})
         (contains? #{"aspen-export" "manual" "imported" "synthetic" "unknown"} (get source "origin"))
         (if (= "unknown" (get source "origin"))
           (or (nil? (get source "source_reference")) (text? (get source "source_reference") 500))
           (text? (get source "source_reference") 500))
         (vector? ports) (<= 1 (count ports) 40) (every? port? ports))))

(defn- unit-topology? [unit]
  (let [ports (get unit "ports")]
    (and (map? unit) (identifier? (get unit "id")) (vector? ports) (<= 1 (count ports) 40)
         (every? #(and (map? %) (identifier? (get % "id"))
                       (contains? #{"in" "out"} (get % "direction"))) ports))))

(defn- collisions [items scope]
  (->> items (group-by #(fold (get % "id")))
       (sort-by key)
       (keep (fn [[_ matches]]
               (when (> (count matches) 1)
                 (let [ids (sort (map #(get % "id") matches))]
                   {:severity (if (< (count (set ids)) (count ids)) "error" "blocker")
                    :code "IDENTITY_COLLISION" :scope scope :ids (vec ids)}))))))

(defn check
  "仅检查 0.3.0 候选的连接点、端口及物流引用；不校验物性、平衡、来源真实性或工程规范。"
  [model]
  (let [units (get model "units") junctions (get model "junctions") streams (get model "streams")]
    (if-not (and (map? model) (= "0.3.0" (get model "schema_version"))
                 (vector? units) (<= 1 (count units) 100) (every? unit-topology? units)
                 (vector? junctions) (<= (count junctions) 100) (every? junction? junctions)
                 (vector? streams) (<= 1 (count streams) 300)
                 (every? #(and (map? %) (identifier? (get % "id"))
                               (contains? % "from") (contains? % "to")) streams))
      {:valid_topology false :identity_ambiguous false
       :issues [{:severity "error" :code "TOPOLOGY_SHAPE"}]}
      (let [issues (volatile! [])
            add! #(vswap! issues conj %)
            models {"unit_id" (into {} (map (juxt #(get % "id") identity) units))
                    "junction_id" (into {} (map (juxt #(get % "id") identity) junctions))}
            uses (volatile! [])]
        (doseq [[items scope] [[units "units"] [junctions "junctions"] [streams "streams"]]
                issue (collisions items scope)] (add! issue))
        (doseq [[objects kind] [[units "unit"] [junctions "junction"]] object objects
                issue (collisions (get object "ports") (str kind "/" (get object "id") "/ports"))]
          (add! issue))
        (doseq [stream streams]
          (when (and (nil? (get stream "from")) (nil? (get stream "to")))
            (add! {:severity "error" :code "TWO_BOUNDARIES" :stream_id (get stream "id")}))
          (doseq [[side direction] [["from" "out"] ["to" "in"]]
                  :let [endpoint (get stream side)] :when (some? endpoint)]
            (let [type (cond (keys-exact? endpoint #{"unit_id" "port_id"}) "unit_id"
                             (keys-exact? endpoint #{"junction_id" "port_id"}) "junction_id")
                  object-id (get endpoint type) port-id (get endpoint "port_id")
                  object (get-in models [type object-id])
                  port (first (filter #(= port-id (get % "id")) (get object "ports")))]
              (if (and type (identifier? object-id) (identifier? port-id) port (= direction (get port "direction")))
                (vswap! uses conj {:endpoint [type object-id port-id] :stream_id (get stream "id")})
                (add! {:severity "error" :code "INVALID_ENDPOINT" :stream_id (get stream "id") :side side})))))
        (doseq [[endpoint matches] (sort-by key (group-by :endpoint @uses)) :when (> (count matches) 1)]
          (add! {:severity "error" :code "PORT_OCCUPIED" :endpoint endpoint
                 :streams (vec (sort (map :stream_id matches)))}))
        {:valid_topology (not-any? #(= "error" (:severity %)) @issues)
         :identity_ambiguous (boolean (some #(= "blocker" (:severity %)) @issues))
         :issues @issues}))))

(declare check-complete-candidate)

(defn preview-upgrade
  "只在内存构造升级候选；不推断连接点、不修改历史或持久化数据。"
  [model]
  (when-not (and (contains? #{"0.1.0" "0.2.0"} (get model "schema_version"))
                 (contract/valid-case? model))
    (throw (ex-info "旧模型无效或版本不受支持，未生成升级候选" {:error/code :invalid})))
  (let [candidate (assoc model "schema_version" "0.3.0" "junctions" [])
        topology (check-complete-candidate candidate)]
    (when-not (and (:valid_topology topology) (:valid_fields topology))
      (throw (ex-info "升级候选的拓扑无效，未生成候选" {:error/code :invalid :issues (:issues topology)})))
    {:candidate candidate
     :report {:source_version (get model "schema_version") :target_version "0.3.0"
              :added_junctions 0 :inferred_connections 0 :identity_ambiguous (:identity_ambiguous topology)
              :issues (:issues topology)
              :note "只读候选；原始快照和来源字节未修改，尚不可用于正式保存。"}}))

(defn- virtual-unit-ids [model]
  (let [reserved (set (map (comp fold #(get % "id")) (get model "units")))]
    (loop [remaining (get model "junctions") used reserved next-id 1 result {}]
      (if-let [junction (first remaining)]
        (let [candidate (str "candidate-junction-" next-id)]
          (if (contains? used (fold candidate))
            (recur remaining used (inc next-id) result)
            (recur (rest remaining) (conj used (fold candidate)) (inc next-id)
                   (assoc result (get junction "id") candidate))))
        result))))

(defn- component-flow-summary [components incoming outgoing]
  (let [all (concat incoming outgoing)]
    (mapv (fn [component]
            (let [id (get component "id")
                  missing (mapv #(get % "id")
                                (filter #(or (nil? (get % "mass_flow_kg_h"))
                                             (not (contains? (get % "mass_fractions") id))) all))
                  precision-limited (mapv #(get % "id")
                                          (filter (fn [stream]
                                                    (let [flow (get stream "mass_flow_kg_h")
                                                          fraction (get-in stream ["mass_fractions" id])]
                                                      (and (some? flow) (some? fraction) (not (zero? flow)) (not (zero? fraction))
                                                           (< (Math/abs (double (* flow fraction))) Double/MIN_NORMAL)))) all))
                  complete? (and (seq incoming) (seq outgoing) (empty? missing) (empty? precision-limited))
                  total (fn [items] (reduce + 0 (map #(* (get % "mass_flow_kg_h") (get-in % ["mass_fractions" id])) items)))
                  in-value (when complete? (total incoming))
                  out-value (when complete? (total outgoing))]
              {:component_id id :name (get component "name") :complete (boolean complete?)
               :missing_streams missing :precision_limited_streams precision-limited
               :incoming_kg_h in-value :outgoing_kg_h out-value
               :difference_kg_h (when complete? (- in-value out-value))})) components)))

(defn junction-flow-summary
  "仅汇总已验证候选中显式给出的连接点质量流量；不判定平衡或推断缺失值。"
  [model]
  (when-not (:candidate_contract_ok (check-complete-candidate model))
    (throw (ex-info "候选契约无效，不能汇总连接点流量" {:error/code :invalid})))
  (mapv (fn [junction]
          (let [id (get junction "id")
                incoming (filterv #(= id (get-in % ["to" "junction_id"])) (get model "streams"))
                outgoing (filterv #(= id (get-in % ["from" "junction_id"])) (get model "streams"))
                all (concat incoming outgoing)
                missing (mapv #(get % "id") (filter #(nil? (get % "mass_flow_kg_h")) all))
                complete? (and (seq incoming) (seq outgoing) (empty? missing))
                total (fn [items] (reduce + 0 (map #(get % "mass_flow_kg_h") items)))
                in-value (when complete? (total incoming))
                out-value (when complete? (total outgoing))]
            {:junction_id id :name (get junction "name")
             :incoming_streams (mapv #(get % "id") incoming)
             :outgoing_streams (mapv #(get % "id") outgoing)
             :missing_flow_streams missing :complete (boolean complete?)
             :incoming_kg_h in-value :outgoing_kg_h out-value
             :difference_kg_h (when complete? (- in-value out-value))
             :component_summary (component-flow-summary (get model "components") incoming outgoing)}))
        (get model "junctions")))

(defn check-complete-candidate
  "在内存验证支路候选的全量字段；不保存、不验证节点物料平衡或工程语义。"
  [model]
  (let [topology (check model)]
    (if-not (:valid_topology topology)
      (assoc topology :valid_fields false :candidate_contract_ok false)
      (let [ids (virtual-unit-ids model)
            virtual (into {} (map (fn [junction]
                                    (let [id (get ids (get junction "id"))]
                                      [id {"id" id "ports" (get junction "ports")}]))
                                  (get model "junctions")))
            project-endpoint (fn [endpoint]
                               (if (and (map? endpoint) (contains? endpoint "junction_id"))
                                 {"unit_id" (get ids (get endpoint "junction_id")) "port_id" (get endpoint "port_id")}
                                 endpoint))
            projection (-> model (assoc "schema_version" "0.2.0") (dissoc "junctions")
                           (update "streams" #(mapv (fn [stream] (-> stream (update "from" project-endpoint)
                                                                     (update "to" project-endpoint))) %)))
            field-check (contract/check-branch-case-projection projection virtual)
            valid? (:valid field-check)
            components (get model "components")
            component-issues (when (and (vector? components) (every? #(identifier? (get % "id")) components))
                               (collisions components "components"))
            issues (vec (concat (:issues topology) component-issues))
            ambiguous? (boolean (some #(= "blocker" (:severity %)) issues))]
        (cond-> (assoc topology :issues issues :identity_ambiguous ambiguous? :valid_fields valid?
                                :candidate_contract_ok (and valid? (not ambiguous?)))
          (not valid?) (assoc :field_diagnostics (:diagnostics field-check)))))))
