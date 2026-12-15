(ns aspen-to-pid.distillation-knowledge-test
  "共享同一组正反例验证服务端规则；不证明工程适用性。"
  (:require [aspen-to-pid.distillation-knowledge :as knowledge]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is]]))

(deftest explicit-role-and-phase-checks
  (let [examples (json/read-str (slurp "fixtures/knowledge/distillation-semantics.json"))]
    (doseq [example examples]
      (let [model {"units" (get example "units")}
            codes (mapv :code (knowledge/check model))]
        (is (= (get example "expected") codes) (get example "id"))))))
