(ns aspen-to-pid.branch-history
  "对明确作用域内的历史案例检查连接点及其端口身份；不推断跨案例身份。"
  (:require [clojure.set :as set]))

(defn- fold [value]
  (when (string? value) (.toLowerCase ^String value java.util.Locale/ROOT)))

(defn- ids-valid? [items minimum maximum]
  (and (vector? items) (<= minimum (count items) maximum)
       (every? #(and (map? %) (string? (get % "id"))
                     (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" (get % "id"))) items)
       (= (count items) (count (set (map #(fold (get % "id")) items))))))

(defn- junction-index [model]
  (let [version (get model "schema_version") raw (get model "junctions")
        junctions (if (vector? raw) raw []) streams (get model "streams")
        known? (contains? #{"0.1.0" "0.2.0" "0.3.0"} version)
        valid? (and known? (ids-valid? streams 1 300)
                    (if (= version "0.3.0")
                      (and (ids-valid? raw 0 100)
                           (every? #(ids-valid? (get % "ports") 1 40) junctions))
                      (not (contains? model "junctions"))))]
    {:valid? valid?
     :junctions (set (keep #(fold (get % "id")) junctions))
     :ports (set (for [junction junctions port (if (vector? (get junction "ports")) (get junction "ports") [])
                       :let [owner (fold (get junction "id")) id (fold (get port "id"))]
                       :when (and owner id)] [owner id]))}))

(defn- unit-index [model]
  (let [units (get model "units")]
    {:valid? (and (contains? #{"0.1.0" "0.2.0" "0.3.0"} (get model "schema_version"))
                  (ids-valid? units 1 100)
                  (every? #(ids-valid? (get % "ports") 1 40) units))
     :ids (set (keep #(fold (get % "id")) (if (vector? units) units [])))
     :ports (set (for [unit (if (vector? units) units []) port (if (vector? (get unit "ports")) (get unit "ports") [])
                       :let [owner (fold (get unit "id")) id (fold (get port "id"))] :when (and owner id)] [owner id]))}))

(defn check [base candidate versions]
  (let [before (junction-index base) after (junction-index candidate)
        _ (when-not (and (:valid? before) (:valid? after))
            (throw (ex-info "基准或候选的连接点身份结构无效" {:error/code :invalid})))
        before-units (unit-index base) after-units (unit-index candidate)
        _ (when-not (and (:valid? before-units) (:valid? after-units))
            (throw (ex-info "基准或候选的设备身份结构无效" {:error/code :invalid})))
        added-units (set/difference (:ids after-units) (:ids before-units))
        added-unit-ports (set/difference (:ports after-units) (:ports before-units))
        added-junctions (set/difference (:junctions after) (:junctions before))
        added-ports (set/difference (:ports after) (:ports before))
        candidates (get candidate "junctions")
        result (reduce (fn [state {:keys [version models]}]
                         (let [indices (mapv junction-index models)
                               unit-indices (mapv unit-index models)
                               units (apply set/union #{} (map :ids unit-indices))
                               unit-ports (apply set/union #{} (map :ports unit-indices))
                               junctions (apply set/union #{} (map :junctions indices))
                               ports (apply set/union #{} (map :ports indices))]
                           (-> state
                               (update :complete? #(and % (every? :valid? indices)))
                               (update :unit-complete? #(and % (every? :valid? unit-indices)))
                               (update :units (fn [hits] (reduce #(update %1 %2 (fnil conj #{}) version) hits
                                                                 (set/intersection added-units units))))
                               (update :unit-ports (fn [hits] (reduce #(update %1 %2 (fnil conj #{}) version) hits
                                                                      (set/intersection added-unit-ports unit-ports))))
                               (update :junctions (fn [hits] (reduce #(update %1 %2 (fnil conj #{}) version) hits
                                                                   (set/intersection added-junctions junctions))))
                               (update :ports (fn [hits] (reduce #(update %1 %2 (fnil conj #{}) version) hits
                                                               (set/intersection added-ports ports)))))))
                       {:complete? true :unit-complete? true :units {} :unit-ports {} :junctions {} :ports {}} versions)
        describe (fn [numbers] {:versions (vec (take 20 (sort numbers))) :version_count (count numbers)})]
    {:junction_history_checked (:complete? result)
     :unit_history_checked (:unit-complete? result)
     :checked_unit_ids (vec (for [unit (get candidate "units") :when (contains? added-units (fold (get unit "id")))] (get unit "id")))
     :unit_matches (vec (for [unit (get candidate "units") :let [id (get unit "id") hit (get-in result [:units (fold id)])]
                              :when (seq hit)] (merge {:unit_id id} (describe hit))))
     :checked_unit_ports (vec (for [unit (get candidate "units") port (get unit "ports")
                                    :when (contains? added-unit-ports [(fold (get unit "id")) (fold (get port "id"))])]
                                {:unit_id (get unit "id") :port_id (get port "id")}))
     :unit_port_matches (vec (for [unit (get candidate "units") port (get unit "ports")
                                   :let [uid (get unit "id") id (get port "id") hit (get-in result [:unit-ports [(fold uid) (fold id)]])]
                                   :when (seq hit)] (merge {:unit_id uid :port_id id} (describe hit))))
     :checked_junction_ids (vec (for [junction candidates :when (contains? added-junctions (fold (get junction "id")))] (get junction "id")))
     :checked_junction_ports (vec (for [junction candidates port (get junction "ports")
                                        :when (contains? added-ports [(fold (get junction "id")) (fold (get port "id"))])]
                                    {:junction_id (get junction "id") :port_id (get port "id")}))
     :junction_matches (vec (for [junction candidates :let [id (get junction "id") hit (get-in result [:junctions (fold id)])]
                                  :when (seq hit)] (merge {:junction_id id} (describe hit))))
     :junction_port_matches (vec (for [junction candidates port (get junction "ports")
                                       :let [jid (get junction "id") id (get port "id") hit (get-in result [:ports [(fold jid) (fold id)]])]
                                       :when (seq hit)] (merge {:junction_id jid :port_id id} (describe hit))))}))
