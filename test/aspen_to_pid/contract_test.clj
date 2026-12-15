(ns aspen-to-pid.contract-test
  "验证字段来源在服务端契约中的兼容与拒绝边界。"
  (:require [aspen-to-pid.contract :as contract]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is]]))


(deftest typed-engineering-semantics-are-optional-and-validated
  (let [model (json/read-str (slurp "fixtures/synthetic/continuous-methanol-water-demo.json"))
        known (-> model (assoc-in ["units" 0 "process_role"] "distillation-column")
                  (assoc-in ["units" 0 "ports" 0 "service"] "process")
                  (assoc-in ["units" 0 "ports" 0 "phase"] "liquid")
                  (assoc-in ["units" 0 "ports" 0 "process_role"] "feed-in")
                  (assoc-in ["units" 0 "field_provenance" "process_role"]
                            {"origin" "manual" "source_reference" "已确认数据表"}))]
    (is (contract/valid-case? model))
    (is (contract/valid-case? known))
    (is (not (contract/valid-case? (assoc-in known ["units" 0 "ports" 0 "phase"] "gas"))))
    (is (not (contract/valid-case? (assoc-in known ["units" 0 "ports" 0 "service"] "unknown-side"))))
    (is (not (contract/valid-case? (assoc-in known ["units" 0 "process_role"] "not a valid code"))))))

(deftest candidate-scheme-contract-and-legacy-compatibility
  (let [candidate (json/read-str (slurp "fixtures/project/t101-continuous.json"))
        legacy (dissoc candidate "candidate_scheme")]
    (is (contract/valid-case? candidate))
    (is (contract/valid-case? legacy))
    (doseq [[path value] [[["id"] "unknown"] [["version"] "2.0.0"] [["status"] "approved"]
                          [["source_reference"] " "] [["bindings" "column_id"] "not a valid id"]]]
      (is (not (contract/valid-case? (assoc-in candidate (into ["candidate_scheme"] path) value))) (str path)))
    (is (not (contract/valid-case? (update-in candidate ["candidate_scheme" "bindings"] dissoc "feed_stream_id"))))))

(deftest structured-module-basis-is-sourced-and-numerically-validated
  (let [model (json/read-str (slurp "fixtures/project/t101-continuous.json"))
        path ["candidate_scheme" "module_basis"]]
    (is (contract/valid-case? model))
    (is (not (contract/valid-case? (assoc-in model (conj path "condenser_duty_kw" "source_reference") ""))))
    (is (not (contract/valid-case? (assoc-in model (conj path "condenser_duty_kw" "value") 1.0e13))))
    (is (not (contract/valid-case? (assoc-in model (conj path "theoretical_stages" "value") 20.5))))
    (is (not (contract/valid-case? (assoc-in model (conj path "packing_sections" "value" 0 "stage_from") 0))))))

(deftest drawing-crossing-style-is-explicit-and-validated
  (let [model (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))]
    (is (contract/valid-case? (assoc model "drawing_rules" {"crossing_style" "gap"})))
    (is (contract/valid-case? (assoc model "drawing_rules" {"crossing_style" "jump"})))
    (is (not (contract/valid-case? (assoc model "drawing_rules" {"crossing_style" "other"}))))))

(deftest reject-empty-and-overlong-names
  (let [model (json/read-str (slurp "fixtures/synthetic/continuous-methanol-water-demo.json"))
        long-name (apply str (repeat 201 "x"))]
    (doseq [[path value] [[["title"] "  "] [["units" 0 "name"] long-name]
                          [["components" 0 "name"] "\n"] [["streams" 0 "name"] long-name]]]
      (is (not (contract/valid-case? (assoc-in model path value))) (str path)))))

(deftest reject-out-of-range-stream-values
  (let [model (json/read-str (slurp "fixtures/synthetic/continuous-methanol-water-demo.json"))]
    (doseq [[field value] [["temperature_k" 1.0e-7] ["temperature_k" 1.000000000001e12]
                            ["pressure_pa_abs" 1.0e-7] ["pressure_pa_abs" 1.000000000000001e15]
                            ["mass_flow_kg_h" 1.000000000000001e15]]]
      (is (not (contract/valid-case? (assoc-in model ["streams" 0 field] value))) field))
    (is (contract/valid-case? (-> model (assoc-in ["streams" 0 "temperature_k"] nil)
                                 (assoc-in ["streams" 0 "pressure_pa_abs"] nil)
                                 (assoc-in ["streams" 0 "mass_flow_kg_h"] 0)
                                 (assoc-in ["streams" 0 "mass_fractions"] nil))))))

(deftest reject-stream-between-two-boundaries
  (let [model (json/read-str (slurp "fixtures/synthetic/fine-methanol-water.json"))
        invalid (-> model (assoc-in ["streams" 0 "from"] nil)
                    (assoc-in ["streams" 0 "to"] nil))]
    (is (contract/valid-case? model))
    (is (not (contract/valid-case? invalid)))))

(deftest standalone-text-annotation-contract
  (let [valid? (deref (resolve 'aspen-to-pid.contract/valid-annotations?))
        text {"id" "text-1" "kind" "text" "position" {"x" 10 "y" 20} "text" "图面说明"}]
    (is (valid? [text]))
    (is (not (valid? [(assoc text "text" " ")])))
    (is (not (valid? [(assoc text "text" "第一行\n第二行")])))
    (is (not (valid? [(assoc text "text" (apply str (repeat 201 "a")))])))
    (is (not (valid? [(assoc-in text ["position" "x"] 1000001)])))
    (is (not (valid? [(assoc text "points" [])])))
    (is (not (valid? [text text])))))

(deftest annotation-note-contract
  (let [annotation {"id" "review-1" "kind" "polyline"
                    "points" [{"x" 0 "y" 0} {"x" 10 "y" 0}]}
        valid? (deref (resolve 'aspen-to-pid.contract/valid-annotations?))]
    (is (valid? [(assoc annotation "note" "待核对连接")]))
    (is (valid? [annotation]))
    (is (not (valid? [(assoc annotation "note" (apply str (repeat 201 "a")))])))
    (is (not (valid? [(assoc annotation "note" 5)])))))

(deftest incomplete-streams-are-unknown
  (let [original (json/read-str (slurp "fixtures/synthetic/continuous-methanol-water-demo.json"))
        missing (-> original (assoc-in ["streams" 0 "mass_flow_kg_h"] nil) (assoc-in ["streams" 0 "mass_fractions"] nil))
        bad (assoc-in original ["streams" 0 "mass_flow_kg_h"] -1)]
    (is (contract/valid-case? missing))
    (is (not (contract/valid-case? bad)))
    (is (not (contract/valid-case? (assoc-in missing ["streams" 0 "to" "port_id"] "unknown"))))))
(deftest engineering-basis-validation
  (let [original (json/read-str (slurp "fixtures/synthetic/continuous-methanol-water-demo.json"))
        known (assoc original "engineering_basis" {"utilities" "冷却水，来源待核对" "controls" "待定"})]
    (is (contract/valid-case? known))
    (is (not (contract/valid-case? (assoc-in known ["engineering_basis" "invented"] "x"))))
    (is (not (contract/valid-case? (assoc-in known ["engineering_basis" "controls"] 3))))))

(deftest identity-and-connection-provenance
  (let [original (json/read-str (slurp "fixtures/synthetic/continuous-methanol-water-demo.json"))
        provenance {"origin" "manual" "original_json" "\"old\"" "original_origin" "unknown"}
        changed (-> original (assoc-in ["units" 0 "field_provenance" "name"] provenance)
                    (assoc-in ["streams" 0 "field_provenance" "to"] provenance))]
    (is (contract/valid-case? changed))
    (is (not (contract/valid-case? (assoc-in changed ["units" 0 "field_provenance" "from"] provenance))))))

(deftest field-provenance-contract
  (let [original (json/read-str (slurp "fixtures/synthetic/continuous-methanol-water-demo.json"))
        path ["streams" 0 "field_provenance" "temperature_k"]
        valid (assoc-in original path {"origin" "manual" "original_value" nil "original_origin" "unknown"})]
    (is (contract/valid-case? original))
    (is (contract/valid-case? valid))
    (is (not (contract/valid-case? (assoc-in valid (conj path "origin") "guessed"))))
    (is (not (contract/valid-case? (assoc-in original ["streams" 0 "field_provenance" "invalid"] {"origin" "manual"}))))))

(deftest boundary-description-must-be-explicit-and-boundary-only
  (let [model (json/read-str (slurp "fixtures/synthetic/continuous-methanol-water-demo.json"))
        path ["streams" 0 "boundary"]
        boundary {"side" "from" "material" "混合料" "location" "上游" "area" "ISBL"}
        valid (-> model (assoc-in path boundary)
                  (assoc-in ["streams" 0 "field_provenance" "boundary"] {"origin" "manual"}))]
    (is (contract/valid-case? valid))
    (is (not (contract/valid-case? (assoc-in valid (conj path "area") "UNKNOWN"))))
    (is (not (contract/valid-case? (assoc-in valid (conj path "side") "to"))))
    (is (not (contract/valid-case? (update-in valid path dissoc "side"))))
    (is (not (contract/valid-case? (assoc-in valid path {}))))
    (is (not (contract/valid-case? (assoc-in valid ["streams" 1 "boundary"] boundary))))
    (is (not (contract/valid-case? (assoc-in valid (conj path "location") "  "))))))

(deftest engineering-specs-contract
  (let [model (json/read-str (slurp "fixtures/synthetic/continuous-methanol-water-demo.json"))
        specs {"material" {"value" "S30408" "source_reference" "设备数据表"}
               "inner_diameter_mm" {"value" 1200 "source_reference" "设备数据表"}
               "tray_count" {"value" 32 "source_reference" "塔内件图"}}
        with-specs (assoc-in model ["units" 0 "engineering_specs"] specs)]
    (is (contract/valid-case? with-specs))
    (doseq [invalid [{"material" {"value" " " "source_reference" "x"}}
                     {"material" {"value" "S30408"}}
                     {"tray_count" {"value" 32.5 "source_reference" "x"}}
                     {"tray_count" {"value" 0 "source_reference" "x"}}
                     {"tray_count" {"value" 1001 "source_reference" "x"}}
                     {"inner_diameter_mm" {"value" 0 "source_reference" "x"}}
                     {"inner_diameter_mm" {"value" 1200 "source_reference" " "}}
                     {"inner_diameter_mm" {"value" 1200 "source_reference" "x" "extra" 1}}
                     {"unknown_field" {"value" 1 "source_reference" "x"}}
                     {}]]
      (is (not (contract/valid-case? (assoc-in model ["units" 0 "engineering_specs"] invalid))) (str invalid)))
    (is (contract/valid-case? (assoc-in with-specs ["units" 0 "engineering_specs" "material" "value"]
                                        (apply str (repeat 120 "材")))))
    (is (not (contract/valid-case? (assoc-in with-specs ["units" 0 "engineering_specs" "material" "value"]
                                             (apply str (repeat 121 "材"))))))))
