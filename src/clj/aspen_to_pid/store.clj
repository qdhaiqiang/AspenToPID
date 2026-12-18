(ns aspen-to-pid.store
  "持久保存图纸和图例的不可变版本。"
  (:require [aspen-to-pid.ai-edit.audit :as edit-audit]
            [aspen-to-pid.contract :as contract] [aspen-to-pid.pid-contract :as pid-contract] [aspen-to-pid.evidence :as evidence]
            [aspen-to-pid.engineering-library :as library]
            [aspen-to-pid.shared-model :as shared-model] [aspen-to-pid.pid-copy :as pid-copy]
            [aspen-to-pid.identity-history :as identity-history]
            [aspen-to-pid.pid-signal-history :as pid-signal-history]
            [aspen-to-pid.branch-draft :as branch-draft]
            [aspen-to-pid.branch-impact :as branch-impact]
            [aspen-to-pid.branch-apply-preview :as branch-apply-preview]
            [aspen-to-pid.branch-history :as branch-history]
            [aspen-to-pid.branch-topology :as branch-topology]
            [aspen-to-pid.branch-layout-check :as branch-layout-check]
            [aspen-to-pid.limits :as limits]
            [aspen-to-pid.reimport-source :as reimport-source]
            [aspen-to-pid.reimport-plan :as reimport-plan]
            [aspen-to-pid.reimport-draft :as reimport-draft]
            [aspen-to-pid.reimport-audit :as reimport-audit]
            [aspen-to-pid.t101-overlay-evidence :as t101-overlay-evidence]
            [aspen-to-pid.repository :as repo]
            [aspen-to-pid.session-store :as sessions]
            [clojure.data.json :as json] [clojure.string :as str]
            [clojure.java.io :as io]
            [integrant.core :as ig]
            [migratus.core :as migratus]
            [next.jdbc :as jdbc]))

(defn open-database!
  "打开 SQLite 数据源并执行数据库迁移。"
  [path]
  (let [file (io/file path)
        parent (.getParentFile (.getAbsoluteFile file))
        _ (.mkdirs parent)
        ds (jdbc/get-datasource {:dbtype "sqlite" :dbname (.getPath file)})
        status (migratus/migrate {:store :database :migration-dir "migrations" :db {:datasource ds}})]
    (when status (throw (ex-info "数据库迁移未完成" {:status status})))
    {:datasource ds :lock (Object.) :path (.getAbsolutePath file)}))

(defmethod ig/init-key :aspen-to-pid.store/database
  [_ {:keys [path]}]
  (open-database! (or (System/getenv "ASPEN_P0_DB_PATH") path)))

(defn- now
  "返回 UTC 时间字符串。"
  []
  (str (java.time.Instant/now)))

(defn- fail!
  "抛出可由 HTTP 层映射的业务错误。"
  [code message]
  (throw (ex-info message {:error/code code})))

(defn- sha256-bytes [bytes]
  (let [digest (.digest (java.security.MessageDigest/getInstance "SHA-256") bytes)]
    (apply str (map (fn [byte] (format "%02x" (bit-and 0xff byte))) digest))))

(defn- persist-reimport-evidence!
  "须在新图纸版本的同一数据库事务中调用；不单独提交。"
  [tx id version base-version model-id source selection audit excluded time]
  (when-not (and (string? id) (re-matches #"[A-Za-z0-9-]{1,80}" id)
                 (integer? version) (integer? base-version) (pos? base-version) (= version (inc base-version))
                 (string? model-id) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" model-id)
                 (= (class source) (class (byte-array 0))) (<= 1 (alength ^bytes source) (* 2 1024 1024))
                 (vector? selection) (<= 1 (count selection) 20000) (every? string? selection)
                 (= (count selection) (count (set selection)))
                 (or (nil? excluded) (and (vector? excluded) (<= (count excluded) 20000) (every? map? excluded)))
                 (map? audit) (vector? (:changes audit)) (= (count selection) (:selected_count audit))
                 (= (count selection) (count (:changes audit))) (every? map? (:changes audit))
                 (= (set selection) (set (map :key (:changes audit))))
                 (string? time) (try (java.time.Instant/parse time) true (catch Exception _ false)))
    (fail! :invalid "重导入证据格式无效"))
  (let [source-copy (aclone ^bytes source) sha (sha256-bytes source-copy)]
    (when-not (= sha (:source_sha256 audit)) (fail! :invalid "源文件摘要与审计候选不一致"))
    (repo/insert-reimport-evidence!
     tx {:drawing_id id :version version :base_version base-version :model_id model-id
         :source_sha256 sha :source_bytes source-copy :selection_json (json/write-str selection)
         :changes_json (json/write-str (:changes audit))
         :excluded_json (when (some? excluded) (json/write-str excluded)) :created_at time})))

(defn get-reimport-evidence
  "读取已保存版本的重导入证据，并重新核对原始文件摘要。"
  [{:keys [datasource]} id version]
  (let [row (repo/find-reimport-evidence datasource {:drawing_id id :version version})]
    (when-not row (fail! :not-found "该版本没有重导入证据"))
    (let [source (:source_bytes row)]
      (when-not (and (= (class source) (class (byte-array 0)))
                     (= (:source_sha256 row) (sha256-bytes source)))
        (fail! :invalid "已保存源文件的摘要不一致"))
      {:drawing_id id :version (:version row) :base_version (:base_version row) :model_id (:model_id row)
       :source_sha256 (:source_sha256 row) :source_size_bytes (alength ^bytes source)
       :source_bytes (aclone ^bytes source) :selection (json/read-str (:selection_json row))
       :changes (json/read-str (:changes_json row))
       :exclusions (when (some? (:excluded_json row)) (json/read-str (:excluded_json row))) :created_at (:created_at row)})))

(defn unsupported-model-version?
  "拒绝把未来版本当成已理解的旧图纸。"
  [snapshot]
  (let [models (cons (get snapshot "case") (map #(get-in % ["snapshot" "case"]) (get-in snapshot ["drawing_book" "sheets"])))]
    (boolean (some (fn [model] (and (map? model)
                                    (not (contains? #{"0.1.0" "0.2.0" "0.3.0"} (get model "schema_version")))))
                   models))))

(defn branch-snapshot?
  "识别根模型及所有图页中的支路模型，供版本兼容门禁使用。"
  [snapshot]
  (let [models (cons (get snapshot "case") (map #(get-in % ["snapshot" "case"]) (get-in snapshot ["drawing_book" "sheets"])))]
    (boolean (some (fn [model] (and (map? model)
                                    (or (not (contains? #{"0.1.0" "0.2.0"} (get model "schema_version")))
                                        (contains? model "junctions")
                                        (some (fn [stream]
                                                (some (fn [side] (contains? (get stream side {}) "junction_id")) ["from" "to"]))
                                              (get model "streams"))))) models))))

(defn- validate!
  "禁止保存不符合当前契约的快照。"
  [kind snapshot]
  (when-let [error (contract/validate-snapshot kind snapshot)]
    (fail! :invalid error)))

(defn- draft-page-models [draft]
  (when draft
    (into {} (map (fn [page] [(get-in page ["sheet" "id"]) (get page "model_id")]) (get draft "pages")))))

(defn- version-data
  "将数据库版本行转换为 API 返回值。"
  [asset row]
  (when row
    {:id (:id asset) :kind (:kind asset) :name (:name asset)
     :head_version (:head_version asset) :version (:version row)
     :parent_version (:parent_version row) :restored_from (:restored_from row)
     :message (:message row) :created_at (:created_at row)
     :snapshot (json/read-str (:snapshot_json row))}))

(defn list-assets
  "列出指定类型的资源及当前版本。"
  [{:keys [datasource]} kind]
  (repo/list-assets datasource {:kind kind}))

(defn list-versions
  "按新到旧顺序列出资源版本。"
  [{:keys [datasource]} kind id]
  (let [asset (repo/find-asset datasource {:kind kind :id id})]
    (when-not asset (fail! :not-found "资源不存在"))
    (repo/list-versions datasource {:kind kind :id id})))

(defn get-version
  "读取指定版本；version 为 nil 时读取最新版本。"
  [{:keys [datasource]} kind id version]
  (let [asset (repo/find-asset datasource {:kind kind :id id})]
    (when-not asset (fail! :not-found "资源不存在"))
    (let [row (repo/find-version datasource {:kind kind :id id :version (or version (:head_version asset))})]
      (when-not row (fail! :not-found "版本不存在"))
      (let [saved (version-data asset row)
            shared (when (= kind "drawing")
                     (repo/find-shared-model-revision datasource {:drawing_id id :version (:version saved)}))]
        (if shared
          (let [draft (json/read-str (:draft_json shared))]
            (when-not (= (:snapshot saved) (shared-model/restore-snapshot draft))
              (fail! :invalid "共享模型与图纸版本不一致"))
            (assoc saved :shared_model {:source_plan_id (:source_plan_id shared)
                                        :page_models (draft-page-models draft)}))
          saved)))))

(defn- branch-page-case! [snapshot page-id]
  (when-not (and (string? page-id) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" page-id))
    (fail! :invalid "图页标识无效"))
  (let [book (get snapshot "drawing_book")
        page (if book (first (filter (fn [sheet] (= page-id (get sheet "id"))) (get book "sheets")))
                 (when (= page-id "legacy") {"snapshot" snapshot}))]
    (when-not page (fail! :not-found "该版本没有指定图页"))
    (get-in page ["snapshot" "case"])))

(defn- sha256-text [value]
  (sha256-bytes (.getBytes ^String value java.nio.charset.StandardCharsets/UTF_8)))

(defn get-branch-preview-record
  "读取冻结草稿并重新核对摘要和当前规则重放；不会修改图纸。"
  [{:keys [datasource] :as db} drawing-id record-id]
  (let [row (repo/find-branch-preview-record datasource {:id record-id})]
    (when-not (and row (= drawing-id (:drawing_id row))) (fail! :not-found "支路草稿不存在"))
    (when-not (and (= (:events_sha256 row) (sha256-text (:events_json row)))
                   (= (:candidate_sha256 row) (sha256-text (:candidate_json row))))
      (fail! :invalid "支路草稿摘要不一致，不能使用"))
    (let [saved (get-version db "drawing" drawing-id (:base_version row))
          base (branch-page-case! (:snapshot saved) (:page_id row))
          events (try (json/read-str (:events_json row)) (catch Exception _ (fail! :invalid "支路草稿事件损坏")))
          candidate (try (json/read-str (:candidate_json row)) (catch Exception _ (fail! :invalid "支路草稿候选损坏")))
          replay (try (branch-draft/replay base events) (catch Exception _ nil))
          compatible? (or (= branch-draft/replay-version (:replay_version row))
                          (and (= branch-draft/replay-version "1.24.0") (contains? #{"1.0.0" "1.1.0" "1.2.0" "1.3.0" "1.4.0" "1.5.0" "1.6.0" "1.7.0" "1.8.0" "1.9.0" "1.10.0" "1.11.0" "1.12.0" "1.13.0" "1.14.0" "1.15.0" "1.16.0" "1.17.0" "1.18.0" "1.19.0" "1.20.0" "1.21.0" "1.22.0" "1.23.0"} (:replay_version row))))
          verified? (and compatible? replay (= candidate (:candidate replay)))]
      {:id (:id row) :drawing_id drawing-id :base_version (:base_version row) :page_id (:page_id row)
       :name (:name row) :created_at (:created_at row) :events_sha256 (:events_sha256 row)
       :candidate_sha256 (:candidate_sha256 row) :replay_version (:replay_version row)
       :events events :candidate candidate :replay_verified (boolean verified?)
       :junction_positions (when verified? (:junction_positions replay))
       :unit_positions (when verified? (:unit_positions replay))
       :route_overrides (when verified? (:route_overrides replay))
       :label_overrides (when verified? (:label_overrides replay))
       :reserved_junctions (when verified? (:reserved_junctions replay))
       :reserved_streams (when verified? (:reserved_streams replay))
       :reserved_units (when verified? (:reserved_units replay))
       :reserved_unit_ports (when verified? (:reserved_unit_ports replay))
       :current_replay_version branch-draft/replay-version
       :reserved_ports (when verified? (:reserved_ports replay))
       :changes (when verified? (:changes replay)) :stale (not= (:head_version saved) (:base_version row))
       :note (if verified? "支路草稿已按当前规则重放；未修改正式图纸，仍须工程审核。"
                 "历史草稿保留原候选，但当前规则重放不一致；仅可查看，不能继续编辑。")})))

(defn list-branch-preview-records
  "列出指定图纸的只读支路草稿记录，标识基准版本是否已过期。"
  [{:keys [datasource]} drawing-id]
  (let [asset (repo/find-asset datasource {:kind "drawing" :id drawing-id})]
    (when-not asset (fail! :not-found "资源不存在"))
    (mapv (fn [row] (assoc row :stale (not= (:head_version asset) (:base_version row))))
          (repo/list-branch-preview-records datasource {:drawing_id drawing-id}))))

(defn replay-branch-preview
  "按原图页重放草稿事件，不写入数据；过期基准不能继续编辑。"
  [db drawing-id version page-id events]
  (let [saved (get-version db "drawing" drawing-id version)]
    (when-not (= version (:head_version saved)) (fail! :conflict "图纸版本已变化，不能继续编辑草稿"))
    (when-let [problem (contract/validate-branch-preview-snapshot (:snapshot saved)
                                                               #(true? (:candidate_contract_ok (branch-topology/check-complete-candidate %)))
                                                               branch-layout-check/check)]
      (fail! :invalid (str "保存版本不符合当前数据契约：" problem)))
    (let [result (branch-draft/replay (branch-page-case! (:snapshot saved) page-id) events)
          serialized (json/write-str result)]
      (when (> (alength (.getBytes ^String serialized java.nio.charset.StandardCharsets/UTF_8))
               (- limits/max-json-request-bytes 16384))
        (fail! :too-large "支路草稿过大，请拆分操作后重试"))
      (when-not (= version (:head_version (get-version db "drawing" drawing-id version)))
        (fail! :conflict "重放期间图纸版本已变化，结果未应用"))
      result)))

(defn- matching-branch-record? [row drawing-id version page-id name events]
  (and row (= drawing-id (:drawing_id row)) (= version (:base_version row)) (= page-id (:page_id row))
       (= name (:name row)) (= (:events_sha256 row) (sha256-text (:events_json row)))
       (= (:candidate_sha256 row) (sha256-text (:candidate_json row)))
       (try (= events (json/read-str (:events_json row))) (catch Exception _ false))))

(defn create-branch-preview-record!
  "从已保存基准重放并原子追加草稿；相同客户端 ID 和内容允许重试。"
  [{:keys [datasource lock] :as db} drawing-id version page-id record-id name events]
  (when-not (and (integer? version) (pos? version)
                 (string? record-id) (re-matches #"[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}" record-id)
                 (string? name) (not (str/blank? name)) (<= (count name) 100))
    (fail! :invalid "支路草稿标识、名称或基准版本无效"))
  (if-let [existing (repo/find-branch-preview-record datasource {:id record-id})]
    (if (matching-branch-record? existing drawing-id version page-id name events)
      (get-branch-preview-record db drawing-id record-id)
      (fail! :conflict "草稿标识已用于不同内容，不能覆盖"))
    (let [saved (get-version db "drawing" drawing-id version)
          _ (when-let [problem (contract/validate-branch-preview-snapshot (:snapshot saved)
                                                               #(true? (:candidate_contract_ok (branch-topology/check-complete-candidate %)))
                                                               branch-layout-check/check)]
              (fail! :invalid (str "保存版本不符合当前数据契约：" problem)))
          base (branch-page-case! (:snapshot saved) page-id)
          replay (branch-draft/replay base events)
          events-json (json/write-str events) candidate-json (json/write-str (:candidate replay))
          response-json (json/write-str replay)
          time (now)]
      (when (> (alength (.getBytes ^String response-json java.nio.charset.StandardCharsets/UTF_8))
               (- limits/max-json-request-bytes 16384))
        (fail! :too-large "支路草稿过大，请拆分操作后重试"))
      (locking lock
        (jdbc/with-transaction [tx datasource]
          (repo/insert-branch-preview-record! tx {:id record-id :drawing_id drawing-id :base_version version :page_id page-id
                                                  :name name :events_json events-json :events_sha256 (sha256-text events-json)
                                                  :candidate_json candidate-json :candidate_sha256 (sha256-text candidate-json)
                                                  :replay_version branch-draft/replay-version :created_at time})
          (let [row (repo/find-branch-preview-record tx {:id record-id})]
            (when-not row (fail! :conflict "图纸版本已变化，请重新创建支路预览"))
            (when-not (matching-branch-record? row drawing-id version page-id name events)
              (fail! :conflict "草稿标识已用于不同内容，不能覆盖")))))
      (get-branch-preview-record db drawing-id record-id))))

(defn get-branch-preview-impact
  "仅按基准版本的显式分组列出草稿可能影响的图页，不修改任何记录。"
  [db drawing-id record-id]
  (let [record (get-branch-preview-record db drawing-id record-id)]
    (when-not (:replay_verified record) (fail! :invalid "草稿无法按当前规则重放，不能计算影响"))
    (let [saved (get-version db "drawing" drawing-id (:base_version record))
          report (branch-impact/report (:snapshot saved) (get-in saved [:shared_model :page_models])
                                       (:page_id record) (:candidate record) (:changes record))]
      (assoc report :drawing_id drawing-id :draft_id record-id :base_version (:base_version record)
                    :drawing_overrides {:page_id (:page_id record)
                                        :unit_positions (mapv (fn [[id position]] {:id id :position position})
                                                             (sort-by key (:unit_positions record)))
                                        :junction_positions (mapv (fn [[id position]] {:id id :position position})
                                                                  (sort-by key (:junction_positions record)))
                                        :routes (mapv (fn [[id vertices]] {:stream_id id :vertices vertices})
                                                      (sort-by key (:route_overrides record)))
                                        :labels (mapv (fn [[id position]] {:stream_id id :position position})
                                                      (sort-by key (:label_overrides record)))}
                    :stale (not= (:base_version record)
                                 (:head_version (get-version db "drawing" drawing-id (:base_version record))))))))

(declare branch-preview-stream-history)

(defn- branch-application-report
  "重放草稿并构造只读模拟报告；临时快照仅供服务端选择图页。"
  [db drawing-id record-id]
  (let [record (get-branch-preview-record db drawing-id record-id)]
    (when-not (:replay_verified record) (fail! :invalid "草稿无法按当前规则重放，不能模拟应用"))
    (let [saved (get-version db "drawing" drawing-id (:base_version record))
          result (branch-apply-preview/preview (:snapshot saved) (get-in saved [:shared_model :page_models])
                                               (:page_id record) (:candidate record) record)
          history (branch-preview-stream-history db drawing-id record-id)
          counts {:unit_conflict_count (count (:unit_matches history))
                  :unit_port_conflict_count (count (:unit_port_matches history))
                  :stream_conflict_count (count (:matches history))
                  :junction_conflict_count (count (:junction_matches history))
                  :port_conflict_count (count (:junction_port_matches history))}
          complete? (and (:stream_history_checked history) (:junction_history_checked history) (:unit_history_checked history))
          precheck (assoc counts :complete complete? :scope (:scope history)
                          :checked_unit_count (count (:checked_unit_ids history))
                          :checked_unit_port_count (count (:checked_unit_ports history))
                          :checked_stream_count (count (:checked_stream_ids history))
                          :checked_junction_count (count (:checked_junction_ids history))
                          :checked_port_count (count (:checked_junction_ports history))
                          :status (cond (some pos? (vals counts)) "conflict"
                                        (not complete?) "incomplete"
                                        :else "clear"))
          stale? (not= (:base_version record)
                       (:head_version (get-version db "drawing" drawing-id (:base_version record))))]
      (-> result
          (assoc :drawing_id drawing-id :draft_id record-id :base_version (:base_version record) :stale stale?
                 :history_precheck precheck
                 :draft_trace {:page_id (:page_id record) :events_sha256 (:events_sha256 record)
                               :candidate_sha256 (:candidate_sha256 record)
                               :saved_replay_version (:replay_version record)
                               :current_replay_version (:current_replay_version record)
                               :event_count (count (:events record)) :active_change_count (count (:changes record))}
                 :note "仅为内存模拟，不创建版本；模型版本变化也会使已决定候选待复核。其他图纸及外部历史、完整 0.3 图纸契约、CAD 和工程语义均未验证。")))))

(defn get-branch-application-preview
  "只返回模拟摘要，不写入正式版本。"
  [db drawing-id record-id]
  (dissoc (branch-application-report db drawing-id record-id) :snapshot))

(defn get-branch-application-page-preview
  "只返回受影响图页的内存候选，不允许借此保存图纸。"
  [db drawing-id record-id page-id]
  (when-not (and (string? page-id) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" page-id))
    (fail! :invalid "图页标识无效"))
  (let [report (branch-application-report db drawing-id record-id)
        _ (when-not (:available report) (fail! :invalid "跨页模拟被阻断，不能预览图页"))
        page (first (filter #(= page-id (:sheet_id %)) (:affected_pages report)))
        snapshot (:snapshot report)
        book (get snapshot "drawing_book")
        sheet (if book (first (filter #(= page-id (get % "id")) (get book "sheets")))
                  (when (= "legacy" page-id) {"id" "legacy" "kind" "pfd" "title" "旧版单图" "snapshot" snapshot}))]
    (when-not (and page sheet) (fail! :not-found "图页不在本次模拟影响范围内"))
    (when-not (contains? #{"pfd" "pid"} (get sheet "kind")) (fail! :invalid "不支持此图页类型"))
    {:drawing_id drawing-id :draft_id record-id :base_version (:base_version report) :stale (:stale report)
     :sheet_id page-id :title (get sheet "title") :kind (get sheet "kind") :snapshot (get sheet "snapshot")
     :draft_trace (:draft_trace report) :history_precheck (:history_precheck report)
     :note (if (= "pid" (get sheet "kind"))
             "只读 P&ID 候选示意，阀门和仪表仅标明关联物流，不绘制未明确的接管或控制线；不构成工程审核。"
             "只读内存候选，图页可能仍有布局问题；不构成工艺审核或正式图纸。")}))

(defn- input-source-binding! [db id version page-id]
  (when-not (and (string? page-id) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" page-id)
                 (integer? version) (pos? version))
    (fail! :invalid "图页或版本无效"))
  (let [snapshot (:snapshot (get-version db "drawing" id version))
        book (get snapshot "drawing_book")
        page (if book (first (filter #(= page-id (get % "id")) (get book "sheets")))
                 (when (= page-id "legacy") {"snapshot" snapshot}))]
    (when-not page (fail! :not-found "该版本中没有此图页"))
    (or (get-in page ["snapshot" "input_source"]) (fail! :invalid "该版本图页未登记输入文件摘要"))))

(defn- valid-source-format? [format model]
  (case format
    "contract-json" (contract/valid-case? model)
    "flowsheet-json" (and (map? model) (= "aspen-flowsheet-export/v1" (get model "format")))
    "legacy-t101-json" (and (map? model) (string? (get model "model"))
                             (boolean (re-find #"(?i)RADFRAC\s*/\s*continuous" (get model "model")))
                             (= "ASPEN_RUN_COMPLETED" (get model "status")))
    false))

(defn- verified-input-row! [binding row]
  (let [bytes (:source_bytes row)]
    (when-not (and row (= (class bytes) (class (byte-array 0)))
                   (= (get binding "sha256") (:source_sha256 row) (sha256-bytes bytes))
                   (= (get binding "format") (:source_format row))
                   (= (get binding "size_bytes") (alength ^bytes bytes)))
      (fail! :invalid "已归档输入文件与版本登记不一致"))
    (assoc row :source_bytes (aclone ^bytes bytes) :source_size_bytes (alength ^bytes bytes))))

(defn get-input-source-evidence
  "读取指定版本图页的首次输入证据，并重新验证摘要与版本绑定。"
  [{:keys [datasource] :as db} id version page-id]
  (let [binding (input-source-binding! db id version page-id)
        row (repo/find-input-source-evidence datasource {:drawing_id id :version version :page_id page-id})]
    (when-not row (fail! :not-found "该版本图页尚未归档输入文件"))
    (verified-input-row! binding row)))

(defn archive-input-source!
  "只追加版本图页的首次输入证据；相同文件可重复提交，不覆盖已有证据。"
  [{:keys [datasource lock] :as db} id version page-id source]
  (let [binding (input-source-binding! db id version page-id)
        parsed (reimport-source/parse-json-source source)
        bytes (:bytes parsed)]
    (when-not (and (= (get binding "sha256") (:sha256 parsed))
                   (= (get binding "size_bytes") (:size parsed))
                   (valid-source-format? (get binding "format") (:model parsed)))
      (fail! :invalid "文件摘要、字节数或格式与该版本图页登记不一致"))
    (locking lock
      (jdbc/with-transaction [tx datasource]
        (repo/insert-input-source-evidence! tx {:drawing_id id :version version :page_id page-id
                                               :source_sha256 (:sha256 parsed) :source_format (get binding "format")
                                               :source_bytes bytes :created_at (now)})
        (let [row (verified-input-row! binding (repo/find-input-source-evidence
                                                  tx {:drawing_id id :version version :page_id page-id}))]
          (when-not (java.util.Arrays/equals ^bytes bytes ^bytes (:source_bytes row))
            (fail! :conflict "该版本图页已有不同的输入文件证据"))
          (dissoc row :source_bytes))))))

(defn- t101-overlay-version-case! [db id version page-id]
  (when-not (and (string? page-id) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" page-id)
                 (integer? version) (pos? version))
    (fail! :invalid "图页或版本无效"))
  (let [snapshot (:snapshot (get-version db "drawing" id version))
        book (get snapshot "drawing_book")
        page (if book (first (filter #(= page-id (get % "id")) (get book "sheets")))
                 (when (= page-id "legacy") {"snapshot" snapshot}))]
    (when-not page (fail! :not-found "该版本中没有此图页"))
    (or (get-in page ["snapshot" "case"]) (fail! :invalid "该版本图页没有工艺模型"))))

(defn- verified-t101-overlay! [model digest row]
  (let [bytes (:source_bytes row)]
    (when-not (and row (= (class bytes) (class (byte-array 0))) (= digest (:source_sha256 row)))
      (fail! :not-found "该图纸尚未归档此映射文件"))
    (let [parsed (reimport-source/parse-json-source bytes)]
      (when-not (and (= digest (:sha256 parsed))
                     (t101-overlay-evidence/matches-version? model (:model parsed) digest false))
        (fail! :invalid "映射文件与该版本登记的来源或工况不一致"))
      (assoc row :source_bytes (aclone ^bytes bytes) :source_size_bytes (alength ^bytes bytes)))))

(defn get-t101-overlay-evidence
  "读取图页版本关联的映射字节，重新核对摘要及数据。"
  [{:keys [datasource] :as db} id version page-id digest]
  (when-not (and (string? digest) (re-matches #"[a-f0-9]{64}" digest))
    (fail! :invalid "映射摘要无效"))
  (let [model (t101-overlay-version-case! db id version page-id)
        row (repo/find-t101-overlay-evidence datasource {:drawing_id id :source_sha256 digest})]
    (verified-t101-overlay! model digest row)))

(defn archive-t101-overlay!
  "只追加图纸的映射源文件，要求版本已声明同一摘要和一致工况。"
  [{:keys [datasource lock] :as db} id version page-id digest source]
  (when-not (and (string? digest) (re-matches #"[a-f0-9]{64}" digest))
    (fail! :invalid "映射摘要无效"))
  (let [model (t101-overlay-version-case! db id version page-id)
        parsed (reimport-source/parse-json-source source) bytes (:bytes parsed)]
    (when-not (and (= digest (:sha256 parsed))
                   (t101-overlay-evidence/matches-version? model (:model parsed) digest))
      (fail! :invalid "映射文件与该版本登记的来源或工况不一致"))
    (locking lock
      (jdbc/with-transaction [tx datasource]
        (repo/insert-t101-overlay-evidence! tx {:drawing_id id :source_sha256 digest :source_bytes bytes :created_at (now)})
        (let [row (verified-t101-overlay! model digest (repo/find-t101-overlay-evidence tx {:drawing_id id :source_sha256 digest}))]
          (when-not (java.util.Arrays/equals ^bytes bytes ^bytes (:source_bytes row))
            (fail! :conflict "已有不同的映射文件证据"))
          (dissoc row :source_bytes))))))

(defn- snapshot-input-sources [snapshot]
  (if-let [book (get snapshot "drawing_book")]
    (into {} (keep (fn [sheet]
                     (when-let [source (get-in sheet ["snapshot" "input_source"])]
                       [(get sheet "id") source])) (get book "sheets")))
    (if-let [source (get snapshot "input_source")] {"legacy" source} {})))

(defn- inherit-input-sources! [tx id version source-version snapshot time]
  (when source-version
    (let [source-row (repo/find-version tx {:kind "drawing" :id id :version source-version})
          previous-snapshot (json/read-str (:snapshot_json source-row))
          previous (snapshot-input-sources previous-snapshot)]
      (doseq [[page-id binding] (snapshot-input-sources snapshot)
              :let [source-page-id (if (and (= page-id "sheet-1") (nil? (get previous-snapshot "drawing_book"))
                                            (some? (get snapshot "drawing_book"))) "legacy" page-id)
                    old-binding (get previous source-page-id)]
              :when (and old-binding (= (select-keys binding ["sha256" "format" "size_bytes"])
                                        (select-keys old-binding ["sha256" "format" "size_bytes"])))]
        (when-let [row (repo/find-input-source-evidence tx {:drawing_id id :version source-version :page_id source-page-id})]
          (let [verified (verified-input-row! old-binding row)]
            (when-not (= 1 (repo/insert-input-source-evidence!
                            tx {:drawing_id id :version version :page_id page-id
                                :source_sha256 (:source_sha256 verified) :source_format (:source_format verified)
                                :source_bytes (:source_bytes verified) :created_at time}))
              (fail! :invalid "无法继承输入文件证据"))))))))

(defn- insert-initial-input-sources! [tx id snapshot initial-source time]
  (when initial-source
    (let [{:keys [pages bytes]} initial-source
          bindings (snapshot-input-sources snapshot)
          parsed (reimport-source/parse-json-source bytes)]
      (when-not (and (vector? pages) (seq pages) (= (count pages) (count (set pages)))
                     (every? #(and (string? %) (contains? bindings %)) pages))
        (fail! :invalid "原文件归档图页无效"))
      (doseq [page pages]
        (let [binding (get bindings page)]
          (when-not (and (= (get binding "sha256") (:sha256 parsed))
                         (= (get binding "size_bytes") (:size parsed))
                         (valid-source-format? (get binding "format") (:model parsed)))
            (fail! :invalid "原文件与首次版本图页登记不一致"))
          (when-not (= 1 (repo/insert-input-source-evidence!
                          tx {:drawing_id id :version 1 :page_id page :source_sha256 (:sha256 parsed)
                              :source_format (get binding "format") :source_bytes (:bytes parsed) :created_at time}))
            (fail! :invalid "无法保存首次输入文件证据")))))))

(defn- insert-revision!
  "在事务中写入版本以及同一快照生成的依据与差异。"
  [tx {:keys [id kind version parent-version restored-from message snapshot time editor reason shared-draft]}]
  (let [previous (when parent-version (repo/find-version tx {:kind kind :id id :version parent-version}))
        before (when previous (json/read-str (:snapshot_json previous)))
        serialized (json/write-str snapshot)]
    (when-not (limits/snapshot-fits? serialized)
      (fail! :too-large "生成的图纸或图例版本过大，无法通过普通接口再次保存；请拆分后重试"))
    (repo/insert-version! tx {:id id :kind kind :version version :parent_version parent-version
                              :restored_from restored-from :message message
                              :snapshot_json serialized :created_at time})
    (when (= kind "drawing")
      (repo/insert-drawing-evidence! tx {:drawing_id id :version version :created_at time
                                         :evidence_json (json/write-str (edit-audit/attach (evidence/build before snapshot editor (or reason message) (draft-page-models shared-draft) (library/catalog tx))
                                                                                id parent-version before snapshot))})
      (inherit-input-sources! tx id version (or restored-from parent-version) snapshot time))))

(defn get-drawing-evidence
  "读取保存时冻结的报告；旧版本可按当前规则重建并明确标识。"
  [{:keys [datasource] :as db} id version]
  (let [saved (get-version db "drawing" id version)
        row (repo/find-drawing-evidence datasource {:drawing_id id :version version})
        page-models (get-in saved [:shared_model :page_models])
        current (evidence/build nil (:snapshot saved) nil nil page-models (library/catalog datasource))
        historical (if row
                     {:drawing_id id :version version :created_at (:created_at row) :reconstructed false
                      :evidence (json/read-str (:evidence_json row))}
                     (let [parent (:parent_version saved)
                           before (when parent (:snapshot (get-version db "drawing" id parent)))]
                       {:drawing_id id :version version :created_at nil :reconstructed true
                        :evidence (evidence/build before (:snapshot saved) nil (:message saved) page-models)}))]
    (assoc historical :current_report_version (:report_version current) :current_gate (:gate current)
                      :current_sheet_digest (evidence/sha256 (mapv :sheet_review (:pages current)))
                      :current_rule_digest (evidence/sha256 (mapv (fn [page] [(mapv (juxt :id :revision :status) (:knowledge_usage page)) (:sheet_review page)]) (:pages current)))
                      :session_basis (sessions/version-basis datasource id version)
                      :current_issues (:issues current)
                      :current_page_issues (mapv #(select-keys % [:sheet_id :title :issues]) (:pages current)))))

(defn create-asset!
  "创建首版；显式确认的导入分组可与快照一起原子保存。"
  ([db kind id name snapshot message] (create-asset! db kind id name snapshot message nil nil))
  ([db kind id name snapshot message editor] (create-asset! db kind id name snapshot message editor nil))
  ([db kind id name snapshot message editor assignments]
   (create-asset! db kind id name snapshot message editor assignments nil))
  ([db kind id name snapshot message editor assignments initial-source]
   (create-asset! db kind id name snapshot message editor assignments initial-source false))
  ([db kind id name snapshot message editor assignments initial-source allow-branch?]
   (create-asset! db kind id name snapshot message editor assignments initial-source allow-branch? nil))
  ([{:keys [datasource lock] :as db} kind id name snapshot message editor assignments initial-source allow-branch? session-id]
   (when (and (= "drawing" kind) allow-branch? (branch-snapshot? snapshot)
              (some #(some? (get % "pid"))
                    (cons snapshot (map #(get % "snapshot") (get-in snapshot ["drawing_book" "sheets"])))) )
     (fail! :invalid "支路图册中的 P&ID 依赖原图纸版本历史，暂不能导入为新图纸"))
   (if (and (= "drawing" kind) allow-branch?)
     (when-let [problem (contract/validate-branch-preview-snapshot
                         snapshot #(true? (:candidate_contract_ok (branch-topology/check-complete-candidate %)))
                         branch-layout-check/check)]
       (fail! :invalid problem))
     (validate! kind snapshot))
   (when (and initial-source (not= kind "drawing")) (fail! :invalid "输入文件只能附加到图纸"))
   (when-not (and (string? name) (<= 1 (count name) 100)) (fail! :invalid "资源名称无效"))
   (when (and (some? assignments) (not= kind "drawing")) (fail! :invalid "分组只能用于图纸"))
   (let [draft (when (some? assignments) (shared-model/build-draft snapshot assignments))
         plan-id (when draft (str (java.util.UUID/randomUUID)))]
     (when (and draft (not= snapshot (shared-model/restore-snapshot draft)))
       (fail! :invalid "导入分组无法无损还原图册"))
     (locking lock
       (jdbc/with-transaction [tx datasource]
         (when (repo/find-asset tx {:kind kind :id id}) (fail! :conflict "资源已存在"))
         (let [time (now)]
           (repo/create-asset! tx {:kind kind :id id :name name :created_at time})
           (when (= kind "drawing") (sessions/bind-drawing! tx id name session-id time))
           (when draft
             (when-not (= 1 (repo/insert-model-migration-plan!
                             tx {:id plan-id :drawing_id id :base_version 1
                                 :assignments_json (json/write-str assignments) :created_at time}))
               (fail! :invalid "无法保存导入分组")))
           (insert-revision! tx {:id id :kind kind :version 1 :parent-version nil
                                 :restored-from nil :message message :snapshot snapshot :time time :editor editor :shared-draft draft})
           (insert-initial-input-sources! tx id snapshot initial-source time)
           (when draft
             (repo/insert-shared-model-revision! tx {:drawing_id id :version 1 :source_plan_id plan-id
                                                     :draft_json (json/write-str draft) :created_at time})))))
     (get-version db kind id 1))))

(defn retry-initial-source-save
  "仅当首次提交的所有已保存内容一致时，将相同客户端标识的重试视为成功。"
  [{:keys [datasource] :as db} id name snapshot message editor assignments {:keys [pages bytes]}]
  (let [saved (get-version db "drawing" id 1)
        evidence (get-drawing-evidence db id 1)
        actual-pages (set (map :page_id (repo/list-input-source-pages datasource {:drawing_id id :version 1})))
        normalized-editor (when-not (str/blank? (or editor "")) editor)]
    (when-not (and (= name (:name saved)) (= snapshot (:snapshot saved)) (= message (:message saved))
                   (= normalized-editor (get-in evidence [:evidence "editor"]))
                   (= assignments (get-in saved [:shared_model :page_models]))
                   (vector? pages) (= (count pages) (count (set pages))) (= (set pages) actual-pages)
                   (every? (fn [page] (java.util.Arrays/equals ^bytes bytes
                                          ^bytes (:source_bytes (get-input-source-evidence db id 1 page)))) pages))
      (fail! :conflict "首次保存标识已使用，但提交内容不同；请先核对图纸列表"))
    saved))

(defn- advance!
  "根据预期版本原子前进，失败时保留全部既有版本。"
  [tx kind id expected time]
  (let [affected (repo/advance-asset! tx {:kind kind :id id :expected_version expected :updated_at time})]
    (when-not (= 1 affected)
      (if (repo/find-asset tx {:kind kind :id id})
        (fail! :conflict "服务器版本已变化，请先重新加载")
        (fail! :not-found "资源不存在")))))

(defn- journal-transition-error [before after expected]
  (let [old (get before "edit_journal" []) new (get after "edit_journal" [])
        marker (first new) change (first (get marker "changes"))
        checkpoint? (and (seq old) (= ":journal/checkpoint" (get marker "event"))
                         (= 1 (count (get marker "changes")))
                         (= ["history" "previous_version"] (get change "path"))
                         (false? (get change "before_present")) (true? (get change "after_present"))
                         (= (str expected) (get change "after_json")))]
    (when-not (or (and (<= (count old) (count new)) (= old (subvec new 0 (count old)))) checkpoint?)
      "不能通过普通保存删除或篡改既有修改记录；请先保存后分段")))

(defn- pid-routes-lost? [before after]
  (and (map? (get before "pid_routes")) (not (map? (get after "pid_routes")))))

(defn- drawing-transition-error*
  "按各独立图页保护 P&ID 审核记录；只有专用支路事务可变更支路。"
  [before after expected allow-branch?]
  (let [old-book (get before "drawing_book") new-book (get after "drawing_book")]
    (cond
      (and (branch-snapshot? before) (not allow-branch?)) "支路版本只能通过支持连接点的专用编辑路径修改，普通保存已拒绝"
      (and old-book (nil? new-book)) "不能通过普通保存移除已有图册"
      (and (nil? old-book) (pid-routes-lost? before (if new-book
                    (get (first (filter #(= "sheet-1" (get % "id")) (get new-book "sheets"))) "snapshot") after)))
      "不能通过旧客户端移除已保存的 P&ID 独立路线"
      (and (nil? old-book) new-book (not-any? #(= "sheet-1" (get % "id")) (get new-book "sheets")))
      "旧单页转图册时须保留 sheet-1 的历史身份；请恢复或另存为新图纸"
      (and old-book new-book)
      (let [old-sheets (into {} (map (juxt #(get % "id") identity) (get old-book "sheets")))
            new-sheets (into {} (map (juxt #(get % "id") identity) (get new-book "sheets")))]
        (or (some (fn [[id old]]
                    (let [next (get new-sheets id)]
                      (cond
                        (and (nil? next) (get-in old ["snapshot" "pid"])) "含 P&ID 候选的图页不能直接删除"
                        (and next (not= (get old "kind") (get next "kind"))) "不能直接改变已有图页的图种"
                        next (or (when (pid-routes-lost? (get old "snapshot") (get next "snapshot"))
                                   "不能通过旧客户端移除已保存的 P&ID 独立路线")
                                 (journal-transition-error (get old "snapshot") (get next "snapshot") expected)
                                 (pid-contract/transition-error (get old "snapshot") (get next "snapshot") expected))
                        :else nil))) old-sheets)
            (some (fn [[id sheet]]
                    (when (and (not (contains? old-sheets id)) (get-in sheet ["snapshot" "pid"])
                               (not (and (= "pid" (get sheet "kind"))
                                         (some (fn [[source-id source]]
                                                 (let [source-pid (get-in source ["snapshot" "pid"])]
                                                   (and (contains? old-sheets source-id) source-pid
                                                        (= (get-in source ["snapshot" "case"]) (get-in sheet ["snapshot" "case"]))
                                                        (= (pid-copy/candidates-for-new-sheet source-pid expected)
                                                           (get-in sheet ["snapshot" "pid"])))))
                                               new-sheets))))
                      "新图页仅能从同工艺图页复制待审核候选，不能带入审核结论")) new-sheets)))
      :else (or (journal-transition-error before after expected) (pid-contract/transition-error before after expected)))))

(defn drawing-transition-error [before after expected]
  (drawing-transition-error* before after expected false))

(defn- shared-for-save [tx id expected snapshot]
  (when-let [row (repo/find-shared-model-revision tx {:drawing_id id :version expected})]
    (let [previous (json/read-str (:draft_json row))
          old-snapshot (json/read-str (:snapshot_json (repo/find-version tx {:kind "drawing" :id id :version expected})))
          assignments (into {} (map (fn [page] [(get-in page ["sheet" "id"]) (get page "model_id")])
                                    (get previous "pages")))
          next (shared-model/build-draft snapshot assignments)]
      (when-not (= old-snapshot (shared-model/restore-snapshot previous))
        (fail! :invalid "共享模型与源图纸不一致，不能保存"))
      (shared-model/assert-compatible-transition! previous next)
      (when-not (= snapshot (shared-model/restore-snapshot next))
        (fail! :invalid "共享模型与新图纸不一致，不能保存"))
      {:source-plan-id (:source_plan_id row) :draft next})))

(defn- assert-independent-history! [tx id before after]
  (let [page-candidates (identity-history/added-pages before after)
        candidates (identity-history/additions before after)]
    (when (or (seq page-candidates) (seq candidates))
      (when-let [conflict
                 (some (fn [version]
                         (let [row (repo/find-version tx {:kind "drawing" :id id :version (:version version)})
                               snapshot (json/read-str (:snapshot_json row))
                               page (identity-history/historical-page-match page-candidates snapshot)
                               object (identity-history/historical-match candidates snapshot)]
                           (when-let [item (or (when page (assoc page :kind "图页")) object)]
                             (assoc item :version (:version version)))))
                       (repo/list-versions tx {:kind "drawing" :id id}))]
        (fail! :invalid (str (when (:page conflict) (str "图页 " (:page conflict) " 的"))
                             (:kind conflict) " ID " (:id conflict)
                             " 曾作为 " (:historical-id conflict) " 出现在 V" (:version conflict)
                             "；不能作为新身份复用，请恢复历史版本或使用新 ID"))))))

(defn- assert-signal-history! [tx id before after]
  (let [candidates (pid-signal-history/additions before after)]
    (when (seq candidates)
      (when-let [conflict (some (fn [version]
                                 (let [row (repo/find-version tx {:kind "drawing" :id id :version (:version version)})
                                       snapshot (json/read-str (:snapshot_json row))]
                                   (when-let [match (pid-signal-history/historical-match candidates snapshot)]
                                     (assoc match :version (:version version)))))
                               (repo/list-versions tx {:kind "drawing" :id id}))]
        (if (:unsupported conflict)
          (fail! :invalid (str "图页 " (:page conflict) " 的 V" (:version conflict)
                               " 信号关系历史格式无法完整检查；请使用兼容版本核对历史"))
          (fail! :invalid (str "图页 " (:page conflict) " 的信号关系 ID " (:id conflict)
                               " 曾作为 " (:historical-id conflict) " 出现在 V" (:version conflict)
                               "；请使用新 ID 或显式恢复历史版本")))))))

(defn save-version!
  "基于预期版本保存新快照；共享模型绑定和 DXF 审核随版本原子保存。"
  ([db kind id expected snapshot message]
   (save-version! db kind id expected snapshot message nil))
  ([db kind id expected snapshot message review] (save-version! db kind id expected snapshot message review nil))
  ([{:keys [datasource lock] :as db} kind id expected snapshot message review editor]
   (validate! kind snapshot)
   (when-not (and (integer? expected) (pos? expected)) (fail! :invalid "必须提供有效的预期版本"))
   (when (and review (not= kind "drawing")) (fail! :invalid "审核记录只能属于图纸"))
   (locking lock
     (jdbc/with-transaction [tx datasource]
       (let [time (now)]
         (advance! tx kind id expected time)
         (when (= kind "drawing")
           (when-let [old-row (repo/find-version tx {:kind kind :id id :version expected})]
             (let [before (json/read-str (:snapshot_json old-row))]
               (when-let [error (drawing-transition-error before snapshot expected)]
                 (fail! :invalid error))
               (assert-signal-history! tx id before snapshot)
               (when-not (repo/find-shared-model-revision tx {:drawing_id id :version expected})
                 (assert-independent-history! tx id before snapshot)))))
         (let [shared (when (= kind "drawing") (shared-for-save tx id expected snapshot))]
           (insert-revision! tx {:id id :kind kind :version (inc expected) :parent-version expected
                                 :restored-from nil :message message :snapshot snapshot :time time :editor editor
                                 :shared-draft (:draft shared)})
           (when shared
             (repo/insert-shared-model-revision!
              tx {:drawing_id id :version (inc expected) :source_plan_id (:source-plan-id shared)
                  :draft_json (json/write-str (:draft shared)) :created_at time}))
           (when review
             (repo/insert-dxf-review! tx {:drawing_id id :version (inc expected) :base_version expected
                                         :file_sha256 (get review "file_sha256") :reviewer (get review "reviewer")
                                         :review_json (json/write-str review) :created_at time})))))
     (get-version db kind id (inc expected)))))

(defn experimental-commit-branch-draft!
  "隔离试验：把已冻结草稿变成下一版本。尚无 HTTP 入口，未开放正式支路。"
  [{:keys [datasource lock] :as db} id record-id expected]
  (when-not (and (integer? expected) (pos? expected)) (fail! :invalid "预期版本无效"))
  (let [record (get-branch-preview-record db id record-id)
        saved (get-version db "drawing" id expected)
        _ (when (or (not= expected (:base_version record)) (:stale record))
            (fail! :conflict "仅支持当前版本的实验草稿"))
        report (branch-application-report db id record-id)
        _ (when-not (and (:available report) (not (:stale report))
                         (= "clear" (get-in report [:history_precheck :status]))
                         (true? (get-in report [:history_precheck :complete])))
            (fail! :invalid "草稿影响或历史身份检查未完成"))
        snapshot (:snapshot report)
        problem (contract/validate-branch-preview-snapshot
                 snapshot #(true? (:candidate_contract_ok (branch-topology/check-complete-candidate %)))
                 branch-layout-check/check)]
    (when problem (fail! :invalid problem))
    (locking lock
      (jdbc/with-transaction [tx datasource]
        (let [before (json/read-str (:snapshot_json (repo/find-version tx {:kind "drawing" :id id :version expected})))
              time (now)]
          (advance! tx "drawing" id expected time)
          (when-not (= before (:snapshot saved)) (fail! :conflict "图纸基线不一致"))
          (when-let [error (drawing-transition-error* before snapshot expected true)] (fail! :invalid error))
          (assert-signal-history! tx id before snapshot)
          (let [shared (repo/find-shared-model-revision tx {:drawing_id id :version expected})
                previous (when shared (json/read-str (:draft_json shared)))
                bindings (when previous (draft-page-models previous))
                model-id (get bindings (:page_id record))
                next-draft (when shared (shared-model/build-draft snapshot bindings))]
            (when-not shared (assert-independent-history! tx id before snapshot))
            (when (and shared
                       (or (nil? model-id)
                           (not= before (shared-model/restore-snapshot previous))
                           (not= snapshot (shared-model/restore-snapshot next-draft))
                           (not= (dissoc (get previous "models") model-id)
                                 (dissoc (get next-draft "models") model-id))
                           (not= bindings (draft-page-models next-draft))))
              (fail! :invalid "共享模型或其他模型的版本基线不一致"))
            (insert-revision! tx {:id id :kind "drawing" :version (inc expected) :parent-version expected
                                  :restored-from nil :message (str "支路草稿 " record-id)
                                  :snapshot snapshot :time time :shared-draft next-draft})
            (when shared
              (repo/insert-shared-model-revision! tx {:drawing_id id :version (inc expected)
                                                      :source_plan_id (:source_plan_id shared)
                                                      :draft_json (json/write-str next-draft) :created_at time})))))
      (get-version db "drawing" id (inc expected)))))

(defn branch-edit-transition-error [before after expected]
  (drawing-transition-error* before after expected true))

(defn branch-geometry-basis [snapshot]
  (let [strip (fn [content] (apply dissoc content ["positions" "routes" "pid_routes" "label_offsets" "annotations" "edit_journal" "pid"]))
        book (get snapshot "drawing_book")]
    (if book
      {"book_schema" (get book "schema_version")
       "sheets" (mapv (fn [sheet] (update (select-keys sheet ["id" "kind" "snapshot"]) "snapshot" strip))
                      (get book "sheets"))}
      (strip snapshot))))

(defn- branch-geometry-compatible? [before after]
  (let [old-book (get before "drawing_book") new-book (get after "drawing_book")]
    (or (= (branch-geometry-basis before) (branch-geometry-basis after))
        (and old-book new-book
             (= (get old-book "schema_version") (get new-book "schema_version"))
             (let [old-pages (into {} (map (juxt #(get % "id") identity) (get old-book "sheets")))
                   new-pages (into {} (map (juxt #(get % "id") identity) (get new-book "sheets")))]
               (every? (fn [[id page]]
                         (let [prior (get old-pages id) basis (branch-geometry-basis (get page "snapshot"))]
                           (if prior
                             (and (= (get prior "kind") (get page "kind"))
                                  (= (branch-geometry-basis (get prior "snapshot")) basis))
                             (some #(= (branch-geometry-basis (get % "snapshot")) basis) (vals old-pages)))))
                       new-pages)))
        (let [sheets (get new-book "sheets") sheet (first sheets)
              original (branch-geometry-basis before)]
          (and (nil? old-book) (= 1 (count sheets))
               (= "sheet-1" (get sheet "id")) (= "sheet-1" (get new-book "active_id"))
               (= original (branch-geometry-basis (dissoc after "drawing_book")))
               (= original (branch-geometry-basis (get sheet "snapshot"))))))))

(defn experimental-save-branch-geometry!
  "隔离试验：只保存支路版本的图面和受控 P&ID 草稿。"
  [{:keys [datasource lock] :as db} id expected snapshot message]
  (when-not (and (integer? expected) (pos? expected) (branch-snapshot? snapshot))
    (fail! :invalid "支路图纸或预期版本无效"))
  (when-let [problem (contract/validate-branch-preview-snapshot
                      snapshot #(true? (:candidate_contract_ok (branch-topology/check-complete-candidate %)))
                      branch-layout-check/check)] (fail! :invalid problem))
  (locking lock
    (jdbc/with-transaction [tx datasource]
      (let [row (repo/find-version tx {:kind "drawing" :id id :version expected})
            _ (when-not row (fail! :not-found "图纸基线不存在"))
            before (json/read-str (:snapshot_json row)) time (now)]
        (advance! tx "drawing" id expected time)
        (when-not (and (branch-snapshot? before)
                       (or (branch-geometry-compatible? before snapshot)
                           (edit-audit/approved-branch? id expected before snapshot branch-geometry-basis)))
          (fail! :invalid "只能修改支路图纸的图面几何和 P&ID 草稿，工艺、图例和其他资料不能通过此入口修改"))
        (when-let [error (drawing-transition-error* before snapshot expected true)] (fail! :invalid error))
        (assert-signal-history! tx id before snapshot)
        (let [shared (shared-for-save tx id expected snapshot)]
          (when-not shared (assert-independent-history! tx id before snapshot))
          (insert-revision! tx {:id id :kind "drawing" :version (inc expected) :parent-version expected
                                :restored-from nil :message message :snapshot snapshot :time time :shared-draft (:draft shared)})
          (when shared
            (repo/insert-shared-model-revision! tx {:drawing_id id :version (inc expected)
                                                    :source_plan_id (:source-plan-id shared)
                                                    :draft_json (json/write-str (:draft shared)) :created_at time})))))
    (get-version db "drawing" id (inc expected))))

(defn create-model-migration-plan!
  "保存显式分组记录；仅基于最新图纸版本，重算草案且不创建图纸版本。"
  [{:keys [datasource lock] :as db} id expected assignments]
  (when-not (and (integer? expected) (pos? expected)) (fail! :invalid "源版本无效"))
  (let [snapshot (:snapshot (get-version db "drawing" id expected))
        draft (shared-model/build-draft snapshot assignments)
        plan-id (str (java.util.UUID/randomUUID)) time (now)]
    (when-not (= snapshot (shared-model/restore-snapshot draft))
      (fail! :invalid "迁移草案无法无损还原源图册"))
    (locking lock
      (jdbc/with-transaction [tx datasource]
        (when-not (= 1 (repo/insert-model-migration-plan!
                        tx {:id plan-id :drawing_id id :base_version expected
                            :assignments_json (json/write-str assignments) :created_at time}))
          (fail! :conflict "图纸版本已变化，请重新比较"))))
    {:id plan-id :drawing_id id :base_version expected :assignments assignments
     :created_at time :stale false :status "prepared"}))

(defn list-model-migration-plans
  "列出图纸的已保存分组记录，并按当前图纸版本标明是否过期。"
  [{:keys [datasource]} id]
  (let [asset (repo/find-asset datasource {:kind "drawing" :id id})]
    (when-not asset (fail! :not-found "资源不存在"))
    (mapv (fn [row] {:id (:id row) :drawing_id id :base_version (:base_version row)
                     :assignments (json/read-str (:assignments_json row)) :created_at (:created_at row)
                     :stale (not= (:head_version asset) (:base_version row))
                     :status (if (pos? (long (or (:migrated row) 0))) "migrated" "prepared")})
          (repo/list-model-migration-plans datasource {:drawing_id id}))))

(defn get-shared-model-revision
  "读取版本关联的共享模型，并核对其可还原为该版本图册。"
  [{:keys [datasource] :as db} id version]
  (let [saved (get-version db "drawing" id version)
        row (repo/find-shared-model-revision datasource {:drawing_id id :version (:version saved)})]
    (when-not row (fail! :not-found "该图纸版本没有共享模型"))
    (let [draft (json/read-str (:draft_json row))]
      (when-not (= (:snapshot saved) (shared-model/restore-snapshot draft))
        (fail! :invalid "共享模型与图纸版本不一致"))
      {:drawing_id id :version (:version saved) :head_version (:head_version saved)
       :source_plan_id (:source_plan_id row) :draft draft})))

(defn commit-model-migration!
  "原子创建共享模型版本；先验证源版本和已保存分组，不修改历史图纸。"
  [{:keys [datasource lock] :as db} id expected plan-id]
  (when-not (and (integer? expected) (pos? expected) (string? plan-id))
    (fail! :invalid "源版本或分组记录无效"))
  (locking lock
    (jdbc/with-transaction [tx datasource]
      (let [time (now)]
        (advance! tx "drawing" id expected time)
        (when (repo/find-shared-model-revision tx {:drawing_id id :version expected})
          (fail! :invalid "当前版本已有关联共享模型"))
        (let [plan (repo/find-model-migration-plan tx {:drawing_id id :id plan-id})
              row (repo/find-version tx {:kind "drawing" :id id :version expected})]
          (when-not plan (fail! :not-found "分组记录不存在"))
          (when-not (= expected (:base_version plan)) (fail! :conflict "分组记录不属于当前版本"))
          (let [snapshot (json/read-str (:snapshot_json row))
                draft (shared-model/build-draft snapshot (json/read-str (:assignments_json plan)))]
            (when-not (= snapshot (shared-model/restore-snapshot draft))
              (fail! :invalid "迁移草案无法无损还原源图册"))
            (insert-revision! tx {:id id :kind "drawing" :version (inc expected) :parent-version expected
                                  :restored-from nil :message "创建共享模型版本" :snapshot snapshot :time time :shared-draft draft})
            (repo/insert-shared-model-revision!
             tx {:drawing_id id :version (inc expected) :source_plan_id plan-id
                 :draft_json (json/write-str draft) :created_at time})))))
    (get-version db "drawing" id (inc expected))))

(defn prepare-shared-model-update
  "验证所选页的非结构更新和追加的工艺修改记录，不写入数据库。"
  ([db id expected model-id model journal]
   (prepare-shared-model-update db id expected model-id model journal nil))
  ([db id expected model-id model journal page-id]
   (let [shared (get-shared-model-revision db id expected)
         draft (:draft shared) original (shared-model/restore-snapshot draft)
         selected-id (or page-id (get-in draft ["book" "active_id"]))
         selected (first (filter (fn [page] (= selected-id (get-in page ["sheet" "id"]))) (get draft "pages")))
         old-journal (get-in selected ["content" "edit_journal"] [])]
     (when-not (and selected (= model-id (get selected "model_id")))
       (fail! :invalid "所选图页不属于该共享模型"))
     (when (and (some? journal)
                (not (and (vector? journal) (<= (count old-journal) (count journal))
                          (= old-journal (subvec journal 0 (count old-journal)))
                          (every? (fn [entry]
                                    (and (map? entry) (vector? (get entry "changes")) (seq (get entry "changes"))
                                         (every? (fn [change] (and (map? change) (vector? (get change "path"))
                                                                    (contains? #{"case" "pid"} (first (get change "path")))))
                                                 (get entry "changes"))))
                                  (subvec journal (count old-journal))))))
       (fail! :invalid "只能追加所选页的工艺或候选修改记录"))
     (let [result (shared-model/update-model-draft draft model-id model)
           next-draft (:draft result)
           next-draft (if (= selected-id (get-in draft ["book" "active_id"])) next-draft
                        (let [page (first (filter (fn [item] (= selected-id (get-in item ["sheet" "id"]))) (get next-draft "pages")))]
                          (-> next-draft (assoc-in ["book" "active_id"] selected-id)
                              (assoc "root" (get page "content") "root_case_local" (get page "case_local")
                                     "root_model_id" (get page "model_id")))))
           next-draft (if (some? journal)
                        (-> next-draft (assoc-in ["root" "edit_journal"] journal)
                            (update "pages" (fn [pages]
                                              (mapv (fn [page] (if (= selected-id (get-in page ["sheet" "id"]))
                                                                 (assoc-in page ["content" "edit_journal"] journal) page)) pages))))
                        next-draft)
           snapshot (shared-model/restore-snapshot next-draft)]
       (when-let [error (drawing-transition-error original snapshot expected)] (fail! :invalid error))
       {:shared shared :snapshot snapshot :affected_pages (:affected_pages result)}))))

(defn- add-shared-page*
  "以已保存图页为依据新增共享图页，原图页和历史不变。"
  [{:keys [datasource lock] :as db} id expected source-id new-id kind allow-branch?]
  (when-not (and (integer? expected) (pos? expected)
                 (string? source-id) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" source-id)
                 (string? new-id) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" new-id)
                 (contains? #{"pfd" "pid"} kind))
    (fail! :invalid "图页标识或图种无效"))
  (let [shared (get-shared-model-revision db id expected)
        previous (:draft shared) old (shared-model/restore-snapshot previous)
        book (get old "drawing_book") pages (get book "sheets")
        source (first (filter #(= source-id (get % "id")) pages))
        bindings (draft-page-models previous)]
    (when-not (= expected (:head_version shared)) (fail! :conflict "图纸版本已变化，请重新加载"))
    (when-not (and source (get bindings source-id)) (fail! :invalid "来源图页或共享模型不存在"))
    (when (or (>= (count pages) 20) (identity-history/historical-page-match [new-id] old))
      (fail! :invalid "图页已存在或已达到图册上限"))
    (let [content (assoc (get source "snapshot") "pid" (when (= kind "pid")
                                                                    (pid-copy/candidates-for-new-sheet (get-in source ["snapshot" "pid"]) expected))
                           "edit_journal" [] "annotations" [])
          sheet {"id" new-id "kind" kind "title" (if (= kind "pid") "P&ID 初稿" "新流程图")
                 "drawing_number" "" "revision" "" "scale" "" "date" "" "drawn_by" "" "checked_by" "" "approved_by" ""
                 "description" "" "snapshot" content}
          next-book (-> book (assoc "active_id" new-id) (update "sheets" conj sheet))
          snapshot (assoc content "drawing_book" next-book)
          draft (shared-model/build-draft snapshot (assoc bindings new-id (get bindings source-id)))]
      (when-not (= snapshot (shared-model/restore-snapshot draft)) (fail! :invalid "新增图页无法无损还原"))
      (when-let [error (drawing-transition-error* old snapshot expected allow-branch?)] (fail! :invalid error))
      (locking lock
        (jdbc/with-transaction [tx datasource]
          (let [time (now)]
            (advance! tx "drawing" id expected time)
            (let [row (repo/find-shared-model-revision tx {:drawing_id id :version expected})
                  old-row (repo/find-version tx {:kind "drawing" :id id :version expected})]
              (when-not (and row old-row (= previous (json/read-str (:draft_json row)))
                             (= old (json/read-str (:snapshot_json old-row))))
                (fail! :invalid "共享模型或图纸基线不一致，新增图页未保存"))
              (when (some (fn [version]
                            (let [historical (repo/find-version tx {:kind "drawing" :id id :version (:version version)})]
                              (identity-history/historical-page-match [new-id] (json/read-str (:snapshot_json historical)))))
                          (repo/list-versions tx {:kind "drawing" :id id}))
                (fail! :invalid "新图页标识已在历史版本中使用，不能复用"))
              (insert-revision! tx {:id id :kind "drawing" :version (inc expected) :parent-version expected
                                    :restored-from nil :message "新增共享模型图页" :snapshot snapshot :time time
                                    :shared-draft draft})
              (when-let [binding (get-in source ["snapshot" "input_source"])]
                (when-let [source-row (repo/find-input-source-evidence tx {:drawing_id id :version expected :page_id source-id})]
                  (let [verified (verified-input-row! binding source-row)]
                    (when-not (= 1 (repo/insert-input-source-evidence!
                                    tx {:drawing_id id :version (inc expected) :page_id new-id
                                        :source_sha256 (:source_sha256 verified) :source_format (:source_format verified)
                                        :source_bytes (:source_bytes verified) :created_at time}))
                      (fail! :invalid "无法为新共享图页继承来源文件")))))
              (repo/insert-shared-model-revision!
               tx {:drawing_id id :version (inc expected) :source_plan_id (:source_plan_id row)
                   :draft_json (json/write-str draft) :created_at time}))))
        (get-version db "drawing" id (inc expected))))))
(defn add-shared-page!
  ([db id expected source-id new-id kind] (add-shared-page* db id expected source-id new-id kind false))
  ([db id expected source-id new-id kind allow-branch?] (add-shared-page* db id expected source-id new-id kind allow-branch?)))

(defn- remove-shared-page*
  "删除未含 P&ID 候选的共享图页；保留模型、其他图页和历史版本。"
  [{:keys [datasource lock] :as db} id expected page-id allow-branch?]
  (when-not (and (integer? expected) (pos? expected) (string? page-id)
                 (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" page-id))
    (fail! :invalid "图页标识或预期版本无效"))
  (let [shared (get-shared-model-revision db id expected)
        previous (:draft shared) old (shared-model/restore-snapshot previous)
        book (get old "drawing_book") pages (get book "sheets")
        removed (first (filter #(= page-id (get % "id")) pages))
        bindings (draft-page-models previous) model-id (get bindings page-id)]
    (when-not (= expected (:head_version shared)) (fail! :conflict "图纸版本已变化，请重新加载"))
    (when-not (and removed model-id) (fail! :invalid "图页或共享模型不存在"))
    (when (or (<= (count pages) 1) (some? (get-in removed ["snapshot" "pid"]))
              (<= (count (filter #(= model-id %) (vals bindings))) 1))
      (fail! :invalid "不能删除最后图页、含 P&ID 候选的图页或模型的最后引用图页"))
    (let [remaining (filterv #(not= page-id (get % "id")) pages)
          active-id (if (= page-id (get book "active_id")) (get (first remaining) "id") (get book "active_id"))
          active (first (filter #(= active-id (get % "id")) remaining))
          snapshot (assoc (get active "snapshot") "drawing_book" (assoc book "active_id" active-id "sheets" remaining))
          draft (shared-model/build-draft snapshot (dissoc bindings page-id))]
      (when-not (and (= snapshot (shared-model/restore-snapshot draft))
                     (= (get previous "models") (get draft "models")))
        (fail! :invalid "删除图页不能改变共享模型或其他页面"))
      (when-let [error (drawing-transition-error* old snapshot expected allow-branch?)] (fail! :invalid error))
      (locking lock
        (jdbc/with-transaction [tx datasource]
          (let [time (now)]
            (advance! tx "drawing" id expected time)
            (let [row (repo/find-shared-model-revision tx {:drawing_id id :version expected})
                  old-row (repo/find-version tx {:kind "drawing" :id id :version expected})]
              (when-not (and row old-row (= previous (json/read-str (:draft_json row)))
                             (= old (json/read-str (:snapshot_json old-row))))
                (fail! :invalid "共享模型或图纸基线不一致，删除未保存"))
              (insert-revision! tx {:id id :kind "drawing" :version (inc expected) :parent-version expected
                                    :restored-from nil :message "删除共享模型图页" :snapshot snapshot :time time
                                    :shared-draft draft})
              (repo/insert-shared-model-revision!
               tx {:drawing_id id :version (inc expected) :source_plan_id (:source_plan_id row)
                   :draft_json (json/write-str draft) :created_at time}))))
        (get-version db "drawing" id (inc expected))))))
(defn remove-shared-page!
  ([db id expected page-id] (remove-shared-page* db id expected page-id false))
  ([db id expected page-id allow-branch?] (remove-shared-page* db id expected page-id allow-branch?)))

(defn shared-reimport-historical-identities
  "只读检查同模型共享版本及同案例旧图页的历史 ID；旧图页按案例保守匹配。"
  [{:keys [datasource]} id model-id operations case-id _origin]
  (let [additions (filterv (fn [op] (contains? #{"component-add" "unit-add" "port-add" "stream-add"} (:kind op))) operations)
        normalized (fn [value] (when (string? value) (.toLowerCase ^String value java.util.Locale/ROOT)))
        identity-index (fn [model]
                         {:components (set (keep (fn [item] (normalized (get item "id"))) (get model "components")))
                          :units (set (keep (fn [item] (normalized (get item "id"))) (get model "units")))
                          :streams (set (keep (fn [item] (normalized (get item "id"))) (get model "streams")))
                          :ports (set (for [unit (get model "units") port (get unit "ports")]
                                        [(normalized (get unit "id")) (normalized (get port "id"))]))})
        seen? (fn [index op]
                (case (:kind op)
                  "component-add" (contains? (:components index) (normalized (:component_id op)))
                  "unit-add" (contains? (:units index) (normalized (:unit_id op)))
                  "stream-add" (contains? (:streams index) (normalized (:stream_id op)))
                  "port-add" (contains? (:ports index) [(normalized (:unit_id op)) (normalized (:port_id op))])
                  false))
        versions (when (seq additions) (repo/list-versions datasource {:kind "drawing" :id id}))
        hits (reduce (fn [result version]
                       (let [number (:version version)
                             row (repo/find-shared-model-revision datasource {:drawing_id id :version number})
                             models (if row
                                      [(get-in (json/read-str (:draft_json row)) ["models" model-id])]
                                      (when case-id
                                        (when-let [old-row (repo/find-version datasource {:kind "drawing" :id id :version number})]
                                          (let [snapshot (json/read-str (:snapshot_json old-row))
                                                cases (cons (get snapshot "case") (map #(get-in % ["snapshot" "case"]) (get-in snapshot ["drawing_book" "sheets"])))]
                                            (filter (fn [model] (= (normalized case-id) (normalized (get model "case_id")))) cases)))))
                             indices (mapv identity-index models)]
                         (reduce (fn [acc op]
                                   (if (some (fn [index] (seen? index op)) indices)
                                     (update acc (:key op) (fnil conj []) number) acc)) result additions))) {} versions)]
    {:scope "检查该图纸同模型的共享版本，以及同案例旧图页（不以来源类别区分）；其他共享模型和外部历史未检查。"
     :matches (mapv (fn [op]
                      (let [used (sort (get hits (:key op)))]
                        {:key (:key op) :versions (vec (take 20 used)) :version_count (count used)}))
                    (filter (fn [op] (seq (get hits (:key op)))) additions))}))

(defn- branch-junction-history-versions [datasource drawing-id model-id page-id case-id]
  (let [fold (fn [value] (when (string? value) (.toLowerCase ^String value java.util.Locale/ROOT)))
        page (if (= page-id "legacy") "sheet-1" page-id)]
    (map (fn [version]
           (let [number (:version version)
                 shared (when model-id (repo/find-shared-model-revision datasource {:drawing_id drawing-id :version number}))
                 row (when-not shared (repo/find-version datasource {:kind "drawing" :id drawing-id :version number}))
                 snapshot (when row (json/read-str (:snapshot_json row)))
                 book (get snapshot "drawing_book")
                 cases (if model-id
                         (if shared [(get-in (json/read-str (:draft_json shared)) ["models" model-id])]
                             (cons (get snapshot "case") (map #(get-in % ["snapshot" "case"]) (get book "sheets"))))
                         [(if book (get-in (first (filter #(= page (get % "id")) (get book "sheets"))) ["snapshot" "case"])
                              (when (= page "sheet-1") (get snapshot "case")))])
                 models (if shared (filterv map? cases)
                            (filterv #(and (map? %) (= (fold case-id) (fold (get % "case_id")))) cases))]
             {:version number :models models}))
         (repo/list-versions datasource {:kind "drawing" :id drawing-id}))))

(defn branch-preview-stream-history
  "只读检查本图纸范围内新增物流、连接点及端口的历史身份。"
  [{:keys [datasource] :as db} drawing-id record-id]
  (let [record (get-branch-preview-record db drawing-id record-id)
        _ (when-not (:replay_verified record) (fail! :invalid "草稿无法按当前规则重放，不能检查历史身份"))
        saved (get-version db "drawing" drawing-id (:base_version record))
        page-id (:page_id record) base (branch-page-case! (:snapshot saved) page-id)
        old-ids (set (map #(get % "id") (get base "streams")))
        added (->> (get (:candidate record) "streams") (map #(get % "id")) (remove old-ids) sort vec)
        model-id (get-in saved [:shared_model :page_models page-id])
        fold (fn [value] (when (string? value) (.toLowerCase ^String value java.util.Locale/ROOT)))
        result (if model-id
                 (let [ops (mapv (fn [id] {:kind "stream-add" :stream_id id :key (str "stream:add:" id)}) added)
                       checked (shared-reimport-historical-identities db drawing-id model-id ops (get base "case_id") nil)]
                   {:scope (:scope checked)
                    :matches (mapv (fn [item] {:stream_id (subs (:key item) (count "stream:add:"))
                                               :versions (:versions item) :version_count (:version_count item)}) (:matches checked))})
                 (let [page (if (= page-id "legacy") "sheet-1" page-id)
                       versions (when (seq added) (repo/list-versions datasource {:kind "drawing" :id drawing-id}))
                       hits (reduce (fn [out version]
                                      (let [row (repo/find-version datasource {:kind "drawing" :id drawing-id :version (:version version)})
                                            snapshot (json/read-str (:snapshot_json row))
                                            book (get snapshot "drawing_book")
                                            model (if book (get-in (first (filter #(= page (get % "id")) (get book "sheets"))) ["snapshot" "case"])
                                                      (when (= page "sheet-1") (get snapshot "case")))
                                            ids (when (= (fold (get model "case_id")) (fold (get base "case_id")))
                                                  (set (map #(fold (get % "id")) (get model "streams"))))]
                                        (reduce (fn [acc id] (if (contains? ids (fold id))
                                                               (update acc id (fnil conj []) (:version version)) acc)) out added))) {} versions)]
                   {:scope "检查该图纸同图页、同案例的各历史版本；不推断其他图页或外部历史。"
                    :matches (mapv (fn [id] (let [used (sort (get hits id))]
                                              {:stream_id id :versions (vec (take 20 used)) :version_count (count used)}))
                                   (filter #(seq (get hits %)) added))}))]
    (let [junction-report (branch-history/check base (:candidate record)
                                                (branch-junction-history-versions datasource drawing-id model-id page-id (get base "case_id")))]
      (assoc (merge result junction-report)
             :drawing_id drawing-id :draft_id record-id :base_version (:base_version record)
             :stale (not= (:base_version record) (:head_version (get-version db "drawing" drawing-id (:base_version record))))
             :checked_stream_ids added :stream_history_checked (:junction_history_checked junction-report)
             :note "只读本图纸历史检查，不允许据此认定正式提交安全；其他图纸及外部历史仍需检查。"))))

(defn- append-reimport-journal [draft model-id evidence-version sha time]
  (let [entry {"event" ":reimport/commit" "timestamp" time "editor" nil
               "reason" (str "sha256:" sha)
               "changes" [{"path" ["reimport" "evidence_version"] "before_present" false "before_json" nil
                            "after_present" true "after_json" (str evidence-version)}]}
        append-entry (fn [content]
                       (let [journal (get content "edit_journal" [])]
                         (when (>= (count journal) 2000) (fail! :invalid "图页修改记录已达上限，请先保存并分段"))
                         (assoc content "edit_journal" (conj journal entry))))
        result (update draft "pages" (fn [pages] (mapv (fn [page]
                                                         (if (= model-id (get page "model_id"))
                                                           (update page "content" append-entry) page)) pages)))]
    (if (= model-id (get draft "root_model_id")) (update result "root" append-entry) result)))

(defn commit-reimport!
  "重新解析源字节并原子保存所选变更、关联图页和证据；不证明工程正确性。"
  [{:keys [datasource lock] :as db} id expected model-id source selection expected-sha]
  (when-not (and (string? id) (re-matches #"[A-Za-z0-9-]{1,80}" id)
                 (integer? expected) (pos? expected)
                 (string? model-id) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]{0,79}" model-id)
                 (vector? selection) (<= 1 (count selection) 1000) (every? string? selection)
                 (= (count selection) (count (set selection)))
                 (string? expected-sha) (re-matches #"[0-9a-f]{64}" expected-sha))
    (fail! :invalid "重导入版本、模型或选择无效"))
  (let [parsed (reimport-source/parse-source source)
        bytes (:bytes parsed) sha (:sha256 parsed) incoming (dissoc (:model parsed) "drawing_rules" "engineering_basis")]
    (when-not (= sha expected-sha) (fail! :conflict "源文件摘要已变化，请重新核对"))
    (locking lock
      (jdbc/with-transaction [tx datasource]
        (let [time (now) version (inc expected)]
          (advance! tx "drawing" id expected time)
          (let [row (repo/find-shared-model-revision tx {:drawing_id id :version expected})
                old-row (repo/find-version tx {:kind "drawing" :id id :version expected})]
            (when-not (and row old-row) (fail! :invalid "共享模型或图纸基线不存在"))
            (let [draft (json/read-str (:draft_json row)) before (json/read-str (:snapshot_json old-row))
                  _ (when-not (= before (shared-model/restore-snapshot draft))
                      (fail! :invalid "共享模型与图纸基线不一致"))
                  old (get-in draft ["models" model-id])
                  _ (when-not old (fail! :invalid "共享模型不存在"))
                  structure (reimport-plan/structural-plan old incoming)
                  chosen (set selection)
                  selected-ops (filter (fn [op] (contains? chosen (:key op))) (:operations structure))
                  dependency-check (reimport-plan/check-dependencies structure selection)
                  _ (when (or (seq (:missing dependency-check)) (seq (:case_insensitive_identity_conflicts dependency-check)))
                      (fail! :invalid "所选变更缺少依赖或存在身份冲突，请重新核对"))
                  history (shared-reimport-historical-identities {:datasource tx} id model-id selected-ops
                                                                 (get old "case_id") (get-in old ["provenance" "origin"]))
                  _ (when (seq (:matches history)) (fail! :invalid "拟新增对象的 ID 曾在历史版本使用，请更换 ID 或保留历史身份"))
                  preview (reimport-draft/preview-book draft model-id incoming selection sha)
                  _ (when-not (:available preview)
                      (fail! :invalid (str "图册候选未通过检查：" (str/join "；" (map :message (:blockers preview))))))
                  next-draft (append-reimport-journal (:draft preview) model-id version sha time)
                  snapshot (shared-model/restore-snapshot next-draft)
                  _ (when-let [error (drawing-transition-error before snapshot expected)] (fail! :invalid error))
                  audit (reimport-audit/preview-audit old incoming sha selection)
                  actual (get-in next-draft ["models" model-id])
                  _ (when-not actual (fail! :invalid "不能确定保存后的工艺模型"))
                  excluded (evidence/process-differences-page actual incoming 0 20000)
                  _ (when (:truncated excluded) (fail! :invalid "未采用差异超过 20000 项，无法完整保存证据"))]
              (insert-revision! tx {:id id :kind "drawing" :version version :parent-version expected
                                    :restored-from nil :message "确认重导入所选变更" :snapshot snapshot :time time
                                    :shared-draft next-draft})
              (repo/insert-shared-model-revision!
               tx {:drawing_id id :version version :source_plan_id (:source_plan_id row)
                   :draft_json (json/write-str next-draft) :created_at time})
              (persist-reimport-evidence! tx id version expected model-id bytes selection audit (:items excluded) time))))))
    {:drawing (get-version db "drawing" id (inc expected)) :source_sha256 sha :selected_count (count selection)}))

(defn- historical-unit-id? [connection id model-id unit-id case-id]
  (boolean (seq (:matches (shared-reimport-historical-identities
                           {:datasource connection} id model-id
                           [{:key "unit" :kind "unit-add" :unit_id unit-id}] case-id nil)))))

(defn prepare-shared-unit-addition
  "只读检查一台设备新增、所有图页图例与 P&ID 复核影响。"
  [db id expected model-id model journal page-id]
  (let [shared (get-shared-model-revision db id expected) draft (:draft shared)
        _ (when-not (= expected (:head_version shared)) (fail! :conflict "图纸版本已变化，请重新加载"))
        original (shared-model/restore-snapshot draft)
        selected-id (or page-id (get-in draft ["book" "active_id"]))
        selected (first (filter #(= selected-id (get-in % ["sheet" "id"])) (get draft "pages")))
        old-journal (get-in selected ["content" "edit_journal"] [])]
    (when-not (and selected (= model-id (get selected "model_id")))
      (fail! :invalid "所选图页不属于该共享模型"))
    (when (and (some? journal)
               (not (and (vector? journal) (<= (count old-journal) (count journal))
                         (= old-journal (subvec journal 0 (count old-journal)))
                         (every? (fn [entry]
                                   (and (map? entry) (vector? (get entry "changes")) (seq (get entry "changes"))
                                        (every? #(and (map? %) (vector? (get % "path"))
                                                      (contains? #{"case" "pid"} (first (get % "path")))) (get entry "changes"))))
                                 (subvec journal (count old-journal))))))
      (fail! :invalid "只能追加所选页的工艺或候选修改记录"))
    (let [result (shared-model/add-unit-model-draft draft model-id model) unit-id (:unit_id result)]
      (when (historical-unit-id? (:datasource db) id model-id unit-id (get model "case_id"))
        (fail! :invalid "该设备 ID 已在此模型或同案例旧图页的历史版本中使用，不能作为新身份复用"))
      (let [next-draft (:draft result)
            next-draft (if (= selected-id (get-in draft ["book" "active_id"])) next-draft
                         (let [page (first (filter #(= selected-id (get-in % ["sheet" "id"])) (get next-draft "pages")))]
                           (-> next-draft (assoc-in ["book" "active_id"] selected-id)
                               (assoc "root" (get page "content") "root_case_local" (get page "case_local")
                                      "root_model_id" (get page "model_id")))))
            next-draft (if (some? journal)
                         (-> next-draft (assoc-in ["root" "edit_journal"] journal)
                             (update "pages" (fn [pages]
                                               (mapv (fn [page] (if (= selected-id (get-in page ["sheet" "id"]))
                                                                  (assoc-in page ["content" "edit_journal"] journal) page)) pages))))
                         next-draft)
            snapshot (shared-model/restore-snapshot next-draft)]
        (when-let [error (drawing-transition-error original snapshot expected)] (fail! :invalid error))
        {:shared shared :draft next-draft :snapshot snapshot :unit_id unit-id :affected_pages (:affected_pages result)}))))

(defn add-shared-unit!
  "原子新增一台明确设备；再次检查历史身份及不可变基线。"
  [{:keys [datasource lock] :as db} id expected model-id model journal page-id]
  (when-not (and (integer? expected) (pos? expected)) (fail! :invalid "必须提供有效的预期版本"))
  (let [result (prepare-shared-unit-addition db id expected model-id model journal page-id)
        previous (get-in result [:shared :draft]) snapshot (:snapshot result) draft (:draft result)
        unit-id (:unit_id result)]
    (when-not (= expected (get-in result [:shared :head_version])) (fail! :conflict "图纸版本已变化，请重新加载"))
    (locking lock
      (jdbc/with-transaction [tx datasource]
        (let [time (now)]
          (advance! tx "drawing" id expected time)
          (let [row (repo/find-shared-model-revision tx {:drawing_id id :version expected})
                old-row (repo/find-version tx {:kind "drawing" :id id :version expected})]
            (when-not (and row old-row (= previous (json/read-str (:draft_json row)))
                           (= (shared-model/restore-snapshot previous) (json/read-str (:snapshot_json old-row)))
                           (= snapshot (shared-model/restore-snapshot draft)))
              (fail! :invalid "共享模型或图纸基线不一致，设备新增未保存"))
            (when (historical-unit-id? tx id model-id unit-id (get model "case_id"))
              (fail! :invalid "该设备 ID 已在此模型或同案例旧图页的历史版本中使用，不能作为新身份复用"))
            (when-let [error (drawing-transition-error (json/read-str (:snapshot_json old-row)) snapshot expected)]
              (fail! :invalid error))
            (insert-revision! tx {:id id :kind "drawing" :version (inc expected) :parent-version expected
                                  :restored-from nil :message "新增共享模型设备" :snapshot snapshot :time time :shared-draft draft})
            (repo/insert-shared-model-revision!
             tx {:drawing_id id :version (inc expected) :source_plan_id (:source_plan_id row)
                 :draft_json (json/write-str draft) :created_at time}))))
      {:drawing (get-version db "drawing" id (inc expected)) :unit_id unit-id :affected_pages (:affected_pages result)})))
(defn prepare-shared-unit-removal
  "只读检查未连接设备删除及各图页位置、候选影响。"
  [db id expected model-id model journal page-id]
  (let [shared (get-shared-model-revision db id expected) draft (:draft shared)
        _ (when-not (= expected (:head_version shared)) (fail! :conflict "图纸版本已变化，请重新加载"))
        original (shared-model/restore-snapshot draft)
        selected-id (or page-id (get-in draft ["book" "active_id"]))
        selected (first (filter #(= selected-id (get-in % ["sheet" "id"])) (get draft "pages")))
        old-journal (get-in selected ["content" "edit_journal"] [])]
    (when-not (and selected (= model-id (get selected "model_id")))
      (fail! :invalid "所选图页不属于该共享模型"))
    (let [result (shared-model/remove-unit-model-draft draft model-id model)
          unit-id (:unit_id result) position-key (str "unit:" unit-id)
          allowed-path? (fn [path] (and (vector? path)
                                        (or (contains? #{"case" "pid"} (first path))
                                            (= ["positions" position-key] path))))]
      (when (and (some? journal)
                 (not (and (vector? journal) (<= (count old-journal) (count journal))
                           (= old-journal (subvec journal 0 (count old-journal)))
                           (every? (fn [entry]
                                     (and (map? entry) (vector? (get entry "changes")) (seq (get entry "changes"))
                                          (every? #(and (map? %) (allowed-path? (get % "path"))) (get entry "changes"))))
                                   (subvec journal (count old-journal))))))
        (fail! :invalid "只能追加所选页的工艺、候选或该设备位置修改记录"))
      (let [next-draft (:draft result)
            next-draft (if (= selected-id (get-in draft ["book" "active_id"])) next-draft
                         (let [page (first (filter #(= selected-id (get-in % ["sheet" "id"])) (get next-draft "pages")))]
                           (-> next-draft (assoc-in ["book" "active_id"] selected-id)
                               (assoc "root" (get page "content") "root_case_local" (get page "case_local")
                                      "root_model_id" (get page "model_id")))))
            next-draft (if (some? journal)
                         (-> next-draft (assoc-in ["root" "edit_journal"] journal)
                             (update "pages" (fn [pages]
                                               (mapv (fn [page] (if (= selected-id (get-in page ["sheet" "id"]))
                                                                  (assoc-in page ["content" "edit_journal"] journal) page)) pages))))
                         next-draft)
            snapshot (shared-model/restore-snapshot next-draft)]
        (when-let [error (drawing-transition-error original snapshot expected)] (fail! :invalid error))
        {:shared shared :draft next-draft :snapshot snapshot :unit_id unit-id :affected_pages (:affected_pages result)}))))

(defn remove-shared-unit!
  "原子删除一台未连接设备；历史版本保留设备身份。"
  [{:keys [datasource lock] :as db} id expected model-id model journal page-id]
  (when-not (and (integer? expected) (pos? expected)) (fail! :invalid "必须提供有效的预期版本"))
  (let [result (prepare-shared-unit-removal db id expected model-id model journal page-id)
        previous (get-in result [:shared :draft]) snapshot (:snapshot result) draft (:draft result)]
    (locking lock
      (jdbc/with-transaction [tx datasource]
        (let [time (now)]
          (advance! tx "drawing" id expected time)
          (let [row (repo/find-shared-model-revision tx {:drawing_id id :version expected})
                old-row (repo/find-version tx {:kind "drawing" :id id :version expected})]
            (when-not (and row old-row (= previous (json/read-str (:draft_json row)))
                           (= (shared-model/restore-snapshot previous) (json/read-str (:snapshot_json old-row)))
                           (= snapshot (shared-model/restore-snapshot draft)))
              (fail! :invalid "共享模型或图纸基线不一致，设备删除未保存"))
            (when-let [error (drawing-transition-error (json/read-str (:snapshot_json old-row)) snapshot expected)]
              (fail! :invalid error))
            (insert-revision! tx {:id id :kind "drawing" :version (inc expected) :parent-version expected
                                  :restored-from nil :message "删除共享模型设备" :snapshot snapshot :time time :shared-draft draft})
            (repo/insert-shared-model-revision!
             tx {:drawing_id id :version (inc expected) :source_plan_id (:source_plan_id row)
                 :draft_json (json/write-str draft) :created_at time}))))
      {:drawing (get-version db "drawing" id (inc expected)) :unit_id (:unit_id result) :affected_pages (:affected_pages result)})))
(defn- historical-port-id? [connection id model-id unit-id port-id case-id]
  (boolean (seq (:matches (shared-reimport-historical-identities
                           {:datasource connection} id model-id
                           [{:key "port" :kind "port-add" :unit_id unit-id :port_id port-id}] case-id nil)))))

(defn prepare-shared-port-change
  "只读检查单个端口增删、历史身份与跨页候选影响。"
  [db id expected model-id model journal page-id operation]
  (let [shared (get-shared-model-revision db id expected) draft (:draft shared)
        _ (when-not (= expected (:head_version shared)) (fail! :conflict "图纸版本已变化，请重新加载"))
        original (shared-model/restore-snapshot draft)
        selected-id (or page-id (get-in draft ["book" "active_id"]))
        selected (first (filter #(= selected-id (get-in % ["sheet" "id"])) (get draft "pages")))
        old-journal (get-in selected ["content" "edit_journal"] [])]
    (when-not (and selected (= model-id (get selected "model_id")))
      (fail! :invalid "所选图页不属于该共享模型"))
    (when (and (some? journal)
               (not (and (vector? journal) (<= (count old-journal) (count journal))
                         (= old-journal (subvec journal 0 (count old-journal)))
                         (every? (fn [entry]
                                   (and (map? entry) (vector? (get entry "changes")) (seq (get entry "changes"))
                                        (every? #(and (map? %) (vector? (get % "path"))
                                                      (contains? #{"case" "pid"} (first (get % "path")))) (get entry "changes"))))
                                 (subvec journal (count old-journal))))))
      (fail! :invalid "只能追加所选页的工艺或候选修改记录"))
    (let [result (shared-model/change-port-model-draft draft model-id model operation)
          unit-id (:unit_id result) port-id (:port_id result)]
      (when (and (= operation "add") (historical-port-id? (:datasource db) id model-id unit-id port-id (get model "case_id")))
        (fail! :invalid "该设备端口 ID 已在此模型或同案例旧图页的历史版本中使用，不能作为新身份复用"))
      (let [next-draft (:draft result)
            next-draft (if (= selected-id (get-in draft ["book" "active_id"])) next-draft
                         (let [page (first (filter #(= selected-id (get-in % ["sheet" "id"])) (get next-draft "pages")))]
                           (-> next-draft (assoc-in ["book" "active_id"] selected-id)
                               (assoc "root" (get page "content") "root_case_local" (get page "case_local")
                                      "root_model_id" (get page "model_id")))))
            next-draft (if (some? journal)
                         (-> next-draft (assoc-in ["root" "edit_journal"] journal)
                             (update "pages" (fn [pages]
                                               (mapv (fn [page] (if (= selected-id (get-in page ["sheet" "id"]))
                                                                  (assoc-in page ["content" "edit_journal"] journal) page)) pages))))
                         next-draft)
            snapshot (shared-model/restore-snapshot next-draft)]
        (when-let [error (drawing-transition-error original snapshot expected)] (fail! :invalid error))
        {:shared shared :draft next-draft :snapshot snapshot :unit_id unit-id :port_id port-id
         :operation operation :affected_pages (:affected_pages result)}))))

(defn change-shared-port!
  "原子新增或删除一个端口，并保留历史身份。"
  [{:keys [datasource lock] :as db} id expected model-id model journal page-id operation]
  (when-not (and (integer? expected) (pos? expected)) (fail! :invalid "必须提供有效的预期版本"))
  (let [result (prepare-shared-port-change db id expected model-id model journal page-id operation)
        previous (get-in result [:shared :draft]) snapshot (:snapshot result) draft (:draft result)
        unit-id (:unit_id result) port-id (:port_id result)]
    (locking lock
      (jdbc/with-transaction [tx datasource]
        (let [time (now)]
          (advance! tx "drawing" id expected time)
          (let [row (repo/find-shared-model-revision tx {:drawing_id id :version expected})
                old-row (repo/find-version tx {:kind "drawing" :id id :version expected})]
            (when-not (and row old-row (= previous (json/read-str (:draft_json row)))
                           (= (shared-model/restore-snapshot previous) (json/read-str (:snapshot_json old-row)))
                           (= snapshot (shared-model/restore-snapshot draft)))
              (fail! :invalid "共享模型或图纸基线不一致，端口变更未保存"))
            (when (and (= operation "add") (historical-port-id? tx id model-id unit-id port-id (get model "case_id")))
              (fail! :invalid "该设备端口 ID 已在此模型或同案例旧图页的历史版本中使用，不能作为新身份复用"))
            (when-let [error (drawing-transition-error (json/read-str (:snapshot_json old-row)) snapshot expected)]
              (fail! :invalid error))
            (insert-revision! tx {:id id :kind "drawing" :version (inc expected) :parent-version expected
                                  :restored-from nil :message "共享模型端口变更" :snapshot snapshot :time time :shared-draft draft})
            (repo/insert-shared-model-revision!
             tx {:drawing_id id :version (inc expected) :source_plan_id (:source_plan_id row)
                 :draft_json (json/write-str draft) :created_at time}))))
      {:drawing (get-version db "drawing" id (inc expected)) :unit_id unit-id :port_id port-id
       :operation operation :affected_pages (:affected_pages result)})))
(defn- historical-stream-id? [connection id model-id stream-id case-id]
  (boolean (seq (:matches (shared-reimport-historical-identities
                           {:datasource connection} id model-id
                           [{:key "stream" :kind "stream-add" :stream_id stream-id}] case-id nil)))))

(defn prepare-shared-stream-change
  "只读检查单条物流增删、历史身份及跨页影响。"
  [db id expected model-id model journal page-id operation]
  (let [shared (get-shared-model-revision db id expected) draft (:draft shared)
        _ (when-not (= expected (:head_version shared)) (fail! :conflict "图纸版本已变化，请重新加载"))
        original (shared-model/restore-snapshot draft)
        selected-id (or page-id (get-in draft ["book" "active_id"]))
        selected (first (filter #(= selected-id (get-in % ["sheet" "id"])) (get draft "pages")))
        old-journal (get-in selected ["content" "edit_journal"] [])]
    (when-not (and selected (= model-id (get selected "model_id")))
      (fail! :invalid "所选图页不属于该共享模型"))
    (let [result (shared-model/change-stream-model-draft draft model-id model operation)
          stream-id (:stream_id result) route-key (str "stream:" stream-id)
          allowed-graphics (if (= operation "remove") #{["routes" route-key] ["pid_routes" route-key] ["label_offsets" route-key]
                                                         ["positions" (str "boundary:in:" stream-id)]
                                                         ["positions" (str "boundary:out:" stream-id)]} #{})
          allowed-path? (fn [path] (and (vector? path)
                                        (or (contains? #{"case" "pid"} (first path)) (contains? allowed-graphics path))))]
      (when (and (some? journal)
                 (not (and (vector? journal) (<= (count old-journal) (count journal))
                           (= old-journal (subvec journal 0 (count old-journal)))
                           (every? (fn [entry]
                                     (and (map? entry) (vector? (get entry "changes")) (seq (get entry "changes"))
                                          (every? #(and (map? %) (allowed-path? (get % "path"))) (get entry "changes"))))
                                   (subvec journal (count old-journal))))))
        (fail! :invalid "只能追加所选页的工艺、候选或该物流图面修改记录"))
      (when (and (= operation "add") (historical-stream-id? (:datasource db) id model-id stream-id (get model "case_id")))
        (fail! :invalid "该物流 ID 已在此模型或同案例旧图页的历史版本中使用，不能作为新身份复用"))
      (let [next-draft (:draft result)
            next-draft (if (= selected-id (get-in draft ["book" "active_id"])) next-draft
                         (let [page (first (filter #(= selected-id (get-in % ["sheet" "id"])) (get next-draft "pages")))]
                           (-> next-draft (assoc-in ["book" "active_id"] selected-id)
                               (assoc "root" (get page "content") "root_case_local" (get page "case_local")
                                      "root_model_id" (get page "model_id")))))
            next-draft (if (some? journal)
                         (-> next-draft (assoc-in ["root" "edit_journal"] journal)
                             (update "pages" (fn [pages]
                                               (mapv (fn [page] (if (= selected-id (get-in page ["sheet" "id"]))
                                                                  (assoc-in page ["content" "edit_journal"] journal) page)) pages))))
                         next-draft)
            snapshot (shared-model/restore-snapshot next-draft)]
        (when-let [error (drawing-transition-error original snapshot expected)] (fail! :invalid error))
        {:shared shared :draft next-draft :snapshot snapshot :stream_id stream-id :operation operation :affected_pages (:affected_pages result)}))))

(defn change-shared-stream!
  "原子新增或删除一条物流，并保留历史身份。"
  [{:keys [datasource lock] :as db} id expected model-id model journal page-id operation]
  (when-not (and (integer? expected) (pos? expected)) (fail! :invalid "必须提供有效的预期版本"))
  (let [result (prepare-shared-stream-change db id expected model-id model journal page-id operation)
        previous (get-in result [:shared :draft]) snapshot (:snapshot result) draft (:draft result) stream-id (:stream_id result)]
    (locking lock
      (jdbc/with-transaction [tx datasource]
        (let [time (now)]
          (advance! tx "drawing" id expected time)
          (let [row (repo/find-shared-model-revision tx {:drawing_id id :version expected})
                old-row (repo/find-version tx {:kind "drawing" :id id :version expected})]
            (when-not (and row old-row (= previous (json/read-str (:draft_json row)))
                           (= (shared-model/restore-snapshot previous) (json/read-str (:snapshot_json old-row)))
                           (= snapshot (shared-model/restore-snapshot draft)))
              (fail! :invalid "共享模型或图纸基线不一致，物流变更未保存"))
            (when (and (= operation "add") (historical-stream-id? tx id model-id stream-id (get model "case_id")))
              (fail! :invalid "该物流 ID 已在此模型或同案例旧图页的历史版本中使用，不能作为新身份复用"))
            (when-let [error (drawing-transition-error (json/read-str (:snapshot_json old-row)) snapshot expected)]
              (fail! :invalid error))
            (insert-revision! tx {:id id :kind "drawing" :version (inc expected) :parent-version expected
                                  :restored-from nil :message "共享模型物流增删" :snapshot snapshot :time time :shared-draft draft})
            (repo/insert-shared-model-revision!
             tx {:drawing_id id :version (inc expected) :source_plan_id (:source_plan_id row)
                 :draft_json (json/write-str draft) :created_at time}))))
      {:drawing (get-version db "drawing" id (inc expected)) :stream_id stream-id
       :operation operation :affected_pages (:affected_pages result)})))
(defn prepare-shared-port-geometry
  "只读检查一个端口图面方位及关联折点、候选影响。"
  [db id expected model-id model journal page-id]
  (let [shared (get-shared-model-revision db id expected) draft (:draft shared)
        _ (when-not (= expected (:head_version shared)) (fail! :conflict "图纸版本已变化，请重新加载"))
        original (shared-model/restore-snapshot draft)
        selected-id (or page-id (get-in draft ["book" "active_id"]))
        selected (first (filter #(= selected-id (get-in % ["sheet" "id"])) (get draft "pages")))
        old-journal (get-in selected ["content" "edit_journal"] [])]
    (when-not (and selected (= model-id (get selected "model_id")))
      (fail! :invalid "所选图页不属于该共享模型"))
    (let [result (shared-model/change-port-geometry-model-draft draft model-id model)
          route-paths (set (mapcat #(vector ["routes" %] ["pid_routes" %]) (:route_keys result)))
          allowed-path? (fn [path] (and (vector? path)
                                        (or (contains? #{"case" "pid"} (first path)) (contains? route-paths path))))]
      (when (and (some? journal)
                 (not (and (vector? journal) (<= (count old-journal) (count journal))
                           (= old-journal (subvec journal 0 (count old-journal)))
                           (every? (fn [entry]
                                     (and (map? entry) (vector? (get entry "changes")) (seq (get entry "changes"))
                                          (every? #(and (map? %) (allowed-path? (get % "path"))) (get entry "changes"))))
                                   (subvec journal (count old-journal))))))
        (fail! :invalid "只能追加所选页的工艺、候选或关联物流折点修改记录"))
      (let [next-draft (:draft result)
            next-draft (if (= selected-id (get-in draft ["book" "active_id"])) next-draft
                         (let [page (first (filter #(= selected-id (get-in % ["sheet" "id"])) (get next-draft "pages")))]
                           (-> next-draft (assoc-in ["book" "active_id"] selected-id)
                               (assoc "root" (get page "content") "root_case_local" (get page "case_local")
                                      "root_model_id" (get page "model_id")))))
            next-draft (if (some? journal)
                         (-> next-draft (assoc-in ["root" "edit_journal"] journal)
                             (update "pages" (fn [pages]
                                               (mapv (fn [page] (if (= selected-id (get-in page ["sheet" "id"]))
                                                                  (assoc-in page ["content" "edit_journal"] journal) page)) pages))))
                         next-draft)
            snapshot (shared-model/restore-snapshot next-draft)]
        (when-let [error (drawing-transition-error original snapshot expected)] (fail! :invalid error))
        {:shared shared :draft next-draft :snapshot snapshot :unit_id (:unit_id result) :port_id (:port_id result)
         :affected_pages (:affected_pages result)}))))

(defn change-shared-port-geometry!
  "原子保存一个端口图面方位和关联页折点重置。"
  [{:keys [datasource lock] :as db} id expected model-id model journal page-id]
  (when-not (and (integer? expected) (pos? expected)) (fail! :invalid "必须提供有效的预期版本"))
  (let [result (prepare-shared-port-geometry db id expected model-id model journal page-id)
        previous (get-in result [:shared :draft]) snapshot (:snapshot result) draft (:draft result)]
    (locking lock
      (jdbc/with-transaction [tx datasource]
        (let [time (now)]
          (advance! tx "drawing" id expected time)
          (let [row (repo/find-shared-model-revision tx {:drawing_id id :version expected})
                old-row (repo/find-version tx {:kind "drawing" :id id :version expected})]
            (when-not (and row old-row (= previous (json/read-str (:draft_json row)))
                           (= (shared-model/restore-snapshot previous) (json/read-str (:snapshot_json old-row)))
                           (= snapshot (shared-model/restore-snapshot draft)))
              (fail! :invalid "共享模型或图纸基线不一致，端口方位未保存"))
            (when-let [error (drawing-transition-error (json/read-str (:snapshot_json old-row)) snapshot expected)]
              (fail! :invalid error))
            (insert-revision! tx {:id id :kind "drawing" :version (inc expected) :parent-version expected
                                  :restored-from nil :message "共享模型端口方位变更" :snapshot snapshot :time time :shared-draft draft})
            (repo/insert-shared-model-revision!
             tx {:drawing_id id :version (inc expected) :source_plan_id (:source_plan_id row)
                 :draft_json (json/write-str draft) :created_at time}))))
      {:drawing (get-version db "drawing" id (inc expected)) :unit_id (:unit_id result) :port_id (:port_id result)
       :affected_pages (:affected_pages result)})))
(defn prepare-shared-unit-type
  "只读检查一个设备类型及关联折点、候选影响。"
  [db id expected model-id model journal page-id]
  (let [shared (get-shared-model-revision db id expected) draft (:draft shared)
        _ (when-not (= expected (:head_version shared)) (fail! :conflict "图纸版本已变化，请重新加载"))
        original (shared-model/restore-snapshot draft)
        selected-id (or page-id (get-in draft ["book" "active_id"]))
        selected (first (filter #(= selected-id (get-in % ["sheet" "id"])) (get draft "pages")))
        old-journal (get-in selected ["content" "edit_journal"] [])]
    (when-not (and selected (= model-id (get selected "model_id")))
      (fail! :invalid "所选图页不属于该共享模型"))
    (let [result (shared-model/change-unit-type-model-draft draft model-id model)
          route-paths (set (mapcat #(vector ["routes" %] ["pid_routes" %]) (:route_keys result)))
          allowed-path? (fn [path] (and (vector? path)
                                        (or (contains? #{"case" "pid"} (first path)) (contains? route-paths path))))]
      (when (and (some? journal)
                 (not (and (vector? journal) (<= (count old-journal) (count journal))
                           (= old-journal (subvec journal 0 (count old-journal)))
                           (every? (fn [entry]
                                     (and (map? entry) (vector? (get entry "changes")) (seq (get entry "changes"))
                                          (every? #(and (map? %) (allowed-path? (get % "path"))) (get entry "changes"))))
                                   (subvec journal (count old-journal))))))
        (fail! :invalid "只能追加所选页的工艺、候选或关联物流折点修改记录"))
      (let [next-draft (:draft result)
            next-draft (if (= selected-id (get-in draft ["book" "active_id"])) next-draft
                         (let [page (first (filter #(= selected-id (get-in % ["sheet" "id"])) (get next-draft "pages")))]
                           (-> next-draft (assoc-in ["book" "active_id"] selected-id)
                               (assoc "root" (get page "content") "root_case_local" (get page "case_local")
                                      "root_model_id" (get page "model_id")))))
            next-draft (if (some? journal)
                         (-> next-draft (assoc-in ["root" "edit_journal"] journal)
                             (update "pages" (fn [pages]
                                               (mapv (fn [page] (if (= selected-id (get-in page ["sheet" "id"]))
                                                                  (assoc-in page ["content" "edit_journal"] journal) page)) pages))))
                         next-draft)
            snapshot (shared-model/restore-snapshot next-draft)]
        (when-let [error (drawing-transition-error original snapshot expected)] (fail! :invalid error))
        {:shared shared :draft next-draft :snapshot snapshot :unit_id (:unit_id result) :port_id (:port_id result)
         :affected_pages (:affected_pages result)}))))

(defn change-shared-unit-type!
  "原子保存一台设备类型和关联页折点重置。"
  [{:keys [datasource lock] :as db} id expected model-id model journal page-id]
  (when-not (and (integer? expected) (pos? expected)) (fail! :invalid "必须提供有效的预期版本"))
  (let [result (prepare-shared-unit-type db id expected model-id model journal page-id)
        previous (get-in result [:shared :draft]) snapshot (:snapshot result) draft (:draft result)]
    (locking lock
      (jdbc/with-transaction [tx datasource]
        (let [time (now)]
          (advance! tx "drawing" id expected time)
          (let [row (repo/find-shared-model-revision tx {:drawing_id id :version expected})
                old-row (repo/find-version tx {:kind "drawing" :id id :version expected})]
            (when-not (and row old-row (= previous (json/read-str (:draft_json row)))
                           (= (shared-model/restore-snapshot previous) (json/read-str (:snapshot_json old-row)))
                           (= snapshot (shared-model/restore-snapshot draft)))
              (fail! :invalid "共享模型或图纸基线不一致，设备类型未保存"))
            (when-let [error (drawing-transition-error (json/read-str (:snapshot_json old-row)) snapshot expected)]
              (fail! :invalid error))
            (insert-revision! tx {:id id :kind "drawing" :version (inc expected) :parent-version expected
                                  :restored-from nil :message "共享模型设备类型变更" :snapshot snapshot :time time :shared-draft draft})
            (repo/insert-shared-model-revision!
             tx {:drawing_id id :version (inc expected) :source_plan_id (:source_plan_id row)
                 :draft_json (json/write-str draft) :created_at time}))))
      {:drawing (get-version db "drawing" id (inc expected)) :unit_id (:unit_id result) :port_id (:port_id result)
       :affected_pages (:affected_pages result)})))
(defn prepare-shared-reconnection
  "只读检查单条物流重连及所有关联图页的折点、候选和修改记录。"
  [db id expected model-id model journal page-id]
  (let [shared (get-shared-model-revision db id expected)
        draft (:draft shared) original (shared-model/restore-snapshot draft)
        selected-id (or page-id (get-in draft ["book" "active_id"]))
        selected (first (filter #(= selected-id (get-in % ["sheet" "id"])) (get draft "pages")))
        old-journal (get-in selected ["content" "edit_journal"] [])]
    (when-not (and selected (= model-id (get selected "model_id")))
      (fail! :invalid "所选图页不属于该共享模型"))
    (let [result (shared-model/reconnect-model-draft draft model-id model)
          stream-id (:stream_id result)
          route-key (str "stream:" stream-id)
          allowed-path? (fn [path] (and (vector? path)
                                        (or (contains? #{"case" "pid"} (first path))
                                            (contains? #{["routes" route-key] ["pid_routes" route-key]} path))))]
      (when (and (some? journal)
                 (not (and (vector? journal) (<= (count old-journal) (count journal))
                           (= old-journal (subvec journal 0 (count old-journal)))
                           (every? (fn [entry]
                                     (and (map? entry) (vector? (get entry "changes")) (seq (get entry "changes"))
                                          (every? #(and (map? %) (allowed-path? (get % "path"))) (get entry "changes"))))
                                   (subvec journal (count old-journal))))))
        (fail! :invalid "只能追加所选页的工艺、候选或该物流折点修改记录"))
      (let [next-draft (:draft result)
            next-draft (if (= selected-id (get-in draft ["book" "active_id"])) next-draft
                         (let [page (first (filter #(= selected-id (get-in % ["sheet" "id"])) (get next-draft "pages")))]
                           (-> next-draft (assoc-in ["book" "active_id"] selected-id)
                               (assoc "root" (get page "content") "root_case_local" (get page "case_local")
                                      "root_model_id" (get page "model_id")))))
            next-draft (if (some? journal)
                         (-> next-draft (assoc-in ["root" "edit_journal"] journal)
                             (update "pages" (fn [pages]
                                               (mapv (fn [page] (if (= selected-id (get-in page ["sheet" "id"]))
                                                                  (assoc-in page ["content" "edit_journal"] journal) page)) pages))))
                         next-draft)
            snapshot (shared-model/restore-snapshot next-draft)]
        (when-let [error (drawing-transition-error original snapshot expected)] (fail! :invalid error))
        {:shared shared :draft next-draft :snapshot snapshot :stream_id stream-id :affected_pages (:affected_pages result)}))))

(defn reconnect-shared-model!
  "原子保存已重新校验的单条重连；历史版本和无关模型保持原样。"
  [{:keys [datasource lock] :as db} id expected model-id model journal page-id]
  (when-not (and (integer? expected) (pos? expected)) (fail! :invalid "必须提供有效的预期版本"))
  (let [result (prepare-shared-reconnection db id expected model-id model journal page-id)
        previous (get-in result [:shared :draft])
        snapshot (:snapshot result) draft (:draft result)]
    (when-not (= expected (get-in result [:shared :head_version])) (fail! :conflict "图纸版本已变化，请重新加载"))
    (locking lock
      (jdbc/with-transaction [tx datasource]
        (let [time (now)]
          (advance! tx "drawing" id expected time)
          (let [row (repo/find-shared-model-revision tx {:drawing_id id :version expected})
                old-row (repo/find-version tx {:kind "drawing" :id id :version expected})]
            (when-not (and row old-row (= previous (json/read-str (:draft_json row)))
                           (= (shared-model/restore-snapshot previous) (json/read-str (:snapshot_json old-row)))
                           (= snapshot (shared-model/restore-snapshot draft)))
              (fail! :invalid "共享模型或图纸基线不一致，重连未保存"))
            (when-let [error (drawing-transition-error (json/read-str (:snapshot_json old-row)) snapshot expected)]
              (fail! :invalid error))
            (insert-revision! tx {:id id :kind "drawing" :version (inc expected) :parent-version expected
                                  :restored-from nil :message "共享模型物流重连" :snapshot snapshot :time time
                                  :shared-draft draft})
            (repo/insert-shared-model-revision!
             tx {:drawing_id id :version (inc expected) :source_plan_id (:source_plan_id row)
                 :draft_json (json/write-str draft) :created_at time}))))
      {:drawing (get-version db "drawing" id (inc expected)) :stream_id (:stream_id result)
       :affected_pages (:affected_pages result)})))
(defn update-shared-model!
  "基于共享版本更新非结构工艺数据；所有关联图页和复核状态在同一版本中保存。"
  ([db id expected model-id model] (update-shared-model! db id expected model-id model nil nil))
  ([db id expected model-id model journal] (update-shared-model! db id expected model-id model journal nil))
  ([db id expected model-id model journal page-id]
   (let [result (prepare-shared-model-update db id expected model-id model journal page-id)]
     (when-not (= expected (get-in result [:shared :head_version])) (fail! :conflict "图纸版本已变化，请重新加载"))
     (when (empty? (:affected_pages result)) (fail! :invalid "工艺数据没有变化"))
     (let [saved (save-version! db "drawing" id expected (:snapshot result) "共享模型工艺数据更新")]
       {:drawing saved :affected_pages (:affected_pages result)}))))

(defn get-dxf-review
  "读取图纸版本关联的 DXF 审核记录。"
  [{:keys [datasource]} id version]
  (let [row (repo/find-dxf-review datasource {:drawing_id id :version version})]
    (when-not row (fail! :not-found "该图纸版本没有 DXF 审核记录"))
    {:drawing_id (:drawing_id row) :version (:version row) :created_at (:created_at row)
     :review (json/read-str (:review_json row))}))

(defn restore-version!
  "将历史快照及其共享模型绑定复制为新版本，旧版本保持不变。"
  ([db kind id expected source-version message] (restore-version! db kind id expected source-version message nil))
  ([db kind id expected source-version message editor]
   (restore-version! db kind id expected source-version message editor false))
  ([{:keys [datasource lock] :as db} kind id expected source-version message editor allow-branch?]
   (when-not (and (integer? expected) (pos? expected) (integer? source-version) (pos? source-version))
     (fail! :invalid "预期版本或恢复版本无效"))
   (locking lock
     (jdbc/with-transaction [tx datasource]
       (let [row (repo/find-version tx {:kind kind :id id :version source-version})
             time (now)]
         (when-not row (fail! :not-found "恢复源版本不存在"))
         (advance! tx kind id expected time)
         (let [snapshot (json/read-str (:snapshot_json row))
               current-row (repo/find-version tx {:kind kind :id id :version expected})
               current (when current-row (json/read-str (:snapshot_json current-row)))
               _ (when (and (= kind "drawing") (or (branch-snapshot? snapshot) (branch-snapshot? current)))
                   (when-not allow-branch?
                     (fail! :invalid "支路版本须通过兼容支路的专用恢复路径操作"))
                   (when-let [problem (contract/validate-branch-preview-snapshot
                                       snapshot #(true? (:candidate_contract_ok (branch-topology/check-complete-candidate %)))
                                       branch-layout-check/check)]
                     (fail! :invalid problem)))
               shared (when (= kind "drawing") (repo/find-shared-model-revision tx {:drawing_id id :version source-version}))
               draft (when shared (json/read-str (:draft_json shared)))]
           (when (and shared (not= snapshot (shared-model/restore-snapshot draft)))
             (fail! :invalid "恢复源版本的共享模型与图纸不一致"))
           (insert-revision! tx {:id id :kind kind :version (inc expected) :parent-version expected
                                 :restored-from source-version :message message :snapshot snapshot :time time
                                 :editor editor :shared-draft draft})
           (when shared
             (repo/insert-shared-model-revision!
              tx {:drawing_id id :version (inc expected) :source_plan_id (:source_plan_id shared)
                  :draft_json (:draft_json shared) :created_at time})))))
     (get-version db kind id (inc expected)))))
