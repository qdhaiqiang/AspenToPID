(ns aspen-to-pid.design-review-test
  (:require [aspen-to-pid.design-review :as design]
            [aspen-to-pid.review-events :as events]
            [aspen-to-pid.evidence-test :as fixtures]
            [aspen-to-pid.professional-review-test :as sample]
            [aspen-to-pid.professional-review :as pro]
            [aspen-to-pid.store :as store]
            [aspen-to-pid.review-excel :as xlsx]
            [clojure.test :refer [deftest is]]
            [next.jdbc :as jdbc]))

(deftest applicability
  (let [profile (-> sample/profile (assoc :standards ["STD-19" "STD-13"])
                    (update :professional merge {:industry "fine" :td24 "yes" :pressureMode "vacuum"
                                                 :flammable "yes" :solvent "yes" :sif "yes" :major "yes"}))
        run (fn [p] (pro/evaluate sample/catalog sample/model sample/pid p "pid"))
        tasks (fn [p] (set (map :rule (:tasks (run p)))))]
    (is (pro/valid? (:professional profile)))
    (is (every? (tasks profile) ["AQ-VAC" "AQ-MON" "AQ-HOT" "AQ-SOL" "AQ-PID" "AQ-SRS" "AQ-MOC" "AQ-PACK" "AQ-AIR" "AQ-TRIP" "AQ-GAS" "AQ-FLARE"]))
    (doseq [[k v rule] [[:industry "chemical" "AQ-MON"] [:solvent "no" "AQ-SOL"]
                        [:pressureMode "positive" "AQ-VAC"] [:flammable "no" "AQ-VAC"]
                        [:td24 "no" "AQ-HOT"] [:sif "no" "AQ-SRS"] [:major "no" "AQ-MOC"]]]
      (is (not ((tasks (assoc-in profile [:professional k] v)) rule))))
    (is (some #(and (= "AQ-HOT" (:rule %)) (:gap %)) (:tasks (run (update profile :professional dissoc :td24)))))
    (is (not ((tasks sample/profile) "AQ-MON")))))

(deftest level-pairing
  (let [p {:items [{:id "lic" :kind "instrument" :symbol_code "LIC" :equipment_anchor {:unit_id "reflux-drum-01"}}
                   {:id "v" :kind "valve" :stream_id "distillate" :function "塔顶产品阀"}
                   {:id "r" :kind "valve" :stream_id "reflux" :function "回流阀"}]
           :signals [{:source_id "lic" :target_id "v" :state "draft"}]}
        profile (assoc-in sample/profile [:professional :inventory] "reflux")
        checks (:checks (pro/evaluate sample/catalog sample/model p profile "pid"))]
    (let [unwired (-> p (assoc :signals []) (update :items #(mapv (fn [item] (assoc item :status "proposed")) %)))
          candidate (:level (pro/evaluate sample/catalog sample/model unwired profile "pid"))
          after (pro/append-level unwired candidate profile "demo")]
      (is (= {:source_id "lic" :target_id "r" :rule "TD-L"} candidate))
      (is (nil? (:level (pro/evaluate sample/catalog sample/model after profile "pid"))))
      (is (nil? (:level (pro/evaluate sample/catalog sample/model (assoc-in unwired [:items 0 :status] "rejected") profile "pid")))))
    (is (some #(and (= "TD-D" (:id %)) (= "pass" (:status %))) checks))
    (is (some #(and (= "TD-L" (:id %)) (= "blocker" (:severity %))) checks))))

(deftest register-identity
  (let [sheet {"id" "s1" "snapshot" {"case" {"units" [{"id" "T" "tag" "T1"}]}
                                     "pid" {"interlocks" [{"id" "tr" "effects" [{"id" "v"} {"id" "p"}]}]}}}
        model {"drawing_book" {"sheets" [sheet (-> sheet (assoc "id" "s2") (assoc-in ["snapshot" "case" "units" 0 "tag"] "T2"))]}}
        rows (design/register model) compare-rows #(design/compare-register rows %)]
    (is (some #(= "REGISTER_CONFLICT" (:code %)) (:issues (design/inspect model))))
    (is (zero? (:count (compare-rows (update-in rows [1 "fields" "effects"] #(vec (reverse %)))))))
    (is (= 1 (:count (compare-rows (pop rows)))))
    (is (= "重复" (get-in (compare-rows (conj rows (first rows))) [:differences 0 :reason])))
    (is (= "tag" (get-in (compare-rows (assoc-in rows [0 "fields" "tag"] "T3")) [:differences 0 :changes 0 :field])))))

(deftest workbook-exchange
  (let [rows [{"table" "lines" "id" "001" "sheet" "s" "fields" {"tag" "0001" "from" {"unit_id" "x"}
              "temperature_k" 123.45678901234567 "pressure_pa_abs" nil "pipe_class" "中文"}}
              {"table" "causes" "id" "1" "sheet" "s" "fields" {"tag" "=A1" "effects" [{"id" "p"}]}}]
        base {"version" 1 "snapshot" "s1" "rows" rows}
        bytes (xlsx/export-book base)]
    (is (= base (xlsx/import-book base bytes)))
    (is (thrown? Exception (xlsx/import-book (assoc base "snapshot" "s2") bytes)))
    (is (thrown? Exception (xlsx/import-book base (byte-array 5))))
    (with-open [book (org.apache.poi.xssf.usermodel.XSSFWorkbook. (java.io.ByteArrayInputStream. bytes))
                out (java.io.ByteArrayOutputStream.)]
      (.setCellFormula (.getCell (.getRow (.getSheet book "管线表") 1) 2) "1+1")
      (.write book out)
      (is (thrown? Exception (xlsx/import-book base (.toByteArray out)))))))

(deftest version-bound-workflow
  (let [db (store/open-database! (.getPath (doto (java.io.File/createTempFile "project-qc" ".sqlite") (.deleteOnExit))))
        ready (#'fixtures/declare-sources (#'fixtures/bind-all (#'fixtures/base)))
        book {"schema_version" "1.0.0" "active_id" "sheet-1"
              "project" {"company" "A" "project_name" "B" "project_number" "C" "client" "D" "discipline" "工艺"}
              "sheets" [{"id" "sheet-1" "title" "校审样例" "kind" "pfd" "drawing_number" "PFD-1" "revision" "A"
                         "scale" "NTS" "date" "2026-12-17" "drawn_by" "甲" "checked_by" "乙" "approved_by" "丙"
                         "description" "测试" "snapshot" ready}]}
        snapshot (assoc ready "drawing_book" book)
        _ (store/create-asset! db "drawing" "proof" "proof" snapshot "测试")
        handle #(events/handle db "proof" 1 %)
        ctx (handle nil)
        req {"actor" "甲" "note" "测试" "action" "submit" "binding" (:binding ctx) "expected" 0
             "register" (:register ctx) "document" "X-1 Rev A"}
        inspect (assoc req "action" "inspect" "sheet" "sheet-1" "reference" "CASE-CQ-M"
                       "ports" true "print" true "controls" true "result" "accepted")
        _ (is (not (:ready ctx)))
        _ (is (:current ctx))
        _ (is (= 31 (count (get-in ctx [:pages 0 "sheet_review" "matrix"]))))
        _ (is (thrown? Exception (handle req)))
        _ (is (thrown? Exception (handle (assoc inspect "sheet" "unknown"))))
        _ (is (thrown? Exception (handle (assoc inspect "print" false))))
        _ (is (:ready (handle inspect)))
        req (assoc req "expected" 1)]
    (is (thrown? Exception (handle (assoc-in req ["register" "version"] 2))))
    (is (thrown? Exception (handle (update-in req ["register" "rows"] pop))))
    (is (= "submit" (:state (handle req))))
    (is (thrown? Exception (handle req)))
    (is (thrown? Exception (handle (assoc req "action" "check" "expected" 2))))
    (is (= "check" (:state (handle (assoc req "action" "check" "actor" "乙" "expected" 2)))))
    (is (= "approve" (:state (handle (assoc req "action" "approve" "actor" "丙" "expected" 3 "atlas" "限定测试物系")))))
    (is (thrown? Exception (handle (assoc req "action" "return" "expected" 4))))
    (is (thrown? Exception (jdbc/execute! (:datasource db) ["DELETE FROM design_review_events"])))
    (store/save-version! db "drawing" "proof" 1 snapshot "新版本")
    (is (= "draft" (:state (events/handle db "proof" 2 nil))))
    (is (= 4 (count (:events (handle nil)))))
    (is (= "限定测试物系" (:atlas (first (events/atlas (:datasource db))))))
    (is (= "" (get-in (events/template-book db "proof" 1) [:book "sheets" 0 "approved_by"])))))
