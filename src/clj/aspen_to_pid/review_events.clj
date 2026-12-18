(ns aspen-to-pid.review-events
  "按不可变图纸版本记录送校、校核、审核和退回。人员为自报，不能作为身份凭证。"
  (:require [aspen-to-pid.design-review :as design]
            [aspen-to-pid.evidence :as evidence]
            [aspen-to-pid.store :as store]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

(defn- ensure! [ok code message]
  (when-not ok (throw (ex-info message {:error/code code}))))

(defn- events [ds id v]
  (mapv #(json/read-str (:record_json %) :key-fn keyword)
        (jdbc/execute! ds ["SELECT record_json FROM design_review_events WHERE drawing_id=? AND version=? ORDER BY seq" id v]
                       {:builder-fn rs/as-unqualified-lower-maps})))

(defn- inspections [history]
  (into {} (for [event (reverse (take-while #(not= "return" (:action %)) (reverse history)))
                 :when (= "inspect" (:action event))]
             [(:sheet event) event])))

(defn- context [db id v]
  (let [{:keys [snapshot head_version]} (store/get-version db "drawing" id v)
        saved (store/get-drawing-evidence db id v)
        frozen (:evidence saved)
        sha (evidence/sha256 snapshot)
        rows (design/register snapshot)
        qc (design/inspect snapshot)
        book (get snapshot "drawing_book")
        history (events (:datasource db) id v)
        latest (peek history)
        checker (:current_report_version saved)
        binding (evidence/sha256 [sha checker (:current_rule_digest saved)])
        stale (and latest (not= (:binding latest) binding))
        pages (mapv #(select-keys % ["sheet_id" "title" "kind" "sheet_review"]) (get frozen "pages"))
        reviewed (inspections history)
        complete (every? #(= "accepted" (:result (reviewed (get % "sheet_id")))) pages)
        current? (= (:current_sheet_digest saved) (evidence/sha256 (mapv #(get % "sheet_review") pages)))
        ready (and current? complete (seq pages) (not (:reconstructed saved)) (= sha (get frozen "snapshot_sha256"))
                   (= checker (get frozen "report_version"))
                   (= "ready-for-review" (get frozen "gate") (:current_gate saved))
                   (empty? (:issues qc)) (seq rows) book)
        state (cond (= "approve" (:action latest)) "approve" stale "stale" (= "inspect" (:action latest)) "draft" latest (:action latest) :else "draft")]
    {:drawing_id id :version v :head_version head_version :binding binding :snapshot_sha256 sha :state state
     :pages pages :current current? :complete complete :reviewed reviewed :ready (boolean ready) :events history :inspection qc
     :register {"format" "distillation-register/v1" "drawing" id "version" v "snapshot" sha "rows" rows}}))

(defn compare! [ctx body]
  (let [file (get body "register") base (:register ctx)]
    (ensure! (and (map? file) (= (dissoc base "rows") (dissoc file "rows"))) :invalid "清单图纸、版本或快照不匹配。")
    (design/compare-register (get base "rows") (get file "rows"))))

(defn- text? [x limit] (and (string? x) (not (str/blank? x)) (<= (count x) limit)))
(defn- inspect-page [ctx body]
  (let [id (get body "sheet") ref (get body "reference") result (get body "result")
        page (first (filter #(= id (get % "sheet_id")) (:pages ctx)))
        source (first (filter #(= ref (get % "id")) (get-in page ["sheet_review" "references"])))]
    (ensure! (and (:current ctx) page (#{"accepted" "revise"} result)
                  (or source (= "project" ref))) :invalid "须核实版本、图页和有效参考资料。")
    (ensure! (or (= result "revise") (every? #(true? (get body %)) ["ports" "controls" "print"]))
             :invalid "请逐项核对设备端口、控制依据和实际打印成品。")
    {:sheet id :result result :reference ref :reference_revision (get source "revision")
     :checked (select-keys body ["ports" "controls" "print"])}))

(defn decision [ctx body]
  (let [action (get body "action") actor (get body "actor") note (get body "note")
        history (:events ctx) state (:state ctx) submit? (= action "submit")
        title (get body "document")
        phase (take-while #(not= "return" (:action %)) (reverse history))]
    (ensure! (and (= (:version ctx) (:head_version ctx)) (= (get body "binding") (:binding ctx))
                  (= (count history) (get body "expected"))) :conflict "版本、规则或校审记录已变化，请重新读取。")
    (ensure! (and (text? actor 80) (text? note 500)) :invalid "请填写姓名及校审意见。")
    (ensure! (case action
               "inspect" (#{"draft" "return"} state)
               "submit" (#{"draft" "return"} state)
               "check" (= "submit" state)
               "approve" (= "check" state)
               "return" (#{"submit" "check" "stale"} state)
               false) :invalid "当前校审阶段不允许此操作。")
    (when-not (#{"return" "inspect"} action)
      (ensure! (:ready ctx) :invalid "须先完成图签、消除图表差异并通过保存时与当前数据门禁。")
      (ensure! (not-any? #(= (str/upper-case (str/trim actor)) (str/upper-case (:actor %))) (remove #(= "inspect" (:action %)) phase))
               :invalid "本轮送校、校核和审核人须分开。"))
    (when (and (= action "approve") (contains? body "atlas"))
      (ensure! (text? (get body "atlas") 180) :invalid "请登记典型设计适用范围和复用限制。"))
    (when submit?
      (ensure! (text? title 180) :invalid "请登记外部清单编号和版次。")
      (ensure! (zero? (:count (compare! ctx body))) :invalid "外部清单存在差异，不能送校。"))
    (cond-> {:seq (inc (count history)) :action action :actor (str/trim actor) :note (str/trim note)
             :created_at (str (java.time.Instant/now)) :identity_verified false
             :binding (:binding ctx) :snapshot_sha256 (:snapshot_sha256 ctx)}
      (= action "inspect") (merge (inspect-page ctx body))
      (and (= action "approve") (get body "atlas"))
      (assoc :atlas (str/trim (get body "atlas")) :titles (mapv #(get % "title") (:pages ctx)))
      submit? (assoc :document title :register_sha256 (evidence/sha256 (get body "register"))))))

(defn atlas [ds]
  (mapv (fn [{:keys [drawing_id version record_json]}]
          (assoc (select-keys (json/read-str record_json :key-fn keyword)
                              [:atlas :titles :created_at :actor :snapshot_sha256])
                 :drawing_id drawing_id :version version))
        (jdbc/execute! ds ["SELECT drawing_id,version,record_json FROM design_review_events
                            WHERE json_extract(record_json,'$.action')='approve'
                              AND json_extract(record_json,'$.atlas') IS NOT NULL
                            ORDER BY json_extract(record_json,'$.created_at') DESC"]
                       {:builder-fn rs/as-unqualified-lower-maps})))

(defn template-book [db id v]
  (let [record (peek (events (:datasource db) id v))
        {:keys [snapshot shared_model]} (store/get-version db "drawing" id v)
        bindings (:page_models shared_model)
        book (get snapshot "drawing_book")
        branch? (some #(= "0.3.0" (get-in % ["snapshot" "case" "schema_version"])) (get book "sheets"))]
    (ensure! (and (= "approve" (:action record)) (:atlas record) book
                  (= (:snapshot_sha256 record) (evidence/sha256 snapshot))) :invalid "未收录为典型设计。")
    (cond-> {:format (cond branch? "aspen-drawing-book/v3" bindings "aspen-drawing-book/v2" :else "aspen-drawing-book/v1")
             :book (update book "sheets"
                           (fn [sheets] (mapv #(merge % {"checked_by" "" "approved_by" "" "drawn_by" ""
                                                        "date" "" "revision" "" "drawing_number" ""}) sheets)))}
      (or branch? bindings) (assoc :page_models bindings))))

(defn handle [{:keys [datasource lock] :as db} id v body]
  (locking lock
    (let [ctx (context db id v)]
      (cond
        (nil? body) ctx
        (= "compare" (get body "action")) (compare! ctx body)
        :else
        (let [record (decision ctx body)
              result (jdbc/execute-one! datasource
                      ["INSERT OR IGNORE INTO design_review_events(drawing_id,version,seq,record_json)
                        SELECT ?,?,?,? WHERE EXISTS (SELECT 1 FROM assets WHERE kind='drawing' AND id=? AND head_version=?)"
                       id v (:seq record) (json/write-str record) id v])]
          (ensure! (= 1 (:next.jdbc/update-count result)) :conflict "当前图纸或校审进度已变化。")
          (context db id v))))))
