(ns aspen-to-pid.tables-test
  "验证版本化设备表、物流表及 CSV 导出。"
  (:require [aspen-to-pid.store :as store]
            [aspen-to-pid.tables :as tables]
            [aspen-to-pid.pid :as pid]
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

(deftest saved-signal-relations-are-versioned-in-tables-and-exports
  (with-database
    (fn [db]
      (let [base (sample) created (store/create-asset! db "drawing" "signals" "合成" base "初始")
            candidates (assoc base "pid" (pid/proposals created))
            signal {"id" "sig-1" "source_id" "i-feed" "target_id" "v-feed"
                    "basis" "=测试依据" "state" "draft" "withdrawal_basis" nil}
            draft (-> candidates (assoc-in ["pid" "schema_version"] "0.2.0")
                      (assoc-in ["pid" "signals"] [signal]))
            withdrawn (-> draft (assoc-in ["pid" "signals" 0 "state"] "withdrawn")
                          (assoc-in ["pid" "signals" 0 "withdrawal_basis"] "测试撤回"))
            handler (web/handler db)
            request (fn [v suffix] (handler {:request-method :get :uri (str "/api/drawings/signals/versions/" v suffix)}))]
        (store/save-version! db "drawing" "signals" 1 candidates "候选")
        (store/save-version! db "drawing" "signals" 2 draft "关系草稿")
        (store/save-version! db "drawing" "signals" 3 withdrawn "撤回")
        (let [v2 (json/read-str (:body (request 2 "/tables")))
              v3 (json/read-str (:body (request 3 "/tables")))
              v4 (json/read-str (:body (request 4 "/book-tables")))
              csv (request 3 "/tables/pid-signals/csv")
              book-csv (request 4 "/book-tables/pid-signals/csv")
              xlsx (request 4 "/tables.xlsx")]
          (is (empty? (get-in v2 ["pid_signals" "rows"])))
          (is (= "草稿" (get-in v3 ["pid_signals" "rows" 0 "state"])))
          (is (= "已撤回" (get-in v4 ["pid_signals" "rows" 0 "state"])))
          (is (= "测试撤回" (get-in v4 ["pid_signals" "rows" 0 "withdrawal_basis"])))
          (is (= "legacy" (get-in v4 ["pid_signals" "rows" 0 "sheet_id"])))
          (is (nil? (get-in v3 ["pid_signals" "rows" 0 "signal_type"])))
          (is (str/includes? (:body csv) "'=测试依据"))
          (is (str/includes? (:body book-csv) "测试撤回"))
          (with-open [book (org.apache.poi.xssf.usermodel.XSSFWorkbook. (:body xlsx))]
            (is (= "已撤回" (.getStringCellValue (.getCell (.getRow (.getSheet book "信号关系草稿") 4) 4))))
            (is (= "待定" (.getStringCellValue (.getCell (.getRow (.getSheet book "信号关系草稿") 4) 6))))))))))

(deftest book-signal-projection-preserves-page-identity
  (let [signal {"id" "same-id" "source_id" "i-feed" "target_id" "v-feed"
                "basis" "图页依据" "state" "draft" "withdrawal_basis" nil}
        page (assoc (sample) "pid" {"signals" [signal]})
        book {"active_id" "p1" "sheets" [{"id" "p1" "title" "第一页" "kind" "pid" "snapshot" page}
                                               {"id" "p2" "title" "第二页" "kind" "pid" "snapshot" page}]}
        report (tables/project-book {:snapshot {"drawing_book" book}})
        rows (get-in report [:pid_signals :rows])]
    (is (= ["p1" "p2"] (mapv #(get % "sheet_id") rows)))
    (is (= ["same-id" "same-id"] (mapv #(get % "id") rows)))))

(deftest boundary-description-appears-in-stream-table
  (let [model (-> (get (sample) "case")
                  (assoc-in ["streams" 0 "boundary"] {"side" "from" "material" "混合料" "location" "上游" "area" "ISBL"})
                  (assoc-in ["streams" 0 "field_provenance" "boundary"] {"origin" "imported" "source_reference" "连接表"}))
        row (get-in (tables/project {:snapshot {"case" model}}) [:streams :rows 0])]
    (is (= "混合料" (get row "boundary_material")))
    (is (= "上游" (get row "boundary_location")))
    (is (= "ISBL" (get row "boundary_area")))
    (is (str/includes? (get row "boundary_source") "连接表"))))

(deftest equipment-role-and-source-follow-the-saved-model
  (let [model (-> (get (sample) "case")
                  (assoc-in ["units" 0 "process_role"] "overhead-condenser")
                  (assoc-in ["units" 0 "field_provenance" "process_role"]
                            {"origin" "assumption" "source_reference" "典型方案待确认"}))
        report (tables/project {:snapshot {"case" model}})
        row (get-in report [:equipment :rows 0])]
    (is (= "overhead-condenser" (get row "process_role")))
    (is (str/includes? (get row "process_role_source") "典型方案待确认"))
    (is (some #(= "process_role" (:key %)) (get-in report [:equipment :columns])))
    (is (nil? (get-in report [:equipment :rows 1 "process_role"])))))

(deftest table-projection
  (let [model (get (sample) "case")
        result (tables/project {:id "draw" :version 1 :head_version 1 :snapshot {"case" model}})
        equipment (get-in result [:equipment :rows])
        streams (get-in result [:streams :rows])
        feed (first streams)]
    (is (= [3 5] [(count equipment) (count streams)]))
    (is (nil? (get (first equipment) "tag")))
    (is (nil? (get (first equipment) "design_pressure_pa_abs")))
    (is (= "输入边界" (get feed "from")))
    (is (str/includes? (get feed "to") "column-01 / feed"))
    (is (= 100 (get feed "mass_flow_kg_h")))
    (let [zero (assoc-in model ["streams" 0 "mass_flow_kg_h"] 0)]
      (is (= 0 (get-in (tables/project {:snapshot {"case" zero}}) [:streams :rows 0 "mass_flow_kg_h"]))))
    (is (nil? (get feed "temperature_k")))
    (is (= "甲醇 [methanol]: 0.5；水 [water]: 0.5" (get feed "mass_fractions")))
    (let [small (assoc-in model ["streams" 0 "mass_fractions" "methanol"] 1e-12)
          label (get-in (tables/project {:snapshot {"case" small}}) [:streams :rows 0 "mass_fractions"])]
      (is (str/includes? label "0.000000000001")))))

(deftest tables-distinguish-undeclared-components-from-explicit-zero
  (let [model (get (sample) "case")
        value (fn [m] (get-in (tables/project {:snapshot {"case" m}}) [:streams :rows 0 "undeclared_components"]))
        sparse (assoc-in model ["streams" 0 "mass_fractions"] {"methanol" 1.0})
        zero (assoc-in model ["streams" 0 "mass_fractions"] {"methanol" 1.0 "water" 0.0})
        unknown (assoc-in model ["streams" 0 "mass_fractions"] nil)]
    (is (= "无未声明组分" (value model)))
    (is (= "water" (value sparse)))
    (is (= "无未声明组分" (value zero)))
    (is (= "组成待定" (value unknown)))
    (is (= "案例未列组分" (value (assoc model "components" []))))))

(deftest fraction-projection-keeps-saved-numeric-precision-and-versioned-exports
  (with-database
    (fn [db]
      (let [original (-> (sample) (assoc-in ["case" "provenance" "origin"] "manual")
                         (assoc-in ["case" "simulation" "run_status"] "unknown"))
            precise {"methanol" 0.12345678901234566 "water" 0.8765432109876543}
            updated (assoc-in original ["case" "streams" 0 "mass_fractions"] precise)
            handler (web/handler db)
            get-route (fn [path] (handler {:request-method :get :uri path}))]
        (store/create-asset! db "drawing" "precision" "合成" original "初始")
        (store/save-version! db "drawing" "precision" 1 updated "高精度组成")
        (let [v1 (json/read-str (:body (get-route "/api/drawings/precision/versions/1/tables")))
              v2 (json/read-str (:body (get-route "/api/drawings/precision/versions/2/tables")))
              csv (get-route "/api/drawings/precision/versions/2/tables/streams/csv")
              book-csv (get-route "/api/drawings/precision/versions/2/book-tables/streams/csv")
              xlsx (get-route "/api/drawings/precision/versions/2/tables.xlsx")
              label (get-in v2 ["streams" "rows" 0 "mass_fractions"])]
          (is (= "9" (get v2 "projection_version")))
          (is (= "9" (get-in csv [:headers "X-Aspen-Projection-Version"])))
          (is (= "book-7" (get-in book-csv [:headers "X-Aspen-Projection-Version"])))
          (is (= "9" (get-in xlsx [:headers "X-Aspen-Projection-Version"])))
          (is (str/includes? (get v2 "fraction_precision") "非源文件原始文本"))
          (is (str/includes? (get-in v1 ["streams" "rows" 0 "mass_fractions"]) "0.5"))
          (is (str/includes? label "0.12345678901234566"))
          (is (str/includes? label "0.8765432109876543"))
          (is (str/includes? (:body csv) "0.12345678901234566"))
          (is (str/includes? (:body book-csv) "0.8765432109876543"))
          (with-open [book (org.apache.poi.xssf.usermodel.XSSFWorkbook. (:body xlsx))]
            (is (= label (.getStringCellValue (.getCell (.getRow (.getSheet book "物流表") 4) 8))))
            (is (some (fn [row] (= "组分精度" (some-> row (.getCell 0) .getStringCellValue)))
                      (iterator-seq (.rowIterator (.getSheet book "版本信息")))))))
        (let [small (assoc-in (get original "case") ["streams" 0 "mass_fractions" "methanol"] 1.0e-323)
              label (get-in (tables/project {:snapshot {"case" small}}) [:streams :rows 0 "mass_fractions"])
              text (second (str/split (first (str/split label #"；")) #": "))]
          (is (str/includes? text "E-"))
          (is (< (count text) 30))
          (is (= 1.0e-323 (Double/parseDouble text))))))))

(deftest excel-preserves-high-precision-and-subnormal-values-as-text
  (with-database
    (fn [db]
      (let [snap (-> (sample) (assoc-in ["case" "provenance" "origin"] "manual")
                     (assoc-in ["case" "simulation" "run_status"] "unknown")
                     (assoc-in ["case" "streams" 0 "temperature_k"] 320.1234567890123)
                     (assoc-in ["case" "streams" 0 "pressure_pa_abs"] 101325.123456789)
                     (assoc-in ["case" "streams" 0 "mass_flow_kg_h"] Double/MIN_VALUE))
            handler (web/handler db)]
        (store/create-asset! db "drawing" "excel-numeric" "合成" snap "初始")
        (let [response (handler {:request-method :get :uri "/api/drawings/excel-numeric/versions/1/tables.xlsx"})]
          (is (= 200 (:status response)))
          (is (= "4" (get-in response [:headers "X-Aspen-Workbook-Version"])))
          (with-open [book (org.apache.poi.xssf.usermodel.XSSFWorkbook. (:body response))]
            (let [row (.getRow (.getSheet book "物流表") 4)
                  temperature (.getCell row 5) pressure (.getCell row 6) flow (.getCell row 7)
                  info (iterator-seq (.rowIterator (.getSheet book "版本信息")))]
              (is (= org.apache.poi.ss.usermodel.CellType/STRING (.getCellType temperature)))
              (is (= 320.1234567890123 (Double/parseDouble (.getStringCellValue temperature))))
              (is (= org.apache.poi.ss.usermodel.CellType/NUMERIC (.getCellType pressure)))
              (is (= 101325.123456789 (.getNumericCellValue pressure)))
              (is (= org.apache.poi.ss.usermodel.CellType/STRING (.getCellType flow)))
              (is (= Double/MIN_VALUE (Double/parseDouble (.getStringCellValue flow))))
              (is (some (fn [row] (= "Excel 数值类型" (some-> row (.getCell 0) .getStringCellValue))) info)))))
        (let [near-min (assoc-in snap ["case" "streams" 0 "mass_flow_kg_h"] 2.22508e-308)
              documented-min (assoc-in snap ["case" "streams" 0 "mass_flow_kg_h"] 2.2251e-308)]
          (store/save-version! db "drawing" "excel-numeric" 1 near-min "小于 Excel 最小值")
          (store/save-version! db "drawing" "excel-numeric" 2 documented-min "Excel 最小值")
          (with-open [small (org.apache.poi.xssf.usermodel.XSSFWorkbook.
                             (:body (handler {:request-method :get :uri "/api/drawings/excel-numeric/versions/2/tables.xlsx"})))
                      bound (org.apache.poi.xssf.usermodel.XSSFWorkbook.
                             (:body (handler {:request-method :get :uri "/api/drawings/excel-numeric/versions/3/tables.xlsx"})))]
            (is (= org.apache.poi.ss.usermodel.CellType/STRING (.getCellType (.getCell (.getRow (.getSheet small "物流表") 4) 7))))
            (is (= org.apache.poi.ss.usermodel.CellType/NUMERIC (.getCellType (.getCell (.getRow (.getSheet bound "物流表") 4) 7))))))))))

(deftest pfd-tags-and-port-positions-are-versioned
  (with-database
    (fn [db]
      (let [original (assoc (sample) "case" (json/read-str (slurp (io/file "fixtures/synthetic/continuous-methanol-water-demo.json"))))
            changed (-> original (assoc-in ["case" "units" 0 "tag"] "T-202")
                        (assoc-in ["case" "streams" 0 "tag"] "S-202")
                        (assoc-in ["positions" "unit:column-01"] {"x" 30 "y" 40}))]
        (store/create-asset! db "drawing" "pfd-tags" "连续精馏" original "初始")
        (store/save-version! db "drawing" "pfd-tags" 1 changed "修改位号与位置" nil)
        (let [before (tables/project (store/get-version db "drawing" "pfd-tags" 1))
              after (tables/project (store/get-version db "drawing" "pfd-tags" 2))]
          (is (= "T-101" (get-in before [:equipment :rows 0 "tag"])))
          (is (= "T-202" (get-in after [:equipment :rows 0 "tag"])))
          (is (= "S-202" (get-in after [:streams :rows 0 "tag"])))
          (is (= {"x" 30 "y" 40} (get-in (store/get-version db "drawing" "pfd-tags" 2) [:snapshot "positions" "unit:column-01"])))
          (is (thrown? Exception (store/save-version! db "drawing" "pfd-tags" 2
                              (assoc-in changed ["case" "units" 1 "tag"] "t-202") "重复位号" nil))))))))

(deftest tower-symbol-changes-only-the-new-drawing-version
  (with-database
    (fn [db]
      (let [original (assoc-in (sample) ["symbols" 0 "shape"] "pfd-column")
            updated (assoc-in original ["symbols" 0 "shape"] "pfd-column-tall")]
        (store/create-asset! db "drawing" "tower-versions" "测试" original "初始")
        (store/save-version! db "drawing" "tower-versions" 1 updated "更换图例" nil)
        (is (= "pfd-column" (get-in (store/get-version db "drawing" "tower-versions" 1) [:snapshot "symbols" 0 "shape"])))
        (is (= "pfd-column-tall" (get-in (store/get-version db "drawing" "tower-versions" 2) [:snapshot "symbols" 0 "shape"])))
        (is (= (get-in original ["case" "streams"]) (get-in (store/get-version db "drawing" "tower-versions" 2) [:snapshot "case" "streams"])))))))

(deftest versioned-http-and-csv
  (with-database
    (fn [db]
      (let [handler (web/handler db)
            original (sample)
            changed (-> original
                        (assoc-in ["case" "units" 0 "name"] "=测试,\"塔\"")
                        (assoc-in ["case" "streams" 0 "name"] "新进料"))
            audit {"file_sha256" (apply str (repeat 64 "a")) "base_version" 1 "reviewer" "工程师"
                   "items" [{"key" "node:unit:column-01:name" "decision" "accept"}]}
            get-route (fn [path] (handler {:request-method :get :uri path}))]
        (store/create-asset! db "drawing" "table1" "测试" original "初始")
        (store/save-version! db "drawing" "table1" 1 changed "DXF 差异审核" audit)
        (let [v1 (get-route "/api/drawings/table1/versions/1/tables")
              v2 (get-route "/api/drawings/table1/versions/2/tables")
              before (json/read-str (:body v1)) after (json/read-str (:body v2))
              csv (get-route "/api/drawings/table1/versions/2/tables/equipment/csv")]
          (is (= [200 200 200] [(:status v1) (:status v2) (:status csv)]))
          (is (= "精馏塔" (get-in before ["equipment" "rows" 0 "name"])))
          (is (= "=测试,\"塔\"" (get-in after ["equipment" "rows" 0 "name"])))
          (is (str/includes? (get-in after ["streams" "rows" 0 "to"]) "=测试,\"塔\""))
          (is (str/includes? (get-in after ["equipment" "rows" 0 "inlet_streams"]) "新进料"))
          (is (= \uFEFF (first (:body csv))))
          (is (str/includes? (:body csv) "\"'=测试,\"\"塔\"\"\""))
          (is (str/includes? (:body csv) "待定"))
          (is (= 404 (:status (get-route "/api/drawings/table1/versions/2/tables/not-a-table/csv"))))
          (is (= 404 (:status (get-route "/api/drawings/table1/versions/99/tables")))))))))
(deftest xlsx-uses-selected-immutable-version-and-safe-cell-types
  (with-database
    (fn [db]
      (let [handler (web/handler db)
            original (assoc-in (sample) ["case" "units" 0 "name"] "=SUM(1,1)")
            changed (assoc-in original ["case" "units" 0 "name"] "新塔")
            request-version (fn [version]
                              (handler {:request-method :get
                                        :uri (str "/api/drawings/excel-test/versions/" version "/tables.xlsx")}))]
        (store/create-asset! db "drawing" "excel-test" "测试" original "初始")
        (store/save-version! db "drawing" "excel-test" 1 changed "修改" nil)
        (let [response-v1 (request-version 1) response-v2 (request-version 2)]
          (is (= [200 200] [(:status response-v1) (:status response-v2)]))
          (is (= "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" (get-in response-v1 [:headers "Content-Type"])))
          (with-open [book1 (org.apache.poi.xssf.usermodel.XSSFWorkbook. (:body response-v1))
                      book2 (org.apache.poi.xssf.usermodel.XSSFWorkbook. (:body response-v2))]
            (is (= ["版本信息" "设备表" "物流表" "阀门候选" "仪表候选" "信号关系草稿"]
                   (mapv #(.getSheetName book1 %) (range (.getNumberOfSheets book1)))))
            (let [equipment1 (.getSheet book1 "设备表") equipment2 (.getSheet book2 "设备表")
                  name1 (.getCell (.getRow equipment1 4) 2)
                  name2 (.getCell (.getRow equipment2 4) 2)
                  flow (.getCell (.getRow (.getSheet book1 "物流表") 4) 7)]
              (is (= "=SUM(1,1)" (.getStringCellValue name1)))
              (is (= org.apache.poi.ss.usermodel.CellType/STRING (.getCellType name1)))
              (is (= "新塔" (.getStringCellValue name2)))
              (is (= org.apache.poi.ss.usermodel.CellType/NUMERIC (.getCellType flow)))
              (is (= 100.0 (.getNumericCellValue flow)))
              (is (= "待定" (.getStringCellValue (.getCell (.getRow equipment1 4) 6))))
              (is (some? (.getPaneInformation equipment1)))
              (is (.getLandscape (.getPrintSetup equipment1)))
              (is (= 1 (.getFitWidth (.getPrintSetup equipment1))))
              (is (str/includes? (.getStringCellValue (.getCell (.getRow (.getSheet book1 "仪表候选") 1) 0)) "尚未生成"))))
          (is (= 404 (:status (request-version 99)))))))))
(deftest design-conditions-are-versioned-and-distinct-from-operating-data
  (with-database
    (fn [db]
      (let [handler (web/handler db)
            original (-> (sample)
                         (assoc-in ["case" "streams" 0 "temperature_k"] 300)
                         (assoc-in ["case" "units" 0 "design_conditions" "temperature_k"]
                                   {"value" 420 "source_reference" "工程师给定的设计条件"}))
            changed (assoc-in original ["case" "units" 0 "design_conditions" "temperature_k" "value"] 450)
            get-tables (fn [v] (tables/project (store/get-version db "drawing" "design-test" v)))]
        (store/create-asset! db "drawing" "design-test" "设计条件" original "初始")
        (store/save-version! db "drawing" "design-test" 1 changed "更新设计条件" nil)
        (is (= 420 (get-in (get-tables 1) [:equipment :rows 0 "design_temperature_k"])))
        (is (= 450 (get-in (get-tables 2) [:equipment :rows 0 "design_temperature_k"])))
        (is (= "工程师给定的设计条件" (get-in (get-tables 2) [:equipment :rows 0 "design_temperature_source"])))
        (is (= 300 (get-in (get-tables 2) [:streams :rows 0 "temperature_k"])))
        (is (nil? (get-in (get-tables 2) [:equipment :rows 0 "design_pressure_pa_abs"])))
        (with-open [book (org.apache.poi.xssf.usermodel.XSSFWorkbook.
                          (:body (handler {:request-method :get :uri "/api/drawings/design-test/versions/2/tables.xlsx"})))]
          (is (= 450.0 (.getNumericCellValue (.getCell (.getRow (.getSheet book "设备表") 4) 6)))))
        (doseq [invalid [{"temperature_k" {"value" 0 "source_reference" "x"}}
                         {"temperature_k" {"value" 400 "source_reference" " "}}
                         {"temperature_k" {"value" 400}}
                         {"temperature_k" {"value" nil "source_reference" "x"}}
                         {"pressure_pa_abs" {"value" 5000000 "source_reference" "x" "extra" "y"}}
                         {}]]
          (is (thrown? Exception (store/save-version! db "drawing" "design-test" 2
                                 (assoc-in changed ["case" "units" 0 "design_conditions"] invalid) "无效" nil))))))))



(deftest engineering-specs-are-versioned-with-sources-and-material
  (with-database
    (fn [db]
      (let [specs {"material" {"value" "S30408" "source_reference" "设备数据表 V-101"}
                   "inner_diameter_mm" {"value" 1200 "source_reference" "设备数据表 V-101"}
                   "tray_count" {"value" 32 "source_reference" "塔内件图"}}
            original (assoc-in (sample) ["case" "units" 0 "engineering_specs"] specs)
            changed (assoc-in original ["case" "units" 0 "engineering_specs" "tray_count" "value"] 40)
            get-tables (fn [v] (tables/project (store/get-version db "drawing" "spec-test" v)))]
        (store/create-asset! db "drawing" "spec-test" "工程规格" original "初始")
        (store/save-version! db "drawing" "spec-test" 1 changed "更新塔板数" nil)
        (let [row1 (get-in (get-tables 1) [:equipment :rows 0])
              row2 (get-in (get-tables 2) [:equipment :rows 0])]
          (is (= "S30408" (get row1 "material")))
          (is (= "设备数据表 V-101" (get row1 "material_source")))
          (is (= "内径 1200 mm · 塔板数 32 块" (get row1 "engineering_specs")))
          (is (= "设备数据表 V-101；塔内件图" (get row1 "engineering_spec_sources")))
          (is (= "内径 1200 mm · 塔板数 40 块" (get row2 "engineering_specs"))))
        (doseq [invalid [{"material" {"value" "S30408"}}
                         {"tray_count" {"value" 0 "source_reference" "x"}}
                         {"unknown" {"value" 1 "source_reference" "x"}}
                         {}]]
          (is (thrown? Exception (store/save-version! db "drawing" "spec-test" 2
                                 (assoc-in changed ["case" "units" 0 "engineering_specs"] invalid) "无效" nil))))))))


(deftest book-workbook-keeps-each-page-and-selected-version
  (with-database
    (fn [db]
      (let [base (sample)
            other (assoc-in base ["case" "units" 0 "name"] "=跨页设备")
            sheet (fn [id kind title content]
                    {"id" id "kind" kind "title" title "drawing_number" "" "revision" "" "scale" "" "date" ""
                     "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" content})
            book {"schema_version" "1.0.0" "active_id" "s1"
                  "project" {"company" "" "project_name" "测试" "project_number" "" "client" "" "discipline" ""}
                  "sheets" [(sheet "s1" "pfd" "工艺图" base) (sheet "s2" "pid" "仪表图" other)]}
            original (assoc base "drawing_book" book)
            updated (assoc-in original ["drawing_book" "sheets" 1 "snapshot" "case" "units" 0 "name"] "新设备")
            handler (web/handler db)
            fetch (fn [v] (handler {:request-method :get :uri (str "/api/drawings/book-excel/versions/" v "/book-tables.xlsx")}))]
        (store/create-asset! db "drawing" "book-excel" "测试" original "初始")
        (store/save-version! db "drawing" "book-excel" 1 updated "修改其他页" nil)
        (let [v1 (fetch 1) v2 (fetch 2)
              route (fn [version path] (handler {:request-method :get :uri (str "/api/drawings/book-excel/versions/" version path)}))
              book1 (json/read-str (:body (route 1 "/book-tables")))
              book2 (json/read-str (:body (route 2 "/book-tables")))
              csv (:body (route 1 "/book-tables/equipment/csv"))]
          (is (= [200 200] [(:status v1) (:status v2)]))
          (is (= "book-7" (get book1 "projection_version")))
          (is (= "book-7" (get-in v1 [:headers "X-Aspen-Projection-Version"])))
          (is (= "4" (get-in v1 [:headers "X-Aspen-Workbook-Version"])))
          (is (str/includes? (get book1 "fraction_precision") "非源文件原始文本"))
          (is (= 2 (get book1 "sheet_count")))
          (is (= ["s1" "s2"] (mapv #(get % "sheet_id") (get-in book1 ["pages" "rows"]))))
          (is (= "=跨页设备" (get-in book1 ["equipment" "rows" 3 "name"])))
          (is (= "新设备" (get-in book2 ["equipment" "rows" 3 "name"])))
          (is (str/includes? csv "图页 ID"))
          (is (str/includes? csv "\"'=跨页设备\""))
          (is (= 404 (:status (route 1 "/book-tables/unknown/csv"))))
          (is (= 404 (:status (route 99 "/book-tables"))))
          (with-open [one (org.apache.poi.xssf.usermodel.XSSFWorkbook. (:body v1))
                      two (org.apache.poi.xssf.usermodel.XSSFWorkbook. (:body v2))]
            (is (= ["版本信息" "图页清单" "设备表" "物流表" "阀门候选" "仪表候选" "信号关系草稿"]
                   (mapv #(.getSheetName one %) (range (.getNumberOfSheets one)))))
            (is (= "未生成" (.getStringCellValue (.getCell (.getRow (.getSheet one "图页清单") 5) 4))))
            (let [a (.getSheet one "设备表") b (.getSheet two "设备表")
                  first-page (.getRow a 4) second-page (.getRow a 7) changed-page (.getRow b 7)]
              (is (= "s1" (.getStringCellValue (.getCell first-page 0))))
              (is (= "s2" (.getStringCellValue (.getCell second-page 0))))
              (is (= "=跨页设备" (.getStringCellValue (.getCell second-page 6))))
              (is (= org.apache.poi.ss.usermodel.CellType/STRING (.getCellType (.getCell second-page 6))))
              (is (= "新设备" (.getStringCellValue (.getCell changed-page 6))))
              (is (= 6 (- (.getLastRowNum a) 3)))))
          (is (= 404 (:status (fetch 99)))))
        (is (= 1 (:sheet_count (tables/project-book {:id "legacy" :version 1 :snapshot base}))))))))



(deftest book-workbook-does-not-inherit-pid-from-active-page
  (let [base (sample)
        draft {"items" [{"id" "v-feed" "kind" "valve" "stream_id" "feed" "function" "候选" "status" "proposed"}]}
        pid-page (assoc base "pid" draft)
        root (assoc pid-page "drawing_book" {"active_id" "s2"
                                              "sheets" [{"id" "s1" "kind" "pfd" "title" "流程" "snapshot" base}
                                                        {"id" "s2" "kind" "pid" "title" "仪表" "snapshot" pid-page}]})
        report (tables/project-book {:id "test" :version 1 :snapshot root})]
    (is (= ["未生成" "已生成"] (mapv #(get % "pid_generated") (get-in report [:pages :rows]))))
    (is (= ["s2"] (mapv #(get % "sheet_id") (get-in report [:pid_valves :rows]))))))



(deftest stream-field-sources-follow-the-selected-version-across-exports
  (with-database
    (fn [db]
      (let [original (-> (sample)
                         (assoc-in ["case" "streams" 0 "temperature_k"] 300)
                         (assoc-in ["case" "streams" 0 "field_provenance"]
                                   {"temperature_k" {"origin" "manual" "source_reference" "原始人工依据"}
                                    "pressure_pa_abs" {"origin" "unknown"}}))
            changed (-> original (assoc-in ["case" "streams" 0 "temperature_k"] 320)
                        (assoc-in ["case" "streams" 0 "field_provenance" "temperature_k"]
                                  {"origin" "imported" "source_reference" "sha256:合成输入 /streams/5/temperature_k"}))
            _ (store/create-asset! db "drawing" "source-table" "来源表测试" original "初始")
            _ (store/save-version! db "drawing" "source-table" 1 changed "更新" nil)
            handler (web/handler db)
            request (fn [v suffix] (handler {:request-method :get :uri (str "/api/drawings/source-table/versions/" v suffix)}))
            before (json/read-str (:body (request 1 "/tables")))
            after (json/read-str (:body (request 2 "/tables")))
            csv (:body (request 2 "/tables/streams/csv"))]
        (is (= "人工填写 · 原始人工依据" (get-in before ["streams" "rows" 0 "temperature_source"])))
        (is (= "导入文件（输入声明） · sha256:合成输入 /streams/5/temperature_k"
               (get-in after ["streams" "rows" 0 "temperature_source"])))
        (is (= "来源未确认" (get-in after ["streams" "rows" 0 "pressure_source"])))
        (is (= "未记录" (get-in after ["streams" "rows" 0 "flow_source"])))
        (is (= "未记录" (get-in after ["streams" "rows" 0 "fractions_source"])))
        (is (nil? (get-in after ["streams" "rows" 0 "pressure_pa_abs"])))
        (is (= 320 (get-in after ["streams" "rows" 0 "temperature_k"])))
        (is (str/includes? csv "温度来源及依据"))
        (is (str/includes? csv "sha256:合成输入 /streams/5/temperature_k"))
        (with-open [book (org.apache.poi.xssf.usermodel.XSSFWorkbook. (:body (request 2 "/tables.xlsx")))]
          (let [row (.getRow (.getSheet book "物流表") 4)]
            (is (= "导入文件（输入声明） · sha256:合成输入 /streams/5/temperature_k" (.getStringCellValue (.getCell row 10))))
            (is (= "来源未确认" (.getStringCellValue (.getCell row 11))))
            (is (= "未记录" (.getStringCellValue (.getCell row 12))))))
        (with-open [book (org.apache.poi.xssf.usermodel.XSSFWorkbook. (:body (request 1 "/tables.xlsx")))]
          (is (= "人工填写 · 原始人工依据" (.getStringCellValue (.getCell (.getRow (.getSheet book "物流表") 4) 10)))))))))

(deftest branch-endpoints-are-unambiguous-in-the-isolated-table-projection
  (let [old (get (sample) "case") target (get-in old ["streams" 0 "to"])
        junction {"id" "j1" "name" "合成连接点" "source" {"origin" "unknown" "source_reference" nil}
                  "ports" [{"id" "in" "direction" "in"} {"id" "out" "direction" "out"}]}
        branch (-> old (assoc "schema_version" "0.3.0" "junctions" [junction])
                   (assoc-in ["streams" 0 "to"] {"junction_id" "j1" "port_id" "in"})
                   (update "streams" conj (assoc (first (get old "streams")) "id" "branch-a" "name" "合成支路"
                                                 "from" {"junction_id" "j1" "port_id" "out"} "to" target)))
        version {:id "test" :version 1 :head_version 1 :snapshot {"case" branch}}
        result (tables/project version) rows (get-in result [:streams :rows])
        first-stream (first rows) added (last rows)]
    (is (= "9-preview-branch" (:projection_version result)))
    (is (= "输入边界" (get first-stream "from")))
    (is (= "连接点 合成连接点 [j1 / in]" (get first-stream "to")))
    (is (= "连接点 合成连接点 [j1 / out]" (get added "from")))
    (is (str/includes? (get added "to") "column-01 / feed"))
    (is (nil? (get first-stream "temperature_k")))
    (is (= "9" (:projection_version (tables/project {:snapshot {"case" old}}))))
    (doseq [bad [(assoc-in branch ["streams" 0 "to" "junction_id"] "missing")
                 (assoc-in branch ["streams" 0 "to" "port_id"] "out")
                 (assoc-in branch ["streams" 0 "to" "extra"] true)
                 (assoc branch "schema_version" "0.2.0")]]
      (is (thrown? clojure.lang.ExceptionInfo (tables/project {:snapshot {"case" bad}}))))
    (with-redefs [store/get-version (fn [& _] version)]
      (let [response (tables/get-csv nil {:path-params {:id "test" :version "1" :table "streams"}})]
        (is (= 200 (:status response)))
        (is (str/includes? (:body response) "连接点 合成连接点 [j1 / in]"))
        (is (str/includes? (:body response) "连接点 合成连接点 [j1 / out]")))
      (let [response (tables/get-xlsx nil {:path-params {:id "test" :version "1"}})]
        (is (= 200 (:status response)))
        (is (= "10-branch" (get-in response [:headers "X-Aspen-Projection-Version"])))
        (with-open [book (org.apache.poi.xssf.usermodel.XSSFWorkbook. (:body response))]
          (let [sheet (.getSheet book "物流表")]
            (is (= "连接点 合成连接点 [j1 / in]" (.getStringCellValue (.getCell (.getRow sheet 4) 4))))
            (is (= "连接点 合成连接点 [j1 / out]" (.getStringCellValue (.getCell (.getRow sheet 9) 3))))))))
    (let [book-version {:snapshot {"case" branch "drawing_book" {"active_id" "s1" "sheets"
                          [{"id" "s1" "title" "支路" "kind" "pfd" "snapshot" {"case" branch}}
                           {"id" "s2" "title" "旧图" "kind" "pfd" "snapshot" {"case" old}}]}}}
          projected (tables/project-book book-version)]
      (is (= "book-8-preview-branch" (:projection_version projected)))
      (is (= 11 (count (get-in projected [:streams :rows]))))
      (is (= "连接点 合成连接点 [j1 / in]" (get-in projected [:streams :rows 0 "to"]))))))
