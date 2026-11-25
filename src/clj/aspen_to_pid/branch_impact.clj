(ns aspen-to-pid.branch-impact
  "只根据保存版本的显式图页分组与草稿重放结果，列出待核对的跨页影响。"
  (:require [clojure.set :as set]))

(defn- invalid! [message] (throw (ex-info message {:error/code :invalid})))

(defn report [snapshot page-models page-id candidate changes]
  (let [book (get snapshot "drawing_book")
        pages (if book (get book "sheets") [{"id" "legacy" "title" "单图" "snapshot" snapshot}])
        selected (first (filter #(= page-id (get % "id")) pages))
        model-id (get page-models page-id)]
    (when-not selected (invalid! "草稿的基准图页不存在"))
    (when (and page-models (nil? model-id)) (invalid! "共享模型缺少明确的图页绑定"))
    (let [affected (if page-models (filter #(= model-id (get page-models (get % "id"))) pages) [selected])
          before (get-in selected ["snapshot" "case"])
          old-junctions (into {} (map (juxt #(get % "id") identity) (get before "junctions")))
          new-junctions (into {} (map (juxt #(get % "id") identity) (get candidate "junctions")))
          junction-differences (->> (set/union (set (keys old-junctions)) (set (keys new-junctions)))
                                    sort
                                    (keep (fn [id]
                                            (let [a (get old-junctions id) b (get new-junctions id)]
                                              (when (not= a b)
                                                {:id id :change (cond (nil? a) "added" (nil? b) "removed" :else "modified")
                                                 :before a :after b})))) vec)
          old-streams (into {} (map (juxt #(get % "id") identity) (get before "streams")))
          new-streams (into {} (map (juxt #(get % "id") identity) (get candidate "streams")))
          old-ids (set (keys old-streams)) new-ids (set (keys new-streams))
          added (set/difference new-ids old-ids) removed (set/difference old-ids new-ids)
          reconnected (set (filter #(not= (select-keys (get old-streams %) ["from" "to"])
                                          (select-keys (get new-streams %) ["from" "to"]))
                                   (set/intersection old-ids new-ids)))
          common-ids (set/intersection old-ids new-ids)
          flow-changed (set (filter (fn [id]
                                     (let [a (get old-streams id) b (get new-streams id)]
                                       (or (not= (get a "mass_flow_kg_h") (get b "mass_flow_kg_h"))
                                           (not= (get-in a ["field_provenance" "mass_flow_kg_h"])
                                                 (get-in b ["field_provenance" "mass_flow_kg_h"]))))) common-ids))
          composition-changed (set (filter (fn [id]
                                            (let [a (get old-streams id) b (get new-streams id)]
                                              (or (not= (get a "mass_fractions") (get b "mass_fractions"))
                                                  (not= (get-in a ["field_provenance" "mass_fractions"])
                                                        (get-in b ["field_provenance" "mass_fractions"]))))) common-ids))
          condition-changed (set (filter (fn [id]
                                          (let [a (get old-streams id) b (get new-streams id)]
                                            (some (fn [field]
                                                    (or (not= (get a field) (get b field))
                                                        (not= (get-in a ["field_provenance" field])
                                                              (get-in b ["field_provenance" field]))))
                                                  ["temperature_k" "pressure_pa_abs"]))) common-ids))
          topology-changed (set/union removed reconnected)
          changed-streams (set/union topology-changed flow-changed composition-changed condition-changed)
          changed? (boolean (seq changes))
          per-page (mapv (fn [page]
                           (let [content (get page "snapshot") items (get-in content ["pid" "items"])
                                 routes (get content "routes") labels (get content "label_offsets")
                                 references (filter #(contains? changed-streams (get % "stream_id")) items)]
                             {:sheet_id (get page "id") :title (get page "title")
                              :manual_routes (vec (sort (filter #(contains? routes (str "stream:" %)) topology-changed)))
                              :manual_labels (vec (sort (filter #(contains? labels (str "stream:" %)) topology-changed)))
                              :pid_references (mapv (fn [item] {:id (get item "id") :stream_id (get item "stream_id")
                                                                :status (get item "status") :positioned (some? (get item "position"))}) references)
                              :decisions_needing_review (if changed? (count (filter #(contains? #{"confirmed" "rejected"} (get % "status")) items)) 0)})) affected)]
      {:scope (if page-models "explicit-shared-model" "selected-page-only") :model_id model-id
       :selected_page page-id :junction_differences junction-differences
       :added_streams (vec (sort added)) :removed_streams (vec (sort removed))
       :reconnected_streams (vec (sort reconnected)) :flow_changed_streams (vec (sort flow-changed))
       :composition_changed_streams (vec (sort composition-changed)) :condition_changed_streams (vec (sort condition-changed))
       :model_has_operations changed? :affected_pages per-page
       :note "只读影响清单；未修改图纸或审核决定。未检查历史 ID、跨页连接、CAD、节点平衡或工程语义。"})))
