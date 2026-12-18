(ns aspen-to-pid.engineering-library
  "内置模板只读，知识说明按版本追加。只有通过审核的修订才进入新图纸依据。"
  (:require [aspen-to-pid.knowledge-trace :as trace]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

(defn- resource [file]
  (json/read-str (slurp (io/resource (str "knowledge/" file)) :encoding "UTF-8") :key-fn keyword))

(def pack (resource "engineering-v1.json"))
(def port-pack (resource "distillation-rules-v1.json"))
(def editable [:title :scope :pfd :pid :risk :source])

(defn- port-entry [{:keys [id unit_role port_role direction allowed_phases recommendation] :as rule}]
  {:id id :category "端口检查" :rule rule
   :title ({"CONDENSER_VAPOR_IN" "塔顶冷凝器气相入口" "CONDENSER_CONDENSATE_OUT" "冷凝物出口"
            "COLUMN_REFLUX_IN" "精馏塔回流入口" "REBOILER_BOILUP_OUT" "再沸器返塔出口"} id)
   :scope (str unit_role " / " port_role)
   :pfd (str "方向 " direction " · " (if allowed_phases (str "允许相态 " (str/join "、" allowed_phases)) "不限定相态"))
   :pid "对照实例端口和工程资料核对接管，不推断管口位置。"
   :risk recommendation :source (str (:id port-pack) "/" (:version port-pack) " · 项目一致性检查，背景参考 DOE 与 AspenTech")
   :references (:references port-pack)})

(defn- project-entry [[flag title risk]]
  {:id (str "CHECK-" (str/upper-case (subs (name flag) 8))) :category "项目检查" :flag (name flag)
   :title title :scope "在绘图依据的项目绘图规则中按图页启用"
   :pfd (str title "。保存后检查版本门禁。")
   :pid "检查本页工艺数据，仪表、阀门和信号关系仍需另审。"
   :risk risk :source (str "项目附加检查 · evidence.clj / " (name flag))})

(def builtins (vec (concat (:entries pack) (:entries (resource "review-v1.json"))
                           (:entries (resource "chemical-cn-v1.json"))
                           (:entries (resource "distillation-cn-v2.json"))
                           (:entries (resource "distillation-cn-p4.json")) (map port-entry (:rules port-pack))
                           (map project-entry trace/project-flags))))
(defn- original [entry]
  (assoc (select-keys entry editable) :revision 1 :status "pending" :actor "内置资料" :reason "待工程核对"))

(defn- rows [db id]
  (mapv #(json/read-str (:record_json %) :key-fn keyword)
        (jdbc/execute! db ["SELECT record_json FROM engineering_knowledge WHERE entry_id=? ORDER BY revision DESC" id]
                       {:builder-fn rs/as-unqualified-lower-maps})))

(defn- summary [entry latest approved rejection]
  (let [base (original entry)
        current (or latest base)
        active (or approved rejection base)]
    (assoc (apply dissoc entry editable) :latest current :active active :original base)))

(defn catalog [db]
  (let [records (jdbc/execute! db ["SELECT entry_id,record_json FROM engineering_knowledge
                                   WHERE (entry_id,revision) IN
                                   (SELECT entry_id,max(revision) FROM engineering_knowledge GROUP BY entry_id
                                    UNION SELECT entry_id,revision FROM engineering_knowledge WHERE revision=2
                                    UNION SELECT entry_id,max(revision) FROM engineering_knowledge
                                    WHERE json_extract(record_json,'$.status')='approved' GROUP BY entry_id)
                                   ORDER BY revision DESC"] {:builder-fn rs/as-unqualified-lower-maps})
        groups (group-by :entry_id records)]
    (mapv (fn [item]
            (let [versions (map #(json/read-str (:record_json %) :key-fn keyword) (groups (:id item)))]
              (summary item (first versions)
                       (some #(when (= "approved" (:status %)) %) versions)
                       (some #(when (and (= "rejected" (:status %)) (= 1 (:review_of %))) %) versions))))
          builtins)))

(defn- fail! [code message] (throw (ex-info message {:error/code code})))
(defn- entry! [id]
  (or (some #(when (= (:id %) id) %) builtins) (fail! :not-found "知识编号不存在")))

(defn history [db id]
  (let [item (entry! id)]
    (conj (rows db id) (original item))))

(defn- field! [x limit]
  (if (and (string? x) (not (str/blank? x)) (<= (count x) limit))
    (str/trim x) (fail! :invalid (str "请填写非空文本，每项最多 " limit " 字"))))

(defn- next-record [latest request]
  (let [{:strs [action actor reason expected fields]} request
        edit? (= action "edit")
        allowed (cond-> #{"actor" "reason" "action" "expected"} edit? (conj "fields"))]
    (when-not (and (= allowed (set (keys request))) (integer? expected)
                   (#{"edit" "approve" "reject"} action))
      (fail! :invalid "知识修订请求无效"))
    (when-not (= expected (:revision latest)) (fail! :conflict "知识版本已变化，请刷新后重新核对"))
    (when (and (not edit?) (not= "pending" (:status latest)))
      (fail! :conflict "只能审核当前待审版本"))
    (when (and edit? (not (and (map? fields) (= (set (map name editable)) (set (keys fields))))))
      (fail! :invalid "只能编辑知识说明，不能修改内置检查和模板绑定"))
    (merge (if edit? (into {} (for [k editable] [k (field! (get fields (name k)) (if (= k :title) 120 1500))]))
               (assoc (select-keys latest editable) :review_of expected))
           {:actor (field! actor 80) :reason (field! reason 500) :revision (inc expected)
            :status ({"edit" "pending" "approve" "approved" "reject" "rejected"} action)
            :at (str (java.time.Instant/now))})))

(defn revise! [{:keys [datasource lock]} id request]
  (when-not (map? request) (fail! :invalid "请求格式无效"))
  (locking lock
    (jdbc/with-transaction [tx datasource]
      (let [item (entry! id)
            latest (or (first (rows tx id)) (original item))
            record (next-record latest request)]
        (jdbc/execute-one! tx ["INSERT INTO engineering_knowledge(entry_id, revision, record_json) VALUES (?,?,?)"
                               id (:revision record) (json/write-str record)])
        record))))
