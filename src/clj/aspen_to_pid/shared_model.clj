(ns aspen-to-pid.shared-model
  "只构造共享模型迁移草案；不写库，不推断工程身份。"
  (:require [aspen-to-pid.contract :as contract]
            [aspen-to-pid.branch-topology :as branch-topology]
            [aspen-to-pid.branch-layout-check :as branch-layout]
            [aspen-to-pid.pid-contract :as pid-contract]
            [clojure.data.json :as json]
            [clojure.string :as str]))

(def ^:private local-fields ["drawing_rules" "engineering_basis"])
(def ^:private id-pattern #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}")

(defn- invalid! [message]
  (throw (ex-info message {:error/code :invalid})))

(defn- require-legacy-edit! [draft model-id model]
  (when-not (and (contract/legacy-editable-case? (get-in draft ["models" model-id]))
                 (contract/legacy-editable-case? model))
    (invalid! "当前共享模型编辑不支持此工艺模型版本或连接点")))

(defn validate-branch-aware-snapshot [snapshot]
  (contract/validate-branch-preview-snapshot
   snapshot #(true? (:candidate_contract_ok (branch-topology/check-complete-candidate %))) branch-layout/check))

(defn- process-model [model]
  (apply dissoc model local-fields))

(defn- local-model [model]
  (select-keys model local-fields))

(defn build-draft
  "给每个图页显式分配模型 ID；仅接受完全相同的工艺快照，保留原页字段和顺序。"
  [snapshot assignments]
  (when-let [error (validate-branch-aware-snapshot snapshot)]
    (invalid! error))
  (let [book (get snapshot "drawing_book")
        sheets (get book "sheets")]
    (when-not book (invalid! "旧单图须先明确建立图册，不能猜测图页身份"))
    (when-not (and (map? assignments)
                   (= (set (keys assignments)) (set (map #(get % "id") sheets)))
                   (every? #(and (string? %) (re-matches id-pattern %)) (vals assignments)))
      (invalid! "必须为每个图页显式指定有效的模型 ID，且不得包含其他图页"))
    (let [groups (group-by #(get assignments (get % "id")) sheets)
          models (into (sorted-map)
                       (map (fn [[model-id pages]]
                              (let [processes (map #(process-model (get-in % ["snapshot" "case"])) pages)]
                                (when-not (apply = processes)
                                  (invalid! (str "模型 " model-id " 的图页工艺快照不完全一致，不能合并")))
                                [model-id (first processes)])) groups))
          pages (mapv (fn [sheet]
                        (let [content (get sheet "snapshot")]
                          {"sheet" (dissoc sheet "snapshot")
                           "model_id" (get assignments (get sheet "id"))
                           "case_local" (local-model (get content "case"))
                           "content" (dissoc content "case")})) sheets)
          active-model (get assignments (get book "active_id"))]
      {"format" "aspen-shared-model-draft/v1"
       "models" models
       "book" (dissoc book "sheets")
       "pages" pages
       "root" (dissoc snapshot "drawing_book" "case")
       "root_model_id" active-model
       "root_case_local" (local-model (get snapshot "case"))})))

(defn- valid-local? [value]
  (and (map? value) (every? (set local-fields) (keys value))))

(defn- valid-draft? [draft]
  (let [models (if (map? (get draft "models")) (get draft "models") {})
        pages (if (vector? (get draft "pages")) (get draft "pages") [])
        book (if (map? (get draft "book")) (get draft "book") {})
        model-ids (set (keys models))
        page-ids (map #(get-in % ["sheet" "id"]) pages)
        active (first (filter #(= (get book "active_id") (get-in % ["sheet" "id"])) pages))]
    (and (map? draft)
         (= #{"format" "models" "book" "pages" "root" "root_model_id" "root_case_local"} (set (keys draft)))
         (= "aspen-shared-model-draft/v1" (get draft "format"))
         (map? (get draft "models")) (seq models)
         (every? (fn [[id model]] (and (string? id) (re-matches id-pattern id) (map? model)
                                       (not-any? #(contains? model %) local-fields))) models)
         (map? (get draft "book")) (= #{"schema_version" "project" "active_id"} (set (keys book)))
         (vector? (get draft "pages")) (seq pages) (= (count pages) (count (set page-ids)))
         (every? (fn [page]
                   (and (map? page) (= #{"sheet" "model_id" "case_local" "content"} (set (keys page)))
                        (map? (get page "sheet")) (not (contains? (get page "sheet") "snapshot"))
                        (map? (get page "content")) (not (contains? (get page "content") "case"))
                        (valid-local? (get page "case_local")) (contains? model-ids (get page "model_id")))) pages)
         (= model-ids (set (map #(get % "model_id") pages)))
         active (= (get draft "root_model_id") (get active "model_id"))
         (map? (get draft "root")) (not-any? #(contains? (get draft "root") %) ["case" "drawing_book"])
         (valid-local? (get draft "root_case_local")))))

(defn restore-snapshot
  "把刚生成的草案还原为原图册，用于验证无损；不得作为生产迁移写入。"
  [draft]
  (let [models (get draft "models")
        page-content (fn [page]
                       (let [model (get models (get page "model_id"))]
                         (when-not (and (map? model) (map? (get page "case_local")))
                           (invalid! "图页模型引用无效"))
                         (assoc (get page "content") "case" (merge model (get page "case_local")))))
        root-model (get models (get draft "root_model_id"))]
    (when-not (and (valid-draft? draft) (map? root-model))
      (invalid! "共享模型草案结构或引用无效"))
    (let [sheets (mapv #(assoc (get % "sheet") "snapshot" (page-content %)) (get draft "pages"))
          result (assoc (get draft "root")
                        "case" (merge root-model (get draft "root_case_local"))
                        "drawing_book" (assoc (get draft "book") "sheets" sheets))]
      (when-let [error (validate-branch-aware-snapshot result)]
        (invalid! error))
      result)))

(defn- model-identity [model]
  {:case-id (get model "case_id")
   :components (set (map #(get % "id") (get model "components")))
   :units (into {} (map (fn [unit]
                          [(get unit "id") {:type (get unit "type")
                                            :ports (into {} (map (fn [port] [(get port "id") (get port "direction")])
                                                         (get unit "ports")))}]) (get model "units")))
   :junctions (into {} (map (fn [junction] [(get junction "id")
                                               (into {} (map (fn [port] [(get port "id") (get port "direction")]) (get junction "ports")))])
                             (get model "junctions" [])))
   :streams (into {} (map (fn [stream] [(get stream "id") [(get stream "from") (get stream "to")]])
                          (get model "streams")))})

(defn assert-compatible-transition!
  "共享版本普通保存不得改变分组、对象身份或拓扑，结构操作须有专门迁移路径。"
  [before after]
  (let [bindings (fn [draft] (into {} (map (fn [page] [(get-in page ["sheet" "id"]) (get page "model_id")])
                                            (get draft "pages"))))
        old-models (get before "models") new-models (get after "models")]
    (when-not (and (= (bindings before) (bindings after))
                   (= (set (keys old-models)) (set (keys new-models)))
                   (every? (fn [id] (= (model-identity (get old-models id)) (model-identity (get new-models id))))
                           (keys old-models)))
      (invalid! "共享模型对象、分组或拓扑发生变化；此保存路径不支持结构修改"))))

(defn- decided-count [content]
  (count (filter #(contains? #{"confirmed" "rejected"} (get % "status")) (get-in content ["pid" "items"]))))

(defn- invalidate-decisions [content]
  (if (map? (get content "pid"))
    (update-in content ["pid" "items"]
               (fn [items] (mapv (fn [item] (if (contains? #{"confirmed" "rejected"} (get item "status"))
                                             (assoc item "status" "needs-review" "reviewer" nil) item)) items)))
    content))

(defn- without-reconnection-fields [model stream-id]
  (-> model
      (dissoc "schema_version")
      (update "provenance" dissoc "review_status")
      (update "streams" (fn [streams]
                          (mapv (fn [stream]
                                  (if (= stream-id (get stream "id"))
                                    (let [fields (dissoc (get stream "field_provenance") "from" "to")]
                                      (cond-> (dissoc stream "from" "to" "field_provenance")
                                        (seq fields) (assoc "field_provenance" fields)))
                                    stream)) streams)))))

(defn- preserved-endpoint-origin? [before after field]
  (let [old (get-in before ["field_provenance" field]) new (get-in after ["field_provenance" field])
        previous-original (get old "original_json")
        original-origin (or (get old "original_origin") (get old "origin") "unknown")
        original-source (if (contains? old "original_origin") (get old "original_source_reference") (get old "source_reference"))]
    (and (= "manual" (get new "origin"))
         (= original-origin (get new "original_origin"))
         (= original-source (get new "original_source_reference"))
         (if previous-original
           (= previous-original (get new "original_json"))
           (try (and (string? (get new "original_json"))
                     (= (get before field) (json/read-str (get new "original_json"))))
                (catch Exception _ false))))))
(defn add-unit-model-draft
  "只接受一台明确填写的设备及其端口；不推断物流和设备内件。"
  [draft model-id model]
  (require-legacy-edit! draft model-id model)
  (let [before (restore-snapshot draft) old (get-in draft ["models" model-id])
        old-units (get old "units") new-units (get model "units")
        old-ids (set (map #(get % "id") old-units))
        additions (filterv #(not (contains? old-ids (get % "id"))) new-units)]
    (when-not (and (map? old) (map? model) (not-any? #(contains? model %) local-fields)
                   (= 1 (count additions)) (= (inc (count old-units)) (count new-units)))
      (invalid! "一次只能新增一台明确的设备"))
    (let [unit (first additions) unit-id (get unit "id")
          strip (fn [m] (-> m (dissoc "schema_version") (update "provenance" dissoc "review_status")))
          without-unit (update model "units" #(filterv (fn [item] (not= unit-id (get item "id"))) %))
          fields (get unit "field_provenance")
          manual? (fn [field] (= "manual" (get-in fields [field "origin"])))
          affected (filter #(= model-id (get % "model_id")) (get draft "pages"))]
      (when-not (and (string? unit-id)
                     (not-any? #(= (str/lower-case unit-id)
                                   (str/lower-case (get % "id"))) old-units)
                     (= (strip old) (strip without-unit))
                     (or (= (get old "schema_version") (get model "schema_version"))
                         (and (= "0.1.0" (get old "schema_version")) (= "0.2.0" (get model "schema_version"))))
                     (= "unreviewed" (get-in model ["provenance" "review_status"]))
                     (every? #{"id" "name" "type" "tag" "ports" "field_provenance"} (keys unit))
                     (map? fields) (every? #{"name" "type" "tag"} (keys fields))
                     (manual? "name") (manual? "type")
                     (or (nil? (get unit "tag")) (manual? "tag"))
                     (vector? (get unit "ports")) (<= 1 (count (get unit "ports")) 40)
                     (every? (fn [port]
                               (and (map? port) (every? #{"id" "direction" "side" "field_provenance"} (keys port))
                                    (or (nil? (get port "field_provenance"))
                                        (and (map? (get port "field_provenance"))
                                             (every? #{"side"} (keys (get port "field_provenance")))))
                                    (or (nil? (get port "side")) (= "manual" (get-in port ["field_provenance" "side" "origin"])))))
                             (get unit "ports")))
        (invalid! "新增设备须明确类型、端口及人工来源，其他工艺修改请单独同步"))
      (doseq [page affected]
        (let [content (get page "content") kind (get unit "type") symbol-id (get-in content ["mapping" kind])]
          (when-not (some #(and (= symbol-id (get % "id")) (= kind (get % "kind"))) (get content "symbols"))
            (invalid! (str "图页 " (get-in page ["sheet" "id"]) " 未配置该设备类型的图例")))))
      (let [impact (mapv (fn [page] {:sheet_id (get-in page ["sheet" "id"])
                                      :decisions_needing_review (decided-count (get page "content"))}) affected)
            next-draft (-> draft (assoc-in ["models" model-id] model)
                           (update "pages" (fn [pages] (mapv (fn [page]
                                                               (if (= model-id (get page "model_id"))
                                                                 (update page "content" invalidate-decisions) page)) pages))))
            next-draft (if (= model-id (get draft "root_model_id")) (update next-draft "root" invalidate-decisions) next-draft)
            after (restore-snapshot next-draft)]
        (doseq [[old-page new-page] (map vector (get-in before ["drawing_book" "sheets"])
                                         (get-in after ["drawing_book" "sheets"]))]
          (when-let [error (pid-contract/transition-error (get old-page "snapshot") (get new-page "snapshot") 1)]
            (invalid! error)))
        {:draft next-draft :unit_id unit-id :affected_pages impact}))))
(defn remove-unit-model-draft
  "只删除一台没有物流连接的设备；同步移除各图页对应位置。"
  [draft model-id model]
  (require-legacy-edit! draft model-id model)
  (let [before (restore-snapshot draft) old (get-in draft ["models" model-id])
        old-units (get old "units") new-units (get model "units")
        new-ids (set (map #(get % "id") new-units))
        removed (filterv #(not (contains? new-ids (get % "id"))) old-units)]
    (when-not (and (map? old) (map? model) (not-any? #(contains? model %) local-fields)
                   (= 1 (count removed)) (= (dec (count old-units)) (count new-units)) (seq new-units))
      (invalid! "一次只能删除一台设备，且须保留至少一台设备"))
    (let [unit-id (get (first removed) "id") position-key (str "unit:" unit-id)
          strip (fn [m] (-> m (dissoc "schema_version") (update "provenance" dissoc "review_status")))
          without-unit (update old "units" #(filterv (fn [item] (not= unit-id (get item "id"))) %))
          connected? (some (fn [stream] (some #(= unit-id (get % "unit_id")) [(get stream "from") (get stream "to")]))
                           (get old "streams"))
          affected (filter #(= model-id (get % "model_id")) (get draft "pages"))]
      (when-not (and (not connected?) (= (strip without-unit) (strip model))
                     (or (= (get old "schema_version") (get model "schema_version"))
                         (and (= "0.1.0" (get old "schema_version")) (= "0.2.0" (get model "schema_version"))))
                     (= "unreviewed" (get-in model ["provenance" "review_status"])))
        (invalid! "设备仍连接物流或含其他工艺变更；请先单独处理"))
      (when (some #(get-in % ["case_local" "drawing_rules" "unit_symbols" unit-id]) affected)
        (invalid! "设备在共享图页中有专属图例；请先逐页恢复类型默认图例"))
      (let [impact (mapv (fn [page] {:sheet_id (get-in page ["sheet" "id"])
                                      :position_will_remove (contains? (get-in page ["content" "positions"]) position-key)
                                      :decisions_needing_review (decided-count (get page "content"))}) affected)
            clean-content (fn [content] (-> content (update "positions" dissoc position-key) invalidate-decisions))
            next-draft (-> draft (assoc-in ["models" model-id] model)
                           (update "pages" (fn [pages] (mapv (fn [page]
                                                               (if (= model-id (get page "model_id"))
                                                                 (update page "content" clean-content) page)) pages))))
            next-draft (if (= model-id (get draft "root_model_id")) (update next-draft "root" clean-content) next-draft)
            after (restore-snapshot next-draft)]
        (doseq [[old-page new-page] (map vector (get-in before ["drawing_book" "sheets"])
                                         (get-in after ["drawing_book" "sheets"]))]
          (when-let [error (pid-contract/transition-error (get old-page "snapshot") (get new-page "snapshot") 1)]
            (invalid! error)))
        {:draft next-draft :unit_id unit-id :affected_pages impact}))))
(defn change-port-model-draft
  "一次新增或删除一个明确端口；删除端口不得仍连接物流。"
  [draft model-id model operation]
  (require-legacy-edit! draft model-id model)
  (let [before (restore-snapshot draft) old (get-in draft ["models" model-id])
        old-units (get old "units") new-units (get model "units")
        pairs (mapv vector old-units new-units)
        changed (filterv (fn [[a b]] (not= (get a "ports") (get b "ports"))) pairs)
        strip-model (fn [m] (-> m (dissoc "schema_version" "units") (update "provenance" dissoc "review_status")))]
    (when-not (and (contains? #{"add" "remove"} operation) (map? old) (map? model)
                   (not-any? #(contains? model %) local-fields) (= (count old-units) (count new-units))
                   (= (mapv #(dissoc % "ports") old-units) (mapv #(dissoc % "ports") new-units))
                   (= (strip-model old) (strip-model model)) (= 1 (count changed))
                   (or (= (get old "schema_version") (get model "schema_version"))
                       (and (= "0.1.0" (get old "schema_version")) (= "0.2.0" (get model "schema_version"))))
                   (= "unreviewed" (get-in model ["provenance" "review_status"])))
      (invalid! "一次只能修改一个设备的一个端口，其他工艺变更请单独同步"))
    (let [[old-unit new-unit] (first changed) unit-id (get old-unit "id")
          old-ports (get old-unit "ports") new-ports (get new-unit "ports")
          old-ids (set (map #(get % "id") old-ports)) new-ids (set (map #(get % "id") new-ports))
          added (filterv #(not (contains? old-ids (get % "id"))) new-ports)
          removed (filterv #(not (contains? new-ids (get % "id"))) old-ports)
          port (if (= operation "add") (first added) (first removed)) port-id (get port "id")
          connected? (some (fn [stream] (some #(and (= unit-id (get % "unit_id")) (= port-id (get % "port_id")))
                                              [(get stream "from") (get stream "to")])) (get old "streams"))
          affected (filter #(= model-id (get % "model_id")) (get draft "pages"))]
      (when-not (and (string? port-id)
                     (if (= operation "add")
                       (and (= 1 (count added)) (empty? removed) (= (inc (count old-ports)) (count new-ports))
                            (= old-ports (filterv #(not= port-id (get % "id")) new-ports))
                            (not-any? #(= (str/lower-case port-id) (str/lower-case (get % "id"))) old-ports)
                            (every? #{"id" "direction" "side" "field_provenance"} (keys port))
                            (contains? #{"in" "out"} (get port "direction"))
                            (contains? #{"left" "right" "top" "bottom"} (get port "side"))
                            (= #{"side"} (set (keys (get port "field_provenance"))))
                            (= "manual" (get-in port ["field_provenance" "side" "origin"])))
                       (and (= 1 (count removed)) (empty? added) (seq new-ports) (not connected?)
                            (= new-ports (filterv #(not= port-id (get % "id")) old-ports)))))
        (invalid! "端口变更无效：须明确方向和方位；已连接端口及设备最后端口不能删除"))
      (let [impact (mapv (fn [page] {:sheet_id (get-in page ["sheet" "id"])
                                      :decisions_needing_review (decided-count (get page "content"))}) affected)
            next-draft (-> draft (assoc-in ["models" model-id] model)
                           (update "pages" (fn [pages] (mapv (fn [page]
                                                               (if (= model-id (get page "model_id"))
                                                                 (update page "content" invalidate-decisions) page)) pages))))
            next-draft (if (= model-id (get draft "root_model_id")) (update next-draft "root" invalidate-decisions) next-draft)
            after (restore-snapshot next-draft)]
        (doseq [[old-page new-page] (map vector (get-in before ["drawing_book" "sheets"])
                                         (get-in after ["drawing_book" "sheets"]))]
          (when-let [error (pid-contract/transition-error (get old-page "snapshot") (get new-page "snapshot") 1)]
            (invalid! error)))
        {:draft next-draft :unit_id unit-id :port_id port-id :operation operation :affected_pages impact}))))
(defn change-stream-model-draft
  "一次新增或删除一条明确物流；已有 P&ID 候选的物流不能删除。"
  [draft model-id model operation]
  (require-legacy-edit! draft model-id model)
  (let [before (restore-snapshot draft) old (get-in draft ["models" model-id])
        old-streams (get old "streams") new-streams (get model "streams")
        old-ids (set (map #(get % "id") old-streams)) new-ids (set (map #(get % "id") new-streams))
        added (filterv #(not (contains? old-ids (get % "id"))) new-streams)
        removed (filterv #(not (contains? new-ids (get % "id"))) old-streams)
        stream (if (= operation "add") (first added) (first removed)) stream-id (get stream "id")
        strip-model (fn [m] (-> m (dissoc "schema_version" "streams") (update "provenance" dissoc "review_status")))
        fields (get stream "field_provenance") manual? (fn [field] (= "manual" (get-in fields [field "origin"])))
        affected (filter #(= model-id (get % "model_id")) (get draft "pages"))
        candidate-pages (when (= operation "remove")
                          (keep (fn [page]
                                  (let [n (count (filter #(= stream-id (get % "stream_id")) (get-in page ["content" "pid" "items"])))]
                                    (when (pos? n) (str (get-in page ["sheet" "id"]) "（" n " 项）")))) affected))]
    (when (seq candidate-pages)
      (invalid! (str "物流在图页 " (str/join "、" candidate-pages) " 存在 P&ID 候选，不能删除；请保留审核记录")))
    (when-not (and (contains? #{"add" "remove"} operation) (map? old) (map? model)
                   (not-any? #(contains? model %) local-fields) (string? stream-id)
                   (= (strip-model old) (strip-model model))
                   (or (= (get old "schema_version") (get model "schema_version"))
                       (and (= "0.1.0" (get old "schema_version")) (= "0.2.0" (get model "schema_version"))))
                   (= "unreviewed" (get-in model ["provenance" "review_status"]))
                   (if (= operation "add")
                     (and (= 1 (count added)) (empty? removed) (= (inc (count old-streams)) (count new-streams))
                          (= old-streams (filterv #(not= stream-id (get % "id")) new-streams))
                          (not-any? #(= (str/lower-case stream-id) (str/lower-case (get % "id"))) old-streams)
                          (every? #{"id" "name" "from" "to" "temperature_k" "pressure_pa_abs" "mass_flow_kg_h" "mass_fractions" "tag" "field_provenance"} (keys stream))
                          (every? #(nil? (get stream %)) ["temperature_k" "pressure_pa_abs" "mass_flow_kg_h" "mass_fractions"])
                          (map? fields) (every? #{"name" "from" "to" "tag"} (keys fields))
                          (manual? "name") (manual? "from") (manual? "to") (or (nil? (get stream "tag")) (manual? "tag")))
                     (and (= 1 (count removed)) (empty? added) (seq new-streams)
                          (= new-streams (filterv #(not= stream-id (get % "id")) old-streams))
                          (not-any? (fn [page] (some #(= stream-id (get % "stream_id")) (get-in page ["content" "pid" "items"]))) affected))))
      (invalid! "物流变更无效；须明确端点和人工来源，已有 P&ID 候选或最后一条物流不能删除"))
    (let [route-key (str "stream:" stream-id) in-key (str "boundary:in:" stream-id) out-key (str "boundary:out:" stream-id)
          impact (mapv (fn [page] {:sheet_id (get-in page ["sheet" "id"])
                                    :route_will_remove (and (= operation "remove") (or (contains? (get-in page ["content" "routes"]) route-key)
                                        (contains? (get-in page ["content" "pid_routes"]) route-key)))
                                    :boundary_positions_will_remove (if (= operation "remove")
                                                                      (count (filter #(contains? (get-in page ["content" "positions"]) %) [in-key out-key])) 0)
                                    :label_offset_will_remove (and (= operation "remove") (contains? (get-in page ["content" "label_offsets"]) route-key))
                                    :decisions_needing_review (decided-count (get page "content"))}) affected)
          clean-content (fn [content] (cond-> (invalidate-decisions content)
                                        (= operation "remove") (update "routes" dissoc route-key)
                                        (and (= operation "remove") (map? (get content "pid_routes"))) (update "pid_routes" dissoc route-key)
                                        (= operation "remove") (update "positions" dissoc in-key out-key)
                                        (= operation "remove") (update "label_offsets" dissoc route-key)))
          next-draft (-> draft (assoc-in ["models" model-id] model)
                         (update "pages" (fn [pages] (mapv (fn [page]
                                                             (if (= model-id (get page "model_id"))
                                                               (update page "content" clean-content) page)) pages))))
          next-draft (if (= model-id (get draft "root_model_id")) (update next-draft "root" clean-content) next-draft)
          after (restore-snapshot next-draft)]
      (doseq [[old-page new-page] (map vector (get-in before ["drawing_book" "sheets"])
                                       (get-in after ["drawing_book" "sheets"]))]
        (when-let [error (pid-contract/transition-error (get old-page "snapshot") (get new-page "snapshot") 1)]
          (invalid! error)))
      {:draft next-draft :stream_id stream-id :operation operation :affected_pages impact})))
(defn change-port-geometry-model-draft
  "同步一个现有端口的图面方位/锚点，重置关联物流旧折点。"
  [draft model-id model]
  (require-legacy-edit! draft model-id model)
  (let [before (restore-snapshot draft) old (get-in draft ["models" model-id])
        old-units (get old "units") new-units (get model "units")
        old-ports (into {} (for [unit old-units port (get unit "ports")] [[(get unit "id") (get port "id")] port]))
        new-ports (into {} (for [unit new-units port (get unit "ports")] [[(get unit "id") (get port "id")] port]))
        changed (filterv #(not= (get old-ports %) (get new-ports %)) (keys old-ports))]
    (when-not (and (map? old) (map? model) (not-any? #(contains? model %) local-fields)
                   (= (model-identity old) (model-identity model)) (= (set (keys old-ports)) (set (keys new-ports)))
                   (= 1 (count changed)))
      (invalid! "一次只能修改一个现有端口的图面方位或图例锚点"))
    (let [[unit-id port-id] (first changed) previous (get old-ports [unit-id port-id]) current (get new-ports [unit-id port-id])
          fields ["side" "offset" "symbol_binding"]
          strip (fn [m] (-> m (dissoc "schema_version") (update "provenance" dissoc "review_status")
                            (update "units" (fn [units] (mapv (fn [unit]
                                                                (if (= unit-id (get unit "id"))
                                                                  (update unit "ports" (fn [ports] (mapv (fn [port]
                                                                                                           (if (= port-id (get port "id"))
                                                                                                             (apply dissoc port (conj fields "field_provenance")) port)) ports)))
                                                                  unit)) units)))))
          affected (filter #(= model-id (get % "model_id")) (get draft "pages"))
          routes (mapv #(str "stream:" (get % "id"))
                       (filter (fn [stream] (some #(and (= unit-id (get % "unit_id")) (= port-id (get % "port_id")))
                                                  [(get stream "from") (get stream "to")])) (get old "streams")))
          unit (first (filter #(= unit-id (get % "id")) old-units)) binding (get current "symbol_binding")]
      (when-not (and (= (strip old) (strip model))
                     (or (= (get old "schema_version") (get model "schema_version"))
                         (and (= "0.1.0" (get old "schema_version")) (= "0.2.0" (get model "schema_version"))))
                     (= "unreviewed" (get-in model ["provenance" "review_status"]))
                     (every? #(if (= (get previous %) (get current %))
                                (= (get-in previous ["field_provenance" %]) (get-in current ["field_provenance" %]))
                                (preserved-endpoint-origin? previous current %)) fields))
        (invalid! "端口方位变更须保留最初来源；其他工艺修改请单独同步"))
      (when binding
        (doseq [page affected]
          (let [content (get page "content") symbol-id (or (get-in page ["case_local" "drawing_rules" "unit_symbols" unit-id "symbol_id"])
                                                            (get-in content ["mapping" (get unit "type")]))
                symbol (first (filter #(= symbol-id (get % "id")) (get content "symbols")))
                anchor (first (filter #(= (get binding "port_id") (get % "id")) (get-in symbol ["catalog" "port_definitions"])))]
            (when-not (and (= symbol-id (get binding "symbol_id")) anchor
                           (= (get current "direction") (get anchor "direction"))
                           (= (get current "side") (get anchor "side")) (= (get current "offset") (get anchor "offset")))
              (invalid! (str "图页 " (get-in page ["sheet" "id"]) " 的图例锚点与端口绑定不一致"))))))
      (let [impact (mapv (fn [page] {:sheet_id (get-in page ["sheet" "id"])
                                      :routes_will_reset (filterv #(or (contains? (get-in page ["content" "routes"]) %)
                                                        (contains? (get-in page ["content" "pid_routes"]) %)) routes)
                                      :decisions_needing_review (decided-count (get page "content"))}) affected)
            clean-content (fn [content] (cond-> (-> content (update "routes" #(apply dissoc % routes)) invalidate-decisions)
                                         (map? (get content "pid_routes")) (update "pid_routes" #(apply dissoc % routes))))
            next-draft (-> draft (assoc-in ["models" model-id] model)
                           (update "pages" (fn [pages] (mapv (fn [page]
                                                               (if (= model-id (get page "model_id"))
                                                                 (update page "content" clean-content) page)) pages))))
            next-draft (if (= model-id (get draft "root_model_id")) (update next-draft "root" clean-content) next-draft)
            after (restore-snapshot next-draft)]
        (doseq [[old-page new-page] (map vector (get-in before ["drawing_book" "sheets"])
                                         (get-in after ["drawing_book" "sheets"]))]
          (when-let [error (pid-contract/transition-error (get old-page "snapshot") (get new-page "snapshot") 1)]
            (invalid! error)))
        {:draft next-draft :unit_id unit-id :port_id port-id :route_keys routes :affected_pages impact}))))
(defn change-unit-type-model-draft
  "同步一台设备的显式类型变更，清除旧图例锚点和关联物流折点。"
  [draft model-id model]
  (require-legacy-edit! draft model-id model)
  (let [before (restore-snapshot draft) old (get-in draft ["models" model-id])
        old-units (get old "units") new-units (get model "units")
        old-by-id (into {} (map (juxt #(get % "id") identity) old-units))
        changed (filterv (fn [unit] (let [previous (get old-by-id (get unit "id"))]
                                      (and previous (not= (get previous "type") (get unit "type"))))) new-units)]
    (when-not (and (map? old) (map? model) (not-any? #(contains? model %) local-fields)
                   (= 1 (count changed)) (= (count old-units) (count new-units)))
      (invalid! "一次只能修改一台已有设备的类型"))
    (let [current (first changed) unit-id (get current "id") previous (get old-by-id unit-id)
          old-ports (get previous "ports") new-ports (get current "ports")
          strip-provenance (fn [item field]
                             (let [rest (dissoc (get item "field_provenance") field)]
                               (cond-> (dissoc item "field_provenance") (seq rest) (assoc "field_provenance" rest))))
          strip-port (fn [port] (-> port (dissoc "symbol_binding") (strip-provenance "symbol_binding")))
          strip-unit (fn [unit] (-> unit (dissoc "type") (strip-provenance "type") (update "ports" #(mapv strip-port %))))
          strip-model (fn [m] (-> m (dissoc "schema_version") (update "provenance" dissoc "review_status")
                                  (update "units" (fn [units] (mapv #(if (= unit-id (get % "id")) (strip-unit %) %) units)))))
          affected (filter #(= model-id (get % "model_id")) (get draft "pages"))
          routes (mapv #(str "stream:" (get % "id"))
                       (filter (fn [stream] (some #(= unit-id (get % "unit_id")) [(get stream "from") (get stream "to")]))
                               (get old "streams")))]
      (when-not (and (= (strip-model old) (strip-model model)) (= (count old-ports) (count new-ports))
                     (or (= (get old "schema_version") (get model "schema_version"))
                         (and (= "0.1.0" (get old "schema_version")) (= "0.2.0" (get model "schema_version"))))
                     (= "unreviewed" (get-in model ["provenance" "review_status"]))
                     (preserved-endpoint-origin? previous current "type")
                     (every? (fn [[a b]]
                               (and (nil? (get b "symbol_binding"))
                                    (if (some? (get a "symbol_binding"))
                                      (preserved-endpoint-origin? a b "symbol_binding")
                                      (= (get-in a ["field_provenance" "symbol_binding"])
                                         (get-in b ["field_provenance" "symbol_binding"])))))
                             (map vector old-ports new-ports)))
        (invalid! "类型变更须保留首次来源、清除旧图例锚点；其他工艺修改请单独同步"))
      (when (some #(get-in % ["case_local" "drawing_rules" "unit_symbols" unit-id]) affected)
        (invalid! "设备在共享图页中有专属图例；请先逐页恢复类型默认图例"))
      (doseq [page affected]
        (let [content (get page "content") kind (get current "type") symbol-id (get-in content ["mapping" kind])]
          (when-not (some #(and (= symbol-id (get % "id")) (= kind (get % "kind"))) (get content "symbols"))
            (invalid! (str "图页 " (get-in page ["sheet" "id"]) " 未配置新设备类型的图例")))))
      (let [impact (mapv (fn [page] {:sheet_id (get-in page ["sheet" "id"])
                                      :routes_will_reset (filterv #(or (contains? (get-in page ["content" "routes"]) %)
                                                        (contains? (get-in page ["content" "pid_routes"]) %)) routes)
                                      :decisions_needing_review (decided-count (get page "content"))}) affected)
            clean-content (fn [content] (cond-> (-> content (update "routes" #(apply dissoc % routes)) invalidate-decisions)
                                         (map? (get content "pid_routes")) (update "pid_routes" #(apply dissoc % routes))))
            next-draft (-> draft (assoc-in ["models" model-id] model)
                           (update "pages" (fn [pages] (mapv (fn [page]
                                                               (if (= model-id (get page "model_id"))
                                                                 (update page "content" clean-content) page)) pages))))
            next-draft (if (= model-id (get draft "root_model_id")) (update next-draft "root" clean-content) next-draft)
            after (restore-snapshot next-draft)]
        (doseq [[old-page new-page] (map vector (get-in before ["drawing_book" "sheets"])
                                         (get-in after ["drawing_book" "sheets"]))]
          (when-let [error (pid-contract/transition-error (get old-page "snapshot") (get new-page "snapshot") 1)]
            (invalid! error)))
        {:draft next-draft :unit_id unit-id :route_keys routes :affected_pages impact}))))
(defn reconnect-model-draft
  "预览一条物流的显式重连；重置受影响图页的旧折点并列出候选复核影响。"
  [draft model-id model]
  (require-legacy-edit! draft model-id model)
  (let [before (restore-snapshot draft)
        old (get-in draft ["models" model-id])
        identity-without-connections (fn [m]
                                       (update (model-identity m) :streams #(set (keys %))))]
    (when-not (and (map? old) (map? model) (not-any? #(contains? model %) local-fields))
      (invalid! "模型不存在或包含图页独立字段"))
    (when-not (= (identity-without-connections old) (identity-without-connections model))
      (invalid! "重连不能新增或删除对象、改变设备类型或端口"))
    (let [old-streams (into {} (map (juxt #(get % "id") identity) (get old "streams")))
          changed (filterv (fn [stream]
                             (let [previous (get old-streams (get stream "id"))]
                               (not= (select-keys previous ["from" "to"])
                                     (select-keys stream ["from" "to"]))))
                           (get model "streams"))]
      (when-not (= 1 (count changed))
        (invalid! "一次重连必须且只能修改一条已有物流的端点"))
      (let [stream-id (get (first changed) "id")
            route-key (str "stream:" stream-id)
            affected (filter #(= model-id (get % "model_id")) (get draft "pages"))
            impact (mapv (fn [page]
                           {:sheet_id (get-in page ["sheet" "id"])
                            :route_will_reset (or (contains? (get-in page ["content" "routes"]) route-key)
                                        (contains? (get-in page ["content" "pid_routes"]) route-key))
                            :decisions_needing_review (decided-count (get page "content"))
                            :positioned_candidates (count (filter #(and (= stream-id (get % "stream_id"))
                                                                        (some? (get % "position")))
                                                                  (get-in page ["content" "pid" "items"])))}) affected)
            reset-content (fn [content] (cond-> (-> content (update "routes" dissoc route-key) invalidate-decisions)
                                         (map? (get content "pid_routes")) (update "pid_routes" dissoc route-key)))
            next-draft (-> draft
                           (assoc-in ["models" model-id] model)
                           (update "pages" (fn [pages]
                                             (mapv (fn [page] (if (= model-id (get page "model_id"))
                                                                (update page "content" reset-content) page)) pages))))
            next-draft (if (= model-id (get draft "root_model_id"))
                         (update next-draft "root" reset-content) next-draft)
            after (restore-snapshot next-draft)
            previous-stream (get old-streams stream-id) current-stream (first changed)]
        (when-not (and (= (without-reconnection-fields old stream-id) (without-reconnection-fields model stream-id))
                       (or (= (get old "schema_version") (get model "schema_version"))
                           (and (= "0.1.0" (get old "schema_version")) (= "0.2.0" (get model "schema_version"))))
                       (= "unreviewed" (get-in model ["provenance" "review_status"]))
                       (every? #(if (= (get previous-stream %) (get current-stream %))
                                  (= (get-in previous-stream ["field_provenance" %])
                                     (get-in current-stream ["field_provenance" %]))
                                  (preserved-endpoint-origin? previous-stream current-stream %)) ["from" "to"]))
          (invalid! "重连只能更改端点并保留原始端点来源；其他工艺修改请单独同步"))
        (doseq [[old-page new-page] (map vector (get-in before ["drawing_book" "sheets"])
                                         (get-in after ["drawing_book" "sheets"]))]
          (when-let [error (pid-contract/transition-error (get old-page "snapshot") (get new-page "snapshot") 1)]
            (invalid! error)))
        {:draft next-draft :stream_id stream-id :affected_pages impact}))))
(defn- update-existing-model [draft model-id model]
  (let [before (restore-snapshot draft) old (get-in draft ["models" model-id])]
    (when-not (and (map? old) (map? model) (not-any? #(contains? model %) local-fields))
      (invalid! "模型不存在或包含图页独立字段"))
    (if (= old model)
      {:draft draft :affected_pages []}
      (let [affected (filter #(= model-id (get % "model_id")) (get draft "pages"))
            impact (mapv (fn [page] {:sheet_id (get-in page ["sheet" "id"])
                                     :decisions_needing_review (decided-count (get page "content"))}) affected)
            next-draft (-> draft
                           (assoc-in ["models" model-id] model)
                           (update "pages" (fn [pages]
                                             (mapv (fn [page] (if (= model-id (get page "model_id"))
                                                                (update page "content" invalidate-decisions) page)) pages))))
            next-draft (if (= model-id (get draft "root_model_id"))
                         (update next-draft "root" invalidate-decisions) next-draft)
            after (restore-snapshot next-draft)
            old-pages (get-in before ["drawing_book" "sheets"])
            new-pages (get-in after ["drawing_book" "sheets"])]
        (when-not (= (model-identity old) (model-identity model))
          (invalid! "对象身份、设备类型、端口或连接发生变化；此更新路径不支持结构修改"))
        (doseq [[old-page new-page] (map vector old-pages new-pages)]
          (when-let [error (pid-contract/transition-error (get old-page "snapshot") (get new-page "snapshot") 1)]
            (invalid! error)))
        {:draft next-draft :affected_pages impact}))))

(defn update-model-draft [draft model-id model]
  (require-legacy-edit! draft model-id model)
  (update-existing-model draft model-id model))

(defn update-branch-labels [draft model-id model]
  (let [shape (fn [m]
                (let [strip #(mapv (fn [o] (dissoc o "name" "tag" "field_provenance")) %)]
                  (-> m (update "units" strip) (update "streams" strip)
                      (update "provenance" dissoc "review_status"))))
        old (get-in draft ["models" model-id])]
    (when-not (and (= "0.3.0" (get old "schema_version")) (= (shape model) (shape old)))
      (invalid! "支路共享编辑不能修改连接点、端口、工况或连接。"))
    (update-existing-model draft model-id model)))
