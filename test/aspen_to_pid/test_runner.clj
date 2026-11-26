(ns aspen-to-pid.test-runner
  "运行项目 Clojure 测试。"
  (:require [aspen-to-pid.branch-draft-test] [aspen-to-pid.branch-edit-test] [aspen-to-pid.branch-topology-test] [aspen-to-pid.evidence-test] [aspen-to-pid.web-test] [aspen-to-pid.drawing-book-test]
            [aspen-to-pid.contract-test]
            [aspen-to-pid.ai-proposal-test]
            [aspen-to-pid.ai-annotation-test]
            [aspen-to-pid.ai-symbol-test]
            [aspen-to-pid.store-test]
            [aspen-to-pid.tables-test]
            [aspen-to-pid.pid-test]
            [clojure.test :as test]))

(defn -main
  "运行测试并在失败时返回非零退出状态。"
  [& _args]
  (let [result (test/run-tests 'aspen-to-pid.branch-draft-test 'aspen-to-pid.branch-edit-test 'aspen-to-pid.branch-topology-test 'aspen-to-pid.evidence-test 'aspen-to-pid.web-test 'aspen-to-pid.drawing-book-test 'aspen-to-pid.contract-test 'aspen-to-pid.ai-proposal-test 'aspen-to-pid.ai-annotation-test 'aspen-to-pid.ai-symbol-test 'aspen-to-pid.store-test 'aspen-to-pid.tables-test 'aspen-to-pid.pid-test)]
    (shutdown-agents)
    (when (pos? (+ (:fail result) (:error result)))
      (System/exit 1))))
