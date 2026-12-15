(ns aspen-to-pid.ai-edit.shared
  "Derive the other pages from the stored assignment. The browser can only
   propose an edit on the active page, never supply replacement peer pages."
  (:require [aspen-to-pid.shared-model :as shared]
            [aspen-to-pid.store :as store]
            [clojure.set :as sets]))

(defn- check! [condition message]
  (when-not condition (throw (ex-info message {:status 422}))))

(defn- process [s] (dissoc (get s "case") "drawing_rules" "engineering_basis"))
(defn- pages [snapshot] (get-in snapshot ["drawing_book" "sheets"]))

(defn scope [{:keys [snapshot saved assignments base_version rows]} candidate]
  (when assignments
    (let [active (get-in snapshot ["drawing_book" "active_id"])
          model-id (get assignments active)
          base (shared/build-draft snapshot assignments)
          model (process candidate)
          change? (not= (process snapshot) model)
          structural (filterv #(contains? #{"add" "delete" "reconnect"} (:op %)) rows)]
      (check! model-id "当前图页没有已保存的共享分组。")
      (when (seq structural)
        (check! (= 1 (count rows)) "共享拓扑请单独提交一项结构修改，逐页核对连接。")
        (check! (= (get-in base ["models" model-id])
                   (get-in (shared/build-draft saved assignments) ["models" model-id]))
                "请先保存当前共享工艺修改，再预览结构变化。"))
      (let [updater (case (:op (first structural))
                      "reconnect" shared/reconnect-model-draft
                      "add" shared/add-unit-model-draft
                      "delete" shared/remove-unit-model-draft
                      (if (= "0.3.0" (get model "schema_version"))
                        shared/update-branch-labels shared/update-model-draft))
            {:keys [draft affected_pages]} (updater base model-id model)
            synchronized (shared/restore-snapshot draft)
            peers (filterv #(and change? (not= active (get % "id"))
                                 (= model-id (get assignments (get % "id")))) (pages synchronized))
            by-id (into {} (map (juxt #(get % "id") identity) peers))
            full (update-in candidate ["drawing_book" "sheets"]
                            #(mapv (fn [s] (get by-id (get s "id") s)) %))
            impact (if change? affected_pages [{:sheet_id active :decisions_needing_review 0}])]
        (when-not (seq structural)
          (shared/assert-compatible-transition! base (shared/build-draft full assignments)))
        (when-let [problem ((if (store/branch-snapshot? saved) store/branch-edit-transition-error store/drawing-transition-error)
                            saved full base_version)]
          (check! false problem))
        {:model_id model-id :active active :structural (boolean (seq structural))
         :pages impact :peers peers}))))

(defn verify-pages [scope measurements errors]
  (let [peers (:peers scope)]
    (check! (and (seq peers) (vector? measurements)
                 (= (mapv #(get % "id") peers) (mapv #(get % "id") measurements)))
            "共享图页试排不完整，请重新预览。")
    (mapv (fn [page item]
            (let [{:strs [id before after]} item]
              (doseq [layout [before after]]
                (check! (and (= (get page "kind") (get layout "kind"))
                             (seq (get layout "nodes")) (seq (get layout "edges")))
                        "试排图种不符或缺失图形。"))
              (let [a (errors before) b (errors after)]
                {:id id :remaining (count b) :added (count (sets/difference b a))})))
          peers measurements)))
