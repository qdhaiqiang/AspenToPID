(ns aspen-to-pid.dwg-vector-guard-test
  (:require [aspen-to-pid.dxf :as dxf]
            [clojure.test :refer [deftest is]]))

(deftest dwg-export-requires-independent-verification
  (let [guard (deref (resolve 'aspen-to-pid.dxf/require-dwg-verification!))]
    (is (= :invalid (:error/code (try (guard nil) (catch clojure.lang.ExceptionInfo error (ex-data error))))))
    (is (= :invalid (:error/code (try (guard {"verified" false "error" "图块损坏"})
                                      (catch clojure.lang.ExceptionInfo error (ex-data error))))))
    (is (nil? (guard {"verified" true})))) )
