(ns aspen-to-pid.reimport-audit
  "为重导入构造只读审计候选；不写库、不证明输入来源真实性。"
  (:require [aspen-to-pid.reimport-plan :as plan]
            [clojure.data.json :as json]))

(defn- index-of-id [items id]
  (first (keep-indexed (fn [index item] (when (= id (get item "id")) index)) items)))

(defn- path-for-operation [incoming op]
  (let [kind (:kind op) uid (:unit_id op) pid (:port_id op) sid (:stream_id op) cid (:component_id op)
        unit-index (index-of-id (get incoming "units") uid)
        unit (when (some? unit-index) (get-in incoming ["units" unit-index]))
        port-index (index-of-id (get unit "ports") pid)
        component-index (index-of-id (get incoming "components") cid)
        stream-index (index-of-id (get incoming "streams") sid)
        field (:field op)]
    (case kind
      "case-field" (str "/" field)
      "simulation-field" (str "/simulation/" field)
      "component-add" (when (some? component-index) (str "/components/" component-index))
      "component-field" (when (some? component-index) (str "/components/" component-index "/" field))
      "component-remove" nil
      "unit-add" (when (some? unit-index) (str "/units/" unit-index))
      "unit-field" (when (some? unit-index) (str "/units/" unit-index "/" field))
      "unit-design" (when (some? unit-index) (str "/units/" unit-index "/design_conditions/" field))
      "unit-spec" (when (some? unit-index) (str "/units/" unit-index "/engineering_specs/" field))
      "unit-type" (when (some? unit-index) (str "/units/" unit-index "/type"))
      "unit-remove" nil
      "port-add" (when (and (some? unit-index) (some? port-index)) (str "/units/" unit-index "/ports/" port-index))
      "port-field" (when (and (some? unit-index) (some? port-index)) (str "/units/" unit-index "/ports/" port-index "/" field))
      "port-direction" (when (and (some? unit-index) (some? port-index)) (str "/units/" unit-index "/ports/" port-index "/direction"))
      "port-remove" nil
      "stream-add" (when (some? stream-index) (str "/streams/" stream-index))
      "stream-field" (when (some? stream-index) (str "/streams/" stream-index "/" field))
      "stream-endpoint" (when (some? stream-index) (str "/streams/" stream-index "/" (:side op)))
      "stream-remove" nil
      (throw (ex-info "未支持的审计变更" {:error/code :invalid})))))

(defn preview-audit
  "从服务端重算变更及源位置，保留缺失与 null；摘要须由读取文件的一侧计算。"
  [old incoming sha selected]
  (when-not (and (string? sha) (re-matches #"[0-9a-f]{64}" sha))
    (throw (ex-info "源文件摘要无效" {:error/code :invalid})))
  (let [structure (plan/structural-plan old incoming)
        _ (plan/check-dependencies structure selected)
        chosen (set selected)
        changes (mapv (fn [op]
                        (let [kind (:kind op)
                              added? (contains? #{"component-add" "unit-add" "port-add" "stream-add"} kind)
                              removed? (contains? #{"component-remove" "unit-remove" "port-remove" "stream-remove"} kind)
                              before? (if (contains? op :before_present) (:before_present op) (not added?))
                              after? (if (contains? op :after_present) (:after_present op) (not removed?))
                              path (path-for-operation incoming op)]
                          (when (and (not removed?) (nil? path))
                            (throw (ex-info "无法核对源文件中的变更位置" {:error/code :invalid})))
                          {:key (:key op) :kind kind :source_path path :source_present after?
                           :identity (select-keys op [:component_id :unit_id :port_id :stream_id :field :side])
                           :before_present before? :before_json (when before? (json/write-str (:before op)))
                           :after_present after? :after_json (when after? (json/write-str (:after op)))}))
                      (filter (fn [op] (contains? chosen (:key op))) (:operations structure)))]
    {:source_sha256 sha :selected_count (count changes) :changes changes
     :note "仅构造审计候选；文件、来源记录和版本均未保存，不能证明来源真实性。"}))
