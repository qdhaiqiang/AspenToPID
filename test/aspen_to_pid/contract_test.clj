(ns aspen-to-pid.contract-test
  "验证字段来源在服务端契约中的兼容与拒绝边界。"
  (:require [aspen-to-pid.contract :as contract]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is]]))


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
