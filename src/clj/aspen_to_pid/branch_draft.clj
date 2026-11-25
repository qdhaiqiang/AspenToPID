(ns aspen-to-pid.branch-draft
  "从不可变的旧版案例重放临时支路草稿，不改变正式图纸。"
  (:require [aspen-to-pid.branch-edit :as edit]
            [aspen-to-pid.branch-topology :as topology]))

(def replay-version "1.22.0")

(defn- invalid! [message] (throw (ex-info message {:error/code :invalid})))
(defn- keys-exact? [value expected] (and (map? value) (= expected (set (keys value)))))
(defn- coordinate? [x]
  (and (number? x) (Double/isFinite (double x)) (<= -1000000 (double x) 1000000)))

(defn- valid-event? [event]
  (case (get event "kind")
    "apply" (and (keys-exact? event #{"kind" "operations"}) (vector? (get event "operations"))
                 (<= 1 (count (get event "operations")) 100))
    "move-unit" (and (keys-exact? event #{"kind" "unit_id" "x" "y"})
                     (string? (get event "unit_id")) (coordinate? (get event "x")) (coordinate? (get event "y")))
    "move-junction" (and (keys-exact? event #{"kind" "junction_id" "x" "y"})
                         (string? (get event "junction_id")) (coordinate? (get event "x")) (coordinate? (get event "y")))
    "set-route" (and (keys-exact? event #{"kind" "stream_id" "vertices"}) (string? (get event "stream_id"))
                     (vector? (get event "vertices")) (<= (count (get event "vertices")) 1000)
                     (every? #(and (keys-exact? % #{"x" "y"}) (coordinate? (get % "x")) (coordinate? (get % "y")))
                             (get event "vertices")))
    "set-label" (and (keys-exact? event #{"kind" "stream_id" "distance" "offset"}) (string? (get event "stream_id"))
                     (coordinate? (get event "distance")) (<= 0 (get event "distance") 1)
                     (coordinate? (get event "offset")) (<= -1000 (get event "offset") 1000))
    "undo" (keys-exact? event #{"kind"})
    "redo" (keys-exact? event #{"kind"})
    false))

(defn replay
  "逐批重算候选、图面位置和身份保留；撤销不抹去已出现的身份。"
  [base events]
  (when-not (and (vector? events) (<= (count events) 100) (every? valid-event? events)
                 (<= (reduce + (map #(count (get % "operations")) events)) 1000))
    (invalid! "支路草稿事件无效或超过数量上限"))
  (let [initial (if (= "0.3.0" (get base "schema_version")) base (:candidate (topology/preview-upgrade base)))
        _ (when-not (:candidate_contract_ok (topology/check-complete-candidate initial))
            (invalid! "源图页存在身份歧义，不能创建支路草稿"))
        result (reduce
                (fn [{:keys [candidate history redo-history reservations active-changes positions unit-positions routes labels] :as state} event]
                  (case (get event "kind")
                    "apply" (let [outcome (edit/preview-with-reservations candidate (get event "operations") reservations)
                                  _ (when-not (:valid outcome) (invalid! "支路草稿中存在未通过的操作，未保存"))
                                  ids (set (map #(get % "id") (get-in outcome [:candidate "junctions"])))
                                  unit-ids (set (map #(get % "id") (get-in outcome [:candidate "units"])))
                                  old-streams (into {} (map (juxt #(get % "id") identity) (get candidate "streams")))
                                  unchanged (set (for [stream (get-in outcome [:candidate "streams"])
                                                       :let [id (get stream "id") old (get old-streams id)]
                                                       :when (and old (= (select-keys old ["from" "to"]) (select-keys stream ["from" "to"])))] id))]
                              {:candidate (:candidate outcome) :reservations (:reservations outcome)
                               :positions (select-keys positions ids) :unit-positions (select-keys unit-positions unit-ids) :routes (select-keys routes unchanged) :labels (select-keys labels unchanged) :redo-history []
                               :history (conj history {:candidate candidate :active-changes active-changes :positions positions :unit-positions unit-positions :routes routes :labels labels})
                               :active-changes (into active-changes (:changes outcome))})
                    "move-unit" (let [id (get event "unit_id") position {"x" (get event "x") "y" (get event "y")}]
                                  (when-not (some #(= id (get % "id")) (get candidate "units"))
                                    (invalid! "移动的设备不存在"))
                                  (when (= position (get unit-positions id)) (invalid! "设备位置没有变化"))
                                  (-> state (assoc :redo-history []) (assoc-in [:unit-positions id] position)
                                      (update :history conj {:candidate candidate :active-changes active-changes :positions positions
                                                             :unit-positions unit-positions :routes routes :labels labels})))
                    "move-junction" (let [id (get event "junction_id") position {"x" (get event "x") "y" (get event "y")}]
                                      (when-not (some #(= id (get % "id")) (get candidate "junctions"))
                                        (invalid! "移动的连接点不存在"))
                                      (when (= position (get positions id)) (invalid! "连接点位置没有变化"))
                                      (-> state (assoc :redo-history []) (assoc-in [:positions id] position)
                                          (update :history conj {:candidate candidate :active-changes active-changes :positions positions :unit-positions unit-positions :routes routes :labels labels})))
                    "set-route" (let [id (get event "stream_id") vertices (get event "vertices")]
                                  (when-not (some #(= id (get % "id")) (get candidate "streams"))
                                    (invalid! "设置折点的物流不存在"))
                                  (when (= vertices (get routes id)) (invalid! "物流折点没有变化"))
                                  (-> state (assoc :redo-history []) (assoc-in [:routes id] vertices)
                                      (update :history conj {:candidate candidate :active-changes active-changes :positions positions :unit-positions unit-positions :routes routes :labels labels})))
                    "set-label" (let [id (get event "stream_id") label {"distance" (get event "distance") "offset" (get event "offset")}]
                                  (when-not (some #(= id (get % "id")) (get candidate "streams"))
                                    (invalid! "设置标注的物流不存在"))
                                  (when (= label (get labels id)) (invalid! "物流标注位置没有变化"))
                                  (-> state (assoc :redo-history []) (assoc-in [:labels id] label)
                                      (update :history conj {:candidate candidate :active-changes active-changes :positions positions :unit-positions unit-positions :routes routes :labels labels})))
                    "undo" (if-let [previous (peek history)]
                             (assoc state :candidate (:candidate previous) :active-changes (:active-changes previous)
                                          :positions (:positions previous) :unit-positions (:unit-positions previous) :routes (:routes previous) :labels (:labels previous) :history (pop history)
                                          :redo-history (conj redo-history {:candidate candidate :active-changes active-changes
                                                                           :positions positions :unit-positions unit-positions :routes routes :labels labels}))
                             (invalid! "支路草稿没有可撤销的操作"))
                    "redo" (if-let [next (peek redo-history)]
                             (assoc state :candidate (:candidate next) :active-changes (:active-changes next)
                                          :positions (:positions next) :unit-positions (:unit-positions next) :routes (:routes next) :labels (:labels next) :redo-history (pop redo-history)
                                          :history (conj history {:candidate candidate :active-changes active-changes
                                                                  :positions positions :unit-positions unit-positions :routes routes :labels labels}))
                             (invalid! "支路草稿没有可重做的操作"))))
                {:candidate initial :history [] :redo-history [] :positions {} :unit-positions {} :routes {} :labels {}
                 :reservations {:junctions (set (map #(.toLowerCase ^String (get % "id") java.util.Locale/ROOT)
                                                       (get initial "junctions")))
                                :ports (into {} (map (fn [junction]
                                                       [(.toLowerCase ^String (get junction "id") java.util.Locale/ROOT)
                                                        (set (map #(.toLowerCase ^String (get % "id") java.util.Locale/ROOT)
                                                                  (get junction "ports")))])
                                                     (get initial "junctions")))
                                :unit-ports (into {} (map (fn [unit]
                                      [(.toLowerCase ^String (get unit "id") java.util.Locale/ROOT)
                                       (set (map #(.toLowerCase ^String (get % "id") java.util.Locale/ROOT) (get unit "ports")))]) (get initial "units")))
                                :streams (set (map #(.toLowerCase ^String (get % "id") java.util.Locale/ROOT)
                                                   (get initial "streams")))
                                :units (set (map #(.toLowerCase ^String (get % "id") java.util.Locale/ROOT)
                                                 (get initial "units")))}
                 :active-changes []} events)
        reservations (:reservations result)]
    {:candidate (:candidate result) :changes (:active-changes result) :events events
     :junction_positions (:positions result) :unit_positions (:unit-positions result) :route_overrides (:routes result) :label_overrides (:labels result)
     :reserved_junctions (vec (sort (:junctions reservations)))
     :reserved_streams (vec (sort (:streams reservations)))
     :reserved_units (vec (sort (:units reservations)))
     :reserved_unit_ports (into {} (map (fn [[id ports]] [id (vec (sort ports))]) (:unit-ports reservations)))
     :reserved_ports (into {} (map (fn [[id ports]] [id (vec (sort ports))]) (:ports reservations)))
     :note "服务器支路草稿，未修改正式图纸；跨页影响、P&ID、节点平衡与工程审签尚未完成。"}))
