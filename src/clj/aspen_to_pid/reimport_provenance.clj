(ns aspen-to-pid.reimport-provenance
  "构造带导入来源的只读候选；不保存，不证明源数据真实性。"
  (:require [clojure.data.json :as json]
            [aspen-to-pid.contract :as contract]
            [aspen-to-pid.reimport-plan :as plan]
            [aspen-to-pid.reimport-audit :as audit]))

(defn- index-of-id [items id]
  (first (keep-indexed (fn [index item] (when (= id (get item "id")) index)) items)))

(defn- object-path [model op]
  (let [kind (:kind op) uid (:unit_id op) pid (:port_id op) sid (:stream_id op) cid (:component_id op)
        ui (index-of-id (get model "units") uid)
        pi (when (some? ui) (index-of-id (get-in model ["units" ui "ports"]) pid))
        ci (index-of-id (get model "components") cid)
        si (index-of-id (get model "streams") sid)]
    (cond
      (= kind "case-field") []
      (= kind "simulation-field") ["simulation"]
      (contains? #{"component-add" "component-field"} kind) (when (some? ci) ["components" ci])
      (contains? #{"unit-add" "unit-type" "unit-field"} kind) (when (some? ui) ["units" ui])
      (contains? #{"port-add" "port-field"} kind) (when (and (some? ui) (some? pi)) ["units" ui "ports" pi])
      (contains? #{"stream-add" "stream-endpoint" "stream-field"} kind) (when (some? si) ["streams" si])
      :else nil)))

(defn- import-reference [sha path present?]
  (str "sha256:" sha " " path (when-not present? " (字段不存在)")))

(defn- preserved-metadata [previous before-present before-json sha path source-present]
  (let [original-json (cond (contains? previous "original_json") (get previous "original_json")
                            (contains? previous "original_value") (json/write-str (get previous "original_value"))
                            before-present before-json
                            :else nil)
        original-origin (or (get previous "original_origin") (get previous "origin") "unknown")
        original-source (if (contains? previous "original_origin") (get previous "original_source_reference") (get previous "source_reference"))]
    (cond-> {"origin" "imported" "source_reference" (import-reference sha path source-present)
             "original_origin" original-origin}
      (and (string? original-json) (<= (count original-json) 2000)) (assoc "original_json" original-json)
      (and (string? original-source) (seq original-source)) (assoc "original_source_reference" original-source))))

(defn- new-field-metadata [sha path]
  {"origin" "imported" "source_reference" (import-reference sha path true)})

(defn- annotate-new-object [object fields sha source-path]
  (let [clean (dissoc object "field_provenance")
        metadata (into {} (for [field fields :when (contains? object field)]
                            [field (new-field-metadata sha (str source-path "/" field))]))]
    (cond-> clean (seq metadata) (assoc "field_provenance" metadata))))

(defn- annotate-new-unit [unit sha source-path]
  (-> (annotate-new-object unit ["name" "tag" "type" "process_role"] sha source-path)
      (update "ports" (fn [ports]
                        (mapv (fn [index port]
                                (annotate-new-object port ["side" "offset" "symbol_binding" "service" "phase" "process_role"] sha
                                                     (str source-path "/ports/" index)))
                              (range) ports)))))

(defn preview-provenance
  "基于重算的操作、源路径与摘要生成带来源的临时候选；必须另存完整审计及原文件。"
  [old incoming sha selected]
  (let [structure (plan/structural-plan old incoming)
        checked (plan/preview-selected-structure old incoming selected)
        audit-data (audit/preview-audit old incoming sha selected)
        changes (into {} (map (juxt :key identity) (:changes audit-data)))
        chosen (set selected)]
    (if-not (:model_valid checked)
      {:available false :reason "所选工艺模型未通过契约或依赖检查"}
      (let [candidate (-> (:candidate checked) (assoc "schema_version" "0.2.0")
                          (assoc-in ["provenance" "review_status"] "unreviewed"))
            operations (filter (fn [op] (contains? chosen (:key op))) (:operations structure))
            result
            (reduce
             (fn [model op]
               (let [kind (:kind op) record (get changes (:key op)) path (object-path model op)
                     old-path (object-path old op) source-path (:source_path record)
                     field (case kind "unit-type" "type" "stream-endpoint" (:side op) (:field op))]
                 (cond
                   (contains? #{"component-add" "unit-add" "port-add" "stream-add"} kind)
                   (do (when-not (and path source-path) (throw (ex-info "新增对象的源位置无效" {:error/code :invalid})))
                       (update-in model path
                                  (fn [object]
                                    (case kind
                                      "component-add" (annotate-new-object object ["name" "cas"] sha source-path)
                                      "unit-add" (annotate-new-unit object sha source-path)
                                      "port-add" (annotate-new-object object ["side" "offset" "symbol_binding" "service" "phase" "process_role"] sha source-path)
                                      "stream-add" (annotate-new-object object ["name" "tag" "from" "to" "boundary"] sha source-path)))))
                   (contains? #{"case-field" "simulation-field" "component-field" "unit-field" "unit-type" "port-field" "stream-field" "stream-endpoint"} kind)
                   (do (when-not (and path source-path field (or old-path (= kind "stream-field")))
                         (throw (ex-info "字段来源位置无效" {:error/code :invalid})))
                       (let [previous (when old-path (or (get-in old (conj old-path "field_provenance" field)) {}))
                             metadata (if old-path
                                        (preserved-metadata previous (:before_present record) (:before_json record) sha source-path (:source_present record))
                                        (new-field-metadata sha source-path))]
                         (assoc-in model (conj path "field_provenance" field) metadata)))
                   :else model))) candidate operations)
            oversized (filter (fn [item] (and (:before_present item) (> (count (:before_json item)) 2000))) (:changes audit-data))]
        (if (contract/valid-case? result)
          {:available true :model result :audit audit-data :large_original_count (count oversized)
           :note "仅为临时候选登记导入来源；过长原值及字段缺失状态须依靠完整审计和历史版本，源文件与审计尚未保存。"}
          {:available false :reason "登记来源后的临时模型未通过数据契约"})))))
