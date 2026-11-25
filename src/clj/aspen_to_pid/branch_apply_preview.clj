(ns aspen-to-pid.branch-apply-preview
  "模拟支路候选跨页影响；仅在内存中构造，不能用于正式保存。"
  (:require [aspen-to-pid.branch-layout-check :as layout]
            [aspen-to-pid.branch-topology :as topology]
            [aspen-to-pid.contract :as contract]
            [aspen-to-pid.pid-contract :as pid-contract]
            [clojure.set :as set]))

(def ^:private local-fields ["drawing_rules" "engineering_basis"])
(defn- process-model [model] (apply dissoc model local-fields))
(defn- by-id [items] (into {} (map (juxt #(get % "id") identity) items)))
(defn- invalid! [message] (throw (ex-info message {:error/code :invalid})))

(defn- invalidate-decisions [content]
  (if (map? (get content "pid"))
    (update-in content ["pid" "items"]
               (fn [items] (mapv (fn [item]
                                   (if (contains? #{"confirmed" "rejected"} (get item "status"))
                                     (assoc item "status" "needs-review" "reviewer" nil) item)) items)))
    content))

(defn- obsolete-boundaries [old-streams new-streams]
  (set (for [[id old] old-streams [side direction] [["from" "in"] ["to" "out"]]
             :let [next (get new-streams id)]
             :when (and (nil? (get old side)) (or (nil? next) (some? (get next side))))]
         (str "boundary:" direction ":" id))))

(defn- override-keys [prefix values]
  (into {} (map (fn [[id value]] [(str prefix id) value]) values)))

(defn preview
  "基于已验证的草稿重放结果构造临时图册；不得作为提交许可。"
  [snapshot page-models page-id candidate overrides]
  (when-let [error (contract/validate-branch-preview-snapshot
                    snapshot #(true? (:candidate_contract_ok (topology/check-complete-candidate %))) layout/check)]
    (invalid! (str "基准图纸无效：" error)))
  (let [book (get snapshot "drawing_book")
        pages (if book (get book "sheets") [{"id" "legacy" "kind" "pfd" "title" "旧版单图" "snapshot" snapshot}])
        selected (first (filter #(= page-id (get % "id")) pages))
        model-id (get page-models page-id)
        checked (topology/check-complete-candidate candidate)]
    (when-not selected (invalid! "草稿的基准图页不存在"))
    (when (and page-models
               (or (not= (set (keys page-models)) (set (map #(get % "id") pages)))
                   (not-every? string? (vals page-models)) (nil? model-id)))
      (invalid! "共享模型缺少明确图页绑定"))
    (when-not (:candidate_contract_ok checked) (invalid! "支路候选未通过字段、拓扑或身份检查"))
    (let [affected (if page-models (filterv #(= model-id (get page-models (get % "id"))) pages) [selected])
          before (get-in selected ["snapshot" "case"])
          _ (when-not (every? #(= (process-model before) (process-model (get-in % ["snapshot" "case"]))) affected)
              (invalid! "同一共享模型的图页工艺快照不一致"))
          old-streams (by-id (get before "streams")) new-streams (by-id (get candidate "streams"))
          old-ids (set (keys old-streams)) new-ids (set (keys new-streams))
          removed (set/difference old-ids new-ids)
          changed (set/union removed
                             (set (filter #(not= (select-keys (get old-streams %) ["from" "to"])
                                                 (select-keys (get new-streams %) ["from" "to"]))
                                          (set/intersection old-ids new-ids))))
          boundaries (obsolete-boundaries old-streams new-streams)
          removed-units (set/difference (set (keys (by-id (get before "units")))) (set (keys (by-id (get candidate "units")))))
          removed-junctions (set/difference (set (keys (by-id (get before "junctions")))) (set (keys (by-id (get candidate "junctions")))))
          removed-nodes (set/union (set (map #(str "unit:" %) removed-units)) (set (map #(str "junction:" %) removed-junctions)))
          blockers (vec (mapcat (fn [page]
                                  (for [item (get-in page ["snapshot" "pid" "items"])
                                        :when (contains? removed (get item "stream_id"))]
                                    {:sheet_id (get page "id") :candidate_id (get item "id")
                                     :stream_id (get item "stream_id") :message "删除的物流仍被 P&ID 候选引用"}))
                                affected))]
      (if (seq blockers)
        {:available false :blockers blockers}
        (let [changed-keys (mapv #(str "stream:" %) (sort changed))
              selected-junctions (override-keys "junction:" (:junction_positions overrides))
              selected-units (override-keys "unit:" (:unit_positions overrides))
              selected-routes (override-keys "stream:" (:route_overrides overrides))
              selected-labels (override-keys "stream:" (:label_overrides overrides))
              results (mapv
                       (fn [page]
                         (let [id (get page "id") content (get page "snapshot") old (get content "case")
                               selected? (= id page-id)
                               next-case (merge (process-model candidate) (select-keys (if selected? candidate old) local-fields))
                               changed? (not= old next-case)
                               removed-routes (vec (filter #(or (contains? (get content "routes") %) (contains? (get content "pid_routes") %)) changed-keys))
                               removed-labels (vec (filter #(contains? (get content "label_offsets") %) changed-keys))
                               removed-boundaries (vec (sort (filter #(contains? (get content "positions") %) boundaries)))
                               removed-positions (vec (sort (filter #(contains? (get content "positions") %) removed-nodes)))
                               reset-count (if changed? (count (filter #(contains? #{"confirmed" "rejected"} (get % "status"))
                                                                       (get-in content ["pid" "items"]))) 0)
                               next-content (cond-> (-> content (assoc "case" next-case)
                                                        (update "positions" #(apply dissoc % (set/union boundaries removed-nodes)))
                                                        (update "routes" #(apply dissoc % changed-keys)))
                                              (map? (get content "pid_routes")) (update "pid_routes" #(apply dissoc % changed-keys))
                                              (contains? content "label_offsets") (update "label_offsets" #(apply dissoc % changed-keys))
                                              changed? invalidate-decisions
                                              (and selected? (seq selected-junctions)) (update "positions" merge selected-junctions)
                                              (and selected? (seq selected-units)) (update "positions" merge selected-units)
                                              (and selected? (seq selected-routes)) (update "routes" merge selected-routes)
                                              (and selected? (seq selected-labels)) (update "label_offsets" #(merge (or % {}) selected-labels)))
                               problem (pid-contract/transition-error content next-content 1)
                               layout-check (layout/check next-case next-content)]
                           (when-not (:valid layout-check)
                             (invalid! (str "图页 " id " 的模拟位置、折点或标注不符合对象归属或数值范围")))
                           (when (or problem (not (pid-contract/valid-pid? next-case (get next-content "pid"))))
                             (invalid! (str "图页 " id " 的 P&ID 候选不满足模拟约束：" (or problem "引用无效"))))
                           {:sheet (assoc page "snapshot" next-content)
                            :summary {:sheet_id id :title (get page "title") :kind (get page "kind") :case_changed changed?
                                      :cleared_routes removed-routes :cleared_labels removed-labels
                                      :cleared_boundaries removed-boundaries :cleared_node_positions removed-positions :decisions_needing_review reset-count
                                      :layout_objects_checked true :is_draft_page selected?
                                      :override_counts {:junction_positions (if selected? (count selected-junctions) 0)
                                                        :unit_positions (if selected? (count selected-units) 0)
                                                        :routes (if selected? (count selected-routes) 0)
                                                        :labels (if selected? (count selected-labels) 0)}}})) affected)
              replacements (into {} (map (fn [result] [(get-in result [:sheet "id"]) (:sheet result)]) results))
              sheets (mapv #(get replacements (get % "id") %) pages)
              active-id (when book (get book "active_id"))
              active (first (filter #(= active-id (get % "id")) sheets))
              result (if book
                       (let [base (assoc snapshot "drawing_book" (assoc book "sheets" sheets))]
                         (if (contains? replacements active-id)
                           (reduce (fn [m key] (if (contains? (get active "snapshot") key)
                                                 (assoc m key (get-in active ["snapshot" key])) (dissoc m key)))
                                   base ["case" "positions" "routes" "pid_routes" "label_offsets" "pid"])
                           base))
                       (get-in (first results) [:sheet "snapshot"]))]
          (when (and book (not= (contract/drawing-content result) (contract/drawing-content (get active "snapshot"))))
            (invalid! "模拟结果的活动图页与根图纸不一致"))
          (when-let [problem (contract/validate-branch-preview-snapshot
                              result #(true? (:candidate_contract_ok (topology/check-complete-candidate %))) layout/check)]
            (invalid! (str "模拟图纸候选未通过字段检查：" problem)))
          {:available true :snapshot result :affected_pages (mapv :summary results)
           :candidate_drawing_fields_checked true :active_page_consistent true
           :note "仅为内存模拟，不创建版本；未检查历史身份、完整 0.3 图纸契约、CAD 或工程语义。"})))))
