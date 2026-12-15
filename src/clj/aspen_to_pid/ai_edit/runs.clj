(ns aspen-to-pid.ai-edit.runs
  "Ephemeral, version-bound proposal broker. Only the ordinary save API writes drawings."
  (:require [aspen-to-pid.ai-edit.audit :as audit]
            [aspen-to-pid.ai-edit.gateway :as gateway]
            [aspen-to-pid.ai-edit.access :as access]
            [aspen-to-pid.ai-edit.shared :as shared]
            [aspen-to-pid.shared-model :as models]
            [aspen-to-pid.evidence :as evidence]
            [aspen-to-pid.ai-edit.validation :as validation]
            [aspen-to-pid.api :as api] [aspen-to-pid.store :as store]
            [aspen-to-pid.contract :as contract] [aspen-to-pid.pfd-layout :as layout]
            [aspen-to-pid.ai-edit.worker :as worker] [aspen-to-pid.edit-plan :as plan]
            [clojure.string :as str] [clojure.data.json :as json] [clojure.set :as sets])
  (:import (java.security MessageDigest) (java.util HexFormat)))

(defonce ^:private runs (atom {}))
(def ttl (* 15 60 1000))
(defn deployment [] (or (System/getenv "ASPEN_EDIT_RUNS") "off"))
(defn enabled? [] (contains? #{"pilot" "enabled" "shadow" "isolated"} (deployment)))
(defn local-request? [request]
  (contains? #{"127.0.0.1" "::1" "0:0:0:0:0:0:0:1"} (:remote-addr request)))
(defn available? [request]
  (and (enabled?) (or (= "isolated" (deployment)) (local-request? request))))
(defn online? [request]
  (boolean
    (and (available? request)
         (if (not= "isolated" (deployment))
           (local-request? request)
           (and (access/direct? request)
                (or (and (local-request? request)
                         (re-matches #"(?:127\.0\.0\.1|localhost)(?::[0-9]+)?" (get-in request [:headers "host"] "")))
                    (#{:member :manager} (access/role request)))
                (gateway/configured?))))))

(defn access-role [request]
  (when (and (= "isolated" (deployment)) (gateway/configured?))
    (some-> (access/role request) name)))

(defn pair [request]
  (if (access-role request) (access/pair request) (api/json-response 403 {:message "未开放浏览器授权。"})))

(defn pi-model [] (if (and (= "isolated" (deployment)) (gateway/kimi?)) "Kimi" "DeepSeek"))
(defn- now [] (System/currentTimeMillis))
(defn- digest [v]
  (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256")
                                      (.getBytes (json/write-str v) "UTF-8"))))
(defn- ensure! [ok status message]
  (when-not ok (throw (ex-info message {:status status}))))
(defn- head! [db {:keys [drawing_id base_version]}]
  (when drawing_id
    (let [head (store/get-version db "drawing" drawing_id nil)]
      (ensure! (= (:head_version head) base_version) 409 "图纸已更新，请保留草稿并重新预览。")
      head)))
(def terminal #{"failed" "timed_out" "answered" "released" "cancelled"})
(defn- prune [run]
  (if (terminal (:state run))
    (dissoc run :geometry :snapshot :saved :scope :assignments :selection :catalog :labels :bulk :dimensions :positions :answers :clauses :hints)
    run))
(defn- sweep! []
  (let [t (now)]
    (audit/expire! t)
    (doseq [[id run] @runs :when (< (:expires_at run) t)]
      (worker/cancel! (:marker run))
      (swap! runs (fn [m] (if (identical? run (get m id)) (dissoc m id) m))))))

(defonce ^:private cleaner
  (doto (java.util.Timer. "edit-run-expiry" true)
    (.schedule (proxy [java.util.TimerTask] [] (run [] (sweep!))) 60000 60000)))
(defn- public [r]
  (select-keys r [:run_id :revision :expires_at :state :draft_digest :trace :requests :mode
                  :rows :questions :preview_digest :message :receipt :review :excluded :scope :page_checks]))
(defn- record! [old new]
  (let [id (:run_id old) next (assoc (prune new) :revision (inc (:revision old)) :expires_at (+ (now) ttl))]
    (swap! runs (fn [m] (if (identical? old (get m id)) (assoc m id next) m)))
    (ensure! (identical? next (get @runs id)) 409 "任务已更新，请重新预览。")
    (when (= "released" (:state next)) (audit/register! (assoc next :snapshot (:snapshot old))))
    next))
(defn- evaluate! [run]
  (let [{:keys [rows questions]} (worker/plan! run)]
    (ensure! (or (seq questions) (empty? rows) (plan/complete? rows)) 422 "动作组缺少绑定。")
    (assoc run :rows (vec rows) :questions (vec questions) :scope nil :page_checks nil :review nil :message nil :preview_digest nil
           :state (cond (seq questions) "needs_input" (seq rows) "awaiting_layout" :else "answered"))))
(defn- validate-drawing [snap]
  (if (store/branch-snapshot? snap)
    (models/validate-branch-aware-snapshot snap)
    (contract/validate-snapshot "drawing" snap)))

(defn- branch-step [snapshot candidate scope]
  (when (store/branch-snapshot? snapshot)
    (let [others (into {} (map (juxt #(get % "id") identity) (:peers scope)))
          complete (if (seq others)
                     (update-in candidate ["drawing_book" "sheets"]
                                #(mapv (fn [p] (get others (get p "id") p)) %))
                     candidate)]
      (mapv #(evidence/sha256 (store/branch-geometry-basis %)) [snapshot complete]))))

(defn- begin! [db owner body]
  (let [{:strs [snapshot selection catalog geometry positions clauses drawing_id base_version sheet_id request_id mode]} body
        head (head! db {:drawing_id drawing_id :base_version base_version})
        saved (:snapshot head)]
    (ensure! (and (string? request_id) (parse-uuid request_id)
                  (contains? #{"local" "pi" "direct"} mode) (vector? clauses) (<= 1 (count clauses) 10)
                  (every? #(and (string? %) (not (str/blank? %))) clauses)
                  (<= (reduce + (map count clauses)) 300)
                  (vector? catalog) (<= (count catalog) 1000)
                  (every? #(and (map? %) (every? (fn [k] (string? (get % k))) ["id" "kind" "name"])) catalog)
                  (= sheet_id (get-in snapshot ["drawing_book" "active_id"]))
                  (= (or (some #(when (= sheet_id (get % "id")) (get % "kind"))
                               (get-in snapshot ["drawing_book" "sheets"])) "pfd") (get geometry "kind"))
                  (seq (get geometry "nodes")) (seq (get geometry "edges"))
                  (or (nil? base_version) drawing_id)) 400 "任务范围或指令无效。")
    (when-let [err (validate-drawing snapshot)] (ensure! false 422 err))
    (let [id (digest [owner request_id])
          d (digest (dissoc body "mode" "clauses" "request_id"))
          r {:run_id id :owner owner :revision 0 :expires_at (+ (now) ttl) :draft_digest d
             :input_digest (digest body) :marker (atom nil) :state "planning" :mode mode :token request_id
             :snapshot snapshot :saved saved :assignments (get-in head [:shared_model :page_models]) :drawing_id drawing_id :base_version base_version
             :selection selection :catalog catalog :geometry geometry :positions positions :bulk (get body "bulk") :dimensions (get body "dimensions") :labels (get body "labels") :clauses clauses :answers {}}]
      (if-let [prev (get @runs id)]
        (do (ensure! (= (:input_digest prev) (:input_digest r)) 409 "重复请求内容不一致。") prev)
        (do
          (ensure! (and (< (count (remove #(terminal (:state %)) (vals @runs))) 32) (< (count @runs) 1024)) 429 "并行任务过多，请关闭不再使用的提案。")
          (swap! runs assoc id r)
          (future
            (let [result (try (evaluate! (if (= "local" mode) r (merge r (worker/classify! r))))
                              (catch Exception e (assoc r :state (if (= 504 (:status (ex-data e))) "timed_out" "failed")
                                                        :message (if (:status (ex-data e)) (ex-message e) "生成提案失败，原稿未修改。"))))]
              (swap! runs (fn [m] (if (identical? r (get m id)) (assoc m id (assoc (prune result) :revision 1)) m)))))
          r)))))
(defn- answer [run body]
  (let [{:keys [field index options]} (first (:questions run))
        v (get body "answer_text")
        value (or (some #(when (= (:value %) (get body "option_id")) (:value %)) options) v)]
    (ensure! (and (= "needs_input" (:state run)) (= (str index "-" field) (get body "question_id"))
                  (string? value) (not (str/blank? value)) (<= (count value) 300)) 400 "请回答当前问题。")
    (evaluate! (if (= field "clause")
                 (-> run (assoc-in [:clauses index] value) (update :answers dissoc index) (assoc :hints nil))
                 (let [prev (get-in run [:answers index field])
                       reply (if (and (= field "tap") (seq prev) (not-any? #(= value (:value %)) options))
                               (str prev " " value) value)]
                   (ensure! (<= (count reply) 300) 422 "补充内容过长，请重新描述。")
                   (assoc-in run [:answers index field] reply))))))
(defn- errors [spec]
  (let [report (layout/run-worker! (update spec "canvas" assoc "intended_width_mm" 752 "intended_height_mm" 465))]
    (set (for [x (get report "findings") :when (= "ERROR" (get x "severity"))]
           [(get x "code") (mapv (fn [id]
                                     (if-let [[_ n] (re-matches #"label(\d+)" id)]
                                       (get-in spec ["labels" (parse-long n) "text"] id) id)) (get x "objects"))]))))
(defn- validate-preview! [{:keys [rows snapshot saved base_version token geometry] :as run} body]
  (let [candidate (get body "candidate") measured (get body "geometry")
        old (get-in snapshot ["pid" "items"] []) after (get-in candidate ["pid" "items"] [])
        additions (filter #(contains? #{"valve" "instrument"} (:op %)) rows)]
    (ensure! (= "awaiting_layout" (:state run)) 409 "提案不可试排。")
    (when-let [err (validate-drawing candidate)] (ensure! false 422 err))
    (ensure! (and (= (get geometry "kind") (get measured "kind"))
                  (seq (get measured "nodes")) (seq (get measured "edges")))
             422 "试排与当前图种不一致。")
    (when (and saved (not (:assignments run)))
      (when-let [err ((if (store/branch-snapshot? saved) store/branch-edit-transition-error store/drawing-transition-error)
                       saved candidate base_version)] (ensure! false 422 err)))
    (ensure! (and (= (get-in candidate ["drawing_book" "active_id"]) (get-in snapshot ["drawing_book" "active_id"]))
                  (= (count after) (+ (count old) (count additions)))
                  (= (map #(get % "id") old) (map #(get % "id") (take (count old) after))))
             422 "候选对象数量或身份变化。")
    (doseq [entry additions]
      (let [bind (some #(when (and (= (:key entry) (:key %)) (= "bind" (:op %))) %) rows)
            id (plan/item-id token (:key entry) (:op entry))
            item (some #(when (= id (get % "id")) %) after)]
        (ensure! (and (= "proposed" (get item "status")) (= (:op entry) (get item "kind"))
                      (= (:stream bind) (get item "stream_id")) (= (:code entry) (get item "symbol_code"))
                      (= (:tag entry) (get item "tag")) (nil? (get item "position"))
                      (= (plan/anchor-fields bind) (json/read-str (json/write-str (select-keys item ["pfd_anchor" "equipment_anchor"])) :key-fn keyword))
                      (some #(str/ends-with? (get % "id") (str ":" id)) (get measured "nodes")))
                 422 "仪表或阀门未按计划绑定，已保留原稿。")))
    (when (every? #{"instrument" "valve" "bind"} (map :op rows))
      (ensure! (and (= old (vec (take (count old) after)))
                    (= (get snapshot "case") (get candidate "case"))
                    (or (nil? (get snapshot "pid"))
                        (= (dissoc (get snapshot "pid") "items") (dissoc (get candidate "pid") "items"))))
               422 "原有工程对象或控制关系被改变。"))
    (let [resets (validation/validate! snapshot candidate rows)
          scope (shared/scope run candidate)
          before (errors geometry) issues (errors measured) extra (sets/difference issues before)]
      (assoc run :scope scope
             :state (cond (or (seq extra) (= "shadow" (deployment))) "blocked"
                          (seq (:peers scope)) "awaiting_pages"
                          :else "ready")
             :message (cond
                        (= "shadow" (deployment)) "当前为影子验证，仅可查看预览。"
                        (seq extra) (str "请核对以下布局问题，解决后重新预览。"
                                         (str/join "；" (for [[code ids] (take 3 extra)]
                                           (str (get {"LABEL_BOX" "文字与对象重叠" "UNCONNECTED_NODE" "设备未连接，请补充进出物流"
                                                      "TEXT_TOO_SMALL" "文字过小" "BOX_OVERLAP" "设备重叠"
                                                      "LABEL_LABEL" "文字重叠"} code code)
                                                " " (str/join "、" ids))))))
             :review {:resets resets :previous (count before) :remaining (count issues) :added (count extra)}
             :expected_fields (audit/expected snapshot candidate)
             :branch_step (branch-step snapshot candidate scope)
             :preview_digest (digest [(:run_id run) (:draft_digest run) (:revision run) rows candidate measured scope])))))
(defn- validate-pages! [run body]
  (ensure! (= "awaiting_pages" (:state run)) 409 "当前提案不接受跨页试排。")
  (let [checks (shared/verify-pages (:scope run) (get body "pages") errors)
        problems (filter #(pos? (:added %)) checks)]
    (assoc run :state (if (seq problems) "blocked" "ready")
           :page_checks checks
           :message (when (seq problems) (str "以下图页出现新增布局错误，请重新预览 " (str/join "、" (map :id problems))))
           :preview_digest (digest [(:preview_digest run) (get body "pages")]))))

(defn- reselect [run skip]
  (let [targets (fn [rows] (mapv #(select-keys % [:key :kind :op :id :stream :source :dest :symbol]) rows))
        prior (remove #((set skip) (:key %)) (:rows run))
        revised (evaluate! (assoc run :excluded skip))]
    (ensure! (or (seq (:questions revised)) (= (targets prior) (targets (:rows revised))))
             409 "移除该组会改变其余动作的对象，请重新说明目标。")
    revised))

(defn- advance! [db run op body]
  (let [{:strs [draft_digest revision idempotency_key preview_digest]} body]
    (if (and (= op "apply") (= "released" (:state run)))
      (do (head! db run) (ensure! (= (:release_input run) (digest body)) 409 "提案已领取。") run)
      (do
        (ensure! (and (= draft_digest (:draft_digest run)) (or (= op "cancel") (= revision (:revision run)))) 409 "提案已过期。")
        (when-not (= op "cancel") (head! db run))
        (record! run
          (case op
            "answers" (answer run body)
            "selection" (let [skip (get body "excluded")]
                          (ensure! (and (#{"ready" "awaiting_layout" "blocked"} (:state run))
                                        (vector? skip) (every? (set (concat (:excluded run) (map :key (:rows run)))) skip) (every? #(and (int? %) (<= 0 % (dec (count (:clauses run))))) skip)) 422 "无效动作组。")
                          (reselect run skip))
            "layout" (validate-preview! run body)
            "pages" (validate-pages! run body)
            "apply" (do (ensure! (and (= "ready" (:state run)) (not= "shadow" (deployment))
                                      (= preview_digest (:preview_digest run)) (string? idempotency_key)
                                      (parse-uuid idempotency_key)) 409 "请重新核对预览。")
                        (assoc run :state "released" :receipt (str (random-uuid)) :release_input (digest body)))
            "cancel" (do (ensure! (not (terminal (:state run))) 409 "此任务已经结束。")
                         (worker/cancel! (:marker run)) (assoc run :state "cancelled" :rows [] :questions []))
            (ensure! false 400 "无效的任务操作。")))))))
(defn handle [db op request]
  (api/execute
    (fn []
      (try
        (let [owner (get-in request [:headers "x-edit-owner"])
              id (get-in request [:path-params :run])
              body (when-not (= op "read") (api/body-json request))]
          (ensure! (and (available? request)
                        (api/same-origin? request) (string? owner) (parse-uuid owner)) 403 "此环境不支持该改图请求。")
          (when (= op "start")
            (ensure! (or (= "local" (get body "mode"))
                         (and (online? request)
                              (or (not= "isolated" (deployment)) (= "pi" (get body "mode"))))) 403 "当前环境未启用在线改图。")
            (when (and (= "pi" (get body "mode")) (= "isolated" (deployment)) (not (local-request? request)))
              (access/consume! request)))
          (ensure! (or (and (nil? id) (= op "start"))
                       (and id (= op "read") (= :get (:request-method request :get)))
                       (and id (#{"layout" "pages" "selection" "answers" "apply" "cancel"} op)))
                   400 "无效的任务操作。")
          (sweep!)
          (let [r (if (= op "start")
                    (locking runs (begin! db owner body))
                    (let [current (get @runs id)]
                      (ensure! current 410 "任务已过期，请重新预览。")
                      (ensure! (= owner (:owner current)) 403 "无权访问这份提案。")
                      (when (and (= "isolated" (deployment)) (= "pi" (:mode current))
                                 (not= op "cancel"))
                        (ensure! (online? request) 403 "改图权限已过期，请刷新页面后重试。")
                        (when (and (= op "answers") (not (local-request? request)))
                          (access/consume! request)))
                      (if (= op "read") current (advance! db current op body))))]
            (assoc-in (api/json-response (if (= op "start") 202 200) (public r)) [:headers "Cache-Control"] "no-store")))
        (catch clojure.lang.ExceptionInfo e
          (if-let [status (:status (ex-data e))]
            (api/json-response status {:error {:code (str "edit_" status) :message (ex-message e) :retryable (>= status 429)}})
            (throw e)))))))
