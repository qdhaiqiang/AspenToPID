(ns aspen-to-pid.frontend.book-ui
  "图册目录、图页预览及项目和图签编辑。"
  (:require [aspen-to-pid.frontend.sheet-book :as book]
            [aspen-to-pid.frontend.remote :as remote]
            [aspen-to-pid.frontend.pid-drag :as drag]
            [aspen-to-pid.frontend.sheet-frame :as frame]
            [aspen-to-pid.frontend.pid-label-placement :as placement]
            ["./port-exit-router.js" :as port-exit]
            ["./pid-inline-controls.js" :as inline-controls]
            ["./pid-relief.js" :as relief]
            [clojure.string :as str]
            [reagent.hooks :as hooks]
            [re-frame.core :as rf]
            ["@antv/x6" :refer [Graph routerPresets]]
            ["./diagram.js" :as pfd] ["./adaptive-router.js" :as adaptive-router]
            ["./pid_diagram.js" :as pid] ["./pfd-control-layer.js" :as pfd-controls]
            ["./branch-diagram.js" :as branch-pfd] ["./branch-pid-diagram.js" :as branch-pid]
            ["./drawing-tools.js" :as drawing-tools] ["./auto-labels.js" :as auto-labels]
            ["./page-divergence.js" :as divergence] ["./print-preflight.js" :as print-check]))

(defn- open-sheet! [id kind set-view]
  (rf/dispatch [:book/switch id])
  (set-view (if (= kind "pid") :pid :drawing)))

(defn- divergent-pages [db]
  (js->clj (divergence/differingPages (clj->js (book/sync-active db)) (clj->js (get-in db [:remote :drawing-shared :page_models]))) :keywordize-keys true))

(defn- difference-value [present? value]
  (if-not present? "未提供"
          (if (nil? value) "待定"
              (let [text (js/JSON.stringify (clj->js value))]
                (if (> (count text) 120) (str (subs text 0 120) "…（已截断）") text)))))

(defn- process-difference-value [path present? value]
  (if (and present? (nil? value) (string? path) (and (str/starts-with? path "/streams[id=") (or (str/ends-with? path "]/from") (str/ends-with? path "]/to"))))
    "界外"
    (difference-value present? value)))

(defn- full-difference-value [label present? value]
  (when (and present? (some? value))
    (let [text (js/JSON.stringify (clj->js value) nil 2)]
      (when (> (count text) 120)
        [:details [:summary (str "查看完整" label)]
         [:pre {:style {:white-space "pre-wrap" :overflow-wrap "anywhere" :max-height "24rem" :overflow "auto"}} text]]))))

(defn- migration-context [db]
  [(get-in db [:remote :drawing-id]) (get-in db [:remote :drawing-base])])

(rf/reg-event-fx :book/load-migration-preview
                 (fn [{:keys [db]} _]
                   (let [[id version :as context] (migration-context db) token (str (random-uuid))]
                     (if (and id version)
                       {:db (assoc db :book-migration {:token token :context context :busy? true :message "正在比较已保存版本…"})
                        :http {:url (str "/api/drawings/" id "/versions/" version "/model-migration-preview")
                               :success [:book/migration-preview-loaded token context] :failure [:book/migration-preview-failed token context]}}
                       {:db (assoc db :book-migration {:message "请先保存或打开图纸版本。"})}))))

(rf/reg-event-db :book/migration-preview-loaded
                 (fn [db [_ token context result]]
                   (if (not= token (get-in db [:book-migration :token])) db
                       (if (= context (migration-context db))
                         (assoc db :book-migration {:context context :report result :busy? false :message "已比较保存版本；尚未执行迁移。"})
                         (assoc db :book-migration {:busy? false :message "比较期间图纸版本已变化，请重新检查。"})))))

(rf/reg-event-db :book/migration-preview-failed
                 (fn [db [_ token context error]]
                   (if (not= token (get-in db [:book-migration :token])) db
                       (assoc db :book-migration {:busy? false :message (if (= context (migration-context db))
                                                                          (get-in error [:error :message] "迁移预览失败")
                                                                          "比较期间图纸版本已变化，请重新检查。")}))))

(rf/reg-event-db :book/migration-assignment
                 (fn [db [_ page-id value]]
                   (-> db
                       (update :book-migration dissoc :draft-token :draft-result :draft-message :draft-busy? :plan-message)
                       (assoc-in [:book-migration :assignments page-id] value))))

(rf/reg-event-fx :book/verify-migration-draft
                 (fn [{:keys [db]} _]
                   (let [[id version :as context] (migration-context db)
                         token (str (random-uuid)) assignments (get-in db [:book-migration :assignments])]
                     (if (and id version (= context (get-in db [:book-migration :context])))
                       {:db (-> db (assoc-in [:book-migration :draft-token] token)
                                (assoc-in [:book-migration :draft-busy?] true)
                                (assoc-in [:book-migration :draft-message] "正在验证分组和无损还原…")
                                (update :book-migration dissoc :draft-result))
                        :http {:url (str "/api/drawings/" id "/versions/" version "/model-migration-draft")
                               :method "POST" :body {:assignments assignments}
                               :success [:book/migration-draft-loaded token context]
                               :failure [:book/migration-draft-failed token context]}}
                       {:db db}))))

(rf/reg-event-db :book/migration-draft-loaded
                 (fn [db [_ token context result]]
                   (if (not= token (get-in db [:book-migration :draft-token])) db
                       (if (= context (migration-context db))
                         (-> db (assoc-in [:book-migration :draft-busy?] false)
                             (assoc-in [:book-migration :draft-result] result)
                             (assoc-in [:book-migration :draft-message] "分组和无损还原验证通过；尚未迁移。"))
                         (-> db (assoc-in [:book-migration :draft-busy?] false)
                             (assoc-in [:book-migration :draft-message] "图纸版本已切换，请重新比较。"))))))

(rf/reg-event-db :book/migration-draft-failed
                 (fn [db [_ token context error]]
                   (if (not= token (get-in db [:book-migration :draft-token])) db
                       (-> db (assoc-in [:book-migration :draft-busy?] false)
                           (assoc-in [:book-migration :draft-message]
                                     (if (= context (migration-context db))
                                       (get-in error [:error :message] "草案验证失败")
                                       "图纸版本已切换，请重新比较。"))))))

(rf/reg-event-fx :book/save-migration-plan
                 (fn [{:keys [db]} _]
                   (let [[id version :as context] (migration-context db) token (str (random-uuid))
                         migration (:book-migration db)]
                     (if (and id version (= context (:context migration)) (get-in migration [:draft-result :roundtrip_verified])
                              (not (:plan-saving? migration)))
                       {:db (-> db (assoc-in [:book-migration :plan-token] token)
                                (assoc-in [:book-migration :plan-saving?] true)
                                (assoc-in [:book-migration :plan-message] "正在保存分组记录…"))
                        :http {:url (str "/api/drawings/" id "/versions/" version "/model-migration-plans")
                               :method "POST" :body {:assignments (:assignments migration)}
                               :success [:book/migration-plan-saved token context]
                               :failure [:book/migration-plan-save-failed token context]}}
                       {:db db}))))

(rf/reg-event-db :book/migration-plan-saved
                 (fn [db [_ token context result]]
                   (if (not= token (get-in db [:book-migration :plan-token])) db
                       (-> db (assoc-in [:book-migration :plan-saving?] false)
                           (assoc-in [:book-migration :plan-message]
                                     (str "已保存分组记录 " (:id result) "（源图纸 V" (:base_version result) "）；尚未迁移。"))
                           (update :book-migration dissoc :plans)))))

(rf/reg-event-db :book/migration-plan-save-failed
                 (fn [db [_ token context error]]
                   (if (not= token (get-in db [:book-migration :plan-token])) db
                       (-> db (assoc-in [:book-migration :plan-saving?] false)
                           (assoc-in [:book-migration :plan-message]
                                     (get-in error [:error :message] "分组记录保存失败"))))))

(rf/reg-event-fx :book/load-migration-plans
                 (fn [{:keys [db]} _]
                   (let [[id :as context] (migration-context db) token (str (random-uuid))]
                     (if id
                       {:db (-> db (assoc-in [:book-migration :plans-token] token)
                                (assoc-in [:book-migration :plans-message] "正在读取分组记录…"))
                        :http {:url (str "/api/drawings/" id "/model-migration-plans")
                               :success [:book/migration-plans-loaded token context]
                               :failure [:book/migration-plans-failed token context]}}
                       {:db db}))))

(rf/reg-event-db :book/migration-plans-loaded
                 (fn [db [_ token context result]]
                   (if (not= token (get-in db [:book-migration :plans-token])) db
                       (if (= context (migration-context db))
                         (-> db (assoc-in [:book-migration :plans] (:items result))
                             (assoc-in [:book-migration :plans-message] "记录状态按本次读取时的服务器版本计算。"))
                         (-> db (update :book-migration dissoc :plans)
                             (assoc-in [:book-migration :plans-message] "图纸版本已切换，请重新读取记录。"))))))

(rf/reg-event-db :book/migration-plans-failed
                 (fn [db [_ token context error]]
                   (if (not= token (get-in db [:book-migration :plans-token])) db
                       (assoc-in db [:book-migration :plans-message]
                                 (if (= context (migration-context db))
                                   (get-in error [:error :message] "读取分组记录失败")
                                   "图纸版本已切换，请重新读取记录。")))))

(rf/reg-event-db :book/use-migration-plan
                 (fn [db [_ plan]]
                   (let [[_ version :as context] (migration-context db)]
                     (if (and (= context (get-in db [:book-migration :context]))
                              (= version (:base_version plan)) (not (:stale plan)))
                       (-> db
                           (update :book-migration dissoc :draft-token :draft-result :draft-message :draft-busy? :plan-message)
                           (assoc-in [:book-migration :assignments]
                                     (into {} (map (fn [[page-id model-id]] [(name page-id) model-id]) (:assignments plan))))
                           (assoc-in [:book-migration :plan-message] "已载入分组，请重新验证；尚未迁移。"))
                       (assoc-in db [:book-migration :plan-message] "记录已过期或版本不匹配，请重新比较。")))))

(defn- pending-decisions [pid]
  (if (map? pid)
    (update pid :items (fn [items] (mapv (fn [item] (if (contains? #{"confirmed" "rejected"} (:status item))
                                                     (assoc item :status "needs-review" :reviewer nil) item)) items)))
    pid))

(defn- active-saved-baseline [db]
  (let [draft (remote/drawing-snapshot db) saved (get-in db [:remote :drawing-saved])
        active (get-in draft [:drawing_book :active_id])
        saved-page (first (filter #(= active (:id %)) (get-in saved [:drawing_book :sheets])))]
    (if (= active (get-in saved [:drawing_book :active_id])) saved
        (when saved-page (assoc (:snapshot saved-page) :drawing_book (assoc (:drawing_book saved) :active_id active))))))

(defn- changed-connections [db]
  (let [old (into {} (map (juxt :id identity) (get-in (active-saved-baseline db) [:case :streams])))]
    (->> (get-in db [:case :streams])
         (keep (fn [stream]
                 (when (and (contains? old (:id stream))
                            (not= (select-keys (get old (:id stream)) [:from :to])
                                  (select-keys stream [:from :to]))) (:id stream))))
         vec)))

(defn- added-units [db]
  (let [old-ids (set (map :id (get-in (active-saved-baseline db) [:case :units])))]
    (filterv #(not (contains? old-ids (:id %))) (get-in db [:case :units]))))

(defn- removed-units [db]
  (let [new-ids (set (map :id (get-in db [:case :units])))]
    (filterv #(not (contains? new-ids (:id %))) (get-in (active-saved-baseline db) [:case :units]))))

(defn- port-operation [db]
  (let [old (into {} (map (juxt :id identity) (get-in (active-saved-baseline db) [:case :units])))
        current (into {} (map (juxt :id identity) (get-in db [:case :units])))
        changes (mapcat (fn [[id unit]]
                          (when-let [previous (get old id)]
                            (let [before (set (map :id (:ports previous))) after (set (map :id (:ports unit)))]
                              (concat (for [port after :when (not (contains? before port))] "add")
                                      (for [port before :when (not (contains? after port))] "remove"))))) current)]
    (when (= 1 (count changes)) (first changes))))
(defn- stream-change [db]
  (let [before (set (map :id (get-in (active-saved-baseline db) [:case :streams])))
        after (set (map :id (get-in db [:case :streams])))
        changes (concat (for [id after :when (not (contains? before id))] {:operation "add" :id id})
                        (for [id before :when (not (contains? after id))] {:operation "remove" :id id}))]
    (when (= 1 (count changes)) (first changes))))
(defn- port-geometry-change [db]
  (let [old (into {} (for [unit (get-in (active-saved-baseline db) [:case :units]) port (:ports unit)]
                       [[(:id unit) (:id port)] port]))
        changes (for [unit (get-in db [:case :units]) port (:ports unit)
                      :let [key [(:id unit) (:id port)] previous (get old key)]
                      :when (and previous (not= previous port))]
                  {:unit-id (:id unit) :port-id (:id port)})]
    (when (= 1 (count changes)) (first changes))))
(defn- unit-type-change [db]
  (let [old (into {} (map (juxt :id identity) (get-in (active-saved-baseline db) [:case :units])))
        changes (keep (fn [unit]
                        (let [previous (get old (:id unit))]
                          (when (and previous (not= (:type previous) (:type unit))) (:id unit))))
                      (get-in db [:case :units]))]
    (when (= 1 (count changes)) (first changes))))
(defn- model-only-draft? [db]
  (let [draft (remote/drawing-snapshot db) baseline (active-saved-baseline db)
        active (get-in draft [:drawing_book :active_id]) connections (changed-connections db)
        removed (removed-units db) stream (stream-change db) geometry (port-geometry-change db) type-unit (unit-type-change db)
        type-routes (when type-unit
                      (for [item (get-in baseline [:case :streams])
                            :when (some #(= type-unit (:unit_id %)) [(:from item) (:to item)])]
                        (str "stream:" (:id item))))
        geometry-routes (when geometry
                          (for [item (get-in baseline [:case :streams])
                                :when (some #(= {:unit_id (:unit-id geometry) :port_id (:port-id geometry)} %) [(:from item) (:to item)])]
                            (str "stream:" (:id item))))
        deleted-stream (when (= "remove" (:operation stream)) (:id stream))
        route-keys (cond-> (into (set geometry-routes) type-routes) (= 1 (count connections)) (conj (str "stream:" (first connections)))
                     deleted-stream (conj (str "stream:" deleted-stream)))
        position-keys (cond-> #{} (= 1 (count removed)) (conj (str "unit:" (:id (first removed))))
                        deleted-stream (conj (str "boundary:in:" deleted-stream) (str "boundary:out:" deleted-stream)))
        label-keys (if deleted-stream #{(str "stream:" deleted-stream)} #{})
        same-or-removed? (fn [old new keys] (or (= old new) (= new (apply dissoc old keys))))
        graphics-ok? (and (same-or-removed? (:positions baseline) (:positions draft) position-keys)
                          (same-or-removed? (:routes baseline) (:routes draft) route-keys)
                          (same-or-removed? (:pid_routes baseline) (:pid_routes draft) route-keys)
                          (same-or-removed? (:label_offsets baseline) (:label_offsets draft) label-keys))
        allowed-paths (set (concat (map #(vector "positions" %) position-keys)
                                   (map #(vector "routes" %) route-keys)
                                   (map #(vector "pid_routes" %) route-keys)
                                   (map #(vector "label_offsets" %) label-keys)))
        old-journal (or (:edit_journal baseline) []) new-journal (or (:edit_journal draft) [])
        strip-content (fn [content] (-> content
                                        (update :case #(select-keys % [:drawing_rules :engineering_basis]))
                                        (assoc :pid nil :edit_journal nil)
                                        (update :positions #(apply dissoc % position-keys))
                                        (update :routes #(apply dissoc % route-keys))
                                        (update :pid_routes #(when % (apply dissoc % route-keys)))
                                        (update :label_offsets #(apply dissoc % label-keys))))
        strip (fn [snapshot]
                (-> (strip-content snapshot)
                    (update-in [:drawing_book :sheets]
                               (fn [pages] (mapv (fn [page] (if (= active (:id page))
                                                              (update page :snapshot strip-content) page)) pages)))))
        journal-ok? (and (vector? new-journal) (<= (count old-journal) (count new-journal))
                         (= old-journal (subvec new-journal 0 (count old-journal)))
                         (every? (fn [entry] (and (seq (:changes entry))
                                                  (every? (fn [change] (or (contains? #{"case" "pid"} (first (:path change)))
                                                                           (contains? allowed-paths (:path change))))
                                                          (:changes entry))))
                                 (subvec new-journal (count old-journal))))
        pid-ok? (or (= (:pid draft) (:pid baseline)) (= (:pid draft) (pending-decisions (:pid baseline))))]
    (and baseline active (<= (count connections) 1) (<= (count removed) 1) graphics-ok? journal-ok? pid-ok?
         (= (strip draft) (strip baseline)))))

(defn- active-model-id [db]
  (let [page-id (get-in db [:drawing_book :active_id])]
    (get-in db [:remote :drawing-shared :page_models (keyword page-id)])))

(rf/reg-event-db :book/request-migration-commit
  (fn [db [_ plan-id]] (assoc-in db [:book-migration :confirm-plan-id] plan-id)))

(rf/reg-event-db :book/cancel-migration-commit
  (fn [db _] (update db :book-migration dissoc :confirm-plan-id)))

(rf/reg-event-db :book/request-shared-update
  (fn [db _] (assoc-in db [:shared-update :confirm?] true)))

(rf/reg-event-db :book/cancel-shared-update
  (fn [db _] (update db :shared-update dissoc :confirm?)))

(rf/reg-event-fx :book/commit-migration-plan
                 (fn [{:keys [db]} [_ plan]]
                   (let [[id version :as context] (migration-context db) before (remote/drawing-snapshot db)
                         token (str (random-uuid))]
                     (if (and id (= version (:base_version plan)) (not (:stale plan))
                              (= before (get-in db [:remote :drawing-saved]))
                              (nil? (get-in db [:remote :drawing-shared])) (not (get-in db [:book-migration :commit-busy?])))
                       {:db (-> db (assoc-in [:book-migration :commit-token] token)
                                (assoc-in [:book-migration :commit-busy?] true)
                                (assoc-in [:book-migration :plan-message] "正在创建共享模型版本…"))
                        :http {:url (str "/api/drawings/" id "/versions/" version "/model-migration-commit")
                               :method "POST" :body {:plan_id (:id plan)}
                               :success [:book/migration-committed token context before]
                               :failure [:book/migration-commit-failed token context]}}
                       {:db (assoc-in db [:book-migration :plan-message] "请先保存草稿，并使用当前版本的有效分组记录。")}))))

(rf/reg-event-fx :book/migration-committed
                 (fn [{:keys [db]} [_ token context before result]]
                   (if (not= token (get-in db [:book-migration :commit-token])) {}
                       (let [clean (-> db (assoc-in [:book-migration :commit-busy?] false)
                                       (assoc-in [:book-migration :plan-message] (str "已创建共享模型 V" (:version result) "。")))]
                         (if (and (= context (migration-context db)) (= before (remote/drawing-snapshot db)))
                           {:db clean :dispatch [:remote/drawing-opened before result]}
                           {:db (assoc clean :book-message (str "已创建共享模型 V" (:version result) "；当前工作区已变化，请手动打开该版本。"))
                            :dispatch [:remote/load-drawings]})))))

(rf/reg-event-db :book/migration-commit-failed
                 (fn [db [_ token context error]]
                   (if (not= token (get-in db [:book-migration :commit-token])) db
                       (-> db (assoc-in [:book-migration :commit-busy?] false)
                           (assoc-in [:book-migration :plan-message] (get-in error [:error :message] "创建共享模型失败"))))))

(rf/reg-event-fx :book/preview-shared-update
                 (fn [{:keys [db]} _]
                   (let [[id version :as context] (migration-context db) model-id (active-model-id db)
                         before (remote/drawing-snapshot db) model (dissoc (:case db) :drawing_rules :engineering_basis)
                         journal (:edit_journal before) page-id (get-in before [:drawing_book :active_id])
                         reconnect? (= 1 (count (changed-connections db)))
                         unit-add? (= 1 (count (added-units db)))
                         unit-remove? (= 1 (count (removed-units db)))
                         port-op (port-operation db)
                         stream-op (:operation (stream-change db))
                         port-geometry? (boolean (port-geometry-change db))
                         unit-type? (boolean (unit-type-change db))
                         token (str (random-uuid))]
                     (if (and id version model-id (model-only-draft? db))
                       {:db (assoc db :shared-update {:token token :context context :before before :model model :journal journal :page-id page-id :reconnect? reconnect? :unit-add? unit-add? :unit-remove? unit-remove? :port-op port-op :stream-op stream-op :port-geometry? port-geometry? :unit-type? unit-type? :busy? true
                                                      :message "正在检查差异与跨页影响…"})
                        :http {:url (str "/api/drawings/" id "/versions/" version "/shared-models/" (js/encodeURIComponent model-id) (cond reconnect? "/reconnection-preview" unit-add? "/unit-addition-preview" unit-remove? "/unit-removal-preview" port-op "/port-change-preview" stream-op "/stream-change-preview" unit-type? "/unit-type-preview" port-geometry? "/port-geometry-preview" :else "/preview"))
                               :method "POST" :body (cond-> {:model model :journal journal :page_id page-id} (or port-op stream-op) (assoc :operation (or port-op stream-op)))
                               :success [:book/shared-update-previewed token context before]
                               :failure [:book/shared-update-failed token context]}}
                       {:db (assoc db :shared-update {:message "只能同步当前页的工艺修改；请先保存或撤销其他图面与图册修改。"})}))))

(rf/reg-event-db :book/shared-update-previewed
                 (fn [db [_ token context before result]]
                   (if (not= token (get-in db [:shared-update :token])) db
                       (if (and (= context (migration-context db)) (= before (remote/drawing-snapshot db)))
                         (-> db (assoc-in [:shared-update :busy?] false) (assoc-in [:shared-update :report] result)
                             (assoc-in [:shared-update :message] "已计算影响；尚未保存。"))
                         (assoc db :shared-update {:message "图纸或草稿已变化，请重新预览。"})))))

(rf/reg-event-db :book/shared-update-failed
                 (fn [db [_ token context error]]
                   (if (not= token (get-in db [:shared-update :token])) db
                       (assoc db :shared-update {:message (if (= context (migration-context db))
                                                            (get-in error [:error :message] "共享模型操作失败")
                                                            "图纸版本已切换，请重新预览。")}))))

(rf/reg-event-fx :book/apply-shared-update
                 (fn [{:keys [db]} _]
                   (let [{:keys [context before model journal page-id reconnect? unit-add? unit-remove? port-op stream-op port-geometry? unit-type? report token busy?]} (:shared-update db)
                         [id version] context model-id (:model_id report)]
                     (if (and report (not busy?) (not (get-in report [:differences :truncated]))
                              (seq (get-in report [:differences :items])) (= context (migration-context db))
                              (= before (remote/drawing-snapshot db)))
                       {:db (-> db (assoc-in [:shared-update :busy?] true) (assoc-in [:shared-update :message] "正在保存共享模型…"))
                        :http {:url (str "/api/drawings/" id "/versions/" version "/shared-models/" (js/encodeURIComponent model-id) (cond reconnect? "/reconnections" unit-add? "/unit-additions" unit-remove? "/unit-removals" port-op "/port-changes" stream-op "/stream-changes" unit-type? "/unit-types" port-geometry? "/port-geometries" :else "/updates"))
                               :method "POST" :body (cond-> {:model model :journal journal :page_id page-id} (or port-op stream-op) (assoc :operation (or port-op stream-op)))
                               :success [:book/shared-update-applied token context before]
                               :failure [:book/shared-update-failed token context]}}
                       {:db (assoc-in db [:shared-update :message] "草稿已变化、没有差异或差异已截断；请重新预览。")}))))

(rf/reg-event-fx :book/shared-update-applied
                 (fn [{:keys [db]} [_ token context before result]]
                   (if (not= token (get-in db [:shared-update :token])) {}
                       (let [saved (:drawing result) clean (assoc db :shared-update {:message (str "已保存共享模型 V" (:version saved) "。")})]
                         (if (and (= context (migration-context db)) (= before (remote/drawing-snapshot db)))
                           {:db clean :dispatch [:remote/drawing-opened before saved]}
                           {:db (assoc clean :book-message (str "共享模型 V" (:version saved) "已保存；当前工作区已变化，请手动打开。"))
                            :dispatch [:remote/load-drawings]})))))

(rf/reg-event-fx :book/add-shared-page
  (fn [{:keys [db]} [_ kind page-id]]
    (let [[id version :as context] (migration-context db)
          before (remote/drawing-snapshot db) source-id (get-in before [:drawing_book :active_id])
          token (str (random-uuid))]
      (if (and id version (get-in db [:remote :drawing-shared]) (not (get-in db [:remote :drawing-busy?]))
               (= before (active-saved-baseline db)))
        {:db (-> db (assoc :book-add-message nil :book-add-request {:token token :context context :before before})
                 (assoc-in [:remote :drawing-busy?] true)
                 (assoc-in [:remote :drawing-message] "正在创建共享图页…"))
         :http {:url (str "/api/drawings/" id "/versions/" version "/shared-pages?branch_model=1") :method "POST"
                :body {:source_page_id source-id :page_id page-id :kind kind}
                :success [:book/shared-page-added token] :failure [:book/shared-page-failed token]}}
        {:db (assoc db :book-add-message "请先保存或撤销当前图页及图册的修改，再创建共享图页。")}))))

(rf/reg-event-fx :book/remove-shared-page
  (fn [{:keys [db]} [_ page-id]]
    (let [[id version :as context] (migration-context db)
          before (remote/drawing-snapshot db) token (str (random-uuid))]
      (if (and id version (get-in db [:remote :drawing-shared]) (not (get-in db [:remote :drawing-busy?]))
               (= before (active-saved-baseline db)) (= page-id (get-in before [:drawing_book :active_id])))
        {:db (-> db (assoc :book-add-message nil :book-add-request {:token token :context context :before before})
                 (assoc-in [:remote :drawing-busy?] true)
                 (assoc-in [:remote :drawing-message] "正在删除共享图页…"))
         :http {:url (str "/api/drawings/" id "/versions/" version "/shared-pages/remove?branch_model=1") :method "POST"
                :body {:page_id page-id}
                :success [:book/shared-page-added token] :failure [:book/shared-page-failed token]}}
        {:db (assoc db :book-add-message "请先保存或撤销当前图页及图册的修改，再删除共享图页。")}))))
(rf/reg-event-fx :book/shared-page-added
  (fn [{:keys [db]} [_ token result]]
    (let [{expected :token context :context before :before} (:book-add-request db)]
      (if (not= token expected) {}
          (let [clean (-> db (assoc :book-add-request nil) (assoc-in [:remote :drawing-busy?] false))]
            (if (and (= context (migration-context db)) (= before (remote/drawing-snapshot db)))
              {:db clean :dispatch [:remote/drawing-opened before result]}
              {:db (assoc clean :book-add-message (str "共享图页操作已保存为 V" (:version result) "；当前工作区已变化，请手动打开新版本。"))
               :dispatch [:remote/load-drawings]}))))))

(rf/reg-event-db :book/shared-page-failed
  (fn [db [_ token error]]
    (if (= token (get-in db [:book-add-request :token]))
      (-> db (assoc :book-add-request nil :book-add-message (get-in error [:error :message] "共享图页操作失败。"))
          (assoc-in [:remote :drawing-busy?] false))
      db)))
(defn tabs [db set-view]
  (let [album (:drawing_book db) sheets (:sheets album) active-id (:active_id album) differing (divergent-pages db)
        shared? (boolean (get-in db [:remote :drawing-shared]))
        clean? (or (not shared?) (= (remote/drawing-snapshot db) (active-saved-baseline db)))]
    [:nav.sheet-tabs {:aria-label "图册图页"}
     [:label.sheet-picker
      [:span "当前模型页"]
      [:select {:aria-label "当前图页" :value (or active-id "") :disabled (empty? sheets)
                :on-change (fn [event]
                             (let [id (.. event -target -value)
                                   sheet (first (filter #(= id (:id %)) sheets))]
                               (when (and sheet (not= id active-id))
                                 (open-sheet! id (:kind sheet) set-view))))}
       (when (empty? sheets) [:option {:value ""} "暂无图页"])
       (for [[index sheet] (map-indexed vector sheets)]
         ^{:key (:id sheet)}
         [:option {:value (:id sheet)}
          (str (inc index) " · " (if (= "pid" (:kind sheet)) "P&ID" "PFD") " · "
               (if (str/blank? (:title sheet)) "未命名" (:title sheet)))])]]
     [:span.sheet-count (str "共 " (count sheets) " 个模型页")]
     (when (seq differing)
       [:span.sheet-divergence {:role "status" :title (str "未同步图页：" (str/join "、" (map :title differing)))}
        (str "⚠ " (count differing) " 张同案例图页的工艺数据不同")])
     (when-let [message (:book-add-message db)] [:span.sheet-help {:role "status"} message])
     [:div.sheet-actions
      [:details.sheet-add
       [:summary {:aria-label "新建图页"} "+ 新建图页"]
       [:div.sheet-add-menu
        [:p (if shared? (if clean? "以当前已保存工艺新建图页；P&ID 候选复制后重新待审核，人工图面标注不复制。" "请先保存或撤销当前图页及图册的修改。") "以当前工艺为起点，新建独立图页。") ]
        [:button {:disabled (or (nil? (:case db)) (not clean?) (get-in db [:remote :drawing-busy?]) (>= (count sheets) 20))
                  :on-click (fn [event]
                              (.removeAttribute (.closest (.-currentTarget event) "details") "open")
                              (rf/dispatch [(if shared? :book/add-shared-page :book/add) "pfd" (str "sheet-" (random-uuid))])
                              (set-view :drawing))} "新建 PFD 图页"]
        [:button {:disabled (or (nil? (:case db)) (not clean?) (get-in db [:remote :drawing-busy?]) (>= (count sheets) 20))
                  :on-click (fn [event]
                              (.removeAttribute (.closest (.-currentTarget event) "details") "open")
                              (rf/dispatch [(if shared? :book/add-shared-page :book/add) "pid" (str "sheet-" (random-uuid))])
                              (set-view :pid))} "新建 P&ID 图页"]
        (when (>= (count sheets) 20) [:small "图册最多 20 张图页。"])]]]]))

(defn- render-preview! [container sheet]
  (let [snapshot (:snapshot sheet)
        graph (Graph. (clj->js {:container container :autoResize true :interactive false :panning false :mousewheel false
                                :background {:color "#ffffff"}}))
        active? (atom true) control-ready? (atom false)
        pid-timer (atom nil) inline (atom nil) dispose-relief (atom nil)
        settle-pid! (fn []
                      (when @active?
                        (set! (.. container -dataset -ready) "false")
                        (placement/schedule! active? pid-timer graph container snapshot
                          (fn [report]
                            (set! (.. container -dataset -ready) (if (:complete report) "true" "error"))))))
        label-layout (auto-labels/mountAutoPlace graph container #(clj->js (:label_offsets snapshot))
                                                 #(js/requestAnimationFrame (fn [] (when (and @active? @control-ready?) (set! (.. container -dataset -ready) "true")))))
        control-layer (when (= "pfd" (:kind sheet))
                        (pfd-controls/install graph #js {:readonly true
                          :onSettled (fn [] (js/requestAnimationFrame
                                             (fn [] (when @active?
                                                      (reset! control-ready? true)
                                                      (.zoomToFit graph (clj->js {:padding 24 :maxScale 1.5}))
                                                      (.schedule label-layout)))))}))
        args [(clj->js (:case snapshot)) (clj->js (:symbols snapshot)) (clj->js (:mapping snapshot))
              (clj->js (:positions snapshot)) (clj->js (if (= "pid" (:kind sheet)) (or (:pid_routes snapshot) (:routes snapshot)) (:routes snapshot)))]
        branch? (= "0.3.0" (get-in snapshot [:case :schema_version]))
        junction-positions (into {} (keep (fn [[id point]]
                                           (when (and (string? id) (str/starts-with? id "junction:"))
                                             [(subs id 9) point])) (:positions snapshot)))
        task (cond
               (and branch? (= "pid" (:kind sheet)))
               (apply branch-pid/layoutBranchPid (conj args (clj->js (:label_offsets snapshot)) (clj->js (:pid snapshot)) (clj->js (:annotations snapshot)) true))
               branch?
               (apply branch-pfd/layoutBranchPreview (conj args (clj->js (:label_offsets snapshot)) (clj->js junction-positions)))
               (= "pid" (:kind sheet)) (apply pid/layoutPid
                                            (conj args (clj->js (:pid snapshot)) nil
                                                  (clj->js {:avoidCandidateBoxes true :usePortMidpoint true
                                                            :inlineAnchors true :labelOffsets (or (:label_offsets snapshot) {})
                                                            :annotations (:annotations snapshot)})))
               :else (apply pfd/layoutDiagram (conj args (clj->js (:label_offsets snapshot)))))]
    (print-check/bindGraph container graph)
    (set! (.. container -dataset -ready) "false")
    (-> task
        (.then (fn [result] (when @active? (.fromJSON graph (if (= "pfd" (:kind sheet)) (adaptive-router/installAdaptiveFallback result routerPresets)
                                                         (port-exit/install result (.-manhattan routerPresets))))
                                  (when (= "pid" (:kind sheet))
                                    (reset! dispose-relief (relief/install graph))
                                    (reset! inline (inline-controls/install graph (clj->js (get-in snapshot [:pid :items]))
                                                                           #js {:onPositionChange settle-pid!})))
                                  (drawing-tools/renderAnnotations graph (clj->js (:annotations snapshot)))
                                  (when control-layer (.sync control-layer (clj->js (:pid snapshot))))
                                  (.zoomToFit graph (clj->js {:padding 24 :maxScale 1.5}))
                                  (if (= "pfd" (:kind sheet)) (.schedule label-layout) (settle-pid!)))))
        (.catch (fn [_] (when @active? (set! (.. container -dataset -ready) "error")
                              (set! (.-textContent container) "预览生成失败，请打开图页检查。")))))
    (fn [] (reset! active? false)
           (when @pid-timer (js/clearTimeout @pid-timer))
           (when @inline (.dispose @inline))
           (when-let [dispose @dispose-relief] (dispose))
           (.dispose label-layout) (when control-layer (.dispose control-layer)) (.dispose graph))))

(defn- preview-graph [sheet]
  (let [container (hooks/use-ref nil)]
    (hooks/use-effect (fn [] (when (.-current container) (render-preview! (.-current container) sheet)))
                      [(:snapshot sheet) (:kind sheet)])
    [:div.book-graph {:ref container :data-ready "false"}]))

(defn- preview [album sheet index set-view]
  [:article.book-page
   [:div.book-page-toolbar
    [:strong (str "图页 " (inc index) " · " (if (= "pid" (:kind sheet)) "P&ID" "PFD"))]
    [:button {:on-click #(open-sheet! (:id sheet) (:kind sheet) set-view)} "打开编辑"]]
   [:div.drawing-sheet.book-preview
    [frame/header album sheet]
    (if (and (= "pid" (:kind sheet)) (nil? (get-in sheet [:snapshot :pid])))
      [:div.sheet-placeholder {:data-ready "true"} "P&ID 尚未生成"]
      [:div.sheet-body [preview-graph sheet]])
    [frame/footer album sheet]]])

(defn- field [label value callback max-length readonly?]
  [:label.book-field [:span label]
   [:input {:value (or value "") :max-length max-length :placeholder "待填写" :read-only readonly?
            :on-change #(callback (.. % -target -value))}]])

(defn- select-file! [event]
  (let [input (.-target event) file (aget (.-files input) 0)]
    (when (and file (js/confirm "导入会替换当前工作区中未保存的图册草稿。继续吗？"))
      (rf/dispatch [:book/import file]))
    (set! (.-value input) "")))

(defn- print-book! []
  (let [previews (.querySelectorAll js/document ".book-page [data-ready]")
        ready? (and (pos? (.-length previews)) (every? #(= "true" (.. % -dataset -ready)) (array-seq previews)))
        result (when ready? (print-check/checkPrintLayout js/document))]
    (cond
      (not ready?) (js/alert "图页预览尚未全部完成，或有图页预览失败。请先检查后再打印。")
      (not (.-ok result)) (js/alert (.-reason result))
      :else (.print js/window))))

(defn- migration-draft-controls [db report]
  (let [pages (vec (mapcat :pages (:groups report)))
        {:keys [assignments draft-busy? draft-message draft-result plan-saving? plan-message plans plans-message commit-busy? confirm-plan-id]} (:book-migration db)
        dirty? (not= (remote/drawing-snapshot db) (get-in db [:remote :drawing-saved]))
        shared? (some? (get-in db [:remote :drawing-shared]))
        complete? (every? #(not (str/blank? (get assignments (:id %) ""))) pages)]
    [:div
     [:h4 "显式分组并验证草案"]
     [:p.hint "为每张图页填写模型分组 ID；确认同一模型的图页填写相同 ID。只接受工艺数据及数组顺序完全一致的图页，分组由人工负责；此验证不保存草案，也不会迁移图纸。"]
     (for [page pages]
       ^{:key (:id page)} [:label.book-field
                           [:span (str (:title page) " [" (:id page) "] 的模型分组 ID")]
                           [:input {:value (get assignments (:id page) "") :max-length 80 :placeholder "必须手动填写" :disabled plan-saving?
                                    :on-change #(rf/dispatch-sync [:book/migration-assignment (:id page) (.. % -target -value)])}]])
     [:button {:disabled (or draft-busy? plan-saving? (not complete?))
               :on-click #(rf/dispatch [:book/verify-migration-draft])} "验证分组与无损还原"]
     (when draft-message [:p.hint {:role "status"} draft-message])
     (when draft-result
       [:div [:p (:note draft-result)]
        [:ul (for [model (:models draft-result)]
               ^{:key (:model_id model)} [:li (str (:model_id model) "：" (str/join "、" (:page_ids model)))])]
        [:button {:disabled (or plan-saving? commit-busy? shared?) :on-click #(rf/dispatch [:book/save-migration-plan])} "保存分组记录"]])
     (when plan-message [:p.hint {:role "status"} plan-message])
     [:button {:disabled plan-saving? :on-click #(rf/dispatch [:book/load-migration-plans])} "查询已保存分组记录"]
     (when plans-message [:p.hint {:role "status"} plans-message])
     (when (some? plans)
       (if (empty? plans) [:p.hint "暂无分组记录。"]
           [:ul (for [plan plans]
                  ^{:key (:id plan)} [:li
                                      (str (:id plan) " · 源图纸 V" (:base_version plan) " · " (:created_at plan)
                                           " · " (if (:stale plan) "已过期，须重新比较" "基于当前版本")
                                           " · " (if (= "migrated" (:status plan)) "已用于创建共享版本" "未迁移"))
                                      [:ul (for [[page-id model-id] (sort-by (comp str key) (:assignments plan))]
                                             ^{:key (str page-id)} [:li (str (name page-id) " → " model-id)])]
                                      [:button {:disabled (or plan-saving? commit-busy? (:stale plan) (not= (:base_version plan) (second (migration-context db))))
                                                :on-click #(rf/dispatch [:book/use-migration-plan plan])} "载入分组"]
                                      [:button {:disabled (or plan-saving? commit-busy? dirty? shared? (:stale plan)
                                                              (not= (:base_version plan) (second (migration-context db))))
                                                :on-click #(rf/dispatch [:book/request-migration-commit (:id plan)])} "创建共享模型版本"]
                                      (when (= confirm-plan-id (:id plan))
                                        [:div [:p.hint "将基于此分组创建新的共享模型版本，保留旧版本。当前版本仅可删除不含候选且并非模型最后引用的图页，支持单项设备、端口及物流的受控增删；连接和已有候选会限制删除；同模型工艺修改及单条物流重连需通过跨页同步。"]
                                         [:button {:disabled (or plan-saving? commit-busy? dirty? shared? (:stale plan))
                                                   :on-click #(rf/dispatch [:book/commit-migration-plan plan])} "确认创建版本"]
                                         [:button {:disabled commit-busy? :on-click #(rf/dispatch [:book/cancel-migration-commit])} "取消创建"]])])]))]))

(defn- shared-update-panel [db]
  (when-let [shared (get-in db [:remote :drawing-shared])]
    (let [model-id (active-model-id db) state (:shared-update db) report (:report state)
          current? (and (= (:context state) (migration-context db)) (= (:before state) (remote/drawing-snapshot db)))
          changes (get-in report [:differences :items]) truncated? (get-in report [:differences :truncated])]
      [:section.basis-section
       [:h3 "共享模型跨页同步"]
       [:p (str "当前图页关联模型 " (or model-id "未知") "。共享版本仅可删除不含候选且并非模型最后引用的图页，支持单项设备、端口及物流的受控增删；连接和已有候选会限制删除；单条物流重连须预览并同步所有关联图页。普通图面修改仍可保存。")]
       [:p.hint "先在当前图页修改工艺，再预览差异和 P&ID 影响。仅能同步工艺修改，其他未保存的画布、图签及图册修改须先保存或撤销。"]
       (when-not (model-only-draft? db) [:p.hint "当前存在其他未保存修改，请先处理后再同步工艺。"])
       [:button {:disabled (or (nil? model-id) (:busy? state) (not (model-only-draft? db)))
                 :on-click #(rf/dispatch [:book/preview-shared-update])} "预览跨页工艺同步"]
       (when-let [message (:message state)]
         [:p.hint {:role "status"} (if (and (:context state) (not current?)) "图纸或草稿已变化，请重新预览。" message)])
       (when (and report current?)
         [:div
          [:p (:note report)]
          [:p (str "模型 " (:model_id report) " · 图纸 V" (:version report) " / 最新 V" (:head_version report))]
          (if (seq changes)
            [:ul (for [[index item] (map-indexed vector changes)]
                   ^{:key index} [:li (str (:path item) "：原值 " (process-difference-value (:path item) (:before_present item) (:before item))
                                            "；新值 " (process-difference-value (:path item) (:after_present item) (:after item)))
                                  (full-difference-value "原值" (:before_present item) (:before item))
                                  (full-difference-value "新值" (:after_present item) (:after item))])]
            [:p.hint "当前工艺数据没有差异。"])
          (when truncated? [:p.hint "差异超过 20 项，请缩小修改范围后重新预览；不能直接应用截断的结果。"])
          [:ul (for [page (:affected_pages report)]
                 ^{:key (:sheet_id page)} [:li (str (:sheet_id page) "：" (:decisions_needing_review page) " 项已决定候选需重新审核"
                                                  (when (:stream_id report) (str "；旧折点" (if (:route_will_reset page) "将重置" "无")
                                                                                 "；需核对位置的关联候选 " (:positioned_candidates page) " 项"))
                                                  (when (:removed_unit_id report) (str "；旧设备位置" (if (:position_will_remove page) "将移除" "无")))
                                                  (when (or (:geometry_port_id report) (:type_unit_id report)) (str "；重置旧折点：" (if (seq (:routes_will_reset page))
                                                                                                             (str/join "、" (:routes_will_reset page)) "无")))
                                                  (when (and (:stream_change_id report) (= "remove" (:operation report)))
                                                    (str "；旧折点" (if (:route_will_remove page) "将移除" "无")
                                                         "；界外位置移除 " (:boundary_positions_will_remove page) " 处；标注偏移"
                                                         (if (:label_offset_will_remove page) "将移除" "无"))))])]
          [:button {:disabled (or (:busy? state) truncated? (empty? changes) (not= (:version report) (:head_version report)))
                    :on-click #(rf/dispatch [:book/request-shared-update])} "准备同步并保存"]
          (when (:confirm? state)
            [:div [:p.hint "将创建新图纸版本并同步所有关联图页，把已决定的 P&ID 候选退回待复核；重连时重置所列旧折点；新增设备不会自动连线；删除设备或物流会移除所列旧图面信息。须逐页核对图例、端口、连线和候选。"]
             [:button {:disabled (:busy? state) :on-click #(rf/dispatch [:book/apply-shared-update])} "确认同步并保存新版本"]
             [:button {:disabled (:busy? state) :on-click #(rf/dispatch [:book/cancel-shared-update])} "取消同步"]])])])))

(defn- migration-panel [db]
  (let [{:keys [context report busy? message]} (:book-migration db)
        current? (= context (migration-context db))
        saved? (every? some? (migration-context db))
        dirty? (not= (remote/drawing-snapshot db) (get-in db [:remote :drawing-saved]))]
    [:details.basis-section
     [:summary "共享工程模型迁移准备"]
     [:p.hint "比较已保存版本的全部案例和图页；相同 ID 或相同工艺数据均不能证明对象是同一个。此操作不修改图纸。"]
     (when dirty? [:p.hint "当前草稿与已保存版本不同，预览仅针对已保存版本。"])
     [:button {:disabled (or busy? (get-in db [:book-migration :plan-saving?]) (get-in db [:book-migration :commit-busy?]) (not saved?)) :on-click #(rf/dispatch [:book/load-migration-preview])} "比较已保存图页"]
     (when message [:p.hint {:role "status"} (if (and context (not current?)) "图纸版本已切换，请重新比较。" message)])
     (when (and report current?)
       [:div
        [:p (str "图纸 V" (:version report) " · 最新 V" (:head_version report) " · " (:note report))]
        (for [group (:groups report)]
          ^{:key (:case_id group)} [:div.reimport-blocked
                                    [:strong (str "案例 " (:case_id group) "："
                                                  (case (:state group) "single" "单图页" "candidate" "工艺快照一致，仅为待核对候选" "conflict" "工艺快照冲突，不能自动合并" "待核对"))]
                                    [:p (str "独立工艺快照 " (:distinct_process_count group) " 种；图页绘图规则"
                                             (if (:drawing_rules_differ group) "不同" "一致") "，工程依据"
                                             (if (:engineering_basis_differ group) "不同" "一致") "。")]
                                    [:p (str "差异比较基准图页：" (:reference_page_id group) "；下列数据仅用于人工核对。")]
                                    [:ul (for [page (:pages group)]
                                           ^{:key (:id page)} [:li
                                                               (str (:title page) " [" (:id page) "] · " (:kind page)
                                                                    " · P&ID 候选 " (:candidate_count page) " 项，其中已决定 " (:decided_count page) " 项")
                                                               (when (seq (get-in page [:differences :items]))
                                                                 [:ul (for [[index item] (map-indexed vector (get-in page [:differences :items]))]
                                                                        ^{:key index} [:li (str (:path item) "：基准页 "
                                                                                                (process-difference-value (:path item) (:before_present item) (:before item))
                                                                                                "；该页 " (process-difference-value (:path item) (:after_present item) (:after item)))])])
                                                               (when (get-in page [:differences :truncated]) [:p "差异超过 20 项，列表已截断；请进一步逐页核对。"])])]])
        [migration-draft-controls db report]])]))

(defn panel [db set-view]
  (if-not (:drawing_book db)
    [:section.book-workspace [:h2 "图册与图签"]
     [:p "当前是历史单图；可将当前画布作为第一张图页创建图册。"]
     [:button {:disabled (not (drag/editable-version? db)) :on-click #(rf/dispatch [:book/init])} "从当前画布创建图册"]]
    (let [album (book/sync-active db) sheet (first (filter #(= (:id %) (:active_id album)) (:sheets album)))
          shared? (boolean (get-in db [:remote :drawing-shared])) model-id (active-model-id db)
          references (count (filter #(= model-id %) (vals (get-in db [:remote :drawing-shared :page_models]))))
          clean? (or (not shared?) (= (remote/drawing-snapshot db) (active-saved-baseline db)))]
      [:section.book-workspace
       [:div.book-editor
        [:div.section-heading [:div [:h2 "图册与图签"]
                               [:p (if (get-in db [:remote :drawing-shared])
                                     "图页按共享模型关联；未填写的信息显示为待填写。图框和图例仍需按项目规范审核。"
                                     "一套图册包含独立图页；未填写的信息显示为待填写。图框和图例仍需按项目规范审核。") ]]]
        [:div.form-actions
         [:button {:on-click #(rf/dispatch [:book/download])} "下载图册文件"]
         [:label.upload-button "导入图册文件" [:input {:type "file" :accept ".json,application/json" :on-change select-file!}]]
         [:button {:on-click #(let [result (print-check/checkPrintLayout js/document true)]
                                (js/alert (if (.-ok result)
                                            (str "A3 横向共 " (.-count result) " 幅，图面最小字号约 " (.-minPt result) " pt。请使用原始比例打印。")
                                            (.-reason result))))} "预检 A3 分幅"]
         [:button {:on-click print-book!} "打印图册 / 保存 PDF"]]
        [:p.hint "A3 横向按实际字号自动分幅，目标至少 5.5 pt。相邻幅共用接图边界，图形不重复。请按 100% 打印并核对接图。"]
        (when-not (drag/editable-version? db) [:p.table-notice {:role "status"} "当前查看历史版本；请先恢复为最新版本后再编辑。"] )
        (when-let [message (:book-message db)]
          (when (or (drag/editable-version? db) (not= message "当前查看历史版本；请先恢复为最新版本后再编辑。"))
            [:p.hint {:role "status"} message]))
        (when-let [grouping (:book-import-grouping db)]
          [:section.basis-section
           [:h3 "核对导入的共享分组"]
           [:p.hint "导入文件保留图页和分组，不含服务器版本历史。相同模型 ID 是文件中的声明，不证明工程对象身份；请核对后明确选择。"]
           [:ul (for [[page-id model-id] (sort-by key (:assignments grouping))]
                  ^{:key page-id} [:li (str page-id " → " model-id)])]
           [:p (str "当前选择：" (case (:state grouping) :shared "保留共享分组" :independent "作为独立图页" "尚未选择"))]
           [:button {:disabled (get-in db [:remote :drawing-busy?])
                     :on-click #(rf/dispatch [:book/import-grouping-choice :shared])} "确认保留共享分组"]
           [:button {:disabled (get-in db [:remote :drawing-busy?])
                     :on-click #(rf/dispatch [:book/import-grouping-choice :independent])} "作为独立图页导入"]])
        [shared-update-panel db]
        (when-not (get-in db [:remote :drawing-shared]) [migration-panel db])
        (when-let [different (seq (divergent-pages db))]
          [:div.reimport-blocked [:strong "同案例图页的独立工艺快照存在差异；请逐页核对，系统未自动同步："]
           [:ul (for [page different
                      :let [detail (js->clj (divergence/pageDifferences (clj->js album) (:id page)) :keywordize-keys true)]]
                  ^{:key (:id page)} [:li
                                      [:strong (str (:title page) " [" (:id page) "]")]
                                      [:ul (for [[index item] (map-indexed vector (:items detail))]
                                             ^{:key index} [:li (str (:path item) "：当前页 "
                                                                     (process-difference-value (:path item) (:before_present item) (:before item))
                                                                     "；该页 " (process-difference-value (:path item) (:after_present item) (:after item)))])]
                                      (when (:truncated detail) [:p.hint "差异较多，仅显示前 20 项；请打开图页继续核对。"])])]])
        [:h3 "项目资料"]
        [:div.book-fields
         (for [[key label] [[:company "设计单位 / 公司"] [:project_name "项目名称"] [:project_number "项目编号"] [:client "业主 / 客户"] [:discipline "专业"]]]
           ^{:key (name key)} [field label (get-in album [:project key]) #(rf/dispatch-sync [:book/project-field key %]) 200 (not (drag/editable-version? db))])]
        [:h3 (str "当前图页：" (if (= "pid" (:kind sheet)) "P&ID" "PFD"))]
        [:div.book-fields
         (for [[key label] [[:title "图名"] [:drawing_number "图号"] [:revision "版本"] [:scale "比例"] [:date "日期"]
                            [:drawn_by "绘制"] [:checked_by "校核"] [:approved_by "审核"]]]
           ^{:key (name key)} [field label (get sheet key) #(rf/dispatch-sync [:book/sheet-field (:id sheet) key %]) 200 (not (drag/editable-version? db))])]
        [:label.book-field [:span "图纸说明"]
         [:textarea {:value (or (:description sheet) "") :max-length 2000 :placeholder "待填写" :read-only (not (drag/editable-version? db))
                     :on-change #(rf/dispatch-sync [:book/sheet-field (:id sheet) :description (.. % -target -value)])}]]
        [:p.hint (if (get-in db [:remote :drawing-shared]) "新图页关联当前已保存图页的模型；P&ID 候选须在新图页另行生成和审核。" "添加图页以当前工艺为起点；各页之后独立保存。P&ID 须先保存图纸版本，再生成及审核候选。")]
        (when (> (count (:sheets album)) 1)
          [:div
           [:button {:disabled (or (some? (get-in sheet [:snapshot :pid]))
                                   (and shared? (or (nil? model-id) (<= references 1) (not clean?)
                                                    (get-in db [:remote :drawing-busy?]))))
                     :title "含 P&ID 候选或模型最后引用的图页不能删除"
                     :on-click #(when (js/confirm (if shared?
                                                    "删除当前共享图页并保存新版本？其他图页和历史版本保留。"
                                                    "删除当前图页？此操作会从当前图册草稿移除该页。"))
                                  (rf/dispatch [(if shared? :book/remove-shared-page :book/remove) (:id sheet)]))} "删除当前图页"]
           (when (and shared? (<= references 1)) [:p.hint "此页是该模型的最后引用，不能删除。"])
           (when (and shared? (not clean?)) [:p.hint "请先保存或撤销当前图页及图册的修改，再删除。"])])]
       [:div.book-pages
        (for [[index page] (map-indexed vector (:sheets album))]
          ^{:key (:id page)} [preview album page index set-view])]])))
