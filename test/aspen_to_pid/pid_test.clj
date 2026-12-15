(ns aspen-to-pid.pid-test
  "验证 P&ID 候选与图纸版本和配套表格的关系。"
  (:require [aspen-to-pid.pid :as pid]
            [aspen-to-pid.pid-contract :as contract]
            [aspen-to-pid.store :as store]
            [aspen-to-pid.pid-signal-history :as signal-history]
            [aspen-to-pid.tables :as tables]
            [aspen-to-pid.web :as web]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:private library
  {"symbols" [{"id" "tower" "kind" "distillation-column" "name" "塔" "shape" "rect" "color" "#e5efff" "source" "测试"}
              {"id" "heat" "kind" "heat-exchanger" "name" "换热器" "shape" "ellipse" "color" "#fff1d6" "source" "测试"}
              {"id" "pump" "kind" "pump" "name" "泵" "shape" "ellipse" "color" "#dff4e8" "source" "测试"}
              {"id" "vessel" "kind" "vessel" "name" "容器" "shape" "rect" "color" "#e8e7fc" "source" "测试"}
              {"id" "other" "kind" "other" "name" "其他" "shape" "rect" "color" "#f2f4f6" "source" "测试"}]
   "mapping" {"distillation-column" "tower" "heat-exchanger" "heat" "pump" "pump" "vessel" "vessel" "other" "other"}})

(defn- sample
  "生成带测试案例和图例的图纸快照。"
  []
  (merge library {"case" (json/read-str (slurp (io/file "fixtures/synthetic/fine-methanol-water.json")))
                  "positions" {} "routes" {}}))

(defn- with-database
  "使用独立临时数据库，避免影响用户数据。"
  [f]
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "aspen-tables-test" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try (f (store/open-database! (.getPath (io/file dir "test.sqlite"))))
         (finally (doseq [item (reverse (file-seq dir))] (io/delete-file item true))))))

(defn- code-of
  "提取预期业务异常的错误码。"
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo error (:error/code (ex-data error)))))

(deftest equipment-instrument-binding-is-validated-and-review-protected
  (let [model (get (sample) "case")
        base (pid/proposals {:snapshot {"case" model} :version 1})
        tap {"unit_id" "column-01" "side" "left" "fraction" 0.5 "dx" -80 "dy" 20}
        install (fn [pid anchor] (update pid "items" #(mapv (fn [x] (if (= "i-feed" (get x "id"))
                                                                        (assoc x "equipment_anchor" anchor) x)) %)))
        bound (install base tap)]
    (is (contract/valid-pid? model bound))
    (let [view (tables/project {:id "sample" :version 1 :snapshot (assoc (sample) "pid" bound)})
          row (first (filter #(= "i-feed" (get % "id")) (get-in view [:pid_instruments :rows])))]
      (is (str/starts-with? (get row "stream") "设备 "))
      (is (str/includes? (get row "stream") "column-01")))
    (doseq [bad [(assoc tap "unit_id" "missing") (assoc tap "fraction" 1.1)
                 (assoc tap "dx" 1001) (assoc tap "side" "invalid")]]
      (is (false? (contract/valid-pid? model (install base bad)))))
    (is (false? (contract/valid-pid? model (assoc-in bound ["items" 1 "pfd_anchor"] {"distance" 0.5 "offset" 1}))))
    (let [confirmed (update bound "items" #(mapv (fn [x] (if (= "i-feed" (get x "id"))
                                                              (assoc x "status" "confirmed" "reviewer" "审核") x)) %))
          moved (install confirmed (assoc tap "dx" -90))]
      (is (string? (contract/transition-error {"case" model "pid" confirmed} {"case" model "pid" moved} 1))))))

(deftest pfd-anchors-are-validated-versioned-and-preserve-review-history
  (with-database
    (fn [db]
      (let [base (sample)
            created (store/create-asset! db "drawing" "pfd-anchors" "合成" base "初始")
            change (fn [snapshot id f] (update-in snapshot ["pid" "items"]
                                       #(mapv (fn [item] (if (= id (get item "id")) (f item) item)) %)))
            draft (-> (assoc base "pid" (pid/proposals created))
                      (change "v-feed" #(assoc % "pfd_anchor" {"distance" 0.5 "offset" 0}))
                      (change "i-feed" #(assoc % "pfd_anchor" {"distance" 0.5 "offset" -80} "symbol_code" "FIC")))
            invalid [(change draft "v-feed" #(assoc-in % ["pfd_anchor" "distance"] 1.1))
                     (change draft "v-feed" #(assoc-in % ["pfd_anchor" "offset"] 1))
                     (change draft "i-feed" #(assoc-in % ["pfd_anchor" "offset"] -1001))
                     (change draft "i-feed" #(assoc % "symbol_code" "非法符号"))
                     (change draft "v-feed" #(assoc % "stream_id" "missing"))]]
        (doseq [bad invalid]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "pfd-anchors" 1 bad "非法")))))
        (is (= 2 (:version (store/save-version! db "drawing" "pfd-anchors" 1 draft "绑定候选"))))
        (let [decided (change draft "v-feed" #(assoc % "status" "confirmed" "reviewer" "测试"))]
          (is (= 3 (:version (store/save-version! db "drawing" "pfd-anchors" 2 decided "审核"))))
          (let [moved (change decided "v-feed" #(assoc-in % ["pfd_anchor" "distance"] 0.7))
                reset (change moved "v-feed" #(assoc % "status" "needs-review" "reviewer" nil))]
            (is (= :invalid (code-of #(store/save-version! db "drawing" "pfd-anchors" 3 moved "跳过复核"))))
            (is (= :invalid (code-of #(store/save-version! db "drawing" "pfd-anchors" 3
                                      (change reset "v-feed" (fn [item] (dissoc item "pfd_anchor"))) "移除绑定"))))
            (is (= 4 (:version (store/save-version! db "drawing" "pfd-anchors" 3 reset "拖动并待复核"))))
            (is (= 0.7 (get-in (store/get-version db "drawing" "pfd-anchors" 4)
                               [:snapshot "pid" "items" 0 "pfd_anchor" "distance"])))))))))


(deftest candidate-symbol-reference-is-validated-and-versioned
  (with-database
    (fn [db]
      (let [base (sample)
            created (store/create-asset! db "drawing" "pid-symbol" "合成" base "初始")
            draft (assoc base "pid" (pid/proposals created))
            change (fn [snapshot id f]
                     (update-in snapshot ["pid" "items"]
                                #(mapv (fn [item] (if (= id (get item "id")) (f item) item)) %)))
            with-symbol (change draft "v-feed" #(assoc % "symbol" {"file" 1 "name" "球阀"}))]
        (doseq [bad [(change draft "v-feed" #(assoc % "symbol" {"file" 3 "name" "球阀"}))
                     (change draft "v-feed" #(assoc % "symbol" {"file" 1}))
                     (change draft "v-feed" #(assoc % "symbol" {"file" 1 "name" ""}))
                     (change draft "v-feed" #(assoc % "symbol" "球阀"))]]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-symbol" 1 bad "非法图形")))))
        (is (= 2 (:version (store/save-version! db "drawing" "pid-symbol" 1 with-symbol "换用球阀图形"))))
        (is (= {"file" 1 "name" "球阀"}
               (get-in (store/get-version db "drawing" "pid-symbol" 2) [:snapshot "pid" "items" 0 "symbol"])))
        (let [confirmed (change with-symbol "v-feed" #(assoc % "status" "confirmed" "reviewer" "测试"))]
          (is (= 3 (:version (store/save-version! db "drawing" "pid-symbol" 2 confirmed "审核"))))
          (let [changed (change confirmed "v-feed" #(assoc % "symbol" {"file" 2 "name" "球阀"}))
                reset (change changed "v-feed" #(assoc % "status" "needs-review" "reviewer" nil))]
            (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-symbol" 3 changed "改图形不确认"))))
            (is (= 4 (:version (store/save-version! db "drawing" "pid-symbol" 3 reset "改图形并待复核"))))))))))


(deftest explicit-signal-drafts-are-versioned-and-cannot-be-silently-rewritten
  (with-database
    (fn [db]
      (let [base (sample) created (store/create-asset! db "drawing" "pid-signal" "合成" base "初始")
            old (assoc base "pid" (pid/proposals created))
            signal {"id" "signal-1" "source_id" "i-feed" "target_id" "v-feed"
                    "basis" "合成测试依据" "state" "draft" "withdrawal_basis" nil}
            with-signal (-> old (assoc-in ["pid" "schema_version"] "0.2.0") (assoc-in ["pid" "signals"] [signal]))]
        (store/save-version! db "drawing" "pid-signal" 1 old "候选")
        (doseq [bad [(assoc-in with-signal ["pid" "signals" 0 "basis"] " ")
                     (assoc-in with-signal ["pid" "signals" 0 "source_id"] "missing")
                     (assoc-in with-signal ["pid" "signals" 0 "target_id"] "i-feed")
                     (assoc-in with-signal ["pid" "signals" 0 "state"] "confirmed")
                     (update-in with-signal ["pid" "signals"] conj (assoc signal "id" "SIGNAL-1"))
                     (update-in with-signal ["pid" "signals"] conj (assoc signal "id" "signal-2"))]]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-signal" 2 bad "非法")))))
        (let [simultaneous-decision (-> with-signal
                                        (assoc-in ["pid" "items" 0 "status"] "confirmed")
                                        (assoc-in ["pid" "items" 0 "reviewer"] "未认证人员"))]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-signal" 2 simultaneous-decision "关系与决定同时提交")))))
        (is (= 3 (:version (store/save-version! db "drawing" "pid-signal" 2 with-signal "明确关系草稿"))))
        (let [report (:evidence (store/get-drawing-evidence db "pid-signal" 3))]
          (is (= "1.18.0" (get report "report_version")))
          (is (= "blocked" (get report "gate")))
          (is (some #(and (= "PID_SIGNAL_REVIEW_PENDING" (get % "code")) (= "signal-1" (get % "entity"))) (get report "issues")))
          (is (= signal (get-in report ["pages" 0 "signal_relations" 0]))))
        (doseq [bad [(assoc-in with-signal ["pid" "schema_version"] "0.1.0")
                     (assoc-in with-signal ["pid" "signals"] [])
                     (assoc-in with-signal ["pid" "signals" 0 "basis"] "擅自改写")
                     (-> with-signal (assoc-in ["pid" "items" 0 "status"] "rejected")
                         (assoc-in ["pid" "items" 0 "reviewer"] "测试"))]]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-signal" 3 bad "非法")))))
        (let [withdrawn (-> with-signal (assoc-in ["pid" "signals" 0 "state"] "withdrawn")
                            (assoc-in ["pid" "signals" 0 "withdrawal_basis"] "合成撤回依据"))]
          (is (= 4 (:version (store/save-version! db "drawing" "pid-signal" 3 withdrawn "撤回"))))
          (let [report (:evidence (store/get-drawing-evidence db "pid-signal" 4))]
            (is (not-any? #(= "PID_SIGNAL_REVIEW_PENDING" (get % "code")) (get report "issues")))
            (is (= "withdrawn" (get-in report ["pages" 0 "signal_relations" 0 "state"]))))
          (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-signal" 4 with-signal "复用撤回项"))))
          (is (= "draft" (get-in (store/get-version db "drawing" "pid-signal" 3) [:snapshot "pid" "signals" 0 "state"])))
          (is (= "withdrawn" (get-in (store/get-version db "drawing" "pid-signal" 4) [:snapshot "pid" "signals" 0 "state"])))
          (is (= 5 (:version (store/restore-version! db "drawing" "pid-signal" 4 2 "恢复旧候选"))))
          (let [reuse (assoc-in with-signal ["pid" "signals" 0 "id"] "SIGNAL-1")]
            (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-signal" 5 reuse "复用历史身份"))))
            (is (= 5 (:head_version (store/get-version db "drawing" "pid-signal" 5))))))))))


(deftest explicit-signal-details-require-basis-and-preserve-history
  (with-database
    (fn [db]
      (let [base (sample)
            created (store/create-asset! db "drawing" "signal-details" "合成" base "初始")
            candidates (assoc base "pid" (pid/proposals created))
            details {"signal_type" "4-20 mA" "source_terminal" "AI-1" "target_terminal" nil "basis" "合成接点表"}
            signal {"id" "sig-detail" "source_id" "i-feed" "target_id" "v-feed"
                    "basis" "合成关系依据" "state" "draft" "withdrawal_basis" nil "details" details}
            draft (-> candidates (assoc-in ["pid" "schema_version"] "0.2.0")
                      (assoc-in ["pid" "signals"] [signal]))]
        (store/save-version! db "drawing" "signal-details" 1 candidates "候选")
        (doseq [bad-details [(assoc details "basis" " ") (dissoc details "basis")
                             (assoc details "signal_type" 123) (assoc details "extra" "x")
                             (assoc details "signal_type" nil "source_terminal" nil)
                             (assoc details "source_terminal" (apply str (repeat 101 "x")))]]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "signal-details" 2
                                                         (assoc-in draft ["pid" "signals" 0 "details"] bad-details) "非法详情")))))
        (is (= 3 (:version (store/save-version! db "drawing" "signal-details" 2 draft "详情草稿"))))
        (doseq [bad [(assoc-in draft ["pid" "signals" 0 "details" "source_terminal"] "AI-2")
                     (update-in draft ["pid" "signals" 0] dissoc "details")]]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "signal-details" 3 bad "改写详情")))))
        (let [row (first (:rows (:pid_signals (tables/project (store/get-version db "drawing" "signal-details" 3)))))
              report (:evidence (store/get-drawing-evidence db "signal-details" 3))
              withdrawn (-> draft (assoc-in ["pid" "signals" 0 "state"] "withdrawn")
                            (assoc-in ["pid" "signals" 0 "withdrawal_basis"] "合成撤回"))]
          (is (= "4-20 mA" (get row "signal_type")))
          (is (= "AI-1 → 待定" (get row "terminals")))
          (is (nil? (get row "target_terminal")))
          (is (= "合成接点表" (get row "details_basis")))
          (is (nil? (get row "engineering_review")))
          (let [handler (web/handler db)
                result (handler {:request-method :get :uri "/api/drawings/signal-details/versions/3/tables.xlsx"})]
            (is (= 200 (:status result)))
            (with-open [book (org.apache.poi.xssf.usermodel.XSSFWorkbook. (:body result))]
              (let [sheet (.getSheet book "信号关系草稿") row (.getRow sheet 4)]
                (is (= "4-20 mA" (.getStringCellValue (.getCell row 6))))
                (is (= "AI-1 → 待定" (.getStringCellValue (.getCell row 7))))
                (is (= "合成接点表" (.getStringCellValue (.getCell row 10))))
                (is (= "待定" (.getStringCellValue (.getCell row 11)))))))
          (is (some #(= "PID_SIGNAL_REVIEW_PENDING" (get % "code")) (get report "issues")))
          (is (= 4 (:version (store/save-version! db "drawing" "signal-details" 3 withdrawn "撤回"))))
          (is (= details (get-in (store/get-version db "drawing" "signal-details" 4) [:snapshot "pid" "signals" 0 "details"])))
          (is (= details (get-in (store/get-version db "drawing" "signal-details" 3) [:snapshot "pid" "signals" 0 "details"]))))))))

(deftest signal-changes-invalidate-previous-candidate-decisions
  (with-database
    (fn [db]
      (let [base (sample) created (store/create-asset! db "drawing" "pid-signal-review" "合成" base "初始")
            draft (assoc base "pid" (pid/proposals created))
            decided (-> draft (assoc-in ["pid" "items" 0 "status"] "confirmed")
                        (assoc-in ["pid" "items" 0 "reviewer"] "未认证人员"))
            signal {"id" "s-review" "source_id" "i-feed" "target_id" "v-feed"
                    "basis" "合成依据" "state" "draft" "withdrawal_basis" nil}
            changed (-> decided (assoc-in ["pid" "schema_version"] "0.2.0") (assoc-in ["pid" "signals"] [signal]))
            reset-target (-> changed (assoc-in ["pid" "items" 0 "status"] "needs-review")
                             (assoc-in ["pid" "items" 0 "reviewer"] nil))]
        (store/save-version! db "drawing" "pid-signal-review" 1 draft "候选")
        (store/save-version! db "drawing" "pid-signal-review" 2 decided "决定")
        (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-signal-review" 3 changed "绕过复核"))))
        (is (= 4 (:version (store/save-version! db "drawing" "pid-signal-review" 3 reset-target "关系草稿"))))
        (let [redecided (-> reset-target (assoc-in ["pid" "items" 0 "status"] "confirmed")
                            (assoc-in ["pid" "items" 0 "reviewer"] "未认证人员"))
              withdrawn (-> redecided (assoc-in ["pid" "signals" 0 "state"] "withdrawn")
                            (assoc-in ["pid" "signals" 0 "withdrawal_basis"] "撤回依据"))
              reset-again (-> withdrawn (assoc-in ["pid" "items" 0 "status"] "needs-review")
                              (assoc-in ["pid" "items" 0 "reviewer"] nil))]
          (store/save-version! db "drawing" "pid-signal-review" 4 redecided "再次决定")
          (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-signal-review" 5 withdrawn "撤回绕过复核"))))
          (is (= 6 (:version (store/save-version! db "drawing" "pid-signal-review" 5 reset-again "撤回并待复核"))))
          (is (= "confirmed" (get-in (store/get-version db "drawing" "pid-signal-review" 5) [:snapshot "pid" "items" 0 "status"])))
          (is (= "needs-review" (get-in (store/get-version db "drawing" "pid-signal-review" 6) [:snapshot "pid" "items" 0 "status"]))))))))

(deftest concurrent-signal-saves-are-version-checked
  (with-database
    (fn [db]
      (let [base (sample) created (store/create-asset! db "drawing" "signal-race" "合成" base "初始")
            old (assoc base "pid" (pid/proposals created))
            _ (store/save-version! db "drawing" "signal-race" 1 old "候选")
            other (store/open-database! (:path db)) start (promise)
            build (fn [id] (-> old (assoc-in ["pid" "schema_version"] "0.2.0")
                               (assoc-in ["pid" "signals"] [{"id" id "source_id" "i-feed" "target_id" "v-feed"
                                                               "basis" "合成依据" "state" "draft" "withdrawal_basis" nil}])))
            save (fn [target id] @start
                   (try (:version (store/save-version! target "drawing" "signal-race" 2 (build id) "并发"))
                        (catch clojure.lang.ExceptionInfo error (:error/code (ex-data error)))))
            first-save (future (save db "signal-a")) second-save (future (save other "signal-b"))]
        (deliver start true)
        (is (= #{3 :conflict} #{@first-save @second-save}))
        (is (= 1 (count (get-in (store/get-version db "drawing" "signal-race" 3) [:snapshot "pid" "signals"]))))
        (is (= [3 2 1] (mapv :version (store/list-versions db "drawing" "signal-race"))))))))

(deftest signal-history-refuses-unreadable-relevant-formats
  (let [candidates [{:page "sheet-1" :id "new"}]
        old {"pid" {"schema_version" "0.1.0" "items" []}}
        future {"pid" {"schema_version" "0.3.0" "items" [] "signals" []}}
        malformed {"pid" {"schema_version" "0.2.0" "items" [] "signals" 1}}
        book (assoc-in {} ["drawing_book" "sheets"]
                       [(hash-map "id" "sheet-1" "snapshot" old)
                        (hash-map "id" "other" "snapshot" malformed)])]
    (is (nil? (signal-history/historical-match candidates old)))
    (is (:unsupported (signal-history/historical-match candidates future)))
    (is (:unsupported (signal-history/historical-match candidates malformed)))
    (is (nil? (signal-history/historical-match candidates book)))
    (is (:unsupported (signal-history/historical-match [{:page "OTHER" :id "x"}] book)))))

(deftest candidate-generation
  (let [version {:id "p1" :version 1 :head_version 1 :snapshot (sample)}
        draft (pid/proposals version)]
    (is (= 10 (count (get draft "items"))))
    (is (= #{"valve" "instrument"} (set (map #(get % "kind") (get draft "items")))))
    (is (every? #(and (= "proposed" (get % "status")) (nil? (get % "tag")) (nil? (get % "reviewer"))) (get draft "items")))))

(deftest versioned-review-and-tables
  (with-database
    (fn [db]
      (let [original (sample)
            created (store/create-asset! db "drawing" "p1" "P&ID 测试" original "初始")
            draft (pid/proposals created)
            saved (-> original (assoc "pid" draft) (assoc-in ["pid" "items" 0 "tag"] "HV-101"))
            confirmed (-> saved (assoc-in ["pid" "items" 0 "status"] "confirmed")
                          (assoc-in ["pid" "items" 0 "reviewer"] "工程师 A")
                          (assoc-in ["pid" "items" 1 "status"] "rejected")
                          (assoc-in ["pid" "items" 1 "reviewer"] "工程师 A"))
            handler (web/handler db)
            request (fn [path] (handler {:request-method :get :uri path}))]
        (is (= 200 (:status (request "/api/drawings/p1/versions/1/pid-candidates"))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "p1" 1 (assoc-in saved ["pid" "source_version"] 9) "基线错误"))))
        (store/save-version! db "drawing" "p1" 1 saved "生成候选")
        (is (= 409 (:status (request "/api/drawings/p1/versions/1/pid-candidates"))))
        (is (= 409 (:status (request "/api/drawings/p1/versions/2/pid-candidates"))))
        (store/save-version! db "drawing" "p1" 2 confirmed "确认候选")
        (let [view (tables/project (store/get-version db "drawing" "p1" 3))]
          (is (= 5 (count (get-in view [:pid_valves :rows]))))
          (is (= 5 (count (get-in view [:pid_instruments :rows]))))
          (is (= "HV-101" (get-in view [:pid_valves :rows 0 "tag"])))
          (is (= "已确认候选" (get-in view [:pid_valves :rows 0 "status"])))
          (is (nil? (get-in view [:pid_instruments :rows 0 "specification"]))))
        (is (= 200 (:status (request "/api/drawings/p1/versions/3/tables/pid-valves/csv"))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "p1" 3 (dissoc confirmed "pid") "丢失候选"))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "p1" 3 (update-in confirmed ["pid" "items"] subvec 1) "删除候选"))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "p1" 3 (assoc-in confirmed ["pid" "source_version"] 2) "篡改基线"))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "p1" 3 (assoc-in confirmed ["case" "units" 0 "name"] "新塔") "工艺变化"))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "p1" 3 (assoc-in confirmed ["pid" "items" 0 "function"] "已改功能") "绕过复核"))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "p1" 3 (assoc-in confirmed ["pid" "items" 1 "function"] "已改功能") "拒绝项绕过复核"))))
        (let [invalidated (-> confirmed (assoc-in ["case" "units" 0 "name"] "新塔")
                              (assoc-in ["pid" "items" 0 "status"] "needs-review")
                              (assoc-in ["pid" "items" 0 "reviewer"] nil)
                              (assoc-in ["pid" "items" 1 "status"] "needs-review")
                              (assoc-in ["pid" "items" 1 "reviewer"] nil))]
          (is (= 4 (:version (store/save-version! db "drawing" "p1" 3 invalidated "待复核"))))
          (is (= "confirmed" (get-in (store/get-version db "drawing" "p1" 3) [:snapshot "pid" "items" 0 "status"])))
          (is (= "needs-review" (get-in (store/get-version db "drawing" "p1" 4) [:snapshot "pid" "items" 0 "status"])))
          (is (= "needs-review" (get-in (store/get-version db "drawing" "p1" 4) [:snapshot "pid" "items" 1 "status"]))))))))

(deftest review-decision-requires-saved-unchanged-candidate
  (with-database
    (fn [db]
      (let [base (sample)
            created (store/create-asset! db "drawing" "pid-baseline" "审核基线" base "初始")
            draft (assoc base "pid" (pid/proposals created))
            decide (fn [snapshot status]
                     (-> snapshot (assoc-in ["pid" "items" 0 "status"] status)
                         (assoc-in ["pid" "items" 0 "reviewer"] "未认证测试人")))]
        (doseq [status ["confirmed" "rejected"]]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-baseline" 1 (decide draft status) "尚无候选基线")))))
        (is (= 1 (:version (store/get-version db "drawing" "pid-baseline" nil))))
        (store/save-version! db "drawing" "pid-baseline" 1 draft "保存候选")
        (let [changed (assoc-in draft ["pid" "items" 0 "function"] "人工修改功能")
              extra (assoc (first (get-in draft ["pid" "items"])) "id" "new-candidate" "status" "confirmed" "reviewer" "测试")
              added (update-in draft ["pid" "items"] conj extra)]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-baseline" 2 (decide changed "confirmed") "变更时直接确认"))))
          (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-baseline" 2 added "新候选直接确认"))))
          (is (= 2 (:version (store/get-version db "drawing" "pid-baseline" nil))))
          (store/save-version! db "drawing" "pid-baseline" 2 changed "保存字段")
          (is (= 4 (:version (store/save-version! db "drawing" "pid-baseline" 3 (decide changed "confirmed") "记录决定"))))
          (is (= "proposed" (get-in (store/get-version db "drawing" "pid-baseline" 3) [:snapshot "pid" "items" 0 "status"])))
          (is (= "confirmed" (get-in (store/get-version db "drawing" "pid-baseline" 4) [:snapshot "pid" "items" 0 "status"]))))))))

(deftest all-decisions-reset-after-process-change
  (with-database
    (fn [db]
      (let [base (sample)
            created (store/create-asset! db "drawing" "pid-reimport" "测试" base "初始")
            draft (assoc base "pid" (pid/proposals created))
            _ (store/save-version! db "drawing" "pid-reimport" 1 draft "生成")
            reviewed (-> draft (assoc-in ["pid" "items" 0 "status"] "confirmed")
                         (assoc-in ["pid" "items" 0 "reviewer"] "测试")
                         (assoc-in ["pid" "items" 2 "status"] "rejected")
                         (assoc-in ["pid" "items" 2 "reviewer"] "测试"))
            _ (store/save-version! db "drawing" "pid-reimport" 2 reviewed "模拟审核")
            changed (-> reviewed (assoc-in ["case" "streams" 0 "temperature_k"] 300)
                        (assoc-in ["pid" "items" 0 "status"] "needs-review")
                        (assoc-in ["pid" "items" 0 "reviewer"] nil))
            reset-all (-> changed (assoc-in ["pid" "items" 2 "status"] "needs-review")
                          (assoc-in ["pid" "items" 2 "reviewer"] nil))]
        (is (not= (get-in reviewed ["pid" "items" 0 "stream_id"]) (get-in reviewed ["pid" "items" 2 "stream_id"])))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-reimport" 3 changed "仅重置相关候选"))))
        (is (= 4 (:version (store/save-version! db "drawing" "pid-reimport" 3 reset-all "全部退回复核"))))))))

(deftest invalid-candidates-rejected
  (with-database
    (fn [db]
      (let [base (sample)
            draft (pid/proposals {:version 1 :snapshot base})
            no-reviewer (assoc-in draft ["items" 0 "status"] "confirmed")
            unknown-stream (assoc-in draft ["items" 0 "stream_id"] "missing")]
        (is (= :invalid (code-of #(store/create-asset! db "drawing" "bad1" "错误" (assoc base "pid" no-reviewer) ""))))
        (is (= :invalid (code-of #(store/create-asset! db "drawing" "bad2" "错误" (assoc base "pid" unknown-stream) ""))))
        (is (= :invalid (code-of #(store/create-asset! db "drawing" "bad3" "错误" (assoc base "pid" "invalid") ""))))))))
(deftest line-fields-are-versioned-and-cannot-be-downgraded
  (with-database
    (fn [db]
      (let [base (sample)
            created (store/create-asset! db "drawing" "pid-lines" "合成" base "初始")
            with-lines (fn [snapshot lines]
                         (-> snapshot (assoc "pid" (pid/proposals created))
                             (assoc-in ["pid" "schema_version"] "0.3.0")
                             (assoc-in ["pid" "signals"] [])
                             (assoc-in ["pid" "lines"] lines)))
            valid-line {"stream_id" "feed" "fluid_code" "ME" "dn" "50" "basis" "管道表 V1"}
            draft (with-lines base [valid-line])
            invalid [;; 缺依据
                     (with-lines base [(dissoc valid-line "basis")])
                     ;; 未知物流
                     (with-lines base [(assoc valid-line "stream_id" "missing")])
                     ;; 全部字段为空
                     (with-lines base [{"stream_id" "feed" "basis" "依据"}])
                     ;; 同一物流重复
                     (with-lines base [valid-line valid-line])
                     ;; 超长字段
                     (with-lines base [(assoc valid-line "dn" (apply str (repeat 101 "5")))])]]
        (doseq [bad invalid]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-lines" 1 bad "非法")))))
        (is (= 2 (:version (store/save-version! db "drawing" "pid-lines" 1 draft "录入管线号字段"))))
        (is (= "ME" (get-in (store/get-version db "drawing" "pid-lines" 2) [:snapshot "pid" "lines" 0 "fluid_code"])))
        ;; 修改字段须保留 0.3.0；降级或清空被拒绝
        (let [downgraded (-> draft (assoc-in ["pid" "schema_version"] "0.2.0") (update "pid" dissoc "lines"))
              cleared (assoc-in draft ["pid" "lines"] [])]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-lines" 2 downgraded "降级"))))
          (is (= 3 (:version (store/save-version! db "drawing" "pid-lines" 2 cleared "清除字段"))))
          (is (= [] (get-in (store/get-version db "drawing" "pid-lines" 3) [:snapshot "pid" "lines"]))))))))

(deftest utility-flags-are-versioned-and-cannot-be-downgraded
  (with-database
    (fn [db]
      (let [base (sample)
            created (store/create-asset! db "drawing" "pid-utilities" "合成" base "初始")
            with-utilities (fn [snapshot utilities]
                             (-> snapshot (assoc "pid" (pid/proposals created))
                                 (assoc-in ["pid" "schema_version"] "0.4.0")
                                 (assoc-in ["pid" "signals"] [])
                                 (assoc-in ["pid" "lines"] [])
                                 (assoc-in ["pid" "utilities"] utilities)))
            valid {"id" "ut-1" "fluid_code" "CW" "unit_id" "exchanger-01" "basis" "公用工程条件表" "position" nil}
            draft (with-utilities base [valid])
            invalid [;; 缺依据
                     (with-utilities base [(dissoc valid "basis")])
                     ;; 未知设备
                     (with-utilities base [(assoc valid "unit_id" "missing")])
                     ;; 非法介质代号
                     (with-utilities base [(assoc valid "fluid_code" "冷却水!")])
                     ;; ID 重复
                     (with-utilities base [valid valid])]]
        (doseq [bad invalid]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-utilities" 1 bad "非法")))))
        (is (= 2 (:version (store/save-version! db "drawing" "pid-utilities" 1 draft "录入公用工程候选"))))
        (is (= "CW" (get-in (store/get-version db "drawing" "pid-utilities" 2) [:snapshot "pid" "utilities" 0 "fluid_code"])))
        (let [downgraded (-> draft (assoc-in ["pid" "schema_version"] "0.3.0") (update "pid" dissoc "utilities"))]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-utilities" 2 downgraded "降级")))))))))

(deftest proposed-utility-pipes-are-validated
  (let [model (get (sample) "case")
        pipe {"id" "ut-cws" "fluid_code" "CWS" "unit_id" "exchanger-01" "basis" "典型候选，待核对"
              "position" nil "direction" "supply" "tap" {"side" "right" "fraction" 0.75}}
        pid {"schema_version" "0.4.0" "source_version" 1 "items" [] "signals" [] "lines" [] "utilities" [pipe]}]
    (is (contract/valid-pid? model pid))
    (is (contract/valid-pid? model (assoc-in pid ["utilities" 0 "position"] {"x" 42 "y" 100})))
    (doseq [bad [(dissoc pipe "tap") (assoc pipe "direction" "unknown")
                 (assoc-in pipe ["tap" "fraction"] 1.5) (assoc-in pipe ["tap" "side"] "invalid")]]
      (is (not (contract/valid-pid? model (assoc pid "utilities" [bad])))))))

(deftest relief-candidates-require-explicit-protected-device-and-offset
  (let [model (get (sample) "case")
        relief {"id" "psv-candidate" "fluid_code" "PSV" "unit_id" "column-01" "basis" "典型候选，待审核"
                "position" nil "direction" "return" "tap" {"side" "top" "fraction" 0.5}
                "kind" "relief" "valve_offset" {"x" -130 "y" -180}}
        pid {"schema_version" "0.4.0" "source_version" 1 "items" [] "signals" [] "lines" [] "utilities" [relief]}]
    (is (contract/valid-pid? model pid))
    (is (contract/valid-pid? model (assoc-in pid ["utilities" 0 "tag"] "PSV-101")))
    (is (not (contract/valid-pid? model (assoc pid "utilities" [(assoc relief "tag" "PSV-101")
                                                                     (assoc relief "id" "other" "tag" "psv-101")]))))
    (let [view (tables/project {:id "sample" :version 1 :snapshot (assoc (sample) "pid" pid)})
          row (first (filter #(= "pid-relief:psv-candidate" (get % "id")) (get-in view [:pid_valves :rows])))]
      (is (= "安全阀（泄放候选）" (get row "function")))
      (is (= "待审核" (get row "status")))
      (is (str/includes? (get row "stream") "column-01")))
    (doseq [bad [(dissoc relief "valve_offset") (assoc relief "unit_id" "missing")
                 (assoc relief "direction" "supply") (assoc-in relief ["valve_offset" "x"] 1001)]]
      (is (not (contract/valid-pid? model (assoc pid "utilities" [bad])))))))

(deftest utility-valves-require-an-existing-directed-utility
  (let [model (get (sample) "case")
        utility {"id" "ut-cws" "fluid_code" "CWS" "unit_id" "exchanger-01" "basis" "待工程核对"
                 "position" nil "direction" "supply" "tap" {"side" "right" "fraction" 0.75}}
        valve {"id" "cv" "kind" "valve" "stream_id" "utility:ut-cws" "function" "调节阀" "tag" nil
               "status" "proposed" "reviewer" nil "note" "候选" "position" nil
               "pfd_anchor" {"distance" 0.5 "offset" 0}}
        pid {"schema_version" "0.4.0" "source_version" 1 "items" [valve] "signals" [] "lines" [] "utilities" [utility]}]
    (is (contract/valid-pid? model pid))
    (is (not (contract/valid-pid? model (assoc pid "utilities" []))))
    (is (not (contract/valid-pid? model (assoc-in pid ["items" 0 "stream_id"] "utility:missing"))))
    (is (not (contract/valid-pid? model (assoc-in pid ["utilities" 0] (dissoc utility "direction" "tap")))))))

(deftest candidate-specifications-require-basis-and-invalidate-review
  (with-database
    (fn [db]
      (let [base (sample)
            created (store/create-asset! db "drawing" "pid-spec" "候选" base "初始")
            pid (pid/proposals created)
            draft (-> base (assoc "pid" pid)
                      (assoc-in ["pid" "items" 1 "specification"] "量程 0–1 MPa（绝压）")
                      (assoc-in ["pid" "items" 1 "specification_basis"] "工艺条件单"))
            reviewed (-> draft (assoc-in ["pid" "items" 1 "status"] "confirmed")
                         (assoc-in ["pid" "items" 1 "reviewer"] "工程师"))]
        (store/save-version! db "drawing" "pid-spec" 1 draft "填写候选")
        (store/save-version! db "drawing" "pid-spec" 2 reviewed "确认")
        (let [result (tables/project (store/get-version db "drawing" "pid-spec" 3))]
          (is (= "量程 0–1 MPa（绝压）" (get-in result [:pid_instruments :rows 0 "specification"])))
          (is (= "工艺条件单" (get-in result [:pid_instruments :rows 0 "specification_basis"]))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-spec" 3
                       (assoc-in reviewed ["pid" "items" 1 "specification"] "量程 0–2 MPa") "未复核"))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "pid-spec" 3
                       (assoc-in reviewed ["pid" "items" 1 "specification_basis"] nil) "缺少依据"))))
        (let [revised (-> reviewed (assoc-in ["pid" "items" 1 "specification"] "量程 0–2 MPa")
                          (assoc-in ["pid" "items" 1 "status"] "needs-review")
                          (assoc-in ["pid" "items" 1 "reviewer"] nil))]
          (is (= 4 (:version (store/save-version! db "drawing" "pid-spec" 3 revised "待复核"))))
          (is (= "confirmed" (get-in (store/get-version db "drawing" "pid-spec" 3) [:snapshot "pid" "items" 1 "status"])))
          (is (= "needs-review" (get-in (store/get-version db "drawing" "pid-spec" 4) [:snapshot "pid" "items" 1 "status"]))))))))

