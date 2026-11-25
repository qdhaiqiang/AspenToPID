(ns aspen-to-pid.reimport-draft
  "构造只读的共享图册候选；不记录来源，不写库，不构成提交许可。"
  (:require [aspen-to-pid.reimport-plan :as plan]
            [aspen-to-pid.reimport-provenance :as provenance]
            [aspen-to-pid.shared-model :as shared]
            [aspen-to-pid.pid-contract :as pid-contract]))

(defn- invalidate-decisions [content]
  (if (map? (get content "pid"))
    (update-in content ["pid" "items"]
               (fn [items] (mapv (fn [item]
                                   (if (contains? #{"confirmed" "rejected"} (get item "status"))
                                     (assoc item "status" "needs-review" "reviewer" nil) item)) items)))
    content))

(defn- obsolete-boundaries [old candidate]
  (let [next-streams (into {} (map (juxt #(get % "id") identity) (get candidate "streams")))]
    (set (for [stream (get old "streams") [side name] [["from" "in"] ["to" "out"]]
               :let [id (get stream "id") next (get next-streams id)]
               :when (and (nil? (get stream side)) (or (nil? next) (some? (get next side))))]
           (str "boundary:" name ":" id)))))

(defn preview-book
  "只读构造带暂存来源的图册候选并检查图纸契约；不持久化、不审核或保存版本。"
  [draft model-id incoming selected sha]
  (let [before (shared/restore-snapshot draft) old (get-in draft ["models" model-id])
        _ (when-not old (throw (ex-info "共享模型不存在" {:error/code :invalid})))
        structure (plan/structural-plan old incoming)
        selected-model (plan/preview-selected-structure old incoming selected)
        with-provenance (when (:model_valid selected-model) (provenance/preview-provenance old incoming sha selected))
        candidate (:model with-provenance)
        affected (filterv (fn [page] (= model-id (get page "model_id"))) (get draft "pages"))
        impacts (plan/selected-page-impacts old structure affected selected)
        checked (mapv (fn [page impact] (assoc impact :binding_check (plan/page-binding-check candidate page))) affected impacts)
        blockers (vec (concat
                       (when-not (seq selected) [{:message "请先选择变更"}])
                       (when (seq (:missing selected-model)) [{:message "所选变更缺少依赖"}])
                       (when (seq (:case_insensitive_identity_conflicts selected-model)) [{:message "存在大小写身份冲突"}])
                       (when (false? (:model_valid selected-model)) [{:message "临时工艺模型未通过契约"}])
                       (when (and (:model_valid selected-model) (not (:available with-provenance)))
                         [{:message (or (:reason with-provenance) "无法构造字段来源")}])
                       (mapcat (fn [page]
                                 (concat
                                  (when (seq (:removed_stream_candidates page))
                                    [{:sheet_id (:sheet_id page) :message "拟移除物流仍被 P&ID 候选引用"}])
                                  (when (seq (:missing_symbol_types page))
                                    [{:sheet_id (:sheet_id page) :message "图页缺少设备类型图例"}])
                                  (when (pos? (get-in page [:binding_check :total] 0))
                                    [{:sheet_id (:sheet_id page) :message "图页存在图例端口绑定冲突"}]))) checked)))]
    (if (or (seq blockers) (nil? candidate))
      {:available false :blockers blockers :affected_pages checked}
      (let [candidate (assoc-in candidate ["provenance" "review_status"] "unreviewed")
            boundaries (obsolete-boundaries old candidate)
            impact-by-page (into {} (map (juxt :sheet_id identity) checked))
            clean (fn [content impact]
                    (let [unit-keys (map #(str "unit:" %) (:removed_unit_positions impact))
                          route-keys (map #(str "stream:" %) (:old_routes_requiring_review impact))
                          label-keys (map #(str "stream:" %) (:removed_stream_label_offsets impact))]
                      (-> content
                          (update "positions" #(apply dissoc % (concat unit-keys boundaries)))
                          (update "routes" #(apply dissoc % route-keys))
                          (update "label_offsets" #(apply dissoc (or % {}) label-keys))
                          invalidate-decisions)))
            next-draft (-> draft (assoc-in ["models" model-id] candidate)
                           (update "pages" (fn [pages]
                                             (mapv (fn [page]
                                                     (if (= model-id (get page "model_id"))
                                                       (update page "content" clean (get impact-by-page (get-in page ["sheet" "id"])))
                                                       page)) pages))))
            active-id (get-in draft ["book" "active_id"])
            next-draft (if (= model-id (get draft "root_model_id"))
                         (update next-draft "root" clean (get impact-by-page active-id)) next-draft)]
        (try
          (let [after (shared/restore-snapshot next-draft)
                before-pages (into {} (map (fn [sheet] [(get sheet "id") sheet]) (get-in before ["drawing_book" "sheets"])))
                errors (keep (fn [sheet]
                               (let [old-sheet (get before-pages (get sheet "id"))
                                     error (pid-contract/transition-error (get old-sheet "snapshot") (get sheet "snapshot") 1)]
                                 (when error {:sheet_id (get sheet "id") :message error})))
                             (get-in after ["drawing_book" "sheets"]))]
            (if (seq errors)
              {:available false :blockers (vec errors) :affected_pages checked}
              {:available true :draft next-draft :affected_pages checked :provenance_prepared true
               :large_original_count (:large_original_count with-provenance)}))
          (catch clojure.lang.ExceptionInfo error
            {:available false :blockers [{:message (ex-message error)}] :affected_pages checked}))))))
