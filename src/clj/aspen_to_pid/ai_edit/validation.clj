(ns aspen-to-pid.ai-edit.validation
  "Independently check the scope of the proposed diff, including inactive sheets."
  (:require [clojure.string :as str] [clojure.data.json :as json]))

(defn- check [p msg] (when-not p (throw (ex-info msg {:status 422}))))
(defn- by-id [xs] (into {} (map (juxt #(get % "id") identity)) xs))
(defn- changes [a b]
  (set (filter #(not= (get a % ::absent) (get b % ::absent)) (concat (keys a) (keys b)))))
(defn- book-shell [snapshot]
  (when-let [book (get snapshot "drawing_book")]
    (update book "sheets" #(mapv (fn [s] (if (= (get book "active_id") (get s "id"))
                                          (dissoc s "snapshot") s)) %))))
(defn- plain [v] (json/read-str (json/write-str v)))
(defn- assert-controls! [before after rows]
  (let [items (by-id (get after "items"))
        updates (group-by :id (filter #(= "update_control" (:op %)) rows))
        withdrawals (set (map :id (filter #(= "withdraw_signal" (:op %)) rows)))
        adds (filter #(= "add_signal" (:op %)) rows)
        old (get before "signals" []) current (get after "signals" [])
        resets (atom [])]
    (check (= (apply dissoc before ["schema_version" "items" "signals"])
              (apply dissoc after ["schema_version" "items" "signals"])) "变更涉及未列出的控制数据。")
    (doseq [x (get before "items")]
      (let [id (get x "id") actual (items id)
            expected (reduce (fn [v r] (cond-> (assoc v (:field r) (:after r))
                                         (:description r) (assoc "function" (:description r)))) x (updates id))
            reset? (and (#{"confirmed" "rejected"} (get x "status")) (= "needs-review" (get actual "status")))]
        (check (= actual (cond-> expected reset? (assoc "status" "needs-review" "reviewer" nil)))
               "原仪表或阀门发生了未列出的变化。")
        (when reset? (swap! resets conj (or (get x "tag") id)))))
    (check (= (+ (count old) (count adds)) (count current)) "控制信号数量与计划不符。")
    (doseq [[x actual] (map vector old current)]
      (check (if (withdrawals (get x "id"))
               (and (= "withdrawn" (get actual "state"))
                    (= (dissoc x "state" "withdrawal_basis") (dissoc actual "state" "withdrawal_basis")))
               (= x actual)) "原控制回路发生了未列出的变化。"))
    (doseq [[row x] (map vector adds (drop (count old) current))]
      (check (= [(:source row) (:dest row) "draft"] (mapv x ["source_id" "target_id" "state"])) "新增控制关系与计划不符。"))
    @resets))

(defn validate! [before after rows]
  (let [a (get before "case") b (get after "case")
        ops (set (map :op rows))
        model-ops #{"rename" "set-tag" "symbol" "reconnect" "set-condition" "add" "delete"}
        allowed (cond-> #{"drawing_book" "pid"}
                  (some ops model-ops) (conj "case")
                  (ops "symbol") (conj "symbols")
                  (some ops ["move" "move-junction" "move-boundary" "arrange" "delete" "reconnect"]) (conj "positions")
                  (some ops ["delete" "reconnect" "route-reset" "route-vertices"]) (conj "routes" "pid_routes")
                  (some ops ["move" "move-junction" "move-boundary" "arrange"]) (conj "pid_routes")
                  (some ops ["label-offset" "delete"]) (conj "label_offsets")
                  (some ops ["draw" "move-annotation" "move-text" "edit-text" "delete"]) (conj "annotations"))]
    (when (= "0.3.0" (get a "schema_version"))
      (let [target-ids (set (map :id (filter #(= "symbol" (:op %)) rows)))
            bindings #(get-in % ["drawing_rules" "unit_symbols"] {})
            old-symbols (get before "symbols" [])
            new-symbols (get after "symbols" [])
            selected (set (map #(get-in (bindings b) [% "symbol_id"]) target-ids))]
        (check (and (every? target-ids (changes (bindings a) (bindings b)))
                    (= old-symbols (vec (take (count old-symbols) new-symbols)))
                    (every? #(selected (get % "id")) (drop (count old-symbols) new-symbols)))
               "支路图册只能更换预览中指定设备的图例。"))
      (check (and (= "0.3.0" (get b "schema_version"))
                  (= (dissoc (get a "provenance") "review_status")
                     (dissoc (get b "provenance") "review_status"))
                  (or (= (get a "provenance") (get b "provenance"))
                      (= "unreviewed" (get-in b ["provenance" "review_status"])))
                  (not-any? ops ["reconnect" "set-condition" "add" "delete"])
                  (= (get a "junctions") (get b "junctions"))
                  (= (dissoc (get a "drawing_rules" {}) "unit_symbols")
                     (dissoc (get b "drawing_rules" {}) "unit_symbols")))
             "支路图册的结构变动需要经过支路拓扑预览。"))
    (check (= (book-shell before) (book-shell after)) "图册或非目标图页发生了变化。")
    (check (every? allowed (changes before after)) "候选包含提案外的数据变化。")
    (when-not (ops "symbol")
      (check (= (get a "drawing_rules") (get b "drawing_rules")) "绘图依据发生了未列出的变化。"))
    (doseq [{:keys [id op payload]} rows
            :let [point (plain (:after payload)) stream (str "stream:" id)
                  sheet (some #(when (= (get-in before ["drawing_book" "active_id"]) (get % "id")) %)
                              (get-in before ["drawing_book" "sheets"]))
                  routes (if (= "pid" (get sheet "kind")) "pid_routes" "routes")]]
      (check (case op
               "move-junction" (and (some #(= id (get % "id")) (get a "junctions"))
                                    (= point (get-in after ["positions" (str "junction:" id)])))
               "move" (= point (get-in after ["positions" (str "unit:" id)]))
               "move-boundary" (= point (get-in after ["positions" (str "boundary:" (:side payload) ":" id)]))
               "route-vertices" (= point (get-in after [routes stream]))
               "route-reset" (not (contains? (get after routes) stream))
               "label-offset" (= point (get-in after ["label_offsets" stream]))
               "arrange" (= point (select-keys (get after "positions") (keys point)))
               true) "位置、路线或标注变化与预览不一致。"))
    (check (every? #{"units" "streams" "provenance" "schema_version" "drawing_rules"} (changes a b))
           "候选改变了工艺基础数据。")
    (doseq [[kind k] [["unit" "units"] ["stream" "streams"]]]
      (let [x (by-id (get a k)) y (by-id (get b k))
            requested (filter #(and (= kind (:kind %)) (model-ops (:op %))) rows)
            ids (set (map :id requested))]
        (check (every? ids (changes x y)) "设备或物流变化超出当前提案。")
        (doseq [[id requests] (group-by :id requested)
                :when (and (x id) (y id))]
          (let [fields (into #{"field_provenance"}
                             (mapcat #(case (:op %)
                                        "rename" ["name"] "set-tag" ["tag"]
                                        "reconnect" ["from" "to"]
                                        "set-condition" [(get-in % [:payload :field])]
                                        [])) requests)]
            (when (= "0.3.0" (get a "schema_version"))
              (check (every? (disj fields "field_provenance")
                             (changes (get (x id) "field_provenance") (get (y id) "field_provenance")))
                     "支路图册中未修改字段的来源必须保留。"))
            (check (every? fields (changes (x id) (y id))) "设备或物流的其他字段发生了变化。")))
        (doseq [{:keys [op id payload after]} requested]
          (let [obj (get y id) v (plain (:after payload))]
            (check (case op
                     "rename" (= after (get obj "name"))
                     "set-tag" (= v (get obj "tag"))
                     "set-condition" (= v (get obj (:field payload)))
                     "reconnect" (= v (select-keys obj ["from" "to"]))
                     "add" (and (not (contains? x id)) (= v obj))
                     "delete" (nil? obj)
                     false) "工程对象与逐项预览不一致。")))))
    (doseq [r rows :when (= "symbol" (:op r))]
      (let [chosen (get-in b ["drawing_rules" "unit_symbols" (:id r) "symbol_id"])
            asset (get (by-id (get after "symbols")) chosen)]
        (check (and chosen (if (str/starts-with? (:symbol r) "builtin/")
                            (= (:after r) (get asset "name")) (= chosen (:symbol r)))) "图例绑定与预览不一致。")))
    (assert-controls! (get before "pid") (get after "pid") rows)))
