(ns aspen-to-pid.evidence-test
  (:require [aspen-to-pid.contract :as contract]
            [aspen-to-pid.evidence :as evidence]
            [aspen-to-pid.pid :as pid]
            [aspen-to-pid.report-diff :as report-diff]
            [aspen-to-pid.store :as store]
            [aspen-to-pid.web :as web]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [clojure.test :refer [deftest is]]))

(defn- base []
  {"case" (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
   "positions" {} "routes" {} "pid" nil "label_offsets" {} "edit_journal" []
   "symbols" (mapv (fn [[id kind]] {"id" id "kind" kind "name" id "shape" "rect" "color" "#ffffff" "source" "测试"})
                    [["t" "distillation-column"] ["h" "heat-exchanger"] ["p" "pump"] ["v" "vessel"] ["o" "other"]])
   "mapping" {"distillation-column" "t" "heat-exchanger" "h" "pump" "p" "vessel" "v" "other" "o"}})

(defn- bind-all [snapshot]
  (let [units (get-in snapshot ["case" "units"]) mapping (get snapshot "mapping")
        offset (fn [i] (+ 0.2 (* 0.2 i)))
        symbols (mapv (fn [symbol]
                        (let [unit (first (filter #(= (get % "type") (get symbol "kind")) units))
                              entry (assoc symbol "catalog" {"asset_version" "test-1" "drawing_scope" "PFD test" "license" "internal test"
                                                   "port_definitions" (mapv (fn [[i p]] {"id" (get p "id") "direction" (get p "direction")
                                                                                         "side" (if (= "in" (get p "direction")) "left" "right") "offset" (offset i)})
                                                                            (map-indexed vector (get unit "ports")))})]
                          (assoc-in entry ["catalog" "usage_declaration"]
                                    {"status" "project-allowed" "covers" (assoc (contract/symbol-usage-basis entry) "renderer_fingerprint" (contract/renderer-fingerprint))}))) (get snapshot "symbols"))]
    (-> snapshot (assoc "symbols" symbols)
        (update-in ["case" "units"]
                   #(mapv (fn [unit]
                            (update unit "ports" (fn [ports]
                              (mapv (fn [[i port]] (assoc port "side" (if (= "in" (get port "direction")) "left" "right") "offset" (offset i)
                                                              "symbol_binding" {"symbol_id" (get mapping (get unit "type")) "port_id" (get port "id")}))
                                    (map-indexed vector ports))))) %)))))

(defn- declare-sources [snapshot]
  (let [source {"origin" "synthetic" "source_reference" "test fixture"}]
    (-> snapshot
        (update-in ["case" "units"] #(mapv (fn [unit] (assoc unit "field_provenance" {"name" source "type" source "tag" source})) %))
        (update-in ["case" "streams"] #(mapv (fn [stream]
          (assoc stream "field_provenance" (into {} (map (fn [field] [field source])
            ["name" "tag" "from" "to" "mass_flow_kg_h" "mass_fractions" "temperature_k" "pressure_pa_abs"])))) %)))))
(defn- with-db [f]
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "aspen-evidence-test" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try (f (store/open-database! (.getPath (io/file dir "test.sqlite"))))
         (finally (doseq [item (reverse (file-seq dir))] (io/delete-file item true))))))

(defn- code-of [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (:error/code (ex-data e)))))


(deftest relief-candidate-keeps-engineering-gate-blocked
  (let [utility {"id" "psv-1" "kind" "relief" "fluid_code" "PSV" "unit_id" "column-01" "basis" "候选，待审核"
                 "position" nil "direction" "return" "tap" {"side" "top" "fraction" 0.2} "valve_offset" {"x" -130 "y" -180}}
        snapshot (assoc (base) "pid" {"schema_version" "0.4.0" "source_version" 1 "items" [] "signals" [] "lines" [] "utilities" [utility]})
        report (evidence/build nil snapshot nil nil)]
    (is (= "blocked" (:gate report)))
    (is (some #(and (= "RELIEF_DESIGN_PENDING" (:code %)) (= "blocker" (:severity %))) (:issues report)))))

(deftest per-unit-symbol-binding-is-validated-and-recorded
  (let [snapshot (-> (base)
                     (update "symbols" conj {"id" "h2" "kind" "heat-exchanger" "name" "备用换热器" "shape" "ellipse" "color" "#ffffff" "source" "测试"})
                     (assoc-in ["case" "drawing_rules" "unit_symbols" "exchanger-01"]
                               {"symbol_id" "h2" "source_reference" "客户提供的图例"}))
        evidence (evidence/build nil snapshot nil nil)
        equipment (first (filter #(= "exchanger-01" (:id %)) (get-in evidence [:pages 0 :equipment])))]
    (is (nil? (contract/validate-snapshot "drawing" snapshot)))
    (is (= "h2" (get-in equipment [:symbol "id"])))
    (is (= "客户提供的图例" (get-in equipment [:symbol_selection "source_reference"])))
    (doseq [bad [(assoc-in snapshot ["case" "drawing_rules" "unit_symbols" "exchanger-01" "symbol_id"] "missing")
                 (assoc-in snapshot ["case" "drawing_rules" "unit_symbols" "exchanger-01" "symbol_id"] "p")
                 (assoc-in snapshot ["case" "drawing_rules" "unit_symbols" "deleted"] {"symbol_id" "h2" "source_reference" "客户图"})
                 (assoc-in snapshot ["case" "drawing_rules" "unit_symbols" "exchanger-01" "source_reference"] "")]]
      (is (string? (contract/validate-snapshot "drawing" bad))))
    (is (nil? (contract/validate-snapshot "drawing" (base))))))

(deftest theoretical-stages-are-not-physical-tray-count
  (let [base-snapshot (base)
        suspect (assoc-in base-snapshot ["case" "units" 0 "engineering_specs" "tray_count"]
                          {"value" 20 "source_reference" "sha256:abc / requested_input/theoretical_stages"})
        manual (assoc-in suspect ["case" "units" 0 "engineering_specs" "tray_count" "source_reference"] "塔内件图")
        codes (fn [snapshot] (set (map :code (:issues (evidence/build nil snapshot nil nil)))))]
    (is (contains? (codes suspect) "TRAY_COUNT_FROM_THEORETICAL_STAGES"))
    (is (not (contains? (codes manual) "TRAY_COUNT_FROM_THEORETICAL_STAGES")))
    (is (= 20 (get-in suspect ["case" "units" 0 "engineering_specs" "tray_count" "value"])))
    (is (= "blocked" (:gate (evidence/build nil suspect nil nil))))))

(deftest structured-candidate-and-stale-bindings-enter-evidence
  (let [model (json/read-str (slurp "fixtures/project/t101-continuous.json"))
        snapshot (assoc (base) "case" model)
        result (evidence/build nil snapshot nil nil)
        changed (assoc-in snapshot ["case" "candidate_scheme" "bindings" "feed_stream_id"] "BOTTOM")
        codes (fn [report] (set (map :code (:issues report))))]
    (is (= "assumption" (get-in result [:pages 0 :candidate_scheme "status"])))
    (is (contains? (codes result) "CANDIDATE_SCHEME_UNCONFIRMED"))
    (is (not (contains? (codes result) "CANDIDATE_SCHEME_BINDINGS_STALE")))
    (is (contains? (codes (evidence/build nil changed nil nil)) "CANDIDATE_SCHEME_BINDINGS_STALE"))
    (is (contains? (codes (evidence/build nil (assoc-in snapshot ["case" "candidate_scheme" "module_basis" "packing_sections" "value" 0 "stage_from"] 9) nil nil))
                   "MODULE_PACKING_STAGE_RANGE"))
    (is (= "blocked" (:gate result)))
    (is (= model (get snapshot "case")))))

(deftest edited-module-values-do-not-leave-contradictory-annotations-unnoticed
  (let [model (json/read-str (slurp "fixtures/project/t101-continuous.json"))
        notes [{"id" "candidate-condenser-duty" "kind" "text" "position" {"x" 10 "y" 10}
                "text" "Aspen 模块冷凝负荷 -187.870508 kW"}
               {"id" "candidate-column-basis" "kind" "text" "position" {"x" 10 "y" 20}
                "text" "Aspen 输入：20 理论级；填料段 2–6级、7–7级（图示待核）"}]
        snapshot (assoc (base) "case" model "annotations" notes)
        codes (fn [s] (map :code (:issues (evidence/build nil s nil nil))))
        changed (-> snapshot
                    (assoc-in ["case" "candidate_scheme" "module_basis" "condenser_duty_kw" "value"] -180)
                    (assoc-in ["case" "candidate_scheme" "module_basis" "packing_sections" "value" 0 "stage_to"] 5))]
    (is (not-any? #{"MODULE_ANNOTATION_STALE"} (codes snapshot)))
    (let [abbreviated (-> snapshot
                          (update-in ["case" "candidate_scheme" "module_basis" "packing_sections" "value"] conj {"stage_from" 8 "stage_to" 8})
                          (assoc-in ["case" "candidate_scheme" "module_basis" "theoretical_stages" "value"] 20.0)
                          (assoc-in ["annotations" 1 "text"] "Aspen 输入：20 理论级；填料段 2–6级、7–7级等（完整分段见绘图依据）"))]
      (is (not-any? #{"MODULE_ANNOTATION_STALE"} (codes abbreviated))))
    (is (= 2 (count (filter #{"MODULE_ANNOTATION_STALE"} (codes changed)))))
    (is (not-any? #{"MODULE_ANNOTATION_STALE"} (codes (assoc changed "annotations" []))))))

(deftest knowledge-checks-enter-versioned-evidence
  (let [snapshot (-> (base)
                     (assoc-in ["case" "units" 0 "process_role"] "overhead-condenser")
                     (assoc-in ["case" "units" 0 "ports" 0 "process_role"] "vapor-in")
                     (assoc-in ["case" "units" 0 "ports" 0 "phase"] "liquid"))
        result (evidence/build nil snapshot nil nil)
        finding (first (filter #(= "CONDENSER_VAPOR_IN_PHASE" (:code %)) (:issues result)))]
    (is (= "distillation-semantics/1.0.0" (get-in result [:pages 0 :knowledge_revision])))
    (is (= "column-01/feed" (:entity finding)))
    (is (= "blocker" (:severity finding)))
    (is (str/includes? (:message finding) "核对塔顶冷凝器"))
    (is (= "liquid" (get-in snapshot ["case" "units" 0 "ports" 0 "phase"])))))

(deftest partial-composition-is-not-a-verified-balance
  (let [original (base)
        partial (-> original
                    (update-in ["case" "streams"] #(mapv (fn [stream] (assoc stream "mass_fractions" {"methanol" 1.0})) %))
                    (assoc-in ["case" "drawing_rules" "require_verified_balance"] true)
                    (assoc-in ["case" "drawing_rules" "require_stream_conditions"] true))
        report (evidence/build nil partial nil nil)
        codes (set (map :code (:issues report)))
        explicit-zero (update-in partial ["case" "streams"] #(mapv (fn [stream] (assoc stream "mass_fractions" {"methanol" 1.0 "water" 0.0})) %))]
    (is (contract/valid-case? (get partial "case")))
    (is (not (contract/composition-complete? (get partial "case") (get-in partial ["case" "streams" 0]))))
    (is (every? codes ["STREAM_COMPOSITION_INCOMPLETE" "STREAM_CONDITIONS_PENDING" "BALANCE_INCOMPLETE" "BALANCE_NOT_VERIFIED"]))
    (is (contract/composition-complete? (get explicit-zero "case") (get-in explicit-zero ["case" "streams" 0])))
    (is (not (contains? (set (map :code (:issues (evidence/build nil explicit-zero nil nil)))) "STREAM_COMPOSITION_INCOMPLETE")))))

(deftest partial-composition-report-survives-save-and-reopen
  (with-db
    (fn [db]
      (let [snapshot (-> (base)
                         (update-in ["case" "streams"] #(mapv (fn [stream] (assoc stream "mass_fractions" {"methanol" 1.0})) %))
                         (assoc-in ["case" "drawing_rules" "require_verified_balance"] true))]
        (store/create-asset! db "drawing" "partial-legacy" "组成缺项" snapshot "初始")
        (let [before (store/get-drawing-evidence db "partial-legacy" 1)
              changed (assoc-in snapshot ["positions" "unit:column-01"] {"x" 100 "y" 120})]
          (store/save-version! db "drawing" "partial-legacy" 1 changed "位置")
          (let [old (store/get-drawing-evidence db "partial-legacy" 1)
                latest (store/get-drawing-evidence db "partial-legacy" 2)
                codes (set (map #(get % "code") (get-in latest [:evidence "issues"])))]
            (is (= (:evidence before) (:evidence old)))
            (is (= changed (:snapshot (store/get-version db "drawing" "partial-legacy" 2))))
            (is (contains? codes "STREAM_COMPOSITION_INCOMPLETE"))
            (is (contains? codes "BALANCE_NOT_VERIFIED"))))))))

(deftest independent-pid-routes-save-and-old-client-protection
  (with-db
    (fn [db]
      (let [original (assoc-in (base) ["routes" "stream:feed"] [{"x" 10 "y" 20}])
            independent (assoc original "pid_routes" {"stream:feed" [{"x" 50 "y" 60}]})]
        (is (nil? (contract/validate-snapshot "drawing" independent)))
        (is (some? (contract/validate-snapshot "drawing" (assoc independent "pid_routes" {"stream:missing" []}))))
        (store/create-asset! db "drawing" "independent-test" "独立路线" original "初始")
        (store/save-version! db "drawing" "independent-test" 1 independent "独立 P&ID")
        (is (= independent (:snapshot (store/get-version db "drawing" "independent-test" 2))))
        (let [pfd-moved (assoc-in independent ["routes" "stream:feed"] [{"x" 90 "y" 100}])]
          (store/save-version! db "drawing" "independent-test" 2 pfd-moved "修改 PFD")
          (is (= (get independent "pid_routes") (get-in (store/get-version db "drawing" "independent-test" 3) [:snapshot "pid_routes"])))
          (is (= :invalid (code-of #(store/save-version! db "drawing" "independent-test" 3 (dissoc pfd-moved "pid_routes") "旧客户端"))))
          (is (= original (:snapshot (store/restore-version! db "drawing" "independent-test" 3 1 "恢复")))))))))

(deftest imported-decisions-are-declarations-without-verified-reviewer
  (with-db
    (fn [db]
      (let [snapshot (base)
            candidate (pid/proposals {:version 1 :snapshot snapshot})
            draft (assoc snapshot "pid" candidate)
            imported (-> draft (assoc-in ["pid" "items" 0 "status"] "confirmed")
                         (assoc-in ["pid" "items" 0 "reviewer"] "输入方声明人员"))
            warnings (fn [e] (filter #(= "PID_DECISION_UNVERIFIED" (:code %)) (:issues e)))]
        (is (empty? (warnings (evidence/build nil draft nil nil))))
        (is (= 1 (count (warnings (evidence/build nil imported nil nil)))))
        (is (str/includes? (:message (first (warnings (evidence/build nil imported nil nil)))) "不能作为工程签署"))
        (store/create-asset! db "drawing" "imported-decision" "导入测试" imported "输入历史")
        (let [saved (store/get-drawing-evidence db "imported-decision" 1)]
          (is (= "1.18.0" (get-in saved [:evidence "report_version"])))
          (is (some #(= "PID_DECISION_UNVERIFIED" (get % "code")) (get-in saved [:evidence "issues"])))
          (is (= "confirmed" (get-in (store/get-version db "drawing" "imported-decision" 1) [:snapshot "pid" "items" 0 "status"]))))) )))

(deftest added-issues-compare-the-same-page-not-the-whole-book
  (let [warning {:severity "warning" :code "TEST" :entity "same-id" :message "待核对"}
        global {:severity "blocker" :code "GLOBAL" :entity "c" :message "冲突"}
        historical {:issues [warning] :pages [{:sheet_id "s1" :title "一" :issues [warning]}
                                             {:sheet_id "s2" :title "二" :issues []}]}
        pages [{:sheet_id "s1" :title "一" :issues [warning]}
               {:sheet_id "s2" :title "二" :issues [warning]}]
        added (report-diff/added historical pages [global warning warning] "warning")]
    (is (= [] (:global added)))
    (is (= [{:sheet_id "s2" :title "二" :issues [warning]}] (:pages added)))
    (is (= [global] (:global (report-diff/added historical pages [global warning warning] "blocker"))))
    (is (= [] (:global (report-diff/added historical nil [warning] "warning"))))))

(deftest resolved-issues-keep-global-and-page-identity
  (let [a {:severity "blocker" :code "GLOBAL" :entity "c" :message "旧阻断"}
        b {:severity "blocker" :code "PAGE" :entity "u" :message "旧页阻断"}
        old {:issues [a b] :pages [{:sheet_id "s1" :title "一" :issues [b]}
                                   {:sheet_id "s2" :title "二" :issues [b]}]}
        current [{:sheet_id "s1" :title "一" :issues [b]} {:sheet_id "s2" :title "二" :issues []}]
        result (report-diff/resolved old current [b] "blocker")]
    (is (= [a] (:global result)))
    (is (= [{:sheet_id "s2" :title "二" :issues [b]}] (:pages result)))
    (is (= [a] (:global (report-diff/resolved old nil [b] "blocker"))))))

(deftest model-sources-and-run-status-are-explicit-warnings
  (let [source (base)
        warnings (fn [model] (set (map :code (:issues (evidence/build nil model nil nil)))))
        record {"origin" "imported" "source_reference" "source JSON /simulation"}
        declared (-> source
                     (assoc-in ["case" "field_provenance" "title"] record)
                     (update-in ["case" "components"] #(mapv (fn [c] (assoc c "field_provenance" {"name" record "cas" record})) %))
                     (assoc-in ["case" "simulation" "field_provenance"] {"run_status" record "property_method" record}))
        failed (-> declared (assoc-in ["case" "provenance" "origin"] "manual")
                   (assoc-in ["case" "simulation" "run_status"] "not-converged"))]
    (is (contains? (warnings source) "CASE_TITLE_SOURCE_PENDING"))
    (is (contains? (warnings source) "COMPONENT_SOURCE_PENDING"))
    (is (contains? (warnings source) "RUN_STATUS_SOURCE_PENDING"))
    (is (not (contains? (warnings declared) "COMPONENT_SOURCE_PENDING")))
    (is (not (contains? (warnings declared) "RUN_STATUS_SOURCE_PENDING")))
    (is (contains? (warnings failed) "RUN_STATUS_UNVERIFIED"))
    (is (contains? (warnings (-> declared (assoc-in ["case" "provenance" "origin"] "aspen-export")
                                 (assoc-in ["case" "simulation" "run_status"] "converged"))) "RUN_STATUS_DECLARED_NOT_VERIFIED"))
    (is (contains? (warnings (assoc-in declared ["case" "simulation" "property_method"] nil)) "PROPERTY_METHOD_PENDING"))))

(deftest cas-format-warning-does-not-claim-substance-identity
  (let [source (base)
        warnings (fn [model] (filter #(= "CAS_FORMAT_OR_CHECK_DIGIT" (:code %))
                                     (:issues (evidence/build nil model nil nil))))]
    (is (empty? (warnings source)))
    (doseq [bad ["67-56-2" "67561" "67-56-1 "]]
      (let [issue (first (warnings (assoc-in source ["case" "components" 0 "cas"] bad)))]
        (is (= "warning" (:severity issue)))
        (is (re-find #"不能证明物质身份" (:message issue)))))
    (is (empty? (warnings (assoc-in source ["case" "components" 0 "cas"] nil))))
    (is (empty? (warnings (assoc-in source ["case" "components" 0 "cas"] "00-00-0"))))))

(deftest case-colliding-identities-block-review-without-rewriting-history
  (with-db
    (fn [db]
      (let [source (base) model (get source "case")
            extra-unit (assoc (first (get model "units")) "id" "COLUMN-01")
            extra-stream (-> (first (get model "streams")) (assoc "id" "FEED")
                             (assoc-in ["to" "unit_id"] "COLUMN-01"))
            changed (-> source
                        (update-in ["case" "components"] conj (assoc (first (get model "components")) "id" "METHANOL"))
                        (update-in ["case" "units"] conj extra-unit)
                        (update-in ["case" "units" 0 "ports"] conj {"id" "FEED" "direction" "in"})
                        (update-in ["case" "streams"] conj extra-stream))
            report (evidence/build nil changed nil nil)
            collisions (filter #(= "IDENTITY_CASE_COLLISION" (:code %)) (:issues report))
            legacy (-> report (assoc :report_version "1.8.0")
                       (update :issues #(vec (remove (fn [x] (= "IDENTITY_CASE_COLLISION" (:code x))) %))))]
        (is (nil? (contract/validate-snapshot "drawing" changed)))
        (is (empty? (filter #(= "IDENTITY_CASE_COLLISION" (:code %)) (:issues (evidence/build nil source nil nil)))))
        (is (= 4 (count collisions)))
        (is (every? #(= "blocker" (:severity %)) collisions))
        (is (= #{"components/METHANOL" "units/COLUMN-01" "streams/FEED" "units/column-01/ports/FEED"}
               (set (map :entity collisions))))
        (store/create-asset! db "drawing" "case-id-collision" "测试" changed "初始")
        (jdbc/execute! (:datasource db) ["UPDATE drawing_evidence SET evidence_json = ? WHERE drawing_id = ? AND version = ?"
                                        (json/write-str legacy) "case-id-collision" 1])
        (let [saved (store/get-drawing-evidence db "case-id-collision" 1)]
          (is (= "1.8.0" (get-in saved [:evidence "report_version"])))
          (is (= "1.18.0" (:current_report_version saved)))
          (is (= "blocked" (:current_gate saved)))
          (is (= 4 (count (filter #(= "IDENTITY_CASE_COLLISION" (:code %))
                                  (mapcat :issues (:current_page_issues saved)))))))))))

(deftest case-colliding-page-identities-block-current-gate-without-rewriting-history
  (with-db
    (fn [db]
      (let [ready (declare-sources (bind-all (base)))
            sheet (fn [id] {"id" id "kind" "pfd" "title" id "drawing_number" "" "revision" "" "scale" "" "date" ""
                            "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" ready})
            book {"schema_version" "1.0.0" "active_id" "sheet-a"
                  "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                  "sheets" [(sheet "sheet-a") (sheet "SHEET-A")]}
            ambiguous (assoc ready "drawing_book" book)
            distinct-book (assoc-in ambiguous ["drawing_book" "sheets" 1 "id"] "sheet-b")
            report (evidence/build nil ambiguous nil nil {"sheet-a" "m1" "SHEET-A" "m2"})
            collisions (filter #(= "PAGE_IDENTITY_CASE_COLLISION" (:code %)) (:issues report))
            legacy (-> report (assoc :report_version "1.9.0" :gate "ready-for-review")
                       (update :issues #(vec (remove (fn [x] (= "PAGE_IDENTITY_CASE_COLLISION" (:code x))) %))))]
        (is (nil? (contract/validate-snapshot "drawing" ambiguous)))
        (is (= "ready-for-review" (:gate (evidence/build nil distinct-book nil nil))))
        (is (= "ready-for-review" (:gate (evidence/build nil ready nil nil))))
        (is (= "blocked" (:gate report)))
        (is (= 1 (count collisions)))
        (is (= "blocker" (:severity (first collisions))))
        (is (str/includes? (:message (first collisions)) "SHEET-A"))
        (is (str/includes? (:message (first collisions)) "sheet-a"))
        (store/create-asset! db "drawing" "page-collision" "测试" ambiguous "初始")
        (jdbc/execute! (:datasource db) ["UPDATE drawing_evidence SET evidence_json = ? WHERE drawing_id = ? AND version = ?"
                                        (json/write-str legacy) "page-collision" 1])
        (let [saved (store/get-drawing-evidence db "page-collision" 1)
              response ((web/handler db) {:request-method :get :uri "/api/drawings/page-collision/versions/1/basis/checked"})]
          (is (= "ready-for-review" (get-in saved [:evidence "gate"])))
          (is (= "1.9.0" (get-in saved [:evidence "report_version"])))
          (is (= "1.18.0" (:current_report_version saved)))
          (is (= "blocked" (:current_gate saved)))
          (is (some #(= "PAGE_IDENTITY_CASE_COLLISION" (:code %)) (:current_issues saved)))
          (is (= 422 (:status response))))))))

(deftest cross-page-divergence-blocks-current-gate-without-rewriting-history
  (with-db
    (fn [db]
      (let [ready (declare-sources (bind-all (base)))
            sheet (fn [id content] {"id" id "kind" "pfd" "title" id "drawing_number" "" "revision" "" "scale" "" "date" ""
                                    "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" content})
            reordered (-> ready (update-in ["case" "units"] #(vec (reverse %)))
                          (assoc-in ["case" "drawing_rules"] {"require_equipment_tags" false}))
            book {"schema_version" "1.0.0" "active_id" "s1"
                  "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                  "sheets" [(sheet "s1" ready) (sheet "s2" reordered)]}
            same (assoc ready "drawing_book" book)
            changed (assoc-in same ["drawing_book" "sheets" 1 "snapshot" "case" "streams" 0 "temperature_k"] 300)
            report (evidence/build nil changed nil nil)
            legacy (-> report (assoc :gate "ready-for-review" :report_version "1.0.0")
                       (update :issues #(vec (remove (fn [i] (= "CASE_SNAPSHOT_DIVERGENCE" (:code i))) %))))]
        (is (nil? (contract/validate-snapshot "drawing" same)))
        (is (= "ready-for-review" (:gate (evidence/build nil same nil nil))))
        (is (nil? (contract/validate-snapshot "drawing" changed)))
        (is (= "blocked" (:gate report)))
        (is (some #(= "CASE_SNAPSHOT_DIVERGENCE" (:code %)) (:issues report)))
        (store/create-asset! db "drawing" "divergence" "测试" changed "测试")
        (jdbc/execute! (:datasource db) ["UPDATE drawing_evidence SET evidence_json = ? WHERE drawing_id = ? AND version = ?"
                                        (json/write-str legacy) "divergence" 1])
        (let [saved (store/get-drawing-evidence db "divergence" 1)
              response ((web/handler db) {:request-method :get :uri "/api/drawings/divergence/versions/1/basis/checked"})]
          (is (= "ready-for-review" (get-in saved [:evidence "gate"])))
          (is (= "1.0.0" (get-in saved [:evidence "report_version"])))
          (is (= "1.18.0" (:current_report_version saved)))
          (is (= ["s1" "s2"] (mapv :sheet_id (:current_page_issues saved))))
          (is (= "blocked" (:current_gate saved)))
          (is (= 422 (:status response))))))))

(deftest drawing-gate-and-evidence
  (with-db
    (fn [db]
      (let [start (base) ready (declare-sources (bind-all start))
            action {"event" ":apply-label" "timestamp" "2026-11-19T00:00:00.000Z" "editor" "测试人员" "reason" "人工核对"
                    "changes" [{"path" ["case" "units" 0 "name"] "before_present" true "before_json" "\"精馏塔\""
                                "after_present" true "after_json" "\"测试塔\""}]}
            ready (-> ready (assoc-in ["case" "units" 0 "name"] "测试塔") (assoc "edit_journal" [action]))
            app (web/handler db)
            request (fn [version suffix] (app {:request-method :get :uri (str "/api/drawings/test-book/versions/" version "/basis" suffix)}))]
        (is (nil? (contract/validate-snapshot "drawing" ready)))
        (let [ruled (assoc-in ready ["case" "drawing_rules"] {"require_equipment_tags" true "require_stream_conditions" true "basis" "项目要求"})
              report (evidence/build nil ruled nil nil)]
          (is (contract/valid-case? (get ruled "case")))
          (is (= "blocked" (:gate report)))
          (is (some #(and (= "TAG_PENDING" (:code %)) (= "blocker" (:severity %))) (:issues report)))
          (is (some #(= "STREAM_CONDITIONS_PENDING" (:code %)) (:issues report)))
          (is (not (contract/valid-case? (assoc-in ruled ["case" "drawing_rules" "require_equipment_tags"] "yes")))))
        (is (some #(= "FIELD_SOURCE_PENDING" (:code %)) (:issues (evidence/build nil (bind-all start) nil nil))))
        (is (= "blocked" (:gate (evidence/build nil (assoc-in ready ["case" "units" 0 "field_provenance" "type" "source_reference"] "待确认") nil nil))))
        (store/create-asset! db "drawing" "test-book" "测试" start "初始" "甲")
        (is (= "blocked" (get-in (store/get-drawing-evidence db "test-book" 1) [:evidence "gate"])))
        (is (= 422 (:status (request 1 "/checked"))))
        (store/save-version! db "drawing" "test-book" 1 ready "核对接口" nil "乙")
        (let [record (store/get-drawing-evidence db "test-book" 2)]
          (is (= "ready-for-review" (get-in record [:evidence "gate"])))
          (is (= "乙" (get-in record [:evidence "editor"])))
          (is (false? (get-in record [:evidence "editor_identity_verified"])))
          (is (= 1 (count (get-in record [:evidence "pages" 0 "edit_journal"]))))
          (is (= 64 (count (get-in record [:evidence "snapshot_sha256"]))))
          (is (= 200 (:status (request 2 "/checked")))))
        (is (= :invalid (code-of #(store/save-version! db "drawing" "test-book" 2 (assoc ready "edit_journal" []) "篡改记录"))))
        (let [broken (assoc-in ready ["case" "units" 0 "ports" 0 "offset"] 0.6)]
          (is (= "blocked" (:gate (evidence/build ready broken nil nil))))
          (is (some #(= "PORT_BINDING_MISMATCH" (:code %)) (:issues (evidence/build ready broken nil nil)))))
        (let [checkpoint {"event" ":journal/checkpoint" "timestamp" "2026-11-19T00:01:00.000Z" "editor" "乙" "reason" "分段"
                          "changes" [{"path" ["history" "previous_version"] "before_present" false "before_json" nil
                                      "after_present" true "after_json" "2"}]}
              next-snapshot (assoc ready "edit_journal" [checkpoint])]
          (is (= :invalid (code-of #(store/save-version! db "drawing" "test-book" 2
                        (assoc-in next-snapshot ["edit_journal" 0 "changes" 0 "after_json"] "1") "错误分段"))))
          (store/save-version! db "drawing" "test-book" 2 next-snapshot "分段" nil "乙")
          (is (= 1 (count (get-in (store/get-drawing-evidence db "test-book" 3) [:evidence "pages" 0 "edit_journal"])))))
        (store/restore-version! db "drawing" "test-book" 3 1 "恢复旧版" "丙")
        (is (= "blocked" (get-in (store/get-drawing-evidence db "test-book" 4) [:evidence "gate"])))
        (is (= "丙" (get-in (store/get-drawing-evidence db "test-book" 4) [:evidence "editor"])))
        (is (= "ready-for-review" (get-in (store/get-drawing-evidence db "test-book" 2) [:evidence "gate"])))
        (jdbc/execute! (:datasource db) ["DELETE FROM drawing_evidence WHERE drawing_id = ? AND version = ?" "test-book" 1])
        (is (true? (:reconstructed (store/get-drawing-evidence db "test-book" 1))))
        (is (= 422 (:status (request 1 "/checked"))))))))

(deftest symbol-project-use-declaration-is-bound-to-content-and-does-not-certify-license
  (let [ready (declare-sources (bind-all (base)))
        no-declaration (update-in ready ["symbols" 0 "catalog"] dissoc "usage_declaration")
        restricted (assoc-in no-declaration ["symbols" 0 "catalog" "usage_declaration"] {"status" "project-restricted"})
        stale (assoc-in ready ["symbols" 0 "source"] "修改后的来源")
        reauthorized (assoc-in stale ["symbols" 0 "catalog" "usage_declaration" "covers"]
                               (assoc (contract/symbol-usage-basis (get-in stale ["symbols" 0])) "renderer_fingerprint" (contract/renderer-fingerprint)))
        missing-license (update-in ready ["symbols" 0 "catalog"] dissoc "license" "usage_declaration")
        missing-license (assoc-in missing-license ["symbols" 0 "catalog" "usage_declaration"]
                                  {"status" "project-allowed" "covers" (assoc (contract/symbol-usage-basis (get-in missing-license ["symbols" 0])) "renderer_fingerprint" (contract/renderer-fingerprint))})
        issues (fn [snapshot] (set (map :code (:issues (evidence/build nil snapshot nil nil)))))]
    (is (nil? (contract/validate-snapshot "drawing" ready)))
    (is (= "ready-for-review" (:gate (evidence/build nil ready nil nil))))
    (is (contains? (issues no-declaration) "SYMBOL_USAGE_UNCONFIRMED"))
    (is (contains? (issues restricted) "SYMBOL_USAGE_RESTRICTED"))
    (is (contains? (issues stale) "SYMBOL_USAGE_STALE"))
    (is (some? (contract/validate-snapshot "drawing" stale)))
    (is (nil? (contract/validate-snapshot "drawing" reauthorized)))
    (is (= "ready-for-review" (:gate (evidence/build nil reauthorized nil nil))))
    (is (contains? (issues missing-license) "SYMBOL_METADATA_PENDING"))
    (is (re-find #"不构成工程审批、图例授权证明" (:gate_scope (evidence/build nil ready nil nil))))))

(deftest old-symbol-declaration-history-is-not-rewritten-by-new-gate
  (with-db
    (fn [db]
      (let [snapshot (update-in (declare-sources (bind-all (base))) ["symbols" 0 "catalog"] dissoc "usage_declaration")
            _ (store/create-asset! db "drawing" "old-symbol-license" "旧记录" snapshot "初始")
            initial (store/get-drawing-evidence db "old-symbol-license" 1)
            legacy (-> (:evidence initial) (assoc "gate" "ready-for-review" "report_version" "1.5.0"))]
        (jdbc/execute! (:datasource db) ["UPDATE drawing_evidence SET evidence_json = ? WHERE drawing_id = ? AND version = ?"
                                        (json/write-str legacy) "old-symbol-license" 1])
        (let [result (store/get-drawing-evidence db "old-symbol-license" 1)]
          (is (= "ready-for-review" (get-in result [:evidence "gate"])))
          (is (= "1.5.0" (get-in result [:evidence "report_version"])))
          (is (= "1.18.0" (:current_report_version result)))
          (is (= "blocked" (:current_gate result)))
          (is (some #(= "SYMBOL_USAGE_UNCONFIRMED" (:code %)) (:current_issues result))))))))

(deftest symbol-declaration-blocks-when-renderer-is-unbound-changed-or-unavailable
  (let [ready (declare-sources (bind-all (base)))
        current (contract/renderer-fingerprint)
        generated (second (re-find #"rendererFingerprint: '([a-f0-9]{64})'" (slurp "src/cljs/aspen_to_pid/frontend/symbol-fingerprint.js")))
        unbound (update-in ready ["symbols" 0 "catalog" "usage_declaration" "covers"] dissoc "renderer_fingerprint")
        stale (assoc-in ready ["symbols" 0 "catalog" "usage_declaration" "covers" "renderer_fingerprint"] (apply str (repeat 64 "0")))
        issues (fn [snapshot] (set (map :code (:issues (evidence/build nil snapshot nil nil)))))]
    (is (= current generated))
    (is (= "ready-for-review" (:gate (evidence/build nil ready nil nil))))
    (is (nil? (contract/validate-snapshot "drawing" unbound)))
    (is (contains? (issues unbound) "SYMBOL_RENDERER_UNBOUND"))
    (is (nil? (contract/validate-snapshot "drawing" stale)))
    (is (contains? (issues stale) "SYMBOL_RENDERER_CHANGED"))
    (with-redefs [contract/renderer-fingerprint (constantly nil)]
      (is (contains? (issues ready) "SYMBOL_RENDERER_UNAVAILABLE")))))

(deftest frozen-predefined-geometry-is-versioned-and-required-by-current-gate
  (let [definition (-> (slurp "src/cljs/aspen_to_pid/frontend/pfd-symbols.js")
                       (str/replace-first #"^module.exports = " "") (str/replace #";\s*$" "")
                       json/read-str (get "pfd-column"))
        base-snapshot (declare-sources (bind-all (base)))
        legacy (-> base-snapshot (assoc-in ["symbols" 0 "shape"] "pfd-column")
                   (update-in ["symbols" 0 "catalog"] dissoc "usage_declaration"))
        frozen (assoc-in legacy ["symbols" 0 "geometry_snapshot"]
                         {"schema_version" "pfd-symbol-v1" "shape" "pfd-column" "definition" definition})
        symbol (get-in frozen ["symbols" 0])
        declared (assoc-in frozen ["symbols" 0 "catalog" "usage_declaration"]
                           {"status" "project-allowed" "covers" (assoc (contract/symbol-usage-basis symbol)
                                                                      "renderer_fingerprint" (contract/renderer-fingerprint))})
        issues (fn [snapshot] (set (map :code (:issues (evidence/build nil snapshot nil nil)))))]
    (is (nil? (contract/validate-snapshot "drawing" legacy)))
    (is (contains? (issues legacy) "SYMBOL_GEOMETRY_UNFROZEN"))
    (is (nil? (contract/validate-snapshot "drawing" declared)))
    (is (not (contains? (issues declared) "SYMBOL_GEOMETRY_UNFROZEN")))
    (is (= "ready-for-review" (:gate (evidence/build nil declared nil nil))))
    (is (some? (contract/validate-snapshot "drawing" (assoc-in declared ["symbols" 0 "geometry_snapshot" "shape"] "pfd-pump"))))
    (is (some? (contract/validate-snapshot "drawing" (assoc-in declared ["symbols" 0 "geometry_snapshot" "definition" "paths" 0 0 0] 9999))))
    (is (some? (contract/validate-snapshot "drawing" (assoc-in declared ["symbols" 0 "geometry_snapshot" "definition" "left"] 49))))))

(deftest branch-upgrade-preview-reads-the-selected-saved-sheet-without-writing
  (with-db
    (fn [db]
      (let [source (base)
            v2 (assoc-in source ["case" "schema_version"] "0.2.0")
            sheet (fn [id content] {"id" id "kind" "pfd" "title" id "drawing_number" "" "revision" "" "scale" "" "date" ""
                                    "drawn_by" "" "checked_by" "" "approved_by" "" "description" "" "snapshot" content})
            book {"schema_version" "1.0.0" "active_id" "one"
                  "project" {"company" "" "project_name" "" "project_number" "" "client" "" "discipline" ""}
                  "sheets" [(sheet "one" source) (sheet "two" v2)]}
            snapshot (assoc source "drawing_book" book)
            app (web/handler db)
            request (fn [id page] (app {:request-method :get :uri (str "/api/drawings/" id "/versions/1/sheets/" page "/branch-upgrade-preview")}))]
        (store/create-asset! db "drawing" "branch-book" "测试" snapshot "初始")
        (store/create-asset! db "drawing" "branch-legacy" "测试" source "初始")
        (let [first-response (request "branch-book" "one") second-response (request "branch-book" "two")
              first-body (json/read-str (:body first-response)) second-body (json/read-str (:body second-response))
              legacy-body (json/read-str (:body (request "branch-legacy" "legacy")))]
          (is (= 200 (:status first-response)))
          (is (= "no-store" (get-in first-response [:headers "Cache-Control"])))
          (is (= "0.1.0" (get-in first-body ["report" "source_version"])))
          (is (= "0.2.0" (get-in second-body ["report" "source_version"])))
          (is (= "legacy" (get legacy-body "sheet_id")))
          (is (= 0 (get-in second-body ["report" "inferred_connections"])))
          (is (not (contains? second-body "candidate")))
          (is (= 404 (:status (request "branch-book" "missing"))))
          (is (= 404 (:status (request "branch-legacy" "one"))))
          (is (= 1 (:head_version (store/get-version db "drawing" "branch-book" 1))))
          (is (= snapshot (:snapshot (store/get-version db "drawing" "branch-book" 1)))))))))

(deftest optional-equipment-design-rule-requires-explicit-values-and-sources
  (let [original (base)
        required (assoc-in original ["case" "drawing_rules" "require_equipment_design_conditions"] true)
        issues (fn [snapshot] (filter #(contains? #{"DESIGN_TEMPERATURE_PENDING" "DESIGN_PRESSURE_PENDING"} (:code %))
                                      (:issues (evidence/build nil snapshot nil nil))))
        filled (-> required
                   (assoc-in ["case" "units" 0 "design_conditions" "temperature_k"] {"value" 450 "source_reference" "合成设计依据"})
                   (assoc-in ["case" "units" 0 "design_conditions" "pressure_pa_abs"] {"value" 300000 "source_reference" "合成设计依据"}))
        pending-source (assoc-in filled ["case" "units" 0 "design_conditions" "temperature_k" "source_reference"] "待确认")
        id (get-in original ["case" "units" 0 "id"])]
    (is (contract/valid-case? (get required "case")))
    (is (empty? (issues original)))
    (is (= (* 2 (count (get-in original ["case" "units"]))) (count (issues required))))
    (is (= (- (count (issues required)) 2) (count (issues filled))))
    (is (some #(and (= "DESIGN_TEMPERATURE_PENDING" (:code %)) (= (str id "/temperature_k") (:entity %)) (= "blocker" (:severity %))) (issues pending-source)))
    (is (empty? (issues (assoc-in required ["case" "drawing_rules" "require_equipment_design_conditions"] false))))
    (is (= original (base)))))
