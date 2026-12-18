(ns aspen-to-pid.design-review
  "独立图页的工程清单、跨表差异与校审条件。所有键使用交换文件中的字符串。"
  (:require [clojure.string :as str] [clojure.walk :as walk]))

(defn- pages [snapshot]
  (or (get-in snapshot ["drawing_book" "sheets"])
      [{"id" "legacy" "kind" "pfd" "snapshot" snapshot}]))

(defn- sheet-rows [sheet]
  (let [model (get-in sheet ["snapshot" "case"])
        pid (get-in sheet ["snapshot" "pid"])
        line (into {} (map (juxt #(get % "stream_id") identity) (get pid "lines")))
        row (fn [table id fields]
              {"sheet" (get sheet "id") "table" table "id" id "fields" fields})]
    (concat
     (for [u (get model "units")]
       (row "equipment" (get u "id") (select-keys u ["tag" "name" "type" "process_role" "engineering_specs"])))
     (for [s (get model "streams") :let [id (get s "id")]]
       (row "lines" id (merge (select-keys s ["tag" "name" "from" "to" "temperature_k" "pressure_pa_abs" "mass_flow_kg_h"])
                              (dissoc (line id) "stream_id"))))
     (for [i (get pid "items") :when (not= "rejected" (get i "status"))]
       (row "instruments" (get i "id")
            (assoc (select-keys i ["tag" "kind" "stream_id" "function" "symbol_code" "specification"])
                   "equipment_id" (get-in i ["equipment_anchor" "unit_id"]))))
     (for [s (get pid "signals") :when (= "draft" (get s "state"))]
       (row "signals" (get s "id") (select-keys s ["source_id" "target_id" "details"])))
     (for [t (get pid "interlocks")]
       (row "causes" (get t "id") (select-keys t ["tag" "source_kind" "source_id" "sensor_id" "cause" "effects"]))))))

(defn register [snapshot] (vec (mapcat sheet-rows (pages snapshot))))
(def row-id (juxt #(get % "sheet") #(get % "table") #(get % "id")))

(defn- valid-row? [row]
  (and (map? row) (= #{"sheet" "table" "id" "fields"} (set (keys row)))
       (every? #(and (string? %) (not (str/blank? %)) (<= (count %) 160)) (row-id row))
       (map? (get row "fields"))))

(defn- comparable [k v]
  ;; Excel and browser JSON may serialize 42.0 as 42. Do not coerce text IDs.
  (let [v (walk/postwalk #(if (number? %) (bigdec %) %) v)]
    (if (and (= k "effects") (vector? v)) (frequencies v) v)))

(defn- difference [a b]
  (for [k (sort (distinct (concat (keys a) (keys b))))
        :when (not= (comparable k (get a k ::none)) (comparable k (get b k ::none)))]
    {:field k :model (get a k) :external (get b k)}))

(defn compare-register [expected input]
  (when-not (and (vector? input) (<= (count input) 30000) (every? valid-row? input))
    (throw (ex-info "清单格式无效，请使用本版本的清单模板。" {:error/code :invalid})))
  (let [a (group-by row-id expected) b (group-by row-id input)
        issues (for [[sheet table id :as key] (sort (distinct (concat (keys a) (keys b))))
                     :let [left (a key) right (b key)
                           reason (cond (or (> (count right) 1) (> (count left) 1)) "重复"
                                        (nil? left) "外表多出" (nil? right) "外表缺行")
                           fields (when-not reason (difference (get (first left) "fields") (get (first right) "fields")))]
                     :when (or reason (seq fields))]
                 {:sheet sheet :table table :id id :reason (or reason "字段不一致") :changes (vec fields)})]
    {:count (count issues) :differences (vec (take 100 issues))}))

(defn- clean [s]
  (when (and (string? s) (not (re-find #"(?i)待填|待定|待核|TBD|UNKNOWN|^[-—/]+$" s)) (not (str/blank? s)))
    (str/upper-case (str/trim s))))

(defn inspect [snapshot]
  (let [sheets (pages snapshot)
        project (get-in snapshot ["drawing_book" "project"])
        ids (into {} (for [s sheets] [(get s "id") (get-in s ["snapshot" "case" "case_id"])]))
        detail? (some #(= "detail" (get-in % ["snapshot" "case" "engineering_basis" "review" "professional" "stage"])) sheets)
        rows (register snapshot)
        nums (frequencies (keep #(clean (get % "drawing_number")) sheets))
        title-issues
        (for [s sheets :let [number (clean (get s "drawing_number"))
                             people (keep #(clean (get s %)) ["drawn_by" "checked_by" "approved_by"])
                             gaps (concat (for [[k label] [["company" "单位"] ["project_name" "项目名"] ["project_number" "项目号"] ["discipline" "专业"]]
                                                :when (not (clean (get project k)))] label)
                                          (for [[k label] [["drawing_number" "图号"] ["title" "图名"] ["revision" "版次"] ["date" "日期"] ["scale" "比例"]
                                                           ["drawn_by" "绘制"] ["checked_by" "校核"] ["approved_by" "审核"]]
                                                :when (not (clean (get s k)))] label)
                                          (when (and number (> (nums number) 1)) ["图号重复"])
                                          (when (not= (count people) (count (distinct people))) ["校审分工重复"]))]
              :when (seq gaps)]
          {:code "TITLE_REVIEW" :entity (get s "id") :severity (if detail? "blocker" "warning")
           :message (str (get s "id") " · 图签核对 · " (str/join "、" gaps))})
        groups (group-by (fn [r] [(ids (get r "sheet")) (get r "table") (get r "id")]) rows)
        conflicts (for [[[_ table id] rs] (sort-by (comp str key) groups)
                        :when (> (count rs) 1)
                        :let [fields (map #(get % "fields") rs)
                              diffs (for [k (sort (distinct (mapcat keys fields)))
                                          :when (> (count (set (keep #(let [v (get % k)]
                                                                         (when-not (and (string? v) (str/blank? v))
                                                                           (comparable k v))) fields))) 1)] k)]
                        :when (seq diffs)]
                    {:code "REGISTER_CONFLICT" :entity id :severity "blocker"
                     :message (str (str/join " / " (map #(get % "sheet") rs)) " · " table " / " id " · " (str/join "、" diffs) " 不一致")})]
    {:counts (frequencies (map #(get % "table") rows))
     :issues (vec (concat title-issues conflicts))}))
