(ns aspen-to-pid.identity-history
  "未迁移图纸按图页和案例保留历史对象标识；不推断跨页模型身份。")

(defn- pages [snapshot]
  (if-let [book (get snapshot "drawing_book")]
    (into {} (map (fn [sheet] [(get sheet "id") (get-in sheet ["snapshot" "case"])]) (get book "sheets")))
    {"sheet-1" (get snapshot "case")}))

(defn- objects [model]
  (concat
   (for [component (get model "components")] {:kind "组分" :id (get component "id")})
   (for [unit (get model "units")] {:kind "设备" :id (get unit "id")})
   (for [stream (get model "streams")] {:kind "物流" :id (get stream "id")})
   (for [unit (get model "units") port (get unit "ports")]
     {:kind "端口" :owner (get unit "id") :id (get port "id")})))

(defn- exact-key [{:keys [kind owner id]}] [kind owner id])
(defn- fold [x] (when x (.toLowerCase ^String x java.util.Locale/ROOT)))
(defn- folded-key [{:keys [kind owner id]}] [kind (fold owner) (fold id)])
(defn- same-case? [left right]
  (and left right (= (fold (get left "case_id")) (fold (get right "case_id")))))

(defn added-pages [before after]
  (let [existing (set (keys (pages before)))]
    (vec (sort (remove existing (keys (pages after)))))))

(defn historical-page-match [candidates snapshot]
  (let [used (into {} (map (fn [id] [(fold id) id])) (keys (pages snapshot)))]
    (some (fn [id] (when-let [old (get used (fold id))] {:id id :historical-id old})) candidates)))

(defn additions
  "比较图页及案例身份；新图页或更换案例时检查该作用域全部对象。"
  [before after]
  (let [old-pages (pages before)]
    (vec
     (mapcat (fn [[page model]]
               (let [old (get old-pages page)]
                 (let [old-keys (if (same-case? old model) (set (map exact-key (objects old))) #{})]
                   (for [item (objects model) :when (not (contains? old-keys (exact-key item)))]
                     (assoc item :page page :case-id (get model "case_id"))))))
             (sort-by key (pages after))))))

(defn historical-match
  "返回当前新增对象在单个历史快照中的第一个大小写无关匹配。"
  [candidates snapshot]
  (let [scopes (set (map (fn [{:keys [page case-id]}] [page (fold case-id)]) candidates))
        index (into {}
                    (mapcat (fn [[page model]]
                              (let [scope [page (fold (get model "case_id"))]]
                                (when (contains? scopes scope)
                                  (map (fn [item] [[scope (folded-key item)] (:id item)]) (objects model))))))
                    (pages snapshot))]
    (some (fn [{:keys [page case-id] :as item}]
            (when-let [previous (get index [[page (fold case-id)] (folded-key item)])]
              (assoc item :historical-id previous))) candidates)))
