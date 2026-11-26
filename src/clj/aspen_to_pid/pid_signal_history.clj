(ns aspen-to-pid.pid-signal-history
  "同一图纸图页内检查新增信号关系的历史身份，不推断其他图页。")

(defn- fold-id [value]
  (when (string? value) (.toLowerCase ^String value java.util.Locale/ROOT)))

(defn- pages [snapshot]
  (if-let [book (get snapshot "drawing_book")]
    (into {} (map (fn [sheet] [(get sheet "id") (get-in sheet ["snapshot" "pid" "signals"] [])])
                  (get book "sheets")))
    {"sheet-1" (get-in snapshot ["pid" "signals"] [])}))

(defn additions [before after]
  (let [old (pages before)]
    (vec (mapcat (fn [[page signals]]
                   (let [prior (set (map #(get % "id") (get old page [])))]
                     (for [signal signals :when (not (contains? prior (get signal "id")))]
                       {:page page :id (get signal "id")})))
                 (sort-by key (pages after))))))

(defn- pid-pages [snapshot]
  (if-let [book (get snapshot "drawing_book")]
    (into {} (map (fn [sheet] [(get sheet "id") (get-in sheet ["snapshot" "pid"])])
                  (get book "sheets")))
    {"sheet-1" (get snapshot "pid")}))

(defn- readable-history? [pid]
  (or (nil? pid)
      (and (map? pid)
           (case (get pid "schema_version")
             "0.1.0" (not (contains? pid "signals"))
             "0.2.0" (and (vector? (get pid "signals"))
                          (every? #(and (map? %) (string? (get % "id"))) (get pid "signals")))
             "0.3.0" (and (vector? (get pid "signals")) (vector? (get pid "lines"))
                          (every? #(and (map? %) (string? (get % "id"))) (get pid "signals")))
             "0.4.0" (and (vector? (get pid "signals")) (vector? (get pid "lines")) (vector? (get pid "utilities"))
                          (every? #(and (map? %) (string? (get % "id"))) (get pid "signals")))
             false))))

(defn historical-match [candidates snapshot]
  (let [pids (pid-pages snapshot)
        unsupported (some (fn [{:keys [page] :as candidate}]
                            (when-let [[_ pid] (some (fn [[old-page pid]]
                                                       (when (= (fold-id page) (fold-id old-page)) [old-page pid])) pids)]
                              (when-not (readable-history? pid) (assoc candidate :unsupported true)))) candidates)]
    (or unsupported
        (let [relevant-pages (set (map #(fold-id (:page %)) candidates))
              relevant (filter (fn [[page _]] (contains? relevant-pages (fold-id page))) (pages snapshot))
              index (into {} (mapcat (fn [[page signals]]
                                       (map (fn [signal] [[(fold-id page) (fold-id (get signal "id"))]
                                                          (get signal "id")]) signals)) relevant))]
          (some (fn [{:keys [page id] :as candidate}]
                  (when-let [old (get index [(fold-id page) (fold-id id)])]
                    (assoc candidate :historical-id old))) candidates)))))
